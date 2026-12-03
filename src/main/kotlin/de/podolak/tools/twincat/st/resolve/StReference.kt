package de.podolak.tools.twincat.st.resolve

import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.impl.light.LightElement
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import de.podolak.tools.twincat.st.editor.TcEditorRegistry
import de.podolak.tools.twincat.st.editor.TcOpenEditorRegistry
import de.podolak.tools.twincat.st.editor.TcVirtualStFile
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcEnumValueSymbol
import de.podolak.tools.twincat.st.index.TcFileSymbols
import de.podolak.tools.twincat.st.index.TcMemberSymbol
import de.podolak.tools.twincat.st.index.TcResolvedMember
import de.podolak.tools.twincat.st.index.TcSymbolIndex
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcSymbolLocation
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.index.TcTypeSymbol
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.index.TcVariableSymbol
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcDutFileType
import de.podolak.tools.twincat.st.lang.TcGvlFileType
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.lang.TcPouFileType
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StArrayType
import de.podolak.tools.twincat.st.psi.StBuiltinCallExpr
import de.podolak.tools.twincat.st.psi.StCallArgList
import de.podolak.tools.twincat.st.psi.StCallExpr
import de.podolak.tools.twincat.st.psi.StDerefExpr
import de.podolak.tools.twincat.st.psi.StElementFactory
import de.podolak.tools.twincat.st.psi.StElementaryType
import de.podolak.tools.twincat.st.psi.StEnumAccessExpr
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StExpr
import de.podolak.tools.twincat.st.psi.StExtendsClause
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StForStmt
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StGlobalRefExpr
import de.podolak.tools.twincat.st.psi.StImplementsClause
import de.podolak.tools.twincat.st.psi.StIndexAccessExpr
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StInterfaceExtendsClause
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StNamedInputArg
import de.podolak.tools.twincat.st.psi.StNamedOutputArg
import de.podolak.tools.twincat.st.psi.StNamedRefArg
import de.podolak.tools.twincat.st.psi.StNamedType
import de.podolak.tools.twincat.st.psi.StParenExpr
import de.podolak.tools.twincat.st.psi.StPointerType
import de.podolak.tools.twincat.st.psi.StPragma
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StQualifiedName
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StReferenceType
import de.podolak.tools.twincat.st.psi.StStructInit
import de.podolak.tools.twincat.st.psi.StStructInitEntry
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StSuperExpr
import de.podolak.tools.twincat.st.psi.StThisExpr
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeCastExpr
import de.podolak.tools.twincat.st.psi.StTypeDeclBlock
import de.podolak.tools.twincat.st.psi.StTypeDefinition
import de.podolak.tools.twincat.st.psi.StTypeRef
import de.podolak.tools.twincat.st.psi.StTypedLiteralExpr
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.swing.Icon

/**
 * Light, non-navigable PSI element representing a built-in IEC 61131-3 / Beckhoff TwinCAT symbol
 * from [TcBuiltinCatalog] (such as `TON`, `TOF`, `R_TRIG`, `ADSLOGSTR`, `ADR`, `SIZEOF`,
 * `INT_TO_LREAL`, `ADSLOG_MSGTYPE_*`, `TIMESTRUCT`, or `BOOL`/`LREAL`).
 *
 * Enables `Ctrl+Q` Quick-Doc and non-error reference resolution for built-in symbols without
 * requiring a backing source file on disk.
 */
class TcBuiltinDocElement(
    manager: PsiManager,
    val typeSymbol: TcTypeSymbol? = null,
    val variableSymbol: TcVariableSymbol? = null,
    val ownerType: TcTypeSymbol? = null,
) : LightElement(manager, StLanguage), PsiNamedElement, NavigatablePsiElement {

    override fun getName(): String =
        typeSymbol?.name ?: variableSymbol?.name ?: ""

    override fun setName(name: String): PsiElement =
        throw IncorrectOperationException("Built-in TwinCAT symbol '$name' cannot be renamed")

    override fun getText(): String = name

    override fun isValid(): Boolean = true

    override fun canNavigate(): Boolean = false

    override fun canNavigateToSource(): Boolean = false

    override fun navigate(requestFocus: Boolean) = Unit

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String =
            if (ownerType != null && variableSymbol != null) {
                "${ownerType.name}.${variableSymbol.name}"
            } else {
                name
            }

        override fun getLocationString(): String =
            ownerType?.name ?: variableSymbol?.ownerName ?: "Built-in"

        override fun getIcon(unused: Boolean): Icon = when (typeSymbol?.kind) {
            TcSymbolKind.BUILTIN_FB -> TcIcons.TC_FB
            TcSymbolKind.BUILTIN_FUNCTION -> TcIcons.TC_FUN
            TcSymbolKind.BUILTIN_TYPE, TcSymbolKind.STRUCT, TcSymbolKind.ALIAS -> TcIcons.TC_DUT
            else -> TcIcons.ST_FILE
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TcBuiltinDocElement) return false
        return typeSymbol?.name.equals(other.typeSymbol?.name, ignoreCase = true) &&
            typeSymbol?.kind == other.typeSymbol?.kind &&
            variableSymbol?.name.equals(other.variableSymbol?.name, ignoreCase = true) &&
            ownerType?.name.equals(other.ownerType?.name, ignoreCase = true)
    }

    override fun hashCode(): Int {
        var result = typeSymbol?.name?.lowercase(Locale.ROOT)?.hashCode() ?: 0
        result = 31 * result + (typeSymbol?.kind?.hashCode() ?: 0)
        result = 31 * result + (variableSymbol?.name?.lowercase(Locale.ROOT)?.hashCode() ?: 0)
        result = 31 * result + (ownerType?.name?.lowercase(Locale.ROOT)?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String = "TcBuiltinDocElement($name)"
}

/**
 * Light [NavigatablePsiElement] representing a resolved cross-file TwinCAT symbol inside a
 * `.TcPOU`, `.TcDUT`, or `.TcGVL` file.
 *
 * Navigating to this element opens the target backing TwinCAT file in [de.podolak.tools.twincat.st.editor.TcStFileEditor]
 * at the exact 1-based `(stLine, stColumn)` projected ST coordinates.
 */
class TcResolvedSymbolElement(
    manager: PsiManager,
    val targetFile: VirtualFile?,
    val location: TcSymbolLocation?,
    val typeSymbol: TcTypeSymbol? = null,
    val memberSymbol: TcMemberSymbol? = null,
    val variableSymbol: TcVariableSymbol? = null,
    val enumValueSymbol: TcEnumValueSymbol? = null,
    val ownerTypeSymbol: TcTypeSymbol? = null,
) : LightElement(manager, StLanguage), PsiNamedElement, NavigatablePsiElement {

    override fun getName(): String =
        memberSymbol?.name
            ?: variableSymbol?.name
            ?: enumValueSymbol?.name
            ?: typeSymbol?.name
            ?: ""

    override fun setName(name: String): PsiElement =
        throw IncorrectOperationException("Cross-file XML symbol rename is handled by refactoring")

    override fun getText(): String = name

    override fun getContainingFile(): PsiFile? {
        val file = targetFile ?: return null
        if (!file.isValid) return null
        return PsiManager.getInstance(project).findFile(file)
    }

    override fun getTextOffset(): Int = location?.textOffset ?: 0

    override fun isValid(): Boolean = targetFile == null || targetFile.isValid

    override fun canNavigate(): Boolean = targetFile != null && targetFile.isValid

    override fun canNavigateToSource(): Boolean = canNavigate()

    override fun navigate(requestFocus: Boolean) {
        val file = targetFile ?: return
        if (!file.isValid) return
        val line0 = ((location?.stLine ?: 1) - 1).coerceAtLeast(0)
        val col0 = ((location?.stColumn ?: 1) - 1).coerceAtLeast(0)
        OpenFileDescriptor(project, file, line0, col0).navigate(requestFocus)
    }

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = name

        override fun getLocationString(): String = targetFile?.name ?: location?.filePath.orEmpty()

        override fun getIcon(unused: Boolean): Icon = when {
            memberSymbol != null -> TcIcons.TC_POU
            enumValueSymbol != null -> TcIcons.TC_DUT
            variableSymbol?.scope == TcVarScope.VAR_GLOBAL -> TcIcons.TC_GVL
            typeSymbol?.kind == TcSymbolKind.PROGRAM -> TcIcons.TC_PRG
            typeSymbol?.kind == TcSymbolKind.FUNCTION_BLOCK -> TcIcons.TC_FB
            typeSymbol?.kind == TcSymbolKind.FUNCTION -> TcIcons.TC_FUN
            typeSymbol?.kind == TcSymbolKind.GVL -> TcIcons.TC_GVL
            typeSymbol?.kind == TcSymbolKind.STRUCT ||
                typeSymbol?.kind == TcSymbolKind.UNION ||
                typeSymbol?.kind == TcSymbolKind.ENUM ||
                typeSymbol?.kind == TcSymbolKind.ALIAS -> TcIcons.TC_DUT
            else -> TcIcons.TC_POU
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TcResolvedSymbolElement) return false
        return targetFile == other.targetFile &&
            location == other.location &&
            name.equals(other.name, ignoreCase = true)
    }

    override fun hashCode(): Int {
        var result = targetFile?.hashCode() ?: 0
        result = 31 * result + (location?.hashCode() ?: 0)
        result = 31 * result + name.lowercase(Locale.ROOT).hashCode()
        return result
    }

    override fun toString(): String = "TcResolvedSymbolElement($name -> ${targetFile?.name}:${location?.stLine})"
}

/**
 * Navigation wrapper for same-file declarations inside a projected [TcVirtualStFile].
 *
 * Ensures Go-To-Definition moves the caret inside the active [de.podolak.tools.twincat.st.editor.TcStFileEditor]
 * (via [backingFile] and 1-based line/column) instead of opening a duplicate raw `TcVirtualStFile` tab.
 */
class TcProjectedNavigationTarget(
    val targetElement: PsiElement,
    val backingFile: VirtualFile,
    private val line1Based: Int,
    private val column1Based: Int,
) : LightElement(targetElement.manager, StLanguage), PsiNamedElement, NavigatablePsiElement {

    override fun getName(): String? = (targetElement as? PsiNamedElement)?.name ?: targetElement.text

    override fun setName(name: String): PsiElement =
        throw IncorrectOperationException("Rename on projected navigation wrapper is not supported")

    override fun getText(): String = targetElement.text

    override fun getContainingFile(): PsiFile? = targetElement.containingFile

    override fun getNavigationElement(): PsiElement = targetElement

    override fun getOriginalElement(): PsiElement = targetElement

    override fun getTextOffset(): Int = targetElement.textOffset

    override fun isValid(): Boolean = targetElement.isValid && backingFile.isValid

    override fun canNavigate(): Boolean = backingFile.isValid

    override fun canNavigateToSource(): Boolean = backingFile.isValid

    override fun navigate(requestFocus: Boolean) {
        if (!backingFile.isValid) return
        val openEditor = TcOpenEditorRegistry.getInstance(project).getEditor(backingFile)
            ?: TcEditorRegistry.getInstance(project).getPrimaryEditor(backingFile)
        if (openEditor != null) {
            openEditor.navigateToStLine(line1Based, column1Based)
            return
        }
        val line0 = (line1Based - 1).coerceAtLeast(0)
        val col0 = (column1Based - 1).coerceAtLeast(0)
        OpenFileDescriptor(project, backingFile, line0, col0).navigate(requestFocus)
    }

    override fun getPresentation(): ItemPresentation? =
        (targetElement as? NavigatablePsiElement)?.presentation

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TcProjectedNavigationTarget) return false
        return targetElement == other.targetElement && backingFile == other.backingFile
    }

    override fun hashCode(): Int = 31 * targetElement.hashCode() + backingFile.hashCode()

    override fun toString(): String = "TcProjectedNavigationTarget($name -> ${backingFile.name}:$line1Based)"
}

/**
 * [PsiReferenceBase] implementation for TwinCAT 3.1 Structured Text identifiers, member accesses,
 * type references, named call arguments, struct initializer fields, and built-in operators.
 */
class StReference(
    element: PsiElement,
    rangeInElement: TextRange,
) : PsiReferenceBase<PsiElement>(element, rangeInElement, true) {

    override fun resolve(): PsiElement? =
        StReferenceResolver.resolveElement(myElement, rangeInElement)

    override fun getVariants(): Array<Any> = emptyArray()

    @Throws(IncorrectOperationException::class)
    override fun handleElementRename(newElementName: String): PsiElement {
        val leafToReplace = findTargetIdentifierLeaf() ?: return myElement
        val newIdentifier = StElementFactory.createIdentifier(myElement.project, newElementName)
        leafToReplace.node.treeParent.replaceChild(leafToReplace.node, newIdentifier.node)
        return myElement
    }

    private fun findTargetIdentifierLeaf(): PsiElement? {
        val offsetInElem = rangeInElement.startOffset
        val leaf = myElement.findElementAt(offsetInElem) ?: return null
        return if (leaf.node.elementType == StTokenTypes.IDENTIFIER) leaf else null
    }
}

/**
 * Case-insensitive reference and type resolution engine for TwinCAT 3.1 Structured Text
 * (`.st` standalone files and projected `.TcPOU` / `.TcDUT` / `.TcGVL` files).
 */
object StReferenceResolver {

    private val POINTER_OR_REF_PREFIX = Regex("""^(?:POINTER|REFERENCE)\s+TO\s+""", RegexOption.IGNORE_CASE)
    private val QUALIFIED_ONLY_PRAGMA = Regex("""^\{\s*attribute\s+['"]qualified_only['"]\s*\}$""", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("""\s+""")

    /**
     * Resolves a reference [element] (with optional [rangeInElement] pinpointing the exact sub-token
     * such as the member identifier in `StMemberAccessExpr`) to its declaration [PsiElement],
     * cross-file [TcResolvedSymbolElement], or [TcBuiltinDocElement].
     */
    fun resolveElement(element: PsiElement, rangeInElement: TextRange? = null): PsiElement? {
        if (!element.isValid) return null
        val file = element.containingFile ?: return null
        val project = element.project

        return when (element) {
            is StMemberAccessExpr -> resolveMemberAccess(element, file, project)
            is StEnumAccessExpr -> resolveEnumAccess(element, file, project)
            is StGlobalRefExpr -> resolveGlobalRef(element, file, project)
            is StRefExpr -> resolveIdentifierInScope(element.text.trim(), element, file, project)
            is StQualifiedName -> resolveTypeNameToTarget(element.text, file, project)
            is StNamedInputArg -> resolveNamedCallArg(element, file, project)
            is StNamedOutputArg -> resolveNamedCallArg(element, file, project)
            is StNamedRefArg -> resolveNamedCallArg(element, file, project)
            is StStructInitEntry -> resolveStructInitEntry(element, file, project)
            is StBuiltinCallExpr -> resolveBuiltinOperator(element, project)
            is StForStmt -> resolveForLoopVariable(element, file, project)
            is StThisExpr -> resolveThisExpr(element)
            is StSuperExpr -> resolveSuperExpr(element, file, project)
            is StElementaryType -> resolveBuiltinType(element.firstChild?.text ?: element.text, project)
            is StTypeCastExpr -> resolveBuiltinType(element.firstChild?.text.orEmpty(), project)
            is StTypedLiteralExpr -> resolveBuiltinType(element.firstChild?.text.orEmpty(), project)
            else -> {
                if (rangeInElement != null) {
                    val leaf = element.findElementAt(rangeInElement.startOffset)
                    if (leaf != null && leaf !== element) {
                        return resolveAtLeaf(leaf)
                    }
                }
                null
            }
        }
    }

    /**
     * Resolves the reference or symbol under a leaf [PsiElement] (such as an `IDENTIFIER`,
     * `KW_THIS`, `KW_SUPER`, `KW_ADR`, `KW_SIZEOF`, `KW_REF`, or `BUILTIN_TYPE` token).
     *
     * Returns `null` when [leaf] is the declaring identifier of an [StNamedElement].
     */
    fun resolveAtLeaf(leaf: PsiElement): PsiElement? {
        if (!leaf.isValid) return null
        val tokenType = leaf.node?.elementType ?: return null
        val parent = leaf.parent ?: return null

        // Do not jump when caret is already on a declaration's own name identifier
        if (parent is StNamedElement && parent.nameIdentifier === leaf) {
            return null
        }

        val file = leaf.containingFile ?: return null
        val project = leaf.project

        return when {
            parent is StRefExpr -> resolveIdentifierInScope(leaf.text, parent, file, project)
            parent is StMemberAccessExpr && tokenType == StTokenTypes.IDENTIFIER ->
                resolveMemberAccess(parent, file, project)
            parent is StEnumAccessExpr && tokenType == StTokenTypes.IDENTIFIER ->
                resolveEnumAccess(parent, file, project)
            parent is StGlobalRefExpr && tokenType == StTokenTypes.IDENTIFIER ->
                resolveGlobalRef(parent, file, project)
            parent is StQualifiedName ->
                resolveTypeNameToTarget(parent.text, file, project)
            parent is StNamedInputArg && tokenType == StTokenTypes.IDENTIFIER ->
                resolveNamedCallArg(parent, file, project)
            parent is StNamedOutputArg && tokenType == StTokenTypes.IDENTIFIER ->
                resolveNamedCallArg(parent, file, project)
            parent is StNamedRefArg && tokenType == StTokenTypes.IDENTIFIER ->
                resolveNamedCallArg(parent, file, project)
            parent is StStructInitEntry && tokenType == StTokenTypes.IDENTIFIER ->
                resolveStructInitEntry(parent, file, project)
            parent is StForStmt && tokenType == StTokenTypes.IDENTIFIER ->
                resolveForLoopVariable(parent, file, project)
            parent is StBuiltinCallExpr && isBuiltinOperatorToken(tokenType) ->
                resolveBuiltinOperator(parent, project)
            parent is StThisExpr -> resolveThisExpr(parent)
            parent is StSuperExpr -> resolveSuperExpr(parent, file, project)
            parent is StElementaryType && tokenType == StTokenTypes.BUILTIN_TYPE ->
                resolveBuiltinType(leaf.text, project)
            parent is StTypeCastExpr && isBuiltinTypeToken(tokenType) ->
                resolveBuiltinType(leaf.text, project)
            parent is StTypedLiteralExpr && isBuiltinTypeToken(tokenType) ->
                resolveBuiltinType(leaf.text, project)
            parent is StNamedType ->
                resolveTypeNameToTarget(parent.qualifiedName.text, file, project)
            else -> null
        }
    }

    /**
     * Wraps [resolvedTarget] in a [TcProjectedNavigationTarget] if [resolvedTarget] lives inside a
     * projected [TcVirtualStFile] so Go-To-Definition navigates cleanly inside `TcStFileEditor`.
     */
    fun adaptTargetForNavigation(resolvedTarget: PsiElement, sourceFile: PsiFile?): PsiElement {
        val targetFile = resolvedTarget.containingFile ?: return resolvedTarget
        val backingFile = TcVirtualStFile.resolveBackingFile(targetFile) ?: return resolvedTarget
        val offset = resolvedTarget.textOffset
        val doc = targetFile.viewProvider.document
        val (line1, col1) = if (doc != null && offset in 0..doc.textLength) {
            val line0 = doc.getLineNumber(offset)
            val col0 = offset - doc.getLineStartOffset(line0)
            (line0 + 1) to (col0 + 1)
        } else {
            computeLineCol1Based(targetFile.text, offset)
        }
        return TcProjectedNavigationTarget(resolvedTarget, backingFile, line1, col1)
    }

    // -------------------------------------------------------------------------
    // Core Scope & Expression Resolution
    // -------------------------------------------------------------------------

    internal fun resolveIdentifierInScope(
        rawName: String,
        context: PsiElement,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val name = rawName.trim()
        if (name.isEmpty()) return null

        // 1. Implicit return / accessor identifier for enclosing METHOD, PROPERTY, or FUNCTION
        PsiTreeUtil.getParentOfType(context, StPropertyDecl::class.java, false)?.let { prop ->
            if (prop.name.equals(name, ignoreCase = true)) return prop
        }
        PsiTreeUtil.getParentOfType(context, StMethodDecl::class.java, false)?.let { method ->
            if (method.name.equals(name, ignoreCase = true)) return method
        }

        // 2. Local variables & parameters in enclosing METHOD or PROPERTY GET/SET
        PsiTreeUtil.getParentOfType(context, StMethodDecl::class.java, false)?.let { method ->
            findVarInBlocks(method.varBlockList, name)?.let { return it }
        }
        PsiTreeUtil.getParentOfType(context, StPropertyGetDecl::class.java, false)?.let { getter ->
            findVarInBlocks(getter.varBlockList, name)?.let { return it }
        }
        PsiTreeUtil.getParentOfType(context, StPropertySetDecl::class.java, false)?.let { setter ->
            findVarInBlocks(setter.varBlockList, name)?.let { return it }
        }

        // 3. Enclosing POU (PROGRAM / FUNCTION_BLOCK / FUNCTION)
        val enclosingPou = findEnclosingPou(context)
        if (enclosingPou != null) {
            if (enclosingPou is StFunctionDecl && enclosingPou.name.equals(name, ignoreCase = true)) {
                return enclosingPou
            }
            findVarInPou(enclosingPou, name)?.let { return it }
            findMemberInPouPsi(enclosingPou, name)?.let { return it }

            // 4. Inherited variables & members via EXTENDS / IMPLEMENTS chain
            resolveInheritedInScope(enclosingPou, name, file, project)?.let { return it }
        }

        // 5. Same-file top-level declarations (unqualified VAR_GLOBAL, unqualified ENUM values, POUs/DUTs)
        if (file is StFile) {
            findUnqualifiedGlobalInStFile(file, name)?.let { return it }
            findUnqualifiedEnumValueInStFile(file, name)?.let { return it }
            findTopLevelTypeInStFile(file, name)?.let { return it }
        }

        // 6. Project-wide unqualified global variables (excluding qualified_only GVLs)
        findUnqualifiedGlobalAcrossProject(name, file, project)?.let { return it }

        // 7. Project-wide unqualified ENUM values (excluding qualified_only ENUMs)
        findUnqualifiedEnumAcrossProject(name, file, project)?.let { return it }

        // 8. Project-wide POUs / DUTs / GVLs / Interfaces
        findProjectTypeTarget(name, file, project)?.let { return it }

        // 9. Built-in global constants & catalog functions/FBs/types
        TcBuiltinCatalog.findConstant(name)?.let { constant ->
            return TcBuiltinDocElement(PsiManager.getInstance(project), variableSymbol = constant)
        }
        TcBuiltinCatalog.findType(name)?.let { builtin ->
            return TcBuiltinDocElement(PsiManager.getInstance(project), typeSymbol = builtin)
        }

        return null
    }

    private fun resolveMemberAccess(
        expr: StMemberAccessExpr,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val memberIdent = findDirectIdentifierChild(expr) ?: return null
        val memberName = memberIdent.text.trim()
        if (memberName.isEmpty()) return null

        val receiver = expr.expr

        // Special-case SUPER / SUPER^ so overridden members resolve strictly on the base type
        if (isSuperReceiver(receiver)) {
            val enclosingPou = findEnclosingPou(expr) ?: return null
            val baseTypeName = extractExtendsTypeName(enclosingPou) ?: return null
            return resolveMemberOnTypeName(baseTypeName, memberName, file, project)
        }

        val ownerTypeName = inferExprType(receiver, file, project) ?: return null
        return resolveMemberOnTypeName(ownerTypeName, memberName, file, project)
    }

    private fun resolveEnumAccess(
        expr: StEnumAccessExpr,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val valueIdent = findDirectIdentifierChild(expr) ?: return null
        val valueName = valueIdent.text.trim()
        if (valueName.isEmpty()) return null

        val enumTypeName = inferExprType(expr.expr, file, project)
            ?: (expr.expr as? StRefExpr)?.text?.trim()
            ?: return null

        return resolveMemberOnTypeName(enumTypeName, valueName, file, project)
    }

    private fun resolveGlobalRef(
        expr: StGlobalRefExpr,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val ident = findDirectIdentifierChild(expr) ?: return null
        val name = ident.text.trim()
        if (name.isEmpty()) return null

        if (file is StFile) {
            findUnqualifiedGlobalInStFile(file, name)?.let { return it }
        }
        findUnqualifiedGlobalAcrossProject(name, file, project)?.let { return it }
        TcBuiltinCatalog.findConstant(name)?.let { constant ->
            return TcBuiltinDocElement(PsiManager.getInstance(project), variableSymbol = constant)
        }
        return null
    }

    private fun resolveNamedCallArg(
        argElement: PsiElement,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val paramIdent = findDirectIdentifierChild(argElement) ?: return null
        val paramName = paramIdent.text.trim()
        if (paramName.isEmpty()) return null

        val callArgList = PsiTreeUtil.getParentOfType(argElement, StCallArgList::class.java) ?: return null
        val parent = callArgList.parent

        val calleeOwnerType: String? = when (parent) {
            is StCallExpr -> resolveCalleeOwnerForParameters(parent.expr, file, project)
            is StNamedType -> parent.qualifiedName.text.trim()
            else -> null
        }

        // If callee is a METHOD on some owner, look up parameter in that method
        if (parent is StCallExpr) {
            val calleeTarget = resolveCalleeTargetElement(parent.expr, file, project)
            when (calleeTarget) {
                is StMethodDecl -> {
                    findVarInBlocks(calleeTarget.varBlockList, paramName)?.let { return it }
                }
                is StFunctionDecl -> {
                    findVarInBlocks(calleeTarget.varBlockList, paramName)?.let { return it }
                }
                is StFunctionBlockDecl -> {
                    findVarInBlocks(calleeTarget.varBlockList, paramName)?.let { return it }
                }
                is TcResolvedSymbolElement -> {
                    val member = calleeTarget.memberSymbol
                    if (member != null) {
                        val param = member.parameters.firstOrNull { it.name.equals(paramName, ignoreCase = true) }
                        if (param != null) {
                            return materializeSymbolLocation(
                                name = param.name,
                                location = param.location,
                                variableSymbol = param,
                                ownerType = calleeTarget.ownerTypeSymbol,
                                currentFile = file,
                                project = project,
                            )
                        }
                    }
                    val typeSym = calleeTarget.typeSymbol
                    if (typeSym != null) {
                        val param = typeSym.variables.firstOrNull { it.name.equals(paramName, ignoreCase = true) }
                        if (param != null) {
                            return materializeSymbolLocation(
                                name = param.name,
                                location = param.location,
                                variableSymbol = param,
                                ownerType = typeSym,
                                currentFile = file,
                                project = project,
                            )
                        }
                    }
                }
                is TcBuiltinDocElement -> {
                    val builtinType = calleeTarget.typeSymbol
                    if (builtinType != null) {
                        val param = builtinType.variables.firstOrNull { it.name.equals(paramName, ignoreCase = true) }
                        if (param != null) {
                            return TcBuiltinDocElement(
                                manager = PsiManager.getInstance(project),
                                variableSymbol = param,
                                ownerType = builtinType,
                            )
                        }
                    }
                }
            }
        }

        if (calleeOwnerType != null) {
            return resolveMemberOnTypeName(calleeOwnerType, paramName, file, project)
        }
        return null
    }

    private fun resolveStructInitEntry(
        entry: StStructInitEntry,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val fieldIdent = findDirectIdentifierChild(entry) ?: return null
        val fieldName = fieldIdent.text.trim()
        if (fieldName.isEmpty()) return null

        val structTypeName = inferEnclosingStructInitType(entry, file, project) ?: return null
        return resolveMemberOnTypeName(structTypeName, fieldName, file, project)
    }

    private fun resolveForLoopVariable(
        forStmt: StForStmt,
        file: PsiFile,
        project: Project,
    ): PsiElement? {
        val loopVarIdent = findDirectIdentifierChild(forStmt) ?: return null
        return resolveIdentifierInScope(loopVarIdent.text, forStmt, file, project)
    }

    private fun resolveBuiltinOperator(expr: StBuiltinCallExpr, project: Project): PsiElement? {
        val opName = expr.firstChild?.text?.trim().orEmpty()
        if (opName.isEmpty()) return null
        val builtin = TcBuiltinCatalog.findFunction(opName) ?: TcBuiltinCatalog.findType(opName) ?: return null
        return TcBuiltinDocElement(PsiManager.getInstance(project), typeSymbol = builtin)
    }

    private fun resolveBuiltinType(name: String, project: Project): PsiElement? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val builtin = TcBuiltinCatalog.findType(trimmed) ?: return null
        return TcBuiltinDocElement(PsiManager.getInstance(project), typeSymbol = builtin)
    }

    private fun resolveThisExpr(expr: StThisExpr): PsiElement? =
        findEnclosingPou(expr)

    private fun resolveSuperExpr(expr: StSuperExpr, file: PsiFile, project: Project): PsiElement? {
        val enclosingPou = findEnclosingPou(expr) ?: return null
        val baseTypeName = extractExtendsTypeName(enclosingPou) ?: return null
        return resolveTypeNameToTarget(baseTypeName, file, project)
    }

    // -------------------------------------------------------------------------
    // Type Inference for Expressions
    // -------------------------------------------------------------------------

    /**
     * Infers the Structured Text type name (preserving `POINTER TO` / `REFERENCE TO` / `ARRAY[...] OF`
     * modifiers until dereferenced/indexed) of [expr], or `null` when unknown.
     */
    internal fun inferExprType(
        expr: StExpr,
        file: PsiFile,
        project: Project,
    ): String? = when (expr) {
        is StThisExpr -> findEnclosingPou(expr)?.name

        is StSuperExpr -> findEnclosingPou(expr)?.let(::extractExtendsTypeName)

        is StParenExpr -> expr.expr?.let { inferExprType(it, file, project) }

        is StDerefExpr -> {
            val inner = expr.expr
            if (inner is StThisExpr || inner is StSuperExpr) {
                inferExprType(inner, file, project)
            } else {
                inferExprType(inner, file, project)?.let(::stripSinglePointerOrRef)
            }
        }

        is StIndexAccessExpr -> {
            expr.exprList.firstOrNull()?.let { inferExprType(it, file, project) }?.let(::stripSingleArrayPrefix)
        }

        is StRefExpr -> {
            val refName = expr.text.trim()
            val target = resolveIdentifierInScope(refName, expr, file, project)
            extractValueTypeFromTarget(target)
        }

        is StMemberAccessExpr -> {
            val memberTarget = resolveMemberAccess(expr, file, project)
            extractValueTypeFromTarget(memberTarget)
        }

        is StEnumAccessExpr -> {
            val enumTarget = resolveEnumAccess(expr, file, project)
            extractValueTypeFromTarget(enumTarget)
        }

        is StGlobalRefExpr -> {
            val globalTarget = resolveGlobalRef(expr, file, project)
            extractValueTypeFromTarget(globalTarget)
        }

        is StCallExpr -> {
            val callee = resolveCalleeTargetElement(expr.expr, file, project)
            extractReturnTypeFromCallee(callee)
        }

        is StBuiltinCallExpr -> {
            val opName = expr.firstChild?.text.orEmpty()
            TcBuiltinCatalog.findFunction(opName)?.returnType
        }

        is StTypeCastExpr -> expr.firstChild?.text?.trim()

        else -> null
    }

    private fun resolveCalleeTargetElement(
        calleeExpr: StExpr,
        file: PsiFile,
        project: Project,
    ): PsiElement? = when (calleeExpr) {
        is StRefExpr -> resolveIdentifierInScope(calleeExpr.text.trim(), calleeExpr, file, project)
        is StMemberAccessExpr -> resolveMemberAccess(calleeExpr, file, project)
        is StParenExpr -> calleeExpr.expr?.let { resolveCalleeTargetElement(it, file, project) }
        else -> null
    }

    private fun resolveCalleeOwnerForParameters(
        calleeExpr: StExpr,
        file: PsiFile,
        project: Project,
    ): String? {
        val target = resolveCalleeTargetElement(calleeExpr, file, project)
        return extractValueTypeFromTarget(target) ?: extractReturnTypeFromCallee(target)
    }

    private fun extractValueTypeFromTarget(target: PsiElement?): String? = when (target) {
        is StVarNameDecl -> {
            val varDecl = PsiTreeUtil.getParentOfType(target, StVarDecl::class.java)
            varDecl?.typeRef?.text?.let(::normalizeTypeText)
        }
        is StPropertyDecl -> target.returnTypeClause?.typeRef?.text?.let(::normalizeTypeText)
        is StMethodDecl -> target.returnTypeClause?.typeRef?.text?.let(::normalizeTypeText)
        is StFunctionDecl -> target.returnTypeClause?.typeRef?.text?.let(::normalizeTypeText)
        is StProgramDecl -> target.name
        is StFunctionBlockDecl -> target.name
        is StInterfaceDecl -> target.name
        is StTypeDefinition -> target.name
        is StEnumValue -> PsiTreeUtil.getParentOfType(target, StEnumTypeDef::class.java)?.name
        is TcResolvedSymbolElement -> {
            target.variableSymbol?.typeName
                ?: target.memberSymbol?.returnType
                ?: target.enumValueSymbol?.ownerEnumName
                ?: target.typeSymbol?.name
        }
        is TcBuiltinDocElement -> {
            target.variableSymbol?.typeName ?: target.typeSymbol?.returnType ?: target.typeSymbol?.name
        }
        else -> null
    }

    private fun extractReturnTypeFromCallee(target: PsiElement?): String? = when (target) {
        is StFunctionDecl -> target.returnTypeClause?.typeRef?.text?.let(::normalizeTypeText)
        is StMethodDecl -> target.returnTypeClause?.typeRef?.text?.let(::normalizeTypeText)
        is StFunctionBlockDecl -> target.name
        is StVarNameDecl -> extractValueTypeFromTarget(target)
        is TcResolvedSymbolElement -> {
            target.memberSymbol?.returnType
                ?: target.typeSymbol?.returnType
                ?: target.variableSymbol?.typeName
                ?: target.typeSymbol?.name
        }
        is TcBuiltinDocElement -> {
            target.typeSymbol?.returnType ?: target.typeSymbol?.name
        }
        else -> null
    }

    private fun inferEnclosingStructInitType(
        entry: StStructInitEntry,
        file: PsiFile,
        project: Project,
    ): String? {
        val structInit = PsiTreeUtil.getParentOfType(entry, StStructInit::class.java) ?: return null
        val owner = PsiTreeUtil.getParentOfType(
            structInit,
            StStructInitEntry::class.java,
            StVarDecl::class.java,
        )
        return when (owner) {
            is StVarDecl -> owner.typeRef?.text?.let(::normalizeTypeText)
            is StStructInitEntry -> {
                val outerField = resolveStructInitEntry(owner, file, project)
                extractValueTypeFromTarget(outerField)
            }
            else -> null
        }
    }

    // -------------------------------------------------------------------------
    // Type & Member Resolution (Same-File PSI -> TcSymbolService -> VFS -> Builtin)
    // -------------------------------------------------------------------------

    internal fun resolveTypeNameToTarget(
        rawTypeName: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        val unwrapped = unwrapTypeName(rawTypeName)
        if (unwrapped.isEmpty()) return null

        // 1. Check same-file PSI declarations first
        if (currentFile is StFile) {
            findTopLevelTypeInStFile(currentFile, unwrapped)?.let { return it }
            if ('.' in unwrapped) {
                val simple = unwrapped.substringAfterLast('.')
                findTopLevelTypeInStFile(currentFile, simple)?.let { return it }
            }
        }

        // 2. Check project types via TcSymbolService & VFS fallback
        findProjectTypeTarget(unwrapped, currentFile, project)?.let { return it }

        // 3. Builtin catalog (elementary types, FBs, functions, system types)
        TcBuiltinCatalog.findType(unwrapped)?.let { builtin ->
            return TcBuiltinDocElement(PsiManager.getInstance(project), typeSymbol = builtin)
        }

        return null
    }

    internal fun resolveMemberOnTypeName(
        rawOwnerTypeName: String,
        memberName: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        val ownerTypeName = unwrapAliasAndModifiers(rawOwnerTypeName, currentFile, project)
        if (ownerTypeName.isEmpty()) return null

        // 1. Walk inheritance hierarchy starting from same-file PSI (if owner is defined in currentFile)
        val visited = HashSet<String>()
        var nextTypeName: String? = ownerTypeName
        val extraIfaces = ArrayDeque<String>()

        while (nextTypeName != null) {
            val unwrappedCurrent = unwrapAliasAndModifiers(nextTypeName, currentFile, project)
            val key = unwrappedCurrent.lowercase(Locale.ROOT)
            if (key.isEmpty() || !visited.add(key)) break

            val sameFileDecl = if (currentFile is StFile) {
                findTopLevelTypeInStFile(currentFile, unwrappedCurrent)
            } else {
                null
            }

            if (sameFileDecl != null) {
                findDirectMemberInPsiDecl(sameFileDecl, memberName)?.let { return it }
                nextTypeName = extractExtendsTypeName(sameFileDecl)
                extractImplementsTypeNames(sameFileDecl).forEach { extraIfaces.addLast(it) }
                continue
            }

            // Owner is NOT in currentFile -> delegate full EXTENDS/IMPLEMENTS/GVL/Builtin lookup
            // to TcSymbolService + VFS fallback!
            resolveProjectOrBuiltinMember(unwrappedCurrent, memberName, currentFile, project)?.let { return it }
            break
        }

        while (extraIfaces.isNotEmpty()) {
            val ifaceName = extraIfaces.removeFirst()
            val ifaceKey = ifaceName.lowercase(Locale.ROOT)
            if (!visited.add(ifaceKey)) continue
            val sameFileIface = if (currentFile is StFile) {
                findTopLevelTypeInStFile(currentFile, ifaceName)
            } else {
                null
            }
            if (sameFileIface != null) {
                findDirectMemberInPsiDecl(sameFileIface, memberName)?.let { return it }
                extractImplementsTypeNames(sameFileIface).forEach { extraIfaces.addLast(it) }
            } else {
                resolveProjectOrBuiltinMember(ifaceName, memberName, currentFile, project)?.let { return it }
            }
        }

        return null
    }

    private fun resolveInheritedInScope(
        enclosingPou: StNamedElement,
        name: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        val visited = HashSet<String>()
        enclosingPou.name?.lowercase(Locale.ROOT)?.let { visited.add(it) }

        val queue = ArrayDeque<String>()
        extractExtendsTypeName(enclosingPou)?.let { queue.addLast(it) }
        extractImplementsTypeNames(enclosingPou).forEach { queue.addLast(it) }

        while (queue.isNotEmpty()) {
            val baseName = queue.removeFirst()
            val key = baseName.lowercase(Locale.ROOT)
            if (!visited.add(key)) continue

            val sameFileBase = if (currentFile is StFile) {
                findTopLevelTypeInStFile(currentFile, baseName)
            } else {
                null
            }
            if (sameFileBase != null) {
                findDirectMemberInPsiDecl(sameFileBase, name)?.let { return it }
                extractExtendsTypeName(sameFileBase)?.let { queue.addLast(it) }
                extractImplementsTypeNames(sameFileBase).forEach { queue.addLast(it) }
            } else {
                resolveProjectOrBuiltinMember(baseName, name, currentFile, project)?.let { return it }
            }
        }
        return null
    }

    private fun resolveProjectOrBuiltinMember(
        ownerTypeName: String,
        memberName: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        var fallback: PsiElement? = null
        val symbolService = TcSymbolService.getInstance(project)
        val fromService = symbolService.resolveMember(ownerTypeName, memberName)
        if (fromService != null) {
            val materialized = materializeResolvedMember(ownerTypeName, fromService, currentFile, project)
            if (isResolvableTarget(materialized)) return materialized
            if (fallback == null) fallback = materialized
        }

        // VFS fallback (e.g., light test fixtures in temp:// or open unsaved editors)
        val vfsSymbols = collectVfsFileSymbols(project, currentFile)
        val ownerType = findTypeInFileSymbolsList(vfsSymbols, ownerTypeName)
        if (ownerType != null) {
            val resolved = resolveMemberInFileSymbolsList(vfsSymbols, ownerType, memberName, project)
            if (isResolvableTarget(resolved)) return resolved
            if (fallback == null && resolved != null) fallback = resolved
        }

        // Builtin catalog fallback
        TcBuiltinCatalog.findMember(ownerTypeName, memberName)?.let { builtinMember ->
            val builtinOwner = TcBuiltinCatalog.findType(ownerTypeName)
            return when (builtinMember) {
                is TcResolvedMember.Variable -> TcBuiltinDocElement(
                    manager = PsiManager.getInstance(project),
                    variableSymbol = builtinMember.variable,
                    ownerType = builtinOwner,
                )
                is TcResolvedMember.Member -> TcBuiltinDocElement(
                    manager = PsiManager.getInstance(project),
                    ownerType = builtinOwner,
                )
                is TcResolvedMember.EnumValue -> TcBuiltinDocElement(
                    manager = PsiManager.getInstance(project),
                    ownerType = builtinOwner,
                )
            }
        }

        return fallback
    }

    private fun materializeResolvedMember(
        ownerTypeName: String,
        resolved: TcResolvedMember,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        val ownerType = TcSymbolService.getInstance(project).findType(resolved.declaringTypeName)
            ?: TcSymbolService.getInstance(project).findType(ownerTypeName)

        if (ownerType?.isBuiltin == true || resolved.location?.filePath == TcBuiltinCatalog.BUILTIN_FILE_PATH) {
            return when (resolved) {
                is TcResolvedMember.Variable -> TcBuiltinDocElement(
                    manager = PsiManager.getInstance(project),
                    variableSymbol = resolved.variable,
                    ownerType = ownerType,
                )
                else -> TcBuiltinDocElement(
                    manager = PsiManager.getInstance(project),
                    typeSymbol = ownerType,
                )
            }
        }

        return when (resolved) {
            is TcResolvedMember.Variable -> materializeSymbolLocation(
                name = resolved.variable.name,
                location = resolved.variable.location,
                variableSymbol = resolved.variable,
                ownerType = ownerType,
                currentFile = currentFile,
                project = project,
            )
            is TcResolvedMember.Member -> materializeSymbolLocation(
                name = resolved.member.name,
                location = resolved.member.location,
                memberSymbol = resolved.member,
                ownerType = ownerType,
                currentFile = currentFile,
                project = project,
            )
            is TcResolvedMember.EnumValue -> materializeSymbolLocation(
                name = resolved.enumValue.name,
                location = resolved.enumValue.location,
                enumValueSymbol = resolved.enumValue,
                ownerType = ownerType,
                currentFile = currentFile,
                project = project,
            )
        }
    }

    private fun findUnqualifiedGlobalAcrossProject(
        name: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        var fallback: PsiElement? = null
        val symbolService = TcSymbolService.getInstance(project)
        symbolService.findUnqualifiedGlobalVariable(name)?.let { globalVar ->
            if (globalVar.location == null && TcBuiltinCatalog.findConstant(name) != null) {
                return TcBuiltinDocElement(PsiManager.getInstance(project), variableSymbol = globalVar)
            }
            val ownerGvl = globalVar.ownerName?.let { symbolService.findGvl(it) }
            val materialized = materializeSymbolLocation(
                name = globalVar.name,
                location = globalVar.location,
                variableSymbol = globalVar,
                ownerType = ownerGvl,
                currentFile = currentFile,
                project = project,
            )
            if (isResolvableTarget(materialized)) return materialized
            if (fallback == null) fallback = materialized
        }

        // VFS fallback (ensuring qualified_only GVLs are excluded)
        val vfsSymbols = collectVfsFileSymbols(project, currentFile)
        for (fs in vfsSymbols) {
            val gvlsByLower = fs.types.filter { it.kind == TcSymbolKind.GVL }
                .associateBy { it.name.lowercase(Locale.ROOT) }
            val singleGvl = if (gvlsByLower.size == 1) gvlsByLower.values.first() else null
            for (g in fs.globalVariables) {
                val owner = g.ownerName?.lowercase(Locale.ROOT)?.let { gvlsByLower[it] } ?: singleGvl
                if (owner?.qualifiedOnly == true) continue
                if (g.name.equals(name, ignoreCase = true)) {
                    val materialized = materializeSymbolLocation(
                        name = g.name,
                        location = g.location,
                        variableSymbol = g,
                        ownerType = owner,
                        currentFile = currentFile,
                        project = project,
                    )
                    if (isResolvableTarget(materialized)) return materialized
                    if (fallback == null) fallback = materialized
                }
            }
        }
        return fallback
    }

    private fun findUnqualifiedEnumAcrossProject(
        name: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        var fallback: PsiElement? = null
        val symbolService = TcSymbolService.getInstance(project)
        symbolService.findUnqualifiedEnumValue(name)?.let { enumVal ->
            val ownerEnum = symbolService.findType(enumVal.ownerEnumName)
            val materialized = materializeSymbolLocation(
                name = enumVal.name,
                location = enumVal.location,
                enumValueSymbol = enumVal,
                ownerType = ownerEnum,
                currentFile = currentFile,
                project = project,
            )
            if (isResolvableTarget(materialized)) return materialized
            if (fallback == null) fallback = materialized
        }

        val vfsSymbols = collectVfsFileSymbols(project, currentFile)
        for (fs in vfsSymbols) {
            for (t in fs.types) {
                if (t.kind != TcSymbolKind.ENUM || t.qualifiedOnly) continue
                val ev = t.enumValues.firstOrNull { it.name.equals(name, ignoreCase = true) }
                if (ev != null) {
                    val materialized = materializeSymbolLocation(
                        name = ev.name,
                        location = ev.location,
                        enumValueSymbol = ev,
                        ownerType = t,
                        currentFile = currentFile,
                        project = project,
                    )
                    if (isResolvableTarget(materialized)) return materialized
                    if (fallback == null) fallback = materialized
                }
            }
        }
        return fallback
    }

    private fun findProjectTypeTarget(
        name: String,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        var fallback: PsiElement? = null
        val symbolService = TcSymbolService.getInstance(project)
        val fromService = symbolService.findType(name)
        if (fromService != null && !fromService.isBuiltin) {
            val materialized = materializeSymbolLocation(
                name = fromService.name,
                location = fromService.location,
                typeSymbol = fromService,
                currentFile = currentFile,
                project = project,
            )
            if (isResolvableTarget(materialized)) return materialized
            if (fallback == null) fallback = materialized
        }

        val vfsSymbols = collectVfsFileSymbols(project, currentFile)
        val fromVfs = findTypeInFileSymbolsList(vfsSymbols, name)
        if (fromVfs != null) {
            val materialized = materializeSymbolLocation(
                name = fromVfs.name,
                location = fromVfs.location,
                typeSymbol = fromVfs,
                currentFile = currentFile,
                project = project,
            )
            if (isResolvableTarget(materialized)) return materialized
            if (fallback == null) fallback = materialized
        }
        return fallback
    }

    private fun isResolvableTarget(element: PsiElement?): Boolean =
        element != null && (element !is TcResolvedSymbolElement || (element.targetFile != null && element.targetFile.isValid))

    // -------------------------------------------------------------------------
    // Materializing Target PsiElement (Same-File / Cross-File .st / Cross-File .Tc*)
    // -------------------------------------------------------------------------

    private fun materializeSymbolLocation(
        name: String,
        location: TcSymbolLocation?,
        typeSymbol: TcTypeSymbol? = null,
        memberSymbol: TcMemberSymbol? = null,
        variableSymbol: TcVariableSymbol? = null,
        enumValueSymbol: TcEnumValueSymbol? = null,
        ownerType: TcTypeSymbol? = null,
        currentFile: PsiFile,
        project: Project,
    ): PsiElement? {
        val targetPath = location?.filePath ?: typeSymbol?.filePath
        if (targetPath == TcBuiltinCatalog.BUILTIN_FILE_PATH) {
            return TcBuiltinDocElement(
                manager = PsiManager.getInstance(project),
                typeSymbol = typeSymbol,
                variableSymbol = variableSymbol,
                ownerType = ownerType,
            )
        }

        if (targetPath.isNullOrBlank()) return null

        val currentPath = resolvePsiFilePath(currentFile)
        if (currentPath != null && sameNormalizedPath(currentPath, targetPath)) {
            if (currentFile is StFile) {
                findPsiDeclarationInStFile(
                    stFile = currentFile,
                    name = name,
                    offset = location?.textOffset,
                    ownerName = ownerType?.name ?: memberSymbol?.ownerName ?: variableSymbol?.ownerName ?: enumValueSymbol?.ownerEnumName,
                )?.let { return it }
            }
        }

        val targetVf = findVirtualFile(project, targetPath)
        if (targetVf != null && TcVirtualStFile.normalizePath(targetVf.path).endsWith(".st", ignoreCase = true)) {
            val targetPsi = PsiManager.getInstance(project).findFile(targetVf)
            if (targetPsi is StFile) {
                findPsiDeclarationInStFile(
                    stFile = targetPsi,
                    name = name,
                    offset = location?.textOffset,
                    ownerName = ownerType?.name ?: memberSymbol?.ownerName ?: variableSymbol?.ownerName ?: enumValueSymbol?.ownerEnumName,
                )?.let { return it }
            }
        }

        return TcResolvedSymbolElement(
            manager = PsiManager.getInstance(project),
            targetFile = targetVf,
            location = location,
            typeSymbol = typeSymbol,
            memberSymbol = memberSymbol,
            variableSymbol = variableSymbol,
            enumValueSymbol = enumValueSymbol,
            ownerTypeSymbol = ownerType,
        )
    }

    private fun findPsiDeclarationInStFile(
        stFile: StFile,
        name: String,
        offset: Int?,
        ownerName: String?,
    ): StNamedElement? {
        if (offset != null && offset >= 0 && offset < stFile.textLength) {
            val atOffset = PsiTreeUtil.findElementOfClassAtOffset(stFile, offset, StNamedElement::class.java, false)
            if (atOffset != null && atOffset.name.equals(name, ignoreCase = true)) {
                return atOffset
            }
        }
        val allNamed = PsiTreeUtil.collectElementsOfType(stFile, StNamedElement::class.java)
        if (!ownerName.isNullOrBlank()) {
            val ownedMatch = allNamed.firstOrNull { candidate ->
                candidate.name.equals(name, ignoreCase = true) && isOwnedBy(candidate, ownerName)
            }
            if (ownedMatch != null) return ownedMatch
        }
        return allNamed.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private fun isOwnedBy(element: PsiElement, ownerName: String): Boolean {
        val parentPou = PsiTreeUtil.getParentOfType(
            element,
            StProgramDecl::class.java,
            StFunctionBlockDecl::class.java,
            StFunctionDecl::class.java,
            StInterfaceDecl::class.java,
            StTypeDefinition::class.java,
        )
        return parentPou?.name.equals(ownerName, ignoreCase = true)
    }

    // -------------------------------------------------------------------------
    // Same-File PSI Helpers
    // -------------------------------------------------------------------------

    private fun findEnclosingPou(context: PsiElement): StNamedElement? =
        PsiTreeUtil.getParentOfType(
            context,
            StFunctionBlockDecl::class.java,
            StProgramDecl::class.java,
            StFunctionDecl::class.java,
            StInterfaceDecl::class.java,
        )

    private fun findVarInPou(pou: StNamedElement, name: String): StVarNameDecl? = when (pou) {
        is StFunctionBlockDecl -> findVarInBlocks(pou.varBlockList, name)
        is StProgramDecl -> findVarInBlocks(pou.varBlockList, name)
        is StFunctionDecl -> findVarInBlocks(pou.varBlockList, name)
        else -> null
    }

    private fun findVarInBlocks(varBlocks: List<StVarBlock>, name: String): StVarNameDecl? {
        for (block in varBlocks) {
            for (decl in block.varDeclList) {
                for (varName in decl.varNameDeclList) {
                    if (varName.name.equals(name, ignoreCase = true)) {
                        return varName
                    }
                }
            }
        }
        return null
    }

    private fun findMemberInPouPsi(pou: StNamedElement, name: String): StNamedElement? = when (pou) {
        is StFunctionBlockDecl -> {
            pou.methodDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: pou.propertyDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: pou.actionDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
        is StProgramDecl -> {
            pou.methodDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: pou.propertyDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: pou.actionDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
        is StInterfaceDecl -> {
            pou.methodDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: pou.propertyDeclList.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
        else -> null
    }

    private fun findDirectMemberInPsiDecl(decl: StNamedElement, memberName: String): StNamedElement? = when (decl) {
        is StFunctionBlockDecl -> {
            findVarInBlocksForMemberAccess(decl.varBlockList, memberName)
                ?: findMemberInPouPsi(decl, memberName)
        }
        is StProgramDecl -> {
            findVarInBlocksForMemberAccess(decl.varBlockList, memberName)
                ?: findMemberInPouPsi(decl, memberName)
        }
        is StInterfaceDecl -> findMemberInPouPsi(decl, memberName)
        is StStructTypeDef -> findVarInVarDecls(decl.varDeclList, memberName)
        is StUnionTypeDef -> findVarInVarDecls(decl.varDeclList, memberName)
        is StEnumTypeDef -> decl.enumValueList.firstOrNull { it.name.equals(memberName, ignoreCase = true) }
        else -> null
    }

    private fun findVarInBlocksForMemberAccess(varBlocks: List<StVarBlock>, name: String): StVarNameDecl? {
        for (block in varBlocks) {
            val headerText = block.varBlockHeader.text.uppercase(Locale.ROOT)
            if (headerText.startsWith("VAR_TEMP") || headerText.startsWith("VAR_EXTERNAL")) continue
            for (decl in block.varDeclList) {
                for (varName in decl.varNameDeclList) {
                    if (varName.name.equals(name, ignoreCase = true)) {
                        return varName
                    }
                }
            }
        }
        return null
    }

    private fun findVarInVarDecls(varDecls: List<StVarDecl>, name: String): StVarNameDecl? {
        for (decl in varDecls) {
            for (varName in decl.varNameDeclList) {
                if (varName.name.equals(name, ignoreCase = true)) {
                    return varName
                }
            }
        }
        return null
    }

    private fun findTopLevelTypeInStFile(stFile: StFile, name: String): StNamedElement? {
        val children = stFile.children
        for (child in children) {
            when (child) {
                is StProgramDecl,
                is StFunctionBlockDecl,
                is StFunctionDecl,
                is StInterfaceDecl,
                -> {
                    if (child.name.equals(name, ignoreCase = true)) {
                        return child
                    }
                }
                is StTypeDeclBlock -> {
                    for (typeDef in PsiTreeUtil.getChildrenOfTypeAsList(child, StTypeDefinition::class.java)) {
                        if (typeDef.name.equals(name, ignoreCase = true)) {
                            return typeDef
                        }
                    }
                }
            }
        }
        return null
    }

    private fun findUnqualifiedGlobalInStFile(stFile: StFile, name: String): StVarNameDecl? {
        for (varBlock in PsiTreeUtil.getChildrenOfTypeAsList(stFile, StVarBlock::class.java)) {
            val headerText = varBlock.varBlockHeader.text.uppercase(Locale.ROOT)
            if (!headerText.startsWith("VAR_GLOBAL")) continue
            if (hasQualifiedOnlyPragma(varBlock.pragmaList)) continue
            findVarInBlocks(listOf(varBlock), name)?.let { return it }
        }
        return null
    }

    private fun findUnqualifiedEnumValueInStFile(stFile: StFile, name: String): StEnumValue? {
        for (typeBlock in PsiTreeUtil.getChildrenOfTypeAsList(stFile, StTypeDeclBlock::class.java)) {
            val blockQualifiedOnly = hasQualifiedOnlyPragma(typeBlock.pragmaList)
            for (enumDef in PsiTreeUtil.getChildrenOfTypeAsList(typeBlock, StEnumTypeDef::class.java)) {
                if (blockQualifiedOnly || hasQualifiedOnlyPragma(enumDef.pragmaList)) continue
                enumDef.enumValueList.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
            }
        }
        return null
    }

    private fun hasQualifiedOnlyPragma(pragmas: List<StPragma>): Boolean =
        pragmas.any { QUALIFIED_ONLY_PRAGMA.matches(it.text.trim()) }

    private fun extractExtendsTypeName(decl: StNamedElement): String? = when (decl) {
        is StFunctionBlockDecl -> decl.extendsClause?.qualifiedName?.text?.trim()?.takeIf { it.isNotEmpty() }
        is StStructTypeDef -> decl.extendsClause?.qualifiedName?.text?.trim()?.takeIf { it.isNotEmpty() }
        is StInterfaceDecl -> decl.interfaceExtendsClause?.qualifiedNameList?.firstOrNull()?.text?.trim()?.takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun extractImplementsTypeNames(decl: StNamedElement): List<String> = when (decl) {
        is StFunctionBlockDecl -> decl.implementsClause?.qualifiedNameList?.mapNotNull {
            it.text?.trim()?.takeIf(String::isNotEmpty)
        }.orEmpty()
        is StInterfaceDecl -> decl.interfaceExtendsClause?.qualifiedNameList?.drop(1)?.mapNotNull {
            it.text?.trim()?.takeIf(String::isNotEmpty)
        }.orEmpty()
        else -> emptyList()
    }

    // -------------------------------------------------------------------------
    // VFS & Open-Editor Fallback Indexing (Supports Light Tests & Unsaved Buffers)
    // -------------------------------------------------------------------------

    private fun collectVfsFileSymbols(project: Project, currentFile: PsiFile): List<TcFileSymbols> {
        val result = LinkedHashMap<String, TcFileSymbols>()
        val symbolService = TcSymbolService.getInstance(project)

        // 1. Live open TcStFileEditors take highest precedence
        for (openEditor in TcOpenEditorRegistry.getInstance(project).getAllOpenEditors()) {
            val path = openEditor.backingFilePath
            val key = TcVirtualStFile.pathLookupKey(path)
            val text = openEditor.getStDocument().text
            val model = openEditor.getOriginalModel()
            val gvlQualifiedOnly = (model as? de.podolak.tools.twincat.st.model.TcGvlModel)?.qualifiedOnly ?: false
            result[key] = TcSymbolIndex.indexStText(
                stText = text,
                filePath = path,
                fileKind = openEditor.getVirtualStFile().fileKind,
                objectNameHint = model.name,
                qualifiedOnlyHint = gvlQualifiedOnly,
            )
        }

        // 2. Project VFS files via FileTypeIndex (covers temp:// light fixtures too)
        if (!DumbService.isDumb(project)) {
            val scope = GlobalSearchScope.projectScope(project)
            val fileTypes = listOf(StFileType, TcPouFileType, TcDutFileType, TcGvlFileType)
            for (ft in fileTypes) {
                val files = try {
                    FileTypeIndex.getFiles(ft, scope)
                } catch (_: IndexNotReadyException) {
                    emptyList()
                }
                for (vf in files) {
                    if (!vf.isValid || vf.isDirectory) continue
                    val normalized = TcVirtualStFile.normalizePath(vf.path)
                    val key = TcVirtualStFile.pathLookupKey(normalized)
                    if (key in result) continue

                    // Skip if already indexed in TcSymbolService with matching stamp
                    val fromService = symbolService.getFileSymbols(normalized)
                    if (fromService != null) {
                        result[key] = fromService
                        continue
                    }

                    indexVirtualFile(project, vf, normalized)?.let { indexed ->
                        result[key] = indexed
                    }
                }
            }
        }

        // 3. Also scan sibling/ancestor VFS directory of currentFile (handles tempDirFixture & loose folders)
        val anchorVf = TcVirtualStFile.resolveBackingFile(currentFile)
            ?: currentFile.virtualFile
            ?: currentFile.originalFile.virtualFile
        val scanRoot = anchorVf?.parent?.parent ?: anchorVf?.parent
        if (scanRoot != null && scanRoot.isValid && scanRoot.isDirectory) {
            var visitedCount = 0
            VfsUtilCore.visitChildrenRecursively(
                scanRoot,
                object : VirtualFileVisitor<Unit>(VirtualFileVisitor.limit(4)) {
                    override fun visitFile(vf: VirtualFile): Boolean {
                        if (++visitedCount > 250) return false
                        if (!vf.isValid || vf.isDirectory) return true
                        val fileName = vf.name
                        if (TcFileKind.fromFileName(fileName) == null &&
                            !fileName.endsWith(".st", ignoreCase = true)
                        ) {
                            return true
                        }
                        val normalized = TcVirtualStFile.normalizePath(vf.path)
                        val key = TcVirtualStFile.pathLookupKey(normalized)
                        if (key !in result) {
                            val fromService = symbolService.getFileSymbols(normalized)
                            if (fromService != null) {
                                result[key] = fromService
                            } else {
                                indexVirtualFile(project, vf, normalized)?.let { indexed ->
                                    result[key] = indexed
                                }
                            }
                        }
                        return true
                    }
                },
            )
        }

        // Exclude currentFile if already handled by same-file PSI
        val currentPath = resolvePsiFilePath(currentFile)
        if (currentPath != null) {
            result.remove(TcVirtualStFile.pathLookupKey(currentPath))
        }

        return result.values.toList()
    }

    private fun indexVirtualFile(project: Project, vf: VirtualFile, normalizedPath: String): TcFileSymbols? {
        val kind = TcFileKind.fromFileName(vf.name)
        return try {
            if (kind != null) {
                val bytes = vf.contentsToByteArray()
                TcSymbolIndex.indexXmlBytes(bytes, filePath = normalizedPath, modificationStamp = vf.modificationStamp)
            } else if (vf.name.endsWith(".st", ignoreCase = true)) {
                val psi = PsiManager.getInstance(project).findFile(vf)
                val text = psi?.text ?: String(vf.contentsToByteArray(), StandardCharsets.UTF_8)
                TcSymbolIndex.indexStText(
                    stText = text,
                    filePath = normalizedPath,
                    fileKind = null,
                    modificationStamp = vf.modificationStamp,
                )
            } else {
                null
            }
        } catch (_: IOException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun findTypeInFileSymbolsList(list: List<TcFileSymbols>, name: String): TcTypeSymbol? {
        val trimmed = name.trim()
        val simple = if ('.' in trimmed) trimmed.substringAfterLast('.') else trimmed
        for (fs in list) {
            fs.types.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { return it }
        }
        if (simple != trimmed) {
            for (fs in list) {
                fs.types.firstOrNull { it.name.equals(simple, ignoreCase = true) }?.let { return it }
            }
        }
        return null
    }

    private fun resolveMemberInFileSymbolsList(
        list: List<TcFileSymbols>,
        owner: TcTypeSymbol,
        memberName: String,
        project: Project,
    ): PsiElement? {
        val visited = HashSet<String>()
        val queue = ArrayDeque<TcTypeSymbol>()
        queue.addLast(owner)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current.name.lowercase(Locale.ROOT))) continue

            current.variables.firstOrNull {
                it.scope != TcVarScope.VAR_TEMP &&
                    it.scope != TcVarScope.VAR_EXTERNAL &&
                    it.name.equals(memberName, ignoreCase = true)
            }?.let { variable ->
                val targetVf = variable.location?.filePath?.let { findVirtualFile(project, it) }
                return TcResolvedSymbolElement(
                    manager = PsiManager.getInstance(project),
                    targetFile = targetVf,
                    location = variable.location,
                    variableSymbol = variable,
                    ownerTypeSymbol = current,
                )
            }

            current.members.firstOrNull { it.name.equals(memberName, ignoreCase = true) }?.let { member ->
                val targetVf = member.location?.filePath?.let { findVirtualFile(project, it) }
                return TcResolvedSymbolElement(
                    manager = PsiManager.getInstance(project),
                    targetFile = targetVf,
                    location = member.location,
                    memberSymbol = member,
                    ownerTypeSymbol = current,
                )
            }

            current.enumValues.firstOrNull { it.name.equals(memberName, ignoreCase = true) }?.let { ev ->
                val targetVf = ev.location?.filePath?.let { findVirtualFile(project, it) }
                return TcResolvedSymbolElement(
                    manager = PsiManager.getInstance(project),
                    targetFile = targetVf,
                    location = ev.location,
                    enumValueSymbol = ev,
                    ownerTypeSymbol = current,
                )
            }

            current.extendsType?.let { baseName ->
                findTypeInFileSymbolsList(list, baseName)?.let { queue.addLast(it) }
            }
            current.implementsTypes.forEach { ifaceName ->
                findTypeInFileSymbolsList(list, ifaceName)?.let { queue.addLast(it) }
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Utility Helpers
    // -------------------------------------------------------------------------

    private fun unwrapAliasAndModifiers(
        rawTypeName: String,
        currentFile: PsiFile,
        project: Project,
    ): String {
        var current = unwrapTypeName(rawTypeName)
        if (current.isEmpty()) return ""
        val visited = HashSet<String>()
        while (visited.add(current.lowercase(Locale.ROOT))) {
            val sameFileAlias = if (currentFile is StFile) {
                findTopLevelTypeInStFile(currentFile, current) as? StAliasTypeDef
            } else {
                null
            }
            if (sameFileAlias != null) {
                val nextTarget = sameFileAlias.typeRef?.text?.let(::unwrapTypeName) ?: break
                if (nextTarget.isEmpty()) break
                current = nextTarget
                continue
            }
            val serviceAlias = TcSymbolService.getInstance(project).findType(current)
                ?.takeIf { it.kind == TcSymbolKind.ALIAS }
            if (serviceAlias != null) {
                val nextTarget = serviceAlias.aliasTarget?.let(::unwrapTypeName) ?: break
                if (nextTarget.isEmpty()) break
                current = nextTarget
                continue
            }
            break
        }
        return current
    }

    internal fun unwrapTypeName(rawTypeName: String): String {
        var current = normalizeTypeText(rawTypeName)
        while (true) {
            val match = POINTER_OR_REF_PREFIX.find(current)
            if (match != null) {
                current = current.substring(match.range.last + 1).trim()
                continue
            }
            val arr = stripSingleArrayPrefix(current)
            if (arr != null && arr != current) {
                current = arr.trim()
                continue
            }
            break
        }
        val parenIdx = current.indexOf('(')
        if (parenIdx > 0) {
            val base = current.substring(0, parenIdx).trim()
            if (base.isNotEmpty()) current = base
        }
        return current
    }

    private fun stripSinglePointerOrRef(typeText: String): String {
        val trimmed = normalizeTypeText(typeText)
        val match = POINTER_OR_REF_PREFIX.find(trimmed)
        return if (match != null) {
            trimmed.substring(match.range.last + 1).trim()
        } else {
            trimmed
        }
    }

    private fun stripSingleArrayPrefix(typeText: String): String? {
        val trimmed = normalizeTypeText(typeText)
        if (!trimmed.startsWith("ARRAY", ignoreCase = true)) return trimmed
        var i = 5
        while (i < trimmed.length && trimmed[i].isWhitespace()) i++
        if (i >= trimmed.length || trimmed[i] != '[') return trimmed
        var depth = 0
        while (i < trimmed.length) {
            when (trimmed[i]) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        i++
                        break
                    }
                }
            }
            i++
        }
        if (depth != 0) return trimmed
        while (i < trimmed.length && trimmed[i].isWhitespace()) i++
        if (i + 2 > trimmed.length || !trimmed.regionMatches(i, "OF", 0, 2, ignoreCase = true)) return trimmed
        i += 2
        while (i < trimmed.length && trimmed[i].isWhitespace()) i++
        return if (i < trimmed.length) trimmed.substring(i) else trimmed
    }

    private fun normalizeTypeText(raw: String): String =
        raw.trim().replace(WHITESPACE_REGEX, " ")

    private fun isSuperReceiver(expr: StExpr): Boolean = when (expr) {
        is StSuperExpr -> true
        is StDerefExpr -> expr.expr is StSuperExpr
        is StParenExpr -> expr.expr?.let(::isSuperReceiver) == true
        else -> false
    }

    internal fun findDirectIdentifierChild(element: PsiElement): PsiElement? {
        var child = element.firstChild
        while (child != null) {
            if (child.node?.elementType == StTokenTypes.IDENTIFIER) {
                return child
            }
            child = child.nextSibling
        }
        return null
    }

    private fun isBuiltinOperatorToken(type: IElementType): Boolean =
        type == StTokenTypes.KW_ADR || type == StTokenTypes.KW_REF || type == StTokenTypes.KW_SIZEOF

    private fun isBuiltinTypeToken(type: IElementType): Boolean =
        type == StTokenTypes.BUILTIN_TYPE || type == StTokenTypes.KW_STRING || type == StTokenTypes.KW_WSTRING

    internal fun resolvePsiFilePath(psiFile: PsiFile): String? {
        TcVirtualStFile.resolveBackingPath(psiFile)?.let { return it }
        val vf = psiFile.virtualFile ?: psiFile.originalFile.virtualFile ?: return null
        return TcVirtualStFile.normalizePath(vf.path)
    }

    private fun sameNormalizedPath(a: String, b: String): Boolean =
        TcVirtualStFile.pathLookupKey(a) == TcVirtualStFile.pathLookupKey(b)

    internal fun findVirtualFile(project: Project, rawPath: String): VirtualFile? {
        val normalized = TcVirtualStFile.normalizePath(rawPath)
        if (normalized.isEmpty()) return null

        fun VirtualFile?.takeIfUsable(): VirtualFile? =
            this?.takeIf { it.isValid && (!it.isInLocalFileSystem || it.exists()) }

        TcOpenEditorRegistry.getInstance(project).getEditor(normalized)?.backingFile.takeIfUsable()?.let { return it }
        TcEditorRegistry.getInstance(project).getPrimaryEditorByPath(normalized)?.backingFile.takeIfUsable()?.let { return it }

        LocalFileSystem.getInstance().findFileByPath(normalized).takeIfUsable()?.let { return it }
        VirtualFileManager.getInstance().findFileByUrl("temp://$normalized").takeIfUsable()?.let { return it }
        VirtualFileManager.getInstance().findFileByUrl("file://$normalized").takeIfUsable()?.let { return it }

        if (!DumbService.isDumb(project)) {
            val targetKey = TcVirtualStFile.pathLookupKey(normalized)
            val scope = GlobalSearchScope.allScope(project)
            for (ft in listOf(TcPouFileType, TcDutFileType, TcGvlFileType, StFileType)) {
                val files = try {
                    FileTypeIndex.getFiles(ft, scope)
                } catch (_: IndexNotReadyException) {
                    emptyList()
                }
                for (vf in files) {
                    if (vf.takeIfUsable() != null && TcVirtualStFile.pathLookupKey(vf.path) == targetKey) {
                        return vf
                    }
                }
            }
        }
        return null
    }

    private fun computeLineCol1Based(text: String, offset: Int): Pair<Int, Int> {
        val clamped = offset.coerceIn(0, text.length)
        var line = 1
        var col = 1
        for (i in 0 until clamped) {
            if (text[i] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
        }
        return line to col
    }
}
