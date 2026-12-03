package de.podolak.tools.twincat.st.ads.protocol

import de.podolak.tools.twincat.st.ads.AdsConnectionConfig
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsLogMessage
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.ads.AdsTransport
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin/JVM implementation of [AdsTransport] speaking the Beckhoff AMS/TCP wire protocol
 * (default TCP port 48898) directly over [java.net.Socket].
 *
 * Features:
 * - Dedicated daemon reader thread framing incoming AMS/TCP packets.
 * - Thread-safe `invokeId` request/response correlation via [CompletableFuture].
 * - Asynchronous dispatching of `DEVICE_NOTIFICATION` frames (`CommandId = 8`) through
 *   [AdsLoggerPacketDecoder] to registered Port-100 logger listeners.
 * - Clean `DELETE_DEVICE_NOTIFICATION` teardown and socket/thread shutdown on [disconnect].
 */
class AdsTcpTransport(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val sourceNetId: AmsNetId = AmsNetId.LOCAL,
    private val sourcePort: Int = DEFAULT_CLIENT_SOURCE_PORT,
) : AdsTransport {

    init {
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be > 0, got $connectTimeoutMs" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be > 0, got $requestTimeoutMs" }
        require(sourcePort in 1..0xFFFF) { "sourcePort out of uint16 range: $sourcePort" }
    }

    override val name: String = "AMS/TCP"

    private val connectionLock = Any()
    private val writeLock = Any()

    private val connected = AtomicBoolean(false)
    private val invokeIdGenerator = AtomicInteger(1)

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var outputStream: OutputStream? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var activeConfig: AdsConnectionConfig? = null

    private val pendingRequests = ConcurrentHashMap<Int, CompletableFuture<AmsPacket>>()
    private val pendingSubscriptionRegistrations = ConcurrentHashMap<Int, (AmsPacket) -> Unit>()
    private val loggerSubscriptions = ConcurrentHashMap<Int, LoggerSubscription>()

    private data class LoggerSubscription(
        val handle: Int,
        val targetNetId: AmsNetId,
        val targetPort: Int,
        val callback: (AdsLogMessage) -> Unit,
    )

    override fun isConnected(): Boolean {
        val currentSocket = socket ?: return false
        return connected.get() && currentSocket.isConnected && !currentSocket.isClosed
    }

    override fun connect(config: AdsConnectionConfig) {
        // Validate AMS NetId format before opening a socket.
        AmsNetId.parse(config.amsNetId)
        require(config.tcpPort in 1..0xFFFF) { "TCP port out of range: ${config.tcpPort}" }
        require(config.loggerPort in 1..0xFFFF) { "Logger port out of range: ${config.loggerPort}" }

        synchronized(connectionLock) {
            if (socket != null || connected.get()) {
                disconnectInternal()?.interrupt()
            }

            val newSocket = Socket()
            try {
                newSocket.tcpNoDelay = true
                newSocket.keepAlive = true
                newSocket.connect(InetSocketAddress(config.host, config.tcpPort), connectTimeoutMs)

                val out = newSocket.getOutputStream()
                socket = newSocket
                outputStream = out
                activeConfig = config
                connected.set(true)

                val thread = Thread(
                    { readerLoop(newSocket) },
                    "twincat-ads-tcp-reader-${config.host}:${config.tcpPort}",
                ).apply {
                    isDaemon = true
                    start()
                }
                readerThread = thread
            } catch (e: Exception) {
                connected.set(false)
                socket = null
                outputStream = null
                activeConfig = null
                readerThread = null
                try {
                    newSocket.close()
                } catch (_: IOException) {
                    // Ignore secondary close failure.
                }
                throw e
            }
        }
    }

    override fun readState(amsNetId: String, port: Int): AdsState {
        val targetNetId = AmsNetId.parse(amsNetId)
        require(port in 1..0xFFFF) { "ADS port out of range: $port" }

        val response = sendRequest(
            targetNetId = targetNetId,
            targetPort = port,
            commandId = AmsCommandId.READ_STATE,
            payload = AmsPacketCodec.encodeReadStateRequest(),
        )

        val headerError = response.header.errorCode
        if (headerError != AdsErrorCode.NO_ERROR) {
            if (isOfflineError(headerError)) {
                return AdsState.OFFLINE
            }
            throw AdsProtocolException(
                errorCode = headerError,
                message = "ADS READ_STATE failed for $amsNetId:$port with AMS error 0x${headerError.toString(16)}",
            )
        }

        val parsed = AmsPacketCodec.decodeReadStateResponse(response.data)
        if (parsed.resultCode != AdsErrorCode.NO_ERROR) {
            if (isOfflineError(parsed.resultCode)) {
                return AdsState.OFFLINE
            }
            throw AdsProtocolException(
                errorCode = parsed.resultCode,
                message = "ADS READ_STATE failed for $amsNetId:$port with ADS error 0x${parsed.resultCode.toString(16)}",
            )
        }

        return parsed.state
    }

    override fun subscribeLogger(onMessage: (AdsLogMessage) -> Unit): AutoCloseable {
        val config = activeConfig
            ?: throw IllegalStateException("ADS/TCP transport is not connected")
        if (!isConnected()) {
            throw IllegalStateException("ADS/TCP transport is not connected")
        }

        val targetNetId = AmsNetId.parse(config.amsNetId)
        val targetPort = config.loggerPort
        val request = AddDeviceNotificationRequest(
            indexGroup = AdsConstants.LOGGER_INDEX_GROUP,
            indexOffset = AdsConstants.LOGGER_INDEX_OFFSET,
            length = DEFAULT_LOGGER_BUFFER_LENGTH,
            transMode = AdsTransmissionMode.ADSTRANS_SERVERCYCLE,
            maxDelayMs = 0,
            cycleTimeMs = 0,
        )
        val requestPayload = AmsPacketCodec.encodeAddDeviceNotificationRequest(request)

        val response = sendRequest(
            targetNetId = targetNetId,
            targetPort = targetPort,
            commandId = AmsCommandId.ADD_DEVICE_NOTIFICATION,
            payload = requestPayload,
            onResponseBeforeComplete = { resp ->
                if (connected.get() &&
                    resp.header.errorCode == AdsErrorCode.NO_ERROR &&
                    resp.data.size >= AddDeviceNotificationResponse.BYTE_LENGTH
                ) {
                    val addResp = AmsPacketCodec.decodeAddDeviceNotificationResponse(resp.data)
                    if (addResp.resultCode == AdsErrorCode.NO_ERROR) {
                        loggerSubscriptions[addResp.handle] = LoggerSubscription(
                            handle = addResp.handle,
                            targetNetId = targetNetId,
                            targetPort = targetPort,
                            callback = onMessage,
                        )
                    }
                }
            },
        )

        val headerError = response.header.errorCode
        if (headerError != AdsErrorCode.NO_ERROR) {
            throw AdsProtocolException(
                errorCode = headerError,
                message = "ADS ADD_DEVICE_NOTIFICATION failed on port $targetPort with AMS error 0x${headerError.toString(16)}",
            )
        }

        val parsed = AmsPacketCodec.decodeAddDeviceNotificationResponse(response.data)
        if (parsed.resultCode != AdsErrorCode.NO_ERROR) {
            throw AdsProtocolException(
                errorCode = parsed.resultCode,
                message = "ADS ADD_DEVICE_NOTIFICATION failed on port $targetPort with ADS error 0x${parsed.resultCode.toString(16)}",
            )
        }

        val handle = parsed.handle
        // Ensure registration even if response hook ran slightly differently; putIfAbsent avoids clobbering.
        loggerSubscriptions.putIfAbsent(
            handle,
            LoggerSubscription(
                handle = handle,
                targetNetId = targetNetId,
                targetPort = targetPort,
                callback = onMessage,
            ),
        )

        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                unsubscribeLogger(handle)
            }
        }
    }

    override fun disconnect() {
        val threadToJoin: Thread? = synchronized(connectionLock) {
            disconnectInternal()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            threadToJoin.interrupt()
            try {
                threadToJoin.join(READER_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun disconnectInternal(): Thread? {
        val activeSubs = loggerSubscriptions.values.toList()
        loggerSubscriptions.clear()

        if (isConnected() && activeSubs.isNotEmpty()) {
            val isReader = Thread.currentThread() === readerThread
            for (sub in activeSubs) {
                sendDeleteNotificationBestEffort(sub, awaitResponse = !isReader)
            }
        }

        connected.set(false)
        failAllPendingRequests(IOException("ADS/TCP transport disconnected"))

        val currentSocket = socket
        socket = null
        outputStream = null
        activeConfig = null
        val currentReader = readerThread
        readerThread = null

        if (currentSocket != null) {
            try {
                currentSocket.close()
            } catch (_: IOException) {
                // Ignore close failures during teardown.
            }
        }
        return currentReader
    }

    private fun unsubscribeLogger(handle: Int) {
        val removed = loggerSubscriptions.remove(handle) ?: return
        if (!isConnected()) {
            return
        }
        val isReader = Thread.currentThread() === readerThread
        sendDeleteNotificationBestEffort(removed, awaitResponse = !isReader)
    }

    private fun sendDeleteNotificationBestEffort(subscription: LoggerSubscription, awaitResponse: Boolean) {
        val payload = AmsPacketCodec.encodeDeleteDeviceNotificationRequest(
            DeleteDeviceNotificationRequest(handle = subscription.handle),
        )
        try {
            if (awaitResponse) {
                sendRequest(
                    targetNetId = subscription.targetNetId,
                    targetPort = subscription.targetPort,
                    commandId = AmsCommandId.DELETE_DEVICE_NOTIFICATION,
                    payload = payload,
                    timeoutMs = minOf(requestTimeoutMs, DISCONNECT_DELETE_TIMEOUT_MS),
                )
            } else {
                writePacketOnly(
                    targetNetId = subscription.targetNetId,
                    targetPort = subscription.targetPort,
                    commandId = AmsCommandId.DELETE_DEVICE_NOTIFICATION,
                    payload = payload,
                )
            }
        } catch (_: IOException) {
            // Best-effort cleanup when connection is closing or remote is unreachable.
        } catch (_: IllegalStateException) {
            // Connection already closed concurrently.
        }
    }

    private fun sendRequest(
        targetNetId: AmsNetId,
        targetPort: Int,
        commandId: Int,
        payload: ByteArray,
        timeoutMs: Long = requestTimeoutMs,
        onResponseBeforeComplete: ((AmsPacket) -> Unit)? = null,
    ): AmsPacket {
        val out = outputStream
        if (!isConnected() || out == null) {
            throw IllegalStateException("ADS/TCP transport is not connected")
        }

        val invokeId = nextInvokeId()
        val packet = AmsPacket.create(
            targetNetId = targetNetId,
            targetPort = targetPort,
            sourceNetId = sourceNetId,
            sourcePort = sourcePort,
            commandId = commandId,
            stateFlags = AmsStateFlags.REQUEST_ADS,
            errorCode = AdsErrorCode.NO_ERROR,
            invokeId = invokeId,
            data = payload,
        )
        val encoded = AmsPacketCodec.encodePacket(packet)
        val future = CompletableFuture<AmsPacket>()

        if (onResponseBeforeComplete != null) {
            pendingSubscriptionRegistrations[invokeId] = onResponseBeforeComplete
        }
        pendingRequests[invokeId] = future

        try {
            synchronized(writeLock) {
                if (!connected.get()) {
                    throw IOException("ADS/TCP transport disconnected before sending request")
                }
                out.write(encoded)
                out.flush()
            }
            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw IOException(
                "ADS request (commandId=$commandId, invokeId=$invokeId) timed out after ${timeoutMs}ms",
                e,
            )
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is IOException) {
                throw cause
            }
            throw IOException("ADS request (commandId=$commandId, invokeId=$invokeId) failed", cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("ADS request (commandId=$commandId, invokeId=$invokeId) interrupted", e)
        } finally {
            pendingRequests.remove(invokeId)
            pendingSubscriptionRegistrations.remove(invokeId)
        }
    }

    private fun writePacketOnly(
        targetNetId: AmsNetId,
        targetPort: Int,
        commandId: Int,
        payload: ByteArray,
    ) {
        val out = outputStream ?: return
        if (!isConnected()) return
        val packet = AmsPacket.create(
            targetNetId = targetNetId,
            targetPort = targetPort,
            sourceNetId = sourceNetId,
            sourcePort = sourcePort,
            commandId = commandId,
            stateFlags = AmsStateFlags.REQUEST_ADS,
            errorCode = AdsErrorCode.NO_ERROR,
            invokeId = nextInvokeId(),
            data = payload,
        )
        val encoded = AmsPacketCodec.encodePacket(packet)
        synchronized(writeLock) {
            if (connected.get()) {
                out.write(encoded)
                out.flush()
            }
        }
    }

    private fun readerLoop(sock: Socket) {
        try {
            val input = sock.getInputStream()
            while (connected.get() && !Thread.currentThread().isInterrupted) {
                val packet = AmsPacketCodec.readPacket(input) ?: break
                handleIncomingPacket(packet)
            }
        } catch (_: IOException) {
            // Expected on socket close during disconnect or remote peer shutdown.
        } catch (_: IllegalArgumentException) {
            // Malformed frame from peer terminates this connection cleanly.
        } finally {
            if (socket === sock) {
                connected.set(false)
                failAllPendingRequests(IOException("ADS/TCP connection closed"))
                try {
                    sock.close()
                } catch (_: IOException) {
                    // Ignore close error on reader exit.
                }
            }
        }
    }

    private fun handleIncomingPacket(packet: AmsPacket) {
        val header = packet.header
        if (AmsStateFlags.isResponse(header.stateFlags)) {
            val hook = pendingSubscriptionRegistrations.remove(header.invokeId)
            if (hook != null) {
                try {
                    hook(packet)
                } catch (_: Throwable) {
                    // Registration failure will be surfaced via response inspection on caller thread.
                }
            }
            pendingRequests.remove(header.invokeId)?.complete(packet)
            return
        }

        if (header.commandId == AmsCommandId.DEVICE_NOTIFICATION) {
            dispatchDeviceNotification(packet)
        }
    }

    private fun dispatchDeviceNotification(packet: AmsPacket) {
        val samples = try {
            AmsPacketCodec.decodeNotificationStream(packet.data)
        } catch (_: IllegalArgumentException) {
            return
        }
        for (sample in samples) {
            if (sample.data.isEmpty()) {
                continue
            }
            val subscription = loggerSubscriptions[sample.handle] ?: continue
            val decoded = try {
                AdsLoggerPacketDecoder.decodeSample(sample)
            } catch (_: Throwable) {
                continue
            }
            try {
                subscription.callback(decoded)
            } catch (_: Throwable) {
                // Isolate listener exceptions so the reader thread stays healthy.
            }
        }
    }

    private fun failAllPendingRequests(failure: IOException) {
        val iterator = pendingRequests.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            pendingSubscriptionRegistrations.remove(entry.key)
            entry.value.completeExceptionally(failure)
        }
    }

    private fun nextInvokeId(): Int {
        while (true) {
            val id = invokeIdGenerator.getAndIncrement()
            if (id != 0) {
                return id
            }
        }
    }

    private fun isOfflineError(errorCode: Int): Boolean =
        errorCode == AdsErrorCode.TARGET_PORT_NOT_FOUND ||
            errorCode == AdsErrorCode.TARGET_MACHINE_NOT_FOUND

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 5_000
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 5_000L
        const val DEFAULT_CLIENT_SOURCE_PORT: Int = 32905
        const val DEFAULT_LOGGER_BUFFER_LENGTH: Int = 1024

        private const val DISCONNECT_DELETE_TIMEOUT_MS: Long = 1_000L
        private const val READER_JOIN_TIMEOUT_MS: Long = 1_500L
    }
}
