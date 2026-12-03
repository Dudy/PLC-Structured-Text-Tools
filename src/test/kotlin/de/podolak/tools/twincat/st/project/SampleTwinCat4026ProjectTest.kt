package de.podolak.tools.twincat.st.project

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.TokenType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcProjectSymbolStore
import de.podolak.tools.twincat.st.index.TcResolvedMember
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.TcDutKind
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcPouKind
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.parser.StParserDefinition
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcStSplitter
import de.podolak.tools.twincat.st.xml.TcXmlParser
import de.podolak.tools.twincat.st.xml.TcXmlSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SampleTwinCat4026ProjectTest {

    private lateinit var fixture: CodeInsightTestFixture

    private val sampleRoot: Path = Path.of("sample-twincat-project")
    private val guidRegex = Regex("""^\{[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\}$""")

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "SampleTwinCat4026ProjectTest",
        )
        fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()
    }

    @AfterAll
    fun tearDownFixture() {
        if (::fixture.isInitialized) {
            fixture.tearDown()
        }
    }

    @Test
    fun `discovers PlcApp plcproj, parent tsproj, parent sln, and all 6 source files`() {
        assertTrue(Files.isDirectory(sampleRoot), "Expected sample-twincat-project directory at ${sampleRoot.toAbsolutePath()}")
        assertTrue(TcProjectService.isTwinCatDirectory(sampleRoot))

        val projects = TcProjectService.discoverProjectsIn(sampleRoot)
        assertEquals(1, projects.size)

        val plcProject = projects.single()
        val expectedPlcProj = sampleRoot.resolve("SamplePlc/PlcApp/PlcApp.plcproj").toAbsolutePath().normalize()
        val expectedTsProj = sampleRoot.resolve("SamplePlc/SamplePlc.tsproj").toAbsolutePath().normalize()
        val expectedSln = sampleRoot.resolve("SampleTwinCat4026.sln").toAbsolutePath().normalize()

        assertEquals("PlcApp", plcProject.name)
        assertEquals(expectedPlcProj.toString(), plcProject.plcProjPath)
        assertEquals(expectedTsProj.toString(), plcProject.tsProjPath)
        assertEquals(expectedSln.toString(), plcProject.solutionPath)
        assertEquals(listOf("DUTs", "GVLs", "POUs"), plcProject.folders)

        val tsInfo = PlcProjParser.parseTsProj(expectedTsProj)
        assertEquals("SamplePlc", tsInfo.name)
        assertEquals("3.1.4026.13", tsInfo.tcVersion)
        assertEquals(listOf(expectedPlcProj), tsInfo.plcProjects.map { it.absolutePlcProjPath })

        val slnInfo = PlcProjParser.parseSolution(expectedSln)
        assertEquals("SampleTwinCat4026", slnInfo.name)
        assertEquals(listOf(expectedTsProj), slnInfo.tsProjPaths)

        assertEquals(6, plcProject.files.size)
        val byRelative = plcProject.files.associateBy { it.relativePath }
        assertEquals(
            setOf(
                "DUTs/E_DriveState.TcDUT",
                "DUTs/ST_DriveStatus.TcDUT",
                "GVLs/GVL_Plant.TcGVL",
                "POUs/FC_ScaleLinear.TcPOU",
                "POUs/FB_ConveyorDrive.TcPOU",
                "POUs/MAIN.TcPOU",
            ),
            byRelative.keys,
        )
        assertEquals(TcFileKind.DUT, byRelative.getValue("DUTs/E_DriveState.TcDUT").kind)
        assertEquals(TcFileKind.DUT, byRelative.getValue("DUTs/ST_DriveStatus.TcDUT").kind)
        assertEquals(TcFileKind.GVL, byRelative.getValue("GVLs/GVL_Plant.TcGVL").kind)
        assertEquals(TcFileKind.POU, byRelative.getValue("POUs/FC_ScaleLinear.TcPOU").kind)
        assertEquals(TcFileKind.POU, byRelative.getValue("POUs/FB_ConveyorDrive.TcPOU").kind)
        assertEquals(TcFileKind.POU, byRelative.getValue("POUs/MAIN.TcPOU").kind)

        for (fileRef in plcProject.files) {
            val absPath = Path.of(requireNotNull(fileRef.absolutePath))
            assertTrue(Files.isRegularFile(absPath), "Expected source file on disk: $absPath")
        }
    }

    @Test
    fun `parses every TwinCAT XML file, parses projected ST with zero PSI errors, and round-trips losslessly`() {
        val plcProject = TcProjectService.discoverProjectsIn(sampleRoot).single()
        val parserDefinition = StParserDefinition()
        val seenGuids = mutableSetOf<String>()

        for (fileRef in plcProject.files) {
            val filePath = Path.of(requireNotNull(fileRef.absolutePath))
            val fileName = filePath.fileName.toString()
            val originalBytes = Files.readAllBytes(filePath)

            val parsed = TcXmlParser.parseBytes(originalBytes, fileName = fileName)
            assertEquals("3.1.4026.13", parsed.metadata.productVersion, "Unexpected ProductVersion in $fileName")
            assertTrue(guidRegex.matches(parsed.id), "Expected valid TwinCAT GUID in $fileName, got ${parsed.id}")
            assertTrue(seenGuids.add(parsed.id), "Duplicate GUID ${parsed.id} in $fileName")

            val projected = TcStProjector.project(parsed)
            assertFalse(projected.stText.contains('\r'), "Projected ST for $fileName must use LF line endings")

            // Verify StLexer produces zero BAD_CHARACTER tokens
            val lexer = parserDefinition.createLexer(fixture.project)
            lexer.start(projected.stText)
            while (lexer.tokenType != null) {
                assertFalse(
                    lexer.tokenType == TokenType.BAD_CHARACTER,
                    "Unexpected BAD_CHARACTER token '${lexer.tokenText}' in projected ST of $fileName",
                )
                lexer.advance()
            }

            // Verify StParserDefinition produces a valid StFile with zero PsiErrorElements
            val psiFile = EdtTestUtil.runInEdtAndGet(
                ThrowableComputable {
                    fixture.configureByText(StFileType, projected.stText)
                },
            )
            ReadAction.run<RuntimeException> {
                assertInstanceOf(StFile::class.java, psiFile)
                val errors = PsiTreeUtil.collectElementsOfType(psiFile, PsiErrorElement::class.java)
                assertTrue(
                    errors.isEmpty(),
                    "Expected zero PsiErrorElements for $fileName, found ${errors.map { "${it.errorDescription} at '${it.text}'" }}",
                )
            }

            // Split back, serialize, and verify lossless byte and structural preservation
            val split = assertInstanceOf(StSplitResult.Success::class.java, TcStSplitter.split(projected.stText, parsed))
            assertEquals(projected.sourceMap, split.sourceMap, "Source map mismatch for $fileName")

            val serializedBytes = TcXmlSerializer.serializeToBytes(split.model)
            assertArrayEquals(originalBytes, serializedBytes, "Byte-level round-trip mismatch for $fileName")

            val reparsed = TcXmlParser.parseBytes(serializedBytes, fileName = fileName)
            assertEquals(parsed, reparsed, "Structural round-trip mismatch for $fileName")
            assertEquals("3.1.4026.13", reparsed.metadata.productVersion)

            when (parsed) {
                is TcPouModel -> {
                    val reparsedPou = assertInstanceOf(TcPouModel::class.java, reparsed)
                    assertNotNull(reparsedPou.lineIdsXml, "Expected POU-level <LineIds> in $fileName")
                    assertEquals(parsed.lineIdsXml, reparsedPou.lineIdsXml)

                    for (method in reparsedPou.methods) {
                        assertTrue(guidRegex.matches(method.id))
                        assertTrue(seenGuids.add(method.id), "Duplicate method GUID ${method.id}")
                        assertNotNull(method.lineIdsXml, "Expected <LineIds> on method ${method.name}")
                    }
                    for (prop in reparsedPou.properties) {
                        assertTrue(guidRegex.matches(prop.id))
                        assertTrue(seenGuids.add(prop.id), "Duplicate property GUID ${prop.id}")
                        prop.getter?.let { getter ->
                            val getterId = requireNotNull(getter.id)
                            assertTrue(guidRegex.matches(getterId))
                            assertTrue(seenGuids.add(getterId), "Duplicate getter GUID $getterId")
                            assertNotNull(getter.lineIdsXml, "Expected <LineIds> on ${prop.name}.Get")
                        }
                        prop.setter?.let { setter ->
                            val setterId = requireNotNull(setter.id)
                            assertTrue(guidRegex.matches(setterId))
                            assertTrue(seenGuids.add(setterId), "Duplicate setter GUID $setterId")
                            assertNotNull(setter.lineIdsXml, "Expected <LineIds> on ${prop.name}.Set")
                        }
                    }
                    for (action in reparsedPou.actions) {
                        assertTrue(guidRegex.matches(action.id))
                        assertTrue(seenGuids.add(action.id), "Duplicate action GUID ${action.id}")
                        assertNotNull(action.lineIdsXml, "Expected <LineIds> on action ${action.name}")
                    }

                    if (parsed.name == "FB_ConveyorDrive") {
                        assertEquals(TcPouKind.FUNCTION_BLOCK, reparsedPou.pouKind)
                        assertEquals(listOf("Reset", "SetEmergencyStop"), reparsedPou.methods.map { it.name })
                        assertEquals(listOf("TargetSpeed"), reparsedPou.properties.map { it.name })
                        assertNotNull(reparsedPou.properties.single().getter)
                        assertNotNull(reparsedPou.properties.single().setter)
                        assertEquals(listOf("Act_UpdateDiagnostics"), reparsedPou.actions.map { it.name })
                        assertEquals(3, reparsedPou.preservedObjectExtraNodes.size)
                        assertTrue(reparsedPou.preservedObjectExtraNodes.any { it.contains("<Folder Name=\"Methods\"") })
                        assertTrue(reparsedPou.preservedObjectExtraNodes.any { it.contains("<Folder Name=\"Properties\"") })
                        assertTrue(reparsedPou.preservedObjectExtraNodes.any { it.contains("<Folder Name=\"Actions\"") })
                    }
                }

                is TcDutModel -> {
                    val reparsedDut = assertInstanceOf(TcDutModel::class.java, reparsed)
                    when (reparsedDut.name) {
                        "E_DriveState" -> assertEquals(TcDutKind.ENUM, reparsedDut.dutKind)
                        "ST_DriveStatus" -> assertEquals(TcDutKind.STRUCT, reparsedDut.dutKind)
                    }
                }

                is TcGvlModel -> {
                    val reparsedGvl = assertInstanceOf(TcGvlModel::class.java, reparsed)
                    assertTrue(reparsedGvl.qualifiedOnly)
                }
            }
        }
    }

    @Test
    fun `indexes sample-twincat-project with TcProjectSymbolStore and resolves cross-file types, members, qualified_only GVL, and enums`() {
        val store = TcProjectSymbolStore(sampleRoot)

        val types = store.findAllTypes()
        assertEquals(6, types.size)
        assertEquals(
            setOf("E_DriveState", "ST_DriveStatus", "GVL_Plant", "FC_ScaleLinear", "FB_ConveyorDrive", "MAIN"),
            types.map { it.name }.toSet(),
        )

        // Cross-file type references in MAIN, FB_ConveyorDrive, ST_DriveStatus, and FC_ScaleLinear
        val mainType = requireNotNull(store.findType("main"))
        assertEquals(TcSymbolKind.PROGRAM, mainType.kind)
        val mainVars = mainType.variables.associateBy { it.name }
        assertEquals("FB_ConveyorDrive", mainVars["fbConveyorDrive"]?.typeName)
        assertEquals("ST_DriveStatus", mainVars["stDriveStatus"]?.typeName)

        val statusType = requireNotNull(store.findType("ST_DriveStatus"))
        assertEquals(TcSymbolKind.STRUCT, statusType.kind)
        assertEquals("E_DriveState", store.resolveMember("ST_DriveStatus", "eState")?.typeName)
        assertEquals("BOOL", store.resolveMember("ST_DriveStatus", "bEnabled")?.typeName)
        assertEquals("BOOL", store.resolveMember("ST_DriveStatus", "bFault")?.typeName)
        assertEquals("LREAL", store.resolveMember("ST_DriveStatus", "fTargetSpeed")?.typeName)
        assertEquals("LREAL", store.resolveMember("ST_DriveStatus", "fActualSpeed")?.typeName)
        assertEquals("UDINT", store.resolveMember("ST_DriveStatus", "nFaultCode")?.typeName)
        assertEquals("STRING(80)", store.resolveMember("ST_DriveStatus", "sLastMessage")?.typeName)

        val scaleFn = requireNotNull(store.findType("FC_ScaleLinear"))
        assertEquals(TcSymbolKind.FUNCTION, scaleFn.kind)
        assertEquals("LREAL", scaleFn.returnType)
        assertEquals(
            listOf("fRawValue", "fInMin", "fInMax", "fOutMin", "fOutMax"),
            scaleFn.inputParameters.map { it.name },
        )

        // FB_ConveyorDrive members: Reset method, SetEmergencyStop method, TargetSpeed property, Act_UpdateDiagnostics action
        val driveType = requireNotNull(store.findType("FB_ConveyorDrive"))
        assertEquals(TcSymbolKind.FUNCTION_BLOCK, driveType.kind)
        assertEquals("ST_DriveStatus", store.resolveMember("FB_ConveyorDrive", "stStatus")?.typeName)
        assertEquals("TON", driveType.variables.first { it.name == "_tonStartup" }.typeName)
        assertEquals("R_TRIG", driveType.variables.first { it.name == "_rTrigFault" }.typeName)

        val resetMethod = assertInstanceOf(
            TcResolvedMember.Member::class.java,
            store.resolveMember("FB_ConveyorDrive", "Reset"),
        )
        assertEquals(TcSymbolKind.METHOD, resetMethod.kind)
        assertEquals("BOOL", resetMethod.typeName)
        assertEquals("PUBLIC", resetMethod.member.accessModifier)
        assertEquals("bClearTargetSpeed", resetMethod.member.inputParameters.single().name)
        assertEquals(TcVarScope.VAR_INPUT, resetMethod.member.inputParameters.single().scope)

        val estopMethod = assertInstanceOf(
            TcResolvedMember.Member::class.java,
            store.resolveMember("FB_ConveyorDrive", "SetEmergencyStop"),
        )
        assertEquals(TcSymbolKind.METHOD, estopMethod.kind)
        assertEquals("BOOL", estopMethod.typeName)
        assertEquals("sReason", estopMethod.member.inputParameters.single().name)

        val targetSpeedProp = assertInstanceOf(
            TcResolvedMember.Member::class.java,
            store.resolveMember("FB_ConveyorDrive", "TargetSpeed"),
        )
        assertEquals(TcSymbolKind.PROPERTY, targetSpeedProp.kind)
        assertEquals("LREAL", targetSpeedProp.typeName)
        assertTrue(targetSpeedProp.member.hasGetter)
        assertTrue(targetSpeedProp.member.hasSetter)

        val diagAction = assertInstanceOf(
            TcResolvedMember.Member::class.java,
            store.resolveMember("FB_ConveyorDrive", "Act_UpdateDiagnostics"),
        )
        assertEquals(TcSymbolKind.ACTION, diagAction.kind)
        assertNull(diagAction.typeName)

        // Built-in TwinCAT symbols used by FB_ConveyorDrive and MAIN
        assertEquals("BOOL", store.resolveMember("TON", "Q")?.typeName)
        assertEquals("BOOL", store.resolveMember("R_TRIG", "Q")?.typeName)
        assertEquals(TcSymbolKind.BUILTIN_FUNCTION, TcBuiltinCatalog.findType("ADSLOGSTR")?.kind)

        // GVL_Plant {attribute 'qualified_only'} semantics
        assertTrue(store.isQualifiedOnlyGvl("GVL_Plant"))
        assertNull(store.findUnqualifiedGlobalVariable("fMaxConveyorSpeed"))
        assertNull(store.findUnqualifiedGlobalVariable("bSafetyChainOk"))
        assertEquals("GVL_Plant", store.findQualifiedOnlyGlobalOwner("fMaxConveyorSpeed")?.name)
        assertEquals("GVL_Plant", store.findQualifiedOnlyGlobalOwner("bSafetyChainOk")?.name)

        val maxSpeed = store.findGlobalVariableInGvl("GVL_Plant", "fMaxConveyorSpeed")
        assertNotNull(maxSpeed)
        assertEquals("LREAL", maxSpeed?.typeName)
        assertEquals("150.0", maxSpeed?.initialValue)
        assertTrue(maxSpeed?.isConstant == true)

        val safetyOk = store.findGlobalVariableInGvl("GVL_Plant", "bSafetyChainOk")
        assertNotNull(safetyOk)
        assertEquals("BOOL", safetyOk?.typeName)
        assertEquals("TRUE", safetyOk?.initialValue)
        assertFalse(safetyOk?.isConstant == true)

        // E_DriveState {attribute 'qualified_only'} & E_DriveState.Running resolution
        val runningEnum = assertInstanceOf(
            TcResolvedMember.EnumValue::class.java,
            store.resolveMember("E_DriveState", "Running"),
        )
        assertEquals("Running", runningEnum.name)
        assertEquals("E_DriveState", runningEnum.typeName)
        assertEquals("2", runningEnum.enumValue.explicitValue)

        val driveStateType = requireNotNull(store.findType("E_DriveState"))
        assertTrue(driveStateType.qualifiedOnly)
        assertEquals(
            listOf("Idle" to "0", "Starting" to "1", "Running" to "2", "Stopping" to "3", "Fault" to "99"),
            driveStateType.enumValues.map { it.name to it.explicitValue },
        )
        assertNull(store.findUnqualifiedEnumValue("Running"))
        assertEquals("E_DriveState", store.findQualifiedOnlyEnumOwner("Running")?.name)
    }
}
