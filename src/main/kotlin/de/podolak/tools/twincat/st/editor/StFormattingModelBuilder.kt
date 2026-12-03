package de.podolak.tools.twincat.st.editor

import com.intellij.application.options.IndentOptionsEditor
import com.intellij.application.options.SmartIndentOptionsEditor
import com.intellij.formatting.Alignment
import com.intellij.formatting.Block
import com.intellij.formatting.ChildAttributes
import com.intellij.formatting.FormattingContext
import com.intellij.formatting.FormattingModel
import com.intellij.formatting.FormattingModelBuilder
import com.intellij.formatting.FormattingModelProvider
import com.intellij.formatting.Indent
import com.intellij.formatting.Spacing
import com.intellij.formatting.SpacingBuilder
import com.intellij.formatting.Wrap
import com.intellij.formatting.WrapType
import com.intellij.lang.ASTNode
import com.intellij.lang.Language
import com.intellij.psi.TokenType
import com.intellij.psi.codeStyle.CodeStyleSettings
import com.intellij.psi.codeStyle.CodeStyleSettingsCustomizable
import com.intellij.psi.codeStyle.CommonCodeStyleSettings
import com.intellij.psi.codeStyle.LanguageCodeStyleSettingsProvider
import com.intellij.psi.formatter.common.AbstractBlock
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypes

/**
 * Deterministic IEC 61131-3 / Beckhoff TwinCAT 3.1 Structured Text [FormattingModelBuilder].
 *
 * Applies 4-space indentation inside declaration/control-flow/OOP blocks, normalizes operator
 * and delimiter spacing, preserves blank lines, and provides Enter-key child indentation.
 */
class StFormattingModelBuilder : FormattingModelBuilder {

    override fun createModel(formattingContext: FormattingContext): FormattingModel {
        val settings = formattingContext.codeStyleSettings
        val spacingBuilder = createSpacingBuilder(settings)
        val rootBlock = StBlock(
            node = formattingContext.node,
            wrap = Wrap.createWrap(WrapType.NONE, false),
            alignment = null,
            spacingBuilder = spacingBuilder,
            indent = Indent.getNoneIndent(),
        )
        return FormattingModelProvider.createFormattingModelForPsiFile(
            formattingContext.containingFile,
            rootBlock,
            settings,
        )
    }

    companion object {
        private val BINARY_OPERATORS: TokenSet = TokenSet.create(
            StTokenTypes.ASSIGN,
            StTokenTypes.OUTPUT_ASSIGN,
            StTokenTypes.REF_ASSIGN,
            StTokenTypes.EQ,
            StTokenTypes.NEQ,
            StTokenTypes.LT,
            StTokenTypes.LE,
            StTokenTypes.GT,
            StTokenTypes.GE,
            StTokenTypes.KW_AND,
            StTokenTypes.AMP,
            StTokenTypes.KW_OR,
            StTokenTypes.KW_XOR,
            StTokenTypes.POWER,
        )

        private val ADDITIVE_OPERATORS: TokenSet = TokenSet.create(
            StTokenTypes.PLUS,
            StTokenTypes.MINUS,
        )

        private val MULTIPLICATIVE_OPERATORS: TokenSet = TokenSet.create(
            StTokenTypes.MUL,
            StTokenTypes.DIV,
            StTokenTypes.KW_MOD,
        )

        private val LPAREN_NO_SPACE_BEFORE_PARENTS: TokenSet = TokenSet.create(
            StTypes.CALL_EXPR,
            StTypes.BUILTIN_CALL_EXPR,
            StTypes.TYPE_CAST_EXPR,
            StTypes.STRING_TYPE,
            StTypes.ELEMENTARY_TYPE,
            StTypes.NAMED_TYPE,
            StTypes.ARRAY_REPEAT_INIT,
        )

        private val LBRACKET_NO_SPACE_BEFORE_PARENTS: TokenSet = TokenSet.create(
            StTypes.INDEX_ACCESS_EXPR,
            StTypes.ARRAY_TYPE,
            StTypes.STRING_TYPE,
        )

        private val COLON_NO_SPACE_BEFORE_PARENTS: TokenSet = TokenSet.create(
            StTypes.CASE_BRANCH,
            StTypes.ACTION_DECL,
        )

        private val COLON_SPACED_PARENTS: TokenSet = TokenSet.create(
            StTypes.VAR_DECL,
            StTypes.ALIAS_TYPE_DEF,
        )

        private val TYPE_HEADER_COLON_PARENTS: TokenSet = TokenSet.create(
            StTypes.STRUCT_TYPE_DEF,
            StTypes.UNION_TYPE_DEF,
            StTypes.ENUM_TYPE_DEF,
        )

        private val CLAUSES_WITH_SPACE_BEFORE: TokenSet = TokenSet.create(
            StTypes.RETURN_TYPE_CLAUSE,
            StTypes.VAR_INITIALIZER_CLAUSE,
            StTypes.ASSIGNMENT_TAIL,
            StTypes.VAR_QUALIFIER,
            StTypes.ACCESS_MODIFIER,
            StTypes.EXTENDS_CLAUSE,
            StTypes.INTERFACE_EXTENDS_CLAUSE,
            StTypes.IMPLEMENTS_CLAUSE,
        )

        private val CLAUSES_WITH_SPACES_AROUND: TokenSet = TokenSet.create(
            StTypes.POU_MODIFIER,
            StTypes.AT_CLAUSE,
            StTypes.FOR_BY_CLAUSE,
        )

        private val KEYWORDS_WITH_SPACE_AFTER: TokenSet = TokenSet.create(
            StTokenTypes.KW_IF,
            StTokenTypes.KW_ELSIF,
            StTokenTypes.KW_CASE,
            StTokenTypes.KW_FOR,
            StTokenTypes.KW_WHILE,
            StTokenTypes.KW_UNTIL,
            StTokenTypes.KW_BY,
            StTokenTypes.KW_TO,
            StTokenTypes.KW_OF,
            StTokenTypes.KW_PROGRAM,
            StTokenTypes.KW_FUNCTION_BLOCK,
            StTokenTypes.KW_FUNCTION,
            StTokenTypes.KW_INTERFACE,
            StTokenTypes.KW_METHOD,
            StTokenTypes.KW_PROPERTY,
            StTokenTypes.KW_ACTION,
            StTokenTypes.KW_TYPE,
            StTokenTypes.KW_EXTENDS,
            StTokenTypes.KW_IMPLEMENTS,
            StTokenTypes.KW_AT,
            StTokenTypes.KW_POINTER,
            StTokenTypes.KW_REFERENCE,
            StTokenTypes.KW_JMP,
            StTokenTypes.KW_NOT,
        )

        private val KEYWORDS_WITH_SPACE_BEFORE: TokenSet = TokenSet.create(
            StTokenTypes.KW_THEN,
            StTokenTypes.KW_DO,
            StTokenTypes.KW_TO,
            StTokenTypes.KW_BY,
            StTokenTypes.KW_OF,
            StTokenTypes.KW_EXTENDS,
            StTokenTypes.KW_IMPLEMENTS,
        )

        fun createSpacingBuilder(settings: CodeStyleSettings): SpacingBuilder =
            SpacingBuilder(settings, StLanguage)
                // Delimiters & tight punctuation (highest precedence)
                .before(StTokenTypes.SEMICOLON).none()
                .before(StTokenTypes.COMMA).none()
                .after(StTokenTypes.COMMA).spaces(1)
                .after(StTokenTypes.LPAREN).none()
                .before(StTokenTypes.RPAREN).none()
                .after(StTokenTypes.LBRACKET).none()
                .before(StTokenTypes.RBRACKET).none()
                .beforeInside(StTokenTypes.LPAREN, LPAREN_NO_SPACE_BEFORE_PARENTS).none()
                .beforeInside(StTokenTypes.LBRACKET, LBRACKET_NO_SPACE_BEFORE_PARENTS).none()
                .around(StTokenTypes.DOT).none()
                .before(StTokenTypes.CARET).none()
                .around(StTokenTypes.RANGE).none()
                .around(StTokenTypes.HASH).none()
                // Unary sign operators stay attached to operand (-1, +5)
                .afterInside(ADDITIVE_OPERATORS, StTypes.UNARY_EXPR).none()
                // Colons
                .beforeInside(StTokenTypes.COLON, COLON_NO_SPACE_BEFORE_PARENTS).none()
                .afterInside(StTokenTypes.COLON, StTypes.CASE_BRANCH).spaces(1)
                .aroundInside(StTokenTypes.COLON, COLON_SPACED_PARENTS).spaces(1)
                .aroundInside(StTokenTypes.COLON, TYPE_HEADER_COLON_PARENTS).spaces(1)
                .afterInside(StTokenTypes.COLON, StTypes.RETURN_TYPE_CLAUSE).spaces(1)
                // Enum base type after closing parenthesis: ) UINT;
                .afterInside(StTokenTypes.RPAREN, StTypes.ENUM_TYPE_DEF).spaces(1)
                // Binary operators
                .around(BINARY_OPERATORS).spaces(1)
                .aroundInside(ADDITIVE_OPERATORS, StTypes.ADDITIVE_EXPR).spaces(1)
                .aroundInside(MULTIPLICATIVE_OPERATORS, StTypes.MULTIPLICATIVE_EXPR).spaces(1)
                // Clauses & keywords
                .before(CLAUSES_WITH_SPACE_BEFORE).spaces(1)
                .around(CLAUSES_WITH_SPACES_AROUND).spaces(1)
                .after(KEYWORDS_WITH_SPACE_AFTER).spaces(1)
                .before(KEYWORDS_WITH_SPACE_BEFORE).spaces(1)
    }
}

/**
 * Formatting [Block] for TwinCAT Structured Text AST nodes.
 */
class StBlock(
    node: ASTNode,
    wrap: Wrap?,
    alignment: Alignment?,
    private val spacingBuilder: SpacingBuilder,
    private val indent: Indent = Indent.getNoneIndent(),
) : AbstractBlock(node, wrap, alignment) {

    override fun buildChildren(): List<Block> {
        val parentType = myNode.elementType
        val blocks = mutableListOf<Block>()
        var inBody = false
        var seenHeaderKeyword = false
        var seenHeaderName = false

        var child = myNode.firstChildNode
        while (child != null) {
            if (child.elementType != TokenType.WHITE_SPACE && child.textLength > 0) {
                val childType = child.elementType
                val childIndent = computeChildIndent(
                    parentType = parentType,
                    childType = childType,
                    inBody = inBody,
                    seenHeaderKeyword = seenHeaderKeyword,
                    seenHeaderName = seenHeaderName,
                )

                when (parentType) {
                    StTypes.VAR_BLOCK -> {
                        if (childType == StTypes.VAR_BLOCK_HEADER) {
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_VAR) {
                            inBody = false
                        }
                    }

                    StTypes.STRUCT_TYPE_DEF -> {
                        if (childType == StTokenTypes.KW_STRUCT) {
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_STRUCT) {
                            inBody = false
                        }
                    }

                    StTypes.UNION_TYPE_DEF -> {
                        if (childType == StTokenTypes.KW_UNION) {
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_UNION) {
                            inBody = false
                        }
                    }

                    StTypes.ENUM_TYPE_DEF -> {
                        if (childType == StTokenTypes.LPAREN) {
                            inBody = true
                        } else if (childType == StTokenTypes.RPAREN) {
                            inBody = false
                        }
                    }

                    StTypes.IF_STMT -> {
                        if (childType == StTokenTypes.KW_THEN) {
                            inBody = true
                        } else if (childType == StTypes.ELSIF_CLAUSE ||
                            childType == StTypes.ELSE_CLAUSE ||
                            childType == StTokenTypes.KW_END_IF
                        ) {
                            inBody = false
                        }
                    }

                    StTypes.ELSIF_CLAUSE -> {
                        if (childType == StTokenTypes.KW_THEN) {
                            inBody = true
                        }
                    }

                    StTypes.ELSE_CLAUSE -> {
                        if (childType == StTokenTypes.KW_ELSE) {
                            inBody = true
                        }
                    }

                    StTypes.CASE_STMT -> {
                        if (childType == StTokenTypes.KW_OF) {
                            inBody = true
                        } else if (childType == StTypes.ELSE_CLAUSE || childType == StTokenTypes.KW_END_CASE) {
                            inBody = false
                        }
                    }

                    StTypes.CASE_BRANCH -> {
                        if (childType == StTokenTypes.COLON) {
                            inBody = true
                        }
                    }

                    StTypes.FOR_STMT -> {
                        if (childType == StTokenTypes.KW_DO) {
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_FOR) {
                            inBody = false
                        }
                    }

                    StTypes.WHILE_STMT -> {
                        if (childType == StTokenTypes.KW_DO) {
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_WHILE) {
                            inBody = false
                        }
                    }

                    StTypes.REPEAT_STMT -> {
                        if (childType == StTokenTypes.KW_REPEAT) {
                            inBody = true
                        } else if (childType == StTokenTypes.KW_UNTIL || childType == StTokenTypes.KW_END_REPEAT) {
                            inBody = false
                        }
                    }

                    StTypes.METHOD_DECL -> {
                        if (childType == StTokenTypes.KW_METHOD) {
                            seenHeaderKeyword = true
                        } else if (seenHeaderKeyword && !seenHeaderName && childType == StTokenTypes.IDENTIFIER) {
                            seenHeaderName = true
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_METHOD) {
                            inBody = false
                        }
                    }

                    StTypes.PROPERTY_DECL -> {
                        if (childType == StTokenTypes.KW_PROPERTY) {
                            seenHeaderKeyword = true
                        } else if (seenHeaderKeyword && !seenHeaderName && childType == StTokenTypes.IDENTIFIER) {
                            seenHeaderName = true
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_PROPERTY) {
                            inBody = false
                        }
                    }

                    StTypes.PROPERTY_GET_DECL -> {
                        if (childType == StTokenTypes.KW_GET) {
                            seenHeaderKeyword = true
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_GET) {
                            inBody = false
                        }
                    }

                    StTypes.PROPERTY_SET_DECL -> {
                        if (childType == StTokenTypes.KW_SET) {
                            seenHeaderKeyword = true
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_SET) {
                            inBody = false
                        }
                    }

                    StTypes.ACTION_DECL -> {
                        if (childType == StTokenTypes.KW_ACTION) {
                            seenHeaderKeyword = true
                        } else if (seenHeaderKeyword && !seenHeaderName && childType == StTokenTypes.IDENTIFIER) {
                            seenHeaderName = true
                            inBody = true
                        } else if (childType == StTokenTypes.KW_END_ACTION) {
                            inBody = false
                        }
                    }

                    StTypes.STRUCT_INIT -> {
                        if (childType == StTokenTypes.LPAREN) {
                            inBody = true
                        } else if (childType == StTokenTypes.RPAREN) {
                            inBody = false
                        }
                    }

                    StTypes.ARRAY_INIT -> {
                        if (childType == StTokenTypes.LBRACKET) {
                            inBody = true
                        } else if (childType == StTokenTypes.RBRACKET) {
                            inBody = false
                        }
                    }
                }

                blocks.add(
                    StBlock(
                        node = child,
                        wrap = null,
                        alignment = null,
                        spacingBuilder = spacingBuilder,
                        indent = childIndent,
                    ),
                )
            }
            child = child.treeNext
        }
        return blocks
    }

    override fun getIndent(): Indent = indent

    override fun getSpacing(child1: Block?, child2: Block): Spacing? =
        spacingBuilder.getSpacing(this, child1, child2)

    override fun isLeaf(): Boolean = myNode.firstChildNode == null

    public override fun getChildIndent(): Indent =
        if (INDENTED_BLOCK_CONTAINERS.contains(myNode.elementType)) {
            Indent.getNormalIndent()
        } else {
            Indent.getNoneIndent()
        }

    override fun getChildAttributes(newChildIndex: Int): ChildAttributes {
        val parentType = myNode.elementType
        if (!INDENTED_BLOCK_CONTAINERS.contains(parentType)) {
            return ChildAttributes(Indent.getNoneIndent(), null)
        }
        val children = subBlocks
        if (newChildIndex < children.size) {
            val nextNodeType = (children[newChildIndex] as? StBlock)?.node?.elementType
            if (nextNodeType != null && isLeadingHeaderElement(parentType, nextNodeType)) {
                return ChildAttributes(Indent.getNoneIndent(), null)
            }
        }
        if (newChildIndex > 0 && newChildIndex <= children.size) {
            val prevNodeType = (children[newChildIndex - 1] as? StBlock)?.node?.elementType
            if (prevNodeType != null && CLOSING_KEYWORDS.contains(prevNodeType)) {
                return ChildAttributes(Indent.getNoneIndent(), null)
            }
        }
        return ChildAttributes(Indent.getNormalIndent(), null)
    }

    private fun computeChildIndent(
        parentType: IElementType,
        childType: IElementType,
        inBody: Boolean,
        seenHeaderKeyword: Boolean,
        seenHeaderName: Boolean,
    ): Indent = when (parentType) {
        StTypes.VAR_BLOCK -> {
            if (inBody && childType != StTokenTypes.KW_END_VAR) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.STRUCT_TYPE_DEF -> {
            if (inBody && childType != StTokenTypes.KW_END_STRUCT && childType != StTokenTypes.SEMICOLON) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.UNION_TYPE_DEF -> {
            if (inBody && childType != StTokenTypes.KW_END_UNION && childType != StTokenTypes.SEMICOLON) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.ENUM_TYPE_DEF -> {
            if (inBody && childType != StTokenTypes.RPAREN) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.TYPE_DECL_BLOCK -> {
            if (childType == StTypes.ALIAS_TYPE_DEF) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.IF_STMT -> {
            if (inBody &&
                childType != StTypes.ELSIF_CLAUSE &&
                childType != StTypes.ELSE_CLAUSE &&
                childType != StTokenTypes.KW_END_IF &&
                childType != StTokenTypes.SEMICOLON
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.ELSIF_CLAUSE, StTypes.ELSE_CLAUSE -> {
            if (inBody) Indent.getNormalIndent() else Indent.getNoneIndent()
        }

        StTypes.CASE_STMT -> {
            if (inBody &&
                childType != StTypes.ELSE_CLAUSE &&
                childType != StTokenTypes.KW_END_CASE &&
                childType != StTokenTypes.SEMICOLON
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.CASE_BRANCH -> {
            if (inBody) Indent.getNormalIndent() else Indent.getNoneIndent()
        }

        StTypes.FOR_STMT -> {
            if (inBody && childType != StTokenTypes.KW_END_FOR && childType != StTokenTypes.SEMICOLON) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.WHILE_STMT -> {
            if (inBody && childType != StTokenTypes.KW_END_WHILE && childType != StTokenTypes.SEMICOLON) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.REPEAT_STMT -> {
            if (inBody &&
                childType != StTokenTypes.KW_UNTIL &&
                childType != StTokenTypes.KW_END_REPEAT &&
                childType != StTokenTypes.SEMICOLON
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.METHOD_DECL -> {
            if (inBody &&
                seenHeaderKeyword &&
                seenHeaderName &&
                childType != StTypes.RETURN_TYPE_CLAUSE &&
                childType != StTokenTypes.KW_END_METHOD
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.PROPERTY_DECL -> {
            if (inBody &&
                seenHeaderKeyword &&
                seenHeaderName &&
                childType != StTypes.RETURN_TYPE_CLAUSE &&
                childType != StTokenTypes.KW_END_PROPERTY
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.PROPERTY_GET_DECL -> {
            if (inBody &&
                seenHeaderKeyword &&
                childType != StTypes.ACCESS_MODIFIER &&
                childType != StTokenTypes.KW_END_GET
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.PROPERTY_SET_DECL -> {
            if (inBody &&
                seenHeaderKeyword &&
                childType != StTypes.ACCESS_MODIFIER &&
                childType != StTokenTypes.KW_END_SET
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.ACTION_DECL -> {
            if (inBody &&
                seenHeaderKeyword &&
                seenHeaderName &&
                childType != StTokenTypes.COLON &&
                childType != StTokenTypes.KW_END_ACTION
            ) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.CALL_EXPR, StTypes.TYPE_CAST_EXPR -> {
            if (childType == StTypes.CALL_ARG_LIST) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.STRUCT_INIT -> {
            if (inBody && childType != StTokenTypes.RPAREN) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        StTypes.ARRAY_INIT -> {
            if (inBody && childType != StTokenTypes.RBRACKET) {
                Indent.getNormalIndent()
            } else {
                Indent.getNoneIndent()
            }
        }

        else -> Indent.getNoneIndent()
    }

    private fun isLeadingHeaderElement(parentType: IElementType, childType: IElementType): Boolean = when (parentType) {
        StTypes.VAR_BLOCK -> childType == StTypes.VAR_BLOCK_HEADER
        StTypes.STRUCT_TYPE_DEF -> childType == StTokenTypes.KW_STRUCT
        StTypes.UNION_TYPE_DEF -> childType == StTokenTypes.KW_UNION
        StTypes.ENUM_TYPE_DEF -> childType == StTokenTypes.LPAREN
        StTypes.METHOD_DECL -> childType == StTokenTypes.KW_METHOD
        StTypes.PROPERTY_DECL -> childType == StTokenTypes.KW_PROPERTY
        StTypes.PROPERTY_GET_DECL -> childType == StTokenTypes.KW_GET
        StTypes.PROPERTY_SET_DECL -> childType == StTokenTypes.KW_SET
        StTypes.ACTION_DECL -> childType == StTokenTypes.KW_ACTION
        else -> false
    }

    companion object {
        private val INDENTED_BLOCK_CONTAINERS: TokenSet = TokenSet.create(
            StTypes.VAR_BLOCK,
            StTypes.STRUCT_TYPE_DEF,
            StTypes.UNION_TYPE_DEF,
            StTypes.ENUM_TYPE_DEF,
            StTypes.IF_STMT,
            StTypes.ELSIF_CLAUSE,
            StTypes.ELSE_CLAUSE,
            StTypes.CASE_STMT,
            StTypes.CASE_BRANCH,
            StTypes.FOR_STMT,
            StTypes.WHILE_STMT,
            StTypes.REPEAT_STMT,
            StTypes.METHOD_DECL,
            StTypes.PROPERTY_DECL,
            StTypes.PROPERTY_GET_DECL,
            StTypes.PROPERTY_SET_DECL,
            StTypes.ACTION_DECL,
        )

        private val CLOSING_KEYWORDS: TokenSet = TokenSet.create(
            StTokenTypes.KW_END_VAR,
            StTokenTypes.KW_END_STRUCT,
            StTokenTypes.KW_END_UNION,
            StTokenTypes.KW_END_IF,
            StTokenTypes.KW_END_CASE,
            StTokenTypes.KW_END_FOR,
            StTokenTypes.KW_END_WHILE,
            StTokenTypes.KW_END_REPEAT,
            StTokenTypes.KW_END_METHOD,
            StTokenTypes.KW_END_PROPERTY,
            StTokenTypes.KW_END_GET,
            StTokenTypes.KW_END_SET,
            StTokenTypes.KW_END_ACTION,
            StTokenTypes.KW_END_PROGRAM,
            StTokenTypes.KW_END_FUNCTION_BLOCK,
            StTokenTypes.KW_END_FUNCTION,
            StTokenTypes.KW_END_INTERFACE,
            StTokenTypes.KW_END_TYPE,
        )
    }
}

/**
 * Registers `"TwinCAT Structured Text"` in IntelliJ's **Settings | Editor | Code Style** with
 * 4-space default indentation and IEC 61131-3 preview sample code.
 */
class StLanguageCodeStyleSettingsProvider : LanguageCodeStyleSettingsProvider() {

    override fun getLanguage(): Language = StLanguage

    override fun getLanguageName(): String = "TwinCAT Structured Text"

    override fun getIndentOptionsEditor(): IndentOptionsEditor = SmartIndentOptionsEditor()

    override fun customizeDefaults(
        commonSettings: CommonCodeStyleSettings,
        indentOptions: CommonCodeStyleSettings.IndentOptions,
    ) {
        indentOptions.INDENT_SIZE = 4
        indentOptions.CONTINUATION_INDENT_SIZE = 4
        indentOptions.TAB_SIZE = 4
        indentOptions.USE_TAB_CHARACTER = false
        commonSettings.KEEP_LINE_BREAKS = true
        commonSettings.KEEP_BLANK_LINES_IN_CODE = 2
        commonSettings.KEEP_BLANK_LINES_IN_DECLARATIONS = 2
    }

    override fun customizeSettings(
        consumer: CodeStyleSettingsCustomizable,
        settingsType: SettingsType,
    ) {
        when (settingsType) {
            SettingsType.BLANK_LINES_SETTINGS -> {
                consumer.showStandardOptions(
                    "KEEP_BLANK_LINES_IN_DECLARATIONS",
                    "KEEP_BLANK_LINES_IN_CODE",
                )
            }

            SettingsType.WRAPPING_AND_BRACES_SETTINGS -> {
                consumer.showStandardOptions("KEEP_LINE_BREAKS")
            }

            else -> Unit
        }
    }

    override fun getCodeSample(settingsType: SettingsType): String = SAMPLE_CODE

    companion object {
        private val SAMPLE_CODE: String = """
            FUNCTION_BLOCK PUBLIC FB_Conveyor
            VAR_INPUT
                bEnable : BOOL;
                nTargetState : INT := 0;
            END_VAR
            VAR
                _nState : INT;
                _fSpeed : LREAL := 0.0;
            END_VAR

            IF bEnable THEN
                CASE _nState OF
                    0:
                        _fSpeed := 10.0;
                    1, 2:
                        _fSpeed := 25.0;
                ELSE
                    _fSpeed := 0.0;
                END_CASE
            ELSE
                _fSpeed := 0.0;
            END_IF

            METHOD PUBLIC Reset : BOOL
                VAR_INPUT
                    bClearSpeed : BOOL := TRUE;
                END_VAR
                IF bClearSpeed THEN
                    _fSpeed := 0.0;
                END_IF
                Reset := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()
    }
}
