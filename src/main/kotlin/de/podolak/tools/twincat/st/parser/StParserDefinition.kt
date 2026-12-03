package de.podolak.tools.twincat.st.parser

import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTypes

/**
 * IntelliJ [ParserDefinition] wiring [StLexerAdapter], [StructuredTextParser], [StTypes], and
 * [StFile] for Beckhoff TwinCAT 3.1 Structured Text (IEC 61131-3).
 */
class StParserDefinition : ParserDefinition {

    override fun createLexer(project: Project?): Lexer = StLexerAdapter()

    override fun createParser(project: Project?): PsiParser = StructuredTextParser()

    override fun getFileNodeType(): IFileElementType = FILE

    override fun getWhitespaceTokens(): TokenSet = StTokenSets.WHITE_SPACES

    override fun getCommentTokens(): TokenSet = StTokenSets.COMMENTS

    override fun getStringLiteralElements(): TokenSet = StTokenSets.STRINGS

    override fun createElement(node: ASTNode): PsiElement = StTypes.Factory.createElement(node)

    override fun createFile(viewProvider: FileViewProvider): PsiFile = StFile(viewProvider)

    companion object {
        @JvmField
        val FILE: IFileElementType = IFileElementType(StLanguage)
    }
}
