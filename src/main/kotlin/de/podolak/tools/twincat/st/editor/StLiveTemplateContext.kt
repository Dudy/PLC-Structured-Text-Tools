package de.podolak.tools.twincat.st.editor

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.codeInsight.template.impl.DefaultLiveTemplatesProvider
import com.intellij.psi.PsiComment
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes

/**
 * [TemplateContextType] enabling TwinCAT 3.1 Structured Text live templates (context ID
 * `"TWINCAT_ST"`) inside `.st` and projected TwinCAT ST files, while suppressing template
 * expansion inside comments and string literals.
 */
class StLiveTemplateContext : TemplateContextType("TwinCAT Structured Text") {

    override fun isInContext(templateActionContext: TemplateActionContext): Boolean {
        val file = templateActionContext.file
        if (!file.language.isKindOf(StLanguage)) {
            return false
        }

        val offset = templateActionContext.startOffset
        val elementAtOffset = file.findElementAt(offset)
        if (elementAtOffset == null) {
            if (offset > 0) {
                val prev = file.findElementAt(offset - 1)
                if (prev != null && prev.node?.elementType == StTokenTypes.LINE_COMMENT) {
                    return false
                }
            }
            return true
        }

        if (offset > elementAtOffset.textRange.startOffset) {
            if (elementAtOffset is PsiComment) {
                return false
            }
            val tokenType = elementAtOffset.node?.elementType
            if (tokenType != null &&
                (StTokenSets.COMMENTS.contains(tokenType) || StTokenSets.STRINGS.contains(tokenType))
            ) {
                return false
            }
        }
        return true
    }

    companion object {
        const val CONTEXT_ID: String = "TWINCAT_ST"
    }
}

/**
 * Legacy [DefaultLiveTemplatesProvider] pointing to `liveTemplates/TwinCatSt.xml`.
 *
 * In `plugin.xml` on IntelliJ 2026.3+, prefer `<defaultLiveTemplates file="/liveTemplates/TwinCatSt.xml"/>`.
 */
@Suppress("DEPRECATION")
class StDefaultLiveTemplatesProvider : DefaultLiveTemplatesProvider {

    override fun getDefaultLiveTemplateFiles(): Array<String> = arrayOf(TEMPLATE_RESOURCE_BASE)

    override fun getHiddenLiveTemplateFiles(): Array<String>? = null

    companion object {
        const val TEMPLATE_RESOURCE_BASE: String = "liveTemplates/TwinCatSt"
        const val TEMPLATE_RESOURCE_PATH: String = "/liveTemplates/TwinCatSt.xml"
    }
}
