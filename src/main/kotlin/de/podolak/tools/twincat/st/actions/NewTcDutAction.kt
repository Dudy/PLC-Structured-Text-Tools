package de.podolak.tools.twincat.st.actions

import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcObjectModel

/**
 * "New → TwinCAT DUT (.TcDUT)" wizard action supporting `Struct`, `Enum`, `Union`, and `Alias`
 * templates with automatic `.plcproj` registration.
 */
class NewTcDutAction : TcNewFileActionBase<TcDutTemplateKind>(
    actionText = ACTION_TEXT,
    actionDescription = ACTION_DESCRIPTION,
    actionIcon = TcIcons.TC_DUT,
) {

    override val fileKind: TcFileKind = TcFileKind.DUT

    override val dialogTitle: String = "New TwinCAT DUT"

    override val kindOptions: List<TcWizardKindOption<TcDutTemplateKind>> = listOf(
        TcWizardKindOption(
            kind = TcDutTemplateKind.STRUCT,
            displayName = TcDutTemplateKind.STRUCT.displayName,
            icon = TcIcons.TC_DUT,
            namePlaceholder = "ST_MyStruct",
        ),
        TcWizardKindOption(
            kind = TcDutTemplateKind.ENUM,
            displayName = TcDutTemplateKind.ENUM.displayName,
            icon = TcIcons.TC_DUT,
            namePlaceholder = "E_MyEnum",
        ),
        TcWizardKindOption(
            kind = TcDutTemplateKind.UNION,
            displayName = TcDutTemplateKind.UNION.displayName,
            icon = TcIcons.TC_DUT,
            namePlaceholder = "U_MyUnion",
        ),
        TcWizardKindOption(
            kind = TcDutTemplateKind.ALIAS,
            displayName = TcDutTemplateKind.ALIAS.displayName,
            icon = TcIcons.TC_DUT,
            namePlaceholder = "T_MyAlias",
        ),
    )

    override fun supportsAliasBaseType(kind: TcDutTemplateKind): Boolean =
        kind == TcDutTemplateKind.ALIAS

    override fun buildModel(
        request: TcNewFileRequest<TcDutTemplateKind>,
        productVersion: String,
    ): TcObjectModel = TcFileTemplates.createDutModel(
        name = request.name,
        dutKind = request.kind,
        baseType = request.aliasBaseType,
        productVersion = productVersion,
    )

    companion object {
        const val ACTION_TEXT: String = "TwinCAT DUT (.TcDUT)"
        const val ACTION_DESCRIPTION: String = "Create a new TwinCAT 3.1 Data Unit Type (.TcDUT)"
    }
}
