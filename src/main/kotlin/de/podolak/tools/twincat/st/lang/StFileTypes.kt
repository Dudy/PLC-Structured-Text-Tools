package de.podolak.tools.twincat.st.lang

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.vfs.VirtualFile
import de.podolak.tools.twincat.st.model.TcFileKind
import java.nio.charset.StandardCharsets
import javax.swing.Icon

/**
 * [LanguageFileType] for standalone Structured Text source files (`.st`) and projected ST buffers.
 */
object StFileType : LanguageFileType(StLanguage) {

    override fun getName(): String = "TwinCAT ST"

    override fun getDisplayName(): String = "TwinCAT Structured Text"

    override fun getDescription(): String = "TwinCAT Structured Text file"

    override fun getDefaultExtension(): String = TcFileTypes.ST_EXTENSION

    override fun getIcon(): Icon = TcIcons.ST_FILE

    override fun getCharset(file: VirtualFile, content: ByteArray): String =
        StandardCharsets.UTF_8.name()
}

/**
 * Base UTF-8 text [FileType] for TwinCAT 3 XML-backed artifacts (`.TcPOU`, `.TcDUT`, `.TcGVL`, `.plcproj`).
 *
 * These files are intentionally NOT registered as XML [LanguageFileType]s so IntelliJ does not
 * overload them with raw XML schema diagnostics while our custom editor, icons, and indexers handle them.
 */
sealed class TcTextFileType(
    private val fileTypeName: String,
    private val fileTypeDisplayName: String,
    private val fileTypeDescription: String,
    private val extension: String,
    private val fileTypeIcon: Icon,
) : FileType {

    override fun getName(): String = fileTypeName

    override fun getDisplayName(): String = fileTypeDisplayName

    override fun getDescription(): String = fileTypeDescription

    override fun getDefaultExtension(): String = extension

    override fun getIcon(): Icon = fileTypeIcon

    override fun isBinary(): Boolean = false

    override fun getCharset(file: VirtualFile, content: ByteArray): String =
        StandardCharsets.UTF_8.name()
}

/**
 * Text [FileType] for TwinCAT 3 Program Organization Units (`.TcPOU`).
 */
object TcPouFileType : TcTextFileType(
    fileTypeName = "TwinCAT POU",
    fileTypeDisplayName = "TwinCAT POU",
    fileTypeDescription = "TwinCAT 3 Program Organization Unit (.TcPOU)",
    extension = "TcPOU",
    fileTypeIcon = TcIcons.TC_POU,
)

/**
 * Text [FileType] for TwinCAT 3 Data Unit Types (`.TcDUT`).
 */
object TcDutFileType : TcTextFileType(
    fileTypeName = "TwinCAT DUT",
    fileTypeDisplayName = "TwinCAT DUT",
    fileTypeDescription = "TwinCAT 3 Data Unit Type (.TcDUT)",
    extension = "TcDUT",
    fileTypeIcon = TcIcons.TC_DUT,
)

/**
 * Text [FileType] for TwinCAT 3 Global Variable Lists (`.TcGVL`).
 */
object TcGvlFileType : TcTextFileType(
    fileTypeName = "TwinCAT GVL",
    fileTypeDisplayName = "TwinCAT GVL",
    fileTypeDescription = "TwinCAT 3 Global Variable List (.TcGVL)",
    extension = "TcGVL",
    fileTypeIcon = TcIcons.TC_GVL,
)

/**
 * Text [FileType] for TwinCAT 3 PLC Project manifests (`.plcproj`).
 */
object TcPlcProjFileType : TcTextFileType(
    fileTypeName = "TwinCAT PLC Project",
    fileTypeDisplayName = "TwinCAT PLC Project",
    fileTypeDescription = "TwinCAT 3 PLC Project file (.plcproj)",
    extension = TcFileTypes.PLCPROJ_EXTENSION,
    fileTypeIcon = TcIcons.TC_PLCPROJ,
)

/**
 * Helper utilities for classifying TwinCAT 3 PLC files and resolving their [FileType] and [TcFileKind].
 */
object TcFileTypes {

    const val ST_EXTENSION: String = "st"
    const val PLCPROJ_EXTENSION: String = "plcproj"

    val TWINCAT_SOURCE_FILE_TYPES: List<FileType> = listOf(
        TcPouFileType,
        TcDutFileType,
        TcGvlFileType,
    )

    val ALL_FILE_TYPES: List<FileType> = listOf(
        StFileType,
        TcPouFileType,
        TcDutFileType,
        TcGvlFileType,
        TcPlcProjFileType,
    )

    /**
     * Returns `true` if [file] is a TwinCAT XML PLC source file (`.TcPOU`, `.TcDUT`, or `.TcGVL`),
     * matched case-insensitively. Directories and standalone `.st` / `.plcproj` files return `false`.
     */
    fun isTwinCatSourceFile(file: VirtualFile): Boolean = kindOf(file) != null

    /**
     * Resolves the [TcFileKind] of [file] case-insensitively, or `null` for directories and other files.
     */
    fun kindOf(file: VirtualFile): TcFileKind? {
        if (file.isDirectory) return null
        return TcFileKind.fromFileName(file.name)
    }

    /**
     * Resolves the [TcFileKind] from a file name or path case-insensitively.
     */
    fun kindOf(fileName: String): TcFileKind? = TcFileKind.fromFileName(fileName)

    /**
     * Returns `true` if [file] is a standalone Structured Text file (`.st`), matched case-insensitively.
     */
    fun isPlainStFile(file: VirtualFile): Boolean {
        if (file.isDirectory) return false
        return hasExtension(file.name, ST_EXTENSION)
    }

    /**
     * Returns `true` if [file] is a TwinCAT PLC project file (`.plcproj`), matched case-insensitively.
     */
    fun isPlcProjectFile(file: VirtualFile): Boolean {
        if (file.isDirectory) return false
        return hasExtension(file.name, PLCPROJ_EXTENSION)
    }

    /**
     * Returns the canonical TwinCAT [FileType] corresponding to [kind].
     */
    fun fileTypeFor(kind: TcFileKind): FileType = when (kind) {
        TcFileKind.POU -> TcPouFileType
        TcFileKind.DUT -> TcDutFileType
        TcFileKind.GVL -> TcGvlFileType
    }

    private fun hasExtension(fileName: String, expectedExtension: String): Boolean {
        val dotIndex = fileName.lastIndexOf('.')
        if (dotIndex <= 0 || dotIndex == fileName.lastIndex) return false
        return fileName.substring(dotIndex + 1).equals(expectedExtension, ignoreCase = true)
    }
}
