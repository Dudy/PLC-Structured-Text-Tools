package de.podolak.tools.twincat.st.refactor

import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReference
import com.intellij.psi.impl.light.LightElement
import com.intellij.psi.search.SearchScope
import com.intellij.refactoring.listeners.RefactoringElementListener
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.IncorrectOperationException
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.resolve.TcBuiltinDocElement
import de.podolak.tools.twincat.st.resolve.TcProjectedNavigationTarget
import de.podolak.tools.twincat.st.resolve.TcResolvedSymbolElement

/**
 * Writable [LightElement] adapter wrapping a cross-file [TcResolvedSymbolElement] so IntelliJ's
 * [com.intellij.refactoring.rename.PsiElementRenameHandler.canRename] accepts cross-file TwinCAT
 * XML symbols when their backing `.TcPOU` / `.TcDUT` / `.TcGVL` file is writable.
 */
internal class TcRenameableSymbolElement(
    val resolved: TcResolvedSymbolElement,
) : LightElement(resolved.manager, StLanguage), PsiNamedElement, NavigatablePsiElement {

    override fun getName(): String = resolved.name

    override fun setName(name: String): PsiElement =
        throw IncorrectOperationException("Cross-file XML symbol rename is handled by TcCrossFileRenamer")

    override fun getText(): String = resolved.text

    override fun getContainingFile(): PsiFile? = resolved.containingFile

    override fun getNavigationElement(): PsiElement = resolved

    override fun getOriginalElement(): PsiElement = resolved

    override fun getTextOffset(): Int = resolved.textOffset

    override fun isValid(): Boolean = resolved.isValid

    override fun isWritable(): Boolean = resolved.targetFile?.isWritable == true

    override fun canNavigate(): Boolean = resolved.canNavigate()

    override fun canNavigateToSource(): Boolean = resolved.canNavigateToSource()

    override fun navigate(requestFocus: Boolean) = resolved.navigate(requestFocus)

    override fun getPresentation(): ItemPresentation = resolved.presentation

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TcRenameableSymbolElement) return false
        return resolved == other.resolved
    }

    override fun hashCode(): Int = resolved.hashCode()

    override fun toString(): String = "TcRenameableSymbolElement(${resolved.name})"
}

/**
 * [RenamePsiElementProcessor] for Beckhoff TwinCAT 3.1 Structured Text (`StLanguage`) and
 * cross-file TwinCAT XML objects (`.TcPOU`, `.TcDUT`, `.TcGVL`).
 *
 * Supports:
 * - [StNamedElement] (declarations in `.st` files and projected [de.podolak.tools.twincat.st.editor.TcVirtualStFile] buffers)
 * - [TcResolvedSymbolElement] (cross-file symbols in `.TcPOU`, `.TcDUT`, `.TcGVL`)
 * - [TcProjectedNavigationTarget] (unwrapped to its underlying [StNamedElement])
 *
 * Rejects [TcBuiltinDocElement] (`canProcessElement = false`) and delegates execution to
 * [TcCrossFileRenamer] for atomic, case-insensitive, scope-aware cross-file rename with full rollback.
 */
class StRenamePsiElementProcessor : RenamePsiElementProcessor() {

    override fun canProcessElement(element: PsiElement): Boolean = when (element) {
        is TcBuiltinDocElement -> false
        is TcRenameableSymbolElement -> element.isValid
        is TcProjectedNavigationTarget -> element.isValid && element.targetElement is StNamedElement && element.targetElement.isValid
        is TcResolvedSymbolElement -> element.isValid && element.targetFile != null && element.targetFile.isValid && element.name.isNotBlank()
        is StNamedElement -> element.isValid && !element.name.isNullOrBlank()
        else -> false
    }

    override fun substituteElementToRename(element: PsiElement, editor: Editor?): PsiElement? = when (element) {
        is TcProjectedNavigationTarget -> element.targetElement.takeIf { it.isValid }
        is TcResolvedSymbolElement -> if (canProcessElement(element)) TcRenameableSymbolElement(element) else null
        else -> element
    }

    override fun findReferences(
        element: PsiElement,
        searchScope: SearchScope,
        searchInCommentsAndStrings: Boolean,
    ): Collection<PsiReference> =
        TcCrossFileRenamer.collectPsiReferences(element.project, element, searchScope)

    @Throws(IncorrectOperationException::class)
    override fun renameElement(
        element: PsiElement,
        newName: String,
        usages: Array<out UsageInfo>,
        listener: RefactoringElementListener?,
    ) {
        TcCrossFileRenamer.rename(
            project = element.project,
            targetElement = element,
            newName = newName,
            listener = listener,
        )
    }
}
