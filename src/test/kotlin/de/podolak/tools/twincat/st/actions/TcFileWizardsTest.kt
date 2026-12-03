package de.podolak.tools.twincat.st.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.TcDutKind
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcPouKind
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.project.PlcProjParser
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcStSplitter
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

class TcFileWizardsTest {

    private val guidRegex = Regex("""^\{[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\}$""")

    @Test
    fun `validateIdentifier accepts valid IEC 61131-3 identifiers and rejects empty, spaces, leading digits, and illegal chars`() {
        val validNames = listOf(
            "MAIN",
            "FB_Conveyor",
            "FC_ScaleValue",
            "ST_DriveState",
            "E_MachineMode",
            "U_RawBytes",
            "GVL_Plant",
            "_InternalHelper",
            "Axis1_Ctrl_v2",
            "a",
        )
        for (name in validNames) {
            assertNull(TcFileTemplates.validateIdentifier(name), "Expected '$name' to be valid")
        }

        val invalidNames = listOf(
            "",
            "   ",
            "\t",
            "1FB_Drive",
            "0_Invalid",
            "FB-Conveyor",
            "FB Conveyor",
            " FB_Trim",
            "FB_Trim ",
            "FB_Drive.TcPOU",
            "FB\$Drive",
            "FB/Drive",
            "FB_Änderung",
        )
        for (name in invalidNames) {
            val error = TcFileTemplates.validateIdentifier(name)
            assertNotNull(error, "Expected '$name' to be rejected")
            assertTrue(error!!.isNotBlank())
        }
    }

    @Test
    fun `validateIdentifier rejects reserved IEC 61131-3 and Structured Text keywords case-insensitively`() {
        val reservedSamples = listOf(
            "IF",
            "if",
            "VAR",
            "var_input",
            "END_VAR",
            "PROGRAM",
            "program",
            "FUNCTION_BLOCK",
            "FUNCTION",
            "METHOD",
            "PROPERTY",
            "STRUCT",
            "UNION",
            "ENUM",
            "TYPE",
            "BOOL",
            "DINT",
            "LREAL",
            "STRING",
            "TRUE",
            "FALSE",
            "RETURN",
            "WHILE",
        )
        for (kw in reservedSamples) {
            val error = TcFileTemplates.validateIdentifier(kw)
            assertNotNull(error, "Expected reserved keyword '$kw' to be rejected")
            assertTrue(error!!.contains("reserved", ignoreCase = true))
        }

        assertThrows(IllegalArgumentException::class.java) {
            TcFileTemplates.createPouModel("PROGRAM", TcPouTemplateKind.PROGRAM)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TcFileTemplates.createDutModel("123Bad", TcDutTemplateKind.STRUCT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TcFileTemplates.createGvlModel("GVL-Invalid")
        }
    }

    @Test
    fun `generateGuid produces unique TwinCAT brace-wrapped lowercase UUIDs across generated models`() {
        val generatedIds = (1..25).map { TcFileTemplates.generateGuid() }
        for (guid in generatedIds) {
            assertTrue(guidRegex.matches(guid), "Expected TwinCAT lowercase brace GUID, got: $guid")
        }
        assertEquals(generatedIds.size, generatedIds.toSet().size, "Generated GUIDs must be unique")

        val modelIds = listOf(
            TcFileTemplates.createPouModel("PRG_One", TcPouTemplateKind.PROGRAM).id,
            TcFileTemplates.createPouModel("FB_One", TcPouTemplateKind.FUNCTION_BLOCK).id,
            TcFileTemplates.createDutModel("ST_One", TcDutTemplateKind.STRUCT).id,
            TcFileTemplates.createGvlModel("GVL_One").id,
        )
        for (guid in modelIds) {
            assertTrue(guidRegex.matches(guid), "Model GUID must match TwinCAT format: $guid")
        }
        assertEquals(modelIds.size, modelIds.toSet().size, "Each generated model must receive a unique GUID")
    }

    @Test
    fun `createPouModel for PROGRAM round-trips cleanly through TcXmlParser, TcStProjector, and TcStSplitter`() {
        val model = TcFileTemplates.createPouModel(
            name = "PRG_Cycle",
            pouKind = TcPouTemplateKind.PROGRAM,
        )

        assertEquals("PRG_Cycle", model.name)
        assertEquals(TcFileKind.POU, model.kind)
        assertEquals(TcPouKind.PROGRAM, model.pouKind)
        assertTrue(guidRegex.matches(model.id))
        assertEquals("PROGRAM PRG_Cycle\nVAR\n    \nEND_VAR", model.declaration)
        assertEquals("", model.implementation)

        val xml = TcFileTemplates.renderXml(model)
        assertTrue(xml.contains("<POU Name=\"PRG_Cycle\""))
        assertTrue(xml.contains("SpecialFunc=\"None\""))

        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(xml, fileName = "PRG_Cycle.TcPOU"))
        assertEquals(model, reparsed)
        assertEquals(TcPouKind.PROGRAM, reparsed.pouKind)

        val projected = TcStProjector.project(reparsed)
        assertEquals(model.declaration, projected.stText)
        assertNotNull(projected.sourceMap.findSegment(XmlSectionKind.POU_DECLARATION))

        val split = assertInstanceOf(StSplitResult.Success::class.java, TcStSplitter.split(projected.stText, reparsed))
        assertEquals(reparsed, split.model)
    }

    @Test
    fun `createPouModel for FUNCTION_BLOCK with and without EXTENDS round-trips cleanly`() {
        val plainFb = TcFileTemplates.createPouModel(
            name = "FB_Conveyor",
            pouKind = TcPouTemplateKind.FUNCTION_BLOCK,
        )
        assertEquals(TcPouKind.FUNCTION_BLOCK, plainFb.pouKind)
        assertTrue(plainFb.declaration.startsWith("FUNCTION_BLOCK FB_Conveyor\n"))
        assertTrue(plainFb.declaration.contains("VAR_INPUT\n    \nEND_VAR"))
        assertTrue(plainFb.declaration.contains("VAR_OUTPUT\n    \nEND_VAR"))
        assertTrue(plainFb.declaration.contains("VAR\n    \nEND_VAR"))

        val reparsedPlain = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(TcFileTemplates.renderBytes(plainFb), fileName = "FB_Conveyor.TcPOU"),
        )
        assertEquals(plainFb, reparsedPlain)
        assertEquals(plainFb.declaration, TcStProjector.project(reparsedPlain).stText)

        val derivedFb = TcFileTemplates.createPouModel(
            name = "FB_ServoConveyor",
            pouKind = TcPouTemplateKind.FUNCTION_BLOCK,
            extendsType = "FB_BaseUnit",
        )
        assertTrue(derivedFb.declaration.startsWith("FUNCTION_BLOCK FB_ServoConveyor EXTENDS FB_BaseUnit\n"))

        val reparsedDerived = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseString(TcFileTemplates.renderXml(derivedFb), fileName = "FB_ServoConveyor.TcPOU"),
        )
        assertEquals(derivedFb, reparsedDerived)
        val projectedDerived = TcStProjector.project(reparsedDerived)
        val splitDerived = assertInstanceOf(
            StSplitResult.Success::class.java,
            TcStSplitter.split(projectedDerived.stText, reparsedDerived),
        )
        assertEquals(reparsedDerived, splitDerived.model)
    }

    @Test
    fun `createPouModel for FUNCTION with default BOOL and custom LREAL return type round-trips cleanly`() {
        val defaultFun = TcFileTemplates.createPouModel(
            name = "FC_IsReady",
            pouKind = TcPouTemplateKind.FUNCTION,
        )
        assertEquals(TcPouKind.FUNCTION, defaultFun.pouKind)
        assertTrue(defaultFun.declaration.startsWith("FUNCTION FC_IsReady : BOOL\n"))
        assertTrue(defaultFun.declaration.contains("VAR_INPUT\n    \nEND_VAR"))
        assertTrue(defaultFun.declaration.contains("VAR\n    \nEND_VAR"))

        val customFun = TcFileTemplates.createPouModel(
            name = "FC_Scale",
            pouKind = TcPouTemplateKind.FUNCTION,
            returnType = "LREAL",
        )
        assertTrue(customFun.declaration.startsWith("FUNCTION FC_Scale : LREAL\n"))

        val reparsed = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseString(TcFileTemplates.renderXml(customFun), fileName = "FC_Scale.TcPOU"),
        )
        assertEquals(customFun, reparsed)
        assertEquals(TcPouKind.FUNCTION, reparsed.pouKind)

        val projected = TcStProjector.project(reparsed)
        assertEquals(customFun.declaration, projected.stText)
        val split = assertInstanceOf(StSplitResult.Success::class.java, TcStSplitter.split(projected.stText, reparsed))
        assertEquals(reparsed, split.model)
    }

    @Test
    fun `createDutModel for STRUCT and UNION round-trip cleanly through TcXmlParser, TcStProjector, and TcStSplitter`() {
        val structModel = TcFileTemplates.createDutModel(
            name = "ST_AxisStatus",
            dutKind = TcDutTemplateKind.STRUCT,
        )
        assertEquals(TcFileKind.DUT, structModel.kind)
        assertEquals(TcDutKind.STRUCT, structModel.dutKind)
        assertEquals("TYPE ST_AxisStatus :\nSTRUCT\n    \nEND_STRUCT\nEND_TYPE", structModel.declaration)

        val reparsedStruct = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseString(TcFileTemplates.renderXml(structModel), fileName = "ST_AxisStatus.TcDUT"),
        )
        assertEquals(structModel, reparsedStruct)
        assertEquals(TcDutKind.STRUCT, reparsedStruct.dutKind)

        val projectedStruct = TcStProjector.project(reparsedStruct)
        assertEquals(structModel.declaration, projectedStruct.stText)
        assertNotNull(projectedStruct.sourceMap.findSegment(XmlSectionKind.DUT_DECLARATION))
        val splitStruct = assertInstanceOf(
            StSplitResult.Success::class.java,
            TcStSplitter.split(projectedStruct.stText, reparsedStruct),
        )
        assertEquals(reparsedStruct, splitStruct.model)

        val unionModel = TcFileTemplates.createDutModel(
            name = "U_WordBytes",
            dutKind = TcDutTemplateKind.UNION,
        )
        assertEquals(TcDutKind.UNION, unionModel.dutKind)
        assertEquals("TYPE U_WordBytes :\nUNION\n    \nEND_UNION\nEND_TYPE", unionModel.declaration)

        val reparsedUnion = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseString(TcFileTemplates.renderXml(unionModel), fileName = "U_WordBytes.TcDUT"),
        )
        assertEquals(unionModel, reparsedUnion)
        assertEquals(TcDutKind.UNION, reparsedUnion.dutKind)
        assertEquals(unionModel.declaration, TcStProjector.project(reparsedUnion).stText)
    }

    @Test
    fun `createDutModel for ENUM includes qualified_only and strict pragmas and round-trips cleanly`() {
        val enumModel = TcFileTemplates.createDutModel(
            name = "E_DriveMode",
            dutKind = TcDutTemplateKind.ENUM,
        )
        assertEquals(TcDutKind.ENUM, enumModel.dutKind)
        assertEquals(
            "{attribute 'qualified_only'}\n{attribute 'strict'}\nTYPE E_DriveMode :\n(\n    eIdle := 0\n);\nEND_TYPE",
            enumModel.declaration,
        )

        val reparsed = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(TcFileTemplates.renderBytes(enumModel), fileName = "E_DriveMode.TcDUT"),
        )
        assertEquals(enumModel, reparsed)
        assertEquals(TcDutKind.ENUM, reparsed.dutKind)

        val projected = TcStProjector.project(reparsed)
        assertEquals(enumModel.declaration, projected.stText)
        val split = assertInstanceOf(StSplitResult.Success::class.java, TcStSplitter.split(projected.stText, reparsed))
        assertEquals(reparsed, split.model)
    }

    @Test
    fun `createDutModel for ALIAS supports default DINT and custom base types and round-trips cleanly`() {
        val defaultAlias = TcFileTemplates.createDutModel(
            name = "T_ErrorCode",
            dutKind = TcDutTemplateKind.ALIAS,
        )
        assertEquals(TcDutKind.ALIAS, defaultAlias.dutKind)
        assertEquals("TYPE T_ErrorCode : DINT;\nEND_TYPE", defaultAlias.declaration)

        val customAlias = TcFileTemplates.createDutModel(
            name = "T_Label",
            dutKind = TcDutTemplateKind.ALIAS,
            baseType = "STRING(80)",
        )
        assertEquals("TYPE T_Label : STRING(80);\nEND_TYPE", customAlias.declaration)

        val reparsed = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseString(TcFileTemplates.renderXml(customAlias), fileName = "T_Label.TcDUT"),
        )
        assertEquals(customAlias, reparsed)
        assertEquals(TcDutKind.ALIAS, reparsed.dutKind)

        val projected = TcStProjector.project(reparsed)
        assertEquals(customAlias.declaration, projected.stText)
        val split = assertInstanceOf(StSplitResult.Success::class.java, TcStSplitter.split(projected.stText, reparsed))
        assertEquals(reparsed, split.model)
    }

    @Test
    fun `createGvlModel generates qualified_only and unqualified GVLs that round-trip cleanly`() {
        val qualifiedGvl = TcFileTemplates.createGvlModel(
            name = "GVL_Safety",
            qualifiedOnly = true,
        )
        assertEquals(TcFileKind.GVL, qualifiedGvl.kind)
        assertTrue(qualifiedGvl.qualifiedOnly)
        assertEquals("{attribute 'qualified_only'}\nVAR_GLOBAL\n    \nEND_VAR", qualifiedGvl.declaration)

        val reparsedQualified = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseString(TcFileTemplates.renderXml(qualifiedGvl), fileName = "GVL_Safety.TcGVL"),
        )
        assertEquals(qualifiedGvl, reparsedQualified)
        assertTrue(reparsedQualified.qualifiedOnly)
        val projectedQualified = TcStProjector.project(reparsedQualified)
        assertEquals(qualifiedGvl.declaration, projectedQualified.stText)
        assertNotNull(projectedQualified.sourceMap.findSegment(XmlSectionKind.GVL_DECLARATION))
        val splitQualified = assertInstanceOf(
            StSplitResult.Success::class.java,
            TcStSplitter.split(projectedQualified.stText, reparsedQualified),
        )
        assertEquals(reparsedQualified, splitQualified.model)

        val unqualifiedGvl = TcFileTemplates.createGvlModel(
            name = "GVL_Legacy",
            qualifiedOnly = false,
        )
        assertFalse(unqualifiedGvl.qualifiedOnly)
        assertEquals("VAR_GLOBAL\n    \nEND_VAR", unqualifiedGvl.declaration)

        val reparsedUnqualified = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseBytes(TcFileTemplates.renderBytes(unqualifiedGvl), fileName = "GVL_Legacy.TcGVL"),
        )
        assertEquals(unqualifiedGvl, reparsedUnqualified)
        assertFalse(reparsedUnqualified.qualifiedOnly)
        assertEquals(unqualifiedGvl.declaration, TcStProjector.project(reparsedUnqualified).stText)
    }

    @Test
    fun `productVersion propagates default 3_1_4026_0 and custom TwinCAT versions into serialized XML`() {
        val defaultModel = TcFileTemplates.createPouModel("PRG_Default", TcPouTemplateKind.PROGRAM)
        assertEquals("3.1.4026.0", defaultModel.metadata.productVersion)
        val defaultXml = TcFileTemplates.renderXml(defaultModel)
        assertTrue(defaultXml.contains("ProductVersion=\"3.1.4026.0\""))

        val customVersion = "3.1.4026.14"
        val customPou = TcFileTemplates.createPouModel(
            name = "FB_CustomVer",
            pouKind = TcPouTemplateKind.FUNCTION_BLOCK,
            productVersion = customVersion,
        )
        val customDut = TcFileTemplates.createDutModel(
            name = "ST_CustomVer",
            dutKind = TcDutTemplateKind.STRUCT,
            productVersion = customVersion,
        )
        val customGvl = TcFileTemplates.createGvlModel(
            name = "GVL_CustomVer",
            qualifiedOnly = true,
            productVersion = customVersion,
        )

        for (model in listOf(customPou, customDut, customGvl)) {
            val xml = TcFileTemplates.renderXml(model)
            assertTrue(xml.contains("ProductVersion=\"$customVersion\""))
            val reparsed = TcXmlParser.parseString(xml)
            assertEquals(customVersion, reparsed.metadata.productVersion)
        }

        // Blank productVersion falls back to 3.1.4026.0
        val fallbackModel = TcFileTemplates.createGvlModel("GVL_Fallback", productVersion = "   ")
        assertEquals("3.1.4026.0", fallbackModel.metadata.productVersion)
    }

    @Test
    fun `createFileOnDisk creates nested POU and auto-discovers enclosing plcproj to register Compile and Folder entries`(
        @TempDir tempDir: Path,
    ) {
        val plcDir = tempDir.resolve("MachinePlc")
        Files.createDirectories(plcDir.resolve("POUs"))
        val plcProjPath = writeSamplePlcProj(plcDir, "MachinePlc")

        val nestedTargetDir = plcDir.resolve("POUs/Drives")
        val model = TcFileTemplates.createPouModel(
            name = "FB_NewDrive",
            pouKind = TcPouTemplateKind.FUNCTION_BLOCK,
        )

        val result = TcFileTemplates.createFileOnDisk(nestedTargetDir, model)

        val expectedFile = nestedTargetDir.resolve("FB_NewDrive.TcPOU").toAbsolutePath().normalize()
        assertEquals(expectedFile, result.filePath)
        assertTrue(Files.isRegularFile(result.filePath))
        assertEquals(model, result.model)
        assertTrue(result.registeredInPlcProj)
        assertEquals(plcProjPath.toAbsolutePath().normalize(), result.plcProjPath)
        assertEquals("POUs/Drives/FB_NewDrive.TcPOU", result.relativePath)

        // Verify disk file parses cleanly via TcXmlParser.parseFile
        val parsedOnDisk = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseFile(result.filePath))
        assertEquals(model, parsedOnDisk)

        // Verify .plcproj now has both <Compile Include="POUs\Drives\FB_NewDrive.TcPOU"> and <Folder Include="POUs\Drives" />
        val rawPlcProj = Files.readString(plcProjPath, StandardCharsets.UTF_8)
        assertTrue(rawPlcProj.contains("""<Compile Include="POUs\Drives\FB_NewDrive.TcPOU">"""))
        assertTrue(rawPlcProj.contains("""<Folder Include="POUs\Drives" />"""))

        val projectInfo = PlcProjParser.parse(plcProjPath)
        assertTrue(projectInfo.files.any { it.relativePath == "POUs/Drives/FB_NewDrive.TcPOU" })
        assertTrue(projectInfo.folders.contains("POUs"))
        assertTrue(projectInfo.folders.contains("POUs/Drives"))
    }

    @Test
    fun `createFileOnDisk registers DUT and GVL with explicit plcproj path and handles idempotent re-registration`(
        @TempDir tempDir: Path,
    ) {
        val plcDir = tempDir.resolve("LinePlc")
        Files.createDirectories(plcDir.resolve("DUTs/Motion"))
        Files.createDirectories(plcDir.resolve("GVLs"))
        val plcProjPath = writeSamplePlcProj(plcDir, "LinePlc")

        val dutModel = TcFileTemplates.createDutModel("ST_AxisCmd", TcDutTemplateKind.STRUCT)
        val dutResult = TcFileTemplates.createFileOnDisk(
            targetDir = plcDir.resolve("DUTs/Motion"),
            model = dutModel,
            plcProjPath = plcProjPath,
        )
        assertTrue(dutResult.registeredInPlcProj)
        assertEquals("DUTs/Motion/ST_AxisCmd.TcDUT", dutResult.relativePath)

        val gvlModel = TcFileTemplates.createGvlModel("GVL_Conveyor", qualifiedOnly = true)
        val gvlResult = TcFileTemplates.createFileOnDisk(
            targetDir = plcDir.resolve("GVLs"),
            model = gvlModel,
            plcProjPath = plcProjPath,
        )
        assertTrue(gvlResult.registeredInPlcProj)
        assertEquals("GVLs/GVL_Conveyor.TcGVL", gvlResult.relativePath)

        // Delete GVL on disk (keeping its .plcproj entry) and recreate -> idempotent registration returns false
        Files.delete(gvlResult.filePath)
        val bytesBeforeRecreate = Files.readAllBytes(plcProjPath)
        val recreatedResult = TcFileTemplates.createFileOnDisk(
            targetDir = plcDir.resolve("GVLs"),
            model = TcFileTemplates.createGvlModel("GVL_Conveyor", qualifiedOnly = false),
            plcProjPath = plcProjPath,
        )
        assertFalse(recreatedResult.registeredInPlcProj, "Already-registered entry must not be duplicated")
        assertEquals(plcProjPath.toAbsolutePath().normalize(), recreatedResult.plcProjPath)
        assertEquals("GVLs/GVL_Conveyor.TcGVL", recreatedResult.relativePath)
        assertEquals(bytesBeforeRecreate.toList(), Files.readAllBytes(plcProjPath).toList())

        val parsedProj = PlcProjParser.parse(plcProjPath)
        assertEquals(1, parsedProj.files.count { it.relativePath.equals("GVLs/GVL_Conveyor.TcGVL", ignoreCase = true) })
        assertTrue(parsedProj.files.any { it.relativePath == "DUTs/Motion/ST_AxisCmd.TcDUT" })
        assertTrue(parsedProj.folders.containsAll(listOf("DUTs", "DUTs/Motion", "GVLs")))
    }

    @Test
    fun `createFileOnDisk rejects overwriting an existing file case-insensitively without modifying disk or plcproj`(
        @TempDir tempDir: Path,
    ) {
        val plcDir = tempDir.resolve("SafePlc")
        val pouDir = plcDir.resolve("POUs")
        Files.createDirectories(pouDir)
        val plcProjPath = writeSamplePlcProj(plcDir, "SafePlc")

        val existingFile = pouDir.resolve("FB_Motor.TcPOU")
        val originalContent = "<!-- existing content must stay untouched -->"
        Files.writeString(existingFile, originalContent, StandardCharsets.UTF_8)
        val originalPlcProjBytes = Files.readAllBytes(plcProjPath)

        // Exact-case collision
        assertThrows(FileAlreadyExistsException::class.java) {
            TcFileTemplates.createFileOnDisk(
                targetDir = pouDir,
                model = TcFileTemplates.createPouModel("FB_Motor", TcPouTemplateKind.FUNCTION_BLOCK),
                plcProjPath = plcProjPath,
            )
        }

        // Case-insensitive collision
        assertThrows(FileAlreadyExistsException::class.java) {
            TcFileTemplates.createFileOnDisk(
                targetDir = pouDir,
                model = TcFileTemplates.createPouModel("fb_motor", TcPouTemplateKind.FUNCTION_BLOCK),
                plcProjPath = plcProjPath,
            )
        }

        assertEquals(originalContent, Files.readString(existingFile, StandardCharsets.UTF_8))
        assertEquals(originalPlcProjBytes.toList(), Files.readAllBytes(plcProjPath).toList())
    }

    @Test
    fun `createFileOnDisk writes loose TwinCAT file cleanly when no enclosing plcproj exists`(
        @TempDir tempDir: Path,
    ) {
        val looseDir = tempDir.resolve("LooseWorkspace/POUs")
        val model = TcFileTemplates.createPouModel("MAIN", TcPouTemplateKind.PROGRAM)

        val result = TcFileTemplates.createFileOnDisk(looseDir, model)

        assertTrue(Files.isRegularFile(result.filePath))
        assertFalse(result.registeredInPlcProj)
        assertNull(result.plcProjPath)
        assertNull(result.relativePath)

        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseFile(result.filePath))
        assertEquals(model, reparsed)
    }

    @Test
    fun `wizard actions expose expected display names, icons, ActionUpdateThread BGT, kind options, and model builders`() {
        val pouAction = NewTcPouAction()
        assertEquals("TwinCAT POU (.TcPOU)", pouAction.templatePresentation.text)
        assertSame(TcIcons.TC_POU, pouAction.templatePresentation.icon)
        assertEquals(ActionUpdateThread.BGT, pouAction.actionUpdateThread)
        assertEquals(TcFileKind.POU, pouAction.fileKind)
        assertEquals(
            listOf(TcPouTemplateKind.PROGRAM, TcPouTemplateKind.FUNCTION_BLOCK, TcPouTemplateKind.FUNCTION),
            pouAction.kindOptions.map { it.kind },
        )
        assertEquals(
            listOf(TcIcons.TC_PRG, TcIcons.TC_FB, TcIcons.TC_FUN),
            pouAction.kindOptions.map { it.icon },
        )
        assertTrue(pouAction.supportsReturnType(TcPouTemplateKind.FUNCTION))
        assertFalse(pouAction.supportsReturnType(TcPouTemplateKind.PROGRAM))
        assertTrue(pouAction.supportsExtendsType(TcPouTemplateKind.FUNCTION_BLOCK))
        assertFalse(pouAction.supportsExtendsType(TcPouTemplateKind.FUNCTION))

        val builtFun = assertInstanceOf(
            TcPouModel::class.java,
            pouAction.buildModel(
                TcNewFileRequest(
                    name = "FC_Compute",
                    kind = TcPouTemplateKind.FUNCTION,
                    returnType = "DINT",
                ),
                productVersion = "3.1.4026.5",
            ),
        )
        assertEquals("FC_Compute", builtFun.name)
        assertEquals(TcPouKind.FUNCTION, builtFun.pouKind)
        assertEquals("3.1.4026.5", builtFun.metadata.productVersion)
        assertTrue(builtFun.declaration.startsWith("FUNCTION FC_Compute : DINT"))

        val dutAction = NewTcDutAction()
        assertEquals("TwinCAT DUT (.TcDUT)", dutAction.templatePresentation.text)
        assertSame(TcIcons.TC_DUT, dutAction.templatePresentation.icon)
        assertEquals(ActionUpdateThread.BGT, dutAction.actionUpdateThread)
        assertEquals(TcFileKind.DUT, dutAction.fileKind)
        assertEquals(
            listOf(
                TcDutTemplateKind.STRUCT,
                TcDutTemplateKind.ENUM,
                TcDutTemplateKind.UNION,
                TcDutTemplateKind.ALIAS,
            ),
            dutAction.kindOptions.map { it.kind },
        )
        assertTrue(dutAction.supportsAliasBaseType(TcDutTemplateKind.ALIAS))
        assertFalse(dutAction.supportsAliasBaseType(TcDutTemplateKind.STRUCT))

        val builtAlias = assertInstanceOf(
            TcDutModel::class.java,
            dutAction.buildModel(
                TcNewFileRequest(
                    name = "T_AxisId",
                    kind = TcDutTemplateKind.ALIAS,
                    aliasBaseType = "UDINT",
                ),
                productVersion = "3.1.4026.0",
            ),
        )
        assertEquals(TcDutKind.ALIAS, builtAlias.dutKind)
        assertEquals("TYPE T_AxisId : UDINT;\nEND_TYPE", builtAlias.declaration)

        val gvlAction = NewTcGvlAction()
        assertEquals("TwinCAT GVL (.TcGVL)", gvlAction.templatePresentation.text)
        assertSame(TcIcons.TC_GVL, gvlAction.templatePresentation.icon)
        assertEquals(ActionUpdateThread.BGT, gvlAction.actionUpdateThread)
        assertEquals(TcFileKind.GVL, gvlAction.fileKind)
        assertEquals(TcGvlTemplateKind.QUALIFIED_ONLY, gvlAction.defaultKind)
        assertEquals(
            listOf(TcGvlTemplateKind.QUALIFIED_ONLY, TcGvlTemplateKind.UNQUALIFIED),
            gvlAction.kindOptions.map { it.kind },
        )

        val builtGvlQualified = assertInstanceOf(
            TcGvlModel::class.java,
            gvlAction.buildModel(
                TcNewFileRequest(name = "GVL_IO", kind = TcGvlTemplateKind.QUALIFIED_ONLY),
                productVersion = "3.1.4026.0",
            ),
        )
        assertTrue(builtGvlQualified.qualifiedOnly)

        val builtGvlUnqualified = assertInstanceOf(
            TcGvlModel::class.java,
            gvlAction.buildModel(
                TcNewFileRequest(name = "GVL_Legacy", kind = TcGvlTemplateKind.UNQUALIFIED),
                productVersion = "3.1.4026.0",
            ),
        )
        assertFalse(builtGvlUnqualified.qualifiedOnly)
        assertNotEquals(builtGvlQualified.id, builtGvlUnqualified.id)

        // Safe fallback when IntelliJ ApplicationManager is unavailable in headless tests
        assertEquals(TcFileTemplates.DEFAULT_PRODUCT_VERSION, TcNewFileActionBase.resolveDefaultProductVersion())
    }

    @Test
    fun `wizard request validation checks identifiers, duplicate files, return type, extends type, and alias base type`(
        @TempDir tempDir: Path,
    ) {
        val pouAction = NewTcPouAction()
        val dutAction = NewTcDutAction()

        Files.writeString(tempDir.resolve("FB_Existing.TcPOU"), "<TcPlcObject />")

        assertNull(
            pouAction.validateRequest(
                TcNewFileRequest(
                    name = "FB_Fresh",
                    kind = TcPouTemplateKind.FUNCTION_BLOCK,
                    extendsType = "MyLib.FB_Base",
                ),
                targetDir = tempDir,
            ),
        )
        assertNotNull(
            pouAction.validateRequest(
                TcNewFileRequest(name = "fb_existing", kind = TcPouTemplateKind.FUNCTION_BLOCK),
                targetDir = tempDir,
            ),
        )
        assertNotNull(
            pouAction.validateRequest(
                TcNewFileRequest(
                    name = "FC_NoReturn",
                    kind = TcPouTemplateKind.FUNCTION,
                    returnType = "   ",
                ),
                targetDir = tempDir,
            ),
        )
        assertNotNull(
            pouAction.validateRequest(
                TcNewFileRequest(
                    name = "FB_BadExtends",
                    kind = TcPouTemplateKind.FUNCTION_BLOCK,
                    extendsType = "123BadBase",
                ),
                targetDir = tempDir,
            ),
        )
        assertNotNull(
            dutAction.validateRequest(
                TcNewFileRequest(
                    name = "T_NoBase",
                    kind = TcDutTemplateKind.ALIAS,
                    aliasBaseType = "",
                ),
                targetDir = tempDir,
            ),
        )
        assertNull(
            dutAction.validateRequest(
                TcNewFileRequest(
                    name = "T_ValidAlias",
                    kind = TcDutTemplateKind.ALIAS,
                    aliasBaseType = "STRING(80)",
                ),
                targetDir = tempDir,
            ),
        )
    }

    private fun writeSamplePlcProj(plcDir: Path, projectName: String): Path {
        val plcProjPath = plcDir.resolve("$projectName.plcproj")
        val content = """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <FileVersion>1.0.0.0</FileVersion>
                <SchemaVersion>2.0</SchemaVersion>
                <ProjectGuid>{33333333-3333-3333-3333-333333333333}</ProjectGuid>
                <Name>$projectName</Name>
                <ProgramVersion>3.1.4026.0</ProgramVersion>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="POUs\MAIN.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
              </ItemGroup>
              <ItemGroup>
                <Folder Include="POUs" />
              </ItemGroup>
            </Project>
        """.trimIndent().replace("\n", "\r\n") + "\r\n"
        Files.writeString(plcProjPath, content, StandardCharsets.UTF_8)
        return plcProjPath
    }
}
