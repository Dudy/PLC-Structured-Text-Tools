package de.podolak.tools.twincat.st.model

/**
 * Supported TwinCAT 3 PLC source file kinds and their canonical file extensions.
 */
enum class TcFileKind(val extension: String) {
    POU(".TcPOU"),
    DUT(".TcDUT"),
    GVL(".TcGVL");

    companion object {
        /**
         * Resolves a [TcFileKind] from a file extension (with or without a leading dot), case-insensitively.
         */
        fun fromExtension(ext: String): TcFileKind? {
            val trimmed = ext.trim()
            if (trimmed.isEmpty()) return null
            val normalized = if (trimmed.startsWith('.')) trimmed else ".$trimmed"
            return entries.firstOrNull { it.extension.equals(normalized, ignoreCase = true) }
        }

        /**
         * Resolves a [TcFileKind] from a file name or file path, case-insensitively.
         */
        fun fromFileName(fileName: String): TcFileKind? {
            val baseName = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
            if (baseName.isEmpty()) return null
            return entries.firstOrNull { baseName.endsWith(it.extension, ignoreCase = true) }
        }
    }
}

/**
 * Kind of TwinCAT Program Organization Unit (`.TcPOU`).
 */
enum class TcPouKind {
    PROGRAM,
    FUNCTION_BLOCK,
    FUNCTION,
    UNKNOWN,
}

/**
 * Kind of TwinCAT Data Unit Type (`.TcDUT`).
 */
enum class TcDutKind {
    STRUCT,
    ENUM,
    UNION,
    ALIAS,
    UNKNOWN,
}

/**
 * XML-level metadata preserved for lossless, diff-minimal TwinCAT 3.1 (4026) round-tripping.
 */
data class TcXmlMetadata(
    val version: String = "1.1.0.1",
    val productVersion: String = "3.1.4026.0",
    val hasBom: Boolean = false,
    val xmlDeclaration: String = """<?xml version="1.0" encoding="utf-8"?>""",
    val lineEnding: String = "\r\n",
    val rawRootAttributes: Map<String, String> = emptyMap(),
    val preservedExtraNodes: List<String> = emptyList(),
)

/**
 * Model of a `<Method>` child inside a `.TcPOU` XML document.
 */
data class TcMethodModel(
    val name: String,
    val id: String,
    val declaration: String,
    val implementation: String,
    val lineIdsXml: String? = null,
    val extraAttributes: Map<String, String> = emptyMap(),
    val preservedExtraNodes: List<String> = emptyList(),
)

/**
 * Model of a `<Get>` or `<Set>` accessor inside a `<Property>` element.
 */
data class TcPropertyAccessorModel(
    val declaration: String,
    val implementation: String,
    val id: String? = null,
    val lineIdsXml: String? = null,
    val extraAttributes: Map<String, String> = emptyMap(),
)

/**
 * Model of a `<Property>` child inside a `.TcPOU` XML document.
 */
data class TcPropertyModel(
    val name: String,
    val id: String,
    val declaration: String,
    val getter: TcPropertyAccessorModel? = null,
    val setter: TcPropertyAccessorModel? = null,
    val extraAttributes: Map<String, String> = emptyMap(),
    val preservedExtraNodes: List<String> = emptyList(),
)

/**
 * Model of an `<Action>` child inside a `.TcPOU` XML document.
 */
data class TcActionModel(
    val name: String,
    val id: String,
    val implementation: String,
    val lineIdsXml: String? = null,
    val extraAttributes: Map<String, String> = emptyMap(),
)

/**
 * Kind of member nested inside a TwinCAT POU.
 */
enum class TcMemberKind {
    METHOD,
    PROPERTY,
    ACTION,
}

/**
 * Order-preserving reference to a nested POU member.
 */
data class TcMemberRef(
    val kind: TcMemberKind,
    val name: String,
)

/**
 * Common sealed contract for parsed TwinCAT XML object files (`.TcPOU`, `.TcDUT`, `.TcGVL`).
 */
sealed interface TcObjectModel {
    val name: String
    val id: String
    val kind: TcFileKind
    val declaration: String
    val metadata: TcXmlMetadata
    val objectAttributes: Map<String, String>
    val preservedObjectExtraNodes: List<String>
}

/**
 * Domain model of a TwinCAT `.TcPOU` file.
 */
data class TcPouModel(
    override val name: String,
    override val id: String,
    val pouKind: TcPouKind,
    override val declaration: String,
    val implementation: String = "",
    val specialFunc: String = "None",
    val lineIdsXml: String? = null,
    val methods: List<TcMethodModel> = emptyList(),
    val properties: List<TcPropertyModel> = emptyList(),
    val actions: List<TcActionModel> = emptyList(),
    val memberOrder: List<TcMemberRef> = emptyList(),
    override val metadata: TcXmlMetadata = TcXmlMetadata(),
    override val objectAttributes: Map<String, String> = emptyMap(),
    override val preservedObjectExtraNodes: List<String> = emptyList(),
) : TcObjectModel {
    override val kind: TcFileKind
        get() = TcFileKind.POU
}

/**
 * Domain model of a TwinCAT `.TcDUT` file.
 */
data class TcDutModel(
    override val name: String,
    override val id: String,
    val dutKind: TcDutKind,
    override val declaration: String,
    override val metadata: TcXmlMetadata = TcXmlMetadata(),
    override val objectAttributes: Map<String, String> = emptyMap(),
    override val preservedObjectExtraNodes: List<String> = emptyList(),
) : TcObjectModel {
    override val kind: TcFileKind
        get() = TcFileKind.DUT
}

/**
 * Domain model of a TwinCAT `.TcGVL` file.
 */
data class TcGvlModel(
    override val name: String,
    override val id: String,
    override val declaration: String,
    val qualifiedOnly: Boolean = false,
    override val metadata: TcXmlMetadata = TcXmlMetadata(),
    override val objectAttributes: Map<String, String> = emptyMap(),
    override val preservedObjectExtraNodes: List<String> = emptyList(),
) : TcObjectModel {
    override val kind: TcFileKind
        get() = TcFileKind.GVL
}

/**
 * Reference to a PLC source item registered inside a `.plcproj` project file.
 */
data class TcPlcFileRef(
    val relativePath: String,
    val absolutePath: String?,
    val kind: TcFileKind,
    val folderPath: String = "",
)

/**
 * Discovered TwinCAT PLC project metadata linking `.sln`, `.tsproj`, and `.plcproj`.
 */
data class TcPlcProjectInfo(
    val name: String,
    val plcProjPath: String,
    val rootDir: String,
    val tsProjPath: String? = null,
    val solutionPath: String? = null,
    val files: List<TcPlcFileRef> = emptyList(),
    val folders: List<String> = emptyList(),
)
