package de.podolak.tools.twincat.st.build

import com.intellij.build.BuildProgressListener
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.FileMessageEvent
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.StartBuildEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SkippedResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.MappedDiagnosticLocation
import java.nio.file.Path
import java.util.UUID

/**
 * Abstraction over IntelliJ's [BuildProgressListener] / [BuildViewManager] so build orchestration
 * can publish events to the IDE Build tool window in production and to an in-memory sink in tests.
 */
fun interface TcBuildSink {
    fun onEvent(buildId: Any, event: BuildEvent)
}

/**
 * Production [TcBuildSink] forwarding all [BuildEvent] instances into IntelliJ's [BuildViewManager]
 * (or any custom [BuildProgressListener]).
 */
class BuildViewManagerSink private constructor(
    private val listenerProvider: () -> BuildProgressListener?,
) : TcBuildSink {

    constructor(listener: BuildProgressListener) : this({ listener })

    constructor(project: Project) : this({
        if (project.isDisposed) null else project.getService(BuildViewManager::class.java)
    })

    override fun onEvent(buildId: Any, event: BuildEvent) {
        listenerProvider()?.onEvent(buildId, event)
    }
}

/**
 * Fan-out [TcBuildSink] forwarding every emitted event to multiple downstream sinks.
 */
class CompositeBuildSink(
    private val sinks: List<TcBuildSink>,
) : TcBuildSink {
    constructor(vararg sinks: TcBuildSink) : this(sinks.toList())

    override fun onEvent(buildId: Any, event: BuildEvent) {
        for (sink in sinks) {
            sink.onEvent(buildId, event)
        }
    }
}

/**
 * Emits structured IntelliJ Build tool window events for TwinCAT 3.1 PLC builds.
 *
 * Converts 1-based [MappedDiagnosticLocation] Structured Text editor coordinates into
 * IntelliJ's 0-based [FilePosition] coordinates for clickable error/warning navigation.
 */
class TcBuildEventEmitter(
    private val sink: TcBuildSink,
    val buildId: Any = defaultBuildId(),
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * Emits a [StartBuildEvent] backed by a [DefaultBuildDescriptor].
     */
    fun startBuild(
        title: String,
        workingDir: String,
        message: String = "Building TwinCAT PLC project...",
        activateToolWindowWhenAdded: Boolean = true,
        activateToolWindowWhenFailed: Boolean = true,
    ): StartBuildEvent {
        val startTime = clock()
        val descriptor = DefaultBuildDescriptor(
            buildId,
            title.ifBlank { DEFAULT_BUILD_TITLE },
            workingDir.ifBlank { "." },
            startTime,
        )
        descriptor.setActivateToolWindowWhenAdded(activateToolWindowWhenAdded)
        descriptor.setActivateToolWindowWhenFailed(activateToolWindowWhenFailed)

        val event = StartBuildEvent.builder(message, descriptor).build()
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a live compiler output line as an [OutputBuildEvent] on stdout or stderr.
     */
    fun emitOutput(
        line: String,
        isStdErr: Boolean = false,
        appendNewline: Boolean = true,
    ): OutputBuildEvent {
        val outputType = if (isStdErr) ProcessOutputType.STDERR else ProcessOutputType.STDOUT
        return emitOutput(line, outputType, appendNewline)
    }

    /**
     * Emits a system-level status output line as an [OutputBuildEvent] with [ProcessOutputType.SYSTEM].
     */
    fun emitSystemOutput(
        line: String,
        appendNewline: Boolean = true,
    ): OutputBuildEvent = emitOutput(line, ProcessOutputType.SYSTEM, appendNewline)

    private fun emitOutput(line: String, outputType: ProcessOutputType, appendNewline: Boolean): OutputBuildEvent {
        val normalized = if (appendNewline && !line.endsWith("\n")) "$line\n" else line
        val event = OutputBuildEvent.builder(normalized)
            .withParentId(buildId)
            .withOutputType(outputType)
            .build()
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a normalized and source-mapped PLC compiler diagnostic.
     *
     * When [mapped] has a resolved [MappedDiagnosticLocation.filePath], emits a clickable
     * [FileMessageEvent] whose [FilePosition] converts the 1-based [MappedDiagnosticLocation.stLine]
     * and [MappedDiagnosticLocation.stColumn] to 0-based IntelliJ coordinates.
     * Otherwise, emits a project-level [MessageEvent].
     */
    fun emitDiagnostic(
        mapped: MappedDiagnosticLocation,
        group: String = DEFAULT_DIAGNOSTIC_GROUP,
    ): MessageEvent {
        val kind = toMessageEventKind(mapped.diagnostic.severity)
        val summaryMessage = formatDiagnosticMessage(mapped.diagnostic)
        val detailedMessage = formatDiagnosticDetails(mapped)
        val resolvedPath = mapped.filePath

        if (resolvedPath != null) {
            return emitFileMessage(
                kind, resolvedPath, mapped.stLine, mapped.stColumn, summaryMessage, detailedMessage, group,
            )
        }

        return emitMessage(kind, summaryMessage, detailedMessage, group)
    }

    /**
     * Convenience helper emitting a clickable [FileMessageEvent] from 1-based ST line & column coordinates.
     */
    fun emitFileMessage(
        kind: MessageEvent.Kind,
        filePath: Path,
        oneBasedLine: Int,
        oneBasedColumn: Int = 1,
        message: String,
        detailedMessage: String? = null,
        group: String = DEFAULT_DIAGNOSTIC_GROUP,
    ): MessageEvent {
        val zeroBasedLine = (oneBasedLine - 1).coerceAtLeast(0)
        val zeroBasedColumn = (oneBasedColumn - 1).coerceAtLeast(0)
        val position = FilePosition(filePath, zeroBasedLine, zeroBasedColumn)
        val event = MessageEvent.builder(message.ifBlank { "TwinCAT PLC diagnostic" }, kind)
            .withParentId(buildId)
            .withGroup(group)
            .withDescription(detailedMessage)
            .withFilePosition(position)
            .build()
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a project-level [MessageEvent] without a file position.
     */
    fun emitMessage(
        kind: MessageEvent.Kind,
        message: String,
        detailedMessage: String? = null,
        group: String = DEFAULT_DIAGNOSTIC_GROUP,
    ): MessageEvent {
        val event = MessageEvent.builder(message.ifBlank { "TwinCAT PLC diagnostic" }, kind)
            .withParentId(buildId)
            .withGroup(group)
            .withDescription(detailedMessage)
            .build()
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a [FinishBuildEvent] with a [SuccessResultImpl].
     */
    fun finishSuccess(
        message: String = "TwinCAT PLC build succeeded",
        isUpToDate: Boolean = false,
    ): FinishBuildEvent {
        val event = FinishBuildEvent.builder(
            buildId,
            message.ifBlank { "TwinCAT PLC build succeeded" },
            SuccessResultImpl(isUpToDate),
        ).withTime(clock()).build()
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a [FinishBuildEvent] with a [FailureResultImpl].
     */
    fun finishFailure(
        message: String = "TwinCAT PLC build failed",
        failureMessage: String? = null,
        throwable: Throwable? = null,
    ): FinishBuildEvent {
        val result = when {
            failureMessage != null && throwable != null -> FailureResultImpl(failureMessage, throwable)
            throwable != null -> FailureResultImpl(throwable)
            failureMessage != null -> FailureResultImpl(failureMessage)
            else -> FailureResultImpl()
        }
        val event = FinishBuildEvent.builder(
            buildId,
            message.ifBlank { "TwinCAT PLC build failed" },
            result,
        ).withTime(clock()).build()
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a [FinishBuildEvent] with a [SkippedResultImpl] representing a cancelled build.
     */
    fun finishCancelled(
        message: String = "TwinCAT PLC build cancelled",
    ): FinishBuildEvent {
        val event = FinishBuildEvent.builder(
            buildId,
            message.ifBlank { "TwinCAT PLC build cancelled" },
            SkippedResultImpl(),
        ).withTime(clock()).build()
        sink.onEvent(buildId, event)
        return event
    }

    companion object {
        const val DEFAULT_BUILD_TITLE: String = "TwinCAT 3.1 PLC Build"
        const val DEFAULT_DIAGNOSTIC_GROUP: String = "TwinCAT PLC Compiler"
        const val SYNC_DIAGNOSTIC_GROUP: String = "TwinCAT ST -> XML Sync"

        fun defaultBuildId(): Any = "twincat-plc-build-${UUID.randomUUID()}"

        /**
         * Maps a plugin [DiagnosticSeverity] to an IntelliJ Build view [MessageEvent.Kind].
         */
        fun toMessageEventKind(severity: DiagnosticSeverity): MessageEvent.Kind = when (severity) {
            DiagnosticSeverity.ERROR -> MessageEvent.Kind.ERROR
            DiagnosticSeverity.WARNING -> MessageEvent.Kind.WARNING
            DiagnosticSeverity.INFO -> MessageEvent.Kind.INFO
        }

        /**
         * Formats the concise Build tree message title for a [CompilerDiagnostic].
         */
        fun formatDiagnosticMessage(diagnostic: CompilerDiagnostic): String {
            val cleanMsg = diagnostic.message.trim().ifBlank { "TwinCAT PLC compiler diagnostic" }
            val code = diagnostic.code?.trim()?.takeIf { it.isNotEmpty() } ?: return cleanMsg
            val alreadyPrefixed = cleanMsg.startsWith("$code:", ignoreCase = true) ||
                cleanMsg.startsWith("$code ", ignoreCase = true)
            return if (alreadyPrefixed) cleanMsg else "$code: $cleanMsg"
        }

        /**
         * Builds the expanded multi-line description displayed when selecting a diagnostic in the Build tool window.
         */
        fun formatDiagnosticDetails(mapped: MappedDiagnosticLocation): String {
            val diag = mapped.diagnostic
            return buildString {
                append(formatDiagnosticMessage(diag))
                val metaParts = buildList {
                    diag.projectName?.takeIf { it.isNotBlank() }?.let { add("Project: $it") }
                    diag.objectName?.takeIf { it.isNotBlank() }?.let { obj ->
                        val member = mapped.memberName?.takeIf { it.isNotBlank() }
                        add(if (member != null) "Object: $obj.$member" else "Object: $obj")
                    }
                    mapped.section?.let { add("Section: ${it.name}") }
                    mapped.filePath?.let { path ->
                        add("Location: $path:${mapped.stLine}:${mapped.stColumn}")
                    }
                }
                if (metaParts.isNotEmpty()) {
                    append('\n')
                    append(metaParts.joinToString(" | "))
                }
            }
        }
    }
}
