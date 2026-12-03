package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.StLocation
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.TcActionModel
import de.podolak.tools.twincat.st.model.TcDutKind
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMemberKind
import de.podolak.tools.twincat.st.model.TcMemberRef
import de.podolak.tools.twincat.st.model.TcMethodModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouKind
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.TcPropertyAccessorModel
import de.podolak.tools.twincat.st.model.TcPropertyModel
import de.podolak.tools.twincat.st.model.XmlLocation
import de.podolak.tools.twincat.st.model.XmlSectionKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TcRoundTripTest {

    private val guidRegex = Regex("""^\{[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\}$""")

    private fun readFixtureBytes(name: String): ByteArray {
        val resourcePath = "/fixtures/$name"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test fixture resource: $resourcePath")
        return stream.use { it.readAllBytes() }
    }

    private fun requireSuccess(result: StSplitResult): StSplitResult.Success =
        assertInstanceOf(StSplitResult.Success::class.java, result)

    private fun requireError(result: StSplitResult): StSplitResult.StructuralError =
        assertInstanceOf(StSplitResult.StructuralError::class.java, result)

    private fun roundTrip(original: TcObjectModel, fileName: String): Triple<TcObjectModel, String, ByteArray> {
        val projected = TcStProjector.project(original)
        assertFalse(projected.stText.contains('\r'), "Projected ST text must normalize line endings to LF")

        val split = requireSuccess(TcStSplitter.split(projected.stText, original))
        val serializedBytes = TcXmlSerializer.serializeToBytes(split.model)
        val reparsed = TcXmlParser.parseBytes(serializedBytes, fileName = fileName)
        return Triple(reparsed, projected.stText, serializedBytes)
    }

    @Test
    fun `round-trips MAIN TcPOU fixture losslessly through project, split, serialize, and re-parse`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("MAIN.TcPOU"), fileName = "MAIN.TcPOU"),
        )

        val (reparsed, stText, _) = roundTrip(original, "MAIN.TcPOU")
        val reparsedPou = assertInstanceOf(TcPouModel::class.java, reparsed)

        assertEquals(original, reparsedPou)
        assertTrue(stText.startsWith("PROGRAM MAIN\nVAR\n"))
        assertTrue(stText.contains("END_VAR\n\nnCycleCount := nCycleCount + 1;"))
        assertEquals("{1a2b3c4d-1111-4aaa-8bbb-000000000001}", reparsedPou.id)
        assertEquals("3.1.4026.0", reparsedPou.metadata.productVersion)
        assertNotNull(reparsedPou.lineIdsXml)
    }

    @Test
    fun `round-trips FB_Conveyor TcPOU fixture preserving methods, properties, action, order, Folder, and ObjectProperties`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("FB_Conveyor.TcPOU"), fileName = "FB_Conveyor.TcPOU"),
        )

        val (reparsed, stText, _) = roundTrip(original, "FB_Conveyor.TcPOU")
        val reparsedPou = assertInstanceOf(TcPouModel::class.java, reparsed)

        assertEquals(original, reparsedPou)

        // Verify natural flat ST representation with all member blocks
        assertTrue(stText.contains("PROPERTY PUBLIC TargetSpeed : LREAL\nGET\nVAR\nEND_VAR\n\nTargetSpeed := _fTargetSpeed;\nEND_GET"))
        assertTrue(stText.contains("END_SET\nEND_PROPERTY"))
        assertTrue(stText.contains("METHOD PUBLIC Reset : BOOL"))
        assertTrue(stText.contains("ACTION Act_EmergencyStop:\n_bRunning := FALSE;"))
        assertTrue(stText.contains("END_ACTION"))
        assertTrue(stText.contains("PROPERTY PUBLIC IsRunning : BOOL"))

        // Verify preserved GUIDs, memberOrder, FolderPath, LineIds, and unknown nodes
        assertEquals(original.memberOrder, reparsedPou.memberOrder)
        assertEquals("Methods\\", reparsedPou.methods[0].extraAttributes["FolderPath"])
        assertEquals("Methods\\", reparsedPou.methods[1].extraAttributes["FolderPath"])
        assertNotNull(reparsedPou.properties[1].getter)
        assertNull(reparsedPou.properties[1].setter)
        assertEquals(2, reparsedPou.preservedObjectExtraNodes.size)
        assertTrue(reparsedPou.preservedObjectExtraNodes[0].contains("<Folder Name=\"Methods\""))
        assertTrue(reparsedPou.preservedObjectExtraNodes[1].contains("<ObjectProperties>"))
    }

    @Test
    fun `round-trips FC_ScaleValue TcPOU fixture as FUNCTION with exact declaration and implementation`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("FC_ScaleValue.TcPOU"), fileName = "FC_ScaleValue.TcPOU"),
        )

        val (reparsed, _, _) = roundTrip(original, "FC_ScaleValue.TcPOU")
        val reparsedPou = assertInstanceOf(TcPouModel::class.java, reparsed)

        assertEquals(original, reparsedPou)
        assertEquals(TcPouKind.FUNCTION, reparsedPou.pouKind)
        assertEquals("{1a2b3c4d-3333-4aaa-8bbb-000000000003}", reparsedPou.id)
    }

    @Test
    fun `round-trips ST_DriveState TcDUT fixture as STRUCT with pack_mode pragma`() {
        val original = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("ST_DriveState.TcDUT"), fileName = "ST_DriveState.TcDUT"),
        )

        val (reparsed, stText, _) = roundTrip(original, "ST_DriveState.TcDUT")
        val reparsedDut = assertInstanceOf(TcDutModel::class.java, reparsed)

        assertEquals(original, reparsedDut)
        assertEquals(TcDutKind.STRUCT, reparsedDut.dutKind)
        assertEquals(original.declaration, stText)
    }

    @Test
    fun `round-trips E_MachineMode TcDUT fixture as ENUM with qualified_only and strict pragmas`() {
        val original = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("E_MachineMode.TcDUT"), fileName = "E_MachineMode.TcDUT"),
        )

        val (reparsed, stText, _) = roundTrip(original, "E_MachineMode.TcDUT")
        val reparsedDut = assertInstanceOf(TcDutModel::class.java, reparsed)

        assertEquals(original, reparsedDut)
        assertEquals(TcDutKind.ENUM, reparsedDut.dutKind)
        assertTrue(stText.contains("{attribute 'qualified_only'}"))
        assertTrue(stText.contains("{attribute 'strict'}"))
    }

    @Test
    fun `round-trips U_RawBytes TcDUT fixture as UNION`() {
        val original = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("U_RawBytes.TcDUT"), fileName = "U_RawBytes.TcDUT"),
        )

        val (reparsed, _, _) = roundTrip(original, "U_RawBytes.TcDUT")
        val reparsedDut = assertInstanceOf(TcDutModel::class.java, reparsed)

        assertEquals(original, reparsedDut)
        assertEquals(TcDutKind.UNION, reparsedDut.dutKind)
    }

    @Test
    fun `round-trips GVL_Plant TcGVL fixture preserving qualified_only and metadata`() {
        val original = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("GVL_Plant.TcGVL"), fileName = "GVL_Plant.TcGVL"),
        )

        val (reparsed, stText, _) = roundTrip(original, "GVL_Plant.TcGVL")
        val reparsedGvl = assertInstanceOf(TcGvlModel::class.java, reparsed)

        assertEquals(original, reparsedGvl)
        assertTrue(reparsedGvl.qualifiedOnly)
        assertEquals(original.declaration, stText)
    }

    @Test
    fun `preserves UTF-8 BOM, CRLF vs LF line endings, custom XML declaration, and ProductVersion on byte round-trip`() {
        val crlfXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\r\n" +
            "<TcPlcObject Version=\"1.1.0.1\" ProductVersion=\"3.1.4024.55\">\r\n" +
            "  <GVL Name=\"GVL_Crlf\" Id=\"{aaaa1111-2222-3333-4444-555566667777}\">\r\n" +
            "    <Declaration><![CDATA[VAR_GLOBAL\r\n    nVal : INT := 7;\r\nEND_VAR]]></Declaration>\r\n" +
            "  </GVL>\r\n" +
            "</TcPlcObject>"

        val bomInputBytes = TcXmlPreservation.encodeUtf8WithBom(crlfXml, includeBom = true)
        val parsedCrlf = TcXmlParser.parseBytes(bomInputBytes, "GVL_Crlf.TcGVL")
        val (reparsedCrlf, _, serializedCrlfBytes) = roundTrip(parsedCrlf, "GVL_Crlf.TcGVL")

        assertTrue(TcXmlPreservation.hasUtf8Bom(serializedCrlfBytes))
        val (decodedCrlf, _) = TcXmlPreservation.decodeUtf8WithBom(serializedCrlfBytes)
        assertTrue(decodedCrlf.contains("\r\n"))
        assertFalse(decodedCrlf.replace("\r\n", "").contains("\n"), "CRLF XML must not contain bare LF")
        assertEquals(parsedCrlf, reparsedCrlf)
        assertEquals("3.1.4024.55", reparsedCrlf.metadata.productVersion)
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>",
            reparsedCrlf.metadata.xmlDeclaration,
        )

        val lfXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<TcPlcObject Version=\"1.1.0.1\" ProductVersion=\"3.1.4026.12\">\n" +
            "  <GVL Name=\"GVL_Lf\" Id=\"{bbbb1111-2222-3333-4444-555566667777}\">\n" +
            "    <Declaration><![CDATA[{attribute 'qualified_only'}\nVAR_GLOBAL\n    bOk : BOOL;\nEND_VAR]]></Declaration>\n" +
            "  </GVL>\n" +
            "</TcPlcObject>"

        val lfInputBytes = TcXmlPreservation.encodeUtf8WithBom(lfXml, includeBom = false)
        val parsedLf = TcXmlParser.parseBytes(lfInputBytes, "GVL_Lf.TcGVL")
        val (reparsedLf, _, serializedLfBytes) = roundTrip(parsedLf, "GVL_Lf.TcGVL")

        assertFalse(TcXmlPreservation.hasUtf8Bom(serializedLfBytes))
        val serializedLfText = String(serializedLfBytes, Charsets.UTF_8)
        assertFalse(serializedLfText.contains("\r"), "LF XML must not contain CR")
        assertEquals("\n", reparsedLf.metadata.lineEnding)
        assertEquals("3.1.4026.12", reparsedLf.metadata.productVersion)
        assertEquals(parsedLf, reparsedLf)
    }

    @Test
    fun `preserves unknown XML nodes and custom attributes across root, POU, DUT, GVL, method, and property`() {
        val customPouXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0" CustomRootAttr="keep-root">
              <POU Name="FB_Custom" Id="{30000000-0000-0000-0000-000000000001}" SpecialFunc="None" CustomPouAttr="pou-val">
                <Declaration><![CDATA[FUNCTION_BLOCK FB_Custom
            VAR
                _x : INT;
            END_VAR]]></Declaration>
                <Implementation>
                  <ST><![CDATA[_x := _x + 1;]]></ST>
                </Implementation>
                <CustomPouExtension Tag="hello" />
                <Method Name="Step" Id="{30000000-0000-0000-0000-000000000002}" CustomMethodAttr="m-val">
                  <Declaration><![CDATA[METHOD Step]]></Declaration>
                  <Implementation>
                    <ST><![CDATA[_x := _x + 2;]]></ST>
                  </Implementation>
                  <MethodExtra Info="keep-method-node" />
                </Method>
                <Property Name="Value" Id="{30000000-0000-0000-0000-000000000003}" CustomPropAttr="p-val">
                  <Declaration><![CDATA[PROPERTY Value : INT]]></Declaration>
                  <Get Name="Get" Id="{30000000-0000-0000-0000-000000000004}" CustomGetAttr="g-val">
                    <Declaration><![CDATA[VAR
            END_VAR]]></Declaration>
                    <Implementation>
                      <ST><![CDATA[Value := _x;]]></ST>
                    </Implementation>
                  </Get>
                  <PropertyExtra Info="keep-prop-node" />
                </Property>
              </POU>
              <RootMetaTag Flag="1"><![CDATA[raw <meta>]]></RootMetaTag>
            </TcPlcObject>
        """.trimIndent()

        val original = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(customPouXml))
        val (reparsed, _, _) = roundTrip(original, "FB_Custom.TcPOU")
        val reparsedPou = assertInstanceOf(TcPouModel::class.java, reparsed)

        assertEquals(original, reparsedPou)
        assertEquals("keep-root", reparsedPou.metadata.rawRootAttributes["CustomRootAttr"])
        assertTrue(reparsedPou.metadata.preservedExtraNodes.single().contains("<![CDATA[raw <meta>]]>"))
        assertEquals("pou-val", reparsedPou.objectAttributes["CustomPouAttr"])
        assertTrue(reparsedPou.preservedObjectExtraNodes.single().contains("<CustomPouExtension Tag=\"hello\" />"))
        assertEquals("m-val", reparsedPou.methods.single().extraAttributes["CustomMethodAttr"])
        assertTrue(reparsedPou.methods.single().preservedExtraNodes.single().contains("keep-method-node"))
        assertEquals("p-val", reparsedPou.properties.single().extraAttributes["CustomPropAttr"])
        assertEquals("g-val", reparsedPou.properties.single().getter?.extraAttributes?.get("CustomGetAttr"))
        assertTrue(reparsedPou.properties.single().preservedExtraNodes.single().contains("keep-prop-node"))

        val customDutXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <DUT Name="T_Custom" Id="{30000000-0000-0000-0000-000000000010}" CustomDutAttr="dut-val">
                <Declaration><![CDATA[TYPE T_Custom : STRING(40); END_TYPE]]></Declaration>
                <ObjectProperties>
                  <DutExtra Key="1" />
                </ObjectProperties>
              </DUT>
            </TcPlcObject>
        """.trimIndent()
        val dutOriginal = assertInstanceOf(TcDutModel::class.java, TcXmlParser.parseString(customDutXml))
        val (dutReparsed, _, _) = roundTrip(dutOriginal, "T_Custom.TcDUT")
        assertEquals(dutOriginal, dutReparsed)
        assertEquals("dut-val", dutReparsed.objectAttributes["CustomDutAttr"])
        assertTrue(dutReparsed.preservedObjectExtraNodes.single().contains("<DutExtra Key=\"1\" />"))

        val customGvlXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <GVL Name="GVL_Custom" Id="{30000000-0000-0000-0000-000000000011}" CustomGvlAttr="gvl-val">
                <Declaration><![CDATA[VAR_GLOBAL
                nVal : INT;
            END_VAR]]></Declaration>
                <ObjectProperties>
                  <GvlExtra Key="2" />
                </ObjectProperties>
              </GVL>
            </TcPlcObject>
        """.trimIndent()
        val gvlOriginal = assertInstanceOf(TcGvlModel::class.java, TcXmlParser.parseString(customGvlXml))
        val (gvlReparsed, _, _) = roundTrip(gvlOriginal, "GVL_Custom.TcGVL")
        assertEquals(gvlOriginal, gvlReparsed)
        assertEquals("gvl-val", gvlReparsed.objectAttributes["CustomGvlAttr"])
        assertTrue(gvlReparsed.preservedObjectExtraNodes.single().contains("<GvlExtra Key=\"2\" />"))
    }

    @Test
    fun `edits declaration by adding a variable while preserving POU GUID, LineIds, and implementation`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("MAIN.TcPOU"), fileName = "MAIN.TcPOU"),
        )
        val projected = TcStProjector.project(original)

        val editedSt = projected.stText.replace(
            "    bInitLogged : BOOL;\nEND_VAR",
            "    bInitLogged : BOOL;\n    nErrorCount : UDINT := 0;\nEND_VAR",
        )

        val split = requireSuccess(TcStSplitter.split(editedSt, original))
        val serialized = TcXmlSerializer.serializeToBytes(split.model)
        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseBytes(serialized, "MAIN.TcPOU"))

        assertEquals(original.id, reparsed.id)
        assertEquals(original.lineIdsXml, reparsed.lineIdsXml)
        assertEquals(original.implementation, reparsed.implementation)
        assertTrue(reparsed.declaration.contains("nErrorCount : UDINT := 0;"))
        assertEquals(11, reparsed.declaration.split('\n').size)
    }

    @Test
    fun `edits POU implementation body by adding statements and updates source map accurately`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("MAIN.TcPOU"), fileName = "MAIN.TcPOU"),
        )
        val projected = TcStProjector.project(original)

        val editedSt = projected.stText + "\n\n// Added diagnostic\nuRaw.nDword := nCycleCount;"
        val split = requireSuccess(TcStSplitter.split(editedSt, original))
        val updatedPou = assertInstanceOf(TcPouModel::class.java, split.model)

        assertEquals(original.declaration, updatedPou.declaration)
        assertTrue(updatedPou.implementation.endsWith("uRaw.nDword := nCycleCount;"))

        val totalLines = editedSt.split('\n').size
        val lastLineLoc = split.sourceMap.toXmlLocation(totalLines)
        assertNotNull(lastLineLoc)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, lastLineLoc?.section)
        assertEquals(updatedPou.implementation.split('\n').size, lastLineLoc?.localLine)

        val serialized = TcXmlSerializer.serializeToString(updatedPou)
        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(serialized))
        assertEquals(updatedPou.implementation, reparsed.implementation)
    }

    @Test
    fun `adds a new method to FB_Conveyor assigning a fresh GUID while keeping existing member GUIDs stable`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("FB_Conveyor.TcPOU"), fileName = "FB_Conveyor.TcPOU"),
        )
        val projected = TcStProjector.project(original)

        val newMethodBlock = """
            METHOD PUBLIC Stop : BOOL
            VAR_INPUT
                bImmediate : BOOL;
            END_VAR

            IF bImmediate THEN
                _fTargetSpeed := 0.0;
            END_IF
            _bRunning := FALSE;
            Stop := TRUE;
            END_METHOD
        """.trimIndent()

        val editedSt = "${projected.stText}\n\n$newMethodBlock"
        val split = requireSuccess(TcStSplitter.split(editedSt, original))
        val serialized = TcXmlSerializer.serializeToBytes(split.model)
        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseBytes(serialized, "FB_Conveyor.TcPOU"))

        assertEquals(original.id, reparsed.id)
        assertEquals(listOf("Reset", "Start", "Stop"), reparsed.methods.map { it.name })

        // Existing GUIDs and FolderPath remain untouched
        assertEquals(original.methods[0].id, reparsed.methods[0].id)
        assertEquals(original.methods[0].extraAttributes["FolderPath"], reparsed.methods[0].extraAttributes["FolderPath"])
        assertEquals(original.methods[1].id, reparsed.methods[1].id)
        assertEquals(original.properties[0].id, reparsed.properties[0].id)
        assertEquals(original.properties[0].getter?.id, reparsed.properties[0].getter?.id)
        assertEquals(original.properties[0].setter?.id, reparsed.properties[0].setter?.id)
        assertEquals(original.properties[1].id, reparsed.properties[1].id)
        assertEquals(original.actions[0].id, reparsed.actions[0].id)

        // Newly added method receives a valid unique GUID
        val stopMethod = reparsed.methods[2]
        assertTrue(guidRegex.matches(stopMethod.id), "Expected TwinCAT GUID format, got: ${stopMethod.id}")
        assertNotEquals(original.methods[0].id, stopMethod.id)
        assertNotEquals(original.methods[1].id, stopMethod.id)
        assertEquals(TcMemberRef(TcMemberKind.METHOD, "Stop"), reparsed.memberOrder.last())
        assertTrue(stopMethod.declaration.contains("bImmediate : BOOL;"))
        assertTrue(stopMethod.implementation.contains("_bRunning := FALSE;"))
    }

    @Test
    fun `adds a new property with getter and setter and a new action while preserving existing members`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("FB_Conveyor.TcPOU"), fileName = "FB_Conveyor.TcPOU"),
        )
        val projected = TcStProjector.project(original)

        val additions = """
            PROPERTY PUBLIC MaxTorque : LREAL
            GET
            VAR
            END_VAR

            MaxTorque := 42.0;
            END_GET
            SET
            VAR
                fLim : LREAL;
            END_VAR

            fLim := MaxTorque;
            END_SET
            END_PROPERTY

            ACTION Act_ResetStats:
            _fActualSpeed := 0.0;
            END_ACTION
        """.trimIndent()

        val editedSt = "${projected.stText}\n\n$additions"
        val split = requireSuccess(TcStSplitter.split(editedSt, original))
        val reparsed = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseString(TcXmlSerializer.serializeToString(split.model)),
        )

        assertEquals(3, reparsed.properties.size)
        val newProp = reparsed.properties[2]
        assertEquals("MaxTorque", newProp.name)
        assertTrue(guidRegex.matches(newProp.id))
        assertTrue(guidRegex.matches(requireNotNull(newProp.getter?.id)))
        assertTrue(guidRegex.matches(requireNotNull(newProp.setter?.id)))
        assertEquals("MaxTorque := 42.0;", newProp.getter?.implementation)
        assertEquals("fLim := MaxTorque;", newProp.setter?.implementation)

        assertEquals(2, reparsed.actions.size)
        val newAction = reparsed.actions[1]
        assertEquals("Act_ResetStats", newAction.name)
        assertTrue(guidRegex.matches(newAction.id))
        assertEquals("_fActualSpeed := 0.0;", newAction.implementation)
    }

    @Test
    fun `toggles qualified_only attribute on GVL_Plant during edit round-trip`() {
        val original = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("GVL_Plant.TcGVL"), fileName = "GVL_Plant.TcGVL"),
        )
        assertTrue(original.qualifiedOnly)

        // Remove {attribute 'qualified_only'}
        val withoutPragma = TcStProjector.project(original).stText
            .replace("{attribute 'qualified_only'}\n", "")
        val splitRemoved = requireSuccess(TcStSplitter.split(withoutPragma, original))
        val reparsedRemoved = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseString(TcXmlSerializer.serializeToString(splitRemoved.model)),
        )
        assertFalse(reparsedRemoved.qualifiedOnly)
        assertEquals(original.id, reparsedRemoved.id)

        // Add {attribute 'qualified_only'} back
        val reAdded = "{attribute 'qualified_only'}\n${TcStProjector.project(reparsedRemoved).stText}"
        val splitReAdded = requireSuccess(TcStSplitter.split(reAdded, reparsedRemoved))
        val reparsedReAdded = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseString(TcXmlSerializer.serializeToString(splitReAdded.model)),
        )
        assertTrue(reparsedReAdded.qualifiedOnly)
        assertEquals(original.id, reparsedReAdded.id)
    }

    @Test
    fun `updates DUT name and kind when edited from STRUCT to ALIAS`() {
        val original = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("ST_DriveState.TcDUT"), fileName = "ST_DriveState.TcDUT"),
        )

        val editedSt = "TYPE T_DriveLabel : STRING(120);\nEND_TYPE"
        val split = requireSuccess(TcStSplitter.split(editedSt, original))
        val serialized = TcXmlSerializer.serializeToString(split.model)
        val reparsed = assertInstanceOf(TcDutModel::class.java, TcXmlParser.parseString(serialized))

        assertEquals("T_DriveLabel", reparsed.name)
        assertEquals("T_DriveLabel", reparsed.objectAttributes["Name"])
        assertEquals(original.id, reparsed.id)
        assertEquals(TcDutKind.ALIAS, reparsed.dutKind)
        assertEquals(editedSt, reparsed.declaration)
    }

    @Test
    fun `handles POU without any VAR block across projection, splitting, and serialization`() {
        val original = TcPouModel(
            name = "FC_ConstantPi",
            id = "{40000000-0000-0000-0000-000000000001}",
            pouKind = TcPouKind.FUNCTION,
            declaration = "FUNCTION FC_ConstantPi : LREAL",
            implementation = "FC_ConstantPi := 3.14159265358979;",
        )

        val projected = TcStProjector.project(original)
        assertEquals("FUNCTION FC_ConstantPi : LREAL\n\nFC_ConstantPi := 3.14159265358979;", projected.stText)

        val split = requireSuccess(TcStSplitter.split(projected.stText, original))
        val reparsed = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseString(TcXmlSerializer.serializeToString(split.model)),
        )

        assertEquals(original.declaration, reparsed.declaration)
        assertEquals(original.implementation, reparsed.implementation)
        assertEquals(TcPouKind.FUNCTION, reparsed.pouKind)

        // Also test without blank line between header and body
        val compactSplit = requireSuccess(
            TcStSplitter.split("FUNCTION FC_ConstantPi : LREAL\nFC_ConstantPi := 3.14;", original),
        )
        val compactPou = assertInstanceOf(TcPouModel::class.java, compactSplit.model)
        assertEquals("FUNCTION FC_ConstantPi : LREAL", compactPou.declaration)
        assertEquals("FC_ConstantPi := 3.14;", compactPou.implementation)
    }

    @Test
    fun `handles POU with empty implementation and methods without spurious blank lines`() {
        val original = TcPouModel(
            name = "FB_EmptyBody",
            id = "{50000000-0000-0000-0000-000000000001}",
            pouKind = TcPouKind.FUNCTION_BLOCK,
            declaration = "FUNCTION_BLOCK FB_EmptyBody\nVAR\n    _nCount : DINT;\nEND_VAR",
            implementation = "",
            methods = listOf(
                TcMethodModel(
                    name = "Inc",
                    id = "{50000000-0000-0000-0000-000000000002}",
                    declaration = "METHOD PUBLIC Inc",
                    implementation = "_nCount := _nCount + 1;",
                ),
                TcMethodModel(
                    name = "NoOp",
                    id = "{50000000-0000-0000-0000-000000000003}",
                    declaration = "METHOD PUBLIC NoOp",
                    implementation = "",
                ),
            ),
            memberOrder = listOf(
                TcMemberRef(TcMemberKind.METHOD, "Inc"),
                TcMemberRef(TcMemberKind.METHOD, "NoOp"),
            ),
        )

        val projected = TcStProjector.project(original)
        assertNull(projected.sourceMap.findSegment(XmlSectionKind.POU_IMPLEMENTATION))
        assertNull(projected.sourceMap.findSegment(XmlSectionKind.METHOD_IMPLEMENTATION, "NoOp"))
        assertTrue(projected.stText.contains("END_VAR\n\nMETHOD PUBLIC Inc"))
        assertTrue(projected.stText.endsWith("METHOD PUBLIC NoOp\nEND_METHOD"))

        val split = requireSuccess(TcStSplitter.split(projected.stText, original))
        val reparsed = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseString(TcXmlSerializer.serializeToString(split.model)),
        )

        assertEquals("", reparsed.implementation)
        assertEquals(original.declaration, reparsed.declaration)
        assertEquals("_nCount := _nCount + 1;", reparsed.methods[0].implementation)
        assertEquals("", reparsed.methods[1].implementation)
    }

    @Test
    fun `ignores END_VAR, METHOD, PROPERTY, and ACTION keywords inside strings and nested comments`() {
        val original = TcPouModel(
            name = "PRG_Trivia",
            id = "{60000000-0000-0000-0000-000000000001}",
            pouKind = TcPouKind.PROGRAM,
            declaration = """
                PROGRAM PRG_Trivia
                VAR
                    sSingle : STRING := 'END_VAR METHOD Fake END_METHOD ${'$'}'still string${'$'}'';
                    wsDouble : WSTRING := "END_VAR PROPERTY Fake : INT";
                    // END_VAR inside single-line comment
                    /* METHOD Fake2 VAR inside C comment */
                    (* outer (* END_VAR METHOD Fake3 ACTION Fake: *) still comment *)
                    nCounter : INT := 0;
                END_VAR
            """.trimIndent(),
            implementation = """
                sSingle := 'METHOD NotAMethod END_METHOD';
                // PROPERTY NotAProp : BOOL
                (* nested (* ACTION NotAnAction: END_ACTION *) *)
                /* END_VAR */
                nCounter := nCounter + 1;
            """.trimIndent(),
        )

        val projected = TcStProjector.project(original)
        val split = requireSuccess(TcStSplitter.split(projected.stText, original))
        val splitPou = assertInstanceOf(TcPouModel::class.java, split.model)

        assertEquals(original.declaration, splitPou.declaration)
        assertEquals(original.implementation, splitPou.implementation)
        assertTrue(splitPou.methods.isEmpty())
        assertTrue(splitPou.properties.isEmpty())
        assertTrue(splitPou.actions.isEmpty())

        val reparsed = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseString(TcXmlSerializer.serializeToString(splitPou)),
        )
        assertEquals(original.declaration, reparsed.declaration)
        assertEquals(original.implementation, reparsed.implementation)
    }

    @Test
    fun `round-trips literal CDATA closing sequences in ST strings and comments safely`() {
        val original = TcPouModel(
            name = "PRG_Cdata",
            id = "{70000000-0000-0000-0000-000000000001}",
            pouKind = TcPouKind.PROGRAM,
            declaration = "PROGRAM PRG_Cdata\nVAR\n    sMarker : STRING := 'a]]>b'; // ]]]]>\nEND_VAR",
            implementation = "sMarker := 'end]]>token'; // extra ]]]]>",
        )

        val projected = TcStProjector.project(original)
        val split = requireSuccess(TcStSplitter.split(projected.stText, original))
        val xml = TcXmlSerializer.serializeToString(split.model)

        assertTrue(xml.contains("]]]]><![CDATA[>"), "Serializer must split literal ']]>' inside CDATA")

        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(xml))
        assertEquals(original.declaration, reparsed.declaration)
        assertEquals(original.implementation, reparsed.implementation)
    }

    @Test
    fun `maps lines bidirectionally via StXmlSourceMap across declaration, implementation, method, property, and action`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("FB_Conveyor.TcPOU"), fileName = "FB_Conveyor.TcPOU"),
        )
        val projected = TcStProjector.project(original)
        val lines = projected.stText.split('\n')
        val map = projected.sourceMap

        // POU_DECLARATION (lines 1..15)
        assertEquals(
            XmlLocation(XmlSectionKind.POU_DECLARATION, null, localLine = 1, column = 5),
            map.toXmlLocation(stLine = 1, column = 5),
        )
        assertEquals("{attribute 'enable_dynamic_creation'}", lines[0])
        assertEquals(
            StLocation(line = 15, column = 1),
            map.toStLocation(XmlSectionKind.POU_DECLARATION, localLine = 15),
        )
        assertEquals("END_VAR", lines[14])

        // Blank separator line 16 is not mapped to any XML section
        assertNull(map.toXmlLocation(16))

        // POU_IMPLEMENTATION (lines 17..31)
        assertEquals(
            XmlLocation(XmlSectionKind.POU_IMPLEMENTATION, null, localLine = 1, column = 1),
            map.toXmlLocation(17),
        )
        assertEquals("IF bResetError THEN", lines[16])
        assertEquals(
            StLocation(line = 31, column = 3),
            map.toStLocation(XmlSectionKind.POU_IMPLEMENTATION, localLine = 15, column = 3),
        )
        assertEquals("DriveState.fActualVelocity := _fActualSpeed;", lines[30])

        // PROPERTY TargetSpeed (decl 33, GET decl 35..36, GET impl 38, SET decl 41..43, SET impl 45..52)
        assertEquals(
            XmlLocation(XmlSectionKind.PROPERTY_DECLARATION, "TargetSpeed", localLine = 1),
            map.toXmlLocation(33),
        )
        assertNull(map.toXmlLocation(34)) // synthetic "GET"
        assertEquals(
            XmlLocation(XmlSectionKind.PROPERTY_GET_DECLARATION, "TargetSpeed", localLine = 1),
            map.toXmlLocation(35),
        )
        assertEquals(
            XmlLocation(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, "TargetSpeed", localLine = 1),
            map.toXmlLocation(38),
        )
        assertEquals("TargetSpeed := _fTargetSpeed;", lines[37])
        assertEquals(
            StLocation(line = 42, column = 1),
            map.toStLocation(XmlSectionKind.PROPERTY_SET_DECLARATION, localLine = 2, memberName = "targetspeed"),
        )
        assertEquals("    fClamped : LREAL;", lines[41])
        assertEquals(
            StLocation(line = 52, column = 1),
            map.toStLocation(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, localLine = 8, memberName = "TargetSpeed"),
        )
        assertEquals("_fTargetSpeed := fClamped;", lines[51])
        assertNull(map.toXmlLocation(54)) // synthetic "END_PROPERTY"

        // METHOD Reset (decl 56..59, impl 61..65)
        assertEquals(
            XmlLocation(XmlSectionKind.METHOD_DECLARATION, "Reset", localLine = 1),
            map.toXmlLocation(56),
        )
        assertEquals("METHOD PUBLIC Reset : BOOL", lines[55])
        assertEquals(
            StLocation(line = 65, column = 1),
            map.toStLocation(XmlSectionKind.METHOD_IMPLEMENTATION, localLine = 5, memberName = "RESET"),
        )
        assertEquals("Reset := TRUE;", lines[64])

        // ACTION Act_EmergencyStop (header 68, impl 69..72, END_ACTION 73)
        assertNull(map.toXmlLocation(68))
        assertEquals(
            XmlLocation(XmlSectionKind.ACTION_IMPLEMENTATION, "Act_EmergencyStop", localLine = 2),
            map.toXmlLocation(70),
        )
        assertEquals("_bFault := TRUE;", lines[69])
        assertEquals(
            StLocation(line = 72, column = 1),
            map.toStLocation(XmlSectionKind.ACTION_IMPLEMENTATION, localLine = 4, memberName = "Act_EmergencyStop"),
        )
        assertEquals("_fActualSpeed := 0.0;", lines[71])
        assertNull(map.toXmlLocation(73))

        // Read-only PROPERTY IsRunning (decl 90, GET impl 95)
        assertEquals(
            StLocation(line = 95, column = 1),
            map.toStLocation(XmlSectionKind.PROPERTY_GET_IMPLEMENTATION, localLine = 1, memberName = "IsRunning"),
        )
        assertEquals("IsRunning := _bRunning;", lines[94])
        assertNull(map.toStLocation(XmlSectionKind.PROPERTY_SET_IMPLEMENTATION, localLine = 1, memberName = "IsRunning"))
    }

    @Test
    fun `produces identical StXmlSourceMap from TcStProjector and TcStSplitter on FB_Conveyor`() {
        val original = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("FB_Conveyor.TcPOU"), fileName = "FB_Conveyor.TcPOU"),
        )
        val projected = TcStProjector.project(original)
        val split = requireSuccess(TcStSplitter.split(projected.stText, original))

        assertEquals(projected.sourceMap, split.sourceMap)
    }

    @Test
    fun `returns StructuralError with line number on unclosed VAR block in POU, method, and GVL`() {
        val main = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("MAIN.TcPOU"), fileName = "MAIN.TcPOU"),
        )
        val openPouVar = """
            PROGRAM MAIN
            VAR
                x : INT;

            x := 1;
        """.trimIndent()
        val pouErr = requireError(TcStSplitter.split(openPouVar, main))
        assertEquals(2, pouErr.stLine)
        assertTrue(pouErr.message.contains("END_VAR"))

        val openMethodVar = """
            PROGRAM MAIN
            VAR
                x : INT;
            END_VAR

            METHOD BadMethod
            VAR_INPUT
                a : BOOL;
            END_METHOD
        """.trimIndent()
        val methodVarErr = requireError(TcStSplitter.split(openMethodVar, main))
        assertEquals(7, methodVarErr.stLine)
        assertTrue(methodVarErr.message.contains("END_VAR"))

        val gvl = assertInstanceOf(
            TcGvlModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("GVL_Plant.TcGVL"), fileName = "GVL_Plant.TcGVL"),
        )
        val openGvlVar = """
            {attribute 'qualified_only'}
            VAR_GLOBAL
                bFlag : BOOL;
        """.trimIndent()
        val gvlErr = requireError(TcStSplitter.split(openGvlVar, gvl))
        assertEquals(2, gvlErr.stLine)
        assertTrue(gvlErr.message.contains("END_VAR"))
    }

    @Test
    fun `returns StructuralError with line number on unclosed METHOD, PROPERTY, GET, SET, and ACTION blocks`() {
        val pou = assertInstanceOf(
            TcPouModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("MAIN.TcPOU"), fileName = "MAIN.TcPOU"),
        )

        val openMethod = """
            PROGRAM MAIN
            VAR
                x : INT;
            END_VAR

            METHOD PUBLIC Unclosed : BOOL
            Unclosed := TRUE;
        """.trimIndent()
        val methodErr = requireError(TcStSplitter.split(openMethod, pou))
        assertEquals(6, methodErr.stLine)
        assertTrue(methodErr.message.contains("END_METHOD"))

        val openProperty = """
            PROGRAM MAIN
            VAR
            END_VAR

            PROPERTY PUBLIC Speed : LREAL
            GET
            Speed := 1.0;
            END_GET
        """.trimIndent()
        val propErr = requireError(TcStSplitter.split(openProperty, pou))
        assertEquals(5, propErr.stLine)
        assertTrue(propErr.message.contains("END_PROPERTY"))

        val openGet = """
            PROGRAM MAIN
            VAR
            END_VAR

            PROPERTY PUBLIC Speed : LREAL
            GET
            Speed := 1.0;
            END_PROPERTY
        """.trimIndent()
        val getErr = requireError(TcStSplitter.split(openGet, pou))
        assertEquals(6, getErr.stLine)
        assertTrue(getErr.message.contains("END_GET"))

        val openSet = """
            PROGRAM MAIN
            VAR
            END_VAR

            PROPERTY PUBLIC Speed : LREAL
            SET
            _fSpeed := Speed;
            END_PROPERTY
        """.trimIndent()
        val setErr = requireError(TcStSplitter.split(openSet, pou))
        assertEquals(6, setErr.stLine)
        assertTrue(setErr.message.contains("END_SET"))

        val openAction = """
            PROGRAM MAIN
            VAR
            END_VAR

            ACTION Act_Unclosed:
            x := 0;
        """.trimIndent()
        val actionErr = requireError(TcStSplitter.split(openAction, pou))
        assertEquals(5, actionErr.stLine)
        assertTrue(actionErr.message.contains("END_ACTION"))
    }

    @Test
    fun `returns StructuralError with line number on unclosed TYPE, STRUCT, or UNION block in DUT`() {
        val dut = assertInstanceOf(
            TcDutModel::class.java,
            TcXmlParser.parseBytes(readFixtureBytes("ST_DriveState.TcDUT"), fileName = "ST_DriveState.TcDUT"),
        )

        val openType = """
            {attribute 'pack_mode' := '1'}
            TYPE ST_Broken :
            STRUCT
                bEnabled : BOOL;
            END_STRUCT
        """.trimIndent()
        val typeErr = requireError(TcStSplitter.split(openType, dut))
        assertEquals(2, typeErr.stLine)
        assertTrue(typeErr.message.contains("END_TYPE"))

        val openStruct = """
            TYPE ST_BrokenStruct :
            STRUCT
                bEnabled : BOOL;
            END_TYPE
        """.trimIndent()
        val structErr = requireError(TcStSplitter.split(openStruct, dut))
        assertEquals(2, structErr.stLine)
        assertTrue(structErr.message.contains("END_STRUCT"))

        val openUnion = """
            TYPE U_BrokenUnion :
            UNION
                nWord : WORD;
            END_TYPE
        """.trimIndent()
        val unionErr = requireError(TcStSplitter.split(openUnion, dut))
        assertEquals(2, unionErr.stLine)
        assertTrue(unionErr.message.contains("END_UNION"))

        val emptyErr = requireError(TcStSplitter.split("   \n  ", dut))
        assertEquals(1, emptyErr.stLine)
    }

    @Test
    fun `projects and serializes members omitted from memberOrder and preserves leading pragmas on members`() {
        val original = TcPouModel(
            name = "FB_Unordered",
            id = "{80000000-0000-0000-0000-000000000001}",
            pouKind = TcPouKind.FUNCTION_BLOCK,
            declaration = "FUNCTION_BLOCK FB_Unordered\nVAR\n    _nVal : INT;\nEND_VAR",
            implementation = "_nVal := _nVal + 1;",
            methods = listOf(
                TcMethodModel(
                    name = "RpcPing",
                    id = "{80000000-0000-0000-0000-000000000002}",
                    declaration = "{attribute 'TcRpcEnable'}\nMETHOD PUBLIC RpcPing : BOOL",
                    implementation = "RpcPing := TRUE;",
                ),
            ),
            properties = listOf(
                TcPropertyModel(
                    name = "Val",
                    id = "{80000000-0000-0000-0000-000000000003}",
                    declaration = "{attribute 'monitoring' := 'call'}\nPROPERTY PUBLIC Val : INT",
                    getter = TcPropertyAccessorModel(
                        declaration = "",
                        implementation = "Val := _nVal;",
                        id = "{80000000-0000-0000-0000-000000000004}",
                        extraAttributes = mapOf("Name" to "Get"),
                    ),
                ),
            ),
            actions = listOf(
                TcActionModel(
                    name = "Act_Clear",
                    id = "{80000000-0000-0000-0000-000000000005}",
                    implementation = "_nVal := 0;",
                ),
            ),
            memberOrder = emptyList(), // deliberately empty to verify fallback ordering
        )

        val projected = TcStProjector.project(original)
        assertTrue(projected.stText.contains("{attribute 'TcRpcEnable'}\nMETHOD PUBLIC RpcPing : BOOL"))
        assertTrue(projected.stText.contains("{attribute 'monitoring' := 'call'}\nPROPERTY PUBLIC Val : INT"))
        assertTrue(projected.stText.contains("ACTION Act_Clear:\n_nVal := 0;\nEND_ACTION"))

        val split = requireSuccess(TcStSplitter.split(projected.stText, original))
        val serialized = TcXmlSerializer.serializeToString(split.model)
        val reparsed = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseString(serialized))

        assertEquals("_nVal := _nVal + 1;", reparsed.implementation)
        assertEquals("{attribute 'TcRpcEnable'}\nMETHOD PUBLIC RpcPing : BOOL", reparsed.methods.single().declaration)
        assertEquals("RpcPing := TRUE;", reparsed.methods.single().implementation)
        assertEquals(
            "{attribute 'monitoring' := 'call'}\nPROPERTY PUBLIC Val : INT",
            reparsed.properties.single().declaration,
        )
        assertEquals("", reparsed.properties.single().getter?.declaration)
        assertEquals("Val := _nVal;", reparsed.properties.single().getter?.implementation)
        assertEquals("_nVal := 0;", reparsed.actions.single().implementation)
        assertEquals(
            listOf(
                TcMemberRef(TcMemberKind.METHOD, "RpcPing"),
                TcMemberRef(TcMemberKind.PROPERTY, "Val"),
                TcMemberRef(TcMemberKind.ACTION, "Act_Clear"),
            ),
            reparsed.memberOrder,
        )
    }
}
