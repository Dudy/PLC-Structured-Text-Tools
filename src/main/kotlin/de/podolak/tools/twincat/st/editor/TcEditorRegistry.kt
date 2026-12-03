package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Listener notified when [TcStFileEditor] instances are opened or disposed in a project.
 */
interface TcEditorLifecycleListener {
    fun onEditorRegistered(editor: TcStFileEditor) {}

    fun onEditorDisposed(editor: TcStFileEditor) {}
}

/**
 * Listener notified whenever a projected Structured Text document inside an open [TcStFileEditor]
 * is modified by the user or a refactoring.
 */
fun interface TcProjectedDocumentChangeListener {
    fun onProjectedDocumentChanged(editor: TcStFileEditor, event: DocumentEvent)
}

/**
 * Listener notified whenever the synchronization status or banner message of an open
 * [TcStFileEditor] changes.
 */
fun interface TcEditorSyncStateListener {
    fun onSyncStateChanged(
        editor: TcStFileEditor,
        oldStatus: TcSyncStatus,
        newStatus: TcSyncStatus,
        message: String?,
    )
}

/**
 * Project-level thread-safe registry of all currently open [TcStFileEditor] instances.
 *
 * Provides fast lookup by backing XML [VirtualFile], normalized path, projected [TcVirtualStFile],
 * or projected [Document], plus live [StXmlSourceMap] / ST text queries and listener hooks used by
 * document sync (WP-14), navigation (WP-17), rename refactoring (WP-20), and pre-build flush (WP-24).
 */
@Service(Service.Level.PROJECT)
class TcEditorRegistry(private val project: Project) : Disposable {

    private val allEditors = CopyOnWriteArrayList<TcStFileEditor>()
    private val editorsByPathKey = ConcurrentHashMap<String, CopyOnWriteArrayList<TcStFileEditor>>()
    private val editorsByXmlFile = ConcurrentHashMap<VirtualFile, CopyOnWriteArrayList<TcStFileEditor>>()
    private val editorByVirtualStFile = ConcurrentHashMap<VirtualFile, TcStFileEditor>()
    private val editorByDocument = ConcurrentHashMap<Document, TcStFileEditor>()

    private val lifecycleListeners = CopyOnWriteArrayList<TcEditorLifecycleListener>()
    private val documentChangeListeners = CopyOnWriteArrayList<TcProjectedDocumentChangeListener>()
    private val syncStateListeners = CopyOnWriteArrayList<TcEditorSyncStateListener>()

    /**
     * Registers an open [editor] and notifies all [TcEditorLifecycleListener]s.
     * Idempotent if [editor] is already registered.
     */
    fun register(editor: TcStFileEditor) {
        if (!allEditors.addIfAbsent(editor)) return

        val xmlFile = editor.file
        val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)

        editorsByXmlFile.computeIfAbsent(xmlFile) { CopyOnWriteArrayList() }.addIfAbsent(editor)
        editorsByPathKey.computeIfAbsent(pathKey) { CopyOnWriteArrayList() }.addIfAbsent(editor)
        editorByVirtualStFile[editor.getVirtualStFile()] = editor
        editorByDocument[editor.getProjectedDocument()] = editor

        for (listener in lifecycleListeners) {
            safelyInvokeListener("onEditorRegistered") {
                listener.onEditorRegistered(editor)
            }
        }
    }

    /**
     * Unregisters a disposed [editor], removes empty index buckets, and notifies all
     * [TcEditorLifecycleListener]s.
     */
    fun unregister(editor: TcStFileEditor) {
        val removed = allEditors.remove(editor)

        val xmlFile = editor.file
        editorsByXmlFile.computeIfPresent(xmlFile) { _, list ->
            list.remove(editor)
            if (list.isEmpty()) null else list
        }

        val pathKey = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
        editorsByPathKey.computeIfPresent(pathKey) { _, list ->
            list.remove(editor)
            if (list.isEmpty()) null else list
        }

        editorByVirtualStFile.remove(editor.getVirtualStFile(), editor)
        editorByDocument.remove(editor.getProjectedDocument(), editor)

        if (removed) {
            for (listener in lifecycleListeners) {
                safelyInvokeListener("onEditorDisposed") {
                    listener.onEditorDisposed(editor)
                }
            }
        }
    }

    /**
     * Returns a snapshot of all currently open [TcStFileEditor]s backed by [xmlFile].
     */
    fun getEditors(xmlFile: VirtualFile): List<TcStFileEditor> {
        val byFile = editorsByXmlFile[xmlFile]
        if (!byFile.isNullOrEmpty()) return byFile.toList()
        return getEditorsByPath(xmlFile.path)
    }

    /**
     * Returns a snapshot of all currently open [TcStFileEditor]s backed by [path]
     * (normalized across slash directions and host filesystem case sensitivity).
     */
    fun getEditorsByPath(path: String): List<TcStFileEditor> {
        val key = TcVirtualStFile.pathLookupKey(path)
        if (key.isEmpty()) return emptyList()
        return editorsByPathKey[key]?.toList().orEmpty()
    }

    /**
     * Returns a snapshot of all currently open [TcStFileEditor] instances in this project.
     */
    fun getAllOpenEditors(): List<TcStFileEditor> = allEditors.toList()

    /**
     * Finds the open [TcStFileEditor] owning the given projected [stFile] (`TcVirtualStFile`), if any.
     */
    fun findEditorForVirtualStFile(stFile: VirtualFile): TcStFileEditor? =
        editorByVirtualStFile[stFile]

    /**
     * Finds the open [TcStFileEditor] owning the given projected ST [document], if any.
     */
    fun findEditorForDocument(document: Document): TcStFileEditor? =
        editorByDocument[document]

    /**
     * Returns the first open [TcStFileEditor] for [xmlFile], or `null` if none is open.
     */
    fun getPrimaryEditor(xmlFile: VirtualFile): TcStFileEditor? =
        getEditors(xmlFile).firstOrNull()

    /**
     * Returns the first open [TcStFileEditor] for [path], or `null` if none is open.
     */
    fun getPrimaryEditorByPath(path: String): TcStFileEditor? =
        getEditorsByPath(path).firstOrNull()

    /**
     * Returns the live [StXmlSourceMap] from an open editor for [path], or `null` if not open.
     */
    fun getLiveSourceMap(path: String): StXmlSourceMap? =
        getPrimaryEditorByPath(path)?.getSourceMap()

    /**
     * Returns the live [StXmlSourceMap] from an open editor for [xmlFile], or `null` if not open.
     */
    fun getLiveSourceMap(xmlFile: VirtualFile): StXmlSourceMap? =
        getPrimaryEditor(xmlFile)?.getSourceMap()

    /**
     * Returns the live [StXmlSourceMap] from an open editor for [path], or `null` if not open.
     */
    fun getLiveSourceMap(path: Path): StXmlSourceMap? =
        getLiveSourceMap(path.toAbsolutePath().normalize().toString())

    /**
     * Returns the current in-memory projected Structured Text buffer for [path], or `null` if not open.
     */
    fun getLiveStText(path: String): String? {
        val editor = getPrimaryEditorByPath(path) ?: return null
        return ReadAction.compute<String, RuntimeException> { editor.getProjectedDocument().text }
    }

    /**
     * Returns the current in-memory projected Structured Text buffer for [xmlFile], or `null` if not open.
     */
    fun getLiveStText(xmlFile: VirtualFile): String? {
        val editor = getPrimaryEditor(xmlFile) ?: return null
        return ReadAction.compute<String, RuntimeException> { editor.getProjectedDocument().text }
    }

    /**
     * Returns the current in-memory projected Structured Text buffer for [path], or `null` if not open.
     */
    fun getLiveStText(path: Path): String? =
        getLiveStText(path.toAbsolutePath().normalize().toString())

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

    fun onEditorRegistered(
        parentDisposable: Disposable? = null,
        handler: (TcStFileEditor) -> Unit,
    ): TcEditorLifecycleListener {
        val listener = object : TcEditorLifecycleListener {
            override fun onEditorRegistered(editor: TcStFileEditor) {
                handler(editor)
            }
        }
        addLifecycleListener(listener, parentDisposable)
        return listener
    }

    fun onEditorDisposed(
        parentDisposable: Disposable? = null,
        handler: (TcStFileEditor) -> Unit,
    ): TcEditorLifecycleListener {
        val listener = object : TcEditorLifecycleListener {
            override fun onEditorDisposed(editor: TcStFileEditor) {
                handler(editor)
            }
        }
        addLifecycleListener(listener, parentDisposable)
        return listener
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
        editorsByXmlFile.clear()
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
            LOG.warn("Error in TcEditorRegistry.$callbackName listener for project '${project.name}'", e)
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(TcEditorRegistry::class.java)

        @JvmStatic
        fun getInstance(project: Project): TcEditorRegistry = project.service()
    }
}
