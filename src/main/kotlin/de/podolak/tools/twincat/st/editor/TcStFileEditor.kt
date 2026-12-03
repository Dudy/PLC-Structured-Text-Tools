package de.podolak.tools.twincat.st.editor

import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.LocalTimeCounter
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcStSplitter
import de.podolak.tools.twincat.st.xml.TcXmlParseException
import de.podolak.tools.twincat.st.xml.TcXmlParser
import de.podolak.tools.twincat.st.xml.TcXmlPreservation
import de.podolak.tools.twincat.st.xml.TcXmlSerializer
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Projected plain-text Structured Text [TextEditor] + read-only Raw XML viewer backed by a
 * TwinCAT 3.1 XML file (`.TcPOU`, `.TcDUT`, or `.TcGVL`).
 *
 * Tab 1 (`"Structured Text"`) hosts a full native IntelliJ [TextEditor] bound to [TcVirtualStFile]
 * for full ST PSI parsing, syntax highlighting, folding, formatting, undo/redo, search/replace,
 * completion, and navigation. Tab 2 (`"Raw XML"`) hosts a synchronized read-only [TextEditor]
 * displaying the backing XML source.
 */
class TcStFileEditor(
    val project: Project,
    val backingFile: VirtualFile,
) : UserDataHolderBase(), TextEditor, DumbAware {

    /** Normalized forward-slash path of [backingFile]. */
    val backingFilePath: String = TcVirtualStFile.normalizePath(backingFile.path)

    private val virtualStFile: TcVirtualStFile
    private val stTextEditor: TextEditor
    private val stDocument: Document
    private val rawXmlVirtualFile: LightVirtualFile
    private val rawXmlTextEditor: TextEditor
    private val rawXmlDocument: Document
    private val tabbedPane: JBTabbedPane
    private val rootComponent: JPanel

    private val propertyChangeSupport = PropertyChangeSupport(this)
    private val disposed = AtomicBoolean(false)
    private val reloadingFromXml = AtomicBoolean(false)
    private val flushingToXml = AtomicBoolean(false)

    @Volatile
    private var originalModelState: TcObjectModel

    @Volatile
    private var currentSourceMapState: StXmlSourceMap

    @Volatile
    private var syncStatusState: TcSyncStatus = TcSyncStatus.CLEAN

    @Volatile
    private var syncStatusMessageState: String? = null

    /** SHA-256 hex digest of the backing XML file bytes at the last clean projection, save, or reload. */
    @Volatile
    var lastDiskHash: String
        private set

    /** VFS modification stamp of [backingFile] at the last clean projection or save. */
    @Volatile
    var lastSyncedXmlStamp: Long = backingFile.modificationStamp
        private set

    /** OS timestamp of [backingFile] at the last clean projection or save. */
    @Volatile
    var lastSyncedXmlTimeStamp: Long = backingFile.timeStamp
        private set

    /** SHA-256 hex digest of the projected ST text at the last clean projection or save. */
    @Volatile
    var lastSyncedStHash: String
        private set

    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (disposed.get() || reloadingFromXml.get()) return
            handleProjectedDocumentChanged(event)
        }
    }

    init {
        val initialBytes = ReadAction.compute<ByteArray, IOException> { backingFile.contentsToByteArray() }
        lastDiskHash = computeSha256(initialBytes)

        val parsedModel = TcXmlParser.parseBytes(initialBytes, fileName = backingFile.name)
        val projection = TcStProjector.project(parsedModel)

        originalModelState = projection.model
        currentSourceMapState = projection.sourceMap

        virtualStFile = TcVirtualStFile(
            backingFile = backingFile,
            fileKind = parsedModel.kind,
            initialStText = projection.stText,
            initialModel = projection.model,
            initialSourceMap = projection.sourceMap,
        )

        stTextEditor = TextEditorProvider.getInstance().createEditor(project, virtualStFile) as TextEditor
        stDocument = stTextEditor.editor.document
        lastSyncedStHash = computeTextHash(stDocument.text)

        rawXmlVirtualFile = LightVirtualFile(
            backingFile.name,
            resolveRawXmlFileType(),
            normalizeXmlTextForDocument(initialBytes),
            StandardCharsets.UTF_8,
            LocalTimeCounter.currentTime(),
        ).apply {
            setCharset(StandardCharsets.UTF_8)
            isWritable = false
        }

        rawXmlTextEditor = TextEditorProvider.getInstance().createEditor(project, rawXmlVirtualFile) as TextEditor
        rawXmlDocument = rawXmlTextEditor.editor.document
        rawXmlDocument.setReadOnly(true)
        (rawXmlTextEditor.editor as? EditorEx)?.isViewer = true

        tabbedPane = JBTabbedPane().apply {
            addTab(EDITOR_NAME, stTextEditor.component)
            addTab(RAW_XML_TAB_NAME, rawXmlTextEditor.component)
            selectedIndex = ST_TAB_INDEX
        }
        rootComponent = JPanel(BorderLayout()).apply {
            add(tabbedPane, BorderLayout.CENTER)
        }

        putUserData(TcVirtualStFile.BACKING_FILE_KEY, backingFile)
        putUserData(TcVirtualStFile.BACKING_PATH_KEY, backingFilePath)
        putUserData(TcVirtualStFile.BACKING_XML_FILE_KEY, backingFile)

        if (!backingFile.isWritable) {
            stDocument.setReadOnly(true)
        }

        attachBackingMetadataToDocumentAndPsi()
        stDocument.addDocumentListener(documentListener, this)

        if (!project.isDisposed) {
            TcDocumentSyncService.getInstance(project)
            TcOpenEditorRegistry.getInstance(project).register(this)
            TcEditorRegistry.getInstance(project).register(this)
        }
    }

    // -------------------------------------------------------------------------
    // TwinCAT Projection & Synchronization API (WP-13 / WP-14 / WP-17 / WP-20 / WP-24)
    // -------------------------------------------------------------------------

    fun getTextEditor(): TextEditor = stTextEditor

    fun getRawXmlTextEditor(): TextEditor = rawXmlTextEditor

    fun getTabbedPane(): JBTabbedPane = tabbedPane

    fun getVirtualStFile(): TcVirtualStFile = virtualStFile

    fun getStDocument(): Document = stDocument

    /** Alias for [getStDocument]. */
    fun getProjectedDocument(): Document = stDocument

    fun getRawXmlDocument(): Document = rawXmlDocument

    fun getCurrentSourceMap(): StXmlSourceMap = currentSourceMapState

    /** Alias for [getCurrentSourceMap]. */
    fun getSourceMap(): StXmlSourceMap = currentSourceMapState

    fun getOriginalModel(): TcObjectModel = originalModelState

    fun getSyncStatus(): TcSyncStatus = syncStatusState

    fun getSyncStatusMessage(): String? = syncStatusMessageState

    fun isFlushingToXml(): Boolean = flushingToXml.get()

    fun isReloadingFromXml(): Boolean = reloadingFromXml.get()

    fun isDisposed(): Boolean = disposed.get()

    /**
     * Returns `true` if [backingFile] has been modified since the last projection, save, or reload.
     */
    fun hasExternalXmlChanged(): Boolean =
        backingFile.isValid &&
            (backingFile.modificationStamp != lastSyncedXmlStamp ||
                backingFile.timeStamp != lastSyncedXmlTimeStamp)

    /**
     * Updates model, source map, disk hash, raw XML viewer contents, and resets status to
     * [TcSyncStatus.CLEAN] after a successful ST -> XML save/flush.
     */
    fun updateAfterSave(
        newModel: TcObjectModel,
        newSourceMap: StXmlSourceMap,
        newDiskHash: String,
        xmlBytes: ByteArray,
    ) {
        if (disposed.get()) return

        originalModelState = newModel
        currentSourceMapState = newSourceMap
        lastDiskHash = newDiskHash
        lastSyncedXmlStamp = backingFile.modificationStamp
        lastSyncedXmlTimeStamp = backingFile.timeStamp
        lastSyncedStHash = ReadAction.compute<String, RuntimeException> { computeTextHash(stDocument.text) }

        virtualStFile.updateProjectionMetadata(
            model = newModel,
            sourceMap = newSourceMap,
            document = stDocument,
            psiFile = resolveProjectedPsiFile(),
        )
        refreshRawXmlViewer(xmlBytes)
        updateSyncState(status = TcSyncStatus.CLEAN, message = null)
    }

    /**
     * Marks this editor with a conflict or structural error [status] and optional banner [message].
     */
    fun setConflictOrErrorStatus(status: TcSyncStatus, message: String?) {
        if (disposed.get()) return
        updateSyncState(status = status, message = message)
    }

    /**
     * Re-reads [backingFile] from disk, re-parses via [TcXmlParser], projects via [TcStProjector],
     * updates the ST [Document], refreshes the `"Raw XML"` viewer, updates [lastDiskHash], and
     * resets status to [TcSyncStatus.CLEAN] without firing dirty document events.
     *
     * Returns `true` if reload succeeded, or `false` if the file was invalid, unreadable, or
     * contained malformed XML (preserving the existing ST buffer on failure).
     */
    fun reloadFromBackingFile(): Boolean {
        if (disposed.get() || !backingFile.isValid) return false

        val bytes = try {
            ReadAction.compute<ByteArray, IOException> { backingFile.contentsToByteArray() }
        } catch (e: IOException) {
            LOG.warn("Failed to read TwinCAT XML file '$backingFilePath' during reload", e)
            setConflictOrErrorStatus(
                status = TcSyncStatus.STRUCTURAL_ERROR,
                message = "Failed to read TwinCAT XML file '${backingFile.name}': ${e.message ?: "I/O error"}",
            )
            return false
        }

        val parsedModel = try {
            TcXmlParser.parseBytes(bytes, fileName = backingFile.name)
        } catch (e: TcXmlParseException) {
            LOG.warn("Failed to parse TwinCAT XML file '$backingFilePath' during reload", e)
            setConflictOrErrorStatus(
                status = TcSyncStatus.STRUCTURAL_ERROR,
                message = e.message ?: "Malformed TwinCAT XML in '${backingFile.name}'",
            )
            return false
        }

        val projection = TcStProjector.project(parsedModel)
        val backingWritable = backingFile.isWritable

        reloadingFromXml.set(true)
        try {
            runUndoTransparentWriteAction {
                if (disposed.get()) return@runUndoTransparentWriteAction
                val wasReadOnly = !stDocument.isWritable
                if (wasReadOnly) {
                    stDocument.setReadOnly(false)
                }
                try {
                    if (stDocument.text != projection.stText) {
                        stDocument.setText(projection.stText)
                    }
                } finally {
                    virtualStFile.isWritable = backingWritable
                    stDocument.setReadOnly(!backingWritable)
                }
                if (!project.isDisposed) {
                    PsiDocumentManager.getInstance(project).commitDocument(stDocument)
                }
            }
        } finally {
            reloadingFromXml.set(false)
        }

        refreshRawXmlViewer(bytes)

        originalModelState = projection.model
        currentSourceMapState = projection.sourceMap
        lastDiskHash = computeSha256(bytes)
        lastSyncedStHash = computeTextHash(projection.stText)
        lastSyncedXmlStamp = backingFile.modificationStamp
        lastSyncedXmlTimeStamp = backingFile.timeStamp

        virtualStFile.updateProjectionMetadata(
            model = projection.model,
            sourceMap = projection.sourceMap,
            document = stDocument,
            psiFile = resolveProjectedPsiFile(),
        )
        updateSyncState(status = TcSyncStatus.CLEAN, message = null)
        return true
    }

    /** Alias for [reloadFromBackingFile]. */
    fun reloadFromXml(): Boolean = reloadFromBackingFile()

    /**
     * Splits the current projected Structured Text buffer via [TcStSplitter] and writes lossless
     * TwinCAT XML back to [backingFile] via [TcXmlSerializer].
     *
     * On [StSplitResult.StructuralError], marks this editor [TcSyncStatus.STRUCTURAL_ERROR] and
     * leaves [backingFile] completely untouched so broken intermediate edits never corrupt XML.
     */
    fun flushToXml(): TcSyncResult {
        if (disposed.get()) {
            return TcSyncResult(
                filePath = backingFilePath,
                success = false,
                status = syncStatusState,
                message = "Projected ST editor is already disposed",
            )
        }
        if (!backingFile.isValid) {
            val msg = "Backing TwinCAT XML file is no longer valid: ${backingFile.name}"
            setConflictOrErrorStatus(TcSyncStatus.EXTERNAL_CONFLICT, msg)
            return TcSyncResult(
                filePath = backingFilePath,
                success = false,
                status = TcSyncStatus.EXTERNAL_CONFLICT,
                message = msg,
            )
        }
        if (!backingFile.isWritable) {
            val msg = "Backing TwinCAT XML file is read-only: ${backingFile.name}"
            return TcSyncResult(
                filePath = backingFilePath,
                success = false,
                status = syncStatusState,
                message = msg,
            )
        }

        val stText = ReadAction.compute<String, RuntimeException> { stDocument.text }
        val baseModel = originalModelState

        return when (val splitResult = TcStSplitter.split(stText, baseModel)) {
            is StSplitResult.StructuralError -> {
                val errorMsg = if (splitResult.stLine != null) {
                    "Line ${splitResult.stLine}: ${splitResult.message}"
                } else {
                    splitResult.message
                }
                setConflictOrErrorStatus(TcSyncStatus.STRUCTURAL_ERROR, errorMsg)
                TcSyncResult(
                    filePath = backingFilePath,
                    success = false,
                    status = TcSyncStatus.STRUCTURAL_ERROR,
                    message = errorMsg,
                )
            }

            is StSplitResult.Success -> {
                val xmlBytes = TcXmlSerializer.serializeToBytes(splitResult.model)
                try {
                    flushingToXml.set(true)
                    val existingBytes = runCatching {
                        ReadAction.compute<ByteArray, IOException> { backingFile.contentsToByteArray() }
                    }.getOrNull()
                    if (existingBytes == null || !existingBytes.contentEquals(xmlBytes)) {
                        writeBackingXmlBytes(xmlBytes)
                    }
                } catch (e: IOException) {
                    LOG.warn("Failed to write TwinCAT XML file '$backingFilePath'", e)
                    val errorMsg = "Failed to write TwinCAT XML file '${backingFile.name}': ${e.message ?: "I/O error"}"
                    return TcSyncResult(
                        filePath = backingFilePath,
                        success = false,
                        status = syncStatusState,
                        message = errorMsg,
                    )
                } finally {
                    flushingToXml.set(false)
                }

                updateAfterSave(
                    newModel = splitResult.model,
                    newSourceMap = splitResult.sourceMap,
                    newDiskHash = computeSha256(xmlBytes),
                    xmlBytes = xmlBytes,
                )

                TcSyncResult(
                    filePath = backingFilePath,
                    success = true,
                    status = TcSyncStatus.CLEAN,
                    message = null,
                )
            }
        }
    }

    /**
     * Switches to the `"Structured Text"` tab and moves the caret to the given 1-based [line1Based]
     * and [column1Based] position (clamped safely to valid document bounds).
     */
    fun navigateToStLine(line1Based: Int, column1Based: Int = 1) {
        if (disposed.get()) return
        val zeroBasedLine = (line1Based - 1).coerceAtLeast(0)
        val zeroBasedColumn = (column1Based - 1).coerceAtLeast(0)
        selectStructuredTextTab()
        moveCaretToLogicalPosition(zeroBasedLine, zeroBasedColumn)
    }

    /**
     * Updates the synchronization status and optional message, firing [FileEditor.getPropModified]
     * and notifying open-editor registry listeners when state changes.
     */
    fun updateSyncState(
        status: TcSyncStatus,
        message: String? = null,
        model: TcObjectModel? = null,
        sourceMap: StXmlSourceMap? = null,
    ) {
        if (model != null) {
            originalModelState = model
            virtualStFile.lastParsedModel = model
        }
        if (sourceMap != null) {
            currentSourceMapState = sourceMap
            virtualStFile.sourceMap = sourceMap
        }
        if (model != null || sourceMap != null) {
            attachBackingMetadataToDocumentAndPsi()
        }

        val oldStatus = syncStatusState
        val oldMessage = syncStatusMessageState
        val oldModified = oldStatus != TcSyncStatus.CLEAN
        val newModified = status != TcSyncStatus.CLEAN

        syncStatusState = status
        syncStatusMessageState = message

        if (oldModified != newModified) {
            propertyChangeSupport.firePropertyChange(FileEditor.getPropModified(), oldModified, newModified)
        }
        if (oldStatus != status || oldMessage != message) {
            if (!project.isDisposed) {
                TcOpenEditorRegistry.getInstance(project).notifySyncStateChanged(this, oldStatus, status, message)
                TcEditorRegistry.getInstance(project).notifySyncStateChanged(this, oldStatus, status, message)
            }
        }
    }

    // -------------------------------------------------------------------------
    // TextEditor / NavigatableFileEditor / FileEditor Implementation
    // -------------------------------------------------------------------------

    override fun getEditor(): Editor = stTextEditor.editor

    override fun getComponent(): JComponent = rootComponent

    override fun getPreferredFocusedComponent(): JComponent? =
        if (tabbedPane.selectedIndex == RAW_XML_TAB_INDEX) {
            rawXmlTextEditor.preferredFocusedComponent
        } else {
            stTextEditor.preferredFocusedComponent
        }

    override fun getName(): String = EDITOR_NAME

    override fun getFile(): VirtualFile = backingFile

    override fun getFilesToRefresh(): List<VirtualFile> = listOf(backingFile)

    override fun getState(level: FileEditorStateLevel): FileEditorState = stTextEditor.getState(level)

    override fun setState(state: FileEditorState) {
        stTextEditor.setState(state)
    }

    override fun setState(state: FileEditorState, exactState: Boolean) {
        stTextEditor.setState(state, exactState)
    }

    override fun isModified(): Boolean = syncStatusState != TcSyncStatus.CLEAN

    override fun isValid(): Boolean =
        !disposed.get() && backingFile.isValid && stTextEditor.isValid && rawXmlTextEditor.isValid

    override fun selectNotify() {
        stTextEditor.selectNotify()
    }

    override fun deselectNotify() {
        stTextEditor.deselectNotify()
    }

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.addPropertyChangeListener(listener)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.removePropertyChangeListener(listener)
    }

    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? =
        stTextEditor.backgroundHighlighter

    override fun getCurrentLocation(): FileEditorLocation? = stTextEditor.currentLocation

    override fun getStructureViewBuilder(): StructureViewBuilder? =
        ReadAction.compute<StructureViewBuilder?, RuntimeException> { stTextEditor.structureViewBuilder }

    override fun canNavigateTo(navigatable: Navigatable): Boolean {
        if (navigatable is OpenFileDescriptor) {
            return navigatable.line >= 0 || navigatable.offset >= 0
        }
        return stTextEditor.canNavigateTo(navigatable)
    }

    override fun navigateTo(navigatable: Navigatable) {
        if (disposed.get()) return
        if (navigatable is OpenFileDescriptor) {
            navigateToDescriptor(navigatable)
            return
        }
        if (stTextEditor.canNavigateTo(navigatable)) {
            selectStructuredTextTab()
            stTextEditor.navigateTo(navigatable)
        }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        if (!project.isDisposed) {
            TcOpenEditorRegistry.getInstance(project).unregister(this)
            TcEditorRegistry.getInstance(project).unregister(this)
        }
        Disposer.dispose(stTextEditor)
        Disposer.dispose(rawXmlTextEditor)
    }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    private fun resolveProjectedPsiFile(): PsiFile? {
        if (project.isDisposed) return null
        return ReadAction.compute<PsiFile?, RuntimeException> {
            PsiDocumentManager.getInstance(project).getPsiFile(stDocument)
                ?: PsiManager.getInstance(project).findFile(virtualStFile)
        }
    }

    private fun attachBackingMetadataToDocumentAndPsi() {
        virtualStFile.attachUserData(
            document = stDocument,
            psiFile = resolveProjectedPsiFile(),
        )
    }

    private fun handleProjectedDocumentChanged(event: DocumentEvent) {
        val currentHash = computeTextHash(event.document.text)
        val currentStatus = syncStatusState
        val newStatus = when {
            currentStatus == TcSyncStatus.EXTERNAL_CONFLICT -> TcSyncStatus.EXTERNAL_CONFLICT
            currentHash == lastSyncedStHash -> TcSyncStatus.CLEAN
            else -> TcSyncStatus.DIRTY
        }
        val newMessage = when (newStatus) {
            TcSyncStatus.EXTERNAL_CONFLICT -> syncStatusMessageState
            else -> null
        }

        updateSyncState(status = newStatus, message = newMessage)
        if (!project.isDisposed) {
            TcOpenEditorRegistry.getInstance(project).notifyDocumentChanged(this, event)
            TcEditorRegistry.getInstance(project).notifyDocumentChanged(this, event)
        }
    }

    private fun selectStructuredTextTab() {
        if (tabbedPane.selectedIndex != ST_TAB_INDEX) {
            tabbedPane.selectedIndex = ST_TAB_INDEX
        }
    }

    private fun moveCaretToLogicalPosition(zeroBasedLine: Int, zeroBasedColumn: Int) {
        val stEditor = stTextEditor.editor
        val doc = stEditor.document
        val maxLine = (doc.lineCount - 1).coerceAtLeast(0)
        val targetLine = zeroBasedLine.coerceIn(0, maxLine)
        val targetColumn = zeroBasedColumn.coerceAtLeast(0)
        val targetPos = LogicalPosition(targetLine, targetColumn)
        stEditor.caretModel.removeSecondaryCarets()
        stEditor.caretModel.moveToLogicalPosition(targetPos)
        stEditor.selectionModel.removeSelection()
        revealCaretLine(stEditor)
    }

    private fun navigateToDescriptor(descriptor: OpenFileDescriptor) {
        val stEditor = stTextEditor.editor
        val doc = stEditor.document
        selectStructuredTextTab()

        if (descriptor.line >= 0) {
            moveCaretToLogicalPosition(descriptor.line, descriptor.column)
        } else if (descriptor.offset >= 0) {
            val targetOffset = descriptor.offset.coerceIn(0, doc.textLength)
            stEditor.caretModel.removeSecondaryCarets()
            stEditor.caretModel.moveToOffset(targetOffset)
            stEditor.selectionModel.removeSelection()
            revealCaretLine(stEditor)
        }
    }

    private fun revealCaretLine(editor: Editor) {
        val document = editor.document
        val line = document.getLineNumber(editor.caretModel.offset)
        val range = TextRange(document.getLineStartOffset(line), document.getLineEndOffset(line))
        val folding = editor.foldingModel
        folding.runBatchFoldingOperation {
            folding.allFoldRegions.forEach { region ->
                if (!region.isExpanded && range.intersects(region)) {
                    region.isExpanded = true
                }
            }
        }
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    private fun refreshRawXmlViewer(xmlBytes: ByteArray) {
        val normalizedXml = normalizeXmlTextForDocument(xmlBytes)
        runUndoTransparentWriteAction {
            if (disposed.get()) return@runUndoTransparentWriteAction
            rawXmlVirtualFile.isWritable = true
            rawXmlDocument.setReadOnly(false)
            try {
                if (rawXmlDocument.text != normalizedXml) {
                    rawXmlDocument.setText(normalizedXml)
                }
            } finally {
                rawXmlDocument.setReadOnly(true)
                rawXmlVirtualFile.isWritable = false
            }
        }
    }

    private fun writeBackingXmlBytes(xmlBytes: ByteArray) {
        val app = ApplicationManager.getApplication()
        if (app.isWriteAccessAllowed) {
            backingFile.setBinaryContent(xmlBytes, -1L, -1L, this)
        } else if (app.isDispatchThread) {
            WriteAction.run<IOException> {
                backingFile.setBinaryContent(xmlBytes, -1L, -1L, this)
            }
        } else {
            WriteAction.runAndWait<IOException> {
                backingFile.setBinaryContent(xmlBytes, -1L, -1L, this)
            }
        }
    }

    private fun runUndoTransparentWriteAction(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        val executeWrite = {
            if (app.isWriteAccessAllowed) {
                action()
            } else {
                WriteAction.run<RuntimeException> { action() }
            }
        }
        val runTransparent = {
            val commandProcessor = CommandProcessor.getInstance()
            if (commandProcessor.isCommandInProgress || commandProcessor.isUndoTransparentActionInProgress) {
                executeWrite()
            } else {
                commandProcessor.runUndoTransparentAction { executeWrite() }
            }
        }
        if (app.isDispatchThread) {
            runTransparent()
        } else {
            app.invokeAndWait { runTransparent() }
        }
    }

    companion object {
        const val EDITOR_NAME: String = "Structured Text"
        const val RAW_XML_TAB_NAME: String = "Raw XML"
        const val ST_TAB_INDEX: Int = 0
        const val RAW_XML_TAB_INDEX: Int = 1

        private val LOG: Logger = Logger.getInstance(TcStFileEditor::class.java)
        private const val HEX_CHARS: String = "0123456789abcdef"

        internal fun resolveRawXmlFileType(): FileType {
            val candidate = runCatching {
                FileTypeManager.getInstance().getFileTypeByExtension("xml")
            }.getOrNull()
            return if (candidate == null || candidate == UnknownFileType.INSTANCE) {
                PlainTextFileType.INSTANCE
            } else {
                candidate
            }
        }

        internal fun normalizeXmlTextForDocument(xmlBytes: ByteArray): String {
            val (decoded, _) = TcXmlPreservation.decodeUtf8WithBom(xmlBytes)
            return TcXmlPreservation.normalizeLineEndings(decoded, TcXmlPreservation.LF)
        }

        @JvmStatic
        fun computeSha256(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(bytes)
            val hex = StringBuilder(hash.size * 2)
            for (b in hash) {
                val value = b.toInt() and 0xFF
                hex.append(HEX_CHARS[value ushr 4])
                hex.append(HEX_CHARS[value and 0x0F])
            }
            return hex.toString()
        }

        internal fun computeTextHash(text: String): String =
            computeSha256(text.toByteArray(StandardCharsets.UTF_8))
    }
}

/**
 * Thread-safe per-project registry tracking open [TcStFileEditor] instances keyed by normalized
 * `backingFilePath` (as well as backing [VirtualFile], projected [TcVirtualStFile], and ST [Document]).
 *
 * Used by `TcDocumentSyncService` (WP-14), `StReference` / navigation (WP-17), rename refactoring
 * (WP-20), and pre-build flush (WP-24).
 */
@Service(Service.Level.PROJECT)
class TcOpenEditorRegistry(private val project: Project) : Disposable {

    private val allEditors = CopyOnWriteArrayList<TcStFileEditor>()
    private val editorsByPathKey = ConcurrentHashMap<String, CopyOnWriteArrayList<TcStFileEditor>>()
    private val editorsByBackingFile = ConcurrentHashMap<VirtualFile, CopyOnWriteArrayList<TcStFileEditor>>()
    private val editorByVirtualStFile = ConcurrentHashMap<VirtualFile, TcStFileEditor>()
    private val editorByDocument = ConcurrentHashMap<Document, TcStFileEditor>()

    private val lifecycleListeners = CopyOnWriteArrayList<TcEditorLifecycleListener>()
    private val documentChangeListeners = CopyOnWriteArrayList<TcProjectedDocumentChangeListener>()
    private val syncStateListeners = CopyOnWriteArrayList<TcEditorSyncStateListener>()

    fun register(editor: TcStFileEditor) {
        if (!allEditors.addIfAbsent(editor)) return

        val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
        editorsByPathKey.computeIfAbsent(pathKey) { CopyOnWriteArrayList() }.addIfAbsent(editor)
        editorsByBackingFile.computeIfAbsent(editor.backingFile) { CopyOnWriteArrayList() }.addIfAbsent(editor)
        editorByVirtualStFile[editor.getVirtualStFile()] = editor
        editorByDocument[editor.getStDocument()] = editor

        for (listener in lifecycleListeners) {
            safelyInvokeListener("onEditorRegistered") {
                listener.onEditorRegistered(editor)
            }
        }
    }

    fun unregister(editor: TcStFileEditor) {
        val removed = allEditors.remove(editor)

        val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
        editorsByPathKey.computeIfPresent(pathKey) { _, list ->
            list.remove(editor)
            if (list.isEmpty()) null else list
        }

        editorsByBackingFile.computeIfPresent(editor.backingFile) { _, list ->
            list.remove(editor)
            if (list.isEmpty()) null else list
        }

        editorByVirtualStFile.remove(editor.getVirtualStFile(), editor)
        editorByDocument.remove(editor.getStDocument(), editor)

        if (removed) {
            for (listener in lifecycleListeners) {
                safelyInvokeListener("onEditorDisposed") {
                    listener.onEditorDisposed(editor)
                }
            }
        }
    }

    fun getEditor(backingFilePath: String): TcStFileEditor? =
        getEditors(backingFilePath).firstOrNull()

    fun getEditor(backingFile: VirtualFile): TcStFileEditor? =
        getEditors(backingFile).firstOrNull()

    fun getEditors(backingFilePath: String): List<TcStFileEditor> {
        val key = TcVirtualStFile.pathLookupKey(backingFilePath)
        if (key.isEmpty()) return emptyList()
        return editorsByPathKey[key]?.toList().orEmpty()
    }

    fun getEditors(backingFile: VirtualFile): List<TcStFileEditor> {
        val byFile = editorsByBackingFile[backingFile]
        if (!byFile.isNullOrEmpty()) return byFile.toList()
        return getEditors(backingFile.path)
    }

    fun getAllOpenEditors(): List<TcStFileEditor> = allEditors.toList()

    fun findEditorForVirtualStFile(virtualFile: VirtualFile): TcStFileEditor? =
        editorByVirtualStFile[virtualFile]

    fun findEditorForDocument(document: Document): TcStFileEditor? =
        editorByDocument[document]

    fun getLiveSourceMap(backingFilePath: String): StXmlSourceMap? =
        getEditor(backingFilePath)?.getCurrentSourceMap()

    fun getLiveSourceMap(backingFile: VirtualFile): StXmlSourceMap? =
        getEditor(backingFile)?.getCurrentSourceMap()

    fun getLiveSourceMap(path: Path): StXmlSourceMap? =
        getLiveSourceMap(path.toAbsolutePath().normalize().toString())

    fun getLiveStText(backingFilePath: String): String? {
        val editor = getEditor(backingFilePath) ?: return null
        return ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
    }

    fun getLiveStText(backingFile: VirtualFile): String? {
        val editor = getEditor(backingFile) ?: return null
        return ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
    }

    fun addLifecycleListener(
        listener: TcEditorLifecycleListener,
        parentDisposable: Disposable? = null,
    ) {
        lifecycleListeners.addIfAbsent(listener)
        if (parentDisposable != null) {
            Disposer.register(parentDisposable) { removeLifecycleListener(listener) }
        }
    }

    fun removeLifecycleListener(listener: TcEditorLifecycleListener) {
        lifecycleListeners.remove(listener)
    }

    fun addDocumentChangedListener(
        listener: TcProjectedDocumentChangeListener,
        parentDisposable: Disposable? = null,
    ) {
        documentChangeListeners.addIfAbsent(listener)
        if (parentDisposable != null) {
            Disposer.register(parentDisposable) { removeDocumentChangedListener(listener) }
        }
    }

    fun removeDocumentChangedListener(listener: TcProjectedDocumentChangeListener) {
        documentChangeListeners.remove(listener)
    }

    fun addSyncStateListener(
        listener: TcEditorSyncStateListener,
        parentDisposable: Disposable? = null,
    ) {
        syncStateListeners.addIfAbsent(listener)
        if (parentDisposable != null) {
            Disposer.register(parentDisposable) { removeSyncStateListener(listener) }
        }
    }

    fun removeSyncStateListener(listener: TcEditorSyncStateListener) {
        syncStateListeners.remove(listener)
    }

    internal fun notifyDocumentChanged(editor: TcStFileEditor, event: DocumentEvent) {
        for (listener in documentChangeListeners) {
            safelyInvokeListener("onProjectedDocumentChanged") {
                listener.onProjectedDocumentChanged(editor, event)
            }
        }
    }

    internal fun notifySyncStateChanged(
        editor: TcStFileEditor,
        oldStatus: TcSyncStatus,
        newStatus: TcSyncStatus,
        message: String?,
    ) {
        for (listener in syncStateListeners) {
            safelyInvokeListener("onSyncStateChanged") {
                listener.onSyncStateChanged(editor, oldStatus, newStatus, message)
            }
        }
    }

    override fun dispose() {
        allEditors.clear()
        editorsByPathKey.clear()
        editorsByBackingFile.clear()
        editorByVirtualStFile.clear()
        editorByDocument.clear()
        lifecycleListeners.clear()
        documentChangeListeners.clear()
        syncStateListeners.clear()
    }

    private inline fun safelyInvokeListener(callbackName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is ControlFlowException) throw e
            LOG.warn("Error in TcOpenEditorRegistry.$callbackName listener for project '${project.name}'", e)
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(TcOpenEditorRegistry::class.java)

        @JvmStatic
        fun getInstance(project: Project): TcOpenEditorRegistry = project.service()
    }
}
