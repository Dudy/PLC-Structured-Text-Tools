package de.podolak.tools.twincat.st.settings

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinReg
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale

/**
 * Windows Registry root hives queried during TwinCAT 3.1 toolchain discovery.
 */
enum class WindowsRegistryRoot {
    HKCR,
    HKLM,
    HKCU,
}

/**
 * Result of auto-detecting local Beckhoff TwinCAT 3.1 (Build 4026 & 4024) toolchain artifacts.
 */
data class DetectedToolchain(
    val dteProgIds: List<String>,
    val devenvPaths: List<String>,
    val tcAdsDllPaths: List<String>,
    val twinCatInstallRoot: String?,
) {
    val preferredDteProgId: String?
        get() = dteProgIds.firstOrNull()

    val preferredDevenvPath: String?
        get() = devenvPaths.firstOrNull()

    val preferredTcXaeShellPath: String?
        get() = devenvPaths.firstOrNull { it.endsWith("TcXaeShell.exe", ignoreCase = true) }

    val preferredVisualStudioDevenvPath: String?
        get() = devenvPaths.firstOrNull { it.endsWith("devenv.exe", ignoreCase = true) }

    val preferredTcAdsDllPath: String?
        get() = tcAdsDllPaths.firstOrNull()

    val hasDetectedAny: Boolean
        get() = dteProgIds.isNotEmpty() ||
            devenvPaths.isNotEmpty() ||
            tcAdsDllPaths.isNotEmpty() ||
            twinCatInstallRoot != null
}

/**
 * Auto-discovers TwinCAT 3.1 (Build 4026 & 4024) XAE shells, Visual Studio `devenv.exe`,
 * COM DTE ProgIDs, and native x64 `TcAdsDll.dll` locations on Windows.
 *
 * File system, environment variable, and Windows Registry lookups are injectable to allow
 * deterministic unit testing without touching host machine state.
 */
class ToolchainAutoDetector(
    private val fileExists: (Path) -> Boolean = { path -> Files.isRegularFile(path) },
    private val directoryExists: (Path) -> Boolean = { path -> Files.isDirectory(path) },
    private val envProvider: (String) -> String? = System::getenv,
    private val registryKeyExists: (WindowsRegistryRoot, String) -> Boolean = ::defaultRegistryKeyExists,
    private val registryStringReader: (WindowsRegistryRoot, String, String) -> String? = ::defaultRegistryStringReader,
) {

    /**
     * Scans registered DTE ProgIDs, `TcXaeShell.exe` / `devenv.exe` binaries, `TcAdsDll.dll`
     * libraries, and the TwinCAT 3.1 installation root.
     */
    fun detect(): DetectedToolchain {
        val dteProgIds = detectDteProgIds()
        val devenvPaths = detectDevenvPaths().map { it.toString() }
        val tcAdsDllPaths = detectTcAdsDllPaths().map { it.toString() }
        val twinCatInstallRoot = detectTwinCatInstallRoot(tcAdsDllPaths)
        return DetectedToolchain(
            dteProgIds = dteProgIds,
            devenvPaths = devenvPaths,
            tcAdsDllPaths = tcAdsDllPaths,
            twinCatInstallRoot = twinCatInstallRoot,
        )
    }

    /**
     * Resolves `TcAdsDll.dll` using [configuredPath] when present and existing, falling back to
     * auto-detected TwinCAT 3.1 (4026 & 4024) x64 standard locations.
     */
    fun resolveTcAdsDll(configuredPath: String): Path? {
        val overridePath = parsePathOrNull(configuredPath)
        if (overridePath != null && fileExists(overridePath)) {
            return overridePath
        }
        return detectTcAdsDllPaths().firstOrNull()
    }

    /**
     * Resolves `devenv.exe` or `TcXaeShell.exe` using [configuredPath] when present and existing,
     * falling back to auto-detected TcXaeShell 17.0 / VS 2022 / TcXaeShell 15.0 installations.
     */
    fun resolveDevenv(configuredPath: String): Path? {
        val overridePath = parsePathOrNull(configuredPath)
        if (overridePath != null && fileExists(overridePath)) {
            return overridePath
        }
        return detectDevenvPaths().firstOrNull()
    }

    /**
     * Resolves `TcXaeShell.exe` using [configuredPath] when present and existing, falling back to
     * auto-detected TcXaeShell 17.0 (4026) or 15.0 (4024) installations.
     */
    fun resolveTcXaeShell(configuredPath: String): Path? {
        val overridePath = parsePathOrNull(configuredPath)
        if (overridePath != null && fileExists(overridePath)) {
            return overridePath
        }
        return detectDevenvPaths().firstOrNull { path ->
            path.fileName?.toString().equals("TcXaeShell.exe", ignoreCase = true)
        }
    }

    /**
     * Returns all preferred DTE ProgIDs registered in `HKEY_CLASSES_ROOT`, preserving priority order.
     */
    fun detectDteProgIds(): List<String> =
        PREFERRED_DTE_PROG_IDS.filter { progId ->
            registryKeyExists(WindowsRegistryRoot.HKCR, "$progId\\CLSID") ||
                registryKeyExists(WindowsRegistryRoot.HKCR, progId)
        }

    /**
     * Returns all existing `TcXaeShell.exe` and `devenv.exe` installations in priority order.
     */
    fun detectDevenvPaths(): List<Path> = devenvCandidatePaths().filter(fileExists)

    /**
     * Returns all existing x64 `TcAdsDll.dll` libraries in priority order.
     */
    fun detectTcAdsDllPaths(): List<Path> = tcAdsDllCandidatePaths().filter(fileExists)

    /**
     * Builds the ordered, case-insensitively deduplicated search list for x64 `TcAdsDll.dll`
     * covering `%TWINCAT3DIR%`, registry roots, TwinCAT 3.1 Build 4026, Build 4024, and System32.
     */
    fun tcAdsDllCandidatePaths(): List<Path> {
        val candidates = mutableListOf<Path>()

        parsePathOrNull(envProvider(ENV_TWINCAT3DIR))?.let { envDir ->
            candidates.addAll(tcAdsDllPathsRelativeToRoot(envDir))
        }

        for (regDir in readTwinCatRegistryRoots()) {
            candidates.addAll(tcAdsDllPathsRelativeToRoot(regDir))
        }

        for (pfX86 in programFilesX86Roots()) {
            candidates.add(pfX86.resolve("""Beckhoff\TwinCAT\Common64\TcAdsDll.dll""").normalize())
        }
        for (pf in programFilesRoots()) {
            candidates.add(pf.resolve("""Beckhoff\TwinCAT\Common64\TcAdsDll.dll""").normalize())
            candidates.add(pf.resolve("""Beckhoff\TwinCAT\3.1\Components\Base\TcAdsDll.dll""").normalize())
        }
        for (pfX86 in programFilesX86Roots()) {
            candidates.add(pfX86.resolve("""Beckhoff\TwinCAT\3.1\Components\Base\TcAdsDll.dll""").normalize())
        }
        for (pf in programFilesRoots()) {
            candidates.add(pf.resolve("""Beckhoff\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll""").normalize())
        }
        for (pfX86 in programFilesX86Roots()) {
            candidates.add(pfX86.resolve("""Beckhoff\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll""").normalize())
        }

        for (standard in STANDARD_LEGACY_TC_ADS_DLL_PATHS) {
            parsePathOrNull(standard)?.let(candidates::add)
        }

        return deduplicatePaths(candidates)
    }

    /**
     * Builds the ordered, case-insensitively deduplicated search list for `TcXaeShell.exe`
     * (17.0 / 15.0) and Visual Studio 2022 `devenv.exe` (Enterprise / Professional / Community)
     * across both `Program Files` and `Program Files (x86)`.
     */
    fun devenvCandidatePaths(): List<Path> {
        val candidates = mutableListOf<Path>()
        val pfRoots = programFilesRoots()
        val pfX86Roots = programFilesX86Roots()
        val allProgramFilesRoots = deduplicatePaths(pfRoots + pfX86Roots)
        val x86FirstRoots = deduplicatePaths(pfX86Roots + pfRoots)

        // TwinCAT 3.1.4026 TcXaeShell (VS 2022 Isolated Shell / 17.0)
        for (root in allProgramFilesRoots) {
            candidates.add(root.resolve("""Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe""").normalize())
            candidates.add(root.resolve("""Beckhoff\TcXaeShell\17.0\Common7\IDE\TcXaeShell.exe""").normalize())
        }

        // Visual Studio 2022 (Enterprise, Professional, Community)
        for (root in allProgramFilesRoots) {
            for (edition in VS_2022_EDITIONS) {
                candidates.add(root.resolve("""Microsoft Visual Studio\2022\$edition\Common7\IDE\devenv.exe""").normalize())
            }
        }

        // TwinCAT 3.1.4024 TcXaeShell (VS 2017 Isolated Shell / 15.0)
        for (root in x86FirstRoots) {
            candidates.add(root.resolve("""Beckhoff\TcXaeShell\15.0\Common7\IDE\TcXaeShell.exe""").normalize())
        }

        return deduplicatePaths(candidates)
    }

    private fun detectTwinCatInstallRoot(detectedTcAdsDllPaths: List<String>): String? {
        parsePathOrNull(envProvider(ENV_TWINCAT3DIR))?.let { envDir ->
            if (directoryExists(envDir) || hasTcAdsDllRelativeToRoot(envDir)) {
                return envDir.toString()
            }
        }

        for (regDir in readTwinCatRegistryRoots()) {
            if (directoryExists(regDir) || hasTcAdsDllRelativeToRoot(regDir)) {
                return regDir.toString()
            }
        }

        val standardRoots = buildList {
            for (pfX86 in programFilesX86Roots()) {
                add(pfX86.resolve("""Beckhoff\TwinCAT\3.1""").normalize())
            }
            for (pf in programFilesRoots()) {
                add(pf.resolve("""Beckhoff\TwinCAT\3.1""").normalize())
            }
            parsePathOrNull("""C:\TwinCAT\3.1""")?.let(::add)
        }
        for (candidate in deduplicatePaths(standardRoots)) {
            if (directoryExists(candidate)) {
                return candidate.toString()
            }
        }

        for (dllPathString in detectedTcAdsDllPaths) {
            val dllPath = parsePathOrNull(dllPathString) ?: continue
            val inferred = inferTwinCatRootFromDll(dllPath)
            if (inferred != null) {
                return inferred.toString()
            }
        }

        return null
    }

    private fun tcAdsDllPathsRelativeToRoot(rootDir: Path): List<Path> = listOf(
        rootDir.resolve("..").resolve("Common64").resolve("TcAdsDll.dll").normalize(),
        rootDir.resolve("Components").resolve("Base").resolve("TcAdsDll.dll").normalize(),
        rootDir.resolve("..").resolve("AdsApi").resolve("TcAdsDll").resolve("x64").resolve("TcAdsDll.dll").normalize(),
    )

    private fun hasTcAdsDllRelativeToRoot(rootDir: Path): Boolean =
        tcAdsDllPathsRelativeToRoot(rootDir).any(fileExists)

    private fun readTwinCatRegistryRoots(): List<Path> {
        val roots = mutableListOf<Path>()
        for ((subKey, valueName) in TWINCAT_REGISTRY_LOCATIONS) {
            val raw = registryStringReader(WindowsRegistryRoot.HKLM, subKey, valueName)
            parsePathOrNull(raw)?.let(roots::add)
        }
        return deduplicatePaths(roots)
    }

    private fun programFilesRoots(): List<Path> = deduplicatePaths(
        listOfNotNull(
            parsePathOrNull(envProvider(ENV_PROGRAM_FILES)),
            parsePathOrNull(DEFAULT_PROGRAM_FILES),
        ),
    )

    private fun programFilesX86Roots(): List<Path> = deduplicatePaths(
        listOfNotNull(
            parsePathOrNull(envProvider(ENV_PROGRAM_FILES_X86)),
            parsePathOrNull(DEFAULT_PROGRAM_FILES_X86),
        ),
    )

    private fun inferTwinCatRootFromDll(dllPath: Path): Path? {
        val parent = dllPath.parent ?: return null
        val parentName = parent.fileName?.toString() ?: return null

        // ...\Common64\TcAdsDll.dll -> ...\TwinCAT
        if (parentName.equals("Common64", ignoreCase = true)) {
            return parent.parent?.normalize()
        }

        // ...\3.1\Components\Base\TcAdsDll.dll -> ...\3.1
        if (parentName.equals("Base", ignoreCase = true)) {
            val componentsDir = parent.parent
            if (componentsDir?.fileName?.toString().equals("Components", ignoreCase = true)) {
                return componentsDir?.parent?.normalize()
            }
        }

        // ...\AdsApi\TcAdsDll\x64\TcAdsDll.dll -> ...\TwinCAT
        if (parentName.equals("x64", ignoreCase = true)) {
            val tcAdsDllDir = parent.parent
            val adsApiDir = tcAdsDllDir?.parent
            if (tcAdsDllDir?.fileName?.toString().equals("TcAdsDll", ignoreCase = true) &&
                adsApiDir?.fileName?.toString().equals("AdsApi", ignoreCase = true)
            ) {
                return adsApiDir?.parent?.normalize()
            }
        }

        return null
    }

    private fun deduplicatePaths(paths: List<Path>): List<Path> {
        val seen = LinkedHashSet<String>(paths.size)
        val result = ArrayList<Path>(paths.size)
        for (path in paths) {
            val normalized = path.normalize()
            val key = normalized.toString().lowercase(Locale.ROOT)
            if (seen.add(key)) {
                result.add(normalized)
            }
        }
        return result
    }

    companion object {
        const val ENV_TWINCAT3DIR: String = "TWINCAT3DIR"
        const val ENV_PROGRAM_FILES: String = "ProgramFiles"
        const val ENV_PROGRAM_FILES_X86: String = "ProgramFiles(x86)"

        const val DEFAULT_PROGRAM_FILES: String = """C:\Program Files"""
        const val DEFAULT_PROGRAM_FILES_X86: String = """C:\Program Files (x86)"""

        val PREFERRED_DTE_PROG_IDS: List<String> = listOf(
            "TcXaeShell.DTE.17.0",
            "VisualStudio.DTE.17.0",
            "TcXaeShell.DTE.15.0",
        )

        private val VS_2022_EDITIONS: List<String> = listOf(
            "Enterprise",
            "Professional",
            "Community",
        )

        private val STANDARD_LEGACY_TC_ADS_DLL_PATHS: List<String> = listOf(
            """C:\TwinCAT\Common64\TcAdsDll.dll""",
            """C:\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll""",
            """C:\Windows\System32\TcAdsDll.dll""",
        )

        private val TWINCAT_REGISTRY_LOCATIONS: List<Pair<String, String>> = listOf(
            """SOFTWARE\Beckhoff\TwinCAT3\3.1""" to "TwinCATDir",
            """SOFTWARE\WOW6432Node\Beckhoff\TwinCAT3\3.1""" to "TwinCATDir",
            """SOFTWARE\Beckhoff\TwinCAT3""" to "TwinCATDir",
            """SOFTWARE\WOW6432Node\Beckhoff\TwinCAT3""" to "TwinCATDir",
        )

        fun detect(): DetectedToolchain = ToolchainAutoDetector().detect()

        fun resolveTcAdsDll(configuredPath: String = ""): Path? =
            ToolchainAutoDetector().resolveTcAdsDll(configuredPath)

        fun resolveDevenv(configuredPath: String = ""): Path? =
            ToolchainAutoDetector().resolveDevenv(configuredPath)

        fun resolveTcXaeShell(configuredPath: String = ""): Path? =
            ToolchainAutoDetector().resolveTcXaeShell(configuredPath)

        internal fun parsePathOrNull(raw: String?): Path? {
            val cleaned = raw?.trim()?.trim('"')?.trim() ?: return null
            if (cleaned.isEmpty()) return null
            return try {
                Path.of(cleaned).normalize()
            } catch (_: InvalidPathException) {
                null
            }
        }

        private fun toWinRegHkey(root: WindowsRegistryRoot): WinReg.HKEY = when (root) {
            WindowsRegistryRoot.HKCR -> WinReg.HKEY_CLASSES_ROOT
            WindowsRegistryRoot.HKLM -> WinReg.HKEY_LOCAL_MACHINE
            WindowsRegistryRoot.HKCU -> WinReg.HKEY_CURRENT_USER
        }

        private fun defaultRegistryKeyExists(root: WindowsRegistryRoot, subKey: String): Boolean {
            if (!Platform.isWindows()) return false
            val hkey = toWinRegHkey(root)
            return try {
                Advapi32Util.registryKeyExists(hkey, subKey, WinNT.KEY_WOW64_64KEY) ||
                    Advapi32Util.registryKeyExists(hkey, subKey, WinNT.KEY_WOW64_32KEY) ||
                    Advapi32Util.registryKeyExists(hkey, subKey)
            } catch (_: Throwable) {
                false
            }
        }

        private fun defaultRegistryStringReader(
            root: WindowsRegistryRoot,
            subKey: String,
            valueName: String,
        ): String? {
            if (!Platform.isWindows()) return null
            val hkey = toWinRegHkey(root)
            val views = intArrayOf(WinNT.KEY_WOW64_64KEY, WinNT.KEY_WOW64_32KEY, 0)
            for (view in views) {
                try {
                    if (Advapi32Util.registryValueExists(hkey, subKey, valueName, view)) {
                        val value = Advapi32Util.registryGetStringValue(hkey, subKey, valueName, view)
                        if (!value.isNullOrBlank()) {
                            return value
                        }
                    }
                } catch (_: Throwable) {
                    // Try next registry view.
                }
            }
            return null
        }
    }
}
