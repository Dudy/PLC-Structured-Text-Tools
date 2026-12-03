package de.podolak.tools.twincat.st.build

import com.intellij.build.events.MessageEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.task.BuildTask
import com.intellij.task.ModuleBuildTask
import com.intellij.task.ProjectModelBuildTask
import com.intellij.task.ProjectTask
import com.intellij.task.ProjectTaskContext
import com.intellij.task.ProjectTaskRunner
import com.intellij.task.TaskRunnerResults
import com.intellij.util.concurrency.AppExecutorUtil
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.CompilerOutputParser
import de.podolak.tools.twincat.st.compiler.DiagnosticLocationMapper
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.MappedDiagnosticLocation
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcBuildResult
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackend
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackendRegistry
import de.podolak.tools.twincat.st.compiler.mock.MockCompilerBackend
import de.podolak.tools.twincat.st.editor.TcDocumentSyncApi
import de.podolak.tools.twincat.st.editor.TcSyncResult
import de.podolak.tools.twincat.st.editor.TcSyncStatus
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.settings.TcSettingsService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe cancellation token bridging IntelliJ progress/process cancellation directly to
 * [PlcCompilerBackend.cancelCurrentBuild].
 */
class TcBuildCancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val callbacks = CopyOnWriteArrayList<() -> Unit>()

    val isCancelled: Boolean
        get() = cancelled.get()

    /**
     * Registers [callback] to be invoked when [cancel] is triggered (or immediately if already cancelled).
     */
    fun onCancel(callback: () -> Unit) {
        if (cancelled.get()) {
            runCatching(callback)
            return
        }
        callbacks.add(callback)
        if (cancelled.get() && callbacks.remove(callback)) {
            runCatching(callback)
        }
    }

    /**
     * Marks this token cancelled and invokes all registered cancellation callbacks once.
     */
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val snapshot = callbacks.toList()
        callbacks.clear()
        for (callback in snapshot) {
            runCatching(callback)
        }
    }
}

/**
 * Decoupled lookup bridge for [TcDocumentSyncApi] allowing Wave 6/8's document sync service
 * (or unit tests) to attach without compile-time coupling to editor implementation classes.
 */
object TcBuildSyncBridge {
    @Volatile
    private var defaultProvider: ((Project) -> TcDocumentSyncApi?)? = null

    @Volatile
    private var overrideProvider: ((Project) -> TcDocumentSyncApi?)? = null

    fun registerDefaultProvider(provider: ((Project) -> TcDocumentSyncApi?)?) {
        defaultProvider = provider
    }

    fun registerProvider(provider: ((Project) -> TcDocumentSyncApi?)?) {
        overrideProvider = provider
    }

    fun resolve(project: Project): TcDocumentSyncApi? {
        if (project.isDisposed) return null
        overrideProvider?.invoke(project)?.let { return it }
        defaultProvider?.invoke(project)?.let { return it }
        runCatching { project.getService(TcDocumentSyncApi::class.java) }.getOrNull()?.let { return it }
        return runCatching {
            val serviceClass = Class.forName("de.podolak.tools.twincat.st.editor.TcDocumentSyncService")
            project.getService(serviceClass) as? TcDocumentSyncApi
        }.getOrNull()
    }
}

/**
 * High-level status of a TwinCAT PLC build orchestrated by [TcBuildOrchestrator].
 */
enum class TcBuildOutcomeStatus {
    SUCCESS,
    FAILURE,
    ABORTED,
}

/**
 * Structured outcome returned by [TcBuildOrchestrator.executeBuild].
 */
data class TcBuildExecutionOutcome(
    val status: TcBuildOutcomeStatus,
    val buildResult: PlcBuildResult?,
    val mappedDiagnostics: List<MappedDiagnosticLocation> = emptyList(),
    val syncResults: List<TcSyncResult> = emptyList(),
    val summary: String,
) {
    val isSuccess: Boolean
        get() = status == TcBuildOutcomeStatus.SUCCESS

    val isAborted: Boolean
        get() = status == TcBuildOutcomeStatus.ABORTED

    val hasErrors: Boolean
        get() = status == TcBuildOutcomeStatus.FAILURE

    fun toTaskRunnerResult(): ProjectTaskRunner.Result = when (status) {
        TcBuildOutcomeStatus.SUCCESS -> TaskRunnerResults.SUCCESS
        TcBuildOutcomeStatus.FAILURE -> TaskRunnerResults.FAILURE
        TcBuildOutcomeStatus.ABORTED -> TaskRunnerResults.ABORTED
    }
}

/**
 * Pure, testable build orchestration engine shared by both [TcProjectTaskRunner] (IntelliJ
 * Build/Rebuild actions) and [TcRunConfiguration] (Run/Deploy configurations).
 *
 * Responsibilities:
 * 1. Emits [StartBuildEventImpl] to the configured [TcBuildSink] (`BuildViewManager` in IDE).
 * 2. Executes pre-build ST->XML flush via [TcDocumentSyncApi] (respecting
 *    [TcSettingsState.flushStToXmlBeforeBuild]) and aborts cleanly with clickable
 *    [com.intellij.build.events.impl.FileMessageEventImpl] diagnostics if any buffer has a
 *    [TcSyncStatus.STRUCTURAL_ERROR] or flush failure.
 * 3. Saves open IntelliJ documents via [saveAllDocuments].
 * 4. Executes the active [PlcCompilerBackend], streaming live output lines and propagating cancellation.
 * 5. Normalizes and deduplicates structured + raw-output diagnostics via [CompilerOutputParser],
 *    maps every diagnostic to exact 1-based ST coordinates via [DiagnosticLocationMapper] (preferring
 *    live open-editor [StXmlSourceMap]s from [TcDocumentSyncApi] over disk XML), emits clickable
 *    0-based [com.intellij.build.events.impl.FileMessageEventImpl]s, and finishes the build event.
 */
class TcBuildOrchestrator(
    private val backendProvider: () -> PlcCompilerBackend,
    private val settingsProvider: () -> TcSettingsState = { TcSettingsState() },
    private val projectInfoProvider: () -> TcPlcProjectInfo? = { null },
    private val syncApiProvider: () -> TcDocumentSyncApi? = { null },
    private val saveAllDocuments: () -> Unit = {},
    private val buildSinkFactory: () -> TcBuildSink,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * Executes a full TwinCAT PLC build lifecycle synchronously on the calling (background) thread.
     */
    fun executeBuild(
        request: PlcBuildRequest,
        title: String = defaultBuildTitle(request),
        isCancelled: () -> Boolean = { false },
        cancellationToken: TcBuildCancellationToken? = null,
        onOutputLine: (String) -> Unit = {},
        sinkOverride: TcBuildSink? = null,
    ): TcBuildExecutionOutcome {
        val sink = sinkOverride ?: buildSinkFactory()
        val emitter = TcBuildEventEmitter(sink = sink, clock = clock)

        val settings = runCatching { settingsProvider() }.getOrDefault(TcSettingsState())
        val projectInfo = runCatching { projectInfoProvider() }.getOrNull()
        val effectiveRequest = resolveEffectiveRequest(request, projectInfo, settings)

        fun checkCancelled(): Boolean =
            isCancelled() || (cancellationToken?.isCancelled == true) || Thread.currentThread().isInterrupted

        fun emitLine(line: String, isStdErr: Boolean = false) {
            emitter.emitOutput(line, isStdErr = isStdErr)
            runCatching { onOutputLine(line) }
        }

        val actionLabel = if (effectiveRequest.rebuild) "Rebuild" else "Build"
        emitter.startBuild(
            title = title,
            workingDir = effectiveRequest.projectDir.ifBlank { "." },
            message = "${actionLabel}ing TwinCAT 3.1 PLC project...",
        )

        try {
            if (checkCancelled()) {
                val msg = "TwinCAT PLC $actionLabel cancelled before start."
                emitLine("[TwinCAT Build] $msg")
                emitter.finishCancelled(msg)
                return TcBuildExecutionOutcome(
                    status = TcBuildOutcomeStatus.ABORTED,
                    buildResult = null,
                    summary = msg,
                )
            }

            // Step 1: Pre-build ST -> XML flush and document save
            val syncApi = runCatching { syncApiProvider() }.getOrNull()
            var syncResults: List<TcSyncResult> = emptyList()

            if (settings.flushStToXmlBeforeBuild) {
                if (syncApi != null) {
                    emitLine("[TwinCAT Build] Flushing open Structured Text projections to TwinCAT XML...")
                    syncResults = syncApi.flushAll()
                    val failedSyncs = syncResults.filter {
                        it.status == TcSyncStatus.STRUCTURAL_ERROR || !it.success
                    }
                    if (failedSyncs.isNotEmpty()) {
                        val mappedSyncErrors = emitSyncFailures(failedSyncs, emitter, ::emitLine)
                        val summary = "Build aborted: ${failedSyncs.size} Structured Text file(s) failed " +
                            "pre-build XML synchronization."
                        emitLine("[TwinCAT Build] $summary", isStdErr = true)
                        emitter.finishFailure(message = summary, failureMessage = summary)
                        return TcBuildExecutionOutcome(
                            status = TcBuildOutcomeStatus.FAILURE,
                            buildResult = null,
                            mappedDiagnostics = mappedSyncErrors,
                            syncResults = syncResults,
                            summary = summary,
                        )
                    }
                }
                saveAllDocuments()
            }

            if (checkCancelled()) {
                val msg = "TwinCAT PLC $actionLabel cancelled before compilation."
                emitLine("[TwinCAT Build] $msg")
                emitter.finishCancelled(msg)
                return TcBuildExecutionOutcome(
                    status = TcBuildOutcomeStatus.ABORTED,
                    buildResult = null,
                    syncResults = syncResults,
                    summary = msg,
                )
            }

            // Step 2: Execute active PlcCompilerBackend with live streaming and cancellation wiring
            val backend = backendProvider()
            val token = cancellationToken ?: TcBuildCancellationToken()
            token.onCancel {
                runCatching { backend.cancelCurrentBuild() }
            }

            emitLine(
                "[TwinCAT Build] Starting PLC $actionLabel with backend ${backend.mode.name} " +
                    "(${effectiveRequest.configuration}|${effectiveRequest.targetPlatform})...",
            )

            val buildResult = backend.build(effectiveRequest) { line ->
                emitLine(line)
                if (checkCancelled()) {
                    token.cancel()
                }
            }

            val wasCancelled = checkCancelled() || isCancelledResult(buildResult)
            if (wasCancelled) {
                val cancelSummary = buildResult.summary.ifBlank { "TwinCAT PLC $actionLabel cancelled." }
                emitter.finishCancelled(cancelSummary)
                return TcBuildExecutionOutcome(
                    status = TcBuildOutcomeStatus.ABORTED,
                    buildResult = buildResult,
                    syncResults = syncResults,
                    summary = cancelSummary,
                )
            }

            // Step 3: Normalize & deduplicate diagnostics (structured + rawOutput)
            val mergedDiagnostics = mergeDiagnostics(buildResult.diagnostics, buildResult.rawOutput)

            // Step 4: Map diagnostics via DiagnosticLocationMapper (live open-editor source map -> disk fallback)
            val sourceMapProvider: ((Path) -> StXmlSourceMap?)? = syncApi?.let { api ->
                { path -> lookupLiveSourceMap(api, path) }
            }
            val mapper = DiagnosticLocationMapper(
                projectInfo = projectInfo,
                projectDir = parsePathOrNull(effectiveRequest.projectDir),
                sourceMapProvider = sourceMapProvider,
                fallbackToDisk = true,
            )
            val mappedDiagnostics = mapper.mapAll(mergedDiagnostics)

            // Step 5: Emit clickable FileMessageEventImpl / project-level MessageEventImpl
            for (mapped in mappedDiagnostics) {
                emitter.emitDiagnostic(mapped)
            }

            // Step 6: Finish build event
            val hasErrors = !buildResult.success ||
                mappedDiagnostics.any { it.diagnostic.severity == DiagnosticSeverity.ERROR }

            return if (!hasErrors) {
                val successSummary = buildResult.summary.ifBlank {
                    "TwinCAT PLC $actionLabel succeeded in ${buildResult.durationMs}ms."
                }
                emitter.finishSuccess(successSummary)
                TcBuildExecutionOutcome(
                    status = TcBuildOutcomeStatus.SUCCESS,
                    buildResult = buildResult,
                    mappedDiagnostics = mappedDiagnostics,
                    syncResults = syncResults,
                    summary = successSummary,
                )
            } else {
                val failureSummary = buildResult.summary.ifBlank {
                    val errorCount = mappedDiagnostics.count { it.diagnostic.severity == DiagnosticSeverity.ERROR }
                    "TwinCAT PLC $actionLabel failed with $errorCount error(s)."
                }
                emitter.finishFailure(message = failureSummary, failureMessage = failureSummary)
                TcBuildExecutionOutcome(
                    status = TcBuildOutcomeStatus.FAILURE,
                    buildResult = buildResult,
                    mappedDiagnostics = mappedDiagnostics,
                    syncResults = syncResults,
                    summary = failureSummary,
                )
            }
        } catch (_: ProcessCanceledException) {
            val cancelSummary = "TwinCAT PLC $actionLabel cancelled."
            emitLine("[TwinCAT Build] $cancelSummary")
            emitter.finishCancelled(cancelSummary)
            return TcBuildExecutionOutcome(
                status = TcBuildOutcomeStatus.ABORTED,
                buildResult = null,
                summary = cancelSummary,
            )
        } catch (ex: Throwable) {
            val errorMsg = "TwinCAT PLC $actionLabel failed unexpectedly: ${ex.message ?: ex.javaClass.simpleName}"
            LOG.warn(errorMsg, ex)
            emitLine("[TwinCAT Build] ERROR: $errorMsg", isStdErr = true)
            emitter.emitMessage(
                kind = MessageEvent.Kind.ERROR,
                message = errorMsg,
                detailedMessage = ex.stackTraceToString(),
            )
            emitter.finishFailure(message = errorMsg, failureMessage = errorMsg, throwable = ex)
            return TcBuildExecutionOutcome(
                status = TcBuildOutcomeStatus.FAILURE,
                buildResult = null,
                summary = errorMsg,
            )
        }
    }

    private fun emitSyncFailures(
        failedSyncs: List<TcSyncResult>,
        emitter: TcBuildEventEmitter,
        emitLine: (String, Boolean) -> Unit,
    ): List<MappedDiagnosticLocation> {
        val result = mutableListOf<MappedDiagnosticLocation>()
        for (syncResult in failedSyncs) {
            val rawMessage = syncResult.message?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Structured Text projection could not be synchronized to TwinCAT XML (${syncResult.status.name})."
            val (line, col) = extractStLineAndColumn(rawMessage)
            val parsedPath = parsePathOrNull(syncResult.filePath)
            val code = when (syncResult.status) {
                TcSyncStatus.STRUCTURAL_ERROR -> CODE_SYNC_STRUCTURAL_ERROR
                TcSyncStatus.EXTERNAL_CONFLICT -> CODE_SYNC_EXTERNAL_CONFLICT
                else -> CODE_SYNC_FAILED
            }

            val diag = CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = code,
                message = rawMessage,
                filePath = syncResult.filePath.takeIf { it.isNotBlank() },
                line = line,
                column = col,
            )
            val mapped = MappedDiagnosticLocation(
                diagnostic = diag,
                filePath = parsedPath,
                stLine = line,
                stColumn = col,
                section = null,
                memberName = null,
                mappedViaSourceMap = false,
            )
            result.add(mapped)

            val locationPrefix = if (syncResult.filePath.isNotBlank()) "${syncResult.filePath}($line,$col): " else ""
            emitLine("[TwinCAT Sync] ${locationPrefix}error $code: $rawMessage", true)
            emitter.emitDiagnostic(mapped, group = TcBuildEventEmitter.SYNC_DIAGNOSTIC_GROUP)
        }
        return result
    }

    companion object {
        const val CODE_SYNC_STRUCTURAL_ERROR: String = "TC_SYNC_STRUCTURAL_ERROR"
        const val CODE_SYNC_EXTERNAL_CONFLICT: String = "TC_SYNC_EXTERNAL_CONFLICT"
        const val CODE_SYNC_FAILED: String = "TC_SYNC_FAILED"

        private const val EXIT_CODE_CANCELLED: Int = MockCompilerBackend.EXIT_CODE_CANCELLED

        private val LOG: Logger = Logger.getInstance(TcBuildOrchestrator::class.java)

        private val SYNC_LINE_COL_REGEX = Regex(
            """\b(?:line|zeile)\s+(\d+)(?:\s*(?:,|[:;])\s*(?:(?:col(?:umn)?|spalte|pos(?:ition)?)\s*)?(\d+))?""",
            RegexOption.IGNORE_CASE,
        )
        private val PARENS_LINE_COL_REGEX = Regex("""\((\d+)(?:\s*,\s*(\d+))?\)""")

        /**
         * Creates an IDE-wired [TcBuildOrchestrator] bound to [project]'s services.
         */
        fun forProject(
            project: Project,
            buildSinkFactory: () -> TcBuildSink = { BuildViewManagerSink(project) },
        ): TcBuildOrchestrator = TcBuildOrchestrator(
            backendProvider = { PlcCompilerBackendRegistry.getInstance(project).getActiveBackend() },
            settingsProvider = ::readAppSettingsOrDefault,
            projectInfoProvider = { TcProjectService.getInstance(project).findPrimaryProject() },
            syncApiProvider = { TcBuildSyncBridge.resolve(project) },
            saveAllDocuments = ::saveAllDocumentsSafely,
            buildSinkFactory = buildSinkFactory,
        )

        fun defaultBuildTitle(request: PlcBuildRequest): String =
            if (request.rebuild) "TwinCAT 3.1 PLC Rebuild" else "TwinCAT 3.1 PLC Build"

        internal fun resolveEffectiveRequest(
            request: PlcBuildRequest,
            projectInfo: TcPlcProjectInfo?,
            settings: TcSettingsState,
        ): PlcBuildRequest {
            val effectiveProjectDir = request.projectDir.trim().ifEmpty {
                projectInfo?.rootDir?.trim().orEmpty()
            }
            val effectiveSolutionPath = request.solutionPath?.trim()?.takeIf { it.isNotEmpty() }
                ?: projectInfo?.solutionPath?.trim()?.takeIf { it.isNotEmpty() }
                ?: settings.defaultSolutionPath.trim().takeIf { it.isNotEmpty() }
            val effectivePlcProjPath = request.plcProjPath?.trim()?.takeIf { it.isNotEmpty() }
                ?: projectInfo?.plcProjPath?.trim()?.takeIf { it.isNotEmpty() }
                ?: settings.defaultPlcProjPath.trim().takeIf { it.isNotEmpty() }
            val effectiveConfiguration = request.configuration.trim().ifEmpty {
                settings.buildConfiguration.trim().ifEmpty { "Debug" }
            }
            val effectivePlatform = request.targetPlatform.trim().ifEmpty {
                settings.buildTargetPlatform.trim().ifEmpty { "TwinCAT RT (x64)" }
            }
            return request.copy(
                projectDir = effectiveProjectDir,
                solutionPath = effectiveSolutionPath,
                plcProjPath = effectivePlcProjPath,
                configuration = effectiveConfiguration,
                targetPlatform = effectivePlatform,
            )
        }

        /**
         * Merges structured backend diagnostics with diagnostics parsed from [rawOutput] without duplicates.
         *
         * Preserves richer structured entries (which include `memberName` and `section`) and suppresses
         * less-specific text-parsed duplicates emitted into `rawOutput` for the same location & message.
         */
        internal fun mergeDiagnostics(
            structured: List<CompilerDiagnostic>,
            rawOutput: String,
        ): List<CompilerDiagnostic> {
            val merged = ArrayList<CompilerDiagnostic>(structured.size)
            val strictSeen = HashSet<String>()

            for (diag in structured) {
                if (strictSeen.add(strictDedupKey(diag))) {
                    merged.add(diag)
                }
            }

            if (rawOutput.isNotBlank()) {
                val parsedFromRaw = CompilerOutputParser.parseBuildOutput(rawOutput)
                for (candidate in parsedFromRaw) {
                    val alreadyCovered = merged.any { existing -> isCoveredByExisting(candidate, existing) }
                    if (!alreadyCovered && strictSeen.add(strictDedupKey(candidate))) {
                        merged.add(candidate)
                    }
                }
            }

            return merged
        }

        internal fun extractStLineAndColumn(message: String): Pair<Int, Int> {
            SYNC_LINE_COL_REGEX.find(message)?.let { match ->
                val line = match.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val col = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                return line to col
            }
            PARENS_LINE_COL_REGEX.find(message)?.let { match ->
                val line = match.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val col = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                return line to col
            }
            return 1 to 1
        }

        internal fun readAppSettingsOrDefault(): TcSettingsState {
            val app = ApplicationManager.getApplication() ?: return TcSettingsState()
            return try {
                app.getService(TcSettingsService::class.java)?.currentState ?: TcSettingsState()
            } catch (_: Throwable) {
                TcSettingsState()
            }
        }

        internal fun saveAllDocumentsSafely() {
            val app = ApplicationManager.getApplication() ?: return
            val saveAction = Runnable {
                runCatching { FileDocumentManager.getInstance().saveAllDocuments() }
            }
            if (app.isDispatchThread) {
                saveAction.run()
            } else {
                app.invokeAndWait(saveAction, ModalityState.any())
            }
        }

        private fun lookupLiveSourceMap(api: TcDocumentSyncApi, path: Path): StXmlSourceMap? {
            val normalized = path.toAbsolutePath().normalize().toString()
            api.getSourceMap(normalized)?.let { return it }

            val unixStyle = normalized.replace('\\', '/')
            if (unixStyle != normalized) {
                api.getSourceMap(unixStyle)?.let { return it }
            }

            val raw = path.toString()
            if (raw != normalized && raw != unixStyle) {
                api.getSourceMap(raw)?.let { return it }
            }
            return null
        }

        private fun isCancelledResult(result: PlcBuildResult): Boolean =
            result.exitCode == EXIT_CODE_CANCELLED ||
                result.diagnostics.any { diag ->
                    diag.code?.endsWith("_CANCELLED", ignoreCase = true) == true
                }

        private fun strictDedupKey(diag: CompilerDiagnostic): String = buildString {
            append(diag.severity.name).append('|')
            append(diag.code?.trim()?.uppercase(Locale.ROOT).orEmpty()).append('|')
            append(diag.message.trim().lowercase(Locale.ROOT)).append('|')
            append(normalizePathForKey(diag.filePath)).append('|')
            append(diag.objectName?.trim()?.lowercase(Locale.ROOT).orEmpty()).append('|')
            append(diag.memberName?.trim()?.lowercase(Locale.ROOT).orEmpty()).append('|')
            append(diag.section?.name.orEmpty()).append('|')
            append(diag.line?.toString().orEmpty()).append('|')
            append(diag.column?.toString().orEmpty())
        }

        private fun isCoveredByExisting(
            candidate: CompilerDiagnostic,
            existing: CompilerDiagnostic,
        ): Boolean {
            if (candidate.severity != existing.severity) return false

            val candidateCode = candidate.code?.trim()?.uppercase(Locale.ROOT).orEmpty()
            val existingCode = existing.code?.trim()?.uppercase(Locale.ROOT).orEmpty()
            if (candidateCode.isNotEmpty() && existingCode.isNotEmpty() && candidateCode != existingCode) {
                return false
            }

            if (!candidate.message.trim().equals(existing.message.trim(), ignoreCase = true)) {
                return false
            }

            if (candidate.line != existing.line) return false

            if (candidate.column != null && existing.column != null && candidate.column != existing.column) {
                return false
            }

            val candidateMember = candidate.memberName?.trim()
            val existingMember = existing.memberName?.trim()
            if (!candidateMember.isNullOrEmpty() && !existingMember.isNullOrEmpty() &&
                !candidateMember.equals(existingMember, ignoreCase = true)
            ) {
                return false
            }

            val candidatePath = normalizePathForKey(candidate.filePath)
            val existingPath = normalizePathForKey(existing.filePath)
            if (candidatePath.isNotEmpty() && existingPath.isNotEmpty()) {
                return candidatePath == existingPath ||
                    candidatePath.endsWith("/$existingPath") ||
                    existingPath.endsWith("/$candidatePath")
            }

            val candidateObj = candidate.objectName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val existingObj = existing.objectName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (candidateObj.isNotEmpty() && existingObj.isNotEmpty()) {
                return candidateObj == existingObj
            }

            return candidatePath == existingPath && candidateObj == existingObj
        }

        private fun normalizePathForKey(path: String?): String =
            path?.trim()?.trim('"')?.replace('\\', '/')?.lowercase(Locale.ROOT).orEmpty()

        private fun parsePathOrNull(raw: String?): Path? {
            val cleaned = raw?.trim()?.trim('"')?.trim() ?: return null
            if (cleaned.isEmpty()) return null
            return try {
                Path.of(cleaned).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }
        }
    }
}

/**
 * IntelliJ [ProjectTaskRunner] integrating standard IDE Build (`Ctrl+F9`) and Rebuild actions
 * with TwinCAT 3.1 PLC compiler backends and the Build tool window ([com.intellij.build.BuildViewManager]).
 */
class TcProjectTaskRunner : ProjectTaskRunner() {

    override fun canRun(project: Project, projectTask: ProjectTask): Boolean {
        if (project.isDisposed) return false
        val isSupportedTask = projectTask is ModuleBuildTask ||
            projectTask is ProjectModelBuildTask<*> ||
            projectTask is BuildTask
        if (!isSupportedTask) return false
        return runCatching { TcProjectService.getInstance(project).isTwinCatProject() }
            .getOrDefault(false)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun canRun(projectTask: ProjectTask): Boolean {
        if (projectTask is ModuleBuildTask) {
            val moduleProject = projectTask.module.project
            if (!moduleProject.isDisposed) {
                return canRun(moduleProject, projectTask)
            }
        }
        return false
    }

    override fun run(
        project: Project,
        context: ProjectTaskContext,
        vararg tasks: ProjectTask,
    ): Promise<Result> {
        val promise = AsyncPromise<Result>()
        if (project.isDisposed) {
            promise.setResult(TaskRunnerResults.ABORTED)
            return promise
        }

        val taskList = tasks.asList()
        val runConfig = context.runConfiguration as? TcRunConfiguration
        val isRebuild = isRebuildRequested(taskList) || (runConfig?.rebuildBeforeDeploy == true)
        val settings = TcBuildOrchestrator.readAppSettingsOrDefault()
        val primaryProject = runCatching { TcProjectService.getInstance(project).findPrimaryProject() }.getOrNull()

        val request = PlcBuildRequest(
            projectDir = project.basePath?.takeIf { it.isNotBlank() }
                ?: primaryProject?.rootDir.orEmpty(),
            solutionPath = runConfig?.solutionPath?.takeIf { it.isNotBlank() }
                ?: primaryProject?.solutionPath
                ?: settings.defaultSolutionPath.takeIf { it.isNotBlank() },
            plcProjPath = runConfig?.plcProjPath?.takeIf { it.isNotBlank() }
                ?: primaryProject?.plcProjPath?.takeIf { it.isNotBlank() }
                ?: settings.defaultPlcProjPath.takeIf { it.isNotBlank() },
            rebuild = isRebuild,
            targetPlatform = runConfig?.targetPlatform?.takeIf { it.isNotBlank() }
                ?: settings.buildTargetPlatform.ifBlank { "TwinCAT RT (x64)" },
            configuration = runConfig?.configuration?.takeIf { it.isNotBlank() }
                ?: settings.buildConfiguration.ifBlank { "Debug" },
        )

        val taskTitle = TcBuildOrchestrator.defaultBuildTitle(request)
        val cancellationToken = TcBuildCancellationToken()
        val orchestrator = TcBuildOrchestrator.forProject(project)

        val progressManager = ProgressManager.getInstanceOrNull()
        if (progressManager != null) {
            val backgroundTask = object : Task.Backgroundable(project, taskTitle, true) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    indicator.text = taskTitle

                    val cancelPollFuture = AppExecutorUtil.getAppScheduledExecutorService()
                        .scheduleWithFixedDelay(
                            {
                                if (indicator.isCanceled) {
                                    cancellationToken.cancel()
                                }
                            },
                            CANCEL_POLL_INTERVAL_MS,
                            CANCEL_POLL_INTERVAL_MS,
                            TimeUnit.MILLISECONDS,
                        )

                    try {
                        val outcome = orchestrator.executeBuild(
                            request = request,
                            title = taskTitle,
                            isCancelled = { indicator.isCanceled },
                            cancellationToken = cancellationToken,
                            onOutputLine = { line ->
                                if (line.isNotBlank()) {
                                    indicator.text2 = line.trim().take(MAX_PROGRESS_LINE_LENGTH)
                                }
                            },
                        )
                        completePromise(promise, outcome.toTaskRunnerResult())
                    } catch (_: ProcessCanceledException) {
                        cancellationToken.cancel()
                        completePromise(promise, TaskRunnerResults.ABORTED)
                    } catch (t: Throwable) {
                        LOG.warn("Unexpected failure in TcProjectTaskRunner", t)
                        completePromise(promise, TaskRunnerResults.FAILURE)
                    } finally {
                        cancelPollFuture.cancel(false)
                        if (!promise.isDone) {
                            completePromise(promise, TaskRunnerResults.FAILURE)
                        }
                    }
                }

                override fun onCancel() {
                    cancellationToken.cancel()
                    completePromise(promise, TaskRunnerResults.ABORTED)
                }
            }
            progressManager.run(backgroundTask)
        } else {
            val runner = Runnable {
                try {
                    val outcome = orchestrator.executeBuild(
                        request = request,
                        title = taskTitle,
                        cancellationToken = cancellationToken,
                    )
                    completePromise(promise, outcome.toTaskRunnerResult())
                } catch (t: Throwable) {
                    LOG.warn("Unexpected failure in TcProjectTaskRunner fallback execution", t)
                    completePromise(promise, TaskRunnerResults.FAILURE)
                }
            }
            val app = ApplicationManager.getApplication()
            if (app != null) {
                app.executeOnPooledThread(runner)
            } else {
                val thread = Thread(runner, "twincat-project-task-runner")
                thread.isDaemon = true
                thread.start()
            }
        }

        return promise
    }

    companion object {
        private const val CANCEL_POLL_INTERVAL_MS: Long = 100L
        private const val MAX_PROGRESS_LINE_LENGTH: Int = 140

        private val LOG: Logger = Logger.getInstance(TcProjectTaskRunner::class.java)

        /**
         * Returns `true` if any [ProjectTask] in [tasks] is a non-incremental [BuildTask] (Rebuild).
         */
        internal fun isRebuildRequested(tasks: Collection<ProjectTask>): Boolean =
            tasks.any { it is BuildTask && !it.isIncrementalBuild }

        private fun completePromise(promise: AsyncPromise<Result>, result: Result) {
            if (!promise.isDone) {
                promise.setResult(result)
            }
        }
    }
}
