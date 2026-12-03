package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.TcActionModel
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMethodModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.TcPropertyAccessorModel
import de.podolak.tools.twincat.st.model.TcPropertyModel
import de.podolak.tools.twincat.st.model.TcXmlMetadata

/**
 * Lossless, diff-minimal XML serializer for Beckhoff TwinCAT 3.1 (4024 & 4026)
 * `.TcPOU`, `.TcDUT`, and `.TcGVL` files.
 *
 * Preserves the original XML declaration, UTF-8 BOM flag, line endings (`\r\n` vs `\n`),
 * root/object/member attributes, member ordering, `<LineIds>`, and unknown XML nodes.
 */
object TcXmlSerializer {
    private const val INDENT_UNIT = "  "

    /**
     * Serializes [model] into a TwinCAT 3.1 XML string using [TcXmlMetadata.xmlDeclaration]
     * and [TcXmlMetadata.lineEnding].
     */
    fun serializeToString(model: TcObjectModel): String {
        val metadata = model.metadata
        val nl = metadata.lineEnding.ifEmpty { TcXmlPreservation.CRLF }
        val xmlDeclaration = metadata.xmlDeclaration.ifBlank { TcXmlPreservation.DEFAULT_XML_DECLARATION }
        val sb = StringBuilder(2048)

        sb.append(xmlDeclaration).append(nl)
        appendOpenTag(sb, indent = "", tagName = "TcPlcObject", attributes = buildRootAttributes(metadata), nl = nl)

        when (model) {
            is TcPouModel -> appendPou(sb, model, nl)
            is TcDutModel -> appendDut(sb, model, nl)
            is TcGvlModel -> appendGvl(sb, model, nl)
        }

        for (extraNode in metadata.preservedExtraNodes) {
            appendRawNode(sb, indent = indent(1), rawNode = extraNode, nl = nl)
        }

        sb.append("</TcPlcObject>")
        return sb.toString()
    }

    /**
     * Serializes [model] into UTF-8 bytes, respecting [TcXmlMetadata.hasBom] and
     * [TcXmlMetadata.lineEnding].
     */
    fun serializeToBytes(model: TcObjectModel): ByteArray {
        val xml = serializeToString(model)
        return TcXmlPreservation.encodeUtf8WithBom(xml, includeBom = model.metadata.hasBom)
    }

    private fun appendPou(sb: StringBuilder, pou: TcPouModel, nl: String) {
        val pouAttrs = LinkedHashMap<String, String>()
        pouAttrs["Name"] = pou.name
        if (pou.id.isNotEmpty() || "Id" in pou.objectAttributes) {
            pouAttrs["Id"] = pou.id
        }
        if (pou.specialFunc.isNotEmpty() || "SpecialFunc" in pou.objectAttributes) {
            pouAttrs["SpecialFunc"] = pou.specialFunc
        }
        for ((key, value) in pou.objectAttributes) {
            if (key != "Name" && key != "Id" && key != "SpecialFunc") {
                pouAttrs[key] = value
            }
        }

        val i1 = indent(1)
        val i2 = indent(2)

        appendOpenTag(sb, indent = i1, tagName = "POU", attributes = pouAttrs, nl = nl)
        appendDeclaration(sb, indent = i2, content = pou.declaration, nl = nl)
        appendImplementation(sb, level = 2, content = pou.implementation, nl = nl)

        for (extraNode in pou.preservedObjectExtraNodes) {
            appendRawNode(sb, indent = i2, rawNode = extraNode, nl = nl)
        }

        for (member in resolveOrderedPouMembers(pou)) {
            when (member) {
                is OrderedPouMember.Method -> appendMethod(sb, member.model, nl)
                is OrderedPouMember.Property -> appendProperty(sb, member.model, nl)
                is OrderedPouMember.Action -> appendAction(sb, member.model, nl)
            }
        }

        pou.lineIdsXml?.let { lineIds ->
            appendRawNode(sb, indent = i2, rawNode = lineIds, nl = nl)
        }

        sb.append(i1).append("</POU>").append(nl)
    }

    private fun appendMethod(sb: StringBuilder, method: TcMethodModel, nl: String) {
        val attrs = buildNamedMemberAttributes(method.name, method.id, method.extraAttributes)
        val i2 = indent(2)
        val i3 = indent(3)

        appendOpenTag(sb, indent = i2, tagName = "Method", attributes = attrs, nl = nl)
        appendDeclaration(sb, indent = i3, content = method.declaration, nl = nl)
        appendImplementation(sb, level = 3, content = method.implementation, nl = nl)

        for (extraNode in method.preservedExtraNodes) {
            appendRawNode(sb, indent = i3, rawNode = extraNode, nl = nl)
        }

        method.lineIdsXml?.let { lineIds ->
            appendRawNode(sb, indent = i3, rawNode = lineIds, nl = nl)
        }

        sb.append(i2).append("</Method>").append(nl)
    }

    private fun appendProperty(sb: StringBuilder, property: TcPropertyModel, nl: String) {
        val attrs = buildNamedMemberAttributes(property.name, property.id, property.extraAttributes)
        val i2 = indent(2)
        val i3 = indent(3)

        appendOpenTag(sb, indent = i2, tagName = "Property", attributes = attrs, nl = nl)
        appendDeclaration(sb, indent = i3, content = property.declaration, nl = nl)

        property.getter?.let { getter ->
            appendPropertyAccessor(sb, tagName = "Get", defaultName = "Get", accessor = getter, nl = nl)
        }
        property.setter?.let { setter ->
            appendPropertyAccessor(sb, tagName = "Set", defaultName = "Set", accessor = setter, nl = nl)
        }

        for (extraNode in property.preservedExtraNodes) {
            appendRawNode(sb, indent = i3, rawNode = extraNode, nl = nl)
        }

        sb.append(i2).append("</Property>").append(nl)
    }

    private fun appendPropertyAccessor(
        sb: StringBuilder,
        tagName: String,
        defaultName: String,
        accessor: TcPropertyAccessorModel,
        nl: String,
    ) {
        val attrs = LinkedHashMap<String, String>()
        attrs["Name"] = accessor.extraAttributes["Name"] ?: defaultName
        val accessorId = accessor.id
        if (!accessorId.isNullOrEmpty()) {
            attrs["Id"] = accessorId
        }
        for ((key, value) in accessor.extraAttributes) {
            if (key != "Name" && key != "Id") {
                attrs[key] = value
            }
        }

        val i3 = indent(3)
        val i4 = indent(4)

        appendOpenTag(sb, indent = i3, tagName = tagName, attributes = attrs, nl = nl)
        appendDeclaration(sb, indent = i4, content = accessor.declaration, nl = nl)
        appendImplementation(sb, level = 4, content = accessor.implementation, nl = nl)

        accessor.lineIdsXml?.let { lineIds ->
            appendRawNode(sb, indent = i4, rawNode = lineIds, nl = nl)
        }

        sb.append(i3).append("</").append(tagName).append('>').append(nl)
    }

    private fun appendAction(sb: StringBuilder, action: TcActionModel, nl: String) {
        val attrs = buildNamedMemberAttributes(action.name, action.id, action.extraAttributes)
        val i2 = indent(2)
        val i3 = indent(3)

        appendOpenTag(sb, indent = i2, tagName = "Action", attributes = attrs, nl = nl)
        appendImplementation(sb, level = 3, content = action.implementation, nl = nl)

        action.lineIdsXml?.let { lineIds ->
            appendRawNode(sb, indent = i3, rawNode = lineIds, nl = nl)
        }

        sb.append(i2).append("</Action>").append(nl)
    }

    private fun appendDut(sb: StringBuilder, dut: TcDutModel, nl: String) {
        val attrs = buildSimpleObjectAttributes(dut.name, dut.id, dut.objectAttributes)
        val i1 = indent(1)
        val i2 = indent(2)

        appendOpenTag(sb, indent = i1, tagName = "DUT", attributes = attrs, nl = nl)
        appendDeclaration(sb, indent = i2, content = dut.declaration, nl = nl)

        for (extraNode in dut.preservedObjectExtraNodes) {
            appendRawNode(sb, indent = i2, rawNode = extraNode, nl = nl)
        }

        sb.append(i1).append("</DUT>").append(nl)
    }

    private fun appendGvl(sb: StringBuilder, gvl: TcGvlModel, nl: String) {
        val attrs = buildSimpleObjectAttributes(gvl.name, gvl.id, gvl.objectAttributes)
        val i1 = indent(1)
        val i2 = indent(2)

        appendOpenTag(sb, indent = i1, tagName = "GVL", attributes = attrs, nl = nl)
        appendDeclaration(sb, indent = i2, content = gvl.declaration, nl = nl)

        for (extraNode in gvl.preservedObjectExtraNodes) {
            appendRawNode(sb, indent = i2, rawNode = extraNode, nl = nl)
        }

        sb.append(i1).append("</GVL>").append(nl)
    }

    private fun appendDeclaration(sb: StringBuilder, indent: String, content: String, nl: String) {
        val normalized = TcXmlPreservation.normalizeLineEndings(content, nl)
        sb.append(indent)
            .append("<Declaration>")
            .append(TcXmlPreservation.wrapCdata(normalized))
            .append("</Declaration>")
            .append(nl)
    }

    private fun appendImplementation(sb: StringBuilder, level: Int, content: String, nl: String) {
        val outerIndent = indent(level)
        val innerIndent = indent(level + 1)
        val normalized = TcXmlPreservation.normalizeLineEndings(content, nl)
        sb.append(outerIndent).append("<Implementation>").append(nl)
        sb.append(innerIndent)
            .append("<ST>")
            .append(TcXmlPreservation.wrapCdata(normalized))
            .append("</ST>")
            .append(nl)
        sb.append(outerIndent).append("</Implementation>").append(nl)
    }

    private fun appendRawNode(sb: StringBuilder, indent: String, rawNode: String, nl: String) {
        val normalized = TcXmlPreservation.normalizeLineEndings(rawNode, nl)
        sb.append(indent).append(normalized).append(nl)
    }

    private fun appendOpenTag(
        sb: StringBuilder,
        indent: String,
        tagName: String,
        attributes: Map<String, String>,
        nl: String,
    ) {
        sb.append(indent).append('<').append(tagName)
        for ((name, value) in attributes) {
            sb.append(' ')
                .append(name)
                .append("=\"")
                .append(TcXmlPreservation.escapeXmlAttribute(value))
                .append('"')
        }
        sb.append('>').append(nl)
    }

    private fun buildRootAttributes(metadata: TcXmlMetadata): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        attrs["Version"] = metadata.version
        attrs["ProductVersion"] = metadata.productVersion
        for ((key, value) in metadata.rawRootAttributes) {
            if (key != "Version" && key != "ProductVersion") {
                attrs[key] = value
            }
        }
        return attrs
    }

    private fun buildSimpleObjectAttributes(
        name: String,
        id: String,
        objectAttributes: Map<String, String>,
    ): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        attrs["Name"] = name
        if (id.isNotEmpty() || "Id" in objectAttributes) {
            attrs["Id"] = id
        }
        for ((key, value) in objectAttributes) {
            if (key != "Name" && key != "Id") {
                attrs[key] = value
            }
        }
        return attrs
    }

    private fun buildNamedMemberAttributes(
        name: String,
        id: String,
        extraAttributes: Map<String, String>,
    ): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        attrs["Name"] = name
        if (id.isNotEmpty()) {
            attrs["Id"] = id
        }
        for ((key, value) in extraAttributes) {
            if (key != "Name" && key != "Id") {
                attrs[key] = value
            }
        }
        return attrs
    }

    private fun indent(level: Int): String = INDENT_UNIT.repeat(level)
}
