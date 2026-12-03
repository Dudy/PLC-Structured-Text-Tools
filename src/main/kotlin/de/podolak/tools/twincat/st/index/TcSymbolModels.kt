package de.podolak.tools.twincat.st.index

/**
 * Classification of symbols indexed across a TwinCAT 3.1 Structured Text project
 * as well as built-in IEC 61131-3 / Beckhoff TwinCAT catalog definitions.
 */
enum class TcSymbolKind {
    PROGRAM,
    FUNCTION_BLOCK,
    FUNCTION,
    INTERFACE,
    METHOD,
    PROPERTY,
    ACTION,
    STRUCT,
    ENUM,
    ENUM_VALUE,
    UNION,
    ALIAS,
    GVL,
    VARIABLE,
    FIELD,
    PARAMETER,
    BUILTIN_FB,
    BUILTIN_FUNCTION,
    BUILTIN_TYPE,
}

/**
 * Declaration scope of a Structured Text variable, parameter, global, or record field.
 */
enum class TcVarScope {
    VAR,
    VAR_INPUT,
    VAR_OUTPUT,
    VAR_IN_OUT,
    VAR_TEMP,
    VAR_STAT,
    VAR_INST,
    VAR_GLOBAL,
    VAR_EXTERNAL,
    VAR_CONSTANT,
    FIELD,
}

/**
 * Exact 1-based location of a symbol identifier in a projected or standalone Structured Text document.
 */
data class TcSymbolLocation(
    val filePath: String,
    val stLine: Int,
    val stColumn: Int,
    val textOffset: Int = 0,
    val nameLength: Int = 0,
)

/**
 * Indexed variable, parameter, global variable, or struct/union field declaration.
 */
data class TcVariableSymbol(
    val name: String,
    val typeName: String,
    val scope: TcVarScope,
    val initialValue: String? = null,
    val directAddress: String? = null,
    val isConstant: Boolean = false,
    val isRetain: Boolean = false,
    val documentation: String? = null,
    val ownerName: String? = null,
    val location: TcSymbolLocation? = null,
) {
    /** Returns `true` when this variable is an input, output, or in-out call parameter. */
    val isParameter: Boolean
        get() = scope == TcVarScope.VAR_INPUT ||
            scope == TcVarScope.VAR_OUTPUT ||
            scope == TcVarScope.VAR_IN_OUT
}

/**
 * Indexed member declaration nested inside a POU or INTERFACE (`METHOD`, `PROPERTY`, or `ACTION`).
 */
data class TcMemberSymbol(
    val name: String,
    val kind: TcSymbolKind,
    val ownerName: String,
    val returnType: String? = null,
    val accessModifier: String? = null,
    val parameters: List<TcVariableSymbol> = emptyList(),
    val localVars: List<TcVariableSymbol> = emptyList(),
    val hasGetter: Boolean = false,
    val hasSetter: Boolean = false,
    val documentation: String? = null,
    val location: TcSymbolLocation? = null,
) {
    val inputParameters: List<TcVariableSymbol>
        get() = parameters.filter { it.scope == TcVarScope.VAR_INPUT }

    val outputParameters: List<TcVariableSymbol>
        get() = parameters.filter { it.scope == TcVarScope.VAR_OUTPUT }

    val inOutParameters: List<TcVariableSymbol>
        get() = parameters.filter { it.scope == TcVarScope.VAR_IN_OUT }
}

/**
 * Indexed enumerator value declared inside an `ENUM` DUT.
 */
data class TcEnumValueSymbol(
    val name: String,
    val ownerEnumName: String,
    val explicitValue: String? = null,
    val location: TcSymbolLocation? = null,
)

/**
 * Indexed top-level type or object symbol: POU (`PROGRAM`, `FUNCTION_BLOCK`, `FUNCTION`),
 * `INTERFACE`, DUT (`STRUCT`, `ENUM`, `UNION`, `ALIAS`), `GVL`, or built-in catalog definition.
 */
data class TcTypeSymbol(
    val name: String,
    val kind: TcSymbolKind,
    val filePath: String,
    val extendsType: String? = null,
    val implementsTypes: List<String> = emptyList(),
    val returnType: String? = null,
    val qualifiedOnly: Boolean = false,
    val aliasTarget: String? = null,
    val variables: List<TcVariableSymbol> = emptyList(),
    val members: List<TcMemberSymbol> = emptyList(),
    val enumValues: List<TcEnumValueSymbol> = emptyList(),
    val documentation: String? = null,
    val location: TcSymbolLocation? = null,
) {
    val isBuiltin: Boolean
        get() = kind == TcSymbolKind.BUILTIN_FB ||
            kind == TcSymbolKind.BUILTIN_FUNCTION ||
            kind == TcSymbolKind.BUILTIN_TYPE

    val inputParameters: List<TcVariableSymbol>
        get() = variables.filter { it.scope == TcVarScope.VAR_INPUT }

    val outputParameters: List<TcVariableSymbol>
        get() = variables.filter { it.scope == TcVarScope.VAR_OUTPUT }

    val inOutParameters: List<TcVariableSymbol>
        get() = variables.filter { it.scope == TcVarScope.VAR_IN_OUT }

    val allParameters: List<TcVariableSymbol>
        get() = variables.filter { it.isParameter }
}

/**
 * All top-level symbols extracted from a single `.TcPOU`, `.TcDUT`, `.TcGVL`, or `.st` source file.
 */
data class TcFileSymbols(
    val filePath: String,
    val modificationStamp: Long,
    val types: List<TcTypeSymbol>,
    val globalVariables: List<TcVariableSymbol>,
)

/**
 * Member resolved via dot-access (`owner.member`) on a POU, STRUCT, UNION, ENUM, GVL, INTERFACE,
 * or built-in FB, including members inherited through `EXTENDS` chains.
 */
sealed interface TcResolvedMember {
    val name: String
    val kind: TcSymbolKind
    val declaringTypeName: String
    val typeName: String?
    val documentation: String?
    val location: TcSymbolLocation?
    val inherited: Boolean

    data class Variable(
        val variable: TcVariableSymbol,
        override val declaringTypeName: String,
        override val inherited: Boolean = false,
    ) : TcResolvedMember {
        override val name: String
            get() = variable.name

        override val kind: TcSymbolKind
            get() = when (variable.scope) {
                TcVarScope.FIELD -> TcSymbolKind.FIELD
                TcVarScope.VAR_INPUT, TcVarScope.VAR_OUTPUT, TcVarScope.VAR_IN_OUT -> TcSymbolKind.PARAMETER
                else -> TcSymbolKind.VARIABLE
            }

        override val typeName: String
            get() = variable.typeName

        override val documentation: String?
            get() = variable.documentation

        override val location: TcSymbolLocation?
            get() = variable.location
    }

    data class Member(
        val member: TcMemberSymbol,
        override val declaringTypeName: String,
        override val inherited: Boolean = false,
    ) : TcResolvedMember {
        override val name: String
            get() = member.name

        override val kind: TcSymbolKind
            get() = member.kind

        override val typeName: String?
            get() = member.returnType

        override val documentation: String?
            get() = member.documentation

        override val location: TcSymbolLocation?
            get() = member.location
    }

    data class EnumValue(
        val enumValue: TcEnumValueSymbol,
        override val declaringTypeName: String,
        override val inherited: Boolean = false,
    ) : TcResolvedMember {
        override val name: String
            get() = enumValue.name

        override val kind: TcSymbolKind
            get() = TcSymbolKind.ENUM_VALUE

        override val typeName: String
            get() = enumValue.ownerEnumName

        override val documentation: String?
            get() = null

        override val location: TcSymbolLocation?
            get() = enumValue.location
    }
}
