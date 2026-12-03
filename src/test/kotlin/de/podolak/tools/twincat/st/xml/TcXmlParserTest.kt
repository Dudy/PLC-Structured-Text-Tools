package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.TcDutKind
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMemberKind
import de.podolak.tools.twincat.st.model.TcMemberRef
import de.podolak.tools.twincat.st.model.TcPouKind
import de.podolak.tools.twincat.st.model.TcPouModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class TcXmlParserTest {

    private fun readFixtureBytes(name: String): ByteArray {
        val resourcePath = "/fixtures/$name"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test fixture resource: $resourcePath")
        return stream.use { it.readAllBytes() }
    }

    private fun <T : Any> requireValue(value: T?, label: String = "value"): T {
        assertNotNull(value, "Expected non-null $label")
        return requireNotNull(value)
    }

    @Test
    fun `parses MAIN TcPOU fixture as PROGRAM with ADSLOGSTR and LineIds`() {
        val model = TcXmlParser.parseBytes(readFixtureBytes("MAIN.TcPOU"), fileName = "MAIN.TcPOU")
        val pou = assertInstanceOf(TcPouModel::class.java, model)

        assertEquals(TcFileKind.POU, pou.kind)
        assertEquals("MAIN", pou.name)
        assertEquals("{1a2b3c4d-1111-4aaa-8bbb-000000000001}", pou.id)
        assertEquals(TcPouKind.PROGRAM, pou.pouKind)
        assertEquals("None", pou.specialFunc)
        assertEquals("1.1.0.1", pou.metadata.version)
        assertEquals("3.1.4026.0", pou.metadata.productVersion)
        assertEquals("""<?xml version="1.0" encoding="utf-8"?>""", pou.metadata.xmlDeclaration)
        assertFalse(pou.metadata.hasBom)
        assertEquals("1.1.0.1", pou.metadata.rawRootAttributes["Version"])
        assertEquals("3.1.4026.0", pou.metadata.rawRootAttributes["ProductVersion"])
        assertEquals("MAIN", pou.objectAttributes["Name"])
        assertEquals("None", pou.objectAttributes["SpecialFunc"])

        assertTrue(pou.declaration.startsWith("PROGRAM MAIN"))
        assertTrue(pou.declaration.contains("fbConveyor : FB_Conveyor;"))
        assertTrue(pou.implementation.contains("ADSLOGSTR("))
        assertTrue(pou.implementation.contains("FC_ScaleValue("))
        assertTrue(pou.methods.isEmpty())
        assertTrue(pou.properties.isEmpty())
        assertTrue(pou.actions.isEmpty())
        assertTrue(pou.memberOrder.isEmpty())

        val lineIds = requireValue(pou.lineIdsXml, "MAIN LineIds")
        assertTrue(lineIds.contains("<LineIds Name=\"MAIN\">"))
        assertTrue(lineIds.contains("<LineId Id=\"10\" Count=\"10\" />"))
    }

    @Test
    fun `parses FB_Conveyor TcPOU fixture with methods, properties, actions, order, and unknown nodes`() {
        val model = TcXmlParser.parseBytes(readFixtureBytes("FB_Conveyor.TcPOU"), fileName = "FB_Conveyor.TcPOU")
        val pou = assertInstanceOf(TcPouModel::class.java, model)

        assertEquals("FB_Conveyor", pou.name)
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000002}", pou.id)
        assertEquals(TcPouKind.FUNCTION_BLOCK, pou.pouKind)
        assertTrue(pou.declaration.contains("EXTENDS FB_BaseUnit IMPLEMENTS I_Conveyor"))
        assertTrue(pou.implementation.contains("DriveState.fActualVelocity := _fActualSpeed;"))

        // Exact interleaved member order
        assertEquals(
            listOf(
                TcMemberRef(TcMemberKind.PROPERTY, "TargetSpeed"),
                TcMemberRef(TcMemberKind.METHOD, "Reset"),
                TcMemberRef(TcMemberKind.ACTION, "Act_EmergencyStop"),
                TcMemberRef(TcMemberKind.METHOD, "Start"),
                TcMemberRef(TcMemberKind.PROPERTY, "IsRunning"),
            ),
            pou.memberOrder,
        )

        // Methods
        assertEquals(listOf("Reset", "Start"), pou.methods.map { it.name })
        val reset = pou.methods[0]
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000011}", reset.id)
        assertEquals("Methods\\", reset.extraAttributes["FolderPath"])
        assertTrue(reset.declaration.contains("METHOD PUBLIC Reset : BOOL"))
        assertTrue(reset.implementation.contains("Reset := TRUE;"))
        assertTrue(requireValue(reset.lineIdsXml, "Reset LineIds").contains("Name=\"FB_Conveyor.Reset\""))

        val start = pou.methods[1]
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000012}", start.id)
        assertTrue(start.implementation.contains("TargetSpeed := fRequestedSpeed;"))
        assertTrue(requireValue(start.lineIdsXml, "Start LineIds").contains("Name=\"FB_Conveyor.Start\""))

        // Properties (read-write and read-only)
        assertEquals(listOf("TargetSpeed", "IsRunning"), pou.properties.map { it.name })
        val targetSpeed = pou.properties[0]
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000021}", targetSpeed.id)
        assertEquals("PROPERTY PUBLIC TargetSpeed : LREAL", targetSpeed.declaration)

        val getter = requireValue(targetSpeed.getter, "TargetSpeed getter")
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000022}", getter.id)
        assertEquals("Get", getter.extraAttributes["Name"])
        assertEquals("VAR\nEND_VAR", getter.declaration)
        assertEquals("TargetSpeed := _fTargetSpeed;", getter.implementation)
        assertTrue(requireValue(getter.lineIdsXml, "Getter LineIds").contains("Name=\"FB_Conveyor.TargetSpeed.Get\""))

        val setter = requireValue(targetSpeed.setter, "TargetSpeed setter")
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000023}", setter.id)
        assertEquals("Set", setter.extraAttributes["Name"])
        assertTrue(setter.declaration.contains("fClamped : LREAL;"))
        assertTrue(setter.implementation.contains("IF TargetSpeed < 0.0 THEN"))
        assertTrue(setter.implementation.contains("ELSIF TargetSpeed > GVL_Plant.fMaxLineSpeed THEN"))
        assertTrue(requireValue(setter.lineIdsXml, "Setter LineIds").contains("Name=\"FB_Conveyor.TargetSpeed.Set\""))

        val isRunning = pou.properties[1]
        assertNotNull(isRunning.getter)
        assertNull(isRunning.setter)

        // Action
        assertEquals(1, pou.actions.size)
        val action = pou.actions.single()
        assertEquals("Act_EmergencyStop", action.name)
        assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000031}", action.id)
        assertTrue(action.implementation.contains("_bFault := TRUE;"))
        assertTrue(requireValue(action.lineIdsXml, "Action LineIds").contains("Name=\"FB_Conveyor.Act_EmergencyStop\""))

        // POU-level LineIds and preserved unknown extra nodes (<Folder>, <ObjectProperties>)
        assertTrue(requireValue(pou.lineIdsXml, "POU LineIds").contains("Name=\"FB_Conveyor\""))
        assertEquals(2, pou.preservedObjectExtraNodes.size)
        assertTrue(pou.preservedObjectExtraNodes[0].contains("<Folder Name=\"Methods\""))
        assertTrue(pou.preservedObjectExtraNodes[1].contains("<ObjectProperties>"))
        assertTrue(pou.preservedObjectExtraNodes[1].contains("<XmlArchive>"))
    }

    @Test
    fun `parses FC_ScaleValue TcPOU fixture as FUNCTION returning LREAL`() {
        val model = TcXmlParser.parseBytes(readFixtureBytes("FC_ScaleValue.TcPOU"), fileName = "FC_ScaleValue.TcPOU")
        val pou = assertInstanceOf(TcPouModel::class.java, model)

        assertEquals("FC_ScaleValue", pou.name)
        assertEquals(TcPouKind.FUNCTION, pou.pouKind)
        assertTrue(pou.declaration.startsWith("FUNCTION FC_ScaleValue : LREAL"))
        assertTrue(pou.implementation.contains("IF ABS(fSpan) < 1.0E-9 THEN"))
        assertTrue(pou.implementation.contains("ELSIF fRatio > 1.0 THEN"))
        assertTrue(requireValue(pou.lineIdsXml, "FC_ScaleValue LineIds").contains("Name=\"FC_ScaleValue\""))
    }

    @Test
    fun `parses DUT fixtures for STRUCT, ENUM, and UNION`() {
        val structDut = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("ST_DriveState.TcDUT"), fileName = "ST_DriveState.TcDUT"),
        )
        assertEquals(TcFileKind.DUT, structDut.kind)
        assertEquals("ST_DriveState", structDut.name)
        assertEquals(TcDutKind.STRUCT, structDut.dutKind)
        assertTrue(structDut.declaration.contains("{attribute 'pack_mode' := '1'}"))
        assertTrue(structDut.declaration.contains("sStatusText : STRING(80);"))

        val enumDut = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("E_MachineMode.TcDUT"), fileName = "E_MachineMode.TcDUT"),
        )
        assertEquals("E_MachineMode", enumDut.name)
        assertEquals(TcDutKind.ENUM, enumDut.dutKind)
        assertTrue(enumDut.declaration.contains("{attribute 'qualified_only'}"))
        assertTrue(enumDut.declaration.contains("{attribute 'strict'}"))
        assertTrue(TcXmlPreservation.isQualifiedOnly(enumDut.declaration))

        val unionDut = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("U_RawBytes.TcDUT"), fileName = "U_RawBytes.TcDUT"),
        )
        assertEquals("U_RawBytes", unionDut.name)
        assertEquals(TcDutKind.UNION, unionDut.dutKind)
        assertTrue(unionDut.declaration.contains("aBytes : ARRAY[0..3] OF BYTE;"))
    }

    @Test
    fun `parses GVL_Plant TcGVL fixture with qualified_only attribute`() {
        val model = TcXmlParser.parseBytes(readFixtureBytes("GVL_Plant.TcGVL"), fileName = "GVL_Plant.TcGVL")
        val gvl = assertInstanceOf(TcGvlModel::class.java, model)

        assertEquals(TcFileKind.GVL, gvl.kind)
        assertEquals("GVL_Plant", gvl.name)
        assertEquals("{1a2b3c4d-7777-4aaa-8bbb-000000000007}", gvl.id)
        assertTrue(gvl.qualifiedOnly)
        assertTrue(gvl.declaration.contains("VAR_GLOBAL"))
        assertTrue(gvl.declaration.contains("fMaxLineSpeed : LREAL := 120.0;"))
    }

    @Test
    fun `detects UTF-8 BOM, CRLF vs LF line endings, and custom XML declaration`(@TempDir tempDir: Path) {
        val crlfXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\r\n" +
            "<TcPlcObject Version=\"1.1.0.1\" ProductVersion=\"3.1.4024.55\">\r\n" +
            "  <GVL Name=\"GVL_Crlf\" Id=\"{aaaa}\">\r\n" +
            "    <Declaration><![CDATA[VAR_GLOBAL\r\n    nVal : INT;\r\nEND_VAR]]></Declaration>\r\n" +
            "  </GVL>\r\n" +
            "</TcPlcObject>\r\n"

        val bomBytes = TcXmlPreservation.encodeUtf8WithBom(crlfXml, includeBom = true)
        assertTrue(TcXmlPreservation.hasUtf8Bom(bomBytes))

        val filePath = tempDir.resolve("GVL_Crlf.TcGVL")
        Files.write(filePath, bomBytes)

        val parsedFromFile = assertInstanceOf(TcGvlModel::class.java, TcXmlParser.parseFile(filePath))
        assertTrue(parsedFromFile.metadata.hasBom)
        assertEquals("\r\n", parsedFromFile.metadata.lineEnding)
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>",
            parsedFromFile.metadata.xmlDeclaration,
        )
        assertEquals("3.1.4024.55", parsedFromFile.metadata.productVersion)
        assertFalse(parsedFromFile.qualifiedOnly)
        assertEquals("VAR_GLOBAL\n    nVal : INT;\nEND_VAR", parsedFromFile.declaration)

        val lfXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<TcPlcObject Version=\"1.1.0.1\" ProductVersion=\"3.1.4026.12\">\n" +
            "  <GVL Name=\"GVL_Lf\" Id=\"{bbbb}\">\n" +
            "    <Declaration><![CDATA[{ATTRIBUTE 'Qualified_Only'}\nVAR_GLOBAL\nEND_VAR]]></Declaration>\n" +
            "  </GVL>\n" +
            "</TcPlcObject>\n"

        val noBomBytes = TcXmlPreservation.encodeUtf8WithBom(lfXml, includeBom = false)
        assertFalse(TcXmlPreservation.hasUtf8Bom(noBomBytes))

        val parsedLf = assertInstanceOf(TcGvlModel::class.java, TcXmlParser.parseBytes(noBomBytes, "GVL_Lf.TcGVL"))
        assertFalse(parsedLf.metadata.hasBom)
        assertEquals("\n", parsedLf.metadata.lineEnding)
        assertEquals("3.1.4026.12", parsedLf.metadata.productVersion)
        assertTrue(parsedLf.qualifiedOnly)

        // Leading UTF-8 BOM character passed directly to parseString
        val parsedStringWithBom = TcXmlParser.parseString("${TcXmlPreservation.UTF8_BOM_CHAR}$lfXml")
        assertTrue(parsedStringWithBom.metadata.hasBom)
    }

    @Test
    fun `routes flat TwinCAT 4024 and 4026 POU-level LineIds to matching members and preserves unknown ones`() {
        val flatLineIdsXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4024.55">
              <POU Name="FB_Flat" Id="{100}" SpecialFunc="None">
                <Declaration><![CDATA[FUNCTION_BLOCK FB_Flat
            VAR
                _nVal : DINT;
            END_VAR]]></Declaration>
                <Implementation>
                  <ST><![CDATA[_nVal := _nVal + 1;]]></ST>
                </Implementation>
                <Method Name="Clear" Id="{101}">
                  <Declaration><![CDATA[METHOD Clear]]></Declaration>
                  <Implementation>
                    <ST><![CDATA[_nVal := 0;]]></ST>
                  </Implementation>
                </Method>
                <Property Name="Value" Id="{102}">
                  <Declaration><![CDATA[PROPERTY Value : DINT]]></Declaration>
                  <Get Name="Get" Id="{103}">
                    <Declaration><![CDATA[VAR
            END_VAR]]></Declaration>
                    <Implementation>
                      <ST><![CDATA[Value := _nVal;]]></ST>
                    </Implementation>
                  </Get>
                  <Set Name="Set" Id="{104}">
                    <Declaration><![CDATA[VAR
            END_VAR]]></Declaration>
                    <Implementation>
                      <ST><![CDATA[_nVal := Value;]]></ST>
                    </Implementation>
                  </Set>
                </Property>
                <Action Name="Act_Zero" Id="{105}">
                  <Implementation>
                    <ST><![CDATA[_nVal := 0;]]></ST>
                  </Implementation>
                </Action>
                <LineIds Name="FB_Flat">
                  <LineId Id="1" Count="0" />
                </LineIds>
                <LineIds Name="FB_Flat.Clear">
                  <LineId Id="2" Count="0" />
                </LineIds>
                <LineIds Name="FB_Flat.Value.Get">
                  <LineId Id="3" Count="0" />
                </LineIds>
                <LineIds Name="FB_Flat.Value.Set">
                  <LineId Id="4" Count="0" />
                </LineIds>
                <LineIds Name="FB_Flat.Act_Zero">
                  <LineId Id="5" Count="0" />
                </LineIds>
                <LineIds Name="FB_Flat.UnmatchedTransition">
                  <LineId Id="6" Count="0" />
                </LineIds>
              </POU>
            </TcPlcObject>
        """.trimIndent()

        val pou = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(flatLineIdsXml))
        assertTrue(requireValue(pou.lineIdsXml).contains("Id=\"1\""))
        assertTrue(requireValue(pou.methods.single().lineIdsXml).contains("Id=\"2\""))
        assertTrue(requireValue(pou.properties.single().getter?.lineIdsXml).contains("Id=\"3\""))
        assertTrue(requireValue(pou.properties.single().setter?.lineIdsXml).contains("Id=\"4\""))
        assertTrue(requireValue(pou.actions.single().lineIdsXml).contains("Id=\"5\""))
        assertEquals(1, pou.preservedObjectExtraNodes.size)
        assertTrue(pou.preservedObjectExtraNodes.single().contains("Name=\"FB_Flat.UnmatchedTransition\""))
    }

    @Test
    fun `handles split CDATA sequences, pretty-printed CDATA padding, and plain escaped XML text`() {
        val originalPayload = "sMarker := 'end]]>token'; // extra ]]]]>"
        val wrapped = TcXmlPreservation.wrapCdata(originalPayload)
        assertEquals(originalPayload, TcXmlPreservation.unwrapCdata(wrapped))
        assertEquals("", TcXmlPreservation.unwrapCdata(TcXmlPreservation.wrapCdata("")))

        val xmlWithSplitCdata = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="PRG_Cdata" Id="{200}" SpecialFunc="None">
                <Declaration>
                  <![CDATA[PROGRAM PRG_Cdata
            VAR
                sMarker : STRING;
            END_VAR]]>
                </Declaration>
                <Implementation>
                  <ST>$wrapped</ST>
                </Implementation>
              </POU>
            </TcPlcObject>
        """.trimIndent()

        val pou = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(xmlWithSplitCdata))
        assertEquals("PROGRAM PRG_Cdata\nVAR\n    sMarker : STRING;\nEND_VAR", pou.declaration)
        assertEquals(originalPayload, pou.implementation)

        val xmlWithoutCdata = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="PRG_Plain" Id="{201}" SpecialFunc="None">
                <Declaration>PROGRAM PRG_Plain</Declaration>
                <Implementation>
                  <ST>bOk := a &lt; b AND c &gt; d;</ST>
                </Implementation>
              </POU>
            </TcPlcObject>
        """.trimIndent()

        val plainPou = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(xmlWithoutCdata))
        assertEquals("bOk := a < b AND c > d;", plainPou.implementation)
    }

    @Test
    fun `preserves unknown extra nodes and attributes across root, DUT, GVL, method, and property`() {
        val dutXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0" CustomRootAttr="keep-root">
              <RootMetaTag Flag="1"><![CDATA[raw <meta>]]></RootMetaTag>
              <DUT Name="T_MyAlias" Id="{300}" CustomDutAttr="keep-dut">
                <Declaration><![CDATA[TYPE T_MyAlias : STRING(80); END_TYPE]]></Declaration>
                <ObjectProperties>
                  <CustomInfo Key="42" />
                </ObjectProperties>
              </DUT>
            </TcPlcObject>
        """.trimIndent()

        val dut = assertInstanceOf(TcDutModel::class.java, TcXmlParser.parseString(dutXml))
        assertEquals(TcDutKind.ALIAS, dut.dutKind)
        assertEquals("keep-root", dut.metadata.rawRootAttributes["CustomRootAttr"])
        assertEquals(1, dut.metadata.preservedExtraNodes.size)
        assertTrue(dut.metadata.preservedExtraNodes.single().contains("<![CDATA[raw <meta>]]>"))
        assertEquals("keep-dut", dut.objectAttributes["CustomDutAttr"])
        assertEquals(1, dut.preservedObjectExtraNodes.size)
        assertTrue(dut.preservedObjectExtraNodes.single().contains("<CustomInfo Key=\"42\" />"))

        val gvlXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <GVL Name="GVL_Meta" Id="{301}" CustomGvlAttr="keep-gvl">
                <Declaration><![CDATA[VAR_GLOBAL
                nCounter : UDINT;
            END_VAR]]></Declaration>
                <ObjectProperties>
                  <GvlExtra Tag="ok" />
                </ObjectProperties>
              </GVL>
            </TcPlcObject>
        """.trimIndent()

        val gvl = assertInstanceOf(TcGvlModel::class.java, TcXmlParser.parseString(gvlXml))
        assertEquals("keep-gvl", gvl.objectAttributes["CustomGvlAttr"])
        assertEquals(1, gvl.preservedObjectExtraNodes.size)
        assertTrue(gvl.preservedObjectExtraNodes.single().contains("<GvlExtra Tag=\"ok\" />"))

        val pouXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="FB_Extra" Id="{302}" SpecialFunc="None">
                <Declaration><![CDATA[FUNCTION_BLOCK FB_Extra]]></Declaration>
                <Method Name="DoIt" Id="{303}" CustomMethodAttr="m1">
                  <Declaration><![CDATA[METHOD DoIt]]></Declaration>
                  <Implementation><ST><![CDATA[]]></ST></Implementation>
                  <MethodExtra Flag="yes" />
                </Method>
                <Property Name="Flag" Id="{304}" CustomPropAttr="p1">
                  <Declaration><![CDATA[PROPERTY Flag : BOOL]]></Declaration>
                  <PropertyExtra Mode="ro" />
                </Property>
              </POU>
            </TcPlcObject>
        """.trimIndent()

        val pou = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(pouXml))
        assertEquals("m1", pou.methods.single().extraAttributes["CustomMethodAttr"])
        assertTrue(pou.methods.single().preservedExtraNodes.single().contains("<MethodExtra Flag=\"yes\" />"))
        assertEquals("p1", pou.properties.single().extraAttributes["CustomPropAttr"])
        assertTrue(pou.properties.single().preservedExtraNodes.single().contains("<PropertyExtra Mode=\"ro\" />"))
    }

    @Test
    fun `classifies POU kinds, DUT kinds, and qualified_only across comments, pragmas, and edge cases`() {
        // POU kinds
        assertEquals(
            TcPouKind.PROGRAM,
            TcXmlPreservation.detectPouKind("// header\n(* nested (* comment *) *)\n{attribute 'hide'}\nprogram main"),
        )
        assertEquals(
            TcPouKind.FUNCTION_BLOCK,
            TcXmlPreservation.detectPouKind("/* c comment */\nFUNCTION_BLOCK ABSTRACT FB_Base"),
        )
        assertEquals(
            TcPouKind.FUNCTION,
            TcXmlPreservation.detectPouKind("FUNCTION PUBLIC FC_Calc : DINT"),
        )
        assertEquals(TcPouKind.UNKNOWN, TcXmlPreservation.detectPouKind("INTERFACE I_Motor"))
        assertEquals(TcPouKind.UNKNOWN, TcXmlPreservation.detectPouKind("   "))

        // DUT kinds
        assertEquals(
            TcDutKind.STRUCT,
            TcXmlPreservation.detectDutKind("TYPE ST_Child EXTENDS BaseLib.ST_Base :\nSTRUCT\n    x : INT;\nEND_STRUCT\nEND_TYPE"),
        )
        assertEquals(
            TcDutKind.ENUM,
            TcXmlPreservation.detectDutKind("{attribute 'strict'}\nTYPE E_State : (Off := 0, On := 1) UINT;\nEND_TYPE"),
        )
        assertEquals(
            TcDutKind.ENUM,
            TcXmlPreservation.detectDutKind("TYPE E_Explicit :\nENUM\n    Idle := 0\nEND_ENUM\nEND_TYPE"),
        )
        assertEquals(
            TcDutKind.UNION,
            TcXmlPreservation.detectDutKind("TYPE U_Word :\nUNION\n    w : WORD;\nEND_UNION\nEND_TYPE"),
        )
        assertEquals(
            TcDutKind.ALIAS,
            TcXmlPreservation.detectDutKind("TYPE T_Label : STRING(80);\nEND_TYPE"),
        )
        assertEquals(
            TcDutKind.ALIAS,
            TcXmlPreservation.detectDutKind("TYPE T_Range : INT(0..100);\nEND_TYPE"),
        )
        assertEquals(
            TcDutKind.ALIAS,
            TcXmlPreservation.detectDutKind("TYPE T_Buf : ARRAY[0..15] OF BYTE;\nEND_TYPE"),
        )
        assertEquals(TcDutKind.UNKNOWN, TcXmlPreservation.detectDutKind("TYPE T_Broken : END_TYPE"))
        assertEquals(TcDutKind.UNKNOWN, TcXmlPreservation.detectDutKind(""))

        // qualified_only detection
        assertTrue(TcXmlPreservation.isQualifiedOnly("{attribute 'qualified_only'}\nVAR_GLOBAL\nEND_VAR"))
        assertTrue(TcXmlPreservation.isQualifiedOnly("{ ATTRIBUTE  'Qualified_Only' }\nVAR_GLOBAL\nEND_VAR"))
        assertFalse(TcXmlPreservation.isQualifiedOnly("// {attribute 'qualified_only'}\nVAR_GLOBAL\nEND_VAR"))
        assertFalse(TcXmlPreservation.isQualifiedOnly("(* {attribute 'qualified_only'} *)\nVAR_GLOBAL\nEND_VAR"))
        assertFalse(
            TcXmlPreservation.isQualifiedOnly(
                "VAR_GLOBAL\n    sInfo : STRING := '{attribute \$'qualified_only\$'}';\nEND_VAR",
            ),
        )
    }

    @Test
    fun `throws TcXmlParseException on invalid, non-TcPlcObject, incomplete, missing-file, or XXE XML`(@TempDir tempDir: Path) {
        // Empty / blank
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString("   \r\n  ", fileName = "Empty.TcPOU")
        }

        // Malformed XML
        val malformed = assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString("<TcPlcObject><POU Name=\"Broken\"></TcPlcObject>", fileName = "Broken.TcPOU")
        }
        assertTrue(requireValue(malformed.message).contains("Broken.TcPOU"))

        // Wrong root tag
        val wrongRoot = assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString("<?xml version=\"1.0\"?><Project><PropertyGroup /></Project>")
        }
        assertTrue(requireValue(wrongRoot.message).contains("TcPlcObject"))

        // Missing POU/DUT/GVL child
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString("<TcPlcObject Version=\"1.1.0.1\" ProductVersion=\"3.1.4026.0\" />")
        }

        // Multiple primary objects
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString(
                "<TcPlcObject><POU Name=\"A\" Id=\"{1}\" /><DUT Name=\"B\" Id=\"{2}\" /></TcPlcObject>",
            )
        }

        // Missing required Name attribute
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString("<TcPlcObject><POU Id=\"{1}\" /></TcPlcObject>")
        }
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString(
                "<TcPlcObject><POU Name=\"FB_X\" Id=\"{1}\"><Method Id=\"{2}\" /></POU></TcPlcObject>",
            )
        }

        // XXE / DOCTYPE injection must be rejected
        val xxeXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <GVL Name="GVL_Xxe" Id="{9}">
                <Declaration>&xxe;</Declaration>
              </GVL>
            </TcPlcObject>
        """.trimIndent()
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseString(xxeXml, fileName = "Xxe.TcGVL")
        }

        // Missing file on disk
        assertThrows(TcXmlParseException::class.java) {
            TcXmlParser.parseFile(tempDir.resolve("DoesNotExist.TcPOU"))
        }
    }
}
