package de.podolak.tools.twincat.st.parser

import com.intellij.lang.ASTFactory
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.impl.PsiBuilderImpl
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.TokenType
import com.intellij.psi.impl.source.CharTableImpl
import com.intellij.psi.impl.source.tree.CompositeElement
import com.intellij.psi.impl.source.tree.FileElement
import com.intellij.psi.impl.source.tree.LazyParseableElement
import com.intellij.psi.impl.source.tree.LeafElement
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.impl.source.tree.PsiCommentImpl
import com.intellij.psi.impl.source.tree.PsiWhiteSpaceImpl
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.ILazyParseableElementType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAdditiveExpr
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StAndExpr
import de.podolak.tools.twincat.st.psi.StArrayInit
import de.podolak.tools.twincat.st.psi.StArrayRepeatInit
import de.podolak.tools.twincat.st.psi.StArrayType
import de.podolak.tools.twincat.st.psi.StAssignmentOrCallStmt
import de.podolak.tools.twincat.st.psi.StBuiltinCallExpr
import de.podolak.tools.twincat.st.psi.StCallExpr
import de.podolak.tools.twincat.st.psi.StCaseStmt
import de.podolak.tools.twincat.st.psi.StContinueStmt
import de.podolak.tools.twincat.st.psi.StDerefExpr
import de.podolak.tools.twincat.st.psi.StElementaryType
import de.podolak.tools.twincat.st.psi.StElementFactory
import de.podolak.tools.twincat.st.psi.StEmptyStmt
import de.podolak.tools.twincat.st.psi.StEnumAccessExpr
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StExitStmt
import de.podolak.tools.twincat.st.psi.StForStmt
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StGlobalRefExpr
import de.podolak.tools.twincat.st.psi.StIfStmt
import de.podolak.tools.twincat.st.psi.StIndexAccessExpr
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StJmpStmt
import de.podolak.tools.twincat.st.psi.StLiteralExpr
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StMultiplicativeExpr
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StNamedInputArg
import de.podolak.tools.twincat.st.psi.StNamedOutputArg
import de.podolak.tools.twincat.st.psi.StNamedRefArg
import de.podolak.tools.twincat.st.psi.StNamedType
import de.podolak.tools.twincat.st.psi.StOrExpr
import de.podolak.tools.twincat.st.psi.StPointerType
import de.podolak.tools.twincat.st.psi.StPowerExpr
import de.podolak.tools.twincat.st.psi.StPragma
import de.podolak.tools.twincat.st.psi.StPragmaStmt
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StReferenceType
import de.podolak.tools.twincat.st.psi.StRepeatStmt
import de.podolak.tools.twincat.st.psi.StReturnStmt
import de.podolak.tools.twincat.st.psi.StStringType
import de.podolak.tools.twincat.st.psi.StStructInit
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StSuperExpr
import de.podolak.tools.twincat.st.psi.StThisExpr
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenType
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeCastExpr
import de.podolak.tools.twincat.st.psi.StTypeDeclBlock
import de.podolak.tools.twincat.st.psi.StTypedLiteralExpr
import de.podolak.tools.twincat.st.psi.StTypes
import de.podolak.tools.twincat.st.psi.StUnaryExpr
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import de.podolak.tools.twincat.st.psi.StWhileStmt
import de.podolak.tools.twincat.st.psi.StXorExpr
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.lang.reflect.Modifier

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StParserTest {

    private var lightFixture: CodeInsightTestFixture? = null

    @BeforeAll
    fun setUpPlatformApplication() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StParserTest",
        )
        val fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()
        lightFixture = fixture
    }

    @AfterAll
    fun tearDownPlatformApplication() {
        lightFixture?.tearDown()
        lightFixture = null
    }

    /**
     * Composite AST node that instantiates real Grammar-Kit PSI elements directly via
     * [StTypes.Factory.createElement] without needing an IntelliJ Application or `plugin.xml`.
     */
    private class StandaloneCompositeElement(type: IElementType) : CompositeElement(type) {
        override fun createPsiNoLock(): PsiElement = StTypes.Factory.createElement(this)
    }

    /**
     * Standalone [ASTFactory] + [ParserDefinition] delegating to [StParserDefinition] so pure
     * JUnit 5 tests can build full AST + PSI trees in milliseconds with zero IDE bootstrap.
     */
    private class StandaloneStParserDefinition :
        ASTFactory(),
        ParserDefinition by StParserDefinition() {

        override fun createLazy(
            type: ILazyParseableElementType,
            text: CharSequence?,
        ): LazyParseableElement =
            if (type is IFileElementType) FileElement(type, text) else LazyParseableElement(type, text)

        override fun createComposite(type: IElementType): CompositeElement =
            if (type is IFileElementType) FileElement(type, null) else StandaloneCompositeElement(type)

        override fun createLeaf(type: IElementType, text: CharSequence): LeafElement = when {
            type == TokenType.WHITE_SPACE -> PsiWhiteSpaceImpl(text)
            StTokenSets.COMMENTS.contains(type) -> PsiCommentImpl(type, text)
            else -> LeafPsiElement(type, text)
        }
    }

    private fun parseAst(code: String): ASTNode {
        val definition = StandaloneStParserDefinition()
        val builder = PsiBuilderImpl(
            null,
            null,
            definition,
            definition.createLexer(null),
            CharTableImpl(),
            code,
            null,
            null,
        )
        val root = definition.createParser(null).parse(StParserDefinition.FILE, builder)
        assertEquals(code, root.text, "Parsed AST must preserve full source text losslessly")
        return root
    }

    private fun collectErrors(root: ASTNode): List<String> {
        val errors = mutableListOf<String>()
        fun walk(node: ASTNode) {
            if (node.elementType == TokenType.ERROR_ELEMENT || node is PsiErrorElement) {
                val description = (node as? PsiErrorElement)?.errorDescription ?: "Syntax error"
                errors += "offset=${node.startOffset}: $description (text='${node.text.take(40)}')"
            }
            var child = node.firstChildNode
            while (child != null) {
                walk(child)
                child = child.treeNext
            }
        }
        walk(root)
        return errors
    }

    private fun assertNoParseErrors(code: String, label: String = "ST input"): ASTNode {
        val root = parseAst(code)
        val errors = collectErrors(root)
        assertTrue(
            errors.isEmpty(),
            "Expected zero parse errors for $label, but found ${errors.size}:\n${errors.joinToString("\n")}\nAST:\n${dumpAst(root)}",
        )
        return root
    }

    private fun dumpAst(node: ASTNode, indent: String = ""): String = buildString {
        append(indent).append(node.elementType)
        if (node.firstChildNode == null) {
            append(" '").append(node.text.replace("\n", "\\n")).append("'")
        }
        append('\n')
        var child = node.firstChildNode
        while (child != null) {
            append(dumpAst(child, "$indent  "))
            child = child.treeNext
        }
    }

    private fun <T : PsiElement> findPsi(root: ASTNode, clazz: Class<T>): List<T> {
        val result = mutableListOf<T>()
        fun walk(node: ASTNode) {
            if (node.elementType !is IFileElementType) {
                val psi = node.psi
                if (clazz.isInstance(psi)) {
                    result += clazz.cast(psi)
                }
            }
            var child = node.firstChildNode
            while (child != null) {
                walk(child)
                child = child.treeNext
            }
        }
        walk(root)
        return result
    }

    private fun loadProjectedFixture(fileName: String): String {
        val bytes = javaClass.getResourceAsStream("/fixtures/$fileName")?.use { it.readAllBytes() }
            ?: error("Missing fixture resource: /fixtures/$fileName")
        val model = TcXmlParser.parseBytes(bytes, fileName = fileName)
        return TcStProjector.project(model).stText
    }

    // =========================================================================
    // 1. ParserDefinition, StTypes & StElementFactory Contracts
    // =========================================================================

    @Test
    fun `parser definition wires lexer, parser, file node type, token sets, and element factory`() {
        val definition = StParserDefinition()
        assertTrue(definition.createLexer(null) is StLexerAdapter)
        assertTrue(definition.createParser(null) is StructuredTextParser)
        assertSame(StParserDefinition.FILE, definition.fileNodeType)
        assertSame(StLanguage, definition.fileNodeType.language)
        assertSame(StTokenSets.WHITE_SPACES, definition.whitespaceTokens)
        assertSame(StTokenSets.COMMENTS, definition.commentTokens)
        assertSame(StTokenSets.STRINGS, definition.stringLiteralElements)

        val root = assertNoParseErrors("PROGRAM P\nEND_PROGRAM")
        val programNode = root.findChildByType(StTypes.PROGRAM_DECL)
        assertNotNull(programNode)
        val created = definition.createElement(programNode!!)
        assertTrue(created is StProgramDecl)
    }

    @Test
    fun `all generated StTypes token constants resolve to identical StTokenTypes singletons`() {
        val stTypesTokenFields = StTypes::class.java.fields.filter { field ->
            Modifier.isStatic(field.modifiers) &&
                IElementType::class.java.isAssignableFrom(field.type) &&
                field.get(null) is StTokenType
        }
        assertTrue(stTypesTokenFields.size >= 110, "Expected complete token bindings in StTypes, got ${stTypesTokenFields.size}")

        for (field in stTypesTokenFields) {
            val parserToken = field.get(null) as IElementType
            val lexerField = StTokenTypes::class.java.getField(field.name)
            val lexerToken = lexerField.get(null) as IElementType
            assertSame(
                lexerToken,
                parserToken,
                "StTypes.${field.name} must be the exact same IElementType singleton as StTokenTypes.${field.name}",
            )
        }
    }

    @Test
    fun `StElementFactory validates ST identifier syntax`() {
        assertTrue(StElementFactory.isValidIdentifier("MAIN"))
        assertTrue(StElementFactory.isValidIdentifier("_fTargetSpeed"))
        assertTrue(StElementFactory.isValidIdentifier("FB_Conveyor_01"))
        assertFalse(StElementFactory.isValidIdentifier(""))
        assertFalse(StElementFactory.isValidIdentifier("1Invalid"))
        assertFalse(StElementFactory.isValidIdentifier("a.b"))
        assertFalse(StElementFactory.isValidIdentifier("has space"))
        assertFalse(StElementFactory.isValidIdentifier("foo-bar"))
    }

    // =========================================================================
    // 2. All 7 Projected TwinCAT XML Fixtures
    // =========================================================================

    @Test
    fun `projects and parses MAIN TcPOU fixture with zero errors and expected PSI structure`() {
        val stText = loadProjectedFixture("MAIN.TcPOU")
        val root = assertNoParseErrors(stText, "MAIN.TcPOU")

        val programs = findPsi(root, StProgramDecl::class.java)
        assertEquals(1, programs.size)
        val main = programs.single()
        assertEquals("MAIN", main.name)
        assertEquals(1, main.varBlockList.size)
        assertEquals(7, main.varBlockList.single().varDeclList.size)
        assertTrue(main.statementList.size >= 4)

        val ifStmts = findPsi(root, StIfStmt::class.java)
        assertEquals(2, ifStmts.size)
        assertNotNull(ifStmts[1].elseClause)

        val calls = findPsi(root, StCallExpr::class.java)
        assertTrue(calls.any { it.expr.text == "ADSLOGSTR" })
        assertTrue(calls.any { it.expr.text == "FC_ScaleValue" })
        assertTrue(calls.any { it.expr.text == "fbConveyor" })
        assertTrue(calls.any { it.expr.text == "fbConveyor.Act_EmergencyStop" })
    }

    @Test
    fun `projects and parses FB_Conveyor TcPOU fixture with zero errors and all OOP members`() {
        val stText = loadProjectedFixture("FB_Conveyor.TcPOU")
        val root = assertNoParseErrors(stText, "FB_Conveyor.TcPOU")

        val fbs = findPsi(root, StFunctionBlockDecl::class.java)
        assertEquals(1, fbs.size)
        val fb = fbs.single()
        assertEquals("FB_Conveyor", fb.name)
        assertEquals(1, fb.pragmaList.size)
        assertEquals("FB_BaseUnit", fb.extendsClause?.qualifiedName?.text)
        assertEquals(listOf("I_Conveyor"), fb.implementsClause?.qualifiedNameList?.map { it.text })
        assertEquals(3, fb.varBlockList.size)

        assertEquals(listOf("Reset", "Start"), fb.methodDeclList.map { it.name })
        assertEquals(listOf("TargetSpeed", "IsRunning"), fb.propertyDeclList.map { it.name })
        assertEquals(listOf("Act_EmergencyStop"), fb.actionDeclList.map { it.name })

        val targetSpeedProp = fb.propertyDeclList.first { it.name == "TargetSpeed" }
        assertEquals(1, targetSpeedProp.propertyGetDeclList.size)
        assertEquals(1, targetSpeedProp.propertySetDeclList.size)
        assertEquals("LREAL", targetSpeedProp.returnTypeClause?.typeRef?.text)

        val isRunningProp = fb.propertyDeclList.first { it.name == "IsRunning" }
        assertEquals(1, isRunningProp.propertyGetDeclList.size)
        assertEquals(0, isRunningProp.propertySetDeclList.size)
    }

    @Test
    fun `projects and parses FC_ScaleValue TcPOU fixture with zero errors`() {
        val stText = loadProjectedFixture("FC_ScaleValue.TcPOU")
        val root = assertNoParseErrors(stText, "FC_ScaleValue.TcPOU")

        val functions = findPsi(root, StFunctionDecl::class.java)
        assertEquals(1, functions.size)
        val fn = functions.single()
        assertEquals("FC_ScaleValue", fn.name)
        assertEquals("LREAL", fn.returnTypeClause?.typeRef?.text)
        assertEquals(2, fn.varBlockList.size)
        assertEquals(1, findPsi(root, StReturnStmt::class.java).size)
        val ifStmts = findPsi(root, StIfStmt::class.java)
        assertEquals(2, ifStmts.size)
        assertEquals(1, ifStmts[1].elsifClauseList.size)
    }

    @Test
    fun `projects and parses ST_DriveState TcDUT fixture with zero errors`() {
        val stText = loadProjectedFixture("ST_DriveState.TcDUT")
        val root = assertNoParseErrors(stText, "ST_DriveState.TcDUT")

        val typeBlocks = findPsi(root, StTypeDeclBlock::class.java)
        assertEquals(1, typeBlocks.size)
        assertEquals(1, typeBlocks.single().pragmaList.size)

        val structs = findPsi(root, StStructTypeDef::class.java)
        assertEquals(1, structs.size)
        val struct = structs.single()
        assertEquals("ST_DriveState", struct.name)
        assertEquals(
            listOf("bEnabled", "bFault", "fActualVelocity", "fActualTorque", "nErrorId", "sStatusText"),
            struct.varDeclList.flatMap { it.varNameDeclList }.map { it.name },
        )
        assertTrue(struct.varDeclList.last().typeRef is StStringType)
    }

    @Test
    fun `projects and parses E_MachineMode TcDUT fixture with zero errors`() {
        val stText = loadProjectedFixture("E_MachineMode.TcDUT")
        val root = assertNoParseErrors(stText, "E_MachineMode.TcDUT")

        val typeBlocks = findPsi(root, StTypeDeclBlock::class.java)
        assertEquals(1, typeBlocks.size)
        assertEquals(2, typeBlocks.single().pragmaList.size)

        val enums = findPsi(root, StEnumTypeDef::class.java)
        assertEquals(1, enums.size)
        val enumDef = enums.single()
        assertEquals("E_MachineMode", enumDef.name)
        assertEquals(
            listOf("Idle", "Manual", "Auto", "Maintenance", "Error"),
            enumDef.enumValueList.map { it.name },
        )
        assertEquals("UINT", enumDef.typeRef?.text)
    }

    @Test
    fun `projects and parses U_RawBytes TcDUT fixture with zero errors`() {
        val stText = loadProjectedFixture("U_RawBytes.TcDUT")
        val root = assertNoParseErrors(stText, "U_RawBytes.TcDUT")

        val unions = findPsi(root, StUnionTypeDef::class.java)
        assertEquals(1, unions.size)
        val union = unions.single()
        assertEquals("U_RawBytes", union.name)
        assertEquals(
            listOf("aBytes", "aWords", "nDword", "fReal"),
            union.varDeclList.flatMap { it.varNameDeclList }.map { it.name },
        )
        assertTrue(union.varDeclList[0].typeRef is StArrayType)
        assertTrue(union.varDeclList[1].typeRef is StArrayType)
    }

    @Test
    fun `projects and parses GVL_Plant TcGVL fixture with zero errors`() {
        val stText = loadProjectedFixture("GVL_Plant.TcGVL")
        val root = assertNoParseErrors(stText, "GVL_Plant.TcGVL")

        val varBlocks = findPsi(root, StVarBlock::class.java)
        assertEquals(1, varBlocks.size)
        val gvl = varBlocks.single()
        assertEquals(1, gvl.pragmaList.size)
        assertEquals(
            listOf("bEmergencyStopOk", "nActiveStation", "fMaxLineSpeed", "sPlantName"),
            gvl.varDeclList.flatMap { it.varNameDeclList }.map { it.name },
        )
        assertTrue(gvl.varDeclList.all { it.varInitializerClause != null })
    }

    @Test
    fun `all seven TwinCAT XML fixtures project and parse with zero error elements`() {
        val fixtures = listOf(
            "MAIN.TcPOU",
            "FB_Conveyor.TcPOU",
            "FC_ScaleValue.TcPOU",
            "ST_DriveState.TcDUT",
            "E_MachineMode.TcDUT",
            "U_RawBytes.TcDUT",
            "GVL_Plant.TcGVL",
        )
        for (fixture in fixtures) {
            val projected = loadProjectedFixture(fixture)
            assertTrue(projected.isNotBlank(), "Projected text for $fixture must not be blank")
            assertNoParseErrors(projected, fixture)
        }
    }

    // =========================================================================
    // 3. POUs, TwinCAT OOP & Interfaces
    // =========================================================================

    @Test
    fun `parses standalone PROGRAM with END_PROGRAM, modifiers, and nested actions`() {
        val code = """
            PROGRAM INTERNAL PRG_Safety
            VAR
                bTrip : BOOL;
            END_VAR
            bTrip := FALSE;
            Act_Reset();

            ACTION Act_Reset:
                bTrip := FALSE;
            END_ACTION
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val prg = findPsi(root, StProgramDecl::class.java).single()
        assertEquals("PRG_Safety", prg.name)
        assertEquals(1, prg.pouModifierList.size)
        assertEquals(1, prg.actionDeclList.size)
        assertEquals("Act_Reset", prg.actionDeclList.single().name)
    }

    @Test
    fun `parses standalone FUNCTION_BLOCK with ABSTRACT, FINAL, EXTENDS, and multi-IMPLEMENTS`() {
        val code = """
            FUNCTION_BLOCK PUBLIC ABSTRACT FB_AxisBase EXTENDS TcLib.FB_Device IMPLEMENTS I_Axis, I_Diagnostic, I_Resettable
            VAR
                nId : UDINT;
            END_VAR
            END_FUNCTION_BLOCK

            FUNCTION_BLOCK INTERNAL FINAL FB_ServoAxis EXTENDS FB_AxisBase
            VAR
                fPos : LREAL;
            END_VAR
            fPos := 0.0;
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val fbs = findPsi(root, StFunctionBlockDecl::class.java)
        assertEquals(listOf("FB_AxisBase", "FB_ServoAxis"), fbs.map { it.name })
        assertEquals(2, fbs[0].pouModifierList.size)
        assertEquals("TcLib.FB_Device", fbs[0].extendsClause?.qualifiedName?.text)
        assertEquals(
            listOf("I_Axis", "I_Diagnostic", "I_Resettable"),
            fbs[0].implementsClause?.qualifiedNameList?.map { it.text },
        )
        assertEquals(2, fbs[1].pouModifierList.size)
    }

    @Test
    fun `parses FUNCTION with and without return type and multiple VAR sections`() {
        val code = """
            FUNCTION PUBLIC FC_Add : DINT
            VAR_INPUT
                a : DINT;
                b : DINT;
            END_VAR
            VAR_TEMP
                sum : DINT;
            END_VAR
            sum := a + b;
            FC_Add := sum;
            END_FUNCTION

            FUNCTION FC_LogOnly
            VAR_INPUT
                sMsg : STRING(80);
            END_VAR
            ADSLOGSTR(0, sMsg, '');
            END_FUNCTION
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val fns = findPsi(root, StFunctionDecl::class.java)
        assertEquals(listOf("FC_Add", "FC_LogOnly"), fns.map { it.name })
        assertEquals("DINT", fns[0].returnTypeClause?.typeRef?.text)
        assertEquals(null, fns[1].returnTypeClause)
    }

    @Test
    fun `parses INTERFACE with multi-EXTENDS, methods, and properties`() {
        val code = """
            INTERFACE I_Conveyor EXTENDS I_MachineUnit, Tc3_Module.I_Diagnostic
            METHOD Start : BOOL
            VAR_INPUT
                fSpeed : LREAL;
            END_VAR
            END_METHOD

            METHOD Stop
            END_METHOD

            PROPERTY TargetSpeed : LREAL
            GET
            END_GET
            SET
            END_SET
            END_PROPERTY
            END_INTERFACE
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val iface = findPsi(root, StInterfaceDecl::class.java).single()
        assertEquals("I_Conveyor", iface.name)
        assertEquals(
            listOf("I_MachineUnit", "Tc3_Module.I_Diagnostic"),
            iface.interfaceExtendsClause?.qualifiedNameList?.map { it.text },
        )
        assertEquals(listOf("Start", "Stop"), iface.methodDeclList.map { it.name })
        assertEquals(listOf("TargetSpeed"), iface.propertyDeclList.map { it.name })
    }

    @Test
    fun `parses METHOD and PROPERTY with all access modifiers and accessor modifiers`() {
        val code = """
            FUNCTION_BLOCK FB_Access
            METHOD PROTECTED ABSTRACT DoStep : BOOL
            VAR_INPUT
                nStep : INT;
            END_VAR
            END_METHOD

            METHOD PRIVATE FINAL Helper
            VAR
                x : INT;
            END_VAR
            x := 1;
            END_METHOD

            PROPERTY PUBLIC INTERNAL Value : INT
            GET PUBLIC
            VAR
                tmp : INT;
            END_VAR
            Value := tmp;
            END_GET
            SET PRIVATE
            VAR
            END_VAR
            END_SET
            END_PROPERTY
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val fb = findPsi(root, StFunctionBlockDecl::class.java).single()
        assertEquals(2, fb.methodDeclList.size)
        assertEquals(2, fb.methodDeclList[0].pouModifierList.size)
        assertEquals(2, fb.methodDeclList[1].pouModifierList.size)
        assertEquals(1, fb.propertyDeclList.size)
    }

    @Test
    fun `parses multiple POUs, DUTs, and GVLs in a single standalone st file`() {
        val code = """
            TYPE ST_Point :
            STRUCT
                x : LREAL;
                y : LREAL;
            END_STRUCT
            END_TYPE

            VAR_GLOBAL CONSTANT
                MAX_POINTS : INT := 16;
            END_VAR

            FUNCTION FC_Zero : ST_Point
            FC_Zero.x := 0.0;
            FC_Zero.y := 0.0;
            END_FUNCTION

            PROGRAM MAIN
            VAR
                p : ST_Point;
            END_VAR
            p := FC_Zero();
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(1, findPsi(root, StTypeDeclBlock::class.java).size)
        assertEquals(1, findPsi(root, StFunctionDecl::class.java).size)
        assertEquals(1, findPsi(root, StProgramDecl::class.java).size)
        assertEquals(2, findPsi(root, StVarBlock::class.java).size)
    }

    @Test
    fun `parses projected POU with attribute pragmas on methods and trailing region pragmas`() {
        val code = """
            FUNCTION_BLOCK FB_Pragmas
            VAR
                x : INT;
            END_VAR

            {region 'MainBody'}
            x := 1;
            {endregion}
            x := 2;

            {attribute 'monitoring' := 'call'}
            METHOD PUBLIC GetX : INT
            GetX := x;
            END_METHOD

            {attribute 'monitoring' := 'variable'}
            PROPERTY PUBLIC CurrentX : INT
            {attribute 'monitoring' := 'call'}
            GET
            CurrentX := x;
            END_GET
            END_PROPERTY
            {endregion}
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val fb = findPsi(root, StFunctionBlockDecl::class.java).single()
        assertEquals(1, fb.methodDeclList.size)
        assertEquals(1, fb.methodDeclList.single().pragmaList.size)
        assertEquals(1, fb.propertyDeclList.size)
        assertEquals(1, fb.propertyDeclList.single().pragmaList.size)
    }

    // =========================================================================
    // 4. DUTs & Type References
    // =========================================================================

    @Test
    fun `parses STRUCT with EXTENDS inheritance, field pragmas, and optional semicolons`() {
        val code = """
            TYPE ST_ExtendedDrive EXTENDS ST_DriveState :
            STRUCT
                {attribute 'displaymode' := 'hex'}
                nDiagCode : DWORD;
                {region 'Thermal'}
                fTempC : REAL := 25.0;
                {endregion}
            END_STRUCT;
            END_TYPE;
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val struct = findPsi(root, StStructTypeDef::class.java).single()
        assertEquals("ST_ExtendedDrive", struct.name)
        assertEquals("ST_DriveState", struct.extendsClause?.qualifiedName?.text)
        assertEquals(2, struct.varDeclList.size)
        assertEquals(1, struct.varDeclList[0].pragmaList.size)
    }

    @Test
    fun `parses ENUM with explicit base type, initial value, trailing comma, pragmas, and negative values`() {
        val code = """
            TYPE E_State :
            (
                {attribute 'to_string'}
                Fault := -1,
                Init := 0,
                Run := 16#10,
            ) DINT := E_State.Init;
            END_TYPE
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val enumDef = findPsi(root, StEnumTypeDef::class.java).single()
        assertEquals("E_State", enumDef.name)
        assertEquals(listOf("Fault", "Init", "Run"), enumDef.enumValueList.map { it.name })
        assertEquals("DINT", enumDef.typeRef?.text)
        assertEquals("E_State.Init", enumDef.initializer?.text)
    }

    @Test
    fun `parses type aliases and subrange types inside TYPE block`() {
        val code = """
            TYPE
                T_Buffer : ARRAY[0..255] OF BYTE;
                T_Percent : INT(0..100) := 50;
                T_Label : STRING(64) := 'Default';
                T_AliasRef : REFERENCE TO ST_DriveState;
            END_TYPE
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val aliases = findPsi(root, StAliasTypeDef::class.java)
        assertEquals(listOf("T_Buffer", "T_Percent", "T_Label", "T_AliasRef"), aliases.map { it.name })
        assertTrue(aliases[0].typeRef is StArrayType)
        assertTrue(aliases[1].typeRef is StElementaryType)
        assertTrue(aliases[2].typeRef is StStringType)
        assertTrue(aliases[3].typeRef is StReferenceType)
    }

    @Test
    fun `parses multi-dimensional, expression-bound, and variable-length star ARRAY types`() {
        val code = """
            FUNCTION FC_Sum : LREAL
            VAR_IN_OUT
                aFlex : ARRAY[*] OF LREAL;
                aFlex2D : ARRAY[*, *] OF INT;
            END_VAR
            VAR
                aMatrix : ARRAY[0..3, 1..GVL.MAX_COLS - 1] OF BYTE;
                aNested : ARRAY[0..1] OF ARRAY[0..7] OF DWORD;
            END_VAR
            FC_Sum := 0.0;
            END_FUNCTION
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val arrayTypes = findPsi(root, StArrayType::class.java)
        assertEquals(5, arrayTypes.size)
    }

    @Test
    fun `parses POINTER TO, REFERENCE TO, STRING, and WSTRING types with paren and bracket lengths`() {
        val code = """
            VAR_GLOBAL
                pVal : POINTER TO LREAL := NULL;
                pArr : POINTER TO ARRAY[0..7] OF BYTE;
                rState : REFERENCE TO ST_DriveState;
                sParen : STRING(80);
                sBracket : STRING[120];
                sDefault : STRING;
                wsParen : WSTRING(40);
                wsBracket : WSTRING[GVL.STR_LEN];
                wsDefault : WSTRING;
            END_VAR
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(2, findPsi(root, StPointerType::class.java).size)
        assertEquals(1, findPsi(root, StReferenceType::class.java).size)
        assertEquals(6, findPsi(root, StStringType::class.java).size)
    }

    @Test
    fun `parses qualified named types and FB constructor arguments in declarations`() {
        val code = """
            PROGRAM P_Init
            VAR
                fbTimer : Tc2_Standard.TON;
                fbMotor : FB_Motor(nId := 1, sName := 'M1');
                fbServo : Lib.FB_Servo(1, TRUE) := (bEnable := FALSE);
            END_VAR
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val namedTypes = findPsi(root, StNamedType::class.java)
        assertEquals(3, namedTypes.size)
        assertEquals("Tc2_Standard.TON", namedTypes[0].text)
        assertTrue(namedTypes[1].text.startsWith("FB_Motor("))
        assertTrue(namedTypes[2].text.startsWith("Lib.FB_Servo("))
    }

    // =========================================================================
    // 5. VAR Blocks, Direct Addresses & Initializers
    // =========================================================================

    @Test
    fun `parses all VAR block kinds and combinations of qualifiers`() {
        val code = """
            FUNCTION_BLOCK FB_AllVars
            VAR_INPUT PUBLIC
                i1 : INT;
            END_VAR
            VAR_OUTPUT PROTECTED
                o1 : INT;
            END_VAR
            VAR_IN_OUT CONSTANT
                io1 : ST_DriveState;
            END_VAR
            VAR_TEMP
                t1 : BOOL;
            END_VAR
            VAR_STAT
                st1 : UDINT;
            END_VAR
            VAR_INST
                inst1 : INT;
            END_VAR
            VAR_EXTERNAL CONSTANT
                gExt : LREAL;
            END_VAR
            VAR_CONSTANT
                cLegacy : INT := 7;
            END_VAR
            VAR RETAIN PERSISTENT PRIVATE
                nPersist : DINT := 0;
            END_VAR
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val varBlocks = findPsi(root, StVarBlock::class.java)
        assertEquals(9, varBlocks.size)
        assertEquals(3, varBlocks.last().varBlockHeader.varQualifierList.size)
    }

    @Test
    fun `parses multi-variable declarations, AT direct addresses, and REF= initializers`() {
        val code = """
            PROGRAM P_Io
            VAR
                a, b, c : LREAL := 1.0;
                bSensorIn AT %I* : BOOL;
                bMotorOut AT %Q* : BOOL;
                bLimit AT %IX0.1 : BOOL;
                nWord AT %QW10 : WORD := WORD#16#FF;
                rAlias : REFERENCE TO BOOL REF= bSensorIn;
            END_VAR
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val prg = findPsi(root, StProgramDecl::class.java).single()
        val decls = prg.varBlockList.single().varDeclList
        assertEquals(6, decls.size)
        assertEquals(listOf("a", "b", "c"), decls[0].varNameDeclList.map { it.name })
        assertNotNull(decls[1].atClause)
        assertNotNull(decls[2].atClause)
        assertNotNull(decls[3].atClause)
        assertNotNull(decls[4].atClause)
        assertNotNull(decls[5].varInitializerClause)
    }

    @Test
    fun `parses array initializers including repeat counts and nested arrays`() {
        val code = """
            VAR_GLOBAL
                aSimple : ARRAY[0..2] OF INT := [1, 2, 3];
                aZeros : ARRAY[0..9] OF INT := [10(0)];
                aPattern : ARRAY[0..5] OF INT := [1, 2(10, 20), 99];
                aMatrix : ARRAY[0..1, 0..1] OF INT := [[1, 2], [3, 4]];
                aStructs : ARRAY[0..1] OF ST_Point := [(x := 1.0, y := 2.0), (x := 3.0, y := 4.0)];
            END_VAR
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertTrue(findPsi(root, StArrayInit::class.java).size >= 6)
        assertEquals(2, findPsi(root, StArrayRepeatInit::class.java).size)
        assertEquals(2, findPsi(root, StStructInit::class.java).size)
    }

    @Test
    fun `parses struct initializers and parenthesized arithmetic initializers without ambiguity`() {
        val code = """
            VAR_GLOBAL
                stEmpty : ST_Foo := ();
                stNested : ST_Outer := (stInner := (a := 1, b := 2), aNums := [1, 2, 3],);
                nArith : INT := (1 + 2) * 3;
                nIdentArith : INT := (nBase + 1) * 2;
            END_VAR
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(3, findPsi(root, StStructInit::class.java).size)
        assertEquals(2, findPsi(root, StMultiplicativeExpr::class.java).size)
    }

    @Test
    fun `parses region and attribute pragmas inside VAR blocks including trailing endregion`() {
        val code = """
            VAR_GLOBAL
                {region 'Inputs'}
                {attribute 'TcLinkTo' := 'TIID^Device 1^Box 1^In'}
                bIn AT %I* : BOOL;
                {endregion}
            END_VAR
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val block = findPsi(root, StVarBlock::class.java).single()
        assertEquals(1, block.varDeclList.size)
        assertTrue(findPsi(root, StPragma::class.java).size == 3)
    }

    // =========================================================================
    // 6. Statements & Control Flow
    // =========================================================================

    @Test
    fun `parses IF, ELSIF, ELSE statements with and without trailing semicolons and empty bodies`() {
        val code = """
            PROGRAM P_If
            IF a THEN
                // empty body
            ELSIF b THEN
                x := 1;
            ELSIF c THEN
                x := 2;
            ELSE
                x := 3;
            END_IF;

            IF d THEN
                y := 4;
            END_IF
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val ifs = findPsi(root, StIfStmt::class.java)
        assertEquals(2, ifs.size)
        assertEquals(2, ifs[0].elsifClauseList.size)
        assertNotNull(ifs[0].elseClause)
        assertEquals(0, ifs[1].elsifClauseList.size)
    }

    @Test
    fun `parses CASE statements with single values, comma lists, ranges, enum labels, ELSE, and nested CASE`() {
        val code = """
            PROGRAM P_Case
            CASE nState OF
                0:
                    x := 1;
                    nState := 10;
                10, 20..30:
                    CASE eMode OF
                        E_MachineMode.Idle:
                            y := 0;
                        E_MachineMode.Auto, E_MachineMode.Manual:
                            y := 1;
                    END_CASE
                -5..-1:
                    x := -1;
                Idle:
                    // empty branch
                ELSE
                    x := 99;
            END_CASE;
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val cases = findPsi(root, StCaseStmt::class.java)
        assertEquals(2, cases.size)
        assertEquals(4, cases[0].caseBranchList.size)
        assertNotNull(cases[0].elseClause)
        assertEquals(2, cases[1].caseBranchList.size)
    }

    @Test
    fun `parses FOR loops with and without BY step and optional trailing semicolon`() {
        val code = """
            PROGRAM P_For
            FOR i := 0 TO 7 BY 1 DO
                aBuf[i] := 0;
            END_FOR

            FOR j := 10 TO 0 BY -2 DO
                sum := sum + j;
            END_FOR;

            FOR k := 1 TO nMax DO
                Process(k);
            END_FOR
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val fors = findPsi(root, StForStmt::class.java)
        assertEquals(3, fors.size)
        assertNotNull(fors[0].forByClause)
        assertNotNull(fors[1].forByClause)
        assertEquals(null, fors[2].forByClause)
    }

    @Test
    fun `parses WHILE and REPEAT UNTIL loops`() {
        val code = """
            PROGRAM P_Loops
            WHILE i < 10 DO
                i := i + 1;
            END_WHILE

            REPEAT
                i := i - 1;
            UNTIL i <= 0
            END_REPEAT;
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(1, findPsi(root, StWhileStmt::class.java).size)
        assertEquals(1, findPsi(root, StRepeatStmt::class.java).size)
    }

    @Test
    fun `parses RETURN, EXIT, CONTINUE, JMP, empty statements, and inline pragmas`() {
        val code = """
            PROGRAM P_Jump
            {region 'Flow'}
            ;
            WHILE TRUE DO
                IF bSkip THEN
                    CONTINUE;
                END_IF
                IF bBreak THEN
                    EXIT;
                END_IF
                IF bJump THEN
                    JMP Done;
                END_IF
                RETURN;
            END_WHILE
            {endregion}
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(1, findPsi(root, StEmptyStmt::class.java).size)
        assertEquals(1, findPsi(root, StContinueStmt::class.java).size)
        assertEquals(1, findPsi(root, StExitStmt::class.java).size)
        assertEquals(1, findPsi(root, StJmpStmt::class.java).size)
        assertEquals(1, findPsi(root, StReturnStmt::class.java).size)
        assertEquals(2, findPsi(root, StPragmaStmt::class.java).size)
    }

    @Test
    fun `parses assignments, chained assignments, REF= assignments, and standalone call statements`() {
        val code = """
            PROGRAM P_Assign
            x := 1;
            a := b := 0;
            rAlias REF= bRunning;
            fbConveyor(bEnable := TRUE);
            THIS^.Reset();
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val stmts = findPsi(root, StAssignmentOrCallStmt::class.java)
        assertEquals(5, stmts.size)
        assertEquals(1, stmts[0].assignmentTailList.size)
        assertEquals(2, stmts[1].assignmentTailList.size)
        assertEquals(1, stmts[2].assignmentTailList.size)
        assertEquals(0, stmts[3].assignmentTailList.size)
        assertEquals(0, stmts[4].assignmentTailList.size)
    }

    @Test
    fun `parses fragment statements and standalone POU members at file top level`() {
        val code = """
            x := x + 1;
            IF x > 10 THEN
                x := 0;
            END_IF

            METHOD Standalone : BOOL
            Standalone := TRUE;
            END_METHOD
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(1, findPsi(root, StIfStmt::class.java).size)
        assertEquals(1, findPsi(root, StMethodDecl::class.java).size)
        assertEquals("Standalone", findPsi(root, StMethodDecl::class.java).single().name)
    }

    // =========================================================================
    // 7. Expressions & Operator Precedence
    // =========================================================================

    @Test
    fun `enforces IEC 61131-3 arithmetic, logical, and right-associative power precedence`() {
        val code = """
            PROGRAM P_Prec
            r1 := a OR b XOR c AND d;
            r2 := a + b * c;
            r3 := NOT a AND b;
            r4 := 2 ** 3 ** 4;
            r5 := a & b;
            r6 := (x >= 1) AND (y <> 2) AND (z MOD 3 = 0);
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val stmts = findPsi(root, StAssignmentOrCallStmt::class.java)

        // r1 := a OR (b XOR (c AND d))
        val e1 = stmts[0].assignmentTailList.single().expr
        assertTrue(e1 is StOrExpr)
        val orChildren = (e1 as StOrExpr).exprList
        assertEquals("a", orChildren[0].text)
        assertTrue(orChildren[1] is StXorExpr)
        val xorChildren = (orChildren[1] as StXorExpr).exprList
        assertEquals("b", xorChildren[0].text)
        assertTrue(xorChildren[1] is StAndExpr)

        // r2 := a + (b * c)
        val e2 = stmts[1].assignmentTailList.single().expr
        assertTrue(e2 is StAdditiveExpr)
        val addChildren = (e2 as StAdditiveExpr).exprList
        assertEquals("a", addChildren[0].text)
        assertTrue(addChildren[1] is StMultiplicativeExpr)

        // r3 := (NOT a) AND b
        val e3 = stmts[2].assignmentTailList.single().expr
        assertTrue(e3 is StAndExpr)
        val andChildren = (e3 as StAndExpr).exprList
        assertTrue(andChildren[0] is StUnaryExpr)
        assertEquals("b", andChildren[1].text)

        // r4 := 2 ** (3 ** 4)
        val e4 = stmts[3].assignmentTailList.single().expr
        assertTrue(e4 is StPowerExpr)
        val powChildren = (e4 as StPowerExpr).exprList
        assertEquals("2", powChildren[0].text)
        assertTrue(powChildren[1] is StPowerExpr)
    }

    @Test
    fun `parses unary operators binding weaker than postfix deref and member access`() {
        val code = """
            PROGRAM P_Unary
            r1 := -pTarget^;
            r2 := NOT fb.bFlag;
            r3 := pTarget^ ** 2;
            r4 := 2 ** -3;
            r5 := NOT NOT bFlag;
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val stmts = findPsi(root, StAssignmentOrCallStmt::class.java)

        val e1 = stmts[0].assignmentTailList.single().expr
        assertTrue(e1 is StUnaryExpr)
        assertTrue((e1 as StUnaryExpr).expr is StDerefExpr)

        val e2 = stmts[1].assignmentTailList.single().expr
        assertTrue(e2 is StUnaryExpr)
        assertTrue((e2 as StUnaryExpr).expr is StMemberAccessExpr)

        val e3 = stmts[2].assignmentTailList.single().expr
        assertTrue(e3 is StPowerExpr)
        assertTrue((e3 as StPowerExpr).exprList[0] is StDerefExpr)

        val e4 = stmts[3].assignmentTailList.single().expr
        assertTrue(e4 is StPowerExpr)
        assertTrue((e4 as StPowerExpr).exprList[1] is StUnaryExpr)
    }

    @Test
    fun `parses chained postfix member access, bit access, complex indexing, dereference, and calls`() {
        val code = """
            PROGRAM P_Postfix
            bBit := THIS^.aItems[i + 1, j * 2]^.GetValue(x := 1).0;
            SUPER^();
            SUPER^.Stop();
            nStatusWord.15 := TRUE;
            .gLegacyGlobal := .gOtherGlobal + 1;
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertTrue(findPsi(root, StThisExpr::class.java).isNotEmpty())
        assertEquals(2, findPsi(root, StSuperExpr::class.java).size)
        assertEquals(2, findPsi(root, StGlobalRefExpr::class.java).size)
        val indexExpr = findPsi(root, StIndexAccessExpr::class.java).single()
        // exprList contains receiver + 2 index expressions
        assertEquals(3, indexExpr.exprList.size)
        assertTrue(indexExpr.exprList[1] is StAdditiveExpr)
        assertTrue(indexExpr.exprList[2] is StMultiplicativeExpr)
    }

    @Test
    fun `parses named input, output, negated output, ignored output, ref, positional, and type call arguments`() {
        val code = """
            PROGRAM P_Calls
            fbTon(
                IN := bEnable AND bSensorIn,
                PT := T#1s500ms,
                Q => bMotorOut,
                NOT Q => bNotRunning,
                ET =>
            );
            fbRef(rData REF= stDrive, bFlag := NOT bStop);
            pMem := __NEW(BYTE, 100);
            FC_Positional(1, NOT bFlag, 3.14);
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(3, findPsi(root, StNamedInputArg::class.java).size)
        assertEquals(3, findPsi(root, StNamedOutputArg::class.java).size)
        assertEquals(1, findPsi(root, StNamedRefArg::class.java).size)
    }

    @Test
    fun `parses ADR, REF, SIZEOF on variables and types, type casts, typed literals, and hash enum literals`() {
        val code = """
            PROGRAM P_Builtins
            pTarget := ADR(fSetpoint);
            rAlias := REF(bRunning);
            n1 := SIZEOF(aBuffer);
            n2 := SIZEOF(LREAL);
            n3 := SIZEOF(ARRAY[0..3] OF BYTE);
            n4 := SIZEOF(POINTER TO ST_DriveState);
            f1 := LREAL(n1);
            s1 := STRING(42);
            b1 := BOOL#TRUE;
            s2 := STRING#'hello';
            e1 := E_MachineMode#Auto;
            e2 := GVL.E_MachineMode#Idle;
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertEquals(6, findPsi(root, StBuiltinCallExpr::class.java).size)
        assertEquals(2, findPsi(root, StTypeCastExpr::class.java).size)
        assertEquals(2, findPsi(root, StTypedLiteralExpr::class.java).size)
        assertEquals(2, findPsi(root, StEnumAccessExpr::class.java).size)
    }

    @Test
    fun `parses all literal types, nested block comments, C block comments, and line comments cleanly`() {
        val code = """
            (* outer (* nested *) comment *)
            /* C-style multi-line
               comment */
            PROGRAM P_Literals // trailing line comment
            VAR
                nHex : DWORD := 16#DEAD_BEEF;
                nBin : BYTE := 2#1010_0101;
                nTyped : DINT := DINT#-42;
                fSci : LREAL := LREAL#1.0E-9;
                tDur : TIME := T#1s500ms;
                dtStamp : DT := DT#2026-11-30-12:00:00;
                sSingle : STRING := 'It${'$'}'s ok';
                wsWide : WSTRING := "Wide ${'$'}"text${'$'}"";
                pNull : POINTER TO INT := NULL;
            END_VAR
            %QX0.0 := TRUE;
            %QX0.1 := FALSE;
            END_PROGRAM
        """.trimIndent()

        val root = assertNoParseErrors(code)
        assertTrue(findPsi(root, StLiteralExpr::class.java).size >= 11)
    }

    // =========================================================================
    // 8. Named Elements (StNamedElement / PsiNameIdentifierOwner)
    // =========================================================================

    @Test
    fun `all 13 named declaration PSI types implement StNamedElement and expose accurate name and nameIdentifier`() {
        val code = """
            PROGRAM PRG_One
            VAR
                vProg : INT;
            END_VAR
            END_PROGRAM

            FUNCTION_BLOCK FB_One
            VAR
                vFb : BOOL;
            END_VAR
            METHOD M_One : BOOL
            END_METHOD
            PROPERTY P_One : INT
            GET
            END_GET
            END_PROPERTY
            ACTION A_One:
            END_ACTION
            END_FUNCTION_BLOCK

            FUNCTION FC_One : INT
            END_FUNCTION

            INTERFACE I_One
            END_INTERFACE

            TYPE
                ST_One : STRUCT
                    fStruct : INT;
                END_STRUCT
                U_One : UNION
                    fUnion : DWORD;
                END_UNION
                E_One : (
                    EV_Alpha := 0,
                    EV_Beta := 1
                ) INT;
                T_One : DINT;
            END_TYPE
        """.trimIndent()

        val root = assertNoParseErrors(code)

        val expectedByType: List<Pair<Class<out StNamedElement>, List<String>>> = listOf(
            StProgramDecl::class.java to listOf("PRG_One"),
            StFunctionBlockDecl::class.java to listOf("FB_One"),
            StFunctionDecl::class.java to listOf("FC_One"),
            StInterfaceDecl::class.java to listOf("I_One"),
            StMethodDecl::class.java to listOf("M_One"),
            StPropertyDecl::class.java to listOf("P_One"),
            StActionDecl::class.java to listOf("A_One"),
            StStructTypeDef::class.java to listOf("ST_One"),
            StUnionTypeDef::class.java to listOf("U_One"),
            StEnumTypeDef::class.java to listOf("E_One"),
            StAliasTypeDef::class.java to listOf("T_One"),
            StVarNameDecl::class.java to listOf("vProg", "vFb", "fStruct", "fUnion"),
            StEnumValue::class.java to listOf("EV_Alpha", "EV_Beta"),
        )

        for ((psiClass, expectedNames) in expectedByType) {
            val elements = findPsi(root, psiClass)
            assertEquals(
                expectedNames,
                elements.map { it.name },
                "Unexpected names for ${psiClass.simpleName}",
            )
            for (element in elements) {
                val id = element.nameIdentifier
                assertNotNull(id, "${psiClass.simpleName} must return non-null nameIdentifier")
                assertEquals(element.name, id!!.text)
                assertEquals(StTokenTypes.IDENTIFIER, id.node.elementType)
            }
        }
    }

    @Test
    fun `StNamedElement getTextOffset points to nameIdentifier offset rather than pragma or keyword`() {
        val code = """
            {attribute 'enable_dynamic_creation'}
            FUNCTION_BLOCK PUBLIC FB_OffsetCheck
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = assertNoParseErrors(code)
        val fb = findPsi(root, StFunctionBlockDecl::class.java).single()
        val expectedOffset = code.indexOf("FB_OffsetCheck")
        assertEquals(expectedOffset, fb.nameIdentifier?.textOffset)
        assertEquals(expectedOffset, fb.textOffset)
    }

    // =========================================================================
    // 9. Error Recovery
    // =========================================================================

    @Test
    fun `recovers from missing semicolon and parses subsequent statements cleanly`() {
        val code = """
            PROGRAM P_MissingSemi
            x := 1
            y := 2;
            z := 3;
            END_PROGRAM
        """.trimIndent()

        val root = parseAst(code)
        val errors = collectErrors(root)
        assertTrue(errors.isNotEmpty(), "Expected syntax error for missing semicolon")

        val prg = findPsi(root, StProgramDecl::class.java).single()
        assertEquals("P_MissingSemi", prg.name)
        val assignTargets = findPsi(root, StAssignmentOrCallStmt::class.java).map { it.expr.text }
        assertTrue(assignTargets.contains("x"))
        assertTrue(assignTargets.contains("y"))
        assertTrue(assignTargets.contains("z"))
    }

    @Test
    fun `recovers from unclosed IF inside a method and parses the next method cleanly`() {
        val code = """
            FUNCTION_BLOCK FB_RecoveryIf
            METHOD BrokenMethod : BOOL
                IF bFlag THEN
                    x := 1;
            END_METHOD

            METHOD HealthyMethod : BOOL
                y := 2;
                HealthyMethod := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = parseAst(code)
        val errors = collectErrors(root)
        assertTrue(errors.isNotEmpty(), "Expected syntax error for unclosed IF")

        val fb = findPsi(root, StFunctionBlockDecl::class.java).single()
        assertEquals(listOf("BrokenMethod", "HealthyMethod"), fb.methodDeclList.map { it.name })

        val healthyMethod = fb.methodDeclList[1]
        assertTrue(
            collectErrors(healthyMethod.node).isEmpty(),
            "HealthyMethod after broken method must parse with zero errors",
        )
        assertEquals(2, healthyMethod.statementList.size)
    }

    @Test
    fun `recovers from broken expression inside a method without breaking sibling methods`() {
        val code = """
            FUNCTION_BLOCK FB_RecoveryExpr
            METHOD First : INT
                x := 1 + ;
                y := (2 + 3;
                z := 4;
            END_METHOD

            METHOD Second : INT
                Second := 42;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()

        val root = parseAst(code)
        assertTrue(collectErrors(root).isNotEmpty(), "Expected syntax errors in First method")

        val fb = findPsi(root, StFunctionBlockDecl::class.java).single()
        assertEquals(listOf("First", "Second"), fb.methodDeclList.map { it.name })
        assertTrue(
            collectErrors(fb.methodDeclList[1].node).isEmpty(),
            "Second method must parse cleanly after broken expressions in First",
        )
    }

    @Test
    fun `recovers from broken variable declaration inside VAR block and parses remaining declarations`() {
        val code = """
            PROGRAM P_BrokenVar
            VAR
                a : INT;
                broken : ;
                missingSemi : BOOL
                healthy : LREAL := 3.14;
            END_VAR
            healthy := 1.0;
            END_PROGRAM
        """.trimIndent()

        val root = parseAst(code)
        assertTrue(collectErrors(root).isNotEmpty(), "Expected syntax errors in VAR block")

        val prg = findPsi(root, StProgramDecl::class.java).single()
        val varNames = prg.varBlockList.single().varDeclList.flatMap { it.varNameDeclList }.map { it.name }
        assertTrue(varNames.contains("a"))
        assertTrue(varNames.contains("healthy"))
        assertEquals(1, prg.statementList.size)
    }

    @Test
    fun `recovers from incomplete member access and incomplete CASE branch cleanly`() {
        val code = """
            PROGRAM P_Incomplete
            fbConveyor.
            CASE nState OF
                0:
                    x := 1
                1:
                    y := 2;
            END_CASE
            z := 3;
            END_PROGRAM
        """.trimIndent()

        val root = parseAst(code)
        assertTrue(collectErrors(root).isNotEmpty(), "Expected syntax errors for incomplete member access and missing semicolon")

        val memberExprs = findPsi(root, StMemberAccessExpr::class.java)
        assertTrue(
            memberExprs.any { it.expr.text == "fbConveyor" },
            "Incomplete member access 'fbConveyor.' should still produce a StMemberAccessExpr for completion",
        )

        val cases = findPsi(root, StCaseStmt::class.java)
        assertEquals(1, cases.size)
        assertEquals(2, cases.single().caseBranchList.size)
        assertTrue(
            collectErrors(cases.single().caseBranchList[1].node).isEmpty(),
            "Second CASE branch should parse cleanly after missing semicolon in first branch",
        )
        assertTrue(findPsi(root, StRefExpr::class.java).any { it.text == "z" })
    }
}
