package de.podolak.tools.twincat.st.lexer

import com.intellij.lexer.FlexAdapter

/**
 * IntelliJ [com.intellij.lexer.Lexer] adapter wrapping the JFlex-generated [StructuredTextLexer].
 */
class StLexerAdapter : FlexAdapter(StructuredTextLexer(null))
