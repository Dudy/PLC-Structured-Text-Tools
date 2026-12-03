package de.podolak.tools.twincat.st.inspections

import com.intellij.codeInspection.LocalQuickFixAndIntentionActionOnPsiElement
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.editor.TcVirtualStFile
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcFileSymbols
import de.podolak.tools.twincat.st.index.TcMemberSymbol
import de.podolak.tools.twincat.st.index.TcResolvedMember
import de.podolak.tools.twincat.st.index.TcSymbolIndex
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.index.TcTypeSymbol
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.index.TcVariableSymbol
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAssignmentOrCallStmt
import de.podolak.tools.twincat.st.psi.StBuiltinCallExpr
import de.podolak.tools.twincat.st.psi.StCallExpr
import de.podolak.tools.twincat.st.psi.StElementFactory
import de.podolak.tools.twincat.st.psi.StEnumAccessExpr
import de.podolak.tools.twincat.st.psi.StExtendsClause
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StForStmt
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StImplementsClause
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StInterfaceExtendsClause
import de.podolak.tools.twincat.st.psi.StLiteralExpr
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedType
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StQualifiedName
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StUnaryExpr
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import java.util.Locale

/**
 * Semantic [Annotator] for Beckhoff TwinCAT 3.1 Structured Text.
 *
 * Provides:
 * - Missing `{attribute 'qualified_only'}` GVL prefix diagnostics (`HighlightSeverity.ERROR`) with
 *   [QualifyWithGvlQuickFix].
 * - Unknown variable and unknown type reference diagnostics (`HighlightSeverity.WARNING`) with
 *   [DeclareVariableQuickFix] for variables inside a POU, method, property accessor, or action.
 * - Subtle semantic highlighting (`HighlightSeverity.INFORMATION`) for resolved type references,
 *   GVL prefixes, and function block / method / function identifiers.
 *
 * Implements [DumbAware]; project-wide index lookups are skipped gracefully while dumb.
 */
class StSemanticAnnotator : Annotator, DumbAware {

    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val file = holder.currentAnnotationSession.file as? StFile ?: return
        val context = getOrCreateContext(file, holder)

        when (element) {
            is StNamedType -> annotateNamedType(element, context, holder)
            is StQualifiedName -> annotateClauseQualifiedName(element, context, holder)
            is StRefExpr -> annotateRefExpr(element, context, holder)
            is StMemberAccessExpr -> annotateMemberAccess(element, context, holder)
            is StForStmt -> annotateForLoopVariable(element, context, holder)
        }
    }

    private fun annotateNamedType(
        namedType: StNamedType,
        context: FileScopeContext,
        holder: AnnotationHolder,
    ) {
        val qualifiedName = namedType.qualifiedName
        val typeName = qualifiedName.text.trim()
        if (typeName.isEmpty()) return

        val resolved = context.resolveType(typeName)
        if (resolved != null || isKnownGenericOrSystemType(typeName)) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(qualifiedName)
                .textAttributes(TYPE_REFERENCE_ATTRIBUTES)
                .create()
            return
        }

        if (context.isDumb) return
        if (!context.shouldCheckSemanticSymbols(namedType)) return

        holder.newAnnotation(HighlightSeverity.WARNING, "Unknown type '$typeName'")
            .range(qualifiedName)
            .create()
    }

    private fun annotateClauseQualifiedName(
        qualifiedName: StQualifiedName,
        context: FileScopeContext,
        holder: AnnotationHolder,
    ) {
        val parent = qualifiedName.parent
        if (parent !is StExtendsClause &&
            parent !is StImplementsClause &&
            parent !is StInterfaceExtendsClause
        ) {
            return
        }

        val typeName = qualifiedName.text.trim()
        if (typeName.isEmpty()) return

        if (context.resolveType(typeName) != null) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(qualifiedName)
                .textAttributes(TYPE_REFERENCE_ATTRIBUTES)
                .create()
        }
    }

    private fun annotateRefExpr(
        refExpr: StRefExpr,
        context: FileScopeContext,
        holder: AnnotationHolder,
    ) {
        if (PsiTreeUtil.getParentOfType(refExpr, PsiErrorElement::class.java) != null) return
        val name = refExpr.text.trim()
        if (name.isEmpty()) return

        val parent = refExpr.parent

        // 1. Receiver of `MemberAccess` (e.g. `GVL_Plant.x`, `E_Mode.Idle`, `fbConveyor.bRunning`)
        if (parent is StMemberAccessExpr && parent.expr === refExpr) {
            val gvl = context.findGvl(name)
            if (gvl != null) {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(refExpr)
                    .textAttributes(GVL_PREFIX_ATTRIBUTES)
                    .create()
                return
            }
            val typeSym = context.resolveType(name)
            if (typeSym != null) {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(refExpr)
                    .textAttributes(TYPE_REFERENCE_ATTRIBUTES)
                    .create()
                return
            }
            if (isKnownLibraryNamespace(name)) {
                return
            }
        }

        // 2. Receiver of `EnumAccess` (e.g. `E_Mode#Idle`)
        if (parent is StEnumAccessExpr && parent.expr === refExpr) {
            if (context.resolveType(name) != null) {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(refExpr)
                    .textAttributes(TYPE_REFERENCE_ATTRIBUTES)
                    .create()
                return
            }
        }

        // 3. Argument of `SIZEOF(TypeName)`
        if (parent is StBuiltinCallExpr && context.resolveType(name) != null) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(refExpr)
                .textAttributes(TYPE_REFERENCE_ATTRIBUTES)
                .create()
            return
        }

        // 4. Resolve variable / member / function / unqualified global / unqualified enum / builtin
        val scope = context.scopeFor(refExpr)
        val resolution = context.resolveIdentifierInScope(name, scope)
        if (resolution != null) {
            applyResolvedSemanticHighlight(refExpr, resolution, context, holder)
            return
        }

        if (context.isDumb) return

        // 5. Missing `GVL.` qualification check (always checked when symbol index knows a qualified_only GVL)
        val qualifiedOnlyOwner = context.findQualifiedOnlyGlobalOwner(name)
        if (qualifiedOnlyOwner != null) {
            holder.newAnnotation(
                HighlightSeverity.ERROR,
                "Variable '$name' is declared in '{attribute 'qualified_only'}' GVL '${qualifiedOnlyOwner.name}' and must be qualified as '${qualifiedOnlyOwner.name}.$name'",
            )
                .range(refExpr)
                .withFix(QualifyWithGvlQuickFix(qualifiedOnlyOwner.name, name, refExpr))
                .create()
            return
        }

        // 6. Unknown variable reference
        if (!context.shouldCheckUnknownVariables(refExpr, scope)) return

        val inferredType = inferVariableType(refExpr)
        val builder = holder.newAnnotation(HighlightSeverity.WARNING, "Unknown variable '$name'")
            .range(refExpr)
        if (findEnclosingVarContainer(refExpr) != null) {
            builder.withFix(DeclareVariableQuickFix(name, inferredType, refExpr))
        }
        builder.create()
    }

    private fun annotateMemberAccess(
        memberAccess: StMemberAccessExpr,
        context: FileScopeContext,
        holder: AnnotationHolder,
    ) {
        val memberIdent = memberAccess.node.findChildByType(StTokenTypes.IDENTIFIER)?.psi ?: return
        val memberName = memberIdent.text.trim()
        if (memberName.isEmpty()) return

        val receiver = memberAccess.expr
        val receiverTypeName = context.resolveExprTypeName(receiver) ?: return
        val resolvedMember = context.resolveMember(receiverTypeName, memberName)
        if (resolvedMember is TcResolvedMember.Member) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(memberIdent)
                .textAttributes(FB_OR_METHOD_ATTRIBUTES)
                .create()
        }
    }

    private fun annotateForLoopVariable(
        forStmt: StForStmt,
        context: FileScopeContext,
        holder: AnnotationHolder,
    ) {
        val loopIdent = forStmt.node.findChildByType(StTokenTypes.IDENTIFIER)?.psi ?: return
        val name = loopIdent.text.trim()
        if (name.isEmpty()) return

        val scope = context.scopeFor(forStmt)
        if (context.resolveIdentifierInScope(name, scope) != null) return
        if (context.isDumb) return

        val qualifiedOnlyOwner = context.findQualifiedOnlyGlobalOwner(name)
        if (qualifiedOnlyOwner != null) {
            holder.newAnnotation(
                HighlightSeverity.ERROR,
                "Variable '$name' is declared in '{attribute 'qualified_only'}' GVL '${qualifiedOnlyOwner.name}' and must be qualified as '${qualifiedOnlyOwner.name}.$name'",
            )
                .range(loopIdent)
                .withFix(QualifyWithGvlQuickFix(qualifiedOnlyOwner.name, name, loopIdent))
                .create()
            return
        }

        if (!context.shouldCheckUnknownVariables(forStmt, scope)) return

        val builder = holder.newAnnotation(HighlightSeverity.WARNING, "Unknown variable '$name'")
            .range(loopIdent)
        if (findEnclosingVarContainer(forStmt) != null) {
            builder.withFix(DeclareVariableQuickFix(name, "INT", loopIdent))
        }
        builder.create()
    }

    private fun applyResolvedSemanticHighlight(
        refExpr: StRefExpr,
        resolution: ResolvedIdentifier,
        context: FileScopeContext,
        holder: AnnotationHolder,
    ) {
        val isCallTarget = refExpr.parent is StCallExpr && (refExpr.parent as StCallExpr).expr === refExpr
        when (resolution) {
            is ResolvedIdentifier.Member -> {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(refExpr)
                    .textAttributes(FB_OR_METHOD_ATTRIBUTES)
                    .create()
            }

            is ResolvedIdentifier.TypeCallable -> {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(refExpr)
                    .textAttributes(FB_OR_METHOD_ATTRIBUTES)
                    .create()
            }

            is ResolvedIdentifier.Variable -> {
                val typeKind = context.resolveType(resolution.variable.typeName)?.kind
                if (isCallTarget || typeKind == TcSymbolKind.FUNCTION_BLOCK || typeKind == TcSymbolKind.BUILTIN_FB) {
                    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                        .range(refExpr)
                        .textAttributes(FB_OR_METHOD_ATTRIBUTES)
                        .create()
                }
            }

            is ResolvedIdentifier.EnumVal -> Unit
        }
    }

    private fun getOrCreateContext(file: StFile, holder: AnnotationHolder): FileScopeContext {
        val session = holder.currentAnnotationSession
        session.getUserData(SESSION_CONTEXT_KEY)?.let { return it }
        val created = FileScopeContext(file)
        session.putUserData(SESSION_CONTEXT_KEY, created)
        return created
    }

    companion object {
        @JvmField
        val TYPE_REFERENCE_ATTRIBUTES: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_TYPE_REFERENCE",
            DefaultLanguageHighlighterColors.CLASS_REFERENCE,
        )

        @JvmField
        val GVL_PREFIX_ATTRIBUTES: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_GVL_PREFIX",
            DefaultLanguageHighlighterColors.GLOBAL_VARIABLE,
        )

        @JvmField
        val FB_OR_METHOD_ATTRIBUTES: TextAttributesKey = createTextAttributesKey(
            "TWINCAT_ST_FB_OR_METHOD",
            DefaultLanguageHighlighterColors.FUNCTION_CALL,
        )

        private val SESSION_CONTEXT_KEY: Key<FileScopeContext> =
            Key.create("de.twincat.st.inspections.semanticAnnotatorContext")

        private val KNOWN_GENERIC_AND_SYSTEM_TYPES: Set<String> = setOf(
            "ANY", "ANY_DERIVED", "ANY_ELEMENTARY", "ANY_MAGNITUDE", "ANY_NUM",
            "ANY_REAL", "ANY_INT", "ANY_BIT", "ANY_STRING", "ANY_DATE",
            "__UXINT", "__XINT", "__XWORD", "GUID", "HRESULT", "ITCUNKNOWN",
        )

        private val KNOWN_LIBRARY_NAMESPACES: Set<String> = setOf(
            "TC2_STANDARD", "TC2_SYSTEM", "TC2_UTILITIES", "TC3_MODULE", "TC3_EVENTLOGGER",
        )

        private fun isKnownGenericOrSystemType(typeName: String): Boolean {
            val simple = typeName.substringAfterLast('.').uppercase(Locale.ROOT)
            return simple in KNOWN_GENERIC_AND_SYSTEM_TYPES
        }

        private fun isKnownLibraryNamespace(name: String): Boolean =
            name.uppercase(Locale.ROOT) in KNOWN_LIBRARY_NAMESPACES

        /** Finds the innermost declaration container that can legally hold a `VAR ... END_VAR` block. */
        internal fun findEnclosingVarContainer(element: PsiElement): PsiElement? {
            var current: PsiElement? = element
            while (current != null && current !is PsiFile) {
                when (current) {
                    is StMethodDecl,
                    is StPropertyGetDecl,
                    is StPropertySetDecl,
                    is StFunctionDecl,
                    is StFunctionBlockDecl,
                    is StProgramDecl,
                    -> return current

                    // ACTION shares its parent POU's VAR blocks
                    is StActionDecl -> {
                        return PsiTreeUtil.getParentOfType(
                            current,
                            StFunctionBlockDecl::class.java,
                            StProgramDecl::class.java,
                        )
                    }
                }
                current = current.parent
            }
            return null
        }

        private fun inferVariableType(refExpr: StRefExpr): String {
            val parent = refExpr.parent
            // Boolean conditions & logical unary/binary contexts
            if (parent is StUnaryExpr && parent.node.findChildByType(StTokenTypes.KW_NOT) != null) {
                return "BOOL"
            }
            // Assignment target: `unknownVar := rhs;`
            val assignStmt = PsiTreeUtil.getParentOfType(refExpr, StAssignmentOrCallStmt::class.java)
            if (assignStmt != null && PsiTreeUtil.isAncestor(assignStmt.expr, refExpr, false) &&
                assignStmt.expr === refExpr &&
                assignStmt.assignmentTailList.isNotEmpty()
            ) {
                val rhs = assignStmt.assignmentTailList.firstOrNull()?.expr
                inferLiteralType(rhs)?.let { return it }
            }
            return "BOOL"
        }

        private fun inferLiteralType(expr: PsiElement?): String? {
            if (expr is StUnaryExpr) {
                val inner = expr.expr
                if (inner is StLiteralExpr) {
                    return inferLiteralType(inner)
                }
            }
            if (expr !is StLiteralExpr) return null
            val node = expr.node
            return when {
                node.findChildByType(StTokenTypes.KW_TRUE) != null ||
                    node.findChildByType(StTokenTypes.KW_FALSE) != null -> "BOOL"
                node.findChildByType(StTokenTypes.INT_LITERAL) != null -> "INT"
                node.findChildByType(StTokenTypes.REAL_LITERAL) != null -> "LREAL"
                node.findChildByType(StTokenTypes.TIME_LITERAL) != null -> "TIME"
                node.findChildByType(StTokenTypes.STRING_LITERAL) != null -> "STRING"
                node.findChildByType(StTokenTypes.WSTRING_LITERAL) != null -> "WSTRING"
                else -> null
            }
        }
    }
}

private sealed interface ResolvedIdentifier {
    data class Variable(val variable: TcVariableSymbol) : ResolvedIdentifier
    data class Member(val member: TcMemberSymbol) : ResolvedIdentifier
    data class TypeCallable(val type: TcTypeSymbol) : ResolvedIdentifier
    data class EnumVal(val enumValue: TcEnumValueSymbolWrapper) : ResolvedIdentifier
}

private data class TcEnumValueSymbolWrapper(val name: String)

private data class EnclosingScope(
    val pouDecl: PsiElement?,
    val pouName: String?,
    val methodName: String?,
    val propertyName: String?,
    val localVariables: Map<String, TcVariableSymbol>,
    val returnVariable: TcVariableSymbol?,
    val pouVariables: Map<String, TcVariableSymbol>,
    val pouMembers: Map<String, TcMemberSymbol>,
    val inheritedVariables: Map<String, TcVariableSymbol>,
    val inheritedMembers: Map<String, TcMemberSymbol>,
    val hasUnresolvedBaseType: Boolean,
)

private class FileScopeContext(private val file: StFile) {
    val project: Project = file.project
    val isDumb: Boolean = DumbService.isDumb(project)
    private val symbolService: TcSymbolService? = if (isDumb) null else TcSymbolService.getInstance(project)

    private val filePath: String = TcVirtualStFile.resolveBackingPath(file)
        ?: file.virtualFile?.path
        ?: file.name

    private val localFileSymbols: TcFileSymbols = TcSymbolIndex.indexStText(
        stText = file.text,
        filePath = filePath,
        fileKind = TcVirtualStFile.getFileKind(file.virtualFile),
        objectNameHint = null,
        qualifiedOnlyHint = false,
    )

    private val localTypesByLower: Map<String, TcTypeSymbol> = buildMap {
        for (type in localFileSymbols.types) {
            putIfAbsent(type.name.lowercase(Locale.ROOT), type)
        }
    }

    private val localGvlsByLower: Map<String, TcTypeSymbol> = buildMap {
        for (type in localFileSymbols.types) {
            if (type.kind == TcSymbolKind.GVL) {
                putIfAbsent(type.name.lowercase(Locale.ROOT), type)
            }
        }
    }

    private val localUnqualifiedGlobalsByLower: Map<String, TcVariableSymbol> = buildMap {
        val qualifiedOnlyGvlVars = localFileSymbols.types
            .filter { it.kind == TcSymbolKind.GVL && it.qualifiedOnly }
            .flatMapTo(HashSet()) { gvl -> gvl.variables.map { it.name.lowercase(Locale.ROOT) } }
        for (v in localFileSymbols.globalVariables) {
            val lower = v.name.lowercase(Locale.ROOT)
            if (lower !in qualifiedOnlyGvlVars) {
                putIfAbsent(lower, v)
            }
        }
    }

    private val localUnqualifiedEnumValuesByLower: Set<String> = buildSet {
        for (type in localFileSymbols.types) {
            if (type.kind == TcSymbolKind.ENUM && !type.qualifiedOnly) {
                for (enumVal in type.enumValues) {
                    add(enumVal.name.lowercase(Locale.ROOT))
                }
            }
        }
    }

    private val hasExternalProjectSymbols: Boolean = run {
        val service = symbolService ?: return@run false
        val normalizedCurrent = normalizeKey(filePath)
        service.getAllFileSymbols().any { normalizeKey(it.filePath) != normalizedCurrent }
    }

    private val scopeCache = HashMap<PsiElement, EnclosingScope>()

    fun shouldCheckSemanticSymbols(element: PsiElement): Boolean =
        hasExternalProjectSymbols || StSemanticAnnotator.findEnclosingVarContainer(element) != null ||
            PsiTreeUtil.getParentOfType(element, StProgramDecl::class.java, StFunctionBlockDecl::class.java, StFunctionDecl::class.java) != null

    fun shouldCheckUnknownVariables(element: PsiElement, scope: EnclosingScope): Boolean {
        if (scope.hasUnresolvedBaseType) return false
        if (scope.pouDecl != null) return true
        if (hasExternalProjectSymbols) {
            return StSemanticAnnotator.findEnclosingVarContainer(element) != null
        }
        return false
    }

    fun resolveType(rawName: String): TcTypeSymbol? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        localTypesByLower[lower]?.let { return it }
        if ('.' in trimmed) {
            val simpleLower = trimmed.substringAfterLast('.').lowercase(Locale.ROOT)
            localTypesByLower[simpleLower]?.let { return it }
        }
        symbolService?.findType(trimmed)?.let { return it }
        return TcBuiltinCatalog.findType(trimmed)
    }

    fun findGvl(name: String): TcTypeSymbol? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        localGvlsByLower[lower]?.let { return it }
        return symbolService?.findGvl(name)
    }

    fun findQualifiedOnlyGlobalOwner(name: String): TcTypeSymbol? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        for (type in localFileSymbols.types) {
            if (type.kind == TcSymbolKind.GVL && type.qualifiedOnly) {
                if (type.variables.any { it.name.lowercase(Locale.ROOT) == lower }) {
                    return type
                }
            }
        }
        return symbolService?.findQualifiedOnlyGlobalOwner(name)
    }

    fun resolveMember(ownerTypeName: String, memberName: String): TcResolvedMember? {
        val service = symbolService
        if (service != null) {
            service.resolveMember(ownerTypeName, memberName)?.let { return it }
        }
        val localOwner = localTypesByLower[ownerTypeName.trim().lowercase(Locale.ROOT)]
        if (localOwner != null) {
            val targetLower = memberName.trim().lowercase(Locale.ROOT)
            localOwner.variables.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }?.let {
                return TcResolvedMember.Variable(it, localOwner.name, inherited = false)
            }
            localOwner.members.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }?.let {
                return TcResolvedMember.Member(it, localOwner.name, inherited = false)
            }
            localOwner.enumValues.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }?.let {
                return TcResolvedMember.EnumValue(it, localOwner.name, inherited = false)
            }
        }
        return TcBuiltinCatalog.findMember(ownerTypeName, memberName)
    }

    fun resolveExprTypeName(expr: PsiElement): String? {
        return when (expr) {
            is StRefExpr -> {
                val name = expr.text.trim()
                val scope = scopeFor(expr)
                when (val resolved = resolveIdentifierInScope(name, scope)) {
                    is ResolvedIdentifier.Variable -> resolved.variable.typeName
                    is ResolvedIdentifier.Member -> resolved.member.returnType
                    is ResolvedIdentifier.TypeCallable -> resolved.type.name
                    else -> resolveType(name)?.name
                }
            }

            is StMemberAccessExpr -> {
                val receiverType = resolveExprTypeName(expr.expr) ?: return null
                val memberName = expr.node.findChildByType(StTokenTypes.IDENTIFIER)?.text ?: return null
                resolveMember(receiverType, memberName)?.typeName
            }

            is StCallExpr -> resolveExprTypeName(expr.expr)

            else -> null
        }
    }

    fun scopeFor(element: PsiElement): EnclosingScope {
        val keyElement = PsiTreeUtil.getParentOfType(
            element,
            StMethodDecl::class.java,
            StPropertyGetDecl::class.java,
            StPropertySetDecl::class.java,
            StActionDecl::class.java,
            StFunctionDecl::class.java,
            StFunctionBlockDecl::class.java,
            StProgramDecl::class.java,
        ) ?: file

        return scopeCache.getOrPut(keyElement) { buildScope(keyElement) }
    }

    fun resolveIdentifierInScope(name: String, scope: EnclosingScope): ResolvedIdentifier? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null

        scope.localVariables[lower]?.let { return ResolvedIdentifier.Variable(it) }
        if (scope.returnVariable != null && scope.returnVariable.name.lowercase(Locale.ROOT) == lower) {
            return ResolvedIdentifier.Variable(scope.returnVariable)
        }
        scope.pouVariables[lower]?.let { return ResolvedIdentifier.Variable(it) }
        scope.pouMembers[lower]?.let { return ResolvedIdentifier.Member(it) }
        scope.inheritedVariables[lower]?.let { return ResolvedIdentifier.Variable(it) }
        scope.inheritedMembers[lower]?.let { return ResolvedIdentifier.Member(it) }

        localUnqualifiedGlobalsByLower[lower]?.let { return ResolvedIdentifier.Variable(it) }
        symbolService?.findUnqualifiedGlobalVariable(name)?.let { return ResolvedIdentifier.Variable(it) }
            ?: TcBuiltinCatalog.findConstant(name)?.let { return ResolvedIdentifier.Variable(it) }

        if (lower in localUnqualifiedEnumValuesByLower) {
            return ResolvedIdentifier.EnumVal(TcEnumValueSymbolWrapper(name))
        }
        symbolService?.findUnqualifiedEnumValue(name)?.let {
            return ResolvedIdentifier.EnumVal(TcEnumValueSymbolWrapper(it.name))
        }

        val callable = resolveType(name)
        if (callable != null && (
                callable.kind == TcSymbolKind.FUNCTION ||
                    callable.kind == TcSymbolKind.PROGRAM ||
                    callable.kind == TcSymbolKind.BUILTIN_FUNCTION
                )
        ) {
            return ResolvedIdentifier.TypeCallable(callable)
        }

        return null
    }

    private fun buildScope(anchor: PsiElement): EnclosingScope {
        val methodDecl = anchor as? StMethodDecl
        val propGetDecl = anchor as? StPropertyGetDecl
        val propSetDecl = anchor as? StPropertySetDecl
        val actionDecl = anchor as? StActionDecl
        val propDecl = if (propGetDecl != null || propSetDecl != null) {
            PsiTreeUtil.getParentOfType(anchor, StPropertyDecl::class.java)
        } else {
            null
        }

        val pouDecl = when (anchor) {
            is StProgramDecl, is StFunctionBlockDecl, is StFunctionDecl -> anchor
            is StMethodDecl, is StPropertyGetDecl, is StPropertySetDecl, is StActionDecl ->
                PsiTreeUtil.getParentOfType(
                    anchor,
                    StFunctionBlockDecl::class.java,
                    StProgramDecl::class.java,
                    StInterfaceDecl::class.java,
                )
            else -> null
        }

        val pouName = when (pouDecl) {
            is StProgramDecl -> pouDecl.name
            is StFunctionBlockDecl -> pouDecl.name
            is StFunctionDecl -> pouDecl.name
            is StInterfaceDecl -> pouDecl.name
            else -> null
        }
        val pouSymbol = pouName?.let { localTypesByLower[it.lowercase(Locale.ROOT)] }

        val localVars = LinkedHashMap<String, TcVariableSymbol>()
        if (methodDecl != null) {
            collectPsiVarBlocks(methodDecl.varBlockList, methodDecl.name, localVars)
        } else if (propGetDecl != null) {
            collectPsiVarBlocks(propGetDecl.varBlockList, propDecl?.name, localVars)
        } else if (propSetDecl != null) {
            collectPsiVarBlocks(propSetDecl.varBlockList, propDecl?.name, localVars)
        }

        val returnVar = when {
            methodDecl != null && methodDecl.returnTypeClause != null && !methodDecl.name.isNullOrBlank() ->
                TcVariableSymbol(
                    name = methodDecl.name!!,
                    typeName = methodDecl.returnTypeClause?.typeRef?.text ?: "BOOL",
                    scope = TcVarScope.VAR,
                    ownerName = methodDecl.name,
                )
            propDecl != null && !propDecl.name.isNullOrBlank() ->
                TcVariableSymbol(
                    name = propDecl.name!!,
                    typeName = propDecl.returnTypeClause?.typeRef?.text ?: "BOOL",
                    scope = TcVarScope.VAR,
                    ownerName = propDecl.name,
                )
            pouDecl is StFunctionDecl && !pouDecl.name.isNullOrBlank() ->
                TcVariableSymbol(
                    name = pouDecl.name!!,
                    typeName = pouDecl.returnTypeClause?.typeRef?.text ?: "BOOL",
                    scope = TcVarScope.VAR,
                    ownerName = pouDecl.name,
                )
            else -> null
        }

        val pouVars = LinkedHashMap<String, TcVariableSymbol>()
        when (pouDecl) {
            is StProgramDecl -> collectPsiVarBlocks(pouDecl.varBlockList, pouDecl.name, pouVars)
            is StFunctionBlockDecl -> collectPsiVarBlocks(pouDecl.varBlockList, pouDecl.name, pouVars)
            is StFunctionDecl -> collectPsiVarBlocks(pouDecl.varBlockList, pouDecl.name, pouVars)
        }

        val pouMembers = LinkedHashMap<String, TcMemberSymbol>()
        if (pouSymbol != null) {
            for (member in pouSymbol.members) {
                pouMembers.putIfAbsent(member.name.lowercase(Locale.ROOT), member)
            }
        }

        val inheritedVars = LinkedHashMap<String, TcVariableSymbol>()
        val inheritedMembers = LinkedHashMap<String, TcMemberSymbol>()
        var hasUnresolvedBaseType = false

        if (pouDecl is StFunctionBlockDecl) {
            val directBases = mutableListOf<String>()
            pouDecl.extendsClause?.qualifiedName?.text?.trim()?.takeIf { it.isNotEmpty() }?.let(directBases::add)
            pouDecl.implementsClause?.qualifiedNameList?.mapNotNull { it.text?.trim()?.takeIf(String::isNotEmpty) }
                ?.let(directBases::addAll)

            val visited = HashSet<String>()
            pouName?.lowercase(Locale.ROOT)?.let(visited::add)
            val queue = ArrayDeque<String>()
            directBases.forEach(queue::addLast)

            while (queue.isNotEmpty()) {
                val baseName = queue.removeFirst()
                val baseKey = baseName.lowercase(Locale.ROOT)
                if (!visited.add(baseKey)) continue

                val baseType = resolveType(baseName)
                if (baseType == null) {
                    hasUnresolvedBaseType = true
                    continue
                }

                for (v in baseType.variables) {
                    if (v.scope != TcVarScope.VAR_TEMP && v.scope != TcVarScope.VAR_EXTERNAL) {
                        inheritedVars.putIfAbsent(v.name.lowercase(Locale.ROOT), v)
                    }
                }
                for (m in baseType.members) {
                    inheritedMembers.putIfAbsent(m.name.lowercase(Locale.ROOT), m)
                }

                baseType.extendsType?.trim()?.takeIf { it.isNotEmpty() }?.let(queue::addLast)
                baseType.implementsTypes.forEach { it.trim().takeIf(String::isNotEmpty)?.let(queue::addLast) }
            }
        }

        return EnclosingScope(
            pouDecl = pouDecl,
            pouName = pouName,
            methodName = methodDecl?.name,
            propertyName = propDecl?.name,
            localVariables = localVars,
            returnVariable = returnVar,
            pouVariables = pouVars,
            pouMembers = pouMembers,
            inheritedVariables = inheritedVars,
            inheritedMembers = inheritedMembers,
            hasUnresolvedBaseType = hasUnresolvedBaseType,
        )
    }

    private fun collectPsiVarBlocks(
        varBlocks: List<StVarBlock>,
        ownerName: String?,
        out: MutableMap<String, TcVariableSymbol>,
    ) {
        for (block in varBlocks) {
            val scope = parseVarScope(block.varBlockHeader.text)
            for (decl in block.varDeclList) {
                val typeName = decl.typeRef?.text?.trim().orEmpty().ifEmpty { "BOOL" }
                for (nameDecl in decl.varNameDeclList) {
                    val varName = nameDecl.name?.trim() ?: continue
                    out.putIfAbsent(
                        varName.lowercase(Locale.ROOT),
                        TcVariableSymbol(
                            name = varName,
                            typeName = typeName,
                            scope = scope,
                            ownerName = ownerName,
                        ),
                    )
                }
            }
        }
    }

    private fun parseVarScope(headerText: String): TcVarScope {
        val keyword = headerText.trim().substringBefore(' ').substringBefore('\n').uppercase(Locale.ROOT)
        return when (keyword) {
            "VAR_INPUT" -> TcVarScope.VAR_INPUT
            "VAR_OUTPUT" -> TcVarScope.VAR_OUTPUT
            "VAR_IN_OUT" -> TcVarScope.VAR_IN_OUT
            "VAR_TEMP" -> TcVarScope.VAR_TEMP
            "VAR_STAT" -> TcVarScope.VAR_STAT
            "VAR_INST" -> TcVarScope.VAR_INST
            "VAR_GLOBAL" -> TcVarScope.VAR_GLOBAL
            "VAR_EXTERNAL" -> TcVarScope.VAR_EXTERNAL
            "VAR_CONSTANT" -> TcVarScope.VAR_CONSTANT
            else -> TcVarScope.VAR
        }
    }

    private fun normalizeKey(path: String): String =
        path.trim().replace('\\', '/').lowercase(Locale.ROOT)
}

/**
 * Quick-Fix rewriting an unqualified reference `VarName` to `GvlName.VarName`.
 */
class QualifyWithGvlQuickFix(
    private val gvlName: String,
    private val varName: String,
    element: PsiElement,
) : LocalQuickFixAndIntentionActionOnPsiElement(element) {

    override fun getText(): String = "Qualify with '$gvlName.' ($gvlName.$varName)"

    override fun getFamilyName(): String = "Qualify with GVL name"

    override fun isAvailable(
        project: Project,
        file: PsiFile,
        startElement: PsiElement,
        endElement: PsiElement,
    ): Boolean = startElement.isValid && file is StFile

    override fun invoke(
        project: Project,
        file: PsiFile,
        editor: Editor?,
        startElement: PsiElement,
        endElement: PsiElement,
    ) {
        val originalName = startElement.text.ifBlank { varName }
        if (startElement is StRefExpr) {
            val dummy = StElementFactory.createFile(project, "PROGRAM _Dummy\n$gvlName.$originalName;\nEND_PROGRAM")
            val memberAccess = PsiTreeUtil.findChildOfType(dummy, StMemberAccessExpr::class.java)
            if (memberAccess != null) {
                startElement.replace(memberAccess)
                return
            }
        }
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return
        val range = startElement.textRange
        document.replaceString(range.startOffset, range.endOffset, "$gvlName.$originalName")
        PsiDocumentManager.getInstance(project).commitDocument(document)
    }
}

/**
 * Quick-Fix declaring an unresolved variable in the enclosing `VAR ... END_VAR` block
 * (creating a new `VAR ... END_VAR` block if none exists yet).
 */
class DeclareVariableQuickFix(
    private val varName: String,
    private val inferredType: String = "BOOL",
    element: PsiElement,
) : LocalQuickFixAndIntentionActionOnPsiElement(element) {

    override fun getText(): String = "Declare local variable '$varName : $inferredType'"

    override fun getFamilyName(): String = "Declare local variable"

    override fun isAvailable(
        project: Project,
        file: PsiFile,
        startElement: PsiElement,
        endElement: PsiElement,
    ): Boolean = startElement.isValid &&
        file is StFile &&
        StSemanticAnnotator.findEnclosingVarContainer(startElement) != null

    override fun invoke(
        project: Project,
        file: PsiFile,
        editor: Editor?,
        startElement: PsiElement,
        endElement: PsiElement,
    ) {
        val container = StSemanticAnnotator.findEnclosingVarContainer(startElement) ?: return
        val docManager = PsiDocumentManager.getInstance(project)
        val document = docManager.getDocument(file) ?: return

        val varBlocks = PsiTreeUtil.getChildrenOfTypeAsList(container, StVarBlock::class.java)
        val plainVarBlock = varBlocks.firstOrNull { block ->
            val headerKw = block.varBlockHeader.node.firstChildNode?.elementType
            headerKw == StTokenTypes.KW_VAR
        }

        if (plainVarBlock != null) {
            val endVarNode = plainVarBlock.node.findChildByType(StTokenTypes.KW_END_VAR) ?: return
            val existingDecl = plainVarBlock.varDeclList.firstOrNull()
            val declIndent = existingDecl?.let {
                StInspectionTextUtil.extractLineIndent(document.charsSequence, it.textRange.startOffset)
            } ?: (StInspectionTextUtil.extractLineIndent(document.charsSequence, plainVarBlock.textRange.startOffset) + "    ")

            val insertOffset = StInspectionTextUtil.lineStartOffset(document.charsSequence, endVarNode.startOffset)
            val insertion = "$declIndent$varName : $inferredType;\n"
            document.insertString(insertOffset, insertion)
            docManager.commitDocument(document)
            return
        }

        val containerIndent = StInspectionTextUtil.extractLineIndent(document.charsSequence, container.textRange.startOffset)
        val declIndent = "$containerIndent    "
        val blockText = "${containerIndent}VAR\n$declIndent$varName : $inferredType;\n${containerIndent}END_VAR\n"

        val anchorAfter = varBlocks.lastOrNull()
        val insertOffset = if (anchorAfter != null) {
            val endLine = document.getLineNumber(anchorAfter.textRange.endOffset)
            if (endLine + 1 < document.lineCount) {
                document.getLineStartOffset(endLine + 1)
            } else {
                document.insertString(anchorAfter.textRange.endOffset, "\n")
                anchorAfter.textRange.endOffset + 1
            }
        } else {
            val headerEndOffset = findContainerHeaderEndOffset(container)
            val headerLine = document.getLineNumber(headerEndOffset)
            if (headerLine + 1 < document.lineCount) {
                document.getLineStartOffset(headerLine + 1)
            } else {
                document.insertString(headerEndOffset, "\n")
                headerEndOffset + 1
            }
        }

        document.insertString(insertOffset, blockText)
        docManager.commitDocument(document)
    }

    private fun findContainerHeaderEndOffset(container: PsiElement): Int {
        val returnClause = PsiTreeUtil.getChildOfType(container, de.podolak.tools.twincat.st.psi.StReturnTypeClause::class.java)
        if (returnClause != null) return returnClause.textRange.endOffset
        val implementsClause = PsiTreeUtil.getChildOfType(container, StImplementsClause::class.java)
        if (implementsClause != null) return implementsClause.textRange.endOffset
        val extendsClause = PsiTreeUtil.getChildOfType(container, StExtendsClause::class.java)
        if (extendsClause != null) return extendsClause.textRange.endOffset
        val identNode = container.node.findChildByType(StTokenTypes.IDENTIFIER)
        if (identNode != null) return identNode.textRange.endOffset
        val firstChild = container.node.firstChildNode
        return firstChild?.textRange?.endOffset ?: container.textRange.startOffset
    }
}
