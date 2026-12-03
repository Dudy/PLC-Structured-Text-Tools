package de.podolak.tools.twincat.st.resolve

import com.intellij.lang.documentation.AbstractDocumentationProvider
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import de.podolak.tools.twincat.st.editor.TcVirtualStFile
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcEnumValueSymbol
import de.podolak.tools.twincat.st.index.TcMemberSymbol
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.index.TcTypeSymbol
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.index.TcVariableSymbol
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeDeclBlock
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import java.util.Locale

/**
 * [AbstractDocumentationProvider] rendering Quick-Doc (`Ctrl+Q`) HTML and hover Quick-Navigate
 * summaries for TwinCAT 3.1 Structured Text POUs, interfaces, methods, properties, actions,
 * DUTs (`STRUCT`, `UNION`, `ENUM`, `ALIAS`), GVLs, variables, enum values, and [TcBuiltinCatalog]
 * built-in function blocks, functions, elementary types, and constants.
 */
class StDocumentationProvider : AbstractDocumentationProvider() {

    override fun getCustomDocumentationElement(
        editor: Editor,
        file: PsiFile,
        contextElement: PsiElement?,
        targetOffset: Int,
    ): PsiElement? {
        val context = contextElement ?: return null
        val parent = context.parent
        if (parent is StNamedElement && parent.nameIdentifier === context) {
            return parent
        }
        return StReferenceResolver.resolveAtLeaf(context)
    }

    override fun getQuickNavigateInfo(element: PsiElement?, originalElement: PsiElement?): String? {
        val target = unwrapTarget(element) ?: return null
        return when (target) {
            is TcBuiltinDocElement -> buildBuiltinQuickInfo(target)
            is TcResolvedSymbolElement -> buildResolvedQuickInfo(target)
            is StProgramDecl -> formatSourceSuffix("PROGRAM ${target.name ?: "<unnamed>"}", target.containingFile)
            is StFunctionBlockDecl -> {
                val sig = buildString {
                    append("FUNCTION_BLOCK ")
                    appendModifiers(target.pouModifierList.map { it.text })
                    append(target.name ?: "<unnamed>")
                    target.extendsClause?.qualifiedName?.text?.let { append(" EXTENDS ").append(it) }
                    val impls = target.implementsClause?.qualifiedNameList?.map { it.text }.orEmpty()
                    if (impls.isNotEmpty()) append(" IMPLEMENTS ").append(impls.joinToString(", "))
                }
                formatSourceSuffix(sig, target.containingFile)
            }
            is StFunctionDecl -> {
                val ret = target.returnTypeClause?.typeRef?.text?.trim()
                val sig = buildString {
                    append("FUNCTION ")
                    appendModifiers(target.pouModifierList.map { it.text })
                    append(target.name ?: "<unnamed>")
                    if (!ret.isNullOrBlank()) append(" : ").append(ret)
                }
                formatSourceSuffix(sig, target.containingFile)
            }
            is StInterfaceDecl -> {
                val exts = target.interfaceExtendsClause?.qualifiedNameList?.map { it.text }.orEmpty()
                val sig = buildString {
                    append("INTERFACE ")
                    append(target.name ?: "<unnamed>")
                    if (exts.isNotEmpty()) append(" EXTENDS ").append(exts.joinToString(", "))
                }
                formatSourceSuffix(sig, target.containingFile)
            }
            is StMethodDecl -> {
                val owner = findEnclosingTypeName(target)
                val ret = target.returnTypeClause?.typeRef?.text?.trim()
                val sig = buildString {
                    append("METHOD ")
                    appendModifiers(target.pouModifierList.map { it.text })
                    if (owner != null) append(owner).append('.')
                    append(target.name ?: "<unnamed>")
                    if (!ret.isNullOrBlank()) append(" : ").append(ret)
                }
                formatSourceSuffix(sig, target.containingFile)
            }
            is StPropertyDecl -> {
                val owner = findEnclosingTypeName(target)
                val ret = target.returnTypeClause?.typeRef?.text?.trim()
                val sig = buildString {
                    append("PROPERTY ")
                    appendModifiers(target.pouModifierList.map { it.text })
                    if (owner != null) append(owner).append('.')
                    append(target.name ?: "<unnamed>")
                    if (!ret.isNullOrBlank()) append(" : ").append(ret)
                }
                formatSourceSuffix(sig, target.containingFile)
            }
            is StActionDecl -> {
                val owner = findEnclosingTypeName(target)
                val sig = if (owner != null) "ACTION $owner.${target.name}" else "ACTION ${target.name}"
                formatSourceSuffix(sig, target.containingFile)
            }
            is StStructTypeDef -> formatSourceSuffix("TYPE ${target.name} : STRUCT", target.containingFile)
            is StUnionTypeDef -> formatSourceSuffix("TYPE ${target.name} : UNION", target.containingFile)
            is StEnumTypeDef -> formatSourceSuffix("TYPE ${target.name} : ENUM", target.containingFile)
            is StAliasTypeDef -> {
                val aliasTarget = target.typeRef?.text?.trim().orEmpty()
                formatSourceSuffix("TYPE ${target.name} : $aliasTarget", target.containingFile)
            }
            is StEnumValue -> {
                val enumName = PsiTreeUtil.getParentOfType(target, StEnumTypeDef::class.java)?.name
                val sig = if (enumName != null) "$enumName.${target.name}" else target.name.orEmpty()
                formatSourceSuffix(sig, target.containingFile)
            }
            is StVarNameDecl -> buildVarQuickInfo(target)
            else -> null
        }
    }

    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): String? {
        val target = unwrapTarget(element) ?: return null
        return when (target) {
            is TcBuiltinDocElement -> generateBuiltinDoc(target)
            is TcResolvedSymbolElement -> generateResolvedSymbolDoc(target)
            is StProgramDecl -> generatePsiPouDoc(target)
            is StFunctionBlockDecl -> generatePsiPouDoc(target)
            is StFunctionDecl -> generatePsiPouDoc(target)
            is StInterfaceDecl -> generatePsiInterfaceDoc(target)
            is StMethodDecl -> generatePsiMethodDoc(target)
            is StPropertyDecl -> generatePsiPropertyDoc(target)
            is StActionDecl -> generatePsiActionDoc(target)
            is StStructTypeDef -> generatePsiStructDoc(target)
            is StUnionTypeDef -> generatePsiUnionDoc(target)
            is StEnumTypeDef -> generatePsiEnumDoc(target)
            is StAliasTypeDef -> generatePsiAliasDoc(target)
            is StEnumValue -> generatePsiEnumValueDoc(target)
            is StVarNameDecl -> generatePsiVarDoc(target)
            else -> null
        }
    }

    // -------------------------------------------------------------------------
    // Built-in Catalog Documentation
    // -------------------------------------------------------------------------

    private fun buildBuiltinQuickInfo(element: TcBuiltinDocElement): String {
        val variable = element.variableSymbol
        val owner = element.ownerType
        if (variable != null) {
            return if (owner != null) {
                "${variable.scope.name} ${owner.name}.${variable.name} : ${variable.typeName}"
            } else {
                "VAR_GLOBAL CONSTANT ${variable.name} : ${variable.typeName}" +
                    (variable.initialValue?.let { " := $it" }.orEmpty())
            }
        }
        val type = element.typeSymbol ?: return ""
        return when (type.kind) {
            TcSymbolKind.BUILTIN_FB -> "FUNCTION_BLOCK ${type.name} (Built-in)"
            TcSymbolKind.BUILTIN_FUNCTION -> {
                val params = type.inputParameters.joinToString(", ") { "${it.name} : ${it.typeName}" }
                "FUNCTION ${type.name}($params) : ${type.returnType ?: "VOID"}"
            }
            TcSymbolKind.BUILTIN_TYPE -> "TYPE ${type.name} (Elementary Type)"
            TcSymbolKind.STRUCT -> "TYPE ${type.name} : STRUCT (Built-in)"
            TcSymbolKind.ALIAS -> "TYPE ${type.name} : ${type.aliasTarget ?: "ANY"} (Built-in)"
            else -> type.name
        }
    }

    private fun generateBuiltinDoc(element: TcBuiltinDocElement): String? {
        val variable = element.variableSymbol
        val owner = element.ownerType
        if (variable != null) {
            val def = buildString {
                if (owner != null) {
                    append(variable.scope.name).append(' ')
                    append(owner.name).append('.').append(variable.name)
                } else {
                    append("VAR_GLOBAL ")
                    if (variable.isConstant) append("CONSTANT ")
                    append(variable.name)
                }
                append(" : ").append(variable.typeName)
                variable.initialValue?.let { append(" := ").append(it) }
            }
            return renderHtmlDoc(
                definition = def,
                content = variable.documentation,
                sections = buildList {
                    if (owner != null) add("Declared in" to esc(owner.name))
                    add("Scope" to esc(variable.scope.name))
                    add("Library" to esc(variable.ownerName ?: "Built-in TwinCAT"))
                },
            )
        }

        val type = element.typeSymbol ?: return null
        return generateTypeSymbolDoc(type, sourceLabel = "TwinCAT Built-in Catalog")
    }

    // -------------------------------------------------------------------------
    // Cross-File Resolved Symbol Documentation
    // -------------------------------------------------------------------------

    private fun buildResolvedQuickInfo(element: TcResolvedSymbolElement): String {
        val fileLabel = element.targetFile?.name ?: extractFileName(element.location?.filePath)
        element.memberSymbol?.let { m ->
            val sig = buildString {
                append(m.kind.name).append(' ')
                if (!m.accessModifier.isNullOrBlank()) append(m.accessModifier).append(' ')
                append(m.ownerName).append('.').append(m.name)
                if (!m.returnType.isNullOrBlank()) append(" : ").append(m.returnType)
            }
            return if (fileLabel.isNotEmpty()) "$sig ($fileLabel)" else sig
        }
        element.variableSymbol?.let { v ->
            val sig = buildString {
                append(v.scope.name).append(' ')
                if (v.isConstant) append("CONSTANT ")
                if (!v.ownerName.isNullOrBlank()) append(v.ownerName).append('.')
                append(v.name).append(" : ").append(v.typeName)
                v.initialValue?.let { append(" := ").append(it) }
            }
            return if (fileLabel.isNotEmpty()) "$sig ($fileLabel)" else sig
        }
        element.enumValueSymbol?.let { ev ->
            val sig = "${ev.ownerEnumName}.${ev.name}" +
                (ev.explicitValue?.let { " := $it" }.orEmpty())
            return if (fileLabel.isNotEmpty()) "$sig ($fileLabel)" else sig
        }
        element.typeSymbol?.let { t ->
            val sig = formatTypeSignature(t)
            return if (fileLabel.isNotEmpty()) "$sig ($fileLabel)" else sig
        }
        return element.name
    }

    private fun generateResolvedSymbolDoc(element: TcResolvedSymbolElement): String? {
        val sourceLabel = element.targetFile?.name ?: extractFileName(element.location?.filePath)
        element.memberSymbol?.let { m ->
            return generateMemberSymbolDoc(m, sourceLabel)
        }
        element.variableSymbol?.let { v ->
            return generateVariableSymbolDoc(v, sourceLabel)
        }
        element.enumValueSymbol?.let { ev ->
            return generateEnumValueSymbolDoc(ev, sourceLabel)
        }
        element.typeSymbol?.let { t ->
            return generateTypeSymbolDoc(t, sourceLabel)
        }
        return null
    }

    private fun generateTypeSymbolDoc(type: TcTypeSymbol, sourceLabel: String): String {
        val def = formatTypeSignature(type)
        val sections = mutableListOf<Pair<String, String>>()

        when (type.kind) {
            TcSymbolKind.PROGRAM,
            TcSymbolKind.FUNCTION_BLOCK,
            TcSymbolKind.FUNCTION,
            TcSymbolKind.INTERFACE,
            TcSymbolKind.BUILTIN_FB,
            TcSymbolKind.BUILTIN_FUNCTION,
            -> {
                val inputs = type.inputParameters
                val outputs = type.outputParameters
                val inOuts = type.inOutParameters
                if (inputs.isNotEmpty()) sections.add("Inputs" to formatVariableListHtml(inputs))
                if (outputs.isNotEmpty()) sections.add("Outputs" to formatVariableListHtml(outputs))
                if (inOuts.isNotEmpty()) sections.add("In/Out" to formatVariableListHtml(inOuts))
                if (type.returnType != null) sections.add("Returns" to "<code>${esc(type.returnType)}</code>")
                if (type.members.isNotEmpty()) {
                    val memberSummary = type.members.joinToString("<br/>") { m ->
                        val ret = m.returnType?.let { " : $it" }.orEmpty()
                        "<code>${esc(m.kind.name)} ${esc(m.name)}${esc(ret)}</code>"
                    }
                    sections.add("Members" to memberSummary)
                }
            }
            TcSymbolKind.STRUCT, TcSymbolKind.UNION -> {
                if (type.variables.isNotEmpty()) {
                    sections.add("Fields" to formatVariableListHtml(type.variables))
                }
            }
            TcSymbolKind.ENUM -> {
                if (type.enumValues.isNotEmpty()) {
                    val valuesHtml = type.enumValues.joinToString("<br/>") { ev ->
                        val valPart = ev.explicitValue?.let { " := $it" }.orEmpty()
                        "<code>${esc(ev.name)}${esc(valPart)}</code>"
                    }
                    sections.add("Values" to valuesHtml)
                }
                if (type.qualifiedOnly) {
                    sections.add("Attributes" to "<code>{attribute 'qualified_only'}</code>")
                }
            }
            TcSymbolKind.GVL -> {
                if (type.qualifiedOnly) {
                    sections.add("Attributes" to "<code>{attribute 'qualified_only'}</code>")
                }
                if (type.variables.isNotEmpty()) {
                    sections.add("Globals" to formatVariableListHtml(type.variables.take(20)))
                }
            }
            TcSymbolKind.ALIAS -> {
                type.aliasTarget?.let { sections.add("Target Type" to "<code>${esc(it)}</code>") }
            }
            else -> Unit
        }

        if (sourceLabel.isNotBlank()) {
            sections.add("Source" to esc(sourceLabel))
        }

        return renderHtmlDoc(
            definition = def,
            content = type.documentation,
            sections = sections,
        )
    }

    private fun generateMemberSymbolDoc(member: TcMemberSymbol, sourceLabel: String): String {
        val def = buildString {
            append(member.kind.name).append(' ')
            if (!member.accessModifier.isNullOrBlank()) append(member.accessModifier).append(' ')
            append(member.ownerName).append('.').append(member.name)
            if (!member.returnType.isNullOrBlank()) append(" : ").append(member.returnType)
        }
        val sections = mutableListOf<Pair<String, String>>()
        val inputs = member.inputParameters
        val outputs = member.outputParameters
        val inOuts = member.inOutParameters
        if (inputs.isNotEmpty()) sections.add("Inputs" to formatVariableListHtml(inputs))
        if (outputs.isNotEmpty()) sections.add("Outputs" to formatVariableListHtml(outputs))
        if (inOuts.isNotEmpty()) sections.add("In/Out" to formatVariableListHtml(inOuts))
        if (member.kind == TcSymbolKind.PROPERTY) {
            val accessors = listOfNotNull(
                if (member.hasGetter) "GET" else null,
                if (member.hasSetter) "SET" else null,
            )
            if (accessors.isNotEmpty()) {
                sections.add("Accessors" to "<code>${accessors.joinToString(", ")}</code>")
            }
        }
        if (!member.returnType.isNullOrBlank()) {
            sections.add("Returns" to "<code>${esc(member.returnType)}</code>")
        }
        sections.add("Declared in" to "<code>${esc(member.ownerName)}</code>")
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))

        return renderHtmlDoc(def, member.documentation, sections)
    }

    private fun generateVariableSymbolDoc(variable: TcVariableSymbol, sourceLabel: String): String {
        val def = buildString {
            append(variable.scope.name).append(' ')
            if (variable.isConstant) append("CONSTANT ")
            if (variable.isRetain) append("RETAIN ")
            append(variable.name).append(" : ").append(variable.typeName)
            variable.directAddress?.let { append(" AT ").append(it) }
            variable.initialValue?.let { append(" := ").append(it) }
        }
        val sections = mutableListOf<Pair<String, String>>()
        sections.add("Scope" to "<code>${esc(variable.scope.name)}</code>")
        variable.ownerName?.takeIf { it.isNotBlank() }?.let {
            sections.add("Declared in" to "<code>${esc(it)}</code>")
        }
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, variable.documentation, sections)
    }

    private fun generateEnumValueSymbolDoc(ev: TcEnumValueSymbol, sourceLabel: String): String {
        val def = buildString {
            append(ev.ownerEnumName).append('.').append(ev.name)
            ev.explicitValue?.let { append(" := ").append(it) }
        }
        val sections = mutableListOf<Pair<String, String>>()
        sections.add("Enum Type" to "<code>${esc(ev.ownerEnumName)}</code>")
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, null, sections)
    }

    // -------------------------------------------------------------------------
    // Same-File PSI Documentation
    // -------------------------------------------------------------------------

    private fun generatePsiPouDoc(pou: StNamedElement): String {
        val file = pou.containingFile
        val sourceLabel = resolveSourceLabel(file)
        val pouName = pou.name ?: "<unnamed>"
        val docComment = extractLeadingComment(pou)
            ?: findIndexedType(pou)?.documentation

        val (def, varBlocks, members) = when (pou) {
            is StProgramDecl -> Triple(
                buildString {
                    append("PROGRAM ")
                    appendModifiers(pou.pouModifierList.map { it.text })
                    append(pouName)
                },
                pou.varBlockList,
                collectMemberSummaries(pou.methodDeclList, pou.propertyDeclList, pou.actionDeclList),
            )
            is StFunctionBlockDecl -> Triple(
                buildString {
                    append("FUNCTION_BLOCK ")
                    appendModifiers(pou.pouModifierList.map { it.text })
                    append(pouName)
                    pou.extendsClause?.qualifiedName?.text?.let { append(" EXTENDS ").append(it) }
                    val impls = pou.implementsClause?.qualifiedNameList?.map { it.text }.orEmpty()
                    if (impls.isNotEmpty()) append(" IMPLEMENTS ").append(impls.joinToString(", "))
                },
                pou.varBlockList,
                collectMemberSummaries(pou.methodDeclList, pou.propertyDeclList, pou.actionDeclList),
            )
            is StFunctionDecl -> {
                val ret = pou.returnTypeClause?.typeRef?.text?.trim()
                Triple(
                    buildString {
                        append("FUNCTION ")
                        appendModifiers(pou.pouModifierList.map { it.text })
                        append(pouName)
                        if (!ret.isNullOrBlank()) append(" : ").append(ret)
                    },
                    pou.varBlockList,
                    emptyList(),
                )
            }
            else -> Triple(pouName, emptyList(), emptyList())
        }

        val sections = mutableListOf<Pair<String, String>>()
        addVarBlockParamSections(varBlocks, sections)
        if (pou is StFunctionDecl) {
            pou.returnTypeClause?.typeRef?.text?.trim()?.let {
                sections.add("Returns" to "<code>${esc(it)}</code>")
            }
        }
        if (members.isNotEmpty()) {
            sections.add("Members" to members.joinToString("<br/>"))
        }
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, docComment, sections)
    }

    private fun generatePsiInterfaceDoc(iface: StInterfaceDecl): String {
        val exts = iface.interfaceExtendsClause?.qualifiedNameList?.map { it.text }.orEmpty()
        val def = buildString {
            append("INTERFACE ").append(iface.name ?: "<unnamed>")
            if (exts.isNotEmpty()) append(" EXTENDS ").append(exts.joinToString(", "))
        }
        val sections = mutableListOf<Pair<String, String>>()
        val members = collectMemberSummaries(iface.methodDeclList, iface.propertyDeclList, emptyList())
        if (members.isNotEmpty()) sections.add("Members" to members.joinToString("<br/>"))
        val sourceLabel = resolveSourceLabel(iface.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, extractLeadingComment(iface), sections)
    }

    private fun generatePsiMethodDoc(method: StMethodDecl): String {
        val owner = findEnclosingTypeName(method)
        val ret = method.returnTypeClause?.typeRef?.text?.trim()
        val def = buildString {
            append("METHOD ")
            appendModifiers(method.pouModifierList.map { it.text })
            if (owner != null) append(owner).append('.')
            append(method.name ?: "<unnamed>")
            if (!ret.isNullOrBlank()) append(" : ").append(ret)
        }
        val sections = mutableListOf<Pair<String, String>>()
        addVarBlockParamSections(method.varBlockList, sections)
        if (!ret.isNullOrBlank()) sections.add("Returns" to "<code>${esc(ret)}</code>")
        if (owner != null) sections.add("Declared in" to "<code>${esc(owner)}</code>")
        val sourceLabel = resolveSourceLabel(method.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, extractLeadingComment(method), sections)
    }

    private fun generatePsiPropertyDoc(prop: StPropertyDecl): String {
        val owner = findEnclosingTypeName(prop)
        val ret = prop.returnTypeClause?.typeRef?.text?.trim()
        val def = buildString {
            append("PROPERTY ")
            appendModifiers(prop.pouModifierList.map { it.text })
            if (owner != null) append(owner).append('.')
            append(prop.name ?: "<unnamed>")
            if (!ret.isNullOrBlank()) append(" : ").append(ret)
        }
        val sections = mutableListOf<Pair<String, String>>()
        val accessors = listOfNotNull(
            if (prop.propertyGetDeclList.isNotEmpty()) "GET" else null,
            if (prop.propertySetDeclList.isNotEmpty()) "SET" else null,
        )
        if (accessors.isNotEmpty()) sections.add("Accessors" to "<code>${accessors.joinToString(", ")}</code>")
        if (!ret.isNullOrBlank()) sections.add("Returns" to "<code>${esc(ret)}</code>")
        if (owner != null) sections.add("Declared in" to "<code>${esc(owner)}</code>")
        val sourceLabel = resolveSourceLabel(prop.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, extractLeadingComment(prop), sections)
    }

    private fun generatePsiActionDoc(action: StActionDecl): String {
        val owner = findEnclosingTypeName(action)
        val def = if (owner != null) "ACTION $owner.${action.name}" else "ACTION ${action.name}"
        val sections = mutableListOf<Pair<String, String>>()
        if (owner != null) sections.add("Declared in" to "<code>${esc(owner)}</code>")
        val sourceLabel = resolveSourceLabel(action.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, extractLeadingComment(action), sections)
    }

    private fun generatePsiStructDoc(struct: StStructTypeDef): String {
        val def = buildString {
            append("TYPE ").append(struct.name ?: "<unnamed>")
            struct.extendsClause?.qualifiedName?.text?.let { append(" EXTENDS ").append(it) }
            append(" : STRUCT")
        }
        val sections = mutableListOf<Pair<String, String>>()
        if (struct.varDeclList.isNotEmpty()) {
            val fieldsHtml = struct.varDeclList.flatMap { varDecl ->
                val typeText = varDecl.typeRef?.text?.trim().orEmpty()
                val init = varDecl.varInitializerClause?.initializer?.text?.trim()?.let { " := $it" }.orEmpty()
                varDecl.varNameDeclList.map { v ->
                    "<code>${esc(v.name.orEmpty())} : ${esc(typeText)}${esc(init)}</code>"
                }
            }.joinToString("<br/>")
            sections.add("Fields" to fieldsHtml)
        }
        val sourceLabel = resolveSourceLabel(struct.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        val comment = extractLeadingComment(struct) ?: findTypeBlockLeadingComment(struct)
        return renderHtmlDoc(def, comment, sections)
    }

    private fun generatePsiUnionDoc(union: StUnionTypeDef): String {
        val def = "TYPE ${union.name ?: "<unnamed>"} : UNION"
        val sections = mutableListOf<Pair<String, String>>()
        if (union.varDeclList.isNotEmpty()) {
            val fieldsHtml = union.varDeclList.flatMap { varDecl ->
                val typeText = varDecl.typeRef?.text?.trim().orEmpty()
                varDecl.varNameDeclList.map { v ->
                    "<code>${esc(v.name.orEmpty())} : ${esc(typeText)}</code>"
                }
            }.joinToString("<br/>")
            sections.add("Fields" to fieldsHtml)
        }
        val sourceLabel = resolveSourceLabel(union.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        val comment = extractLeadingComment(union) ?: findTypeBlockLeadingComment(union)
        return renderHtmlDoc(def, comment, sections)
    }

    private fun generatePsiEnumDoc(enumDef: StEnumTypeDef): String {
        val def = "TYPE ${enumDef.name ?: "<unnamed>"} : ENUM"
        val sections = mutableListOf<Pair<String, String>>()
        if (enumDef.enumValueList.isNotEmpty()) {
            val valuesHtml = enumDef.enumValueList.joinToString("<br/>") { ev ->
                val valPart = ev.expr?.text?.trim()?.let { " := $it" }.orEmpty()
                "<code>${esc(ev.name.orEmpty())}${esc(valPart)}</code>"
            }
            sections.add("Values" to valuesHtml)
        }
        val sourceLabel = resolveSourceLabel(enumDef.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        val comment = extractLeadingComment(enumDef) ?: findTypeBlockLeadingComment(enumDef)
        return renderHtmlDoc(def, comment, sections)
    }

    private fun generatePsiAliasDoc(alias: StAliasTypeDef): String {
        val target = alias.typeRef?.text?.trim().orEmpty()
        val def = "TYPE ${alias.name ?: "<unnamed>"} : $target"
        val sections = mutableListOf<Pair<String, String>>()
        if (target.isNotEmpty()) sections.add("Target Type" to "<code>${esc(target)}</code>")
        val sourceLabel = resolveSourceLabel(alias.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        val comment = extractLeadingComment(alias) ?: findTypeBlockLeadingComment(alias)
        return renderHtmlDoc(def, comment, sections)
    }

    private fun generatePsiEnumValueDoc(ev: StEnumValue): String {
        val enumName = PsiTreeUtil.getParentOfType(ev, StEnumTypeDef::class.java)?.name
        val valueExpr = ev.expr?.text?.trim()
        val def = buildString {
            if (enumName != null) append(enumName).append('.')
            append(ev.name ?: "<unnamed>")
            if (!valueExpr.isNullOrBlank()) append(" := ").append(valueExpr)
        }
        val sections = mutableListOf<Pair<String, String>>()
        if (enumName != null) sections.add("Enum Type" to "<code>${esc(enumName)}</code>")
        val sourceLabel = resolveSourceLabel(ev.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        val comment = extractLeadingComment(ev) ?: extractTrailingSameLineComment(ev)
        return renderHtmlDoc(def, comment, sections)
    }

    private fun buildVarQuickInfo(varName: StVarNameDecl): String {
        val varDecl = PsiTreeUtil.getParentOfType(varName, StVarDecl::class.java)
        val varBlock = PsiTreeUtil.getParentOfType(varName, StVarBlock::class.java)
        val scopeLabel = resolveVarScopeLabel(varName, varBlock)
        val typeText = varDecl?.typeRef?.text?.trim().orEmpty()
        val initText = varDecl?.varInitializerClause?.initializer?.text?.trim()?.let { " := $it" }.orEmpty()
        val owner = findEnclosingTypeName(varName)
        val sig = buildString {
            append(scopeLabel).append(' ')
            if (owner != null) append(owner).append('.')
            append(varName.name ?: "<unnamed>")
            if (typeText.isNotEmpty()) append(" : ").append(typeText)
            append(initText)
        }
        return formatSourceSuffix(sig, varName.containingFile)
    }

    private fun generatePsiVarDoc(varName: StVarNameDecl): String {
        val varDecl = PsiTreeUtil.getParentOfType(varName, StVarDecl::class.java)
        val varBlock = PsiTreeUtil.getParentOfType(varName, StVarBlock::class.java)
        val scopeLabel = resolveVarScopeLabel(varName, varBlock)
        val typeText = varDecl?.typeRef?.text?.trim().orEmpty()
        val atText = varDecl?.atClause?.text?.trim()?.let { " $it" }.orEmpty()
        val initText = varDecl?.varInitializerClause?.initializer?.text?.trim()?.let { " := $it" }.orEmpty()
        val owner = findEnclosingTypeName(varName)

        val def = buildString {
            append(scopeLabel).append(' ')
            append(varName.name ?: "<unnamed>")
            if (atText.isNotEmpty()) append(atText)
            if (typeText.isNotEmpty()) append(" : ").append(typeText)
            append(initText)
        }

        val comment = varDecl?.let { extractLeadingComment(it) ?: extractTrailingSameLineComment(it) }
        val sections = mutableListOf<Pair<String, String>>()
        sections.add("Scope" to "<code>${esc(scopeLabel)}</code>")
        if (owner != null) sections.add("Declared in" to "<code>${esc(owner)}</code>")
        val sourceLabel = resolveSourceLabel(varName.containingFile)
        if (sourceLabel.isNotBlank()) sections.add("Source" to esc(sourceLabel))
        return renderHtmlDoc(def, comment, sections)
    }

    // -------------------------------------------------------------------------
    // Formatting & Comment Extraction Helpers
    // -------------------------------------------------------------------------

    private fun renderHtmlDoc(
        definition: String,
        content: String?,
        sections: List<Pair<String, String>>,
    ): String = buildString {
        append(DocumentationMarkup.DEFINITION_START)
        append(esc(definition))
        append(DocumentationMarkup.DEFINITION_END)

        if (!content.isNullOrBlank()) {
            append(DocumentationMarkup.CONTENT_START)
            append(esc(content).replace("\n", "<br/>"))
            append(DocumentationMarkup.CONTENT_END)
        }

        if (sections.isNotEmpty()) {
            append(DocumentationMarkup.SECTIONS_START)
            for ((header, valueHtml) in sections) {
                append(DocumentationMarkup.SECTION_HEADER_START)
                append(esc(header)).append(':')
                append(DocumentationMarkup.SECTION_SEPARATOR)
                append(valueHtml)
                append(DocumentationMarkup.SECTION_END)
            }
            append(DocumentationMarkup.SECTIONS_END)
        }
    }

    private fun formatTypeSignature(type: TcTypeSymbol): String = when (type.kind) {
        TcSymbolKind.PROGRAM -> "PROGRAM ${type.name}"
        TcSymbolKind.FUNCTION_BLOCK -> buildString {
            append("FUNCTION_BLOCK ").append(type.name)
            type.extendsType?.let { append(" EXTENDS ").append(it) }
            if (type.implementsTypes.isNotEmpty()) {
                append(" IMPLEMENTS ").append(type.implementsTypes.joinToString(", "))
            }
        }
        TcSymbolKind.FUNCTION -> buildString {
            append("FUNCTION ").append(type.name)
            type.returnType?.let { append(" : ").append(it) }
        }
        TcSymbolKind.INTERFACE -> buildString {
            append("INTERFACE ").append(type.name)
            type.extendsType?.let { append(" EXTENDS ").append(it) }
            if (type.implementsTypes.isNotEmpty()) {
                append(", ").append(type.implementsTypes.joinToString(", "))
            }
        }
        TcSymbolKind.STRUCT -> buildString {
            append("TYPE ").append(type.name)
            type.extendsType?.let { append(" EXTENDS ").append(it) }
            append(" : STRUCT")
        }
        TcSymbolKind.UNION -> "TYPE ${type.name} : UNION"
        TcSymbolKind.ENUM -> "TYPE ${type.name} : ENUM"
        TcSymbolKind.ALIAS -> "TYPE ${type.name} : ${type.aliasTarget ?: "ANY"}"
        TcSymbolKind.GVL -> if (type.qualifiedOnly) "{attribute 'qualified_only'} VAR_GLOBAL ${type.name}" else "VAR_GLOBAL ${type.name}"
        TcSymbolKind.BUILTIN_FB -> "FUNCTION_BLOCK ${type.name} (Built-in)"
        TcSymbolKind.BUILTIN_FUNCTION -> {
            val params = type.inputParameters.joinToString(", ") { "${it.name} : ${it.typeName}" }
            "FUNCTION ${type.name}($params) : ${type.returnType ?: "VOID"}"
        }
        TcSymbolKind.BUILTIN_TYPE -> "TYPE ${type.name} (Elementary Type)"
        else -> type.name
    }

    private fun formatVariableListHtml(vars: List<TcVariableSymbol>): String =
        vars.joinToString("<br/>") { v ->
            val init = v.initialValue?.let { " := $it" }.orEmpty()
            val doc = v.documentation?.takeIf { it.isNotBlank() }?.let { " — ${esc(it)}" }.orEmpty()
            "<code>${esc(v.name)} : ${esc(v.typeName)}${esc(init)}</code>$doc"
        }

    private fun addVarBlockParamSections(
        varBlocks: List<StVarBlock>,
        sections: MutableList<Pair<String, String>>,
    ) {
        val inputs = mutableListOf<String>()
        val outputs = mutableListOf<String>()
        val inOuts = mutableListOf<String>()
        for (block in varBlocks) {
            val header = block.varBlockHeader.text.trim().uppercase(Locale.ROOT)
            val targetList = when {
                header.startsWith("VAR_INPUT") -> inputs
                header.startsWith("VAR_OUTPUT") -> outputs
                header.startsWith("VAR_IN_OUT") -> inOuts
                else -> null
            } ?: continue
            for (varDecl in block.varDeclList) {
                val typeText = varDecl.typeRef?.text?.trim().orEmpty()
                val initText = varDecl.varInitializerClause?.initializer?.text?.trim()?.let { " := $it" }.orEmpty()
                for (varName in varDecl.varNameDeclList) {
                    targetList.add("<code>${esc(varName.name.orEmpty())} : ${esc(typeText)}${esc(initText)}</code>")
                }
            }
        }
        if (inputs.isNotEmpty()) sections.add("Inputs" to inputs.joinToString("<br/>"))
        if (outputs.isNotEmpty()) sections.add("Outputs" to outputs.joinToString("<br/>"))
        if (inOuts.isNotEmpty()) sections.add("In/Out" to inOuts.joinToString("<br/>"))
    }

    private fun collectMemberSummaries(
        methods: List<StMethodDecl>,
        properties: List<StPropertyDecl>,
        actions: List<StActionDecl>,
    ): List<String> {
        val out = mutableListOf<String>()
        for (m in methods) {
            val ret = m.returnTypeClause?.typeRef?.text?.trim()?.let { " : $it" }.orEmpty()
            out.add("<code>METHOD ${esc(m.name.orEmpty())}${esc(ret)}</code>")
        }
        for (p in properties) {
            val ret = p.returnTypeClause?.typeRef?.text?.trim()?.let { " : $it" }.orEmpty()
            out.add("<code>PROPERTY ${esc(p.name.orEmpty())}${esc(ret)}</code>")
        }
        for (a in actions) {
            out.add("<code>ACTION ${esc(a.name.orEmpty())}</code>")
        }
        return out
    }

    private fun resolveVarScopeLabel(varName: StVarNameDecl, varBlock: StVarBlock?): String {
        if (varBlock != null) {
            return varBlock.varBlockHeader.text.trim().replace(Regex("""\s+"""), " ")
        }
        if (PsiTreeUtil.getParentOfType(varName, StStructTypeDef::class.java, StUnionTypeDef::class.java) != null) {
            return "FIELD"
        }
        return TcVarScope.VAR.name
    }

    private fun findEnclosingTypeName(element: PsiElement): String? {
        val owner = PsiTreeUtil.getParentOfType(
            element,
            StMethodDecl::class.java,
            StPropertyDecl::class.java,
            StActionDecl::class.java,
            StFunctionBlockDecl::class.java,
            StProgramDecl::class.java,
            StFunctionDecl::class.java,
            StInterfaceDecl::class.java,
            StStructTypeDef::class.java,
            StUnionTypeDef::class.java,
        )
        return owner?.name
    }

    private fun findIndexedType(pou: StNamedElement): TcTypeSymbol? {
        val name = pou.name ?: return null
        return TcSymbolService.getInstance(pou.project).findType(name)?.takeIf { !it.isBuiltin }
    }

    private fun findTypeBlockLeadingComment(typeDef: PsiElement): String? {
        val typeBlock = PsiTreeUtil.getParentOfType(typeDef, StTypeDeclBlock::class.java) ?: return null
        return extractLeadingComment(typeBlock)
    }

    private fun extractLeadingComment(element: PsiElement): String? {
        val comments = mutableListOf<String>()
        var sibling = element.prevSibling
        var newlineBudget = 1
        while (sibling != null) {
            when (sibling) {
                is PsiWhiteSpace -> {
                    val newlines = sibling.text.count { it == '\n' }
                    if (newlines > newlineBudget + 1) break
                    newlineBudget = 0
                }
                is PsiComment -> {
                    comments.add(0, cleanCommentText(sibling.text))
                    newlineBudget = 1
                }
                else -> {
                    if (sibling.node?.elementType == StTokenTypes.PRAGMA) {
                        sibling = sibling.prevSibling
                        continue
                    }
                    break
                }
            }
            sibling = sibling.prevSibling
        }
        return comments.filter { it.isNotBlank() }.joinToString("\n").takeIf { it.isNotBlank() }
    }

    private fun extractTrailingSameLineComment(element: PsiElement): String? {
        var sibling = element.nextSibling
        while (sibling != null) {
            when (sibling) {
                is PsiWhiteSpace -> {
                    if ('\n' in sibling.text) return null
                }
                is PsiComment -> {
                    return cleanCommentText(sibling.text).takeIf { it.isNotBlank() }
                }
                else -> return null
            }
            sibling = sibling.nextSibling
        }
        return null
    }

    private fun cleanCommentText(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("//") -> trimmed.removePrefix("//").trimStart('/').trim()
            trimmed.startsWith("(*") && trimmed.endsWith("*)") -> {
                val inner = trimmed.removePrefix("(*").removeSuffix("*)")
                inner.lines()
                    .map { line -> line.trim().removePrefix("*").trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
            }
            else -> trimmed
        }
    }

    private fun resolveSourceLabel(file: PsiFile?): String {
        if (file == null) return ""
        val backing = TcVirtualStFile.resolveBackingFile(file)
        if (backing != null) return backing.name
        return file.name
    }

    private fun formatSourceSuffix(signature: String, file: PsiFile?): String {
        val source = resolveSourceLabel(file)
        return if (source.isNotBlank()) "$signature ($source)" else signature
    }

    private fun unwrapTarget(element: PsiElement?): PsiElement? = when (element) {
        is TcProjectedNavigationTarget -> element.targetElement
        else -> element
    }

    private fun extractFileName(filePath: String?): String =
        filePath?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()

    private fun StringBuilder.appendModifiers(modifiers: List<String>) {
        for (mod in modifiers) {
            val trimmed = mod.trim()
            if (trimmed.isNotEmpty()) append(trimmed).append(' ')
        }
    }

    private fun esc(text: String): String = StringUtil.escapeXmlEntities(text)
}
