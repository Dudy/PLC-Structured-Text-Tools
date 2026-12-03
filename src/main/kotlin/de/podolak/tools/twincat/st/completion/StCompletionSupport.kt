package de.podolak.tools.twincat.st.completion

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcMemberSymbol
import de.podolak.tools.twincat.st.index.TcResolvedMember
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.index.TcTypeSymbol
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.index.TcVariableSymbol
import de.podolak.tools.twincat.st.index.TcVisibleScopeSymbols
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StBuiltinCallExpr
import de.podolak.tools.twincat.st.psi.StCallExpr
import de.podolak.tools.twincat.st.psi.StDerefExpr
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StExpr
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StGlobalRefExpr
import de.podolak.tools.twincat.st.psi.StIndexAccessExpr
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StParenExpr
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StSuperExpr
import de.podolak.tools.twincat.st.psi.StThisExpr
import de.podolak.tools.twincat.st.psi.StTokenSets
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import java.util.Locale
import javax.swing.Icon

/**
 * Parameter descriptor used by [StParameterInfoHandler] and [StInlayHintsProvider].
 */
data class TcCallableParameter(
    val name: String,
    val typeName: String,
    val scope: TcVarScope,
    val defaultValue: String? = null,
    val documentation: String? = null,
) {
    /** Returns `true` if this parameter can be passed positionally (`VAR_INPUT` or `VAR_IN_OUT`). */
    val isPositionalEligible: Boolean
        get() = scope == TcVarScope.VAR_INPUT || scope == TcVarScope.VAR_IN_OUT
}

/**
 * Resolved signature of a callable TwinCAT ST target (Function Block instance, Function,
 * Method, or Built-in Function / FB).
 */
data class TcCallableSignature(
    val name: String,
    val kind: TcSymbolKind,
    val returnType: String? = null,
    val parameters: List<TcCallableParameter> = emptyList(),
    val documentation: String? = null,
    val ownerName: String? = null,
) {
    /** Parameters eligible for positional argument matching in declaration order. */
    val positionalParameters: List<TcCallableParameter>
        get() = parameters.filter { it.isPositionalEligible }
}

internal data class ReceiverSegment(
    val name: String,
    val isCall: Boolean = false,
    val isIndex: Boolean = false,
    val isDeref: Boolean = false,
)

internal data class StEnclosingScope(
    val pouName: String? = null,
    val memberName: String? = null,
    val pouElement: PsiElement? = null,
    val memberElement: PsiElement? = null,
    val localVariables: List<TcVariableSymbol> = emptyList(),
    val pouVariables: List<TcVariableSymbol> = emptyList(),
    val localTypes: Map<String, TcTypeSymbol> = emptyMap(),
)

/**
 * Shared PSI and [TcSymbolService] resolution utilities for code completion, parameter info,
 * and inlay hints in TwinCAT 3.1 Structured Text.
 */
internal object StCompletionSupport {

    private val WHITESPACE_REGEX = Regex("\\s+")

    fun isInsideCommentOrString(element: PsiElement?): Boolean {
        var current: PsiElement? = element
        while (current != null && current !is PsiFile) {
            if (current is PsiComment) return true
            val tokenType = current.node?.elementType
            if (tokenType != null &&
                (StTokenSets.COMMENTS.contains(tokenType) ||
                    StTokenSets.STRINGS.contains(tokenType) ||
                    StTokenSets.PRAGMAS.contains(tokenType))
            ) {
                return true
            }
            current = current.parent
        }
        return false
    }

    fun prevSignificantLeaf(leaf: PsiElement?): PsiElement? {
        var current = if (leaf != null) PsiTreeUtil.prevLeaf(leaf) else null
        while (current != null) {
            if (!isTriviaLeaf(current)) {
                return current
            }
            current = PsiTreeUtil.prevLeaf(current)
        }
        return null
    }

    fun findSignificantLeafBeforeOffset(file: PsiFile, offset: Int): PsiElement? {
        var idx = offset - 1
        while (idx >= 0) {
            val leaf = file.findElementAt(idx)
            if (leaf != null) {
                if (!isTriviaLeaf(leaf)) {
                    return leaf
                }
                idx = leaf.textRange.startOffset - 1
            } else {
                idx--
            }
        }
        return null
    }

    private fun isTriviaLeaf(element: PsiElement): Boolean {
        if (element is PsiWhiteSpace || element is PsiComment) return true
        val type = element.node?.elementType ?: return false
        return StTokenSets.WHITE_SPACES.contains(type) || StTokenSets.COMMENTS.contains(type)
    }

    fun resolveEnclosingScope(anchor: PsiElement): StEnclosingScope {
        val file = anchor.containingFile
        var memberElement: PsiElement? = null
        var memberName: String? = null
        var pouElement: PsiElement? = null
        var pouName: String? = null

        var current: PsiElement? = anchor
        while (current != null && current !is PsiFile) {
            if (memberElement == null) {
                when (current) {
                    is StMethodDecl -> {
                        memberElement = current
                        memberName = current.name
                    }
                    is StPropertyGetDecl, is StPropertySetDecl -> {
                        memberElement = current
                        val prop = PsiTreeUtil.getParentOfType(current, StPropertyDecl::class.java)
                        memberName = prop?.name
                    }
                    is StPropertyDecl -> {
                        memberElement = current
                        memberName = current.name
                    }
                    is StActionDecl -> {
                        memberElement = current
                        memberName = current.name
                    }
                }
            }
            if (pouElement == null) {
                when (current) {
                    is StFunctionBlockDecl -> {
                        pouElement = current
                        pouName = current.name
                    }
                    is StProgramDecl -> {
                        pouElement = current
                        pouName = current.name
                    }
                    is StFunctionDecl -> {
                        pouElement = current
                        pouName = current.name
                    }
                    is StInterfaceDecl -> {
                        pouElement = current
                        pouName = current.name
                    }
                }
            }
            current = current.parent
        }

        val localVars = extractVariablesFromContainer(memberElement, memberName)
        val pouVars = extractVariablesFromContainer(pouElement, pouName)
        val localTypes = extractFileTypesFromPsi(file)

        return StEnclosingScope(
            pouName = pouName,
            memberName = memberName,
            pouElement = pouElement,
            memberElement = memberElement,
            localVariables = localVars,
            pouVariables = pouVars,
            localTypes = localTypes,
        )
    }

    fun buildVisibleScope(
        project: Project,
        scope: StEnclosingScope,
        includeBuiltins: Boolean = true,
    ): TcVisibleScopeSymbols {
        val service = TcSymbolService.getInstance(project)
        val indexedScope = service.findVisibleSymbolsInScope(
            pouName = scope.pouName,
            memberName = scope.memberName,
            includeBuiltins = includeBuiltins,
        )

        val mergedLocals = mergeVariables(scope.localVariables, indexedScope.localVariables)
        val mergedPouVars = mergeVariables(scope.pouVariables, indexedScope.pouVariables)
        val mergedTypes = mergeTypes(scope.localTypes.values, indexedScope.types)

        return indexedScope.copy(
            localVariables = mergedLocals,
            pouVariables = mergedPouVars,
            types = mergedTypes,
        )
    }

    private fun mergeVariables(
        primary: List<TcVariableSymbol>,
        secondary: List<TcVariableSymbol>,
    ): List<TcVariableSymbol> {
        if (primary.isEmpty()) return secondary
        if (secondary.isEmpty()) return primary
        val seen = HashSet<String>(primary.size * 2)
        val out = ArrayList<TcVariableSymbol>(primary.size + secondary.size)
        for (v in primary) {
            if (seen.add(v.name.lowercase(Locale.ROOT))) {
                out.add(v)
            }
        }
        for (v in secondary) {
            if (seen.add(v.name.lowercase(Locale.ROOT))) {
                out.add(v)
            }
        }
        return out
    }

    private fun mergeTypes(
        primary: Collection<TcTypeSymbol>,
        secondary: List<TcTypeSymbol>,
    ): List<TcTypeSymbol> {
        if (primary.isEmpty()) return secondary
        val seen = HashSet<String>(primary.size * 2)
        val out = ArrayList<TcTypeSymbol>(primary.size + secondary.size)
        for (t in primary) {
            if (seen.add(t.name.lowercase(Locale.ROOT))) {
                out.add(t)
            }
        }
        for (t in secondary) {
            if (seen.add(t.name.lowercase(Locale.ROOT))) {
                out.add(t)
            }
        }
        return out
    }

    fun findTypeInScopeOrService(
        typeName: String,
        project: Project,
        scope: StEnclosingScope,
    ): TcTypeSymbol? {
        val trimmed = typeName.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        scope.localTypes[lower]?.let { return it }
        return TcSymbolService.getInstance(project).findType(trimmed)
    }

    fun getMembersOfType(
        typeName: String,
        project: Project,
        scope: StEnclosingScope,
    ): List<TcResolvedMember> {
        val service = TcSymbolService.getInstance(project)
        val unwrapped = service.resolveVariableType(typeName).ifEmpty { typeName.trim() }
        if (unwrapped.isEmpty()) return emptyList()

        // Prefer local PSI type definition if present (e.g. unsaved edits in current file)
        val localType = scope.localTypes[unwrapped.lowercase(Locale.ROOT)]
        if (localType != null) {
            val result = mutableListOf<TcResolvedMember>()
            val seen = HashSet<String>()
            collectDirectTypeMembers(localType, inherited = false, seen = seen, out = result)

            // Also include inherited members from EXTENDS / IMPLEMENTS via TcSymbolService or localTypes
            val visited = hashSetOf(localType.name.lowercase(Locale.ROOT))
            val queue = ArrayDeque<String>()
            localType.extendsType?.let { queue.addLast(it) }
            localType.implementsTypes.forEach { queue.addLast(it) }
            while (queue.isNotEmpty()) {
                val baseName = queue.removeFirst()
                val baseKey = baseName.lowercase(Locale.ROOT)
                if (!visited.add(baseKey)) continue
                val localBase = scope.localTypes[baseKey]
                if (localBase != null) {
                    collectDirectTypeMembers(localBase, inherited = true, seen = seen, out = result)
                    localBase.extendsType?.let { queue.addLast(it) }
                    localBase.implementsTypes.forEach { queue.addLast(it) }
                } else {
                    for (baseMember in service.getMembersOf(baseName)) {
                        if (seen.add(baseMember.name.lowercase(Locale.ROOT))) {
                            result.add(asInherited(baseMember))
                        }
                    }
                }
            }
            return result
        }

        return service.getMembersOf(unwrapped)
    }

    private fun asInherited(member: TcResolvedMember): TcResolvedMember = when (member) {
        is TcResolvedMember.Variable -> member.copy(inherited = true)
        is TcResolvedMember.Member -> member.copy(inherited = true)
        is TcResolvedMember.EnumValue -> member.copy(inherited = true)
    }

    private fun collectDirectTypeMembers(
        type: TcTypeSymbol,
        inherited: Boolean,
        seen: MutableSet<String>,
        out: MutableList<TcResolvedMember>,
    ) {
        for (variable in type.variables) {
            if (variable.scope == TcVarScope.VAR_TEMP || variable.scope == TcVarScope.VAR_EXTERNAL) continue
            if (seen.add(variable.name.lowercase(Locale.ROOT))) {
                out.add(TcResolvedMember.Variable(variable, type.name, inherited))
            }
        }
        for (member in type.members) {
            if (seen.add(member.name.lowercase(Locale.ROOT))) {
                out.add(TcResolvedMember.Member(member, type.name, inherited))
            }
        }
        for (enumVal in type.enumValues) {
            if (seen.add(enumVal.name.lowercase(Locale.ROOT))) {
                out.add(TcResolvedMember.EnumValue(enumVal, type.name, inherited))
            }
        }
    }

    /**
     * Extracts a receiver chain backward starting immediately before [dotLeaf].
     * Returns `null` if there is no valid receiver expression before `.` (e.g., global-ref `.gVar`).
     */
    fun extractReceiverChainBeforeDot(dotLeaf: PsiElement): List<ReceiverSegment>? {
        val reversed = mutableListOf<ReceiverSegment>()
        var cursor = prevSignificantLeaf(dotLeaf)

        while (cursor != null) {
            var isDeref = false
            var isIndex = false
            var isCall = false

            while (cursor != null) {
                val t = cursor.node?.elementType
                when (t) {
                    StTokenTypes.CARET -> {
                        isDeref = true
                        cursor = prevSignificantLeaf(cursor)
                    }
                    StTokenTypes.RBRACKET -> {
                        isIndex = true
                        cursor = skipBalancedBackward(cursor, StTokenTypes.LBRACKET, StTokenTypes.RBRACKET)
                        cursor = prevSignificantLeaf(cursor)
                    }
                    StTokenTypes.RPAREN -> {
                        isCall = true
                        cursor = skipBalancedBackward(cursor, StTokenTypes.LPAREN, StTokenTypes.RPAREN)
                        cursor = prevSignificantLeaf(cursor)
                    }
                    else -> break
                }
            }

            if (cursor == null) break
            val tokenType = cursor.node?.elementType
            val segName = when (tokenType) {
                StTokenTypes.IDENTIFIER,
                StTokenTypes.KW_THIS,
                StTokenTypes.KW_SUPER,
                -> cursor.text
                else -> null
            } ?: break

            reversed.add(ReceiverSegment(segName, isCall = isCall, isIndex = isIndex, isDeref = isDeref))

            val beforeName = prevSignificantLeaf(cursor)
            if (beforeName?.node?.elementType == StTokenTypes.DOT) {
                cursor = prevSignificantLeaf(beforeName)
            } else {
                break
            }
        }

        if (reversed.isEmpty()) return null
        reversed.reverse()
        return reversed
    }

    private fun skipBalancedBackward(closeLeaf: PsiElement, openType: IElementType, closeType: IElementType): PsiElement? {
        var depth = 0
        var cur: PsiElement? = closeLeaf
        while (cur != null) {
            val t = cur.node?.elementType
            if (t == closeType) {
                depth++
            } else if (t == openType) {
                depth--
                if (depth == 0) {
                    return cur
                }
            }
            cur = PsiTreeUtil.prevLeaf(cur)
        }
        return null
    }

    /**
     * Resolves the effective TwinCAT type name for a receiver [chain] in [scope],
     * unwrapping `POINTER TO`, `REFERENCE TO`, and `ARRAY[...] OF`.
     */
    fun resolveReceiverChainType(
        chain: List<ReceiverSegment>,
        project: Project,
        scope: StEnclosingScope,
    ): String? {
        if (chain.isEmpty()) return null
        val service = TcSymbolService.getInstance(project)
        val visible = buildVisibleScope(project, scope)

        val first = chain.first()
        var currentType: String = resolveRootSegmentType(first, project, scope, visible) ?: return null
        currentType = service.resolveVariableType(currentType).ifEmpty { currentType }

        for (i in 1 until chain.size) {
            val seg = chain[i]
            val member = getMembersOfType(currentType, project, scope)
                .firstOrNull { it.name.equals(seg.name, ignoreCase = true) }
                ?: return null
            val memberType = member.typeName ?: return null
            currentType = service.resolveVariableType(memberType).ifEmpty { memberType }
        }

        return currentType
    }

    private fun resolveRootSegmentType(
        seg: ReceiverSegment,
        project: Project,
        scope: StEnclosingScope,
        visible: TcVisibleScopeSymbols,
    ): String? {
        val name = seg.name
        if (name.equals("THIS", ignoreCase = true)) {
            return scope.pouName
        }
        if (name.equals("SUPER", ignoreCase = true)) {
            val pouName = scope.pouName ?: return null
            val pouType = findTypeInScopeOrService(pouName, project, scope) ?: return null
            return pouType.extendsType
        }

        // 1. Variable in scope (local -> POU -> inherited -> unqualified global -> builtin constant)
        visible.findVariable(name)?.let { return it.typeName }

        // 2. Call or property on enclosing POU (own or inherited)
        val pouMember = visible.pouMembers.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: visible.inheritedMembers.firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (pouMember != null) {
            return pouMember.returnType
        }

        // 3. Direct type / GVL / ENUM / FUNCTION / PROGRAM name (e.g. GVL_Plant., E_MachineMode., FC_Scale())
        val typeSym = findTypeInScopeOrService(name, project, scope)
        if (typeSym != null) {
            return if (seg.isCall && (typeSym.kind == TcSymbolKind.FUNCTION || typeSym.kind == TcSymbolKind.BUILTIN_FUNCTION)) {
                typeSym.returnType
            } else {
                typeSym.name
            }
        }

        return null
    }

    /**
     * Resolves the effective type name of a PSI [StExpr] node.
     */
    fun resolveExprType(expr: StExpr, project: Project, scope: StEnclosingScope): String? {
        val service = TcSymbolService.getInstance(project)
        val raw: String? = when (expr) {
            is StParenExpr -> expr.expr?.let { resolveExprType(it, project, scope) }
            is StDerefExpr -> resolveExprType(expr.expr, project, scope)
            is StIndexAccessExpr -> expr.exprList.firstOrNull()?.let { resolveExprType(it, project, scope) }
            is StThisExpr -> scope.pouName
            is StSuperExpr -> scope.pouName?.let { findTypeInScopeOrService(it, project, scope)?.extendsType }
            is StRefExpr -> {
                val name = expr.text.trim()
                val visible = buildVisibleScope(project, scope)
                visible.findVariable(name)?.typeName
                    ?: visible.pouMembers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.returnType
                    ?: visible.inheritedMembers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.returnType
                    ?: findTypeInScopeOrService(name, project, scope)?.name
            }
            is StGlobalRefExpr -> {
                val name = expr.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return null
                val visible = buildVisibleScope(project, scope)
                visible.unqualifiedGlobals.firstOrNull { it.name.equals(name, ignoreCase = true) }?.typeName
                    ?: findTypeInScopeOrService(name, project, scope)?.name
            }
            is StMemberAccessExpr -> {
                val memberName = expr.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return null
                val receiverType = resolveExprType(expr.expr, project, scope) ?: return null
                getMembersOfType(receiverType, project, scope)
                    .firstOrNull { it.name.equals(memberName, ignoreCase = true) }
                    ?.typeName
            }
            is StCallExpr -> resolveCallSignature(expr)?.returnType
            else -> null
        }
        return raw?.let { service.resolveVariableType(it).ifEmpty { it } }
    }

    /**
     * Resolves the [TcCallableSignature] of a call expression ([StCallExpr] or [StBuiltinCallExpr]).
     */
    fun resolveCallSignature(callElement: PsiElement): TcCallableSignature? {
        val project = callElement.project
        val scope = resolveEnclosingScope(callElement)

        if (callElement is StBuiltinCallExpr) {
            val kw = callElement.node.firstChildNode?.text?.uppercase(Locale.ROOT) ?: return null
            val fn = TcBuiltinCatalog.findFunction(kw) ?: return null
            return signatureFromTypeSymbol(fn)
        }

        if (callElement !is StCallExpr) return null
        val callee = callElement.expr
        return resolveCalleeSignature(callee, project, scope)
    }

    private fun resolveCalleeSignature(
        callee: StExpr,
        project: Project,
        scope: StEnclosingScope,
    ): TcCallableSignature? {
        return when (callee) {
            is StParenExpr -> callee.expr?.let { resolveCalleeSignature(it, project, scope) }
            is StRefExpr -> {
                val name = callee.text.trim()
                resolveUnqualifiedCallee(name, project, scope)
            }
            is StGlobalRefExpr -> {
                val name = callee.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return null
                resolveUnqualifiedCallee(name, project, scope)
            }
            is StMemberAccessExpr -> {
                val memberName = callee.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return null
                val receiverType = resolveExprType(callee.expr, project, scope) ?: return null
                val resolved = getMembersOfType(receiverType, project, scope)
                    .firstOrNull { it.name.equals(memberName, ignoreCase = true) }
                    ?: return null
                when (resolved) {
                    is TcResolvedMember.Member -> signatureFromMemberSymbol(resolved.member, resolved.declaringTypeName)
                    is TcResolvedMember.Variable -> {
                        val varType = TcSymbolService.getInstance(project)
                            .resolveVariableType(resolved.typeName)
                            .ifEmpty { resolved.typeName }
                        val targetType = findTypeInScopeOrService(varType, project, scope) ?: return null
                        signatureIfCallableType(targetType)
                    }
                    is TcResolvedMember.EnumValue -> null
                }
            }
            else -> null
        }
    }

    private fun resolveUnqualifiedCallee(
        name: String,
        project: Project,
        scope: StEnclosingScope,
    ): TcCallableSignature? {
        val visible = buildVisibleScope(project, scope)

        // 1. Variable whose type is a Function Block (or builtin FB like TON) -> FB invocation
        visible.findVariable(name)?.let { variable ->
            val unwrapped = TcSymbolService.getInstance(project)
                .resolveVariableType(variable.typeName)
                .ifEmpty { variable.typeName }
            val typeSym = findTypeInScopeOrService(unwrapped, project, scope)
            if (typeSym != null) {
                signatureIfCallableType(typeSym)?.let { return it }
            }
        }

        // 2. Method / Action on enclosing POU or base POUs
        val member = visible.pouMembers.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: visible.inheritedMembers.firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (member != null && (member.kind == TcSymbolKind.METHOD || member.kind == TcSymbolKind.ACTION)) {
            return signatureFromMemberSymbol(member, member.ownerName)
        }

        // 3. Project FUNCTION / FUNCTION_BLOCK or Built-in FUNCTION / FB
        val typeSym = findTypeInScopeOrService(name, project, scope)
        if (typeSym != null) {
            return signatureIfCallableType(typeSym)
        }

        return null
    }

    private fun signatureIfCallableType(type: TcTypeSymbol): TcCallableSignature? {
        return when (type.kind) {
            TcSymbolKind.FUNCTION,
            TcSymbolKind.BUILTIN_FUNCTION,
            TcSymbolKind.FUNCTION_BLOCK,
            TcSymbolKind.BUILTIN_FB,
            -> signatureFromTypeSymbol(type)
            else -> null
        }
    }

    private fun signatureFromTypeSymbol(type: TcTypeSymbol): TcCallableSignature {
        val params = type.variables
            .filter { it.isParameter }
            .map { v ->
                TcCallableParameter(
                    name = v.name,
                    typeName = v.typeName,
                    scope = v.scope,
                    defaultValue = v.initialValue,
                    documentation = v.documentation,
                )
            }
        return TcCallableSignature(
            name = type.name,
            kind = type.kind,
            returnType = type.returnType,
            parameters = params,
            documentation = type.documentation,
        )
    }

    private fun signatureFromMemberSymbol(member: TcMemberSymbol, ownerName: String?): TcCallableSignature {
        val params = member.parameters
            .filter { it.isParameter }
            .map { v ->
                TcCallableParameter(
                    name = v.name,
                    typeName = v.typeName,
                    scope = v.scope,
                    defaultValue = v.initialValue,
                    documentation = v.documentation,
                )
            }
        return TcCallableSignature(
            name = member.name,
            kind = member.kind,
            returnType = member.returnType,
            parameters = params,
            documentation = member.documentation,
            ownerName = ownerName,
        )
    }

    // -------------------------------------------------------------------------
    // Local PSI Declaration Extraction (for unsaved / single-file contexts)
    // -------------------------------------------------------------------------

    private fun extractVariablesFromContainer(
        container: PsiElement?,
        ownerName: String?,
    ): List<TcVariableSymbol> {
        if (container == null) return emptyList()
        val result = mutableListOf<TcVariableSymbol>()
        val varBlocks = PsiTreeUtil.getChildrenOfTypeAsList(container, StVarBlock::class.java)
        for (block in varBlocks) {
            val scope = resolveVarBlockScope(block)
            val isConst = scope == TcVarScope.VAR_CONSTANT ||
                block.varBlockHeader.varQualifierList.any {
                    it.node.findChildByType(StTokenTypes.KW_CONSTANT) != null
                }
            for (varDecl in block.varDeclList) {
                val typeName = varDecl.typeRef?.text?.let { normalizeSpaces(it) }.orEmpty()
                if (typeName.isEmpty()) continue
                val initVal = varDecl.varInitializerClause?.initializer?.text?.let { normalizeSpaces(it) }
                for (nameDecl in varDecl.varNameDeclList) {
                    val varName = nameDecl.name ?: continue
                    result.add(
                        TcVariableSymbol(
                            name = varName,
                            typeName = typeName,
                            scope = scope,
                            initialValue = initVal,
                            isConstant = isConst,
                            ownerName = ownerName,
                        ),
                    )
                }
            }
        }
        return result
    }

    private fun extractFileTypesFromPsi(file: PsiFile?): Map<String, TcTypeSymbol> {
        if (file !is StFile) return emptyMap()
        val map = LinkedHashMap<String, TcTypeSymbol>()
        val filePath = file.virtualFile?.path ?: ""

        for (child in file.children) {
            when (child) {
                is StFunctionBlockDecl -> {
                    val name = child.name ?: continue
                    val vars = extractVariablesFromContainer(child, name)
                    val members = extractPouMembers(child, name)
                    val extendsType = child.extendsClause?.qualifiedName?.text
                    val implementsTypes = child.implementsClause?.qualifiedNameList?.map { it.text }.orEmpty()
                    map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                        name = name,
                        kind = TcSymbolKind.FUNCTION_BLOCK,
                        filePath = filePath,
                        extendsType = extendsType,
                        implementsTypes = implementsTypes,
                        variables = vars,
                        members = members,
                    )
                }
                is StProgramDecl -> {
                    val name = child.name ?: continue
                    val vars = extractVariablesFromContainer(child, name)
                    val members = extractPouMembers(child, name)
                    map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                        name = name,
                        kind = TcSymbolKind.PROGRAM,
                        filePath = filePath,
                        variables = vars,
                        members = members,
                    )
                }
                is StFunctionDecl -> {
                    val name = child.name ?: continue
                    val vars = extractVariablesFromContainer(child, name)
                    val returnType = child.returnTypeClause?.typeRef?.text?.let { normalizeSpaces(it) }
                    map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                        name = name,
                        kind = TcSymbolKind.FUNCTION,
                        filePath = filePath,
                        returnType = returnType,
                        variables = vars,
                    )
                }
                is StInterfaceDecl -> {
                    val name = child.name ?: continue
                    val members = extractPouMembers(child, name)
                    val extendsList = child.interfaceExtendsClause?.qualifiedNameList?.map { it.text }.orEmpty()
                    map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                        name = name,
                        kind = TcSymbolKind.INTERFACE,
                        filePath = filePath,
                        extendsType = extendsList.firstOrNull(),
                        implementsTypes = extendsList.drop(1),
                        members = members,
                    )
                }
            }
        }

        for (typeBlock in PsiTreeUtil.getChildrenOfTypeAsList(file, de.podolak.tools.twincat.st.psi.StTypeDeclBlock::class.java)) {
            for (typeDef in typeBlock.typeDefinitionList) {
                when (typeDef) {
                    is StStructTypeDef -> {
                        val name = typeDef.name ?: continue
                        val fields = extractFieldsFromVarDecls(typeDef.varDeclList, name)
                        map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                            name = name,
                            kind = TcSymbolKind.STRUCT,
                            filePath = filePath,
                            extendsType = typeDef.extendsClause?.qualifiedName?.text,
                            variables = fields,
                        )
                    }
                    is StUnionTypeDef -> {
                        val name = typeDef.name ?: continue
                        val fields = extractFieldsFromVarDecls(typeDef.varDeclList, name)
                        map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                            name = name,
                            kind = TcSymbolKind.UNION,
                            filePath = filePath,
                            variables = fields,
                        )
                    }
                    is StEnumTypeDef -> {
                        val name = typeDef.name ?: continue
                        val enumVals = typeDef.enumValueList.mapNotNull { ev ->
                            val evName = ev.name ?: return@mapNotNull null
                            de.podolak.tools.twincat.st.index.TcEnumValueSymbol(
                                name = evName,
                                ownerEnumName = name,
                                explicitValue = ev.expr?.text?.let { normalizeSpaces(it) },
                            )
                        }
                        map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                            name = name,
                            kind = TcSymbolKind.ENUM,
                            filePath = filePath,
                            qualifiedOnly = hasQualifiedOnlyPragma(typeDef.pragmaList),
                            enumValues = enumVals,
                        )
                    }
                    is StAliasTypeDef -> {
                        val name = typeDef.name ?: continue
                        val target = typeDef.typeRef?.text?.let { normalizeSpaces(it) }
                        map[name.lowercase(Locale.ROOT)] = TcTypeSymbol(
                            name = name,
                            kind = TcSymbolKind.ALIAS,
                            filePath = filePath,
                            aliasTarget = target,
                        )
                    }
                }
            }
        }

        return map
    }

    private fun extractFieldsFromVarDecls(varDecls: List<StVarDecl>, ownerName: String): List<TcVariableSymbol> {
        val out = mutableListOf<TcVariableSymbol>()
        for (decl in varDecls) {
            val typeName = decl.typeRef?.text?.let { normalizeSpaces(it) }.orEmpty()
            if (typeName.isEmpty()) continue
            for (nameDecl in decl.varNameDeclList) {
                val fieldName = nameDecl.name ?: continue
                out.add(
                    TcVariableSymbol(
                        name = fieldName,
                        typeName = typeName,
                        scope = TcVarScope.FIELD,
                        ownerName = ownerName,
                    ),
                )
            }
        }
        return out
    }

    private fun extractPouMembers(container: PsiElement, ownerName: String): List<TcMemberSymbol> {
        val out = mutableListOf<TcMemberSymbol>()
        for (child in container.children) {
            when (child) {
                is StMethodDecl -> {
                    val name = child.name ?: continue
                    val allVars = extractVariablesFromContainer(child, name)
                    out.add(
                        TcMemberSymbol(
                            name = name,
                            kind = TcSymbolKind.METHOD,
                            ownerName = ownerName,
                            returnType = child.returnTypeClause?.typeRef?.text?.let { normalizeSpaces(it) },
                            parameters = allVars.filter { it.isParameter },
                            localVars = allVars.filter { !it.isParameter },
                        ),
                    )
                }
                is StPropertyDecl -> {
                    val name = child.name ?: continue
                    out.add(
                        TcMemberSymbol(
                            name = name,
                            kind = TcSymbolKind.PROPERTY,
                            ownerName = ownerName,
                            returnType = child.returnTypeClause?.typeRef?.text?.let { normalizeSpaces(it) },
                            hasGetter = child.propertyGetDeclList.isNotEmpty(),
                            hasSetter = child.propertySetDeclList.isNotEmpty(),
                        ),
                    )
                }
                is StActionDecl -> {
                    val name = child.name ?: continue
                    out.add(
                        TcMemberSymbol(
                            name = name,
                            kind = TcSymbolKind.ACTION,
                            ownerName = ownerName,
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun hasQualifiedOnlyPragma(pragmas: List<de.podolak.tools.twincat.st.psi.StPragma>): Boolean =
        pragmas.any { it.text.contains("qualified_only", ignoreCase = true) }

    private fun resolveVarBlockScope(block: StVarBlock): TcVarScope {
        val kw = block.varBlockHeader.node.firstChildNode?.elementType
        return when (kw) {
            StTokenTypes.KW_VAR_INPUT -> TcVarScope.VAR_INPUT
            StTokenTypes.KW_VAR_OUTPUT -> TcVarScope.VAR_OUTPUT
            StTokenTypes.KW_VAR_IN_OUT -> TcVarScope.VAR_IN_OUT
            StTokenTypes.KW_VAR_TEMP -> TcVarScope.VAR_TEMP
            StTokenTypes.KW_VAR_STAT -> TcVarScope.VAR_STAT
            StTokenTypes.KW_VAR_INST -> TcVarScope.VAR_INST
            StTokenTypes.KW_VAR_GLOBAL -> TcVarScope.VAR_GLOBAL
            StTokenTypes.KW_VAR_EXTERNAL -> TcVarScope.VAR_EXTERNAL
            StTokenTypes.KW_VAR_CONSTANT -> TcVarScope.VAR_CONSTANT
            else -> TcVarScope.VAR
        }
    }

    fun normalizeSpaces(text: String): String =
        text.trim().replace(WHITESPACE_REGEX, " ")

    // -------------------------------------------------------------------------
    // Icons
    // -------------------------------------------------------------------------

    fun iconForSymbolKind(kind: TcSymbolKind): Icon = when (kind) {
        TcSymbolKind.PROGRAM -> TcIcons.TC_PRG
        TcSymbolKind.FUNCTION_BLOCK, TcSymbolKind.BUILTIN_FB -> TcIcons.TC_FB
        TcSymbolKind.FUNCTION, TcSymbolKind.BUILTIN_FUNCTION -> TcIcons.TC_FUN
        TcSymbolKind.INTERFACE -> TcIcons.TC_POU
        TcSymbolKind.STRUCT, TcSymbolKind.UNION, TcSymbolKind.ENUM, TcSymbolKind.ALIAS -> TcIcons.TC_DUT
        TcSymbolKind.GVL -> TcIcons.TC_GVL
        TcSymbolKind.BUILTIN_TYPE -> AllIcons.Nodes.Type
        TcSymbolKind.METHOD -> AllIcons.Nodes.Method
        TcSymbolKind.PROPERTY -> AllIcons.Nodes.Property
        TcSymbolKind.ACTION -> AllIcons.Nodes.MethodReference
        TcSymbolKind.FIELD -> AllIcons.Nodes.Field
        TcSymbolKind.PARAMETER -> AllIcons.Nodes.Parameter
        TcSymbolKind.VARIABLE -> AllIcons.Nodes.Variable
        TcSymbolKind.ENUM_VALUE -> AllIcons.Nodes.Constant
    }

    fun iconForVariable(variable: TcVariableSymbol): Icon = when {
        variable.isConstant -> AllIcons.Nodes.Constant
        variable.scope == TcVarScope.FIELD -> AllIcons.Nodes.Field
        variable.isParameter -> AllIcons.Nodes.Parameter
        else -> AllIcons.Nodes.Variable
    }

    fun iconForResolvedMember(member: TcResolvedMember): Icon = when (member) {
        is TcResolvedMember.Variable -> iconForVariable(member.variable)
        is TcResolvedMember.Member -> iconForSymbolKind(member.kind)
        is TcResolvedMember.EnumValue -> AllIcons.Nodes.Constant
    }
}
