package de.podolak.tools.twincat.st.psi

import com.intellij.psi.TokenType
import com.intellij.psi.tree.TokenSet

/**
 * Grouped [TokenSet] constants for TwinCAT 3.1 Structured Text parsing, highlighting, and PSI
 * analysis.
 */
object StTokenSets {

    @JvmField
    val WHITE_SPACES: TokenSet = TokenSet.create(TokenType.WHITE_SPACE)

    @JvmField
    val COMMENTS: TokenSet = TokenSet.create(
        StTokenTypes.LINE_COMMENT,
        StTokenTypes.BLOCK_COMMENT,
    )

    @JvmField
    val STRINGS: TokenSet = TokenSet.create(
        StTokenTypes.STRING_LITERAL,
        StTokenTypes.WSTRING_LITERAL,
    )

    @JvmField
    val NUMBERS: TokenSet = TokenSet.create(
        StTokenTypes.INT_LITERAL,
        StTokenTypes.REAL_LITERAL,
    )

    @JvmField
    val PRAGMAS: TokenSet = TokenSet.create(
        StTokenTypes.PRAGMA,
    )

    @JvmField
    val BUILTIN_TYPES: TokenSet = TokenSet.create(
        StTokenTypes.BUILTIN_TYPE,
        StTokenTypes.KW_STRING,
        StTokenTypes.KW_WSTRING,
    )

    @JvmField
    val KEYWORDS: TokenSet = TokenSet.create(
        // POU / OOP / Declaration
        StTokenTypes.KW_PROGRAM,
        StTokenTypes.KW_END_PROGRAM,
        StTokenTypes.KW_FUNCTION_BLOCK,
        StTokenTypes.KW_END_FUNCTION_BLOCK,
        StTokenTypes.KW_FUNCTION,
        StTokenTypes.KW_END_FUNCTION,
        StTokenTypes.KW_METHOD,
        StTokenTypes.KW_END_METHOD,
        StTokenTypes.KW_PROPERTY,
        StTokenTypes.KW_END_PROPERTY,
        StTokenTypes.KW_GET,
        StTokenTypes.KW_END_GET,
        StTokenTypes.KW_SET,
        StTokenTypes.KW_END_SET,
        StTokenTypes.KW_ACTION,
        StTokenTypes.KW_END_ACTION,
        StTokenTypes.KW_INTERFACE,
        StTokenTypes.KW_END_INTERFACE,
        StTokenTypes.KW_EXTENDS,
        StTokenTypes.KW_IMPLEMENTS,
        StTokenTypes.KW_ABSTRACT,
        StTokenTypes.KW_FINAL,
        StTokenTypes.KW_PUBLIC,
        StTokenTypes.KW_PRIVATE,
        StTokenTypes.KW_PROTECTED,
        StTokenTypes.KW_INTERNAL,
        // VAR & Modifiers
        StTokenTypes.KW_VAR,
        StTokenTypes.KW_VAR_INPUT,
        StTokenTypes.KW_VAR_OUTPUT,
        StTokenTypes.KW_VAR_IN_OUT,
        StTokenTypes.KW_VAR_TEMP,
        StTokenTypes.KW_VAR_STAT,
        StTokenTypes.KW_VAR_INST,
        StTokenTypes.KW_VAR_GLOBAL,
        StTokenTypes.KW_VAR_EXTERNAL,
        StTokenTypes.KW_VAR_CONSTANT,
        StTokenTypes.KW_END_VAR,
        StTokenTypes.KW_CONSTANT,
        StTokenTypes.KW_RETAIN,
        StTokenTypes.KW_PERSISTENT,
        StTokenTypes.KW_AT,
        // DUT / Type
        StTokenTypes.KW_TYPE,
        StTokenTypes.KW_END_TYPE,
        StTokenTypes.KW_STRUCT,
        StTokenTypes.KW_END_STRUCT,
        StTokenTypes.KW_UNION,
        StTokenTypes.KW_END_UNION,
        StTokenTypes.KW_ARRAY,
        StTokenTypes.KW_OF,
        StTokenTypes.KW_POINTER,
        StTokenTypes.KW_REFERENCE,
        StTokenTypes.KW_TO,
        StTokenTypes.KW_STRING,
        StTokenTypes.KW_WSTRING,
        // Control flow
        StTokenTypes.KW_IF,
        StTokenTypes.KW_THEN,
        StTokenTypes.KW_ELSIF,
        StTokenTypes.KW_ELSE,
        StTokenTypes.KW_END_IF,
        StTokenTypes.KW_CASE,
        StTokenTypes.KW_END_CASE,
        StTokenTypes.KW_FOR,
        StTokenTypes.KW_BY,
        StTokenTypes.KW_DO,
        StTokenTypes.KW_END_FOR,
        StTokenTypes.KW_WHILE,
        StTokenTypes.KW_END_WHILE,
        StTokenTypes.KW_REPEAT,
        StTokenTypes.KW_UNTIL,
        StTokenTypes.KW_END_REPEAT,
        StTokenTypes.KW_RETURN,
        StTokenTypes.KW_EXIT,
        StTokenTypes.KW_CONTINUE,
        StTokenTypes.KW_JMP,
        // Logical & other
        StTokenTypes.KW_AND,
        StTokenTypes.KW_OR,
        StTokenTypes.KW_XOR,
        StTokenTypes.KW_NOT,
        StTokenTypes.KW_MOD,
        StTokenTypes.KW_TRUE,
        StTokenTypes.KW_FALSE,
        StTokenTypes.KW_THIS,
        StTokenTypes.KW_SUPER,
        StTokenTypes.KW_NULL,
        StTokenTypes.KW_ADR,
        StTokenTypes.KW_SIZEOF,
        StTokenTypes.KW_REF,
    )

    @JvmField
    val OPERATORS: TokenSet = TokenSet.create(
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
        StTokenTypes.CARET,
        StTokenTypes.HASH,
        StTokenTypes.AMP,
    )
}
