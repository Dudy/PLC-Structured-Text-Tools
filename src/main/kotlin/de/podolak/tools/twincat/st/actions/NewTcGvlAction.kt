package de.podolak.tools.twincat.st.actions

import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcObjectModel

/**
 * "New → TwinCAT GVL (.TcGVL)" wizard action supporting `Qualified Only GVL` (default,
 * with `{attribute 'qualified_only'}`) and `Global GVL (Unqualified)` templates with
 * automatic `.plcproj` registration.
 */
class NewTcGvlAction : TcNewFileActionBase<TcGvlTemplateKind>(
    actionText = ACTION_TEXT,
    actionDescription = ACTION_DESCRIPTION,
    actionIcon = TcIcons.TC_GVL,
) {

    override val fileKind: TcFileKind = TcFileKind.GVL

    override val dialogTitle: String = "New TwinCAT GVL"

    override val kindOptions: List<TcWizardKindOption<TcGvlTemplateKind>> = listOf(
        TcWizardKindOption(
            kind = TcGvlTemplateKind.QUALIFIED_ONLY,
            displayName = TcGvlTemplateKind.QUALIFIED_ONLY.displayName,
            icon = TcIcons.TC_GVL,
            namePlaceholder = "GVL_MyGlobals",
        ),
        TcWizardKindOption(
            kind = TcGvlTemplateKind.UNQUALIFIED,
            displayName = TcGvlTemplateKind.UNQUALIFIED.displayName,
            icon = TcIcons.TC_GVL,
            namePlaceholder = "GVL_Global",
        ),
    )

    override val defaultKind: TcGvlTemplateKind = TcGvlTemplateKind.QUALIFIED_ONLY

    override fun buildModel(
        request: TcNewFileRequest<TcGvlTemplateKind>,
        productVersion: String,
    ): TcObjectModel = TcFileTemplates.createGvlModel(
        name = request.name,
        qualifiedOnly = request.kind.qualifiedOnly,
        productVersion = productVersion,
    )

    companion object {
        const val ACTION_TEXT: String = "TwinCAT GVL (.TcGVL)"
        const val ACTION_DESCRIPTION: String = "Create a new TwinCAT 3.1 Global Variable List (.TcGVL)"
    }
}
