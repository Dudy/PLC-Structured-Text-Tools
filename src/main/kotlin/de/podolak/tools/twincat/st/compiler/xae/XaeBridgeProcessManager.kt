package de.podolak.tools.twincat.st.compiler.xae

import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.XaeBridgeClient
import de.podolak.tools.twincat.st.compiler.XaeBridgeResponse
import de.podolak.tools.twincat.st.compiler.XaeBridgeStatus
import de.podolak.tools.twincat.st.settings.TcSettingsState
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Process abstraction for the persistent TwinCAT XAE bridge worker.
 *
 * Allows injecting an in-memory mock worker in unit tests without spawning PowerShell or TwinCAT XAE.
 */
interface XaeWorkerProcess {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    val isAlive: Boolean

    fun destroyForcibly()
}

/**
 * [XaeWorkerProcess] backed by an operating system [Process].
 */
class SystemXaeWorkerProcess(
    private val process: Process,
) : XaeWorkerProcess {
    override val stdin: OutputStream
        get() = process.outputStream

    override val stdout: InputStream
        get() = process.inputStream

    override val stderr: InputStream
        get() = process.errorStream

    override val isAlive: Boolean
        get() = process.isAlive

    override fun destroyForcibly() {
        process.destroyForcibly()
    }

    internal fun waitForExit(timeoutMs: Long): Boolean =
        process.waitFor(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
}

/**
 * Thread-safe manager for the persistent TwinCAT 3.1.4026 XAE Automation Bridge PowerShell worker.
 *
 * Features:
 * - Lazy startup on first command and deterministic content-hashed script extraction.
 * - Single-flight serialized command execution via [ReentrantLock].
 * - Live streaming of `{"type":"log",...}` events to caller callbacks before the final response.
 * - Per-command timeout enforcement, out-of-band [cancelCurrentCommand], automatic crash recovery on
 *   subsequent calls, and graceful `quit` shutdown in [close].
 */
class XaeBridgeProcessManager(
    private val settingsProvider: () -> TcSettingsState = { TcSettingsState() },
    private val scriptDirectory: Path = defaultScriptDirectory(),
    private val commandTimeoutMs: Long? = null,
    private val quickCommandTimeoutMs: Long = DEFAULT_QUICK_COMMAND_TIMEOUT_MS,
    private val quitTimeoutMs: Long = DEFAULT_QUIT_TIMEOUT_MS,
    private val processStarter: (Path) -> XaeWorkerProcess = { scriptPath ->
        defaultProcessStarter(settingsProvider().powerShellPath, scriptPath)
    },
) : XaeBridgeClient {

    private val commandLock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    private val commandInFlight = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val activeSession = AtomicReference<WorkerSession?>(null)
    private val currentReadFuture = AtomicReference<Future<String?>?>(null)
    private val sessionIdCounter = AtomicLong(0L)

    @Volatile
    private var extractedScriptPath: Path? = null

    /**
     * Returns `true` if a bridge worker process is currently started and alive.
     */
    val isWorkerRunning: Boolean
        get() = activeSession.get()?.process?.isAlive == true

    /**
     * Extracts `/scripts/twincat_xae_bridge.ps1` deterministically into [scriptDirectory] using its
     * SHA-256 content hash so concurrent sessions share the immutable script file safely.
     */
    fun extractBridgeScript(): Path {
        val cached = extractedScriptPath
        if (cached != null && Files.isRegularFile(cached)) {
            return cached
        }

        val scriptBytes = loadBridgeScriptBytes()
        val hashPrefix = sha256Hex(scriptBytes).substring(0, 16)
        Files.createDirectories(scriptDirectory)
        val targetPath = scriptDirectory.resolve("twincat_xae_bridge-$hashPrefix.ps1")

        if (Files.isRegularFile(targetPath) && hasIdenticalContent(targetPath, scriptBytes)) {
            extractedScriptPath = targetPath
            return targetPath
        }

        val tempFile = Files.createTempFile(scriptDirectory, "twincat_xae_bridge-", ".tmp")
        try {
            Files.write(tempFile, scriptBytes)
            try {
                Files.move(
                    tempFile,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (ex: IOException) {
            runCatching { Files.deleteIfExists(tempFile) }
            if (Files.isRegularFile(targetPath) && hasIdenticalContent(targetPath, scriptBytes)) {
                extractedScriptPath = targetPath
                return targetPath
            }
            throw ex
        }

        extractedScriptPath = targetPath
        return targetPath
    }

    /**
     * Sends a lightweight `ping` health check to the persistent worker process.
     */
    fun ping(): XaeBridgeResponse = executeCommand(
        request = XaeBridgeRequest(command = CMD_PING),
        onLog = {},
    )

    override fun status(): XaeBridgeStatus {
        if (closed.get()) {
            return XaeBridgeStatus(
                connected = false,
                mode = "CLOSED",
                lastError = "XAE bridge client is closed.",
            )
        }
        val response = executeCommand(
            request = XaeBridgeRequest(command = CMD_STATUS),
            onLog = {},
        )
        return XaeBridgeProtocol.toBridgeStatus(response)
    }

    override fun attachOrOpen(
        solutionPath: String,
        preferRot: Boolean,
    ): XaeBridgeResponse {
        val settings = settingsProvider()
        val params = LinkedHashMap<String, Any?>(3)
        params["solutionPath"] = solutionPath
        params["preferRot"] = preferRot
        params["dteProgId"] = settings.xaeDteProgId.ifBlank { DEFAULT_DTE_PROG_ID }

        return executeCommand(
            request = XaeBridgeRequest(command = CMD_ATTACH_OR_OPEN, params = params),
            onLog = {},
        )
    }

    override fun build(
        solutionPath: String,
        plcProjPath: String?,
        rebuild: Boolean,
        configuration: String,
        platform: String,
        onLog: (String) -> Unit,
    ): XaeBridgeResponse {
        val settings = settingsProvider()
        val preferRot = settings.preferRunningXaeRot &&
            settings.compilerBackendMode != CompilerBackendMode.XAE_HEADLESS

        val params = LinkedHashMap<String, Any?>(7)
        params["solutionPath"] = solutionPath
        if (!plcProjPath.isNullOrBlank()) {
            params["plcProjPath"] = plcProjPath
        }
        params["rebuild"] = rebuild
        params["configuration"] = configuration
        params["platform"] = platform
        params["preferRot"] = preferRot
        params["dteProgId"] = settings.xaeDteProgId.ifBlank { DEFAULT_DTE_PROG_ID }

        return executeCommand(
            request = XaeBridgeRequest(command = CMD_BUILD, params = params),
            onLog = onLog,
        )
    }

    override fun deploy(
        solutionPath: String,
        action: PlcDeployAction,
        onLog: (String) -> Unit,
    ): XaeBridgeResponse {
        val settings = settingsProvider()
        val preferRot = settings.preferRunningXaeRot &&
            settings.compilerBackendMode != CompilerBackendMode.XAE_HEADLESS

        val params = LinkedHashMap<String, Any?>(4)
        params["solutionPath"] = solutionPath
        params["action"] = action.name
        params["preferRot"] = preferRot
        params["dteProgId"] = settings.xaeDteProgId.ifBlank { DEFAULT_DTE_PROG_ID }

        return executeCommand(
            request = XaeBridgeRequest(command = CMD_DEPLOY, params = params),
            onLog = onLog,
        )
    }

    override fun reloadProject(plcProjPath: String): XaeBridgeResponse {
        val params = LinkedHashMap<String, Any?>(1)
        params["plcProjPath"] = plcProjPath
        return executeCommand(
            request = XaeBridgeRequest(command = CMD_RELOAD_PROJECT, params = params),
            onLog = {},
        )
    }

    /**
     * Cancels any currently executing command immediately from another thread by interrupting its
     * pending read and terminating the busy worker process. The next command will lazily start a
     * fresh worker.
     */
    fun cancelCurrentCommand() {
        if (!commandInFlight.get()) {
            return
        }
        cancelRequested.set(true)
        currentReadFuture.getAndSet(null)?.cancel(true)
        activeSession.getAndSet(null)?.terminateForcibly()
    }

    /**
     * Gracefully shuts down the persistent worker process (sending `quit` so owned headless XAE
     * instances close cleanly while user ROT instances remain untouched), then forcibly terminates
     * the worker if it does not exit within [quitTimeoutMs].
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        cancelCurrentCommand()

        commandLock.withLock {
            val session = activeSession.getAndSet(null) ?: return
            try {
                if (session.process.isAlive) {
                    sendQuitGracefully(session)
                }
            } finally {
                if (session.process.isAlive) {
                    session.terminateForcibly()
                } else {
                    session.closeQuietly()
                }
            }
        }
    }

    private fun executeCommand(
        request: XaeBridgeRequest,
        onLog: (String) -> Unit,
    ): XaeBridgeResponse {
        if (closed.get()) {
            return closedResponse(request.command)
        }

        val timeoutMs = resolveTimeoutMs(request.command)
        return commandLock.withLock {
            if (closed.get()) {
                return closedResponse(request.command)
            }

            cancelRequested.set(false)
            commandInFlight.set(true)
            var session: WorkerSession? = null
            try {
                session = ensureWorkerStartedLocked()
                val encodedLine = XaeBridgeProtocol.encodeRequest(request)
                try {
                    session.writer.write(encodedLine)
                    session.writer.newLine()
                    session.writer.flush()
                } catch (ioEx: IOException) {
                    if (cancelRequested.get()) {
                        invalidateAndTerminate(session)
                        return cancelledResponse(request.command)
                    }
                    return handleWorkerFailure(
                        command = request.command,
                        session = session,
                        reason = "Failed to send command '${request.command}' to XAE bridge worker: ${ioEx.message}",
                    )
                }

                readResponseLoop(
                    session = session,
                    command = request.command,
                    timeoutMs = timeoutMs,
                    onLog = onLog,
                )
            } catch (ex: Exception) {
                if (cancelRequested.get()) {
                    session?.terminateForcibly()
                    activeSession.compareAndSet(session, null)
                    cancelledResponse(request.command)
                } else {
                    if (session != null) {
                        handleWorkerFailure(
                            command = request.command,
                            session = session,
                            reason = "XAE bridge worker error while running '${request.command}': ${ex.message}",
                        )
                    } else {
                        XaeBridgeResponse(
                            ok = false,
                            command = request.command,
                            message = "Failed to start TwinCAT XAE bridge worker: ${ex.message}",
                            exitCode = EXIT_CODE_WORKER_CRASHED,
                        )
                    }
                }
            } finally {
                currentReadFuture.set(null)
                commandInFlight.set(false)
                cancelRequested.set(false)
            }
        }
    }

    private fun ensureWorkerStartedLocked(): WorkerSession {
        val existing = activeSession.get()
        if (existing != null) {
            if (existing.process.isAlive) {
                return existing
            }
            activeSession.compareAndSet(existing, null)
            existing.closeQuietly()
        }

        val scriptPath = extractBridgeScript()
        val workerProcess = processStarter(scriptPath)
        val newSession = WorkerSession(
            id = sessionIdCounter.incrementAndGet(),
            process = workerProcess,
        )
        activeSession.set(newSession)
        return newSession
    }

    private fun readResponseLoop(
        session: WorkerSession,
        command: String,
        timeoutMs: Long,
        onLog: (String) -> Unit,
    ): XaeBridgeResponse {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))

        while (true) {
            if (cancelRequested.get()) {
                invalidateAndTerminate(session)
                return cancelledResponse(command)
            }
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                invalidateAndTerminate(session)
                return XaeBridgeResponse(
                    ok = false,
                    command = command,
                    message = "XAE bridge command '$command' timed out after ${timeoutMs}ms.",
                    exitCode = EXIT_CODE_TIMEOUT,
                )
            }

            val lineFuture = session.submitReadLine()
            currentReadFuture.set(lineFuture)
            if (cancelRequested.get()) {
                lineFuture.cancel(true)
                invalidateAndTerminate(session)
                return cancelledResponse(command)
            }

            val rawLine: String? = try {
                lineFuture.get(remainingNanos, TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                lineFuture.cancel(true)
                invalidateAndTerminate(session)
                return XaeBridgeResponse(
                    ok = false,
                    command = command,
                    message = "XAE bridge command '$command' timed out after ${timeoutMs}ms.",
                    exitCode = EXIT_CODE_TIMEOUT,
                )
            } catch (_: CancellationException) {
                invalidateAndTerminate(session)
                return cancelledResponse(command)
            } catch (_: InterruptedException) {
                lineFuture.cancel(true)
                invalidateAndTerminate(session)
                if (!cancelRequested.get()) {
                    Thread.currentThread().interrupt()
                }
                return cancelledResponse(command)
            } catch (execEx: ExecutionException) {
                if (cancelRequested.get()) {
                    invalidateAndTerminate(session)
                    return cancelledResponse(command)
                }
                val causeMessage = execEx.cause?.message ?: execEx.message ?: "I/O read failure"
                return handleWorkerFailure(
                    command = command,
                    session = session,
                    reason = "Error reading from XAE bridge worker during '$command': $causeMessage",
                )
            } finally {
                currentReadFuture.compareAndSet(lineFuture, null)
            }

            if (rawLine == null) {
                if (cancelRequested.get()) {
                    invalidateAndTerminate(session)
                    return cancelledResponse(command)
                }
                return handleWorkerFailure(
                    command = command,
                    session = session,
                    reason = "XAE bridge worker exited unexpectedly before completing '$command'.",
                )
            }

            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                continue
            }

            val normalizedStart = if (trimmed[0] == '\uFEFF') trimmed.substring(1).trimStart() else trimmed
            if (!normalizedStart.startsWith("{")) {
                safeEmitLog(onLog, trimmed)
                continue
            }

            val wireMessage = try {
                XaeBridgeProtocol.decodeWireMessage(trimmed)
            } catch (protoEx: XaeBridgeProtocolException) {
                invalidateAndTerminate(session)
                return XaeBridgeResponse(
                    ok = false,
                    command = command,
                    message = "Protocol error decoding XAE bridge output: ${protoEx.message}",
                    exitCode = EXIT_CODE_PROTOCOL_ERROR,
                )
            }

            when (wireMessage) {
                is XaeBridgeWireMessage.LogEvent -> safeEmitLog(onLog, wireMessage.message)
                is XaeBridgeWireMessage.ResponseEvent -> return wireMessage.response
            }
        }
    }

    private fun sendQuitGracefully(session: WorkerSession) {
        val timeout = quitTimeoutMs.coerceAtLeast(100L)
        try {
            val quitLine = XaeBridgeProtocol.encodeRequest(XaeBridgeRequest(command = CMD_QUIT))
            session.writer.write(quitLine)
            session.writer.newLine()
            session.writer.flush()

            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
            while (true) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) {
                    break
                }
                val future = session.submitReadLine()
                val line = try {
                    future.get(remainingNanos, TimeUnit.NANOSECONDS)
                } catch (_: Exception) {
                    future.cancel(true)
                    break
                }
                if (line == null) {
                    break
                }
                val trimmed = line.trim()
                if (trimmed.startsWith("{")) {
                    val decoded = runCatching { XaeBridgeProtocol.decodeWireMessage(trimmed) }.getOrNull()
                    if (decoded is XaeBridgeWireMessage.ResponseEvent) {
                        break
                    }
                }
            }

            val remainingMs = TimeUnit.NANOSECONDS.toMillis(
                (deadlineNanos - System.nanoTime()).coerceAtLeast(0L),
            )
            if (remainingMs > 0L && session.process.isAlive) {
                waitForProcessExit(session.process, remainingMs.coerceAtMost(500L))
            }
        } catch (_: Exception) {
            // Fall through to forced termination in close() if still alive.
        }
    }

    private fun waitForProcessExit(process: XaeWorkerProcess, timeoutMs: Long) {
        if (process is SystemXaeWorkerProcess) {
            runCatching { process.waitForExit(timeoutMs) }
            return
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (process.isAlive && System.nanoTime() < deadlineNanos) {
            try {
                Thread.sleep(10L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun handleWorkerFailure(
        command: String,
        session: WorkerSession,
        reason: String,
    ): XaeBridgeResponse {
        session.awaitStderrBriefly(timeoutMs = 50L)
        val stderrSnippet = session.recentStderrSummary()
        invalidateAndTerminate(session)
        val fullMessage = if (stderrSnippet.isNotEmpty()) {
            "$reason (stderr: $stderrSnippet)"
        } else {
            reason
        }
        return XaeBridgeResponse(
            ok = false,
            command = command,
            message = fullMessage,
            exitCode = EXIT_CODE_WORKER_CRASHED,
        )
    }

    private fun invalidateAndTerminate(session: WorkerSession) {
        activeSession.compareAndSet(session, null)
        session.terminateForcibly()
    }

    private fun resolveTimeoutMs(command: String): Long {
        commandTimeoutMs?.let { return it.coerceAtLeast(1L) }
        return when (command) {
            CMD_BUILD, CMD_DEPLOY, CMD_ATTACH_OR_OPEN -> {
                val configuredSeconds = settingsProvider().buildTimeoutSeconds
                (configuredSeconds.toLong() * 1_000L).coerceAtLeast(5_000L)
            }
            else -> quickCommandTimeoutMs.coerceAtLeast(1_000L)
        }
    }

    private fun safeEmitLog(onLog: (String) -> Unit, message: String) {
        runCatching { onLog(message) }
    }

    private fun cancelledResponse(command: String): XaeBridgeResponse = XaeBridgeResponse(
        ok = false,
        command = command,
        message = "XAE bridge command '$command' was cancelled.",
        exitCode = EXIT_CODE_CANCELLED,
    )

    private fun closedResponse(command: String): XaeBridgeResponse = XaeBridgeResponse(
        ok = false,
        command = command,
        message = "XAE bridge client is closed.",
        exitCode = EXIT_CODE_CLOSED,
    )

    private class WorkerSession(
        val id: Long,
        val process: XaeWorkerProcess,
    ) {
        val writer: BufferedWriter = BufferedWriter(
            OutputStreamWriter(process.stdin, StandardCharsets.UTF_8),
        )
        val reader: BufferedReader = BufferedReader(
            InputStreamReader(process.stdout, StandardCharsets.UTF_8),
        )
        private val stderrLines = ArrayDeque<String>(MAX_STDERR_LINES)
        private val readerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "twincat-xae-bridge-stdout-$id").apply { isDaemon = true }
        }
        private val stderrThread: Thread = Thread(
            { drainStderr() },
            "twincat-xae-bridge-stderr-$id",
        ).apply {
            isDaemon = true
            start()
        }

        fun submitReadLine(): Future<String?> =
            readerExecutor.submit(Callable<String?> { reader.readLine() })

        fun awaitStderrBriefly(timeoutMs: Long) {
            if (!process.isAlive) {
                runCatching { stderrThread.join(timeoutMs.coerceAtLeast(1L)) }
            }
        }

        fun recentStderrSummary(): String = synchronized(stderrLines) {
            stderrLines.joinToString(separator = " | ")
        }

        fun terminateForcibly() {
            runCatching { process.destroyForcibly() }
            closeQuietly()
        }

        fun closeQuietly() {
            runCatching { writer.close() }
            runCatching { reader.close() }
            runCatching { process.stdin.close() }
            runCatching { process.stdout.close() }
            runCatching { process.stderr.close() }
            readerExecutor.shutdownNow()
            stderrThread.interrupt()
        }

        private fun drainStderr() {
            try {
                BufferedReader(InputStreamReader(process.stderr, StandardCharsets.UTF_8)).use { errReader ->
                    while (!Thread.currentThread().isInterrupted) {
                        val line = errReader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            synchronized(stderrLines) {
                                if (stderrLines.size >= MAX_STDERR_LINES) {
                                    stderrLines.removeFirst()
                                }
                                stderrLines.addLast(trimmed)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Expected during shutdown or forced termination.
            }
        }
    }

    companion object {
        const val SCRIPT_RESOURCE_PATH: String = "/scripts/twincat_xae_bridge.ps1"
        const val DEFAULT_POWERSHELL_PATH: String = "powershell.exe"
        const val DEFAULT_DTE_PROG_ID: String = "TcXaeShell.DTE.17.0"
        const val DEFAULT_QUICK_COMMAND_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_QUIT_TIMEOUT_MS: Long = 5_000L

        const val EXIT_CODE_TIMEOUT: Int = -2
        const val EXIT_CODE_CANCELLED: Int = -3
        const val EXIT_CODE_WORKER_CRASHED: Int = -4
        const val EXIT_CODE_CLOSED: Int = -5
        const val EXIT_CODE_PROTOCOL_ERROR: Int = -6

        private const val CMD_PING: String = "ping"
        private const val CMD_STATUS: String = "status"
        private const val CMD_ATTACH_OR_OPEN: String = "attach_or_open"
        private const val CMD_BUILD: String = "build"
        private const val CMD_DEPLOY: String = "deploy"
        private const val CMD_RELOAD_PROJECT: String = "reload_project"
        private const val CMD_QUIT: String = "quit"

        private const val MAX_STDERR_LINES: Int = 50

        /**
         * Returns the default temporary directory used to cache the extracted PowerShell bridge script.
         */
        fun defaultScriptDirectory(): Path = Path.of(
            System.getProperty("java.io.tmpdir", "."),
            "twincat-st-plugin",
            "xae-bridge",
        )

        /**
         * Builds the command-line invocation used to launch the persistent PowerShell bridge worker.
         */
        fun buildPowerShellCommand(powerShellPath: String, scriptPath: Path): List<String> {
            val executable = powerShellPath.trim().ifEmpty { DEFAULT_POWERSHELL_PATH }
            return listOf(
                executable,
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                scriptPath.toAbsolutePath().toString(),
            )
        }

        /**
         * Starts a real OS PowerShell worker process running [scriptPath].
         */
        fun defaultProcessStarter(powerShellPath: String, scriptPath: Path): XaeWorkerProcess {
            val command = buildPowerShellCommand(powerShellPath, scriptPath)
            val process = ProcessBuilder(command)
                .redirectErrorStream(false)
                .start()
            return SystemXaeWorkerProcess(process)
        }

        internal fun loadBridgeScriptBytes(): ByteArray {
            val stream = XaeBridgeProcessManager::class.java.getResourceAsStream(SCRIPT_RESOURCE_PATH)
                ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(SCRIPT_RESOURCE_PATH.removePrefix("/"))
                ?: throw IllegalStateException("Bundled XAE bridge script not found on classpath: $SCRIPT_RESOURCE_PATH")
            val bytes = stream.use { it.readBytes() }
            if (bytes.isEmpty()) {
                throw IllegalStateException("Bundled XAE bridge script is empty: $SCRIPT_RESOURCE_PATH")
            }
            return bytes
        }

        private fun hasIdenticalContent(path: Path, expectedBytes: ByteArray): Boolean = try {
            Files.size(path) == expectedBytes.size.toLong() &&
                Files.readAllBytes(path).contentEquals(expectedBytes)
        } catch (_: IOException) {
            false
        }

        private fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val unsigned = b.toInt() and 0xFF
                sb.append(HEX_CHARS[unsigned ushr 4])
                sb.append(HEX_CHARS[unsigned and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
    }
}
