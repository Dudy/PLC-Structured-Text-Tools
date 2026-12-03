package de.podolak.tools.twincat.st.actions

import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcObjectModel

/**
 * "New → TwinCAT POU (.TcPOU)" wizard action supporting `Program (PRG)`,
 * `Function Block (FB)`, and `Function (FUN)` templates with automatic `.plcproj` registration.
 */
class NewTcPouAction : TcNewFileActionBase<TcPouTemplateKind>(
    actionText = ACTION_TEXT,
    actionDescription = ACTION_DESCRIPTION,
    actionIcon = TcIcons.TC_POU,
) {

    override val fileKind: TcFileKind = TcFileKind.POU

    override val dialogTitle: String = "New TwinCAT POU"

    override val kindOptions: List<TcWizardKindOption<TcPouTemplateKind>> = listOf(
        TcWizardKindOption(
            kind = TcPouTemplateKind.PROGRAM,
            displayName = TcPouTemplateKind.PROGRAM.displayName,
            icon = TcIcons.TC_PRG,
            namePlaceholder = "PRG_Main",
        ),
        TcWizardKindOption(
            kind = TcPouTemplateKind.FUNCTION_BLOCK,
            displayName = TcPouTemplateKind.FUNCTION_BLOCK.displayName,
            icon = TcIcons.TC_FB,
            namePlaceholder = "FB_MyBlock",
        ),
        TcWizardKindOption(
            kind = TcPouTemplateKind.FUNCTION,
            displayName = TcPouTemplateKind.FUNCTION.displayName,
            icon = TcIcons.TC_FUN,
            namePlaceholder = "FC_MyFunction",
        ),
    )

    override fun supportsReturnType(kind: TcPouTemplateKind): Boolean =
        kind == TcPouTemplateKind.FUNCTION

    override fun supportsExtendsType(kind: TcPouTemplateKind): Boolean =
        kind == TcPouTemplateKind.FUNCTION_BLOCK

    override fun buildModel(
        request: TcNewFileRequest<TcPouTemplateKind>,
        productVersion: String,
    ): TcObjectModel = TcFileTemplates.createPouModel(
        name = request.name,
        pouKind = request.kind,
        returnType = request.returnType,
        extendsType = request.extendsType,
        productVersion = productVersion,
    )

    companion object {
        const val ACTION_TEXT: String = "TwinCAT POU (.TcPOU)"
        const val ACTION_DESCRIPTION: String = "Create a new TwinCAT 3.1 Program Organization Unit (.TcPOU)"
    }
}
