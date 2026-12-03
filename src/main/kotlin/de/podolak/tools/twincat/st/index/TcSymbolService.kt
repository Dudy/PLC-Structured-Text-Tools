package de.podolak.tools.twincat.st.index

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import de.podolak.tools.twincat.st.project.TcProjectService
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Snapshot of all symbols visible within a Structured Text lexical scope (method/property/action,
 * enclosing POU + inherited base POUs/interfaces, unqualified globals, unqualified enums, types,
 * and built-in constants), ordered from innermost to outermost.
 */
data class TcVisibleScopeSymbols(
    val localVariables: List<TcVariableSymbol> = emptyList(),
    val pouVariables: List<TcVariableSymbol> = emptyList(),
    val inheritedVariables: List<TcVariableSymbol> = emptyList(),
    val pouMembers: List<TcMemberSymbol> = emptyList(),
    val inheritedMembers: List<TcMemberSymbol> = emptyList(),
    val unqualifiedGlobals: List<TcVariableSymbol> = emptyList(),
    val unqualifiedEnumValues: List<TcEnumValueSymbol> = emptyList(),
    val types: List<TcTypeSymbol> = emptyList(),
    val builtinConstants: List<TcVariableSymbol> = emptyList(),
) {
    /** All variables visible in scope from innermost (local) to outermost (global/built-in). */
    val allVariables: List<TcVariableSymbol>
        get() = localVariables + pouVariables + inheritedVariables + unqualifiedGlobals + builtinConstants

    /** Resolves the innermost visible variable matching [name] (case-insensitive). */
    fun findVariable(name: String): TcVariableSymbol? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        return localVariables.firstOrNull { it.name.lowercase(Locale.ROOT) == lower }
            ?: pouVariables.firstOrNull { it.name.lowercase(Locale.ROOT) == lower }
            ?: inheritedVariables.firstOrNull { it.name.lowercase(Locale.ROOT) == lower }
            ?: unqualifiedGlobals.firstOrNull { it.name.lowercase(Locale.ROOT) == lower }
            ?: builtinConstants.firstOrNull { it.name.lowercase(Locale.ROOT) == lower }
    }
}

/**
 * Standalone, thread-safe, project-wide TwinCAT 3.1 Structured Text symbol store.
 *
 * Indexes `.TcPOU`, `.TcDUT`, `.TcGVL` files discovered via `.plcproj` metadata plus `.st` files
 * under project roots, caches extracted [TcFileSymbols] by file modification timestamp, overlays
 * unsaved in-memory editor buffers via [updateLiveBuffer], and serves case-insensitive queries
 * (including `EXTENDS` inheritance chains, `qualified_only` GVL/ENUM enforcement, and
 * [TcBuiltinCatalog] fallbacks).
 *
 * Designed to be used directly in standalone JUnit tests without an IntelliJ Application,
 * and wrapped by [TcSymbolService] inside IntelliJ IDEA.
 */
class TcProjectSymbolStore(
    private val rootDirsProvider: () -> List<Path>,
    private val plcProjectsProvider: () -> List<TcPlcProjectInfo>,
    private val onIndexError: (Path, Throwable) -> Unit = { _, _ -> },
) {

    /** Creates a symbol store rooted at a single project directory (discovers `.plcproj` + loose files). */
    constructor(rootDir: Path) : this(
        rootDirsProvider = { listOf(rootDir) },
        plcProjectsProvider = { TcProjectService.discoverProjectsIn(rootDir) },
    )

    /** Creates a symbol store spanning multiple project root directories. */
    constructor(rootDirs: List<Path>) : this(
        rootDirsProvider = { rootDirs },
        plcProjectsProvider = { rootDirs.flatMap { TcProjectService.discoverProjectsIn(it) } },
    )

    /** Creates an empty in-memory symbol store (populated via [updateLiveBuffer]). */
    constructor() : this(
        rootDirsProvider = { emptyList() },
        plcProjectsProvider = { emptyList() },
    )

    private val lock = Any()
    private val diskCache = LinkedHashMap<String, TcFileSymbols>()
    private val liveBuffers = LinkedHashMap<String, TcFileSymbols>()
    private val diskParseCounter = AtomicLong(0L)

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var snapshot: IndexSnapshot = IndexSnapshot.EMPTY

    /** Total number of disk file parses performed by this store (excludes cache hits). */
    val diskParseCount: Long
        get() = diskParseCounter.get()

    // -------------------------------------------------------------------------
    // Indexing, Caching & Live Buffer API
    // -------------------------------------------------------------------------

    /**
     * Overlays an unsaved, in-memory projected Structured Text buffer for [filePath].
     * Takes immediate precedence over the cached disk state until [clearLiveBuffer] is called.
     */
    @JvmOverloads
    fun updateFromProjectedSt(
        filePath: String,
        stText: String,
        modificationStamp: Long = System.currentTimeMillis(),
    ) {
        val pathKey = normalizePathKey(filePath)
        if (pathKey.isEmpty()) return

        val fileKind = TcFileKind.fromFileName(filePath)
        synchronized(lock) {
            val objectNameHint = if (fileKind == TcFileKind.GVL) {
                liveBuffers[pathKey]?.types?.firstOrNull { it.kind == TcSymbolKind.GVL }?.name
                    ?: diskCache[pathKey]?.types?.firstOrNull { it.kind == TcSymbolKind.GVL }?.name
                    ?: TcSymbolIndex.deriveObjectNameFromPath(filePath)
            } else {
                null
            }
            val symbols = TcSymbolIndex.indexStText(
                stText = stText,
                filePath = filePath,
                fileKind = fileKind,
                objectNameHint = objectNameHint,
                qualifiedOnlyHint = false,
                modificationStamp = modificationStamp,
            )
            liveBuffers[pathKey] = symbols
            rebuildSnapshotLocked()
        }
    }

    /**
     * Overlays an unsaved, in-memory Structured Text buffer for [filePath].
     * Takes immediate precedence over the cached disk state until [clearLiveBuffer] is called.
     */
    fun updateLiveBuffer(filePath: String, stText: String) {
        updateFromProjectedSt(filePath, stText)
    }

    /**
     * Removes any live editor buffer overlay for [filePath], reverting to the indexed disk version (if any).
     */
    fun clearLiveBuffer(filePath: String) {
        val pathKey = normalizePathKey(filePath)
        if (pathKey.isEmpty()) return

        synchronized(lock) {
            if (liveBuffers.remove(pathKey) != null) {
                rebuildSnapshotLocked()
            }
        }
    }

    /**
     * Invalidates the cached disk symbols for [filePath] and immediately re-indexes the file from disk
     * if it still exists (or removes it if it was deleted).
     */
    fun invalidate(filePath: String) {
        val pathKey = normalizePathKey(filePath)
        if (pathKey.isEmpty()) return

        ensureInitialized()
        synchronized(lock) {
            diskCache.remove(pathKey)
            val diskPath = parsePathOrNull(filePath)
            if (diskPath != null && Files.isRegularFile(diskPath) && isSupportedSourceFile(diskPath)) {
                indexDiskFileSafely(diskPath)?.let { symbols ->
                    diskCache[pathKey] = symbols
                }
            }
            rebuildSnapshotLocked()
        }
    }

    /**
     * Re-indexes a single file from disk (or removes it from the disk cache if it no longer exists).
     */
    fun refreshFile(path: Path) {
        invalidate(path.toAbsolutePath().normalize().toString())
    }

    /**
     * Removes [path] from both the disk cache and any live editor buffer overlay.
     */
    fun removeFile(path: Path) {
        removeFile(path.toAbsolutePath().normalize().toString())
    }

    /**
     * Removes [filePath] from both the disk cache and any live editor buffer overlay.
     */
    fun removeFile(filePath: String) {
        val pathKey = normalizePathKey(filePath)
        if (pathKey.isEmpty()) return

        ensureInitialized()
        synchronized(lock) {
            val removedDisk = diskCache.remove(pathKey) != null
            val removedLive = liveBuffers.remove(pathKey) != null
            if (removedDisk || removedLive) {
                rebuildSnapshotLocked()
            }
        }
    }

    /**
     * Indexes an explicit collection of TwinCAT source files (`.TcPOU`, `.TcDUT`, `.TcGVL`, `.st`),
     * using the modification-stamp cache so unchanged files are not re-parsed on repeated calls.
     * Prunes disk-cached entries not present in [files] while preserving live buffer overlays.
     */
    fun indexProjectFiles(files: Collection<Path>) {
        val supportedFiles = files.filter { path ->
            val normalized = path.toAbsolutePath().normalize()
            Files.isRegularFile(normalized) && isSupportedSourceFile(normalized)
        }
        synchronized(lock) {
            indexFilesLocked(supportedFiles)
        }
    }

    /**
     * Re-discovers all TwinCAT source files (`.TcPOU`, `.TcDUT`, `.TcGVL`, `.st`) across the project,
     * re-indexing only files whose modification timestamp changed and pruning deleted files.
     * Existing live buffer overlays are preserved.
     */
    fun refreshAll() {
        val discoveredFiles = discoverAllSourceFiles()
        synchronized(lock) {
            indexFilesLocked(discoveredFiles)
        }
    }

    private fun indexFilesLocked(files: Collection<Path>) {
        val discoveredKeys = HashSet<String>(files.size * 2 + 1)
        for (path in files) {
            val normalized = path.toAbsolutePath().normalize()
            val key = normalizePathKey(normalized.toString())
            if (!discoveredKeys.add(key)) continue

            val mtime = runCatching { Files.getLastModifiedTime(normalized).toMillis() }.getOrDefault(0L)
            val cached = diskCache[key]
            if (cached != null && mtime != 0L && cached.modificationStamp == mtime) {
                continue
            }

            indexDiskFileSafely(normalized)?.let { indexed ->
                diskCache[key] = indexed
            }
        }

        val iterator = diskCache.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() !in discoveredKeys) {
                iterator.remove()
            }
        }

        initialized = true
        rebuildSnapshotLocked()
    }

    /** Returns the currently active [TcFileSymbols] (live buffer if present, else disk cache) for [filePath]. */
    fun getFileSymbols(filePath: String): TcFileSymbols? {
        ensureInitialized()
        val key = normalizePathKey(filePath)
        if (key.isEmpty()) return null
        return snapshot.filesByPathKey[key]
    }

    /** Returns all indexed [TcFileSymbols] currently known to the store (with live buffers overlaid). */
    fun getAllFileSymbols(): List<TcFileSymbols> {
        ensureInitialized()
        return snapshot.filesByPathKey.values.toList()
    }

    // -------------------------------------------------------------------------
    // Case-Insensitive Symbol Query API
    // -------------------------------------------------------------------------

    /**
     * Resolves a type, POU, DUT, INTERFACE, GVL, or built-in symbol by [name] (case-insensitive).
     * Project symbols take precedence over [TcBuiltinCatalog]. Supports qualified library prefixes
     * such as `Tc2_Standard.TON` or `BaseLib.FB_BaseUnit` as a fallback.
     */
    fun findType(name: String): TcTypeSymbol? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null

        ensureInitialized()
        val snap = snapshot
        val lower = trimmed.lowercase(Locale.ROOT)
        snap.typesByLowerName[lower]?.let { return it }

        if ('.' in trimmed) {
            val simpleLower = trimmed.substringAfterLast('.').lowercase(Locale.ROOT)
            if (simpleLower.isNotEmpty()) {
                snap.typesByLowerName[simpleLower]?.let { return it }
            }
        }

        return TcBuiltinCatalog.findType(trimmed)
    }

    /**
     * Returns all project-defined types (POUs, Interfaces, DUTs, GVLs).
     * When [includeBuiltins] is `true`, non-shadowed [TcBuiltinCatalog] symbols are appended.
     */
    @JvmOverloads
    fun findAllTypes(includeBuiltins: Boolean = false): List<TcTypeSymbol> {
        ensureInitialized()
        val snap = snapshot
        if (!includeBuiltins) return snap.allTypes

        val result = ArrayList<TcTypeSymbol>(snap.allTypes.size + TcBuiltinCatalog.allTypes().size)
        result.addAll(snap.allTypes)
        for (builtin in TcBuiltinCatalog.allTypes()) {
            if (builtin.name.lowercase(Locale.ROOT) !in snap.typesByLowerName) {
                result.add(builtin)
            }
        }
        return result
    }

    /**
     * Returns indexed project global variables.
     * By default excludes variables belonging to `{attribute 'qualified_only'}` GVLs unless
     * [includeQualifiedOnly] is `true`.
     */
    @JvmOverloads
    fun findGlobalVariables(includeQualifiedOnly: Boolean = false): List<TcVariableSymbol> {
        ensureInitialized()
        val snap = snapshot
        return if (includeQualifiedOnly) snap.allGlobalsIncludingQualified else snap.unqualifiedGlobals
    }

    /**
     * Returns all indexed global variables (including those in `{attribute 'qualified_only'}` GVLs)
     * matching [name] (case-insensitive), or all global variables when [name] is `null` or blank.
     */
    fun findGlobalVariables(name: String?): List<TcVariableSymbol> {
        ensureInitialized()
        val snap = snapshot
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return snap.allGlobalsIncludingQualified
        return snap.allGlobalsIncludingQualified.filter { it.name.equals(trimmed, ignoreCase = true) }
    }

    /** Looks up a GVL symbol by [name] (case-insensitive). */
    fun findGvl(name: String): TcTypeSymbol? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        ensureInitialized()
        return snapshot.gvlsByLowerName[lower]
    }

    /** Returns `true` if [name] refers to an indexed GVL annotated with `{attribute 'qualified_only'}`. */
    fun isQualifiedOnlyGvl(name: String): Boolean = findGvl(name)?.qualifiedOnly == true

    /** Looks up a variable [varName] declared inside GVL [gvlName] (both case-insensitive). */
    fun findGlobalVariableInGvl(gvlName: String, varName: String): TcVariableSymbol? {
        val gvl = findGvl(gvlName) ?: return null
        val targetLower = varName.trim().lowercase(Locale.ROOT)
        if (targetLower.isEmpty()) return null
        return gvl.variables.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }
    }

    /**
     * Resolves a global variable [memberName] declared inside GVL [gvlName] (both case-insensitive).
     */
    fun resolveQualifiedGvlMember(gvlName: String, memberName: String): TcVariableSymbol? =
        findGlobalVariableInGvl(gvlName, memberName)

    /**
     * Looks up a global variable accessible without a GVL qualifier — i.e., from a GVL WITHOUT
     * `{attribute 'qualified_only'}`, falling back to built-in unqualified global constants
     * such as `ADSLOG_MSGTYPE_HINT` / `ADSLOG_MSGTYPE_WARN`.
     */
    fun findUnqualifiedGlobalVariable(varName: String): TcVariableSymbol? {
        val lower = varName.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        ensureInitialized()
        snapshot.unqualifiedGlobalsByLowerName[lower]?.let { return it }
        return TcBuiltinCatalog.findConstant(varName)
    }

    /**
     * Resolves all global variables accessible without a GVL qualifier matching [name] (case-insensitive).
     * Strictly excludes globals declared inside `{attribute 'qualified_only'}` GVLs, and falls back to
     * built-in constants in [TcBuiltinCatalog] when no project global matches.
     */
    fun resolveUnqualifiedGlobal(name: String): List<TcVariableSymbol> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return emptyList()
        ensureInitialized()
        val projectMatches = snapshot.unqualifiedGlobals.filter { it.name.equals(trimmed, ignoreCase = true) }
        if (projectMatches.isNotEmpty()) return projectMatches
        return TcBuiltinCatalog.findConstant(trimmed)?.let(::listOf) ?: emptyList()
    }

    /**
     * Unwraps Structured Text type modifiers (`POINTER TO ...`, `REFERENCE TO ...`, `ARRAY[...] OF ...`,
     * `STRING(...)` / `WSTRING(...)`, and constructor argument lists) to yield the underlying base type name.
     */
    fun resolveVariableType(typeName: String): String = unwrapVariableTypeName(typeName)

    /**
     * If [varName] is declared in a `{attribute 'qualified_only'}` GVL, returns that owning GVL [TcTypeSymbol];
     * otherwise returns `null`. Useful for inspections diagnosing missing GVL qualification.
     */
    fun findQualifiedOnlyGlobalOwner(varName: String): TcTypeSymbol? {
        val lower = varName.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        ensureInitialized()
        return snapshot.qualifiedOnlyGlobalOwnersByLowerName[lower]
    }

    /**
     * Looks up an enumerator value accessible without an enum type prefix (from an `ENUM`
     * without `{attribute 'qualified_only'}`).
     */
    fun findUnqualifiedEnumValue(valueName: String): TcEnumValueSymbol? {
        val lower = valueName.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        ensureInitialized()
        return snapshot.unqualifiedEnumValuesByLowerName[lower]
    }

    /**
     * If [valueName] belongs to a `{attribute 'qualified_only'}` ENUM, returns that owning ENUM [TcTypeSymbol].
     */
    fun findQualifiedOnlyEnumOwner(valueName: String): TcTypeSymbol? {
        val lower = valueName.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        ensureInitialized()
        return snapshot.qualifiedOnlyEnumOwnersByLowerName[lower]
    }

    /**
     * Resolves [memberName] on [ownerTypeName] (case-insensitive), handling:
     * - `STRUCT` / `UNION` fields (including `EXTENDS` chains for structs)
     * - `ENUM` values
     * - `GVL` global variables
     * - `FUNCTION_BLOCK` / `PROGRAM` `VAR_INPUT`, `VAR_OUTPUT`, `VAR_IN_OUT`, `VAR`, `VAR_STAT`, `VAR_INST`,
     *   `VAR_CONSTANT` variables and `METHOD` / `PROPERTY` / `ACTION` members
     * - `INTERFACE` `METHOD` / `PROPERTY` members (including `EXTENDS` chains)
     * - `EXTENDS` inheritance chains with cycle protection (derived declarations shadow base declarations)
     * - `ALIAS` and `REFERENCE TO` / `POINTER TO` type unwrapping with cycle protection
     * - [TcBuiltinCatalog] FB IOs (e.g. `TON.IN`, `TON.PT`, `TON.Q`, `TON.ET`) and system structs (`TIMESTRUCT`)
     */
    fun resolveMember(ownerTypeName: String, memberName: String): TcResolvedMember? {
        val targetLower = memberName.trim().lowercase(Locale.ROOT)
        if (targetLower.isEmpty()) return null
        return getMembersOf(ownerTypeName).firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }
    }

    /**
     * Returns all dot-accessible members of [ownerTypeName], walking `EXTENDS` inheritance chains
     * and `IMPLEMENTS` interfaces with cycle protection and shadowing overridden members from base types.
     */
    fun getMembersOf(ownerTypeName: String): List<TcResolvedMember> {
        ensureInitialized()
        val unwrappedType = resolveEffectiveType(ownerTypeName) ?: return emptyList()

        val result = mutableListOf<TcResolvedMember>()
        val seenMemberNames = HashSet<String>()
        val visitedTypes = HashSet<String>()

        val extendsQueue = ArrayDeque<Pair<TcTypeSymbol, Boolean>>()
        val implementsQueue = ArrayDeque<TcTypeSymbol>()
        extendsQueue.addLast(unwrappedType to false)

        while (extendsQueue.isNotEmpty()) {
            val (current, inherited) = extendsQueue.removeFirst()
            val currentKey = current.name.lowercase(Locale.ROOT)
            if (!visitedTypes.add(currentKey)) {
                continue
            }

            collectTypeMembers(current, inherited, seenMemberNames, result)

            val baseName = current.extendsType
            if (!baseName.isNullOrBlank()) {
                val baseType = resolveEffectiveType(baseName)
                if (baseType != null && baseType.name.lowercase(Locale.ROOT) !in visitedTypes) {
                    extendsQueue.addLast(baseType to true)
                }
            }

            if (current.kind == TcSymbolKind.INTERFACE) {
                for (extraBase in current.implementsTypes) {
                    val baseType = resolveEffectiveType(extraBase)
                    if (baseType != null && baseType.name.lowercase(Locale.ROOT) !in visitedTypes) {
                        extendsQueue.addLast(baseType to true)
                    }
                }
            } else {
                for (ifaceName in current.implementsTypes) {
                    val ifaceType = resolveEffectiveType(ifaceName)
                    if (ifaceType != null && ifaceType.name.lowercase(Locale.ROOT) !in visitedTypes) {
                        implementsQueue.addLast(ifaceType)
                    }
                }
            }
        }

        while (implementsQueue.isNotEmpty()) {
            val iface = implementsQueue.removeFirst()
            val ifaceKey = iface.name.lowercase(Locale.ROOT)
            if (!visitedTypes.add(ifaceKey)) {
                continue
            }

            collectTypeMembers(iface, inherited = true, seenMemberNames, result)

            val baseName = iface.extendsType
            if (!baseName.isNullOrBlank()) {
                val baseType = resolveEffectiveType(baseName)
                if (baseType != null && baseType.name.lowercase(Locale.ROOT) !in visitedTypes) {
                    implementsQueue.addLast(baseType)
                }
            }

            for (extraBase in iface.implementsTypes) {
                val baseType = resolveEffectiveType(extraBase)
                if (baseType != null && baseType.name.lowercase(Locale.ROOT) !in visitedTypes) {
                    implementsQueue.addLast(baseType)
                }
            }
        }

        return result
    }

    /** Alias for [getMembersOf] returning all dot-accessible members of [ownerTypeName]. */
    fun getAllMembers(ownerTypeName: String): List<TcResolvedMember> = getMembersOf(ownerTypeName)

    /**
     * Resolves [memberName] on [ownerTypeName] (case-insensitive), optionally restricting lookup
     * to direct members only when [includeInherited] is `false`.
     */
    @JvmOverloads
    fun findMemberInType(
        ownerTypeName: String,
        memberName: String,
        includeInherited: Boolean = true,
    ): TcResolvedMember? {
        val targetLower = memberName.trim().lowercase(Locale.ROOT)
        if (targetLower.isEmpty()) return null
        if (includeInherited) {
            return resolveMember(ownerTypeName, memberName)
        }
        ensureInitialized()
        val unwrappedType = resolveEffectiveType(ownerTypeName) ?: return null
        val direct = mutableListOf<TcResolvedMember>()
        val seen = HashSet<String>()
        collectTypeMembers(unwrappedType, inherited = false, seen, direct)
        return direct.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }
    }

    /**
     * Collects all symbols visible within the lexical scope of [pouName] and optional nested [memberName]
     * (`METHOD` / `PROPERTY` / `ACTION`), including locals, POU variables/members, inherited variables/members,
     * unqualified globals, unqualified enum values, types, and built-in constants.
     */
    @JvmOverloads
    fun findVisibleSymbolsInScope(
        pouName: String? = null,
        memberName: String? = null,
        includeBuiltins: Boolean = true,
    ): TcVisibleScopeSymbols {
        ensureInitialized()
        val snap = snapshot
        val pou = pouName?.trim()?.takeIf { it.isNotEmpty() }?.let(::findType)

        val localVars = mutableListOf<TcVariableSymbol>()
        val pouVars = mutableListOf<TcVariableSymbol>()
        val inheritedVars = mutableListOf<TcVariableSymbol>()
        val pouMembers = mutableListOf<TcMemberSymbol>()
        val inheritedMembers = mutableListOf<TcMemberSymbol>()

        if (pou != null) {
            if (!memberName.isNullOrBlank()) {
                val targetMember = pou.members.firstOrNull { it.name.equals(memberName.trim(), ignoreCase = true) }
                if (targetMember != null) {
                    localVars.addAll(targetMember.parameters)
                    localVars.addAll(targetMember.localVars)
                }
            }
            pouVars.addAll(pou.variables)
            pouMembers.addAll(pou.members)

            val seenVarNames = pou.variables.map { it.name.lowercase(Locale.ROOT) }.toHashSet()
            val seenMemberNames = pou.members.map { it.name.lowercase(Locale.ROOT) }.toHashSet()
            for (resolved in getMembersOf(pou.name)) {
                if (!resolved.inherited) continue
                when (resolved) {
                    is TcResolvedMember.Variable -> {
                        if (seenVarNames.add(resolved.name.lowercase(Locale.ROOT))) {
                            inheritedVars.add(resolved.variable)
                        }
                    }
                    is TcResolvedMember.Member -> {
                        if (seenMemberNames.add(resolved.name.lowercase(Locale.ROOT))) {
                            inheritedMembers.add(resolved.member)
                        }
                    }
                    is TcResolvedMember.EnumValue -> Unit
                }
            }
        }

        return TcVisibleScopeSymbols(
            localVariables = localVars,
            pouVariables = pouVars,
            inheritedVariables = inheritedVars,
            pouMembers = pouMembers,
            inheritedMembers = inheritedMembers,
            unqualifiedGlobals = snap.unqualifiedGlobals,
            unqualifiedEnumValues = snap.unqualifiedEnumValuesByLowerName.values.toList(),
            types = findAllTypes(includeBuiltins = includeBuiltins),
            builtinConstants = if (includeBuiltins) TcBuiltinCatalog.allConstants() else emptyList(),
        )
    }

    private fun collectTypeMembers(
        type: TcTypeSymbol,
        inherited: Boolean,
        seenMemberNames: MutableSet<String>,
        out: MutableList<TcResolvedMember>,
    ) {
        for (variable in type.variables) {
            if (variable.scope == TcVarScope.VAR_TEMP || variable.scope == TcVarScope.VAR_EXTERNAL) {
                continue
            }
            if (seenMemberNames.add(variable.name.lowercase(Locale.ROOT))) {
                out.add(
                    TcResolvedMember.Variable(
                        variable = variable,
                        declaringTypeName = type.name,
                        inherited = inherited,
                    ),
                )
            }
        }

        for (member in type.members) {
            if (seenMemberNames.add(member.name.lowercase(Locale.ROOT))) {
                out.add(
                    TcResolvedMember.Member(
                        member = member,
                        declaringTypeName = type.name,
                        inherited = inherited,
                    ),
                )
            }
        }

        for (enumVal in type.enumValues) {
            if (seenMemberNames.add(enumVal.name.lowercase(Locale.ROOT))) {
                out.add(
                    TcResolvedMember.EnumValue(
                        enumValue = enumVal,
                        declaringTypeName = type.name,
                        inherited = inherited,
                    ),
                )
            }
        }
    }

    /**
     * Case-insensitive prefix search across all project types and [TcBuiltinCatalog] definitions.
     * Project symbols take precedence over built-ins of the same name.
     */
    fun findSymbolsByPrefix(prefix: String): List<TcTypeSymbol> {
        ensureInitialized()
        val trimmed = prefix.trim()
        val snap = snapshot

        val projectMatches = if (trimmed.isEmpty()) {
            snap.allTypes
        } else {
            snap.allTypes.filter { it.name.startsWith(trimmed, ignoreCase = true) }
        }

        val seenLower = HashSet<String>(projectMatches.size * 2)
        val result = ArrayList<TcTypeSymbol>(projectMatches.size + 16)
        for (sym in projectMatches.sortedWith(symbolPrefixComparator(trimmed))) {
            if (seenLower.add(sym.name.lowercase(Locale.ROOT))) {
                result.add(sym)
            }
        }

        val builtinMatches = TcBuiltinCatalog.findByPrefix(trimmed)
        for (builtin in builtinMatches.sortedWith(symbolPrefixComparator(trimmed))) {
            if (seenLower.add(builtin.name.lowercase(Locale.ROOT))) {
                result.add(builtin)
            }
        }

        return result
    }

    /**
     * Finds the project source file path declaring TwinCAT object [objectName] (POU, DUT, or GVL),
     * case-insensitively. Also supports dotted references such as `FB_Conveyor.Reset` by resolving
     * the leading object segment (`FB_Conveyor`). Never returns `<builtin>`.
     */
    fun findFileForObjectName(objectName: String): String? {
        val trimmed = objectName.trim()
        if (trimmed.isEmpty()) return null

        ensureInitialized()
        val snap = snapshot
        val lower = trimmed.lowercase(Locale.ROOT)
        snap.fileByLowerObjectName[lower]?.let { return it }

        if ('.' in trimmed) {
            val headLower = trimmed.substringBefore('.').trim().lowercase(Locale.ROOT)
            if (headLower.isNotEmpty()) {
                snap.fileByLowerObjectName[headLower]?.let { return it }
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Internal Resolution & Snapshot Building
    // -------------------------------------------------------------------------

    private fun ensureInitialized() {
        if (!initialized) {
            refreshAll()
        }
    }

    private fun resolveEffectiveType(rawTypeName: String): TcTypeSymbol? {
        var currentName = unwrapTypeModifiers(rawTypeName)
        if (currentName.isEmpty()) return null

        val visitedAliases = HashSet<String>()
        while (true) {
            val type = findType(currentName) ?: return null
            if (type.kind != TcSymbolKind.ALIAS) {
                return type
            }
            val aliasKey = type.name.lowercase(Locale.ROOT)
            if (!visitedAliases.add(aliasKey)) {
                return null
            }
            val target = type.aliasTarget?.let(::unwrapTypeModifiers) ?: return type
            if (target.isEmpty()) return type
            currentName = target
        }
    }

    private fun unwrapTypeModifiers(rawTypeName: String): String {
        var current = rawTypeName.trim()
        while (true) {
            val match = POINTER_OR_REF_PREFIX_REGEX.find(current)
            if (match != null) {
                current = current.substring(match.range.last + 1).trim()
            } else {
                break
            }
        }
        // Strip constructor call arguments if present, e.g. FB_Motor(1) -> FB_Motor
        val parenIdx = current.indexOf('(')
        if (parenIdx > 0) {
            val base = current.substring(0, parenIdx).trim()
            if (base.isNotEmpty()) {
                current = base
            }
        }
        return current
    }

    private fun discoverAllSourceFiles(): List<Path> {
        val result = LinkedHashMap<String, Path>()

        // 1. Source files registered in discovered TwinCAT .plcproj (or virtual fallback) projects
        val projects = runCatching { plcProjectsProvider() }.getOrDefault(emptyList())
        for (projectInfo in projects) {
            for (fileRef in projectInfo.files) {
                val absPathStr = fileRef.absolutePath ?: continue
                val path = parsePathOrNull(absPathStr) ?: continue
                if (Files.isRegularFile(path) && isSupportedSourceFile(path)) {
                    result.putIfAbsent(normalizePathKey(path.toString()), path)
                }
            }
        }

        // 2. Standalone .st files and any additional .TcPOU/.TcDUT/.TcGVL files under project root dirs
        val roots = runCatching { rootDirsProvider() }.getOrDefault(emptyList())
        for (root in roots) {
            val normalizedRoot = root.toAbsolutePath().normalize()
            if (!Files.isDirectory(normalizedRoot)) continue
            walkSourceFiles(normalizedRoot) { file ->
                val normalized = file.toAbsolutePath().normalize()
                result.putIfAbsent(normalizePathKey(normalized.toString()), normalized)
            }
        }

        return result.values.toList()
    }

    private fun indexDiskFileSafely(path: Path): TcFileSymbols? =
        try {
            val fileName = path.fileName?.toString().orEmpty()
            val tcKind = TcFileKind.fromFileName(fileName)
            if (tcKind != null) {
                diskParseCounter.incrementAndGet()
                TcSymbolIndex.indexXmlFile(path)
            } else if (fileName.endsWith(".st", ignoreCase = true)) {
                diskParseCounter.incrementAndGet()
                val normalized = path.toAbsolutePath().normalize()
                val mtime = runCatching { Files.getLastModifiedTime(normalized).toMillis() }.getOrDefault(0L)
                val content = Files.readString(normalized, StandardCharsets.UTF_8)
                TcSymbolIndex.indexStText(
                    stText = content,
                    filePath = normalized.toString(),
                    fileKind = null,
                    objectNameHint = null,
                    qualifiedOnlyHint = false,
                    modificationStamp = mtime,
                )
            } else {
                null
            }
        } catch (e: Throwable) {
            onIndexError(path, e)
            null
        }

    private fun rebuildSnapshotLocked() {
        val effectiveFiles = LinkedHashMap<String, TcFileSymbols>(diskCache.size + liveBuffers.size)
        for ((key, value) in diskCache) {
            effectiveFiles[key] = value
        }
        for ((key, value) in liveBuffers) {
            effectiveFiles[key] = value
        }

        val sortedEntries = effectiveFiles.entries.sortedBy { it.key }

        val filesByPathKey = LinkedHashMap<String, TcFileSymbols>(sortedEntries.size)
        val typesByLowerName = LinkedHashMap<String, TcTypeSymbol>()
        val allTypes = mutableListOf<TcTypeSymbol>()
        val gvlsByLowerName = LinkedHashMap<String, TcTypeSymbol>()
        val unqualifiedGlobalsByLowerName = LinkedHashMap<String, TcVariableSymbol>()
        val qualifiedOnlyGlobalOwnersByLowerName = LinkedHashMap<String, TcTypeSymbol>()
        val allGlobalsIncludingQualified = mutableListOf<TcVariableSymbol>()
        val unqualifiedGlobals = mutableListOf<TcVariableSymbol>()
        val unqualifiedEnumValuesByLowerName = LinkedHashMap<String, TcEnumValueSymbol>()
        val qualifiedOnlyEnumOwnersByLowerName = LinkedHashMap<String, TcTypeSymbol>()
        val fileByLowerObjectName = LinkedHashMap<String, String>()

        for ((pathKey, fileSymbols) in sortedEntries) {
            filesByPathKey[pathKey] = fileSymbols

            val fileGvlsByLowerName = HashMap<String, TcTypeSymbol>()
            for (type in fileSymbols.types) {
                val lowerName = type.name.lowercase(Locale.ROOT)
                typesByLowerName.putIfAbsent(lowerName, type)
                allTypes.add(type)
                if (fileSymbols.filePath.isNotEmpty() && fileSymbols.filePath != TcBuiltinCatalog.BUILTIN_FILE_PATH) {
                    fileByLowerObjectName.putIfAbsent(lowerName, fileSymbols.filePath)
                }

                when (type.kind) {
                    TcSymbolKind.GVL -> {
                        gvlsByLowerName.putIfAbsent(lowerName, type)
                        fileGvlsByLowerName[lowerName] = type
                    }

                    TcSymbolKind.ENUM -> {
                        for (enumValue in type.enumValues) {
                            val valLower = enumValue.name.lowercase(Locale.ROOT)
                            if (type.qualifiedOnly) {
                                qualifiedOnlyEnumOwnersByLowerName.putIfAbsent(valLower, type)
                            } else {
                                unqualifiedEnumValuesByLowerName.putIfAbsent(valLower, enumValue)
                            }
                        }
                    }

                    else -> Unit
                }
            }

            // Fallback mapping from file basename (without extension) -> file path
            val baseObjectName = TcSymbolIndex.deriveObjectNameFromPath(fileSymbols.filePath)
            if (baseObjectName.isNotEmpty() &&
                fileSymbols.filePath.isNotEmpty() &&
                fileSymbols.filePath != TcBuiltinCatalog.BUILTIN_FILE_PATH
            ) {
                fileByLowerObjectName.putIfAbsent(baseObjectName.lowercase(Locale.ROOT), fileSymbols.filePath)
            }

            val singleGvlInFile = if (fileGvlsByLowerName.size == 1) fileGvlsByLowerName.values.first() else null
            for (globalVar in fileSymbols.globalVariables) {
                allGlobalsIncludingQualified.add(globalVar)
                val ownerGvl = globalVar.ownerName
                    ?.lowercase(Locale.ROOT)
                    ?.let { fileGvlsByLowerName[it] }
                    ?: singleGvlInFile

                val varLower = globalVar.name.lowercase(Locale.ROOT)
                if (ownerGvl != null && ownerGvl.qualifiedOnly) {
                    qualifiedOnlyGlobalOwnersByLowerName.putIfAbsent(varLower, ownerGvl)
                } else {
                    unqualifiedGlobals.add(globalVar)
                    unqualifiedGlobalsByLowerName.putIfAbsent(varLower, globalVar)
                }
            }
        }

        snapshot = IndexSnapshot(
            filesByPathKey = filesByPathKey,
            typesByLowerName = typesByLowerName,
            allTypes = allTypes,
            gvlsByLowerName = gvlsByLowerName,
            unqualifiedGlobalsByLowerName = unqualifiedGlobalsByLowerName,
            qualifiedOnlyGlobalOwnersByLowerName = qualifiedOnlyGlobalOwnersByLowerName,
            allGlobalsIncludingQualified = allGlobalsIncludingQualified,
            unqualifiedGlobals = unqualifiedGlobals,
            unqualifiedEnumValuesByLowerName = unqualifiedEnumValuesByLowerName,
            qualifiedOnlyEnumOwnersByLowerName = qualifiedOnlyEnumOwnersByLowerName,
            fileByLowerObjectName = fileByLowerObjectName,
        )
    }

    private class IndexSnapshot(
        val filesByPathKey: Map<String, TcFileSymbols>,
        val typesByLowerName: Map<String, TcTypeSymbol>,
        val allTypes: List<TcTypeSymbol>,
        val gvlsByLowerName: Map<String, TcTypeSymbol>,
        val unqualifiedGlobalsByLowerName: Map<String, TcVariableSymbol>,
        val qualifiedOnlyGlobalOwnersByLowerName: Map<String, TcTypeSymbol>,
        val allGlobalsIncludingQualified: List<TcVariableSymbol>,
        val unqualifiedGlobals: List<TcVariableSymbol>,
        val unqualifiedEnumValuesByLowerName: Map<String, TcEnumValueSymbol>,
        val qualifiedOnlyEnumOwnersByLowerName: Map<String, TcTypeSymbol>,
        val fileByLowerObjectName: Map<String, String>,
    ) {
        companion object {
            val EMPTY = IndexSnapshot(
                filesByPathKey = emptyMap(),
                typesByLowerName = emptyMap(),
                allTypes = emptyList(),
                gvlsByLowerName = emptyMap(),
                unqualifiedGlobalsByLowerName = emptyMap(),
                qualifiedOnlyGlobalOwnersByLowerName = emptyMap(),
                allGlobalsIncludingQualified = emptyList(),
                unqualifiedGlobals = emptyList(),
                unqualifiedEnumValuesByLowerName = emptyMap(),
                qualifiedOnlyEnumOwnersByLowerName = emptyMap(),
                fileByLowerObjectName = emptyMap(),
            )
        }
    }

    companion object {
        private const val MAX_SCAN_DEPTH = 10

        private val POINTER_OR_REF_PREFIX_REGEX = Regex(
            """^(?:POINTER|REFERENCE)\s+TO\s+""",
            RegexOption.IGNORE_CASE,
        )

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

        internal fun unwrapVariableTypeName(rawTypeName: String): String {
            var current = rawTypeName.trim()
            if (current.isEmpty()) return ""

            while (true) {
                val ptrOrRefMatch = POINTER_OR_REF_PREFIX_REGEX.find(current)
                if (ptrOrRefMatch != null) {
                    current = current.substring(ptrOrRefMatch.range.last + 1).trim()
                    continue
                }

                val unwrappedArray = stripArrayOfPrefix(current)
                if (unwrappedArray != null) {
                    current = unwrappedArray.trim()
                    continue
                }

                break
            }

            val upper = current.uppercase(Locale.ROOT)
            if (upper.startsWith("STRING(") || upper.startsWith("STRING[") ||
                upper.startsWith("STRING (") || upper.startsWith("STRING [")
            ) {
                return "STRING"
            }
            if (upper.startsWith("WSTRING(") || upper.startsWith("WSTRING[") ||
                upper.startsWith("WSTRING (") || upper.startsWith("WSTRING [")
            ) {
                return "WSTRING"
            }

            val parenIdx = current.indexOf('(')
            if (parenIdx > 0) {
                val base = current.substring(0, parenIdx).trim()
                if (base.isNotEmpty()) {
                    current = base
                }
            }
            return current
        }

        private fun stripArrayOfPrefix(typeText: String): String? {
            if (!typeText.startsWith("ARRAY", ignoreCase = true)) return null
            var i = 5
            while (i < typeText.length && typeText[i].isWhitespace()) i++
            if (i >= typeText.length || typeText[i] != '[') return null

            var depth = 0
            while (i < typeText.length) {
                when (typeText[i]) {
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            i++
                            break
                        }
                    }
                }
                i++
            }
            if (depth != 0) return null

            while (i < typeText.length && typeText[i].isWhitespace()) i++
            if (i + 2 > typeText.length || !typeText.regionMatches(i, "OF", 0, 2, ignoreCase = true)) return null
            i += 2
            if (i >= typeText.length || !typeText[i].isWhitespace()) return null
            while (i < typeText.length && typeText[i].isWhitespace()) i++
            return if (i < typeText.length) typeText.substring(i) else null
        }

        internal fun isWindowsOs(): Boolean =
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

        internal fun normalizePathKey(filePath: String): String {
            val trimmed = filePath.trim()
            if (trimmed.isEmpty()) return ""
            val resolved = if (trimmed.contains("://") || trimmed.startsWith("<")) {
                trimmed
            } else {
                parsePathOrNull(trimmed)?.toString() ?: trimmed
            }
            val slashNormalized = resolved.replace('\\', '/')
            return if (isWindowsOs()) slashNormalized.lowercase(Locale.ROOT) else slashNormalized
        }

        internal fun isSupportedSourceFile(path: Path): Boolean {
            val fileName = path.fileName?.toString().orEmpty()
            return TcFileKind.fromFileName(fileName) != null || fileName.endsWith(".st", ignoreCase = true)
        }

        private fun parsePathOrNull(pathString: String): Path? =
            try {
                Path.of(pathString).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }

        internal fun walkSourceFiles(rootDir: Path, onSourceFile: (Path) -> Unit) {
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
                                val dirName = dir.fileName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                                if (dirName in IGNORED_DIRECTORY_NAMES) {
                                    return FileVisitResult.SKIP_SUBTREE
                                }
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(
                            file: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (attrs.isRegularFile && isSupportedSourceFile(file)) {
                                onSourceFile(file)
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(
                            file: Path,
                            exc: IOException,
                        ): FileVisitResult = FileVisitResult.CONTINUE
                    },
                )
            } catch (_: IOException) {
                // Ignore unreadable directory trees gracefully.
            }
        }

        private fun symbolPrefixComparator(prefix: String): Comparator<TcTypeSymbol> =
            compareByDescending<TcTypeSymbol> { prefix.isNotEmpty() && it.name.equals(prefix, ignoreCase = true) }
                .thenBy { it.name.lowercase(Locale.ROOT) }
    }
}

/**
 * Project-level IntelliJ service providing project-wide TwinCAT 3.1 Structured Text symbol resolution
 * (POUs, DUTs, GVLs, Interfaces, `qualified_only` semantics, `EXTENDS` inheritance, live editor overlays,
 * and [TcBuiltinCatalog] built-in functions/FBs/types).
 */
@Service(Service.Level.PROJECT)
class TcSymbolService(private val project: Project) {

    /** Underlying standalone symbol store delegate. */
    val store: TcProjectSymbolStore = TcProjectSymbolStore(
        rootDirsProvider = { resolveProjectRootDirs() },
        plcProjectsProvider = { TcProjectService.getInstance(project).discoverPlcProjects() },
        onIndexError = { path, err ->
            LOG.warn("Failed to index TwinCAT Structured Text file: $path", err)
        },
    )

    @JvmOverloads
    fun updateFromProjectedSt(
        filePath: String,
        stText: String,
        modificationStamp: Long = System.currentTimeMillis(),
    ) = store.updateFromProjectedSt(filePath, stText, modificationStamp)

    fun updateLiveBuffer(filePath: String, stText: String) = store.updateLiveBuffer(filePath, stText)

    fun clearLiveBuffer(filePath: String) = store.clearLiveBuffer(filePath)

    fun invalidate(filePath: String) = store.invalidate(filePath)

    fun refreshFile(path: Path) = store.refreshFile(path)

    fun removeFile(path: Path) = store.removeFile(path)

    fun removeFile(filePath: String) = store.removeFile(filePath)

    fun indexProjectFiles(files: Collection<Path>) = store.indexProjectFiles(files)

    @JvmOverloads
    fun indexProject(targetProject: Project = project) {
        if (targetProject === project) {
            refreshAll()
            return
        }
        val projectService = TcProjectService.getInstance(targetProject)
        projectService.refresh()
        val discovered = LinkedHashMap<String, Path>()
        for (plcProject in projectService.discoverPlcProjects()) {
            for (fileRef in plcProject.files) {
                val absStr = fileRef.absolutePath ?: continue
                val p = runCatching { Path.of(absStr).toAbsolutePath().normalize() }.getOrNull() ?: continue
                if (Files.isRegularFile(p) && TcProjectSymbolStore.isSupportedSourceFile(p)) {
                    discovered.putIfAbsent(TcProjectSymbolStore.normalizePathKey(p.toString()), p)
                }
            }
        }
        val basePath = targetProject.basePath?.takeIf { it.isNotBlank() }
        if (basePath != null) {
            val root = runCatching { Path.of(basePath).toAbsolutePath().normalize() }.getOrNull()
            if (root != null && Files.isDirectory(root)) {
                TcProjectSymbolStore.walkSourceFiles(root) { file ->
                    val normalized = file.toAbsolutePath().normalize()
                    discovered.putIfAbsent(TcProjectSymbolStore.normalizePathKey(normalized.toString()), normalized)
                }
            }
        }
        store.indexProjectFiles(discovered.values)
    }

    fun refreshAll() {
        TcProjectService.getInstance(project).refresh()
        store.refreshAll()
    }

    fun getFileSymbols(filePath: String): TcFileSymbols? = store.getFileSymbols(filePath)

    fun getAllFileSymbols(): List<TcFileSymbols> = store.getAllFileSymbols()

    fun findType(name: String): TcTypeSymbol? = store.findType(name)

    @JvmOverloads
    fun findAllTypes(includeBuiltins: Boolean = false): List<TcTypeSymbol> = store.findAllTypes(includeBuiltins)

    @JvmOverloads
    fun findGlobalVariables(includeQualifiedOnly: Boolean = false): List<TcVariableSymbol> =
        store.findGlobalVariables(includeQualifiedOnly)

    fun findGlobalVariables(name: String?): List<TcVariableSymbol> =
        store.findGlobalVariables(name)

    fun findGvl(name: String): TcTypeSymbol? = store.findGvl(name)

    fun isQualifiedOnlyGvl(name: String): Boolean = store.isQualifiedOnlyGvl(name)

    fun findGlobalVariableInGvl(gvlName: String, varName: String): TcVariableSymbol? =
        store.findGlobalVariableInGvl(gvlName, varName)

    fun resolveQualifiedGvlMember(gvlName: String, memberName: String): TcVariableSymbol? =
        store.resolveQualifiedGvlMember(gvlName, memberName)

    fun findUnqualifiedGlobalVariable(varName: String): TcVariableSymbol? =
        store.findUnqualifiedGlobalVariable(varName)

    fun resolveUnqualifiedGlobal(name: String): List<TcVariableSymbol> =
        store.resolveUnqualifiedGlobal(name)

    fun resolveVariableType(typeName: String): String =
        store.resolveVariableType(typeName)

    fun findQualifiedOnlyGlobalOwner(varName: String): TcTypeSymbol? =
        store.findQualifiedOnlyGlobalOwner(varName)

    fun findUnqualifiedEnumValue(valueName: String): TcEnumValueSymbol? =
        store.findUnqualifiedEnumValue(valueName)

    fun findQualifiedOnlyEnumOwner(valueName: String): TcTypeSymbol? =
        store.findQualifiedOnlyEnumOwner(valueName)

    fun resolveMember(ownerTypeName: String, memberName: String): TcResolvedMember? =
        store.resolveMember(ownerTypeName, memberName)

    fun getMembersOf(ownerTypeName: String): List<TcResolvedMember> =
        store.getMembersOf(ownerTypeName)

    fun getAllMembers(ownerTypeName: String): List<TcResolvedMember> =
        store.getAllMembers(ownerTypeName)

    @JvmOverloads
    fun findMemberInType(
        ownerTypeName: String,
        memberName: String,
        includeInherited: Boolean = true,
    ): TcResolvedMember? = store.findMemberInType(ownerTypeName, memberName, includeInherited)

    @JvmOverloads
    fun findVisibleSymbolsInScope(
        pouName: String? = null,
        memberName: String? = null,
        includeBuiltins: Boolean = true,
    ): TcVisibleScopeSymbols = store.findVisibleSymbolsInScope(pouName, memberName, includeBuiltins)

    fun findSymbolsByPrefix(prefix: String): List<TcTypeSymbol> =
        store.findSymbolsByPrefix(prefix)

    fun findFileForObjectName(objectName: String): String? =
        store.findFileForObjectName(objectName)

    private fun resolveProjectRootDirs(): List<Path> {
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return emptyList()
        return try {
            val dir = Path.of(basePath).toAbsolutePath().normalize()
            if (Files.isDirectory(dir)) listOf(dir) else emptyList()
        } catch (_: InvalidPathException) {
            emptyList()
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(TcSymbolService::class.java)

        /** Retrieves the project-scoped [TcSymbolService] instance for [project]. */
        fun getInstance(project: Project): TcSymbolService = project.service()
    }
}
