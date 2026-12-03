package de.podolak.tools.twincat.st.resolve

import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.tree.TokenSet
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import java.util.Locale

/**
 * [FindUsagesProvider] for Beckhoff TwinCAT 3.1 Structured Text (`StLanguage`), providing
 * word-index scanning via [StLexerAdapter] and human-readable metadata for all [StNamedElement]
 * declarations (POUs, interfaces, methods, properties, actions, DUTs, enum values, and variables).
 */
class StFindUsagesProvider : FindUsagesProvider {

    override fun getWordsScanner(): WordsScanner =
        DefaultWordsScanner(
            StLexerAdapter(),
            IDENTIFIERS,
            StTokenSets.COMMENTS,
            StTokenSets.STRINGS,
        )

    override fun canFindUsagesFor(psiElement: PsiElement): Boolean =
        psiElement is StNamedElement || psiElement is TcResolvedSymbolElement

    override fun getHelpId(psiElement: PsiElement): String? = null

    override fun getType(element: PsiElement): String = when (element) {
        is StProgramDecl -> "program"
        is StFunctionBlockDecl -> "function block"
        is StFunctionDecl -> "function"
        is StInterfaceDecl -> "interface"
        is StMethodDecl -> "method"
        is StPropertyDecl -> "property"
        is StActionDecl -> "action"
        is StStructTypeDef -> "struct"
        is StUnionTypeDef -> "union"
        is StEnumTypeDef -> "enum"
        is StAliasTypeDef -> "type alias"
        is StEnumValue -> "enum value"
        is StVarNameDecl -> classifyVarType(element)
        is TcResolvedSymbolElement -> classifyResolvedSymbolType(element)
        is TcBuiltinDocElement -> classifyBuiltinType(element)
        else -> "symbol"
    }

    override fun getDescriptiveName(element: PsiElement): String =
        (element as? PsiNamedElement)?.name?.takeIf { it.isNotBlank() }
            ?: element.text.orEmpty()

    override fun getNodeText(element: PsiElement, useFullName: Boolean): String {
        val name = getDescriptiveName(element)
        if (!useFullName) return name

        return when (element) {
            is StMethodDecl -> {
                val owner = findEnclosingTypeName(element)
                val ret = element.returnTypeClause?.typeRef?.text?.trim()
                buildString {
                    if (owner != null) append(owner).append('.')
                    append(name)
                    if (!ret.isNullOrBlank()) append(" : ").append(ret)
                }
            }
            is StPropertyDecl -> {
                val owner = findEnclosingTypeName(element)
                val ret = element.returnTypeClause?.typeRef?.text?.trim()
                buildString {
                    if (owner != null) append(owner).append('.')
                    append(name)
                    if (!ret.isNullOrBlank()) append(" : ").append(ret)
                }
            }
            is StActionDecl -> {
                val owner = findEnclosingTypeName(element)
                if (owner != null) "$owner.$name" else name
            }
            is StFunctionDecl -> {
                val ret = element.returnTypeClause?.typeRef?.text?.trim()
                if (!ret.isNullOrBlank()) "$name : $ret" else name
            }
            is StEnumValue -> {
                val owner = PsiTreeUtil.getParentOfType(element, StEnumTypeDef::class.java)?.name
                if (owner != null) "$owner.$name" else name
            }
            is StVarNameDecl -> {
                val owner = findEnclosingTypeName(element)
                val varDecl = PsiTreeUtil.getParentOfType(element, StVarDecl::class.java)
                val typeText = varDecl?.typeRef?.text?.trim()
                buildString {
                    if (owner != null) append(owner).append('.')
                    append(name)
                    if (!typeText.isNullOrBlank()) append(" : ").append(typeText)
                }
            }
            is TcResolvedSymbolElement -> {
                val owner = element.ownerTypeSymbol?.name
                    ?: element.memberSymbol?.ownerName
                    ?: element.variableSymbol?.ownerName
                    ?: element.enumValueSymbol?.ownerEnumName
                val typeText = element.variableSymbol?.typeName
                    ?: element.memberSymbol?.returnType
                    ?: element.typeSymbol?.returnType
                buildString {
                    if (!owner.isNullOrBlank() && element.typeSymbol == null) append(owner).append('.')
                    append(name)
                    if (!typeText.isNullOrBlank()) append(" : ").append(typeText)
                }
            }
            else -> name
        }
    }

    private fun classifyVarType(element: StVarNameDecl): String {
        val structOrUnion = PsiTreeUtil.getParentOfType(
            element,
            StStructTypeDef::class.java,
            StUnionTypeDef::class.java,
        )
        if (structOrUnion != null) return "field"

        val varBlock = PsiTreeUtil.getParentOfType(element, StVarBlock::class.java)
        val header = varBlock?.varBlockHeader?.text?.uppercase(Locale.ROOT).orEmpty()
        return when {
            header.startsWith("VAR_INPUT") ||
                header.startsWith("VAR_OUTPUT") ||
                header.startsWith("VAR_IN_OUT") -> "parameter"
            header.startsWith("VAR_GLOBAL") -> "global variable"
            else -> "variable"
        }
    }

    private fun classifyResolvedSymbolType(element: TcResolvedSymbolElement): String {
        element.memberSymbol?.let { member ->
            return when (member.kind) {
                TcSymbolKind.METHOD -> "method"
                TcSymbolKind.PROPERTY -> "property"
                TcSymbolKind.ACTION -> "action"
                else -> "member"
            }
        }
        element.enumValueSymbol?.let { return "enum value" }
        element.variableSymbol?.let { variable ->
            return when (variable.scope) {
                TcVarScope.FIELD -> "field"
                TcVarScope.VAR_INPUT, TcVarScope.VAR_OUTPUT, TcVarScope.VAR_IN_OUT -> "parameter"
                TcVarScope.VAR_GLOBAL -> "global variable"
                else -> "variable"
            }
        }
        return when (element.typeSymbol?.kind) {
            TcSymbolKind.PROGRAM -> "program"
            TcSymbolKind.FUNCTION_BLOCK -> "function block"
            TcSymbolKind.FUNCTION -> "function"
            TcSymbolKind.INTERFACE -> "interface"
            TcSymbolKind.STRUCT -> "struct"
            TcSymbolKind.UNION -> "union"
            TcSymbolKind.ENUM -> "enum"
            TcSymbolKind.ALIAS -> "type alias"
            TcSymbolKind.GVL -> "global variable list"
            else -> "symbol"
        }
    }

    private fun classifyBuiltinType(element: TcBuiltinDocElement): String {
        if (element.variableSymbol != null) {
            return if (element.ownerType != null) "parameter" else "built-in constant"
        }
        return when (element.typeSymbol?.kind) {
            TcSymbolKind.BUILTIN_FB -> "built-in function block"
            TcSymbolKind.BUILTIN_FUNCTION -> "built-in function"
            TcSymbolKind.BUILTIN_TYPE -> "elementary type"
            TcSymbolKind.STRUCT -> "built-in struct"
            TcSymbolKind.ALIAS -> "built-in type alias"
            else -> "built-in symbol"
        }
    }

    private fun findEnclosingTypeName(element: PsiElement): String? {
        val owner = PsiTreeUtil.getParentOfType(
            element,
            StMethodDecl::class.java,
            StPropertyDecl::class.java,
            StActionDecl::class.java,
            StFunctionBlockDecl::class.java,
            StProgramDecl::class.java,
            StFunctionDecl::class.java,
            StInterfaceDecl::class.java,
            StStructTypeDef::class.java,
            StUnionTypeDef::class.java,
        )
        return owner?.name
    }

    companion object {
        private val IDENTIFIERS: TokenSet = TokenSet.create(StTokenTypes.IDENTIFIER)
    }
}
