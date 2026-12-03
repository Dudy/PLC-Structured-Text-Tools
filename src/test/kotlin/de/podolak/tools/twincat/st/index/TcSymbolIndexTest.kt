package de.podolak.tools.twincat.st.index

import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class TcSymbolIndexTest {

    private fun readFixtureBytes(name: String): ByteArray {
        val resourcePath = "/fixtures/$name"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test fixture resource: $resourcePath")
        return stream.use { it.readAllBytes() }
    }

    private fun copyFixture(tempDir: Path, name: String, subDir: String? = null): Path {
        val targetDir = if (subDir != null) Files.createDirectories(tempDir.resolve(subDir)) else tempDir
        val target = targetDir.resolve(name)
        Files.write(target, readFixtureBytes(name))
        return target
    }

    private fun copyAllFixtures(tempDir: Path): Map<String, Path> {
        val mapping = linkedMapOf(
            "MAIN.TcPOU" to "POUs",
            "FB_Conveyor.TcPOU" to "POUs",
            "FC_ScaleValue.TcPOU" to "POUs",
            "ST_DriveState.TcDUT" to "DUTs",
            "E_MachineMode.TcDUT" to "DUTs",
            "U_RawBytes.TcDUT" to "DUTs",
            "GVL_Plant.TcGVL" to "GVLs",
        )
        return mapping.mapValues { (fileName, folder) -> copyFixture(tempDir, fileName, folder) }
    }

    private fun assertExactStLocation(
        stText: String,
        location: TcSymbolLocation?,
        expectedName: String,
        expectedLine: Int,
        expectedColumn: Int,
    ) {
        assertNotNull(location, "Expected location for '$expectedName'")
        val loc = requireNotNull(location)
        assertEquals(expectedLine, loc.stLine, "Unexpected 1-based ST line for '$expectedName'")
        assertEquals(expectedColumn, loc.stColumn, "Unexpected 1-based ST column for '$expectedName'")
        assertEquals(expectedName.length, loc.nameLength, "Unexpected nameLength for '$expectedName'")
        assertEquals(
            expectedName,
            stText.substring(loc.textOffset, loc.textOffset + loc.nameLength),
            "textOffset/nameLength did not slice '$expectedName'",
        )
        val lines = stText.split('\n')
        val lineText = lines[loc.stLine - 1]
        assertTrue(
            lineText.regionMatches(loc.stColumn - 1, expectedName, 0, expectedName.length),
            "Line ${loc.stLine} col ${loc.stColumn} did not match '$expectedName' in: $lineText",
        )
    }

    // -------------------------------------------------------------------------
    // 1..8: All 7 Real TwinCAT XML Fixtures + Exact Projected ST Locations
    // -------------------------------------------------------------------------

    @Test
    fun `indexes MAIN TcPOU fixture as PROGRAM with all local variables and exact ST locations`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "MAIN.TcPOU")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        assertEquals(path.toAbsolutePath().normalize().toString(), fileSymbols.filePath)
        assertTrue(fileSymbols.globalVariables.isEmpty())
        assertEquals(1, fileSymbols.types.size)

        val main = fileSymbols.types.single()
        assertEquals("MAIN", main.name)
        assertEquals(TcSymbolKind.PROGRAM, main.kind)
        assertNull(main.extendsType)
        assertTrue(main.implementsTypes.isEmpty())
        assertNull(main.returnType)
        assertTrue(main.members.isEmpty())
        assertExactStLocation(projected, main.location, "MAIN", expectedLine = 1, expectedColumn = 9)

        assertEquals(7, main.variables.size)
        assertEquals(
            listOf("fbConveyor", "stDriveState", "eMode", "uRaw", "fScaledSpeed", "nCycleCount", "bInitLogged"),
            main.variables.map { it.name },
        )
        assertTrue(main.variables.all { it.scope == TcVarScope.VAR && it.ownerName == "MAIN" })

        val fbConveyor = main.variables[0]
        assertEquals("FB_Conveyor", fbConveyor.typeName)
        assertNull(fbConveyor.initialValue)
        assertExactStLocation(projected, fbConveyor.location, "fbConveyor", expectedLine = 3, expectedColumn = 5)

        val eMode = main.variables[2]
        assertEquals("E_MachineMode", eMode.typeName)
        assertEquals("E_MachineMode.Idle", eMode.initialValue)
        assertExactStLocation(projected, eMode.location, "eMode", expectedLine = 5, expectedColumn = 5)

        val bInitLogged = main.variables[6]
        assertEquals("BOOL", bInitLogged.typeName)
        assertExactStLocation(projected, bInitLogged.location, "bInitLogged", expectedLine = 9, expectedColumn = 5)
    }

    @Test
    fun `indexes FB_Conveyor TcPOU fixture with extends, implements, IOs, methods, properties, and actions`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "FB_Conveyor.TcPOU")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        assertEquals(1, fileSymbols.types.size)
        val fb = fileSymbols.types.single()
        assertEquals("FB_Conveyor", fb.name)
        assertEquals(TcSymbolKind.FUNCTION_BLOCK, fb.kind)
        assertEquals("FB_BaseUnit", fb.extendsType)
        assertEquals(listOf("I_Conveyor"), fb.implementsTypes)
        assertExactStLocation(projected, fb.location, "FB_Conveyor", expectedLine = 2, expectedColumn = 23)

        // Variables: 2 VAR_INPUT + 1 VAR_OUTPUT + 4 VAR
        assertEquals(7, fb.variables.size)
        assertEquals(listOf("bEnable", "bResetError"), fb.inputParameters.map { it.name })
        assertEquals(listOf("DriveState"), fb.outputParameters.map { it.name })
        assertEquals("ST_DriveState", fb.outputParameters.single().typeName)
        assertEquals(
            listOf("_fTargetSpeed", "_fActualSpeed", "_bRunning", "_bFault"),
            fb.variables.filter { it.scope == TcVarScope.VAR }.map { it.name },
        )
        assertExactStLocation(projected, fb.inputParameters[0].location, "bEnable", expectedLine = 4, expectedColumn = 5)
        assertExactStLocation(projected, fb.outputParameters[0].location, "DriveState", expectedLine = 8, expectedColumn = 5)

        // Interleaved members in declaration order
        assertEquals(5, fb.members.size)
        assertEquals(
            listOf("TargetSpeed", "Reset", "Act_EmergencyStop", "Start", "IsRunning"),
            fb.members.map { it.name },
        )

        val targetSpeed = fb.members[0]
        assertEquals(TcSymbolKind.PROPERTY, targetSpeed.kind)
        assertEquals("FB_Conveyor", targetSpeed.ownerName)
        assertEquals("LREAL", targetSpeed.returnType)
        assertEquals("PUBLIC", targetSpeed.accessModifier)
        assertTrue(targetSpeed.hasGetter)
        assertTrue(targetSpeed.hasSetter)
        assertEquals(1, targetSpeed.localVars.size)
        assertEquals("fClamped", targetSpeed.localVars.single().name)
        assertEquals("LREAL", targetSpeed.localVars.single().typeName)
        assertExactStLocation(projected, targetSpeed.location, "TargetSpeed", expectedLine = 33, expectedColumn = 17)
        assertExactStLocation(projected, targetSpeed.localVars.single().location, "fClamped", expectedLine = 42, expectedColumn = 5)

        val reset = fb.members[1]
        assertEquals(TcSymbolKind.METHOD, reset.kind)
        assertEquals("BOOL", reset.returnType)
        assertEquals("PUBLIC", reset.accessModifier)
        assertEquals(1, reset.parameters.size)
        val bClearSpeed = reset.parameters.single()
        assertEquals("bClearSpeed", bClearSpeed.name)
        assertEquals("BOOL", bClearSpeed.typeName)
        assertEquals(TcVarScope.VAR_INPUT, bClearSpeed.scope)
        assertEquals("TRUE", bClearSpeed.initialValue)
        assertExactStLocation(projected, reset.location, "Reset", expectedLine = 56, expectedColumn = 15)
        assertExactStLocation(projected, bClearSpeed.location, "bClearSpeed", expectedLine = 58, expectedColumn = 5)

        val action = fb.members[2]
        assertEquals(TcSymbolKind.ACTION, action.kind)
        assertNull(action.returnType)
        assertExactStLocation(projected, action.location, "Act_EmergencyStop", expectedLine = 68, expectedColumn = 8)

        val start = fb.members[3]
        assertEquals(TcSymbolKind.METHOD, start.kind)
        assertEquals("BOOL", start.returnType)
        assertEquals("fRequestedSpeed", start.parameters.single().name)
        assertEquals("LREAL", start.parameters.single().typeName)
        assertExactStLocation(projected, start.location, "Start", expectedLine = 75, expectedColumn = 15)

        val isRunning = fb.members[4]
        assertEquals(TcSymbolKind.PROPERTY, isRunning.kind)
        assertEquals("BOOL", isRunning.returnType)
        assertTrue(isRunning.hasGetter)
        assertFalse(isRunning.hasSetter)
        assertExactStLocation(projected, isRunning.location, "IsRunning", expectedLine = 90, expectedColumn = 17)
    }

    @Test
    fun `indexes FC_ScaleValue TcPOU fixture as FUNCTION with return type and parameters`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "FC_ScaleValue.TcPOU")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        val fn = fileSymbols.types.single()
        assertEquals("FC_ScaleValue", fn.name)
        assertEquals(TcSymbolKind.FUNCTION, fn.kind)
        assertEquals("LREAL", fn.returnType)
        assertExactStLocation(projected, fn.location, "FC_ScaleValue", expectedLine = 1, expectedColumn = 10)

        assertEquals(5, fn.inputParameters.size)
        assertEquals(
            listOf("fRawValue", "fInMin", "fInMax", "fOutMin", "fOutMax"),
            fn.inputParameters.map { it.name },
        )
        assertTrue(fn.inputParameters.all { it.typeName == "LREAL" })

        val locals = fn.variables.filter { it.scope == TcVarScope.VAR }
        assertEquals(listOf("fSpan", "fRatio"), locals.map { it.name })
        assertExactStLocation(projected, fn.inputParameters[0].location, "fRawValue", expectedLine = 3, expectedColumn = 5)
        assertExactStLocation(projected, locals[0].location, "fSpan", expectedLine = 10, expectedColumn = 5)
    }

    @Test
    fun `indexes ST_DriveState TcDUT fixture as STRUCT with typed fields`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "ST_DriveState.TcDUT")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        val struct = fileSymbols.types.single()
        assertEquals("ST_DriveState", struct.name)
        assertEquals(TcSymbolKind.STRUCT, struct.kind)
        assertFalse(struct.qualifiedOnly)
        assertExactStLocation(projected, struct.location, "ST_DriveState", expectedLine = 2, expectedColumn = 6)

        assertEquals(6, struct.variables.size)
        assertTrue(struct.variables.all { it.scope == TcVarScope.FIELD && it.ownerName == "ST_DriveState" })
        assertEquals(
            mapOf(
                "bEnabled" to "BOOL",
                "bFault" to "BOOL",
                "fActualVelocity" to "LREAL",
                "fActualTorque" to "LREAL",
                "nErrorId" to "UDINT",
                "sStatusText" to "STRING(80)",
            ),
            struct.variables.associate { it.name to it.typeName },
        )
        assertExactStLocation(projected, struct.variables.first().location, "bEnabled", expectedLine = 4, expectedColumn = 5)
        assertExactStLocation(projected, struct.variables.last().location, "sStatusText", expectedLine = 9, expectedColumn = 5)
    }

    @Test
    fun `indexes E_MachineMode TcDUT fixture as qualified_only ENUM with explicit values`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "E_MachineMode.TcDUT")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        val enumType = fileSymbols.types.single()
        assertEquals("E_MachineMode", enumType.name)
        assertEquals(TcSymbolKind.ENUM, enumType.kind)
        assertTrue(enumType.qualifiedOnly)
        assertExactStLocation(projected, enumType.location, "E_MachineMode", expectedLine = 3, expectedColumn = 6)

        assertEquals(5, enumType.enumValues.size)
        assertEquals(
            listOf(
                "Idle" to "0",
                "Manual" to "1",
                "Auto" to "2",
                "Maintenance" to "3",
                "Error" to "99",
            ),
            enumType.enumValues.map { it.name to it.explicitValue },
        )
        assertTrue(enumType.enumValues.all { it.ownerEnumName == "E_MachineMode" })
        assertExactStLocation(projected, enumType.enumValues[0].location, "Idle", expectedLine = 5, expectedColumn = 5)
        assertExactStLocation(projected, enumType.enumValues[4].location, "Error", expectedLine = 9, expectedColumn = 5)
    }

    @Test
    fun `indexes U_RawBytes TcDUT fixture as UNION with array and scalar fields`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "U_RawBytes.TcDUT")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        val unionType = fileSymbols.types.single()
        assertEquals("U_RawBytes", unionType.name)
        assertEquals(TcSymbolKind.UNION, unionType.kind)
        assertExactStLocation(projected, unionType.location, "U_RawBytes", expectedLine = 1, expectedColumn = 6)

        assertEquals(4, unionType.variables.size)
        assertTrue(unionType.variables.all { it.scope == TcVarScope.FIELD && it.ownerName == "U_RawBytes" })
        assertEquals(
            mapOf(
                "aBytes" to "ARRAY[0..3] OF BYTE",
                "aWords" to "ARRAY[0..1] OF WORD",
                "nDword" to "DWORD",
                "fReal" to "REAL",
            ),
            unionType.variables.associate { it.name to it.typeName },
        )
        assertExactStLocation(projected, unionType.variables[0].location, "aBytes", expectedLine = 3, expectedColumn = 5)
        assertExactStLocation(projected, unionType.variables[3].location, "fReal", expectedLine = 6, expectedColumn = 5)
    }

    @Test
    fun `indexes GVL_Plant TcGVL fixture with qualified_only flag and global variable initializers`(@TempDir tempDir: Path) {
        val path = copyFixture(tempDir, "GVL_Plant.TcGVL")
        val fileSymbols = TcSymbolIndex.indexXmlFile(path)
        val projected = TcStProjector.project(TcXmlParser.parseFile(path)).stText

        assertEquals(1, fileSymbols.types.size)
        val gvl = fileSymbols.types.single()
        assertEquals("GVL_Plant", gvl.name)
        assertEquals(TcSymbolKind.GVL, gvl.kind)
        assertTrue(gvl.qualifiedOnly)
        assertEquals(2, gvl.location?.stLine)
        assertEquals(1, gvl.location?.stColumn)

        assertEquals(4, gvl.variables.size)
        assertEquals(4, fileSymbols.globalVariables.size)
        assertTrue(gvl.variables.all { it.scope == TcVarScope.VAR_GLOBAL && it.ownerName == "GVL_Plant" })

        val byName = gvl.variables.associateBy { it.name }
        assertEquals("BOOL", byName["bEmergencyStopOk"]?.typeName)
        assertEquals("TRUE", byName["bEmergencyStopOk"]?.initialValue)
        assertEquals("UINT", byName["nActiveStation"]?.typeName)
        assertEquals("1", byName["nActiveStation"]?.initialValue)
        assertEquals("LREAL", byName["fMaxLineSpeed"]?.typeName)
        assertEquals("120.0", byName["fMaxLineSpeed"]?.initialValue)
        assertEquals("STRING(40)", byName["sPlantName"]?.typeName)
        assertEquals("'Line_A'", byName["sPlantName"]?.initialValue)

        assertExactStLocation(projected, byName["bEmergencyStopOk"]?.location, "bEmergencyStopOk", expectedLine = 3, expectedColumn = 5)
        assertExactStLocation(projected, byName["fMaxLineSpeed"]?.location, "fMaxLineSpeed", expectedLine = 5, expectedColumn = 5)
        assertExactStLocation(projected, byName["sPlantName"]?.location, "sPlantName", expectedLine = 6, expectedColumn = 5)
    }

    // -------------------------------------------------------------------------
    // 9..13: Project-Wide Store, Case-Insensitivity, Inheritance & qualified_only
    // -------------------------------------------------------------------------

    @Test
    fun `indexes full project across all 7 XML fixtures and supports case-insensitive queries`(@TempDir tempDir: Path) {
        val paths = copyAllFixtures(tempDir)
        val store = TcProjectSymbolStore(tempDir)

        assertEquals(7, store.findAllTypes().size)
        assertEquals("FB_Conveyor", store.findType("fb_conveyor")?.name)
        assertEquals("GVL_Plant", store.findType("GVL_PLANT")?.name)
        assertEquals("ST_DriveState", store.findType("st_drivestate")?.name)
        assertEquals("E_MachineMode", store.findType("e_machinemode")?.name)
        assertEquals("U_RawBytes", store.findType("u_rawbytes")?.name)
        assertEquals("FC_ScaleValue", store.findType("fc_scalevalue")?.name)
        assertEquals("MAIN", store.findType("main")?.name)

        // Dot member resolution across FB, STRUCT, UNION, ENUM, GVL
        val prop = assertInstanceOf(TcResolvedMember.Member::class.java, store.resolveMember("fb_conveyor", "targetspeed"))
        assertEquals("TargetSpeed", prop.name)
        assertEquals(TcSymbolKind.PROPERTY, prop.kind)
        assertEquals("LREAL", prop.typeName)

        val field = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("st_drivestate", "factualvelocity"))
        assertEquals("fActualVelocity", field.name)
        assertEquals(TcSymbolKind.FIELD, field.kind)
        assertEquals("LREAL", field.typeName)

        val unionField = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("u_rawbytes", "abytes"))
        assertEquals("ARRAY[0..3] OF BYTE", unionField.typeName)

        val enumVal = assertInstanceOf(TcResolvedMember.EnumValue::class.java, store.resolveMember("e_machinemode", "auto"))
        assertEquals("Auto", enumVal.name)
        assertEquals("2", enumVal.enumValue.explicitValue)

        val gvlVar = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("gvl_plant", "splantname"))
        assertEquals("STRING(40)", gvlVar.typeName)

        // Object name -> backing file resolution (WP-27 ADS Log clickable links)
        assertEquals(paths["FB_Conveyor.TcPOU"]!!.toAbsolutePath().normalize().toString(), store.findFileForObjectName("fb_conveyor"))
        assertEquals(paths["FB_Conveyor.TcPOU"]!!.toAbsolutePath().normalize().toString(), store.findFileForObjectName("FB_Conveyor.Reset"))
        assertEquals(paths["GVL_Plant.TcGVL"]!!.toAbsolutePath().normalize().toString(), store.findFileForObjectName("GVL_Plant"))
        assertNull(store.findFileForObjectName("TON"))
    }

    @Test
    fun `resolves multi-level EXTENDS inheritance chains with override shadowing and inherited flags`(@TempDir tempDir: Path) {
        copyFixture(tempDir, "FB_Conveyor.TcPOU", "POUs")
        copyFixture(tempDir, "ST_DriveState.TcDUT", "DUTs")

        val baseUnitFile = tempDir.resolve("POUs/FB_BaseUnit.st")
        Files.writeString(
            baseUnitFile,
            """
            FUNCTION_BLOCK FB_BaseUnit EXTENDS FB_RootUnit
            VAR_INPUT
                bBasePower : BOOL;
                bEnable : BOOL;
            END_VAR
            VAR_OUTPUT
                bBaseReady : BOOL;
            END_VAR
            METHOD PUBLIC Reset : BOOL
            END_METHOD
            METHOD PUBLIC BaseDiagnose : UDINT
            VAR_INPUT
                nChannel : UINT;
            END_VAR
            END_METHOD
            PROPERTY PUBLIC UnitId : UDINT
            GET
            END_GET
            END_PROPERTY
            END_FUNCTION_BLOCK

            FUNCTION_BLOCK FB_RootUnit
            VAR_INPUT
                bRootInit : BOOL;
            END_VAR
            ACTION Act_RootHeartbeat:
            END_ACTION
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)
        val members = store.getMembersOf("FB_Conveyor")
        val byLowerName = members.associateBy { it.name.lowercase() }

        // Own members are not inherited
        assertFalse(requireNotNull(byLowerName["benable"]).inherited)
        assertEquals("FB_Conveyor", byLowerName["benable"]?.declaringTypeName)
        assertFalse(requireNotNull(byLowerName["reset"]).inherited)
        assertEquals("FB_Conveyor", byLowerName["reset"]?.declaringTypeName)

        // Direct parent (FB_BaseUnit) members are inherited
        val basePower = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("FB_Conveyor", "bBasePower"))
        assertTrue(basePower.inherited)
        assertEquals("FB_BaseUnit", basePower.declaringTypeName)
        assertEquals("BOOL", basePower.typeName)

        val baseReady = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("FB_Conveyor", "bBaseReady"))
        assertTrue(baseReady.inherited)
        assertEquals("FB_BaseUnit", baseReady.declaringTypeName)

        val baseDiagnose = assertInstanceOf(TcResolvedMember.Member::class.java, store.resolveMember("FB_Conveyor", "BaseDiagnose"))
        assertTrue(baseDiagnose.inherited)
        assertEquals(TcSymbolKind.METHOD, baseDiagnose.kind)
        assertEquals("UDINT", baseDiagnose.typeName)
        assertEquals(1, baseDiagnose.member.parameters.size)

        val unitId = assertInstanceOf(TcResolvedMember.Member::class.java, store.resolveMember("FB_Conveyor", "UnitId"))
        assertTrue(unitId.inherited)
        assertEquals(TcSymbolKind.PROPERTY, unitId.kind)

        // Grandparent (FB_RootUnit) members are inherited
        val rootInit = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("FB_Conveyor", "bRootInit"))
        assertTrue(rootInit.inherited)
        assertEquals("FB_RootUnit", rootInit.declaringTypeName)

        val rootAction = assertInstanceOf(TcResolvedMember.Member::class.java, store.resolveMember("FB_Conveyor", "Act_RootHeartbeat"))
        assertTrue(rootAction.inherited)
        assertEquals(TcSymbolKind.ACTION, rootAction.kind)

        // Derived override shadows base method (only 1 Reset in getMembersOf)
        assertEquals(1, members.count { it.name.equals("Reset", ignoreCase = true) })
        assertEquals(1, members.count { it.name.equals("bEnable", ignoreCase = true) })
    }

    @Test
    fun `guards against circular EXTENDS and circular ALIAS inheritance without stack overflow`() {
        val store = TcProjectSymbolStore()
        store.updateLiveBuffer(
            "virtual://cycles.st",
            """
            FUNCTION_BLOCK FB_CycleA EXTENDS FB_CycleB
            VAR_INPUT
                aIn : BOOL;
            END_VAR
            END_FUNCTION_BLOCK

            FUNCTION_BLOCK FB_CycleB EXTENDS FB_CycleA
            VAR_INPUT
                bIn : BOOL;
            END_VAR
            END_FUNCTION_BLOCK

            FUNCTION_BLOCK FB_Self EXTENDS FB_Self
            VAR_INPUT
                selfIn : INT;
            END_VAR
            END_FUNCTION_BLOCK

            TYPE T_AliasA : T_AliasB; END_TYPE
            TYPE T_AliasB : T_AliasA; END_TYPE
            """.trimIndent(),
        )

        val cycleAMembers = store.getMembersOf("FB_CycleA")
        assertEquals(listOf("aIn", "bIn"), cycleAMembers.map { it.name })
        assertNotNull(store.resolveMember("FB_CycleA", "bIn"))
        assertNull(store.resolveMember("FB_CycleA", "nonExistent"))

        val selfMembers = store.getMembersOf("FB_Self")
        assertEquals(listOf("selfIn"), selfMembers.map { it.name })

        assertTrue(store.getMembersOf("T_AliasA").isEmpty())
        assertNull(store.resolveMember("T_AliasA", "anything"))
    }

    @Test
    fun `enforces qualified_only GVL semantics versus unqualified GVLs and reports owning GVL`(@TempDir tempDir: Path) {
        copyFixture(tempDir, "GVL_Plant.TcGVL", "GVLs")

        val unqualifiedGvlXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <GVL Name="GVL_Shared" Id="{99999999-0000-4000-8000-000000000001}">
                <Declaration><![CDATA[VAR_GLOBAL
                nSharedCounter : UDINT := 0;
                bSystemReady : BOOL := TRUE;
            END_VAR
            VAR_GLOBAL CONSTANT
                cMaxStations : UINT := 12;
            END_VAR]]></Declaration>
              </GVL>
            </TcPlcObject>
        """.trimIndent()
        Files.writeString(tempDir.resolve("GVLs/GVL_Shared.TcGVL"), unqualifiedGvlXml, StandardCharsets.UTF_8)

        val store = TcProjectSymbolStore(tempDir)

        // GVL lookup and qualified_only flag
        assertNotNull(store.findGvl("gvl_plant"))
        assertTrue(store.isQualifiedOnlyGvl("GVL_Plant"))
        assertTrue(store.isQualifiedOnlyGvl("gvl_plant"))

        assertNotNull(store.findGvl("GVL_Shared"))
        assertFalse(store.isQualifiedOnlyGvl("GVL_Shared"))
        assertFalse(store.isQualifiedOnlyGvl("GVL_Unknown"))

        // Qualified lookup works for both GVLs
        assertEquals("LREAL", store.findGlobalVariableInGvl("GVL_Plant", "fMaxLineSpeed")?.typeName)
        assertEquals("LREAL", store.findGlobalVariableInGvl("gvl_plant", "fmaxlinespeed")?.typeName)
        assertEquals("UDINT", store.findGlobalVariableInGvl("GVL_Shared", "nSharedCounter")?.typeName)
        assertTrue(store.findGlobalVariableInGvl("GVL_Shared", "cMaxStations")?.isConstant == true)

        // Unqualified lookup only resolves GVLs WITHOUT qualified_only (plus builtin constants)
        assertNull(store.findUnqualifiedGlobalVariable("fMaxLineSpeed"))
        assertNull(store.findUnqualifiedGlobalVariable("bEmergencyStopOk"))
        assertEquals("nSharedCounter", store.findUnqualifiedGlobalVariable("nsharedcounter")?.name)
        assertEquals("cMaxStations", store.findUnqualifiedGlobalVariable("cMaxStations")?.name)
        assertEquals("ADSLOG_MSGTYPE_WARN", store.findUnqualifiedGlobalVariable("ADSLOG_MSGTYPE_WARN")?.name)

        // Qualified-only owner discovery (for WP-19 inspection quick-fix!)
        val owner = store.findQualifiedOnlyGlobalOwner("fMaxLineSpeed")
        assertNotNull(owner)
        assertEquals("GVL_Plant", owner?.name)
        assertTrue(owner?.qualifiedOnly == true)
        assertNull(store.findQualifiedOnlyGlobalOwner("nSharedCounter"))

        // findGlobalVariables filtering
        val unqualifiedOnly = store.findGlobalVariables(includeQualifiedOnly = false)
        assertEquals(3, unqualifiedOnly.size)
        assertTrue(unqualifiedOnly.none { it.name == "fMaxLineSpeed" })

        val allGlobals = store.findGlobalVariables(includeQualifiedOnly = true)
        assertEquals(7, allGlobals.size)
        assertTrue(allGlobals.any { it.name == "fMaxLineSpeed" })
        assertTrue(allGlobals.any { it.name == "nSharedCounter" })
    }

    @Test
    fun `distinguishes qualified_only ENUMs from unqualified ENUMs`(@TempDir tempDir: Path) {
        copyFixture(tempDir, "E_MachineMode.TcDUT", "DUTs")
        Files.writeString(
            tempDir.resolve("DUTs/E_Color.st"),
            """
            TYPE E_Color :
            (
                Red := 1,
                Green := 2,
                Blue := 3
            );
            END_TYPE
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)
        assertNull(store.findUnqualifiedEnumValue("Auto"))
        assertEquals("E_MachineMode", store.findQualifiedOnlyEnumOwner("auto")?.name)
        assertEquals("Auto", store.resolveMember("E_MachineMode", "Auto")?.name)

        assertEquals("Red", store.findUnqualifiedEnumValue("red")?.name)
        assertNull(store.findQualifiedOnlyEnumOwner("Red"))
    }

    // -------------------------------------------------------------------------
    // 14..16: TcBuiltinCatalog (FBs, ADS/System/IEC Functions, Types, Conversions, Constants)
    // -------------------------------------------------------------------------

    @Test
    fun `TcBuiltinCatalog provides standard TwinCAT FBs and resolves their IO members case-insensitively`() {
        val expectedFbs = listOf(
            "TON", "TOF", "TP", "R_TRIG", "F_TRIG",
            "CTU", "CTD", "CTUD", "SR", "RS",
            "NT_GetTime", "FB_LocalSystemTime",
            "ADSREAD", "ADSWRITE", "ADSREADWRITE",
        )
        for (fbName in expectedFbs) {
            val fb = TcBuiltinCatalog.findType(fbName)
            assertNotNull(fb, "Expected built-in FB '$fbName'")
            assertEquals(TcSymbolKind.BUILTIN_FB, fb?.kind)
            assertTrue(fb?.isBuiltin == true)
            assertFalse(fb?.documentation.isNullOrBlank(), "Expected documentation for '$fbName'")
            assertTrue(fb!!.variables.isNotEmpty(), "Expected IOs for '$fbName'")
        }

        // TON exact signature & library-qualified lookup
        val ton = requireNotNull(TcBuiltinCatalog.findType("ton"))
        assertEquals(listOf("IN", "PT"), ton.inputParameters.map { it.name })
        assertEquals(listOf("Q", "ET"), ton.outputParameters.map { it.name })
        assertEquals("TON", TcBuiltinCatalog.findType("Tc2_Standard.TON")?.name)

        val store = TcProjectSymbolStore()
        assertEquals("BOOL", store.resolveMember("TON", "IN")?.typeName)
        assertEquals("TIME", store.resolveMember("TON", "PT")?.typeName)
        assertEquals("BOOL", store.resolveMember("ton", "q")?.typeName)
        assertEquals("TIME", store.resolveMember("TON", "ET")?.typeName)
        assertEquals(4, store.getMembersOf("TON").size)

        // R_TRIG & ADSREAD & TIMESTRUCT
        assertEquals(listOf("CLK"), TcBuiltinCatalog.findType("R_TRIG")?.inputParameters?.map { it.name })
        assertEquals(listOf("Q"), TcBuiltinCatalog.findType("R_TRIG")?.outputParameters?.map { it.name })
        assertEquals("UDINT", store.resolveMember("ADSREAD", "ERRID")?.typeName)
        assertEquals("WORD", store.resolveMember("TIMESTRUCT", "wYear")?.typeName)
    }

    @Test
    fun `TcBuiltinCatalog provides Beckhoff ADS logging and IEC standard functions with exact parameters`() {
        val adsLogStr = requireNotNull(TcBuiltinCatalog.findType("ADSLOGSTR"))
        assertEquals(TcSymbolKind.BUILTIN_FUNCTION, adsLogStr.kind)
        assertEquals("DINT", adsLogStr.returnType)
        assertEquals(listOf("msgCtrlMask", "msgFmtStr", "strArg"), adsLogStr.inputParameters.map { it.name })

        val adsLogDint = requireNotNull(TcBuiltinCatalog.findType("adslogdint"))
        assertEquals("DINT", adsLogDint.returnType)
        assertEquals(listOf("msgCtrlMask", "msgFmtStr", "dintArg"), adsLogDint.inputParameters.map { it.name })

        val adsLogLreal = requireNotNull(TcBuiltinCatalog.findType("ADSLOGLREAL"))
        assertEquals("DINT", adsLogLreal.returnType)
        assertEquals(listOf("msgCtrlMask", "msgFmtStr", "lrealArg"), adsLogLreal.inputParameters.map { it.name })

        val adr = requireNotNull(TcBuiltinCatalog.findType("ADR"))
        assertEquals("PVOID", adr.returnType)
        assertEquals(1, adr.inputParameters.size)

        val sizeOf = requireNotNull(TcBuiltinCatalog.findType("SIZEOF"))
        assertEquals("UDINT", sizeOf.returnType)

        val expectedFunctions = listOf(
            "REF", "MEMCPY", "MEMSET", "MEMCMP", "MEMMOVE",
            "F_ToLCase", "F_ToUCase",
            "CONCAT", "LEN", "LEFT", "RIGHT", "MID", "FIND", "DELETE", "INSERT", "REPLACE",
            "ABS", "SQRT", "LN", "LOG", "EXP", "SIN", "COS", "TAN",
            "MIN", "MAX", "LIMIT", "SEL", "MUX",
            "SHL", "SHR", "ROL", "ROR",
        )
        for (fnName in expectedFunctions) {
            val fn = TcBuiltinCatalog.findFunction(fnName)
            assertNotNull(fn, "Expected built-in function '$fnName'")
            assertEquals(TcSymbolKind.BUILTIN_FUNCTION, fn?.kind)
            assertNotNull(fn?.returnType, "Expected returnType for '$fnName'")
            assertTrue(fn!!.inputParameters.isNotEmpty(), "Expected parameters for '$fnName'")
        }
    }

    @Test
    fun `TcBuiltinCatalog recognizes elementary types, dynamic IEC conversion functions, and ADSLOG_MSGTYPE constants`() {
        val elementaryTypes = listOf(
            "BOOL", "BYTE", "WORD", "DWORD", "LWORD",
            "SINT", "USINT", "INT", "UINT", "DINT", "UDINT", "LINT", "ULINT",
            "REAL", "LREAL", "STRING", "WSTRING",
            "TIME", "LTIME", "DATE", "LDATE", "TOD", "TIME_OF_DAY", "DT", "DATE_AND_TIME",
            "PVOID", "UXINT", "XINT", "XWORD", "BIT",
        )
        assertEquals(30, TcBuiltinCatalog.allElementaryTypes().size)
        for (typeName in elementaryTypes) {
            assertTrue(TcBuiltinCatalog.isElementaryType(typeName), "Expected elementary type '$typeName'")
            assertEquals(TcSymbolKind.BUILTIN_TYPE, TcBuiltinCatalog.findType(typeName.lowercase())?.kind)
        }

        // Dynamic *_TO_* conversion functions
        val intToLreal = requireNotNull(TcBuiltinCatalog.resolveConversionFunction("int_to_lreal"))
        assertEquals("INT_TO_LREAL", intToLreal.name)
        assertEquals(TcSymbolKind.BUILTIN_FUNCTION, intToLreal.kind)
        assertEquals("LREAL", intToLreal.returnType)
        assertEquals("INT", intToLreal.inputParameters.single().typeName)

        assertEquals("STRING", TcBuiltinCatalog.findType("DINT_TO_STRING")?.returnType)
        assertEquals("INT", TcBuiltinCatalog.findType("BOOL_TO_INT")?.returnType)
        assertEquals("DINT", TcBuiltinCatalog.findType("REAL_TO_DINT")?.returnType)
        assertEquals("TIME", TcBuiltinCatalog.findType("UDINT_TO_TIME")?.returnType)
        assertEquals("UDINT", TcBuiltinCatalog.findType("TIME_OF_DAY_TO_UDINT")?.returnType)
        assertEquals("LREAL", TcBuiltinCatalog.findType("TO_LREAL")?.returnType)

        // Invalid conversions rejected
        assertNull(TcBuiltinCatalog.resolveConversionFunction("FOO_TO_BAR"))
        assertNull(TcBuiltinCatalog.resolveConversionFunction("INT_TO_INT"))
        assertNull(TcBuiltinCatalog.resolveConversionFunction("A_TO_B_TO_C"))

        // ADSLOG_MSGTYPE_* constants
        val expectedConstants = listOf(
            "ADSLOG_MSGTYPE_HINT",
            "ADSLOG_MSGTYPE_WARN",
            "ADSLOG_MSGTYPE_ERROR",
            "ADSLOG_MSGTYPE_LOG",
            "ADSLOG_MSGTYPE_MSGBOX",
            "ADSLOG_MSGTYPE_STRING",
        )
        for (constName in expectedConstants) {
            val constant = TcBuiltinCatalog.findConstant(constName.lowercase())
            assertNotNull(constant, "Expected built-in constant '$constName'")
            assertEquals("DWORD", constant?.typeName)
            assertTrue(constant?.isConstant == true)
        }
        assertTrue(TcBuiltinCatalog.findConstantsByPrefix("ADSLOG_MSGTYPE_").size >= 6)
    }

    // -------------------------------------------------------------------------
    // 17..20: Live Buffer Overlay, Invalidation, Prefix Search, Advanced ST & Resilience
    // -------------------------------------------------------------------------

    @Test
    fun `live buffer overlay reflects unsaved edits immediately and clearLiveBuffer reverts to disk`(@TempDir tempDir: Path) {
        val fbPath = copyFixture(tempDir, "FB_Conveyor.TcPOU", "POUs")
        val gvlPath = copyFixture(tempDir, "GVL_Plant.TcGVL", "GVLs")
        val store = TcProjectSymbolStore(tempDir)

        // Initially from disk
        assertNull(store.resolveMember("FB_Conveyor", "StopImmediately"))
        assertTrue(store.isQualifiedOnlyGvl("GVL_Plant"))

        // Overlay unsaved ST buffer on FB_Conveyor with a new method & input
        val editedFb = """
            FUNCTION_BLOCK PUBLIC FB_Conveyor EXTENDS FB_BaseUnit
            VAR_INPUT
                bEnable : BOOL;
                fBoostFactor : LREAL := 1.25;
            END_VAR
            METHOD PUBLIC StopImmediately : BOOL
            END_METHOD
        """.trimIndent()
        store.updateLiveBuffer(fbPath.toString(), editedFb)

        assertNotNull(store.resolveMember("FB_Conveyor", "StopImmediately"))
        assertEquals("LREAL", store.resolveMember("FB_Conveyor", "fBoostFactor")?.typeName)
        assertNull(store.resolveMember("FB_Conveyor", "Act_EmergencyStop"))

        // Overlay unsaved ST buffer on GVL_Plant removing qualified_only and adding a variable
        val editedGvl = """
            VAR_GLOBAL
                fMaxLineSpeed : LREAL := 200.0;
                bLiveFlag : BOOL := FALSE;
            END_VAR
        """.trimIndent()
        store.updateLiveBuffer(gvlPath.toString(), editedGvl)

        assertFalse(store.isQualifiedOnlyGvl("GVL_Plant"))
        assertEquals("bLiveFlag", store.findUnqualifiedGlobalVariable("bLiveFlag")?.name)

        // Clearing live buffers cleanly reverts to disk XML versions
        store.clearLiveBuffer(fbPath.toString())
        store.clearLiveBuffer(gvlPath.toString())

        assertNull(store.resolveMember("FB_Conveyor", "StopImmediately"))
        assertNotNull(store.resolveMember("FB_Conveyor", "Act_EmergencyStop"))
        assertTrue(store.isQualifiedOnlyGvl("GVL_Plant"))
        assertNull(store.findUnqualifiedGlobalVariable("bLiveFlag"))
        assertEquals("120.0", store.findGlobalVariableInGvl("GVL_Plant", "fMaxLineSpeed")?.initialValue)
    }

    @Test
    fun `invalidate and mtime-aware refreshAll track disk modifications and deletions`(@TempDir tempDir: Path) {
        val stFile = tempDir.resolve("FB_Dynamic.st")
        Files.writeString(
            stFile,
            """
            FUNCTION_BLOCK FB_Dynamic
            VAR_INPUT
                nVersion : INT := 1;
            END_VAR
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)
        assertEquals("1", store.resolveMember("FB_Dynamic", "nVersion")?.let {
            (it as TcResolvedMember.Variable).variable.initialValue
        })

        // Update file on disk and bump mtime
        val oldMtime = Files.getLastModifiedTime(stFile).toMillis()
        Files.writeString(
            stFile,
            """
            FUNCTION_BLOCK FB_Dynamic
            VAR_INPUT
                nVersion : INT := 2;
                bActive : BOOL;
            END_VAR
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.setLastModifiedTime(stFile, FileTime.fromMillis(oldMtime + 5_000L))

        store.refreshAll()
        assertNotNull(store.resolveMember("FB_Dynamic", "bActive"))
        assertEquals("2", (store.resolveMember("FB_Dynamic", "nVersion") as TcResolvedMember.Variable).variable.initialValue)

        // Delete file and invalidate
        Files.delete(stFile)
        store.invalidate(stFile.toString())
        assertNull(store.findType("FB_Dynamic"))
    }

    @Test
    fun `findSymbolsByPrefix combines project symbols and builtins with project shadowing`(@TempDir tempDir: Path) {
        copyAllFixtures(tempDir)
        // Project defines its own custom TON shadowing built-in TON
        Files.writeString(
            tempDir.resolve("POUs/TON.st"),
            """
            FUNCTION_BLOCK TON
            VAR_INPUT
                bCustomIn : BOOL;
            END_VAR
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)

        // Project TON shadows built-in TON
        val ton = requireNotNull(store.findType("TON"))
        assertEquals(TcSymbolKind.FUNCTION_BLOCK, ton.kind)
        assertFalse(ton.isBuiltin)
        assertNotNull(store.resolveMember("TON", "bCustomIn"))

        // Prefix search across both project and builtins (no duplicate TON)
        val tonMatches = store.findSymbolsByPrefix("to")
        assertEquals(1, tonMatches.count { it.name.equals("TON", ignoreCase = true) })
        assertTrue(tonMatches.any { it.name == "TOF" && it.isBuiltin })
        assertTrue(tonMatches.any { it.name == "TOD" && it.isBuiltin })

        val fbMatches = store.findSymbolsByPrefix("fb_")
        assertTrue(fbMatches.any { it.name == "FB_Conveyor" && !it.isBuiltin })
        assertTrue(fbMatches.any { it.name == "FB_LocalSystemTime" && it.isBuiltin })

        val adsMatches = store.findSymbolsByPrefix("adslog")
        assertEquals(listOf("ADSLOGDINT", "ADSLOGLREAL", "ADSLOGSTR"), adsMatches.map { it.name })
    }

    @Test
    fun `extracts aliases, pointers, references, AT addresses, multi-var decls, docs, explicit ENUM, and recovers on malformed ST`() {
        val stCode = """
            /// Motor controller interface.
            INTERFACE I_Motor EXTENDS I_Actuator
            METHOD Run : BOOL
            VAR_INPUT
                fRpm : LREAL; // Target rotational speed
            END_VAR
            END_METHOD
            PROPERTY IsFaulted : BOOL
            GET
            END_GET
            END_PROPERTY
            END_INTERFACE

            (* Hardware state structure *)
            TYPE ST_MotorData :
            STRUCT
                bLimitSwitch AT %IX0.1 : BOOL; // End-stop sensor
                x, y : LREAL := 0.0;
            END_STRUCT
            END_TYPE

            TYPE T_MotorAlias : ST_MotorData; END_TYPE

            TYPE E_ExplicitState :
            ENUM
                Stopped := 0,
                Starting := 1,
                Running := 2
            END_ENUM
            END_TYPE

            FUNCTION_BLOCK FB_Motor
            VAR CONSTANT
                cMaxRpm : LREAL := 3000.0;
            END_VAR
            VAR RETAIN
                nHours : UDINT;
            END_VAR
            VAR
                pData : POINTER TO ST_MotorData;
                rAlias : REFERENCE TO T_MotorAlias;
                fbSub : FB_SubUnit(nChannel := 1);
            END_VAR
            END_FUNCTION_BLOCK
        """.trimIndent()

        val store = TcProjectSymbolStore()
        store.updateLiveBuffer("virtual://advanced.st", stCode)

        // Interface + documentation
        val iface = requireNotNull(store.findType("I_Motor"))
        assertEquals(TcSymbolKind.INTERFACE, iface.kind)
        assertEquals("I_Actuator", iface.extendsType)
        assertEquals("Motor controller interface.", iface.documentation)
        assertEquals(listOf("Run", "IsFaulted"), iface.members.map { it.name })
        assertEquals("Target rotational speed", iface.members[0].parameters.single().documentation)

        // Struct with AT address, inline doc (must not leak to x/y!), and multi-variable declaration
        val motorData = requireNotNull(store.findType("ST_MotorData"))
        assertEquals("Hardware state structure", motorData.documentation)
        assertEquals(3, motorData.variables.size)
        val limitSwitch = motorData.variables[0]
        assertEquals("%IX0.1", limitSwitch.directAddress)
        assertEquals("End-stop sensor", limitSwitch.documentation)
        assertEquals("x", motorData.variables[1].name)
        assertNull(motorData.variables[1].documentation)
        assertEquals("y", motorData.variables[2].name)
        assertEquals("0.0", motorData.variables[2].initialValue)

        // ALIAS, POINTER TO, and REFERENCE TO member unwrapping
        val alias = requireNotNull(store.findType("T_MotorAlias"))
        assertEquals(TcSymbolKind.ALIAS, alias.kind)
        assertEquals("ST_MotorData", alias.aliasTarget)
        assertEquals("BOOL", store.resolveMember("T_MotorAlias", "bLimitSwitch")?.typeName)
        assertEquals("BOOL", store.resolveMember("POINTER TO ST_MotorData", "bLimitSwitch")?.typeName)
        assertEquals("LREAL", store.resolveMember("REFERENCE TO T_MotorAlias", "x")?.typeName)

        // Explicit ENUM ... END_ENUM
        val explicitEnum = requireNotNull(store.findType("E_ExplicitState"))
        assertEquals(TcSymbolKind.ENUM, explicitEnum.kind)
        assertEquals(listOf("Stopped", "Starting", "Running"), explicitEnum.enumValues.map { it.name })
        assertEquals("2", explicitEnum.enumValues[2].explicitValue)

        // CONSTANT, RETAIN, and FB_init constructor stripping
        val fbMotor = requireNotNull(store.findType("FB_Motor"))
        val varsByName = fbMotor.variables.associateBy { it.name }
        assertTrue(varsByName["cMaxRpm"]?.isConstant == true)
        assertTrue(varsByName["nHours"]?.isRetain == true)
        assertEquals("FB_SubUnit", varsByName["fbSub"]?.typeName)

        // Graceful recovery on malformed / partially typed ST
        val malformed = TcSymbolIndex.indexStText(
            """
            FUNCTION_BLOCK FB_HalfTyped
            VAR_INPUT
                bGood : BOOL;
                bIncomplete :
            VAR_OUTPUT
                nAfterRecovery : DINT;
            END_VAR
            METHOD PUBLIC PartialMethod :
            """.trimIndent(),
            filePath = "virtual://malformed.st",
            fileKind = TcFileKind.POU,
        )
        val recoveredFb = malformed.types.single()
        assertEquals("FB_HalfTyped", recoveredFb.name)
        assertTrue(recoveredFb.variables.any { it.name == "bGood" && it.typeName == "BOOL" })
        assertTrue(recoveredFb.variables.any { it.name == "nAfterRecovery" && it.typeName == "DINT" })
    }

    @Test
    fun `discovers PLC project files via plcproj, indexes xml bytes, and resolves STRUCT EXTENDS chains`(@TempDir tempDir: Path) {
        copyAllFixtures(tempDir)
        val plcProjXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>PlantPlc</Name>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="POUs\MAIN.TcPOU"><SubType>Code</SubType></Compile>
                <Compile Include="POUs\FB_Conveyor.TcPOU"><SubType>Code</SubType></Compile>
                <Compile Include="POUs\FC_ScaleValue.TcPOU"><SubType>Code</SubType></Compile>
                <Compile Include="DUTs\ST_DriveState.TcDUT"><SubType>Code</SubType></Compile>
                <Compile Include="DUTs\E_MachineMode.TcDUT"><SubType>Code</SubType></Compile>
                <Compile Include="DUTs\U_RawBytes.TcDUT"><SubType>Code</SubType></Compile>
                <Compile Include="GVLs\GVL_Plant.TcGVL"><SubType>Code</SubType></Compile>
              </ItemGroup>
            </Project>
        """.trimIndent()
        Files.writeString(tempDir.resolve("PlantPlc.plcproj"), plcProjXml, StandardCharsets.UTF_8)

        // Add a standalone .st file with STRUCT EXTENDS ST_DriveState
        Files.writeString(
            tempDir.resolve("DUTs/ST_ExtendedDriveState.st"),
            """
            TYPE ST_ExtendedDriveState EXTENDS ST_DriveState :
            STRUCT
                fTemperatureC : LREAL;
            END_STRUCT
            END_TYPE
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)
        assertEquals(8, store.findAllTypes().size)
        assertTrue(store.findAllTypes(includeBuiltins = true).size > 8)

        val extStruct = requireNotNull(store.findType("ST_ExtendedDriveState"))
        assertEquals("ST_DriveState", extStruct.extendsType)

        // Own field + inherited field from ST_DriveState
        val tempField = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("ST_ExtendedDriveState", "fTemperatureC"))
        assertFalse(tempField.inherited)
        val inheritedField = assertInstanceOf(TcResolvedMember.Variable::class.java, store.resolveMember("ST_ExtendedDriveState", "fActualVelocity"))
        assertTrue(inheritedField.inherited)
        assertEquals("ST_DriveState", inheritedField.declaringTypeName)

        // Verify TcSymbolIndex.indexXmlBytes works directly on fixture bytes
        val fromBytes = TcSymbolIndex.indexXmlBytes(readFixtureBytes("FC_ScaleValue.TcPOU"), "mem/FC_ScaleValue.TcPOU")
        assertEquals("FC_ScaleValue", fromBytes.types.single().name)
        assertEquals("LREAL", fromBytes.types.single().returnType)
    }

    @Test
    fun `indexProjectFiles uses modification-stamp cache and supports refreshFile and removeFile`(@TempDir tempDir: Path) {
        val paths = copyAllFixtures(tempDir)
        val extraSt = tempDir.resolve("POUs/FB_Extra.st")
        Files.writeString(
            extraSt,
            """
            FUNCTION_BLOCK FB_Extra
            VAR_INPUT
                nInitial : INT := 10;
            END_VAR
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore()
        val allFiles = paths.values + listOf(extraSt)
        store.indexProjectFiles(allFiles)

        assertEquals(8, store.findAllTypes().size)
        val firstParseCount = store.diskParseCount
        assertEquals(8L, firstParseCount)

        // Repeated indexProjectFiles without mtime changes must hit cache and parse 0 files
        store.indexProjectFiles(allFiles)
        assertEquals(firstParseCount, store.diskParseCount)

        // Modify FB_Extra.st with bumped mtime -> only that 1 file is re-parsed
        val oldMtime = Files.getLastModifiedTime(extraSt).toMillis()
        Files.writeString(
            extraSt,
            """
            FUNCTION_BLOCK FB_Extra
            VAR_INPUT
                nInitial : INT := 20;
                bUpdated : BOOL;
            END_VAR
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.setLastModifiedTime(extraSt, FileTime.fromMillis(oldMtime + 5_000L))

        store.indexProjectFiles(allFiles)
        assertEquals(firstParseCount + 1L, store.diskParseCount)
        assertNotNull(store.resolveMember("FB_Extra", "bUpdated"))

        // refreshFile re-parses modified file even without mtime bump
        Files.writeString(
            extraSt,
            """
            FUNCTION_BLOCK FB_Extra
            VAR_INPUT
                nRefreshed : DINT;
            END_VAR
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        store.refreshFile(extraSt)
        assertNotNull(store.resolveMember("FB_Extra", "nRefreshed"))
        assertNull(store.resolveMember("FB_Extra", "bUpdated"))

        // removeFile removes symbols from store
        store.removeFile(extraSt)
        assertNull(store.findType("FB_Extra"))
        assertEquals(7, store.findAllTypes().size)
    }

    @Test
    fun `updateFromProjectedSt, global variable helpers, and resolveVariableType work consistently`(@TempDir tempDir: Path) {
        val gvlPlantPath = copyFixture(tempDir, "GVL_Plant.TcGVL", "GVLs")
        val gvlSharedPath = tempDir.resolve("GVLs/GVL_Shared.TcGVL")
        Files.writeString(
            gvlSharedPath,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <GVL Name="GVL_Shared" Id="{99999999-0000-4000-8000-000000000002}">
                <Declaration><![CDATA[VAR_GLOBAL
                nSharedCounter : UDINT := 1;
                fMaxLineSpeed : LREAL := 99.0;
            END_VAR]]></Declaration>
              </GVL>
            </TcPlcObject>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)

        // resolveUnqualifiedGlobal excludes qualified_only GVL_Plant, returns only GVL_Shared
        val maxSpeedUnqualified = store.resolveUnqualifiedGlobal("fMaxLineSpeed")
        assertEquals(1, maxSpeedUnqualified.size)
        assertEquals("GVL_Shared", maxSpeedUnqualified.single().ownerName)
        assertTrue(store.resolveUnqualifiedGlobal("bEmergencyStopOk").isEmpty())
        assertEquals(1, store.resolveUnqualifiedGlobal("ADSLOG_MSGTYPE_ERROR").size)

        // resolveQualifiedGvlMember resolves members in both qualified_only and unqualified GVLs
        assertEquals("LREAL", store.resolveQualifiedGvlMember("gvl_plant", "fmaxlinespeed")?.typeName)
        assertEquals("UDINT", store.resolveQualifiedGvlMember("gvl_shared", "nsharedcounter")?.typeName)

        // findGlobalVariables(name) returns across all GVLs
        assertEquals(2, store.findGlobalVariables("fmaxlinespeed").size)
        assertEquals(6, store.findGlobalVariables(null).size)

        // resolveVariableType unwraps POINTER TO, REFERENCE TO, ARRAY[...] OF, STRING(...), and constructor args
        assertEquals("ST_DriveState", store.resolveVariableType("POINTER TO ST_DriveState"))
        assertEquals("FB_Conveyor", store.resolveVariableType("REFERENCE TO FB_Conveyor"))
        assertEquals("U_RawBytes", store.resolveVariableType("POINTER TO REFERENCE TO U_RawBytes"))
        assertEquals("BYTE", store.resolveVariableType("ARRAY[0..3] OF BYTE"))
        assertEquals("ST_DriveState", store.resolveVariableType("ARRAY[0..1, 1..4] OF POINTER TO ST_DriveState"))
        assertEquals("STRING", store.resolveVariableType("STRING(80)"))
        assertEquals("STRING", store.resolveVariableType("STRING[40]"))
        assertEquals("WSTRING", store.resolveVariableType("WSTRING(255)"))
        assertEquals("FB_SubUnit", store.resolveVariableType("FB_SubUnit(nChannel := 1)"))
        assertEquals("LREAL", store.resolveVariableType("LREAL"))

        // updateFromProjectedSt overlays unsaved projected buffer with explicit modificationStamp
        val stamp = 123_456_789L
        store.updateFromProjectedSt(
            filePath = gvlPlantPath.toString(),
            stText = """
                {attribute 'qualified_only'}
                VAR_GLOBAL
                    bEmergencyStopOk : BOOL := FALSE;
                    sLiveAdded : STRING(20) := 'ok';
                END_VAR
            """.trimIndent(),
            modificationStamp = stamp,
        )
        assertEquals(stamp, store.getFileSymbols(gvlPlantPath.toString())?.modificationStamp)
        assertEquals("STRING(20)", store.resolveQualifiedGvlMember("GVL_Plant", "sLiveAdded")?.typeName)
        assertTrue(store.resolveUnqualifiedGlobal("sLiveAdded").isEmpty())
    }

    @Test
    fun `getAllMembers, IMPLEMENTS interfaces, findMemberInType, and findVisibleSymbolsInScope resolve full hierarchy`(@TempDir tempDir: Path) {
        copyFixture(tempDir, "GVL_Plant.TcGVL", "GVLs")
        Files.createDirectories(tempDir.resolve("DUTs"))
        Files.createDirectories(tempDir.resolve("POUs"))
        Files.writeString(
            tempDir.resolve("GVLs/GVL_Open.st"),
            """
            VAR_GLOBAL
                bGlobalReady : BOOL := TRUE;
            END_VAR
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            tempDir.resolve("DUTs/E_OpenState.st"),
            """
            TYPE E_OpenState :
            (
                Init := 0,
                Ready := 1
            );
            END_TYPE
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            tempDir.resolve("POUs/MotionHierarchy.st"),
            """
            INTERFACE I_BaseDevice
            METHOD ResetDevice : BOOL
            END_METHOD
            PROPERTY DeviceId : UDINT
            GET
            END_GET
            END_PROPERTY
            END_INTERFACE

            INTERFACE I_Conveyor EXTENDS I_BaseDevice
            METHOD StartConveyor : BOOL
            VAR_INPUT
                fSpeed : LREAL;
            END_VAR
            END_METHOD
            METHOD ResetDevice : BOOL
            END_METHOD
            END_INTERFACE

            FUNCTION_BLOCK FB_BaseMotion
            VAR_INPUT
                bPowerOn : BOOL;
            END_VAR
            METHOD ResetDevice : BOOL
            END_METHOD
            END_FUNCTION_BLOCK

            FUNCTION_BLOCK FB_BeltConveyor EXTENDS FB_BaseMotion IMPLEMENTS I_Conveyor
            VAR_INPUT
                bEnable : BOOL;
            END_VAR
            VAR
                _nState : INT;
            END_VAR
            METHOD PUBLIC RunStep : BOOL
            VAR_INPUT
                fTarget : LREAL;
            END_VAR
            VAR
                fDelta : LREAL;
            END_VAR
            END_METHOD
            END_FUNCTION_BLOCK
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val store = TcProjectSymbolStore(tempDir)

        val allMembers = store.getAllMembers("FB_BeltConveyor")
        val byLower = allMembers.associateBy { it.name.lowercase() }

        // Own members
        assertFalse(requireNotNull(byLower["benable"]).inherited)
        assertFalse(requireNotNull(byLower["runstep"]).inherited)
        // Inherited from EXTENDS FB_BaseMotion
        assertTrue(requireNotNull(byLower["bpoweron"]).inherited)
        assertEquals("FB_BaseMotion", byLower["bpoweron"]?.declaringTypeName)
        // EXTENDS concrete ResetDevice shadows I_Conveyor / I_BaseDevice interface signature
        val resetMember = requireNotNull(byLower["resetdevice"])
        assertTrue(resetMember.inherited)
        assertEquals("FB_BaseMotion", resetMember.declaringTypeName)
        // Inherited from IMPLEMENTS I_Conveyor and its EXTENDS I_BaseDevice
        val startConveyor = requireNotNull(byLower["startconveyor"])
        assertTrue(startConveyor.inherited)
        assertEquals("I_Conveyor", startConveyor.declaringTypeName)
        val deviceId = requireNotNull(byLower["deviceid"])
        assertTrue(deviceId.inherited)
        assertEquals("I_BaseDevice", deviceId.declaringTypeName)

        // findMemberInType with includeInherited = true vs false
        assertNotNull(store.findMemberInType("FB_BeltConveyor", "bPowerOn", includeInherited = true))
        assertNull(store.findMemberInType("FB_BeltConveyor", "bPowerOn", includeInherited = false))
        assertNotNull(store.findMemberInType("FB_BeltConveyor", "RunStep", includeInherited = false))

        // findVisibleSymbolsInScope inside FB_BeltConveyor.RunStep
        val scope = store.findVisibleSymbolsInScope(pouName = "FB_BeltConveyor", memberName = "RunStep")
        assertEquals(listOf("fTarget", "fDelta"), scope.localVariables.map { it.name })
        assertEquals(listOf("bEnable", "_nState"), scope.pouVariables.map { it.name })
        assertEquals(listOf("bPowerOn"), scope.inheritedVariables.map { it.name })
        assertEquals("fTarget", scope.findVariable("ftarget")?.name)
        assertEquals("_nState", scope.findVariable("_nstate")?.name)
        assertEquals("bPowerOn", scope.findVariable("bpoweron")?.name)
        assertEquals("bGlobalReady", scope.findVariable("bglobalready")?.name)
        assertNull(scope.findVariable("fMaxLineSpeed")) // qualified_only GVL_Plant excluded
        assertEquals("ADSLOG_MSGTYPE_WARN", scope.findVariable("ADSLOG_MSGTYPE_WARN")?.name)
        assertTrue(scope.unqualifiedEnumValues.any { it.name == "Ready" })
        assertTrue(scope.types.any { it.name == "TON" && it.isBuiltin })
        assertTrue(scope.types.any { it.name == "FB_BeltConveyor" && !it.isBuiltin })
    }
}
