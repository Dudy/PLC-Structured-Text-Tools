package de.podolak.tools.twincat.st.inspections

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAssignmentOrCallStmt
import de.podolak.tools.twincat.st.psi.StDerefExpr
import de.podolak.tools.twincat.st.psi.StEqualityExpr
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StForStmt
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedInputArg
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StStructInitEntry
import de.podolak.tools.twincat.st.psi.StThisExpr
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import java.util.Locale

/**
 * Inspection detecting common TwinCAT 3.1 Structured Text coding pitfalls:
 * 1. Accidental `=` comparison used as a standalone statement instead of `:=` assignment.
 * 2. Assignment `:=` used inside `IF`, `ELSIF`, `WHILE`, or `UNTIL` boolean conditions.
 * 3. Unused `VAR` / `VAR_TEMP` local variables (excluding `VAR_INPUT`, `VAR_OUTPUT`, `VAR_IN_OUT`,
 *    `VAR_GLOBAL`, and `AT %...` direct-address variables).
 */
class StCommonPitfallsInspection : LocalInspectionTool(), DumbAware {

    override fun getDisplayName(): String = "Common Structured Text pitfalls"

    override fun getGroupDisplayName(): String = "TwinCAT Structured Text"

    override fun getShortName(): String = "StCommonPitfalls"

    override fun isEnabledByDefault(): Boolean = true

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val file = holder.file as? StFile ?: return PsiElementVisitor.EMPTY_VISITOR

        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                when (element) {
                    is StFile -> checkAssignmentsInConditions(element, holder)
                    is StAssignmentOrCallStmt -> checkAccidentalEqualityStatement(element, holder)
                    is StProgramDecl,
                    is StFunctionBlockDecl,
                    is StFunctionDecl,
                    is StMethodDecl,
                    is StPropertyGetDecl,
                    is StPropertySetDecl,
                    -> checkUnusedLocalVariables(element, holder)
                }
            }
        }
    }

    private fun checkAccidentalEqualityStatement(
        stmt: StAssignmentOrCallStmt,
        holder: ProblemsHolder,
    ) {
        if (stmt.assignmentTailList.isNotEmpty()) return
        val eqExpr = stmt.expr as? StEqualityExpr ?: return
        if (eqExpr.node.findChildByType(StTokenTypes.EQ) == null) return

        holder.registerProblem(
            eqExpr,
            "Accidental '=' comparison in statement; did you mean ':='?",
            ProblemHighlightType.GENERIC_ERROR_OR_WARNING,
            ReplaceEqWithAssignQuickFix(),
        )
    }

    private fun checkAssignmentsInConditions(file: StFile, holder: ProblemsHolder) {
        val ranges = findAssignmentsInConditions(file)
        for (range in ranges) {
            holder.registerProblem(
                file,
                "Assignment ':=' used inside condition; did you mean '='?",
                ProblemHighlightType.GENERIC_ERROR_OR_WARNING,
                range,
                ReplaceAssignWithEqQuickFix(),
            )
        }
    }

    private fun checkUnusedLocalVariables(container: PsiElement, holder: ProblemsHolder) {
        if (container is StMethodDecl) {
            if (PsiTreeUtil.getParentOfType(container, StInterfaceDecl::class.java) != null) return
            if (container.pouModifierList.any { it.text.equals("ABSTRACT", ignoreCase = true) }) return
        }

        val varBlocks = PsiTreeUtil.getChildrenOfTypeAsList(container, StVarBlock::class.java)
        if (varBlocks.isEmpty()) return

        val candidateVarBlocks = varBlocks.filter { block ->
            val headerKw = block.varBlockHeader.node.firstChildNode?.elementType
            headerKw == StTokenTypes.KW_VAR || headerKw == StTokenTypes.KW_VAR_TEMP
        }
        if (candidateVarBlocks.isEmpty()) return

        val usedNames = collectUsedVariableNames(container)
        for (block in candidateVarBlocks) {
            for (varDecl in block.varDeclList) {
                if (varDecl.atClause != null) continue
                for (nameDecl in varDecl.varNameDeclList) {
                    val name = nameDecl.name?.trim() ?: continue
                    if (name.lowercase(Locale.ROOT) !in usedNames) {
                        holder.registerProblem(
                            nameDecl,
                            "Local variable '$name' is never used",
                            ProblemHighlightType.LIKE_UNUSED_SYMBOL,
                            RemoveUnusedVariableQuickFix(),
                        )
                    }
                }
            }
        }
    }

    private fun collectUsedVariableNames(container: PsiElement): Set<String> {
        val isPouContainer = container is StProgramDecl || container is StFunctionBlockDecl
        val used = HashSet<String>()

        // Cache local variable names of nested scopes (METHOD / GET / SET) to respect shadowing
        val nestedShadowMap = HashMap<PsiElement, Set<String>>()
        fun getNestedShadowedNames(nestedScope: PsiElement): Set<String> =
            nestedShadowMap.getOrPut(nestedScope) {
                val names = HashSet<String>()
                for (block in PsiTreeUtil.getChildrenOfTypeAsList(nestedScope, StVarBlock::class.java)) {
                    for (decl in block.varDeclList) {
                        for (v in decl.varNameDeclList) {
                            v.name?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)?.let(names::add)
                        }
                    }
                }
                names
            }

        fun isShadowedInNestedScope(element: PsiElement, lowerName: String): Boolean {
            if (!isPouContainer) return false
            var cur: PsiElement? = element
            while (cur != null && cur !== container) {
                if (cur is StMethodDecl || cur is StPropertyGetDecl || cur is StPropertySetDecl) {
                    if (lowerName in getNestedShadowedNames(cur)) {
                        return true
                    }
                }
                cur = cur.parent
            }
            return false
        }

        for (refExpr in PsiTreeUtil.findChildrenOfType(container, StRefExpr::class.java)) {
            val lower = refExpr.text.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) continue
            if (!isShadowedInNestedScope(refExpr, lower)) {
                used.add(lower)
            }
        }

        for (forStmt in PsiTreeUtil.findChildrenOfType(container, StForStmt::class.java)) {
            val loopName = forStmt.node.findChildByType(StTokenTypes.IDENTIFIER)?.text?.trim()?.lowercase(Locale.ROOT)
                ?: continue
            if (!isShadowedInNestedScope(forStmt, loopName)) {
                used.add(loopName)
            }
        }

        for (memberAccess in PsiTreeUtil.findChildrenOfType(container, StMemberAccessExpr::class.java)) {
            if (isThisReceiver(memberAccess.expr)) {
                val memberName = memberAccess.node.findChildByType(StTokenTypes.IDENTIFIER)
                    ?.text?.trim()?.lowercase(Locale.ROOT) ?: continue
                used.add(memberName)
            }
        }

        return used
    }

    private fun isThisReceiver(expr: PsiElement): Boolean = when (expr) {
        is StThisExpr -> true
        is StDerefExpr -> expr.expr is StThisExpr
        else -> false
    }

    companion object {
        private data class Token(
            val type: IElementType,
            val start: Int,
            val end: Int,
        )

        private val CONDITION_STOP_TOKENS: Set<IElementType> = setOf(
            StTokenTypes.KW_END_IF,
            StTokenTypes.KW_ELSIF,
            StTokenTypes.KW_ELSE,
            StTokenTypes.KW_END_WHILE,
            StTokenTypes.KW_END_REPEAT,
            StTokenTypes.KW_END_FOR,
            StTokenTypes.KW_END_CASE,
            StTokenTypes.KW_END_PROGRAM,
            StTokenTypes.KW_END_FUNCTION_BLOCK,
            StTokenTypes.KW_END_FUNCTION,
            StTokenTypes.KW_END_METHOD,
            StTokenTypes.KW_END_PROPERTY,
            StTokenTypes.KW_END_GET,
            StTokenTypes.KW_END_SET,
            StTokenTypes.KW_END_ACTION,
            StTokenTypes.SEMICOLON,
        )

        internal fun findAssignmentsInConditions(file: StFile): List<TextRange> {
            val tokens = tokenize(file.text)
            if (tokens.isEmpty()) return emptyList()

            val result = mutableListOf<TextRange>()
            var i = 0
            while (i < tokens.size) {
                val tok = tokens[i]
                val stopToken: IElementType? = when (tok.type) {
                    StTokenTypes.KW_IF, StTokenTypes.KW_ELSIF -> StTokenTypes.KW_THEN
                    StTokenTypes.KW_WHILE -> StTokenTypes.KW_DO
                    StTokenTypes.KW_UNTIL -> StTokenTypes.KW_END_REPEAT
                    else -> null
                }

                if (stopToken != null) {
                    val parenCallStack = ArrayDeque<Boolean>()
                    var prevType: IElementType? = tok.type
                    var j = i + 1
                    while (j < tokens.size) {
                        val condTok = tokens[j]
                        if (condTok.type == stopToken || condTok.type in CONDITION_STOP_TOKENS) {
                            break
                        }
                        when (condTok.type) {
                            StTokenTypes.LPAREN -> {
                                val isCallLike = prevType == StTokenTypes.IDENTIFIER ||
                                    prevType == StTokenTypes.RPAREN ||
                                    prevType == StTokenTypes.RBRACKET ||
                                    prevType == StTokenTypes.CARET ||
                                    prevType == StTokenTypes.BUILTIN_TYPE ||
                                    prevType == StTokenTypes.KW_STRING ||
                                    prevType == StTokenTypes.KW_WSTRING
                                parenCallStack.addLast(isCallLike)
                            }

                            StTokenTypes.RPAREN -> {
                                if (parenCallStack.isNotEmpty()) {
                                    parenCallStack.removeLast()
                                }
                            }

                            StTokenTypes.ASSIGN -> {
                                val leaf = file.findElementAt(condTok.start)
                                val parent = leaf?.parent
                                val isNamedArgOrStructInit = parent is StNamedInputArg ||
                                    parent is StStructInitEntry ||
                                    parenCallStack.lastOrNull() == true
                                if (!isNamedArgOrStructInit) {
                                    result.add(TextRange(condTok.start, condTok.end))
                                }
                            }
                        }
                        prevType = condTok.type
                        j++
                    }
                    i = j
                    continue
                }
                i++
            }
            return result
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
    }
}

/**
 * Quick-Fix replacing an accidental `=` operator in a standalone statement with `:=`.
 */
class ReplaceEqWithAssignQuickFix : LocalQuickFix {

    override fun getName(): String = "Replace '=' with ':='"

    override fun getFamilyName(): String = "Replace '=' with ':='"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val eqExpr = descriptor.psiElement as? StEqualityExpr ?: return
        val eqNode = eqExpr.node.findChildByType(StTokenTypes.EQ) ?: return
        val docManager = PsiDocumentManager.getInstance(project)
        val document = docManager.getDocument(eqExpr.containingFile) ?: return
        val range = eqNode.textRange
        document.replaceString(range.startOffset, range.endOffset, ":=")
        docManager.commitDocument(document)
    }
}

/**
 * Quick-Fix replacing an assignment `:=` inside a boolean condition with `=`.
 */
class ReplaceAssignWithEqQuickFix : LocalQuickFix {

    override fun getName(): String = "Replace ':=' with '='"

    override fun getFamilyName(): String = "Replace ':=' with '='"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val file = descriptor.psiElement?.containingFile ?: return
        val range = descriptor.textRangeInElement ?: descriptor.psiElement.textRange
        val docManager = PsiDocumentManager.getInstance(project)
        val document = docManager.getDocument(file) ?: return
        if (range.startOffset >= 0 && range.endOffset <= document.textLength &&
            document.charsSequence.subSequence(range.startOffset, range.endOffset).toString() == ":="
        ) {
            document.replaceString(range.startOffset, range.endOffset, "=")
            docManager.commitDocument(document)
        }
    }
}

/**
 * Quick-Fix removing an unused variable declaration from a `VAR` / `VAR_TEMP` block.
 */
class RemoveUnusedVariableQuickFix : LocalQuickFix {

    override fun getName(): String = "Remove unused variable"

    override fun getFamilyName(): String = "Remove unused variable"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val varNameDecl = descriptor.psiElement as? StVarNameDecl ?: return
        val varDecl = varNameDecl.parent as? StVarDecl ?: return
        val file = varDecl.containingFile ?: return
        val docManager = PsiDocumentManager.getInstance(project)
        val document = docManager.getDocument(file) ?: return

        val nameDecls = varDecl.varNameDeclList
        if (nameDecls.size > 1) {
            val idx = nameDecls.indexOf(varNameDecl)
            if (idx < 0) return
            val deleteStart: Int
            val deleteEnd: Int
            if (idx < nameDecls.lastIndex) {
                deleteStart = varNameDecl.textRange.startOffset
                deleteEnd = nameDecls[idx + 1].textRange.startOffset
            } else {
                deleteStart = nameDecls[idx - 1].textRange.endOffset
                deleteEnd = varNameDecl.textRange.endOffset
            }
            document.deleteString(deleteStart, deleteEnd)
            docManager.commitDocument(document)
            return
        }

        val text = document.charsSequence
        val declRange = varDecl.textRange
        val lineStart = StInspectionTextUtil.lineStartOffset(text, declRange.startOffset)
        val lineEnd = StInspectionTextUtil.lineEndWithOptionalNewline(text, declRange.endOffset)

        val isWholeLine = StInspectionTextUtil.isOnlyHorizontalWhitespace(text, lineStart, declRange.startOffset) &&
            StInspectionTextUtil.isTrailingWhitespaceOrNewline(text, declRange.endOffset, lineEnd)

        if (isWholeLine) {
            document.deleteString(lineStart, lineEnd)
        } else {
            document.deleteString(declRange.startOffset, declRange.endOffset)
        }
        docManager.commitDocument(document)
    }
}
