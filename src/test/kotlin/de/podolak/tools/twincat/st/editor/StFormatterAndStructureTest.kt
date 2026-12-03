package de.podolak.tools.twincat.st.editor

import com.intellij.application.options.CodeStyle
import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.formatting.Block
import com.intellij.formatting.FormatTextRanges
import com.intellij.formatting.FormatterEx
import com.intellij.formatting.FormattingContext
import com.intellij.formatting.Indent
import com.intellij.icons.AllIcons
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.SortableTreeElement
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.LanguageCodeStyleSettingsProvider
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StTypes
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StFormatterAndStructureTest {

    private var lightFixture: CodeInsightTestFixture? = null

    private val fixture: CodeInsightTestFixture
        get() = checkNotNull(lightFixture) { "CodeInsightTestFixture has not been initialized" }

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StFormatterAndStructureTest",
        )
        val created = factory.createCodeInsightFixture(builder.fixture)
        created.setUp()
        lightFixture = created
    }

    @AfterAll
    fun tearDownFixture() {
        lightFixture?.tearDown()
        lightFixture = null
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun <T> runOnEdt(block: () -> T): T =
        EdtTestUtil.runInEdtAndGet(ThrowableComputable<T, RuntimeException> { block() })

    private fun runOnEdtVoid(block: () -> Unit) {
        EdtTestUtil.runInEdtAndWait(ThrowableRunnable<RuntimeException> { block() })
    }

    private fun loadProjectedFixture(fileName: String): String {
        val bytes = javaClass.getResourceAsStream("/fixtures/$fileName")?.use { it.readAllBytes() }
            ?: error("Missing test fixture resource: /fixtures/$fileName")
        val model = TcXmlParser.parseBytes(bytes, fileName = fileName)
        return TcStProjector.project(model).stText
    }

    private fun formatSt(code: String, fileName: String = "FormatTest.st"): String = runOnEdt {
        val psiFile = fixture.configureByText(fileName, code)
        val settings = CodeStyle.createTestSettings()
        val commonSettings = settings.getCommonSettings(StLanguage)
        val indentOptions = commonSettings.initIndentOptions()
        indentOptions.INDENT_SIZE = 4
        indentOptions.CONTINUATION_INDENT_SIZE = 4
        indentOptions.TAB_SIZE = 4
        indentOptions.USE_TAB_CHARACTER = false
        commonSettings.KEEP_LINE_BREAKS = true
        commonSettings.KEEP_BLANK_LINES_IN_CODE = 2
        commonSettings.KEEP_BLANK_LINES_IN_DECLARATIONS = 2

        val builder = StFormattingModelBuilder()
        WriteCommandAction.runWriteCommandAction(
            fixture.project,
            Runnable {
                val model = builder.createModel(FormattingContext.create(psiFile, settings))
                val ranges = FormatTextRanges(psiFile.textRange, true)
                FormatterEx.getInstance().format(model, settings, indentOptions, ranges)
                PsiDocumentManager.getInstance(fixture.project).commitAllDocuments()
            },
        )
        ReadAction.compute<String, RuntimeException> { psiFile.text }
    }

    private fun assertFormatsAndIsIdempotent(messy: String, expected: String) {
        val firstPass = formatSt(messy)
        assertEquals(expected, firstPass, "Formatted output must match expected ST layout")
        val secondPass = formatSt(firstPass)
        assertEquals(expected, secondPass, "Formatting must be idempotent on second pass")
    }

    private fun findStBlock(root: Block, elementType: IElementType): StBlock? {
        if (root is StBlock && root.node.elementType == elementType) {
            return root
        }
        for (sub in root.subBlocks) {
            findStBlock(sub, elementType)?.let { return it }
        }
        return null
    }

    private fun buildStructureModel(psiFile: PsiFile): StStructureViewModel {
        val factory = StStructureViewFactory()
        val builder = factory.getStructureViewBuilder(psiFile) as? TreeBasedStructureViewBuilder
            ?: error("Expected TreeBasedStructureViewBuilder for ${psiFile.name}")
        return builder.createStructureViewModel(fixture.editor) as StStructureViewModel
    }

    private fun childElements(node: StructureViewTreeElement): List<StructureViewTreeElement> =
        node.children.filterIsInstance<StructureViewTreeElement>()

    private fun collectBreadcrumbs(
        provider: StBreadcrumbsProvider,
        leaf: PsiElement,
    ): List<PsiElement> {
        val accepted = mutableListOf<PsiElement>()
        var current: PsiElement? = leaf
        while (current != null && current !is PsiFile) {
            if (provider.acceptElement(current)) {
                accepted.add(current)
            }
            current = current.parent
        }
        return accepted.asReversed()
    }

    // =========================================================================
    // 1. Code Formatter & LanguageCodeStyleSettingsProvider (6 tests)
    // =========================================================================

    @Test
    fun `formats messy POU with VAR blocks, IF-ELSIF-ELSE, binary and unary operators cleanly`() {
        val messy = """
            FUNCTION_BLOCK   FB_Demo
            VAR_INPUT
            bEnable:BOOL:=FALSE;
            nCount:DINT:=0;
            END_VAR
            VAR
            // Local state
            fGain:LREAL:=1.5;
            arr:ARRAY[ 0 .. 3 ] OF DINT;
            pVal:POINTER TO LREAL;
            END_VAR

            IF bEnable AND(nCount<10)THEN
            nCount:=nCount+1;
            arr[ nCount - 1 ]:=nCount*2**2;
            pVal ^ := -fGain;
            fbTimer( IN:=TRUE , PT:=T#1s , Q=>bDone );
            ELSIF nCount>=10 THEN
            nCount:=0;
            ELSE
            nCount:=-1;
            END_IF
            END_FUNCTION_BLOCK
        """.trimIndent()

        val expected = """
            FUNCTION_BLOCK FB_Demo
            VAR_INPUT
                bEnable : BOOL := FALSE;
                nCount : DINT := 0;
            END_VAR
            VAR
                // Local state
                fGain : LREAL := 1.5;
                arr : ARRAY[0..3] OF DINT;
                pVal : POINTER TO LREAL;
            END_VAR

            IF bEnable AND (nCount < 10) THEN
                nCount := nCount + 1;
                arr[nCount - 1] := nCount * 2 ** 2;
                pVal^ := -fGain;
                fbTimer(IN := TRUE, PT := T#1s, Q => bDone);
            ELSIF nCount >= 10 THEN
                nCount := 0;
            ELSE
                nCount := -1;
            END_IF
            END_FUNCTION_BLOCK
        """.trimIndent()

        assertFormatsAndIsIdempotent(messy, expected)
    }

    @Test
    fun `formats CASE, FOR, WHILE, and REPEAT control-flow statements with proper nested indentation`() {
        val messy = """
            PROGRAM PRG_Loops
            VAR
            i:INT;
            nState:INT;
            nSum:DINT;
            END_VAR
            CASE nState OF
            0,1:
            nSum:=1;
            2..5:
            FOR i:=0 TO 10 BY 2 DO
            nSum:=nSum+i;
            END_FOR
            ELSE
            WHILE nSum>0 DO
            nSum:=nSum-1;
            END_WHILE
            REPEAT
            nSum:=nSum+1;
            UNTIL nSum>=5
            END_REPEAT
            END_CASE
            END_PROGRAM
        """.trimIndent()

        val expected = """
            PROGRAM PRG_Loops
            VAR
                i : INT;
                nState : INT;
                nSum : DINT;
            END_VAR
            CASE nState OF
                0, 1:
                    nSum := 1;
                2..5:
                    FOR i := 0 TO 10 BY 2 DO
                        nSum := nSum + i;
                    END_FOR
            ELSE
                WHILE nSum > 0 DO
                    nSum := nSum - 1;
                END_WHILE
                REPEAT
                    nSum := nSum + 1;
                UNTIL nSum >= 5
                END_REPEAT
            END_CASE
            END_PROGRAM
        """.trimIndent()

        assertFormatsAndIsIdempotent(messy, expected)
    }

    @Test
    fun `formats STRUCT, UNION, and ENUM DUT declarations while preserving leading pragmas and blank lines`() {
        val messy = """
            {attribute 'pack_mode' := '1'}
            TYPE ST_DriveState:
            STRUCT
            bEnabled:BOOL;
            fVelocity:LREAL:=0.0;
            END_STRUCT
            END_TYPE

            TYPE U_Raw:
            UNION
            aBytes:ARRAY[0..3]OF BYTE;
            nDword:DWORD;
            END_UNION
            END_TYPE

            {attribute 'qualified_only'}
            TYPE E_Mode:
            (
            Idle:=0,
            Fault:=-1
            )UINT;
            END_TYPE
        """.trimIndent()

        val expected = """
            {attribute 'pack_mode' := '1'}
            TYPE ST_DriveState :
            STRUCT
                bEnabled : BOOL;
                fVelocity : LREAL := 0.0;
            END_STRUCT
            END_TYPE

            TYPE U_Raw :
            UNION
                aBytes : ARRAY[0..3] OF BYTE;
                nDword : DWORD;
            END_UNION
            END_TYPE

            {attribute 'qualified_only'}
            TYPE E_Mode :
            (
                Idle := 0,
                Fault := -1
            ) UINT;
            END_TYPE
        """.trimIndent()

        assertFormatsAndIsIdempotent(messy, expected)
    }

    @Test
    fun `formats METHOD, PROPERTY with GET and SET, and ACTION bodies with nested indentation`() {
        val messy = """
            FUNCTION_BLOCK FB_Axis
            VAR
            _fPos:LREAL;
            END_VAR

            METHOD PUBLIC MoveTo:BOOL
            VAR_INPUT
            fTarget:LREAL;
            END_VAR
            _fPos:=fTarget;
            MoveTo:=TRUE;
            END_METHOD

            PROPERTY PUBLIC Position:LREAL
            GET
            Position:=_fPos;
            END_GET
            SET
            VAR
            fClamped:LREAL;
            END_VAR
            IF Position<0.0 THEN
            fClamped:=0.0;
            ELSE
            fClamped:=Position;
            END_IF
            _fPos:=fClamped;
            END_SET
            END_PROPERTY

            ACTION Act_Stop :
            _fPos:=0.0;
            END_ACTION
            END_FUNCTION_BLOCK
        """.trimIndent()

        val expected = """
            FUNCTION_BLOCK FB_Axis
            VAR
                _fPos : LREAL;
            END_VAR

            METHOD PUBLIC MoveTo : BOOL
                VAR_INPUT
                    fTarget : LREAL;
                END_VAR
                _fPos := fTarget;
                MoveTo := TRUE;
            END_METHOD

            PROPERTY PUBLIC Position : LREAL
                GET
                    Position := _fPos;
                END_GET
                SET
                    VAR
                        fClamped : LREAL;
                    END_VAR
                    IF Position < 0.0 THEN
                        fClamped := 0.0;
                    ELSE
                        fClamped := Position;
                    END_IF
                    _fPos := fClamped;
                END_SET
            END_PROPERTY

            ACTION Act_Stop:
                _fPos := 0.0;
            END_ACTION
            END_FUNCTION_BLOCK
        """.trimIndent()

        assertFormatsAndIsIdempotent(messy, expected)
    }

    @Test
    fun `StBlock provides normal child indent for Enter key inside block containers and none outside`() {
        val code = """
            FUNCTION_BLOCK FB_ChildIndent
            VAR
                x : DINT;
            END_VAR
            IF x > 0 THEN
                CASE x OF
                    1:
                        FOR x := 0 TO 5 DO
                            x := x + 1;
                        END_FOR
                END_CASE
            END_IF
            METHOD DoWork : BOOL
                DoWork := TRUE;
            END_METHOD
            PROPERTY Value : DINT
                GET
                    Value := x;
                END_GET
            END_PROPERTY
            END_FUNCTION_BLOCK

            TYPE ST_Sample :
            STRUCT
                a : INT;
            END_STRUCT
            END_TYPE
        """.trimIndent()

        runOnEdtVoid {
            val psiFile = fixture.configureByText("ChildIndent.st", code)
            ReadAction.run<RuntimeException> {
                val settings = CodeStyle.createTestSettings()
                val model = StFormattingModelBuilder().createModel(FormattingContext.create(psiFile, settings))
                val root = model.rootBlock as StBlock

                assertEquals(Indent.Type.NONE, root.getChildAttributes(0).childIndent?.type)

                val containerTypes = listOf(
                    StTypes.VAR_BLOCK,
                    StTypes.IF_STMT,
                    StTypes.CASE_STMT,
                    StTypes.CASE_BRANCH,
                    StTypes.FOR_STMT,
                    StTypes.METHOD_DECL,
                    StTypes.PROPERTY_DECL,
                    StTypes.PROPERTY_GET_DECL,
                    StTypes.STRUCT_TYPE_DEF,
                )

                for (type in containerTypes) {
                    val block = findStBlock(root, type)
                    assertNotNull(block, "Expected StBlock for $type")
                    assertEquals(
                        Indent.Type.NORMAL,
                        block!!.getChildIndent().type,
                        "Expected NORMAL childIndent inside $type",
                    )
                    // Index right before closing keyword (or end of branch) represents Enter inside body
                    val bodyInsertIndex = (block.subBlocks.size - 1).coerceAtLeast(1)
                    assertEquals(
                        Indent.Type.NORMAL,
                        block.getChildAttributes(bodyInsertIndex).childIndent?.type,
                        "Expected NORMAL ChildAttributes inside body of $type",
                    )
                }
            }
        }
    }

    @Test
    fun `StLanguageCodeStyleSettingsProvider configures TwinCAT Structured Text with 4-space indent and idempotent sample`() {
        val provider = StLanguageCodeStyleSettingsProvider()
        assertSame(StLanguage, provider.language)
        assertEquals("TwinCAT Structured Text", provider.languageName)
        assertNotNull(provider.indentOptionsEditor)

        val defaultCommon = provider.defaultCommonSettings
        val indentOptions = defaultCommon.indentOptions
        assertNotNull(indentOptions)
        assertEquals(4, indentOptions!!.INDENT_SIZE)
        assertEquals(4, indentOptions.CONTINUATION_INDENT_SIZE)
        assertEquals(4, indentOptions.TAB_SIZE)
        assertFalse(indentOptions.USE_TAB_CHARACTER)
        assertTrue(defaultCommon.KEEP_LINE_BREAKS)

        val sample = provider.getCodeSample(LanguageCodeStyleSettingsProvider.SettingsType.INDENT_SETTINGS)
        assertTrue(sample.isNotBlank())

        runOnEdtVoid {
            val psiFile = fixture.configureByText("CodeStyleSample.st", sample)
            ReadAction.run<RuntimeException> {
                val errors = PsiTreeUtil.findChildrenOfType(psiFile, PsiErrorElement::class.java)
                assertTrue(errors.isEmpty(), "Code style sample must parse with zero errors: $errors")
            }
        }
        assertEquals(sample, formatSt(sample, "CodeStyleSampleFormat.st"))
    }

    // =========================================================================
    // 2. Structure View (6 tests)
    // =========================================================================

    @Test
    fun `StStructureViewFactory builds complete outline for projected FB_Conveyor fixture`() {
        val stText = loadProjectedFixture("FB_Conveyor.TcPOU")
        runOnEdtVoid {
            val psiFile = fixture.configureByText("FB_Conveyor.st", stText)
            ReadAction.run<RuntimeException> {
                val model = buildStructureModel(psiFile)
                assertTrue(model.sorters.contains(Sorter.ALPHA_SORTER))

                val root = model.root
                assertEquals("FB_Conveyor.st", root.presentation.presentableText)
                assertSame(TcIcons.ST_FILE, root.presentation.getIcon(false))

                val topLevel = childElements(root)
                assertEquals(1, topLevel.size)
                val fbNode = topLevel.single()
                assertEquals("FB_Conveyor", fbNode.presentation.presentableText)
                assertEquals("EXTENDS FB_BaseUnit", fbNode.presentation.locationString)
                assertSame(TcIcons.TC_FB, fbNode.presentation.getIcon(false))
                assertFalse(model.isAlwaysLeaf(fbNode))

                val fbChildren = childElements(fbNode)
                assertEquals(
                    listOf(
                        "VAR_INPUT",
                        "VAR_OUTPUT",
                        "VAR",
                        "TargetSpeed : LREAL",
                        "Reset : BOOL",
                        "Act_EmergencyStop",
                        "Start : BOOL",
                        "IsRunning : BOOL",
                    ),
                    fbChildren.map { it.presentation.presentableText },
                )

                // VAR_INPUT children
                val varInput = fbChildren[0]
                assertEquals(
                    listOf("bEnable : BOOL", "bResetError : BOOL"),
                    childElements(varInput).map { it.presentation.presentableText },
                )
                assertTrue(model.isAlwaysLeaf(childElements(varInput).first()))

                // VAR_OUTPUT children
                val varOutput = fbChildren[1]
                assertEquals(
                    listOf("DriveState : ST_DriveState"),
                    childElements(varOutput).map { it.presentation.presentableText },
                )

                // VAR children
                val varLocal = fbChildren[2]
                assertEquals(
                    listOf(
                        "_fTargetSpeed : LREAL",
                        "_fActualSpeed : LREAL",
                        "_bRunning : BOOL",
                        "_bFault : BOOL",
                    ),
                    childElements(varLocal).map { it.presentation.presentableText },
                )

                // TargetSpeed property -> GET & SET (SET -> VAR -> fClamped)
                val targetSpeed = fbChildren[3]
                assertSame(AllIcons.Nodes.Property, targetSpeed.presentation.getIcon(false))
                assertEquals("TargetSpeed", (targetSpeed as SortableTreeElement).alphaSortKey)
                val accessors = childElements(targetSpeed)
                assertEquals(listOf("GET", "SET"), accessors.map { it.presentation.presentableText })
                assertSame(AllIcons.Nodes.PropertyRead, accessors[0].presentation.getIcon(false))
                assertSame(AllIcons.Nodes.PropertyWrite, accessors[1].presentation.getIcon(false))
                assertTrue(childElements(accessors[0]).isEmpty(), "Empty VAR block inside GET should not clutter outline")
                val setVars = childElements(accessors[1])
                assertEquals(listOf("VAR"), setVars.map { it.presentation.presentableText })
                assertEquals(
                    listOf("fClamped : LREAL"),
                    childElements(setVars.single()).map { it.presentation.presentableText },
                )

                // Reset method -> VAR_INPUT -> bClearSpeed
                val resetMethod = fbChildren[4]
                assertSame(AllIcons.Nodes.Method, resetMethod.presentation.getIcon(false))
                assertEquals("Reset", (resetMethod as SortableTreeElement).alphaSortKey)
                val resetVars = childElements(resetMethod)
                assertEquals(listOf("VAR_INPUT"), resetVars.map { it.presentation.presentableText })
                assertEquals(
                    listOf("bClearSpeed : BOOL"),
                    childElements(resetVars.single()).map { it.presentation.presentableText },
                )

                // Act_EmergencyStop action -> leaf
                val actionNode = fbChildren[5]
                assertTrue(model.isAlwaysLeaf(actionNode))
                assertSame(AllIcons.Nodes.MethodReference, actionNode.presentation.getIcon(false))

                // IsRunning property -> GET only
                val isRunning = fbChildren[7]
                assertEquals(listOf("GET"), childElements(isRunning).map { it.presentation.presentableText })
            }
        }
    }

    @Test
    fun `StStructureViewFactory builds complete outline for projected ST_DriveState fixture`() {
        val stText = loadProjectedFixture("ST_DriveState.TcDUT")
        runOnEdtVoid {
            val psiFile = fixture.configureByText("ST_DriveState.st", stText)
            ReadAction.run<RuntimeException> {
                val model = buildStructureModel(psiFile)
                val topLevel = childElements(model.root)
                assertEquals(1, topLevel.size)

                val structNode = topLevel.single()
                assertEquals("ST_DriveState", structNode.presentation.presentableText)
                assertEquals("STRUCT", structNode.presentation.locationString)
                assertSame(TcIcons.TC_DUT, structNode.presentation.getIcon(false))
                assertFalse(model.isAlwaysLeaf(structNode))

                val fields = childElements(structNode)
                assertEquals(
                    listOf(
                        "bEnabled : BOOL",
                        "bFault : BOOL",
                        "fActualVelocity : LREAL",
                        "fActualTorque : LREAL",
                        "nErrorId : UDINT",
                        "sStatusText : STRING(80)",
                    ),
                    fields.map { it.presentation.presentableText },
                )
                for (field in fields) {
                    assertSame(AllIcons.Nodes.Field, field.presentation.getIcon(false))
                    assertTrue(model.isAlwaysLeaf(field))
                }
            }
        }
    }

    @Test
    fun `StStructureViewFactory builds complete outline for projected E_MachineMode fixture`() {
        val stText = loadProjectedFixture("E_MachineMode.TcDUT")
        runOnEdtVoid {
            val psiFile = fixture.configureByText("E_MachineMode.st", stText)
            ReadAction.run<RuntimeException> {
                val model = buildStructureModel(psiFile)
                val topLevel = childElements(model.root)
                assertEquals(1, topLevel.size)

                val enumNode = topLevel.single()
                assertEquals("E_MachineMode : UINT", enumNode.presentation.presentableText)
                assertEquals("ENUM", enumNode.presentation.locationString)
                assertSame(TcIcons.TC_DUT, enumNode.presentation.getIcon(false))
                assertEquals("E_MachineMode", (enumNode as SortableTreeElement).alphaSortKey)

                val values = childElements(enumNode)
                assertEquals(
                    listOf(
                        "Idle := 0",
                        "Manual := 1",
                        "Auto := 2",
                        "Maintenance := 3",
                        "Error := 99",
                    ),
                    values.map { it.presentation.presentableText },
                )
                assertEquals(
                    listOf("Idle", "Manual", "Auto", "Maintenance", "Error"),
                    values.map { (it as SortableTreeElement).alphaSortKey },
                )
                for (value in values) {
                    assertSame(AllIcons.Nodes.Constant, value.presentation.getIcon(false))
                    assertTrue(model.isAlwaysLeaf(value))
                }
            }
        }
    }

    @Test
    fun `StStructureViewFactory builds complete outline for projected GVL_Plant fixture with TC_GVL icon`() {
        val stText = loadProjectedFixture("GVL_Plant.TcGVL")
        runOnEdtVoid {
            val psiFile = fixture.configureByText("GVL_Plant.st", stText)
            ReadAction.run<RuntimeException> {
                val model = buildStructureModel(psiFile)
                val topLevel = childElements(model.root)
                assertEquals(1, topLevel.size)

                val gvlNode = topLevel.single()
                assertEquals("VAR_GLOBAL", gvlNode.presentation.presentableText)
                assertEquals("GVL", gvlNode.presentation.locationString)
                assertSame(TcIcons.TC_GVL, gvlNode.presentation.getIcon(false))
                assertFalse(model.isAlwaysLeaf(gvlNode))

                val globals = childElements(gvlNode)
                assertEquals(
                    listOf(
                        "bEmergencyStopOk : BOOL",
                        "nActiveStation : UINT",
                        "fMaxLineSpeed : LREAL",
                        "sPlantName : STRING(40)",
                    ),
                    globals.map { it.presentation.presentableText },
                )
            }
        }
    }

    @Test
    fun `StStructureViewFactory handles PROGRAM, FUNCTION, INTERFACE, UNION, and ALIAS with expected icons`() {
        val code = """
            PROGRAM MAIN
            VAR
                nTick : UDINT;
            END_VAR
            nTick := nTick + 1;
            END_PROGRAM

            FUNCTION FC_Double : DINT
            VAR_INPUT
                nIn : DINT;
            END_VAR
            FC_Double := nIn * 2;
            END_FUNCTION

            INTERFACE I_Unit EXTENDS I_Base
            METHOD Init : BOOL
            END_METHOD
            PROPERTY Ready : BOOL
            GET
            END_GET
            END_PROPERTY
            END_INTERFACE

            TYPE U_Word :
            UNION
                nWord : WORD;
                aBytes : ARRAY[0..1] OF BYTE;
            END_UNION
            END_TYPE

            TYPE T_ErrorCode : UDINT;
            END_TYPE
        """.trimIndent()

        runOnEdtVoid {
            val psiFile = fixture.configureByText("MultiDecl.st", code)
            ReadAction.run<RuntimeException> {
                val model = buildStructureModel(psiFile)
                val topLevel = childElements(model.root)
                assertEquals(5, topLevel.size)

                assertEquals("MAIN", topLevel[0].presentation.presentableText)
                assertSame(TcIcons.TC_PRG, topLevel[0].presentation.getIcon(false))

                assertEquals("FC_Double : DINT", topLevel[1].presentation.presentableText)
                assertSame(TcIcons.TC_FUN, topLevel[1].presentation.getIcon(false))

                assertEquals("I_Unit", topLevel[2].presentation.presentableText)
                assertSame(TcIcons.TC_POU, topLevel[2].presentation.getIcon(false))
                assertEquals(
                    listOf("Init : BOOL", "Ready : BOOL"),
                    childElements(topLevel[2]).map { it.presentation.presentableText },
                )

                assertEquals("U_Word", topLevel[3].presentation.presentableText)
                assertEquals("UNION", topLevel[3].presentation.locationString)
                assertSame(TcIcons.TC_DUT, topLevel[3].presentation.getIcon(false))
                assertEquals(
                    listOf("nWord : WORD", "aBytes : ARRAY[0..1] OF BYTE"),
                    childElements(topLevel[3]).map { it.presentation.presentableText },
                )

                assertEquals("T_ErrorCode : UDINT", topLevel[4].presentation.presentableText)
                assertEquals("ALIAS", topLevel[4].presentation.locationString)
                assertSame(TcIcons.TC_DUT, topLevel[4].presentation.getIcon(false))
                assertTrue(model.isAlwaysLeaf(topLevel[4]))
            }
        }
    }

    @Test
    fun `StStructureViewFactory returns null for non-ST files`() {
        runOnEdtVoid {
            val plainFile = fixture.configureByText("readme.txt", "plain text content")
            ReadAction.run<RuntimeException> {
                assertNull(StStructureViewFactory().getStructureViewBuilder(plainFile))
            }
        }
    }

    // =========================================================================
    // 3. Breadcrumbs (3 tests)
    // =========================================================================

    @Test
    fun `StBreadcrumbsProvider returns clean breadcrumb trail inside nested Method, IF, and FOR`() {
        val code = """
            FUNCTION_BLOCK FB_Motion
            METHOD PUBLIC RunCycle : BOOL
                VAR
                    i : INT;
                    nSum : DINT;
                    bActive : BOOL;
                END_VAR
                IF bActive THEN
                    FOR i := 0 TO 10 DO
                        nSum := nSum + i;
                    END_FOR
                END_IF
                RunCycle := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()

        runOnEdtVoid {
            val psiFile = fixture.configureByText("FB_Motion.st", code)
            ReadAction.run<RuntimeException> {
                val provider = StBreadcrumbsProvider()
                assertTrue(provider.languages.contains(StLanguage))
                assertTrue(provider.isShownByDefault)

                val targetOffset = code.indexOf("nSum := nSum + i;")
                val leaf = psiFile.findElementAt(targetOffset)
                assertNotNull(leaf)

                val elements = collectBreadcrumbs(provider, leaf!!)
                assertEquals(
                    listOf("FB_Motion", "RunCycle", "IF bActive", "FOR i := 0 TO 10"),
                    elements.map { provider.getElementInfo(it) },
                )
                assertSame(TcIcons.TC_FB, provider.getElementIcon(elements[0]))
                assertSame(AllIcons.Nodes.Method, provider.getElementIcon(elements[1]))
                assertEquals("FUNCTION_BLOCK FB_Motion", provider.getElementTooltip(elements[0]))
                assertEquals("METHOD RunCycle : BOOL", provider.getElementTooltip(elements[1]))
                assertEquals("IF bActive THEN", provider.getElementTooltip(elements[2]))
                assertEquals("FOR i := 0 TO 10 DO", provider.getElementTooltip(elements[3]))
            }
        }
    }

    @Test
    fun `StBreadcrumbsProvider returns clean breadcrumb trail inside Property GET and Property SET, IF, and ELSIF`() {
        val stText = loadProjectedFixture("FB_Conveyor.TcPOU")
        runOnEdtVoid {
            val psiFile = fixture.configureByText("FB_Conveyor_Breadcrumbs.st", stText)
            ReadAction.run<RuntimeException> {
                val provider = StBreadcrumbsProvider()

                // Property -> GET
                val getOffset = stText.indexOf("TargetSpeed := _fTargetSpeed;")
                val getLeaf = psiFile.findElementAt(getOffset)
                assertNotNull(getLeaf)
                val getTrail = collectBreadcrumbs(provider, getLeaf!!)
                assertEquals(
                    listOf("FB_Conveyor", "TargetSpeed", "GET"),
                    getTrail.map { provider.getElementInfo(it) },
                )
                assertSame(TcIcons.TC_FB, provider.getElementIcon(getTrail[0]))
                assertSame(AllIcons.Nodes.Property, provider.getElementIcon(getTrail[1]))
                assertSame(AllIcons.Nodes.PropertyRead, provider.getElementIcon(getTrail[2]))

                // Property -> SET -> IF -> ELSIF
                val elsifBodyOffset = stText.indexOf("fClamped := GVL_Plant.fMaxLineSpeed;")
                val elsifLeaf = psiFile.findElementAt(elsifBodyOffset)
                assertNotNull(elsifLeaf)
                val setTrail = collectBreadcrumbs(provider, elsifLeaf!!)
                val setLabels = setTrail.map { provider.getElementInfo(it) }
                assertEquals(5, setLabels.size)
                assertEquals(
                    listOf("FB_Conveyor", "TargetSpeed", "SET", "IF TargetSpeed < 0.0"),
                    setLabels.take(4),
                )
                assertTrue(setLabels[4].startsWith("ELSIF TargetSpeed > "), "Got: ${setLabels[4]}")
                assertTrue(setLabels[4].endsWith("\u2026"), "Expected long ELSIF condition to truncate cleanly: ${setLabels[4]}")
                assertSame(AllIcons.Nodes.PropertyWrite, provider.getElementIcon(setTrail[2]))
            }
        }
    }

    @Test
    fun `StBreadcrumbsProvider covers PROGRAM, ACTION, DUT, VAR_GLOBAL, CASE, WHILE, and REPEAT`() {
        val code = """
            TYPE ST_Info :
            STRUCT
                nCode : INT;
            END_STRUCT
            END_TYPE

            VAR_GLOBAL
                gReady : BOOL;
            END_VAR

            PROGRAM MAIN
            ACTION Act_Run:
                CASE nState OF
                    10:
                        WHILE gReady DO
                            REPEAT
                                nStep := nStep + 1;
                            UNTIL nStep > 3
                            END_REPEAT
                        END_WHILE
                END_CASE
            END_ACTION
            END_PROGRAM
        """.trimIndent()

        runOnEdtVoid {
            val psiFile = fixture.configureByText("BreadcrumbsAll.st", code)
            ReadAction.run<RuntimeException> {
                val provider = StBreadcrumbsProvider()

                val structFieldLeaf = psiFile.findElementAt(code.indexOf("nCode"))!!
                assertEquals(
                    listOf("ST_Info"),
                    collectBreadcrumbs(provider, structFieldLeaf).map { provider.getElementInfo(it) },
                )

                val gvlLeaf = psiFile.findElementAt(code.indexOf("gReady : BOOL"))!!
                val gvlTrail = collectBreadcrumbs(provider, gvlLeaf)
                assertEquals(listOf("VAR_GLOBAL"), gvlTrail.map { provider.getElementInfo(it) })
                assertSame(TcIcons.TC_GVL, provider.getElementIcon(gvlTrail.single()))

                val deepLeaf = psiFile.findElementAt(code.indexOf("nStep := nStep + 1;"))!!
                val deepTrail = collectBreadcrumbs(provider, deepLeaf)
                assertEquals(
                    listOf("MAIN", "Act_Run", "CASE nState", "10:", "WHILE gReady", "REPEAT UNTIL nStep > 3"),
                    deepTrail.map { provider.getElementInfo(it) },
                )
                assertSame(TcIcons.TC_PRG, provider.getElementIcon(deepTrail[0]))
                assertSame(AllIcons.Nodes.MethodReference, provider.getElementIcon(deepTrail[1]))
            }
        }
    }

    // =========================================================================
    // 4. Live Templates & Context (3 tests)
    // =========================================================================

    @Test
    fun `liveTemplates TwinCatSt xml is valid XML on classpath with all required abbreviations and TWINCAT_ST context`() {
        val provider = StDefaultLiveTemplatesProvider()
        assertEquals(listOf("liveTemplates/TwinCatSt"), provider.defaultLiveTemplateFiles.toList())
        assertNull(provider.hiddenLiveTemplateFiles)

        val stream = javaClass.getResourceAsStream(StDefaultLiveTemplatesProvider.TEMPLATE_RESOURCE_PATH)
        assertNotNull(stream, "Expected ${StDefaultLiveTemplatesProvider.TEMPLATE_RESOURCE_PATH} on classpath")

        val doc = stream!!.use { input ->
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(input)
        }
        val root = doc.documentElement
        assertEquals("templateSet", root.tagName)
        assertEquals("TwinCAT ST", root.getAttribute("group"))

        val templateNodes = root.getElementsByTagName("template")
        val templatesByName = mutableMapOf<String, Element>()
        for (i in 0 until templateNodes.length) {
            val element = templateNodes.item(i) as Element
            val name = element.getAttribute("name")
            assertTrue(name.isNotBlank(), "Template at index $i must have a non-blank name")
            assertTrue(element.getAttribute("value").isNotBlank(), "Template '$name' must have a non-blank value")
            assertTrue(element.getAttribute("description").isNotBlank(), "Template '$name' must have a description")
            templatesByName[name] = element

            val optionNodes = element.getElementsByTagName("option")
            var hasStContext = false
            for (j in 0 until optionNodes.length) {
                val opt = optionNodes.item(j) as Element
                if (opt.getAttribute("name") == StLiveTemplateContext.CONTEXT_ID &&
                    opt.getAttribute("value") == "true"
                ) {
                    hasStContext = true
                }
            }
            assertTrue(hasStContext, "Template '$name' must enable context '${StLiveTemplateContext.CONTEXT_ID}'")
        }

        val requiredAbbreviations = listOf(
            "fb",
            "prg",
            "fun",
            "gvl",
            "struct",
            "enum",
            "method",
            "prop",
            "if",
            "ifelse",
            "case",
            "for",
            "while",
            "repeat",
            "var",
            "adslog",
        )
        for (abbr in requiredAbbreviations) {
            assertTrue(templatesByName.containsKey(abbr), "Missing required live template abbreviation '$abbr'")
        }

        val adslogValue = templatesByName["adslog"]!!.getAttribute("value")
        assertTrue(adslogValue.contains("ADSLOGSTR("), "Expected adslog template to expand ADSLOGSTR(...)")
    }

    @Test
    fun `all live template expansions with default variable values parse cleanly as valid TwinCAT ST`() {
        val stream = javaClass.getResourceAsStream(StDefaultLiveTemplatesProvider.TEMPLATE_RESOURCE_PATH)
            ?: error("Missing live template XML")
        val doc = stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        val templateNodes = doc.documentElement.getElementsByTagName("template")

        runOnEdtVoid {
            for (i in 0 until templateNodes.length) {
                val templateElem = templateNodes.item(i) as Element
                val name = templateElem.getAttribute("name")
                var expanded = templateElem.getAttribute("value")

                val varNodes = templateElem.getElementsByTagName("variable")
                for (j in 0 until varNodes.length) {
                    val varElem = varNodes.item(j) as Element
                    val varName = varElem.getAttribute("name")
                    val rawDefault = varElem.getAttribute("defaultValue")
                    val defaultVal = rawDefault.removeSurrounding("\"")
                    expanded = expanded.replace("\$$varName\$", defaultVal)
                }
                expanded = expanded.replace("\$END\$", "")

                val psiFile = fixture.configureByText("Template_$name.st", expanded)
                ReadAction.run<RuntimeException> {
                    assertTrue(psiFile is StFile, "Expected StFile for template '$name'")
                    val errors = PsiTreeUtil.findChildrenOfType(psiFile, PsiErrorElement::class.java)
                    assertTrue(
                        errors.isEmpty(),
                        "Expanded live template '$name' must parse with zero errors, got ${errors.map { it.errorDescription }}:\n$expanded",
                    )
                }
            }
        }
    }

    @Test
    fun `StLiveTemplateContext accepts ST code positions and rejects comments, strings, and non-ST files`() {
        val context = StLiveTemplateContext()
        assertEquals("TwinCAT Structured Text", context.presentableName)

        runOnEdtVoid {
            // Empty ST file -> accepted
            val emptySt = fixture.configureByText("Empty.st", "")
            ReadAction.run<RuntimeException> {
                assertTrue(context.isInContext(TemplateActionContext.expanding(emptySt, 0)))
            }

            // ST file with code, comments, and string literals
            val code = """
                PROGRAM P_Templates
                VAR
                    sMsg : STRING := 'hello world';
                END_VAR
                // line comment here
                (* block comment here *)
                sMsg := 'done';
                END_PROGRAM
            """.trimIndent()
            val stFile = fixture.configureByText("ContextCheck.st", code)
            ReadAction.run<RuntimeException> {
                // Normal statement position -> accepted
                assertTrue(context.isInContext(TemplateActionContext.expanding(stFile, code.indexOf("sMsg := 'done';"))))
                // Start of line right before line comment -> accepted
                assertTrue(context.isInContext(TemplateActionContext.expanding(stFile, code.indexOf("// line comment"))))
                // Inside line comment -> rejected
                assertFalse(context.isInContext(TemplateActionContext.expanding(stFile, code.indexOf("comment here"))))
                // Inside block comment -> rejected
                assertFalse(context.isInContext(TemplateActionContext.expanding(stFile, code.indexOf("block comment") + 2)))
                // Inside string literal -> rejected
                assertFalse(context.isInContext(TemplateActionContext.expanding(stFile, code.indexOf("hello world") + 2)))
            }

            // Non-ST file -> rejected
            val txtFile = fixture.configureByText("NotSt.txt", "hello")
            ReadAction.run<RuntimeException> {
                assertFalse(context.isInContext(TemplateActionContext.expanding(txtFile, 0)))
            }
        }
    }
}
