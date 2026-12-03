package de.podolak.tools.twincat.st.ads

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.sun.jna.Platform
import de.podolak.tools.twincat.st.ads.native.TcAdsDllJnaTransport
import de.podolak.tools.twincat.st.ads.protocol.AdsTcpTransport
import de.podolak.tools.twincat.st.settings.TcSettingsService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import de.podolak.tools.twincat.st.settings.ToolchainAutoDetector
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Core project-independent TwinCAT ADS runtime monitoring engine.
 *
 * Responsibilities:
 * - Transport selection (`AUTO`: native `TcAdsDll.dll` JNA IPC on Windows with clean fallback to
 *   pure-JVM `AMS/TCP`; explicit `TC_ADS_DLL_JNA`, `AMS_TCP`, or `DISABLED`).
 * - Live health polling of PLC runtime port (default `851`) and TwinCAT System Service port (`10000`).
 * - Port-100 (`AMSPORT_LOGGER`) device notification subscription with automatic re-subscription
 *   after runtime restarts or mode transitions.
 * - Automatic reconnect with exponential backoff (`2s -> 4s -> 8s -> 16s -> max 30s`) on a single
 *   daemon [ScheduledExecutorService].
 * - Bounded in-memory log ring buffer (default max `2000` entries) and thread-safe listener fan-out.
 */
class AdsRuntimeMonitorEngine(
    private val jnaTransportFactory: () -> AdsTransport = { TcAdsDllJnaTransport() },
    private val tcpTransportFactory: () -> AdsTransport = { AdsTcpTransport() },
    private val tcAdsDllResolver: (String) -> Path? = { path -> ToolchainAutoDetector.resolveTcAdsDll(path) },
    private val isWindowsProvider: () -> Boolean = Platform::isWindows,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val maxLogBufferSize: Int = DEFAULT_MAX_LOG_BUFFER_SIZE,
    private val autoReconnectEnabledProvider: () -> Boolean = { true },
    private val clock: () -> Instant = Instant::now,
    private val threadName: String = DEFAULT_THREAD_NAME,
) : AutoCloseable {

    init {
        require(pollIntervalMs > 0L) { "pollIntervalMs must be > 0, got $pollIntervalMs" }
        require(initialBackoffMs > 0L) { "initialBackoffMs must be > 0, got $initialBackoffMs" }
        require(maxBackoffMs >= initialBackoffMs) {
            "maxBackoffMs ($maxBackoffMs) must be >= initialBackoffMs ($initialBackoffMs)"
        }
        require(maxLogBufferSize > 0) { "maxLogBufferSize must be > 0, got $maxLogBufferSize" }
    }

    private sealed interface ConnectOutcome {
        data class Connected(val transport: AdsTransport) : ConnectOutcome
        data class Failed(val transportName: String, val errorMessage: String) : ConnectOutcome
    }

    private val stateLock = Any()
    private val logBufferLock = Any()

    private val disposed = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val consecutiveFailures = AtomicInteger(0)
    private val connectAttempts = AtomicInteger(0)
    private val hasConfiguredConnection = AtomicBoolean(false)

    private val lastConfig = AtomicReference(AdsConnectionConfig())
    private val activeTransport = AtomicReference<AdsTransport?>(null)
    private val activeLoggerSubscription = AtomicReference<AutoCloseable?>(null)
    private val scheduledTask = AtomicReference<ScheduledFuture<*>?>(null)

    private val currentStatusRef = AtomicReference(
        AdsRuntimeStatus(
            connected = false,
            transportName = TRANSPORT_NONE,
            amsNetId = AdsConstants.LOCAL_AMS_NET_ID,
            plcPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            plcState = AdsState.OFFLINE,
            systemState = AdsState.OFFLINE,
            lastError = null,
        ),
    )

    private val logBuffer = ArrayDeque<AdsLogMessage>(minOf(maxLogBufferSize, 256))
    private val logListeners = CopyOnWriteArrayList<(AdsLogMessage) -> Unit>()
    private val statusListeners = CopyOnWriteArrayList<(AdsRuntimeStatus) -> Unit>()

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, threadName).apply {
            isDaemon = true
        }
    }

    internal val connectAttemptCount: Int
        get() = connectAttempts.get()

    internal val currentConsecutiveFailures: Int
        get() = consecutiveFailures.get()

    internal val isConfigured: Boolean
        get() = hasConfiguredConnection.get()

    /**
     * Registers a listener notified on every incoming or synthetic [AdsLogMessage].
     *
     * @return an idempotent unsubscribe callback.
     */
    fun addLogListener(listener: (AdsLogMessage) -> Unit): () -> Unit {
        if (disposed.get()) {
            return {}
        }
        logListeners.add(listener)
        val removed = AtomicBoolean(false)
        return {
            if (removed.compareAndSet(false, true)) {
                logListeners.remove(listener)
            }
        }
    }

    /**
     * Registers a listener notified whenever [AdsRuntimeStatus] changes.
     *
     * @return an idempotent unsubscribe callback.
     */
    fun addStatusListener(listener: (AdsRuntimeStatus) -> Unit): () -> Unit {
        if (disposed.get()) {
            return {}
        }
        statusListeners.add(listener)
        val removed = AtomicBoolean(false)
        return {
            if (removed.compareAndSet(false, true)) {
                statusListeners.remove(listener)
            }
        }
    }

    /**
     * Returns an immutable chronological snapshot of the buffered ADS logger messages
     * (at most [maxLogBufferSize], default `2000`).
     */
    fun getRecentLogs(): List<AdsLogMessage> = synchronized(logBufferLock) {
        logBuffer.toList()
    }

    /**
     * Clears all entries from the in-memory log ring buffer.
     */
    fun clearLogs() {
        synchronized(logBufferLock) {
            logBuffer.clear()
        }
    }

    /**
     * Returns the latest monitored [AdsRuntimeStatus] snapshot.
     */
    fun currentStatus(): AdsRuntimeStatus = currentStatusRef.get()

    /**
     * Initiates an asynchronous connection to the TwinCAT runtime configured by [config].
     * Any previous connection or pending backoff timer is cleanly torn down first.
     */
    fun connect(config: AdsConnectionConfig = AdsConnectionConfig()) {
        if (disposed.get()) return
        lastConfig.set(config)
        hasConfiguredConnection.set(true)
        consecutiveFailures.set(0)

        val gen: Long
        var disabledStatusToNotify: AdsRuntimeStatus? = null
        synchronized(stateLock) {
            if (disposed.get()) return
            gen = sessionGeneration.incrementAndGet()
            scheduledTask.getAndSet(null)?.cancel(false)

            if (config.transportMode == AdsTransportMode.DISABLED) {
                val disabledStatus = AdsRuntimeStatus(
                    connected = false,
                    transportName = TRANSPORT_DISABLED,
                    amsNetId = config.amsNetId,
                    plcPort = config.plcPort,
                    plcState = AdsState.OFFLINE,
                    systemState = AdsState.OFFLINE,
                    lastError = null,
                )
                val previous = currentStatusRef.getAndSet(disabledStatus)
                if (previous != disabledStatus) {
                    disabledStatusToNotify = disabledStatus
                }
            }
        }

        teardownActiveTransport()

        if (config.transportMode == AdsTransportMode.DISABLED) {
            disabledStatusToNotify?.let(::notifyStatusListeners)
            return
        }

        scheduleTask(gen, 0L) {
            attemptConnect(gen, config)
        }
    }

    /**
     * Disconnects the active ADS transport, stops health polling, and cancels automatic reconnects
     * until [connect] or [reconnectNow] is invoked again.
     */
    fun disconnect() {
        var offlineStatusToNotify: AdsRuntimeStatus? = null
        synchronized(stateLock) {
            sessionGeneration.incrementAndGet()
            scheduledTask.getAndSet(null)?.cancel(false)
            consecutiveFailures.set(0)

            val prev = currentStatusRef.get()
            val cfg = lastConfig.get()
            val offlineStatus = AdsRuntimeStatus(
                connected = false,
                transportName = if (cfg.transportMode == AdsTransportMode.DISABLED) {
                    TRANSPORT_DISABLED
                } else {
                    prev.transportName.ifBlank { TRANSPORT_NONE }
                },
                amsNetId = cfg.amsNetId,
                plcPort = cfg.plcPort,
                plcState = AdsState.OFFLINE,
                systemState = AdsState.OFFLINE,
                lastError = null,
            )
            val previous = currentStatusRef.getAndSet(offlineStatus)
            if (previous != offlineStatus) {
                offlineStatusToNotify = offlineStatus
            }
        }

        teardownActiveTransport()
        offlineStatusToNotify?.let(::notifyStatusListeners)
    }

    /**
     * Immediately resets exponential backoff and reconnects using the most recent [AdsConnectionConfig].
     */
    fun reconnectNow() {
        connect(lastConfig.get())
    }

    /**
     * Emits a synthetic [AdsLogMessage] directly into the ring buffer and notifies all log listeners.
     * Useful for UI demo / offline diagnostic testing without a live TwinCAT XAR runtime.
     */
    fun emitSyntheticLog(
        severity: AdsLogSeverity,
        senderName: String,
        message: String,
        senderPort: Int = AdsConstants.AMSPORT_PLC_RUNTIME_1,
    ): AdsLogMessage {
        val logMessage = AdsLogMessage(
            timestamp = clock(),
            severity = severity,
            msgCtrlMask = severityToCtrlMask(severity),
            senderPort = senderPort,
            senderName = senderName,
            message = message,
            rawHex = null,
        )
        handleIncomingLog(logMessage)
        return logMessage
    }

    override fun close() {
        if (!disposed.compareAndSet(false, true)) {
            return
        }
        synchronized(stateLock) {
            sessionGeneration.incrementAndGet()
            scheduledTask.getAndSet(null)?.cancel(false)
        }
        teardownActiveTransport()
        executor.shutdownNow()
        logListeners.clear()
        statusListeners.clear()
    }

    private fun attemptConnect(gen: Long, config: AdsConnectionConfig) {
        if (disposed.get() || sessionGeneration.get() != gen) return
        if (config.transportMode == AdsTransportMode.DISABLED) return

        connectAttempts.incrementAndGet()

        val outcome = connectWithStrategy(config)
        if (disposed.get() || sessionGeneration.get() != gen) {
            if (outcome is ConnectOutcome.Connected) {
                safeDisconnect(outcome.transport)
            }
            return
        }

        when (outcome) {
            is ConnectOutcome.Failed -> {
                publishStatusIfGenerationMatches(
                    gen = gen,
                    newStatus = AdsRuntimeStatus(
                        connected = false,
                        transportName = outcome.transportName,
                        amsNetId = config.amsNetId,
                        plcPort = config.plcPort,
                        plcState = AdsState.OFFLINE,
                        systemState = AdsState.OFFLINE,
                        lastError = outcome.errorMessage,
                    ),
                )
                scheduleReconnectIfEnabled(gen, config)
            }

            is ConnectOutcome.Connected -> {
                val transport = outcome.transport
                val effectiveAmsNetId = (transport as? TcAdsDllJnaTransport)?.resolvedAmsNetId ?: config.amsNetId

                val initialPlcState: AdsState
                val initialSystemState: AdsState
                try {
                    initialPlcState = transport.readState(effectiveAmsNetId, config.plcPort)
                    initialSystemState = transport.readState(effectiveAmsNetId, AdsConstants.AMSPORT_SYSTEM_SERVICE)
                } catch (t: Throwable) {
                    safeDisconnect(transport)
                    if (disposed.get() || sessionGeneration.get() != gen) return
                    publishStatusIfGenerationMatches(
                        gen = gen,
                        newStatus = AdsRuntimeStatus(
                            connected = false,
                            transportName = transport.name,
                            amsNetId = effectiveAmsNetId,
                            plcPort = config.plcPort,
                            plcState = AdsState.OFFLINE,
                            systemState = AdsState.OFFLINE,
                            lastError = describeError(t),
                        ),
                    )
                    scheduleReconnectIfEnabled(gen, config)
                    return
                }

                var loggerSub: AutoCloseable? = null
                var loggerError: String? = null
                val bothOffline = initialPlcState == AdsState.OFFLINE && initialSystemState == AdsState.OFFLINE
                if (!bothOffline) {
                    try {
                        loggerSub = transport.subscribeLogger { msg -> handleIncomingLog(msg) }
                    } catch (t: Throwable) {
                        if (!transport.isConnected()) {
                            safeDisconnect(transport)
                            if (disposed.get() || sessionGeneration.get() != gen) return
                            publishStatusIfGenerationMatches(
                                gen = gen,
                                newStatus = AdsRuntimeStatus(
                                    connected = false,
                                    transportName = transport.name,
                                    amsNetId = effectiveAmsNetId,
                                    plcPort = config.plcPort,
                                    plcState = AdsState.OFFLINE,
                                    systemState = AdsState.OFFLINE,
                                    lastError = describeError(t),
                                ),
                            )
                            scheduleReconnectIfEnabled(gen, config)
                            return
                        }
                        loggerError = "Port ${config.loggerPort} logger subscription failed: ${describeError(t)}"
                    }
                }

                val installed = synchronized(stateLock) {
                    if (disposed.get() || sessionGeneration.get() != gen) {
                        false
                    } else {
                        activeTransport.set(transport)
                        activeLoggerSubscription.set(loggerSub)
                        true
                    }
                }
                if (!installed) {
                    safeClose(loggerSub)
                    safeDisconnect(transport)
                    return
                }

                consecutiveFailures.set(0)
                publishStatusIfGenerationMatches(
                    gen = gen,
                    newStatus = AdsRuntimeStatus(
                        connected = !bothOffline,
                        transportName = transport.name,
                        amsNetId = effectiveAmsNetId,
                        plcPort = config.plcPort,
                        plcState = initialPlcState,
                        systemState = initialSystemState,
                        lastError = loggerError,
                    ),
                )
                scheduleNextPoll(gen, config, effectiveAmsNetId)
            }
        }
    }

    private fun connectWithStrategy(config: AdsConnectionConfig): ConnectOutcome {
        return when (config.transportMode) {
            AdsTransportMode.DISABLED -> ConnectOutcome.Failed(TRANSPORT_DISABLED, "ADS monitoring disabled")

            AdsTransportMode.TC_ADS_DLL_JNA -> {
                if (!isWindowsProvider()) {
                    return ConnectOutcome.Failed(
                        transportName = TcAdsDllJnaTransport.TRANSPORT_NAME,
                        errorMessage = "TcAdsDll.dll JNA IPC transport is only supported on Windows",
                    )
                }
                tryConnectTransport(jnaTransportFactory, config)
            }

            AdsTransportMode.AMS_TCP -> tryConnectTransport(tcpTransportFactory, config)

            AdsTransportMode.AUTO -> {
                var jnaFailureNote: String? = null
                if (isWindowsProvider()) {
                    val resolvedDll: Path? = try {
                        tcAdsDllResolver(config.tcAdsDllPath)
                    } catch (t: Throwable) {
                        jnaFailureNote = describeError(t)
                        null
                    }
                    if (resolvedDll != null) {
                        when (val jnaOutcome = tryConnectTransport(jnaTransportFactory, config)) {
                            is ConnectOutcome.Connected -> return jnaOutcome
                            is ConnectOutcome.Failed -> {
                                jnaFailureNote = "${jnaOutcome.transportName}: ${jnaOutcome.errorMessage}"
                            }
                        }
                    } else if (jnaFailureNote == null) {
                        jnaFailureNote = "TcAdsDll.dll not found"
                    }
                }

                when (val tcpOutcome = tryConnectTransport(tcpTransportFactory, config)) {
                    is ConnectOutcome.Connected -> tcpOutcome
                    is ConnectOutcome.Failed -> {
                        val combinedMessage = if (jnaFailureNote != null) {
                            "${tcpOutcome.transportName}: ${tcpOutcome.errorMessage} (JNA fallback: $jnaFailureNote)"
                        } else {
                            "${tcpOutcome.transportName}: ${tcpOutcome.errorMessage}"
                        }
                        ConnectOutcome.Failed(
                            transportName = tcpOutcome.transportName,
                            errorMessage = combinedMessage,
                        )
                    }
                }
            }
        }
    }

    private fun tryConnectTransport(
        factory: () -> AdsTransport,
        config: AdsConnectionConfig,
    ): ConnectOutcome {
        var transport: AdsTransport? = null
        return try {
            val created = factory()
            transport = created
            created.connect(config)
            ConnectOutcome.Connected(created)
        } catch (t: Throwable) {
            safeDisconnect(transport)
            ConnectOutcome.Failed(
                transportName = transport?.name ?: transportLabelFor(config.transportMode),
                errorMessage = describeError(t),
            )
        }
    }

    private fun pollHealth(gen: Long, config: AdsConnectionConfig, effectiveAmsNetId: String) {
        if (disposed.get() || sessionGeneration.get() != gen) return
        val transport = activeTransport.get() ?: return

        if (!transport.isConnected()) {
            handleConnectionLost(gen, config, "ADS transport connection lost")
            return
        }

        val newPlcState: AdsState
        val newSystemState: AdsState
        try {
            newPlcState = transport.readState(effectiveAmsNetId, config.plcPort)
            newSystemState = transport.readState(effectiveAmsNetId, AdsConstants.AMSPORT_SYSTEM_SERVICE)
        } catch (t: Throwable) {
            if (disposed.get() || sessionGeneration.get() != gen) return
            handleConnectionLost(gen, config, describeError(t))
            return
        }

        if (disposed.get() || sessionGeneration.get() != gen) return

        val previousStatus = currentStatusRef.get()
        val bothOffline = newPlcState == AdsState.OFFLINE && newSystemState == AdsState.OFFLINE
        val runtimeRestarted = shouldResubscribeLogger(
            previousPlcState = previousStatus.plcState,
            currentPlcState = newPlcState,
            previousSystemState = previousStatus.systemState,
            currentSystemState = newSystemState,
        )

        var loggerError: String? = null
        if (bothOffline) {
            safeClose(activeLoggerSubscription.getAndSet(null))
        } else if (activeLoggerSubscription.get() == null || runtimeRestarted) {
            safeClose(activeLoggerSubscription.getAndSet(null))
            try {
                val newSub = transport.subscribeLogger { msg -> handleIncomingLog(msg) }
                val stored = synchronized(stateLock) {
                    if (disposed.get() || sessionGeneration.get() != gen) {
                        false
                    } else {
                        activeLoggerSubscription.set(newSub)
                        true
                    }
                }
                if (!stored) {
                    safeClose(newSub)
                    return
                }
            } catch (t: Throwable) {
                if (disposed.get() || sessionGeneration.get() != gen) return
                if (!transport.isConnected()) {
                    handleConnectionLost(gen, config, describeError(t))
                    return
                }
                loggerError = "Port ${config.loggerPort} logger re-subscription failed: ${describeError(t)}"
            }
        }

        publishStatusIfGenerationMatches(
            gen = gen,
            newStatus = AdsRuntimeStatus(
                connected = !bothOffline,
                transportName = transport.name,
                amsNetId = effectiveAmsNetId,
                plcPort = config.plcPort,
                plcState = newPlcState,
                systemState = newSystemState,
                lastError = loggerError,
            ),
        )

        scheduleNextPoll(gen, config, effectiveAmsNetId)
    }

    private fun handleConnectionLost(gen: Long, config: AdsConnectionConfig, errorMessage: String) {
        if (disposed.get() || sessionGeneration.get() != gen) return
        val transportName = activeTransport.get()?.name
            ?: currentStatusRef.get().transportName.ifBlank { transportLabelFor(config.transportMode) }
        teardownActiveTransport()
        publishStatusIfGenerationMatches(
            gen = gen,
            newStatus = AdsRuntimeStatus(
                connected = false,
                transportName = transportName,
                amsNetId = config.amsNetId,
                plcPort = config.plcPort,
                plcState = AdsState.OFFLINE,
                systemState = AdsState.OFFLINE,
                lastError = errorMessage,
            ),
        )
        scheduleReconnectIfEnabled(gen, config)
    }

    private fun scheduleNextPoll(gen: Long, config: AdsConnectionConfig, effectiveAmsNetId: String) {
        scheduleTask(gen, pollIntervalMs) {
            pollHealth(gen, config, effectiveAmsNetId)
        }
    }

    private fun scheduleReconnectIfEnabled(gen: Long, config: AdsConnectionConfig) {
        if (disposed.get() || sessionGeneration.get() != gen) return
        if (config.transportMode == AdsTransportMode.DISABLED) return
        if (!autoReconnectEnabledProvider()) return

        val failureCount = consecutiveFailures.incrementAndGet()
        val delayMs = computeBackoffDelayMs(
            failureCount = failureCount,
            initialDelayMs = initialBackoffMs,
            maxDelayMs = maxBackoffMs,
        )
        scheduleTask(gen, delayMs) {
            attemptConnect(gen, config)
        }
    }

    private fun scheduleTask(gen: Long, delayMs: Long, task: () -> Unit) {
        synchronized(stateLock) {
            if (disposed.get() || sessionGeneration.get() != gen) return
            scheduledTask.getAndSet(null)?.cancel(false)
            try {
                val future = executor.schedule(
                    {
                        if (!disposed.get() && sessionGeneration.get() == gen) {
                            try {
                                task()
                            } catch (t: Throwable) {
                                LOG.warn("Unexpected error in TwinCAT ADS monitor background task", t)
                            }
                        }
                    },
                    delayMs,
                    TimeUnit.MILLISECONDS,
                )
                scheduledTask.set(future)
            } catch (_: RejectedExecutionException) {
                // Executor was shut down concurrently during dispose/close.
            }
        }
    }

    private fun handleIncomingLog(message: AdsLogMessage) {
        synchronized(logBufferLock) {
            while (logBuffer.size >= maxLogBufferSize) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(message)
        }
        for (listener in logListeners) {
            try {
                listener(message)
            } catch (t: Throwable) {
                LOG.warn("ADS log listener threw an exception", t)
            }
        }
    }

    private fun publishStatusIfGenerationMatches(gen: Long, newStatus: AdsRuntimeStatus) {
        val changed = synchronized(stateLock) {
            if (disposed.get() || sessionGeneration.get() != gen) {
                return
            }
            val previous = currentStatusRef.getAndSet(newStatus)
            previous != newStatus
        }
        if (changed) {
            notifyStatusListeners(newStatus)
        }
    }

    private fun notifyStatusListeners(status: AdsRuntimeStatus) {
        for (listener in statusListeners) {
            try {
                listener(status)
            } catch (t: Throwable) {
                LOG.warn("ADS runtime status listener threw an exception", t)
            }
        }
    }

    private fun teardownActiveTransport() {
        val sub = activeLoggerSubscription.getAndSet(null)
        val transport = activeTransport.getAndSet(null)
        safeClose(sub)
        safeDisconnect(transport)
    }

    private fun safeClose(closeable: AutoCloseable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
    }

    private fun safeDisconnect(transport: AdsTransport?) {
        if (transport == null) return
        try {
            transport.disconnect()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
    }

    private fun transportLabelFor(mode: AdsTransportMode): String = when (mode) {
        AdsTransportMode.AUTO -> "Auto"
        AdsTransportMode.TC_ADS_DLL_JNA -> TcAdsDllJnaTransport.TRANSPORT_NAME
        AdsTransportMode.AMS_TCP -> "AMS/TCP"
        AdsTransportMode.DISABLED -> TRANSPORT_DISABLED
    }

    private fun describeError(t: Throwable): String {
        val msg = t.message?.takeIf { it.isNotBlank() }
        return msg ?: t::class.simpleName ?: "Unknown ADS error"
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS: Long = 2_000L
        const val DEFAULT_INITIAL_BACKOFF_MS: Long = 2_000L
        const val DEFAULT_MAX_BACKOFF_MS: Long = 30_000L
        const val DEFAULT_MAX_LOG_BUFFER_SIZE: Int = 2_000

        const val TRANSPORT_NONE: String = "Disconnected"
        const val TRANSPORT_DISABLED: String = "Disabled"
        private const val DEFAULT_THREAD_NAME: String = "twincat-ads-runtime-monitor"

        private val LOG: Logger = Logger.getInstance(AdsRuntimeMonitorEngine::class.java)

        /**
         * Computes exponential reconnect backoff delay (`2s -> 4s -> 8s -> 16s -> max 30s`).
         */
        internal fun computeBackoffDelayMs(
            failureCount: Int,
            initialDelayMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
            maxDelayMs: Long = DEFAULT_MAX_BACKOFF_MS,
        ): Long {
            if (failureCount <= 1) {
                return minOf(initialDelayMs, maxDelayMs)
            }
            var delay = initialDelayMs
            repeat(minOf(failureCount - 1, 30)) {
                if (delay >= maxDelayMs) {
                    return maxDelayMs
                }
                delay = if (delay > Long.MAX_VALUE / 2L) maxDelayMs else minOf(delay * 2L, maxDelayMs)
            }
            return minOf(delay, maxDelayMs)
        }

        /**
         * Determines whether Port-100 logger notification handles should be re-registered
         * following a TwinCAT runtime restart, offline recovery, or Config-to-Run transition.
         */
        internal fun shouldResubscribeLogger(
            previousPlcState: AdsState,
            currentPlcState: AdsState,
            previousSystemState: AdsState,
            currentSystemState: AdsState,
        ): Boolean {
            val systemRecovered = isInactiveOrRestartState(previousSystemState) &&
                isOperationalState(currentSystemState)
            val systemModeSwitchedToRun = previousSystemState == AdsState.CONFIG &&
                currentSystemState == AdsState.RUN
            val plcRecoveredFromOffline = isInactiveOrRestartState(previousPlcState) &&
                (currentPlcState == AdsState.RUN || currentPlcState == AdsState.START)
            return systemRecovered || systemModeSwitchedToRun || plcRecoveredFromOffline
        }

        private fun isInactiveOrRestartState(state: AdsState): Boolean = when (state) {
            AdsState.OFFLINE,
            AdsState.INVALID,
            AdsState.RESET,
            AdsState.INIT,
            AdsState.SHUTDOWN,
            AdsState.RECONFIG,
            AdsState.POWERFAILURE,
            AdsState.ERROR -> true
            else -> false
        }

        private fun isOperationalState(state: AdsState): Boolean = when (state) {
            AdsState.RUN,
            AdsState.START,
            AdsState.CONFIG,
            AdsState.STOP,
            AdsState.IDLE -> true
            else -> false
        }

        internal fun severityToCtrlMask(severity: AdsLogSeverity): Int = when (severity) {
            AdsLogSeverity.ERROR -> AdsConstants.ADSLOG_MSGTYPE_ERROR or AdsConstants.ADSLOG_MSGTYPE_STRING
            AdsLogSeverity.WARN -> AdsConstants.ADSLOG_MSGTYPE_WARN or AdsConstants.ADSLOG_MSGTYPE_STRING
            AdsLogSeverity.HINT -> AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING
            AdsLogSeverity.LOG -> AdsConstants.ADSLOG_MSGTYPE_LOG or AdsConstants.ADSLOG_MSGTYPE_STRING
            AdsLogSeverity.UNKNOWN -> AdsConstants.ADSLOG_MSGTYPE_STRING
        }
    }
}

/**
 * Project-level IntelliJ service managing live TwinCAT 3.1 ADS runtime health monitoring
 * (PLC port `851` & System port `10000`), Port-100 ADS logger streaming, automatic transport
 * fallback (`TcAdsDll.dll` JNA IPC -> `AMS/TCP`), exponential backoff reconnect, and UI fan-out.
 */
@Service(Service.Level.PROJECT)
class AdsRuntimeMonitorService private constructor(
    internal val engine: AdsRuntimeMonitorEngine,
    private val settingsProvider: () -> TcSettingsState?,
) : Disposable {

    constructor(project: Project) : this(
        engine = AdsRuntimeMonitorEngine(
            pollIntervalMs = readAppSettingsOrNull()?.adsPollIntervalMs?.toLong()?.coerceAtLeast(250L)
                ?: AdsRuntimeMonitorEngine.DEFAULT_POLL_INTERVAL_MS,
            autoReconnectEnabledProvider = { readAppSettingsOrNull()?.adsAutoReconnect ?: true },
            threadName = "twincat-ads-monitor-${project.name}",
        ),
        settingsProvider = ::readAppSettingsOrNull,
    )

    fun addLogListener(listener: (AdsLogMessage) -> Unit): () -> Unit =
        engine.addLogListener(listener)

    fun addLogListener(parentDisposable: Disposable, listener: (AdsLogMessage) -> Unit) {
        val unsubscribe = engine.addLogListener(listener)
        if (!Disposer.tryRegister(parentDisposable, Disposable { unsubscribe() })) {
            unsubscribe()
        }
    }

    fun addStatusListener(listener: (AdsRuntimeStatus) -> Unit): () -> Unit =
        engine.addStatusListener(listener)

    fun addStatusListener(parentDisposable: Disposable, listener: (AdsRuntimeStatus) -> Unit) {
        val unsubscribe = engine.addStatusListener(listener)
        if (!Disposer.tryRegister(parentDisposable, Disposable { unsubscribe() })) {
            unsubscribe()
        }
    }

    fun getRecentLogs(): List<AdsLogMessage> = engine.getRecentLogs()

    fun clearLogs() {
        engine.clearLogs()
    }

    fun currentStatus(): AdsRuntimeStatus = engine.currentStatus()

    fun connect(config: AdsConnectionConfig = defaultConnectionConfig()) {
        engine.connect(config)
    }

    fun disconnect() {
        engine.disconnect()
    }

    fun reconnectNow() {
        if (engine.isConfigured) {
            engine.reconnectNow()
        } else {
            engine.connect(defaultConnectionConfig())
        }
    }

    fun emitSyntheticLog(
        severity: AdsLogSeverity,
        senderName: String,
        message: String,
        senderPort: Int = AdsConstants.AMSPORT_PLC_RUNTIME_1,
    ): AdsLogMessage = engine.emitSyntheticLog(
        severity = severity,
        senderName = senderName,
        message = message,
        senderPort = senderPort,
    )

    override fun dispose() {
        engine.close()
    }

    private fun defaultConnectionConfig(): AdsConnectionConfig =
        settingsProvider()?.toAdsConnectionConfig() ?: AdsConnectionConfig()

    companion object {
        @JvmStatic
        fun getInstance(project: Project): AdsRuntimeMonitorService = project.service()

        internal fun createForTesting(
            engine: AdsRuntimeMonitorEngine,
            settingsProvider: () -> TcSettingsState? = { null },
        ): AdsRuntimeMonitorService = AdsRuntimeMonitorService(
            engine = engine,
            settingsProvider = settingsProvider,
        )

        private fun readAppSettingsOrNull(): TcSettingsState? {
            val app = ApplicationManager.getApplication() ?: return null
            return try {
                app.getService(TcSettingsService::class.java)?.currentState
            } catch (_: Throwable) {
                null
            }
        }
    }
}
