package de.podolak.tools.twincat.st.editor

import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypes
import java.util.Locale

/**
 * [FoldingBuilderEx] for Beckhoff TwinCAT 3.1 Structured Text.
 *
 * Performs a single syntactic AST pass (safe during indexing via [DumbAware]) to fold:
 * - Multi-line `VAR* ... END_VAR` declaration blocks
 * - Multi-line POU / OOP blocks (`PROGRAM`, `FUNCTION_BLOCK`, `FUNCTION`, `INTERFACE`, `METHOD`,
 *   `PROPERTY`, `GET`, `SET`, `ACTION`)
 * - Multi-line DUT blocks (`TYPE`, `STRUCT`, `UNION`, and `ENUM` value lists)
 * - Multi-line control-flow statements (`IF`, `CASE`, `FOR`, `WHILE`, `REPEAT`)
 * - Multi-line block comments (`(* ... *)` and `/* ... */`)
 * - Multi-line TwinCAT `{region 'Name'} ... {endregion}` pragma pairs (including nested regions)
 */
class StFoldingBuilder : FoldingBuilderEx(), DumbAware {

    private data class OpenRegion(
        val node: ASTNode,
        val name: String,
    )

    override fun buildFoldRegions(
        root: PsiElement,
        document: Document,
        quick: Boolean,
    ): Array<FoldingDescriptor> {
        val rootNode = root.node ?: return FoldingDescriptor.EMPTY_ARRAY
        val descriptors = ArrayList<FoldingDescriptor>()
        val seenRanges = HashSet<TextRange>()
        val regionStack = ArrayDeque<OpenRegion>()

        fun addFold(anchorNode: ASTNode, startOffset: Int, endOffset: Int, placeholder: String) {
            if (startOffset < 0 || endOffset > document.textLength || startOffset >= endOffset) {
                return
            }
            if (document.getLineNumber(startOffset) >= document.getLineNumber(endOffset)) {
                return
            }
            val range = TextRange(startOffset, endOffset)
            if (seenRanges.add(range)) {
                descriptors += FoldingDescriptor(anchorNode, range, null, placeholder)
            }
        }

        fun foldBetweenTokens(
            node: ASTNode,
            openType: IElementType,
            closeType: IElementType,
            placeholder: String,
        ) {
            val openNode = node.findChildByType(openType) ?: return
            val closeNode = node.findChildByType(closeType) ?: return
            addFold(node, openNode.startOffset, closeNode.textRange.endOffset, placeholder)
        }

        fun walk(node: ASTNode) {
            when (node.elementType) {
                StTypes.VAR_BLOCK -> {
                    val headerNode = node.findChildByType(StTypes.VAR_BLOCK_HEADER)
                    val endNode = node.findChildByType(StTokenTypes.KW_END_VAR)
                    if (headerNode != null && endNode != null) {
                        addFold(
                            node,
                            headerNode.startOffset,
                            endNode.textRange.endOffset,
                            varBlockPlaceholder(headerNode),
                        )
                    }
                }

                StTypes.METHOD_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_METHOD,
                    StTokenTypes.KW_END_METHOD,
                    namedPlaceholder("METHOD", node),
                )

                StTypes.PROPERTY_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_PROPERTY,
                    StTokenTypes.KW_END_PROPERTY,
                    namedPlaceholder("PROPERTY", node),
                )

                StTypes.PROPERTY_GET_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_GET,
                    StTokenTypes.KW_END_GET,
                    "GET ...",
                )

                StTypes.PROPERTY_SET_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_SET,
                    StTokenTypes.KW_END_SET,
                    "SET ...",
                )

                StTypes.ACTION_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_ACTION,
                    StTokenTypes.KW_END_ACTION,
                    namedPlaceholder("ACTION", node),
                )

                StTypes.PROGRAM_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_PROGRAM,
                    StTokenTypes.KW_END_PROGRAM,
                    namedPlaceholder("PROGRAM", node),
                )

                StTypes.FUNCTION_BLOCK_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_FUNCTION_BLOCK,
                    StTokenTypes.KW_END_FUNCTION_BLOCK,
                    namedPlaceholder("FUNCTION_BLOCK", node),
                )

                StTypes.FUNCTION_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_FUNCTION,
                    StTokenTypes.KW_END_FUNCTION,
                    namedPlaceholder("FUNCTION", node),
                )

                StTypes.INTERFACE_DECL -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_INTERFACE,
                    StTokenTypes.KW_END_INTERFACE,
                    namedPlaceholder("INTERFACE", node),
                )

                StTypes.TYPE_DECL_BLOCK -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_TYPE,
                    StTokenTypes.KW_END_TYPE,
                    "TYPE ...",
                )

                StTypes.STRUCT_TYPE_DEF -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_STRUCT,
                    StTokenTypes.KW_END_STRUCT,
                    "STRUCT ...",
                )

                StTypes.UNION_TYPE_DEF -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_UNION,
                    StTokenTypes.KW_END_UNION,
                    "UNION ...",
                )

                StTypes.ENUM_TYPE_DEF -> foldBetweenTokens(
                    node,
                    StTokenTypes.LPAREN,
                    StTokenTypes.RPAREN,
                    "(...)",
                )

                StTypes.IF_STMT -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_IF,
                    StTokenTypes.KW_END_IF,
                    "IF ...",
                )

                StTypes.CASE_STMT -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_CASE,
                    StTokenTypes.KW_END_CASE,
                    "CASE ...",
                )

                StTypes.FOR_STMT -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_FOR,
                    StTokenTypes.KW_END_FOR,
                    "FOR ...",
                )

                StTypes.WHILE_STMT -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_WHILE,
                    StTokenTypes.KW_END_WHILE,
                    "WHILE ...",
                )

                StTypes.REPEAT_STMT -> foldBetweenTokens(
                    node,
                    StTokenTypes.KW_REPEAT,
                    StTokenTypes.KW_END_REPEAT,
                    "REPEAT ...",
                )

                StTokenTypes.BLOCK_COMMENT -> addFold(
                    node,
                    node.startOffset,
                    node.textRange.endOffset,
                    blockCommentPlaceholder(node.text),
                )

                StTokenTypes.PRAGMA -> {
                    val pragmaText = node.text
                    val regionName = parseRegionName(pragmaText)
                    if (regionName != null) {
                        regionStack.addLast(OpenRegion(node, regionName))
                    } else if (isRegionEnd(pragmaText) && regionStack.isNotEmpty()) {
                        val open = regionStack.removeLast()
                        addFold(
                            open.node,
                            open.node.startOffset,
                            node.textRange.endOffset,
                            regionPlaceholder(open.name),
                        )
                    }
                }
            }

            var child = node.firstChildNode
            while (child != null) {
                walk(child)
                child = child.treeNext
            }
        }

        walk(rootNode)
        return if (descriptors.isEmpty()) FoldingDescriptor.EMPTY_ARRAY else descriptors.toTypedArray()
    }

    override fun getPlaceholderText(node: ASTNode): String = when (node.elementType) {
        StTypes.VAR_BLOCK -> {
            val headerNode = node.findChildByType(StTypes.VAR_BLOCK_HEADER)
            if (headerNode != null) varBlockPlaceholder(headerNode) else "VAR ..."
        }
        StTypes.METHOD_DECL -> namedPlaceholder("METHOD", node)
        StTypes.PROPERTY_DECL -> namedPlaceholder("PROPERTY", node)
        StTypes.PROPERTY_GET_DECL -> "GET ..."
        StTypes.PROPERTY_SET_DECL -> "SET ..."
        StTypes.ACTION_DECL -> namedPlaceholder("ACTION", node)
        StTypes.PROGRAM_DECL -> namedPlaceholder("PROGRAM", node)
        StTypes.FUNCTION_BLOCK_DECL -> namedPlaceholder("FUNCTION_BLOCK", node)
        StTypes.FUNCTION_DECL -> namedPlaceholder("FUNCTION", node)
        StTypes.INTERFACE_DECL -> namedPlaceholder("INTERFACE", node)
        StTypes.TYPE_DECL_BLOCK -> "TYPE ..."
        StTypes.STRUCT_TYPE_DEF -> "STRUCT ..."
        StTypes.UNION_TYPE_DEF -> "UNION ..."
        StTypes.ENUM_TYPE_DEF -> "(...)"
        StTypes.IF_STMT -> "IF ..."
        StTypes.CASE_STMT -> "CASE ..."
        StTypes.FOR_STMT -> "FOR ..."
        StTypes.WHILE_STMT -> "WHILE ..."
        StTypes.REPEAT_STMT -> "REPEAT ..."
        StTokenTypes.BLOCK_COMMENT -> blockCommentPlaceholder(node.text)
        StTokenTypes.PRAGMA -> regionPlaceholder(parseRegionName(node.text).orEmpty())
        else -> "..."
    }

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false

    companion object {
        private val REGION_START_REGEX = Regex("""^\{\s*region(?:\s+(.*?))?\s*\}$""", RegexOption.IGNORE_CASE)
        private val REGION_END_REGEX = Regex("""^\{\s*endregion(?:\s+.*?)?\s*\}$""", RegexOption.IGNORE_CASE)

        internal fun parseRegionName(pragmaText: String): String? {
            val match = REGION_START_REGEX.matchEntire(pragmaText.trim()) ?: return null
            val rawName = match.groupValues[1].trim()
            if (rawName.length >= 2 &&
                ((rawName.startsWith("'") && rawName.endsWith("'")) ||
                    (rawName.startsWith("\"") && rawName.endsWith("\"")))
            ) {
                return rawName.substring(1, rawName.length - 1).trim()
            }
            return rawName
        }

        internal fun isRegionEnd(pragmaText: String): Boolean =
            REGION_END_REGEX.matches(pragmaText.trim())

        private fun varBlockPlaceholder(headerNode: ASTNode): String {
            val keywordText = headerNode.firstChildNode?.text?.uppercase(Locale.ROOT)
            return if (!keywordText.isNullOrBlank()) "$keywordText ..." else "VAR ..."
        }

        private fun namedPlaceholder(keyword: String, node: ASTNode): String {
            val name = node.findChildByType(StTokenTypes.IDENTIFIER)?.text
            return if (!name.isNullOrBlank()) "$keyword $name ..." else "$keyword ..."
        }

        private fun blockCommentPlaceholder(commentText: String): String =
            if (commentText.startsWith("/*")) "/* ... */" else "(* ... *)"

        private fun regionPlaceholder(regionName: String): String =
            if (regionName.isNotEmpty()) "{region '$regionName'} ..." else "{region} ..."
    }
}
