package de.podolak.tools.twincat.st.refactor

import com.intellij.lang.refactoring.NamesValidator
import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.psi.StElementFactory
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes

/**
 * [NamesValidator] for Beckhoff TwinCAT 3.1 Structured Text (IEC 61131-3).
 *
 * Enforces standard IEC 61131-3 identifier syntax (`[A-Za-z_][A-Za-z0-9_]*`) and rejects all
 * Structured Text / TwinCAT keywords, literal keywords (`TRUE`, `FALSE`, `NULL`, `THIS`, `SUPER`),
 * and built-in elementary types (`INT`, `LREAL`, `STRING`, `TIME`, etc.) case-insensitively.
 */
class StNamesValidator : NamesValidator {

    override fun isIdentifier(name: String, project: Project?): Boolean {
        if (!StElementFactory.isValidIdentifier(name)) {
            return false
        }
        return !isKeyword(name, project)
    }

    override fun isKeyword(name: String, project: Project?): Boolean {
        if (!StElementFactory.isValidIdentifier(name)) {
            return false
        }
        val lexer = StLexerAdapter()
        lexer.start(name)
        val tokenType = lexer.tokenType ?: return false
        val tokenEnd = lexer.tokenEnd
        lexer.advance()
        if (tokenEnd != name.length || lexer.tokenType != null) {
            return false
        }
        return tokenType in StTokenSets.KEYWORDS ||
            tokenType in StTokenSets.BUILTIN_TYPES ||
            tokenType == StTokenTypes.TIME_LITERAL ||
            tokenType != StTokenTypes.IDENTIFIER
    }
}
