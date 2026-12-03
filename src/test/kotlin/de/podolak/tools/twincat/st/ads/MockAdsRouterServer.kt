package de.podolak.tools.twincat.st.ads

import de.podolak.tools.twincat.st.ads.protocol.AddDeviceNotificationRequest
import de.podolak.tools.twincat.st.ads.protocol.AddDeviceNotificationResponse
import de.podolak.tools.twincat.st.ads.protocol.AdsErrorCode
import de.podolak.tools.twincat.st.ads.protocol.AdsLoggerPacketDecoder
import de.podolak.tools.twincat.st.ads.protocol.AdsNotificationSample
import de.podolak.tools.twincat.st.ads.protocol.AmsCommandId
import de.podolak.tools.twincat.st.ads.protocol.AmsNetId
import de.podolak.tools.twincat.st.ads.protocol.AmsPacket
import de.podolak.tools.twincat.st.ads.protocol.AmsPacketCodec
import de.podolak.tools.twincat.st.ads.protocol.AmsStateFlags
import de.podolak.tools.twincat.st.ads.protocol.DeleteDeviceNotificationResponse
import de.podolak.tools.twincat.st.ads.protocol.ReadStateResponse
import de.podolak.tools.twincat.st.ads.protocol.instantToFileTime
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Specification for emitting a single log entry in a batched [MockAdsRouterServer.emitBatchAdsLogs] frame.
 */
data class MockAdsLogEntry(
    val severityMask: Int,
    val senderPort: Int,
    val senderName: String,
    val message: String,
    val utf16: Boolean = false,
    val timestamp: Instant = Instant.now(),
)

/**
 * Real local TCP AMS/TCP mock router bound to an ephemeral port (`ServerSocket(0)`).
 *
 * Implements the Beckhoff AMS/TCP binary wire protocol for automated protocol and E2E tests:
 * - Responds to `READ_STATE` (`CommandId = 4`) with per-port configurable [AdsState].
 * - Manages `ADD_DEVICE_NOTIFICATION` (`CommandId = 6`) and `DELETE_DEVICE_NOTIFICATION` (`CommandId = 7`) handles.
 * - Pushes real `DEVICE_NOTIFICATION` (`CommandId = 8`) Port-100 logger frames via [emitAdsLog].
 */
class MockAdsRouterServer(
    val amsNetId: String = AdsConstants.LOCAL_AMS_NET_ID,
    initialPortStates: Map<Int, AdsState> = mapOf(
        AdsConstants.AMSPORT_PLC_RUNTIME_1 to AdsState.RUN,
        AdsConstants.AMSPORT_SYSTEM_SERVICE to AdsState.RUN,
        AdsConstants.AMSPORT_LOGGER to AdsState.RUN,
    ),
    val host: String = "127.0.0.1",
) : AutoCloseable {

    private data class PortStateEntry(
        val adsState: AdsState,
        val deviceState: Int = 0,
    )

    private class ClientSession(
        val socket: Socket,
        val output: OutputStream,
    ) {
        val writeLock = Any()

        @Volatile
        var thread: Thread? = null

        fun sendPacket(packet: AmsPacket) {
            val encoded = AmsPacketCodec.encodePacket(packet)
            synchronized(writeLock) {
                output.write(encoded)
                output.flush()
            }
        }

        fun closeQuietly() {
            try {
                socket.close()
            } catch (_: IOException) {
                // Ignore close error during teardown.
            }
        }
    }

    private data class ClientSubscription(
        val handle: Int,
        val session: ClientSession,
        val clientNetId: AmsNetId,
        val clientPort: Int,
        val targetNetId: AmsNetId,
        val targetPort: Int,
        val request: AddDeviceNotificationRequest,
    )

    private val routerNetId: AmsNetId = AmsNetId.parse(amsNetId)
    private val serverSocket: ServerSocket = ServerSocket(0, 50, InetAddress.getByName(host))
    private val running = AtomicBoolean(true)
    private val handleGenerator = AtomicInteger(1)
    private val deleteCounter = AtomicInteger(0)

    private val portStates = ConcurrentHashMap<Int, PortStateEntry>().apply {
        for ((adsPort, state) in initialPortStates) {
            put(adsPort, PortStateEntry(state))
        }
    }

    private val sessions = CopyOnWriteArrayList<ClientSession>()
    private val subscriptions = ConcurrentHashMap<Int, ClientSubscription>()
    private val addRequests = CopyOnWriteArrayList<AddDeviceNotificationRequest>()

    private val acceptThread: Thread = Thread(
        { acceptLoop() },
        "twincat-mock-ads-router-accept-${serverSocket.localPort}",
    ).apply {
        isDaemon = true
        start()
    }

    /** Ephemeral TCP port allocated by the OS. */
    val port: Int
        get() = serverSocket.localPort

    val activeNotificationCount: Int
        get() = subscriptions.size

    val deleteNotificationCount: Int
        get() = deleteCounter.get()

    fun activeHandles(): Set<Int> = subscriptions.keys.toSet()

    fun recordedAddNotificationRequests(): List<AddDeviceNotificationRequest> = addRequests.toList()

    fun setPortState(adsPort: Int, state: AdsState, deviceState: Int = 0) {
        portStates[adsPort] = PortStateEntry(adsState = state, deviceState = deviceState)
    }

    fun removePort(adsPort: Int) {
        portStates.remove(adsPort)
    }

    fun getPortState(adsPort: Int): AdsState =
        portStates[adsPort]?.adsState ?: AdsState.OFFLINE

    /**
     * Creates an [AdsConnectionConfig] pointing at this mock router's ephemeral TCP port.
     */
    fun toConnectionConfig(
        plcPort: Int = AdsConstants.AMSPORT_PLC_RUNTIME_1,
        loggerPort: Int = AdsConstants.AMSPORT_LOGGER,
    ): AdsConnectionConfig = AdsConnectionConfig(
        amsNetId = amsNetId,
        host = host,
        tcpPort = port,
        plcPort = plcPort,
        loggerPort = loggerPort,
        transportMode = AdsTransportMode.AMS_TCP,
    )

    /**
     * Pushes a real AMS `DEVICE_NOTIFICATION` (`CommandId = 8`) containing a standard TwinCAT Port-100
     * logger payload to all clients with an active notification subscription.
     *
     * @return number of active subscriptions notified.
     */
    fun emitAdsLog(
        severityMask: Int,
        senderPort: Int,
        senderName: String,
        message: String,
        utf16: Boolean = false,
        timestamp: Instant = Instant.now(),
    ): Int {
        val payload = AdsLoggerPacketDecoder.encodeLoggerPayload(
            msgCtrlMask = severityMask,
            senderPort = senderPort,
            senderName = senderName,
            message = message,
            utf16 = utf16,
        )
        return emitRawLoggerPayload(payload = payload, timestamp = timestamp)
    }

    /**
     * Pushes a raw logger sample blob over TCP as a real `DEVICE_NOTIFICATION` frame to all active subscriptions.
     */
    fun emitRawLoggerPayload(
        payload: ByteArray,
        timestamp: Instant = Instant.now(),
    ): Int {
        val fileTime = instantToFileTime(timestamp)
        var sentCount = 0
        for (sub in subscriptions.values) {
            val streamBytes = AmsPacketCodec.encodeNotificationStream(
                listOf(
                    AdsNotificationSample(
                        timestampFileTime = fileTime,
                        handle = sub.handle,
                        data = payload,
                    ),
                ),
            )
            if (sendNotificationPacket(sub, streamBytes)) {
                sentCount++
            }
        }
        return sentCount
    }

    /**
     * Pushes multiple log entries bundled inside a single `DEVICE_NOTIFICATION` `AdsNotificationStream` frame
     * to each active subscriber.
     */
    fun emitBatchAdsLogs(entries: List<MockAdsLogEntry>): Int {
        if (entries.isEmpty()) return 0
        var sentCount = 0
        for (sub in subscriptions.values) {
            val samples = entries.map { entry ->
                AdsNotificationSample(
                    timestampFileTime = instantToFileTime(entry.timestamp),
                    handle = sub.handle,
                    data = AdsLoggerPacketDecoder.encodeLoggerPayload(
                        msgCtrlMask = entry.severityMask,
                        senderPort = entry.senderPort,
                        senderName = entry.senderName,
                        message = entry.message,
                        utf16 = entry.utf16,
                    ),
                )
            }
            val streamBytes = AmsPacketCodec.encodeNotificationStream(samples)
            if (sendNotificationPacket(sub, streamBytes)) {
                sentCount++
            }
        }
        return sentCount
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            return
        }
        try {
            serverSocket.close()
        } catch (_: IOException) {
            // Ignore close failure.
        }
        val activeSessions = sessions.toList()
        sessions.clear()
        subscriptions.clear()
        for (session in activeSessions) {
            session.closeQuietly()
        }
        joinQuietly(acceptThread)
        for (session in activeSessions) {
            session.thread?.let { joinQuietly(it) }
        }
    }

    private fun acceptLoop() {
        while (running.get() && !serverSocket.isClosed) {
            val clientSocket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            try {
                clientSocket.tcpNoDelay = true
                val session = ClientSession(clientSocket, clientSocket.getOutputStream())
                sessions += session
                val clientThread = Thread(
                    { handleClient(session) },
                    "twincat-mock-ads-router-client-${clientSocket.port}",
                ).apply {
                    isDaemon = true
                }
                session.thread = clientThread
                clientThread.start()
            } catch (_: IOException) {
                try {
                    clientSocket.close()
                } catch (_: IOException) {
                    // Ignore secondary close error.
                }
            }
        }
    }

    private fun handleClient(session: ClientSession) {
        try {
            val input = session.socket.getInputStream()
            while (running.get() && !session.socket.isClosed) {
                val request = AmsPacketCodec.readPacket(input) ?: break
                handleRequest(session, request)
            }
        } catch (_: IOException) {
            // Normal disconnect or server shutdown.
        } catch (_: IllegalArgumentException) {
            // Malformed frame closes client connection.
        } finally {
            removeSubscriptionsFor(session)
            sessions.remove(session)
            session.closeQuietly()
        }
    }

    private fun handleRequest(session: ClientSession, request: AmsPacket) {
        val header = request.header
        when (header.commandId) {
            AmsCommandId.READ_STATE -> handleReadState(session, request)
            AmsCommandId.ADD_DEVICE_NOTIFICATION -> handleAddDeviceNotification(session, request)
            AmsCommandId.DELETE_DEVICE_NOTIFICATION -> handleDeleteDeviceNotification(session, request)
            else -> {
                val errorReply = buildReply(
                    request = request,
                    headerErrorCode = AdsErrorCode.INTERNAL,
                    payload = ByteArray(0),
                )
                session.sendPacket(errorReply)
            }
        }
    }

    private fun handleReadState(session: ClientSession, request: AmsPacket) {
        val entry = portStates[request.header.targetPort]
        val reply = if (entry == null || entry.adsState == AdsState.OFFLINE) {
            buildReply(
                request = request,
                headerErrorCode = AdsErrorCode.TARGET_PORT_NOT_FOUND,
                payload = AmsPacketCodec.encodeReadStateResponse(
                    ReadStateResponse(
                        resultCode = AdsErrorCode.TARGET_PORT_NOT_FOUND,
                        adsState = AdsState.INVALID.code,
                        deviceState = 0,
                    ),
                ),
            )
        } else {
            buildReply(
                request = request,
                headerErrorCode = AdsErrorCode.NO_ERROR,
                payload = AmsPacketCodec.encodeReadStateResponse(
                    ReadStateResponse(
                        resultCode = AdsErrorCode.NO_ERROR,
                        adsState = entry.adsState.code,
                        deviceState = entry.deviceState,
                    ),
                ),
            )
        }
        session.sendPacket(reply)
    }

    private fun handleAddDeviceNotification(session: ClientSession, request: AmsPacket) {
        val addRequest = AmsPacketCodec.decodeAddDeviceNotificationRequest(request.data)
        addRequests += addRequest
        val handle = handleGenerator.getAndIncrement()
        subscriptions[handle] = ClientSubscription(
            handle = handle,
            session = session,
            clientNetId = request.header.sourceNetId,
            clientPort = request.header.sourcePort,
            targetNetId = request.header.targetNetId,
            targetPort = request.header.targetPort,
            request = addRequest,
        )
        val reply = buildReply(
            request = request,
            headerErrorCode = AdsErrorCode.NO_ERROR,
            payload = AmsPacketCodec.encodeAddDeviceNotificationResponse(
                AddDeviceNotificationResponse(
                    resultCode = AdsErrorCode.NO_ERROR,
                    handle = handle,
                ),
            ),
        )
        session.sendPacket(reply)
    }

    private fun handleDeleteDeviceNotification(session: ClientSession, request: AmsPacket) {
        val deleteRequest = AmsPacketCodec.decodeDeleteDeviceNotificationRequest(request.data)
        deleteCounter.incrementAndGet()
        val removed = subscriptions.remove(deleteRequest.handle)
        val resultCode = if (removed != null) {
            AdsErrorCode.NO_ERROR
        } else {
            AdsErrorCode.DEVICE_NOTIFY_HANDLE_INVALID
        }
        val reply = buildReply(
            request = request,
            headerErrorCode = AdsErrorCode.NO_ERROR,
            payload = AmsPacketCodec.encodeDeleteDeviceNotificationResponse(
                DeleteDeviceNotificationResponse(resultCode = resultCode),
            ),
        )
        session.sendPacket(reply)
    }

    private fun sendNotificationPacket(sub: ClientSubscription, streamBytes: ByteArray): Boolean {
        val packet = AmsPacket.create(
            targetNetId = sub.clientNetId,
            targetPort = sub.clientPort,
            sourceNetId = routerNetId,
            sourcePort = sub.targetPort,
            commandId = AmsCommandId.DEVICE_NOTIFICATION,
            stateFlags = AmsStateFlags.REQUEST_ADS,
            errorCode = AdsErrorCode.NO_ERROR,
            invokeId = 0,
            data = streamBytes,
        )
        return try {
            sub.session.sendPacket(packet)
            true
        } catch (_: IOException) {
            subscriptions.remove(sub.handle)
            false
        }
    }

    private fun buildReply(request: AmsPacket, headerErrorCode: Int, payload: ByteArray): AmsPacket =
        AmsPacket.create(
            targetNetId = request.header.sourceNetId,
            targetPort = request.header.sourcePort,
            sourceNetId = request.header.targetNetId,
            sourcePort = request.header.targetPort,
            commandId = request.header.commandId,
            stateFlags = AmsStateFlags.RESPONSE_ADS,
            errorCode = headerErrorCode,
            invokeId = request.header.invokeId,
            data = payload,
        )

    private fun removeSubscriptionsFor(session: ClientSession) {
        val iterator = subscriptions.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.session === session) {
                iterator.remove()
            }
        }
    }

    private fun joinQuietly(thread: Thread) {
        if (thread === Thread.currentThread()) return
        thread.interrupt()
        try {
            thread.join(THREAD_JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val THREAD_JOIN_TIMEOUT_MS: Long = 1_500L
    }
}
