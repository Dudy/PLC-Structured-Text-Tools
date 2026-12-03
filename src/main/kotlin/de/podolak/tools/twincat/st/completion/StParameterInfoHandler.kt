package de.podolak.tools.twincat.st.completion

import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.psi.StBuiltinCallExpr
import de.podolak.tools.twincat.st.psi.StCallArg
import de.podolak.tools.twincat.st.psi.StCallExpr
import de.podolak.tools.twincat.st.psi.StTokenTypes
import java.util.Locale

/**
 * [ParameterInfoHandler] for TwinCAT 3.1 Structured Text call expressions:
 * Function Block calls, Function calls, Method calls, and Built-in FB/Function calls.
 *
 * Tracks both positional comma indices and TwinCAT named arguments (`bIn := ...`, `Q => ...`,
 * `r REF= ...`).
 */
class StParameterInfoHandler : ParameterInfoHandler<PsiElement, TcCallableSignature>, DumbAware {

    override fun findElementForParameterInfo(context: CreateParameterInfoContext): PsiElement? {
        val callElement = findCallElementAt(context.file, context.offset) ?: return null
        val signature = StCompletionSupport.resolveCallSignature(callElement) ?: return null
        context.itemsToShow = arrayOf(signature)
        return callElement
    }

    override fun showParameterInfo(element: PsiElement, context: CreateParameterInfoContext) {
        context.showHint(element, element.textRange.startOffset, this)
    }

    override fun findElementForUpdatingParameterInfo(context: UpdateParameterInfoContext): PsiElement? =
        findCallElementAt(context.file, context.offset)

    override fun updateParameterInfo(parameterOwner: PsiElement, context: UpdateParameterInfoContext) {
        if (context.parameterOwner != null && context.parameterOwner != parameterOwner) {
            context.removeHint()
            return
        }
        val signature = context.objectsToView.firstOrNull() as? TcCallableSignature
            ?: StCompletionSupport.resolveCallSignature(parameterOwner)
            ?: return
        val activeIndex = computeActiveParameterIndex(parameterOwner, signature, context.offset)
        context.setCurrentParameter(activeIndex)
    }

    override fun updateUI(p: TcCallableSignature, context: ParameterInfoUIContext) {
        val formatted = formatSignature(p, context.currentParameterIndex)
        context.setupUIComponentPresentation(
            formatted.text,
            formatted.highlightStartOffset,
            formatted.highlightEndOffset,
            !context.isUIComponentEnabled,
            false,
            false,
            context.defaultParameterColor,
        )
    }

    data class FormattedSignature(
        val text: String,
        val highlightStartOffset: Int,
        val highlightEndOffset: Int,
    )

    companion object {

        private val NAMED_ARG_REGEX = Regex(
            """^\s*(?:NOT\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*(?::=|=>|REF=)""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Finds the innermost [StCallExpr] or [StBuiltinCallExpr] whose parameter list `( ... )`
         * encloses [offset].
         */
        internal fun findCallElementAt(file: PsiFile, offset: Int): PsiElement? {
            val candidates = ArrayList<PsiElement>(2)
            file.findElementAt(offset)?.let { candidates.add(it) }
            if (offset > 0) {
                file.findElementAt(offset - 1)?.let { candidates.add(it) }
            }

            var bestCall: PsiElement? = null
            for (leaf in candidates) {
                var current: PsiElement? = leaf
                while (current != null && current !is PsiFile) {
                    if ((current is StCallExpr || current is StBuiltinCallExpr) &&
                        isOffsetInsideCallParens(current, offset)
                    ) {
                        if (bestCall == null || current.textRange.length < bestCall.textRange.length) {
                            bestCall = current
                        }
                    }
                    current = current.parent
                }
            }
            return bestCall
        }

        private fun isOffsetInsideCallParens(callElement: PsiElement, offset: Int): Boolean {
            val lParen = callElement.node.findChildByType(StTokenTypes.LPAREN) ?: return false
            if (offset < lParen.textRange.endOffset) return false
            val rParen = callElement.node.findChildByType(StTokenTypes.RPAREN)
            return rParen == null || offset <= rParen.textRange.startOffset
        }

        /**
         * Computes the 0-based active parameter index in [signature.parameters] at [offset],
         * supporting both positional comma tracking and TwinCAT named arguments (`:=`, `=>`, `REF=`).
         */
        internal fun computeActiveParameterIndex(
            callElement: PsiElement,
            signature: TcCallableSignature,
            offset: Int,
        ): Int {
            if (signature.parameters.isEmpty()) return -1
            if (callElement is StBuiltinCallExpr) return 0
            if (callElement !is StCallExpr) return -1

            // 1. Check PSI named argument enclosing `offset`
            val argList = callElement.callArgList
            if (argList != null) {
                val matchingArg = findArgAtOffset(argList.callArgList, offset)
                val namedParam = matchingArg?.let(::extractNamedParameterName)
                if (namedParam != null) {
                    val idx = signature.parameters.indexOfFirst {
                        it.name.equals(namedParam, ignoreCase = true)
                    }
                    if (idx >= 0) return idx
                }
            }

            // 2. Fallback token scan inside the current argument slice (handles incomplete named args like `PT := `)
            val lParen = callElement.node.findChildByType(StTokenTypes.LPAREN) ?: return -1
            val rParen = callElement.node.findChildByType(StTokenTypes.RPAREN)
            val argsStart = lParen.textRange.endOffset
            val argsEnd = rParen?.textRange?.startOffset ?: callElement.textRange.endOffset
            if (offset < argsStart) return -1

            val callText = callElement.text
            val callStartOffset = callElement.textRange.startOffset
            val relArgsStart = (argsStart - callStartOffset).coerceIn(0, callText.length)
            val relArgsEnd = (argsEnd - callStartOffset).coerceIn(relArgsStart, callText.length)
            val relOffset = (offset - callStartOffset).coerceIn(relArgsStart, relArgsEnd)

            var commaCount = 0
            var parenDepth = 0
            var bracketDepth = 0
            var inSingleString = false
            var inDoubleString = false
            var currentSlotStart = relArgsStart

            var i = relArgsStart
            while (i < relArgsEnd) {
                val ch = callText[i]
                if (inSingleString) {
                    if (ch == '$' && i + 1 < relArgsEnd) {
                        i += 2
                        continue
                    }
                    if (ch == '\'') inSingleString = false
                } else if (inDoubleString) {
                    if (ch == '$' && i + 1 < relArgsEnd) {
                        i += 2
                        continue
                    }
                    if (ch == '"') inDoubleString = false
                } else {
                    when (ch) {
                        '\'' -> inSingleString = true
                        '"' -> inDoubleString = true
                        '(' -> parenDepth++
                        ')' -> if (parenDepth > 0) parenDepth--
                        '[' -> bracketDepth++
                        ']' -> if (bracketDepth > 0) bracketDepth--
                        ',' -> if (parenDepth == 0 && bracketDepth == 0) {
                            if (i < relOffset) {
                                commaCount++
                                currentSlotStart = i + 1
                            } else {
                                // Found the comma closing the current slot after relOffset
                                val slotSlice = callText.substring(currentSlotStart, i)
                                val namedFromSlice = extractNamedFromSlice(slotSlice)
                                if (namedFromSlice != null) {
                                    val idx = signature.parameters.indexOfFirst {
                                        it.name.equals(namedFromSlice, ignoreCase = true)
                                    }
                                    if (idx >= 0) return idx
                                }
                                break
                            }
                        }
                    }
                }
                i++
            }

            if (i >= relArgsEnd) {
                val slotSlice = callText.substring(currentSlotStart, relArgsEnd)
                val namedFromSlice = extractNamedFromSlice(slotSlice)
                if (namedFromSlice != null) {
                    val idx = signature.parameters.indexOfFirst {
                        it.name.equals(namedFromSlice, ignoreCase = true)
                    }
                    if (idx >= 0) return idx
                }
            }

            // 3. Positional index -> map commaCount to positional-eligible parameters (VAR_INPUT / VAR_IN_OUT)
            var eligibleSeen = 0
            for (idx in signature.parameters.indices) {
                if (signature.parameters[idx].isPositionalEligible) {
                    if (eligibleSeen == commaCount) {
                        return idx
                    }
                    eligibleSeen++
                }
            }
            return -1
        }

        private fun findArgAtOffset(args: List<StCallArg>, offset: Int): StCallArg? {
            for (arg in args) {
                val range = arg.textRange
                if (offset >= range.startOffset && offset <= range.endOffset) {
                    return arg
                }
            }
            return null
        }

        private fun extractNamedParameterName(arg: StCallArg): String? {
            arg.namedInputArg?.let { named ->
                return named.node.findChildByType(StTokenTypes.IDENTIFIER)?.text
            }
            arg.namedOutputArg?.let { named ->
                return named.node.findChildByType(StTokenTypes.IDENTIFIER)?.text
            }
            arg.namedRefArg?.let { named ->
                return named.node.findChildByType(StTokenTypes.IDENTIFIER)?.text
            }
            return null
        }

        private fun extractNamedFromSlice(slice: String): String? {
            val match = NAMED_ARG_REGEX.find(slice) ?: return null
            return match.groupValues.getOrNull(1)?.takeIf { it.isNotEmpty() }
        }

        /**
         * Formats [signature] into a parameter-info display string with the [activeParamIndex]
         * character range for highlighting.
         */
        internal fun formatSignature(
            signature: TcCallableSignature,
            activeParamIndex: Int,
        ): FormattedSignature {
            if (signature.parameters.isEmpty()) {
                return FormattedSignature(
                    text = "<no parameters>",
                    highlightStartOffset = -1,
                    highlightEndOffset = -1,
                )
            }

            val sb = StringBuilder()
            var highlightStart = -1
            var highlightEnd = -1

            signature.parameters.forEachIndexed { index, param ->
                if (index > 0) {
                    sb.append(", ")
                }
                val start = sb.length
                sb.append(formatParameter(param))
                val end = sb.length
                if (index == activeParamIndex) {
                    highlightStart = start
                    highlightEnd = end
                }
            }

            return FormattedSignature(
                text = sb.toString(),
                highlightStartOffset = highlightStart,
                highlightEndOffset = highlightEnd,
            )
        }

        private fun formatParameter(param: TcCallableParameter): String = buildString {
            when (param.scope) {
                TcVarScope.VAR_IN_OUT -> append("VAR_IN_OUT ").append(param.name).append(" : ").append(param.typeName)
                TcVarScope.VAR_OUTPUT -> append(param.name).append(" => ").append(param.typeName)
                else -> {
                    append(param.name).append(" : ").append(param.typeName)
                    if (!param.defaultValue.isNullOrBlank()) {
                        append(" := ").append(param.defaultValue)
                    }
                }
            }
        }
    }
}
