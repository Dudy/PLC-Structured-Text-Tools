package de.podolak.tools.twincat.st.settings

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.options.ConfigurationException
import com.intellij.util.xmlb.XmlSerializer
import de.podolak.tools.twincat.st.ads.AdsConnectionConfig
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsTransportMode
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.util.Locale

class ToolchainAutoDetectorTest {

    private fun fakeDetector(
        existingFiles: Set<String> = emptySet(),
        existingDirs: Set<String> = emptySet(),
        env: Map<String, String> = emptyMap(),
        existingRegistryKeys: Set<Pair<WindowsRegistryRoot, String>> = emptySet(),
        registryStrings: Map<Triple<WindowsRegistryRoot, String, String>, String> = emptyMap(),
    ): ToolchainAutoDetector {
        val normalizedFiles = existingFiles.map { Path.of(it).normalize().toString().lowercase(Locale.ROOT) }.toSet()
        val normalizedDirs = existingDirs.map { Path.of(it).normalize().toString().lowercase(Locale.ROOT) }.toSet()
        val normalizedRegKeys = existingRegistryKeys.map { (root, key) -> root to key.lowercase(Locale.ROOT) }.toSet()
        val normalizedRegStrings = registryStrings.entries.associate { (triple, value) ->
            Triple(triple.first, triple.second.lowercase(Locale.ROOT), triple.third.lowercase(Locale.ROOT)) to value
        }

        return ToolchainAutoDetector(
            fileExists = { path -> path.normalize().toString().lowercase(Locale.ROOT) in normalizedFiles },
            directoryExists = { path -> path.normalize().toString().lowercase(Locale.ROOT) in normalizedDirs },
            envProvider = { key -> env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value },
            registryKeyExists = { root, subKey -> (root to subKey.lowercase(Locale.ROOT)) in normalizedRegKeys },
            registryStringReader = { root, subKey, valueName ->
                normalizedRegStrings[Triple(root, subKey.lowercase(Locale.ROOT), valueName.lowercase(Locale.ROOT))]
            },
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll""",
            """C:\Program Files\Beckhoff\TwinCAT\3.1\Components\Base\TcAdsDll.dll""",
            """C:\Program Files\Beckhoff\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll""",
            """C:\TwinCAT\Common64\TcAdsDll.dll""",
            """C:\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll""",
            """C:\Windows\System32\TcAdsDll.dll""",
        ],
    )
    fun `detects every TwinCAT 3_1 4026 and 4024 standard TcAdsDll path`(expectedDllPath: String) {
        val detector = fakeDetector(existingFiles = setOf(expectedDllPath))

        val detected = detector.detect()
        val resolved = detector.resolveTcAdsDll("")

        assertEquals(listOf(expectedDllPath), detected.tcAdsDllPaths)
        assertEquals(expectedDllPath, detected.preferredTcAdsDllPath)
        assertEquals(Path.of(expectedDllPath).normalize(), resolved)
    }

    @Test
    fun `resolves TcAdsDll from TWINCAT3DIR environment variable with priority and deduplication`() {
        val customDll = """D:\Beckhoff\TwinCAT\Common64\TcAdsDll.dll"""
        val legacyDll = """C:\TwinCAT\Common64\TcAdsDll.dll"""
        val detector = fakeDetector(
            existingFiles = setOf(customDll, legacyDll),
            env = mapOf("TWINCAT3DIR" to """D:\Beckhoff\TwinCAT\3.1\"""),
        )

        val detected = detector.detect()

        assertEquals(listOf(customDll, legacyDll), detected.tcAdsDllPaths)
        assertEquals(Path.of(customDll), detector.resolveTcAdsDll(""))
        assertEquals("""D:\Beckhoff\TwinCAT\3.1""", detected.twinCatInstallRoot)

        // When TWINCAT3DIR points to standard C:\TwinCAT\3.1\, duplicate entry must be collapsed.
        val dedupDetector = fakeDetector(
            existingFiles = setOf(legacyDll),
            env = mapOf("TWINCAT3DIR" to """C:\TwinCAT\3.1\"""),
        )
        assertEquals(listOf(legacyDll), dedupDetector.detect().tcAdsDllPaths)
    }

    @Test
    fun `discovers TwinCAT install root and TcAdsDll via Windows Registry hook`() {
        val regDll = """E:\Industrial\TwinCAT\Common64\TcAdsDll.dll"""
        val detector = fakeDetector(
            existingFiles = setOf(regDll),
            registryStrings = mapOf(
                Triple(
                    WindowsRegistryRoot.HKLM,
                    """SOFTWARE\WOW6432Node\Beckhoff\TwinCAT3\3.1""",
                    "TwinCATDir",
                ) to """E:\Industrial\TwinCAT\3.1\""",
            ),
        )

        val detected = detector.detect()

        assertEquals("""E:\Industrial\TwinCAT\3.1""", detected.twinCatInstallRoot)
        assertEquals(listOf(regDll), detected.tcAdsDllPaths)
        assertEquals(Path.of(regDll), detector.resolveTcAdsDll(""))
    }

    @Test
    fun `prefers TwinCAT 4026 TcAdsDll paths ahead of 4024 and System32`() {
        val path4026Common64 = """C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll"""
        val path4026Base = """C:\Program Files\Beckhoff\TwinCAT\3.1\Components\Base\TcAdsDll.dll"""
        val path4026AdsApi = """C:\Program Files\Beckhoff\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll"""
        val path4024Common64 = """C:\TwinCAT\Common64\TcAdsDll.dll"""
        val path4024AdsApi = """C:\TwinCAT\AdsApi\TcAdsDll\x64\TcAdsDll.dll"""
        val pathSystem32 = """C:\Windows\System32\TcAdsDll.dll"""

        val detector = fakeDetector(
            existingFiles = setOf(
                pathSystem32,
                path4024AdsApi,
                path4024Common64,
                path4026AdsApi,
                path4026Base,
                path4026Common64,
            ),
        )

        val detected = detector.detect()

        assertEquals(
            listOf(
                path4026Common64,
                path4026Base,
                path4026AdsApi,
                path4024Common64,
                path4024AdsApi,
                pathSystem32,
            ),
            detected.tcAdsDllPaths,
        )
        assertEquals(Path.of(path4026Common64), detector.resolveTcAdsDll(""))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """C:\Program Files\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe""",
            """C:\Program Files (x86)\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe""",
            """C:\Program Files\Beckhoff\TcXaeShell\17.0\Common7\IDE\TcXaeShell.exe""",
            """C:\Program Files (x86)\Beckhoff\TcXaeShell\17.0\Common7\IDE\TcXaeShell.exe""",
            """C:\Program Files\Microsoft Visual Studio\2022\Enterprise\Common7\IDE\devenv.exe""",
            """C:\Program Files\Microsoft Visual Studio\2022\Professional\Common7\IDE\devenv.exe""",
            """C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\devenv.exe""",
            """C:\Program Files (x86)\Microsoft Visual Studio\2022\Enterprise\Common7\IDE\devenv.exe""",
            """C:\Program Files (x86)\Microsoft Visual Studio\2022\Professional\Common7\IDE\devenv.exe""",
            """C:\Program Files (x86)\Microsoft Visual Studio\2022\Community\Common7\IDE\devenv.exe""",
            """C:\Program Files (x86)\Beckhoff\TcXaeShell\15.0\Common7\IDE\TcXaeShell.exe""",
            """C:\Program Files\Beckhoff\TcXaeShell\15.0\Common7\IDE\TcXaeShell.exe""",
        ],
    )
    fun `detects every TcXaeShell and Visual Studio 2022 devenv standard path`(expectedExePath: String) {
        val detector = fakeDetector(existingFiles = setOf(expectedExePath))

        val detected = detector.detect()
        val resolved = detector.resolveDevenv("")

        assertEquals(listOf(expectedExePath), detected.devenvPaths)
        assertEquals(Path.of(expectedExePath).normalize(), resolved)
    }

    @Test
    fun `orders TcXaeShell 4026 before VS 2022 editions and TcXaeShell 4024`() {
        val shell4026 = """C:\Program Files\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe"""
        val vsPro = """C:\Program Files\Microsoft Visual Studio\2022\Professional\Common7\IDE\devenv.exe"""
        val vsCommunity = """C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\devenv.exe"""
        val shell4024 = """C:\Program Files (x86)\Beckhoff\TcXaeShell\15.0\Common7\IDE\TcXaeShell.exe"""

        val detector = fakeDetector(existingFiles = setOf(shell4024, vsCommunity, vsPro, shell4026))
        val detected = detector.detect()

        assertEquals(listOf(shell4026, vsPro, vsCommunity, shell4024), detected.devenvPaths)
        assertEquals(shell4026, detected.preferredTcXaeShellPath)
        assertEquals(vsPro, detected.preferredVisualStudioDevenvPath)
        assertEquals(Path.of(shell4026), detector.resolveDevenv(""))
        assertEquals(Path.of(shell4026), detector.resolveTcXaeShell(""))
    }

    @Test
    fun `detects registered DTE ProgIDs in preferred 4026-first order`() {
        val fullDetector = fakeDetector(
            existingRegistryKeys = setOf(
                WindowsRegistryRoot.HKCR to """TcXaeShell.DTE.15.0\CLSID""",
                WindowsRegistryRoot.HKCR to """VisualStudio.DTE.17.0\CLSID""",
                WindowsRegistryRoot.HKCR to """TcXaeShell.DTE.17.0\CLSID""",
            ),
        )
        assertEquals(
            listOf("TcXaeShell.DTE.17.0", "VisualStudio.DTE.17.0", "TcXaeShell.DTE.15.0"),
            fullDetector.detect().dteProgIds,
        )

        val partialDetector = fakeDetector(
            existingRegistryKeys = setOf(
                WindowsRegistryRoot.HKCR to "VisualStudio.DTE.17.0",
                WindowsRegistryRoot.HKCR to """TcXaeShell.DTE.15.0\CLSID""",
            ),
        )
        val partial = partialDetector.detect()
        assertEquals(listOf("VisualStudio.DTE.17.0", "TcXaeShell.DTE.15.0"), partial.dteProgIds)
        assertEquals("VisualStudio.DTE.17.0", partial.preferredDteProgId)
    }

    @Test
    fun `configured override paths win over standard paths and fall back safely when missing`() {
        val overrideDll = """D:\CustomTools\TcAdsDll.dll"""
        val standardDll = """C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll"""
        val overrideDevenv = """D:\CustomVS\devenv.exe"""
        val standardDevenv = """C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\devenv.exe"""

        val detector = fakeDetector(existingFiles = setOf(overrideDll, standardDll, overrideDevenv, standardDevenv))

        // Existing configured override wins even with surrounding whitespace/quotes
        assertEquals(Path.of(overrideDll), detector.resolveTcAdsDll("  \"$overrideDll\"  "))
        assertEquals(Path.of(overrideDevenv), detector.resolveDevenv("  \"$overrideDevenv\"  "))

        // Missing override falls back to standard auto-detected location
        assertEquals(Path.of(standardDll), detector.resolveTcAdsDll("""Z:\Missing\TcAdsDll.dll"""))
        assertEquals(Path.of(standardDevenv), detector.resolveDevenv("""Z:\Missing\devenv.exe"""))

        // Invalid path characters do not throw and still fall back cleanly
        assertEquals(Path.of(standardDll), detector.resolveTcAdsDll("C:\\bad<>path\\TcAdsDll.dll"))
        assertEquals(Path.of(standardDevenv), detector.resolveDevenv("C:\\bad|path\\devenv.exe"))
    }

    @Test
    fun `returns empty toolchain and null resolutions when no TwinCAT files exist`() {
        val emptyDetector = fakeDetector()

        val detected = emptyDetector.detect()

        assertEquals(DetectedToolchain(emptyList(), emptyList(), emptyList(), null), detected)
        assertFalse(detected.hasDetectedAny)
        assertNull(detected.preferredDteProgId)
        assertNull(detected.preferredDevenvPath)
        assertNull(detected.preferredTcAdsDllPath)
        assertNull(emptyDetector.resolveTcAdsDll(""))
        assertNull(emptyDetector.resolveTcAdsDll("""Z:\DoesNotExist\TcAdsDll.dll"""))
        assertNull(emptyDetector.resolveDevenv(""))
        assertNull(emptyDetector.resolveDevenv("""Z:\DoesNotExist\devenv.exe"""))
        assertNull(emptyDetector.resolveTcXaeShell(""))
    }

    @Test
    fun `System32 TcAdsDll alone does not falsely infer Windows directory as TwinCAT install root`() {
        val detector = fakeDetector(existingFiles = setOf("""C:\Windows\System32\TcAdsDll.dll"""))

        val detected = detector.detect()

        assertEquals(listOf("""C:\Windows\System32\TcAdsDll.dll"""), detected.tcAdsDllPaths)
        assertNull(detected.twinCatInstallRoot)
    }

    @Test
    fun `TcSettingsService persists, reloads in place, resets, and declares IntelliJ state metadata`() {
        val serviceAnnotation = TcSettingsService::class.java.getAnnotation(Service::class.java)
        assertNotNull(serviceAnnotation)
        assertTrue(Service.Level.APP in serviceAnnotation.value)

        val stateAnnotation = TcSettingsService::class.java.getAnnotation(State::class.java)
        assertNotNull(stateAnnotation)
        assertEquals("TwinCatStSettings", stateAnnotation.name)
        assertEquals(1, stateAnnotation.storages.size)
        assertEquals("twincat-st-plugin.xml", stateAnnotation.storages[0].value)

        val service = TcSettingsService()
        val initialRef = service.currentState
        assertSame(initialRef, service.state)
        assertEquals(TcSettingsState(), service.currentState)

        service.updateState {
            compilerBackendMode = CompilerBackendMode.XAE_HEADLESS
            preferRunningXaeRot = false
            xaeDteProgId = "VisualStudio.DTE.17.0"
            tcXaeShellPath = """C:\Program Files\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe"""
            devenvPath = """C:\Program Files\Microsoft Visual Studio\2022\Professional\Common7\IDE\devenv.exe"""
            buildConfiguration = "Release"
            buildTargetPlatform = "TwinCAT RT (x64)"
            buildTimeoutSeconds = 420
            reloadProjectBeforeBuild = true
            adsTransportMode = AdsTransportMode.TC_ADS_DLL_JNA
            adsAmsNetId = "5.80.201.232.1.1"
            adsHost = "192.168.10.25"
            adsTcpPort = 48899
            adsPlcPort = 852
            tcAdsDllPath = """C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll"""
            adsAutoConnectOnStartup = false
            showRawXmlEditorTab = false
            enforceVarBlockTopConvention = false
        }

        val xmlElement = XmlSerializer.serialize(service.state)
        val deserialized = XmlSerializer.deserialize(xmlElement, TcSettingsState::class.java)

        val restoredService = TcSettingsService()
        val restoredRef = restoredService.currentState
        restoredService.loadState(deserialized)

        // loadState copies into existing bean instance so cached state references remain valid
        assertSame(restoredRef, restoredService.currentState)
        assertEquals(service.currentState, restoredService.currentState)
        assertEquals(
            AdsConnectionConfig(
                amsNetId = "5.80.201.232.1.1",
                host = "192.168.10.25",
                tcpPort = 48899,
                plcPort = 852,
                loggerPort = AdsConstants.AMSPORT_LOGGER,
                transportMode = AdsTransportMode.TC_ADS_DLL_JNA,
                tcAdsDllPath = """C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll""",
            ),
            restoredService.currentState.toAdsConnectionConfig(),
        )

        restoredService.resetToDefaults()
        assertSame(restoredRef, restoredService.currentState)
        assertEquals(TcSettingsState(), restoredService.currentState)
    }

    @Test
    fun `TcSettingsConfigurable validates AMS NetID and handles Auto-Detect, apply, and reset`() {
        assertTrue(TcSettingsConfigurable.isValidAmsNetId("127.0.0.1.1.1"))
        assertTrue(TcSettingsConfigurable.isValidAmsNetId("5.80.201.232.1.1"))
        assertTrue(TcSettingsConfigurable.isValidAmsNetId("0.0.0.0.0.0"))
        assertTrue(TcSettingsConfigurable.isValidAmsNetId("255.255.255.255.255.255"))
        assertFalse(TcSettingsConfigurable.isValidAmsNetId(""))
        assertFalse(TcSettingsConfigurable.isValidAmsNetId("127.0.0.1"))
        assertFalse(TcSettingsConfigurable.isValidAmsNetId("127.0.0.256.1.1"))
        assertFalse(TcSettingsConfigurable.isValidAmsNetId("127.0.0.-1.1.1"))
        assertFalse(TcSettingsConfigurable.isValidAmsNetId("localhost.1.1"))

        val state = TcSettingsState()
        val detector = fakeDetector(
            existingFiles = setOf(
                """C:\Program Files\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe""",
                """C:\Program Files\Microsoft Visual Studio\2022\Professional\Common7\IDE\devenv.exe""",
                """C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll""",
            ),
            existingDirs = setOf("""C:\Program Files (x86)\Beckhoff\TwinCAT\3.1"""),
            existingRegistryKeys = setOf(
                WindowsRegistryRoot.HKCR to """TcXaeShell.DTE.17.0\CLSID""",
            ),
        )
        val configurable = TcSettingsConfigurable(
            settingsProvider = { state },
            toolchainDetector = detector,
        )

        assertEquals(TcSettingsConfigurable.CONFIGURABLE_ID, configurable.id)
        assertEquals("TwinCAT 3.1 Structured Text", configurable.displayName)
        assertFalse(configurable.isModified())

        val component = configurable.createComponent()
        assertNotNull(component)
        assertFalse(configurable.isModified())

        // Auto-detect populates UI fields and marks configurable modified until apply() or reset()
        val detected = configurable.triggerAutoDetectSync()
        assertTrue(detected.hasDetectedAny)
        assertTrue(configurable.isModified())

        // Reset discards unsaved auto-detected changes
        configurable.reset()
        assertFalse(configurable.isModified())
        assertEquals("", state.tcAdsDllPath)

        // Auto-detect followed by apply() persists detected values into TcSettingsState
        configurable.triggerAutoDetectSync()
        assertTrue(configurable.isModified())
        configurable.apply()
        assertFalse(configurable.isModified())
        assertEquals("TcXaeShell.DTE.17.0", state.xaeDteProgId)
        assertEquals("""C:\Program Files\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe""", state.tcXaeShellPath)
        assertEquals("""C:\Program Files\Microsoft Visual Studio\2022\Professional\Common7\IDE\devenv.exe""", state.devenvPath)
        assertEquals("""C:\Program Files (x86)\Beckhoff\TwinCAT\Common64\TcAdsDll.dll""", state.tcAdsDllPath)

        // Invalid AMS NetID is rejected on apply()
        state.adsAmsNetId = "invalid-net-id"
        configurable.reset()
        assertThrows(ConfigurationException::class.java) {
            configurable.apply()
        }

        configurable.disposeUIResources()
        assertFalse(configurable.isModified())
    }
}
