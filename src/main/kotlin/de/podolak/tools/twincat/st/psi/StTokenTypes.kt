package de.podolak.tools.twincat.st.psi

import com.intellij.psi.tree.IElementType
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Canonical registry of all [IElementType] singletons for Beckhoff TwinCAT 3.1 Structured Text
 * (IEC 61131-3).
 *
 * Both the JFlex lexer (`StructuredText.flex`) and the Grammar-Kit parser (`StructuredText.bnf`
 * via `tokenTypeFactory="de.podolak.tools.twincat.st.psi.StTokenTypes.getTokenType"`) resolve tokens through
 * this object so that lexer tokens and parser tokens always share identical [IElementType]
 * instances.
 */
object StTokenTypes {

    private val registry = ConcurrentHashMap<String, IElementType>()
    private val aliases = ConcurrentHashMap<String, IElementType>()

    private fun register(name: String, alias: String? = null): IElementType {
        val token = StTokenType(name)
        registry[name] = token
        if (alias != null) {
            aliases[alias] = token
        }
        return token
    }

    // -------------------------------------------------------------------------
    // POU / OOP / Declaration keywords
    // -------------------------------------------------------------------------

    @JvmField val KW_PROGRAM: IElementType = register("KW_PROGRAM", "PROGRAM")
    @JvmField val KW_END_PROGRAM: IElementType = register("KW_END_PROGRAM", "END_PROGRAM")
    @JvmField val KW_FUNCTION_BLOCK: IElementType = register("KW_FUNCTION_BLOCK", "FUNCTION_BLOCK")
    @JvmField val KW_END_FUNCTION_BLOCK: IElementType = register("KW_END_FUNCTION_BLOCK", "END_FUNCTION_BLOCK")
    @JvmField val KW_FUNCTION: IElementType = register("KW_FUNCTION", "FUNCTION")
    @JvmField val KW_END_FUNCTION: IElementType = register("KW_END_FUNCTION", "END_FUNCTION")
    @JvmField val KW_METHOD: IElementType = register("KW_METHOD", "METHOD")
    @JvmField val KW_END_METHOD: IElementType = register("KW_END_METHOD", "END_METHOD")
    @JvmField val KW_PROPERTY: IElementType = register("KW_PROPERTY", "PROPERTY")
    @JvmField val KW_END_PROPERTY: IElementType = register("KW_END_PROPERTY", "END_PROPERTY")
    @JvmField val KW_GET: IElementType = register("KW_GET", "GET")
    @JvmField val KW_END_GET: IElementType = register("KW_END_GET", "END_GET")
    @JvmField val KW_SET: IElementType = register("KW_SET", "SET")
    @JvmField val KW_END_SET: IElementType = register("KW_END_SET", "END_SET")
    @JvmField val KW_ACTION: IElementType = register("KW_ACTION", "ACTION")
    @JvmField val KW_END_ACTION: IElementType = register("KW_END_ACTION", "END_ACTION")
    @JvmField val KW_INTERFACE: IElementType = register("KW_INTERFACE", "INTERFACE")
    @JvmField val KW_END_INTERFACE: IElementType = register("KW_END_INTERFACE", "END_INTERFACE")
    @JvmField val KW_EXTENDS: IElementType = register("KW_EXTENDS", "EXTENDS")
    @JvmField val KW_IMPLEMENTS: IElementType = register("KW_IMPLEMENTS", "IMPLEMENTS")
    @JvmField val KW_ABSTRACT: IElementType = register("KW_ABSTRACT", "ABSTRACT")
    @JvmField val KW_FINAL: IElementType = register("KW_FINAL", "FINAL")
    @JvmField val KW_PUBLIC: IElementType = register("KW_PUBLIC", "PUBLIC")
    @JvmField val KW_PRIVATE: IElementType = register("KW_PRIVATE", "PRIVATE")
    @JvmField val KW_PROTECTED: IElementType = register("KW_PROTECTED", "PROTECTED")
    @JvmField val KW_INTERNAL: IElementType = register("KW_INTERNAL", "INTERNAL")

    // -------------------------------------------------------------------------
    // VAR keywords & modifiers
    // -------------------------------------------------------------------------

    @JvmField val KW_VAR: IElementType = register("KW_VAR", "VAR")
    @JvmField val KW_VAR_INPUT: IElementType = register("KW_VAR_INPUT", "VAR_INPUT")
    @JvmField val KW_VAR_OUTPUT: IElementType = register("KW_VAR_OUTPUT", "VAR_OUTPUT")
    @JvmField val KW_VAR_IN_OUT: IElementType = register("KW_VAR_IN_OUT", "VAR_IN_OUT")
    @JvmField val KW_VAR_TEMP: IElementType = register("KW_VAR_TEMP", "VAR_TEMP")
    @JvmField val KW_VAR_STAT: IElementType = register("KW_VAR_STAT", "VAR_STAT")
    @JvmField val KW_VAR_INST: IElementType = register("KW_VAR_INST", "VAR_INST")
    @JvmField val KW_VAR_GLOBAL: IElementType = register("KW_VAR_GLOBAL", "VAR_GLOBAL")
    @JvmField val KW_VAR_EXTERNAL: IElementType = register("KW_VAR_EXTERNAL", "VAR_EXTERNAL")
    @JvmField val KW_VAR_CONSTANT: IElementType = register("KW_VAR_CONSTANT", "VAR_CONSTANT")
    @JvmField val KW_END_VAR: IElementType = register("KW_END_VAR", "END_VAR")
    @JvmField val KW_CONSTANT: IElementType = register("KW_CONSTANT", "CONSTANT")
    @JvmField val KW_RETAIN: IElementType = register("KW_RETAIN", "RETAIN")
    @JvmField val KW_PERSISTENT: IElementType = register("KW_PERSISTENT", "PERSISTENT")
    @JvmField val KW_AT: IElementType = register("KW_AT", "AT")

    // -------------------------------------------------------------------------
    // DUT / Type keywords
    // -------------------------------------------------------------------------

    @JvmField val KW_TYPE: IElementType = register("KW_TYPE", "TYPE")
    @JvmField val KW_END_TYPE: IElementType = register("KW_END_TYPE", "END_TYPE")
    @JvmField val KW_STRUCT: IElementType = register("KW_STRUCT", "STRUCT")
    @JvmField val KW_END_STRUCT: IElementType = register("KW_END_STRUCT", "END_STRUCT")
    @JvmField val KW_UNION: IElementType = register("KW_UNION", "UNION")
    @JvmField val KW_END_UNION: IElementType = register("KW_END_UNION", "END_UNION")
    @JvmField val KW_ARRAY: IElementType = register("KW_ARRAY", "ARRAY")
    @JvmField val KW_OF: IElementType = register("KW_OF", "OF")
    @JvmField val KW_POINTER: IElementType = register("KW_POINTER", "POINTER")
    @JvmField val KW_REFERENCE: IElementType = register("KW_REFERENCE", "REFERENCE")
    @JvmField val KW_TO: IElementType = register("KW_TO", "TO")
    @JvmField val KW_STRING: IElementType = register("KW_STRING", "STRING")
    @JvmField val KW_WSTRING: IElementType = register("KW_WSTRING", "WSTRING")

    // -------------------------------------------------------------------------
    // Control-flow keywords
    // -------------------------------------------------------------------------

    @JvmField val KW_IF: IElementType = register("KW_IF", "IF")
    @JvmField val KW_THEN: IElementType = register("KW_THEN", "THEN")
    @JvmField val KW_ELSIF: IElementType = register("KW_ELSIF", "ELSIF")
    @JvmField val KW_ELSE: IElementType = register("KW_ELSE", "ELSE")
    @JvmField val KW_END_IF: IElementType = register("KW_END_IF", "END_IF")
    @JvmField val KW_CASE: IElementType = register("KW_CASE", "CASE")
    @JvmField val KW_END_CASE: IElementType = register("KW_END_CASE", "END_CASE")
    @JvmField val KW_FOR: IElementType = register("KW_FOR", "FOR")
    @JvmField val KW_BY: IElementType = register("KW_BY", "BY")
    @JvmField val KW_DO: IElementType = register("KW_DO", "DO")
    @JvmField val KW_END_FOR: IElementType = register("KW_END_FOR", "END_FOR")
    @JvmField val KW_WHILE: IElementType = register("KW_WHILE", "WHILE")
    @JvmField val KW_END_WHILE: IElementType = register("KW_END_WHILE", "END_WHILE")
    @JvmField val KW_REPEAT: IElementType = register("KW_REPEAT", "REPEAT")
    @JvmField val KW_UNTIL: IElementType = register("KW_UNTIL", "UNTIL")
    @JvmField val KW_END_REPEAT: IElementType = register("KW_END_REPEAT", "END_REPEAT")
    @JvmField val KW_RETURN: IElementType = register("KW_RETURN", "RETURN")
    @JvmField val KW_EXIT: IElementType = register("KW_EXIT", "EXIT")
    @JvmField val KW_CONTINUE: IElementType = register("KW_CONTINUE", "CONTINUE")
    @JvmField val KW_JMP: IElementType = register("KW_JMP", "JMP")

    // -------------------------------------------------------------------------
    // Logical, literal & misc keywords
    // -------------------------------------------------------------------------

    @JvmField val KW_AND: IElementType = register("KW_AND", "AND")
    @JvmField val KW_OR: IElementType = register("KW_OR", "OR")
    @JvmField val KW_XOR: IElementType = register("KW_XOR", "XOR")
    @JvmField val KW_NOT: IElementType = register("KW_NOT", "NOT")
    @JvmField val KW_MOD: IElementType = register("KW_MOD", "MOD")
    @JvmField val KW_TRUE: IElementType = register("KW_TRUE", "TRUE")
    @JvmField val KW_FALSE: IElementType = register("KW_FALSE", "FALSE")
    @JvmField val KW_THIS: IElementType = register("KW_THIS", "THIS")
    @JvmField val KW_SUPER: IElementType = register("KW_SUPER", "SUPER")
    @JvmField val KW_NULL: IElementType = register("KW_NULL", "NULL")
    @JvmField val KW_ADR: IElementType = register("KW_ADR", "ADR")
    @JvmField val KW_SIZEOF: IElementType = register("KW_SIZEOF", "SIZEOF")
    @JvmField val KW_REF: IElementType = register("KW_REF", "REF")

    // -------------------------------------------------------------------------
    // Built-in elementary data types
    // -------------------------------------------------------------------------

    @JvmField val BUILTIN_TYPE: IElementType = register("BUILTIN_TYPE")

    // -------------------------------------------------------------------------
    // Literals & direct addresses
    // -------------------------------------------------------------------------

    @JvmField val INT_LITERAL: IElementType = register("INT_LITERAL")
    @JvmField val REAL_LITERAL: IElementType = register("REAL_LITERAL")
    @JvmField val TIME_LITERAL: IElementType = register("TIME_LITERAL")
    @JvmField val STRING_LITERAL: IElementType = register("STRING_LITERAL")
    @JvmField val WSTRING_LITERAL: IElementType = register("WSTRING_LITERAL")
    @JvmField val DIRECT_ADDRESS: IElementType = register("DIRECT_ADDRESS")

    // -------------------------------------------------------------------------
    // Operators & delimiters
    // -------------------------------------------------------------------------

    @JvmField val ASSIGN: IElementType = register("ASSIGN", ":=")
    @JvmField val OUTPUT_ASSIGN: IElementType = register("OUTPUT_ASSIGN", "=>")
    @JvmField val REF_ASSIGN: IElementType = register("REF_ASSIGN", "REF=")
    @JvmField val RANGE: IElementType = register("RANGE", "..")
    @JvmField val POWER: IElementType = register("POWER", "**")
    @JvmField val NEQ: IElementType = register("NEQ", "<>")
    @JvmField val LE: IElementType = register("LE", "<=")
    @JvmField val GE: IElementType = register("GE", ">=")
    @JvmField val EQ: IElementType = register("EQ", "=")
    @JvmField val LT: IElementType = register("LT", "<")
    @JvmField val GT: IElementType = register("GT", ">")
    @JvmField val PLUS: IElementType = register("PLUS", "+")
    @JvmField val MINUS: IElementType = register("MINUS", "-")
    @JvmField val MUL: IElementType = register("MUL", "*")
    @JvmField val DIV: IElementType = register("DIV", "/")
    @JvmField val LPAREN: IElementType = register("LPAREN", "(")
    @JvmField val RPAREN: IElementType = register("RPAREN", ")")
    @JvmField val LBRACKET: IElementType = register("LBRACKET", "[")
    @JvmField val RBRACKET: IElementType = register("RBRACKET", "]")
    @JvmField val DOT: IElementType = register("DOT", ".")
    @JvmField val COMMA: IElementType = register("COMMA", ",")
    @JvmField val COLON: IElementType = register("COLON", ":")
    @JvmField val SEMICOLON: IElementType = register("SEMICOLON", ";")
    @JvmField val CARET: IElementType = register("CARET", "^")
    @JvmField val HASH: IElementType = register("HASH", "#")
    @JvmField val AMP: IElementType = register("AMP", "&")

    // -------------------------------------------------------------------------
    // Comments, pragmas & identifiers
    // -------------------------------------------------------------------------

    @JvmField val LINE_COMMENT: IElementType = register("LINE_COMMENT")
    @JvmField val BLOCK_COMMENT: IElementType = register("BLOCK_COMMENT")
    @JvmField val PRAGMA: IElementType = register("PRAGMA")
    @JvmField val IDENTIFIER: IElementType = register("IDENTIFIER")

    /**
     * Grammar-Kit `tokenTypeFactory` entry point.
     *
     * Resolves canonical token names (e.g. `"KW_PROGRAM"`, `"ASSIGN"`, `"IDENTIFIER"`) as well as
     * literal keyword/operator aliases (e.g. `"PROGRAM"`, `":="`, `"REF="`) to the registered
     * singleton [IElementType]. Unknown names deterministically allocate and cache a new
     * [StTokenType].
     */
    @JvmStatic
    fun getTokenType(name: String): IElementType {
        registry[name]?.let { return it }
        aliases[name]?.let { return it }
        aliases[name.uppercase(Locale.ROOT)]?.let { return it }
        return registry.computeIfAbsent(name) { StTokenType(it) }
    }
}
