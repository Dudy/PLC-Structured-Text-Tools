package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.lang.reflect.Modifier

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StEditorUxTest {

    private lateinit var fixture: CodeInsightTestFixture

    private data class FoldSnapshot(
        val startOffset: Int,
        val endOffset: Int,
        val text: String,
        val placeholder: String?,
        val collapsedByDefault: Boolean,
    )

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StEditorUxTest",
        )
        fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()
    }

    @AfterAll
    fun tearDownFixture() {
        fixture.tearDown()
    }

    private fun buildFolds(code: String, quick: Boolean = false): List<FoldSnapshot> =
        EdtTestUtil.runInEdtAndGet(
            ThrowableComputable {
                val psiFile = fixture.configureByText(StFileType, code)
                ReadAction.compute<List<FoldSnapshot>, RuntimeException> {
                    assertTrue(psiFile is StFile, "Expected StFile for .st input, got ${psiFile.javaClass.name}")
                    val document = PsiDocumentManager.getInstance(fixture.project).getDocument(psiFile)
                        ?: fixture.editor.document
                    val builder = StFoldingBuilder()
                    val descriptors = builder.buildFoldRegions(psiFile, document, quick)
                    descriptors.map { descriptor ->
                        assertTrue(
                            descriptor.range.startOffset >= 0 && descriptor.range.endOffset <= document.textLength,
                            "Fold range ${descriptor.range} must be within document bounds 0..${document.textLength}",
                        )
                        assertTrue(
                            descriptor.range.length > 0,
                            "Fold range must be non-empty: ${descriptor.range}",
                        )
                        assertTrue(
                            document.getLineNumber(descriptor.range.startOffset) <
                                document.getLineNumber(descriptor.range.endOffset),
                            "Fold range must span multiple lines: ${descriptor.range}",
                        )
                        FoldSnapshot(
                            startOffset = descriptor.range.startOffset,
                            endOffset = descriptor.range.endOffset,
                            text = document.getText(descriptor.range),
                            placeholder = descriptor.placeholderText ?: builder.getPlaceholderText(descriptor.element),
                            collapsedByDefault = builder.isCollapsedByDefault(descriptor.element),
                        )
                    }
                }
            },
        )

    private fun loadProjectedFixture(fileName: String): String {
        val bytes = javaClass.getResourceAsStream("/fixtures/$fileName")?.use { it.readAllBytes() }
            ?: error("Missing fixture resource: /fixtures/$fileName")
        val model = TcXmlParser.parseBytes(bytes, fileName = fileName)
        return TcStProjector.project(model).stText
    }

    // =========================================================================
    // 1. Syntax Highlighter & Factory
    // =========================================================================

    @Test
    fun `syntax highlighter factory returns StSyntaxHighlighter with StLexerAdapter and themed keys`() {
        val highlighter = StSyntaxHighlighterFactory().getSyntaxHighlighter(null, null)
        assertTrue(highlighter is StSyntaxHighlighter)
        assertTrue(highlighter.highlightingLexer is StLexerAdapter)

        val allKeys = listOf(
            StSyntaxHighlighter.KEYWORD,
            StSyntaxHighlighter.CONSTANT,
            StSyntaxHighlighter.BUILTIN_TYPE,
            StSyntaxHighlighter.NUMBER,
            StSyntaxHighlighter.TIME_LITERAL,
            StSyntaxHighlighter.STRING,
            StSyntaxHighlighter.DIRECT_ADDRESS,
            StSyntaxHighlighter.PRAGMA,
            StSyntaxHighlighter.LINE_COMMENT,
            StSyntaxHighlighter.BLOCK_COMMENT,
            StSyntaxHighlighter.OPERATOR,
            StSyntaxHighlighter.PARENTHESES,
            StSyntaxHighlighter.BRACKETS,
            StSyntaxHighlighter.COMMA,
            StSyntaxHighlighter.SEMICOLON,
            StSyntaxHighlighter.DOT,
            StSyntaxHighlighter.IDENTIFIER,
            StSyntaxHighlighter.BAD_CHARACTER,
        )
        assertEquals(allKeys.size, allKeys.map { it.externalName }.toSet().size, "External key names must be unique")
        for (key in allKeys) {
            assertTrue(key.externalName.startsWith("TWINCAT_ST_"), "Unexpected external name: ${key.externalName}")
            assertNotNull(key.fallbackAttributeKey, "Key ${key.externalName} must declare a theme fallback")
        }
        assertSame(DefaultLanguageHighlighterColors.KEYWORD, StSyntaxHighlighter.KEYWORD.fallbackAttributeKey)
        assertSame(HighlighterColors.BAD_CHARACTER, StSyntaxHighlighter.BAD_CHARACTER.fallbackAttributeKey)
    }

    @Test
    fun `syntax highlighter maps keywords, boolean or null constants, and built-in types distinctly`() {
        val highlighter = StSyntaxHighlighter()
        val constants = setOf(StTokenTypes.KW_TRUE, StTokenTypes.KW_FALSE, StTokenTypes.KW_NULL)
        val builtinTypes = setOf(StTokenTypes.BUILTIN_TYPE, StTokenTypes.KW_STRING, StTokenTypes.KW_WSTRING)

        for (keyword in StTokenSets.KEYWORDS.types) {
            val expected = when (keyword) {
                in constants -> StSyntaxHighlighter.CONSTANT
                in builtinTypes -> StSyntaxHighlighter.BUILTIN_TYPE
                else -> StSyntaxHighlighter.KEYWORD
            }
            assertArrayEquals(
                arrayOf(expected),
                highlighter.getTokenHighlights(keyword),
                "Unexpected highlight key for $keyword",
            )
        }

        for (typeToken in builtinTypes) {
            assertArrayEquals(
                arrayOf(StSyntaxHighlighter.BUILTIN_TYPE),
                highlighter.getTokenHighlights(typeToken),
                "Built-in type token $typeToken must map to BUILTIN_TYPE",
            )
        }
    }

    @Test
    fun `syntax highlighter maps every token family and covers all registered StTokenTypes`() {
        val highlighter = StSyntaxHighlighter()

        assertArrayEquals(arrayOf(StSyntaxHighlighter.NUMBER), highlighter.getTokenHighlights(StTokenTypes.INT_LITERAL))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.NUMBER), highlighter.getTokenHighlights(StTokenTypes.REAL_LITERAL))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.TIME_LITERAL), highlighter.getTokenHighlights(StTokenTypes.TIME_LITERAL))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.STRING), highlighter.getTokenHighlights(StTokenTypes.STRING_LITERAL))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.STRING), highlighter.getTokenHighlights(StTokenTypes.WSTRING_LITERAL))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.DIRECT_ADDRESS), highlighter.getTokenHighlights(StTokenTypes.DIRECT_ADDRESS))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.PRAGMA), highlighter.getTokenHighlights(StTokenTypes.PRAGMA))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.LINE_COMMENT), highlighter.getTokenHighlights(StTokenTypes.LINE_COMMENT))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.BLOCK_COMMENT), highlighter.getTokenHighlights(StTokenTypes.BLOCK_COMMENT))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.PARENTHESES), highlighter.getTokenHighlights(StTokenTypes.LPAREN))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.PARENTHESES), highlighter.getTokenHighlights(StTokenTypes.RPAREN))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.BRACKETS), highlighter.getTokenHighlights(StTokenTypes.LBRACKET))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.BRACKETS), highlighter.getTokenHighlights(StTokenTypes.RBRACKET))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.COMMA), highlighter.getTokenHighlights(StTokenTypes.COMMA))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.SEMICOLON), highlighter.getTokenHighlights(StTokenTypes.SEMICOLON))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.DOT), highlighter.getTokenHighlights(StTokenTypes.DOT))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.IDENTIFIER), highlighter.getTokenHighlights(StTokenTypes.IDENTIFIER))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.OPERATOR), highlighter.getTokenHighlights(StTokenTypes.COLON))
        assertArrayEquals(arrayOf(StSyntaxHighlighter.BAD_CHARACTER), highlighter.getTokenHighlights(TokenType.BAD_CHARACTER))
        assertEquals(0, highlighter.getTokenHighlights(TokenType.WHITE_SPACE).size)

        for (operator in StTokenSets.OPERATORS.types) {
            assertArrayEquals(
                arrayOf(StSyntaxHighlighter.OPERATOR),
                highlighter.getTokenHighlights(operator),
                "Operator token $operator must map to OPERATOR",
            )
        }

        // Every single @JvmField token in StTokenTypes must be highlighted
        val tokenFields = StTokenTypes::class.java.fields.filter { field ->
            Modifier.isStatic(field.modifiers) && IElementType::class.java.isAssignableFrom(field.type)
        }
        assertTrue(tokenFields.size >= 120)
        for (field in tokenFields) {
            val token = field.get(null) as IElementType
            assertTrue(
                highlighter.getTokenHighlights(token).isNotEmpty(),
                "StTokenTypes.${field.name} must have a non-empty highlight mapping",
            )
        }
    }

    @Test
    fun `syntax highlighter tokenizes and highlights realistic TwinCAT ST code including bad characters`() {
        val highlighter = StSyntaxHighlighter()
        val lexer = highlighter.highlightingLexer
        val snippet = """
            {attribute 'qualified_only'}
            // line comment
            (* nested (* comment *) *)
            bIn AT %IX0.0 : BOOL := TRUE;
            tWait : TIME := T#500ms;
            sName : STRING(16) := 'Motor';
            nHex : WORD := 16#FF;
            @
        """.trimIndent()

        lexer.start(snippet)
        val highlightsByText = LinkedHashMap<String, List<TextAttributesKey>>()
        while (lexer.tokenType != null) {
            val tokenType = lexer.tokenType!!
            val text = lexer.tokenText
            if (tokenType != TokenType.WHITE_SPACE) {
                highlightsByText[text] = highlighter.getTokenHighlights(tokenType).toList()
            }
            lexer.advance()
        }

        assertEquals(listOf(StSyntaxHighlighter.PRAGMA), highlightsByText["{attribute 'qualified_only'}"])
        assertEquals(listOf(StSyntaxHighlighter.LINE_COMMENT), highlightsByText["// line comment"])
        assertEquals(listOf(StSyntaxHighlighter.BLOCK_COMMENT), highlightsByText["(* nested (* comment *) *)"])
        assertEquals(listOf(StSyntaxHighlighter.DIRECT_ADDRESS), highlightsByText["%IX0.0"])
        assertEquals(listOf(StSyntaxHighlighter.BUILTIN_TYPE), highlightsByText["BOOL"])
        assertEquals(listOf(StSyntaxHighlighter.BUILTIN_TYPE), highlightsByText["STRING"])
        assertEquals(listOf(StSyntaxHighlighter.CONSTANT), highlightsByText["TRUE"])
        assertEquals(listOf(StSyntaxHighlighter.TIME_LITERAL), highlightsByText["T#500ms"])
        assertEquals(listOf(StSyntaxHighlighter.STRING), highlightsByText["'Motor'"])
        assertEquals(listOf(StSyntaxHighlighter.NUMBER), highlightsByText["16#FF"])
        assertEquals(listOf(StSyntaxHighlighter.BAD_CHARACTER), highlightsByText["@"])
    }

    // =========================================================================
    // 2. Color Settings Page
    // =========================================================================

    @Test
    fun `color settings page exposes icon, highlighter, display name, and all attribute descriptors`() {
        val page = StColorSettingsPage()
        assertSame(TcIcons.ST_FILE, page.icon)
        assertTrue(page.highlighter is StSyntaxHighlighter)
        assertEquals(StLanguage.displayName, page.displayName)
        assertEquals(0, page.colorDescriptors.size)
        assertNull(page.additionalHighlightingTagToDescriptorMap)

        val descriptors = page.attributeDescriptors
        assertEquals(18, descriptors.size)
        assertTrue(descriptors.all { it.displayName.isNotBlank() })
        assertEquals(descriptors.size, descriptors.map { it.key }.toSet().size, "Descriptor keys must be unique")

        val expectedKeys = setOf(
            StSyntaxHighlighter.KEYWORD,
            StSyntaxHighlighter.CONSTANT,
            StSyntaxHighlighter.BUILTIN_TYPE,
            StSyntaxHighlighter.NUMBER,
            StSyntaxHighlighter.TIME_LITERAL,
            StSyntaxHighlighter.STRING,
            StSyntaxHighlighter.DIRECT_ADDRESS,
            StSyntaxHighlighter.PRAGMA,
            StSyntaxHighlighter.LINE_COMMENT,
            StSyntaxHighlighter.BLOCK_COMMENT,
            StSyntaxHighlighter.OPERATOR,
            StSyntaxHighlighter.PARENTHESES,
            StSyntaxHighlighter.BRACKETS,
            StSyntaxHighlighter.COMMA,
            StSyntaxHighlighter.SEMICOLON,
            StSyntaxHighlighter.DOT,
            StSyntaxHighlighter.IDENTIFIER,
            StSyntaxHighlighter.BAD_CHARACTER,
        )
        assertEquals(expectedKeys, descriptors.map { it.key }.toSet())
    }

    @Test
    fun `color settings page demo text showcases TwinCAT 3_1 syntax and lexes and parses cleanly`() {
        val page = StColorSettingsPage()
        val demoText = page.demoText

        val expectedSnippets = listOf(
            "{attribute 'qualified_only'}",
            "FUNCTION_BLOCK",
            "VAR_INPUT",
            "AT %IX0.0",
            "T#500ms",
            "LTIME#1s",
            "16#FF",
            "IF ",
            "END_IF",
            "METHOD",
            "END_METHOD",
            "(*",
            "//",
        )
        for (snippet in expectedSnippets) {
            assertTrue(demoText.contains(snippet), "Demo text must showcase '$snippet'")
        }

        // Lex demo text and confirm zero BAD_CHARACTERs and full attribute coverage
        val highlighter = page.highlighter
        val lexer = highlighter.highlightingLexer
        lexer.start(demoText)
        val observedKeys = HashSet<TextAttributesKey>()
        while (lexer.tokenType != null) {
            val tokenType = lexer.tokenType!!
            assertFalse(
                tokenType == TokenType.BAD_CHARACTER,
                "Demo text must not contain BAD_CHARACTER: '${lexer.tokenText}'",
            )
            observedKeys.addAll(highlighter.getTokenHighlights(tokenType))
            lexer.advance()
        }

        val expectedDemoKeys = setOf(
            StSyntaxHighlighter.KEYWORD,
            StSyntaxHighlighter.CONSTANT,
            StSyntaxHighlighter.BUILTIN_TYPE,
            StSyntaxHighlighter.NUMBER,
            StSyntaxHighlighter.TIME_LITERAL,
            StSyntaxHighlighter.STRING,
            StSyntaxHighlighter.DIRECT_ADDRESS,
            StSyntaxHighlighter.PRAGMA,
            StSyntaxHighlighter.LINE_COMMENT,
            StSyntaxHighlighter.BLOCK_COMMENT,
            StSyntaxHighlighter.OPERATOR,
            StSyntaxHighlighter.PARENTHESES,
            StSyntaxHighlighter.BRACKETS,
            StSyntaxHighlighter.COMMA,
            StSyntaxHighlighter.SEMICOLON,
            StSyntaxHighlighter.DOT,
            StSyntaxHighlighter.IDENTIFIER,
        )
        assertEquals(expectedDemoKeys, observedKeys, "Demo text should exercise every non-error highlight category")

        // Parse demo text into PSI and verify zero syntax errors
        val parseErrors = EdtTestUtil.runInEdtAndGet(
            ThrowableComputable {
                val psiFile = fixture.configureByText(StFileType, demoText)
                ReadAction.compute<List<String>, RuntimeException> {
                    PsiTreeUtil.findChildrenOfType(psiFile, PsiErrorElement::class.java)
                        .map { "${it.textOffset}: ${it.errorDescription}" }
                }
            },
        )
        assertTrue(parseErrors.isEmpty(), "Demo text must parse cleanly, but had errors: $parseErrors")
    }

    // =========================================================================
    // 3. Brace Matcher
    // =========================================================================

    @Test
    fun `brace matcher defines delimiter pairs and all structural TwinCAT ST block pairs`() {
        val matcher = StBraceMatcher()
        val pairs = matcher.pairs

        val expectedNonStructural = listOf(
            StTokenTypes.LPAREN to StTokenTypes.RPAREN,
            StTokenTypes.LBRACKET to StTokenTypes.RBRACKET,
        )
        val expectedStructural = listOf(
            StTokenTypes.KW_VAR to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_INPUT to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_OUTPUT to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_IN_OUT to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_TEMP to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_STAT to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_INST to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_GLOBAL to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_EXTERNAL to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_VAR_CONSTANT to StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_IF to StTokenTypes.KW_END_IF,
            StTokenTypes.KW_CASE to StTokenTypes.KW_END_CASE,
            StTokenTypes.KW_FOR to StTokenTypes.KW_END_FOR,
            StTokenTypes.KW_WHILE to StTokenTypes.KW_END_WHILE,
            StTokenTypes.KW_REPEAT to StTokenTypes.KW_END_REPEAT,
            StTokenTypes.KW_TYPE to StTokenTypes.KW_END_TYPE,
            StTokenTypes.KW_STRUCT to StTokenTypes.KW_END_STRUCT,
            StTokenTypes.KW_UNION to StTokenTypes.KW_END_UNION,
            StTokenTypes.KW_PROGRAM to StTokenTypes.KW_END_PROGRAM,
            StTokenTypes.KW_FUNCTION_BLOCK to StTokenTypes.KW_END_FUNCTION_BLOCK,
            StTokenTypes.KW_FUNCTION to StTokenTypes.KW_END_FUNCTION,
            StTokenTypes.KW_INTERFACE to StTokenTypes.KW_END_INTERFACE,
            StTokenTypes.KW_METHOD to StTokenTypes.KW_END_METHOD,
            StTokenTypes.KW_PROPERTY to StTokenTypes.KW_END_PROPERTY,
            StTokenTypes.KW_GET to StTokenTypes.KW_END_GET,
            StTokenTypes.KW_SET to StTokenTypes.KW_END_SET,
            StTokenTypes.KW_ACTION to StTokenTypes.KW_END_ACTION,
        )

        assertEquals(expectedNonStructural.size + expectedStructural.size, pairs.size)
        val pairMap = pairs.associate { (it.leftBraceType to it.rightBraceType) to it.isStructural }
        assertEquals(pairs.size, pairMap.size, "Brace pairs must not contain duplicate entries")

        for (pair in expectedNonStructural) {
            assertEquals(false, pairMap[pair], "Expected non-structural delimiter pair $pair")
        }
        for (pair in expectedStructural) {
            assertEquals(true, pairMap[pair], "Expected structural block pair $pair")
        }
    }

    @Test
    fun `brace matcher checks auto-brace context allowance and resolves code construct starts`() {
        val matcher = StBraceMatcher()

        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, null))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, TokenType.WHITE_SPACE))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.LINE_COMMENT))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.BLOCK_COMMENT))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.RPAREN))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LBRACKET, StTokenTypes.RBRACKET))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.SEMICOLON))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.COMMA))
        assertTrue(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.PLUS))

        assertFalse(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.IDENTIFIER))
        assertFalse(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.INT_LITERAL))
        assertFalse(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.STRING_LITERAL))
        assertFalse(matcher.isPairedBracesAllowedBeforeType(StTokenTypes.LPAREN, StTokenTypes.KW_IF))

        val code = """
            TYPE ST_Drive :
            STRUCT
                bOk : BOOL;
            END_STRUCT
            END_TYPE

            TYPE U_Raw :
            UNION
                nWord : WORD;
            END_UNION
            END_TYPE

            TYPE E_Mode :
            (
                Idle := 0,
                Run := 1
            );
            END_TYPE

            PROGRAM P_Main
            IF TRUE THEN
                ;
            END_IF
            END_PROGRAM
        """.trimIndent()

        EdtTestUtil.runInEdtAndWait(
            com.intellij.util.ThrowableRunnable {
                val psiFile = fixture.configureByText(StFileType, code)
                ReadAction.run<RuntimeException> {
                    assertEquals(
                        code.indexOf("ST_Drive"),
                        matcher.getCodeConstructStart(psiFile, code.indexOf("STRUCT")),
                    )
                    assertEquals(
                        code.indexOf("U_Raw"),
                        matcher.getCodeConstructStart(psiFile, code.indexOf("UNION")),
                    )
                    assertEquals(
                        code.indexOf("E_Mode"),
                        matcher.getCodeConstructStart(psiFile, code.indexOf("(")),
                    )
                    val ifOffset = code.indexOf("IF TRUE")
                    assertEquals(ifOffset, matcher.getCodeConstructStart(psiFile, ifOffset))
                    // Out-of-bounds offsets must return safely without throwing
                    assertEquals(-1, matcher.getCodeConstructStart(psiFile, -1))
                    assertEquals(code.length + 5, matcher.getCodeConstructStart(psiFile, code.length + 5))
                }
            },
        )
    }

    // =========================================================================
    // 4. Commenter
    // =========================================================================

    @Test
    fun `commenter defines IEC 61131-3 line and block comment prefixes and suffixes`() {
        val commenter = StCommenter()
        assertEquals("//", commenter.lineCommentPrefix)
        assertEquals("(*", commenter.blockCommentPrefix)
        assertEquals("*)", commenter.blockCommentSuffix)
        assertNull(commenter.commentedBlockCommentPrefix)
        assertNull(commenter.commentedBlockCommentSuffix)
    }

    // =========================================================================
    // 5. Folding Builder
    // =========================================================================

    @Test
    fun `folding builder is DumbAware and folds all multi-line VAR block variants with placeholders`() {
        assertTrue(DumbAware::class.java.isAssignableFrom(StFoldingBuilder::class.java))

        val code = """
            {attribute 'qualified_only'}
            VAR_GLOBAL CONSTANT
                MAX_SPEED : LREAL := 10.0;
            END_VAR

            FUNCTION_BLOCK FB_Vars
            VAR_INPUT
                bStart : BOOL;
            END_VAR
            VAR_OUTPUT
                bReady : BOOL;
            END_VAR
            VAR_IN_OUT
                nCounter : DINT;
            END_VAR
            VAR_TEMP
                nTmp : INT;
            END_VAR
            VAR_STAT
                nCalls : UDINT;
            END_VAR
            VAR_INST
                bLatched : BOOL;
            END_VAR
            VAR_EXTERNAL
                gFlag : BOOL;
            END_VAR
            VAR_CONSTANT
                PI_APPROX : REAL := 3.14;
            END_VAR
            VAR RETAIN
                nSaved : DINT;
            END_VAR
            END_FUNCTION_BLOCK
        """.trimIndent()

        val folds = buildFolds(code)
        val expectedPlaceholders = listOf(
            "VAR_GLOBAL ...",
            "VAR_INPUT ...",
            "VAR_OUTPUT ...",
            "VAR_IN_OUT ...",
            "VAR_TEMP ...",
            "VAR_STAT ...",
            "VAR_INST ...",
            "VAR_EXTERNAL ...",
            "VAR_CONSTANT ...",
            "VAR ...",
        )
        for (expected in expectedPlaceholders) {
            val fold = folds.firstOrNull { it.placeholder == expected }
            assertNotNull(fold, "Expected fold with placeholder '$expected' in ${folds.map { it.placeholder }}")
            assertTrue(fold!!.text.endsWith("END_VAR"), "VAR fold must end with END_VAR: ${fold.text}")
            assertFalse(fold.text.startsWith("{attribute"), "Leading pragma must remain outside VAR fold")
            assertFalse(fold.collapsedByDefault)
        }
    }

    @Test
    fun `folding builder folds METHOD, PROPERTY, GET, SET, ACTION, and POU declarations`() {
        val code = """
            FUNCTION_BLOCK FB_Drive
            {attribute 'monitoring' := 'call'}
            METHOD PUBLIC Start : BOOL
            VAR_INPUT
                fSpeed : LREAL;
            END_VAR
            Start := TRUE;
            END_METHOD

            PROPERTY PUBLIC TargetSpeed : LREAL
            GET
            VAR
                fTmp : LREAL;
            END_VAR
            TargetSpeed := fTmp;
            END_GET
            SET
            VAR
                fClamped : LREAL;
            END_VAR
            fClamped := TargetSpeed;
            END_SET
            END_PROPERTY

            ACTION Act_Stop:
                ;
            END_ACTION
            END_FUNCTION_BLOCK
        """.trimIndent()

        val folds = buildFolds(code)
        val byPlaceholder = folds.associateBy { it.placeholder }

        assertTrue(byPlaceholder["FUNCTION_BLOCK FB_Drive ..."]!!.text.startsWith("FUNCTION_BLOCK"))
        assertTrue(byPlaceholder["FUNCTION_BLOCK FB_Drive ..."]!!.text.endsWith("END_FUNCTION_BLOCK"))

        val methodFold = byPlaceholder["METHOD Start ..."]
        assertNotNull(methodFold)
        assertTrue(methodFold!!.text.startsWith("METHOD PUBLIC Start"))
        assertTrue(methodFold.text.endsWith("END_METHOD"))

        val propFold = byPlaceholder["PROPERTY TargetSpeed ..."]
        assertNotNull(propFold)
        assertTrue(propFold!!.text.startsWith("PROPERTY PUBLIC TargetSpeed"))
        assertTrue(propFold.text.endsWith("END_PROPERTY"))

        val getFold = byPlaceholder["GET ..."]
        assertNotNull(getFold)
        assertTrue(getFold!!.text.startsWith("GET"))
        assertTrue(getFold.text.endsWith("END_GET"))

        val setFold = byPlaceholder["SET ..."]
        assertNotNull(setFold)
        assertTrue(setFold!!.text.startsWith("SET"))
        assertTrue(setFold.text.endsWith("END_SET"))

        val actionFold = byPlaceholder["ACTION Act_Stop ..."]
        assertNotNull(actionFold)
        assertTrue(actionFold!!.text.startsWith("ACTION Act_Stop"))
        assertTrue(actionFold.text.endsWith("END_ACTION"))
    }

    @Test
    fun `folding builder folds TYPE, STRUCT, UNION, and multi-line ENUM value lists`() {
        val code = """
            TYPE ST_Drive :
            STRUCT
                bEnabled : BOOL;
                fVelocity : LREAL;
            END_STRUCT
            END_TYPE

            TYPE U_Bytes :
            UNION
                nDword : DWORD;
                aBytes : ARRAY[0..3] OF BYTE;
            END_UNION
            END_TYPE

            TYPE E_State :
            (
                Idle := 0,
                Running := 1,
                Fault := 2
            ) UINT;
            END_TYPE
        """.trimIndent()

        val folds = buildFolds(code)
        assertEquals(3, folds.count { it.placeholder == "TYPE ..." })

        val structFold = folds.firstOrNull { it.placeholder == "STRUCT ..." }
        assertNotNull(structFold)
        assertTrue(structFold!!.text.startsWith("STRUCT") && structFold.text.endsWith("END_STRUCT"))

        val unionFold = folds.firstOrNull { it.placeholder == "UNION ..." }
        assertNotNull(unionFold)
        assertTrue(unionFold!!.text.startsWith("UNION") && unionFold.text.endsWith("END_UNION"))

        val enumFold = folds.firstOrNull { it.placeholder == "(...)" }
        assertNotNull(enumFold)
        assertTrue(enumFold!!.text.startsWith("(") && enumFold.text.endsWith(")"))
        assertTrue(enumFold.text.contains("Idle") && enumFold.text.contains("Fault"))
    }

    @Test
    fun `folding builder folds multi-line IF, CASE, FOR, WHILE, and REPEAT control-flow blocks`() {
        val code = """
            PROGRAM P_Flow
            IF bReady THEN
                x := 1;
            ELSIF bReset THEN
                x := 0;
            ELSE
                x := -1;
            END_IF

            CASE nMode OF
                0:
                    x := 10;
                1, 2:
                    x := 20;
            ELSE
                x := 99;
            END_CASE

            FOR i := 0 TO 10 BY 2 DO
                sum := sum + i;
            END_FOR

            WHILE nCount > 0 DO
                nCount := nCount - 1;
            END_WHILE

            REPEAT
                nStep := nStep + 1;
            UNTIL nStep >= 5
            END_REPEAT
            END_PROGRAM
        """.trimIndent()

        val folds = buildFolds(code)
        val expected = mapOf(
            "IF ..." to ("IF" to "END_IF"),
            "CASE ..." to ("CASE" to "END_CASE"),
            "FOR ..." to ("FOR" to "END_FOR"),
            "WHILE ..." to ("WHILE" to "END_WHILE"),
            "REPEAT ..." to ("REPEAT" to "END_REPEAT"),
        )
        for ((placeholder, delimiters) in expected) {
            val fold = folds.firstOrNull { it.placeholder == placeholder }
            assertNotNull(fold, "Expected fold '$placeholder' in ${folds.map { it.placeholder }}")
            assertTrue(fold!!.text.startsWith(delimiters.first), "Expected start '${delimiters.first}' for $placeholder")
            assertTrue(fold.text.endsWith(delimiters.second), "Expected end '${delimiters.second}' for $placeholder")
        }
    }

    @Test
    fun `folding builder folds multi-line IEC and C-style block comments while skipping single-line comments`() {
        val code = """
            (* Multi-line IEC comment
               (* nested comment inside *)
               end line *)
            /* Multi-line C-style
               block comment */
            (* Single-line IEC comment *)
            /* Single-line C comment */
            // Line comment 1
            // Line comment 2
            PROGRAM P_Comments
            END_PROGRAM
        """.trimIndent()

        val folds = buildFolds(code)
        val iecCommentFold = folds.firstOrNull { it.placeholder == "(* ... *)" }
        assertNotNull(iecCommentFold)
        assertTrue(iecCommentFold!!.text.contains("nested comment inside"))

        val cCommentFold = folds.firstOrNull { it.placeholder == "/* ... */" }
        assertNotNull(cCommentFold)
        assertTrue(cCommentFold!!.text.contains("Multi-line C-style"))

        assertEquals(1, folds.count { it.placeholder == "(* ... *)" }, "Single-line IEC comment must not fold")
        assertEquals(1, folds.count { it.placeholder == "/* ... */" }, "Single-line C comment must not fold")
    }

    @Test
    fun `folding builder folds named, unquoted, nameless, nested, and struct-field region pragmas`() {
        val code = """
            TYPE ST_Thermal :
            STRUCT
                {region 'Thermal Fields'}
                fTempC : REAL;
                fLimitC : REAL;
                {endregion}
            END_STRUCT
            END_TYPE

            PROGRAM P_Regions
            {region 'Outer'}
                {region "Inner"}
                x := 1;
                {endregion}
                {region Initialization}
                y := 2;
                {endregion}
                {region}
                z := 3;
                {endregion}
            {endregion}
            {region 'SingleLine'} w := 4; {endregion}
            END_PROGRAM
        """.trimIndent()

        val folds = buildFolds(code)
        val byPlaceholder = folds.associateBy { it.placeholder }

        val thermal = byPlaceholder["{region 'Thermal Fields'} ..."]
        assertNotNull(thermal)
        assertTrue(thermal!!.text.startsWith("{region 'Thermal Fields'}"))
        assertTrue(thermal.text.endsWith("{endregion}"))
        assertTrue(thermal.text.contains("fTempC"))

        val outer = byPlaceholder["{region 'Outer'} ..."]
        assertNotNull(outer)
        assertTrue(outer!!.text.contains("{region \"Inner\"}"))
        assertTrue(outer.text.contains("z := 3;"))

        val inner = byPlaceholder["{region 'Inner'} ..."]
        assertNotNull(inner)
        assertTrue(inner!!.startOffset > outer.startOffset && inner.endOffset < outer.endOffset)

        val unquoted = byPlaceholder["{region 'Initialization'} ..."]
        assertNotNull(unquoted)
        assertTrue(unquoted!!.text.contains("y := 2;"))

        val nameless = byPlaceholder["{region} ..."]
        assertNotNull(nameless)
        assertTrue(nameless!!.text.contains("z := 3;"))

        assertNull(byPlaceholder["{region 'SingleLine'} ..."], "Single-line region must not fold")
    }

    @Test
    fun `folding builder skips single-line blocks and never throws on empty or malformed ST code`() {
        // Single-line constructs must produce zero folds
        val singleLineCode = """
            PROGRAM P_OneLine VAR x : INT; END_VAR IF TRUE THEN x := 1; END_IF FOR i := 0 TO 1 DO x := i; END_FOR WHILE FALSE DO x := 2; END_WHILE REPEAT x := 3; UNTIL TRUE END_REPEAT (* inline *) END_PROGRAM
        """.trimIndent()
        assertTrue(buildFolds(singleLineCode).isEmpty(), "Single-line ST constructs must not produce fold regions")

        // Empty and whitespace-only inputs
        assertTrue(buildFolds("").isEmpty())
        assertTrue(buildFolds("   \n\t\n  ").isEmpty())

        // Severely malformed code with unclosed blocks, stray endregion, unclosed region, and bad chars
        val malformedCode = """
            {endregion}
            {region 'UnclosedRegion'}
            FUNCTION_BLOCK FB_Broken
            VAR
                broken : ;
                ok : INT;
            END_VAR
            IF bFlag THEN
                x := 1 + @;
            {region 'ValidRegion'}
            y := 2;
            {endregion}
            (* unclosed comment
               still going
        """.trimIndent()

        val malformedFolds = buildFolds(malformedCode)
        // Must not throw, and valid complete blocks inside malformed code should still fold cleanly
        assertTrue(malformedFolds.any { it.placeholder == "VAR ..." })
        assertTrue(malformedFolds.any { it.placeholder == "{region 'ValidRegion'} ..." })
        assertTrue(malformedFolds.any { it.placeholder == "(* ... *)" })
        assertFalse(malformedFolds.any { it.placeholder == "{region 'UnclosedRegion'} ..." })
        assertFalse(malformedFolds.any { it.placeholder == "IF ..." })
    }

    @Test
    fun `folding builder produces consistent results in quick and full modes across TwinCAT XML fixtures`() {
        val fixtures = listOf(
            "FB_Conveyor.TcPOU",
            "ST_DriveState.TcDUT",
            "E_MachineMode.TcDUT",
            "U_RawBytes.TcDUT",
            "GVL_Plant.TcGVL",
        )
        for (fixtureName in fixtures) {
            val projectedSt = loadProjectedFixture(fixtureName)
            val fullFolds = buildFolds(projectedSt, quick = false)
            val quickFolds = buildFolds(projectedSt, quick = true)
            assertTrue(fullFolds.isNotEmpty(), "Expected at least one fold region for $fixtureName")
            assertEquals(fullFolds, quickFolds, "Quick and full folding results must match for $fixtureName")
            assertTrue(fullFolds.all { !it.placeholder.isNullOrBlank() })
            assertTrue(fullFolds.all { !it.collapsedByDefault })
        }
    }
}
