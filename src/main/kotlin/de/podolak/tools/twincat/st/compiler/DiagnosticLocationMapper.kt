package de.podolak.tools.twincat.st.compiler

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import de.podolak.tools.twincat.st.model.StLocation
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParseException
import de.podolak.tools.twincat.st.xml.TcXmlParser
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Resolved 1-based Structured Text editor location for a normalized [CompilerDiagnostic].
 */
data class MappedDiagnosticLocation(
    val diagnostic: CompilerDiagnostic,
    val filePath: Path?,
    val stLine: Int,
    val stColumn: Int,
    val section: XmlSectionKind?,
    val memberName: String?,
    val mappedViaSourceMap: Boolean,
)

/**
 * Convenience wrapper combining a [MappedDiagnosticLocation] with an optionally resolved IntelliJ [VirtualFile].
 */
data class MappedDiagnosticVirtualLocation(
    val mapped: MappedDiagnosticLocation,
    val virtualFile: VirtualFile?,
)

/**
 * Maps TwinCAT PLC [CompilerDiagnostic] locations (XML-local section line/column and object/member names)
 * onto exact 1-based projected Structured Text editor coordinates via [StXmlSourceMap].
 *
 * Supports:
 * - File path resolution from absolute paths, project-relative paths, or TwinCAT logical `objectName`
 *   (case-insensitive) via [TcPlcProjectInfo], explicit [knownFiles], or [projectDir].
 * - Reuse of live in-memory [StXmlSourceMap] instances from open editors via [sourceMapProvider],
 *   with automatic per-call cached disk parsing fallback (`TcXmlParser.parseFile` + `TcStProjector.project`).
 * - Smart [XmlSectionKind] inference and member disambiguation when diagnostics omit or generalize the section.
 * - Safe clamping of out-of-range compiler lines (`0`, `EOF+1`) and passthrough for standalone `.st` or missing files.
 */
class DiagnosticLocationMapper(
    private val projectInfo: TcPlcProjectInfo? = null,
    private val projectDir: Path? = null,
    private val knownFiles: Collection<Path> = emptyList(),
    private val sourceMapProvider: ((Path) -> StXmlSourceMap?)? = null,
    private val fallbackToDisk: Boolean = true,
) {

    /**
     * Resolves the filesystem [Path] for [diagnostic] using [projectInfo], [projectDir], and [knownFiles].
     */
    fun resolvePath(
        diagnostic: CompilerDiagnostic,
        projectInfo: TcPlcProjectInfo? = this.projectInfo,
        projectDir: Path? = this.projectDir,
        knownFiles: Collection<Path> = this.knownFiles,
    ): Path? {
        val context = ResolutionContext(
            projectInfo = projectInfo,
            projectDir = projectDir,
            knownFiles = knownFiles,
            sourceMapProvider = null,
            fallbackToDisk = false,
        )
        val normalizedTarget = normalizeDiagnosticTarget(diagnostic, context)
        return resolveDiagnosticPath(diagnostic, normalizedTarget.objectName, context)
    }

    /**
     * Maps a single [CompilerDiagnostic] to its projected 1-based Structured Text coordinates.
     */
    fun map(
        diagnostic: CompilerDiagnostic,
        projectInfo: TcPlcProjectInfo? = this.projectInfo,
        projectDir: Path? = this.projectDir,
        knownFiles: Collection<Path> = this.knownFiles,
        sourceMapProvider: ((Path) -> StXmlSourceMap?)? = this.sourceMapProvider,
    ): MappedDiagnosticLocation {
        val context = ResolutionContext(
            projectInfo = projectInfo,
            projectDir = projectDir,
            knownFiles = knownFiles,
            sourceMapProvider = sourceMapProvider,
            fallbackToDisk = fallbackToDisk,
        )
        return mapInContext(diagnostic, context)
    }

    /**
     * Maps a batch of [CompilerDiagnostic] instances, sharing an in-memory [StXmlSourceMap] and
     * directory scan cache for the duration of this call.
     */
    fun mapAll(
        diagnostics: List<CompilerDiagnostic>,
        projectInfo: TcPlcProjectInfo? = this.projectInfo,
        projectDir: Path? = this.projectDir,
        knownFiles: Collection<Path> = this.knownFiles,
        sourceMapProvider: ((Path) -> StXmlSourceMap?)? = this.sourceMapProvider,
    ): List<MappedDiagnosticLocation> {
        if (diagnostics.isEmpty()) return emptyList()
        val context = ResolutionContext(
            projectInfo = projectInfo,
            projectDir = projectDir,
            knownFiles = knownFiles,
            sourceMapProvider = sourceMapProvider,
            fallbackToDisk = fallbackToDisk,
        )
        return diagnostics.map { mapInContext(it, context) }
    }

    /**
     * Maps a single [CompilerDiagnostic] and resolves an IntelliJ [VirtualFile] via [virtualFileResolver]
     * (defaulting to [LocalFileSystem.findFileByNioFile] when running inside the IntelliJ Platform).
     */
    fun mapWithVirtualFile(
        diagnostic: CompilerDiagnostic,
        projectInfo: TcPlcProjectInfo? = this.projectInfo,
        projectDir: Path? = this.projectDir,
        knownFiles: Collection<Path> = this.knownFiles,
        sourceMapProvider: ((Path) -> StXmlSourceMap?)? = this.sourceMapProvider,
        virtualFileResolver: (Path) -> VirtualFile? = defaultVirtualFileResolver,
    ): MappedDiagnosticVirtualLocation {
        val mapped = map(
            diagnostic = diagnostic,
            projectInfo = projectInfo,
            projectDir = projectDir,
            knownFiles = knownFiles,
            sourceMapProvider = sourceMapProvider,
        )
        val virtualFile = mapped.filePath?.let(virtualFileResolver)
        return MappedDiagnosticVirtualLocation(mapped = mapped, virtualFile = virtualFile)
    }

    /**
     * Maps a batch of [CompilerDiagnostic] instances and resolves each entry's IntelliJ [VirtualFile].
     */
    fun mapAllWithVirtualFiles(
        diagnostics: List<CompilerDiagnostic>,
        projectInfo: TcPlcProjectInfo? = this.projectInfo,
        projectDir: Path? = this.projectDir,
        knownFiles: Collection<Path> = this.knownFiles,
        sourceMapProvider: ((Path) -> StXmlSourceMap?)? = this.sourceMapProvider,
        virtualFileResolver: (Path) -> VirtualFile? = defaultVirtualFileResolver,
    ): List<MappedDiagnosticVirtualLocation> {
        val mappedList = mapAll(
            diagnostics = diagnostics,
            projectInfo = projectInfo,
            projectDir = projectDir,
            knownFiles = knownFiles,
            sourceMapProvider = sourceMapProvider,
        )
        return mappedList.map { mapped ->
            MappedDiagnosticVirtualLocation(
                mapped = mapped,
                virtualFile = mapped.filePath?.let(virtualFileResolver),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Core Mapping Logic
    // -------------------------------------------------------------------------

    private data class NormalizedTarget(
        val objectName: String?,
        val memberName: String?,
        val accessorHint: CompilerOutputParser.AccessorHint?,
    )

    private fun mapInContext(
        diagnostic: CompilerDiagnostic,
        context: ResolutionContext,
    ): MappedDiagnosticLocation {
        val target = normalizeDiagnosticTarget(diagnostic, context)
        val resolvedPath = resolveDiagnosticPath(diagnostic, target.objectName, context)

        val rawLine = diagnostic.line ?: 1
        val safeColumn = (diagnostic.column ?: 1).coerceAtLeast(1)

        if (resolvedPath == null) {
            return MappedDiagnosticLocation(
                diagnostic = diagnostic,
                filePath = null,
                stLine = rawLine.coerceAtLeast(1),
                stColumn = safeColumn,
                section = diagnostic.section,
                memberName = target.memberName,
                mappedViaSourceMap = false,
            )
        }

        val fileName = resolvedPath.fileName?.toString().orEmpty()
        val fileKind = TcFileKind.fromFileName(fileName)

        // Plain files and diagnostics already using projected ST coordinates need no section offset.
        if (fileKind == null || diagnostic.isProjectedLine) {
            return MappedDiagnosticLocation(
                diagnostic = diagnostic,
                filePath = resolvedPath,
                stLine = rawLine.coerceAtLeast(1),
                stColumn = safeColumn,
                section = diagnostic.section,
                memberName = target.memberName,
                mappedViaSourceMap = false,
            )
        }

        val sourceMap = context.getSourceMap(resolvedPath)
        if (sourceMap == null) {
            val fallbackSection = inferFallbackSectionWithoutSourceMap(
                fileKind = fileKind,
                requestedSection = diagnostic.section,
                memberName = target.memberName,
                accessorHint = target.accessorHint,
            )
            return MappedDiagnosticLocation(
                diagnostic = diagnostic,
                filePath = resolvedPath,
                stLine = rawLine.coerceAtLeast(1),
                stColumn = safeColumn,
                section = fallbackSection,
                memberName = target.memberName,
                mappedViaSourceMap = false,
            )
        }

        val mappedSectionAndLocation = mapViaSourceMap(
            sourceMap = sourceMap,
            fileKind = fileKind,
            requestedSection = diagnostic.section,
            memberName = target.memberName,
            accessorHint = target.accessorHint,
            localLine = rawLine,
            column = safeColumn,
        )

        if (mappedSectionAndLocation != null) {
            val (resolvedSection, resolvedMember, stLocation) = mappedSectionAndLocation
            return MappedDiagnosticLocation(
                diagnostic = diagnostic,
                filePath = resolvedPath,
                stLine = stLocation.line,
                stColumn = stLocation.column,
                section = resolvedSection,
                memberName = resolvedMember,
                mappedViaSourceMap = true,
            )
        }

        // Source map existed, but requested member/section was not present (e.g., deleted/unknown member).
        return MappedDiagnosticLocation(
            diagnostic = diagnostic,
            filePath = resolvedPath,
            stLine = rawLine.coerceAtLeast(1),
            stColumn = safeColumn,
            section = diagnostic.section,
            memberName = target.memberName,
            mappedViaSourceMap = false,
        )
    }

    private fun normalizeDiagnosticTarget(
        diagnostic: CompilerDiagnostic,
        context: ResolutionContext,
    ): NormalizedTarget {
        val rawObject = diagnostic.objectName?.trim()?.takeIf { it.isNotEmpty() }
        val rawMember = diagnostic.memberName?.trim()?.takeIf { it.isNotEmpty() }

        // Handle diagnostics where a qualified member such as "FB_Conveyor.Reset" or
        // "FB_Conveyor.TargetSpeed.Get" was stored inside objectName without splitting memberName yet.
        if (rawMember == null && rawObject != null && rawObject.contains('.')) {
            // Preserve multi-dot file stems (e.g., "GVL_Plant.v2" -> "GVL_Plant.v2.TcGVL") if an exact file matches.
            if (context.findByStem(rawObject, diagnostic.section) == null) {
                val split = CompilerOutputParser.splitQualifiedObjectName(rawObject)
                if (split != null && split.memberName != null) {
                    return NormalizedTarget(
                        objectName = split.objectName,
                        memberName = split.memberName,
                        accessorHint = split.accessorHint,
                    )
                }
            }
        }

        // Also handle cases where memberName itself carries an accessor suffix like "TargetSpeed.Get".
        if (rawMember != null && rawMember.contains('.')) {
            val parts = rawMember.split('.')
            if (parts.size == 2) {
                val accessor = CompilerOutputParser.parseAccessorHint(parts[1])
                if (accessor != null && parts[0].isNotBlank()) {
                    return NormalizedTarget(
                        objectName = rawObject,
                        memberName = parts[0],
                        accessorHint = accessor,
                    )
                }
            }
        }

        return NormalizedTarget(
            objectName = rawObject,
            memberName = rawMember,
            accessorHint = null,
        )
    }

    private fun resolveDiagnosticPath(
        diagnostic: CompilerDiagnostic,
        effectiveObjectName: String?,
        context: ResolutionContext,
    ): Path? {
        val rawFilePath = diagnostic.filePath?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }
        var unresolvedFallback: Path? = null

        if (rawFilePath != null) {
            val isAbsolute = isAbsolutePathString(rawFilePath)
            if (isAbsolute) {
                val absPath = parsePathOrNull(rawFilePath)
                if (absPath != null) {
                    if (Files.isRegularFile(absPath)) return absPath
                    context.findMatchingIndexedPath(absPath)?.let { return it }
                    unresolvedFallback = absPath
                }
            } else {
                val normalizedRel = normalizeRelativePath(rawFilePath)
                if (normalizedRel.isNotEmpty()) {
                    context.findByRelativePath(normalizedRel)?.let { return it }
                    context.resolveAgainstRootsIfExisting(normalizedRel)?.let { return it }

                    val baseName = normalizedRel.substringAfterLast('/')
                    if (baseName.isNotEmpty()) {
                        context.findByFileName(baseName)?.let { return it }
                    }

                    // Lazy directory scan fallback if projectDir/rootDir exists on disk
                    context.findInScannedDirByRelativeOrName(normalizedRel, baseName)?.let { return it }

                    unresolvedFallback = context.resolveAgainstPrimaryRoot(normalizedRel)
                        ?: parsePathOrNull(rawFilePath)
                }
            }
        }

        if (!effectiveObjectName.isNullOrBlank()) {
            context.findByStem(effectiveObjectName, diagnostic.section)?.let { return it }
            context.findInScannedDirByStem(effectiveObjectName, diagnostic.section)?.let { return it }
        }

        return unresolvedFallback
    }

    private fun mapViaSourceMap(
        sourceMap: StXmlSourceMap,
        fileKind: TcFileKind,
        requestedSection: XmlSectionKind?,
        memberName: String?,
        accessorHint: CompilerOutputParser.AccessorHint?,
        localLine: Int,
        column: Int,
    ): Triple<XmlSectionKind, String?, StLocation>? {
        return when (fileKind) {
            TcFileKind.DUT -> {
                val loc = sourceMap.toStLocation(XmlSectionKind.DUT_DECLARATION, localLine, null, column)
                    ?: return null
                Triple(XmlSectionKind.DUT_DECLARATION, null, loc)
            }

            TcFileKind.GVL -> {
                val loc = sourceMap.toStLocation(XmlSectionKind.GVL_DECLARATION, localLine, null, column)
                    ?: return null
                Triple(XmlSectionKind.GVL_DECLARATION, null, loc)
            }

            TcFileKind.POU -> {
                if (!memberName.isNullOrBlank()) {
                    val candidates = buildMemberSectionCandidates(requestedSection, accessorHint)
                    for (candidateSection in candidates) {
                        val segment = sourceMap.findSegment(candidateSection, memberName) ?: continue
                        val loc = sourceMap.toStLocation(candidateSection, localLine, memberName, column)
                            ?: continue
                        return Triple(candidateSection, segment.memberName ?: memberName, loc)
                    }
                    null
                } else {
                    val candidates = buildPouSectionCandidates(requestedSection)
                    for (candidateSection in candidates) {
                        val loc = sourceMap.toStLocation(candidateSection, localLine, null, column) ?: continue
                        return Triple(candidateSection, null, loc)
                    }
                    null
                }
            }
        }
    }

    private fun buildPouSectionCandidates(requestedSection: XmlSectionKind?): List<XmlSectionKind> =
        when (requestedSection) {
            XmlSectionKind.POU_DECLARATION -> listOf(
                XmlSectionKind.POU_DECLARATION,
                XmlSectionKind.POU_IMPLEMENTATION,
            )

            XmlSectionKind.POU_IMPLEMENTATION, null -> listOf(
                XmlSectionKind.POU_IMPLEMENTATION,
                XmlSectionKind.POU_DECLARATION,
            )

            else -> listOf(
                requestedSection,
                XmlSectionKind.POU_IMPLEMENTATION,
                XmlSectionKind.POU_DECLARATION,
            )
        }

    private fun buildMemberSectionCandidates(
        requestedSection: XmlSectionKind?,
        accessorHint: CompilerOutputParser.AccessorHint?,
    ): List<XmlSectionKind> {
        val candidates = LinkedHashSet<XmlSectionKind>()

        val isDeclIntent = requestedSection != null && requestedSection in DECLARATION_SECTIONS
        if (requestedSection != null &&
            requestedSection != XmlSectionKind.POU_DECLARATION &&
            requestedSection != XmlSectionKind.POU_IMPLEMENTATION &&
            requestedSection != XmlSectionKind.DUT_DECLARATION &&
            requestedSection != XmlSectionKind.GVL_DECLARATION
        ) {
            candidates.add(requestedSection)
        }

        when (accessorHint) {
            CompilerOutputParser.AccessorHint.GET -> {
                if (isDeclIntent) {
                    candidates.add(XmlSectionKind.PROPERTY_GET_DECLARATION)
                    candidates.add(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION)
                    candidates.add(XmlSectionKind.PROPERTY_DECLARATION)
                } else {
                    candidates.add(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION)
                    candidates.add(XmlSectionKind.PROPERTY_GET_DECLARATION)
                    candidates.add(XmlSectionKind.PROPERTY_DECLARATION)
                }
            }

            CompilerOutputParser.AccessorHint.SET -> {
                if (isDeclIntent) {
                    candidates.add(XmlSectionKind.PROPERTY_SET_DECLARATION)
                    candidates.add(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION)
                    candidates.add(XmlSectionKind.PROPERTY_DECLARATION)
                } else {
                    candidates.add(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION)
                    candidates.add(XmlSectionKind.PROPERTY_SET_DECLARATION)
                    candidates.add(XmlSectionKind.PROPERTY_DECLARATION)
                }
            }

            null -> Unit
        }

        if (isDeclIntent) {
            candidates.addAll(MEMBER_DECL_ORDER)
            candidates.addAll(MEMBER_IMPL_ORDER)
        } else {
            candidates.addAll(MEMBER_IMPL_ORDER)
            candidates.addAll(MEMBER_DECL_ORDER)
        }

        return candidates.toList()
    }

    private fun inferFallbackSectionWithoutSourceMap(
        fileKind: TcFileKind,
        requestedSection: XmlSectionKind?,
        memberName: String?,
        accessorHint: CompilerOutputParser.AccessorHint?,
    ): XmlSectionKind? = when (fileKind) {
        TcFileKind.DUT -> XmlSectionKind.DUT_DECLARATION
        TcFileKind.GVL -> XmlSectionKind.GVL_DECLARATION
        TcFileKind.POU -> when {
            requestedSection != null -> requestedSection
            accessorHint == CompilerOutputParser.AccessorHint.GET -> XmlSectionKind.PROPERTY_GET_IMPLEMENTATION
            accessorHint == CompilerOutputParser.AccessorHint.SET -> XmlSectionKind.PROPERTY_SET_IMPLEMENTATION
            !memberName.isNullOrBlank() -> if (memberName.startsWith("Act_", ignoreCase = true)) {
                XmlSectionKind.ACTION_IMPLEMENTATION
            } else {
                XmlSectionKind.METHOD_IMPLEMENTATION
            }

            else -> XmlSectionKind.POU_IMPLEMENTATION
        }
    }

    // -------------------------------------------------------------------------
    // Per-Call Resolution & Caching Context
    // -------------------------------------------------------------------------

    private class ResolutionContext(
        private val projectInfo: TcPlcProjectInfo?,
        private val projectDir: Path?,
        knownFiles: Collection<Path>,
        private val sourceMapProvider: ((Path) -> StXmlSourceMap?)?,
        private val fallbackToDisk: Boolean,
    ) {
        private data class IndexedEntry(
            val path: Path,
            val normalizedRelPath: String?,
            val fileName: String,
            val stem: String,
            val tcKind: TcFileKind?,
        )

        private val rootDirs: List<Path>
        private val indexedEntries: List<IndexedEntry>
        private val sourceMapCache = HashMap<String, StXmlSourceMap?>()
        private var scannedEntries: List<IndexedEntry>? = null

        init {
            val roots = LinkedHashSet<Path>()
            projectInfo?.rootDir?.takeIf { it.isNotBlank() }?.let(::parsePathOrNull)?.let(roots::add)
            projectInfo?.plcProjPath?.takeIf { it.isNotBlank() }?.let(::parsePathOrNull)?.parent?.let(roots::add)
            projectDir?.let { roots.add(it.toAbsolutePath().normalize()) }
            projectInfo?.tsProjPath?.takeIf { it.isNotBlank() }?.let(::parsePathOrNull)?.parent?.let(roots::add)
            projectInfo?.solutionPath?.takeIf { it.isNotBlank() }?.let(::parsePathOrNull)?.parent?.let(roots::add)
            rootDirs = roots.toList()

            val entries = ArrayList<IndexedEntry>()
            val seen = HashSet<String>()

            val projectRootPath = projectInfo?.rootDir?.takeIf { it.isNotBlank() }?.let(::parsePathOrNull)
            if (projectInfo != null) {
                for (ref in projectInfo.files) {
                    val normRel = normalizeRelativePath(ref.relativePath)
                    val resolved = ref.absolutePath?.takeIf { it.isNotBlank() }?.let(::parsePathOrNull)
                        ?: projectRootPath?.let { safeResolve(it, normRel) }
                        ?: continue
                    if (seen.add(pathCacheKey(resolved))) {
                        entries.add(buildIndexedEntry(resolved, normRel.takeIf { it.isNotEmpty() }))
                    }
                }
            }

            for (known in knownFiles) {
                val normalized = known.toAbsolutePath().normalize()
                if (seen.add(pathCacheKey(normalized))) {
                    val rel = rootDirs.firstNotNullOfOrNull { root ->
                        tryRelativize(root, normalized)
                    }
                    entries.add(buildIndexedEntry(normalized, rel))
                }
            }

            indexedEntries = entries
        }

        fun getSourceMap(path: Path): StXmlSourceMap? {
            sourceMapProvider?.invoke(path)?.let { return it }
            if (!fallbackToDisk) return null

            val key = pathCacheKey(path)
            if (sourceMapCache.containsKey(key)) {
                return sourceMapCache[key]
            }

            val loaded = if (Files.isRegularFile(path)) {
                try {
                    val model = TcXmlParser.parseFile(path)
                    TcStProjector.project(model).sourceMap
                } catch (_: TcXmlParseException) {
                    null
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }

            sourceMapCache[key] = loaded
            return loaded
        }

        fun findMatchingIndexedPath(absPath: Path): Path? {
            val targetKey = pathCacheKey(absPath)
            return indexedEntries.firstOrNull { pathCacheKey(it.path) == targetKey }?.path
        }

        fun findByRelativePath(normalizedRel: String): Path? {
            // Exact relativePath match in TcPlcProjectInfo / knownFiles
            indexedEntries.firstOrNull { entry ->
                entry.normalizedRelPath != null &&
                    entry.normalizedRelPath.equals(normalizedRel, ignoreCase = true)
            }?.let { return it.path }

            // Suffix match (e.g. "POUs/FB_Conveyor.TcPOU" matching ".../SamplePlc/POUs/FB_Conveyor.TcPOU")
            val suffix = "/$normalizedRel"
            indexedEntries.firstOrNull { entry ->
                val unixPath = entry.path.toString().replace('\\', '/')
                unixPath.endsWith(suffix, ignoreCase = true)
            }?.let { return it.path }

            return null
        }

        fun findByFileName(baseName: String): Path? =
            indexedEntries.firstOrNull { it.fileName.equals(baseName, ignoreCase = true) }?.path

        fun findByStem(stem: String, sectionHint: XmlSectionKind?): Path? =
            selectBestStemMatch(indexedEntries, stem, sectionHint)?.path

        fun resolveAgainstRootsIfExisting(normalizedRel: String): Path? {
            for (root in rootDirs) {
                val candidate = safeResolve(root, normalizedRel) ?: continue
                if (Files.isRegularFile(candidate)) return candidate
            }
            return null
        }

        fun resolveAgainstPrimaryRoot(normalizedRel: String): Path? {
            val primaryRoot = rootDirs.firstOrNull() ?: return null
            return safeResolve(primaryRoot, normalizedRel)
        }

        fun findInScannedDirByRelativeOrName(normalizedRel: String, baseName: String): Path? {
            val entries = getOrScanDirectoryEntries()
            entries.firstOrNull { entry ->
                entry.normalizedRelPath != null &&
                    entry.normalizedRelPath.equals(normalizedRel, ignoreCase = true)
            }?.let { return it.path }

            val suffix = "/$normalizedRel"
            entries.firstOrNull { entry ->
                entry.path.toString().replace('\\', '/').endsWith(suffix, ignoreCase = true)
            }?.let { return it.path }

            if (baseName.isNotEmpty()) {
                entries.firstOrNull { it.fileName.equals(baseName, ignoreCase = true) }?.let { return it.path }
            }
            return null
        }

        fun findInScannedDirByStem(stem: String, sectionHint: XmlSectionKind?): Path? =
            selectBestStemMatch(getOrScanDirectoryEntries(), stem, sectionHint)?.path

        private fun getOrScanDirectoryEntries(): List<IndexedEntry> {
            scannedEntries?.let { return it }

            val scanRoots = rootDirs.filter { Files.isDirectory(it) }.take(2)
            if (scanRoots.isEmpty()) {
                scannedEntries = emptyList()
                return emptyList()
            }

            val discovered = ArrayList<IndexedEntry>()
            val seen = HashSet<String>()

            for (root in scanRoots) {
                walkSourceFiles(root) { file ->
                    val normalized = file.toAbsolutePath().normalize()
                    if (seen.add(pathCacheKey(normalized))) {
                        val rel = tryRelativize(root, normalized)
                        discovered.add(buildIndexedEntry(normalized, rel))
                    }
                }
            }

            scannedEntries = discovered
            return discovered
        }

        private fun selectBestStemMatch(
            entries: List<IndexedEntry>,
            stem: String,
            sectionHint: XmlSectionKind?,
        ): IndexedEntry? {
            val matches = entries.filter { it.stem.equals(stem, ignoreCase = true) }
            if (matches.isEmpty()) return null
            if (matches.size == 1) return matches.first()

            val preferredKind = expectedFileKind(sectionHint)
            return matches.minWithOrNull(
                compareByDescending<IndexedEntry> { preferredKind != null && it.tcKind == preferredKind }
                    .thenByDescending { it.tcKind != null }
                    .thenBy { it.path.toString().lowercase() },
            )
        }

        private fun buildIndexedEntry(path: Path, normalizedRel: String?): IndexedEntry {
            val fileName = path.fileName?.toString().orEmpty()
            val tcKind = TcFileKind.fromFileName(fileName)
            val stem = when {
                tcKind != null -> fileName.substring(0, fileName.length - tcKind.extension.length)
                fileName.contains('.') -> fileName.substringBeforeLast('.')
                else -> fileName
            }
            return IndexedEntry(
                path = path,
                normalizedRelPath = normalizedRel,
                fileName = fileName,
                stem = stem,
                tcKind = tcKind,
            )
        }
    }

    companion object {
        private const val MAX_SCAN_DEPTH = 10

        private val WINDOWS_DRIVE_REGEX = Regex("""^[A-Za-z]:[\\/]""")

        private val IGNORED_DIRS: Set<String> = setOf(
            ".git",
            ".idea",
            ".gradle",
            ".vs",
            ".vscode",
            ".svn",
            "node_modules",
            "build",
            "out",
            "target",
            "bin",
            "obj",
            "_boot",
            "_compileinfo",
            "_deployment",
            "_libraries",
            "_config",
        )

        private val DECLARATION_SECTIONS: Set<XmlSectionKind> = setOf(
            XmlSectionKind.POU_DECLARATION,
            XmlSectionKind.DUT_DECLARATION,
            XmlSectionKind.GVL_DECLARATION,
            XmlSectionKind.METHOD_DECLARATION,
            XmlSectionKind.PROPERTY_DECLARATION,
            XmlSectionKind.PROPERTY_GET_DECLARATION,
            XmlSectionKind.PROPERTY_SET_DECLARATION,
        )

        private val MEMBER_IMPL_ORDER: List<XmlSectionKind> = listOf(
            XmlSectionKind.METHOD_IMPLEMENTATION,
            XmlSectionKind.ACTION_IMPLEMENTATION,
            XmlSectionKind.PROPERTY_GET_IMPLEMENTATION,
            XmlSectionKind.PROPERTY_SET_IMPLEMENTATION,
        )

        private val MEMBER_DECL_ORDER: List<XmlSectionKind> = listOf(
            XmlSectionKind.METHOD_DECLARATION,
            XmlSectionKind.PROPERTY_DECLARATION,
            XmlSectionKind.PROPERTY_GET_DECLARATION,
            XmlSectionKind.PROPERTY_SET_DECLARATION,
        )

        /**
         * Default IntelliJ VFS resolver backed by [LocalFileSystem.findFileByNioFile].
         * Safe to reference in pure JUnit 5 tests as long as it is not invoked outside the IDE platform.
         */
        val defaultVirtualFileResolver: (Path) -> VirtualFile? = { path ->
            runCatching { LocalFileSystem.getInstance().findFileByNioFile(path) }.getOrNull()
        }

        private fun expectedFileKind(section: XmlSectionKind?): TcFileKind? = when (section) {
            XmlSectionKind.DUT_DECLARATION -> TcFileKind.DUT
            XmlSectionKind.GVL_DECLARATION -> TcFileKind.GVL
            XmlSectionKind.POU_DECLARATION,
            XmlSectionKind.POU_IMPLEMENTATION,
            XmlSectionKind.METHOD_DECLARATION,
            XmlSectionKind.METHOD_IMPLEMENTATION,
            XmlSectionKind.PROPERTY_DECLARATION,
            XmlSectionKind.PROPERTY_GET_DECLARATION,
            XmlSectionKind.PROPERTY_GET_IMPLEMENTATION,
            XmlSectionKind.PROPERTY_SET_DECLARATION,
            XmlSectionKind.PROPERTY_SET_IMPLEMENTATION,
            XmlSectionKind.ACTION_IMPLEMENTATION,
            -> TcFileKind.POU

            null -> null
        }

        private fun isAbsolutePathString(raw: String): Boolean {
            if (WINDOWS_DRIVE_REGEX.containsMatchIn(raw) || raw.startsWith("/") || raw.startsWith("\\\\")) {
                return true
            }
            return try {
                Path.of(raw).isAbsolute
            } catch (_: InvalidPathException) {
                false
            }
        }

        private fun parsePathOrNull(raw: String): Path? =
            try {
                Path.of(raw).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }

        private fun safeResolve(root: Path, relative: String): Path? =
            try {
                root.resolve(relative).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }

        private fun tryRelativize(root: Path, target: Path): String? =
            try {
                val rel = root.relativize(target).toString()
                val normalized = normalizeRelativePath(rel)
                if (normalized.startsWith("..")) null else normalized
            } catch (_: IllegalArgumentException) {
                null
            }

        private fun normalizeRelativePath(raw: String): String {
            var result = raw.trim().replace('\\', '/')
            while (result.contains("//")) {
                result = result.replace("//", "/")
            }
            while (result.startsWith("./")) {
                result = result.removePrefix("./")
            }
            return result.trimStart('/')
        }

        private fun pathCacheKey(path: Path): String {
            val normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/')
            return if (isWindowsOs()) normalized.lowercase() else normalized
        }

        private fun isWindowsOs(): Boolean =
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

        private fun walkSourceFiles(rootDir: Path, onFile: (Path) -> Unit) {
            try {
                Files.walkFileTree(
                    rootDir,
                    emptySet(),
                    MAX_SCAN_DEPTH,
                    object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(
                            dir: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (dir != rootDir) {
                                val name = dir.fileName?.toString()?.lowercase().orEmpty()
                                if (name in IGNORED_DIRS) {
                                    return FileVisitResult.SKIP_SUBTREE
                                }
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(
                            file: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (attrs.isRegularFile) {
                                val fileName = file.fileName?.toString().orEmpty()
                                if (TcFileKind.fromFileName(fileName) != null ||
                                    fileName.endsWith(".st", ignoreCase = true)
                                ) {
                                    onFile(file)
                                }
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                            FileVisitResult.CONTINUE
                    },
                )
            } catch (_: IOException) {
                // Ignore inaccessible subdirectories during fallback discovery.
            }
        }
    }
}
