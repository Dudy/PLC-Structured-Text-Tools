package de.podolak.tools.twincat.st.completion

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.InsertionContext
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcEnumValueSymbol
import de.podolak.tools.twincat.st.index.TcMemberSymbol
import de.podolak.tools.twincat.st.index.TcResolvedMember
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcTypeSymbol
import de.podolak.tools.twincat.st.index.TcVariableSymbol
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StArrayDim
import de.podolak.tools.twincat.st.psi.StArrayType
import de.podolak.tools.twincat.st.psi.StAtClause
import de.podolak.tools.twincat.st.psi.StCaseBranch
import de.podolak.tools.twincat.st.psi.StCaseStmt
import de.podolak.tools.twincat.st.psi.StExtendsClause
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StImplementsClause
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StInterfaceExtendsClause
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StPointerType
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StReferenceType
import de.podolak.tools.twincat.st.psi.StReturnTypeClause
import de.podolak.tools.twincat.st.psi.StStatement
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeDeclBlock
import de.podolak.tools.twincat.st.psi.StTypeRef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import de.podolak.tools.twincat.st.psi.StVarInitializerClause
import java.util.Locale

internal enum class StCompletionContextKind {
    SUPPRESSED,
    DOT_MEMBER,
    GLOBAL_DOT,
    TYPE_EXTENDS_FB,
    TYPE_EXTENDS_INTERFACE,
    TYPE_EXTENDS_STRUCT,
    TYPE_IMPLEMENTS,
    TYPE_GENERAL,
    GENERAL,
}

/**
 * Context-sensitive [CompletionContributor] for Beckhoff TwinCAT 3.1 Structured Text.
 *
 * Supports:
 * - Dot-member completion (`expr.`, `GVL.`, `ENUM.`, `THIS^.`, `SUPER^.`, chained `a.b.`)
 * - Type-position completion (after `:`, `ARRAY[...] OF`, `POINTER TO`, `REFERENCE TO`, `EXTENDS`, `IMPLEMENTS`)
 * - General statement/expression completion (keywords, locals, POU vars, inherited members,
 *   unqualified globals, GVLs/POUs/Functions, and built-in catalog functions/constants)
 * - Suppression inside comments, string literals, and pragmas
 */
class StCompletionContributor : CompletionContributor(), DumbAware {

    override fun fillCompletionVariants(
        parameters: CompletionParameters,
        result: CompletionResultSet,
    ) {
        val position = parameters.position
        val originalPos = parameters.originalPosition
        if (StCompletionSupport.isInsideCommentOrString(position) ||
            StCompletionSupport.isInsideCommentOrString(originalPos)
        ) {
            return
        }

        val file = parameters.originalFile as? StFile ?: position.containingFile as? StFile ?: return
        val project = file.project
        val caseInsensitiveResult = result.caseInsensitive()
        val scope = StCompletionSupport.resolveEnclosingScope(originalPos ?: position)
        val contextKind = classifyCompletionContext(position)

        when (contextKind) {
            StCompletionContextKind.SUPPRESSED -> return
            StCompletionContextKind.DOT_MEMBER -> {
                val dotLeaf = StCompletionSupport.prevSignificantLeaf(position) ?: return
                val chain = StCompletionSupport.extractReceiverChainBeforeDot(dotLeaf) ?: return
                val receiverType = StCompletionSupport.resolveReceiverChainType(chain, project, scope) ?: return
                addDotMemberCompletions(
                    members = StCompletionSupport.getMembersOfType(receiverType, project, scope),
                    result = caseInsensitiveResult,
                )
            }
            StCompletionContextKind.GLOBAL_DOT -> {
                addGlobalDotCompletions(project, scope, caseInsensitiveResult)
            }
            StCompletionContextKind.TYPE_EXTENDS_FB,
            StCompletionContextKind.TYPE_EXTENDS_INTERFACE,
            StCompletionContextKind.TYPE_EXTENDS_STRUCT,
            StCompletionContextKind.TYPE_IMPLEMENTS,
            StCompletionContextKind.TYPE_GENERAL,
            -> {
                addTypeCompletions(contextKind, project, scope, caseInsensitiveResult)
            }
            StCompletionContextKind.GENERAL -> {
                addGeneralCompletions(project, scope, caseInsensitiveResult)
            }
        }
    }

    private fun addDotMemberCompletions(
        members: List<TcResolvedMember>,
        result: CompletionResultSet,
    ) {
        val seenLower = HashSet<String>(members.size * 2)
        for (member in members) {
            if (!seenLower.add(member.name.lowercase(Locale.ROOT))) continue
            val priority = if (member.inherited) 80.0 else 100.0
            result.addElement(PrioritizedLookupElement.withPriority(createMemberLookup(member), priority))
        }
    }

    private fun addGlobalDotCompletions(
        project: com.intellij.openapi.project.Project,
        scope: StEnclosingScope,
        result: CompletionResultSet,
    ) {
        val visible = StCompletionSupport.buildVisibleScope(project, scope, includeBuiltins = true)
        val seenLower = HashSet<String>()

        for (globalVar in visible.unqualifiedGlobals) {
            if (seenLower.add(globalVar.name.lowercase(Locale.ROOT))) {
                result.addElement(PrioritizedLookupElement.withPriority(createVariableLookup(globalVar), 90.0))
            }
        }
        for (constant in visible.builtinConstants) {
            if (seenLower.add(constant.name.lowercase(Locale.ROOT))) {
                result.addElement(PrioritizedLookupElement.withPriority(createVariableLookup(constant), 70.0))
            }
        }
        for (typeSym in visible.types) {
            if (typeSym.kind in GLOBAL_DOT_TYPE_KINDS && seenLower.add(typeSym.name.lowercase(Locale.ROOT))) {
                result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(typeSym), 80.0))
            }
        }
    }

    private fun addTypeCompletions(
        kind: StCompletionContextKind,
        project: com.intellij.openapi.project.Project,
        scope: StEnclosingScope,
        result: CompletionResultSet,
    ) {
        val visible = StCompletionSupport.buildVisibleScope(project, scope, includeBuiltins = true)
        val seenLower = HashSet<String>()
        val selfLower = scope.pouName?.lowercase(Locale.ROOT)

        when (kind) {
            StCompletionContextKind.TYPE_EXTENDS_FB -> {
                for (typeSym in visible.types) {
                    val lower = typeSym.name.lowercase(Locale.ROOT)
                    if (lower == selfLower) continue
                    if (typeSym.kind == TcSymbolKind.FUNCTION_BLOCK || typeSym.kind == TcSymbolKind.BUILTIN_FB) {
                        if (seenLower.add(lower)) {
                            val priority = if (typeSym.isBuiltin) 70.0 else 95.0
                            result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(typeSym), priority))
                        }
                    }
                }
            }
            StCompletionContextKind.TYPE_EXTENDS_INTERFACE,
            StCompletionContextKind.TYPE_IMPLEMENTS,
            -> {
                for (typeSym in visible.types) {
                    val lower = typeSym.name.lowercase(Locale.ROOT)
                    if (lower == selfLower) continue
                    if (typeSym.kind == TcSymbolKind.INTERFACE && seenLower.add(lower)) {
                        result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(typeSym), 95.0))
                    }
                }
            }
            StCompletionContextKind.TYPE_EXTENDS_STRUCT -> {
                for (typeSym in visible.types) {
                    val lower = typeSym.name.lowercase(Locale.ROOT)
                    if (lower == selfLower) continue
                    if (typeSym.kind == TcSymbolKind.STRUCT && seenLower.add(lower)) {
                        result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(typeSym), 95.0))
                    }
                }
            }
            StCompletionContextKind.TYPE_GENERAL -> {
                for (elementary in TcBuiltinCatalog.allElementaryTypes()) {
                    if (seenLower.add(elementary.name.lowercase(Locale.ROOT))) {
                        result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(elementary), 95.0))
                    }
                }
                for (typeSym in visible.types) {
                    val lower = typeSym.name.lowercase(Locale.ROOT)
                    if (typeSym.kind in VALUE_TYPE_KINDS && seenLower.add(lower)) {
                        val priority = when {
                            typeSym.kind == TcSymbolKind.BUILTIN_FB -> 75.0
                            typeSym.isBuiltin -> 80.0
                            else -> 90.0
                        }
                        result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(typeSym), priority))
                    }
                }
                for (kw in TYPE_CONSTRUCTOR_KEYWORDS) {
                    if (seenLower.add(kw.lowercase(Locale.ROOT))) {
                        result.addElement(PrioritizedLookupElement.withPriority(createKeywordLookup(kw), 60.0))
                    }
                }
            }
            else -> Unit
        }
    }

    private fun addGeneralCompletions(
        project: com.intellij.openapi.project.Project,
        scope: StEnclosingScope,
        result: CompletionResultSet,
    ) {
        val visible = StCompletionSupport.buildVisibleScope(project, scope, includeBuiltins = true)
        val seenLower = HashSet<String>()

        fun addVarList(vars: List<TcVariableSymbol>, priority: Double) {
            for (v in vars) {
                if (seenLower.add(v.name.lowercase(Locale.ROOT))) {
                    result.addElement(PrioritizedLookupElement.withPriority(createVariableLookup(v), priority))
                }
            }
        }

        fun addMemberList(members: List<TcMemberSymbol>, priority: Double) {
            for (m in members) {
                if (seenLower.add(m.name.lowercase(Locale.ROOT))) {
                    result.addElement(PrioritizedLookupElement.withPriority(createPouMemberLookup(m), priority))
                }
            }
        }

        // 1. Variables & POU members (innermost -> outermost; never leaks qualified_only GVL vars)
        addVarList(visible.localVariables, 100.0)
        addVarList(visible.pouVariables, 92.0)
        addVarList(visible.inheritedVariables, 85.0)
        addMemberList(visible.pouMembers, 82.0)
        addMemberList(visible.inheritedMembers, 78.0)
        addVarList(visible.unqualifiedGlobals, 74.0)

        // 2. Unqualified enum values (never leaks qualified_only enums)
        for (enumVal in visible.unqualifiedEnumValues) {
            if (seenLower.add(enumVal.name.lowercase(Locale.ROOT))) {
                result.addElement(PrioritizedLookupElement.withPriority(createEnumValueLookup(enumVal), 70.0))
            }
        }

        // 3. Built-in constants (e.g. ADSLOG_MSGTYPE_*)
        addVarList(visible.builtinConstants, 65.0)

        // 4. Project GVLs, ENUMs, FUNCTIONs, PROGRAMs, FUNCTION_BLOCKs, STRUCTs
        for (typeSym in visible.types) {
            if (typeSym.kind == TcSymbolKind.BUILTIN_TYPE) continue
            if (seenLower.add(typeSym.name.lowercase(Locale.ROOT))) {
                val priority = when (typeSym.kind) {
                    TcSymbolKind.GVL, TcSymbolKind.ENUM -> 64.0
                    TcSymbolKind.FUNCTION, TcSymbolKind.PROGRAM -> 60.0
                    TcSymbolKind.BUILTIN_FUNCTION -> 52.0
                    TcSymbolKind.BUILTIN_FB -> 45.0
                    else -> 55.0
                }
                result.addElement(PrioritizedLookupElement.withPriority(createTypeLookup(typeSym), priority))
            }
        }

        // 5. Structured Text keywords (for statements, declarations, and expressions)
        for (kw in GENERAL_ST_KEYWORDS) {
            if (seenLower.add(kw.lowercase(Locale.ROOT))) {
                result.addElement(PrioritizedLookupElement.withPriority(createKeywordLookup(kw), 30.0))
            }
        }
    }

    // -------------------------------------------------------------------------
    // LookupElement Builders
    // -------------------------------------------------------------------------

    private fun createMemberLookup(resolved: TcResolvedMember): LookupElement = when (resolved) {
        is TcResolvedMember.Variable -> createVariableLookup(resolved.variable)
        is TcResolvedMember.Member -> createPouMemberLookup(resolved.member)
        is TcResolvedMember.EnumValue -> createEnumValueLookup(resolved.enumValue)
    }

    private fun createVariableLookup(variable: TcVariableSymbol): LookupElement =
        LookupElementBuilder.create(variable.name)
            .withIcon(StCompletionSupport.iconForVariable(variable))
            .withTypeText(variable.typeName, true)
            .let { builder ->
                if (variable.initialValue != null && variable.isConstant) {
                    builder.withTailText(" := ${variable.initialValue}", true)
                } else {
                    builder
                }
            }

    private fun createPouMemberLookup(member: TcMemberSymbol): LookupElement {
        val builder = LookupElementBuilder.create(member.name)
            .withIcon(StCompletionSupport.iconForSymbolKind(member.kind))

        return when (member.kind) {
            TcSymbolKind.METHOD -> {
                val sig = formatParamsTail(member.parameters)
                val hasParams = member.parameters.isNotEmpty()
                builder
                    .withTailText("($sig)", true)
                    .withTypeText(member.returnType ?: "VOID", true)
                    .withInsertHandler(callableInsertHandler(hasParams))
            }
            TcSymbolKind.ACTION -> {
                builder
                    .withTailText("()", true)
                    .withTypeText("ACTION", true)
                    .withInsertHandler(callableInsertHandler(hasParams = false))
            }
            TcSymbolKind.PROPERTY -> {
                builder.withTypeText(member.returnType ?: "", true)
            }
            else -> builder
        }
    }

    private fun createEnumValueLookup(enumValue: TcEnumValueSymbol): LookupElement {
        val builder = LookupElementBuilder.create(enumValue.name)
            .withIcon(AllIcons.Nodes.Constant)
            .withTypeText(enumValue.ownerEnumName, true)
        return if (enumValue.explicitValue != null) {
            builder.withTailText(" := ${enumValue.explicitValue}", true)
        } else {
            builder
        }
    }

    private fun createTypeLookup(typeSym: TcTypeSymbol): LookupElement {
        val builder = LookupElementBuilder.create(typeSym.name)
            .withIcon(StCompletionSupport.iconForSymbolKind(typeSym.kind))

        return when (typeSym.kind) {
            TcSymbolKind.FUNCTION, TcSymbolKind.BUILTIN_FUNCTION -> {
                val params = typeSym.variables.filter { it.isParameter }
                val sig = formatParamsTail(params)
                builder
                    .withTailText("($sig)", true)
                    .withTypeText(typeSym.returnType ?: "VOID", true)
                    .withInsertHandler(callableInsertHandler(hasParams = params.isNotEmpty()))
            }
            TcSymbolKind.BUILTIN_FB -> builder.withTypeText("FB (Builtin)", true)
            TcSymbolKind.BUILTIN_TYPE -> builder.withTypeText("Elementary Type", true)
            TcSymbolKind.FUNCTION_BLOCK -> builder.withTypeText("FUNCTION_BLOCK", true)
            TcSymbolKind.PROGRAM -> builder.withTypeText("PROGRAM", true)
            TcSymbolKind.INTERFACE -> builder.withTypeText("INTERFACE", true)
            TcSymbolKind.STRUCT -> builder.withTypeText("STRUCT", true)
            TcSymbolKind.UNION -> builder.withTypeText("UNION", true)
            TcSymbolKind.ENUM -> builder.withTypeText("ENUM", true)
            TcSymbolKind.ALIAS -> builder.withTypeText(typeSym.aliasTarget ?: "ALIAS", true)
            TcSymbolKind.GVL -> builder.withTypeText("GVL", true)
            else -> builder
        }
    }

    private fun createKeywordLookup(keyword: String): LookupElement =
        LookupElementBuilder.create(keyword).bold()

    private fun callableInsertHandler(hasParams: Boolean): (InsertionContext, LookupElement) -> Unit =
        { context, _ ->
            val document = context.document
            val tailOffset = context.tailOffset
            val chars = document.charsSequence
            var nextNonWs = tailOffset
            while (nextNonWs < chars.length && (chars[nextNonWs] == ' ' || chars[nextNonWs] == '\t')) {
                nextNonWs++
            }
            if (nextNonWs >= chars.length || chars[nextNonWs] != '(') {
                document.insertString(tailOffset, "()")
                context.editor.caretModel.moveToOffset(if (hasParams) tailOffset + 1 else tailOffset + 2)
            }
        }

    private fun formatParamsTail(params: List<TcVariableSymbol>): String {
        if (params.isEmpty()) return ""
        return params.joinToString(", ") { "${it.name} : ${it.typeName}" }
    }

    companion object {

        private val VALUE_TYPE_KINDS: Set<TcSymbolKind> = setOf(
            TcSymbolKind.BUILTIN_TYPE,
            TcSymbolKind.BUILTIN_FB,
            TcSymbolKind.FUNCTION_BLOCK,
            TcSymbolKind.INTERFACE,
            TcSymbolKind.STRUCT,
            TcSymbolKind.UNION,
            TcSymbolKind.ENUM,
            TcSymbolKind.ALIAS,
        )

        private val GLOBAL_DOT_TYPE_KINDS: Set<TcSymbolKind> = setOf(
            TcSymbolKind.GVL,
            TcSymbolKind.ENUM,
            TcSymbolKind.FUNCTION,
            TcSymbolKind.PROGRAM,
            TcSymbolKind.BUILTIN_FUNCTION,
        )

        private val TYPE_CONSTRUCTOR_KEYWORDS: List<String> = listOf(
            "ARRAY",
            "POINTER TO",
            "REFERENCE TO",
            "STRUCT",
            "UNION",
        )

        private val GENERAL_ST_KEYWORDS: List<String> = listOf(
            // Control flow
            "IF", "THEN", "ELSIF", "ELSE", "END_IF",
            "CASE", "OF", "END_CASE",
            "FOR", "TO", "BY", "DO", "END_FOR",
            "WHILE", "END_WHILE",
            "REPEAT", "UNTIL", "END_REPEAT",
            "RETURN", "EXIT", "CONTINUE", "JMP",
            // Logical & expressions
            "AND", "OR", "XOR", "NOT", "MOD",
            "TRUE", "FALSE", "NULL", "THIS", "SUPER",
            // Declarations
            "VAR", "VAR_INPUT", "VAR_OUTPUT", "VAR_IN_OUT",
            "VAR_TEMP", "VAR_STAT", "VAR_INST", "VAR_GLOBAL", "VAR_EXTERNAL", "VAR_CONSTANT",
            "END_VAR", "CONSTANT", "RETAIN", "PERSISTENT", "AT",
            "PROGRAM", "END_PROGRAM",
            "FUNCTION_BLOCK", "END_FUNCTION_BLOCK",
            "FUNCTION", "END_FUNCTION",
            "METHOD", "END_METHOD",
            "PROPERTY", "END_PROPERTY",
            "GET", "END_GET",
            "SET", "END_SET",
            "ACTION", "END_ACTION",
            "INTERFACE", "END_INTERFACE",
            "EXTENDS", "IMPLEMENTS",
            "PUBLIC", "PRIVATE", "PROTECTED", "INTERNAL", "ABSTRACT", "FINAL",
            "TYPE", "END_TYPE", "STRUCT", "END_STRUCT", "UNION", "END_UNION",
        )

        /**
         * Classifies the completion context at [position] based on surrounding PSI and tokens.
         */
        internal fun classifyCompletionContext(position: PsiElement): StCompletionContextKind {
            if (StCompletionSupport.isInsideCommentOrString(position)) {
                return StCompletionContextKind.SUPPRESSED
            }

            val prevLeaf = StCompletionSupport.prevSignificantLeaf(position)
            val prevType = prevLeaf?.node?.elementType

            // 1. Dot-member or global-dot (`.`)
            if (prevType == StTokenTypes.DOT) {
                return if (StCompletionSupport.extractReceiverChainBeforeDot(prevLeaf) != null) {
                    StCompletionContextKind.DOT_MEMBER
                } else {
                    StCompletionContextKind.GLOBAL_DOT
                }
            }

            // 2. EXTENDS / IMPLEMENTS clauses
            if (prevType == StTokenTypes.KW_EXTENDS ||
                PsiTreeUtil.getParentOfType(position, StExtendsClause::class.java) != null ||
                PsiTreeUtil.getParentOfType(position, StInterfaceExtendsClause::class.java) != null
            ) {
                return resolveExtendsTargetKind(position, prevLeaf)
            }

            if (prevType == StTokenTypes.KW_IMPLEMENTS ||
                PsiTreeUtil.getParentOfType(position, StImplementsClause::class.java) != null
            ) {
                return StCompletionContextKind.TYPE_IMPLEMENTS
            }

            // 3. ARRAY[...] OF / POINTER TO / REFERENCE TO
            if (prevType == StTokenTypes.KW_OF) {
                val beforeOf = StCompletionSupport.prevSignificantLeaf(prevLeaf)?.node?.elementType
                if (beforeOf == StTokenTypes.RBRACKET ||
                    PsiTreeUtil.getParentOfType(position, StArrayType::class.java) != null
                ) {
                    return StCompletionContextKind.TYPE_GENERAL
                }
            }

            if (prevType == StTokenTypes.KW_TO) {
                val beforeTo = StCompletionSupport.prevSignificantLeaf(prevLeaf)?.node?.elementType
                if (beforeTo == StTokenTypes.KW_POINTER ||
                    beforeTo == StTokenTypes.KW_REFERENCE ||
                    PsiTreeUtil.getParentOfType(position, StPointerType::class.java, StReferenceType::class.java) != null
                ) {
                    return StCompletionContextKind.TYPE_GENERAL
                }
            }

            // 4. Inside a type reference (not inside array bounds, initializer, or AT clause)
            val insideExcluded = PsiTreeUtil.getParentOfType(
                position,
                StVarInitializerClause::class.java,
                StAtClause::class.java,
                StArrayDim::class.java,
            ) != null
            if (!insideExcluded) {
                if (PsiTreeUtil.getParentOfType(
                        position,
                        StTypeRef::class.java,
                        StReturnTypeClause::class.java,
                    ) != null
                ) {
                    return StCompletionContextKind.TYPE_GENERAL
                }

                // Fallback for incomplete `x : <caret>` or `FUNCTION F : <caret>`
                if (prevType == StTokenTypes.COLON && isDeclarationColonContext(position, prevLeaf)) {
                    return StCompletionContextKind.TYPE_GENERAL
                }
            }

            return StCompletionContextKind.GENERAL
        }

        private fun resolveExtendsTargetKind(
            position: PsiElement,
            prevLeaf: PsiElement?,
        ): StCompletionContextKind {
            val enclosingDecl = PsiTreeUtil.getParentOfType(
                position,
                StInterfaceDecl::class.java,
                StStructTypeDef::class.java,
                StFunctionBlockDecl::class.java,
            )
            when (enclosingDecl) {
                is StInterfaceDecl -> return StCompletionContextKind.TYPE_EXTENDS_INTERFACE
                is StStructTypeDef -> return StCompletionContextKind.TYPE_EXTENDS_STRUCT
                is StFunctionBlockDecl -> return StCompletionContextKind.TYPE_EXTENDS_FB
            }

            // Token lookback fallback if declaration isn't cleanly formed
            var cursor = prevLeaf
            var steps = 0
            while (cursor != null && steps < 12) {
                when (cursor.node?.elementType) {
                    StTokenTypes.KW_INTERFACE -> return StCompletionContextKind.TYPE_EXTENDS_INTERFACE
                    StTokenTypes.KW_STRUCT -> return StCompletionContextKind.TYPE_EXTENDS_STRUCT
                    StTokenTypes.KW_FUNCTION_BLOCK -> return StCompletionContextKind.TYPE_EXTENDS_FB
                    StTokenTypes.SEMICOLON,
                    StTokenTypes.KW_VAR,
                    StTokenTypes.KW_END_TYPE,
                    StTokenTypes.KW_END_FUNCTION_BLOCK,
                    StTokenTypes.KW_END_INTERFACE,
                    -> break
                }
                cursor = StCompletionSupport.prevSignificantLeaf(cursor)
                steps++
            }
            return StCompletionContextKind.TYPE_EXTENDS_FB
        }

        private fun isDeclarationColonContext(position: PsiElement, colonLeaf: PsiElement?): Boolean {
            if (PsiTreeUtil.getParentOfType(
                    position,
                    StCaseBranch::class.java,
                    StCaseStmt::class.java,
                    StStatement::class.java,
                ) != null
            ) {
                return false
            }

            // `ACTION ActName:` is followed by statements, not a type!
            val actionParent = PsiTreeUtil.getParentOfType(position, StActionDecl::class.java)
            if (actionParent != null) return false

            if (PsiTreeUtil.getParentOfType(
                    position,
                    StVarDecl::class.java,
                    StVarBlock::class.java,
                    StReturnTypeClause::class.java,
                    StAliasTypeDef::class.java,
                    StTypeDeclBlock::class.java,
                    StFunctionDecl::class.java,
                    StMethodDecl::class.java,
                    StPropertyDecl::class.java,
                ) != null
            ) {
                return true
            }

            // If colon is directly after an identifier inside a VAR block or FUNCTION/METHOD/PROPERTY header
            val beforeColon = StCompletionSupport.prevSignificantLeaf(colonLeaf)
            return beforeColon?.node?.elementType == StTokenTypes.IDENTIFIER &&
                PsiTreeUtil.getParentOfType(beforeColon, StCaseBranch::class.java, StActionDecl::class.java) == null
        }
    }
}
