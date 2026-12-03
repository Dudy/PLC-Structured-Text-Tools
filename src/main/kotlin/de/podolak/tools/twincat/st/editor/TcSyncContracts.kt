package de.podolak.tools.twincat.st.editor

import de.podolak.tools.twincat.st.model.StXmlSourceMap

/**
 * Synchronization state between a projected ST editor buffer and its backing TwinCAT XML file.
 */
enum class TcSyncStatus {
    CLEAN,
    DIRTY,
    STRUCTURAL_ERROR,
    EXTERNAL_CONFLICT,
}

/**
 * Outcome of flushing a projected ST editor buffer back to its backing XML file.
 */
data class TcSyncResult(
    val filePath: String,
    val success: Boolean,
    val status: TcSyncStatus,
    val message: String? = null,
)

/**
 * Contract for synchronizing projected ST editor buffers with backing `.TcPOU`/`.TcDUT`/`.TcGVL` XML files
 * (e.g., on Save, Pre-Build flush, or cross-file Rename refactoring).
 */
interface TcDocumentSyncApi {
    fun flushAll(): List<TcSyncResult>

    fun flushFile(backingFilePath: String): TcSyncResult

    fun getSourceMap(backingFilePath: String): StXmlSourceMap?

    fun getStatus(backingFilePath: String): TcSyncStatus
}
