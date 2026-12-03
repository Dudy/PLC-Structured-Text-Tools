package de.podolak.tools.twincat.st.inspections

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes

/**
 * Inspection enforcing the TwinCAT / IEC 61131-3 convention that all `VAR ... END_VAR`
 * declaration blocks appear above executable statements within a POU (`PROGRAM`,
 * `FUNCTION_BLOCK`, `FUNCTION`), `METHOD`, `PROPERTY` accessor (`GET` / `SET`), or `ACTION`.
 */
class VarOrderConventionInspection : LocalInspectionTool(), DumbAware {

    override fun getDisplayName(): String = "VAR block placed after statements"

    override fun getGroupDisplayName(): String = "TwinCAT Structured Text"

    override fun getShortName(): String = "StVarOrderConvention"

    override fun isEnabledByDefault(): Boolean = true

    override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor>? {
        if (file !is StFile) return null
        val violations = findMisplacedVarBlocks(file.text)
        if (violations.isEmpty()) return null

        return violations.map { violation ->
            manager.createProblemDescriptor(
                file,
                TextRange(violation.varStart, violation.varEnd),
                "VAR declaration block must appear before executable statements in ${violation.containerLabel}",
                ProblemHighlightType.GENERIC_ERROR_OR_WARNING,
                isOnTheFly,
                MoveVarBlockAboveStatementsQuickFix(),
            )
        }.toTypedArray()
    }

    internal data class MisplacedVarBlock(
        val varStart: Int,
        val varEnd: Int,
        val firstStatementStart: Int,
        val containerLabel: String,
    )

    internal companion object {

        private data class Token(
            val type: IElementType,
            val start: Int,
            val end: Int,
        )

        private enum class ContainerKind(val label: String, val endToken: IElementType, val checksVarOrder: Boolean) {
            PROGRAM("PROGRAM", StTokenTypes.KW_END_PROGRAM, true),
            FUNCTION_BLOCK("FUNCTION_BLOCK", StTokenTypes.KW_END_FUNCTION_BLOCK, true),
            FUNCTION("FUNCTION", StTokenTypes.KW_END_FUNCTION, true),
            METHOD("METHOD", StTokenTypes.KW_END_METHOD, true),
            PROPERTY_GET("GET", StTokenTypes.KW_END_GET, true),
            PROPERTY_SET("SET", StTokenTypes.KW_END_SET, true),
            ACTION("ACTION", StTokenTypes.KW_END_ACTION, true),
            PROPERTY("PROPERTY", StTokenTypes.KW_END_PROPERTY, false),
            INTERFACE("INTERFACE", StTokenTypes.KW_END_INTERFACE, false),
            TYPE("TYPE", StTokenTypes.KW_END_TYPE, false),
        }

        private data class ContainerFrame(
            val kind: ContainerKind,
            var firstStatementStart: Int? = null,
        )

        private val VAR_BLOCK_KEYWORDS: Set<IElementType> = setOf(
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
        )

        private val ACCESS_MODIFIERS: Set<IElementType> = setOf(
            StTokenTypes.KW_PUBLIC,
            StTokenTypes.KW_PRIVATE,
            StTokenTypes.KW_PROTECTED,
            StTokenTypes.KW_INTERNAL,
        )

        private val POU_MODIFIERS: Set<IElementType> = ACCESS_MODIFIERS + setOf(
            StTokenTypes.KW_ABSTRACT,
            StTokenTypes.KW_FINAL,
        )

        private val CONTAINER_OPENERS: Map<IElementType, ContainerKind> = mapOf(
            StTokenTypes.KW_PROGRAM to ContainerKind.PROGRAM,
            StTokenTypes.KW_FUNCTION_BLOCK to ContainerKind.FUNCTION_BLOCK,
            StTokenTypes.KW_FUNCTION to ContainerKind.FUNCTION,
            StTokenTypes.KW_METHOD to ContainerKind.METHOD,
            StTokenTypes.KW_GET to ContainerKind.PROPERTY_GET,
            StTokenTypes.KW_SET to ContainerKind.PROPERTY_SET,
            StTokenTypes.KW_ACTION to ContainerKind.ACTION,
            StTokenTypes.KW_PROPERTY to ContainerKind.PROPERTY,
            StTokenTypes.KW_INTERFACE to ContainerKind.INTERFACE,
            StTokenTypes.KW_TYPE to ContainerKind.TYPE,
        )

        private val CONTAINER_CLOSERS: Set<IElementType> =
            ContainerKind.entries.mapTo(HashSet()) { it.endToken }

        fun findMisplacedVarBlocks(text: String): List<MisplacedVarBlock> {
            val tokens = tokenize(text)
            if (tokens.isEmpty()) return emptyList()

            val violations = mutableListOf<MisplacedVarBlock>()
            val stack = ArrayDeque<ContainerFrame>()
            var i = 0

            while (i < tokens.size) {
                val tok = tokens[i]

                // Close matching container frame
                val top = stack.lastOrNull()
                if (top != null && tok.type == top.kind.endToken) {
                    stack.removeLast()
                    i++
                    continue
                }

                // Open new container frame and skip its declaration header
                val openerKind = CONTAINER_OPENERS[tok.type]
                if (openerKind != null) {
                    stack.addLast(ContainerFrame(openerKind))
                    i = skipContainerHeader(tokens, i + 1, openerKind)
                    continue
                }

                // Inside non-statement containers (TYPE, INTERFACE, PROPERTY), ignore body tokens
                if (top == null || !top.kind.checksVarOrder) {
                    i++
                    continue
                }

                // Check VAR* ... END_VAR blocks
                if (tok.type in VAR_BLOCK_KEYWORDS) {
                    val varStart = tok.start
                    val endIdx = findMatchingEndVar(tokens, i + 1)
                    val varEnd = if (endIdx < tokens.size && tokens[endIdx].type == StTokenTypes.KW_END_VAR) {
                        tokens[endIdx].end
                    } else if (endIdx > i) {
                        tokens[endIdx - 1].end
                    } else {
                        tok.end
                    }

                    val firstStmt = top.firstStatementStart
                    if (firstStmt != null) {
                        violations.add(
                            MisplacedVarBlock(
                                varStart = varStart,
                                varEnd = varEnd,
                                firstStatementStart = firstStmt,
                                containerLabel = top.kind.label,
                            ),
                        )
                    }
                    i = if (endIdx < tokens.size && tokens[endIdx].type == StTokenTypes.KW_END_VAR) {
                        endIdx + 1
                    } else {
                        endIdx
                    }
                    continue
                }

                // Skip standalone pragmas (e.g. {attribute ...} before VAR or METHOD)
                if (tok.type == StTokenTypes.PRAGMA) {
                    i++
                    continue
                }

                // Any other token inside a POU / METHOD / GET / SET / ACTION is part of a statement
                if (tok.type !in CONTAINER_CLOSERS && top.firstStatementStart == null) {
                    top.firstStatementStart = tok.start
                }
                i++
            }

            return violations
        }

        private fun tokenize(text: String): List<Token> {
            val lexer = StLexerAdapter()
            lexer.start(text)
            val tokens = ArrayList<Token>(128)
            while (true) {
                val type = lexer.tokenType ?: break
                if (type != TokenType.WHITE_SPACE && !StTokenSets.COMMENTS.contains(type)) {
                    tokens.add(Token(type, lexer.tokenStart, lexer.tokenEnd))
                }
                lexer.advance()
            }
            return tokens
        }

        private fun skipContainerHeader(tokens: List<Token>, startIdx: Int, kind: ContainerKind): Int {
            var i = startIdx
            when (kind) {
                ContainerKind.PROGRAM -> {
                    while (i < tokens.size && tokens[i].type in POU_MODIFIERS) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.IDENTIFIER) i++
                }

                ContainerKind.FUNCTION_BLOCK -> {
                    while (i < tokens.size && tokens[i].type in POU_MODIFIERS) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.IDENTIFIER) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.KW_EXTENDS) {
                        i = skipQualifiedName(tokens, i + 1)
                    }
                    if (i < tokens.size && tokens[i].type == StTokenTypes.KW_IMPLEMENTS) {
                        i = skipQualifiedNameList(tokens, i + 1)
                    }
                }

                ContainerKind.FUNCTION,
                ContainerKind.METHOD,
                ContainerKind.PROPERTY,
                -> {
                    while (i < tokens.size && tokens[i].type in POU_MODIFIERS) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.IDENTIFIER) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.COLON) {
                        i = skipTypeRef(tokens, i + 1)
                    }
                }

                ContainerKind.PROPERTY_GET,
                ContainerKind.PROPERTY_SET,
                -> {
                    while (i < tokens.size && tokens[i].type in ACCESS_MODIFIERS) i++
                }

                ContainerKind.ACTION -> {
                    if (i < tokens.size && tokens[i].type == StTokenTypes.IDENTIFIER) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.COLON) i++
                }

                ContainerKind.INTERFACE -> {
                    while (i < tokens.size && tokens[i].type in POU_MODIFIERS) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.IDENTIFIER) i++
                    if (i < tokens.size && tokens[i].type == StTokenTypes.KW_EXTENDS) {
                        i = skipQualifiedNameList(tokens, i + 1)
                    }
                }

                ContainerKind.TYPE -> Unit
            }
            return i
        }

        private fun skipQualifiedName(tokens: List<Token>, startIdx: Int): Int {
            var i = startIdx
            if (i < tokens.size && tokens[i].type == StTokenTypes.IDENTIFIER) {
                i++
                while (i + 1 < tokens.size &&
                    tokens[i].type == StTokenTypes.DOT &&
                    tokens[i + 1].type == StTokenTypes.IDENTIFIER
                ) {
                    i += 2
                }
            }
            return i
        }

        private fun skipQualifiedNameList(tokens: List<Token>, startIdx: Int): Int {
            var i = skipQualifiedName(tokens, startIdx)
            while (i < tokens.size && tokens[i].type == StTokenTypes.COMMA) {
                i = skipQualifiedName(tokens, i + 1)
            }
            return i
        }

        private fun skipTypeRef(tokens: List<Token>, startIdx: Int): Int {
            var i = startIdx
            while (i < tokens.size) {
                when (tokens[i].type) {
                    StTokenTypes.KW_POINTER, StTokenTypes.KW_REFERENCE -> {
                        i++
                        if (i < tokens.size && tokens[i].type == StTokenTypes.KW_TO) i++
                    }

                    StTokenTypes.KW_ARRAY -> {
                        i++
                        if (i < tokens.size && tokens[i].type == StTokenTypes.LBRACKET) {
                            i = skipBalanced(tokens, i, StTokenTypes.LBRACKET, StTokenTypes.RBRACKET)
                        }
                        if (i < tokens.size && tokens[i].type == StTokenTypes.KW_OF) i++
                    }

                    else -> break
                }
            }

            if (i < tokens.size) {
                when (tokens[i].type) {
                    StTokenTypes.BUILTIN_TYPE,
                    StTokenTypes.KW_STRING,
                    StTokenTypes.KW_WSTRING,
                    -> i++

                    StTokenTypes.IDENTIFIER -> i = skipQualifiedName(tokens, i)
                }
            }

            if (i < tokens.size && tokens[i].type == StTokenTypes.LPAREN) {
                i = skipBalanced(tokens, i, StTokenTypes.LPAREN, StTokenTypes.RPAREN)
            } else if (i < tokens.size && tokens[i].type == StTokenTypes.LBRACKET) {
                i = skipBalanced(tokens, i, StTokenTypes.LBRACKET, StTokenTypes.RBRACKET)
            }
            return i
        }

        private fun skipBalanced(
            tokens: List<Token>,
            openIdx: Int,
            openType: IElementType,
            closeType: IElementType,
        ): Int {
            var depth = 0
            var i = openIdx
            while (i < tokens.size) {
                when (tokens[i].type) {
                    openType -> depth++
                    closeType -> {
                        depth--
                        if (depth == 0) return i + 1
                    }
                }
                i++
            }
            return i
        }

        private fun findMatchingEndVar(tokens: List<Token>, startIdx: Int): Int {
            var i = startIdx
            while (i < tokens.size) {
                val t = tokens[i].type
                if (t == StTokenTypes.KW_END_VAR || t in CONTAINER_OPENERS || t in CONTAINER_CLOSERS) {
                    return i
                }
                i++
            }
            return i
        }
    }
}

/**
 * Quick-Fix moving a misplaced `VAR ... END_VAR` block above the first executable statement
 * in its enclosing POU, method, property accessor, or action.
 */
class MoveVarBlockAboveStatementsQuickFix : LocalQuickFix {

    override fun getName(): String = "Move VAR block above statements"

    override fun getFamilyName(): String = "Move VAR block above statements"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val file = descriptor.psiElement as? StFile ?: return
        val docManager = PsiDocumentManager.getInstance(project)
        val document = docManager.getDocument(file) ?: return
        val targetRange = descriptor.textRangeInElement ?: return

        val violation = VarOrderConventionInspection.findMisplacedVarBlocks(document.text)
            .firstOrNull { it.varStart == targetRange.startOffset }
            ?: VarOrderConventionInspection.findMisplacedVarBlocks(document.text)
                .firstOrNull { targetRange.startOffset in it.varStart..it.varEnd }
            ?: return

        if (violation.firstStatementStart >= violation.varStart) return

        val text = document.charsSequence
        val stmtLineStart = lineStartOffset(text, violation.firstStatementStart)
        val varLineStart = lineStartOffset(text, violation.varStart)
        val varLineEnd = lineEndWithOptionalNewline(text, violation.varEnd)

        val isWholeLineBlock = isOnlyHorizontalWhitespace(text, varLineStart, violation.varStart) &&
            isTrailingWhitespaceOrNewline(text, violation.varEnd, varLineEnd)

        if (isWholeLineBlock) {
            val rawBlock = text.subSequence(varLineStart, varLineEnd).toString()
            val blockToInsert = if (rawBlock.endsWith('\n')) rawBlock else "$rawBlock\n"
            document.deleteString(varLineStart, varLineEnd)
            document.insertString(stmtLineStart, blockToInsert)
        } else {
            val rawBlock = text.subSequence(violation.varStart, violation.varEnd).toString()
            val stmtIndent = extractLineIndent(text, stmtLineStart)
            var deleteStart = violation.varStart
            while (deleteStart > 0 && (text[deleteStart - 1] == ' ' || text[deleteStart - 1] == '\t')) {
                deleteStart--
            }
            document.deleteString(deleteStart, violation.varEnd)
            document.insertString(stmtLineStart, "$stmtIndent$rawBlock\n")
        }

        docManager.commitDocument(document)
    }

    private fun lineStartOffset(text: CharSequence, offset: Int): Int =
        StInspectionTextUtil.lineStartOffset(text, offset)

    private fun lineEndWithOptionalNewline(text: CharSequence, offset: Int): Int =
        StInspectionTextUtil.lineEndWithOptionalNewline(text, offset)

    private fun isOnlyHorizontalWhitespace(text: CharSequence, start: Int, end: Int): Boolean =
        StInspectionTextUtil.isOnlyHorizontalWhitespace(text, start, end)

    private fun isTrailingWhitespaceOrNewline(text: CharSequence, start: Int, end: Int): Boolean =
        StInspectionTextUtil.isTrailingWhitespaceOrNewline(text, start, end)

    private fun extractLineIndent(text: CharSequence, lineStart: Int): String =
        StInspectionTextUtil.extractLineIndent(text, lineStart)
}

internal object StInspectionTextUtil {

    fun lineStartOffset(text: CharSequence, offset: Int): Int {
        var i = offset.coerceIn(0, text.length)
        while (i > 0 && text[i - 1] != '\n') {
            i--
        }
        return i
    }

    fun lineEndWithOptionalNewline(text: CharSequence, offset: Int): Int {
        var i = offset.coerceIn(0, text.length)
        while (i < text.length && text[i] != '\n') {
            i++
        }
        if (i < text.length && text[i] == '\n') {
            i++
        }
        return i
    }

    fun isOnlyHorizontalWhitespace(text: CharSequence, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (text[i] != ' ' && text[i] != '\t') return false
        }
        return true
    }

    fun isTrailingWhitespaceOrNewline(text: CharSequence, start: Int, end: Int): Boolean {
        for (i in start until end) {
            val c = text[i]
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') return false
        }
        return true
    }

    fun extractLineIndent(text: CharSequence, offset: Int): String {
        val start = lineStartOffset(text, offset)
        var end = start
        while (end < text.length && (text[end] == ' ' || text[end] == '\t')) {
            end++
        }
        return text.subSequence(start, end).toString()
    }
}
