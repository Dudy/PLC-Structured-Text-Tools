package de.podolak.tools.twincat.st.model

import com.intellij.util.xmlb.XmlSerializer
import de.podolak.tools.twincat.st.ads.AdsConnectionConfig
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsLogMessage
import de.podolak.tools.twincat.st.ads.AdsLogSeverity
import de.podolak.tools.twincat.st.ads.AdsRuntimeStatus
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.ads.AdsTransportMode
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcBuildResult
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.PlcDeployResult
import de.podolak.tools.twincat.st.compiler.XaeBridgeResponse
import de.podolak.tools.twincat.st.compiler.XaeBridgeStatus
import de.podolak.tools.twincat.st.compiler.XaeErrorItem
import de.podolak.tools.twincat.st.editor.TcSyncResult
import de.podolak.tools.twincat.st.editor.TcSyncStatus
import de.podolak.tools.twincat.st.settings.TcSettingsState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class CoreContractsTest {

    @Test
    fun `TcFileKind resolves extensions case-insensitively with or without leading dot`() {
        assertEquals(".TcPOU", TcFileKind.POU.extension)
        assertEquals(".TcDUT", TcFileKind.DUT.extension)
        assertEquals(".TcGVL", TcFileKind.GVL.extension)

        assertEquals(TcFileKind.POU, TcFileKind.fromExtension(".TcPOU"))
        assertEquals(TcFileKind.POU, TcFileKind.fromExtension(".tcpou"))
        assertEquals(TcFileKind.POU, TcFileKind.fromExtension("TCPOU"))
        assertEquals(TcFileKind.DUT, TcFileKind.fromExtension(" .tcdut "))
        assertEquals(TcFileKind.DUT, TcFileKind.fromExtension("TcDut"))
        assertEquals(TcFileKind.GVL, TcFileKind.fromExtension(".TCGVL"))
        assertEquals(TcFileKind.GVL, TcFileKind.fromExtension("tcgvl"))

        assertNull(TcFileKind.fromExtension(""))
        assertNull(TcFileKind.fromExtension("   "))
        assertNull(TcFileKind.fromExtension(".st"))
        assertNull(TcFileKind.fromExtension(".xml"))
        assertNull(TcFileKind.fromExtension("gvl"))
    }

    @Test
    fun `TcFileKind resolves file names and paths case-insensitively`() {
        assertEquals(TcFileKind.POU, TcFileKind.fromFileName("MAIN.TcPOU"))
        assertEquals(TcFileKind.POU, TcFileKind.fromFileName("POUs/Sub/FB_Motor.tcpou"))
        assertEquals(TcFileKind.DUT, TcFileKind.fromFileName("""C:\TwinCAT\Proj\DUTs\ST_Drive.TCDUT"""))
        assertEquals(TcFileKind.GVL, TcFileKind.fromFileName("GVLs/GVL_Plant.v2.tcgvl"))

        assertNull(TcFileKind.fromFileName("MAIN.st"))
        assertNull(TcFileKind.fromFileName("TcPOU"))
        assertNull(TcFileKind.fromFileName("folder.TcPOU/"))
        assertNull(TcFileKind.fromFileName("""folder.TcDUT\"""))
        assertNull(TcFileKind.fromFileName(""))
    }

    @Test
    fun `TcObjectModel subtypes expose fixed kinds and 4026 metadata defaults`() {
        val pou = TcPouModel(
            name = "FB_Conveyor",
            id = "{11111111-1111-1111-1111-111111111111}",
            pouKind = TcPouKind.FUNCTION_BLOCK,
            declaration = "FUNCTION_BLOCK FB_Conveyor\nVAR\nEND_VAR",
            implementation = "bRunning := TRUE;",
            methods = listOf(
                TcMethodModel(
                    name = "Reset",
                    id = "{22222222-2222-2222-2222-222222222222}",
                    declaration = "METHOD Reset : BOOL",
                    implementation = "Reset := TRUE;",
                ),
            ),
            properties = listOf(
                TcPropertyModel(
                    name = "Speed",
                    id = "{33333333-3333-3333-3333-333333333333}",
                    declaration = "PROPERTY Speed : LREAL",
                    getter = TcPropertyAccessorModel("VAR\nEND_VAR", "Speed := _speed;"),
                    setter = TcPropertyAccessorModel("VAR\nEND_VAR", "_speed := Speed;"),
                ),
            ),
            actions = listOf(
                TcActionModel(
                    name = "Act_Stop",
                    id = "{44444444-4444-4444-4444-444444444444}",
                    implementation = "bRunning := FALSE;",
                ),
            ),
            memberOrder = listOf(
                TcMemberRef(TcMemberKind.METHOD, "Reset"),
                TcMemberRef(TcMemberKind.PROPERTY, "Speed"),
                TcMemberRef(TcMemberKind.ACTION, "Act_Stop"),
            ),
        )
        val dut = TcDutModel(
            name = "ST_Axis",
            id = "{55555555-5555-5555-5555-555555555555}",
            dutKind = TcDutKind.STRUCT,
            declaration = "TYPE ST_Axis :\nSTRUCT\n    nPos : DINT;\nEND_STRUCT\nEND_TYPE",
        )
        val gvl = TcGvlModel(
            name = "GVL_Plant",
            id = "{66666666-6666-6666-6666-666666666666}",
            declaration = "{attribute 'qualified_only'}\nVAR_GLOBAL\n    bEmergencyStop : BOOL;\nEND_VAR",
            qualifiedOnly = true,
        )

        val models: List<TcObjectModel> = listOf(pou, dut, gvl)
        assertEquals(listOf(TcFileKind.POU, TcFileKind.DUT, TcFileKind.GVL), models.map { it.kind })
        assertEquals("None", pou.specialFunc)
        assertEquals("1.1.0.1", pou.metadata.version)
        assertEquals("3.1.4026.0", pou.metadata.productVersion)
        assertFalse(pou.metadata.hasBom)
        assertEquals("\r\n", pou.metadata.lineEnding)
        assertTrue(gvl.qualifiedOnly)

        val proj = TcPlcProjectInfo(
            name = "SamplePlc",
            plcProjPath = """C:\proj\SamplePlc\SamplePlc.plcproj""",
            rootDir = """C:\proj\SamplePlc""",
            files = listOf(
                TcPlcFileRef("POUs\\FB_Conveyor.TcPOU", """C:\proj\SamplePlc\POUs\FB_Conveyor.TcPOU""", TcFileKind.POU, "POUs"),
            ),
            folders = listOf("POUs", "DUTs", "GVLs"),
        )
        assertEquals(1, proj.files.size)
        assertEquals(TcFileKind.POU, proj.files.single().kind)
    }

    @Test
    fun `SourceMapSegment validates 1-based line bounds`() {
        assertThrows(IllegalArgumentException::class.java) {
            SourceMapSegment(XmlSectionKind.POU_DECLARATION, stStartLine = 0, stEndLine = 5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceMapSegment(XmlSectionKind.POU_DECLARATION, stStartLine = 6, stEndLine = 5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceMapSegment(XmlSectionKind.POU_DECLARATION, stStartLine = 1, stEndLine = 5, localStartLine = 0)
        }

        val segment = SourceMapSegment(XmlSectionKind.POU_IMPLEMENTATION, stStartLine = 10, stEndLine = 14, localStartLine = 2)
        assertEquals(5, segment.lineCount)
        assertEquals(6, segment.localEndLine)
    }

    @Test
    fun `StXmlSourceMap maps bidirectionally across POU, methods, properties, and actions`() {
        val sourceMap = StXmlSourceMap(
            segments = listOf(
                SourceMapSegment(XmlSectionKind.POU_DECLARATION, stStartLine = 1, stEndLine = 8, localStartLine = 1),
                // Line 9 is an unmapped blank separator
                SourceMapSegment(XmlSectionKind.POU_IMPLEMENTATION, stStartLine = 10, stEndLine = 15, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.METHOD_DECLARATION, memberName = "Reset", stStartLine = 17, stEndLine = 20, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.METHOD_IMPLEMENTATION, memberName = "Reset", stStartLine = 21, stEndLine = 25, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.PROPERTY_DECLARATION, memberName = "Speed", stStartLine = 27, stEndLine = 27, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.PROPERTY_GET_DECLARATION, memberName = "Speed", stStartLine = 28, stEndLine = 29, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, memberName = "Speed", stStartLine = 30, stEndLine = 32, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.PROPERTY_SET_DECLARATION, memberName = "Speed", stStartLine = 34, stEndLine = 35, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, memberName = "Speed", stStartLine = 36, stEndLine = 38, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.ACTION_IMPLEMENTATION, memberName = "Act_Stop", stStartLine = 40, stEndLine = 42, localStartLine = 3),
            ),
        )

        // Forward ST -> XML
        assertEquals(XmlLocation(XmlSectionKind.POU_DECLARATION, null, 1, 1), sourceMap.toXmlLocation(1, 1))
        assertEquals(XmlLocation(XmlSectionKind.POU_DECLARATION, null, 8, 12), sourceMap.toXmlLocation(8, 12))
        assertNull(sourceMap.toXmlLocation(9))
        assertNull(sourceMap.toXmlLocation(0))
        assertNull(sourceMap.toXmlLocation(100))

        assertEquals(XmlLocation(XmlSectionKind.POU_IMPLEMENTATION, null, 4, 5), sourceMap.toXmlLocation(13, 5))
        assertEquals(XmlLocation(XmlSectionKind.METHOD_IMPLEMENTATION, "Reset", 3, 7), sourceMap.toXmlLocation(23, 7))
        assertEquals(XmlLocation(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, "Speed", 2, 4), sourceMap.toXmlLocation(31, 4))
        assertEquals(XmlLocation(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, "Speed", 3, 9), sourceMap.toXmlLocation(38, 9))
        assertEquals(XmlLocation(XmlSectionKind.ACTION_IMPLEMENTATION, "Act_Stop", 4, 2), sourceMap.toXmlLocation(41, 2))

        // Reverse XML -> ST (exact + case-insensitive member match)
        assertEquals(StLocation(13, 5), sourceMap.toStLocation(XmlSectionKind.POU_IMPLEMENTATION, localLine = 4, column = 5))
        assertEquals(StLocation(23, 7), sourceMap.toStLocation(XmlSectionKind.METHOD_IMPLEMENTATION, localLine = 3, memberName = "reset", column = 7))
        assertEquals(StLocation(31, 4), sourceMap.toStLocation(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, localLine = 2, memberName = "SPEED", column = 4))
        assertEquals(StLocation(38, 9), sourceMap.toStLocation(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, localLine = 3, memberName = "speed", column = 9))
        assertEquals(StLocation(41, 2), sourceMap.toStLocation(XmlSectionKind.ACTION_IMPLEMENTATION, localLine = 4, memberName = "act_stop", column = 2))

        // Reverse XML -> ST clamping for out-of-range local lines
        assertEquals(StLocation(10, 1), sourceMap.toStLocation(XmlSectionKind.POU_IMPLEMENTATION, localLine = 0))
        assertEquals(StLocation(15, 3), sourceMap.toStLocation(XmlSectionKind.POU_IMPLEMENTATION, localLine = 99, column = 3))
        assertEquals(StLocation(40, 1), sourceMap.toStLocation(XmlSectionKind.ACTION_IMPLEMENTATION, localLine = 1, memberName = "Act_Stop"))
        assertEquals(StLocation(42, 1), sourceMap.toStLocation(XmlSectionKind.ACTION_IMPLEMENTATION, localLine = 50, memberName = "Act_Stop"))

        // findSegment case-insensitive & missing checks
        val methodSeg = sourceMap.findSegment(XmlSectionKind.METHOD_DECLARATION, "RESET")
        assertNotNull(methodSeg)
        assertEquals(17, methodSeg!!.stStartLine)
        assertNull(sourceMap.findSegment(XmlSectionKind.METHOD_DECLARATION, "NonExistent"))
        assertNull(sourceMap.toStLocation(XmlSectionKind.DUT_DECLARATION, 1))
        assertNull(sourceMap.toStLocation(XmlSectionKind.METHOD_IMPLEMENTATION, 1, memberName = null))

        // StSplitResult & StProjectionResult smoke
        val gvl = TcGvlModel("GVL", "{0}", "VAR_GLOBAL\nEND_VAR")
        val projection = StProjectionResult("VAR_GLOBAL\nEND_VAR", sourceMap, gvl)
        val okSplit: StSplitResult = StSplitResult.Success(gvl, sourceMap)
        val errSplit: StSplitResult = StSplitResult.StructuralError("Missing END_VAR", stLine = 2)
        assertEquals(gvl, projection.model)
        assertTrue(okSplit is StSplitResult.Success)
        assertEquals(2, (errSplit as StSplitResult.StructuralError).stLine)
    }

    @Test
    fun `AdsLogSeverity fromMask applies ERROR over WARN over HINT over LOG over UNKNOWN precedence`() {
        assertEquals(100, AdsConstants.AMSPORT_LOGGER)
        assertEquals(851, AdsConstants.AMSPORT_PLC_RUNTIME_1)
        assertEquals(10000, AdsConstants.AMSPORT_SYSTEM_SERVICE)
        assertEquals(48898, AdsConstants.DEFAULT_AMS_TCP_PORT)
        assertEquals("127.0.0.1.1.1", AdsConstants.LOCAL_AMS_NET_ID)
        assertEquals(1L, AdsConstants.LOGGER_INDEX_GROUP)
        assertEquals(0xFFFFL, AdsConstants.LOGGER_INDEX_OFFSET)

        assertEquals(
            AdsLogSeverity.ERROR,
            AdsLogSeverity.fromMask(
                AdsConstants.ADSLOG_MSGTYPE_ERROR or
                    AdsConstants.ADSLOG_MSGTYPE_WARN or
                    AdsConstants.ADSLOG_MSGTYPE_HINT or
                    AdsConstants.ADSLOG_MSGTYPE_LOG or
                    AdsConstants.ADSLOG_MSGTYPE_STRING,
            ),
        )
        assertEquals(
            AdsLogSeverity.WARN,
            AdsLogSeverity.fromMask(
                AdsConstants.ADSLOG_MSGTYPE_WARN or
                    AdsConstants.ADSLOG_MSGTYPE_HINT or
                    AdsConstants.ADSLOG_MSGTYPE_LOG,
            ),
        )
        assertEquals(
            AdsLogSeverity.HINT,
            AdsLogSeverity.fromMask(
                AdsConstants.ADSLOG_MSGTYPE_HINT or
                    AdsConstants.ADSLOG_MSGTYPE_LOG or
                    AdsConstants.ADSLOG_MSGTYPE_STRING,
            ),
        )
        assertEquals(
            AdsLogSeverity.LOG,
            AdsLogSeverity.fromMask(AdsConstants.ADSLOG_MSGTYPE_LOG or AdsConstants.ADSLOG_MSGTYPE_STRING),
        )
        assertEquals(AdsLogSeverity.UNKNOWN, AdsLogSeverity.fromMask(0))
        assertEquals(
            AdsLogSeverity.UNKNOWN,
            AdsLogSeverity.fromMask(
                AdsConstants.ADSLOG_MSGTYPE_STRING or
                    AdsConstants.ADSLOG_MSGTYPE_MSGBOX or
                    AdsConstants.ADSLOG_MSGTYPE_RESOURCE,
            ),
        )
    }

    @Test
    fun `AdsState fromCode covers complete Beckhoff ADSSTATE table 0 to 16 plus OFFLINE`() {
        val expected = mapOf(
            -1 to AdsState.OFFLINE,
            0 to AdsState.INVALID,
            1 to AdsState.IDLE,
            2 to AdsState.RESET,
            3 to AdsState.INIT,
            4 to AdsState.START,
            5 to AdsState.RUN,
            6 to AdsState.STOP,
            7 to AdsState.SAVECFG,
            8 to AdsState.LOADCFG,
            9 to AdsState.POWERFAILURE,
            10 to AdsState.POWERGOOD,
            11 to AdsState.ERROR,
            12 to AdsState.SHUTDOWN,
            13 to AdsState.SUSPEND,
            14 to AdsState.RESUME,
            15 to AdsState.CONFIG,
            16 to AdsState.RECONFIG,
        )

        assertEquals(expected.size, AdsState.entries.size)
        for ((code, state) in expected) {
            assertEquals(code, state.code)
            assertEquals(state, AdsState.fromCode(code))
        }

        assertEquals(AdsState.INVALID, AdsState.fromCode(17))
        assertEquals(AdsState.INVALID, AdsState.fromCode(999))
        assertEquals(AdsState.INVALID, AdsState.fromCode(-99))

        val logMsg = AdsLogMessage(
            timestamp = Instant.EPOCH,
            severity = AdsLogSeverity.HINT,
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_HINT or AdsConstants.ADSLOG_MSGTYPE_STRING,
            senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            senderName = "PlcTask",
            message = "Cycle started",
        )
        val status = AdsRuntimeStatus(
            connected = true,
            transportName = "TcAdsDll",
            amsNetId = AdsConstants.LOCAL_AMS_NET_ID,
            plcPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            plcState = AdsState.RUN,
            systemState = AdsState.RUN,
        )
        assertEquals(AdsState.RUN, status.plcState)
        assertEquals("Cycle started", logMsg.message)
    }

    @Test
    fun `compiler, bridge, and sync contract data classes preserve defaults`() {
        val buildReq = PlcBuildRequest(projectDir = """C:\proj""")
        assertFalse(buildReq.rebuild)
        assertEquals("TwinCAT RT (x64)", buildReq.targetPlatform)
        assertEquals("Debug", buildReq.configuration)

        val diag = CompilerDiagnostic(
            severity = DiagnosticSeverity.ERROR,
            code = "C0046",
            message = "Identifier 'x' not defined",
            section = XmlSectionKind.POU_IMPLEMENTATION,
            line = 4,
            column = 5,
        )
        val buildRes = PlcBuildResult(
            success = false,
            exitCode = 1,
            durationMs = 1234L,
            backendMode = CompilerBackendMode.XAE_ROT_ATTACH,
            diagnostics = listOf(diag),
        )
        assertEquals(1, buildRes.diagnostics.size)

        val deployRes = PlcDeployResult(
            success = true,
            action = PlcDeployAction.PLC_ONLINE_CHANGE,
            message = "Online change completed",
        )
        assertTrue(deployRes.success)

        val bridgeStatus = XaeBridgeStatus(connected = true, mode = "ROT", dteProgId = "TcXaeShell.DTE.17.0")
        val bridgeResponse = XaeBridgeResponse(
            ok = true,
            command = "build",
            message = "OK",
            errors = listOf(XaeErrorItem(level = "Warning", code = "C0100", description = "Unused variable")),
        )
        assertTrue(bridgeStatus.connected)
        assertEquals(0, bridgeResponse.exitCode)

        val syncRes = TcSyncResult("POUs/MAIN.TcPOU", success = true, status = TcSyncStatus.CLEAN)
        assertEquals(TcSyncStatus.CLEAN, syncRes.status)
    }

    @Test
    fun `TcSettingsState provides 4026 defaults, no-arg JVM constructor, and IntelliJ XML serialization`() {
        val noArgInstance = TcSettingsState::class.java.getDeclaredConstructor().newInstance()
        val defaults = TcSettingsState()
        assertEquals(defaults, noArgInstance)

        assertEquals(CompilerBackendMode.XAE_ROT_ATTACH, defaults.compilerBackendMode)
        assertTrue(defaults.preferRunningXaeRot)
        assertTrue(defaults.keepHeadlessXaeWarm)
        assertEquals("TcXaeShell.DTE.17.0", defaults.xaeDteProgId)
        assertEquals("Debug", defaults.buildConfiguration)
        assertEquals("TwinCAT RT (x64)", defaults.buildTargetPlatform)
        assertEquals(AdsTransportMode.AUTO, defaults.adsTransportMode)
        assertEquals(AdsConstants.LOCAL_AMS_NET_ID, defaults.adsAmsNetId)
        assertEquals("127.0.0.1", defaults.adsHost)
        assertEquals(AdsConstants.DEFAULT_AMS_TCP_PORT, defaults.adsTcpPort)
        assertEquals(AdsConstants.AMSPORT_PLC_RUNTIME_1, defaults.adsPlcPort)
        assertEquals(AdsConstants.AMSPORT_LOGGER, defaults.adsLoggerPort)
        assertTrue(defaults.openXmlAsStTextByDefault)
        assertTrue(defaults.showRawXmlEditorTab)
        assertTrue(defaults.flushStToXmlOnSave)
        assertTrue(defaults.flushStToXmlBeforeBuild)
        assertTrue(defaults.autoReloadOnExternalXmlChange)
        assertTrue(defaults.enforceVarBlockTopConvention)
        assertEquals("3.1.4026.0", defaults.defaultProductVersion)

        assertEquals(AdsConnectionConfig(), defaults.toAdsConnectionConfig())

        val customized = TcSettingsState().apply {
            compilerBackendMode = CompilerBackendMode.DEVENV_CLI
            preferRunningXaeRot = false
            xaeDteProgId = "VisualStudio.DTE.17.0"
            tcXaeShellPath = """C:\Program Files (x86)\Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe"""
            buildConfiguration = "Release"
            buildTimeoutSeconds = 600
            adsTransportMode = AdsTransportMode.AMS_TCP
            adsAmsNetId = "5.80.201.232.1.1"
            adsHost = "192.168.1.50"
            adsPlcPort = 852
            showRawXmlEditorTab = false
            enforceVarBlockTopConvention = false
        }

        val serialized = XmlSerializer.serialize(customized)
        val deserialized = XmlSerializer.deserialize(serialized, TcSettingsState::class.java)
        assertEquals(customized, deserialized)
        assertEquals(
            AdsConnectionConfig(
                amsNetId = "5.80.201.232.1.1",
                host = "192.168.1.50",
                tcpPort = AdsConstants.DEFAULT_AMS_TCP_PORT,
                plcPort = 852,
                loggerPort = AdsConstants.AMSPORT_LOGGER,
                transportMode = AdsTransportMode.AMS_TCP,
                tcAdsDllPath = "",
            ),
            deserialized.toAdsConnectionConfig(),
        )
    }
}
