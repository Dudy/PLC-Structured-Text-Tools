package de.podolak.tools.twincat.st.lang

import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPouKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

class StFileTypesTest {

    @Test
    fun `StLanguage defines TwinCatST id, display name, and case-insensitive semantics`() {
        assertEquals("TwinCatST", StLanguage.id)
        assertEquals("TwinCAT Structured Text", StLanguage.displayName)
        assertFalse(StLanguage.isCaseSensitive)
        assertSame(StLanguage, Language.findLanguageByID("TwinCatST"))
    }

    @Test
    fun `StFileType and TwinCAT XML file types expose expected metadata and UTF-8 charset`() {
        assertSame(StLanguage, StFileType.language)
        assertEquals("TwinCAT ST", StFileType.name)
        assertEquals("TwinCAT Structured Text", StFileType.displayName)
        assertEquals("st", StFileType.defaultExtension)
        assertSame(TcIcons.ST_FILE, StFileType.icon)
        assertFalse(StFileType.isBinary)
        assertTrue(StFileType.description.isNotBlank())
        assertEquals("UTF-8", StFileType.getCharset(virtualFile("Main.st", StFileType), ByteArray(0)))

        val xmlFileTypes = listOf(
            Triple(TcPouFileType, "TwinCAT POU", "TcPOU") to TcIcons.TC_POU,
            Triple(TcDutFileType, "TwinCAT DUT", "TcDUT") to TcIcons.TC_DUT,
            Triple(TcGvlFileType, "TwinCAT GVL", "TcGVL") to TcIcons.TC_GVL,
            Triple(TcPlcProjFileType, "TwinCAT PLC Project", "plcproj") to TcIcons.TC_PLCPROJ,
        )

        for ((meta, expectedIcon) in xmlFileTypes) {
            val (fileType, expectedName, expectedExt) = meta
            assertFalse(
                LanguageFileType::class.java.isInstance(fileType),
                "${fileType.name} must be a standalone text FileType, not a LanguageFileType",
            )
            assertEquals(expectedName, fileType.name)
            assertEquals(expectedName, fileType.displayName)
            assertEquals(expectedExt, fileType.defaultExtension)
            assertSame(expectedIcon, fileType.icon)
            assertFalse(fileType.isBinary)
            assertTrue(fileType.description.isNotBlank())
            assertEquals("UTF-8", fileType.getCharset(virtualFile("Sample.$expectedExt", fileType), ByteArray(0)))
        }

        assertSame(TcPouFileType, TcFileTypes.fileTypeFor(TcFileKind.POU))
        assertSame(TcDutFileType, TcFileTypes.fileTypeFor(TcFileKind.DUT))
        assertSame(TcGvlFileType, TcFileTypes.fileTypeFor(TcFileKind.GVL))
        assertEquals(listOf(TcPouFileType, TcDutFileType, TcGvlFileType), TcFileTypes.TWINCAT_SOURCE_FILE_TYPES)
        assertEquals(
            listOf(StFileType, TcPouFileType, TcDutFileType, TcGvlFileType, TcPlcProjFileType),
            TcFileTypes.ALL_FILE_TYPES,
        )
    }

    @Test
    fun `TcIcons loads all icon handles and every SVG resource exists on classpath as valid vector SVG`() {
        val icons = listOf(
            "ST_FILE" to TcIcons.ST_FILE,
            "TC_POU" to TcIcons.TC_POU,
            "TC_PRG" to TcIcons.TC_PRG,
            "TC_FB" to TcIcons.TC_FB,
            "TC_FUN" to TcIcons.TC_FUN,
            "TC_DUT" to TcIcons.TC_DUT,
            "TC_GVL" to TcIcons.TC_GVL,
            "TC_PLCPROJ" to TcIcons.TC_PLCPROJ,
            "TC_ADS_LOG" to TcIcons.TC_ADS_LOG,
        )
        for ((fieldName, icon) in icons) {
            assertNotNull(icon, "Expected non-null Icon for TcIcons.$fieldName")
            val jvmField = TcIcons::class.java.getField(fieldName)
            assertSame(icon, jvmField.get(null), "Expected @JvmField reflection access for TcIcons.$fieldName")
        }
        assertEquals(icons.size, icons.map { it.second }.toSet().size, "Expected distinct icon instances")

        val expectedSvgPaths = listOf(
            "/icons/st_file.svg",
            "/icons/tc_pou.svg",
            "/icons/tc_prg.svg",
            "/icons/tc_fb.svg",
            "/icons/tc_fun.svg",
            "/icons/tc_dut.svg",
            "/icons/tc_gvl.svg",
            "/icons/tc_plcproj.svg",
            "/icons/tc_ads_log.svg",
        )

        val dbf = DocumentBuilderFactory.newInstance()
        for (path in expectedSvgPaths) {
            val resourceUrl = TcIcons::class.java.getResource(path)
            assertNotNull(resourceUrl, "Missing SVG icon resource on classpath: $path")

            val doc = resourceUrl!!.openStream().use { stream ->
                dbf.newDocumentBuilder().parse(stream)
            }
            val root = doc.documentElement
            assertEquals("svg", root.tagName, "Root element must be <svg> in $path")
            assertEquals("16", root.getAttribute("width"), "Expected 16px width in $path")
            assertEquals("16", root.getAttribute("height"), "Expected 16px height in $path")
            assertEquals("0 0 16 16", root.getAttribute("viewBox"), "Expected 0 0 16 16 viewBox in $path")
            assertEquals(
                0,
                doc.getElementsByTagName("text").length,
                "SVG $path should use pure vector paths rather than <text> elements",
            )
        }
    }

    @Test
    fun `TcFileTypes resolves TwinCAT file kinds case-insensitively and ignores directories and non-TwinCAT files`() {
        val pouUpper = virtualFile("MAIN.TcPOU", TcPouFileType)
        val pouLower = virtualFile("fb_motor.tcpou", TcPouFileType)
        val pouAllCaps = virtualFile("F_SCALE.TCPOU", TcPouFileType)
        val dutMixed = virtualFile("ST_Axis.TcDUT", TcDutFileType)
        val dutLower = virtualFile("e_state.tcdut", TcDutFileType)
        val gvlMixed = virtualFile("GVL_Plant.TcGVL", TcGvlFileType)
        val gvlLower = virtualFile("gvl_io.tcgvl", TcGvlFileType)
        val stFile = virtualFile("Helper.st", StFileType)
        val stUpper = virtualFile("HELPER.ST", StFileType)
        val plcProj = virtualFile("SamplePlc.plcproj", TcPlcProjFileType)
        val plcProjUpper = virtualFile("SAMPLE.PLCPROJ", TcPlcProjFileType)
        val xmlFile = virtualFile("config.xml")
        val noExtFile = virtualFile("TcPOU")
        val dotOnlySt = virtualFile(".st")
        val directoryNamedPou = directoryVirtualFile("SubFolder.TcPOU")

        assertEquals(TcFileKind.POU, TcFileTypes.kindOf(pouUpper))
        assertEquals(TcFileKind.POU, TcFileTypes.kindOf(pouLower))
        assertEquals(TcFileKind.POU, TcFileTypes.kindOf(pouAllCaps))
        assertEquals(TcFileKind.DUT, TcFileTypes.kindOf(dutMixed))
        assertEquals(TcFileKind.DUT, TcFileTypes.kindOf(dutLower))
        assertEquals(TcFileKind.GVL, TcFileTypes.kindOf(gvlMixed))
        assertEquals(TcFileKind.GVL, TcFileTypes.kindOf(gvlLower))

        assertTrue(TcFileTypes.isTwinCatSourceFile(pouUpper))
        assertTrue(TcFileTypes.isTwinCatSourceFile(pouLower))
        assertTrue(TcFileTypes.isTwinCatSourceFile(dutMixed))
        assertTrue(TcFileTypes.isTwinCatSourceFile(gvlLower))

        assertNull(TcFileTypes.kindOf(stFile))
        assertNull(TcFileTypes.kindOf(plcProj))
        assertNull(TcFileTypes.kindOf(xmlFile))
        assertNull(TcFileTypes.kindOf(noExtFile))
        assertNull(TcFileTypes.kindOf(directoryNamedPou))

        assertFalse(TcFileTypes.isTwinCatSourceFile(stFile))
        assertFalse(TcFileTypes.isTwinCatSourceFile(plcProj))
        assertFalse(TcFileTypes.isTwinCatSourceFile(xmlFile))
        assertFalse(TcFileTypes.isTwinCatSourceFile(directoryNamedPou))

        assertTrue(TcFileTypes.isPlainStFile(stFile))
        assertTrue(TcFileTypes.isPlainStFile(stUpper))
        assertFalse(TcFileTypes.isPlainStFile(dotOnlySt))
        assertFalse(TcFileTypes.isPlainStFile(pouUpper))

        assertTrue(TcFileTypes.isPlcProjectFile(plcProj))
        assertTrue(TcFileTypes.isPlcProjectFile(plcProjUpper))
        assertFalse(TcFileTypes.isPlcProjectFile(xmlFile))
        assertFalse(TcFileTypes.isPlcProjectFile(directoryVirtualFile("Fake.plcproj")))

        assertEquals(TcFileKind.POU, TcFileTypes.kindOf("POUs/Sub/FB_Drive.tcpou"))
        assertEquals(TcFileKind.DUT, TcFileTypes.kindOf("DUTs\\ST_Config.TcDUT"))
        assertEquals(TcFileKind.GVL, TcFileTypes.kindOf("GVLs/GVL_Main.TCGVL"))
    }

    @Test
    fun `TcIconProvider distinguishes PROGRAM, FUNCTION_BLOCK, FUNCTION, fallback POU, DUT, GVL, and plcproj`() {
        val provider = TcIconProvider()

        val prgFile = virtualFile(
            "MAIN.TcPOU",
            TcPouFileType,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="MAIN" Id="{11111111-1111-1111-1111-111111111111}" SpecialFunc="None">
                <Declaration><![CDATA[PROGRAM MAIN
            VAR
                nCounter : DINT;
            END_VAR]]></Declaration>
              </POU>
            </TcPlcObject>
            """.trimIndent(),
        )
        assertSame(TcIcons.TC_PRG, provider.getIcon(psiFileFor(prgFile), 0))
        assertSame(TcIcons.TC_PRG, provider.getIcon(prgFile, 0, null))

        val fbFile = virtualFile(
            "fb_motor.tcpou",
            TcPouFileType,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="PROGRAM_Wrapper" Id="{22222222-2222-2222-2222-222222222222}" SpecialFunc="None">
                <Declaration><![CDATA[{attribute 'hide_all_locals'}
            {attribute 'description' := 'brace } inside string'}
            (* Leading comment mentioning PROGRAM and FUNCTION *)
            // Another single-line comment with PROGRAM
            FUNCTION_BLOCK PUBLIC ABSTRACT FB_Motor EXTENDS FB_Base
            VAR_INPUT
                bEnable : BOOL;
            END_VAR]]></Declaration>
              </POU>
            </TcPlcObject>
            """.trimIndent(),
        )
        assertSame(TcIcons.TC_FB, provider.getIcon(psiFileFor(fbFile), 0))
        assertSame(TcIcons.TC_FB, provider.getIcon(fbFile, 0, null))

        val funFile = virtualFile(
            "F_Scale.TcPOU",
            TcPouFileType,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="FUNCTION_BLOCK_Trap" Id="{33333333-3333-3333-3333-333333333333}" SpecialFunc="None">
                <Declaration><![CDATA[(* outer (* nested FUNCTION_BLOCK *) comment *)
            /* C-style comment mentioning PROGRAM */
            FUNCTION F_Scale : LREAL
            VAR_INPUT
                fValue : LREAL;
            END_VAR]]></Declaration>
              </POU>
            </TcPlcObject>
            """.trimIndent(),
        )
        assertSame(TcIcons.TC_FUN, provider.getIcon(psiFileFor(funFile), 0))
        assertSame(TcIcons.TC_FUN, provider.getIcon(funFile, 0, null))

        val dutFile = virtualFile("ST_Axis.TcDUT", TcDutFileType, "<TcPlcObject/>")
        val gvlFile = virtualFile("GVL_Plant.TcGVL", TcGvlFileType, "<TcPlcObject/>")
        val plcProjFile = virtualFile("PlantPlc.plcproj", TcPlcProjFileType, "<Project/>")
        val unrelatedXml = virtualFile("settings.xml", content = "<Settings/>")
        val stFile = virtualFile("script.st", StFileType, "PROGRAM Main\nEND_PROGRAM\n")

        assertSame(TcIcons.TC_DUT, provider.getIcon(psiFileFor(dutFile), 0))
        assertSame(TcIcons.TC_GVL, provider.getIcon(psiFileFor(gvlFile), 0))
        assertSame(TcIcons.TC_PLCPROJ, provider.getIcon(psiFileFor(plcProjFile), 0))
        assertNull(provider.getIcon(psiFileFor(unrelatedXml), 0))
        assertNull(provider.getIcon(psiFileFor(stFile), 0))
        assertNull(provider.getIcon(nonFilePsiElement(), 0))
        assertNull(provider.getIcon(psiFileFor(null, null), 0))
        assertNull(provider.getIcon(directoryVirtualFile("POUs.TcPOU"), 0, null))
    }

    @Test
    fun `TcIconProvider handles case-insensitivity, BOM, non-CDATA, large headers, and fallback POUs`() {
        val provider = TcIconProvider()

        assertEquals(
            TcPouKind.PROGRAM,
            TcIconProvider.detectPouKind("\uFEFF<TcPlcObject><POU><Declaration>program main\nEND_VAR</Declaration></POU></TcPlcObject>"),
        )
        assertEquals(
            TcPouKind.FUNCTION_BLOCK,
            TcIconProvider.detectPouKind("<TcPlcObject><POU><Declaration><![CDATA[function_block fb_lower]]></Declaration></POU></TcPlcObject>"),
        )
        assertEquals(
            TcPouKind.FUNCTION,
            TcIconProvider.detectPouKind("<TcPlcObject><POU><Declaration><![CDATA[function f_lower : int]]></Declaration></POU></TcPlcObject>"),
        )
        assertEquals(
            TcPouKind.UNKNOWN,
            TcIconProvider.detectPouKind("<TcPlcObject><POU><Declaration><![CDATA[FUNCTION_Helper : INT]]></Declaration></POU></TcPlcObject>"),
        )
        assertEquals(
            TcPouKind.UNKNOWN,
            TcIconProvider.detectPouKind("<TcPlcObject><POU><Declaration/></POU></TcPlcObject>"),
        )
        assertEquals(
            TcPouKind.UNKNOWN,
            TcIconProvider.detectPouKind("<TcPlcObject><POU><Declaration><![CDATA[(* unclosed comment PROGRAM MAIN]]></Declaration></POU></TcPlcObject>"),
        )

        // Declaration larger than the 4 KB header read cap (</Declaration> lies past 4096 bytes)
        val paddedVars = buildString {
            repeat(200) { idx ->
                append("    nVar$idx : DINT := $idx;\r\n")
            }
        }
        val largeFbFile = virtualFile(
            "FB_Large.TcPOU",
            TcPouFileType,
            "<TcPlcObject><POU><Declaration><![CDATA[FUNCTION_BLOCK FB_Large\r\nVAR\r\n${paddedVars}END_VAR]]></Declaration></POU></TcPlcObject>",
        )
        assertSame(TcIcons.TC_FB, provider.getIcon(psiFileFor(largeFbFile), 0))

        // Unknown / empty / IOException `.TcPOU` falls back cleanly to TC_POU
        val emptyPou = virtualFile("Empty.TcPOU", TcPouFileType, "")
        assertSame(TcIcons.TC_POU, provider.getIcon(psiFileFor(emptyPou), 0))

        val brokenPou = object : LightVirtualFile("Broken.TcPOU", TcPouFileType, "", StandardCharsets.UTF_8, 0L) {
            override fun getInputStream(): InputStream = throw IOException("Simulated read failure")
        }
        assertSame(TcIcons.TC_POU, provider.getIcon(psiFileFor(brokenPou), 0))
    }

    private fun virtualFile(
        name: String,
        fileType: FileType? = null,
        content: String = "",
    ): VirtualFile = LightVirtualFile(name, fileType, content, StandardCharsets.UTF_8, 0L)

    private fun directoryVirtualFile(name: String): VirtualFile =
        object : LightVirtualFile(name, null, "", StandardCharsets.UTF_8, 0L) {
            override fun isDirectory(): Boolean = true
        }

    private fun psiFileFor(
        virtualFile: VirtualFile?,
        originalVirtualFile: VirtualFile? = virtualFile,
    ): PsiFile {
        val originalProxy = Proxy.newProxyInstance(
            PsiFile::class.java.classLoader,
            arrayOf(PsiFile::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getVirtualFile" -> originalVirtualFile
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "OriginalTestPsiFile(${originalVirtualFile?.name})"
                else -> null
            }
        } as PsiFile

        return Proxy.newProxyInstance(
            PsiFile::class.java.classLoader,
            arrayOf(PsiFile::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getVirtualFile" -> virtualFile
                "getOriginalFile" -> originalProxy
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "TestPsiFile(${virtualFile?.name})"
                else -> null
            }
        } as PsiFile
    }

    private fun nonFilePsiElement(): PsiElement =
        Proxy.newProxyInstance(
            PsiElement::class.java.classLoader,
            arrayOf(PsiElement::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "TestPsiElement"
                else -> null
            }
        } as PsiElement
}
