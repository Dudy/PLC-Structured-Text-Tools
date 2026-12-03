package de.podolak.tools.twincat.st.project

import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPlcFileRef
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Single project entry declared inside a TwinCAT / Visual Studio `.sln` file.
 */
data class TcSolutionProjectEntry(
    val name: String,
    val relativePath: String,
    val absolutePath: Path?,
    val projectGuid: String,
)

/**
 * Parsed representation of a TwinCAT 3.1 `.sln` solution file.
 */
data class TcSolutionInfo(
    val name: String,
    val solutionPath: Path,
    val tsProjPaths: List<Path> = emptyList(),
    val plcProjPaths: List<Path> = emptyList(),
    val projects: List<TcSolutionProjectEntry> = emptyList(),
)

/**
 * Reference to a `.plcproj` file declared inside a TwinCAT `.tsproj` file.
 */
data class TcTsProjPlcRef(
    val name: String,
    val relativePlcProjPath: String,
    val absolutePlcProjPath: Path?,
)

/**
 * Parsed representation of a TwinCAT 3.1 `.tsproj` project file (PLC references only; `.xti` / I/O mappings ignored).
 */
data class TcTsProjInfo(
    val name: String,
    val tsProjPath: Path,
    val tcVersion: String? = null,
    val plcProjects: List<TcTsProjPlcRef> = emptyList(),
)

/**
 * Parser and format-preserving editor for TwinCAT 3.1 `.plcproj` (MSBuild XML), `.tsproj`, and `.sln` files.
 *
 * Focuses strictly on PLC source files (`.TcPOU`, `.TcDUT`, `.TcGVL`) and ignores hardware/I/O mappings (`.xti`)
 * and non-source items (such as `.TcTTO`, `.tmc`, or `.TcVIS`).
 */
object PlcProjParser {

    const val MSBUILD_NAMESPACE: String = "http://schemas.microsoft.com/developer/msbuild/2003"
    const val DEFAULT_MAX_PARENT_LEVELS: Int = 3

    private const val PLCPROJ_EXT = ".plcproj"
    private const val TSPROJ_EXT = ".tsproj"
    private const val SLN_EXT = ".sln"
    private const val SOLUTION_FOLDER_TYPE_GUID = "{2150E333-8FDC-42A3-9474-1A3956D46DE8}"

    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    private val SLN_PROJECT_REGEX = Regex(
        """^\s*Project\("(\{[^}]+\})"\)\s*=\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"(\{[^}]+\})"""",
        RegexOption.IGNORE_CASE,
    )

    private val ITEM_GROUP_OPEN_REGEX = Regex("""<ItemGroup(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private val ITEM_GROUP_CLOSE_REGEX = Regex("""</ItemGroup\s*>""", RegexOption.IGNORE_CASE)
    private val PROJECT_CLOSE_REGEX = Regex("""</Project\s*>""", RegexOption.IGNORE_CASE)
    private val PROPERTY_GROUP_OPEN_REGEX = Regex("""<PropertyGroup(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private val COMPILE_OPEN_REGEX = Regex("""<Compile\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val COMPILE_CLOSE_REGEX = Regex("""</Compile\s*>""", RegexOption.IGNORE_CASE)
    private val FOLDER_TAG_REGEX = Regex("""<Folder\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
    private val SUBTYPE_OPEN_REGEX = Regex("""<SubType\b""", RegexOption.IGNORE_CASE)
    private val INCLUDE_ATTR_REGEX = Regex("""\bInclude\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)

    /**
     * Parses a TwinCAT `.plcproj` file from disk and discovers parent `.tsproj` and `.sln` files
     * up to [maxParentLevels] directories above the `.plcproj` directory.
     */
    fun parse(
        plcProjPath: Path,
        maxParentLevels: Int = DEFAULT_MAX_PARENT_LEVELS,
    ): TcPlcProjectInfo {
        val normalizedPath = plcProjPath.toAbsolutePath().normalize()
        val (_, xmlContent) = readUtf8PreservingBom(normalizedPath)
        return parseContent(
            xmlContent = xmlContent,
            plcProjPath = normalizedPath,
            discoverParents = true,
            maxParentLevels = maxParentLevels,
        )
    }

    /**
     * Parses `.plcproj` MSBuild XML content with the given [plcProjPath] as resolution anchor.
     */
    fun parseContent(
        xmlContent: String,
        plcProjPath: Path,
        discoverParents: Boolean = true,
        maxParentLevels: Int = DEFAULT_MAX_PARENT_LEVELS,
    ): TcPlcProjectInfo {
        val normalizedPlcProj = plcProjPath.toAbsolutePath().normalize()
        val rootDir = normalizedPlcProj.parent ?: normalizedPlcProj
        val document = parseXmlDocument(xmlContent)
        val rootElement = document.documentElement

        val projectName = extractProjectName(rootElement)
            ?: stripExtensionIgnoreCase(normalizedPlcProj.fileName?.toString().orEmpty(), PLCPROJ_EXT)
                .ifBlank { "UnnamedPlc" }

        val files = mutableListOf<TcPlcFileRef>()
        val seenFiles = mutableSetOf<String>()
        val folders = mutableListOf<String>()
        val seenFolders = mutableSetOf<String>()

        for (itemGroup in directChildElements(rootElement, "ItemGroup")) {
            for (child in directChildElements(itemGroup)) {
                when {
                    child.localTagName().equals("Compile", ignoreCase = true) -> {
                        val rawInclude = getAttributeIgnoreCase(child, "Include")?.trim().orEmpty()
                        if (rawInclude.isEmpty()) continue
                        val kind = TcFileKind.fromFileName(rawInclude) ?: continue

                        val normalizedRel = normalizeRelativePath(rawInclude)
                        if (normalizedRel.isEmpty()) continue
                        val dedupKey = normalizedRel.lowercase()
                        if (!seenFiles.add(dedupKey)) continue

                        val absPath = resolveAbsolutePath(rootDir, normalizedRel)
                        val folderPath = extractFolderPath(normalizedRel)
                        files.add(
                            TcPlcFileRef(
                                relativePath = normalizedRel,
                                absolutePath = absPath,
                                kind = kind,
                                folderPath = folderPath,
                            ),
                        )
                    }

                    child.localTagName().equals("Folder", ignoreCase = true) -> {
                        val rawInclude = getAttributeIgnoreCase(child, "Include")?.trim().orEmpty()
                        val normalizedFolder = normalizeFolderPath(rawInclude)
                        if (normalizedFolder.isEmpty()) continue
                        if (seenFolders.add(normalizedFolder.lowercase())) {
                            folders.add(normalizedFolder)
                        }
                    }
                }
            }
        }

        val parentTsProj = if (discoverParents && Files.isDirectory(rootDir)) {
            findParentTsProj(normalizedPlcProj, maxParentLevels)
        } else {
            null
        }
        val parentSolution = if (discoverParents && Files.isDirectory(rootDir)) {
            findParentSolution(normalizedPlcProj, parentTsProj, maxParentLevels)
        } else {
            null
        }

        return TcPlcProjectInfo(
            name = projectName,
            plcProjPath = normalizedPlcProj.toString(),
            rootDir = rootDir.toString(),
            tsProjPath = parentTsProj?.toString(),
            solutionPath = parentSolution?.toString(),
            files = files,
            folders = folders,
        )
    }

    /**
     * Parses a TwinCAT `.tsproj` XML file from disk, extracting referenced `.plcproj` projects
     * while ignoring hardware/I/O mappings and `.xti` references.
     */
    fun parseTsProj(tsProjPath: Path): TcTsProjInfo {
        val normalizedPath = tsProjPath.toAbsolutePath().normalize()
        val (_, xmlContent) = readUtf8PreservingBom(normalizedPath)
        return parseTsProjContent(xmlContent, normalizedPath)
    }

    /**
     * Parses TwinCAT `.tsproj` XML content anchored at [tsProjPath].
     */
    fun parseTsProjContent(xmlContent: String, tsProjPath: Path): TcTsProjInfo {
        val normalizedPath = tsProjPath.toAbsolutePath().normalize()
        val tsProjDir = normalizedPath.parent ?: normalizedPath
        val document = parseXmlDocument(xmlContent)
        val root = document.documentElement

        val tcVersion = getAttributeIgnoreCase(root, "TcVersion")?.trim()?.takeIf { it.isNotEmpty() }
        val fallbackName = stripExtensionIgnoreCase(normalizedPath.fileName?.toString().orEmpty(), TSPROJ_EXT)
            .ifBlank { "TwinCATProject" }

        val topProjectElements = directChildElements(root, "Project")
        val tsProjName = topProjectElements
            .firstNotNullOfOrNull { getAttributeIgnoreCase(it, "Name")?.trim()?.takeIf { n -> n.isNotEmpty() } }
            ?: fallbackName

        val plcRefs = mutableListOf<TcTsProjPlcRef>()
        val seenPaths = mutableSetOf<String>()

        for (projectElement in topProjectElements) {
            for (plcElement in directChildElements(projectElement, "Plc")) {
                for (plcProjElement in directChildElements(plcElement, "Project")) {
                    val rawPrjFilePath = getAttributeIgnoreCase(plcProjElement, "PrjFilePath")?.trim().orEmpty()
                    if (rawPrjFilePath.isEmpty() || !rawPrjFilePath.endsWith(PLCPROJ_EXT, ignoreCase = true)) {
                        continue
                    }

                    val normalizedRel = normalizeRelativePath(rawPrjFilePath)
                    if (normalizedRel.isEmpty() || !seenPaths.add(normalizedRel.lowercase())) continue

                    val absPath = resolvePathOrNull(tsProjDir, normalizedRel)
                    val refName = getAttributeIgnoreCase(plcProjElement, "Name")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: stripExtensionIgnoreCase(normalizedRel.substringAfterLast('/'), PLCPROJ_EXT)

                    plcRefs.add(
                        TcTsProjPlcRef(
                            name = refName,
                            relativePlcProjPath = normalizedRel,
                            absolutePlcProjPath = absPath,
                        ),
                    )
                }
            }
        }

        return TcTsProjInfo(
            name = tsProjName,
            tsProjPath = normalizedPath,
            tcVersion = tcVersion,
            plcProjects = plcRefs,
        )
    }

    /**
     * Parses a Visual Studio / TwinCAT `.sln` file from disk.
     */
    fun parseSolution(slnPath: Path): TcSolutionInfo {
        val normalizedPath = slnPath.toAbsolutePath().normalize()
        val (_, content) = readUtf8PreservingBom(normalizedPath)
        return parseSolutionContent(content, normalizedPath)
    }

    /**
     * Parses Visual Studio / TwinCAT `.sln` text content anchored at [slnPath].
     */
    fun parseSolutionContent(content: String, slnPath: Path): TcSolutionInfo {
        val normalizedPath = slnPath.toAbsolutePath().normalize()
        val slnDir = normalizedPath.parent ?: normalizedPath
        val solutionName = stripExtensionIgnoreCase(normalizedPath.fileName?.toString().orEmpty(), SLN_EXT)
            .ifBlank { "Solution" }

        val entries = mutableListOf<TcSolutionProjectEntry>()
        val tsProjPaths = mutableListOf<Path>()
        val plcProjPaths = mutableListOf<Path>()
        val seenTs = mutableSetOf<String>()
        val seenPlc = mutableSetOf<String>()

        for (line in content.lineSequence()) {
            val match = SLN_PROJECT_REGEX.find(line) ?: continue
            val typeGuid = match.groupValues[1]
            if (typeGuid.equals(SOLUTION_FOLDER_TYPE_GUID, ignoreCase = true)) continue

            val projName = match.groupValues[2].trim()
            val rawRelPath = match.groupValues[3].trim()
            val projGuid = match.groupValues[4].trim()
            if (rawRelPath.isEmpty()) continue

            val normalizedRel = normalizeRelativePath(rawRelPath)
            val resolved = resolvePathOrNull(slnDir, normalizedRel)
            entries.add(
                TcSolutionProjectEntry(
                    name = projName,
                    relativePath = normalizedRel,
                    absolutePath = resolved,
                    projectGuid = projGuid,
                ),
            )

            if (resolved != null) {
                when {
                    normalizedRel.endsWith(TSPROJ_EXT, ignoreCase = true) -> {
                        if (seenTs.add(resolved.toString().lowercase())) {
                            tsProjPaths.add(resolved)
                        }
                    }

                    normalizedRel.endsWith(PLCPROJ_EXT, ignoreCase = true) -> {
                        if (seenPlc.add(resolved.toString().lowercase())) {
                            plcProjPaths.add(resolved)
                        }
                    }
                }
            }
        }

        return TcSolutionInfo(
            name = solutionName,
            solutionPath = normalizedPath,
            tsProjPaths = tsProjPaths,
            plcProjPaths = plcProjPaths,
            projects = entries,
        )
    }

    /**
     * Searches up to [maxLevelsUp] directory levels above [plcProjPath] for an enclosing `.tsproj` file.
     * Prefers a `.tsproj` that explicitly references [plcProjPath]; otherwise falls back to the closest `.tsproj`.
     */
    fun findParentTsProj(
        plcProjPath: Path,
        maxLevelsUp: Int = DEFAULT_MAX_PARENT_LEVELS,
    ): Path? {
        val normalizedPlcProj = plcProjPath.toAbsolutePath().normalize()
        val maxLevels = maxLevelsUp.coerceAtLeast(0)
        var currentDir: Path? = normalizedPlcProj.parent
        var level = 0
        var fallback: Path? = null

        while (currentDir != null && level <= maxLevels) {
            val candidates = listFilesWithExtension(currentDir, TSPROJ_EXT)
            for (candidate in candidates) {
                if (fallback == null) {
                    fallback = candidate
                }
                val parsed = runCatching { parseTsProj(candidate) }.getOrNull() ?: continue
                if (parsed.plcProjects.any { ref ->
                        ref.absolutePlcProjPath != null && samePath(ref.absolutePlcProjPath, normalizedPlcProj)
                    }
                ) {
                    return candidate
                }
            }
            currentDir = currentDir.parent
            level++
        }

        return fallback
    }

    /**
     * Searches up to [maxLevelsUp] directory levels above [plcProjPath] for an enclosing `.sln` file.
     * Prefers a `.sln` that explicitly references [tsProjPath] or [plcProjPath]; otherwise falls back to the closest `.sln`.
     */
    fun findParentSolution(
        plcProjPath: Path,
        tsProjPath: Path? = null,
        maxLevelsUp: Int = DEFAULT_MAX_PARENT_LEVELS,
    ): Path? {
        val normalizedPlcProj = plcProjPath.toAbsolutePath().normalize()
        val normalizedTsProj = tsProjPath?.toAbsolutePath()?.normalize()
        val maxLevels = maxLevelsUp.coerceAtLeast(0)
        var currentDir: Path? = normalizedPlcProj.parent
        var level = 0
        var fallback: Path? = null

        while (currentDir != null && level <= maxLevels) {
            val candidates = listFilesWithExtension(currentDir, SLN_EXT)
            for (candidate in candidates) {
                if (fallback == null) {
                    fallback = candidate
                }
                val parsed = runCatching { parseSolution(candidate) }.getOrNull() ?: continue
                val matchesTsProj = normalizedTsProj != null &&
                    parsed.tsProjPaths.any { samePath(it, normalizedTsProj) }
                val matchesPlcProj = parsed.plcProjPaths.any { samePath(it, normalizedPlcProj) }
                if (matchesTsProj || matchesPlcProj) {
                    return candidate
                }
            }
            currentDir = currentDir.parent
            level++
        }

        return fallback
    }

    /**
     * Adds a `<Compile Include="...\File.TcPOU"><SubType>Code</SubType></Compile>` entry (plus any missing
     * ancestor `<Folder Include="..." />` entries) into [plcProjPath] while preserving existing XML formatting,
     * indentation, line endings, and UTF-8 BOM.
     *
     * Idempotent and case-insensitive: returns `false` without modifying the file if a matching `<Compile>`
     * entry is already present (or if [plcProjPath] / [relativeFilePath] is invalid).
     */
    fun addCompileInclude(plcProjPath: Path, relativeFilePath: String): Boolean {
        val normalizedPlcProj = plcProjPath.toAbsolutePath().normalize()
        if (!Files.isRegularFile(normalizedPlcProj)) return false

        val normalizedRel = normalizeRelativePath(relativeFilePath)
        if (normalizedRel.isEmpty()) return false

        val (hasBom, originalXml) = readUtf8PreservingBom(normalizedPlcProj)
        val document = parseXmlDocument(originalXml)
        val rootElement = document.documentElement

        val existingCompiles = mutableSetOf<String>()
        val existingFolders = mutableSetOf<String>()
        for (itemGroup in directChildElements(rootElement, "ItemGroup")) {
            for (child in directChildElements(itemGroup)) {
                when {
                    child.localTagName().equals("Compile", ignoreCase = true) -> {
                        val inc = getAttributeIgnoreCase(child, "Include")?.trim().orEmpty()
                        val norm = normalizeRelativePath(inc)
                        if (norm.isNotEmpty()) existingCompiles.add(norm.lowercase())
                    }

                    child.localTagName().equals("Folder", ignoreCase = true) -> {
                        val inc = getAttributeIgnoreCase(child, "Include")?.trim().orEmpty()
                        val norm = normalizeFolderPath(inc)
                        if (norm.isNotEmpty()) existingFolders.add(norm.lowercase())
                    }
                }
            }
        }

        if (normalizedRel.lowercase() in existingCompiles) {
            return false
        }

        val lineEnding = detectLineEnding(originalXml)
        val msbuildInclude = toMsBuildPath(normalizedRel)
        var updatedXml = insertCompileElement(originalXml, msbuildInclude, lineEnding) ?: return false

        val missingFolders = ancestorFolders(normalizedRel)
            .filter { it.lowercase() !in existingFolders }
            .map { toMsBuildPath(it) }

        if (missingFolders.isNotEmpty()) {
            updatedXml = insertFolderElements(updatedXml, missingFolders, lineEnding) ?: return false
        }

        writeUtf8PreservingBom(normalizedPlcProj, updatedXml, hasBom)
        return true
    }

    /**
     * Removes all `<Compile Include="..." />` or `<Compile Include="...">...</Compile>` entries matching
     * [relativeFilePath] (case-insensitively and separator-insensitively) from [plcProjPath] while preserving
     * surrounding XML formatting, line endings, and UTF-8 BOM.
     *
     * Returns `true` if at least one entry was removed, or `false` if no matching entry was found.
     */
    fun removeCompileInclude(plcProjPath: Path, relativeFilePath: String): Boolean {
        val normalizedPlcProj = plcProjPath.toAbsolutePath().normalize()
        if (!Files.isRegularFile(normalizedPlcProj)) return false

        val targetNormalized = normalizeRelativePath(relativeFilePath)
        if (targetNormalized.isEmpty()) return false

        val (hasBom, originalXml) = readUtf8PreservingBom(normalizedPlcProj)
        val commentRanges = findCommentRanges(originalXml)
        val removalRanges = mutableListOf<IntRange>()

        for (openMatch in COMPILE_OPEN_REGEX.findAll(originalXml)) {
            val openStart = openMatch.range.first
            if (isInsideComment(openStart, commentRanges)) continue

            val rawAttrs = openMatch.groupValues[1]
            val isSelfClosing = rawAttrs.trimEnd().endsWith("/")
            val attrsForParse = if (isSelfClosing) rawAttrs.trimEnd().removeSuffix("/") else rawAttrs

            val includeAttr = extractIncludeAttribute(attrsForParse) ?: continue
            if (!normalizeRelativePath(includeAttr).equals(targetNormalized, ignoreCase = true)) continue

            val elementEnd = if (isSelfClosing) {
                openMatch.range.last + 1
            } else {
                val closeMatch = findNextOutsideComments(
                    COMPILE_CLOSE_REGEX,
                    originalXml,
                    openMatch.range.last + 1,
                    commentRanges,
                ) ?: continue
                closeMatch.range.last + 1
            }

            removalRanges.add(expandRemovalToWholeLines(originalXml, openStart, elementEnd))
        }

        if (removalRanges.isEmpty()) return false

        var updatedXml = originalXml
        for (range in removalRanges.sortedByDescending { it.first }) {
            updatedXml = updatedXml.removeRange(range)
        }

        writeUtf8PreservingBom(normalizedPlcProj, updatedXml, hasBom)
        return true
    }

    // -------------------------------------------------------------------------
    // Path & XML Normalization Helpers
    // -------------------------------------------------------------------------

    internal fun normalizeRelativePath(raw: String): String {
        var result = raw.trim().replace('\\', '/')
        while (result.contains("//")) {
            result = result.replace("//", "/")
        }
        while (result.startsWith("./")) {
            result = result.removePrefix("./")
        }
        result = result.trimStart('/')
        return result
    }

    internal fun normalizeFolderPath(raw: String): String =
        normalizeRelativePath(raw).trimEnd('/')

    internal fun toMsBuildPath(normalizedPath: String): String =
        normalizeRelativePath(normalizedPath).replace('/', '\\')

    internal fun extractFolderPath(normalizedRelativePath: String): String {
        val lastSlash = normalizedRelativePath.lastIndexOf('/')
        return if (lastSlash <= 0) "" else normalizedRelativePath.substring(0, lastSlash)
    }

    internal fun ancestorFolders(normalizedRelativePath: String): List<String> {
        val folderPath = extractFolderPath(normalizedRelativePath)
        if (folderPath.isEmpty()) return emptyList()

        val segments = folderPath.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (segments.isEmpty()) return emptyList()

        val result = ArrayList<String>(segments.size)
        val builder = StringBuilder()
        for (segment in segments) {
            if (builder.isNotEmpty()) builder.append('/')
            builder.append(segment)
            result.add(builder.toString())
        }
        return result
    }

    internal fun samePath(a: Path, b: Path): Boolean {
        val normA = a.toAbsolutePath().normalize()
        val normB = b.toAbsolutePath().normalize()
        if (normA == normB) return true
        return isWindowsOs() && normA.toString().equals(normB.toString(), ignoreCase = true)
    }

    internal fun isWindowsOs(): Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun resolveAbsolutePath(baseDir: Path, normalizedRelativePath: String): String? =
        resolvePathOrNull(baseDir, normalizedRelativePath)?.toString()

    private fun resolvePathOrNull(baseDir: Path, normalizedRelativePath: String): Path? =
        try {
            baseDir.resolve(normalizedRelativePath).normalize().toAbsolutePath()
        } catch (_: InvalidPathException) {
            null
        }

    private fun stripExtensionIgnoreCase(fileName: String, extension: String): String =
        if (fileName.endsWith(extension, ignoreCase = true)) {
            fileName.substring(0, fileName.length - extension.length)
        } else {
            fileName
        }

    private fun listFilesWithExtension(dir: Path, extension: String): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return runCatching {
            Files.list(dir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) }
                    .filter { it.fileName?.toString()?.endsWith(extension, ignoreCase = true) == true }
                    .map { it.toAbsolutePath().normalize() }
                    .toList()
                    .sortedBy { it.fileName?.toString().orEmpty().lowercase() }
            }
        }.getOrDefault(emptyList())
    }

    // -------------------------------------------------------------------------
    // DOM Parsing Helpers
    // -------------------------------------------------------------------------

    private fun parseXmlDocument(xmlContent: String): Document {
        val cleanXml = xmlContent.removePrefix("\uFEFF")
        val builder = createSecureDocumentBuilderFactory().newDocumentBuilder()
        return builder.parse(InputSource(StringReader(cleanXml)))
    }

    private fun createSecureDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }

    private fun extractProjectName(rootElement: Element): String? {
        for (propGroup in directChildElements(rootElement, "PropertyGroup")) {
            for (nameElem in directChildElements(propGroup, "Name")) {
                val text = nameElem.textContent?.trim()
                if (!text.isNullOrEmpty()) return text
            }
        }
        return null
    }

    private fun directChildElements(parent: Element, expectedLocalName: String? = null): List<Element> {
        val result = mutableListOf<Element>()
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                val element = node as Element
                if (expectedLocalName == null || element.localTagName().equals(expectedLocalName, ignoreCase = true)) {
                    result.add(element)
                }
            }
        }
        return result
    }

    private fun getAttributeIgnoreCase(element: Element, attrName: String): String? {
        if (element.hasAttribute(attrName)) {
            return element.getAttribute(attrName)
        }
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            if (attr.nodeName.equals(attrName, ignoreCase = true)) {
                return attr.nodeValue
            }
        }
        return null
    }

    private fun Element.localTagName(): String = tagName.substringAfter(':')

    // -------------------------------------------------------------------------
    // Format-Preserving XML Editing Helpers
    // -------------------------------------------------------------------------

    private data class XmlBlock(
        val openStart: Int,
        val openEnd: Int,
        val closeStart: Int,
    )

    private fun insertCompileElement(xml: String, msbuildInclude: String, lineEnding: String): String? {
        val commentRanges = findCommentRanges(xml)
        val itemGroups = findItemGroupBlocks(xml, commentRanges)
        val escapedInclude = escapeXmlAttribute(msbuildInclude)

        val compileGroup = itemGroups.firstOrNull { block ->
            findFirstInBlock(COMPILE_OPEN_REGEX, xml, block, commentRanges) != null
        }

        if (compileGroup != null) {
            val groupIndent = leadingIndentAt(xml, compileGroup.openStart)
                ?: leadingIndentAt(xml, compileGroup.closeStart)
                ?: "  "
            val firstCompile = findFirstInBlock(COMPILE_OPEN_REGEX, xml, compileGroup, commentRanges)
            val fallbackIndentUnit = if (groupIndent.contains('\t')) "\t" else "  "
            val elementIndent = firstCompile?.let { leadingIndentAt(xml, it.range.first) }
                ?: (groupIndent + fallbackIndentUnit)
            val indentUnit = elementIndent.removePrefix(groupIndent).ifEmpty { fallbackIndentUnit }
            val firstSubType = findFirstInBlock(SUBTYPE_OPEN_REGEX, xml, compileGroup, commentRanges)
            val childIndent = firstSubType?.let { leadingIndentAt(xml, it.range.first) }
                ?: (elementIndent + indentUnit)

            val snippet = buildString {
                append(elementIndent).append("<Compile Include=\"").append(escapedInclude).append("\">").append(lineEnding)
                append(childIndent).append("<SubType>Code</SubType>").append(lineEnding)
                append(elementIndent).append("</Compile>").append(lineEnding)
            }
            return insertBeforeTag(xml, compileGroup.closeStart, snippet, groupIndent, lineEnding)
        }

        val projectClose = findLastOutsideComments(PROJECT_CLOSE_REGEX, xml, commentRanges) ?: return null
        val groupIndent = detectTopLevelGroupIndent(xml, commentRanges)
        val indentUnit = if (groupIndent.contains('\t')) "\t" else "  "
        val elementIndent = groupIndent + indentUnit
        val childIndent = elementIndent + indentUnit

        val newGroupSnippet = buildString {
            append(groupIndent).append("<ItemGroup>").append(lineEnding)
            append(elementIndent).append("<Compile Include=\"").append(escapedInclude).append("\">").append(lineEnding)
            append(childIndent).append("<SubType>Code</SubType>").append(lineEnding)
            append(elementIndent).append("</Compile>").append(lineEnding)
            append(groupIndent).append("</ItemGroup>").append(lineEnding)
        }
        return insertBeforeTag(xml, projectClose.range.first, newGroupSnippet, "", lineEnding)
    }

    private fun insertFolderElements(xml: String, msbuildFolders: List<String>, lineEnding: String): String? {
        val commentRanges = findCommentRanges(xml)
        val itemGroups = findItemGroupBlocks(xml, commentRanges)

        val folderGroup = itemGroups.firstOrNull { block ->
            findFirstInBlock(FOLDER_TAG_REGEX, xml, block, commentRanges) != null
        }

        if (folderGroup != null) {
            val groupIndent = leadingIndentAt(xml, folderGroup.openStart)
                ?: leadingIndentAt(xml, folderGroup.closeStart)
                ?: "  "
            val firstFolder = findFirstInBlock(FOLDER_TAG_REGEX, xml, folderGroup, commentRanges)
            val fallbackIndentUnit = if (groupIndent.contains('\t')) "\t" else "  "
            val elementIndent = firstFolder?.let { leadingIndentAt(xml, it.range.first) }
                ?: (groupIndent + fallbackIndentUnit)
            val selfCloseSuffix = when {
                firstFolder == null -> " />"
                firstFolder.value.endsWith(" />") -> " />"
                firstFolder.value.endsWith("/>") -> "/>"
                else -> " />"
            }

            val snippet = buildString {
                for (folder in msbuildFolders) {
                    append(elementIndent)
                        .append("<Folder Include=\"")
                        .append(escapeXmlAttribute(folder))
                        .append("\"")
                        .append(selfCloseSuffix)
                        .append(lineEnding)
                }
            }
            return insertBeforeTag(xml, folderGroup.closeStart, snippet, groupIndent, lineEnding)
        }

        val projectClose = findLastOutsideComments(PROJECT_CLOSE_REGEX, xml, commentRanges) ?: return null
        val groupIndent = detectTopLevelGroupIndent(xml, commentRanges)
        val indentUnit = if (groupIndent.contains('\t')) "\t" else "  "
        val elementIndent = groupIndent + indentUnit

        val newGroupSnippet = buildString {
            append(groupIndent).append("<ItemGroup>").append(lineEnding)
            for (folder in msbuildFolders) {
                append(elementIndent)
                    .append("<Folder Include=\"")
                    .append(escapeXmlAttribute(folder))
                    .append("\" />")
                    .append(lineEnding)
            }
            append(groupIndent).append("</ItemGroup>").append(lineEnding)
        }
        return insertBeforeTag(xml, projectClose.range.first, newGroupSnippet, "", lineEnding)
    }

    private fun insertBeforeTag(
        xml: String,
        tagStart: Int,
        snippetEndingWithNewline: String,
        closingTagIndent: String,
        lineEnding: String,
    ): String {
        var lineStart = tagStart
        while (lineStart > 0 && (xml[lineStart - 1] == ' ' || xml[lineStart - 1] == '\t')) {
            lineStart--
        }
        val tagIsOnOwnLine = lineStart == 0 || xml[lineStart - 1] == '\n' || xml[lineStart - 1] == '\r'
        return if (tagIsOnOwnLine) {
            xml.substring(0, lineStart) + snippetEndingWithNewline + xml.substring(lineStart)
        } else {
            xml.substring(0, tagStart) + lineEnding + snippetEndingWithNewline + closingTagIndent + xml.substring(tagStart)
        }
    }

    private fun detectTopLevelGroupIndent(xml: String, commentRanges: List<IntRange>): String {
        val existingGroup = findNextOutsideComments(ITEM_GROUP_OPEN_REGEX, xml, 0, commentRanges)
            ?: findNextOutsideComments(PROPERTY_GROUP_OPEN_REGEX, xml, 0, commentRanges)
        return existingGroup?.let { leadingIndentAt(xml, it.range.first) } ?: "  "
    }

    private fun findItemGroupBlocks(xml: String, commentRanges: List<IntRange>): List<XmlBlock> {
        val blocks = mutableListOf<XmlBlock>()
        var searchFrom = 0
        while (searchFrom < xml.length) {
            val openMatch = findNextOutsideComments(ITEM_GROUP_OPEN_REGEX, xml, searchFrom, commentRanges) ?: break
            if (openMatch.value.endsWith("/>")) {
                searchFrom = openMatch.range.last + 1
                continue
            }
            val openEnd = openMatch.range.last + 1
            val closeMatch = findNextOutsideComments(ITEM_GROUP_CLOSE_REGEX, xml, openEnd, commentRanges) ?: break
            blocks.add(
                XmlBlock(
                    openStart = openMatch.range.first,
                    openEnd = openEnd,
                    closeStart = closeMatch.range.first,
                ),
            )
            searchFrom = closeMatch.range.last + 1
        }
        return blocks
    }

    private fun findFirstInBlock(
        regex: Regex,
        xml: String,
        block: XmlBlock,
        commentRanges: List<IntRange>,
    ): MatchResult? {
        var idx = block.openEnd
        while (idx < block.closeStart) {
            val match = regex.find(xml, idx) ?: return null
            if (match.range.first >= block.closeStart) return null
            if (!isInsideComment(match.range.first, commentRanges)) {
                return match
            }
            idx = match.range.last + 1
        }
        return null
    }

    private fun findNextOutsideComments(
        regex: Regex,
        xml: String,
        startIndex: Int,
        commentRanges: List<IntRange>,
    ): MatchResult? {
        var idx = startIndex
        while (idx < xml.length) {
            val match = regex.find(xml, idx) ?: return null
            if (!isInsideComment(match.range.first, commentRanges)) {
                return match
            }
            idx = match.range.last + 1
        }
        return null
    }

    private fun findLastOutsideComments(
        regex: Regex,
        xml: String,
        commentRanges: List<IntRange>,
    ): MatchResult? =
        regex.findAll(xml).lastOrNull { !isInsideComment(it.range.first, commentRanges) }

    private fun findCommentRanges(xml: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var index = 0
        while (index < xml.length) {
            val start = xml.indexOf("<!--", index)
            if (start < 0) break
            val end = xml.indexOf("-->", start + 4)
            if (end < 0) {
                ranges.add(start until xml.length)
                break
            }
            ranges.add(start..(end + 2))
            index = end + 3
        }
        return ranges
    }

    private fun isInsideComment(index: Int, commentRanges: List<IntRange>): Boolean =
        commentRanges.any { index in it }

    private fun leadingIndentAt(xml: String, index: Int): String? {
        var pos = index
        while (pos > 0 && (xml[pos - 1] == ' ' || xml[pos - 1] == '\t')) {
            pos--
        }
        val atLineStart = pos == 0 || xml[pos - 1] == '\n' || xml[pos - 1] == '\r'
        return if (atLineStart) xml.substring(pos, index) else null
    }

    private fun expandRemovalToWholeLines(xml: String, start: Int, end: Int): IntRange {
        var lineStart = start
        while (lineStart > 0 && (xml[lineStart - 1] == ' ' || xml[lineStart - 1] == '\t')) {
            lineStart--
        }
        val atStartOfLine = lineStart == 0 || xml[lineStart - 1] == '\n' || xml[lineStart - 1] == '\r'

        var lineEnd = end
        while (lineEnd < xml.length && (xml[lineEnd] == ' ' || xml[lineEnd] == '\t')) {
            lineEnd++
        }
        val trailingNewlineLen = when {
            lineEnd + 1 < xml.length && xml[lineEnd] == '\r' && xml[lineEnd + 1] == '\n' -> 2
            lineEnd < xml.length && (xml[lineEnd] == '\n' || xml[lineEnd] == '\r') -> 1
            else -> 0
        }
        val atEndOfLine = trailingNewlineLen > 0 || lineEnd == xml.length

        return if (atStartOfLine && atEndOfLine) {
            lineStart until (lineEnd + trailingNewlineLen)
        } else {
            start until end
        }
    }

    private fun extractIncludeAttribute(attributesText: String): String? {
        val match = INCLUDE_ATTR_REGEX.find(attributesText) ?: return null
        val raw = match.groups[1]?.value ?: match.groups[2]?.value ?: return null
        return unescapeXmlAttribute(raw)
    }

    private fun escapeXmlAttribute(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun unescapeXmlAttribute(value: String): String =
        value
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    private fun detectLineEnding(text: String): String =
        when {
            text.contains("\r\n") -> "\r\n"
            text.contains("\n") -> "\n"
            else -> "\r\n"
        }

    private fun readUtf8PreservingBom(path: Path): Pair<Boolean, String> {
        val bytes = Files.readAllBytes(path)
        val hasBom = bytes.size >= 3 &&
            bytes[0] == UTF8_BOM[0] &&
            bytes[1] == UTF8_BOM[1] &&
            bytes[2] == UTF8_BOM[2]
        val content = if (hasBom) {
            String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        } else {
            String(bytes, StandardCharsets.UTF_8)
        }
        return hasBom to content
    }

    private fun writeUtf8PreservingBom(path: Path, content: String, hasBom: Boolean) {
        val bodyBytes = content.toByteArray(StandardCharsets.UTF_8)
        val finalBytes = if (hasBom) UTF8_BOM + bodyBytes else bodyBytes
        Files.write(path, finalBytes)
    }
}
