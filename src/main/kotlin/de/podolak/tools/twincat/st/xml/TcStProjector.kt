package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.SourceMapSegment
import de.podolak.tools.twincat.st.model.StProjectionResult
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcActionModel
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMemberKind
import de.podolak.tools.twincat.st.model.TcMethodModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.TcPropertyAccessorModel
import de.podolak.tools.twincat.st.model.TcPropertyModel
import de.podolak.tools.twincat.st.model.XmlSectionKind

/**
 * Projects a parsed TwinCAT 3.1 [TcObjectModel] (`.TcPOU`, `.TcDUT`, `.TcGVL`) into a flat,
 * plain-text Structured Text document (normalized to `\n` line endings for IntelliJ `Document`)
 * together with an exact bidirectional 1-based [StXmlSourceMap].
 */
object TcStProjector {

    /**
     * Projects [model] into flat editable Structured Text and computes its exact [StXmlSourceMap].
     */
    fun project(model: TcObjectModel): StProjectionResult {
        val builder = StProjectionBuilder()

        when (model) {
            is TcDutModel -> {
                builder.appendMappedBlock(
                    rawContent = model.declaration,
                    section = XmlSectionKind.DUT_DECLARATION,
                )
            }

            is TcGvlModel -> {
                builder.appendMappedBlock(
                    rawContent = model.declaration,
                    section = XmlSectionKind.GVL_DECLARATION,
                )
            }

            is TcPouModel -> {
                projectPou(model, builder)
            }
        }

        return StProjectionResult(
            stText = builder.buildText(),
            sourceMap = builder.buildSourceMap(),
            model = model,
        )
    }

    private fun projectPou(pou: TcPouModel, builder: StProjectionBuilder) {
        if (pou.declaration.isNotEmpty()) {
            builder.appendMappedBlock(
                rawContent = pou.declaration,
                section = XmlSectionKind.POU_DECLARATION,
            )
        }

        if (pou.implementation.isNotBlank()) {
            builder.appendBlankLineIfNotEmpty()
            builder.appendMappedBlock(
                rawContent = pou.implementation,
                section = XmlSectionKind.POU_IMPLEMENTATION,
            )
        }

        for (member in resolveOrderedPouMembers(pou)) {
            builder.appendBlankLineIfNotEmpty()
            when (member) {
                is OrderedPouMember.Method -> projectMethod(member.model, builder)
                is OrderedPouMember.Property -> projectProperty(member.model, builder)
                is OrderedPouMember.Action -> projectAction(member.model, builder)
            }
        }
    }

    private fun projectMethod(method: TcMethodModel, builder: StProjectionBuilder) {
        if (method.declaration.isNotBlank()) {
            builder.appendMappedBlock(
                rawContent = method.declaration,
                section = XmlSectionKind.METHOD_DECLARATION,
                memberName = method.name,
            )
        } else {
            builder.appendLine("METHOD ${method.name}")
        }

        if (method.implementation.isNotBlank()) {
            builder.appendLine("")
            builder.appendMappedBlock(
                rawContent = method.implementation,
                section = XmlSectionKind.METHOD_IMPLEMENTATION,
                memberName = method.name,
            )
        }

        builder.appendLine("END_METHOD")
    }

    private fun projectProperty(property: TcPropertyModel, builder: StProjectionBuilder) {
        if (property.declaration.isNotBlank()) {
            builder.appendMappedBlock(
                rawContent = property.declaration,
                section = XmlSectionKind.PROPERTY_DECLARATION,
                memberName = property.name,
            )
        } else {
            builder.appendLine("PROPERTY ${property.name}")
        }

        property.getter?.let { getter ->
            projectPropertyAccessor(
                accessor = getter,
                propertyName = property.name,
                openKeyword = "GET",
                closeKeyword = "END_GET",
                declarationSection = XmlSectionKind.PROPERTY_GET_DECLARATION,
                implementationSection = XmlSectionKind.PROPERTY_GET_IMPLEMENTATION,
                builder = builder,
            )
        }

        property.setter?.let { setter ->
            projectPropertyAccessor(
                accessor = setter,
                propertyName = property.name,
                openKeyword = "SET",
                closeKeyword = "END_SET",
                declarationSection = XmlSectionKind.PROPERTY_SET_DECLARATION,
                implementationSection = XmlSectionKind.PROPERTY_SET_IMPLEMENTATION,
                builder = builder,
            )
        }

        builder.appendLine("END_PROPERTY")
    }

    private fun projectPropertyAccessor(
        accessor: TcPropertyAccessorModel,
        propertyName: String,
        openKeyword: String,
        closeKeyword: String,
        declarationSection: XmlSectionKind,
        implementationSection: XmlSectionKind,
        builder: StProjectionBuilder,
    ) {
        builder.appendLine(openKeyword)

        val hasDeclaration = accessor.declaration.isNotBlank()
        val hasImplementation = accessor.implementation.isNotBlank()

        if (hasDeclaration) {
            builder.appendMappedBlock(
                rawContent = accessor.declaration,
                section = declarationSection,
                memberName = propertyName,
            )
        }

        if (hasDeclaration && hasImplementation) {
            builder.appendLine("")
        }

        if (hasImplementation) {
            builder.appendMappedBlock(
                rawContent = accessor.implementation,
                section = implementationSection,
                memberName = propertyName,
            )
        }

        builder.appendLine(closeKeyword)
    }

    private fun projectAction(action: TcActionModel, builder: StProjectionBuilder) {
        builder.appendLine("ACTION ${action.name}:")

        if (action.implementation.isNotBlank()) {
            builder.appendMappedBlock(
                rawContent = action.implementation,
                section = XmlSectionKind.ACTION_IMPLEMENTATION,
                memberName = action.name,
            )
        }

        builder.appendLine("END_ACTION")
    }

    private class StProjectionBuilder {
        private val lines = mutableListOf<String>()
        private val segments = mutableListOf<SourceMapSegment>()

        fun appendLine(line: String) {
            lines.add(line)
        }

        fun appendBlankLineIfNotEmpty() {
            if (lines.isNotEmpty()) {
                lines.add("")
            }
        }

        fun appendMappedBlock(
            rawContent: String,
            section: XmlSectionKind,
            memberName: String? = null,
            localStartLine: Int = 1,
        ) {
            val normalized = TcXmlPreservation.normalizeLineEndings(rawContent, TcXmlPreservation.LF)
            val blockLines = normalized.split('\n')
            val startLine = lines.size + 1
            lines.addAll(blockLines)
            val endLine = lines.size
            segments.add(
                SourceMapSegment(
                    section = section,
                    memberName = memberName,
                    stStartLine = startLine,
                    stEndLine = endLine,
                    localStartLine = localStartLine,
                ),
            )
        }

        fun buildText(): String = lines.joinToString("\n")

        fun buildSourceMap(): StXmlSourceMap = StXmlSourceMap(segments.toList())
    }
}

/**
 * Resolved nested POU member in exact declaration/XML order.
 */
internal sealed interface OrderedPouMember {
    data class Method(val model: TcMethodModel) : OrderedPouMember
    data class Property(val model: TcPropertyModel) : OrderedPouMember
    data class Action(val model: TcActionModel) : OrderedPouMember
}

/**
 * Resolves all methods, properties, and actions of [pou] in exact [TcPouModel.memberOrder],
 * followed by any members not listed in [TcPouModel.memberOrder] (in their respective list order).
 */
internal fun resolveOrderedPouMembers(pou: TcPouModel): List<OrderedPouMember> {
    val usedMethods = BooleanArray(pou.methods.size)
    val usedProperties = BooleanArray(pou.properties.size)
    val usedActions = BooleanArray(pou.actions.size)
    val result = ArrayList<OrderedPouMember>(pou.methods.size + pou.properties.size + pou.actions.size)

    for (ref in pou.memberOrder) {
        when (ref.kind) {
            TcMemberKind.METHOD -> {
                val index = pou.methods.indices.firstOrNull { idx ->
                    !usedMethods[idx] && pou.methods[idx].name.equals(ref.name, ignoreCase = true)
                }
                if (index != null) {
                    usedMethods[index] = true
                    result.add(OrderedPouMember.Method(pou.methods[index]))
                }
            }

            TcMemberKind.PROPERTY -> {
                val index = pou.properties.indices.firstOrNull { idx ->
                    !usedProperties[idx] && pou.properties[idx].name.equals(ref.name, ignoreCase = true)
                }
                if (index != null) {
                    usedProperties[index] = true
                    result.add(OrderedPouMember.Property(pou.properties[index]))
                }
            }

            TcMemberKind.ACTION -> {
                val index = pou.actions.indices.firstOrNull { idx ->
                    !usedActions[idx] && pou.actions[idx].name.equals(ref.name, ignoreCase = true)
                }
                if (index != null) {
                    usedActions[index] = true
                    result.add(OrderedPouMember.Action(pou.actions[index]))
                }
            }
        }
    }

    for (idx in pou.methods.indices) {
        if (!usedMethods[idx]) {
            result.add(OrderedPouMember.Method(pou.methods[idx]))
        }
    }
    for (idx in pou.properties.indices) {
        if (!usedProperties[idx]) {
            result.add(OrderedPouMember.Property(pou.properties[idx]))
        }
    }
    for (idx in pou.actions.indices) {
        if (!usedActions[idx]) {
            result.add(OrderedPouMember.Action(pou.actions[idx]))
        }
    }

    return result
}
