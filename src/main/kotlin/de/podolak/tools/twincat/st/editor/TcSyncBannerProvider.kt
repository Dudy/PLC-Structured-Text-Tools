package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import de.podolak.tools.twincat.st.lang.TcFileTypes
import java.util.function.Function
import javax.swing.JComponent

/**
 * Displays inline editor notification banners for TwinCAT Structured Text projection issues:
 * - [TcSyncStatus.STRUCTURAL_ERROR]: Error banner explaining why ST -> XML splitting failed
 *   (confirming the backing XML file on disk was NOT overwritten), with `"Jump to Line"` and
 *   `"Re-validate"` actions.
 * - [TcSyncStatus.EXTERNAL_CONFLICT]: Warning banner when the backing `.TcPOU`/`.TcDUT`/`.TcGVL`
 *   file changed on disk while the ST buffer is dirty, offering `"Reload from Disk"` and
 *   `"Overwrite XML with ST Buffer"` resolution actions.
 */
class TcSyncBannerProvider : EditorNotificationProvider, DumbAware {

    override fun collectNotificationData(
        project: Project,
        file: VirtualFile,
    ): Function<in FileEditor, out JComponent?>? {
        if (project.isDisposed || !file.isValid || file.isDirectory) return null

        val backingFile = TcVirtualStFile.resolveBackingFile(file) ?: file
        val isSupportedFile = file is TcVirtualStFile || TcFileTypes.isTwinCatSourceFile(backingFile)
        if (!isSupportedFile) return null

        val backingPath = TcVirtualStFile.resolveBackingPath(file)
            ?: TcVirtualStFile.normalizePath(backingFile.path)

        val syncService = TcDocumentSyncService.getInstance(project)
        val status = syncService.getStatus(backingPath)
        if (status != TcSyncStatus.STRUCTURAL_ERROR && status != TcSyncStatus.EXTERNAL_CONFLICT) {
            return null
        }

        return Function { fileEditor ->
            if (project.isDisposed) return@Function null

            val editor = (fileEditor as? TcStFileEditor)
                ?: TcEditorRegistry.getInstance(project).getPrimaryEditorByPath(backingPath)
            val effectiveStatus = editor?.getSyncStatus() ?: syncService.getStatus(backingPath)
            val message = editor?.getSyncStatusMessage() ?: syncService.getStatusMessage(backingPath)

            when (effectiveStatus) {
                TcSyncStatus.STRUCTURAL_ERROR -> createStructuralErrorPanel(
                    fileEditor = fileEditor,
                    stEditor = editor,
                    syncService = syncService,
                    backingPath = backingPath,
                    message = message,
                )

                TcSyncStatus.EXTERNAL_CONFLICT -> createExternalConflictPanel(
                    fileEditor = fileEditor,
                    syncService = syncService,
                    backingFile = backingFile,
                    backingPath = backingPath,
                    message = message,
                )

                else -> null
            }
        }
    }

    private fun createStructuralErrorPanel(
        fileEditor: FileEditor,
        stEditor: TcStFileEditor?,
        syncService: TcDocumentSyncService,
        backingPath: String,
        message: String?,
    ): EditorNotificationPanel {
        val detail = message?.takeIf { it.isNotBlank() } ?: "Invalid Structured Text block structure."
        val panel = EditorNotificationPanel(fileEditor, EditorNotificationPanel.Status.Error)
        panel.text = "ST structural error (backing XML was NOT overwritten): $detail"

        val errorLine = syncService.getStructuralErrorLine(backingPath)
        if (errorLine != null && stEditor != null) {
            panel.createActionLabel("Jump to Line") {
                if (!stEditor.isDisposed()) {
                    stEditor.navigateToStLine(errorLine, 1)
                }
            }
        }

        panel.createActionLabel("Re-validate") {
            syncService.flushFile(backingPath)
        }

        return panel
    }

    private fun createExternalConflictPanel(
        fileEditor: FileEditor,
        syncService: TcDocumentSyncService,
        backingFile: VirtualFile,
        backingPath: String,
        message: String?,
    ): EditorNotificationPanel {
        val detail = message?.takeIf { it.isNotBlank() }
            ?: TcDocumentSyncService.buildExternalConflictMessage(backingFile)
        val panel = EditorNotificationPanel(fileEditor, EditorNotificationPanel.Status.Warning)
        panel.text = detail

        panel.createActionLabel("Reload from Disk") {
            syncService.reloadFromDisk(backingPath)
        }
        panel.createActionLabel("Overwrite XML with ST Buffer") {
            syncService.forceOverwriteDisk(backingPath)
        }

        return panel
    }
}
