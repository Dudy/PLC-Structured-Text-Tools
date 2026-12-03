package de.podolak.tools.twincat.st.editor

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.SortableTreeElement
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeDeclBlock
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarDecl
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import javax.swing.Icon

/**
 * [PsiStructureViewFactory] providing the hierarchical outline for TwinCAT 3.1 Structured Text
 * files (POUs, interfaces, VAR blocks, variables, methods, properties with GET/SET, actions,
 * DUT types, and global variable lists).
 */
class StStructureViewFactory : PsiStructureViewFactory {

    override fun getStructureViewBuilder(psiFile: PsiFile): StructureViewBuilder? {
        if (psiFile !is StFile) return null
        return object : TreeBasedStructureViewBuilder() {
            override fun createStructureViewModel(editor: Editor?): StructureViewModel =
                StStructureViewModel(psiFile, editor)
        }
    }
}

/**
 * [StructureViewModel] for TwinCAT Structured Text files with alphabetical sorting and
 * caret-to-outline synchronization across declarations, members, types, and variables.
 */
class StStructureViewModel(
    psiFile: PsiFile,
    editor: Editor?,
) : StructureViewModelBase(psiFile, editor, StStructureViewElement(psiFile)),
    StructureViewModel.ElementInfoProvider {

    init {
        withSorters(Sorter.ALPHA_SORTER)
        withSuitableClasses(
            StProgramDecl::class.java,
            StFunctionBlockDecl::class.java,
            StFunctionDecl::class.java,
            StInterfaceDecl::class.java,
            StMethodDecl::class.java,
            StPropertyDecl::class.java,
            StPropertyGetDecl::class.java,
            StPropertySetDecl::class.java,
            StActionDecl::class.java,
            StStructTypeDef::class.java,
            StUnionTypeDef::class.java,
            StEnumTypeDef::class.java,
            StAliasTypeDef::class.java,
            StEnumValue::class.java,
            StVarBlock::class.java,
            StVarNameDecl::class.java,
        )
    }

    override fun isAlwaysShowsPlus(element: StructureViewTreeElement): Boolean = false

    override fun isAlwaysLeaf(element: StructureViewTreeElement): Boolean = when (element.value) {
        is StVarNameDecl,
        is StEnumValue,
        is StAliasTypeDef,
        is StActionDecl,
        -> true

        else -> false
    }
}

/**
 * Structure View tree node wrapping a TwinCAT Structured Text [NavigatablePsiElement].
 */
class StStructureViewElement(
    private val element: NavigatablePsiElement,
) : StructureViewTreeElement, SortableTreeElement {

    override fun getValue(): Any = element

    override fun navigate(requestFocus: Boolean) {
        element.navigate(requestFocus)
    }

    override fun canNavigate(): Boolean = element.canNavigate()

    override fun canNavigateToSource(): Boolean = element.canNavigateToSource()

    override fun getAlphaSortKey(): String = when (element) {
        is StFile -> element.name
        is StNamedElement -> element.name.orEmpty()
        is StPropertyGetDecl -> "GET"
        is StPropertySetDecl -> "SET"
        is StVarBlock -> normalizeSpaces(element.varBlockHeader.text)
        is StTypeDeclBlock -> "TYPE"
        else -> element.text.orEmpty()
    }

    override fun getPresentation(): ItemPresentation = when (element) {
        is StFile -> PresentationData(element.name, null, TcIcons.ST_FILE, null)

        is StProgramDecl -> PresentationData(
            element.name ?: "<program>",
            "PROGRAM",
            TcIcons.TC_PRG,
            null,
        )

        is StFunctionBlockDecl -> {
            val location = element.extendsClause?.qualifiedName?.text?.let { "EXTENDS $it" }
                ?: "FUNCTION_BLOCK"
            PresentationData(
                element.name ?: "<function_block>",
                location,
                TcIcons.TC_FB,
                null,
            )
        }

        is StFunctionDecl -> {
            val name = element.name ?: "<function>"
            val returnType = element.returnTypeClause?.typeRef?.text
            val label = if (returnType != null) "$name : $returnType" else name
            PresentationData(label, "FUNCTION", TcIcons.TC_FUN, null)
        }

        is StInterfaceDecl -> {
            val extendsText = element.interfaceExtendsClause?.qualifiedNameList
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString(", ") { it.text }
                ?.let { "EXTENDS $it" }
                ?: "INTERFACE"
            PresentationData(
                element.name ?: "<interface>",
                extendsText,
                TcIcons.TC_POU,
                null,
            )
        }

        is StMethodDecl -> {
            val name = element.name ?: "<method>"
            val returnType = element.returnTypeClause?.typeRef?.text
            val label = if (returnType != null) "$name : $returnType" else name
            val modifiers = element.pouModifierList.joinToString(" ") { it.text }.ifEmpty { "METHOD" }
            PresentationData(label, modifiers, AllIcons.Nodes.Method, null)
        }

        is StPropertyDecl -> {
            val name = element.name ?: "<property>"
            val returnType = element.returnTypeClause?.typeRef?.text
            val label = if (returnType != null) "$name : $returnType" else name
            val modifiers = element.pouModifierList.joinToString(" ") { it.text }.ifEmpty { "PROPERTY" }
            PresentationData(label, modifiers, AllIcons.Nodes.Property, null)
        }

        is StPropertyGetDecl -> {
            val modifiers = element.accessModifierList.joinToString(" ") { it.text }.ifEmpty { null }
            PresentationData("GET", modifiers, AllIcons.Nodes.PropertyRead, null)
        }

        is StPropertySetDecl -> {
            val modifiers = element.accessModifierList.joinToString(" ") { it.text }.ifEmpty { null }
            PresentationData("SET", modifiers, AllIcons.Nodes.PropertyWrite, null)
        }

        is StActionDecl -> PresentationData(
            element.name ?: "<action>",
            "ACTION",
            AllIcons.Nodes.MethodReference,
            null,
        )

        is StTypeDeclBlock -> PresentationData("TYPE", null, TcIcons.TC_DUT, null)

        is StStructTypeDef -> {
            val location = element.extendsClause?.qualifiedName?.text?.let { "STRUCT EXTENDS $it" }
                ?: "STRUCT"
            PresentationData(element.name ?: "<struct>", location, TcIcons.TC_DUT, null)
        }

        is StUnionTypeDef -> PresentationData(
            element.name ?: "<union>",
            "UNION",
            TcIcons.TC_DUT,
            null,
        )

        is StEnumTypeDef -> {
            val name = element.name ?: "<enum>"
            val baseType = element.typeRef?.text
            val label = if (baseType != null) "$name : $baseType" else name
            PresentationData(label, "ENUM", TcIcons.TC_DUT, null)
        }

        is StAliasTypeDef -> {
            val name = element.name ?: "<alias>"
            val targetType = element.typeRef?.text
            val label = if (targetType != null) "$name : $targetType" else name
            PresentationData(label, "ALIAS", TcIcons.TC_DUT, null)
        }

        is StEnumValue -> {
            val name = element.name ?: "<value>"
            val valueText = element.expr?.text
            val label = if (valueText != null) "$name := $valueText" else name
            PresentationData(label, null, AllIcons.Nodes.Constant, null)
        }

        is StVarBlock -> {
            val header = normalizeSpaces(element.varBlockHeader.text)
            val isTopLevelGlobal = isTopLevelGlobalVarBlock(element)
            val location = if (isTopLevelGlobal) "GVL" else null
            PresentationData(header, location, resolveVarBlockIcon(element, isTopLevelGlobal), null)
        }

        is StVarNameDecl -> {
            val name = element.name ?: "<var>"
            val varDecl = element.parent as? StVarDecl
            val typeText = varDecl?.typeRef?.text?.let { normalizeSpaces(it) }
            val label = if (typeText != null) "$name : $typeText" else name
            val location = varDecl?.atClause?.text?.let { normalizeSpaces(it) }
            PresentationData(label, location, resolveVarNameIcon(varDecl), null)
        }

        else -> PresentationData(element.text, null, null, null)
    }

    override fun getChildren(): Array<TreeElement> {
        val children = mutableListOf<TreeElement>()
        when (element) {
            is StFile -> {
                for (child in element.children) {
                    when (child) {
                        is StProgramDecl,
                        is StFunctionBlockDecl,
                        is StFunctionDecl,
                        is StInterfaceDecl,
                        is StMethodDecl,
                        is StPropertyDecl,
                        is StActionDecl,
                        is StVarBlock,
                        -> addIfNavigatable(children, child)

                        is StTypeDeclBlock -> {
                            for (typeDef in child.typeDefinitionList) {
                                addIfNavigatable(children, typeDef)
                            }
                        }
                    }
                }
            }

            is StProgramDecl, is StFunctionBlockDecl -> {
                for (child in element.children) {
                    when (child) {
                        is StVarBlock -> {
                            if (child.varDeclList.isNotEmpty()) {
                                addIfNavigatable(children, child)
                            }
                        }

                        is StMethodDecl,
                        is StPropertyDecl,
                        is StActionDecl,
                        -> addIfNavigatable(children, child)
                    }
                }
            }

            is StFunctionDecl, is StMethodDecl, is StPropertyGetDecl, is StPropertySetDecl -> {
                for (child in element.children) {
                    if (child is StVarBlock && child.varDeclList.isNotEmpty()) {
                        addIfNavigatable(children, child)
                    }
                }
            }

            is StInterfaceDecl -> {
                for (child in element.children) {
                    if (child is StMethodDecl || child is StPropertyDecl) {
                        addIfNavigatable(children, child)
                    }
                }
            }

            is StPropertyDecl -> {
                for (child in element.children) {
                    if (child is StPropertyGetDecl || child is StPropertySetDecl) {
                        addIfNavigatable(children, child)
                    }
                }
            }

            is StTypeDeclBlock -> {
                for (typeDef in element.typeDefinitionList) {
                    addIfNavigatable(children, typeDef)
                }
            }

            is StStructTypeDef -> {
                for (varDecl in element.varDeclList) {
                    for (varName in varDecl.varNameDeclList) {
                        addIfNavigatable(children, varName)
                    }
                }
            }

            is StUnionTypeDef -> {
                for (varDecl in element.varDeclList) {
                    for (varName in varDecl.varNameDeclList) {
                        addIfNavigatable(children, varName)
                    }
                }
            }

            is StEnumTypeDef -> {
                for (enumValue in element.enumValueList) {
                    addIfNavigatable(children, enumValue)
                }
            }

            is StVarBlock -> {
                for (varDecl in element.varDeclList) {
                    for (varName in varDecl.varNameDeclList) {
                        addIfNavigatable(children, varName)
                    }
                }
            }
        }
        return if (children.isEmpty()) TreeElement.EMPTY_ARRAY else children.toTypedArray()
    }

    private fun addIfNavigatable(target: MutableList<TreeElement>, psi: PsiElement) {
        if (psi is NavigatablePsiElement) {
            target.add(StStructureViewElement(psi))
        }
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")

        internal fun normalizeSpaces(text: String): String =
            text.trim().replace(WHITESPACE_REGEX, " ")

        internal fun isTopLevelGlobalVarBlock(varBlock: StVarBlock): Boolean {
            if (varBlock.parent !is StFile) return false
            val keywordType = varBlock.varBlockHeader.node.firstChildNode?.elementType
            return keywordType == StTokenTypes.KW_VAR_GLOBAL
        }

        private fun resolveVarBlockIcon(varBlock: StVarBlock, isTopLevelGlobal: Boolean): Icon {
            if (isTopLevelGlobal) return TcIcons.TC_GVL
            val headerNode = varBlock.varBlockHeader.node
            val keywordType = headerNode.firstChildNode?.elementType
            val isConstant = keywordType == StTokenTypes.KW_VAR_CONSTANT ||
                varBlock.varBlockHeader.varQualifierList.any {
                    it.node.findChildByType(StTokenTypes.KW_CONSTANT) != null
                }
            if (isConstant) return AllIcons.Nodes.Constant
            return when (keywordType) {
                StTokenTypes.KW_VAR_INPUT,
                StTokenTypes.KW_VAR_OUTPUT,
                StTokenTypes.KW_VAR_IN_OUT,
                -> AllIcons.Nodes.Parameter

                else -> AllIcons.Nodes.Variable
            }
        }

        private fun resolveVarNameIcon(varDecl: StVarDecl?): Icon {
            val container = varDecl?.parent
            return when (container) {
                is StStructTypeDef, is StUnionTypeDef -> AllIcons.Nodes.Field
                is StVarBlock -> {
                    val header = container.varBlockHeader
                    val keywordType = header.node.firstChildNode?.elementType
                    val isConstant = keywordType == StTokenTypes.KW_VAR_CONSTANT ||
                        header.varQualifierList.any {
                            it.node.findChildByType(StTokenTypes.KW_CONSTANT) != null
                        }
                    when {
                        isConstant -> AllIcons.Nodes.Constant
                        keywordType == StTokenTypes.KW_VAR_INPUT ||
                            keywordType == StTokenTypes.KW_VAR_OUTPUT ||
                            keywordType == StTokenTypes.KW_VAR_IN_OUT -> AllIcons.Nodes.Parameter
                        else -> AllIcons.Nodes.Variable
                    }
                }
                else -> AllIcons.Nodes.Variable
            }
        }
    }
}
