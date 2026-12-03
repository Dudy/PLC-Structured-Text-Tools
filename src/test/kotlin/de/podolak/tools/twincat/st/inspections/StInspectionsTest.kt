package de.podolak.tools.twincat.st.inspections

import com.intellij.codeInspection.InspectionProfileEntry
import com.intellij.lang.LanguageAnnotators
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StInspectionsTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val registeredLivePaths = mutableListOf<String>()

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StInspectionsTest",
        )
        fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()
    }

    @AfterAll
    fun tearDownFixture() {
        fixture.tearDown()
    }

    @AfterEach
    fun clearSymbolServiceBuffers() {
        val service = TcSymbolService.getInstance(fixture.project)
        for (path in registeredLivePaths) {
            service.clearLiveBuffer(path)
        }
        registeredLivePaths.clear()
    }

    private fun <T> onEdt(block: () -> T): T =
        EdtTestUtil.runInEdtAndGet(ThrowableComputable { block() })

    private fun runOnEdt(block: () -> Unit) {
        EdtTestUtil.runInEdtAndWait(ThrowableRunnable { block() })
    }

    private fun registerLiveFile(path: String, stText: String) {
        TcSymbolService.getInstance(fixture.project).updateLiveBuffer(path, stText)
        registeredLivePaths.add(path)
    }

    private fun withSemanticAnnotator(block: () -> Unit) {
        val disposable: Disposable = Disposer.newDisposable("StSemanticAnnotatorTest")
        val annotator = StSemanticAnnotator()
        LanguageAnnotators.INSTANCE.addExplicitExtension(StLanguage, annotator, disposable)
        try {
            block()
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun withInspections(vararg tools: InspectionProfileEntry, block: () -> Unit) {
        fixture.enableInspections(*tools)
        try {
            block()
        } finally {
            fixture.disableInspections(*tools)
        }
    }

    // =========================================================================
    // 1. StSemanticAnnotator — Missing GVL Qualification & QualifyWithGvlQuickFix
    // =========================================================================

    @Test
    fun `annotator flags missing GVL qualification and QualifyWithGvlQuickFix rewrites reference`() {
        registerLiveFile(
            "GVL_Plant.TcGVL",
            """
            {attribute 'qualified_only'}
            VAR_GLOBAL
                bEmergencyStopOk : BOOL := TRUE;
                fMaxLineSpeed : LREAL := 120.0;
            END_VAR
            """.trimIndent(),
        )

        withSemanticAnnotator {
            runOnEdt {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                    VAR
                        bOk : BOOL;
                    END_VAR
                        bOk := <error descr="Variable 'bEmergencyStopOk' is declared in '{attribute 'qualified_only'}' GVL 'GVL_Plant' and must be qualified as 'GVL_Plant.bEmergencyStopOk'">bEmergencyStopOk</error>;
                        IF GVL_Plant.fMaxLineSpeed > 10.0 THEN
                            bOk := GVL_Plant.bEmergencyStopOk;
                        END_IF
                    END_PROGRAM
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)

                val fixes = fixture.getAllQuickFixes()
                val fix = fixes.firstOrNull { it.text.contains("GVL_Plant") }
                assertTrue(fix != null, "Expected QualifyWithGvlQuickFix in $fixes")
                fixture.launchAction(fix!!)

                val updated = fixture.file.text
                assertTrue(
                    updated.contains("bOk := GVL_Plant.bEmergencyStopOk;"),
                    "Expected qualified GVL reference after quick-fix, got:\n$updated",
                )
            }
        }
    }

    @Test
    fun `annotator does not flag unqualified GVL variables or shadowed locals`() {
        registerLiveFile(
            "GVL_Shared.TcGVL",
            """
            VAR_GLOBAL
                gSharedCounter : DINT;
            END_VAR
            """.trimIndent(),
        )
        registerLiveFile(
            "GVL_Strict.TcGVL",
            """
            {attribute 'qualified_only'}
            VAR_GLOBAL
                nShadowed : INT;
            END_VAR
            """.trimIndent(),
        )

        withSemanticAnnotator {
            runOnEdt {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                    VAR
                        nShadowed : INT;
                    END_VAR
                        gSharedCounter := gSharedCounter + 1;
                        nShadowed := 42;
                    END_PROGRAM
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)
            }
        }
    }

    // =========================================================================
    // 2. StSemanticAnnotator — Unknown Variable / Type & DeclareVariableQuickFix
    // =========================================================================

    @Test
    fun `annotator flags unknown variable and DeclareVariableQuickFix inserts into existing VAR block`() {
        withSemanticAnnotator {
            runOnEdt {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                    VAR
                        nCount : INT;
                    END_VAR
                        nCount := 1;
                        <warning descr="Unknown variable 'bReady'">bReady</warning> := TRUE;
                    END_PROGRAM
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)

                val fix = fixture.getAllQuickFixes().firstOrNull { it.text.contains("bReady") }
                assertTrue(fix != null, "Expected DeclareVariableQuickFix for bReady")
                fixture.launchAction(fix!!)

                val updated = fixture.file.text
                assertTrue(
                    updated.contains("bReady : BOOL;"),
                    "Expected 'bReady : BOOL;' inserted into VAR block, got:\n$updated",
                )
                assertEquals(1, Regex("""\bVAR\b""").findAll(updated).count())
            }
        }
    }

    @Test
    fun `DeclareVariableQuickFix creates VAR block when absent`() {
        withSemanticAnnotator {
            runOnEdt {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM P_NoVars
                        <warning descr="Unknown variable 'bActive'">bActive</warning> := TRUE;
                    END_PROGRAM
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)

                val fix = fixture.getAllQuickFixes().firstOrNull { it.text.contains("bActive") }
                assertTrue(fix != null, "Expected DeclareVariableQuickFix for bActive")
                fixture.launchAction(fix!!)

                val updated = fixture.file.text
                assertTrue(updated.contains("VAR\n"), "Expected newly created VAR block:\n$updated")
                assertTrue(updated.contains("bActive : BOOL;"), "Expected bActive declaration:\n$updated")
                assertTrue(updated.contains("END_VAR"), "Expected END_VAR:\n$updated")
                assertTrue(
                    updated.indexOf("END_VAR") < updated.indexOf("bActive := TRUE;"),
                    "VAR block must be created above statements:\n$updated",
                )
            }
        }
    }

    @Test
    fun `annotator flags unknown type reference and resolves builtin, inherited, and project types`() {
        registerLiveFile(
            "FB_Base.TcPOU",
            """
            FUNCTION_BLOCK FB_Base
            VAR
                nBaseVal : INT;
            END_VAR
            METHOD PUBLIC BaseReset : BOOL
                BaseReset := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )
        registerLiveFile(
            "E_Mode.TcDUT",
            """
            TYPE E_Mode :
            (
                Idle := 0,
                Run := 1
            );
            END_TYPE
            """.trimIndent(),
        )

        withSemanticAnnotator {
            runOnEdt {
                fixture.configureByText(
                    StFileType,
                    """
                    FUNCTION_BLOCK FB_Child EXTENDS FB_Base
                    VAR
                        tDelay : TON;
                        eMode : E_Mode := E_Mode.Idle;
                        nBad : <warning descr="Unknown type 'NonExistentType'">NonExistentType</warning>;
                        nConv : LREAL;
                    END_VAR
                        nBaseVal := 5;
                        BaseReset();
                        tDelay(IN := TRUE, PT := T#100ms);
                        nConv := INT_TO_LREAL(nBaseVal);
                        ADSLOGSTR(msgCtrlMask := ADSLOG_MSGTYPE_HINT, msgFmtStr := '%s', strArg := 'ok');
                        IF eMode = Idle THEN
                            nConv := 1.0;
                        END_IF
                    END_FUNCTION_BLOCK
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)
            }
        }
    }

    // =========================================================================
    // 3. StSemanticAnnotator — Semantic Highlighting (INFORMATION)
    // =========================================================================

    @Test
    fun `annotator emits semantic INFORMATION attributes for types, GVL prefixes, and FB or method calls`() {
        registerLiveFile(
            "GVL_Plant.TcGVL",
            """
            {attribute 'qualified_only'}
            VAR_GLOBAL
                bRun : BOOL;
            END_VAR
            """.trimIndent(),
        )
        registerLiveFile(
            "FB_Motor.TcPOU",
            """
            FUNCTION_BLOCK FB_Motor
            METHOD PUBLIC Start : BOOL
                Start := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )

        withSemanticAnnotator {
            runOnEdt {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                    VAR
                        fbMotor : FB_Motor;
                    END_VAR
                        IF GVL_Plant.bRun THEN
                            fbMotor.Start();
                        END_IF
                    END_PROGRAM
                    """.trimIndent(),
                )
                val infos = fixture.doHighlighting(HighlightSeverity.INFORMATION)
                val infoRanges = infos.map { it.text to it.forcedTextAttributesKey }

                assertTrue(
                    infoRanges.any { (text, key) ->
                        text == "FB_Motor" && key == StSemanticAnnotator.TYPE_REFERENCE_ATTRIBUTES
                    },
                    "Expected TYPE_REFERENCE_ATTRIBUTES on FB_Motor, got $infoRanges",
                )
                assertTrue(
                    infoRanges.any { (text, key) ->
                        text == "GVL_Plant" && key == StSemanticAnnotator.GVL_PREFIX_ATTRIBUTES
                    },
                    "Expected GVL_PREFIX_ATTRIBUTES on GVL_Plant, got $infoRanges",
                )
                assertTrue(
                    infoRanges.any { (text, key) ->
                        text == "fbMotor" && key == StSemanticAnnotator.FB_OR_METHOD_ATTRIBUTES
                    },
                    "Expected FB_OR_METHOD_ATTRIBUTES on fbMotor call, got $infoRanges",
                )
                assertTrue(
                    infoRanges.any { (text, key) ->
                        text == "Start" && key == StSemanticAnnotator.FB_OR_METHOD_ATTRIBUTES
                    },
                    "Expected FB_OR_METHOD_ATTRIBUTES on Start method call, got $infoRanges",
                )
            }
        }
    }

    // =========================================================================
    // 4. VarOrderConventionInspection & MoveVarBlockAboveStatementsQuickFix
    // =========================================================================

    @Test
    fun `VarOrderConventionInspection flags VAR after statements in POU and relocates cleanly`() {
        runOnEdt {
            withInspections(VarOrderConventionInspection()) {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                        x := 1;
                    VAR
                        x : INT;
                    END_VAR
                        x := x + 1;
                    END_PROGRAM
                    """.trimIndent(),
                )
                val warnings = fixture.doHighlighting(HighlightSeverity.WARNING)
                    .filter {
                        it.severity == HighlightSeverity.WARNING &&
                            it.description?.startsWith("VAR declaration block") == true
                    }
                assertEquals(1, warnings.size, "Expected 1 warning, got $warnings")
                assertTrue(warnings[0].text.startsWith("VAR"))
                assertTrue(warnings[0].description.contains("PROGRAM"))

                val fix = fixture.getAllQuickFixes().firstOrNull {
                    it.text == "Move VAR block above statements"
                }
                assertTrue(fix != null, "Expected MoveVarBlockAboveStatementsQuickFix")
                fixture.launchAction(fix!!)

                val expected = """
                    PROGRAM MAIN
                    VAR
                        x : INT;
                    END_VAR
                        x := 1;
                        x := x + 1;
                    END_PROGRAM
                """.trimIndent()
                assertEquals(expected, fixture.file.text)
                fixture.checkHighlighting(true, false, false)
            }
        }
    }

    @Test
    fun `VarOrderConventionInspection checks FUNCTION_BLOCK, FUNCTION, METHOD, GET, SET, and ACTION`() {
        runOnEdt {
            withInspections(VarOrderConventionInspection()) {
                fixture.configureByText(
                    StFileType,
                    """
                    FUNCTION_BLOCK FB_Order
                    VAR
                        a : INT;
                    END_VAR
                        a := 1;
                    METHOD DoWork : BOOL
                        b := TRUE;
                    VAR
                        b : BOOL;
                    END_VAR
                        DoWork := b;
                    END_METHOD

                    PROPERTY Speed : LREAL
                    GET
                        Speed := c;
                    VAR
                        c : LREAL;
                    END_VAR
                    END_GET
                    SET
                        d := Speed;
                    VAR
                        d : LREAL;
                    END_VAR
                    END_SET
                    END_PROPERTY
                    END_FUNCTION_BLOCK

                    FUNCTION FC_Bad : INT
                        x := 2;
                    VAR
                        x : INT;
                    END_VAR
                        FC_Bad := x;
                    END_FUNCTION
                    """.trimIndent(),
                )
                val warnings = fixture.doHighlighting(HighlightSeverity.WARNING)
                    .filter {
                        it.severity == HighlightSeverity.WARNING &&
                            it.description?.startsWith("VAR declaration block") == true
                    }
                assertEquals(4, warnings.size, "Expected 4 warnings (METHOD, GET, SET, FUNCTION), got ${warnings.map { it.description }}")

                while (true) {
                    val nextFix = fixture.getAllQuickFixes().firstOrNull {
                        it.text == "Move VAR block above statements"
                    } ?: break
                    fixture.launchAction(nextFix)
                }
                fixture.checkHighlighting(true, false, false)

                // Also verify ACTION container detection and relocation
                fixture.configureByText(
                    StFileType,
                    """
                    FUNCTION_BLOCK FB_WithAction
                    ACTION Act_Init:
                        e := 0;
                    VAR
                        e : INT;
                    END_VAR
                    END_ACTION
                    END_FUNCTION_BLOCK
                    """.trimIndent(),
                )
                val actionWarnings = fixture.doHighlighting(HighlightSeverity.WARNING)
                    .filter {
                        it.severity == HighlightSeverity.WARNING &&
                            it.description?.startsWith("VAR declaration block") == true
                    }
                assertEquals(1, actionWarnings.size)
                assertTrue(actionWarnings[0].description.contains("ACTION"))
                val actionFix = fixture.getAllQuickFixes().first { it.text == "Move VAR block above statements" }
                fixture.launchAction(actionFix)
                assertTrue(
                    fixture.doHighlighting(HighlightSeverity.WARNING).none {
                        it.severity == HighlightSeverity.WARNING &&
                            it.description?.startsWith("VAR declaration block") == true
                    },
                )
            }
        }
    }

    // =========================================================================
    // 5. StCommonPitfallsInspection — `=` in Statement
    // =========================================================================

    @Test
    fun `StCommonPitfallsInspection flags accidental '=' in statement and replaces with 'colon-equals'`() {
        runOnEdt {
            withInspections(StCommonPitfallsInspection()) {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                    VAR
                        x : INT;
                        y : INT;
                        bEq : BOOL;
                    END_VAR
                        <warning descr="Accidental '=' comparison in statement; did you mean ':='?">x = 1</warning>;
                        <warning descr="Accidental '=' comparison in statement; did you mean ':='?">y = x</warning>;
                        bEq := (x = y);
                        IF x = 1 THEN
                            y := 2;
                        END_IF
                    END_PROGRAM
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)

                val fixes = fixture.getAllQuickFixes().filter { it.text == "Replace '=' with ':='" }
                assertEquals(2, fixes.size)
                fixture.launchAction(fixes[0])

                assertTrue(fixture.file.text.contains("x := 1;"), "Expected 'x := 1;' after fix:\n${fixture.file.text}")
            }
        }
    }

    // =========================================================================
    // 6. StCommonPitfallsInspection — `:=` inside Condition
    // =========================================================================

    @Test
    fun `StCommonPitfallsInspection flags 'colon-equals' inside IF, ELSIF, WHILE, UNTIL conditions but allows named call args`() {
        runOnEdt {
            withInspections(StCommonPitfallsInspection()) {
                fixture.configureByText(
                    StFileType,
                    """
                    PROGRAM MAIN
                    VAR
                        a : INT;
                        b : INT;
                        fbTimer : TON;
                    END_VAR
                        IF fbTimer(IN := TRUE, PT := T#1s).Q THEN
                            b := 10;
                        END_IF

                        IF a := 1 THEN
                            b := 2;
                        ELSIF b := 3 THEN
                            b := 4;
                        END_IF

                        WHILE a := 5 DO
                            a := a + 1;
                        END_WHILE

                        REPEAT
                            a := a - 1;
                        UNTIL a := 0
                        END_REPEAT
                    END_PROGRAM
                    """.trimIndent(),
                )
                val warnings = fixture.doHighlighting(HighlightSeverity.WARNING)
                    .filter { it.description.contains("Assignment ':=' used inside condition") }
                assertEquals(4, warnings.size, "Expected exactly 4 condition ':=' warnings, got ${warnings.map { it.text to it.startOffset }}")

                while (true) {
                    val fix = fixture.getAllQuickFixes().firstOrNull { it.text == "Replace ':=' with '='" } ?: break
                    fixture.launchAction(fix)
                }
                val fixed = fixture.file.text
                assertTrue(fixed.contains("IF a = 1 THEN"), fixed)
                assertTrue(fixed.contains("ELSIF b = 3 THEN"), fixed)
                assertTrue(fixed.contains("WHILE a = 5 DO"), fixed)
                assertTrue(fixed.contains("UNTIL a = 0"), fixed)
                assertTrue(fixed.contains("fbTimer(IN := TRUE, PT := T#1s).Q"), fixed)
                fixture.checkHighlighting(true, false, false)
            }
        }
    }

    // =========================================================================
    // 7. StCommonPitfallsInspection — Unused Local Variables
    // =========================================================================

    @Test
    fun `StCommonPitfallsInspection flags unused VAR and VAR_TEMP variables while excluding IOs, AT addresses, and method usages`() {
        runOnEdt {
            withInspections(StCommonPitfallsInspection()) {
                fixture.configureByText(
                    StFileType,
                    """
                    FUNCTION_BLOCK FB_Sample
                    VAR_INPUT
                        bEnable : BOOL;
                    END_VAR
                    VAR_OUTPUT
                        bOut : BOOL;
                    END_VAR
                    VAR_IN_OUT
                        nInOut : DINT;
                    END_VAR
                    VAR_GLOBAL
                        gIgnored : INT;
                    END_VAR
                    VAR
                        bDirect AT %IX0.0 : BOOL;
                        _usedInMethod : INT;
                        _usedViaThis : BOOL;
                        <warning descr="Local variable 'nUnused' is never used">nUnused</warning> : INT;
                        nUsedMulti, <warning descr="Local variable 'nUnusedMulti' is never used">nUnusedMulti</warning> : DINT;
                    END_VAR
                    VAR_TEMP
                        <warning descr="Local variable 'nUnusedTemp' is never used">nUnusedTemp</warning> : REAL;
                        nUsedTemp : INT;
                    END_VAR
                        nUsedMulti := 1;
                        nUsedTemp := 2;
                        THIS^._usedViaThis := TRUE;

                    METHOD Reset : BOOL
                    VAR_TEMP
                        <warning descr="Local variable 'bMethodUnused' is never used">bMethodUnused</warning> : BOOL;
                    END_VAR
                        _usedInMethod := 0;
                        Reset := TRUE;
                    END_METHOD
                    END_FUNCTION_BLOCK
                    """.trimIndent(),
                )
                fixture.checkHighlighting(true, false, false)

                while (true) {
                    val fix = fixture.getAllQuickFixes().firstOrNull { it.text == "Remove unused variable" } ?: break
                    fixture.launchAction(fix)
                }

                val updated = fixture.file.text
                assertFalse(updated.contains("nUnused :"), "Expected nUnused removed:\n$updated")
                assertFalse(updated.contains("nUnusedMulti"), "Expected nUnusedMulti removed:\n$updated")
                assertTrue(updated.contains("nUsedMulti : DINT;"), "Expected nUsedMulti preserved:\n$updated")
                assertFalse(updated.contains("nUnusedTemp"), "Expected nUnusedTemp removed:\n$updated")
                assertFalse(updated.contains("bMethodUnused"), "Expected bMethodUnused removed:\n$updated")
                assertTrue(updated.contains("bEnable : BOOL;"), "VAR_INPUT must be preserved")
                assertTrue(updated.contains("bDirect AT %IX0.0 : BOOL;"), "AT %... must be preserved")
                fixture.checkHighlighting(true, false, false)
            }
        }
    }
}
