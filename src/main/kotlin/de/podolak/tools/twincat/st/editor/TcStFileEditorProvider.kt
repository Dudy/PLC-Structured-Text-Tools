package de.podolak.tools.twincat.st.editor

import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.fileEditor.impl.text.TextEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.LocalTimeCounter
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcDutFileType
import de.podolak.tools.twincat.st.lang.TcFileTypes
import de.podolak.tools.twincat.st.lang.TcGvlFileType
import de.podolak.tools.twincat.st.lang.TcPouFileType
import de.podolak.tools.twincat.st.xml.TcXmlParseException
import de.podolak.tools.twincat.st.xml.TcXmlPreservation
import org.jdom.Element
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent

/**
 * Primary [FileEditorProvider] that projects TwinCAT 3.1 XML PLC source files
 * (`.TcPOU`, `.TcDUT`, `.TcGVL`) into a full plain-text Structured Text editor ([TcStFileEditor])
 * with an embedded read-only `"Raw XML"` tab.
 */
class TcStFileEditorProvider : FileEditorProvider, DumbAware {

    override fun accept(project: Project, file: VirtualFile): Boolean {
        if (!file.isValid || file.isDirectory || !file.exists()) return false
        val isSupportedExtension = TcFileTypes.isTwinCatSourceFile(file)
        val isSupportedFileType = file.fileType.let {
            it == TcPouFileType || it == TcDutFileType || it == TcGvlFileType
        }
        return (isSupportedExtension || isSupportedFileType) && !file.fileType.isBinary
    }

    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        return try {
            TcStFileEditor(project, file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TcXmlParseException) {
            LOG.warn("Malformed TwinCAT XML in '${file.path}'; opening read-only fallback view", e)
            val rawBytes = runCatching {
                ReadAction.compute<ByteArray, IOException> { file.contentsToByteArray() }
            }.getOrNull()
            createFallbackEditor(project, file, rawBytes, e.message ?: "Invalid TwinCAT XML")
        } catch (e: IOException) {
            LOG.warn("I/O error while reading TwinCAT XML '${file.path}'; opening read-only fallback view", e)
            createFallbackEditor(project, file, null, e.message ?: "I/O error reading file")
        } catch (e: Throwable) {
            if (e is ControlFlowException) throw e
            LOG.warn("Unexpected error projecting TwinCAT XML '${file.path}'; opening read-only fallback view", e)
            val rawBytes = runCatching {
                ReadAction.compute<ByteArray, IOException> { file.contentsToByteArray() }
            }.getOrNull()
            createFallbackEditor(project, file, rawBytes, e.message ?: e::class.java.simpleName)
        }
    }

    override fun getEditorTypeId(): String = EDITOR_TYPE_ID

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR

    override fun readState(sourceElement: Element, project: Project, file: VirtualFile): FileEditorState =
        TextEditorProvider.getInstance().readState(sourceElement, project, file)

    override fun writeState(state: FileEditorState, project: Project, targetElement: Element) {
        if (state is TextEditorState) {
            TextEditorProvider.getInstance().writeState(state, project, targetElement)
        }
    }

    private fun createFallbackEditor(
        project: Project,
        file: VirtualFile,
        rawBytes: ByteArray?,
        reason: String,
    ): FileEditor {
        val safeReason = reason.replace("*)", "* )").replace("\r\n", "\n").replace('\r', '\n')
        val rawBody = if (rawBytes != null) {
            val (decoded, _) = TcXmlPreservation.decodeUtf8WithBom(rawBytes)
            TcXmlPreservation.normalizeLineEndings(decoded, TcXmlPreservation.LF)
        } else {
            ""
        }

        val fallbackContent = buildString {
            appendLine("(* ============================================================================")
            appendLine(" * TwinCAT XML Projection Warning")
            appendLine(" * File: ${file.name}")
            appendLine(" * Reason: $safeReason")
            appendLine(" *")
            appendLine(" * This view is read-only to avoid corrupting the backing XML file.")
            appendLine(" * Repair the XML file externally and reopen.")
            appendLine(" * ============================================================================ *)")
            if (rawBody.isNotEmpty()) {
                appendLine()
                append(rawBody)
            }
        }

        val fallbackFile = LightVirtualFile(
            TcVirtualStFile.projectedFileName(file),
            StFileType,
            fallbackContent,
            StandardCharsets.UTF_8,
            LocalTimeCounter.currentTime(),
        ).apply {
            language = StLanguage
            setCharset(StandardCharsets.UTF_8)
            isWritable = false
            putUserData(TcVirtualStFile.BACKING_FILE_KEY, file)
            putUserData(TcVirtualStFile.BACKING_PATH_KEY, TcVirtualStFile.normalizePath(file.path))
            putUserData(TcVirtualStFile.BACKING_XML_FILE_KEY, file)
        }

        val delegate = TextEditorProvider.getInstance().createEditor(project, fallbackFile) as TextEditor
        delegate.editor.document.setReadOnly(true)
        return TcFallbackStFileEditor(
            backingFile = file,
            delegate = delegate,
            parseErrorMessage = reason,
        )
    }

    companion object {
        const val EDITOR_TYPE_ID: String = "twincat-st-projected-editor"

        private val LOG: Logger = Logger.getInstance(TcStFileEditorProvider::class.java)
    }
}

/**
 * Read-only fallback [TextEditor] shown when a TwinCAT XML file cannot be parsed into a valid
 * [de.podolak.tools.twincat.st.model.TcObjectModel], preventing IDE crashes and protecting the backing XML.
 */
internal class TcFallbackStFileEditor(
    private val backingFile: VirtualFile,
    private val delegate: TextEditor,
    val parseErrorMessage: String,
) : UserDataHolderBase(), TextEditor {

    private val disposed = AtomicBoolean(false)

    init {
        putUserData(FileEditor.FILE_KEY, backingFile)
        putUserData(TcVirtualStFile.BACKING_FILE_KEY, backingFile)
        putUserData(TcVirtualStFile.BACKING_PATH_KEY, TcVirtualStFile.normalizePath(backingFile.path))
        putUserData(TcVirtualStFile.BACKING_XML_FILE_KEY, backingFile)
    }

    override fun getEditor(): Editor = delegate.editor

    override fun isEditorLoaded(): Boolean = delegate.isEditorLoaded

    override fun getComponent(): JComponent = delegate.component

    override fun getPreferredFocusedComponent(): JComponent? = delegate.preferredFocusedComponent

    override fun getName(): String = TcStFileEditor.EDITOR_NAME

    override fun getFile(): VirtualFile = backingFile

    override fun getFilesToRefresh(): List<VirtualFile> = listOf(backingFile)

    override fun getState(level: FileEditorStateLevel): FileEditorState = delegate.getState(level)

    override fun setState(state: FileEditorState) = delegate.setState(state)

    override fun setState(state: FileEditorState, exactState: Boolean) = delegate.setState(state, exactState)

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = !disposed.get() && backingFile.isValid && delegate.isValid

    override fun selectNotify() = delegate.selectNotify()

    override fun deselectNotify() = delegate.deselectNotify()

    override fun addPropertyChangeListener(listener: PropertyChangeListener) =
        delegate.addPropertyChangeListener(listener)

    override fun removePropertyChangeListener(listener: PropertyChangeListener) =
        delegate.removePropertyChangeListener(listener)

    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? = delegate.backgroundHighlighter

    override fun getCurrentLocation(): FileEditorLocation? = delegate.currentLocation

    override fun getStructureViewBuilder(): StructureViewBuilder? =
        ReadAction.compute<StructureViewBuilder?, RuntimeException> { delegate.structureViewBuilder }

    override fun canNavigateTo(navigatable: Navigatable): Boolean = delegate.canNavigateTo(navigatable)

    override fun navigateTo(navigatable: Navigatable) = delegate.navigateTo(navigatable)

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        Disposer.dispose(delegate)
    }
}
