package de.podolak.tools.twincat.st.completion

import com.intellij.codeInsight.hints.declarative.HintColorKind
import com.intellij.codeInsight.hints.declarative.HintFontSize
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.HintMarginPadding
import com.intellij.codeInsight.hints.declarative.InlayHintsCollector
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.SharedBypassCollector
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import de.podolak.tools.twincat.st.psi.StCallArg
import de.podolak.tools.twincat.st.psi.StCallExpr
import de.podolak.tools.twincat.st.psi.StExpr
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StGlobalRefExpr
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StParenExpr
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StTokenTypes

/**
 * Declarative [InlayHintsProvider] (`com.intellij.codeInsight.hints.declarative.InlayHintsProvider`)
 * for TwinCAT 3.1 Structured Text.
 *
 * Displays inline parameter-name hints (`IN:`, `PT:`, etc.) for positional call arguments in
 * Function Block, Function, Method, and Built-in FB/Function calls, while suppressing hints
 * for TwinCAT named arguments (`IN := TRUE`, `Q => bDone`, `r REF= x`) and arguments whose
 * identifier already matches the parameter name.
 */
class StInlayHintsProvider : InlayHintsProvider, DumbAware {

    override fun createCollector(file: PsiFile, editor: Editor): InlayHintsCollector? {
        if (file !is StFile) return null
        return Collector()
    }

    private class Collector : SharedBypassCollector {

        override fun collectFromElement(element: PsiElement, sink: InlayTreeSink) {
            if (element !is StCallExpr) return
            val args = element.callArgList?.callArgList ?: return
            if (args.isEmpty()) return

            val signature = StCompletionSupport.resolveCallSignature(element) ?: return
            val positionalParams = signature.positionalParameters
            if (positionalParams.isEmpty()) return

            var positionalIndex = 0
            for (arg in args) {
                if (isNamedArgument(arg)) {
                    positionalIndex++
                    continue
                }
                val param = positionalParams.getOrNull(positionalIndex) ?: break
                positionalIndex++

                val argExpr = arg.expr ?: continue
                if (matchesParameterName(argExpr, param.name)) {
                    continue
                }

                val tooltip = buildTooltip(param)
                sink.addPresentation(
                    position = InlineInlayPosition(arg.textRange.startOffset, relatedToPrevious = false),
                    payloads = null,
                    tooltip = tooltip,
                    hintFormat = PARAMETER_HINT_FORMAT,
                ) {
                    text("${param.name}:")
                }
            }
        }
    }

    companion object {
        const val PROVIDER_ID: String = "twincat.st.parameter.hints"

        private val PARAMETER_HINT_FORMAT: HintFormat = HintFormat(
            colorKind = HintColorKind.Parameter,
            fontSize = HintFontSize.ABitSmallerThanInEditor,
            horizontalMarginPadding = HintMarginPadding.OnlyPadding,
        )

        internal fun isNamedArgument(arg: StCallArg): Boolean =
            arg.namedInputArg != null || arg.namedOutputArg != null || arg.namedRefArg != null

        internal fun matchesParameterName(expr: StExpr, paramName: String): Boolean {
            var current: StExpr? = expr
            while (current is StParenExpr) {
                current = current.expr
            }
            val candidateName = when (current) {
                is StRefExpr -> current.text.trim()
                is StGlobalRefExpr -> current.node.findChildByType(StTokenTypes.IDENTIFIER)?.text
                is StMemberAccessExpr -> current.node.findChildByType(StTokenTypes.IDENTIFIER)?.text
                else -> null
            } ?: return false
            return candidateName.equals(paramName, ignoreCase = true)
        }

        private fun buildTooltip(param: TcCallableParameter): String = buildString {
            append(param.name).append(" : ").append(param.typeName)
            if (!param.documentation.isNullOrBlank()) {
                append('\n').append(param.documentation)
            }
        }
    }
}
