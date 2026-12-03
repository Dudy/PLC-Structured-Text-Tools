package de.podolak.tools.twincat.st.actions

import de.podolak.tools.twincat.st.model.TcDutKind
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouKind
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.TcXmlMetadata
import de.podolak.tools.twincat.st.project.PlcProjParser
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.xml.TcXmlPreservation
import de.podolak.tools.twincat.st.xml.TcXmlSerializer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Supported TwinCAT 3.1 POU wizard template kinds.
 */
enum class TcPouTemplateKind(
    val displayName: String,
    val defaultNamePrefix: String,
    val pouKind: TcPouKind,
) {
    PROGRAM("Program (PRG)", "PRG_", TcPouKind.PROGRAM),
    FUNCTION_BLOCK("Function Block (FB)", "FB_", TcPouKind.FUNCTION_BLOCK),
    FUNCTION("Function (FUN)", "FC_", TcPouKind.FUNCTION),
}

/**
 * Supported TwinCAT 3.1 DUT wizard template kinds.
 */
enum class TcDutTemplateKind(
    val displayName: String,
    val defaultNamePrefix: String,
    val dutKind: TcDutKind,
) {
    STRUCT("Struct", "ST_", TcDutKind.STRUCT),
    ENUM("Enum", "E_", TcDutKind.ENUM),
    UNION("Union", "U_", TcDutKind.UNION),
    ALIAS("Alias", "T_", TcDutKind.ALIAS),
}

/**
 * Supported TwinCAT 3.1 GVL wizard template kinds.
 */
enum class TcGvlTemplateKind(
    val displayName: String,
    val qualifiedOnly: Boolean,
) {
    QUALIFIED_ONLY("Qualified Only GVL", qualifiedOnly = true),
    UNQUALIFIED("Global GVL (Unqualified)", qualifiedOnly = false),
}

/**
 * Outcome of creating a TwinCAT `.TcPOU`, `.TcDUT`, or `.TcGVL` file on disk
 * and optionally registering it inside an enclosing `.plcproj`.
 */
data class TcCreatedFileResult(
    val filePath: Path,
    val model: TcObjectModel,
    val registeredInPlcProj: Boolean,
    val plcProjPath: Path?,
    val relativePath: String?,
)

/**
 * Pure, testable generator for TwinCAT 3.1 (Build 4026) `.TcPOU`, `.TcDUT`, and `.TcGVL`
 * domain models, XML documents, and disk files with automatic `.plcproj` registration.
 */
object TcFileTemplates {

    const val DEFAULT_XML_VERSION: String = "1.1.0.1"
    const val DEFAULT_PRODUCT_VERSION: String = "3.1.4026.0"
    const val DEFAULT_RETURN_TYPE: String = "BOOL"
    const val DEFAULT_ALIAS_BASE_TYPE: String = "DINT"

    private const val PLCPROJ_EXTENSION: String = ".plcproj"
    private const val MAX_PLCPROJ_SEARCH_UP_LEVELS: Int = 8

    private val IDENTIFIER_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")

    /**
     * Reserved IEC 61131-3 / TwinCAT 3.1 Structured Text keywords and elementary type names
     * that cannot be used as POU, DUT, or GVL identifiers.
     */
    val RESERVED_KEYWORDS: Set<String> = setOf(
        // POU / OOP / Declaration keywords
        "PROGRAM",
        "END_PROGRAM",
        "FUNCTION_BLOCK",
        "END_FUNCTION_BLOCK",
        "FUNCTION",
        "END_FUNCTION",
        "METHOD",
        "END_METHOD",
        "PROPERTY",
        "END_PROPERTY",
        "GET",
        "END_GET",
        "SET",
        "END_SET",
        "ACTION",
        "END_ACTION",
        "INTERFACE",
        "END_INTERFACE",
        "EXTENDS",
        "IMPLEMENTS",
        "ABSTRACT",
        "FINAL",
        "PUBLIC",
        "PRIVATE",
        "PROTECTED",
        "INTERNAL",
        "USING",
        "NAMESPACE",
        "END_NAMESPACE",
        // VAR keywords & modifiers
        "VAR",
        "VAR_INPUT",
        "VAR_OUTPUT",
        "VAR_IN_OUT",
        "VAR_TEMP",
        "VAR_STAT",
        "VAR_INST",
        "VAR_GLOBAL",
        "VAR_EXTERNAL",
        "VAR_CONSTANT",
        "VAR_CONFIG",
        "VAR_ACCESS",
        "END_VAR",
        "CONSTANT",
        "RETAIN",
        "NON_RETAIN",
        "PERSISTENT",
        "AT",
        // DUT / Type keywords
        "TYPE",
        "END_TYPE",
        "STRUCT",
        "END_STRUCT",
        "UNION",
        "END_UNION",
        "ENUM",
        "END_ENUM",
        "ARRAY",
        "OF",
        "POINTER",
        "REFERENCE",
        "TO",
        "STRING",
        "WSTRING",
        // Control-flow keywords
        "IF",
        "THEN",
        "ELSIF",
        "ELSE",
        "END_IF",
        "CASE",
        "END_CASE",
        "FOR",
        "BY",
        "DO",
        "END_FOR",
        "WHILE",
        "END_WHILE",
        "REPEAT",
        "UNTIL",
        "END_REPEAT",
        "RETURN",
        "EXIT",
        "CONTINUE",
        "JMP",
        // Logical, operator & special keywords
        "AND",
        "OR",
        "XOR",
        "NOT",
        "MOD",
        "TRUE",
        "FALSE",
        "THIS",
        "SUPER",
        "NULL",
        "ADR",
        "SIZEOF",
        "REF",
        // Configuration / SFC keywords
        "CONFIGURATION",
        "END_CONFIGURATION",
        "RESOURCE",
        "END_RESOURCE",
        "TASK",
        "WITH",
        "STEP",
        "END_STEP",
        "INITIAL_STEP",
        "TRANSITION",
        "END_TRANSITION",
        "FROM",
        "PRIORITY",
        "READ_ONLY",
        "READ_WRITE",
        // Built-in elementary data types
        "BOOL",
        "BIT",
        "BYTE",
        "WORD",
        "DWORD",
        "LWORD",
        "SINT",
        "USINT",
        "INT",
        "UINT",
        "DINT",
        "UDINT",
        "LINT",
        "ULINT",
        "REAL",
        "LREAL",
        "TIME",
        "LTIME",
        "DATE",
        "LDATE",
        "TIME_OF_DAY",
        "TOD",
        "LTIME_OF_DAY",
        "LTOD",
        "DATE_AND_TIME",
        "DT",
        "LDATE_AND_TIME",
        "LDT",
        "PVOID",
        "XINT",
        "UXINT",
        "XWORD",
    )

    /**
     * Validates [name] as an IEC 61131-3 / TwinCAT 3.1 identifier (`[A-Za-z_][A-Za-z0-9_]*`).
     *
     * Returns `null` when [name] is valid, or a descriptive validation error message otherwise.
     */
    fun validateIdentifier(name: String): String? {
        if (name.isBlank()) {
            return "Identifier must not be empty."
        }
        if (name.any { it.isWhitespace() }) {
            return "Identifier '$name' must not contain whitespace."
        }
        if (name[0].isDigit()) {
            return "Identifier '$name' must not start with a digit."
        }
        if (!IDENTIFIER_REGEX.matches(name)) {
            return "Identifier '$name' contains invalid characters. Only ASCII letters (A-Z, a-z), digits (0-9), and underscores (_) are allowed."
        }
        if (name.uppercase() in RESERVED_KEYWORDS) {
            return "Identifier '$name' is a reserved IEC 61131-3 / Structured Text keyword."
        }
        return null
    }

    /**
     * Validates a dot-separated qualified identifier (e.g., `FB_Base` or `Tc2_Standard.TON`).
     *
     * Returns `null` when valid, or a descriptive validation error message otherwise.
     */
    fun validateQualifiedIdentifier(qualifiedName: String): String? {
        if (qualifiedName.isBlank()) {
            return "Identifier must not be empty."
        }
        val segments = qualifiedName.split('.')
        if (segments.any { it.isEmpty() }) {
            return "Qualified identifier '$qualifiedName' contains an empty segment."
        }
        for (segment in segments) {
            val error = validateIdentifier(segment)
            if (error != null) return error
        }
        return null
    }

    /**
     * Generates a fresh TwinCAT brace-wrapped lowercase UUID (`{xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx}`).
     */
    fun generateGuid(): String = "{${UUID.randomUUID().toString().lowercase()}}"

    /**
     * Returns the canonical TwinCAT file name for [model] (e.g., `FB_Motor.TcPOU`).
     */
    fun fileNameFor(model: TcObjectModel): String = fileNameFor(model.name, model.kind)

    /**
     * Returns the canonical TwinCAT file name for [name] and [kind] (e.g., `ST_Drive.TcDUT`).
     */
    fun fileNameFor(name: String, kind: TcFileKind): String = "$name${kind.extension}"

    /**
     * Creates a new TwinCAT 3.1 [TcPouModel] with idiomatic IEC 61131-3 declarations
     * (`VAR` / `VAR_INPUT` / `VAR_OUTPUT` at top) and a clean starter implementation body.
     */
    fun createPouModel(
        name: String,
        pouKind: TcPouTemplateKind,
        returnType: String = DEFAULT_RETURN_TYPE,
        extendsType: String? = null,
        productVersion: String = DEFAULT_PRODUCT_VERSION,
        id: String = generateGuid(),
    ): TcPouModel {
        requireValidIdentifier(name)
        val normalizedProductVersion = normalizeProductVersion(productVersion)
        val normalizedId = normalizeGuid(id)

        val declaration = when (pouKind) {
            TcPouTemplateKind.PROGRAM -> listOf(
                "PROGRAM $name",
                "VAR",
                "    ",
                "END_VAR",
            ).joinToString("\n")

            TcPouTemplateKind.FUNCTION_BLOCK -> {
                val cleanExtends = extendsType?.trim()?.takeIf { it.isNotEmpty() }
                val header = if (cleanExtends != null) {
                    "FUNCTION_BLOCK $name EXTENDS $cleanExtends"
                } else {
                    "FUNCTION_BLOCK $name"
                }
                listOf(
                    header,
                    "VAR_INPUT",
                    "    ",
                    "END_VAR",
                    "VAR_OUTPUT",
                    "    ",
                    "END_VAR",
                    "VAR",
                    "    ",
                    "END_VAR",
                ).joinToString("\n")
            }

            TcPouTemplateKind.FUNCTION -> {
                val resolvedReturnType = returnType.trim().ifEmpty { DEFAULT_RETURN_TYPE }
                listOf(
                    "FUNCTION $name : $resolvedReturnType",
                    "VAR_INPUT",
                    "    ",
                    "END_VAR",
                    "VAR",
                    "    ",
                    "END_VAR",
                ).joinToString("\n")
            }
        }

        return TcPouModel(
            name = name,
            id = normalizedId,
            pouKind = pouKind.pouKind,
            declaration = declaration,
            implementation = "",
            specialFunc = "None",
            metadata = createXmlMetadata(normalizedProductVersion),
            objectAttributes = linkedMapOf(
                "Name" to name,
                "Id" to normalizedId,
                "SpecialFunc" to "None",
            ),
        )
    }

    /**
     * Creates a new TwinCAT 3.1 [TcDutModel] (`STRUCT`, `ENUM`, `UNION`, or `ALIAS`).
     */
    fun createDutModel(
        name: String,
        dutKind: TcDutTemplateKind,
        baseType: String = DEFAULT_ALIAS_BASE_TYPE,
        productVersion: String = DEFAULT_PRODUCT_VERSION,
        id: String = generateGuid(),
    ): TcDutModel {
        requireValidIdentifier(name)
        val normalizedProductVersion = normalizeProductVersion(productVersion)
        val normalizedId = normalizeGuid(id)

        val declaration = when (dutKind) {
            TcDutTemplateKind.STRUCT -> listOf(
                "TYPE $name :",
                "STRUCT",
                "    ",
                "END_STRUCT",
                "END_TYPE",
            ).joinToString("\n")

            TcDutTemplateKind.ENUM -> listOf(
                "{attribute 'qualified_only'}",
                "{attribute 'strict'}",
                "TYPE $name :",
                "(",
                "    eIdle := 0",
                ");",
                "END_TYPE",
            ).joinToString("\n")

            TcDutTemplateKind.UNION -> listOf(
                "TYPE $name :",
                "UNION",
                "    ",
                "END_UNION",
                "END_TYPE",
            ).joinToString("\n")

            TcDutTemplateKind.ALIAS -> {
                val resolvedBaseType = baseType.trim().ifEmpty { DEFAULT_ALIAS_BASE_TYPE }
                listOf(
                    "TYPE $name : $resolvedBaseType;",
                    "END_TYPE",
                ).joinToString("\n")
            }
        }

        return TcDutModel(
            name = name,
            id = normalizedId,
            dutKind = dutKind.dutKind,
            declaration = declaration,
            metadata = createXmlMetadata(normalizedProductVersion),
            objectAttributes = linkedMapOf(
                "Name" to name,
                "Id" to normalizedId,
            ),
        )
    }

    /**
     * Creates a new TwinCAT 3.1 [TcGvlModel] with optional `{attribute 'qualified_only'}`.
     */
    fun createGvlModel(
        name: String,
        qualifiedOnly: Boolean = true,
        productVersion: String = DEFAULT_PRODUCT_VERSION,
        id: String = generateGuid(),
    ): TcGvlModel {
        requireValidIdentifier(name)
        val normalizedProductVersion = normalizeProductVersion(productVersion)
        val normalizedId = normalizeGuid(id)

        val declaration = if (qualifiedOnly) {
            listOf(
                "{attribute 'qualified_only'}",
                "VAR_GLOBAL",
                "    ",
                "END_VAR",
            ).joinToString("\n")
        } else {
            listOf(
                "VAR_GLOBAL",
                "    ",
                "END_VAR",
            ).joinToString("\n")
        }

        return TcGvlModel(
            name = name,
            id = normalizedId,
            declaration = declaration,
            qualifiedOnly = qualifiedOnly,
            metadata = createXmlMetadata(normalizedProductVersion),
            objectAttributes = linkedMapOf(
                "Name" to name,
                "Id" to normalizedId,
            ),
        )
    }

    /**
     * Renders [model] into a TwinCAT 3.1 XML string using [TcXmlSerializer].
     */
    fun renderXml(model: TcObjectModel): String = TcXmlSerializer.serializeToString(model)

    /**
     * Renders [model] into UTF-8 bytes using [TcXmlSerializer].
     */
    fun renderBytes(model: TcObjectModel): ByteArray = TcXmlSerializer.serializeToBytes(model)

    /**
     * Writes [model] to [targetDir] as `<Name>.TcPOU`, `<Name>.TcDUT`, or `<Name>.TcGVL`,
     * refusing to overwrite an existing file (case-insensitively).
     *
     * When [plcProjPath] is provided — or an enclosing `.plcproj` is auto-discovered via ancestor
     * scanning and [TcProjectService.discoverProjectsIn] / [TcProjectService.matchProjectForFile] —
     * computes the relative path from the `.plcproj` directory and registers it via
     * [PlcProjParser.addCompileInclude].
     */
    fun createFileOnDisk(
        targetDir: Path,
        model: TcObjectModel,
        plcProjPath: Path? = null,
    ): TcCreatedFileResult {
        requireValidIdentifier(model.name)

        val normalizedDir = targetDir.toAbsolutePath().normalize()
        val fileName = fileNameFor(model)
        val targetFile = normalizedDir.resolve(fileName).normalize()

        if (Files.exists(targetFile)) {
            throw FileAlreadyExistsException(
                targetFile.toString(),
                null,
                "TwinCAT file '$fileName' already exists in '$normalizedDir'.",
            )
        }
        val existingIgnoreCase = findExistingChildIgnoreCase(normalizedDir, fileName)
        if (existingIgnoreCase != null) {
            throw FileAlreadyExistsException(
                existingIgnoreCase.toString(),
                null,
                "TwinCAT file '${existingIgnoreCase.fileName}' already exists in '$normalizedDir'.",
            )
        }

        Files.createDirectories(normalizedDir)
        Files.write(targetFile, renderBytes(model), StandardOpenOption.CREATE_NEW)

        val resolvedPlcProj = plcProjPath?.toAbsolutePath()?.normalize()
            ?: findEnclosingPlcProj(targetFile)

        if (resolvedPlcProj != null && Files.isRegularFile(resolvedPlcProj)) {
            val relativePath = computeRelativePlcProjPath(resolvedPlcProj, targetFile)
            if (relativePath != null) {
                val registered = PlcProjParser.addCompileInclude(resolvedPlcProj, relativePath)
                return TcCreatedFileResult(
                    filePath = targetFile,
                    model = model,
                    registeredInPlcProj = registered,
                    plcProjPath = resolvedPlcProj,
                    relativePath = relativePath,
                )
            }
        }

        return TcCreatedFileResult(
            filePath = targetFile,
            model = model,
            registeredInPlcProj = false,
            plcProjPath = null,
            relativePath = null,
        )
    }

    /**
     * Walks upward from [path] (up to [maxLevelsUp] parent directories) to locate the nearest
     * enclosing TwinCAT `.plcproj` using [TcProjectService.discoverProjectsIn] and
     * [TcProjectService.matchProjectForFile].
     */
    fun findEnclosingPlcProj(
        path: Path,
        maxLevelsUp: Int = MAX_PLCPROJ_SEARCH_UP_LEVELS,
    ): Path? {
        val normalized = path.toAbsolutePath().normalize()
        var currentDir: Path? = if (Files.isDirectory(normalized)) normalized else normalized.parent
        var depth = 0
        val limit = maxLevelsUp.coerceAtLeast(0)

        while (currentDir != null && depth <= limit) {
            if (Files.isDirectory(currentDir) && hasDirectPlcProjFile(currentDir)) {
                val discovered = TcProjectService.discoverProjectsIn(currentDir)
                val matched = TcProjectService.matchProjectForFile(discovered, normalized)
                if (matched != null && matched.plcProjPath.isNotBlank()) {
                    return Path.of(matched.plcProjPath).toAbsolutePath().normalize()
                }
            }
            currentDir = currentDir.parent
            depth++
        }
        return null
    }

    /**
     * Computes the normalized forward-slash relative path from [plcProjPath]'s parent directory
     * to [filePath], or returns `null` if [filePath] lies outside [plcProjPath]'s directory tree.
     */
    fun computeRelativePlcProjPath(plcProjPath: Path, filePath: Path): String? {
        val plcDir = plcProjPath.toAbsolutePath().normalize().parent ?: return null
        val normalizedFile = filePath.toAbsolutePath().normalize()
        val relative = try {
            plcDir.relativize(normalizedFile)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val normalizedRel = PlcProjParser.normalizeRelativePath(relative.toString())
        if (normalizedRel.isEmpty() || normalizedRel == ".." || normalizedRel.startsWith("../")) {
            return null
        }
        return normalizedRel
    }

    /**
     * Searches [dir] for any direct child whose filename matches [fileName] case-insensitively.
     */
    internal fun findExistingChildIgnoreCase(dir: Path, fileName: String): Path? {
        if (!Files.isDirectory(dir)) return null
        return runCatching {
            Files.list(dir).use { stream ->
                stream
                    .filter { candidate ->
                        candidate.fileName?.toString()?.equals(fileName, ignoreCase = true) == true
                    }
                    .findFirst()
                    .orElse(null)
            }
        }.getOrNull()
    }

    private fun hasDirectPlcProjFile(dir: Path): Boolean =
        runCatching {
            Files.list(dir).use { stream ->
                stream.anyMatch { candidate ->
                    Files.isRegularFile(candidate) &&
                        candidate.fileName?.toString()?.endsWith(PLCPROJ_EXTENSION, ignoreCase = true) == true
                }
            }
        }.getOrDefault(false)

    private fun createXmlMetadata(productVersion: String): TcXmlMetadata =
        TcXmlMetadata(
            version = DEFAULT_XML_VERSION,
            productVersion = productVersion,
            hasBom = false,
            xmlDeclaration = TcXmlPreservation.DEFAULT_XML_DECLARATION,
            lineEnding = TcXmlPreservation.CRLF,
            rawRootAttributes = linkedMapOf(
                "Version" to DEFAULT_XML_VERSION,
                "ProductVersion" to productVersion,
            ),
        )

    private fun normalizeProductVersion(productVersion: String): String =
        productVersion.trim().ifEmpty { DEFAULT_PRODUCT_VERSION }

    private fun normalizeGuid(id: String): String =
        id.trim().ifEmpty { generateGuid() }

    private fun requireValidIdentifier(name: String) {
        val error = validateIdentifier(name)
        require(error == null) { error ?: "Invalid TwinCAT identifier '$name'." }
    }
}
