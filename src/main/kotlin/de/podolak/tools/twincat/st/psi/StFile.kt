package de.podolak.tools.twincat.st.psi

import com.intellij.extapi.psi.PsiFileBase
import com.intellij.openapi.fileTypes.FileType
import com.intellij.psi.FileViewProvider
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage

/**
 * Root PSI file for Beckhoff TwinCAT 3.1 Structured Text (`.st` standalone files and projected
 * `.TcPOU` / `.TcDUT` / `.TcGVL` editor buffers).
 */
class StFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, StLanguage) {

    override fun getFileType(): FileType = StFileType

    override fun toString(): String = "TwinCAT Structured Text File"
}
