package de.podolak.tools.twincat.st.project

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPlcFileRef
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicReference

/**
 * Project-level IntelliJ service that discovers and caches TwinCAT 3.1 PLC project structures
 * (`.plcproj`, enclosing `.tsproj` / `.sln`, and virtual fallback projects for loose `.TcPOU`/`.TcDUT`/`.TcGVL` folders).
 *
 * Focuses strictly on PLC source files (POUs, DUTs, GVLs) and ignores hardware/I/O mappings (`.xti`).
 */
@Service(Service.Level.PROJECT)
class TcProjectService(private val project: Project) {

    private val cachedProjects = AtomicReference<List<TcPlcProjectInfo>?>(null)
    private val cachedIsTwinCat = AtomicReference<Boolean?>(null)

    /**
     * Discovers all TwinCAT PLC projects within the current IntelliJ project directory.
     *
     * Scans for `.plcproj` files first; if none are present, falls back to scanning for loose
     * `.TcPOU`, `.TcDUT`, and `.TcGVL` files and exposes them as a virtual [TcPlcProjectInfo]
     * (with an empty [TcPlcProjectInfo.plcProjPath]).
     */
    fun discoverPlcProjects(): List<TcPlcProjectInfo> {
        cachedProjects.get()?.let { return it }
        val baseDir = resolveBaseDir() ?: return emptyList()
        val discovered = discoverProjectsIn(baseDir)
        cachedProjects.set(discovered)
        cachedIsTwinCat.set(discovered.isNotEmpty())
        return discovered
    }

    /**
     * Returns the primary TwinCAT PLC project in the current IntelliJ project, or `null` if none was found.
     *
     * Prefers real `.plcproj` projects over virtual fallbacks, projects containing source files over empty ones,
     * and shallower paths before deeper ones.
     */
    fun findPrimaryProject(): TcPlcProjectInfo? =
        selectPrimaryProject(discoverPlcProjects())

    /**
     * Finds the [TcPlcProjectInfo] owning [filePath], or `null` if the file does not belong to any discovered project.
     *
     * Checks exact matches against registered [TcPlcFileRef.absolutePath] entries and `.plcproj` paths first,
     * then falls back to the most specific (deepest) enclosing [TcPlcProjectInfo.rootDir].
     */
    fun findProjectForFile(filePath: Path): TcPlcProjectInfo? =
        matchProjectForFile(discoverPlcProjects(), filePath)

    /**
     * Fast check indicating whether the project contains any `.plcproj` or `.TcPOU`/`.TcDUT`/`.TcGVL` file.
     *
     * Short-circuits on the first matching file if the project cache has not been populated yet.
     */
    fun isTwinCatProject(): Boolean {
        cachedProjects.get()?.let { return it.isNotEmpty() }
        cachedIsTwinCat.get()?.let { return it }
        val baseDir = resolveBaseDir() ?: return false
        val detected = isTwinCatDirectory(baseDir)
        cachedIsTwinCat.set(detected)
        return detected
    }

    /**
     * Invalidates all cached TwinCAT project discovery results so the next query re-scans disk.
     */
    fun refresh() {
        cachedProjects.set(null)
        cachedIsTwinCat.set(null)
    }

    private fun resolveBaseDir(): Path? {
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val path = Path.of(basePath).toAbsolutePath().normalize()
            if (Files.isDirectory(path)) path else null
        } catch (_: InvalidPathException) {
            null
        }
    }

    companion object {
        private const val PLCPROJ_EXT = ".plcproj"
        private const val MAX_SCAN_DEPTH = 10

        private val IGNORED_DIRECTORY_NAMES: Set<String> = setOf(
            ".git",
            ".idea",
            ".gradle",
            ".vs",
            ".vscode",
            ".svn",
            ".hg",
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

        private val LOG: Logger = Logger.getInstance(TcProjectService::class.java)

        /**
         * Retrieves the project-scoped [TcProjectService] instance for [project].
         */
        fun getInstance(project: Project): TcProjectService = project.service()

        /**
         * Discovers all TwinCAT PLC projects under [rootDir] (`.plcproj` first, virtual loose-file fallback if none).
         */
        fun discoverProjectsIn(rootDir: Path): List<TcPlcProjectInfo> {
            val normalizedRoot = rootDir.toAbsolutePath().normalize()
            if (!Files.isDirectory(normalizedRoot)) return emptyList()

            val plcProjFiles = mutableListOf<Path>()
            val looseSourceFiles = mutableListOf<Pair<Path, TcFileKind>>()

            walkFiltered(normalizedRoot) { file ->
                val fileName = file.fileName?.toString().orEmpty()
                when {
                    fileName.endsWith(PLCPROJ_EXT, ignoreCase = true) -> {
                        plcProjFiles.add(file.toAbsolutePath().normalize())
                    }

                    else -> {
                        val kind = TcFileKind.fromFileName(fileName)
                        if (kind != null) {
                            looseSourceFiles.add(file.toAbsolutePath().normalize() to kind)
                        }
                    }
                }
                FileVisitResult.CONTINUE
            }

            if (plcProjFiles.isNotEmpty()) {
                val sortedPlcProjs = plcProjFiles.sortedWith(
                    compareBy<Path> { relativeDepth(normalizedRoot, it) }
                        .thenBy { it.toString().lowercase() },
                )

                val parsedProjects = mutableListOf<TcPlcProjectInfo>()
                for (plcProj in sortedPlcProjs) {
                    try {
                        parsedProjects.add(PlcProjParser.parse(plcProj))
                    } catch (e: Exception) {
                        LOG.warn("Failed to parse TwinCAT .plcproj file: $plcProj", e)
                    }
                }
                if (parsedProjects.isNotEmpty()) {
                    return parsedProjects
                }
            }

            if (looseSourceFiles.isEmpty()) {
                return emptyList()
            }

            return listOf(buildVirtualProject(normalizedRoot, looseSourceFiles))
        }

        /**
         * Fast short-circuiting check for any `.plcproj`, `.TcPOU`, `.TcDUT`, or `.TcGVL` file under [rootDir].
         */
        fun isTwinCatDirectory(rootDir: Path): Boolean {
            val normalizedRoot = rootDir.toAbsolutePath().normalize()
            if (!Files.isDirectory(normalizedRoot)) return false

            var found = false
            walkFiltered(normalizedRoot) { file ->
                val fileName = file.fileName?.toString().orEmpty()
                if (fileName.endsWith(PLCPROJ_EXT, ignoreCase = true) || TcFileKind.fromFileName(fileName) != null) {
                    found = true
                    FileVisitResult.TERMINATE
                } else {
                    FileVisitResult.CONTINUE
                }
            }
            return found
        }

        internal fun selectPrimaryProject(projects: List<TcPlcProjectInfo>): TcPlcProjectInfo? {
            if (projects.size <= 1) return projects.firstOrNull()

            return projects.minWithOrNull(
                compareByDescending<TcPlcProjectInfo> { it.plcProjPath.isNotBlank() }
                    .thenByDescending { it.files.isNotEmpty() }
                    .thenBy { pathDepth(it.rootDir) }
                    .thenBy { it.name.lowercase() }
                    .thenBy { it.plcProjPath.lowercase() },
            )
        }

        internal fun matchProjectForFile(
            projects: List<TcPlcProjectInfo>,
            filePath: Path,
        ): TcPlcProjectInfo? {
            if (projects.isEmpty()) return null
            val target = filePath.toAbsolutePath().normalize()

            // Pass 1: exact match on .plcproj path or any registered TcPlcFileRef.absolutePath
            for (proj in projects) {
                if (proj.plcProjPath.isNotBlank()) {
                    val plcPath = parsePathOrNull(proj.plcProjPath)
                    if (plcPath != null && PlcProjParser.samePath(plcPath, target)) {
                        return proj
                    }
                }
                val hasExactFile = proj.files.any { ref ->
                    val abs = ref.absolutePath?.let(::parsePathOrNull)
                    abs != null && PlcProjParser.samePath(abs, target)
                }
                if (hasExactFile) {
                    return proj
                }
            }

            // Pass 2: deepest (most specific) enclosing rootDir
            return projects
                .mapNotNull { proj ->
                    val root = parsePathOrNull(proj.rootDir) ?: return@mapNotNull null
                    if (isSubPath(root, target)) proj to root.nameCount else null
                }
                .maxByOrNull { (_, depth) -> depth }
                ?.first
        }

        private fun buildVirtualProject(
            rootDir: Path,
            looseFiles: List<Pair<Path, TcFileKind>>,
        ): TcPlcProjectInfo {
            val fileRefs = looseFiles
                .map { (absPath, kind) ->
                    val relPath = PlcProjParser.normalizeRelativePath(rootDir.relativize(absPath).toString())
                    TcPlcFileRef(
                        relativePath = relPath,
                        absolutePath = absPath.toString(),
                        kind = kind,
                        folderPath = PlcProjParser.extractFolderPath(relPath),
                    )
                }
                .distinctBy { it.relativePath.lowercase() }
                .sortedBy { it.relativePath.lowercase() }

            val seenFolders = mutableSetOf<String>()
            val folders = mutableListOf<String>()
            for (ref in fileRefs) {
                for (ancestor in PlcProjParser.ancestorFolders(ref.relativePath)) {
                    if (seenFolders.add(ancestor.lowercase())) {
                        folders.add(ancestor)
                    }
                }
            }
            folders.sortBy { it.lowercase() }

            val syntheticAnchor = rootDir.resolve("virtual.plcproj")
            val tsProj = PlcProjParser.findParentTsProj(syntheticAnchor)
            val sln = PlcProjParser.findParentSolution(syntheticAnchor, tsProj)
            val projectName = rootDir.fileName?.toString()?.takeIf { it.isNotBlank() } ?: "TwinCAT PLC"

            return TcPlcProjectInfo(
                name = projectName,
                plcProjPath = "",
                rootDir = rootDir.toString(),
                tsProjPath = tsProj?.toString(),
                solutionPath = sln?.toString(),
                files = fileRefs,
                folders = folders,
            )
        }

        private fun walkFiltered(
            rootDir: Path,
            onFile: (Path) -> FileVisitResult,
        ) {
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
                                val dirName = dir.fileName?.toString()?.lowercase().orEmpty()
                                if (dirName in IGNORED_DIRECTORY_NAMES) {
                                    return FileVisitResult.SKIP_SUBTREE
                                }
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(
                            file: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult =
                            if (attrs.isRegularFile) onFile(file) else FileVisitResult.CONTINUE

                        override fun visitFileFailed(
                            file: Path,
                            exc: IOException,
                        ): FileVisitResult = FileVisitResult.CONTINUE
                    },
                )
            } catch (e: IOException) {
                LOG.warn("Error scanning directory for TwinCAT project files: $rootDir", e)
            }
        }

        private fun relativeDepth(root: Path, descendant: Path): Int =
            try {
                root.relativize(descendant).nameCount
            } catch (_: IllegalArgumentException) {
                descendant.nameCount
            }

        private fun pathDepth(pathString: String): Int =
            parsePathOrNull(pathString)?.nameCount ?: Int.MAX_VALUE

        private fun parsePathOrNull(pathString: String): Path? =
            try {
                Path.of(pathString).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }

        private fun isSubPath(parentDir: Path, candidate: Path): Boolean {
            val normParent = parentDir.toAbsolutePath().normalize()
            val normCandidate = candidate.toAbsolutePath().normalize()
            if (normCandidate.startsWith(normParent)) return true
            if (!PlcProjParser.isWindowsOs()) return false

            val parentStr = normParent.toString().trimEnd('\\', '/')
            val candidateStr = normCandidate.toString()
            if (candidateStr.equals(parentStr, ignoreCase = true)) return true
            return candidateStr.startsWith(parentStr, ignoreCase = true) &&
                candidateStr.length > parentStr.length &&
                (candidateStr[parentStr.length] == '\\' || candidateStr[parentStr.length] == '/')
        }
    }
}
