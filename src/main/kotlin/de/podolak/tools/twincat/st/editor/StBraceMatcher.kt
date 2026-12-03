package de.podolak.tools.twincat.st.editor

import com.intellij.lang.BracePair
import com.intellij.lang.PairedBraceMatcher
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StUnionTypeDef

/**
 * [PairedBraceMatcher] for TwinCAT 3.1 Structured Text matching delimiters (`()`, `[]`) and all
 * structural IEC 61131-3 / TwinCAT OOP keyword blocks (`VAR*`/`END_VAR`, `IF`/`END_IF`,
 * `METHOD`/`END_METHOD`, `STRUCT`/`END_STRUCT`, etc.).
 */
class StBraceMatcher : PairedBraceMatcher {

    override fun getPairs(): Array<BracePair> = PAIRS

    override fun isPairedBracesAllowedBeforeType(
        lbraceType: IElementType,
        contextType: IElementType?,
    ): Boolean {
        if (contextType == null) return true
        return ALLOWED_BEFORE_AUTO_BRACE.contains(contextType) || StTokenSets.OPERATORS.contains(contextType)
    }

    override fun getCodeConstructStart(file: PsiFile, openingBraceOffset: Int): Int {
        if (openingBraceOffset < 0 || openingBraceOffset >= file.textLength) {
            return openingBraceOffset
        }
        val element = file.findElementAt(openingBraceOffset) ?: return openingBraceOffset
        val parent = element.parent
        val tokenType = element.node?.elementType
        val declarationStart = when {
            tokenType == StTokenTypes.KW_STRUCT && parent is StStructTypeDef ->
                parent.nameIdentifier?.textRange?.startOffset
            tokenType == StTokenTypes.KW_UNION && parent is StUnionTypeDef ->
                parent.nameIdentifier?.textRange?.startOffset
            tokenType == StTokenTypes.LPAREN && parent is StEnumTypeDef ->
                parent.nameIdentifier?.textRange?.startOffset
            else -> null
        }
        return declarationStart ?: openingBraceOffset
    }

    companion object {
        private val PAIRS: Array<BracePair> = arrayOf(
            // Non-structural delimiters
            BracePair(StTokenTypes.LPAREN, StTokenTypes.RPAREN, false),
            BracePair(StTokenTypes.LBRACKET, StTokenTypes.RBRACKET, false),
            // VAR declaration blocks
            BracePair(StTokenTypes.KW_VAR, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_INPUT, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_OUTPUT, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_IN_OUT, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_TEMP, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_STAT, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_INST, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_GLOBAL, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_EXTERNAL, StTokenTypes.KW_END_VAR, true),
            BracePair(StTokenTypes.KW_VAR_CONSTANT, StTokenTypes.KW_END_VAR, true),
            // Control-flow blocks
            BracePair(StTokenTypes.KW_IF, StTokenTypes.KW_END_IF, true),
            BracePair(StTokenTypes.KW_CASE, StTokenTypes.KW_END_CASE, true),
            BracePair(StTokenTypes.KW_FOR, StTokenTypes.KW_END_FOR, true),
            BracePair(StTokenTypes.KW_WHILE, StTokenTypes.KW_END_WHILE, true),
            BracePair(StTokenTypes.KW_REPEAT, StTokenTypes.KW_END_REPEAT, true),
            // DUT / Type blocks
            BracePair(StTokenTypes.KW_TYPE, StTokenTypes.KW_END_TYPE, true),
            BracePair(StTokenTypes.KW_STRUCT, StTokenTypes.KW_END_STRUCT, true),
            BracePair(StTokenTypes.KW_UNION, StTokenTypes.KW_END_UNION, true),
            // POU / Interface blocks
            BracePair(StTokenTypes.KW_PROGRAM, StTokenTypes.KW_END_PROGRAM, true),
            BracePair(StTokenTypes.KW_FUNCTION_BLOCK, StTokenTypes.KW_END_FUNCTION_BLOCK, true),
            BracePair(StTokenTypes.KW_FUNCTION, StTokenTypes.KW_END_FUNCTION, true),
            BracePair(StTokenTypes.KW_INTERFACE, StTokenTypes.KW_END_INTERFACE, true),
            // OOP / POU member blocks
            BracePair(StTokenTypes.KW_METHOD, StTokenTypes.KW_END_METHOD, true),
            BracePair(StTokenTypes.KW_PROPERTY, StTokenTypes.KW_END_PROPERTY, true),
            BracePair(StTokenTypes.KW_GET, StTokenTypes.KW_END_GET, true),
            BracePair(StTokenTypes.KW_SET, StTokenTypes.KW_END_SET, true),
            BracePair(StTokenTypes.KW_ACTION, StTokenTypes.KW_END_ACTION, true),
        )

        private val ALLOWED_BEFORE_AUTO_BRACE: TokenSet = TokenSet.create(
            TokenType.WHITE_SPACE,
            StTokenTypes.LINE_COMMENT,
            StTokenTypes.BLOCK_COMMENT,
            StTokenTypes.RPAREN,
            StTokenTypes.RBRACKET,
            StTokenTypes.COMMA,
            StTokenTypes.SEMICOLON,
            StTokenTypes.COLON,
            StTokenTypes.DOT,
        )
    }
}
