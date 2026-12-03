package de.podolak.tools.twincat.st.editor

import com.intellij.icons.AllIcons
import com.intellij.lang.Language
import com.intellij.psi.PsiElement
import com.intellij.ui.breadcrumbs.BreadcrumbsProvider
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StCaseBranch
import de.podolak.tools.twincat.st.psi.StCaseStmt
import de.podolak.tools.twincat.st.psi.StElseClause
import de.podolak.tools.twincat.st.psi.StElsifClause
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StForStmt
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StIfStmt
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StRepeatStmt
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StWhileStmt
import javax.swing.Icon

/**
 * [BreadcrumbsProvider] for Beckhoff TwinCAT 3.1 Structured Text ([StLanguage]).
 *
 * Supplies concise breadcrumb labels, tooltips, and icons for POUs, interfaces, OOP members
 * (`METHOD`, `PROPERTY`, `GET`, `SET`, `ACTION`), DUT type definitions, `VAR*` blocks, and
 * control-flow blocks (`IF`, `ELSIF`, `ELSE`, `CASE`, `FOR`, `WHILE`, `REPEAT`).
 */
class StBreadcrumbsProvider : BreadcrumbsProvider {

    override fun getLanguages(): Array<Language> = LANGUAGES

    override fun isShownByDefault(): Boolean = true

    override fun acceptElement(element: PsiElement): Boolean = when (element) {
        is StProgramDecl,
        is StFunctionBlockDecl,
        is StFunctionDecl,
        is StInterfaceDecl,
        is StMethodDecl,
        is StPropertyDecl,
        is StPropertyGetDecl,
        is StPropertySetDecl,
        is StActionDecl,
        is StStructTypeDef,
        is StUnionTypeDef,
        is StEnumTypeDef,
        is StAliasTypeDef,
        is StVarBlock,
        is StIfStmt,
        is StElsifClause,
        is StElseClause,
        is StCaseStmt,
        is StCaseBranch,
        is StForStmt,
        is StWhileStmt,
        is StRepeatStmt,
        -> true

        else -> false
    }

    override fun getElementInfo(element: PsiElement): String = when (element) {
        is StProgramDecl -> element.name ?: "PROGRAM"
        is StFunctionBlockDecl -> element.name ?: "FUNCTION_BLOCK"
        is StFunctionDecl -> element.name ?: "FUNCTION"
        is StInterfaceDecl -> element.name ?: "INTERFACE"
        is StMethodDecl -> element.name ?: "METHOD"
        is StPropertyDecl -> element.name ?: "PROPERTY"
        is StPropertyGetDecl -> "GET"
        is StPropertySetDecl -> "SET"
        is StActionDecl -> element.name ?: "ACTION"
        is StStructTypeDef -> element.name ?: "STRUCT"
        is StUnionTypeDef -> element.name ?: "UNION"
        is StEnumTypeDef -> element.name ?: "ENUM"
        is StAliasTypeDef -> element.name ?: "ALIAS"
        is StVarBlock -> normalizeSpaces(element.varBlockHeader.text)
        is StIfStmt -> formatKeywordWithExpr("IF", element.expr?.text)
        is StElsifClause -> formatKeywordWithExpr("ELSIF", element.expr?.text)
        is StElseClause -> "ELSE"
        is StCaseStmt -> formatKeywordWithExpr("CASE", element.expr?.text)
        is StCaseBranch -> {
            val labels = element.caseLabelList.joinToString(", ") { normalizeSpaces(it.text) }
            if (labels.isEmpty()) "CASE:" else "${truncate(labels)}:"
        }
        is StForStmt -> formatForBreadcrumb(element)
        is StWhileStmt -> formatKeywordWithExpr("WHILE", element.expr?.text)
        is StRepeatStmt -> {
            val cond = element.expr?.text
            if (cond.isNullOrBlank()) "REPEAT" else "REPEAT UNTIL ${truncate(normalizeSpaces(cond))}"
        }
        else -> ""
    }

    override fun getElementIcon(element: PsiElement): Icon? = when (element) {
        is StProgramDecl -> TcIcons.TC_PRG
        is StFunctionBlockDecl -> TcIcons.TC_FB
        is StFunctionDecl -> TcIcons.TC_FUN
        is StInterfaceDecl -> TcIcons.TC_POU
        is StMethodDecl -> AllIcons.Nodes.Method
        is StPropertyDecl -> AllIcons.Nodes.Property
        is StPropertyGetDecl -> AllIcons.Nodes.PropertyRead
        is StPropertySetDecl -> AllIcons.Nodes.PropertyWrite
        is StActionDecl -> AllIcons.Nodes.MethodReference
        is StStructTypeDef,
        is StUnionTypeDef,
        is StEnumTypeDef,
        is StAliasTypeDef,
        -> TcIcons.TC_DUT
        is StVarBlock -> {
            if (StStructureViewElement.isTopLevelGlobalVarBlock(element)) {
                TcIcons.TC_GVL
            } else {
                AllIcons.Nodes.Variable
            }
        }
        else -> null
    }

    override fun getElementTooltip(element: PsiElement): String? = when (element) {
        is StProgramDecl -> "PROGRAM ${element.name.orEmpty()}".trim()
        is StFunctionBlockDecl -> "FUNCTION_BLOCK ${element.name.orEmpty()}".trim()
        is StFunctionDecl -> buildString {
            append("FUNCTION ").append(element.name.orEmpty())
            element.returnTypeClause?.typeRef?.text?.let { append(" : ").append(normalizeSpaces(it)) }
        }.trim()
        is StInterfaceDecl -> "INTERFACE ${element.name.orEmpty()}".trim()
        is StMethodDecl -> buildString {
            append("METHOD ").append(element.name.orEmpty())
            element.returnTypeClause?.typeRef?.text?.let { append(" : ").append(normalizeSpaces(it)) }
        }.trim()
        is StPropertyDecl -> buildString {
            append("PROPERTY ").append(element.name.orEmpty())
            element.returnTypeClause?.typeRef?.text?.let { append(" : ").append(normalizeSpaces(it)) }
        }.trim()
        is StPropertyGetDecl -> "Property GET accessor"
        is StPropertySetDecl -> "Property SET accessor"
        is StActionDecl -> "ACTION ${element.name.orEmpty()}".trim()
        is StStructTypeDef -> "STRUCT ${element.name.orEmpty()}".trim()
        is StUnionTypeDef -> "UNION ${element.name.orEmpty()}".trim()
        is StEnumTypeDef -> "ENUM ${element.name.orEmpty()}".trim()
        is StAliasTypeDef -> "ALIAS ${element.name.orEmpty()}".trim()
        is StVarBlock -> normalizeSpaces(element.varBlockHeader.text)
        is StIfStmt -> element.expr?.text?.let { "IF ${normalizeSpaces(it)} THEN" } ?: "IF"
        is StElsifClause -> element.expr?.text?.let { "ELSIF ${normalizeSpaces(it)} THEN" } ?: "ELSIF"
        is StElseClause -> "ELSE"
        is StCaseStmt -> element.expr?.text?.let { "CASE ${normalizeSpaces(it)} OF" } ?: "CASE"
        is StCaseBranch -> {
            val labels = element.caseLabelList.joinToString(", ") { normalizeSpaces(it.text) }
            if (labels.isEmpty()) "CASE branch" else "CASE branch $labels:"
        }
        is StForStmt -> formatForTooltip(element)
        is StWhileStmt -> element.expr?.text?.let { "WHILE ${normalizeSpaces(it)} DO" } ?: "WHILE"
        is StRepeatStmt -> element.expr?.text?.let { "REPEAT ... UNTIL ${normalizeSpaces(it)}" } ?: "REPEAT"
        else -> null
    }

    private fun formatForBreadcrumb(forStmt: StForStmt): String {
        val loopVar = forStmt.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return "FOR"
        val exprs = forStmt.exprList
        val detail = if (exprs.size >= 2) {
            "$loopVar := ${normalizeSpaces(exprs[0].text)} TO ${normalizeSpaces(exprs[1].text)}"
        } else {
            loopVar
        }
        return "FOR ${truncate(detail)}"
    }

    private fun formatForTooltip(forStmt: StForStmt): String {
        val loopVar = forStmt.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return "FOR"
        val exprs = forStmt.exprList
        return if (exprs.size >= 2) {
            val byClause = forStmt.forByClause?.text?.let { " ${normalizeSpaces(it)}" }.orEmpty()
            "FOR $loopVar := ${normalizeSpaces(exprs[0].text)} TO ${normalizeSpaces(exprs[1].text)}$byClause DO"
        } else {
            "FOR $loopVar"
        }
    }

    private fun formatKeywordWithExpr(keyword: String, rawExpr: String?): String {
        if (rawExpr.isNullOrBlank()) return keyword
        return "$keyword ${truncate(normalizeSpaces(rawExpr))}"
    }

    private fun normalizeSpaces(text: String): String =
        text.trim().replace(WHITESPACE_REGEX, " ")

    private fun truncate(text: String): String =
        if (text.length <= MAX_EXPR_LENGTH) text else text.take(MAX_EXPR_LENGTH - 1) + "\u2026"

    companion object {
        private const val MAX_EXPR_LENGTH = 28
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val LANGUAGES: Array<Language> = arrayOf(StLanguage)
    }
}
