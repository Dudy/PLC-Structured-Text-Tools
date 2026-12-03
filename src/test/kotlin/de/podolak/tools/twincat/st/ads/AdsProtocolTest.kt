package de.podolak.tools.twincat.st.ads

import de.podolak.tools.twincat.st.ads.protocol.AddDeviceNotificationRequest
import de.podolak.tools.twincat.st.ads.protocol.AddDeviceNotificationResponse
import de.podolak.tools.twincat.st.ads.protocol.AdsErrorCode
import de.podolak.tools.twincat.st.ads.protocol.AdsLoggerPacketDecoder
import de.podolak.tools.twincat.st.ads.protocol.AdsNotificationSample
import de.podolak.tools.twincat.st.ads.protocol.AdsNotificationStream
import de.podolak.tools.twincat.st.ads.protocol.AdsStampHeader
import de.podolak.tools.twincat.st.ads.protocol.AdsTcpTransport
import de.podolak.tools.twincat.st.ads.protocol.AdsTransmissionMode
import de.podolak.tools.twincat.st.ads.protocol.AmsCommandId
import de.podolak.tools.twincat.st.ads.protocol.AmsHeader
import de.podolak.tools.twincat.st.ads.protocol.AmsNetId
import de.podolak.tools.twincat.st.ads.protocol.AmsPacket
import de.podolak.tools.twincat.st.ads.protocol.AmsPacketCodec
import de.podolak.tools.twincat.st.ads.protocol.AmsStateFlags
import de.podolak.tools.twincat.st.ads.protocol.AmsTcpHeader
import de.podolak.tools.twincat.st.ads.protocol.DeleteDeviceNotificationRequest
import de.podolak.tools.twincat.st.ads.protocol.DeleteDeviceNotificationResponse
import de.podolak.tools.twincat.st.ads.protocol.ReadStateRequest
import de.podolak.tools.twincat.st.ads.protocol.ReadStateResponse
import de.podolak.tools.twincat.st.ads.protocol.fileTimeToInstant
import de.podolak.tools.twincat.st.ads.protocol.instantToFileTime
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AdsProtocolTest {

    @Test
    fun `AmsNetId parses, formats, compares, and defends against invalid input`() {
        val local = AmsNetId.parse("127.0.0.1.1.1")
        assertEquals("127.0.0.1.1.1", local.toString())
        assertEquals(AmsNetId.LOCAL, local)
        assertArrayEquals(byteArrayOf(127, 0, 0, 1, 1, 1), local.bytes)

        // Unsigned high octets (> 127) must round-trip without sign extension bugs
        val remote = AmsNetId.parse("192.168.255.200.1.1")
        assertEquals("192.168.255.200.1.1", remote.toString())
        assertEquals(AmsNetId.of(192, 168, 255, 200, 1, 1), remote)
        assertEquals(remote.hashCode(), AmsNetId.parse(" 192.168.255.200.1.1 ").hashCode())
        assertNotEquals(local, remote)

        // Defensive copy: mutating returned array must not mutate AmsNetId
        val rawCopy = remote.bytes
        rawCopy[0] = 0
        assertEquals("192.168.255.200.1.1", remote.toString())

        val sourceArr = byteArrayOf(5, 80, 201.toByte(), 232.toByte(), 1, 1)
        val fromRaw = AmsNetId(sourceArr)
        sourceArr[0] = 99
        assertEquals("5.80.201.232.1.1", fromRaw.toString())

        assertThrows(IllegalArgumentException::class.java) { AmsNetId(byteArrayOf(1, 2, 3)) }
        assertThrows(IllegalArgumentException::class.java) { AmsNetId.parse("") }
        assertThrows(IllegalArgumentException::class.java) { AmsNetId.parse("127.0.0.1") }
        assertThrows(IllegalArgumentException::class.java) { AmsNetId.parse("127.0.0.1.1.1.1") }
        assertThrows(IllegalArgumentException::class.java) { AmsNetId.parse("256.0.0.1.1.1") }
        assertThrows(IllegalArgumentException::class.java) { AmsNetId.parse("-1.0.0.1.1.1") }
        assertThrows(IllegalArgumentException::class.java) { AmsNetId.parse("127.0.0.x.1.1") }
    }

    @Test
    fun `Windows FILETIME converts bidirectionally to Instant across epochs and 100ns precision`() {
        val windowsEpoch = Instant.parse("1601-01-01T00:00:00Z")
        assertEquals(windowsEpoch, fileTimeToInstant(0L))
        assertEquals(0L, instantToFileTime(windowsEpoch))

        val unixEpochTicks = 116_444_736_000_000_000L
        assertEquals(Instant.EPOCH, fileTimeToInstant(unixEpochTicks))
        assertEquals(unixEpochTicks, instantToFileTime(Instant.EPOCH))

        // 100ns before Unix epoch (tests floorDiv / floorMod with negative unixTicks)
        val beforeUnix = Instant.ofEpochSecond(-1L, 999_999_900L)
        assertEquals(beforeUnix, fileTimeToInstant(unixEpochTicks - 1L))
        assertEquals(unixEpochTicks - 1L, instantToFileTime(beforeUnix))

        // Known modern UTC instant: 2024-01-17T21:20:00Z
        val modernTicks = 133_500_000_000_000_000L
        val modernInstant = Instant.parse("2024-01-17T21:20:00Z")
        assertEquals(modernInstant, fileTimeToInstant(modernTicks))
        assertEquals(modernTicks, instantToFileTime(modernInstant))

        // Exact 100ns fractional precision round-trip
        val precise = Instant.parse("2026-11-30T18:27:23.789123400Z")
        val roundTripped = fileTimeToInstant(instantToFileTime(precise))
        assertEquals(precise, roundTripped)
        assertEquals(precise, AmsPacketCodec.fileTimeToInstant(AmsPacketCodec.instantToFileTime(precise)))
    }

    @Test
    fun `AmsPacketCodec encodes and decodes AmsTcpHeader, AmsHeader, and full frames in Little-Endian`() {
        val payload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        val packet = AmsPacket.create(
            targetNetId = AmsNetId.parse("5.80.201.232.1.1"),
            targetPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            sourceNetId = AmsNetId.LOCAL,
            sourcePort = 32905,
            commandId = AmsCommandId.READ_WRITE,
            stateFlags = AmsStateFlags.REQUEST_ADS,
            errorCode = AdsErrorCode.NO_ERROR,
            invokeId = 0x12345678,
            data = payload,
        )

        val wire = AmsPacketCodec.encodePacket(packet)
        assertEquals(AmsTcpHeader.BYTE_LENGTH + AmsHeader.BYTE_LENGTH + payload.size, wire.size)

        // Verify exact AMS/TCP header bytes (2B reserved = 0, 4B LE length = 32 + 5 = 37)
        val tcpHeader = AmsPacketCodec.decodeTcpHeader(wire)
        assertEquals(0, tcpHeader.reserved)
        assertEquals((AmsHeader.BYTE_LENGTH + payload.size).toLong(), tcpHeader.length)
        assertEquals(0x00, wire[0].toInt() and 0xFF)
        assertEquals(0x00, wire[1].toInt() and 0xFF)
        assertEquals(37, wire[2].toInt() and 0xFF)
        assertEquals(0x00, wire[3].toInt() and 0xFF)

        // Verify Little-Endian Target Port 851 = 0x0353 at offset 6 + 6 = 12
        assertEquals(0x53, wire[12].toInt() and 0xFF)
        assertEquals(0x03, wire[13].toInt() and 0xFF)

        // Verify Little-Endian CommandId (9) & StateFlags (0x0004) at offsets 22..25
        assertEquals(0x09, wire[22].toInt() and 0xFF)
        assertEquals(0x00, wire[23].toInt() and 0xFF)
        assertEquals(0x04, wire[24].toInt() and 0xFF)
        assertEquals(0x00, wire[25].toInt() and 0xFF)

        // Verify full round-trip
        val decoded = AmsPacketCodec.decodePacket(wire)
        assertEquals(packet, decoded)
        assertEquals(payload.size, decoded.header.dataLength)
        assertEquals(0x12345678, decoded.header.invokeId)
        assertTrue(AmsStateFlags.isAdsCommand(decoded.header.stateFlags))
        assertFalse(AmsStateFlags.isResponse(decoded.header.stateFlags))

        // Standalone header codec round-trip
        val tcpBytes = AmsPacketCodec.encodeTcpHeader(AmsTcpHeader(reserved = 0, length = 64L))
        assertEquals(AmsTcpHeader(0, 64L), AmsPacketCodec.decodeTcpHeader(tcpBytes))
        val amsBytes = AmsPacketCodec.encodeAmsHeader(packet.header)
        assertEquals(AmsHeader.BYTE_LENGTH, amsBytes.size)
        assertEquals(packet.header, AmsPacketCodec.decodeAmsHeader(amsBytes))
    }

    @Test
    fun `AmsPacketCodec round-trips ReadState, AddDeviceNotification, and DeleteDeviceNotification payloads`() {
        // READ_STATE
        val readStateReqBytes = AmsPacketCodec.encodeReadStateRequest(ReadStateRequest())
        assertEquals(0, readStateReqBytes.size)
        assertEquals(ReadStateRequest(), AmsPacketCodec.decodeReadStateRequest(readStateReqBytes))

        val readStateResp = ReadStateResponse(
            resultCode = AdsErrorCode.NO_ERROR,
            adsState = AdsState.RUN.code,
            deviceState = 0x0042,
        )
        val readStateRespBytes = AmsPacketCodec.encodeReadStateResponse(readStateResp)
        assertEquals(ReadStateResponse.BYTE_LENGTH, readStateRespBytes.size)
        val decodedReadState = AmsPacketCodec.decodeReadStateResponse(readStateRespBytes)
        assertEquals(readStateResp, decodedReadState)
        assertEquals(AdsState.RUN, decodedReadState.state)

        // ADD_DEVICE_NOTIFICATION (40 bytes including 16 trailing zero reserved bytes)
        val addReq = AddDeviceNotificationRequest(
            indexGroup = AdsConstants.LOGGER_INDEX_GROUP,
            indexOffset = AdsConstants.LOGGER_INDEX_OFFSET,
            length = 1024,
            transMode = AdsTransmissionMode.ADSTRANS_SERVERCYCLE,
            maxDelayMs = 100,
            cycleTimeMs = 0,
        )
        val addReqBytes = AmsPacketCodec.encodeAddDeviceNotificationRequest(addReq)
        assertEquals(40, addReqBytes.size)
        for (i in 24 until 40) {
            assertEquals(0.toByte(), addReqBytes[i], "Reserved byte at offset $i must be 0")
        }
        assertEquals(addReq, AmsPacketCodec.decodeAddDeviceNotificationRequest(addReqBytes))

        val addResp = AddDeviceNotificationResponse(resultCode = AdsErrorCode.NO_ERROR, handle = 42)
        val addRespBytes = AmsPacketCodec.encodeAddDeviceNotificationResponse(addResp)
        assertEquals(8, addRespBytes.size)
        assertEquals(addResp, AmsPacketCodec.decodeAddDeviceNotificationResponse(addRespBytes))

        // DELETE_DEVICE_NOTIFICATION
        val delReq = DeleteDeviceNotificationRequest(handle = 42)
        val delReqBytes = AmsPacketCodec.encodeDeleteDeviceNotificationRequest(delReq)
        assertEquals(4, delReqBytes.size)
        assertEquals(delReq, AmsPacketCodec.decodeDeleteDeviceNotificationRequest(delReqBytes))

        val delResp = DeleteDeviceNotificationResponse(resultCode = AdsErrorCode.NO_ERROR)
        val delRespBytes = AmsPacketCodec.encodeDeleteDeviceNotificationResponse(delResp)
        assertEquals(4, delRespBytes.size)
        assertEquals(delResp, AmsPacketCodec.decodeDeleteDeviceNotificationResponse(delRespBytes))
    }

    @Test
    fun `AmsPacketCodec round-trips multi-stamp multi-sample AdsNotificationStream and reads sequential frames`() {
        val ts1 = instantToFileTime(Instant.parse("2026-11-30T10:00:00.123456700Z"))
        val ts2 = instantToFileTime(Instant.parse("2026-11-30T10:00:01.500000000Z"))

        val s1 = AdsNotificationSample(ts1, handle = 1, data = byteArrayOf(1, 2, 3))
        val s2 = AdsNotificationSample(ts1, handle = 2, data = byteArrayOf(4, 5, 6, 7))
        val s3 = AdsNotificationSample(ts2, handle = 1, data = byteArrayOf(9, 10))

        val encodedStream = AmsPacketCodec.encodeNotificationStream(listOf(s1, s2, s3))
        val structured: AdsNotificationStream = AmsPacketCodec.decodeNotificationStreamStructured(encodedStream)

        assertEquals(2, structured.stamps.size)
        assertEquals(AdsStampHeader(ts1, listOf(s1, s2)), structured.stamps[0])
        assertEquals(AdsStampHeader(ts2, listOf(s3)), structured.stamps[1])

        val flat = AmsPacketCodec.decodeNotificationStream(encodedStream)
        assertEquals(listOf(s1, s2, s3), flat)

        // Empty notification stream safety
        assertTrue(AmsPacketCodec.decodeNotificationStream(ByteArray(0)).isEmpty())

        // Sequential framing via readPacket on a concatenated byte stream
        val p1 = AmsPacket.create(
            targetNetId = AmsNetId.LOCAL,
            targetPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            sourceNetId = AmsNetId.LOCAL,
            sourcePort = 32905,
            commandId = AmsCommandId.READ_STATE,
            stateFlags = AmsStateFlags.REQUEST_ADS,
            invokeId = 1,
        )
        val p2 = AmsPacket.create(
            targetNetId = AmsNetId.LOCAL,
            targetPort = 32905,
            sourceNetId = AmsNetId.LOCAL,
            sourcePort = AdsConstants.AMSPORT_LOGGER,
            commandId = AmsCommandId.DEVICE_NOTIFICATION,
            stateFlags = AmsStateFlags.REQUEST_ADS,
            invokeId = 0,
            data = encodedStream,
        )
        val combined = ByteArrayOutputStream().apply {
            write(AmsPacketCodec.encodePacket(p1))
            write(AmsPacketCodec.encodePacket(p2))
        }.toByteArray()

        val input = ByteArrayInputStream(combined)
        assertEquals(p1, AmsPacketCodec.readPacket(input))
        assertEquals(p2, AmsPacketCodec.readPacket(input))
        assertNull(AmsPacketCodec.readPacket(input))
    }

    @Test
    fun `AdsLoggerPacketDecoder round-trips ANSI CP1252 messages with severities, umlauts, and special characters`() {
        val ts = Instant.parse("2026-11-30T12:00:00Z")
        val cases = listOf(
            Triple(
                AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
                AdsLogSeverity.HINT,
                "ADSLOGSTR: Prüfstand gestartet — Öltemperatur 24,5 °C (ÄÖÜäöüß)",
            ),
            Triple(
                AdsConstants.ADSLOG_MSGTYPE_WARN or AdsConstants.ADSLOG_MSGTYPE_LOG,
                AdsLogSeverity.WARN,
                "ADSLOGDINT: Drehzahl-Grenzwert überschritten: n = -42000 [1/min], Kosten 10€",
            ),
            Triple(
                AdsConstants.ADSLOG_MSGTYPE_ERROR or AdsConstants.ADSLOG_MSGTYPE_MSGBOX or AdsConstants.ADSLOG_MSGTYPE_STRING,
                AdsLogSeverity.ERROR,
                "ADSLOGLREAL: Not-Halt ausgelöst! Druck = 123.456789 bar (±0.5 %)",
            ),
            Triple(
                AdsConstants.ADSLOG_MSGTYPE_LOG or AdsConstants.ADSLOG_MSGTYPE_STRING,
                AdsLogSeverity.LOG,
                "Zykluszeit stabil: 1.00 ms [§12 / µs-Modus]",
            ),
        )

        for ((mask, expectedSeverity, text) in cases) {
            val raw = AdsLoggerPacketDecoder.encodeLoggerPayload(
                msgCtrlMask = mask,
                senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                senderName = "PlcTask",
                message = text,
                utf16 = false,
            )
            val decoded = AdsLoggerPacketDecoder.decodeSamplePayload(raw, timestamp = ts, includeRawHex = true)
            assertEquals(ts, decoded.timestamp)
            assertEquals(expectedSeverity, decoded.severity)
            assertEquals(mask, decoded.msgCtrlMask)
            assertEquals(AdsConstants.AMSPORT_PLC_RUNTIME_1, decoded.senderPort)
            assertEquals("PlcTask", decoded.senderName)
            assertEquals(text, decoded.message)
            assertNotNull(decoded.rawHex)
            assertEquals(raw.size * 2, decoded.rawHex!!.length)
        }
    }

    @Test
    fun `AdsLoggerPacketDecoder auto-detects and round-trips UTF-16LE messages with umlauts and special characters`() {
        val ts = Instant.parse("2026-11-30T13:15:30.250Z")
        val messages = listOf(
            "TwinCAT 3.1 Build 4026: Förderband Störung — ÄÖÜäöüß 85°C (10€)",
            "Axis_01 [ERROR]: Zielposition = 1234.56 mm, Winkel = 90°",
            "OK",
            "Ω",
        )

        for (text in messages) {
            val mask = AdsConstants.ADSLOG_MSGTYPE_ERROR or AdsConstants.ADSLOG_MSGTYPE_STRING
            val raw = AdsLoggerPacketDecoder.encodeLoggerPayload(
                msgCtrlMask = mask,
                senderPort = AdsConstants.AMSPORT_SYSTEM_SERVICE,
                senderName = "TwinCAT System",
                message = text,
                utf16 = true,
            )
            val decoded = AdsLoggerPacketDecoder.decodeSamplePayload(raw, timestamp = ts)
            assertEquals(ts, decoded.timestamp)
            assertEquals(AdsLogSeverity.ERROR, decoded.severity)
            assertEquals(AdsConstants.AMSPORT_SYSTEM_SERVICE, decoded.senderPort)
            assertEquals("TwinCAT System", decoded.senderName)
            assertEquals(text, decoded.message)
        }

        // Also verify explicit UTF-16LE BOM handling
        val bomText = "BOM-Nachricht: Prüfwert 42°C"
        val bomBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            bomText.toByteArray(Charsets.UTF_16LE) +
            byteArrayOf(0x00, 0x00)
        val rawWithBom = ByteBuffer.allocate(28 + bomBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(AdsConstants.ADSLOG_MSGTYPE_HINT)
            putInt(851)
            put("PlcTask".toByteArray(AdsLoggerPacketDecoder.WINDOWS_1252))
            position(24)
            putInt(bomBytes.size)
            put(bomBytes)
        }.array()
        val decodedBom = AdsLoggerPacketDecoder.decodeSamplePayload(rawWithBom, timestamp = ts)
        assertEquals(AdsLogSeverity.HINT, decodedBom.severity)
        assertEquals("PlcTask", decodedBom.senderName)
        assertEquals(bomText, decodedBom.message)
    }

    @Test
    fun `AdsLoggerPacketDecoder handles empty sender, long sender, compact 16-byte variants, and short buffers`() {
        val ts = Instant.parse("2026-11-30T14:00:00Z")

        // Empty sender & empty message
        val emptyPayload = AdsLoggerPacketDecoder.encodeLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_LOG,
            senderPort = 851,
            senderName = "",
            message = "",
        )
        val decodedEmpty = AdsLoggerPacketDecoder.decodeSamplePayload(emptyPayload, ts)
        assertEquals("", decodedEmpty.senderName)
        assertEquals("", decodedEmpty.message)
        assertEquals(AdsLogSeverity.LOG, decodedEmpty.severity)

        // Long sender (> 15 chars) safely truncated without overflowing header
        val longSenderPayload = AdsLoggerPacketDecoder.encodeLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_WARN,
            senderPort = 851,
            senderName = "VeryLongPlcTaskRuntimeName12345",
            message = "Message stays intact",
        )
        val decodedLong = AdsLoggerPacketDecoder.decodeSamplePayload(longSenderPayload, ts)
        assertEquals("VeryLongPlcTask", decodedLong.senderName)
        assertEquals("Message stays intact", decodedLong.message)

        // Compact 16-byte header variant (4x DWORD + null-terminated ANSI text, with length field)
        val compactAnsiWithLen = AdsLoggerPacketDecoder.encodeCompactLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_WARN or AdsConstants.ADSLOG_MSGTYPE_STRING,
            senderPort = 851,
            message = "TwinCAT 4024 Kompakt-Warnung: Lüfterdrehzahl niedrig (35°C)",
            reservedDword = 0,
            includeLengthInHeader = true,
            utf16 = false,
        )
        val decodedCompactAnsi = AdsLoggerPacketDecoder.decodeSamplePayload(compactAnsiWithLen, ts)
        assertEquals(AdsLogSeverity.WARN, decodedCompactAnsi.severity)
        assertEquals(851, decodedCompactAnsi.senderPort)
        assertEquals("TwinCAT 4024 Kompakt-Warnung: Lüfterdrehzahl niedrig (35°C)", decodedCompactAnsi.message)

        // Compact 16-byte header variant WITHOUT length field (dword3 = 0) and short message (< 28 total bytes)
        val compactShort = AdsLoggerPacketDecoder.encodeCompactLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_HINT,
            senderPort = 350,
            message = "Boot OK",
            reservedDword = 0,
            includeLengthInHeader = false,
            utf16 = false,
        )
        assertTrue(compactShort.size < AdsLoggerPacketDecoder.STANDARD_HEADER_SIZE)
        val decodedCompactShort = AdsLoggerPacketDecoder.decodeSamplePayload(compactShort, ts)
        assertEquals(AdsLogSeverity.HINT, decodedCompactShort.severity)
        assertEquals(350, decodedCompactShort.senderPort)
        assertEquals("Boot OK", decodedCompactShort.message)

        // Compact 16-byte header variant with UTF-16LE message
        val compactUtf16 = AdsLoggerPacketDecoder.encodeCompactLoggerPayload(
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_ERROR,
            senderPort = 10000,
            message = "Systemfehler: Überstrom Achse 2 (ÄÖÜäöüß)",
            reservedDword = 0,
            includeLengthInHeader = true,
            utf16 = true,
        )
        val decodedCompactUtf16 = AdsLoggerPacketDecoder.decodeSamplePayload(compactUtf16, ts)
        assertEquals(AdsLogSeverity.ERROR, decodedCompactUtf16.severity)
        assertEquals(10000, decodedCompactUtf16.senderPort)
        assertEquals("Systemfehler: Überstrom Achse 2 (ÄÖÜäöüß)", decodedCompactUtf16.message)

        // Truncated / malformed short buffer (< 8 bytes) never crashes
        val tinyDecoded = AdsLoggerPacketDecoder.decodeSamplePayload(byteArrayOf(0x41, 0x42, 0x43), ts)
        assertEquals(AdsLogSeverity.UNKNOWN, tinyDecoded.severity)
        assertEquals("ABC", tinyDecoded.message)
        assertEquals("414243", tinyDecoded.rawHex)
    }

    @Test
    fun `AdsLoggerPacketDecoder decodes complete AdsNotificationStream with multiple logger samples`() {
        val t1 = Instant.parse("2026-11-30T15:00:00.100Z")
        val t2 = Instant.parse("2026-11-30T15:00:02.200Z")

        val sample1 = AdsNotificationSample(
            timestampFileTime = instantToFileTime(t1),
            handle = 7,
            data = AdsLoggerPacketDecoder.encodeLoggerPayload(
                msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
                senderPort = 851,
                senderName = "PlcTask",
                message = "Step 1 complete",
            ),
        )
        val emptyMarker = AdsNotificationSample(
            timestampFileTime = instantToFileTime(t1),
            handle = 7,
            data = ByteArray(0),
        )
        val sample2 = AdsNotificationSample(
            timestampFileTime = instantToFileTime(t2),
            handle = 7,
            data = AdsLoggerPacketDecoder.encodeLoggerPayload(
                msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_ERROR or AdsConstants.ADSLOG_MSGTYPE_LOG,
                senderPort = 851,
                senderName = "SafetyTask",
                message = "Not-Aus aktiv!",
                utf16 = true,
            ),
        )

        val streamBytes = AmsPacketCodec.encodeNotificationStream(listOf(sample1, emptyMarker, sample2))
        val decoded = AdsLoggerPacketDecoder.decodeNotificationStream(streamBytes)

        assertEquals(2, decoded.size)
        assertEquals(t1, decoded[0].timestamp)
        assertEquals(AdsLogSeverity.HINT, decoded[0].severity)
        assertEquals("PlcTask", decoded[0].senderName)
        assertEquals("Step 1 complete", decoded[0].message)

        assertEquals(t2, decoded[1].timestamp)
        assertEquals(AdsLogSeverity.ERROR, decoded[1].severity)
        assertEquals("SafetyTask", decoded[1].senderName)
        assertEquals("Not-Aus aktiv!", decoded[1].message)
    }

    @Test
    fun `AdsTcpTransport connects to MockAdsRouterServer and reads port states dynamically`() {
        MockAdsRouterServer().use { server ->
            val transport = AdsTcpTransport(connectTimeoutMs = 3_000, requestTimeoutMs = 3_000)
            assertFalse(transport.isConnected())
            assertEquals("AMS/TCP", transport.name)

            transport.use { client ->
                client.connect(server.toConnectionConfig())
                assertTrue(client.isConnected())

                assertEquals(AdsState.RUN, client.readState(server.amsNetId, AdsConstants.AMSPORT_PLC_RUNTIME_1))
                assertEquals(AdsState.RUN, client.readState(server.amsNetId, AdsConstants.AMSPORT_SYSTEM_SERVICE))
                assertEquals(AdsState.OFFLINE, client.readState(server.amsNetId, 852))

                server.setPortState(AdsConstants.AMSPORT_PLC_RUNTIME_1, AdsState.STOP)
                assertEquals(AdsState.STOP, client.readState(server.amsNetId, AdsConstants.AMSPORT_PLC_RUNTIME_1))

                server.setPortState(AdsConstants.AMSPORT_SYSTEM_SERVICE, AdsState.CONFIG)
                assertEquals(AdsState.CONFIG, client.readState(server.amsNetId, AdsConstants.AMSPORT_SYSTEM_SERVICE))
            }

            assertFalse(transport.isConnected())
        }
    }

    @Test
    fun `AdsTcpTransport receives live ANSI, UTF-16LE, batched, and compact ADSLOG events and unsubscribes cleanly`() {
        MockAdsRouterServer().use { server ->
            AdsTcpTransport(connectTimeoutMs = 3_000, requestTimeoutMs = 3_000).use { transport ->
                transport.connect(server.toConnectionConfig())

                val received = CopyOnWriteArrayList<AdsLogMessage>()
                val liveLatch = CountDownLatch(6)

                val subscription = transport.subscribeLogger { msg ->
                    received += msg
                    liveLatch.countDown()
                }

                // Verify ADD_DEVICE_NOTIFICATION parameters sent over the wire
                val addRequests = server.recordedAddNotificationRequests()
                assertEquals(1, addRequests.size)
                val addReq = addRequests.single()
                assertEquals(AdsConstants.LOGGER_INDEX_GROUP, addReq.indexGroup)
                assertEquals(AdsConstants.LOGGER_INDEX_OFFSET, addReq.indexOffset)
                assertEquals(1024, addReq.length)
                assertEquals(AdsTransmissionMode.ADSTRANS_SERVERCYCLE, addReq.transMode)
                assertEquals(0, addReq.cycleTimeMs)
                assertEquals(1, server.activeNotificationCount)

                val t1 = Instant.parse("2026-11-30T18:00:01.000Z")
                val t2 = Instant.parse("2026-11-30T18:00:02.500Z")
                val t3 = Instant.parse("2026-11-30T18:00:03.750Z")
                val t4 = Instant.parse("2026-11-30T18:00:04.000Z")

                // 1. ANSI HINT (ADSLOGSTR)
                assertEquals(
                    1,
                    server.emitAdsLog(
                        severityMask = AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
                        senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                        senderName = "PlcTask",
                        message = "Förderband gestartet (Takt 1)",
                        utf16 = false,
                        timestamp = t1,
                    ),
                )

                // 2. UTF-16LE WARN (ADSLOGDINT)
                assertEquals(
                    1,
                    server.emitAdsLog(
                        severityMask = AdsConstants.ADSLOG_MSGTYPE_WARN or AdsConstants.ADSLOG_MSGTYPE_LOG,
                        senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                        senderName = "PlcTask",
                        message = "Überlast-Zähler = 17 (Prüfung erforderlich)",
                        utf16 = true,
                        timestamp = t2,
                    ),
                )

                // 3. ANSI ERROR (ADSLOGLREAL)
                assertEquals(
                    1,
                    server.emitAdsLog(
                        severityMask = AdsConstants.ADSLOG_MSGTYPE_ERROR or AdsConstants.ADSLOG_MSGTYPE_MSGBOX,
                        senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                        senderName = "MotionTask",
                        message = "Temperatur 92.4°C > Grenzwert 85.0°C!",
                        utf16 = false,
                        timestamp = t3,
                    ),
                )

                // 4 & 5. Multi-sample batched DEVICE_NOTIFICATION frame
                assertEquals(
                    1,
                    server.emitBatchAdsLogs(
                        listOf(
                            MockAdsLogEntry(
                                severityMask = AdsConstants.ADSLOG_MSGTYPE_LOG,
                                senderPort = 851,
                                senderName = "PlcTask",
                                message = "Batch entry 1",
                                timestamp = t4,
                            ),
                            MockAdsLogEntry(
                                severityMask = AdsConstants.ADSLOG_MSGTYPE_HINT,
                                senderPort = 851,
                                senderName = "PlcTask",
                                message = "Batch entry 2 (UTF-16: ÄÖÜ)",
                                utf16 = true,
                                timestamp = t4,
                            ),
                        ),
                    ),
                )

                // 6. Compact 16-byte header TwinCAT variant pushed over TCP
                val compactBlob = AdsLoggerPacketDecoder.encodeCompactLoggerPayload(
                    msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_WARN,
                    senderPort = 851,
                    message = "Kompakt-Format Live-Event",
                )
                assertEquals(1, server.emitRawLoggerPayload(compactBlob, timestamp = t4))

                assertTrue(liveLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for all 6 live ADS log events")
                assertEquals(6, received.size)

                assertEquals(AdsLogSeverity.HINT, received[0].severity)
                assertEquals("PlcTask", received[0].senderName)
                assertEquals("Förderband gestartet (Takt 1)", received[0].message)
                assertEquals(t1, received[0].timestamp)

                assertEquals(AdsLogSeverity.WARN, received[1].severity)
                assertEquals("Überlast-Zähler = 17 (Prüfung erforderlich)", received[1].message)
                assertEquals(t2, received[1].timestamp)

                assertEquals(AdsLogSeverity.ERROR, received[2].severity)
                assertEquals("MotionTask", received[2].senderName)
                assertEquals("Temperatur 92.4°C > Grenzwert 85.0°C!", received[2].message)
                assertEquals(t3, received[2].timestamp)

                assertEquals("Batch entry 1", received[3].message)
                assertEquals("Batch entry 2 (UTF-16: ÄÖÜ)", received[4].message)
                assertEquals(AdsLogSeverity.WARN, received[5].severity)
                assertEquals("Kompakt-Format Live-Event", received[5].message)

                // Unsubscribe sends DELETE_DEVICE_NOTIFICATION and stops delivery
                subscription.close()
                subscription.close() // idempotent

                assertEquals(0, server.activeNotificationCount)
                assertEquals(1, server.deleteNotificationCount)

                val emittedAfterUnsubscribe = server.emitAdsLog(
                    severityMask = AdsConstants.ADSLOG_MSGTYPE_ERROR,
                    senderPort = 851,
                    senderName = "PlcTask",
                    message = "Must not be delivered",
                )
                assertEquals(0, emittedAfterUnsubscribe)
                assertEquals(6, received.size)
            }
        }
    }

    @Test
    fun `AdsTcpTransport disconnect deletes active notifications and supports clean shutdown`() {
        MockAdsRouterServer().use { server ->
            val transport = AdsTcpTransport(connectTimeoutMs = 3_000, requestTimeoutMs = 3_000)
            transport.connect(server.toConnectionConfig())

            transport.subscribeLogger { }
            assertEquals(1, server.activeNotificationCount)

            // Disconnect without closing subscription first must send DELETE_DEVICE_NOTIFICATION
            transport.disconnect()
            assertFalse(transport.isConnected())
            assertEquals(0, server.activeNotificationCount)
            assertEquals(1, server.deleteNotificationCount)

            // Subsequent RPCs fail cleanly with IllegalStateException
            assertThrows(IllegalStateException::class.java) {
                transport.readState(server.amsNetId, AdsConstants.AMSPORT_PLC_RUNTIME_1)
            }

            // Calling disconnect again is safe and idempotent
            transport.disconnect()
        }
    }

    @Test
    fun `AdsTcpTransport handles concurrent readState requests while streaming live logger notifications`() {
        MockAdsRouterServer().use { server ->
            AdsTcpTransport(connectTimeoutMs = 3_000, requestTimeoutMs = 5_000).use { transport ->
                transport.connect(server.toConnectionConfig())

                val totalLogEvents = 25
                val logLatch = CountDownLatch(totalLogEvents)
                val receivedMessages = CopyOnWriteArrayList<AdsLogMessage>()
                val subscription = transport.subscribeLogger { msg ->
                    receivedMessages += msg
                    logLatch.countDown()
                }

                val executor = Executors.newFixedThreadPool(4)
                try {
                    val workerCount = 4
                    val readsPerWorker = 15
                    val futures = (0 until workerCount).map { workerIdx ->
                        executor.submit<List<AdsState>> {
                            val states = mutableListOf<AdsState>()
                            repeat(readsPerWorker) { iteration ->
                                val port = if ((workerIdx + iteration) % 2 == 0) {
                                    AdsConstants.AMSPORT_PLC_RUNTIME_1
                                } else {
                                    AdsConstants.AMSPORT_SYSTEM_SERVICE
                                }
                                states += transport.readState(server.amsNetId, port)
                            }
                            states
                        }
                    }

                    // Emit live log events concurrently with multi-threaded readState traffic
                    for (i in 1..totalLogEvents) {
                        server.emitAdsLog(
                            severityMask = AdsConstants.ADSLOG_MSGTYPE_LOG or AdsConstants.ADSLOG_MSGTYPE_STRING,
                            senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                            senderName = "PlcTask",
                            message = "Concurrent log #$i",
                        )
                    }

                    for (future in futures) {
                        val states = future.get(5, TimeUnit.SECONDS)
                        assertEquals(readsPerWorker, states.size)
                        assertTrue(states.all { it == AdsState.RUN })
                    }

                    assertTrue(logLatch.await(5, TimeUnit.SECONDS), "Timed out receiving concurrent log stream")
                    assertEquals(totalLogEvents, receivedMessages.size)
                } finally {
                    subscription.close()
                    executor.shutdownNow()
                }
            }
        }
    }
}
