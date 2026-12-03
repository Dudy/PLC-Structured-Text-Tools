package de.podolak.tools.twincat.st.resolve

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceContributor
import com.intellij.psi.PsiReferenceProvider
import com.intellij.psi.PsiReferenceRegistrar
import com.intellij.util.ProcessingContext
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.psi.StBuiltinCallExpr
import de.podolak.tools.twincat.st.psi.StElementaryType
import de.podolak.tools.twincat.st.psi.StEnumAccessExpr
import de.podolak.tools.twincat.st.psi.StForStmt
import de.podolak.tools.twincat.st.psi.StGlobalRefExpr
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StNamedInputArg
import de.podolak.tools.twincat.st.psi.StNamedOutputArg
import de.podolak.tools.twincat.st.psi.StNamedRefArg
import de.podolak.tools.twincat.st.psi.StQualifiedName
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StStructInitEntry
import de.podolak.tools.twincat.st.psi.StSuperExpr
import de.podolak.tools.twincat.st.psi.StThisExpr
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeCastExpr
import de.podolak.tools.twincat.st.psi.StTypedLiteralExpr

/**
 * Registers [StReference] providers for TwinCAT 3.1 Structured Text PSI reference sites
 * (variable/POU/GVL/enum references, dot-member accesses, type names, named call arguments,
 * struct initializer fields, `FOR` loop variables, `THIS`/`SUPER`, and built-in operators).
 */
class StReferenceContributor : PsiReferenceContributor() {

    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        val fullElementProvider = object : PsiReferenceProvider() {
            override fun getReferencesByElement(
                element: PsiElement,
                context: ProcessingContext,
            ): Array<PsiReference> {
                val length = element.textLength
                if (length <= 0) return PsiReference.EMPTY_ARRAY
                return arrayOf(StReference(element, TextRange(0, length)))
            }
        }

        val directIdentifierProvider = object : PsiReferenceProvider() {
            override fun getReferencesByElement(
                element: PsiElement,
                context: ProcessingContext,
            ): Array<PsiReference> {
                val ident = StReferenceResolver.findDirectIdentifierChild(element)
                    ?: return PsiReference.EMPTY_ARRAY
                val start = ident.startOffsetInParent
                val end = start + ident.textLength
                if (start < 0 || end <= start || end > element.textLength) {
                    return PsiReference.EMPTY_ARRAY
                }
                return arrayOf(StReference(element, TextRange(start, end)))
            }
        }

        val firstTokenProvider = object : PsiReferenceProvider() {
            override fun getReferencesByElement(
                element: PsiElement,
                context: ProcessingContext,
            ): Array<PsiReference> {
                val first = element.firstChild ?: return PsiReference.EMPTY_ARRAY
                val tokenType = first.node?.elementType ?: return PsiReference.EMPTY_ARRAY
                val isSupported = tokenType == StTokenTypes.KW_ADR ||
                    tokenType == StTokenTypes.KW_REF ||
                    tokenType == StTokenTypes.KW_SIZEOF ||
                    tokenType == StTokenTypes.BUILTIN_TYPE ||
                    tokenType == StTokenTypes.KW_STRING ||
                    tokenType == StTokenTypes.KW_WSTRING
                if (!isSupported || first.textLength <= 0) return PsiReference.EMPTY_ARRAY
                return arrayOf(StReference(element, TextRange(0, first.textLength)))
            }
        }

        // Full-element references
        for (psiClass in listOf(
            StRefExpr::class.java,
            StQualifiedName::class.java,
            StThisExpr::class.java,
            StSuperExpr::class.java,
        )) {
            registrar.registerReferenceProvider(
                PlatformPatterns.psiElement(psiClass).withLanguage(StLanguage),
                fullElementProvider,
            )
        }

        // Sub-token identifier references
        for (psiClass in listOf(
            StMemberAccessExpr::class.java,
            StEnumAccessExpr::class.java,
            StGlobalRefExpr::class.java,
            StNamedInputArg::class.java,
            StNamedOutputArg::class.java,
            StNamedRefArg::class.java,
            StStructInitEntry::class.java,
            StForStmt::class.java,
        )) {
            registrar.registerReferenceProvider(
                PlatformPatterns.psiElement(psiClass).withLanguage(StLanguage),
                directIdentifierProvider,
            )
        }

        // Leading keyword/builtin-type references (ADR, SIZEOF, REF, elementary types/casts)
        for (psiClass in listOf(
            StBuiltinCallExpr::class.java,
            StElementaryType::class.java,
            StTypeCastExpr::class.java,
            StTypedLiteralExpr::class.java,
        )) {
            registrar.registerReferenceProvider(
                PlatformPatterns.psiElement(psiClass).withLanguage(StLanguage),
                firstTokenProvider,
            )
        }
    }
}

/**
 * [GotoDeclarationHandler] enabling `Ctrl+B` / `Ctrl+Click` Go-To-Definition across standalone
 * `.st` files and projected `.TcPOU` / `.TcDUT` / `.TcGVL` editors (`TcStFileEditor`).
 *
 * Works directly on leaf PSI tokens inside Grammar-Kit `ASTWrapperPsiElement` nodes without
 * requiring `ContributedReferenceHost` mixins on generated PSI classes.
 */
class StGotoDeclarationHandler : GotoDeclarationHandler {

    override fun getGotoDeclarationTargets(
        sourceElement: PsiElement?,
        offset: Int,
        editor: Editor?,
    ): Array<PsiElement>? {
        val leaf = sourceElement ?: return null
        if (leaf.language != StLanguage) return null

        val resolved = StReferenceResolver.resolveAtLeaf(leaf) ?: return null
        val adapted = StReferenceResolver.adaptTargetForNavigation(resolved, leaf.containingFile)
        return arrayOf(adapted)
    }
}
