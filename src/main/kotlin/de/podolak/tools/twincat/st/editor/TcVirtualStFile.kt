package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.LocalTimeCounter
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcFileTypes
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcObjectModel
import java.nio.charset.StandardCharsets

/**
 * In-memory [LightVirtualFile] representing the projected plain-text Structured Text (`.st`) view
 * of a TwinCAT 3.1 XML source file (`.TcPOU`, `.TcDUT`, or `.TcGVL`).
 *
 * Associated with [StFileType] and [StLanguage] so IntelliJ builds a native [de.podolak.tools.twincat.st.psi.StFile]
 * PSI tree with full Structured Text highlighting, folding, formatting, completion, references, and
 * refactoring support while linking back to [backingFile] and [backingFilePath] via both properties
 * and `UserData` keys on the virtual file, its [Document], and its [PsiFile].
 */
class TcVirtualStFile(
    val backingFile: VirtualFile,
    val fileKind: TcFileKind,
    initialStText: String,
    initialModel: TcObjectModel,
    initialSourceMap: StXmlSourceMap,
) : LightVirtualFile(
    projectedFileName(backingFile),
    StFileType,
    initialStText,
    StandardCharsets.UTF_8,
    LocalTimeCounter.currentTime(),
) {
    /** Alias for [backingFile]. */
    val backingXmlFile: VirtualFile
        get() = backingFile

    /** Normalized forward-slash path of [backingFile]. */
    val backingFilePath: String = normalizePath(backingFile.path)

    /** Latest parsed or split [TcObjectModel] matching this projected ST buffer. */
    @field:Volatile
    var lastParsedModel: TcObjectModel = initialModel
        set(value) {
            field = value
            putUserData(TC_OBJECT_MODEL_KEY, value)
        }

    /** Latest bidirectional 1-based [StXmlSourceMap] linking projected ST lines to XML sections. */
    @field:Volatile
    var sourceMap: StXmlSourceMap = initialSourceMap
        set(value) {
            field = value
            putUserData(SOURCE_MAP_KEY, value)
        }

    init {
        language = StLanguage
        setCharset(StandardCharsets.UTF_8)
        isWritable = backingFile.isWritable
        putUserData(BACKING_FILE_KEY, backingFile)
        putUserData(BACKING_PATH_KEY, backingFilePath)
        putUserData(BACKING_XML_FILE_KEY, backingFile)
        putUserData(FILE_KIND_KEY, fileKind)
        putUserData(TC_OBJECT_MODEL_KEY, initialModel)
        putUserData(SOURCE_MAP_KEY, initialSourceMap)
    }

    /**
     * Copies backing file/path and projection metadata `UserData` keys onto the associated
     * [document] and [psiFile] so downstream services (sync, references, rename refactoring)
     * can resolve the backing TwinCAT XML file from any of `VirtualFile`, `Document`, or `PsiFile`.
     */
    fun attachUserData(document: Document? = null, psiFile: PsiFile? = null) {
        val currentModel = lastParsedModel
        val currentMap = sourceMap
        document?.let { doc ->
            doc.putUserData(BACKING_FILE_KEY, backingFile)
            doc.putUserData(BACKING_PATH_KEY, backingFilePath)
            doc.putUserData(BACKING_XML_FILE_KEY, backingFile)
            doc.putUserData(FILE_KIND_KEY, fileKind)
            doc.putUserData(TC_OBJECT_MODEL_KEY, currentModel)
            doc.putUserData(SOURCE_MAP_KEY, currentMap)
        }
        psiFile?.let { psi ->
            psi.putUserData(BACKING_FILE_KEY, backingFile)
            psi.putUserData(BACKING_PATH_KEY, backingFilePath)
            psi.putUserData(BACKING_XML_FILE_KEY, backingFile)
            psi.putUserData(FILE_KIND_KEY, fileKind)
            psi.putUserData(TC_OBJECT_MODEL_KEY, currentModel)
            psi.putUserData(SOURCE_MAP_KEY, currentMap)
        }
    }

    /**
     * Atomically updates [lastParsedModel] and [sourceMap] on this file and any attached
     * [document] / [psiFile].
     */
    fun updateProjectionMetadata(
        model: TcObjectModel,
        sourceMap: StXmlSourceMap,
        document: Document? = null,
        psiFile: PsiFile? = null,
    ) {
        this.lastParsedModel = model
        this.sourceMap = sourceMap
        attachUserData(document = document, psiFile = psiFile)
    }

    override fun toString(): String = "TcVirtualStFile($name -> $backingFilePath)"

    companion object {
        @JvmField
        val BACKING_FILE_KEY: Key<VirtualFile> =
            Key.create("de.twincat.st.editor.backingFile")

        @JvmField
        val BACKING_PATH_KEY: Key<String> =
            Key.create("de.twincat.st.editor.backingPath")

        @JvmField
        val BACKING_XML_FILE_KEY: Key<VirtualFile> =
            Key.create("de.twincat.st.editor.backingXmlFile")

        @JvmField
        val SOURCE_MAP_KEY: Key<StXmlSourceMap> =
            Key.create("de.twincat.st.editor.sourceMap")

        @JvmField
        val TC_OBJECT_MODEL_KEY: Key<TcObjectModel> =
            Key.create("de.twincat.st.editor.tcObjectModel")

        @JvmField
        val FILE_KIND_KEY: Key<TcFileKind> =
            Key.create("de.twincat.st.editor.fileKind")

        /**
         * Resolves the real backing `.TcPOU`/`.TcDUT`/`.TcGVL` [VirtualFile] from a projected
         * [TcVirtualStFile] (or any [VirtualFile] carrying [BACKING_FILE_KEY] / [BACKING_XML_FILE_KEY]).
         */
        @JvmStatic
        fun resolveBackingFile(virtualFile: VirtualFile?): VirtualFile? {
            if (virtualFile == null) return null
            if (virtualFile is TcVirtualStFile) return virtualFile.backingFile
            return virtualFile.getUserData(BACKING_FILE_KEY)
                ?: virtualFile.getUserData(BACKING_XML_FILE_KEY)
        }

        /**
         * Resolves the backing TwinCAT XML [VirtualFile] from a [PsiFile] (checking both the
         * [PsiFile]'s own user data and its [PsiFile.getVirtualFile]).
         */
        @JvmStatic
        fun resolveBackingFile(psiFile: PsiFile?): VirtualFile? {
            if (psiFile == null) return null
            return psiFile.getUserData(BACKING_FILE_KEY)
                ?: psiFile.getUserData(BACKING_XML_FILE_KEY)
                ?: resolveBackingFile(psiFile.virtualFile ?: psiFile.originalFile.virtualFile)
        }

        /**
         * Resolves the backing TwinCAT XML [VirtualFile] from a [Document]'s user data, if attached.
         */
        @JvmStatic
        fun resolveBackingFile(document: Document?): VirtualFile? {
            if (document == null) return null
            return document.getUserData(BACKING_FILE_KEY)
                ?: document.getUserData(BACKING_XML_FILE_KEY)
        }

        /**
         * Resolves the normalized backing TwinCAT XML file path from a projected [VirtualFile].
         */
        @JvmStatic
        fun resolveBackingPath(virtualFile: VirtualFile?): String? {
            if (virtualFile == null) return null
            if (virtualFile is TcVirtualStFile) return virtualFile.backingFilePath
            return virtualFile.getUserData(BACKING_PATH_KEY)
                ?: resolveBackingFile(virtualFile)?.path?.let(::normalizePath)
        }

        /**
         * Resolves the normalized backing TwinCAT XML file path from a [PsiFile].
         */
        @JvmStatic
        fun resolveBackingPath(psiFile: PsiFile?): String? {
            if (psiFile == null) return null
            return psiFile.getUserData(BACKING_PATH_KEY)
                ?: resolveBackingPath(psiFile.virtualFile ?: psiFile.originalFile.virtualFile)
                ?: resolveBackingFile(psiFile)?.path?.let(::normalizePath)
        }

        /**
         * Resolves the normalized backing TwinCAT XML file path from a [Document].
         */
        @JvmStatic
        fun resolveBackingPath(document: Document?): String? {
            if (document == null) return null
            return document.getUserData(BACKING_PATH_KEY)
                ?: resolveBackingFile(document)?.path?.let(::normalizePath)
        }

        /** Backward-compatible alias for [resolveBackingFile]. */
        @JvmStatic
        fun getBackingXmlFile(file: VirtualFile?): VirtualFile? = resolveBackingFile(file)

        /**
         * Resolves the live [StXmlSourceMap] attached to a projected [VirtualFile], if any.
         */
        @JvmStatic
        fun getSourceMap(file: VirtualFile?): StXmlSourceMap? {
            if (file == null) return null
            if (file is TcVirtualStFile) return file.sourceMap
            return file.getUserData(SOURCE_MAP_KEY)
        }

        /**
         * Resolves the live [TcObjectModel] attached to a projected [VirtualFile], if any.
         */
        @JvmStatic
        fun getObjectModel(file: VirtualFile?): TcObjectModel? {
            if (file == null) return null
            if (file is TcVirtualStFile) return file.lastParsedModel
            return file.getUserData(TC_OBJECT_MODEL_KEY)
        }

        /**
         * Resolves the [TcFileKind] of a projected or backing TwinCAT [VirtualFile], if any.
         */
        @JvmStatic
        fun getFileKind(file: VirtualFile?): TcFileKind? {
            if (file == null) return null
            if (file is TcVirtualStFile) return file.fileKind
            return file.getUserData(FILE_KIND_KEY) ?: TcFileTypes.kindOf(file)
        }

        /**
         * Computes the virtual `.st` presentation name for [backingFile] (e.g., `FB_Conveyor.st`).
         */
        @JvmStatic
        fun projectedFileName(backingFile: VirtualFile): String {
            val baseName = backingFile.nameWithoutExtension.ifBlank { backingFile.name }
            return "$baseName.${TcFileTypes.ST_EXTENSION}"
        }

        /**
         * Normalizes a file path to forward slashes without trailing slashes (preserving root `/`
         * and Windows drive roots like `C:/` and UNC `//server/share` prefixes).
         */
        @JvmStatic
        fun normalizePath(rawPath: String): String {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty()) return ""
            val withSlashes = trimmed.replace('\\', '/')
            val isUnc = withSlashes.startsWith("//")
            val collapsed = buildString(withSlashes.length) {
                var previousSlash = false
                for (i in withSlashes.indices) {
                    val ch = withSlashes[i]
                    if (ch == '/') {
                        if (!previousSlash || (isUnc && i == 1)) {
                            append(ch)
                        }
                        previousSlash = true
                    } else {
                        append(ch)
                        previousSlash = false
                    }
                }
            }
            if (collapsed == "/" || collapsed == "//") return collapsed
            if (collapsed.length == 3 && collapsed[1] == ':' && collapsed[2] == '/') return collapsed
            return collapsed.trimEnd('/')
        }

        /**
         * Produces a stable map-lookup key for [rawPath], respecting host filesystem case sensitivity.
         */
        @JvmStatic
        fun pathLookupKey(rawPath: String): String {
            val normalized = normalizePath(rawPath)
            return if (SystemInfo.isFileSystemCaseSensitive) normalized else normalized.lowercase()
        }
    }
}
