package de.podolak.tools.twincat.st.psi

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import de.podolak.tools.twincat.st.lang.StFileType

/**
 * Common marker interface for all named TwinCAT Structured Text declarations (POUs, interfaces,
 * methods, properties, actions, DUT type definitions, variables, and enum values).
 */
interface StNamedElement : PsiNameIdentifierOwner

/**
 * Base [ASTWrapperPsiElement] mixin implementing [StNamedElement] via [StPsiImplUtil].
 */
abstract class StNamedElementImpl(node: ASTNode) : ASTWrapperPsiElement(node), StNamedElement {

    override fun getNameIdentifier(): PsiElement? = StPsiImplUtil.getNameIdentifier(this)

    override fun getName(): String? = StPsiImplUtil.getName(this)

    override fun setName(name: String): PsiElement = StPsiImplUtil.setName(this, name)

    override fun getTextOffset(): Int = nameIdentifier?.textOffset ?: super.getTextOffset()
}

/**
 * Static PSI utility methods referenced by Grammar-Kit (`psiImplUtilClass`) and [StNamedElementImpl].
 */
object StPsiImplUtil {

    @JvmStatic
    fun getNameIdentifier(element: PsiElement): PsiElement? =
        element.node.findChildByType(StTokenTypes.IDENTIFIER)?.psi

    @JvmStatic
    fun getName(element: PsiElement): String? =
        getNameIdentifier(element)?.text

    @JvmStatic
    @Throws(IncorrectOperationException::class)
    fun setName(element: PsiElement, newName: String): PsiElement {
        val currentIdentifierNode = element.node.findChildByType(StTokenTypes.IDENTIFIER)
            ?: throw IncorrectOperationException("Declaration has no identifier node to rename: ${element.text}")
        val replacementIdentifier = StElementFactory.createIdentifier(element.project, newName)
        element.node.replaceChild(currentIdentifierNode, replacementIdentifier.node)
        return element
    }
}

/**
 * Factory for fabricating transient [StFile] and identifier [PsiElement] nodes (e.g., for rename
 * refactoring and quick-fix AST rewrites).
 */
object StElementFactory {

    private const val DUMMY_FILE_NAME = "dummy.st"

    fun createFile(project: Project, text: String): StFile {
        val psiFile = PsiFileFactory.getInstance(project)
            .createFileFromText(DUMMY_FILE_NAME, StFileType, text)
        return psiFile as? StFile
            ?: throw IncorrectOperationException("Expected StFile from PsiFileFactory, got ${psiFile.javaClass.name}")
    }

    @Throws(IncorrectOperationException::class)
    fun createIdentifier(project: Project, name: String): PsiElement {
        if (!isValidIdentifier(name)) {
            throw IncorrectOperationException("Invalid Structured Text identifier: '$name'")
        }
        val file = createFile(project, "PROGRAM $name\nEND_PROGRAM")
        val programDecl = PsiTreeUtil.findChildOfType(file, StProgramDecl::class.java)
            ?: throw IncorrectOperationException("Failed to parse synthetic PROGRAM declaration for '$name'")
        val identifier = programDecl.nameIdentifier
            ?: throw IncorrectOperationException("Identifier '$name' is a reserved keyword or invalid ST identifier")
        if (identifier.text != name) {
            throw IncorrectOperationException("Unexpected identifier text '${identifier.text}' for '$name'")
        }
        return identifier
    }

    fun isValidIdentifier(name: String): Boolean {
        if (name.isEmpty()) return false
        val first = name[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z' && first != '_') return false
        for (i in 1 until name.length) {
            val ch = name[i]
            if (ch !in 'a'..'z' && ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '_') {
                return false
            }
        }
        return true
    }
}
