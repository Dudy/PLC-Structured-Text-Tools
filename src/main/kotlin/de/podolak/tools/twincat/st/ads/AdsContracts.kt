package de.podolak.tools.twincat.st.ads

import java.time.Instant

/**
 * Protocol constants for Beckhoff TwinCAT 3 ADS / AMS communication and Port-100 logger decoding.
 */
object AdsConstants {
    const val AMSPORT_LOGGER: Int = 100
    const val AMSPORT_PLC_RUNTIME_1: Int = 851
    const val AMSPORT_SYSTEM_SERVICE: Int = 10000
    const val DEFAULT_AMS_TCP_PORT: Int = 48898
    const val LOCAL_AMS_NET_ID: String = "127.0.0.1.1.1"
    const val LOGGER_INDEX_GROUP: Long = 1L
    const val LOGGER_INDEX_OFFSET: Long = 0xFFFFL

    const val ADSLOG_MSGTYPE_HINT: Int = 0x01
    const val ADSLOG_MSGTYPE_WARN: Int = 0x02
    const val ADSLOG_MSGTYPE_ERROR: Int = 0x04
    const val ADSLOG_MSGTYPE_LOG: Int = 0x10
    const val ADSLOG_MSGTYPE_MSGBOX: Int = 0x20
    const val ADSLOG_MSGTYPE_RESOURCE: Int = 0x40
    const val ADSLOG_MSGTYPE_STRING: Int = 0x80
}

/**
 * Effective severity of an ADS logger message (`ADSLOGSTR`, `ADSLOGDINT`, `ADSLOGLREAL`, etc.).
 */
enum class AdsLogSeverity {
    HINT,
    WARN,
    ERROR,
    LOG,
    UNKNOWN;

    companion object {
        /**
         * Derives severity from a Beckhoff `msgCtrlMask` bitmask using precedence:
         * `ERROR > WARN > HINT > LOG > UNKNOWN`.
         */
        fun fromMask(mask: Int): AdsLogSeverity =
            when {
                (mask and AdsConstants.ADSLOG_MSGTYPE_ERROR) != 0 -> ERROR
                (mask and AdsConstants.ADSLOG_MSGTYPE_WARN) != 0 -> WARN
                (mask and AdsConstants.ADSLOG_MSGTYPE_HINT) != 0 -> HINT
                (mask and AdsConstants.ADSLOG_MSGTYPE_LOG) != 0 -> LOG
                else -> UNKNOWN
            }
    }
}

/**
 * Complete Beckhoff TwinCAT `ADSSTATE` table (`0..16`) plus synthetic [OFFLINE] (`-1`) state.
 */
enum class AdsState(val code: Int) {
    OFFLINE(-1),
    INVALID(0),
    IDLE(1),
    RESET(2),
    INIT(3),
    START(4),
    RUN(5),
    STOP(6),
    SAVECFG(7),
    LOADCFG(8),
    POWERFAILURE(9),
    POWERGOOD(10),
    ERROR(11),
    SHUTDOWN(12),
    SUSPEND(13),
    RESUME(14),
    CONFIG(15),
    RECONFIG(16);

    companion object {
        private val byCode: Map<Int, AdsState> = entries.associateBy { it.code }

        /**
         * Maps a numeric ADS state code to [AdsState], returning [INVALID] for unknown codes.
         */
        fun fromCode(code: Int): AdsState = byCode[code] ?: INVALID
    }
}

/**
 * Transport selection mode for communicating with a TwinCAT XAR runtime.
 */
enum class AdsTransportMode {
    AUTO,
    TC_ADS_DLL_JNA,
    AMS_TCP,
    DISABLED,
}

/**
 * Connection configuration for local or remote TwinCAT ADS communication.
 */
data class AdsConnectionConfig(
    val amsNetId: String = AdsConstants.LOCAL_AMS_NET_ID,
    val host: String = "127.0.0.1",
    val tcpPort: Int = AdsConstants.DEFAULT_AMS_TCP_PORT,
    val plcPort: Int = AdsConstants.AMSPORT_PLC_RUNTIME_1,
    val loggerPort: Int = AdsConstants.AMSPORT_LOGGER,
    val transportMode: AdsTransportMode = AdsTransportMode.AUTO,
    val tcAdsDllPath: String = "",
)

/**
 * Decoded ADS Port-100 logger notification message.
 */
data class AdsLogMessage(
    val timestamp: Instant,
    val severity: AdsLogSeverity,
    val msgCtrlMask: Int,
    val senderPort: Int,
    val senderName: String,
    val message: String,
    val rawHex: String? = null,
)

/**
 * Snapshot of the monitored TwinCAT XAR runtime and PLC port states.
 */
data class AdsRuntimeStatus(
    val connected: Boolean,
    val transportName: String,
    val amsNetId: String,
    val plcPort: Int,
    val plcState: AdsState,
    val systemState: AdsState,
    val lastError: String? = null,
)

/**
 * Pluggable transport abstraction for TwinCAT ADS (native `TcAdsDll.dll` via JNA or AMS/TCP).
 */
interface AdsTransport : AutoCloseable {
    val name: String

    fun isConnected(): Boolean

    fun connect(config: AdsConnectionConfig)

    fun readState(amsNetId: String, port: Int): AdsState

    fun subscribeLogger(onMessage: (AdsLogMessage) -> Unit): AutoCloseable

    fun disconnect()

    override fun close() {
        disconnect()
    }
}
