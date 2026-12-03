package de.podolak.tools.twincat.st.project

import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.model.TcFileKind
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class PlcProjParserTest {

    @Test
    fun `parses full TwinCAT 3_1 solution, tsproj, and plcproj hierarchy ignoring xti and non-source items`(
        @TempDir tempDir: Path,
    ) {
        val solutionDir = tempDir.resolve("MyMachineSolution")
        val tcProjDir = solutionDir.resolve("MyTwinCatProject")
        val plcDir = tcProjDir.resolve("MachinePlc")
        Files.createDirectories(plcDir.resolve("POUs/Drives"))
        Files.createDirectories(plcDir.resolve("DUTs"))
        Files.createDirectories(plcDir.resolve("GVLs"))
        Files.createDirectories(tcProjDir.resolve("_Config/IO"))

        val slnPath = solutionDir.resolve("MyMachineSolution.sln")
        writeUtf8WithBom(
            slnPath,
            """
            Microsoft Visual Studio Solution File, Format Version 12.00
            # TcXaeShell Solution File, Format Version 11.00
            VisualStudioVersion = 17.0.31903.59
            Project("{2150E333-8FDC-42A3-9474-1A3956D46DE8}") = "Solution Items", "Solution Items", "{11111111-1111-1111-1111-111111111111}"
            EndProject
            Project("{B1E792BE-AA5F-4E3C-8C82-674BF9C0715B}") = "MyTwinCatProject", "MyTwinCatProject\MyTwinCatProject.tsproj", "{22222222-2222-2222-2222-222222222222}"
            EndProject
            Global
            EndGlobal
            """.trimIndent().replace("\n", "\r\n"),
        )

        val tsProjPath = tcProjDir.resolve("MyTwinCatProject.tsproj")
        Files.writeString(
            tsProjPath,
            """
            <?xml version="1.0"?>
            <TcSmProject xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" TcSmVersion="1.0" TcVersion="3.1.4026.0">
              <Project ProjectGUID="{22222222-2222-2222-2222-222222222222}" Name="MyTwinCatProject" Target64Bit="true">
                <Plc>
                  <Project GUID="{33333333-3333-3333-3333-333333333333}" Name="MachinePlc" PrjFilePath="MachinePlc\MachinePlc.plcproj" TmcFilePath="MachinePlc\MachinePlc.tmc" AmsPort="851" />
                  <Project File="ExternalInstance.xti" />
                </Plc>
                <Io>
                  <Device File="Device 1 (EtherCAT).xti" Id="1" />
                </Io>
              </Project>
            </TcSmProject>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val plcProjPath = plcDir.resolve("MachinePlc.plcproj")
        writeUtf8WithBom(
            plcProjPath,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <FileVersion>1.0.0.0</FileVersion>
                <SchemaVersion>2.0</SchemaVersion>
                <ProjectGuid>{33333333-3333-3333-3333-333333333333}</ProjectGuid>
                <Name>MachinePlc</Name>
                <ProgramVersion>3.1.4026.0</ProgramVersion>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="PlcTask.TcTTO">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="_Config\IO\Device1.xti">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="POUs\MAIN.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="POUs\Drives\FB_Motor.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="DUTs\ST_Axis.TcDUT">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="GVLs/GVL_Plant.TcGVL">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="FB_RootHelper.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
                <None Include="MachinePlc.tmc">
                  <SubType>Content</SubType>
                </None>
              </ItemGroup>
              <ItemGroup>
                <Folder Include="DUTs" />
                <Folder Include="GVLs" />
                <Folder Include="POUs" />
                <Folder Include="POUs\Drives\" />
                <Folder Include="VISUs" />
              </ItemGroup>
            </Project>
            """.trimIndent().replace("\n", "\r\n"),
        )

        val info = PlcProjParser.parse(plcProjPath)

        assertEquals("MachinePlc", info.name)
        assertEquals(plcProjPath.toAbsolutePath().normalize().toString(), info.plcProjPath)
        assertEquals(plcDir.toAbsolutePath().normalize().toString(), info.rootDir)
        assertEquals(tsProjPath.toAbsolutePath().normalize().toString(), info.tsProjPath)
        assertEquals(slnPath.toAbsolutePath().normalize().toString(), info.solutionPath)

        assertEquals(5, info.files.size)

        val byRel = info.files.associateBy { it.relativePath }
        assertFalse(byRel.keys.any { it.endsWith(".TcTTO", ignoreCase = true) || it.endsWith(".xti", ignoreCase = true) })

        val mainRef = byRel.getValue("POUs/MAIN.TcPOU")
        assertEquals(TcFileKind.POU, mainRef.kind)
        assertEquals("POUs", mainRef.folderPath)
        assertEquals(plcDir.resolve("POUs/MAIN.TcPOU").toAbsolutePath().normalize().toString(), mainRef.absolutePath)

        val motorRef = byRel.getValue("POUs/Drives/FB_Motor.TcPOU")
        assertEquals(TcFileKind.POU, motorRef.kind)
        assertEquals("POUs/Drives", motorRef.folderPath)
        assertEquals(plcDir.resolve("POUs/Drives/FB_Motor.TcPOU").toAbsolutePath().normalize().toString(), motorRef.absolutePath)

        val dutRef = byRel.getValue("DUTs/ST_Axis.TcDUT")
        assertEquals(TcFileKind.DUT, dutRef.kind)
        assertEquals("DUTs", dutRef.folderPath)

        val gvlRef = byRel.getValue("GVLs/GVL_Plant.TcGVL")
        assertEquals(TcFileKind.GVL, gvlRef.kind)
        assertEquals("GVLs", gvlRef.folderPath)
        assertEquals(plcDir.resolve("GVLs/GVL_Plant.TcGVL").toAbsolutePath().normalize().toString(), gvlRef.absolutePath)

        val rootRef = byRel.getValue("FB_RootHelper.TcPOU")
        assertEquals(TcFileKind.POU, rootRef.kind)
        assertEquals("", rootRef.folderPath)

        assertEquals(listOf("DUTs", "GVLs", "POUs", "POUs/Drives", "VISUs"), info.folders)

        // Direct .tsproj and .sln parsing assertions
        val tsInfo = PlcProjParser.parseTsProj(tsProjPath)
        assertEquals("MyTwinCatProject", tsInfo.name)
        assertEquals("3.1.4026.0", tsInfo.tcVersion)
        assertEquals(1, tsInfo.plcProjects.size)
        assertEquals("MachinePlc", tsInfo.plcProjects.single().name)
        assertEquals(plcProjPath.toAbsolutePath().normalize(), tsInfo.plcProjects.single().absolutePlcProjPath)

        val slnInfo = PlcProjParser.parseSolution(slnPath)
        assertEquals("MyMachineSolution", slnInfo.name)
        assertEquals(listOf(tsProjPath.toAbsolutePath().normalize()), slnInfo.tsProjPaths)
        assertEquals(1, slnInfo.projects.size)
    }

    @Test
    fun `falls back to plcproj file name when PropertyGroup Name is missing and respects 3-level parent search limit`(
        @TempDir tempDir: Path,
    ) {
        // Place .sln at level 3 (should be found) and another .sln at level 4 (should NOT be found)
        val level4Dir = tempDir.resolve("L4")
        val level3Dir = level4Dir.resolve("L3")
        val level2Dir = level3Dir.resolve("L2")
        val level1Dir = level2Dir.resolve("L1")
        val plcDir = level1Dir.resolve("PlcRoot")
        Files.createDirectories(plcDir)

        val slnAtLevel4 = level4Dir.resolve("TooFar.sln")
        Files.writeString(slnAtLevel4, "Microsoft Visual Studio Solution File, Format Version 12.00\r\n")

        val plcProjPath = plcDir.resolve("FallbackNamePlc.plcproj")
        Files.writeString(
            plcProjPath,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <ProjectGuid>{44444444-4444-4444-4444-444444444444}</ProjectGuid>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="POUs\MAIN.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
              </ItemGroup>
            </Project>
            """.trimIndent(),
        )

        val infoWithoutL3Sln = PlcProjParser.parse(plcProjPath)
        assertEquals("FallbackNamePlc", infoWithoutL3Sln.name)
        assertNull(infoWithoutL3Sln.solutionPath, "Solution 4 levels up must not be discovered")

        val slnAtLevel3 = level3Dir.resolve("WithinThreeLevels.sln")
        Files.writeString(slnAtLevel3, "Microsoft Visual Studio Solution File, Format Version 12.00\r\n")

        val infoWithL3Sln = PlcProjParser.parse(plcProjPath)
        assertEquals(slnAtLevel3.toAbsolutePath().normalize().toString(), infoWithL3Sln.solutionPath)
    }

    @Test
    fun `addCompileInclude inserts Compile and missing ancestor Folders idempotently while preserving formatting`(
        @TempDir tempDir: Path,
    ) {
        val plcProjPath = tempDir.resolve("FormatCheck.plcproj")
        val originalXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>FormatCheck</Name>
              </PropertyGroup>
              <!-- Keep this user comment intact -->
              <ItemGroup>
                <Compile Include="POUs\MAIN.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
              </ItemGroup>
              <ItemGroup>
                <Folder Include="POUs" />
              </ItemGroup>
              <ItemGroup>
                <PlaceholderReference Include="Tc2_Standard">
                  <Namespace>Tc2_Standard</Namespace>
                </PlaceholderReference>
              </ItemGroup>
            </Project>
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        writeUtf8WithBom(plcProjPath, originalXml)

        // Add nested file using forward slashes -> must write MSBuild backslashes + missing ancestor folders
        val added = PlcProjParser.addCompileInclude(plcProjPath, "POUs/Drives/Servo/FB_Servo.TcPOU")
        assertTrue(added)

        val bytesAfterFirstAdd = Files.readAllBytes(plcProjPath)
        // Verify UTF-8 BOM preserved
        assertEquals(0xEF.toByte(), bytesAfterFirstAdd[0])
        assertEquals(0xBB.toByte(), bytesAfterFirstAdd[1])
        assertEquals(0xBF.toByte(), bytesAfterFirstAdd[2])

        val xmlAfterFirstAdd = String(bytesAfterFirstAdd, 3, bytesAfterFirstAdd.size - 3, StandardCharsets.UTF_8)
        assertTrue(xmlAfterFirstAdd.contains("\r\n"))
        assertFalse(xmlAfterFirstAdd.replace("\r\n", "").contains("\n"), "Must preserve CRLF line endings everywhere")
        assertTrue(xmlAfterFirstAdd.contains("<!-- Keep this user comment intact -->"))
        assertTrue(xmlAfterFirstAdd.contains("<PlaceholderReference Include=\"Tc2_Standard\">"))
        assertTrue(
            xmlAfterFirstAdd.contains(
                "    <Compile Include=\"POUs\\Drives\\Servo\\FB_Servo.TcPOU\">\r\n" +
                    "      <SubType>Code</SubType>\r\n" +
                    "    </Compile>\r\n",
            ),
        )
        assertTrue(xmlAfterFirstAdd.contains("    <Folder Include=\"POUs\\Drives\" />\r\n"))
        assertTrue(xmlAfterFirstAdd.contains("    <Folder Include=\"POUs\\Drives\\Servo\" />\r\n"))

        // Re-parse to confirm valid XML and exact parsed entries (no duplicate POUs folder)
        val parsed = PlcProjParser.parse(plcProjPath)
        assertEquals(listOf("POUs/MAIN.TcPOU", "POUs/Drives/Servo/FB_Servo.TcPOU"), parsed.files.map { it.relativePath })
        assertEquals(listOf("POUs", "POUs/Drives", "POUs/Drives/Servo"), parsed.folders)

        // Idempotency check: different casing and separator style must be a no-op
        val addedAgain = PlcProjParser.addCompileInclude(plcProjPath, "pous\\drives\\servo\\fb_servo.tcpou")
        assertFalse(addedAgain)
        assertArrayEquals(bytesAfterFirstAdd, Files.readAllBytes(plcProjPath))
    }

    @Test
    fun `addCompileInclude creates ItemGroups when absent and omits Folder for root-level file`(
        @TempDir tempDir: Path,
    ) {
        val plcProjPath = tempDir.resolve("Minimal.plcproj")
        Files.writeString(
            plcProjPath,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>Minimal</Name>
              </PropertyGroup>
            </Project>
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )

        assertTrue(PlcProjParser.addCompileInclude(plcProjPath, "MAIN.TcPOU"))
        val afterRootAdd = PlcProjParser.parse(plcProjPath)
        assertEquals(listOf("MAIN.TcPOU"), afterRootAdd.files.map { it.relativePath })
        assertTrue(afterRootAdd.folders.isEmpty())

        assertTrue(PlcProjParser.addCompileInclude(plcProjPath, "DUTs\\Motion\\ST_Cmd.TcDUT"))
        val afterNestedAdd = PlcProjParser.parse(plcProjPath)
        assertEquals(listOf("MAIN.TcPOU", "DUTs/Motion/ST_Cmd.TcDUT"), afterNestedAdd.files.map { it.relativePath })
        assertEquals(listOf("DUTs", "DUTs/Motion"), afterNestedAdd.folders)

        // Verify LF line endings were preserved (no CRLF introduced)
        val raw = Files.readString(plcProjPath, StandardCharsets.UTF_8)
        assertFalse(raw.contains("\r\n"))
    }

    @Test
    fun `removeCompileInclude removes multi-line, single-line, and self-closing entries case-insensitively without touching comments`(
        @TempDir tempDir: Path,
    ) {
        val plcProjPath = tempDir.resolve("RemoveCheck.plcproj")
        val initialXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>RemoveCheck</Name>
              </PropertyGroup>
              <ItemGroup>
                <!-- <Compile Include="POUs\MAIN.TcPOU" /> -->
                <Compile Include="POUs\MAIN.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
                <Compile Include="DUTs\ST_Inline.TcDUT"><SubType>Code</SubType></Compile>
                <Compile Include="GVLs\GVL_SelfClosing.TcGVL" />
                <Compile Include="POUs\FB_Keep.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
              </ItemGroup>
            </Project>
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        writeUtf8WithBom(plcProjPath, initialXml)

        assertTrue(PlcProjParser.removeCompileInclude(plcProjPath, "pous/main.tcpou"))
        assertTrue(PlcProjParser.removeCompileInclude(plcProjPath, "DUTs\\ST_Inline.TcDUT"))
        assertTrue(PlcProjParser.removeCompileInclude(plcProjPath, "gvls/gvl_selfclosing.tcgvl"))

        val bytesAfterRemove = Files.readAllBytes(plcProjPath)
        assertEquals(0xEF.toByte(), bytesAfterRemove[0])
        val textAfterRemove = String(bytesAfterRemove, 3, bytesAfterRemove.size - 3, StandardCharsets.UTF_8)

        assertTrue(textAfterRemove.contains("<!-- <Compile Include=\"POUs\\MAIN.TcPOU\" /> -->"))
        assertFalse(textAfterRemove.contains("\r\n\r\n"), "Must not leave stray blank lines after deletion")

        val parsed = PlcProjParser.parse(plcProjPath)
        assertEquals(listOf("POUs/FB_Keep.TcPOU"), parsed.files.map { it.relativePath })

        // Removing again or removing non-existent entry returns false and does not modify the file
        assertFalse(PlcProjParser.removeCompileInclude(plcProjPath, "POUs/MAIN.TcPOU"))
        assertFalse(PlcProjParser.removeCompileInclude(plcProjPath, "POUs/DoesNotExist.TcPOU"))
        assertArrayEquals(bytesAfterRemove, Files.readAllBytes(plcProjPath))
    }

    @Test
    fun `TcProjectService discovers real plcproj projects, resolves files, and caches until refresh`(
        @TempDir tempDir: Path,
    ) {
        val plcDir = tempDir.resolve("PlcA")
        Files.createDirectories(plcDir.resolve("POUs"))
        val plcProj = plcDir.resolve("PlcA.plcproj")
        val mainPou = plcDir.resolve("POUs/MAIN.TcPOU")
        val unregisteredPou = plcDir.resolve("POUs/FB_New.TcPOU")
        Files.writeString(mainPou, "<TcPlcObject />")
        Files.writeString(unregisteredPou, "<TcPlcObject />")
        Files.writeString(
            plcProj,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>PlcA</Name>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="POUs\MAIN.TcPOU">
                  <SubType>Code</SubType>
                </Compile>
              </ItemGroup>
            </Project>
            """.trimIndent(),
        )

        val service = TcProjectService(fakeProject(tempDir))
        assertTrue(service.isTwinCatProject())

        val projects = service.discoverPlcProjects()
        assertEquals(1, projects.size)
        assertEquals("PlcA", projects.single().name)
        assertEquals("PlcA", service.findPrimaryProject()?.name)

        assertEquals("PlcA", service.findProjectForFile(mainPou)?.name)
        assertEquals("PlcA", service.findProjectForFile(unregisteredPou)?.name)
        assertEquals("PlcA", service.findProjectForFile(plcProj)?.name)
        assertNull(service.findProjectForFile(tempDir.resolve("Outside.TcPOU")))

        // Add a second project on disk -> cache retains old list until refresh()
        val plcBDir = tempDir.resolve("PlcB")
        Files.createDirectories(plcBDir)
        Files.writeString(
            plcBDir.resolve("PlcB.plcproj"),
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup><Name>PlcB</Name></PropertyGroup>
            </Project>
            """.trimIndent(),
        )

        assertEquals(1, service.discoverPlcProjects().size)
        service.refresh()
        assertEquals(2, service.discoverPlcProjects().size)
        assertEquals("PlcA", service.findPrimaryProject()?.name, "Project with source files should be preferred as primary")
    }

    @Test
    fun `TcProjectService falls back to virtual project for loose TcPOU, TcDUT, and TcGVL files`(
        @TempDir tempDir: Path,
    ) {
        val workspace = tempDir.resolve("LooseStWorkspace")
        Files.createDirectories(workspace.resolve("POUs"))
        Files.createDirectories(workspace.resolve("DUTs/Sub"))
        Files.createDirectories(workspace.resolve("GVLs"))
        Files.createDirectories(workspace.resolve("_Config/IO"))
        Files.createDirectories(workspace.resolve(".git/POUs"))

        val mainPou = workspace.resolve("POUs/MAIN.TcPOU")
        val subDut = workspace.resolve("DUTs/Sub/ST_Data.TcDUT")
        val appGvl = workspace.resolve("GVLs/GVL_App.TcGVL")
        Files.writeString(mainPou, "<TcPlcObject />")
        Files.writeString(subDut, "<TcPlcObject />")
        Files.writeString(appGvl, "<TcPlcObject />")
        // Ignored files & folders
        Files.writeString(workspace.resolve("_Config/IO/EtherCAT.xti"), "<TcSmItem />")
        Files.writeString(workspace.resolve("PlcTask.TcTTO"), "<TcPlcObject />")
        Files.writeString(workspace.resolve(".git/POUs/Hidden.TcPOU"), "<TcPlcObject />")

        val service = TcProjectService(fakeProject(workspace))
        assertTrue(service.isTwinCatProject())

        val projects = service.discoverPlcProjects()
        assertEquals(1, projects.size)
        val virtualProj = projects.single()
        assertEquals("LooseStWorkspace", virtualProj.name)
        assertEquals("", virtualProj.plcProjPath)
        assertEquals(workspace.toAbsolutePath().normalize().toString(), virtualProj.rootDir)
        assertEquals(
            listOf("DUTs/Sub/ST_Data.TcDUT", "GVLs/GVL_App.TcGVL", "POUs/MAIN.TcPOU"),
            virtualProj.files.map { it.relativePath },
        )
        assertEquals(listOf("DUTs", "DUTs/Sub", "GVLs", "POUs"), virtualProj.folders)

        assertNotNull(service.findPrimaryProject())
        assertEquals(virtualProj, service.findProjectForFile(subDut))
    }

    @Test
    fun `TcProjectService reports non-TwinCAT directory accurately and detects newly added files after refresh`(
        @TempDir tempDir: Path,
    ) {
        Files.createDirectories(tempDir.resolve("_Config/IO"))
        Files.writeString(tempDir.resolve("README.md"), "plain folder")
        Files.writeString(tempDir.resolve("_Config/IO/Hardware.xti"), "<TcSmItem />")
        Files.writeString(tempDir.resolve("PlcTask.TcTTO"), "<TcPlcObject />")

        val service = TcProjectService(fakeProject(tempDir))
        assertFalse(service.isTwinCatProject())
        assertTrue(service.discoverPlcProjects().isEmpty())
        assertNull(service.findPrimaryProject())

        // Create a loose .TcPOU after initial negative cache
        val newPou = tempDir.resolve("POUs/FB_Added.TcPOU")
        Files.createDirectories(newPou.parent)
        Files.writeString(newPou, "<TcPlcObject />")

        // Cached false before refresh, true after refresh
        assertFalse(service.isTwinCatProject())
        service.refresh()
        assertTrue(service.isTwinCatProject())
        assertEquals(1, service.discoverPlcProjects().size)
    }

    private fun writeUtf8WithBom(path: Path, content: String) {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        Files.write(path, bom + content.toByteArray(StandardCharsets.UTF_8))
    }

    private fun fakeProject(baseDir: Path): Project =
        Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getBasePath" -> baseDir.toAbsolutePath().normalize().toString()
                "getName" -> baseDir.fileName?.toString() ?: "TestProject"
                "isDisposed" -> false
                "toString" -> "FakeProject($baseDir)"
                "hashCode" -> baseDir.hashCode()
                "equals" -> false
                else -> null
            }
        } as Project
}
