package de.podolak.tools.twincat.st.ads.native

import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.ShortByReference
import de.podolak.tools.twincat.st.ads.AdsConnectionConfig
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsLogMessage
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.ads.AdsTransport
import de.podolak.tools.twincat.st.ads.protocol.AdsErrorCode
import de.podolak.tools.twincat.st.ads.protocol.AdsLoggerPacketDecoder
import de.podolak.tools.twincat.st.ads.protocol.AdsNotificationSample
import de.podolak.tools.twincat.st.ads.protocol.AdsProtocolException
import de.podolak.tools.twincat.st.ads.protocol.AdsTransmissionMode
import de.podolak.tools.twincat.st.ads.protocol.AmsNetId
import de.podolak.tools.twincat.st.settings.ToolchainAutoDetector
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local Windows zero-config [AdsTransport] backed by Beckhoff's native `TcAdsDll.dll`
 * (TwinCAT 3.1 Build 4026 / 4024) via JNA IPC.
 *
 * Key properties:
 * - Requires no manual AMS route setup for local TwinCAT XAR runtimes.
 * - Resolves `"127.0.0.1.1.1"` automatically to the host's real local AMS NetId via `AdsGetLocalAddressEx`.
 * - Maintains strong JVM references to all active JNA [PAdsNotificationFuncEx] callbacks until after
 *   `AdsSyncDelDeviceNotificationReqEx` / `AdsPortCloseEx` completes, preventing premature GC.
 */
class TcAdsDllJnaTransport(
    private val apiLoader: (String) -> TcAdsDllApi? = ::defaultApiLoader,
) : AdsTransport {

    private data class ActiveNotification(
        val handle: Int,
        val targetAddr: AmsAddrStruct,
        val callback: PAdsNotificationFuncEx,
    )

    override val name: String = TRANSPORT_NAME

    private val connectionLock = Any()
    private val connected = AtomicBoolean(false)
    private val userHandleGenerator = AtomicInteger(1)

    @Volatile
    private var api: TcAdsDllApi? = null

    @Volatile
    private var clientPort: Int = 0

    @Volatile
    private var localAmsNetId: AmsNetId? = null

    @Volatile
    private var resolvedTargetNetId: AmsNetId? = null

    @Volatile
    private var activeConfig: AdsConnectionConfig? = null

    private val activeNotifications = ConcurrentHashMap<Int, ActiveNotification>()
    private val pendingCallbacks: MutableSet<PAdsNotificationFuncEx> = ConcurrentHashMap.newKeySet()

    /**
     * Effective AMS NetId used by this transport (for local `"127.0.0.1.1.1"` configs, this is
     * the real host AMS NetId reported by `AdsGetLocalAddressEx`).
     */
    val resolvedAmsNetId: String?
        get() = resolvedTargetNetId?.toString()

    /**
     * Local host AMS NetId returned by `AdsGetLocalAddressEx` on the open client port.
     */
    val localNetId: AmsNetId?
        get() = localAmsNetId

    internal val activeSubscriptionCount: Int
        get() = activeNotifications.size

    override fun isConnected(): Boolean =
        connected.get() && api != null && clientPort > 0

    override fun connect(config: AdsConnectionConfig) {
        val configuredNetId = AmsNetId.parse(config.amsNetId)
        require(config.plcPort in 1..0xFFFF) { "PLC ADS port out of range: ${config.plcPort}" }
        require(config.loggerPort in 1..0xFFFF) { "Logger ADS port out of range: ${config.loggerPort}" }

        synchronized(connectionLock) {
            if (api != null || clientPort > 0 || connected.get()) {
                disconnectInternal()
            }

            val loadedApi = apiLoader(config.tcAdsDllPath)
                ?: throw IOException(
                    "Native TcAdsDll.dll could not be located or loaded (configuredPath='${config.tcAdsDllPath}')",
                )

            val openedPort = loadedApi.AdsPortOpenEx()
            if (openedPort <= 0) {
                throw IOException("TcAdsDll AdsPortOpenEx() failed (returned port $openedPort)")
            }

            try {
                val localAddr = AmsAddrStruct()
                val localAddrResult = loadedApi.AdsGetLocalAddressEx(openedPort, localAddr)
                if (localAddrResult != AdsErrorCode.NO_ERROR) {
                    throw AdsProtocolException(
                        errorCode = localAddrResult,
                        message = "TcAdsDll AdsGetLocalAddressEx failed with ADS error $localAddrResult " +
                            "(0x${localAddrResult.toString(16)})",
                    )
                }

                val detectedLocal = localAddr.toAmsNetId()
                if (isEmptyNetId(detectedLocal)) {
                    throw IOException(
                        "TcAdsDll AdsGetLocalAddressEx returned empty NetId (0.0.0.0.0.0); " +
                            "TwinCAT AMS router may not be running",
                    )
                }

                val effectiveTarget = if (configuredNetId == AmsNetId.LOCAL) {
                    detectedLocal
                } else {
                    configuredNetId
                }

                verifyTargetReachable(
                    loadedApi = loadedApi,
                    openedPort = openedPort,
                    targetNetId = effectiveTarget,
                    config = config,
                )

                api = loadedApi
                clientPort = openedPort
                localAmsNetId = detectedLocal
                resolvedTargetNetId = effectiveTarget
                activeConfig = config
                connected.set(true)
            } catch (t: Throwable) {
                safeClosePort(loadedApi, openedPort)
                throw t
            }
        }
    }

    override fun readState(amsNetId: String, port: Int): AdsState {
        require(port in 1..0xFFFF) { "ADS port out of range: $port" }
        val currentApi = api
        val currentPort = clientPort
        if (!connected.get() || currentApi == null || currentPort <= 0) {
            throw IllegalStateException("TcAdsDll JNA transport is not connected")
        }

        val targetNetId = resolveTargetNetId(amsNetId)
        val targetAddr = AmsAddrStruct(targetNetId, port)
        val adsStateRef = ShortByReference()
        val deviceStateRef = ShortByReference()

        val result = currentApi.AdsSyncReadStateReqEx(
            port = currentPort,
            pAddr = targetAddr,
            pAdsState = adsStateRef,
            pDeviceState = deviceStateRef,
        )

        if (result == AdsErrorCode.NO_ERROR) {
            return AdsState.fromCode(adsStateRef.value.toInt() and 0xFFFF)
        }
        if (isOfflineError(result)) {
            return AdsState.OFFLINE
        }
        throw AdsProtocolException(
            errorCode = result,
            message = "TcAdsDll AdsSyncReadStateReqEx failed for $targetNetId:$port with ADS error $result " +
                "(0x${result.toString(16)})",
        )
    }

    override fun subscribeLogger(onMessage: (AdsLogMessage) -> Unit): AutoCloseable {
        synchronized(connectionLock) {
            val currentApi = api
            val currentPort = clientPort
            val config = activeConfig
            if (!connected.get() || currentApi == null || currentPort <= 0 || config == null) {
                throw IllegalStateException("TcAdsDll JNA transport is not connected")
            }

            val targetNetId = resolveTargetNetId(config.amsNetId)
            val targetAddr = AmsAddrStruct(targetNetId, config.loggerPort)
            val attrib = AdsNotificationAttribStruct(
                cbLength = DEFAULT_LOGGER_BUFFER_LENGTH,
                nTransMode = AdsTransmissionMode.ADSTRANS_SERVERCYCLE,
                nMaxDelay = 0,
                nCycleTime = 0,
            )

            // Explicit non-lambda Callback object avoids JDK hidden-class edge cases with JNA callbacks.
            val callback = object : PAdsNotificationFuncEx {
                override fun invoke(pAddr: Pointer?, pNotification: Pointer?, hUser: Int) {
                    if (!connected.get() || pNotification == null) {
                        return
                    }
                    try {
                        val header = AdsNotificationHeaderStruct(pNotification)
                        val payload = header.readPayloadBytes()
                        if (payload.isEmpty()) {
                            return
                        }
                        val sample = AdsNotificationSample(
                            timestampFileTime = header.nTimeStamp,
                            handle = header.hNotification,
                            data = payload,
                        )
                        val decoded = AdsLoggerPacketDecoder.decodeSample(sample)
                        onMessage(decoded)
                    } catch (_: Throwable) {
                        // Never allow JVM exceptions to cross back over the native JNA callback boundary.
                    }
                }
            }

            val hUser = userHandleGenerator.getAndIncrement()
            val handleRef = IntByReference()

            // Hold strong reference before handing function pointer to native DLL.
            pendingCallbacks.add(callback)
            val handle: Int = try {
                val result = currentApi.AdsSyncAddDeviceNotificationReqEx(
                    port = currentPort,
                    pAddr = targetAddr,
                    indexGroup = AdsConstants.LOGGER_INDEX_GROUP.toInt(),
                    indexOffset = AdsConstants.LOGGER_INDEX_OFFSET.toInt(),
                    pNoteAttrib = attrib,
                    pNoteFunc = callback,
                    hUser = hUser,
                    pNotification = handleRef,
                )
                if (result != AdsErrorCode.NO_ERROR) {
                    throw AdsProtocolException(
                        errorCode = result,
                        message = "TcAdsDll AdsSyncAddDeviceNotificationReqEx failed on $targetNetId:${config.loggerPort} " +
                            "with ADS error $result (0x${result.toString(16)})",
                    )
                }
                val registeredHandle = handleRef.value
                activeNotifications[registeredHandle] = ActiveNotification(
                    handle = registeredHandle,
                    targetAddr = targetAddr,
                    callback = callback,
                )
                registeredHandle
            } finally {
                pendingCallbacks.remove(callback)
            }

            val closed = AtomicBoolean(false)
            return AutoCloseable {
                if (closed.compareAndSet(false, true)) {
                    unsubscribeLogger(handle)
                }
            }
        }
    }

    override fun disconnect() {
        synchronized(connectionLock) {
            disconnectInternal()
        }
    }

    private fun disconnectInternal() {
        connected.set(false)
        val currentApi = api
        val currentPort = clientPort

        // Snapshot subscriptions so strong callback references stay alive until native unregistration completes.
        val activeSubs = activeNotifications.values.toList()
        if (currentApi != null && currentPort > 0) {
            for (sub in activeSubs) {
                try {
                    currentApi.AdsSyncDelDeviceNotificationReqEx(currentPort, sub.targetAddr, sub.handle)
                } catch (_: Throwable) {
                    // Best-effort cleanup during disconnect.
                }
            }
            safeClosePort(currentApi, currentPort)
        }

        activeNotifications.clear()
        pendingCallbacks.clear()
        api = null
        clientPort = 0
        localAmsNetId = null
        resolvedTargetNetId = null
        activeConfig = null
    }

    private fun unsubscribeLogger(handle: Int) {
        synchronized(connectionLock) {
            val sub = activeNotifications[handle] ?: return
            val currentApi = api
            val currentPort = clientPort
            try {
                if (currentApi != null && currentPort > 0) {
                    currentApi.AdsSyncDelDeviceNotificationReqEx(currentPort, sub.targetAddr, sub.handle)
                }
            } catch (_: Throwable) {
                // Best-effort notification deletion.
            } finally {
                // Release strong callback reference only after native DLL has unregistered the handle.
                activeNotifications.remove(handle)
            }
        }
    }

    private fun verifyTargetReachable(
        loadedApi: TcAdsDllApi,
        openedPort: Int,
        targetNetId: AmsNetId,
        config: AdsConnectionConfig,
    ) {
        val probePorts = buildList {
            add(AdsConstants.AMSPORT_SYSTEM_SERVICE)
            if (config.plcPort != AdsConstants.AMSPORT_SYSTEM_SERVICE) {
                add(config.plcPort)
            }
        }

        val adsStateRef = ShortByReference()
        val deviceStateRef = ShortByReference()
        var lastError = AdsErrorCode.INTERNAL

        for (probePort in probePorts) {
            val probeAddr = AmsAddrStruct(targetNetId, probePort)
            val result = loadedApi.AdsSyncReadStateReqEx(
                port = openedPort,
                pAddr = probeAddr,
                pAdsState = adsStateRef,
                pDeviceState = deviceStateRef,
            )
            if (result == AdsErrorCode.NO_ERROR) {
                return
            }
            lastError = result
        }

        throw AdsProtocolException(
            errorCode = lastError,
            message = "TwinCAT ADS target $targetNetId is not reachable via TcAdsDll " +
                "(probed ports $probePorts, last ADS error $lastError / 0x${lastError.toString(16)})",
        )
    }

    private fun resolveTargetNetId(amsNetId: String): AmsNetId {
        val parsed = AmsNetId.parse(amsNetId)
        val local = localAmsNetId
        return if (parsed == AmsNetId.LOCAL && local != null) local else parsed
    }

    private fun isEmptyNetId(netId: AmsNetId): Boolean =
        netId.bytes.all { it == 0.toByte() }

    private fun isOfflineError(errorCode: Int): Boolean =
        errorCode == AdsErrorCode.TARGET_PORT_NOT_FOUND ||
            errorCode == AdsErrorCode.TARGET_MACHINE_NOT_FOUND ||
            errorCode == AdsErrorCode.DEVICE_TIMEOUT

    private fun safeClosePort(targetApi: TcAdsDllApi, port: Int) {
        if (port <= 0) return
        try {
            targetApi.AdsPortCloseEx(port)
        } catch (_: Throwable) {
            // Best-effort native port close.
        }
    }

    companion object {
        const val TRANSPORT_NAME: String = "TcAdsDll (JNA IPC)"
        const val DEFAULT_LOGGER_BUFFER_LENGTH: Int = 1024

        internal fun defaultApiLoader(configuredPath: String): TcAdsDllApi? {
            val resolvedPath = ToolchainAutoDetector.resolveTcAdsDll(configuredPath) ?: return null
            return TcAdsDllLoader.load(resolvedPath)
        }
    }
}
