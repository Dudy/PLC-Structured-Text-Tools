package de.podolak.tools.twincat.st.lexer

import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.psi.StElementType
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenType
import de.podolak.tools.twincat.st.psi.StTokenTypes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory

class StLexerTest {

    private data class LexedToken(
        val type: IElementType,
        val text: String,
        val start: Int,
        val end: Int,
    )

    private fun tokenize(input: String, includeWhitespace: Boolean = false): List<LexedToken> {
        val lexer = StLexerAdapter()
        lexer.start(input)
        val tokens = mutableListOf<LexedToken>()
        var expectedStart = 0
        var guard = 0
        val maxIterations = input.length + 16

        while (true) {
            val type = lexer.tokenType ?: break
            assertTrue(
                ++guard <= maxIterations,
                "Lexer exceeded iteration guard ($maxIterations) at offset ${lexer.tokenStart} on input: $input",
            )
            val start = lexer.tokenStart
            val end = lexer.tokenEnd
            assertEquals(expectedStart, start, "Expected contiguous token start")
            assertTrue(end > start, "Expected non-empty token for $type at $start")
            val text = input.substring(start, end)
            assertEquals(text, lexer.tokenText)
            expectedStart = end

            if (includeWhitespace || type != TokenType.WHITE_SPACE) {
                tokens += LexedToken(type, text, start, end)
            }
            lexer.advance()
        }

        assertEquals(input.length, expectedStart, "Lexer did not consume entire input")
        assertEquals(0, lexer.state, "Lexer should always end in YYINITIAL (state 0)")
        return tokens
    }

    private fun tokenTypes(input: String): List<IElementType> = tokenize(input).map { it.type }

    @Test
    fun `token types, element types, registry factory, and token sets satisfy WP-10 contract`() {
        val customElement = StElementType("ST_ASSIGNMENT_STATEMENT")
        assertSame(StLanguage, customElement.language)
        assertSame(StLanguage, StTokenTypes.KW_PROGRAM.language)
        assertTrue(StTokenTypes.KW_PROGRAM is StTokenType)
        assertEquals("StTokenType.KW_PROGRAM", StTokenTypes.KW_PROGRAM.toString())

        // Canonical name lookup returns exact @JvmField singletons
        assertSame(StTokenTypes.KW_PROGRAM, StTokenTypes.getTokenType("KW_PROGRAM"))
        assertSame(StTokenTypes.KW_FUNCTION_BLOCK, StTokenTypes.getTokenType("KW_FUNCTION_BLOCK"))
        assertSame(StTokenTypes.KW_VAR_IN_OUT, StTokenTypes.getTokenType("KW_VAR_IN_OUT"))
        assertSame(StTokenTypes.BUILTIN_TYPE, StTokenTypes.getTokenType("BUILTIN_TYPE"))
        assertSame(StTokenTypes.INT_LITERAL, StTokenTypes.getTokenType("INT_LITERAL"))
        assertSame(StTokenTypes.ASSIGN, StTokenTypes.getTokenType("ASSIGN"))
        assertSame(StTokenTypes.REF_ASSIGN, StTokenTypes.getTokenType("REF_ASSIGN"))
        assertSame(StTokenTypes.IDENTIFIER, StTokenTypes.getTokenType("IDENTIFIER"))

        // Literal keyword / operator alias lookup also resolves to identical singletons
        assertSame(StTokenTypes.KW_PROGRAM, StTokenTypes.getTokenType("PROGRAM"))
        assertSame(StTokenTypes.KW_PROGRAM, StTokenTypes.getTokenType("program"))
        assertSame(StTokenTypes.KW_END_IF, StTokenTypes.getTokenType("END_IF"))
        assertSame(StTokenTypes.ASSIGN, StTokenTypes.getTokenType(":="))
        assertSame(StTokenTypes.OUTPUT_ASSIGN, StTokenTypes.getTokenType("=>"))
        assertSame(StTokenTypes.REF_ASSIGN, StTokenTypes.getTokenType("REF="))
        assertSame(StTokenTypes.REF_ASSIGN, StTokenTypes.getTokenType("ref="))
        assertSame(StTokenTypes.RANGE, StTokenTypes.getTokenType(".."))
        assertSame(StTokenTypes.POWER, StTokenTypes.getTokenType("**"))
        assertSame(StTokenTypes.NEQ, StTokenTypes.getTokenType("<>"))

        // Deterministic caching for dynamic token names
        val dynamicA = StTokenTypes.getTokenType("ST_TEST_DYNAMIC_TOKEN")
        val dynamicB = StTokenTypes.getTokenType("ST_TEST_DYNAMIC_TOKEN")
        assertSame(dynamicA, dynamicB)
        assertSame(StLanguage, dynamicA.language)

        // @JvmField static Java access verification across ALL registered IElementType fields
        val tokenFields = StTokenTypes::class.java.fields.filter { field ->
            Modifier.isStatic(field.modifiers) && IElementType::class.java.isAssignableFrom(field.type)
        }
        assertTrue(tokenFields.size >= 120, "Expected complete ST token inventory, got ${tokenFields.size}")
        for (field in tokenFields) {
            val token = field.get(null) as IElementType
            assertSame(StLanguage, token.language, "Token ${field.name} must belong to StLanguage")
            assertSame(
                token,
                StTokenTypes.getTokenType(field.name),
                "getTokenType(${field.name}) must return the exact @JvmField singleton",
            )
            if (field.name.startsWith("KW_")) {
                assertTrue(
                    StTokenSets.KEYWORDS.contains(token),
                    "StTokenSets.KEYWORDS must contain ${field.name}",
                )
            }
        }

        // TokenSet contents
        assertTrue(StTokenSets.WHITE_SPACES.contains(TokenType.WHITE_SPACE))
        assertTrue(StTokenSets.COMMENTS.contains(StTokenTypes.LINE_COMMENT))
        assertTrue(StTokenSets.COMMENTS.contains(StTokenTypes.BLOCK_COMMENT))
        assertTrue(StTokenSets.STRINGS.contains(StTokenTypes.STRING_LITERAL))
        assertTrue(StTokenSets.STRINGS.contains(StTokenTypes.WSTRING_LITERAL))
        assertTrue(StTokenSets.NUMBERS.contains(StTokenTypes.INT_LITERAL))
        assertTrue(StTokenSets.NUMBERS.contains(StTokenTypes.REAL_LITERAL))
        assertTrue(StTokenSets.PRAGMAS.contains(StTokenTypes.PRAGMA))
        assertTrue(StTokenSets.BUILTIN_TYPES.contains(StTokenTypes.BUILTIN_TYPE))
        assertTrue(StTokenSets.BUILTIN_TYPES.contains(StTokenTypes.KW_STRING))
        assertTrue(StTokenSets.BUILTIN_TYPES.contains(StTokenTypes.KW_WSTRING))
        assertTrue(StTokenSets.KEYWORDS.contains(StTokenTypes.KW_FUNCTION_BLOCK))
        assertTrue(StTokenSets.KEYWORDS.contains(StTokenTypes.KW_IF))
        assertTrue(StTokenSets.KEYWORDS.contains(StTokenTypes.KW_REF))
        assertFalse(StTokenSets.KEYWORDS.contains(StTokenTypes.IDENTIFIER))
        assertTrue(StTokenSets.OPERATORS.contains(StTokenTypes.ASSIGN))
        assertTrue(StTokenSets.OPERATORS.contains(StTokenTypes.OUTPUT_ASSIGN))
        assertTrue(StTokenSets.OPERATORS.contains(StTokenTypes.REF_ASSIGN))
        assertTrue(StTokenSets.OPERATORS.contains(StTokenTypes.POWER))
    }

    @Test
    fun `lexes case-insensitive keywords and respects maximal munch for identifiers`() {
        assertEquals(
            listOf(
                StTokenTypes.KW_IF,
                StTokenTypes.KW_IF,
                StTokenTypes.KW_IF,
                StTokenTypes.KW_FUNCTION_BLOCK,
                StTokenTypes.KW_FUNCTION_BLOCK,
                StTokenTypes.KW_END_VAR,
                StTokenTypes.KW_END_VAR,
                StTokenTypes.KW_VAR_IN_OUT,
                StTokenTypes.KW_VAR_IN_OUT,
                StTokenTypes.REF_ASSIGN,
                StTokenTypes.REF_ASSIGN,
                StTokenTypes.REF_ASSIGN,
                StTokenTypes.KW_REF,
                StTokenTypes.KW_REF,
            ),
            tokenTypes(
                "IF if If FUNCTION_BLOCK function_block END_VAR end_var VAR_IN_OUT var_in_out REF= ref= Ref= REF ref",
            ),
        )

        val keywordSamples = mapOf(
            "program" to StTokenTypes.KW_PROGRAM,
            "End_Program" to StTokenTypes.KW_END_PROGRAM,
            "function" to StTokenTypes.KW_FUNCTION,
            "end_function" to StTokenTypes.KW_END_FUNCTION,
            "end_function_block" to StTokenTypes.KW_END_FUNCTION_BLOCK,
            "method" to StTokenTypes.KW_METHOD,
            "end_method" to StTokenTypes.KW_END_METHOD,
            "property" to StTokenTypes.KW_PROPERTY,
            "end_property" to StTokenTypes.KW_END_PROPERTY,
            "get" to StTokenTypes.KW_GET,
            "end_get" to StTokenTypes.KW_END_GET,
            "set" to StTokenTypes.KW_SET,
            "end_set" to StTokenTypes.KW_END_SET,
            "action" to StTokenTypes.KW_ACTION,
            "end_action" to StTokenTypes.KW_END_ACTION,
            "interface" to StTokenTypes.KW_INTERFACE,
            "end_interface" to StTokenTypes.KW_END_INTERFACE,
            "extends" to StTokenTypes.KW_EXTENDS,
            "implements" to StTokenTypes.KW_IMPLEMENTS,
            "abstract" to StTokenTypes.KW_ABSTRACT,
            "final" to StTokenTypes.KW_FINAL,
            "public" to StTokenTypes.KW_PUBLIC,
            "private" to StTokenTypes.KW_PRIVATE,
            "protected" to StTokenTypes.KW_PROTECTED,
            "internal" to StTokenTypes.KW_INTERNAL,
            "var" to StTokenTypes.KW_VAR,
            "var_input" to StTokenTypes.KW_VAR_INPUT,
            "var_output" to StTokenTypes.KW_VAR_OUTPUT,
            "var_temp" to StTokenTypes.KW_VAR_TEMP,
            "var_stat" to StTokenTypes.KW_VAR_STAT,
            "var_inst" to StTokenTypes.KW_VAR_INST,
            "var_global" to StTokenTypes.KW_VAR_GLOBAL,
            "var_external" to StTokenTypes.KW_VAR_EXTERNAL,
            "var_constant" to StTokenTypes.KW_VAR_CONSTANT,
            "constant" to StTokenTypes.KW_CONSTANT,
            "retain" to StTokenTypes.KW_RETAIN,
            "persistent" to StTokenTypes.KW_PERSISTENT,
            "at" to StTokenTypes.KW_AT,
            "type" to StTokenTypes.KW_TYPE,
            "end_type" to StTokenTypes.KW_END_TYPE,
            "struct" to StTokenTypes.KW_STRUCT,
            "end_struct" to StTokenTypes.KW_END_STRUCT,
            "union" to StTokenTypes.KW_UNION,
            "end_union" to StTokenTypes.KW_END_UNION,
            "array" to StTokenTypes.KW_ARRAY,
            "of" to StTokenTypes.KW_OF,
            "pointer" to StTokenTypes.KW_POINTER,
            "reference" to StTokenTypes.KW_REFERENCE,
            "to" to StTokenTypes.KW_TO,
            "string" to StTokenTypes.KW_STRING,
            "wstring" to StTokenTypes.KW_WSTRING,
            "then" to StTokenTypes.KW_THEN,
            "elsif" to StTokenTypes.KW_ELSIF,
            "else" to StTokenTypes.KW_ELSE,
            "end_if" to StTokenTypes.KW_END_IF,
            "case" to StTokenTypes.KW_CASE,
            "end_case" to StTokenTypes.KW_END_CASE,
            "for" to StTokenTypes.KW_FOR,
            "by" to StTokenTypes.KW_BY,
            "do" to StTokenTypes.KW_DO,
            "end_for" to StTokenTypes.KW_END_FOR,
            "while" to StTokenTypes.KW_WHILE,
            "end_while" to StTokenTypes.KW_END_WHILE,
            "repeat" to StTokenTypes.KW_REPEAT,
            "until" to StTokenTypes.KW_UNTIL,
            "end_repeat" to StTokenTypes.KW_END_REPEAT,
            "return" to StTokenTypes.KW_RETURN,
            "exit" to StTokenTypes.KW_EXIT,
            "continue" to StTokenTypes.KW_CONTINUE,
            "jmp" to StTokenTypes.KW_JMP,
            "and" to StTokenTypes.KW_AND,
            "or" to StTokenTypes.KW_OR,
            "xor" to StTokenTypes.KW_XOR,
            "not" to StTokenTypes.KW_NOT,
            "mod" to StTokenTypes.KW_MOD,
            "true" to StTokenTypes.KW_TRUE,
            "false" to StTokenTypes.KW_FALSE,
            "this" to StTokenTypes.KW_THIS,
            "super" to StTokenTypes.KW_SUPER,
            "null" to StTokenTypes.KW_NULL,
            "adr" to StTokenTypes.KW_ADR,
            "sizeof" to StTokenTypes.KW_SIZEOF,
        )

        for ((text, expectedType) in keywordSamples) {
            assertEquals(listOf(expectedType), tokenTypes(text), "Expected $expectedType for '$text'")
        }

        // Identifiers starting with keyword or type prefixes must lex as single IDENTIFIER tokens
        val identifierNames = listOf(
            "IF_Condition",
            "PROGRAM_Wrapper",
            "FUNCTION_Helper",
            "DINT_TO_REAL",
            "REF_Target",
            "END_VAR_Count",
            "STRING_Length",
            "_fTargetSpeed",
        )
        for (ident in identifierNames) {
            val tokens = tokenize(ident)
            assertEquals(1, tokens.size, "Expected single IDENTIFIER token for '$ident'")
            assertEquals(StTokenTypes.IDENTIFIER, tokens[0].type, "Expected IDENTIFIER for '$ident'")
            assertEquals(ident, tokens[0].text)
        }
    }

    @Test
    fun `lexes all built-in elementary data types case-insensitively`() {
        val builtinTypes = listOf(
            "BOOL", "bool", "BYTE", "WORD", "DWORD", "LWORD",
            "SINT", "USINT", "INT", "UINT", "DINT", "udint", "LINT", "ULINT",
            "REAL", "LREAL", "lreal",
            "TIME", "LTIME", "DATE", "LDATE", "TIME_OF_DAY", "time_of_day", "TOD", "DATE_AND_TIME", "DT",
            "PVOID", "UXINT", "XINT", "XWORD", "BIT",
        )

        val tokens = tokenize(builtinTypes.joinToString(" "))
        assertEquals(builtinTypes.size, tokens.size)
        for ((index, token) in tokens.withIndex()) {
            assertEquals(
                StTokenTypes.BUILTIN_TYPE,
                token.type,
                "Expected BUILTIN_TYPE for '${builtinTypes[index]}'",
            )
            assertEquals(builtinTypes[index], token.text)
        }
    }

    @Test
    fun `lexes nested block comments, C-style block comments, line comments, and unclosed comments safely`() {
        // Nested (* ... (* ... *) ... *) block comment produces a single BLOCK_COMMENT token
        val nested = "(* outer (* inner (* deep *) inner *) outer *) x := 1;"
        val nestedTokens = tokenize(nested)
        assertEquals(StTokenTypes.BLOCK_COMMENT, nestedTokens[0].type)
        assertEquals("(* outer (* inner (* deep *) inner *) outer *)", nestedTokens[0].text)
        assertEquals(StTokenTypes.IDENTIFIER, nestedTokens[1].type)
        assertEquals("x", nestedTokens[1].text)
        assertEquals(StTokenTypes.ASSIGN, nestedTokens[2].type)
        assertEquals(StTokenTypes.INT_LITERAL, nestedTokens[3].type)
        assertEquals(StTokenTypes.SEMICOLON, nestedTokens[4].type)

        // Consecutive nested comments and tricky parentheses/stars
        val consecutive = "(**)(* ( * ) ((**)) *)/* c1 */ /* c2 */"
        val consecutiveTokens = tokenize(consecutive)
        assertEquals(
            listOf(
                StTokenTypes.BLOCK_COMMENT,
                StTokenTypes.BLOCK_COMMENT,
                StTokenTypes.BLOCK_COMMENT,
                StTokenTypes.BLOCK_COMMENT,
            ),
            consecutiveTokens.map { it.type },
        )
        assertEquals("(**)", consecutiveTokens[0].text)
        assertEquals("(* ( * ) ((**)) *)", consecutiveTokens[1].text)
        assertEquals("/* c1 */", consecutiveTokens[2].text)
        assertEquals("/* c2 */", consecutiveTokens[3].text)

        // Multi-line C-style comment and line comment (newline excluded from LINE_COMMENT)
        val mixedComments = "/* line 1\n * line 2\n */\n// single line\r\ny := 2;"
        val mixedWithWs = tokenize(mixedComments, includeWhitespace = true)
        assertEquals(StTokenTypes.BLOCK_COMMENT, mixedWithWs[0].type)
        assertEquals("/* line 1\n * line 2\n */", mixedWithWs[0].text)
        assertEquals(TokenType.WHITE_SPACE, mixedWithWs[1].type)
        assertEquals(StTokenTypes.LINE_COMMENT, mixedWithWs[2].type)
        assertEquals("// single line", mixedWithWs[2].text)
        assertEquals(TokenType.WHITE_SPACE, mixedWithWs[3].type)
        assertEquals("\r\n", mixedWithWs[3].text)
        assertEquals(StTokenTypes.IDENTIFIER, mixedWithWs[4].type)

        // Unclosed comments must terminate cleanly without hanging
        val unclosedInputs = listOf(
            "(*",
            "(* unclosed comment",
            "(* outer (* inner *) still open",
            "(* trailing star *",
            "(* trailing paren (",
            "(*)",
            "/*",
            "/* unclosed C comment",
            "/* trailing star *",
            "/*/",
        )
        for (unclosed in unclosedInputs) {
            val tokens = tokenize(unclosed)
            assertEquals(1, tokens.size, "Expected single BLOCK_COMMENT for unclosed input: $unclosed")
            assertEquals(StTokenTypes.BLOCK_COMMENT, tokens[0].type)
            assertEquals(unclosed, tokens[0].text)
        }

        // Reusing the same lexer adapter instance after an unclosed comment must reset cleanly
        val reusedLexer = StLexerAdapter()
        reusedLexer.start("(* unclosed (* nested")
        assertEquals(StTokenTypes.BLOCK_COMMENT, reusedLexer.tokenType)
        reusedLexer.advance()
        assertEquals(null, reusedLexer.tokenType)

        reusedLexer.start("IF bOk THEN")
        assertEquals(StTokenTypes.KW_IF, reusedLexer.tokenType)
        reusedLexer.advance()
        assertEquals(TokenType.WHITE_SPACE, reusedLexer.tokenType)
        reusedLexer.advance()
        assertEquals(StTokenTypes.IDENTIFIER, reusedLexer.tokenType)
    }

    @Test
    fun `lexes TwinCAT attribute and region pragmas including braces inside quoted strings`() {
        val code = """
            {attribute 'qualified_only'}
            {attribute 'pack_mode' := '1'}
            {attribute 'description' := 'brace } inside string'}
            {region "Initialization"}
            {endregion}
        """.trimIndent()

        val tokens = tokenize(code)
        assertEquals(5, tokens.size)
        assertTrue(tokens.all { it.type == StTokenTypes.PRAGMA })
        assertEquals("{attribute 'qualified_only'}", tokens[0].text)
        assertEquals("{attribute 'pack_mode' := '1'}", tokens[1].text)
        assertEquals("{attribute 'description' := 'brace } inside string'}", tokens[2].text)
        assertEquals("{region \"Initialization\"}", tokens[3].text)
        assertEquals("{endregion}", tokens[4].text)

        // Same-line consecutive pragmas must not merge
        val sameLine = tokenize("{attribute 'a'} {attribute 'b'}{c}")
        assertEquals(3, sameLine.size)
        assertTrue(sameLine.all { it.type == StTokenTypes.PRAGMA })
        assertEquals("{attribute 'a'}", sameLine[0].text)
        assertEquals("{attribute 'b'}", sameLine[1].text)
        assertEquals("{c}", sameLine[2].text)

        // Unclosed pragmas (including trailing dollar) terminate cleanly
        for (unclosedPragma in listOf("{attribute 'unfinished", "{attribute 'oops \$")) {
            val unclosed = tokenize(unclosedPragma)
            assertEquals(1, unclosed.size, "Expected single PRAGMA for $unclosedPragma")
            assertEquals(StTokenTypes.PRAGMA, unclosed[0].type)
            assertEquals(unclosedPragma, unclosed[0].text)
        }
    }

    @Test
    fun `lexes time, date, based, typed, real, and integer literals without breaking ranges or bit access`() {
        val timeLiterals = listOf(
            "T#1s500ms",
            "T#500ms",
            "TIME#2m",
            "TIME#1h2m3s4ms",
            "LTIME#10us",
            "LTIME#500ns",
            "t#1.5s",
            "T#-250ms",
            "T#1d_12h_30m",
            "D#2026-11-30",
            "DATE#2026-11-30",
            "LDATE#2026-11-30",
            "TOD#12:30:00",
            "TOD#12:30:00.250",
            "TIME_OF_DAY#08:15:30",
            "DT#2026-11-30-12:00:00",
            "DATE_AND_TIME#2026-11-30-12:00:00",
        )
        for (literal in timeLiterals) {
            val tokens = tokenize(literal)
            assertEquals(1, tokens.size, "Expected single TIME_LITERAL for '$literal'")
            assertEquals(StTokenTypes.TIME_LITERAL, tokens[0].type, "Expected TIME_LITERAL for '$literal'")
            assertEquals(literal, tokens[0].text)
        }

        val intLiterals = listOf(
            "0",
            "42",
            "1_000",
            "16#DEAD_BEEF",
            "16#dead_beef",
            "2#1010_0101",
            "8#77",
            "10#42",
            "DINT#42",
            "DINT#-42",
            "WORD#16#FF",
            "BYTE#2#1010_0101",
            "UDINT#1_000",
        )
        for (literal in intLiterals) {
            val tokens = tokenize(literal)
            assertEquals(1, tokens.size, "Expected single INT_LITERAL for '$literal'")
            assertEquals(StTokenTypes.INT_LITERAL, tokens[0].type, "Expected INT_LITERAL for '$literal'")
            assertEquals(literal, tokens[0].text)
        }

        val realLiterals = listOf(
            "0.0",
            "1.5",
            "3.14e-2",
            "1.0E-9",
            "2.5e+3",
            "1_000.25",
            "1e5",
            "LREAL#1.0",
            "REAL#-3.14e-2",
            "LREAL#0",
        )
        for (literal in realLiterals) {
            val tokens = tokenize(literal)
            assertEquals(1, tokens.size, "Expected single REAL_LITERAL for '$literal'")
            assertEquals(StTokenTypes.REAL_LITERAL, tokens[0].type, "Expected REAL_LITERAL for '$literal'")
            assertEquals(literal, tokens[0].text)
        }

        // Array range `0..3` must NOT be swallowed as a REAL_LITERAL `0.`
        assertEquals(
            listOf(
                StTokenTypes.KW_ARRAY,
                StTokenTypes.LBRACKET,
                StTokenTypes.INT_LITERAL,
                StTokenTypes.RANGE,
                StTokenTypes.INT_LITERAL,
                StTokenTypes.RBRACKET,
                StTokenTypes.KW_OF,
                StTokenTypes.BUILTIN_TYPE,
            ),
            tokenTypes("ARRAY[0..3] OF BYTE"),
        )

        // Hex literal followed by minus operator must not be confused with scientific notation
        val hexMinus = tokenize("16#1E-2")
        assertEquals(
            listOf(StTokenTypes.INT_LITERAL, StTokenTypes.MINUS, StTokenTypes.INT_LITERAL),
            hexMinus.map { it.type },
        )
        assertEquals("16#1E", hexMinus[0].text)

        // Bit access `nWord.0` must lex as IDENTIFIER DOT INT_LITERAL
        assertEquals(
            listOf(
                StTokenTypes.IDENTIFIER,
                StTokenTypes.DOT,
                StTokenTypes.INT_LITERAL,
                StTokenTypes.ASSIGN,
                StTokenTypes.KW_TRUE,
                StTokenTypes.SEMICOLON,
            ),
            tokenTypes("nWord.0 := TRUE;"),
        )
    }

    @Test
    fun `lexes single-quoted and double-quoted strings with IEC dollar escape sequences`() {
        val singleEscaped = "'It\$'s \$N ok'"
        val singleTokens = tokenize(singleEscaped)
        assertEquals(1, singleTokens.size)
        assertEquals(StTokenTypes.STRING_LITERAL, singleTokens[0].type)
        assertEquals(singleEscaped, singleTokens[0].text)

        // Escaped dollar right before closing quote must close the string cleanly
        val escapedDollar = "'\$\$' + 'next'"
        val dollarTokens = tokenize(escapedDollar)
        assertEquals(
            listOf(StTokenTypes.STRING_LITERAL, StTokenTypes.PLUS, StTokenTypes.STRING_LITERAL),
            dollarTokens.map { it.type },
        )
        assertEquals("'\$\$'", dollarTokens[0].text)
        assertEquals("'next'", dollarTokens[2].text)

        val wideEscaped = "\"Wide \$\"quote\$\"\""
        val wideTokens = tokenize(wideEscaped)
        assertEquals(1, wideTokens.size)
        assertEquals(StTokenTypes.WSTRING_LITERAL, wideTokens[0].type)
        assertEquals(wideEscaped, wideTokens[0].text)

        val hexEscapes = "'\$R\$L\$T\$0A' \"\$0041\$\$\" ''"
        val hexTokens = tokenize(hexEscapes)
        assertEquals(
            listOf(StTokenTypes.STRING_LITERAL, StTokenTypes.WSTRING_LITERAL, StTokenTypes.STRING_LITERAL),
            hexTokens.map { it.type },
        )

        // Backslash is NOT an escape character in IEC 61131-3 ST strings
        val windowsPath = "'C:\\TwinCAT\\' + '3.1'"
        val pathTokens = tokenize(windowsPath)
        assertEquals(
            listOf(StTokenTypes.STRING_LITERAL, StTokenTypes.PLUS, StTokenTypes.STRING_LITERAL),
            pathTokens.map { it.type },
        )
        assertEquals("'C:\\TwinCAT\\'", pathTokens[0].text)
        assertEquals("'3.1'", pathTokens[2].text)

        // Unclosed string recovers on the next line
        val unclosed = "'unterminated\nx := 1;"
        val unclosedTokens = tokenize(unclosed)
        assertEquals(StTokenTypes.STRING_LITERAL, unclosedTokens[0].type)
        assertEquals("'unterminated", unclosedTokens[0].text)
        assertEquals(StTokenTypes.IDENTIFIER, unclosedTokens[1].type)
        assertEquals("x", unclosedTokens[1].text)
    }

    @Test
    fun `lexes direct addresses and all operators and delimiters`() {
        val directAddresses = listOf("%I*", "%Q*", "%M*", "%IX0.1", "%IX0.0", "%QW10", "%MD4", "%ML0", "%i*", "%ix0.1")
        for (addr in directAddresses) {
            val tokens = tokenize(addr)
            assertEquals(1, tokens.size, "Expected single DIRECT_ADDRESS for '$addr'")
            assertEquals(StTokenTypes.DIRECT_ADDRESS, tokens[0].type)
            assertEquals(addr, tokens[0].text)
        }

        assertEquals(
            listOf(
                StTokenTypes.IDENTIFIER,
                StTokenTypes.KW_AT,
                StTokenTypes.DIRECT_ADDRESS,
                StTokenTypes.COLON,
                StTokenTypes.BUILTIN_TYPE,
                StTokenTypes.SEMICOLON,
            ),
            tokenTypes("bLimitSwitch AT %IX0.1 : BOOL;"),
        )

        val operators = ":= => REF= .. ** <> <= >= = < > + - * / ( ) [ ] . , : ; ^ # &"
        assertEquals(
            listOf(
                StTokenTypes.ASSIGN,
                StTokenTypes.OUTPUT_ASSIGN,
                StTokenTypes.REF_ASSIGN,
                StTokenTypes.RANGE,
                StTokenTypes.POWER,
                StTokenTypes.NEQ,
                StTokenTypes.LE,
                StTokenTypes.GE,
                StTokenTypes.EQ,
                StTokenTypes.LT,
                StTokenTypes.GT,
                StTokenTypes.PLUS,
                StTokenTypes.MINUS,
                StTokenTypes.MUL,
                StTokenTypes.DIV,
                StTokenTypes.LPAREN,
                StTokenTypes.RPAREN,
                StTokenTypes.LBRACKET,
                StTokenTypes.RBRACKET,
                StTokenTypes.DOT,
                StTokenTypes.COMMA,
                StTokenTypes.COLON,
                StTokenTypes.SEMICOLON,
                StTokenTypes.CARET,
                StTokenTypes.HASH,
                StTokenTypes.AMP,
            ),
            tokenTypes(operators),
        )

        // Unknown characters produce BAD_CHARACTER without stalling subsequent tokens
        val badTokens = tokenize("x @ y")
        assertEquals(
            listOf(StTokenTypes.IDENTIFIER, TokenType.BAD_CHARACTER, StTokenTypes.IDENTIFIER),
            badTokens.map { it.type },
        )
    }

    @Test
    fun `lexes complete realistic TwinCAT function block including ADSLOGSTR with zero bad characters`() {
        val realisticFb = """
            {attribute 'enable_dynamic_creation'}
            {attribute 'pack_mode' := '1'}
            (* TwinCAT 3.1 Conveyor Controller
               (* nested revision note: supports ADSLOGSTR & direct I/O *)
            *)
            FUNCTION_BLOCK PUBLIC FB_Conveyor EXTENDS FB_BaseUnit IMPLEMENTS I_Conveyor
            VAR_INPUT
                bEnable         : BOOL := FALSE;
                fSetpoint       : LREAL := LREAL#1.0;
                tStartupDelay   : TIME := T#1s500ms;
            END_VAR
            VAR_OUTPUT
                bRunning        : BOOL;
                nErrorCode      : DWORD := 16#0000_0000;
            END_VAR
            VAR_IN_OUT
                stDriveState    : ST_DriveState;
            END_VAR
            VAR
                bSensorIn   AT %I* : BOOL;
                bMotorOut   AT %Q* : BOOL;
                nStatusWord AT %QW10 : WORD := WORD#16#FF;
                aBuffer         : ARRAY[0..7] OF BYTE;
                sMessage        : STRING(80) := 'Conveyor ${'$'}'A${'$'}' ready ${'$'}N';
                wsLabel         : WSTRING(40) := "Line ${'$'}"Main${'$'}"";
                pTarget         : POINTER TO LREAL := NULL;
                rAlias          : REFERENCE TO BOOL;
                fbTon           : TON;
                nMask           : BYTE := 2#1010_0101;
                nOctal          : UINT := 8#77;
                nLimit          : DINT := DINT#42;
                dtLastStart     : DT := DT#2026-11-30-12:00:00;
                nIdx            : INT;
            END_VAR

            // Initialize pointer & reference
            pTarget := ADR(fSetpoint);
            rAlias REF= bRunning;
            fbTon(IN := bEnable AND bSensorIn, PT := tStartupDelay, Q => bMotorOut);

            /* Scale output and log via Beckhoff ADSLOGSTR */
            IF bMotorOut AND (pTarget <> NULL) AND (pTarget^ >= 3.14e-2) THEN
                bRunning := TRUE;
                stDriveState.fActualVelocity := pTarget^ ** 2;
                FOR nIdx := 0 TO 7 BY 1 DO
                    aBuffer[nIdx] := nMask;
                END_FOR
                ADSLOGSTR(
                    msgCtrlMask := ADSLOG_MSGTYPE_HINT OR ADSLOG_MSGTYPE_LOG,
                    msgFmtStr := 'FB_Conveyor running: %s',
                    strArg := sMessage
                );
            ELSIF NOT bEnable THEN
                THIS^.Reset();
                SUPER^.Stop();
                nErrorCode := DINT_TO_DWORD(SIZEOF(aBuffer));
            ELSE
                bRunning := FALSE;
                nStatusWord.0 := FALSE;
            END_IF
            END_FUNCTION_BLOCK
        """.trimIndent()

        val allTokens = tokenize(realisticFb, includeWhitespace = true)
        assertTrue(allTokens.isNotEmpty())
        assertEquals(realisticFb, allTokens.joinToString("") { it.text })

        val badTokens = allTokens.filter { it.type == TokenType.BAD_CHARACTER }
        assertTrue(
            badTokens.isEmpty(),
            "Expected zero BAD_CHARACTER tokens, but found: $badTokens",
        )

        val nonWhitespaceTypes = allTokens
            .filter { it.type != TokenType.WHITE_SPACE }
            .map { it.type }

        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.PRAGMA))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.BLOCK_COMMENT))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.LINE_COMMENT))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_FUNCTION_BLOCK))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_EXTENDS))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_IMPLEMENTS))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_VAR_IN_OUT))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.DIRECT_ADDRESS))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.TIME_LITERAL))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.INT_LITERAL))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.REAL_LITERAL))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.STRING_LITERAL))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.WSTRING_LITERAL))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.REF_ASSIGN))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.OUTPUT_ASSIGN))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.POWER))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.RANGE))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_ADR))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_SIZEOF))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_THIS))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_SUPER))
        assertTrue(nonWhitespaceTypes.contains(StTokenTypes.KW_END_FUNCTION_BLOCK))

        val adsLogToken = allTokens.firstOrNull { it.text == "ADSLOGSTR" }
        assertNotEquals(null, adsLogToken)
        assertEquals(StTokenTypes.IDENTIFIER, adsLogToken!!.type)

        // Verify sub-range lexing works cleanly
        val subLexer = StLexerAdapter()
        val sliceStart = realisticFb.indexOf("ADSLOGSTR")
        val sliceEnd = sliceStart + "ADSLOGSTR".length
        subLexer.start(realisticFb, sliceStart, sliceEnd, 0)
        assertEquals(StTokenTypes.IDENTIFIER, subLexer.tokenType)
        assertEquals("ADSLOGSTR", subLexer.tokenText)
        subLexer.advance()
        assertEquals(null, subLexer.tokenType)
    }

    @Test
    fun `lexes all ST Declaration and Implementation blocks across TwinCAT XML test fixtures cleanly`() {
        val fixtures = listOf(
            "MAIN.TcPOU",
            "FB_Conveyor.TcPOU",
            "FC_ScaleValue.TcPOU",
            "GVL_Plant.TcGVL",
            "E_MachineMode.TcDUT",
            "ST_DriveState.TcDUT",
            "U_RawBytes.TcDUT",
        )
        val dbf = DocumentBuilderFactory.newInstance()
        var totalBlocks = 0

        for (fixture in fixtures) {
            val stream = javaClass.getResourceAsStream("/fixtures/$fixture")
                ?: error("Missing fixture resource: /fixtures/$fixture")
            val doc = stream.use { dbf.newDocumentBuilder().parse(it) }

            for (tag in listOf("Declaration", "ST")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val stCode = nodes.item(i).textContent ?: continue
                    if (stCode.isEmpty()) continue
                    totalBlocks++
                    val tokens = tokenize(stCode, includeWhitespace = true)
                    assertEquals(stCode, tokens.joinToString("") { it.text })
                    val bad = tokens.filter { it.type == TokenType.BAD_CHARACTER }
                    assertTrue(
                        bad.isEmpty(),
                        "Unexpected BAD_CHARACTER tokens in $fixture <$tag>[$i]: $bad",
                    )
                }
            }
        }

        assertTrue(totalBlocks >= 15, "Expected to lex at least 15 ST fixture blocks, got $totalBlocks")
    }
}
