package de.podolak.tools.twincat.st.actions

import com.intellij.ide.IdeView
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.project.PlcProjParser
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.settings.TcSettingsService
import java.awt.Component
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.Icon
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Single selectable template kind option shown in a TwinCAT "New File" wizard dialog.
 */
data class TcWizardKindOption<K : Enum<K>>(
    val kind: K,
    val displayName: String,
    val icon: Icon,
    val namePlaceholder: String = "",
)

/**
 * Validated user input collected from a TwinCAT "New File" wizard dialog.
 */
data class TcNewFileRequest<K : Enum<K>>(
    val name: String,
    val kind: K,
    val returnType: String = TcFileTemplates.DEFAULT_RETURN_TYPE,
    val extendsType: String? = null,
    val aliasBaseType: String = TcFileTemplates.DEFAULT_ALIAS_BASE_TYPE,
)

/**
 * Base action for TwinCAT 3.1 "New → TwinCAT POU / DUT / GVL" file wizards.
 *
 * Shared workflow:
 * 1. Resolves the target directory from [LangDataKeys.IDE_VIEW] or [CommonDataKeys.VIRTUAL_FILE].
 * 2. Presents a [DialogWrapper] with IEC 61131-3 identifier validation, kind selection,
 *    optional kind-specific fields, and case-insensitive duplicate-file checking.
 * 3. Reads [de.podolak.tools.twincat.st.settings.TcSettingsState.defaultProductVersion] safely (falling back to
 *    [TcFileTemplates.DEFAULT_PRODUCT_VERSION] if settings are unavailable).
 * 4. Writes the serialized TwinCAT XML file via IntelliJ VFS inside [WriteCommandAction.runWriteCommandAction].
 * 5. Discovers the enclosing `.plcproj` via [TcProjectService.findProjectForFile] (with ancestor fallback),
 *    registers `<Compile Include>` / `<Folder Include>` via [PlcProjParser.addCompileInclude], refreshes
 *    the `.plcproj` [VirtualFile] and [TcProjectService], and opens the newly created file in [FileEditorManager].
 */
abstract class TcNewFileActionBase<K : Enum<K>>(
    actionText: String,
    actionDescription: String,
    actionIcon: Icon,
) : DumbAwareAction(actionText, actionDescription, actionIcon) {

    /** Canonical TwinCAT file kind (`.TcPOU`, `.TcDUT`, or `.TcGVL`). */
    abstract val fileKind: TcFileKind

    /** Dialog window title shown when creating a file with this action. */
    abstract val dialogTitle: String

    /** Ordered list of selectable kinds shown in the wizard dialog. */
    abstract val kindOptions: List<TcWizardKindOption<K>>

    /** Initial kind pre-selected in the wizard dialog. */
    open val defaultKind: K
        get() = kindOptions.first().kind

    /** Returns `true` if [kind] displays and requires a return type field (e.g., `FUNCTION`). */
    open fun supportsReturnType(kind: K): Boolean = false

    /** Returns `true` if [kind] displays an optional `EXTENDS` base type field (e.g., `FUNCTION_BLOCK`). */
    open fun supportsExtendsType(kind: K): Boolean = false

    /** Returns `true` if [kind] displays and requires a base type field (e.g., `ALIAS` DUT). */
    open fun supportsAliasBaseType(kind: K): Boolean = false

    /** Builds the TwinCAT [TcObjectModel] from the validated wizard [request] and [productVersion]. */
    abstract fun buildModel(request: TcNewFileRequest<K>, productVersion: String): TcObjectModel

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val targetDir = if (project != null) resolveTargetDirectoryForUpdate(e) else null
        e.presentation.isEnabledAndVisible = project != null && targetDir != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val ideView = e.getData(LangDataKeys.IDE_VIEW)
        val targetDir = resolveTargetDirectoryForAction(e, ideView) ?: return

        val dialog = TcNewFileDialog(
            project = project,
            dialogTitle = dialogTitle,
            fileKind = fileKind,
            targetDir = targetDir,
            kindOptions = kindOptions,
            defaultKind = defaultKind,
            supportsReturnType = ::supportsReturnType,
            supportsExtendsType = ::supportsExtendsType,
            supportsAliasBaseType = ::supportsAliasBaseType,
        )

        if (!dialog.showAndGet()) return

        val request = dialog.buildRequest()
        val productVersion = resolveDefaultProductVersion()
        val model = try {
            buildModel(request, productVersion)
        } catch (ex: IllegalArgumentException) {
            Messages.showErrorDialog(project, ex.message ?: "Invalid TwinCAT file parameters.", dialogTitle)
            return
        }

        createAndOpenFile(project, targetDir, model, ideView)
    }

    /**
     * Validates a wizard [request] against IEC 61131-3 identifier rules, optional type fields,
     * and optional duplicate-file detection in [targetDir].
     *
     * Returns `null` when valid, or an error message describing the first invalid field.
     */
    internal fun validateRequest(request: TcNewFileRequest<K>, targetDir: Path? = null): String? {
        val nameError = TcFileTemplates.validateIdentifier(request.name)
        if (nameError != null) return nameError

        if (targetDir != null) {
            val fileName = TcFileTemplates.fileNameFor(request.name, fileKind)
            val existing = TcFileTemplates.findExistingChildIgnoreCase(targetDir, fileName)
            if (existing != null) {
                return "File '${existing.fileName}' already exists in '${targetDir.fileName ?: targetDir}'."
            }
        }

        if (supportsReturnType(request.kind) && request.returnType.isBlank()) {
            return "Return type must not be empty (e.g., BOOL, DINT, LREAL)."
        }

        val extendsValue = request.extendsType?.trim().orEmpty()
        if (supportsExtendsType(request.kind) && extendsValue.isNotEmpty()) {
            val extError = TcFileTemplates.validateQualifiedIdentifier(extendsValue)
            if (extError != null) {
                return "Invalid EXTENDS base type '$extendsValue': $extError"
            }
        }

        if (supportsAliasBaseType(request.kind) && request.aliasBaseType.isBlank()) {
            return "Base type must not be empty (e.g., DINT, LREAL, STRING(80))."
        }

        return null
    }

    private fun createAndOpenFile(
        project: Project,
        targetDir: VirtualFile,
        model: TcObjectModel,
        ideView: IdeView?,
    ) {
        val fileName = TcFileTemplates.fileNameFor(model)
        val bytes = TcFileTemplates.renderBytes(model)

        var createdVFile: VirtualFile? = null
        var creationError: Throwable? = null

        WriteCommandAction.runWriteCommandAction(
            project,
            "Create TwinCAT ${fileKind.name} '$fileName'",
            null,
            Runnable {
                try {
                    if (hasExistingFile(targetDir, fileName)) {
                        creationError = FileAlreadyExistsException(
                            fileName,
                            null,
                            "TwinCAT file '$fileName' already exists in '${targetDir.name}'.",
                        )
                        return@Runnable
                    }
                    val vFile = targetDir.createChildData(this@TcNewFileActionBase, fileName)
                    vFile.setBinaryContent(bytes)
                    createdVFile = vFile
                } catch (t: Throwable) {
                    creationError = t
                }
            },
        )

        val failure = creationError
        if (failure != null) {
            LOG.warn("Failed to create TwinCAT file '$fileName' in '${targetDir.path}'", failure)
            Messages.showErrorDialog(
                project,
                failure.message ?: "Failed to create '$fileName'.",
                dialogTitle,
            )
            return
        }

        val vFile = createdVFile ?: return

        val newFilePath = try {
            vFile.toNioPath().toAbsolutePath().normalize()
        } catch (_: UnsupportedOperationException) {
            null
        }

        if (newFilePath != null) {
            registerInEnclosingPlcProj(project, newFilePath)
        }

        if (ideView != null) {
            val psiFile = PsiManager.getInstance(project).findFile(vFile)
            if (psiFile != null) {
                ideView.selectElement(psiFile)
            }
        }

        FileEditorManager.getInstance(project).openFile(vFile, true)
    }

    private fun registerInEnclosingPlcProj(project: Project, newFilePath: Path) {
        val projectService = TcProjectService.getInstance(project)
        val discoveredInfo = projectService.findProjectForFile(newFilePath)
        val plcProjPath: Path? = discoveredInfo
            ?.plcProjPath
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
            ?: TcFileTemplates.findEnclosingPlcProj(newFilePath)

        if (plcProjPath != null && Files.isRegularFile(plcProjPath)) {
            val relativePath = TcFileTemplates.computeRelativePlcProjPath(plcProjPath, newFilePath)
            if (relativePath != null) {
                try {
                    val registered = PlcProjParser.addCompileInclude(plcProjPath, relativePath)
                    if (registered) {
                        val plcProjVFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(plcProjPath)
                        plcProjVFile?.refresh(false, false)
                    }
                } catch (ex: Exception) {
                    LOG.warn("Failed to register '$relativePath' in TwinCAT .plcproj '$plcProjPath'", ex)
                }
            }
        }

        projectService.refresh()
    }

    private class TcNewFileDialog<K : Enum<K>>(
        project: Project,
        dialogTitle: String,
        private val fileKind: TcFileKind,
        private val targetDir: VirtualFile,
        kindOptions: List<TcWizardKindOption<K>>,
        defaultKind: K,
        private val supportsReturnType: (K) -> Boolean,
        private val supportsExtendsType: (K) -> Boolean,
        private val supportsAliasBaseType: (K) -> Boolean,
    ) : DialogWrapper(project, true) {

        private val hasReturnTypeOption = kindOptions.any { supportsReturnType(it.kind) }
        private val hasExtendsTypeOption = kindOptions.any { supportsExtendsType(it.kind) }
        private val hasAliasBaseTypeOption = kindOptions.any { supportsAliasBaseType(it.kind) }

        private val nameField = JBTextField(28)
        private val kindCombo = JComboBox(
            DefaultComboBoxModel<TcWizardKindOption<K>>().apply {
                for (option in kindOptions) {
                    addElement(option)
                }
            },
        ).apply {
            renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                    val option = value as? TcWizardKindOption<*>
                    if (option != null) {
                        text = option.displayName
                        icon = option.icon
                    }
                    return this
                }
            }
            val initialIndex = kindOptions.indexOfFirst { it.kind == defaultKind }.coerceAtLeast(0)
            selectedIndex = initialIndex
        }

        private val returnTypeLabel = JLabel("Return type:")
        private val returnTypeField = JBTextField(TcFileTemplates.DEFAULT_RETURN_TYPE, 20)

        private val extendsTypeLabel = JLabel("Extends (optional):")
        private val extendsTypeField = JBTextField(20).apply {
            emptyText.setText("e.g., FB_BaseUnit")
        }

        private val aliasBaseTypeLabel = JLabel("Base type:")
        private val aliasBaseTypeField = JBTextField(TcFileTemplates.DEFAULT_ALIAS_BASE_TYPE, 20)

        private val targetFilePreviewLabel = JBLabel("", UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER)
        private lateinit var rootPanel: JPanel

        init {
            title = dialogTitle
            setOKButtonText("Create")
            kindCombo.addActionListener { updateDynamicFields() }
            nameField.document.addDocumentListener(
                object : DocumentListener {
                    override fun insertUpdate(e: DocumentEvent?) = updateTargetFilePreview()
                    override fun removeUpdate(e: DocumentEvent?) = updateTargetFilePreview()
                    override fun changedUpdate(e: DocumentEvent?) = updateTargetFilePreview()
                },
            )
            init()
        }

        override fun createCenterPanel(): JComponent {
            val builder = FormBuilder.createFormBuilder()
                .addLabeledComponent(JLabel("Name:"), nameField, 1, false)
                .addLabeledComponent(JLabel("Kind:"), kindCombo, 1, false)

            if (hasReturnTypeOption) {
                builder.addLabeledComponent(returnTypeLabel, returnTypeField, 1, false)
            }
            if (hasExtendsTypeOption) {
                builder.addLabeledComponent(extendsTypeLabel, extendsTypeField, 1, false)
            }
            if (hasAliasBaseTypeOption) {
                builder.addLabeledComponent(aliasBaseTypeLabel, aliasBaseTypeField, 1, false)
            }

            rootPanel = builder
                .addComponent(targetFilePreviewLabel, 6)
                .panel
                .apply {
                    border = JBUI.Borders.empty(4, 2)
                }

            updateDynamicFields()
            return rootPanel
        }

        override fun getPreferredFocusedComponent(): JComponent = nameField

        override fun doValidate(): ValidationInfo? {
            val rawName = nameField.text.trim()
            val nameError = TcFileTemplates.validateIdentifier(rawName)
            if (nameError != null) {
                return ValidationInfo(nameError, nameField)
            }

            val candidateFileName = TcFileTemplates.fileNameFor(rawName, fileKind)
            if (hasExistingFile(targetDir, candidateFileName)) {
                return ValidationInfo(
                    "File '$candidateFileName' already exists in '${targetDir.name}'.",
                    nameField,
                )
            }

            val selectedKind = selectedOption().kind

            if (supportsReturnType(selectedKind) && returnTypeField.text.trim().isEmpty()) {
                return ValidationInfo(
                    "Return type must not be empty (e.g., BOOL, DINT, LREAL).",
                    returnTypeField,
                )
            }

            val extendsText = extendsTypeField.text.trim()
            if (supportsExtendsType(selectedKind) && extendsText.isNotEmpty()) {
                val extError = TcFileTemplates.validateQualifiedIdentifier(extendsText)
                if (extError != null) {
                    return ValidationInfo(extError, extendsTypeField)
                }
            }

            if (supportsAliasBaseType(selectedKind) && aliasBaseTypeField.text.trim().isEmpty()) {
                return ValidationInfo(
                    "Base type must not be empty (e.g., DINT, LREAL, STRING(80)).",
                    aliasBaseTypeField,
                )
            }

            return null
        }

        fun buildRequest(): TcNewFileRequest<K> {
            val selectedKind = selectedOption().kind
            return TcNewFileRequest(
                name = nameField.text.trim(),
                kind = selectedKind,
                returnType = returnTypeField.text.trim().ifEmpty { TcFileTemplates.DEFAULT_RETURN_TYPE },
                extendsType = extendsTypeField.text.trim().takeIf { it.isNotEmpty() },
                aliasBaseType = aliasBaseTypeField.text.trim().ifEmpty { TcFileTemplates.DEFAULT_ALIAS_BASE_TYPE },
            )
        }

        @Suppress("UNCHECKED_CAST")
        private fun selectedOption(): TcWizardKindOption<K> =
            kindCombo.selectedItem as TcWizardKindOption<K>

        private fun updateDynamicFields() {
            val selected = selectedOption()
            if (selected.namePlaceholder.isNotEmpty()) {
                nameField.emptyText.setText(selected.namePlaceholder)
            }

            if (hasReturnTypeOption) {
                val visible = supportsReturnType(selected.kind)
                returnTypeLabel.isVisible = visible
                returnTypeField.isVisible = visible
                returnTypeField.isEnabled = visible
            }
            if (hasExtendsTypeOption) {
                val visible = supportsExtendsType(selected.kind)
                extendsTypeLabel.isVisible = visible
                extendsTypeField.isVisible = visible
                extendsTypeField.isEnabled = visible
            }
            if (hasAliasBaseTypeOption) {
                val visible = supportsAliasBaseType(selected.kind)
                aliasBaseTypeLabel.isVisible = visible
                aliasBaseTypeField.isVisible = visible
                aliasBaseTypeField.isEnabled = visible
            }

            updateTargetFilePreview()

            if (::rootPanel.isInitialized) {
                rootPanel.revalidate()
                rootPanel.repaint()
                if (isShowing) {
                    pack()
                }
            }
        }

        private fun updateTargetFilePreview() {
            val typed = nameField.text.trim()
            val sampleName = typed.ifEmpty { selectedOption().namePlaceholder.ifEmpty { "NewObject" } }
            val previewFileName = TcFileTemplates.fileNameFor(sampleName, fileKind)
            targetFilePreviewLabel.text = "Target file: ${targetDir.name}/$previewFileName"
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(TcNewFileActionBase::class.java)

        /**
         * Safely reads [de.podolak.tools.twincat.st.settings.TcSettingsState.defaultProductVersion] from
         * [TcSettingsService], falling back to [TcFileTemplates.DEFAULT_PRODUCT_VERSION] when
         * the IntelliJ application or settings service is unavailable.
         */
        internal fun resolveDefaultProductVersion(): String =
            runCatching {
                ApplicationManager.getApplication()
                    ?.getService(TcSettingsService::class.java)
                    ?.currentState
                    ?.defaultProductVersion
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }.getOrNull() ?: TcFileTemplates.DEFAULT_PRODUCT_VERSION

        internal fun resolveTargetDirectoryForUpdate(e: AnActionEvent): VirtualFile? {
            val ideDir = e.getData(LangDataKeys.IDE_VIEW)
                ?.directories
                ?.firstOrNull()
                ?.virtualFile
            val candidate = ideDir ?: resolveDirectoryFromVirtualFile(e.getData(CommonDataKeys.VIRTUAL_FILE))
            return candidate?.takeIf { isValidWritableLocalDirectory(it) }
        }

        private fun resolveTargetDirectoryForAction(e: AnActionEvent, ideView: IdeView?): VirtualFile? {
            val ideDir = ideView?.orChooseDirectory?.virtualFile
            val candidate = ideDir ?: resolveDirectoryFromVirtualFile(e.getData(CommonDataKeys.VIRTUAL_FILE))
            return candidate?.takeIf { isValidWritableLocalDirectory(it) }
        }

        private fun resolveDirectoryFromVirtualFile(file: VirtualFile?): VirtualFile? {
            if (file == null || !file.isValid) return null
            return if (file.isDirectory) file else file.parent
        }

        private fun isValidWritableLocalDirectory(dir: VirtualFile): Boolean =
            dir.isValid && dir.isDirectory && dir.isWritable && dir.isInLocalFileSystem

        internal fun hasExistingFile(targetDir: VirtualFile, fileName: String): Boolean {
            if (targetDir.children?.any { it.name.equals(fileName, ignoreCase = true) } == true) {
                return true
            }
            if (targetDir.isInLocalFileSystem) {
                val nioDir = runCatching { targetDir.toNioPath() }.getOrNull()
                if (nioDir != null && TcFileTemplates.findExistingChildIgnoreCase(nioDir, fileName) != null) {
                    return true
                }
            }
            return false
        }
    }
}
