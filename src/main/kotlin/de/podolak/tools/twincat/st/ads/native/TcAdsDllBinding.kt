package de.podolak.tools.twincat.st.ads.native

import com.intellij.openapi.diagnostic.Logger
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.ShortByReference
import com.sun.jna.win32.StdCallLibrary
import de.podolak.tools.twincat.st.ads.protocol.AmsNetId
import de.podolak.tools.twincat.st.ads.protocol.AmsPacketCodec
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Native 6-byte Beckhoff `AmsNetId` structure (`#pragma pack(push, 1)` in `TcAdsDef.h`).
 */
@Structure.FieldOrder("b")
open class AmsNetIdStruct : Structure {
    @JvmField
    var b: ByteArray = ByteArray(AmsNetId.BYTE_LENGTH)

    constructor() : super(Structure.ALIGN_NONE)

    constructor(pointer: Pointer) : super(Structure.ALIGN_NONE) {
        useMemory(pointer)
        read()
    }

    constructor(netId: AmsNetId) : super(Structure.ALIGN_NONE) {
        setFrom(netId)
    }

    fun setFrom(netId: AmsNetId) {
        netId.bytes.copyInto(b)
    }

    fun toAmsNetId(): AmsNetId = AmsNetId(b)

    class ByValue : AmsNetIdStruct(), Structure.ByValue

    class ByReference : AmsNetIdStruct(), Structure.ByReference
}

/**
 * Native 8-byte Beckhoff `AmsAddr` structure (`#pragma pack(push, 1)` in `TcAdsDef.h`):
 * 6-byte inline [AmsNetIdStruct] followed by 2-byte unsigned ADS port.
 */
@Structure.FieldOrder("netId", "port")
open class AmsAddrStruct : Structure {
    @JvmField
    var netId: AmsNetIdStruct = AmsNetIdStruct()

    @JvmField
    var port: Short = 0

    constructor() : super(Structure.ALIGN_NONE)

    constructor(pointer: Pointer) : super(Structure.ALIGN_NONE) {
        useMemory(pointer)
        read()
    }

    constructor(amsNetId: AmsNetId, amsPort: Int) : super(Structure.ALIGN_NONE) {
        require(amsPort in 0..0xFFFF) { "ADS port out of uint16 range: $amsPort" }
        netId.setFrom(amsNetId)
        port = amsPort.toShort()
    }

    val unsignedPort: Int
        get() = port.toInt() and 0xFFFF

    fun toAmsNetId(): AmsNetId = netId.toAmsNetId()

    class ByValue : AmsAddrStruct(), Structure.ByValue

    class ByReference : AmsAddrStruct(), Structure.ByReference
}

/**
 * Native 16-byte Beckhoff `AdsNotificationAttrib` structure (`#pragma pack(push, 1)` in `TcAdsDef.h`).
 */
@Structure.FieldOrder("cbLength", "nTransMode", "nMaxDelay", "nCycleTime")
open class AdsNotificationAttribStruct : Structure {
    @JvmField
    var cbLength: Int = 0

    @JvmField
    var nTransMode: Int = 0

    @JvmField
    var nMaxDelay: Int = 0

    @JvmField
    var nCycleTime: Int = 0

    constructor() : super(Structure.ALIGN_NONE)

    constructor(
        cbLength: Int,
        nTransMode: Int,
        nMaxDelay: Int = 0,
        nCycleTime: Int = 0,
    ) : super(Structure.ALIGN_NONE) {
        this.cbLength = cbLength
        this.nTransMode = nTransMode
        this.nMaxDelay = nMaxDelay
        this.nCycleTime = nCycleTime
    }

    class ByValue : AdsNotificationAttribStruct(), Structure.ByValue

    class ByReference : AdsNotificationAttribStruct(), Structure.ByReference
}

/**
 * Native 16-byte fixed prefix of Beckhoff `AdsNotificationHeader` (`#pragma pack(push, 1)` in `TcAdsDef.h`):
 * - `hNotification` (4 bytes, offset 0)
 * - `nTimeStamp` (8 bytes Windows FILETIME, offset 4)
 * - `cbSampleSize` (4 bytes, offset 12)
 * - followed immediately at offset 16 by `cbSampleSize` payload bytes (`BYTE data[ANYSIZE_ARRAY]`).
 */
@Structure.FieldOrder("hNotification", "nTimeStamp", "cbSampleSize")
open class AdsNotificationHeaderStruct : Structure {
    @JvmField
    var hNotification: Int = 0

    @JvmField
    var nTimeStamp: Long = 0L

    @JvmField
    var cbSampleSize: Int = 0

    constructor() : super(Structure.ALIGN_NONE)

    constructor(pointer: Pointer) : super(Structure.ALIGN_NONE) {
        useMemory(pointer)
        read()
    }

    /**
     * Unsigned 32-bit sample size reported by the native header.
     */
    val unsignedSampleSize: Long
        get() = cbSampleSize.toLong() and 0xFFFF_FFFFL

    /**
     * Reads the variable-length payload bytes trailing the 16-byte `AdsNotificationHeader`
     * directly from the underlying native [Pointer].
     */
    fun readPayloadBytes(): ByteArray {
        val ptr: Pointer? = pointer
        if (ptr == null) {
            return ByteArray(0)
        }
        val sampleSize = unsignedSampleSize
        if (sampleSize <= 0L) {
            return ByteArray(0)
        }
        val boundedSize = minOf(sampleSize, MAX_SAMPLE_BYTES.toLong()).toInt()
        return ptr.getByteArray(HEADER_BYTE_SIZE.toLong(), boundedSize)
    }

    class ByValue : AdsNotificationHeaderStruct(), Structure.ByValue

    class ByReference : AdsNotificationHeaderStruct(), Structure.ByReference

    companion object {
        const val HEADER_BYTE_SIZE: Int = 16
        const val MAX_SAMPLE_BYTES: Int = AmsPacketCodec.MAX_PACKET_LENGTH
    }
}

/**
 * Native Beckhoff `PAdsNotificationFuncEx` callback invoked by `TcAdsDll.dll` when a subscribed
 * ADS device notification triggers.
 *
 * Callers MUST maintain a strong JVM reference to every registered callback instance until after
 * `AdsSyncDelDeviceNotificationReqEx` or `AdsPortCloseEx` has returned.
 */
fun interface PAdsNotificationFuncEx : StdCallLibrary.StdCallCallback {
    fun invoke(pAddr: Pointer?, pNotification: Pointer?, hUser: Int)
}

/**
 * JNA binding to Beckhoff TwinCAT 3.1 (Build 4026 & 4024) native `TcAdsDll.dll` (x64) functions
 * for local zero-config ADS IPC communication.
 */
@Suppress("FunctionName")
interface TcAdsDllApi : StdCallLibrary {
    fun AdsPortOpenEx(): Int

    fun AdsPortCloseEx(port: Int): Int

    fun AdsGetLocalAddressEx(port: Int, pAddr: AmsAddrStruct): Int

    fun AdsSyncReadStateReqEx(
        port: Int,
        pAddr: AmsAddrStruct,
        pAdsState: ShortByReference,
        pDeviceState: ShortByReference,
    ): Int

    fun AdsSyncAddDeviceNotificationReqEx(
        port: Int,
        pAddr: AmsAddrStruct,
        indexGroup: Int,
        indexOffset: Int,
        pNoteAttrib: AdsNotificationAttribStruct,
        pNoteFunc: PAdsNotificationFuncEx,
        hUser: Int,
        pNotification: IntByReference,
    ): Int

    fun AdsSyncDelDeviceNotificationReqEx(
        port: Int,
        pAddr: AmsAddrStruct,
        hNotification: Int,
    ): Int
}

/**
 * Safe loader for native Windows `TcAdsDll.dll` that catches [UnsatisfiedLinkError] and all other
 * [Throwable]s so missing, inaccessible, or architecture-mismatched DLLs never crash the JVM.
 */
object TcAdsDllLoader {
    private val LOG: Logger = Logger.getInstance(TcAdsDllLoader::class.java)

    /**
     * Attempts to load `TcAdsDll.dll` from [dllPath] on Windows.
     *
     * Returns `null` if the host OS is not Windows, the file does not exist, or native library
     * loading fails for any reason.
     */
    fun load(dllPath: Path): TcAdsDllApi? {
        if (!Platform.isWindows()) {
            return null
        }
        val normalized = try {
            dllPath.toAbsolutePath().normalize()
        } catch (t: Throwable) {
            LOG.debug("Invalid TcAdsDll.dll path '$dllPath': ${t.message}")
            return null
        }
        if (!Files.isRegularFile(normalized)) {
            return null
        }
        return try {
            Native.load(normalized.toString(), TcAdsDllApi::class.java)
        } catch (e: UnsatisfiedLinkError) {
            LOG.warn("Failed to load native TcAdsDll.dll from '$normalized': ${e.message}")
            null
        } catch (t: Throwable) {
            LOG.warn("Unexpected error loading native TcAdsDll.dll from '$normalized'", t)
            null
        }
    }

    /**
     * Convenience overload accepting a raw path string.
     */
    fun load(dllPath: String): TcAdsDllApi? {
        val cleaned = dllPath.trim().trim('"').trim()
        if (cleaned.isEmpty()) {
            return null
        }
        val path = try {
            Path.of(cleaned)
        } catch (_: InvalidPathException) {
            return null
        }
        return load(path)
    }
}
