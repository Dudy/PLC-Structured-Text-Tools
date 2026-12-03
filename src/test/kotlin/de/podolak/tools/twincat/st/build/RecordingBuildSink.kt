package de.podolak.tools.twincat.st.build

import com.intellij.build.events.BuildEvent
import com.intellij.build.events.FileMessageEvent
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.StartBuildEvent
import java.util.concurrent.CopyOnWriteArrayList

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

    val startEvents: List<StartBuildEvent>
        get() = events.filterIsInstance<StartBuildEvent>()

    val outputEvents: List<OutputBuildEvent>
        get() = events.filterIsInstance<OutputBuildEvent>()

    val fileMessageEvents: List<FileMessageEvent>
        get() = events.filterIsInstance<FileMessageEvent>()

    /**
     * All [MessageEvent] events including [FileMessageEvent].
     */
    val allMessageEvents: List<MessageEvent>
        get() = events.filterIsInstance<MessageEvent>()

    /**
     * Project-level [MessageEvent] events without a file position (excluding [FileMessageEvent]).
     */
    val projectMessageEvents: List<MessageEvent>
        get() = events.filter { it is MessageEvent && it !is FileMessageEvent }
            .map { it as MessageEvent }

    val finishEvents: List<FinishBuildEvent>
        get() = events.filterIsInstance<FinishBuildEvent>()

    fun clear() {
        recorded.clear()
    }
}
