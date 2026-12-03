package de.podolak.tools.twincat.st.psi

import com.intellij.psi.tree.IElementType
import de.podolak.tools.twincat.st.lang.StLanguage

/**
 * Lexer leaf token type for Beckhoff TwinCAT 3.1 Structured Text (IEC 61131-3).
 */
class StTokenType(debugName: String) : IElementType(debugName, StLanguage) {

    override fun toString(): String = "StTokenType.${super.toString()}"
}

/**
 * Composite PSI element type for Beckhoff TwinCAT 3.1 Structured Text (IEC 61131-3).
 */
class StElementType(debugName: String) : IElementType(debugName, StLanguage)
