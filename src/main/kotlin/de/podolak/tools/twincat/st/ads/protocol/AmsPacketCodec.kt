package de.podolak.tools.twincat.st.ads.protocol

import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsState
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant

private const val WINDOWS_TO_UNIX_EPOCH_SECONDS: Long = 11_644_473_600L
private const val TICKS_PER_SECOND: Long = 10_000_000L
private const val NANOS_PER_TICK: Long = 100L
private const val WINDOWS_TO_UNIX_EPOCH_TICKS: Long = WINDOWS_TO_UNIX_EPOCH_SECONDS * TICKS_PER_SECOND

/**
 * Converts a Windows `FILETIME` value (100-nanosecond ticks since `1601-01-01T00:00:00Z`)
 * into a UTC [Instant].
 */
fun fileTimeToInstant(fileTime: Long): Instant {
    val unixTicks = fileTime - WINDOWS_TO_UNIX_EPOCH_TICKS
    val epochSeconds = Math.floorDiv(unixTicks, TICKS_PER_SECOND)
    val remainingTicks = Math.floorMod(unixTicks, TICKS_PER_SECOND)
    return Instant.ofEpochSecond(epochSeconds, remainingTicks * NANOS_PER_TICK)
}

/**
 * Converts a UTC [Instant] into a Windows `FILETIME` value (100-nanosecond ticks since
 * `1601-01-01T00:00:00Z`), truncating sub-100ns precision.
 */
fun instantToFileTime(instant: Instant): Long {
    val secondsSinceWindowsEpoch = Math.addExact(instant.epochSecond, WINDOWS_TO_UNIX_EPOCH_SECONDS)
    val ticksFromSeconds = Math.multiplyExact(secondsSinceWindowsEpoch, TICKS_PER_SECOND)
    val ticksFromNanos = (instant.nano / NANOS_PER_TICK).toLong()
    return Math.addExact(ticksFromSeconds, ticksFromNanos)
}

/**
 * Exception indicating an ADS protocol or device-level error code returned by the remote router or device.
 */
class AdsProtocolException(
    val errorCode: Int,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Beckhoff AMS/ADS Command IDs (`0..9`).
 */
object AmsCommandId {
    const val INVALID: Int = 0
    const val READ_DEVICE_INFO: Int = 1
    const val READ: Int = 2
    const val WRITE: Int = 3
    const val READ_STATE: Int = 4
    const val WRITE_CONTROL: Int = 5
    const val ADD_DEVICE_NOTIFICATION: Int = 6
    const val DELETE_DEVICE_NOTIFICATION: Int = 7
    const val DEVICE_NOTIFICATION: Int = 8
    const val READ_WRITE: Int = 9
}

/**
 * Beckhoff AMS header state flag bitmasks.
 */
object AmsStateFlags {
    const val RESPONSE: Int = 0x0001
    const val NO_RETURN: Int = 0x0002
    const val ADS_COMMAND: Int = 0x0004
    const val SYS_COMMAND: Int = 0x0008
    const val HIGH_PRIORITY: Int = 0x0010
    const val TIMESTAMP_ADDED: Int = 0x0020
    const val UDP_COMMAND: Int = 0x0040
    const val INIT_COMMAND: Int = 0x0080
    const val BROADCAST: Int = 0x8000

    /** Standard ADS request flag mask (`ADS_COMMAND`). */
    const val REQUEST_ADS: Int = ADS_COMMAND

    /** Standard ADS response flag mask (`ADS_COMMAND | RESPONSE`). */
    const val RESPONSE_ADS: Int = ADS_COMMAND or RESPONSE

    fun isResponse(flags: Int): Boolean = (flags and RESPONSE) != 0

    fun isAdsCommand(flags: Int): Boolean = (flags and ADS_COMMAND) != 0
}

/**
 * Beckhoff ADS device notification transmission modes (`ADSTRANSMODE`).
 */
object AdsTransmissionMode {
    const val NO_TRANS: Int = 0
    const val CLIENT_CYCLE: Int = 1
    const val CLIENT_ON_CHANGE: Int = 2
    const val SERVER_CYCLE: Int = 3
    const val SERVER_ON_CHANGE: Int = 4

    const val ADSTRANS_SERVERCYCLE: Int = SERVER_CYCLE
    const val ADSTRANS_SERVERONCHA: Int = SERVER_ON_CHANGE
}

/**
 * Common Beckhoff ADS return / error codes.
 */
object AdsErrorCode {
    const val NO_ERROR: Int = 0x0000
    const val INTERNAL: Int = 0x0001
    const val TARGET_PORT_NOT_FOUND: Int = 0x0006
    const val TARGET_MACHINE_NOT_FOUND: Int = 0x0007
    const val INVALID_INDEX_GROUP: Int = 0x0702
    const val INVALID_INDEX_OFFSET: Int = 0x0703
    const val INVALID_SIZE: Int = 0x0705
    const val DEVICE_NOTIFY_HANDLE_INVALID: Int = 0x0715
    const val DEVICE_TIMEOUT: Int = 0x0745
    const val CLIENT_PORT_NOT_OPEN: Int = 0x0748
}

/**
 * Six-byte Beckhoff AMS NetId (e.g. `127.0.0.1.1.1`).
 */
class AmsNetId(bytes: ByteArray) {
    private val rawBytes: ByteArray

    init {
        require(bytes.size == BYTE_LENGTH) {
            "AmsNetId requires exactly $BYTE_LENGTH bytes, got ${bytes.size}"
        }
        rawBytes = bytes.copyOf()
    }

    /** Defensive copy of the 6 raw NetId octets. */
    val bytes: ByteArray
        get() = rawBytes.copyOf()

    internal fun writeTo(buffer: ByteBuffer) {
        buffer.put(rawBytes)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is AmsNetId && rawBytes.contentEquals(other.rawBytes))

    override fun hashCode(): Int = rawBytes.contentHashCode()

    override fun toString(): String =
        rawBytes.joinToString(".") { (it.toInt() and 0xFF).toString() }

    companion object {
        const val BYTE_LENGTH: Int = 6

        val LOCAL: AmsNetId = parse(AdsConstants.LOCAL_AMS_NET_ID)

        /**
         * Parses a dotted 6-octet AMS NetId string such as `"127.0.0.1.1.1"`.
         */
        fun parse(text: String): AmsNetId {
            val trimmed = text.trim()
            val parts = trimmed.split('.')
            require(parts.size == BYTE_LENGTH) {
                "Invalid AmsNetId '$text': expected $BYTE_LENGTH dot-separated octets"
            }
            val octets = ByteArray(BYTE_LENGTH)
            for (i in 0 until BYTE_LENGTH) {
                val value = parts[i].toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid AmsNetId '$text': octet '${parts[i]}' is not a number")
                require(value in 0..255) {
                    "Invalid AmsNetId '$text': octet $value out of range 0..255"
                }
                octets[i] = value.toByte()
            }
            return AmsNetId(octets)
        }

        /**
         * Constructs an [AmsNetId] from six unsigned octet values (`0..255`).
         */
        fun of(b0: Int, b1: Int, b2: Int, b3: Int, b4: Int, b5: Int): AmsNetId {
            val values = intArrayOf(b0, b1, b2, b3, b4, b5)
            val octets = ByteArray(BYTE_LENGTH)
            for (i in values.indices) {
                require(values[i] in 0..255) { "AmsNetId octet ${values[i]} out of range 0..255" }
                octets[i] = values[i].toByte()
            }
            return AmsNetId(octets)
        }
    }
}

/**
 * Six-byte AMS/TCP framing header preceding every AMS header on TCP port 48898.
 *
 * [length] is the unsigned 32-bit byte count of the AMS Header (32 bytes) plus enclosed ADS data.
 */
data class AmsTcpHeader(
    val reserved: Int = 0,
    val length: Long,
) {
    init {
        require(reserved in 0..0xFFFF) { "AMS/TCP reserved field out of uint16 range: $reserved" }
        require(length in 0L..0xFFFF_FFFFL) { "AMS/TCP length out of uint32 range: $length" }
    }

    companion object {
        const val BYTE_LENGTH: Int = 6
    }
}

/**
 * 32-byte Beckhoff AMS header.
 */
data class AmsHeader(
    val targetNetId: AmsNetId,
    val targetPort: Int,
    val sourceNetId: AmsNetId,
    val sourcePort: Int,
    val commandId: Int,
    val stateFlags: Int,
    val dataLength: Int,
    val errorCode: Int = AdsErrorCode.NO_ERROR,
    val invokeId: Int = 0,
) {
    init {
        require(targetPort in 0..0xFFFF) { "Target port out of uint16 range: $targetPort" }
        require(sourcePort in 0..0xFFFF) { "Source port out of uint16 range: $sourcePort" }
        require(commandId in 0..0xFFFF) { "Command ID out of uint16 range: $commandId" }
        require(stateFlags in 0..0xFFFF) { "State flags out of uint16 range: $stateFlags" }
        require(dataLength >= 0) { "Data length must be non-negative: $dataLength" }
    }

    companion object {
        const val BYTE_LENGTH: Int = 32
    }
}

/**
 * Complete AMS packet consisting of the 32-byte [AmsHeader] and its ADS command payload [data].
 */
data class AmsPacket(
    val header: AmsHeader,
    val data: ByteArray = ByteArray(0),
) {
    init {
        require(header.dataLength == data.size) {
            "AmsHeader.dataLength (${header.dataLength}) does not match payload size (${data.size})"
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is AmsPacket && header == other.header && data.contentEquals(other.data))

    override fun hashCode(): Int = 31 * header.hashCode() + data.contentHashCode()

    override fun toString(): String = "AmsPacket(header=$header, dataSize=${data.size})"

    companion object {
        /**
         * Builds an [AmsPacket] with [AmsHeader.dataLength] automatically set to [data] size.
         */
        fun create(
            targetNetId: AmsNetId,
            targetPort: Int,
            sourceNetId: AmsNetId,
            sourcePort: Int,
            commandId: Int,
            stateFlags: Int,
            errorCode: Int = AdsErrorCode.NO_ERROR,
            invokeId: Int = 0,
            data: ByteArray = ByteArray(0),
        ): AmsPacket = AmsPacket(
            header = AmsHeader(
                targetNetId = targetNetId,
                targetPort = targetPort,
                sourceNetId = sourceNetId,
                sourcePort = sourcePort,
                commandId = commandId,
                stateFlags = stateFlags,
                dataLength = data.size,
                errorCode = errorCode,
                invokeId = invokeId,
            ),
            data = data,
        )
    }
}

/**
 * Payload of an ADS `READ_STATE` request (empty, 0 bytes).
 */
class ReadStateRequest {
    override fun equals(other: Any?): Boolean = other is ReadStateRequest

    override fun hashCode(): Int = 0

    override fun toString(): String = "ReadStateRequest()"
}

/**
 * Payload of an ADS `READ_STATE` response (8 bytes).
 */
data class ReadStateResponse(
    val resultCode: Int,
    val adsState: Int,
    val deviceState: Int,
) {
    val state: AdsState
        get() = AdsState.fromCode(adsState)

    companion object {
        const val BYTE_LENGTH: Int = 8
    }
}

/**
 * Payload of an ADS `ADD_DEVICE_NOTIFICATION` request (40 bytes: 6 × UInt32 + 16 reserved zero bytes).
 */
data class AddDeviceNotificationRequest(
    val indexGroup: Long,
    val indexOffset: Long,
    val length: Int,
    val transMode: Int,
    val maxDelayMs: Int = 0,
    val cycleTimeMs: Int = 0,
) {
    init {
        require(indexGroup in 0L..0xFFFF_FFFFL) { "indexGroup out of uint32 range: $indexGroup" }
        require(indexOffset in 0L..0xFFFF_FFFFL) { "indexOffset out of uint32 range: $indexOffset" }
        require(length >= 0) { "length must be non-negative: $length" }
        require(transMode >= 0) { "transMode must be non-negative: $transMode" }
        require(maxDelayMs >= 0) { "maxDelayMs must be non-negative: $maxDelayMs" }
        require(cycleTimeMs >= 0) { "cycleTimeMs must be non-negative: $cycleTimeMs" }
    }

    companion object {
        const val BYTE_LENGTH: Int = 40
        const val RESERVED_BYTES: Int = 16
    }
}

/**
 * Payload of an ADS `ADD_DEVICE_NOTIFICATION` response (8 bytes).
 */
data class AddDeviceNotificationResponse(
    val resultCode: Int,
    val handle: Int,
) {
    companion object {
        const val BYTE_LENGTH: Int = 8
    }
}

/**
 * Payload of an ADS `DELETE_DEVICE_NOTIFICATION` request (4 bytes).
 */
data class DeleteDeviceNotificationRequest(
    val handle: Int,
) {
    companion object {
        const val BYTE_LENGTH: Int = 4
    }
}

/**
 * Payload of an ADS `DELETE_DEVICE_NOTIFICATION` response (4 bytes).
 */
data class DeleteDeviceNotificationResponse(
    val resultCode: Int,
) {
    companion object {
        const val BYTE_LENGTH: Int = 4
    }
}

/**
 * A single timestamped sample extracted from an ADS `DEVICE_NOTIFICATION` stream.
 */
data class AdsNotificationSample(
    val timestampFileTime: Long,
    val handle: Int,
    val data: ByteArray,
) {
    val timestamp: Instant
        get() = fileTimeToInstant(timestampFileTime)

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is AdsNotificationSample &&
                timestampFileTime == other.timestampFileTime &&
                handle == other.handle &&
                data.contentEquals(other.data)
            )

    override fun hashCode(): Int {
        var result = timestampFileTime.hashCode()
        result = 31 * result + handle
        result = 31 * result + data.contentHashCode()
        return result
    }

    override fun toString(): String =
        "AdsNotificationSample(timestampFileTime=$timestampFileTime, handle=$handle, dataSize=${data.size})"
}

/**
 * An `AdsStampHeader` grouping one or more [AdsNotificationSample]s under a shared Windows FILETIME.
 */
data class AdsStampHeader(
    val timestampFileTime: Long,
    val samples: List<AdsNotificationSample>,
) {
    val timestamp: Instant
        get() = fileTimeToInstant(timestampFileTime)

    companion object {
        const val HEADER_BYTE_LENGTH: Int = 12
    }
}

/**
 * Full structured representation of an ADS `DEVICE_NOTIFICATION` payload (`AdsNotificationStream`).
 */
data class AdsNotificationStream(
    val stamps: List<AdsStampHeader>,
) {
    fun flattenSamples(): List<AdsNotificationSample> = stamps.flatMap { it.samples }
}

/**
 * Little-Endian binary encoder and decoder implementing the Beckhoff AMS/TCP and ADS command wire format.
 */
object AmsPacketCodec {
    /** Upper bound for a single AMS/TCP frame payload (16 MiB) to guard against malformed streams. */
    const val MAX_PACKET_LENGTH: Int = 16 * 1024 * 1024

    fun fileTimeToInstant(fileTime: Long): Instant = de.podolak.tools.twincat.st.ads.protocol.fileTimeToInstant(fileTime)

    fun instantToFileTime(instant: Instant): Long = de.podolak.tools.twincat.st.ads.protocol.instantToFileTime(instant)

    fun encodeTcpHeader(header: AmsTcpHeader): ByteArray {
        val buf = littleEndianBuffer(AmsTcpHeader.BYTE_LENGTH)
        buf.putShort((header.reserved and 0xFFFF).toShort())
        buf.putInt((header.length and 0xFFFF_FFFFL).toInt())
        return buf.array()
    }

    fun decodeTcpHeader(bytes: ByteArray, offset: Int = 0): AmsTcpHeader {
        require(offset >= 0 && bytes.size - offset >= AmsTcpHeader.BYTE_LENGTH) {
            "Insufficient bytes for AmsTcpHeader: need ${AmsTcpHeader.BYTE_LENGTH}, available ${bytes.size - offset}"
        }
        val buf = ByteBuffer.wrap(bytes, offset, AmsTcpHeader.BYTE_LENGTH).order(ByteOrder.LITTLE_ENDIAN)
        val reserved = buf.short.toInt() and 0xFFFF
        val length = buf.int.toLong() and 0xFFFF_FFFFL
        return AmsTcpHeader(reserved = reserved, length = length)
    }

    fun encodeAmsHeader(header: AmsHeader): ByteArray {
        val buf = littleEndianBuffer(AmsHeader.BYTE_LENGTH)
        writeAmsHeader(buf, header)
        return buf.array()
    }

    fun decodeAmsHeader(bytes: ByteArray, offset: Int = 0): AmsHeader {
        require(offset >= 0 && bytes.size - offset >= AmsHeader.BYTE_LENGTH) {
            "Insufficient bytes for AmsHeader: need ${AmsHeader.BYTE_LENGTH}, available ${bytes.size - offset}"
        }
        val buf = ByteBuffer.wrap(bytes, offset, AmsHeader.BYTE_LENGTH).order(ByteOrder.LITTLE_ENDIAN)
        val targetBytes = ByteArray(AmsNetId.BYTE_LENGTH)
        buf.get(targetBytes)
        val targetPort = buf.short.toInt() and 0xFFFF
        val sourceBytes = ByteArray(AmsNetId.BYTE_LENGTH)
        buf.get(sourceBytes)
        val sourcePort = buf.short.toInt() and 0xFFFF
        val commandId = buf.short.toInt() and 0xFFFF
        val stateFlags = buf.short.toInt() and 0xFFFF
        val dataLengthLong = buf.int.toLong() and 0xFFFF_FFFFL
        require(dataLengthLong <= MAX_PACKET_LENGTH.toLong()) {
            "AmsHeader.dataLength exceeds maximum allowed packet size: $dataLengthLong"
        }
        val errorCode = buf.int
        val invokeId = buf.int
        return AmsHeader(
            targetNetId = AmsNetId(targetBytes),
            targetPort = targetPort,
            sourceNetId = AmsNetId(sourceBytes),
            sourcePort = sourcePort,
            commandId = commandId,
            stateFlags = stateFlags,
            dataLength = dataLengthLong.toInt(),
            errorCode = errorCode,
            invokeId = invokeId,
        )
    }

    /**
     * Encodes an [AmsPacket] with its 6-byte [AmsTcpHeader] prefix ready to send over TCP.
     */
    fun encodePacket(packet: AmsPacket): ByteArray {
        val amsBodyLength = AmsHeader.BYTE_LENGTH + packet.data.size
        val buf = littleEndianBuffer(AmsTcpHeader.BYTE_LENGTH + amsBodyLength)
        buf.putShort(0)
        buf.putInt(amsBodyLength)
        writeAmsHeader(buf, packet.header)
        buf.put(packet.data)
        return buf.array()
    }

    /**
     * Decodes a complete AMS/TCP frame (`AmsTcpHeader` + `AmsHeader` + payload) from a byte array.
     */
    fun decodePacket(bytes: ByteArray): AmsPacket {
        val tcpHeader = decodeTcpHeader(bytes, 0)
        require(tcpHeader.reserved == 0) {
            "Unexpected non-zero AMS/TCP reserved field: 0x${tcpHeader.reserved.toString(16)}"
        }
        require(tcpHeader.length >= AmsHeader.BYTE_LENGTH.toLong()) {
            "AMS/TCP length (${tcpHeader.length}) smaller than AMS header (${AmsHeader.BYTE_LENGTH})"
        }
        require(tcpHeader.length <= MAX_PACKET_LENGTH.toLong()) {
            "AMS/TCP length (${tcpHeader.length}) exceeds max packet limit ($MAX_PACKET_LENGTH)"
        }
        val expectedTotal = AmsTcpHeader.BYTE_LENGTH + tcpHeader.length.toInt()
        require(bytes.size >= expectedTotal) {
            "Truncated AMS/TCP frame: expected $expectedTotal bytes, got ${bytes.size}"
        }
        val amsHeader = decodeAmsHeader(bytes, AmsTcpHeader.BYTE_LENGTH)
        val payloadAvailable = tcpHeader.length.toInt() - AmsHeader.BYTE_LENGTH
        require(amsHeader.dataLength <= payloadAvailable) {
            "AmsHeader.dataLength (${amsHeader.dataLength}) exceeds frame body ($payloadAvailable)"
        }
        val payloadOffset = AmsTcpHeader.BYTE_LENGTH + AmsHeader.BYTE_LENGTH
        val payload = bytes.copyOfRange(payloadOffset, payloadOffset + amsHeader.dataLength)
        return AmsPacket(amsHeader, payload)
    }

    /**
     * Reads the next AMS/TCP packet from [input].
     *
     * Returns `null` on a clean EOF before any header byte is read, or throws [IOException] / [EOFException]
     * if the stream terminates mid-frame or contains an invalid header.
     */
    fun readPacket(input: InputStream): AmsPacket? {
        val firstByte = input.read()
        if (firstByte == -1) {
            return null
        }
        val tcpHeaderBytes = ByteArray(AmsTcpHeader.BYTE_LENGTH)
        tcpHeaderBytes[0] = firstByte.toByte()
        readFully(input, tcpHeaderBytes, 1, AmsTcpHeader.BYTE_LENGTH - 1)

        val tcpHeader = decodeTcpHeader(tcpHeaderBytes)
        if (tcpHeader.reserved != 0) {
            throw IOException("Unsupported AMS/TCP reserved header: 0x${tcpHeader.reserved.toString(16)}")
        }
        if (tcpHeader.length < AmsHeader.BYTE_LENGTH.toLong() || tcpHeader.length > MAX_PACKET_LENGTH.toLong()) {
            throw IOException("Invalid AMS/TCP packet length: ${tcpHeader.length}")
        }

        val bodyLength = tcpHeader.length.toInt()
        val body = ByteArray(bodyLength)
        readFully(input, body, 0, bodyLength)

        val amsHeader = decodeAmsHeader(body, 0)
        val payloadAvailable = bodyLength - AmsHeader.BYTE_LENGTH
        if (amsHeader.dataLength > payloadAvailable) {
            throw IOException(
                "AmsHeader.dataLength (${amsHeader.dataLength}) exceeds AMS/TCP payload ($payloadAvailable)",
            )
        }
        val payload = body.copyOfRange(AmsHeader.BYTE_LENGTH, AmsHeader.BYTE_LENGTH + amsHeader.dataLength)
        return AmsPacket(amsHeader, payload)
    }

    @Suppress("UNUSED_PARAMETER")
    fun encodeReadStateRequest(request: ReadStateRequest = ReadStateRequest()): ByteArray = ByteArray(0)

    fun decodeReadStateRequest(data: ByteArray): ReadStateRequest {
        require(data.isEmpty()) { "ReadStateRequest expects 0 bytes, got ${data.size}" }
        return ReadStateRequest()
    }

    fun encodeReadStateResponse(response: ReadStateResponse): ByteArray {
        val buf = littleEndianBuffer(ReadStateResponse.BYTE_LENGTH)
        buf.putInt(response.resultCode)
        buf.putShort((response.adsState and 0xFFFF).toShort())
        buf.putShort((response.deviceState and 0xFFFF).toShort())
        return buf.array()
    }

    fun decodeReadStateResponse(data: ByteArray): ReadStateResponse {
        require(data.size >= ReadStateResponse.BYTE_LENGTH) {
            "ReadStateResponse requires at least ${ReadStateResponse.BYTE_LENGTH} bytes, got ${data.size}"
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val resultCode = buf.int
        val adsState = buf.short.toInt() and 0xFFFF
        val deviceState = buf.short.toInt() and 0xFFFF
        return ReadStateResponse(
            resultCode = resultCode,
            adsState = adsState,
            deviceState = deviceState,
        )
    }

    fun encodeAddDeviceNotificationRequest(request: AddDeviceNotificationRequest): ByteArray {
        val buf = littleEndianBuffer(AddDeviceNotificationRequest.BYTE_LENGTH)
        buf.putInt((request.indexGroup and 0xFFFF_FFFFL).toInt())
        buf.putInt((request.indexOffset and 0xFFFF_FFFFL).toInt())
        buf.putInt(request.length)
        buf.putInt(request.transMode)
        buf.putInt(request.maxDelayMs)
        buf.putInt(request.cycleTimeMs)
        // 16 reserved zero bytes (ByteBuffer.allocate zero-initializes)
        buf.position(AddDeviceNotificationRequest.BYTE_LENGTH)
        return buf.array()
    }

    fun decodeAddDeviceNotificationRequest(data: ByteArray): AddDeviceNotificationRequest {
        require(data.size >= AddDeviceNotificationRequest.BYTE_LENGTH) {
            "AddDeviceNotificationRequest requires ${AddDeviceNotificationRequest.BYTE_LENGTH} bytes, got ${data.size}"
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val indexGroup = buf.int.toLong() and 0xFFFF_FFFFL
        val indexOffset = buf.int.toLong() and 0xFFFF_FFFFL
        val length = buf.int
        val transMode = buf.int
        val maxDelayMs = buf.int
        val cycleTimeMs = buf.int
        require(length >= 0) { "AddDeviceNotificationRequest length out of int range: $length" }
        require(transMode >= 0) { "AddDeviceNotificationRequest transMode out of int range: $transMode" }
        require(maxDelayMs >= 0) { "AddDeviceNotificationRequest maxDelayMs out of int range: $maxDelayMs" }
        require(cycleTimeMs >= 0) { "AddDeviceNotificationRequest cycleTimeMs out of int range: $cycleTimeMs" }
        return AddDeviceNotificationRequest(
            indexGroup = indexGroup,
            indexOffset = indexOffset,
            length = length,
            transMode = transMode,
            maxDelayMs = maxDelayMs,
            cycleTimeMs = cycleTimeMs,
        )
    }

    fun encodeAddDeviceNotificationResponse(response: AddDeviceNotificationResponse): ByteArray {
        val buf = littleEndianBuffer(AddDeviceNotificationResponse.BYTE_LENGTH)
        buf.putInt(response.resultCode)
        buf.putInt(response.handle)
        return buf.array()
    }

    fun decodeAddDeviceNotificationResponse(data: ByteArray): AddDeviceNotificationResponse {
        require(data.size >= AddDeviceNotificationResponse.BYTE_LENGTH) {
            "AddDeviceNotificationResponse requires ${AddDeviceNotificationResponse.BYTE_LENGTH} bytes, got ${data.size}"
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val resultCode = buf.int
        val handle = buf.int
        return AddDeviceNotificationResponse(resultCode = resultCode, handle = handle)
    }

    fun encodeDeleteDeviceNotificationRequest(request: DeleteDeviceNotificationRequest): ByteArray {
        val buf = littleEndianBuffer(DeleteDeviceNotificationRequest.BYTE_LENGTH)
        buf.putInt(request.handle)
        return buf.array()
    }

    fun decodeDeleteDeviceNotificationRequest(data: ByteArray): DeleteDeviceNotificationRequest {
        require(data.size >= DeleteDeviceNotificationRequest.BYTE_LENGTH) {
            "DeleteDeviceNotificationRequest requires ${DeleteDeviceNotificationRequest.BYTE_LENGTH} bytes, got ${data.size}"
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return DeleteDeviceNotificationRequest(handle = buf.int)
    }

    fun encodeDeleteDeviceNotificationResponse(response: DeleteDeviceNotificationResponse): ByteArray {
        val buf = littleEndianBuffer(DeleteDeviceNotificationResponse.BYTE_LENGTH)
        buf.putInt(response.resultCode)
        return buf.array()
    }

    fun decodeDeleteDeviceNotificationResponse(data: ByteArray): DeleteDeviceNotificationResponse {
        require(data.size >= DeleteDeviceNotificationResponse.BYTE_LENGTH) {
            "DeleteDeviceNotificationResponse requires ${DeleteDeviceNotificationResponse.BYTE_LENGTH} bytes, got ${data.size}"
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return DeleteDeviceNotificationResponse(resultCode = buf.int)
    }

    /**
     * Encodes a flat list of [AdsNotificationSample]s into a Beckhoff `AdsNotificationStream` payload,
     * coalescing adjacent samples that share the same [AdsNotificationSample.timestampFileTime].
     */
    fun encodeNotificationStream(samples: List<AdsNotificationSample>): ByteArray {
        val stamps = mutableListOf<AdsStampHeader>()
        for (sample in samples) {
            val last = stamps.lastOrNull()
            if (last != null && last.timestampFileTime == sample.timestampFileTime) {
                stamps[stamps.lastIndex] = last.copy(samples = last.samples + sample)
            } else {
                stamps += AdsStampHeader(sample.timestampFileTime, listOf(sample))
            }
        }
        return encodeNotificationStream(AdsNotificationStream(stamps))
    }

    /**
     * Encodes a structured [AdsNotificationStream] into its Beckhoff binary wire representation:
     * `cbLength (4B)` + `nStamps (4B)` + repeated `AdsStampHeader(timestamp 8B, nSamples 4B, samples...)`.
     */
    fun encodeNotificationStream(stream: AdsNotificationStream): ByteArray {
        var contentSize = 4 // nStamps
        for (stamp in stream.stamps) {
            contentSize += AdsStampHeader.HEADER_BYTE_LENGTH // 8B timestamp + 4B nSamples
            for (sample in stamp.samples) {
                contentSize += 8 + sample.data.size // 4B handle + 4B cbData + data
            }
        }
        val buf = littleEndianBuffer(4 + contentSize)
        buf.putInt(contentSize) // cbLength = bytes following cbLength
        buf.putInt(stream.stamps.size) // nStamps
        for (stamp in stream.stamps) {
            buf.putLong(stamp.timestampFileTime)
            buf.putInt(stamp.samples.size)
            for (sample in stamp.samples) {
                buf.putInt(sample.handle)
                buf.putInt(sample.data.size)
                buf.put(sample.data)
            }
        }
        return buf.array()
    }

    /**
     * Decodes a Beckhoff `AdsNotificationStream` payload into a flat list of [AdsNotificationSample]s.
     */
    fun decodeNotificationStream(data: ByteArray): List<AdsNotificationSample> =
        decodeNotificationStreamStructured(data).flattenSamples()

    /**
     * Decodes a Beckhoff `AdsNotificationStream` payload while preserving its `AdsStampHeader` grouping.
     */
    fun decodeNotificationStreamStructured(data: ByteArray): AdsNotificationStream {
        if (data.isEmpty()) {
            return AdsNotificationStream(emptyList())
        }
        require(data.size >= 8) {
            "AdsNotificationStream requires at least 8 bytes (cbLength + nStamps), got ${data.size}"
        }
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val cbLength = buf.int.toLong() and 0xFFFF_FFFFL
        val limit = if (cbLength > 0L) {
            minOf(data.size.toLong(), 4L + cbLength).toInt()
        } else {
            data.size
        }
        buf.limit(limit)
        require(buf.remaining() >= 4) {
            "AdsNotificationStream truncated before nStamps (cbLength=$cbLength, size=${data.size})"
        }

        val nStampsLong = buf.int.toLong() and 0xFFFF_FFFFL
        require(nStampsLong <= MAX_PACKET_LENGTH.toLong()) {
            "AdsNotificationStream stamp count out of bounds: $nStampsLong"
        }
        val nStamps = nStampsLong.toInt()
        val stamps = ArrayList<AdsStampHeader>(minOf(nStamps, 64))

        for (stampIdx in 0 until nStamps) {
            require(buf.remaining() >= AdsStampHeader.HEADER_BYTE_LENGTH) {
                "Truncated AdsStampHeader at index $stampIdx: remaining=${buf.remaining()}"
            }
            val timestampFileTime = buf.long
            val nSamplesLong = buf.int.toLong() and 0xFFFF_FFFFL
            require(nSamplesLong <= MAX_PACKET_LENGTH.toLong()) {
                "AdsStampHeader sample count out of bounds: $nSamplesLong"
            }
            val nSamples = nSamplesLong.toInt()
            val samples = ArrayList<AdsNotificationSample>(minOf(nSamples, 64))

            for (sampleIdx in 0 until nSamples) {
                require(buf.remaining() >= 8) {
                    "Truncated AdsNotificationSample header at stamp=$stampIdx, sample=$sampleIdx"
                }
                val handle = buf.int
                val cbDataLong = buf.int.toLong() and 0xFFFF_FFFFL
                require(cbDataLong <= buf.remaining().toLong()) {
                    "Truncated AdsNotificationSample payload at stamp=$stampIdx, sample=$sampleIdx: " +
                        "declared=$cbDataLong, remaining=${buf.remaining()}"
                }
                val sampleData = ByteArray(cbDataLong.toInt())
                buf.get(sampleData)
                samples += AdsNotificationSample(
                    timestampFileTime = timestampFileTime,
                    handle = handle,
                    data = sampleData,
                )
            }
            stamps += AdsStampHeader(
                timestampFileTime = timestampFileTime,
                samples = samples,
            )
        }
        return AdsNotificationStream(stamps)
    }

    private fun writeAmsHeader(buf: ByteBuffer, header: AmsHeader) {
        header.targetNetId.writeTo(buf)
        buf.putShort((header.targetPort and 0xFFFF).toShort())
        header.sourceNetId.writeTo(buf)
        buf.putShort((header.sourcePort and 0xFFFF).toShort())
        buf.putShort((header.commandId and 0xFFFF).toShort())
        buf.putShort((header.stateFlags and 0xFFFF).toShort())
        buf.putInt(header.dataLength)
        buf.putInt(header.errorCode)
        buf.putInt(header.invokeId)
    }

    private fun littleEndianBuffer(capacity: Int): ByteBuffer =
        ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)

    private fun readFully(input: InputStream, target: ByteArray, startOffset: Int, length: Int) {
        var offset = startOffset
        var remaining = length
        while (remaining > 0) {
            val read = input.read(target, offset, remaining)
            if (read == -1) {
                throw EOFException(
                    "Unexpected EOF while reading AMS/TCP frame ($remaining of $length bytes remaining)",
                )
            }
            offset += read
            remaining -= read
        }
    }
}
