package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.ui.EditorNotifications
import de.podolak.tools.twincat.st.build.TcBuildSyncBridge
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.lang.TcFileTypes
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.xml.TcStSplitter
import de.podolak.tools.twincat.st.xml.TcXmlSerializer
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Project-level bidirectional synchronization and conflict-protection service between projected
 * Structured Text editor buffers ([TcStFileEditor]) and backing TwinCAT XML files
 * (`.TcPOU`, `.TcDUT`, `.TcGVL`).
 *
 * Responsibilities:
 * - Hooks into [TcEditorRegistry] for editor lifecycle, projected ST document edits, and status updates.
 * - Hooks into [FileDocumentManagerListener] (`Ctrl+S` / `saveAllDocuments` / `saveDocument`) and
 *   [TcBuildSyncBridge] (pre-build flush via [TcDocumentSyncApi]).
 * - Splits ST back into [de.podolak.tools.twincat.st.model.TcObjectModel] via [TcStSplitter] and serializes
 *   losslessly via [TcXmlSerializer], suppressing its own VFS events to avoid self-conflicts.
 * - Protects backing XML files against broken edits: [StSplitResult.StructuralError] never writes
 *   to disk and surfaces an error banner via [TcSyncBannerProvider].
 * - Watches external backing XML modifications via [BulkFileListener] (`VFS_CHANGES` `after` events)
 *   or explicit [checkExternalChanges] using SHA-256 disk-hash comparison:
 *   - `CLEAN` buffer -> seamless reload via [TcStFileEditor.reloadFromBackingFile] and symbol refresh.
 *   - `DIRTY` buffer -> marks [TcSyncStatus.EXTERNAL_CONFLICT] and displays conflict banner.
 */
@Service(Service.Level.PROJECT)
class TcDocumentSyncService(private val project: Project) : TcDocumentSyncApi, Disposable {

    private val disposed = AtomicBoolean(false)
    private val flushingAllInProgress = AtomicBoolean(false)
    private val selfWriteRequestor = Any()

    private val suppressedPathKeys = ConcurrentHashMap<String, AtomicInteger>()
    private val structuralErrorLines = ConcurrentHashMap<String, Int>()

    private val editorRegistry: TcEditorRegistry
        get() = TcEditorRegistry.getInstance(project)

    init {
        TcBuildSyncBridge.registerDefaultProvider { targetProject ->
            if (targetProject.isDisposed) null else getInstance(targetProject)
        }

        if (!project.isDisposed) {
            val registry = editorRegistry
            registry.addLifecycleListener(
                object : TcEditorLifecycleListener {
                    override fun onEditorRegistered(editor: TcStFileEditor) {
                        handleEditorRegistered(editor)
                    }

                    override fun onEditorDisposed(editor: TcStFileEditor) {
                        handleEditorDisposed(editor)
                    }
                },
                this,
            )

            registry.addDocumentChangedListener(
                TcProjectedDocumentChangeListener { editor, event ->
                    handleProjectedDocumentChanged(editor, event)
                },
                this,
            )

            registry.addSyncStateListener(
                TcEditorSyncStateListener { editor, _, newStatus, _ ->
                    val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
                    if (newStatus != TcSyncStatus.STRUCTURAL_ERROR) {
                        structuralErrorLines.remove(pathKey)
                    }
                    updateNotifications(editor.backingFile, editor.getVirtualStFile())
                },
                this,
            )

            for (existingEditor in registry.getAllOpenEditors()) {
                handleEditorRegistered(existingEditor)
            }

            val appBusConnection = ApplicationManager.getApplication().messageBus.connect(this)
            appBusConnection.subscribe(
                FileDocumentManagerListener.TOPIC,
                object : FileDocumentManagerListener {
                    override fun beforeDocumentSaving(document: Document) {
                        handleBeforeDocumentSaving(document)
                    }

                    override fun beforeAllDocumentsSaving() {
                        handleBeforeAllDocumentsSaving()
                    }
                },
            )

            appBusConnection.subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        handleVfsAfterEvents(events)
                    }
                },
            )
        }
    }

    // -------------------------------------------------------------------------
    // TcDocumentSyncApi
    // -------------------------------------------------------------------------

    override fun flushAll(): List<TcSyncResult> {
        if (disposed.get() || project.isDisposed) return emptyList()
        if (!flushingAllInProgress.compareAndSet(false, true)) return emptyList()

        try {
            val openEditors = collectAllOpenEditors()
            if (openEditors.isEmpty()) return emptyList()

            val results = ArrayList<TcSyncResult>(openEditors.size)
            val seenPathKeys = HashSet<String>(openEditors.size)

            for (editor in openEditors) {
                if (editor.isDisposed()) continue
                val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
                if (!seenPathKeys.add(pathKey)) continue
                results.add(flushEditor(editor, forceOverwriteConflict = false))
            }
            return results
        } finally {
            flushingAllInProgress.set(false)
        }
    }

    override fun flushFile(backingFilePath: String): TcSyncResult {
        val normalizedPath = TcVirtualStFile.normalizePath(backingFilePath)
        if (disposed.get() || project.isDisposed || normalizedPath.isEmpty()) {
            return TcSyncResult(
                filePath = normalizedPath,
                success = false,
                status = TcSyncStatus.CLEAN,
                message = "Document sync service is unavailable",
            )
        }

        val editor = findPrimaryEditorByPath(normalizedPath)
            ?: return TcSyncResult(
                filePath = normalizedPath,
                success = true,
                status = TcSyncStatus.CLEAN,
                message = null,
            )

        return flushEditor(editor, forceOverwriteConflict = false)
    }

    override fun getSourceMap(backingFilePath: String): StXmlSourceMap? {
        if (disposed.get() || project.isDisposed) return null
        return findPrimaryEditorByPath(backingFilePath)?.getCurrentSourceMap()
    }

    override fun getStatus(backingFilePath: String): TcSyncStatus {
        if (disposed.get() || project.isDisposed) return TcSyncStatus.CLEAN
        return findPrimaryEditorByPath(backingFilePath)?.getSyncStatus() ?: TcSyncStatus.CLEAN
    }

    // -------------------------------------------------------------------------
    // Extended Sync, Conflict Resolution & Banner Query API
    // -------------------------------------------------------------------------

    fun getStatus(file: VirtualFile): TcSyncStatus {
        if (disposed.get() || project.isDisposed) return TcSyncStatus.CLEAN
        return findPrimaryEditorForFile(file)?.getSyncStatus() ?: TcSyncStatus.CLEAN
    }

    fun getStatusMessage(backingFilePath: String): String? {
        if (disposed.get() || project.isDisposed) return null
        return findPrimaryEditorByPath(backingFilePath)?.getSyncStatusMessage()
    }

    fun getStatusMessage(file: VirtualFile): String? {
        if (disposed.get() || project.isDisposed) return null
        return findPrimaryEditorForFile(file)?.getSyncStatusMessage()
    }

    fun getStructuralErrorLine(backingFilePath: String): Int? {
        if (disposed.get() || project.isDisposed) return null
        val pathKey = TcVirtualStFile.pathLookupKey(backingFilePath)
        structuralErrorLines[pathKey]?.let { return it }
        val message = getStatusMessage(backingFilePath) ?: return null
        return parseLineNumberFromMessage(message)
    }

    fun getStructuralErrorLine(file: VirtualFile): Int? {
        val backingPath = TcVirtualStFile.resolveBackingPath(file) ?: file.path
        return getStructuralErrorLine(backingPath)
    }

    /**
     * Discards unsaved ST edits for [backingFilePath], reloads the backing XML from disk,
     * refreshes [TcSymbolService], clears banners, and resets status to [TcSyncStatus.CLEAN].
     */
    fun reloadFromDisk(backingFilePath: String): Boolean {
        if (disposed.get() || project.isDisposed) return false
        val editors = findEditorsByPath(backingFilePath)
        if (editors.isEmpty()) return false

        val pathKey = TcVirtualStFile.pathLookupKey(backingFilePath)
        var allSucceeded = true
        for (editor in editors) {
            if (editor.isDisposed()) continue
            val ok = editor.reloadFromBackingFile()
            if (ok) {
                structuralErrorLines.remove(pathKey)
                refreshSymbolServiceFromEditor(editor)
            } else {
                allSucceeded = false
            }
            updateNotifications(editor.backingFile, editor.getVirtualStFile())
        }
        return allSucceeded
    }

    fun reloadFromDisk(file: VirtualFile): Boolean {
        val backingPath = TcVirtualStFile.resolveBackingPath(file) ?: file.path
        return reloadFromDisk(backingPath)
    }

    /**
     * Resolves an [TcSyncStatus.EXTERNAL_CONFLICT] (or saves any dirty buffer) by splitting the
     * current ST buffer and overwriting the backing XML file on disk.
     *
     * Structural errors still block disk writes and transition status to [TcSyncStatus.STRUCTURAL_ERROR].
     */
    fun forceOverwriteDisk(backingFilePath: String): TcSyncResult {
        val normalizedPath = TcVirtualStFile.normalizePath(backingFilePath)
        if (disposed.get() || project.isDisposed || normalizedPath.isEmpty()) {
            return TcSyncResult(
                filePath = normalizedPath,
                success = false,
                status = TcSyncStatus.CLEAN,
                message = "Document sync service is unavailable",
            )
        }

        val editor = findPrimaryEditorByPath(normalizedPath)
            ?: return TcSyncResult(
                filePath = normalizedPath,
                success = false,
                status = TcSyncStatus.CLEAN,
                message = "No open TwinCAT ST editor for '$normalizedPath'",
            )

        return flushEditor(editor, forceOverwriteConflict = true)
    }

    fun forceOverwriteDisk(file: VirtualFile): TcSyncResult {
        val backingPath = TcVirtualStFile.resolveBackingPath(file) ?: file.path
        return forceOverwriteDisk(backingPath)
    }

    /**
     * Explicitly polls all tracked open editors' backing XML files for external disk modifications
     * (useful when files were altered outside VFS or in tests).
     */
    fun checkExternalChanges() {
        if (disposed.get() || project.isDisposed) return
        val editors = collectAllOpenEditors()
        if (editors.isEmpty()) return

        val editorsByFile = LinkedHashMap<VirtualFile, MutableList<TcStFileEditor>>()
        for (editor in editors) {
            if (editor.isDisposed()) continue
            editorsByFile.computeIfAbsent(editor.backingFile) { mutableListOf() }.add(editor)
        }

        for ((backingFile, fileEditors) in editorsByFile) {
            if (!backingFile.isValid) continue
            val app = ApplicationManager.getApplication()
            if (backingFile.isInLocalFileSystem && app != null && !app.isReadAccessAllowed) {
                runCatching { backingFile.refresh(false, false) }
            }
            handleExternalFileChange(backingFile, fileEditors)
        }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        suppressedPathKeys.clear()
        structuralErrorLines.clear()
    }

    // -------------------------------------------------------------------------
    // Core Sync & Conflict Implementation
    // -------------------------------------------------------------------------

    private fun flushEditor(
        editor: TcStFileEditor,
        forceOverwriteConflict: Boolean,
    ): TcSyncResult {
        if (editor.isDisposed()) {
            return TcSyncResult(
                filePath = editor.backingFilePath,
                success = false,
                status = editor.getSyncStatus(),
                message = "Projected ST editor is already disposed",
            )
        }

        val currentStatus = editor.getSyncStatus()
        if (currentStatus == TcSyncStatus.EXTERNAL_CONFLICT && !forceOverwriteConflict) {
            val conflictMsg = editor.getSyncStatusMessage() ?: buildExternalConflictMessage(editor.backingFile)
            updateNotifications(editor.backingFile, editor.getVirtualStFile())
            return TcSyncResult(
                filePath = editor.backingFilePath,
                success = false,
                status = TcSyncStatus.EXTERNAL_CONFLICT,
                message = conflictMsg,
            )
        }

        val backingFile = editor.backingFile
        if (!backingFile.isValid) {
            val msg = "Backing TwinCAT XML file is no longer valid: ${backingFile.name}"
            editor.setConflictOrErrorStatus(TcSyncStatus.EXTERNAL_CONFLICT, msg)
            updateNotifications(backingFile, editor.getVirtualStFile())
            return TcSyncResult(
                filePath = editor.backingFilePath,
                success = false,
                status = TcSyncStatus.EXTERNAL_CONFLICT,
                message = msg,
            )
        }

        val stText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
        val stHash = TcStFileEditor.computeTextHash(stText)
        val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)

        // Short-circuit untouched clean buffers so disk mtimes and bytes are left untouched.
        if (currentStatus == TcSyncStatus.CLEAN && stHash == editor.lastSyncedStHash && !forceOverwriteConflict) {
            structuralErrorLines.remove(pathKey)
            updateNotifications(backingFile, editor.getVirtualStFile())
            return TcSyncResult(
                filePath = editor.backingFilePath,
                success = true,
                status = TcSyncStatus.CLEAN,
                message = null,
            )
        }

        if (!backingFile.isWritable) {
            val msg = "Backing TwinCAT XML file is read-only: ${backingFile.name}"
            return TcSyncResult(
                filePath = editor.backingFilePath,
                success = false,
                status = currentStatus,
                message = msg,
            )
        }

        val baseModel = editor.getOriginalModel()
        return when (val splitResult = TcStSplitter.split(stText, baseModel)) {
            is StSplitResult.StructuralError -> {
                val errorLine = splitResult.stLine
                if (errorLine != null) {
                    structuralErrorLines[pathKey] = errorLine
                } else {
                    structuralErrorLines.remove(pathKey)
                }
                val errorMsg = if (errorLine != null) {
                    "Line $errorLine: ${splitResult.message}"
                } else {
                    splitResult.message
                }
                editor.setConflictOrErrorStatus(TcSyncStatus.STRUCTURAL_ERROR, errorMsg)
                updateNotifications(backingFile, editor.getVirtualStFile())
                TcSyncResult(
                    filePath = editor.backingFilePath,
                    success = false,
                    status = TcSyncStatus.STRUCTURAL_ERROR,
                    message = errorMsg,
                )
            }

            is StSplitResult.Success -> {
                val xmlBytes = TcXmlSerializer.serializeToBytes(splitResult.model)
                try {
                    val existingBytes = runCatching {
                        ReadAction.compute<ByteArray, IOException> { backingFile.contentsToByteArray() }
                    }.getOrNull()
                    if (existingBytes == null || !existingBytes.contentEquals(xmlBytes)) {
                        writeBackingXmlBytesWithSuppression(backingFile, pathKey, xmlBytes)
                    }
                } catch (e: IOException) {
                    LOG.warn("Failed to write TwinCAT XML file '${editor.backingFilePath}'", e)
                    val ioMsg = "Failed to write TwinCAT XML file '${backingFile.name}': ${e.message ?: "I/O error"}"
                    return TcSyncResult(
                        filePath = editor.backingFilePath,
                        success = false,
                        status = currentStatus,
                        message = ioMsg,
                    )
                }

                val newDiskHash = TcStFileEditor.computeSha256(xmlBytes)
                structuralErrorLines.remove(pathKey)
                editor.updateAfterSave(
                    newModel = splitResult.model,
                    newSourceMap = splitResult.sourceMap,
                    newDiskHash = newDiskHash,
                    xmlBytes = xmlBytes,
                )
                refreshSymbolServiceFromSt(editor.backingFilePath, stText)
                updateNotifications(backingFile, editor.getVirtualStFile())

                TcSyncResult(
                    filePath = editor.backingFilePath,
                    success = true,
                    status = TcSyncStatus.CLEAN,
                    message = null,
                )
            }
        }
    }

    private fun writeBackingXmlBytesWithSuppression(
        backingFile: VirtualFile,
        pathKey: String,
        xmlBytes: ByteArray,
    ) {
        suppressedPathKeys.computeIfAbsent(pathKey) { AtomicInteger(0) }.incrementAndGet()
        try {
            val app = ApplicationManager.getApplication()
            val writeAction = {
                backingFile.setBinaryContent(xmlBytes, -1L, -1L, selfWriteRequestor)
            }
            if (app == null || app.isWriteAccessAllowed) {
                writeAction()
            } else if (app.isDispatchThread) {
                WriteAction.run<IOException> { writeAction() }
            } else {
                WriteAction.runAndWait<IOException> { writeAction() }
            }
        } finally {
            suppressedPathKeys.computeIfPresent(pathKey) { _, counter ->
                if (counter.decrementAndGet() <= 0) null else counter
            }
        }
    }

    private fun handleBeforeDocumentSaving(document: Document) {
        if (disposed.get() || project.isDisposed || flushingAllInProgress.get()) return

        val registry = editorRegistry
        val directEditor = registry.findEditorForDocument(document)
        if (directEditor != null) {
            if (shouldFlushOnSave(directEditor)) {
                flushEditor(directEditor, forceOverwriteConflict = false)
            }
            return
        }

        val resolvedPath = TcVirtualStFile.resolveBackingPath(document)
        if (resolvedPath != null) {
            val editor = findPrimaryEditorByPath(resolvedPath)
            if (editor != null && shouldFlushOnSave(editor)) {
                flushEditor(editor, forceOverwriteConflict = false)
            }
            return
        }

        val file = runCatching { FileDocumentManager.getInstance().getFile(document) }.getOrNull() ?: return
        val editorForFile = findPrimaryEditorForFile(file) ?: return
        if (shouldFlushOnSave(editorForFile)) {
            flushEditor(editorForFile, forceOverwriteConflict = false)
        }
    }

    private fun handleBeforeAllDocumentsSaving() {
        if (disposed.get() || project.isDisposed || flushingAllInProgress.get()) return

        val openEditors = collectAllOpenEditors()
        if (openEditors.isEmpty()) return

        flushingAllInProgress.set(true)
        try {
            val seenPathKeys = HashSet<String>(openEditors.size)
            for (editor in openEditors) {
                if (editor.isDisposed()) continue
                val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
                if (!seenPathKeys.add(pathKey)) continue
                if (shouldFlushOnSave(editor)) {
                    flushEditor(editor, forceOverwriteConflict = false)
                }
            }
        } finally {
            flushingAllInProgress.set(false)
        }
    }

    private fun shouldFlushOnSave(editor: TcStFileEditor): Boolean {
        if (editor.isDisposed()) return false
        val status = editor.getSyncStatus()
        if (status == TcSyncStatus.DIRTY || status == TcSyncStatus.STRUCTURAL_ERROR) {
            return true
        }
        if (status == TcSyncStatus.EXTERNAL_CONFLICT) {
            return false
        }
        val currentText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
        return TcStFileEditor.computeTextHash(currentText) != editor.lastSyncedStHash
    }

    private fun handleVfsAfterEvents(events: List<VFileEvent>) {
        if (disposed.get() || project.isDisposed) return

        val affectedFiles = LinkedHashMap<VirtualFile, List<TcStFileEditor>>()
        for (event in events) {
            if (!isRelevantContentEvent(event)) continue
            if (event.requestor === selfWriteRequestor) continue
            val requestorEditor = event.requestor as? TcStFileEditor
            if (requestorEditor != null && requestorEditor.isFlushingToXml()) continue

            val file = event.file ?: continue
            if (!file.isValid || file.isDirectory) continue
            if (!TcFileTypes.isTwinCatSourceFile(file)) continue

            val pathKey = TcVirtualStFile.pathLookupKey(file.path)
            if ((suppressedPathKeys[pathKey]?.get() ?: 0) > 0) continue

            val editors = findEditorsForBackingFile(file)
            if (editors.isEmpty()) continue
            affectedFiles[file] = editors
        }

        for ((file, editors) in affectedFiles) {
            handleExternalFileChange(file, editors)
        }
    }

    private fun handleExternalFileChange(
        backingFile: VirtualFile,
        editors: List<TcStFileEditor>,
    ) {
        if (disposed.get() || project.isDisposed || !backingFile.isValid) return

        val diskBytes = try {
            ReadAction.compute<ByteArray, IOException> { backingFile.contentsToByteArray() }
        } catch (e: IOException) {
            LOG.warn("Failed to read backing TwinCAT XML '${backingFile.path}' after external change", e)
            return
        }
        val diskHash = TcStFileEditor.computeSha256(diskBytes)

        for (editor in editors) {
            if (editor.isDisposed() || editor.isFlushingToXml() || editor.isReloadingFromXml()) continue
            if (diskHash == editor.lastDiskHash) continue

            val stText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            val isBufferClean = editor.getSyncStatus() == TcSyncStatus.CLEAN &&
                TcStFileEditor.computeTextHash(stText) == editor.lastSyncedStHash

            if (isBufferClean) {
                val reloaded = editor.reloadFromBackingFile()
                if (reloaded) {
                    val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
                    structuralErrorLines.remove(pathKey)
                    refreshSymbolServiceFromEditor(editor)
                }
                updateNotifications(backingFile, editor.getVirtualStFile())
            } else {
                val conflictMsg = buildExternalConflictMessage(backingFile)
                editor.setConflictOrErrorStatus(TcSyncStatus.EXTERNAL_CONFLICT, conflictMsg)
                updateNotifications(backingFile, editor.getVirtualStFile())
            }
        }
    }

    private fun handleEditorRegistered(editor: TcStFileEditor) {
        if (disposed.get() || project.isDisposed || editor.isDisposed()) return
        refreshSymbolServiceFromEditor(editor)
    }

    private fun handleEditorDisposed(editor: TcStFileEditor) {
        if (disposed.get() || project.isDisposed) return
        val remaining = findEditorsByPath(editor.backingFilePath)
        if (remaining.isEmpty()) {
            val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
            structuralErrorLines.remove(pathKey)
            runCatching {
                TcSymbolService.getInstance(project).clearLiveBuffer(editor.backingFilePath)
            }.onFailure { err ->
                if (err is CancellationException || err is ControlFlowException) throw err
                LOG.warn("Failed to clear live symbol buffer for '${editor.backingFilePath}'", err)
            }
            updateNotifications(editor.backingFile, editor.getVirtualStFile())
        }
    }

    private fun handleProjectedDocumentChanged(editor: TcStFileEditor, event: DocumentEvent) {
        if (disposed.get() || project.isDisposed || editor.isDisposed()) return
        if (editor.getSyncStatus() != TcSyncStatus.STRUCTURAL_ERROR) {
            val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
            structuralErrorLines.remove(pathKey)
        }
        updateNotifications(editor.backingFile, editor.getVirtualStFile())
    }

    private fun refreshSymbolServiceFromEditor(editor: TcStFileEditor) {
        if (project.isDisposed || editor.isDisposed()) return
        val stText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
        refreshSymbolServiceFromSt(editor.backingFilePath, stText)
    }

    private fun refreshSymbolServiceFromSt(backingFilePath: String, stText: String) {
        if (project.isDisposed) return
        try {
            TcSymbolService.getInstance(project).updateFromProjectedSt(backingFilePath, stText)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is ControlFlowException) throw e
            LOG.warn("Failed to refresh TcSymbolService from projected ST for '$backingFilePath'", e)
        }
    }

    private fun updateNotifications(vararg files: VirtualFile?) {
        if (disposed.get() || project.isDisposed) return
        val notifications = runCatching { EditorNotifications.getInstance(project) }.getOrNull() ?: return
        for (file in files) {
            if (file != null && file.isValid) {
                notifications.updateNotifications(file)
            }
        }
    }

    private fun collectAllOpenEditors(): List<TcStFileEditor> {
        val merged = LinkedHashSet<TcStFileEditor>()
        merged.addAll(editorRegistry.getAllOpenEditors())
        runCatching { TcOpenEditorRegistry.getInstance(project).getAllOpenEditors() }
            .getOrNull()
            ?.let { merged.addAll(it) }
        return merged.toList()
    }

    private fun findEditorsByPath(backingFilePath: String): List<TcStFileEditor> {
        val primary = editorRegistry.getEditorsByPath(backingFilePath)
        if (primary.isNotEmpty()) return primary
        return runCatching { TcOpenEditorRegistry.getInstance(project).getEditors(backingFilePath) }
            .getOrDefault(emptyList())
    }

    private fun findPrimaryEditorByPath(backingFilePath: String): TcStFileEditor? =
        findEditorsByPath(backingFilePath).firstOrNull { !it.isDisposed() }

    private fun findEditorsForBackingFile(file: VirtualFile): List<TcStFileEditor> {
        val resolvedBacking = TcVirtualStFile.resolveBackingFile(file) ?: file
        val fromRegistry = editorRegistry.getEditors(resolvedBacking)
        if (fromRegistry.isNotEmpty()) return fromRegistry
        return runCatching { TcOpenEditorRegistry.getInstance(project).getEditors(resolvedBacking) }
            .getOrDefault(emptyList())
    }

    private fun findPrimaryEditorForFile(file: VirtualFile): TcStFileEditor? {
        if (file is TcVirtualStFile) {
            editorRegistry.findEditorForVirtualStFile(file)?.takeIf { !it.isDisposed() }?.let { return it }
        }
        return findEditorsForBackingFile(file).firstOrNull { !it.isDisposed() }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(TcDocumentSyncService::class.java)
        private val LINE_PREFIX_REGEX = Regex("""\bLine\s+(\d+)\b""", RegexOption.IGNORE_CASE)

        @JvmStatic
        fun getInstance(project: Project): TcDocumentSyncService = project.service()

        private fun isRelevantContentEvent(event: VFileEvent): Boolean =
            event is VFileContentChangeEvent ||
                event is VFileCreateEvent ||
                event is VFileMoveEvent ||
                event is VFileCopyEvent

        internal fun buildExternalConflictMessage(backingFile: VirtualFile): String =
            "Backing TwinCAT XML file '${backingFile.name}' changed on disk (e.g. Git / TwinCAT XAE) " +
                "while the Structured Text buffer has unsaved changes."

        internal fun parseLineNumberFromMessage(message: String): Int? =
            LINE_PREFIX_REGEX.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 1 }
    }
}
