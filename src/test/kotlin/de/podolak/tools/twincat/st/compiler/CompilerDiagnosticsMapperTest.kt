package de.podolak.tools.twincat.st.compiler

import de.podolak.tools.twincat.st.model.SourceMapSegment
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPlcFileRef
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CompilerDiagnosticsMapperTest {

    private data class FixtureWorkspace(
        val rootDir: Path,
        val projectInfo: TcPlcProjectInfo,
        val fbConveyorPath: Path,
        val mainPath: Path,
        val driveStatePath: Path,
        val gvlPlantPath: Path,
    )

    private fun readFixtureBytes(name: String): ByteArray {
        val resourcePath = "/fixtures/$name"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test fixture resource: $resourcePath")
        return stream.use { it.readAllBytes() }
    }

    private fun setupFixtureWorkspace(tempDir: Path): FixtureWorkspace {
        val pousDir = Files.createDirectories(tempDir.resolve("POUs"))
        val dutsDir = Files.createDirectories(tempDir.resolve("DUTs"))
        val gvlsDir = Files.createDirectories(tempDir.resolve("GVLs"))

        val fbConveyorPath = pousDir.resolve("FB_Conveyor.TcPOU")
        val mainPath = pousDir.resolve("MAIN.TcPOU")
        val driveStatePath = dutsDir.resolve("ST_DriveState.TcDUT")
        val gvlPlantPath = gvlsDir.resolve("GVL_Plant.TcGVL")

        Files.write(fbConveyorPath, readFixtureBytes("FB_Conveyor.TcPOU"))
        Files.write(mainPath, readFixtureBytes("MAIN.TcPOU"))
        Files.write(driveStatePath, readFixtureBytes("ST_DriveState.TcDUT"))
        Files.write(gvlPlantPath, readFixtureBytes("GVL_Plant.TcGVL"))

        val projectInfo = TcPlcProjectInfo(
            name = "SamplePlc",
            plcProjPath = tempDir.resolve("SamplePlc.plcproj").toAbsolutePath().normalize().toString(),
            rootDir = tempDir.toAbsolutePath().normalize().toString(),
            files = listOf(
                TcPlcFileRef(
                    relativePath = "POUs/FB_Conveyor.TcPOU",
                    absolutePath = fbConveyorPath.toAbsolutePath().normalize().toString(),
                    kind = TcFileKind.POU,
                    folderPath = "POUs",
                ),
                TcPlcFileRef(
                    relativePath = "POUs/MAIN.TcPOU",
                    absolutePath = mainPath.toAbsolutePath().normalize().toString(),
                    kind = TcFileKind.POU,
                    folderPath = "POUs",
                ),
                TcPlcFileRef(
                    relativePath = "DUTs/ST_DriveState.TcDUT",
                    absolutePath = driveStatePath.toAbsolutePath().normalize().toString(),
                    kind = TcFileKind.DUT,
                    folderPath = "DUTs",
                ),
                TcPlcFileRef(
                    relativePath = "GVLs/GVL_Plant.TcGVL",
                    absolutePath = gvlPlantPath.toAbsolutePath().normalize().toString(),
                    kind = TcFileKind.GVL,
                    folderPath = "GVLs",
                ),
            ),
            folders = listOf("POUs", "DUTs", "GVLs"),
        )

        return FixtureWorkspace(
            rootDir = tempDir.toAbsolutePath().normalize(),
            projectInfo = projectInfo,
            fbConveyorPath = fbConveyorPath.toAbsolutePath().normalize(),
            mainPath = mainPath.toAbsolutePath().normalize(),
            driveStatePath = driveStatePath.toAbsolutePath().normalize(),
            gvlPlantPath = gvlPlantPath.toAbsolutePath().normalize(),
        )
    }

    private fun projectedLines(path: Path): List<String> =
        TcStProjector.project(TcXmlParser.parseFile(path)).stText.split('\n')

    // -------------------------------------------------------------------------
    // CompilerOutputParser: XaeErrorItem Normalization Tests
    // -------------------------------------------------------------------------

    @Test
    fun `maps XAE error item levels case-insensitively to ERROR, WARNING, and INFO`() {
        val items = listOf(
            XaeErrorItem(level = "error", description = "E1"),
            XaeErrorItem(level = "HIGH", description = "E2"),
            XaeErrorItem(level = "Fatal", description = "E3"),
            XaeErrorItem(level = "vsBuildErrorLevelHigh", description = "E4"),
            XaeErrorItem(level = "Warning", description = "W1"),
            XaeErrorItem(level = "medium", description = "W2"),
            XaeErrorItem(level = "vsBuildErrorLevelMedium", description = "W3"),
            XaeErrorItem(level = "Message", description = "I1"),
            XaeErrorItem(level = "info", description = "I2"),
            XaeErrorItem(level = "LOW", description = "I3"),
            XaeErrorItem(level = "vsBuildErrorLevelLow", description = "I4"),
        )

        val diagnostics = CompilerOutputParser.fromXaeErrorItems(items)
        assertEquals(items.size, diagnostics.size)
        assertEquals(
            listOf(
                DiagnosticSeverity.ERROR,
                DiagnosticSeverity.ERROR,
                DiagnosticSeverity.ERROR,
                DiagnosticSeverity.ERROR,
                DiagnosticSeverity.WARNING,
                DiagnosticSeverity.WARNING,
                DiagnosticSeverity.WARNING,
                DiagnosticSeverity.INFO,
                DiagnosticSeverity.INFO,
                DiagnosticSeverity.INFO,
                DiagnosticSeverity.INFO,
            ),
            diagnostics.map { it.severity },
        )
    }

    @Test
    fun `extracts TwinCAT C00xx error codes from item code, description prefix, or description body`() {
        val fromExplicit = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                code = "c0032",
                description = "Cannot convert type 'LREAL' to type 'INT'",
                fileName = "POUs\\MAIN.TcPOU",
                line = 12,
                column = 5,
            ),
        )
        assertEquals("C0032", fromExplicit.code)
        assertEquals("Cannot convert type 'LREAL' to type 'INT'", fromExplicit.message)

        val fromPrefix = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                code = null,
                description = "C0046: Identifier 'foo' not defined",
                fileName = "MAIN.TcPOU",
                line = 5,
                column = 1,
            ),
        )
        assertEquals("C0046", fromPrefix.code)
        assertEquals("Identifier 'foo' not defined", fromPrefix.message)

        val fromBody = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Warning",
                code = null,
                description = "PLC compiler notice C0195: Implicit conversion from signed to unsigned",
                fileName = "POUs\\FB_Conveyor.TcPOU",
                line = 10,
                column = 3,
            ),
        )
        assertEquals("C0195", fromBody.code)
        assertTrue(fromBody.message.contains("Implicit conversion"))

        val fromC0004 = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0004: 'bMissing' is no component of 'ST_DriveState'",
                fileName = "POUs\\FB_Conveyor.TcPOU",
                line = 13,
                column = 12,
            ),
        )
        assertEquals("C0004", fromC0004.code)
        assertEquals("'bMissing' is no component of 'ST_DriveState'", fromC0004.message)
    }

    @Test
    fun `parses English and German Decl and Impl location hints from XaeErrorItem descriptions`() {
        val englishImpl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'x' not defined (Line 12, Column 5 (Impl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
                line = 0,
                column = 0,
            ),
        )
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, englishImpl.section)
        assertEquals(12, englishImpl.line)
        assertEquals(5, englishImpl.column)
        assertEquals("FB_Conveyor", englishImpl.objectName)
        assertEquals("Identifier 'x' not defined", englishImpl.message)

        val englishDecl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'T_Missing' not defined (Line 4, Column 1 (Declaration))",
                fileName = "FB_Conveyor.TcPOU",
            ),
        )
        assertEquals(XmlSectionKind.POU_DECLARATION, englishDecl.section)
        assertEquals(4, englishDecl.line)
        assertEquals(1, englishDecl.column)

        val germanImpl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Bezeichner 'x' nicht definiert (Zeile 12, Spalte 5 (Impl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, germanImpl.section)
        assertEquals(12, germanImpl.line)
        assertEquals(5, germanImpl.column)
        assertEquals("Bezeichner 'x' nicht definiert", germanImpl.message)

        val germanDecl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Bezeichner 'T_Unknown' nicht definiert (Zeile 4, Spalte 1 (Deklaration))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        assertEquals(XmlSectionKind.POU_DECLARATION, germanDecl.section)
        assertEquals(4, germanDecl.line)
        assertEquals(1, germanDecl.column)
    }

    @Test
    fun `extracts nested Method, Property Get, Property Set, and Action from XaeErrorItem`() {
        val methodImpl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'nBad' not defined (Line 6, Column 5 (Impl))",
                fileName = "FB_Conveyor.Start",
                project = "SamplePlc",
            ),
        )
        assertNull(methodImpl.filePath)
        assertEquals("FB_Conveyor", methodImpl.objectName)
        assertEquals("Start", methodImpl.memberName)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, methodImpl.section)
        assertEquals(6, methodImpl.line)
        assertEquals(5, methodImpl.column)
        assertEquals("SamplePlc", methodImpl.projectName)

        val methodDecl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'T_Bad' not defined (Line 3, Column 20 (Decl))",
                fileName = "FB_Conveyor.Reset",
            ),
        )
        assertEquals("FB_Conveyor", methodDecl.objectName)
        assertEquals("Reset", methodDecl.memberName)
        assertEquals(XmlSectionKind.METHOD_DECLARATION, methodDecl.section)
        assertEquals(3, methodDecl.line)
        assertEquals(20, methodDecl.column)

        val propGetImpl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier '_missing' not defined (Line 1, Column 16 (Impl))",
                fileName = "FB_Conveyor.TargetSpeed.Get",
            ),
        )
        assertEquals("FB_Conveyor", propGetImpl.objectName)
        assertEquals("TargetSpeed", propGetImpl.memberName)
        assertEquals(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, propGetImpl.section)
        assertEquals(1, propGetImpl.line)
        assertEquals(16, propGetImpl.column)

        val propSetImpl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Warning",
                description = "C0195: Implicit conversion (Line 3, Column 7 (Impl))",
                fileName = "FB_Conveyor.TargetSpeed.Set",
            ),
        )
        assertEquals(DiagnosticSeverity.WARNING, propSetImpl.severity)
        assertEquals("FB_Conveyor", propSetImpl.objectName)
        assertEquals("TargetSpeed", propSetImpl.memberName)
        assertEquals(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, propSetImpl.section)
        assertEquals(3, propSetImpl.line)
        assertEquals(7, propSetImpl.column)

        val propSetDecl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Bezeichner 'T_Bad' nicht definiert (Zeile 2, Spalte 15 (Dekl))",
                fileName = "FB_Conveyor.TargetSpeed.Set",
            ),
        )
        assertEquals("FB_Conveyor", propSetDecl.objectName)
        assertEquals("TargetSpeed", propSetDecl.memberName)
        assertEquals(XmlSectionKind.PROPERTY_SET_DECLARATION, propSetDecl.section)
        assertEquals(2, propSetDecl.line)
        assertEquals(15, propSetDecl.column)

        val actionImpl = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'bNoVar' not defined (Line 2, Column 1 (Impl))",
                fileName = "FB_Conveyor.Act_EmergencyStop",
            ),
        )
        assertEquals("FB_Conveyor", actionImpl.objectName)
        assertEquals("Act_EmergencyStop", actionImpl.memberName)
        assertEquals(XmlSectionKind.ACTION_IMPLEMENTATION, actionImpl.section)
        assertEquals(2, actionImpl.line)
        assertEquals(1, actionImpl.column)
    }

    @Test
    fun `extracts nested member from description while ignoring quoted identifiers and resolving file extensions`() {
        val memberInDescription = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'x' not defined  FB_Conveyor.Start (Line 6, Column 1 (Impl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        assertEquals("POUs\\FB_Conveyor.TcPOU", memberInDescription.filePath)
        assertEquals("FB_Conveyor", memberInDescription.objectName)
        assertEquals("Start", memberInDescription.memberName)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, memberInDescription.section)
        assertEquals(6, memberInDescription.line)

        val quotedMemberInMessage = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0004: 'DriveState.bMissing' is no component of 'ST_DriveState' (Line 13, Column 1 (Impl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        assertEquals("FB_Conveyor", quotedMemberInMessage.objectName)
        assertNull(quotedMemberInMessage.memberName)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, quotedMemberInMessage.section)

        val dutDiag = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Unknown type 'T_Missing'",
                fileName = "DUTs\\ST_DriveState.TcDUT",
                line = 6,
                column = 5,
            ),
        )
        assertEquals("ST_DriveState", dutDiag.objectName)
        assertEquals(XmlSectionKind.DUT_DECLARATION, dutDiag.section)

        val gvlDiag = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0018: Invalid initializer",
                fileName = "GVLs\\GVL_Plant.TcGVL",
                line = 5,
                column = 1,
            ),
        )
        assertEquals("GVL_Plant", gvlDiag.objectName)
        assertEquals(XmlSectionKind.GVL_DECLARATION, gvlDiag.section)

        val plainStDiag = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'x' not defined",
                fileName = "C:\\proj\\Standalone.st",
                line = 9,
                column = 3,
            ),
        )
        assertEquals("C:\\proj\\Standalone.st", plainStDiag.filePath)
        assertNull(plainStDiag.section)
    }

    // -------------------------------------------------------------------------
    // CompilerOutputParser: Raw devenv.exe / MSBuild / TwinCAT Log Parsing Tests
    // -------------------------------------------------------------------------

    @Test
    fun `parses MSBuild lines with Windows drive paths, line and column, code, and plcproj suffix`() {
        val raw = """
            C:\Path\MAIN.TcPOU(14,5): error C0046: Identifier 'nTypo' not defined [C:\Path\SamplePlc.plcproj]
            1>C:\Program Files (x86)\TwinCAT (v2)\POUs\FB_Conveyor.TcPOU(4,1): error C0004: Unknown type 'T_Bad' (Decl) [C:\Program Files (x86)\TwinCAT (v2)\SamplePlc.plcproj]
        """.trimIndent()

        val diags = CompilerOutputParser.parseBuildOutput(raw)
        assertEquals(2, diags.size)

        val first = diags[0]
        assertEquals(DiagnosticSeverity.ERROR, first.severity)
        assertEquals("C0046", first.code)
        assertEquals("Identifier 'nTypo' not defined", first.message)
        assertEquals("""C:\Path\MAIN.TcPOU""", first.filePath)
        assertEquals("MAIN", first.objectName)
        assertNull(first.memberName)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, first.section)
        assertEquals(14, first.line)
        assertEquals(5, first.column)
        assertEquals("SamplePlc", first.projectName)

        val second = diags[1]
        assertEquals(DiagnosticSeverity.ERROR, second.severity)
        assertEquals("C0004", second.code)
        assertEquals("Unknown type 'T_Bad'", second.message)
        assertEquals("""C:\Program Files (x86)\TwinCAT (v2)\POUs\FB_Conveyor.TcPOU""", second.filePath)
        assertEquals("FB_Conveyor", second.objectName)
        assertEquals(XmlSectionKind.POU_DECLARATION, second.section)
        assertEquals(4, second.line)
        assertEquals(1, second.column)
        assertEquals("SamplePlc", second.projectName)
    }

    @Test
    fun `parses MSBuild lines without column numbers and with relative paths`() {
        val raw = """
            POUs\FB_Conveyor.TcPOU(8): warning C0195: Implicit conversion from signed type 'INT' to unsigned type 'UINT'
            DUTs\ST_DriveState.TcDUT(6): error C0201: Type 'T_Bad' is not defined
            GVLs\GVL_Plant.TcGVL(5): message C0100: Constant folding applied
        """.trimIndent()

        val diags = CompilerOutputParser.parseBuildOutput(raw)
        assertEquals(3, diags.size)

        assertEquals(DiagnosticSeverity.WARNING, diags[0].severity)
        assertEquals("C0195", diags[0].code)
        assertEquals("""POUs\FB_Conveyor.TcPOU""", diags[0].filePath)
        assertEquals("FB_Conveyor", diags[0].objectName)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, diags[0].section)
        assertEquals(8, diags[0].line)
        assertNull(diags[0].column)

        assertEquals(DiagnosticSeverity.ERROR, diags[1].severity)
        assertEquals("C0201", diags[1].code)
        assertEquals(XmlSectionKind.DUT_DECLARATION, diags[1].section)
        assertEquals(6, diags[1].line)

        assertEquals(DiagnosticSeverity.INFO, diags[2].severity)
        assertEquals("C0100", diags[2].code)
        assertEquals(XmlSectionKind.GVL_DECLARATION, diags[2].section)
        assertEquals(5, diags[2].line)
    }

    @Test
    fun `parses English and German TwinCAT PLC message lines with object, member, and section`() {
        val raw = """
            Error 1 C0046: Identifier 'x' not defined  MAIN (Line 5, Column 1 (Impl))
            Warning 2 C0195: Implicit conversion from 'LREAL' to 'INT'  FB_Conveyor.Start (Line 6, Column 5 (Impl))
            Fehler 3 C0046: Bezeichner 'y' nicht definiert  FB_Conveyor.Reset (Zeile 3, Spalte 5 (Decl))
            Warnung 4 C0195: Implizite Konvertierung  FB_Conveyor.TargetSpeed.Set (Zeile 3, Spalte 1 (Impl))
            Fehler Bezeichner 'z' nicht definiert  MAIN (Zeile 4, Spalte 2 (Decl))
        """.trimIndent()

        val diags = CompilerOutputParser.parseBuildOutput(raw)
        assertEquals(5, diags.size)

        assertEquals(DiagnosticSeverity.ERROR, diags[0].severity)
        assertEquals("C0046", diags[0].code)
        assertEquals("Identifier 'x' not defined", diags[0].message)
        assertNull(diags[0].filePath)
        assertEquals("MAIN", diags[0].objectName)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, diags[0].section)
        assertEquals(5, diags[0].line)
        assertEquals(1, diags[0].column)

        assertEquals(DiagnosticSeverity.WARNING, diags[1].severity)
        assertEquals("C0195", diags[1].code)
        assertEquals("FB_Conveyor", diags[1].objectName)
        assertEquals("Start", diags[1].memberName)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, diags[1].section)
        assertEquals(6, diags[1].line)
        assertEquals(5, diags[1].column)

        assertEquals(DiagnosticSeverity.ERROR, diags[2].severity)
        assertEquals("C0046", diags[2].code)
        assertEquals("FB_Conveyor", diags[2].objectName)
        assertEquals("Reset", diags[2].memberName)
        assertEquals(XmlSectionKind.METHOD_DECLARATION, diags[2].section)
        assertEquals(3, diags[2].line)
        assertEquals(5, diags[2].column)

        assertEquals(DiagnosticSeverity.WARNING, diags[3].severity)
        assertEquals("FB_Conveyor", diags[3].objectName)
        assertEquals("TargetSpeed", diags[3].memberName)
        assertEquals(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, diags[3].section)
        assertEquals(3, diags[3].line)
        assertEquals(1, diags[3].column)

        assertEquals(DiagnosticSeverity.ERROR, diags[4].severity)
        assertNull(diags[4].code)
        assertEquals("MAIN", diags[4].objectName)
        assertEquals(XmlSectionKind.POU_DECLARATION, diags[4].section)
        assertEquals(4, diags[4].line)
        assertEquals(2, diags[4].column)
    }

    @Test
    fun `parses German MSBuild Fehler and Warnung lines and generic diagnostics without file path`() {
        val raw = """
            C:\Path\MAIN.TcPOU(14,5): Fehler C0046: Bezeichner 'nTypo' nicht definiert [C:\Path\SamplePlc.plcproj]
            POUs\FB_Conveyor.TcPOU(8): Warnung C0195: Implizite Konvertierung
            error C0046: Identifier 'gMissing' not defined
            warning C0195: Implicit conversion from 'DINT' to 'UINT'
            fatal error C0001: Internal compiler error
        """.trimIndent()

        val diags = CompilerOutputParser.parseBuildOutput(raw)
        assertEquals(5, diags.size)

        assertEquals(DiagnosticSeverity.ERROR, diags[0].severity)
        assertEquals("C0046", diags[0].code)
        assertEquals("MAIN", diags[0].objectName)
        assertEquals("SamplePlc", diags[0].projectName)
        assertEquals(14, diags[0].line)
        assertEquals(5, diags[0].column)

        assertEquals(DiagnosticSeverity.WARNING, diags[1].severity)
        assertEquals("C0195", diags[1].code)
        assertEquals("FB_Conveyor", diags[1].objectName)
        assertEquals(8, diags[1].line)

        assertEquals(DiagnosticSeverity.ERROR, diags[2].severity)
        assertEquals("C0046", diags[2].code)
        assertEquals("Identifier 'gMissing' not defined", diags[2].message)
        assertNull(diags[2].filePath)
        assertNull(diags[2].objectName)

        assertEquals(DiagnosticSeverity.WARNING, diags[3].severity)
        assertEquals("C0195", diags[3].code)
        assertNull(diags[3].filePath)

        assertEquals(DiagnosticSeverity.ERROR, diags[4].severity)
        assertEquals("C0001", diags[4].code)
        assertNull(diags[4].filePath)
    }

    @Test
    fun `ignores build banners, timestamps, summaries, and deduplicates repeated diagnostics`() {
        val raw = """
            Build started...
            1>------ Build started: Project: SamplePlc, Configuration: Debug TwinCAT RT (x64) ------
            Microsoft (R) Build Engine version 17.8.3+195e7f5a3 for .NET Framework
            Copyright (C) Microsoft Corporation. All rights reserved.

            [12:34:56] 1>Compiling PLC project 'SamplePlc'...
            1>C:\Proj\POUs\MAIN.TcPOU(14,5): error C0046: Identifier 'nTypo' not defined [C:\Proj\SamplePlc.plcproj]
            1>POUs\FB_Conveyor.TcPOU(8): warning C0195: Implicit conversion from 'LREAL' to 'INT'
            1>Done building project "SamplePlc.plcproj" -- FAILED.

            Build FAILED.

            C:\Proj\POUs\MAIN.TcPOU(14,5): error C0046: Identifier 'nTypo' not defined [C:\Proj\SamplePlc.plcproj]
            POUs/FB_Conveyor.TcPOU(8): warning C0195: Implicit conversion from 'LREAL' to 'INT'
                1 Warning(s)
                1 Error(s)

            Time Elapsed 00:00:01.84
            ========== Build: 0 succeeded, 1 failed, 0 up-to-date, 0 skipped ==========
        """.trimIndent()

        val diags = CompilerOutputParser.parseBuildOutput(raw)
        assertEquals(2, diags.size)
        assertEquals("C0046", diags[0].code)
        assertEquals("MAIN", diags[0].objectName)
        assertEquals("C0195", diags[1].code)
        assertEquals("FB_Conveyor", diags[1].objectName)
    }

    // -------------------------------------------------------------------------
    // DiagnosticLocationMapper: End-to-End Tests with REAL TwinCAT Fixtures
    // -------------------------------------------------------------------------

    @Test
    fun `maps FB_Conveyor POU declaration and implementation lines to exact projected ST lines`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val stLines = projectedLines(ws.fbConveyorPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val declDiag = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'BOOLX' not defined (Line 4, Column 15 (Decl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        val mappedDecl = mapper.map(declDiag)
        assertTrue(mappedDecl.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, mappedDecl.filePath)
        assertEquals(XmlSectionKind.POU_DECLARATION, mappedDecl.section)
        assertNull(mappedDecl.memberName)
        assertEquals(4, mappedDecl.stLine)
        assertEquals(15, mappedDecl.stColumn)
        assertEquals("    bEnable : BOOL;", stLines[mappedDecl.stLine - 1])

        // Implementation starts after 15 declaration lines + 1 blank separator line => local 1 -> ST 17
        val implLine1Diag = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Error",
                description = "C0046: Identifier 'bResetError' error (Line 1, Column 4 (Impl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        val mappedImpl1 = mapper.map(implLine1Diag)
        assertTrue(mappedImpl1.mappedViaSourceMap)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, mappedImpl1.section)
        assertEquals(17, mappedImpl1.stLine)
        assertEquals(4, mappedImpl1.stColumn)
        assertEquals("IF bResetError THEN", stLines[mappedImpl1.stLine - 1])

        // Local line 15 of implementation -> ST line 31
        val implLine15Diag = CompilerOutputParser.fromXaeErrorItem(
            XaeErrorItem(
                level = "Warning",
                description = "C0195: Precision loss (Zeile 15, Spalte 3 (Impl))",
                fileName = "POUs\\FB_Conveyor.TcPOU",
            ),
        )
        val mappedImpl15 = mapper.map(implLine15Diag)
        assertTrue(mappedImpl15.mappedViaSourceMap)
        assertEquals(31, mappedImpl15.stLine)
        assertEquals(3, mappedImpl15.stColumn)
        assertEquals("DriveState.fActualVelocity := _fActualSpeed;", stLines[mappedImpl15.stLine - 1])
    }

    @Test
    fun `maps MAIN POU declaration and implementation lines from MSBuild and TwinCAT log output`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val stLines = projectedLines(ws.mainPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val log = """
            POUs\MAIN.TcPOU(8,5): error C0046: Invalid declaration (Decl) [SamplePlc.plcproj]
            Error 1 C0046: Identifier 'nCycleCount' error  MAIN (Line 1, Column 1 (Impl))
            ${ws.mainPath}(21,5): warning C0195: Implicit conversion [SamplePlc.plcproj]
            Error 2 C0046: Unknown action  MAIN (Line 25, Column 5 (Impl))
        """.trimIndent()

        val parsed = CompilerOutputParser.parseBuildOutput(log)
        val mapped = mapper.mapAll(parsed)
        assertEquals(4, mapped.size)

        // Decl line 8 -> ST line 8
        assertTrue(mapped[0].mappedViaSourceMap)
        assertEquals(ws.mainPath, mapped[0].filePath)
        assertEquals(XmlSectionKind.POU_DECLARATION, mapped[0].section)
        assertEquals(8, mapped[0].stLine)
        assertEquals(5, mapped[0].stColumn)
        assertEquals("    nCycleCount : UDINT;", stLines[mapped[0].stLine - 1])

        // Impl line 1 -> ST line 12 (10 decl lines + 1 blank line)
        assertTrue(mapped[1].mappedViaSourceMap)
        assertEquals(ws.mainPath, mapped[1].filePath)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, mapped[1].section)
        assertEquals(12, mapped[1].stLine)
        assertEquals("nCycleCount := nCycleCount + 1;", stLines[mapped[1].stLine - 1])

        // Impl line 21 -> ST line 32
        assertTrue(mapped[2].mappedViaSourceMap)
        assertEquals(32, mapped[2].stLine)
        assertEquals("    fbConveyor.TargetSpeed := fScaledSpeed;", stLines[mapped[2].stLine - 1])

        // Impl line 25 -> ST line 36
        assertTrue(mapped[3].mappedViaSourceMap)
        assertEquals(36, mapped[3].stLine)
        assertEquals("    fbConveyor.Act_EmergencyStop();", stLines[mapped[3].stLine - 1])
    }

    @Test
    fun `maps FB_Conveyor Method Reset and Start declaration and implementation lines to exact ST lines`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val stLines = projectedLines(ws.fbConveyorPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val resetDecl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Bad parameter (Line 3, Column 5 (Decl))",
                    fileName = "FB_Conveyor.Reset",
                ),
            ),
        )
        assertTrue(resetDecl.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, resetDecl.filePath)
        assertEquals(XmlSectionKind.METHOD_DECLARATION, resetDecl.section)
        assertEquals("Reset", resetDecl.memberName)
        assertEquals(58, resetDecl.stLine)
        assertEquals(5, resetDecl.stColumn)
        assertEquals("    bClearSpeed : BOOL := TRUE;", stLines[resetDecl.stLine - 1])

        val resetImpl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0018: Invalid assignment (Line 5, Column 1 (Impl))",
                    fileName = "FB_Conveyor.Reset",
                ),
            ),
        )
        assertTrue(resetImpl.mappedViaSourceMap)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, resetImpl.section)
        assertEquals("Reset", resetImpl.memberName)
        assertEquals(65, resetImpl.stLine)
        assertEquals("Reset := TRUE;", stLines[resetImpl.stLine - 1])

        val startDecl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Bad input (Zeile 3, Spalte 5 (Dekl))",
                    fileName = "FB_Conveyor.Start",
                ),
            ),
        )
        assertTrue(startDecl.mappedViaSourceMap)
        assertEquals(XmlSectionKind.METHOD_DECLARATION, startDecl.section)
        assertEquals("Start", startDecl.memberName)
        assertEquals(77, startDecl.stLine)
        assertEquals("    fRequestedSpeed : LREAL;", stLines[startDecl.stLine - 1])

        val startImpl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0032: Type mismatch (Line 6, Column 1 (Impl))",
                    fileName = "FB_Conveyor.Start",
                ),
            ),
        )
        assertTrue(startImpl.mappedViaSourceMap)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, startImpl.section)
        assertEquals("Start", startImpl.memberName)
        assertEquals(85, startImpl.stLine)
        assertEquals("TargetSpeed := fRequestedSpeed;", stLines[startImpl.stLine - 1])
    }

    @Test
    fun `maps FB_Conveyor Property TargetSpeed Get and Set lines to exact ST lines`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val stLines = projectedLines(ws.fbConveyorPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val getImpl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Undefined getter var (Line 1, Column 16 (Impl))",
                    fileName = "FB_Conveyor.TargetSpeed.Get",
                ),
            ),
        )
        assertTrue(getImpl.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, getImpl.filePath)
        assertEquals(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, getImpl.section)
        assertEquals("TargetSpeed", getImpl.memberName)
        assertEquals(38, getImpl.stLine)
        assertEquals(16, getImpl.stColumn)
        assertEquals("TargetSpeed := _fTargetSpeed;", stLines[getImpl.stLine - 1])

        val setDecl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Undefined type (Zeile 2, Spalte 5 (Dekl))",
                    fileName = "FB_Conveyor.TargetSpeed.Set",
                ),
            ),
        )
        assertTrue(setDecl.mappedViaSourceMap)
        assertEquals(XmlSectionKind.PROPERTY_SET_DECLARATION, setDecl.section)
        assertEquals("TargetSpeed", setDecl.memberName)
        assertEquals(42, setDecl.stLine)
        assertEquals("    fClamped : LREAL;", stLines[setDecl.stLine - 1])

        val setImpl3 = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Warning",
                    description = "C0195: Comparison warning (Line 3, Column 7 (Impl))",
                    fileName = "FB_Conveyor.TargetSpeed.Set",
                ),
            ),
        )
        assertTrue(setImpl3.mappedViaSourceMap)
        assertEquals(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, setImpl3.section)
        assertEquals("TargetSpeed", setImpl3.memberName)
        assertEquals(47, setImpl3.stLine)
        assertEquals(7, setImpl3.stColumn)
        assertEquals("ELSIF TargetSpeed > GVL_Plant.fMaxLineSpeed THEN", stLines[setImpl3.stLine - 1])

        val setImpl8 = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0018: Assignment error (Line 8, Column 1 (Impl))",
                    fileName = "FB_Conveyor.TargetSpeed.Set",
                ),
            ),
        )
        assertTrue(setImpl8.mappedViaSourceMap)
        assertEquals(52, setImpl8.stLine)
        assertEquals("_fTargetSpeed := fClamped;", stLines[setImpl8.stLine - 1])

        // Property declaration without .Get/.Set falls back cleanly from guessed METHOD_DECLARATION to PROPERTY_DECLARATION
        val propDecl = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Unknown return type (Line 1, Column 31 (Decl))",
                    fileName = "FB_Conveyor.TargetSpeed",
                ),
            ),
        )
        assertTrue(propDecl.mappedViaSourceMap)
        assertEquals(XmlSectionKind.PROPERTY_DECLARATION, propDecl.section)
        assertEquals("TargetSpeed", propDecl.memberName)
        assertEquals(33, propDecl.stLine)
        assertEquals("PROPERTY PUBLIC TargetSpeed : LREAL", stLines[propDecl.stLine - 1])
    }

    @Test
    fun `maps FB_Conveyor Action Act_EmergencyStop implementation lines to exact ST lines`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val stLines = projectedLines(ws.fbConveyorPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val actionLine2 = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Identifier '_bFault' error (Line 2, Column 1 (Impl))",
                    fileName = "FB_Conveyor.Act_EmergencyStop",
                ),
            ),
        )
        assertTrue(actionLine2.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, actionLine2.filePath)
        assertEquals(XmlSectionKind.ACTION_IMPLEMENTATION, actionLine2.section)
        assertEquals("Act_EmergencyStop", actionLine2.memberName)
        assertEquals(70, actionLine2.stLine)
        assertEquals("_bFault := TRUE;", stLines[actionLine2.stLine - 1])

        // Also test smart section inference when section == null and memberName has different casing
        val inferredActionLine4 = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Identifier '_fActualSpeed' not defined",
                filePath = null,
                objectName = "fb_conveyor",
                memberName = "act_emergencystop",
                section = null,
                line = 4,
                column = 3,
            ),
        )
        assertTrue(inferredActionLine4.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, inferredActionLine4.filePath)
        assertEquals(XmlSectionKind.ACTION_IMPLEMENTATION, inferredActionLine4.section)
        assertEquals("Act_EmergencyStop", inferredActionLine4.memberName)
        assertEquals(72, inferredActionLine4.stLine)
        assertEquals(3, inferredActionLine4.stColumn)
        assertEquals("_fActualSpeed := 0.0;", stLines[inferredActionLine4.stLine - 1])
    }

    @Test
    fun `maps ST_DriveState DUT and GVL_Plant GVL lines to exact projected ST lines`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val dutLines = projectedLines(ws.driveStatePath)
        val gvlLines = projectedLines(ws.gvlPlantPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val dutMapped = mapper.map(
            CompilerOutputParser.fromXaeErrorItem(
                XaeErrorItem(
                    level = "Error",
                    description = "C0046: Unknown type (Line 6, Column 23 (Decl))",
                    fileName = "ST_DriveState",
                ),
            ),
        )
        assertTrue(dutMapped.mappedViaSourceMap)
        assertEquals(ws.driveStatePath, dutMapped.filePath)
        assertEquals(XmlSectionKind.DUT_DECLARATION, dutMapped.section)
        assertNull(dutMapped.memberName)
        assertEquals(6, dutMapped.stLine)
        assertEquals(23, dutMapped.stColumn)
        assertEquals("    fActualVelocity : LREAL;", dutLines[dutMapped.stLine - 1])

        val gvlMapped = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                code = "C0195",
                message = "Implicit literal conversion",
                filePath = null,
                objectName = "gvl_plant",
                section = null,
                line = 5,
                column = 5,
            ),
        )
        assertTrue(gvlMapped.mappedViaSourceMap)
        assertEquals(ws.gvlPlantPath, gvlMapped.filePath)
        assertEquals(XmlSectionKind.GVL_DECLARATION, gvlMapped.section)
        assertEquals(5, gvlMapped.stLine)
        assertEquals(5, gvlMapped.stColumn)
        assertEquals("    fMaxLineSpeed : LREAL := 120.0;", gvlLines[gvlMapped.stLine - 1])
    }

    @Test
    fun `resolves object-name-only diagnostics case-insensitively via TcPlcProjectInfo and splits unsplit members`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val stLines = projectedLines(ws.fbConveyorPath)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val pouOnly = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Identifier 'Reset' not defined",
                filePath = null,
                objectName = "fb_conveyor",
                memberName = null,
                section = null,
                line = 2,
                column = 5,
            ),
        )
        assertTrue(pouOnly.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, pouOnly.filePath)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, pouOnly.section)
        assertEquals(18, pouOnly.stLine)
        assertEquals("    Reset();", stLines[pouOnly.stLine - 1])

        // Member packed inside objectName ("FB_Conveyor.Reset") without pre-splitting memberName
        val unsplitMethod = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Identifier '_fTargetSpeed' not defined",
                filePath = null,
                objectName = "FB_Conveyor.Reset",
                memberName = null,
                section = null,
                line = 3,
                column = 5,
            ),
        )
        assertTrue(unsplitMethod.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, unsplitMethod.filePath)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, unsplitMethod.section)
        assertEquals("Reset", unsplitMethod.memberName)
        assertEquals(63, unsplitMethod.stLine)
        assertEquals("    _fTargetSpeed := 0.0;", stLines[unsplitMethod.stLine - 1])

        // Property accessor packed inside objectName ("FB_Conveyor.TargetSpeed.Set")
        val unsplitPropSet = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Invalid condition",
                filePath = null,
                objectName = "FB_Conveyor.TargetSpeed.Set",
                memberName = null,
                section = null,
                line = 1,
                column = 4,
            ),
        )
        assertTrue(unsplitPropSet.mappedViaSourceMap)
        assertEquals(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, unsplitPropSet.section)
        assertEquals("TargetSpeed", unsplitPropSet.memberName)
        assertEquals(45, unsplitPropSet.stLine)
        assertEquals("IF TargetSpeed < 0.0 THEN", stLines[unsplitPropSet.stLine - 1])
    }

    @Test
    fun `clamps out-of-bounds local line numbers 0 and 9999 to exact section boundaries`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo)

        val implZero = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Line 0 in POU impl",
                objectName = "FB_Conveyor",
                section = XmlSectionKind.POU_IMPLEMENTATION,
                line = 0,
                column = 0,
            ),
        )
        assertTrue(implZero.mappedViaSourceMap)
        assertEquals(17, implZero.stLine)
        assertEquals(1, implZero.stColumn)

        val implOverflow = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Line 9999 in POU impl",
                objectName = "FB_Conveyor",
                section = XmlSectionKind.POU_IMPLEMENTATION,
                line = 9999,
                column = 4,
            ),
        )
        assertTrue(implOverflow.mappedViaSourceMap)
        assertEquals(31, implOverflow.stLine)
        assertEquals(4, implOverflow.stColumn)

        val methodZero = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Line 0 in Start impl",
                objectName = "FB_Conveyor",
                memberName = "Start",
                section = XmlSectionKind.METHOD_IMPLEMENTATION,
                line = 0,
                column = 1,
            ),
        )
        assertTrue(methodZero.mappedViaSourceMap)
        assertEquals(80, methodZero.stLine)

        val methodOverflow = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Line 9999 in Start impl",
                objectName = "FB_Conveyor",
                memberName = "Start",
                section = XmlSectionKind.METHOD_IMPLEMENTATION,
                line = 9999,
                column = 1,
            ),
        )
        assertTrue(methodOverflow.mappedViaSourceMap)
        assertEquals(87, methodOverflow.stLine)

        val dutOverflow = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                message = "Line 9999 in DUT",
                objectName = "ST_DriveState",
                section = XmlSectionKind.DUT_DECLARATION,
                line = 9999,
                column = 1,
            ),
        )
        assertTrue(dutOverflow.mappedViaSourceMap)
        assertEquals(11, dutOverflow.stLine)
    }

    @Test
    fun `falls back cleanly when file does not exist, object is unknown, or file is plain st`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val plainSt = tempDir.resolve("Standalone.st")
        Files.writeString(plainSt, "PROGRAM Standalone\nVAR\n    x : INT;\nEND_VAR\nx := 1;\n")
        val mapper = DiagnosticLocationMapper(projectInfo = ws.projectInfo, projectDir = tempDir)

        // Standalone .st file passes through without SourceMap transformation
        val stMapped = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Identifier 'y' not defined",
                filePath = plainSt.toString(),
                line = 5,
                column = 6,
            ),
        )
        assertFalse(stMapped.mappedViaSourceMap)
        assertEquals(plainSt.toAbsolutePath().normalize(), stMapped.filePath)
        assertEquals(5, stMapped.stLine)
        assertEquals(6, stMapped.stColumn)
        assertNull(stMapped.section)

        // Standalone .st file with line 0 / col 0 coerces to 1, 1
        val stZeroMapped = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                message = "Generic file warning",
                filePath = plainSt.toString(),
                line = 0,
                column = 0,
            ),
        )
        assertFalse(stZeroMapped.mappedViaSourceMap)
        assertEquals(1, stZeroMapped.stLine)
        assertEquals(1, stZeroMapped.stColumn)

        // Missing .TcPOU file does not throw and falls back gracefully
        val missingPath = tempDir.resolve("POUs").resolve("FB_Missing.TcPOU").toAbsolutePath().normalize()
        val missingMapped = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Missing file error",
                filePath = missingPath.toString(),
                objectName = "FB_Missing",
                section = XmlSectionKind.POU_IMPLEMENTATION,
                line = 9,
                column = 3,
            ),
        )
        assertFalse(missingMapped.mappedViaSourceMap)
        assertEquals(missingPath, missingMapped.filePath)
        assertEquals(9, missingMapped.stLine)
        assertEquals(3, missingMapped.stColumn)

        // Unresolvable object-name-only diagnostic
        val unresolved = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Unresolved object error",
                filePath = null,
                objectName = "FB_Ghost",
                line = 4,
                column = 2,
            ),
        )
        assertFalse(unresolved.mappedViaSourceMap)
        assertNull(unresolved.filePath)
        assertEquals(4, unresolved.stLine)
        assertEquals(2, unresolved.stColumn)
    }

    @Test
    fun `reuses custom sourceMapProvider for open editors and falls back to disk for closed files`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        // Simulate an open editor buffer where 5 new declaration lines shifted POU_IMPLEMENTATION down to line 22
        val editedOpenEditorMap = StXmlSourceMap(
            segments = listOf(
                SourceMapSegment(XmlSectionKind.POU_DECLARATION, stStartLine = 1, stEndLine = 20, localStartLine = 1),
                SourceMapSegment(XmlSectionKind.POU_IMPLEMENTATION, stStartLine = 22, stEndLine = 36, localStartLine = 1),
            ),
        )

        var providerCalls = 0
        val mapper = DiagnosticLocationMapper(
            projectInfo = ws.projectInfo,
            sourceMapProvider = { path ->
                providerCalls++
                if (path.toAbsolutePath().normalize() == ws.fbConveyorPath) editedOpenEditorMap else null
            },
        )

        val openDiag = CompilerDiagnostic(
            severity = DiagnosticSeverity.ERROR,
            code = "C0046",
            message = "Error in open editor",
            objectName = "FB_Conveyor",
            section = XmlSectionKind.POU_IMPLEMENTATION,
            line = 3,
            column = 2,
        )
        val closedDiag = CompilerDiagnostic(
            severity = DiagnosticSeverity.ERROR,
            code = "C0046",
            message = "Error in closed disk file",
            objectName = "MAIN",
            section = XmlSectionKind.POU_IMPLEMENTATION,
            line = 1,
            column = 1,
        )

        val results = mapper.mapAll(listOf(openDiag, closedDiag))
        assertEquals(2, results.size)
        assertEquals(2, providerCalls)

        // Open editor uses live shifted sourceMap (22 + 3 - 1 = 24)
        assertTrue(results[0].mappedViaSourceMap)
        assertEquals(24, results[0].stLine)
        assertEquals(2, results[0].stColumn)

        // Closed file falls back to disk XML projection (MAIN impl line 1 -> ST line 12)
        assertTrue(results[1].mappedViaSourceMap)
        assertEquals(12, results[1].stLine)
    }

    @Test
    fun `falls back to POU_DECLARATION on declaration-only POU with empty implementation`(
        @TempDir tempDir: Path,
    ) {
        val declOnlyPath = tempDir.resolve("FB_DeclOnly.TcPOU")
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="FB_DeclOnly" Id="{90000000-0000-0000-0000-000000000001}" SpecialFunc="None">
                <Declaration><![CDATA[FUNCTION_BLOCK FB_DeclOnly
            VAR
                _nState : INT;
                _bReady : BOOL;
            END_VAR]]></Declaration>
                <Implementation>
                  <ST><![CDATA[]]></ST>
                </Implementation>
              </POU>
            </TcPlcObject>
        """.trimIndent()
        Files.writeString(declOnlyPath, xml)

        val mapper = DiagnosticLocationMapper(knownFiles = listOf(declOnlyPath))
        val mapped = mapper.map(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Unknown type",
                objectName = "FB_DeclOnly",
                section = null,
                line = 3,
                column = 5,
            ),
        )
        assertTrue(mapped.mappedViaSourceMap)
        assertEquals(declOnlyPath.toAbsolutePath().normalize(), mapped.filePath)
        assertEquals(XmlSectionKind.POU_DECLARATION, mapped.section)
        assertEquals(3, mapped.stLine)
        assertEquals(5, mapped.stColumn)
    }

    @Test
    fun `resolves files via projectDir scan without TcPlcProjectInfo and supports mapWithVirtualFile`(
        @TempDir tempDir: Path,
    ) {
        val ws = setupFixtureWorkspace(tempDir)
        val mapper = DiagnosticLocationMapper(projectDir = ws.rootDir)

        val diag = CompilerDiagnostic(
            severity = DiagnosticSeverity.ERROR,
            code = "C0046",
            message = "Identifier 'nTypo' not defined",
            filePath = null,
            objectName = "MAIN",
            section = XmlSectionKind.POU_IMPLEMENTATION,
            line = 1,
            column = 3,
        )

        assertEquals(ws.mainPath, mapper.resolvePath(diag))

        var capturedPath: Path? = null
        val wrapped = mapper.mapWithVirtualFile(
            diagnostic = diag,
            virtualFileResolver = { path ->
                capturedPath = path
                null
            },
        )
        assertEquals(ws.mainPath, capturedPath)
        assertNotNull(wrapped.mapped)
        assertTrue(wrapped.mapped.mappedViaSourceMap)
        assertEquals(12, wrapped.mapped.stLine)
        assertEquals(3, wrapped.mapped.stColumn)
        assertNull(wrapped.virtualFile)
    }
}
