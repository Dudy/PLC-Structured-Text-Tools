package de.podolak.tools.twincat.st.ads

import com.intellij.openapi.util.Disposer
import com.sun.jna.Memory
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.ShortByReference
import de.podolak.tools.twincat.st.ads.native.AdsNotificationAttribStruct
import de.podolak.tools.twincat.st.ads.native.AdsNotificationHeaderStruct
import de.podolak.tools.twincat.st.ads.native.AmsAddrStruct
import de.podolak.tools.twincat.st.ads.native.AmsNetIdStruct
import de.podolak.tools.twincat.st.ads.native.PAdsNotificationFuncEx
import de.podolak.tools.twincat.st.ads.native.TcAdsDllApi
import de.podolak.tools.twincat.st.ads.native.TcAdsDllJnaTransport
import de.podolak.tools.twincat.st.ads.native.TcAdsDllLoader
import de.podolak.tools.twincat.st.ads.protocol.AdsErrorCode
import de.podolak.tools.twincat.st.ads.protocol.AdsLoggerPacketDecoder
import de.podolak.tools.twincat.st.ads.protocol.AdsProtocolException
import de.podolak.tools.twincat.st.ads.protocol.AdsTcpTransport
import de.podolak.tools.twincat.st.ads.protocol.AdsTransmissionMode
import de.podolak.tools.twincat.st.ads.protocol.AmsNetId
import de.podolak.tools.twincat.st.ads.protocol.instantToFileTime
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AdsRuntimeMonitorTest {

    /**
     * In-memory mock implementation of Beckhoff's [TcAdsDllApi] for deterministic native JNA transport tests.
     */
    private class MockTcAdsDllApi(
        private val localNetId: AmsNetId = AmsNetId.parse("5.80.201.232.1.1"),
        private val portToOpen: Int = 32901,
    ) : TcAdsDllApi {

        data class RegisteredNotification(
            val handle: Int,
            val clientPort: Int,
            val targetNetId: AmsNetId,
            val targetPort: Int,
            val indexGroup: Int,
            val indexOffset: Int,
            val cbLength: Int,
            val transMode: Int,
            val maxDelay: Int,
            val cycleTime: Int,
            val callback: PAdsNotificationFuncEx,
            val hUser: Int,
        )

        data class PortBehavior(
            val resultCode: Int = AdsErrorCode.NO_ERROR,
            val adsState: AdsState = AdsState.RUN,
            val deviceState: Int = 0,
        )

        private val nextHandle = AtomicInteger(100)
        val openPorts = CopyOnWriteArrayList<Int>()
        val closedPorts = CopyOnWriteArrayList<Int>()
        val callLog = CopyOnWriteArrayList<String>()
        val lastReadStateNetIds = CopyOnWriteArrayList<AmsNetId>()
        val notifications = ConcurrentHashMap<Int, RegisteredNotification>()
        val deletedHandles = CopyOnWriteArrayList<Int>()

        private val portBehaviors = ConcurrentHashMap<Int, PortBehavior>().apply {
            put(AdsConstants.AMSPORT_SYSTEM_SERVICE, PortBehavior(AdsErrorCode.NO_ERROR, AdsState.RUN))
            put(AdsConstants.AMSPORT_PLC_RUNTIME_1, PortBehavior(AdsErrorCode.NO_ERROR, AdsState.RUN))
            put(AdsConstants.AMSPORT_LOGGER, PortBehavior(AdsErrorCode.NO_ERROR, AdsState.RUN))
        }

        fun setPortState(adsPort: Int, state: AdsState, resultCode: Int = AdsErrorCode.NO_ERROR) {
            portBehaviors[adsPort] = PortBehavior(resultCode = resultCode, adsState = state)
        }

        fun setPortError(adsPort: Int, errorCode: Int) {
            portBehaviors[adsPort] = PortBehavior(resultCode = errorCode, adsState = AdsState.INVALID)
        }

        override fun AdsPortOpenEx(): Int {
            callLog += "AdsPortOpenEx"
            if (portToOpen > 0) {
                openPorts += portToOpen
            }
            return portToOpen
        }

        override fun AdsPortCloseEx(port: Int): Int {
            callLog += "AdsPortCloseEx:$port"
            closedPorts += port
            return AdsErrorCode.NO_ERROR
        }

        override fun AdsGetLocalAddressEx(port: Int, pAddr: AmsAddrStruct): Int {
            callLog += "AdsGetLocalAddressEx:$port"
            pAddr.netId.setFrom(localNetId)
            pAddr.port = port.toShort()
            return AdsErrorCode.NO_ERROR
        }

        override fun AdsSyncReadStateReqEx(
            port: Int,
            pAddr: AmsAddrStruct,
            pAdsState: ShortByReference,
            pDeviceState: ShortByReference,
        ): Int {
            val targetPort = pAddr.unsignedPort
            callLog += "AdsSyncReadStateReqEx:$targetPort"
            lastReadStateNetIds += pAddr.toAmsNetId()
            val behavior = portBehaviors[targetPort]
                ?: return AdsErrorCode.TARGET_PORT_NOT_FOUND
            if (behavior.resultCode != AdsErrorCode.NO_ERROR) {
                return behavior.resultCode
            }
            pAdsState.value = behavior.adsState.code.toShort()
            pDeviceState.value = behavior.deviceState.toShort()
            return AdsErrorCode.NO_ERROR
        }

        override fun AdsSyncAddDeviceNotificationReqEx(
            port: Int,
            pAddr: AmsAddrStruct,
            indexGroup: Int,
            indexOffset: Int,
            pNoteAttrib: AdsNotificationAttribStruct,
            pNoteFunc: PAdsNotificationFuncEx,
            hUser: Int,
            pNotification: IntByReference,
        ): Int {
            val handle = nextHandle.getAndIncrement()
            callLog += "AdsSyncAddDeviceNotificationReqEx:$handle"
            pNotification.value = handle
            notifications[handle] = RegisteredNotification(
                handle = handle,
                clientPort = port,
                targetNetId = pAddr.toAmsNetId(),
                targetPort = pAddr.unsignedPort,
                indexGroup = indexGroup,
                indexOffset = indexOffset,
                cbLength = pNoteAttrib.cbLength,
                transMode = pNoteAttrib.nTransMode,
                maxDelay = pNoteAttrib.nMaxDelay,
                cycleTime = pNoteAttrib.nCycleTime,
                callback = pNoteFunc,
                hUser = hUser,
            )
            return AdsErrorCode.NO_ERROR
        }

        override fun AdsSyncDelDeviceNotificationReqEx(
            port: Int,
            pAddr: AmsAddrStruct,
            hNotification: Int,
        ): Int {
            callLog += "AdsSyncDelDeviceNotificationReqEx:$hNotification"
            deletedHandles += hNotification
            val removed = notifications.remove(hNotification)
            return if (removed != null) AdsErrorCode.NO_ERROR else AdsErrorCode.DEVICE_NOTIFY_HANDLE_INVALID
        }

        /**
         * Allocates a real JNA native [Memory] buffer laid out with 1-byte packing matching
         * Beckhoff `AdsNotificationHeader` (`#pragma pack(push, 1)`) and invokes the registered callback.
         */
        fun fireNotification(handle: Int, timestamp: Instant, payload: ByteArray) {
            val reg = notifications[handle]
                ?: error("No active notification handle $handle")
            val totalSize = AdsNotificationHeaderStruct.HEADER_BYTE_SIZE + payload.size
            val notifMemory = Memory(totalSize.toLong())
            notifMemory.setInt(0L, handle)
            notifMemory.setLong(4L, instantToFileTime(timestamp))
            notifMemory.setInt(12L, payload.size)
            if (payload.isNotEmpty()) {
                notifMemory.write(AdsNotificationHeaderStruct.HEADER_BYTE_SIZE.toLong(), payload, 0, payload.size)
            }

            val addrMemory = Memory(8L)
            addrMemory.write(0L, reg.targetNetId.bytes, 0, AmsNetId.BYTE_LENGTH)
            addrMemory.setShort(6L, reg.targetPort.toShort())

            reg.callback.invoke(addrMemory, notifMemory, reg.hUser)
        }
    }

    @Test
    fun `JNA structs enforce 1-byte packing matching Beckhoff TcAdsDef_h and TcAdsDllLoader fails safely`() {
        assertEquals(6, AmsNetIdStruct().size())
        assertEquals(8, AmsAddrStruct().size())
        assertEquals(16, AdsNotificationAttribStruct().size())
        assertEquals(16, AdsNotificationHeaderStruct().size())

        // Verify AmsAddrStruct reads packed 6-byte NetId + unsigned uint16 port > 32767 from native Memory
        val addrMem = Memory(8L)
        addrMem.write(0L, byteArrayOf(5, 80, 201.toByte(), 232.toByte(), 1, 1), 0, 6)
        addrMem.setShort(6L, 32905.toShort())
        val parsedAddr = AmsAddrStruct(addrMem)
        assertEquals(AmsNetId.parse("5.80.201.232.1.1"), parsedAddr.toAmsNetId())
        assertEquals(32905, parsedAddr.unsignedPort)

        // Verify AdsNotificationHeaderStruct reads hNotification@0, nTimeStamp@4, cbSampleSize@12, payload@16
        val samplePayload = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50)
        val ts = Instant.parse("2026-11-30T19:00:00.123456700Z")
        val fileTime = instantToFileTime(ts)
        val headerMem = Memory((16 + samplePayload.size).toLong())
        headerMem.setInt(0L, 777)
        headerMem.setLong(4L, fileTime)
        headerMem.setInt(12L, samplePayload.size)
        headerMem.write(16L, samplePayload, 0, samplePayload.size)

        val parsedHeader = AdsNotificationHeaderStruct(headerMem)
        assertEquals(777, parsedHeader.hNotification)
        assertEquals(fileTime, parsedHeader.nTimeStamp)
        assertEquals(samplePayload.size, parsedHeader.cbSampleSize)
        assertArrayEquals(samplePayload, parsedHeader.readPayloadBytes())

        // Missing or blank DLL path must return null cleanly without throwing
        assertNull(TcAdsDllLoader.load(Path.of("Z:/nonexistent/twincat/TcAdsDll.dll")))
        assertNull(TcAdsDllLoader.load(""))
    }

    @Test
    fun `TcAdsDllJnaTransport connects, resolves local NetId, reads states, decodes native callbacks, and cleans up`() {
        val localNetId = AmsNetId.parse("5.80.201.232.1.1")
        val mockApi = MockTcAdsDllApi(localNetId = localNetId, portToOpen = 32910)
        val transport = TcAdsDllJnaTransport(apiLoader = { mockApi })

        assertEquals("TcAdsDll (JNA IPC)", transport.name)
        assertFalse(transport.isConnected())

        transport.connect(
            AdsConnectionConfig(
                amsNetId = AdsConstants.LOCAL_AMS_NET_ID,
                plcPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                loggerPort = AdsConstants.AMSPORT_LOGGER,
                transportMode = AdsTransportMode.TC_ADS_DLL_JNA,
            ),
        )

        assertTrue(transport.isConnected())
        assertEquals(localNetId.toString(), transport.resolvedAmsNetId)
        assertEquals(localNetId, transport.localNetId)
        assertEquals(listOf(32910), mockApi.openPorts)

        // readState maps 127.0.0.1.1.1 to the real local AmsNetId and translates ADS states + offline errors
        assertEquals(AdsState.RUN, transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1))
        assertEquals(localNetId, mockApi.lastReadStateNetIds.last())

        mockApi.setPortState(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsState.STOP)
        assertEquals(AdsState.STOP, transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1))

        mockApi.setPortError(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsErrorCode.TARGET_PORT_NOT_FOUND) // 6
        assertEquals(AdsState.OFFLINE, transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1))

        mockApi.setPortError(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsErrorCode.TARGET_MACHINE_NOT_FOUND) // 7
        assertEquals(AdsState.OFFLINE, transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1))

        mockApi.setPortError(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsErrorCode.DEVICE_TIMEOUT) // 1861
        assertEquals(AdsState.OFFLINE, transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1))

        mockApi.setPortError(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsErrorCode.INTERNAL) // 1
        assertThrows(AdsProtocolException::class.java) {
            transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1)
        }

        // Subscribe Port-100 logger and verify registration parameters
        val received = CopyOnWriteArrayList<AdsLogMessage>()
        val subscription = transport.subscribeLogger { msg -> received += msg }

        assertEquals(1, transport.activeSubscriptionCount)
        assertEquals(1, mockApi.notifications.size)
        val reg = mockApi.notifications.values.single()
        assertEquals(localNetId, reg.targetNetId)
        assertEquals(AdsConstants.AMSPORT_LOGGER, reg.targetPort)
        assertEquals(AdsConstants.LOGGER_INDEX_GROUP.toInt(), reg.indexGroup)
        assertEquals(AdsConstants.LOGGER_INDEX_OFFSET.toInt(), reg.indexOffset)
        assertEquals(1024, reg.cbLength)
        assertEquals(AdsTransmissionMode.ADSTRANS_SERVERCYCLE, reg.transMode)

        // Simulate native TcAdsDll callback firing for ANSI CP1252 and UTF-16LE payloads
        val t1 = Instant.parse("2026-11-30T19:10:00.250Z")
        val ansiPayload = AdsLoggerPacketDecoder.encodeLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_WARN or AdsConstants.ADSLOG_MSGTYPE_STRING,
            senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            senderName = "PlcTask",
            message = "ADSLOGSTR: Öltemperatur 82,5 °C überschritten (ÄÖÜß)",
            utf16 = false,
        )
        mockApi.fireNotification(reg.handle, t1, ansiPayload)

        val t2 = Instant.parse("2026-11-30T19:10:01.500Z")
        val utf16Payload = AdsLoggerPacketDecoder.encodeLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_ERROR or AdsConstants.ADSLOG_MSGTYPE_MSGBOX,
            senderPort = AdsConstants.AMSPORT_SYSTEM_SERVICE,
            senderName = "TwinCAT System",
            message = "Not-Halt Achse 1 ausgelöst — Sicherheitskreis offen!",
            utf16 = true,
        )
        mockApi.fireNotification(reg.handle, t2, utf16Payload)

        // Empty sample (e.g. handle invalidated) must be ignored cleanly
        mockApi.fireNotification(reg.handle, t2, ByteArray(0))

        assertEquals(2, received.size)
        assertEquals(t1, received[0].timestamp)
        assertEquals(AdsLogSeverity.WARN, received[0].severity)
        assertEquals(AdsConstants.AMSPORT_PLC_RUNTIME_1, received[0].senderPort)
        assertEquals("PlcTask", received[0].senderName)
        assertEquals("ADSLOGSTR: Öltemperatur 82,5 °C überschritten (ÄÖÜß)", received[0].message)

        assertEquals(t2, received[1].timestamp)
        assertEquals(AdsLogSeverity.ERROR, received[1].severity)
        assertEquals(AdsConstants.AMSPORT_SYSTEM_SERVICE, received[1].senderPort)
        assertEquals("TwinCAT System", received[1].senderName)
        assertEquals("Not-Halt Achse 1 ausgelöst — Sicherheitskreis offen!", received[1].message)

        // Disconnect must delete active notification handles BEFORE closing the native client port
        transport.disconnect()
        assertFalse(transport.isConnected())
        assertEquals(0, transport.activeSubscriptionCount)
        assertEquals(listOf(reg.handle), mockApi.deletedHandles)
        assertEquals(listOf(32910), mockApi.closedPorts)

        val delIdx = mockApi.callLog.indexOf("AdsSyncDelDeviceNotificationReqEx:${reg.handle}")
        val closeIdx = mockApi.callLog.indexOf("AdsPortCloseEx:32910")
        assertTrue(delIdx >= 0 && closeIdx > delIdx, "Expected notification deletion before port close: ${mockApi.callLog}")

        // Closing handle afterward and calling disconnect again must be idempotent
        subscription.close()
        transport.disconnect()
        assertEquals(listOf(32910), mockApi.closedPorts)

        assertThrows(IllegalStateException::class.java) {
            transport.readState(AdsConstants.LOCAL_AMS_NET_ID, AdsConstants.AMSPORT_PLC_RUNTIME_1)
        }
    }

    @Test
    fun `TcAdsDllJnaTransport closes opened port if target is unreachable and fails cleanly if DLL missing`() {
        val missingDllTransport = TcAdsDllJnaTransport(apiLoader = { null })
        assertThrows(IOException::class.java) {
            missingDllTransport.connect(AdsConnectionConfig(transportMode = AdsTransportMode.TC_ADS_DLL_JNA))
        }
        assertFalse(missingDllTransport.isConnected())

        val unreachableApi = MockTcAdsDllApi(portToOpen = 32999).apply {
            setPortError(AdsConstants.AMSPORT_SYSTEM_SERVICE, AdsErrorCode.TARGET_MACHINE_NOT_FOUND)
            setPortError(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsErrorCode.TARGET_MACHINE_NOT_FOUND)
        }
        val unreachableTransport = TcAdsDllJnaTransport(apiLoader = { unreachableApi })
        assertThrows(AdsProtocolException::class.java) {
            unreachableTransport.connect(AdsConnectionConfig(transportMode = AdsTransportMode.TC_ADS_DLL_JNA))
        }
        assertFalse(unreachableTransport.isConnected())
        assertEquals(listOf(32999), unreachableApi.closedPorts, "Opened client port must be closed on failed connect")
    }

    @Test
    fun `AUTO mode falls back cleanly to AdsTcpTransport when TcAdsDll is missing or fails to link`() {
        MockAdsRouterServer().use { server ->
            val autoConfig = server.toConnectionConfig().copy(
                transportMode = AdsTransportMode.AUTO,
                tcAdsDllPath = "Z:/missing/TcAdsDll.dll",
            )

            // Case 1: DLL resolver finds no TcAdsDll.dll on Windows -> clean fallback to AMS/TCP
            AdsRuntimeMonitorEngine(
                jnaTransportFactory = { TcAdsDllJnaTransport(apiLoader = { null }) },
                tcpTransportFactory = { AdsTcpTransport(connectTimeoutMs = 2_000, requestTimeoutMs = 2_000) },
                tcAdsDllResolver = { null },
                isWindowsProvider = { true },
                pollIntervalMs = 50L,
                initialBackoffMs = 50L,
                maxBackoffMs = 200L,
            ).use { engine ->
                val logLatch = CountDownLatch(1)
                val receivedLogs = CopyOnWriteArrayList<AdsLogMessage>()
                engine.addLogListener { msg ->
                    receivedLogs += msg
                    logLatch.countDown()
                }

                engine.connect(autoConfig)
                awaitCondition { engine.currentStatus().connected }

                val status = engine.currentStatus()
                assertTrue(status.connected)
                assertEquals("AMS/TCP", status.transportName)
                assertEquals(AdsState.RUN, status.plcState)
                assertEquals(AdsState.RUN, status.systemState)
                assertNull(status.lastError)

                server.emitAdsLog(
                    severityMask = AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
                    senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                    senderName = "PlcTask",
                    message = "Fallback AMS/TCP active",
                )
                assertTrue(logLatch.await(3, TimeUnit.SECONDS))
                assertEquals("Fallback AMS/TCP active", receivedLogs.single().message)
            }

            // Case 2: DLL exists on disk, but JNA throws UnsatisfiedLinkError -> never crashes JVM, falls back to AMS/TCP
            AdsRuntimeMonitorEngine(
                jnaTransportFactory = {
                    TcAdsDllJnaTransport(apiLoader = { throw UnsatisfiedLinkError("Simulated 32/64-bit DLL mismatch") })
                },
                tcpTransportFactory = { AdsTcpTransport(connectTimeoutMs = 2_000, requestTimeoutMs = 2_000) },
                tcAdsDllResolver = { Path.of("C:/FakeTwinCAT/Common64/TcAdsDll.dll") },
                isWindowsProvider = { true },
                pollIntervalMs = 50L,
                initialBackoffMs = 50L,
                maxBackoffMs = 200L,
            ).use { engine ->
                engine.connect(autoConfig)
                awaitCondition { engine.currentStatus().connected }

                val status = engine.currentStatus()
                assertTrue(status.connected)
                assertEquals("AMS/TCP", status.transportName)
                assertEquals(AdsState.RUN, status.plcState)
            }

            // Case 3: When TcAdsDll IS available on Windows, AUTO prefers JNA IPC over AMS/TCP
            val mockApi = MockTcAdsDllApi(localNetId = AmsNetId.parse("5.99.10.1.1.1"))
            AdsRuntimeMonitorEngine(
                jnaTransportFactory = { TcAdsDllJnaTransport(apiLoader = { mockApi }) },
                tcpTransportFactory = { AdsTcpTransport(connectTimeoutMs = 2_000, requestTimeoutMs = 2_000) },
                tcAdsDllResolver = { Path.of("C:/TwinCAT/Common64/TcAdsDll.dll") },
                isWindowsProvider = { true },
                pollIntervalMs = 50L,
                initialBackoffMs = 50L,
                maxBackoffMs = 200L,
            ).use { engine ->
                engine.connect(autoConfig)
                awaitCondition { engine.currentStatus().connected }

                val status = engine.currentStatus()
                assertEquals(TcAdsDllJnaTransport.TRANSPORT_NAME, status.transportName)
                assertEquals("5.99.10.1.1.1", status.amsNetId)
                assertEquals(AdsState.RUN, status.plcState)
            }
        }
    }

    @Test
    fun `AdsRuntimeMonitorEngine streams live state transitions, ADSLOGSTR events, ring buffer, synthetic logs, and restart re-subscribe`() {
        MockAdsRouterServer().use { server ->
            val fixedTime = Instant.parse("2026-11-30T20:00:00Z")
            AdsRuntimeMonitorEngine(
                tcpTransportFactory = { AdsTcpTransport(connectTimeoutMs = 2_000, requestTimeoutMs = 2_000) },
                tcAdsDllResolver = { null },
                pollIntervalMs = 40L,
                initialBackoffMs = 40L,
                maxBackoffMs = 160L,
                maxLogBufferSize = 5,
                clock = { fixedTime },
            ).use { engine ->
                val observedStatuses = CopyOnWriteArrayList<AdsRuntimeStatus>()
                val unsubscribeStatus = engine.addStatusListener { observedStatuses += it }

                val observedLogs = CopyOnWriteArrayList<AdsLogMessage>()
                engine.addLogListener { observedLogs += it }

                engine.connect(server.toConnectionConfig())
                awaitCondition { engine.currentStatus().connected && engine.currentStatus().plcState == AdsState.RUN }
                assertEquals(1, server.activeNotificationCount)

                // Live status transitions: RUN -> STOP -> RUN
                server.setPortState(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsState.STOP)
                awaitCondition { engine.currentStatus().plcState == AdsState.STOP }

                server.setPortState(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsState.RUN)
                awaitCondition { engine.currentStatus().plcState == AdsState.RUN }

                val plcTransitionSequence = observedStatuses.map { it.plcState }
                assertTrue(
                    plcTransitionSequence.containsAll(listOf(AdsState.RUN, AdsState.STOP)),
                    "Expected RUN and STOP in status sequence: $plcTransitionSequence",
                )
                assertEquals(AdsState.RUN, plcTransitionSequence.last())

                // Unsubscribing status listener stops further notifications
                unsubscribeStatus()
                val countBeforeStop = observedStatuses.size
                server.setPortState(AdsConstants.AMSPORT_SYSTEM_SERVICE, AdsState.CONFIG)
                awaitCondition { engine.currentStatus().systemState == AdsState.CONFIG }
                assertEquals(countBeforeStop, observedStatuses.size)

                // Transition CONFIG -> RUN simulates TwinCAT Activate Configuration and must re-subscribe Port 100
                val subsBeforeActivate = server.recordedAddNotificationRequests().size
                server.setPortState(AdsConstants.AMSPORT_SYSTEM_SERVICE, AdsState.RUN)
                awaitCondition {
                    engine.currentStatus().systemState == AdsState.RUN &&
                        server.recordedAddNotificationRequests().size > subsBeforeActivate
                }
                assertEquals(1, server.activeNotificationCount)

                // Live ADSLOGSTR reception after re-subscription + ring buffer eviction (max 5)
                for (i in 1..7) {
                    assertEquals(
                        1,
                        server.emitAdsLog(
                            severityMask = AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
                            senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                            senderName = "PlcTask",
                            message = "Live ADSLOGSTR #$i",
                        ),
                    )
                }
                awaitCondition { observedLogs.size >= 7 }

                val buffered = engine.getRecentLogs()
                assertEquals(5, buffered.size, "Ring buffer must evict oldest entries beyond maxLogBufferSize")
                assertEquals(
                    listOf("Live ADSLOGSTR #3", "Live ADSLOGSTR #4", "Live ADSLOGSTR #5", "Live ADSLOGSTR #6", "Live ADSLOGSTR #7"),
                    buffered.map { it.message },
                )

                // clearLogs empties buffer
                engine.clearLogs()
                assertTrue(engine.getRecentLogs().isEmpty())

                // emitSyntheticLog populates ring buffer & notifies listeners with proper severity mask
                val synthetic = engine.emitSyntheticLog(
                    severity = AdsLogSeverity.ERROR,
                    senderName = "DemoPlc",
                    message = "Synthetic offline diagnostics test",
                    senderPort = 851,
                )
                assertEquals(fixedTime, synthetic.timestamp)
                assertEquals(AdsLogSeverity.ERROR, synthetic.severity)
                assertEquals(AdsLogSeverity.ERROR, AdsLogSeverity.fromMask(synthetic.msgCtrlMask))
                assertEquals(listOf(synthetic), engine.getRecentLogs())
                assertEquals(synthetic, observedLogs.last())

                // Default ring buffer capacity constant must be 2000
                assertEquals(2_000, AdsRuntimeMonitorEngine.DEFAULT_MAX_LOG_BUFFER_SIZE)
            }
        }
    }

    @Test
    fun `AdsRuntimeMonitorEngine auto-reconnects with exponential backoff after connection loss and respects manual disconnect`() {
        // Verify exact exponential backoff progression: 2s -> 4s -> 8s -> 16s -> max 30s
        assertEquals(2_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(1))
        assertEquals(4_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(2))
        assertEquals(8_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(3))
        assertEquals(16_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(4))
        assertEquals(30_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(5))
        assertEquals(30_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(6))
        assertEquals(30_000L, AdsRuntimeMonitorEngine.computeBackoffDelayMs(50))

        val server1 = MockAdsRouterServer()
        var server2: MockAdsRouterServer? = null
        val targetPortRef = AtomicInteger(server1.port)

        // Wraps real AdsTcpTransport so reconnects can seamlessly target server2 once it comes online
        fun createRedirectingTcpTransport(): AdsTransport {
            val delegate = AdsTcpTransport(connectTimeoutMs = 200, requestTimeoutMs = 1_000)
            return object : AdsTransport by delegate {
                override fun connect(config: AdsConnectionConfig) {
                    delegate.connect(config.copy(tcpPort = targetPortRef.get()))
                }
            }
        }

        val engine = AdsRuntimeMonitorEngine(
            tcpTransportFactory = ::createRedirectingTcpTransport,
            tcAdsDllResolver = { null },
            pollIntervalMs = 40L,
            initialBackoffMs = 40L,
            maxBackoffMs = 160L,
        )

        try {
            val receivedLogs = CopyOnWriteArrayList<AdsLogMessage>()
            engine.addLogListener { receivedLogs += it }

            engine.connect(server1.toConnectionConfig())
            awaitCondition { engine.currentStatus().connected && server1.activeNotificationCount == 1 }

            server1.emitAdsLog(
                severityMask = AdsConstants.ADSLOG_MSGTYPE_LOG or AdsConstants.ADSLOG_MSGTYPE_STRING,
                senderPort = 851,
                senderName = "PlcTask",
                message = "Before disconnect",
            )
            awaitCondition { receivedLogs.any { it.message == "Before disconnect" } }

            // Simulate router crash / connection drop
            server1.close()
            awaitCondition {
                !engine.currentStatus().connected &&
                    engine.currentStatus().plcState == AdsState.OFFLINE &&
                    engine.currentStatus().systemState == AdsState.OFFLINE
            }
            assertNotNull(engine.currentStatus().lastError)

            // Wait for at least two automatic backoff reconnect attempts while server is down
            val attemptsAfterDrop = engine.connectAttemptCount
            awaitCondition {
                engine.connectAttemptCount >= attemptsAfterDrop + 2 &&
                    engine.currentConsecutiveFailures >= 2
            }
            assertFalse(engine.currentStatus().connected)

            // Bring up replacement router server -> automatic backoff reconnect must recover without manual connect()
            val replacement = MockAdsRouterServer()
            server2 = replacement
            targetPortRef.set(replacement.port)

            awaitCondition { engine.currentStatus().connected && replacement.activeNotificationCount == 1 }
            assertEquals(AdsState.RUN, engine.currentStatus().plcState)
            assertEquals(AdsState.RUN, engine.currentStatus().systemState)
            assertEquals(0, engine.currentConsecutiveFailures)

            replacement.emitAdsLog(
                severityMask = AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
                senderPort = 851,
                senderName = "PlcTask",
                message = "After automatic reconnect",
            )
            awaitCondition { receivedLogs.any { it.message == "After automatic reconnect" } }

            // Manual disconnect must remain OFFLINE and not auto-reconnect
            engine.disconnect()
            assertFalse(engine.currentStatus().connected)
            assertEquals(AdsState.OFFLINE, engine.currentStatus().plcState)
            val attemptsWhileDisconnected = engine.connectAttemptCount
            Thread.sleep(150L)
            assertEquals(attemptsWhileDisconnected, engine.connectAttemptCount)

            // reconnectNow() immediately reconnects
            engine.reconnectNow()
            awaitCondition { engine.currentStatus().connected }
            assertEquals(AdsState.RUN, engine.currentStatus().plcState)

            // DISABLED mode stays offline without attempting connections
            val attemptsBeforeDisable = engine.connectAttemptCount
            engine.connect(replacement.toConnectionConfig().copy(transportMode = AdsTransportMode.DISABLED))
            assertFalse(engine.currentStatus().connected)
            assertEquals(AdsRuntimeMonitorEngine.TRANSPORT_DISABLED, engine.currentStatus().transportName)
            Thread.sleep(100L)
            assertEquals(attemptsBeforeDisable, engine.connectAttemptCount)
        } finally {
            engine.close()
            server1.close()
            server2?.close()
        }
    }

    @Test
    fun `AdsRuntimeMonitorService delegates cleanly and unregisters Disposable listeners on dispose`() {
        val engine = AdsRuntimeMonitorEngine(
            tcAdsDllResolver = { null },
            pollIntervalMs = 50L,
            initialBackoffMs = 50L,
            maxBackoffMs = 200L,
        )
        val service = AdsRuntimeMonitorService.createForTesting(engine)
        val uiDisposable = Disposer.newDisposable("test-ads-ui-panel")
        val received = CopyOnWriteArrayList<AdsLogMessage>()

        try {
            service.addLogListener(uiDisposable) { msg -> received += msg }

            service.emitSyntheticLog(AdsLogSeverity.HINT, "UiPanel", "Message while panel open")
            assertEquals(1, received.size)
            assertEquals(1, service.getRecentLogs().size)

            Disposer.dispose(uiDisposable)

            service.emitSyntheticLog(AdsLogSeverity.WARN, "UiPanel", "Message after panel disposed")
            assertEquals(1, received.size, "Disposed UI listener must not receive further logs")
            assertEquals(2, service.getRecentLogs().size)

            service.clearLogs()
            assertTrue(service.getRecentLogs().isEmpty())
        } finally {
            Disposer.dispose(uiDisposable)
            service.dispose()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadlineNanos) {
            if (condition()) {
                return
            }
            Thread.sleep(15L)
        }
        assertTrue(condition(), "Condition was not satisfied within ${timeoutMs}ms")
    }
}
