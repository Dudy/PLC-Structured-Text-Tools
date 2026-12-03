package de.podolak.tools.twincat.st.lang

import com.intellij.lang.Language

/**
 * IntelliJ [Language] definition for Beckhoff TwinCAT 3.1 Structured Text (IEC 61131-3).
 */
object StLanguage : Language("TwinCatST") {

    override fun getDisplayName(): String = "TwinCAT Structured Text"

    override fun isCaseSensitive(): Boolean = false
}
