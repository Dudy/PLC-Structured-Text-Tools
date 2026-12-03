package de.podolak.tools.twincat.st.editor

import com.intellij.lang.Commenter

/**
 * [Commenter] for TwinCAT 3.1 Structured Text supporting `//` line comments and IEC 61131-3
 * `(* ... *)` block comments.
 */
class StCommenter : Commenter {

    override fun getLineCommentPrefix(): String = "//"

    override fun getBlockCommentPrefix(): String = "(*"

    override fun getBlockCommentSuffix(): String = "*)"

    override fun getCommentedBlockCommentPrefix(): String? = null

    override fun getCommentedBlockCommentSuffix(): String? = null
}
