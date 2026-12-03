package de.podolak.tools.twincat.st.build

import com.intellij.build.BuildProgressListener
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.FileMessageEventImpl
import com.intellij.build.events.impl.FinishBuildEventImpl
import com.intellij.build.events.impl.MessageEventImpl
import com.intellij.build.events.impl.OutputBuildEventImpl
import com.intellij.build.events.impl.SkippedResultImpl
import com.intellij.build.events.impl.StartBuildEventImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.MappedDiagnosticLocation
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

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
 * Single captured event emitted through a [RecordingBuildSink].
 */
data class RecordedBuildEvent(
    val buildId: Any,
    val event: BuildEvent,
)

/**
 * Thread-safe in-memory [TcBuildSink] for verifying emitted build events in unit and integration tests.
 */
class RecordingBuildSink : TcBuildSink {

    private val recorded = CopyOnWriteArrayList<RecordedBuildEvent>()

    override fun onEvent(buildId: Any, event: BuildEvent) {
        recorded.add(RecordedBuildEvent(buildId = buildId, event = event))
    }

    val records: List<RecordedBuildEvent>
        get() = recorded.toList()

    val events: List<BuildEvent>
        get() = recorded.map { it.event }

    val startEvents: List<StartBuildEventImpl>
        get() = events.filterIsInstance<StartBuildEventImpl>()

    val outputEvents: List<OutputBuildEventImpl>
        get() = events.filterIsInstance<OutputBuildEventImpl>()

    val fileMessageEvents: List<FileMessageEventImpl>
        get() = events.filterIsInstance<FileMessageEventImpl>()

    /**
     * All [MessageEventImpl] events including [FileMessageEventImpl].
     */
    val allMessageEvents: List<MessageEventImpl>
        get() = events.filterIsInstance<MessageEventImpl>()

    /**
     * Project-level [MessageEventImpl] events without a file position (excluding [FileMessageEventImpl]).
     */
    val projectMessageEvents: List<MessageEventImpl>
        get() = events.filter { it is MessageEventImpl && it !is FileMessageEventImpl }
            .map { it as MessageEventImpl }

    val finishEvents: List<FinishBuildEventImpl>
        get() = events.filterIsInstance<FinishBuildEventImpl>()

    fun clear() {
        recorded.clear()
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
     * Emits a [StartBuildEventImpl] backed by a [DefaultBuildDescriptor].
     */
    fun startBuild(
        title: String,
        workingDir: String,
        message: String = "Building TwinCAT PLC project...",
        activateToolWindowWhenAdded: Boolean = true,
        activateToolWindowWhenFailed: Boolean = true,
    ): StartBuildEventImpl {
        val startTime = clock()
        val descriptor = DefaultBuildDescriptor(
            buildId,
            title.ifBlank { DEFAULT_BUILD_TITLE },
            workingDir.ifBlank { "." },
            startTime,
        )
        descriptor.setActivateToolWindowWhenAdded(activateToolWindowWhenAdded)
        descriptor.setActivateToolWindowWhenFailed(activateToolWindowWhenFailed)

        val event = StartBuildEventImpl(descriptor, message)
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a live compiler output line as an [OutputBuildEventImpl] on stdout or stderr.
     */
    fun emitOutput(
        line: String,
        isStdErr: Boolean = false,
        appendNewline: Boolean = true,
    ): OutputBuildEventImpl {
        val normalized = if (appendNewline && !line.endsWith("\n")) "$line\n" else line
        val outputType = if (isStdErr) ProcessOutputType.STDERR else ProcessOutputType.STDOUT
        val event = OutputBuildEventImpl(buildId, normalized, outputType)
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a system-level status output line as an [OutputBuildEventImpl] with [ProcessOutputType.SYSTEM].
     */
    fun emitSystemOutput(
        line: String,
        appendNewline: Boolean = true,
    ): OutputBuildEventImpl {
        val normalized = if (appendNewline && !line.endsWith("\n")) "$line\n" else line
        val event = OutputBuildEventImpl(buildId, normalized, ProcessOutputType.SYSTEM)
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a normalized and source-mapped PLC compiler diagnostic.
     *
     * When [mapped] has a resolved [MappedDiagnosticLocation.filePath], emits a clickable
     * [FileMessageEventImpl] whose [FilePosition] converts the 1-based [MappedDiagnosticLocation.stLine]
     * and [MappedDiagnosticLocation.stColumn] to 0-based IntelliJ coordinates.
     * Otherwise, emits a project-level [MessageEventImpl].
     */
    fun emitDiagnostic(
        mapped: MappedDiagnosticLocation,
        group: String = DEFAULT_DIAGNOSTIC_GROUP,
    ): MessageEventImpl {
        val kind = toMessageEventKind(mapped.diagnostic.severity)
        val summaryMessage = formatDiagnosticMessage(mapped.diagnostic)
        val detailedMessage = formatDiagnosticDetails(mapped)
        val resolvedPath = mapped.filePath

        if (resolvedPath != null) {
            val zeroBasedLine = (mapped.stLine - 1).coerceAtLeast(0)
            val zeroBasedColumn = (mapped.stColumn - 1).coerceAtLeast(0)
            val position = FilePosition(resolvedPath.toFile(), zeroBasedLine, zeroBasedColumn)
            val event = FileMessageEventImpl(
                buildId,
                kind,
                group,
                summaryMessage,
                detailedMessage,
                position,
            )
            sink.onEvent(buildId, event)
            return event
        }

        val event = MessageEventImpl(
            buildId,
            kind,
            group,
            summaryMessage,
            detailedMessage,
        )
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Convenience helper emitting a clickable [FileMessageEventImpl] from 1-based ST line & column coordinates.
     */
    fun emitFileMessage(
        kind: MessageEvent.Kind,
        filePath: Path,
        oneBasedLine: Int,
        oneBasedColumn: Int = 1,
        message: String,
        detailedMessage: String? = null,
        group: String = DEFAULT_DIAGNOSTIC_GROUP,
    ): FileMessageEventImpl {
        val zeroBasedLine = (oneBasedLine - 1).coerceAtLeast(0)
        val zeroBasedColumn = (oneBasedColumn - 1).coerceAtLeast(0)
        val position = FilePosition(filePath.toFile(), zeroBasedLine, zeroBasedColumn)
        val event = FileMessageEventImpl(
            buildId,
            kind,
            group,
            message.ifBlank { "TwinCAT PLC diagnostic" },
            detailedMessage,
            position,
        )
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a project-level [MessageEventImpl] without a file position.
     */
    fun emitMessage(
        kind: MessageEvent.Kind,
        message: String,
        detailedMessage: String? = null,
        group: String = DEFAULT_DIAGNOSTIC_GROUP,
    ): MessageEventImpl {
        val event = MessageEventImpl(
            buildId,
            kind,
            group,
            message.ifBlank { "TwinCAT PLC diagnostic" },
            detailedMessage,
        )
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a [FinishBuildEventImpl] with a [SuccessResultImpl].
     */
    fun finishSuccess(
        message: String = "TwinCAT PLC build succeeded",
        isUpToDate: Boolean = false,
    ): FinishBuildEventImpl {
        val event = FinishBuildEventImpl(
            buildId,
            null,
            clock(),
            message.ifBlank { "TwinCAT PLC build succeeded" },
            SuccessResultImpl(isUpToDate),
        )
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a [FinishBuildEventImpl] with a [FailureResultImpl].
     */
    fun finishFailure(
        message: String = "TwinCAT PLC build failed",
        failureMessage: String? = null,
        throwable: Throwable? = null,
    ): FinishBuildEventImpl {
        val result = when {
            failureMessage != null && throwable != null -> FailureResultImpl(failureMessage, throwable)
            throwable != null -> FailureResultImpl(throwable)
            failureMessage != null -> FailureResultImpl(failureMessage)
            else -> FailureResultImpl()
        }
        val event = FinishBuildEventImpl(
            buildId,
            null,
            clock(),
            message.ifBlank { "TwinCAT PLC build failed" },
            result,
        )
        sink.onEvent(buildId, event)
        return event
    }

    /**
     * Emits a [FinishBuildEventImpl] with a [SkippedResultImpl] representing a cancelled build.
     */
    fun finishCancelled(
        message: String = "TwinCAT PLC build cancelled",
    ): FinishBuildEventImpl {
        val event = FinishBuildEventImpl(
            buildId,
            null,
            clock(),
            message.ifBlank { "TwinCAT PLC build cancelled" },
            SkippedResultImpl(),
        )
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
