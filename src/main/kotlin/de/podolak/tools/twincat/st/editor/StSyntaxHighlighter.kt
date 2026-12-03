package de.podolak.tools.twincat.st.editor

import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes

/**
 * Lexer-based [SyntaxHighlighter] for Beckhoff TwinCAT 3.1 Structured Text (IEC 61131-3).
 *
 * Every [TextAttributesKey] delegates to a standard [DefaultLanguageHighlighterColors] (or
 * [HighlighterColors]) fallback so that both Darcula/Dark and Light themes render crisply without
 * hardcoded RGB colors while allowing per-token customization via [StColorSettingsPage].
 */
class StSyntaxHighlighter : SyntaxHighlighterBase() {

    override fun getHighlightingLexer(): Lexer = StLexerAdapter()

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> =
        TOKEN_HIGHLIGHTS[tokenType] ?: TextAttributesKey.EMPTY_ARRAY

    companion object {
        @JvmField
        val KEYWORD: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_KEYWORD",
            DefaultLanguageHighlighterColors.KEYWORD,
        )

        @JvmField
        val CONSTANT: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_CONSTANT",
            DefaultLanguageHighlighterColors.CONSTANT,
        )

        @JvmField
        val BUILTIN_TYPE: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_BUILTIN_TYPE",
            DefaultLanguageHighlighterColors.PREDEFINED_SYMBOL,
        )

        @JvmField
        val NUMBER: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_NUMBER",
            DefaultLanguageHighlighterColors.NUMBER,
        )

        @JvmField
        val TIME_LITERAL: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_TIME_LITERAL",
            DefaultLanguageHighlighterColors.CONSTANT,
        )

        @JvmField
        val STRING: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_STRING",
            DefaultLanguageHighlighterColors.STRING,
        )

        @JvmField
        val DIRECT_ADDRESS: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_DIRECT_ADDRESS",
            DefaultLanguageHighlighterColors.GLOBAL_VARIABLE,
        )

        @JvmField
        val PRAGMA: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_PRAGMA",
            DefaultLanguageHighlighterColors.METADATA,
        )

        @JvmField
        val LINE_COMMENT: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_LINE_COMMENT",
            DefaultLanguageHighlighterColors.LINE_COMMENT,
        )

        @JvmField
        val BLOCK_COMMENT: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_BLOCK_COMMENT",
            DefaultLanguageHighlighterColors.BLOCK_COMMENT,
        )

        @JvmField
        val OPERATOR: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_OPERATOR",
            DefaultLanguageHighlighterColors.OPERATION_SIGN,
        )

        @JvmField
        val PARENTHESES: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_PARENTHESES",
            DefaultLanguageHighlighterColors.PARENTHESES,
        )

        @JvmField
        val BRACKETS: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_BRACKETS",
            DefaultLanguageHighlighterColors.BRACKETS,
        )

        @JvmField
        val COMMA: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_COMMA",
            DefaultLanguageHighlighterColors.COMMA,
        )

        @JvmField
        val SEMICOLON: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_SEMICOLON",
            DefaultLanguageHighlighterColors.SEMICOLON,
        )

        @JvmField
        val DOT: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_DOT",
            DefaultLanguageHighlighterColors.DOT,
        )

        @JvmField
        val IDENTIFIER: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_IDENTIFIER",
            DefaultLanguageHighlighterColors.IDENTIFIER,
        )

        @JvmField
        val BAD_CHARACTER: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_BAD_CHARACTER",
            HighlighterColors.BAD_CHARACTER,
        )

        private val BOOLEAN_AND_NULL_LITERALS: TokenSet = TokenSet.create(
            StTokenTypes.KW_TRUE,
            StTokenTypes.KW_FALSE,
            StTokenTypes.KW_NULL,
        )

        private val HIGHLIGHTED_KEYWORDS: TokenSet = TokenSet.andNot(
            StTokenSets.KEYWORDS,
            TokenSet.orSet(BOOLEAN_AND_NULL_LITERALS, StTokenSets.BUILTIN_TYPES),
        )

        private val TOKEN_HIGHLIGHTS: Map<IElementType, Array<TextAttributesKey>> = buildMap {
            val rawKeys = LinkedHashMap<IElementType, TextAttributesKey>()

            fun register(tokenSet: TokenSet, key: TextAttributesKey) {
                for (tokenType in tokenSet.types) {
                    rawKeys[tokenType] = key
                }
            }

            register(HIGHLIGHTED_KEYWORDS, KEYWORD)
            register(BOOLEAN_AND_NULL_LITERALS, CONSTANT)
            register(StTokenSets.BUILTIN_TYPES, BUILTIN_TYPE)
            register(StTokenSets.NUMBERS, NUMBER)
            rawKeys[StTokenTypes.TIME_LITERAL] = TIME_LITERAL
            register(StTokenSets.STRINGS, STRING)
            rawKeys[StTokenTypes.DIRECT_ADDRESS] = DIRECT_ADDRESS
            register(StTokenSets.PRAGMAS, PRAGMA)
            rawKeys[StTokenTypes.LINE_COMMENT] = LINE_COMMENT
            rawKeys[StTokenTypes.BLOCK_COMMENT] = BLOCK_COMMENT
            register(StTokenSets.OPERATORS, OPERATOR)
            rawKeys[StTokenTypes.COLON] = OPERATOR
            rawKeys[StTokenTypes.LPAREN] = PARENTHESES
            rawKeys[StTokenTypes.RPAREN] = PARENTHESES
            rawKeys[StTokenTypes.LBRACKET] = BRACKETS
            rawKeys[StTokenTypes.RBRACKET] = BRACKETS
            rawKeys[StTokenTypes.COMMA] = COMMA
            rawKeys[StTokenTypes.SEMICOLON] = SEMICOLON
            rawKeys[StTokenTypes.DOT] = DOT
            rawKeys[StTokenTypes.IDENTIFIER] = IDENTIFIER
            rawKeys[TokenType.BAD_CHARACTER] = BAD_CHARACTER

            val packedByKey = HashMap<TextAttributesKey, Array<TextAttributesKey>>()
            for ((tokenType, key) in rawKeys) {
                put(tokenType, packedByKey.computeIfAbsent(key) { arrayOf(it) })
            }
        }
    }
}

/**
 * [SyntaxHighlighterFactory] registered for [de.podolak.tools.twincat.st.lang.StLanguage].
 */
class StSyntaxHighlighterFactory : SyntaxHighlighterFactory() {

    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        StSyntaxHighlighter()
}
