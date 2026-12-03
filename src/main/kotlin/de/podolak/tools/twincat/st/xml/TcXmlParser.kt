package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.TcActionModel
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMemberKind
import de.podolak.tools.twincat.st.model.TcMemberRef
import de.podolak.tools.twincat.st.model.TcMethodModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.TcPropertyAccessorModel
import de.podolak.tools.twincat.st.model.TcPropertyModel
import de.podolak.tools.twincat.st.model.TcXmlMetadata
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Thrown when a Beckhoff TwinCAT `.TcPOU`, `.TcDUT`, or `.TcGVL` XML file cannot be read or parsed
 * into a valid [TcObjectModel].
 */
class TcXmlParseException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Lossless, XXE-hardened XML parser for Beckhoff TwinCAT 3.1 (4024 & 4026)
 * `.TcPOU`, `.TcDUT`, and `.TcGVL` files.
 */
object TcXmlParser {
    private const val ROOT_TAG = "TcPlcObject"
    private const val TAG_POU = "POU"
    private const val TAG_DUT = "DUT"
    private const val TAG_GVL = "GVL"
    private const val TAG_DECLARATION = "Declaration"
    private const val TAG_IMPLEMENTATION = "Implementation"
    private const val TAG_ST = "ST"
    private const val TAG_LINE_IDS = "LineIds"
    private const val TAG_METHOD = "Method"
    private const val TAG_PROPERTY = "Property"
    private const val TAG_GET = "Get"
    private const val TAG_SET = "Set"
    private const val TAG_ACTION = "Action"

    private const val ATTR_VERSION = "Version"
    private const val ATTR_PRODUCT_VERSION = "ProductVersion"
    private const val ATTR_NAME = "Name"
    private const val ATTR_ID = "Id"
    private const val ATTR_SPECIAL_FUNC = "SpecialFunc"

    private const val DEFAULT_VERSION = "1.1.0.1"
    private const val DEFAULT_PRODUCT_VERSION = "3.1.4026.0"
    private const val DEFAULT_SPECIAL_FUNC = "None"

    private val PRIMARY_OBJECT_TAGS = setOf(TAG_POU, TAG_DUT, TAG_GVL)

    private object ThrowingSilentErrorHandler : ErrorHandler {
        override fun warning(exception: SAXParseException) {
            // Ignore non-fatal XML warnings without writing to stderr.
        }

        override fun error(exception: SAXParseException) {
            throw exception
        }

        override fun fatalError(exception: SAXParseException) {
            throw exception
        }
    }

    /**
     * Reads and parses a TwinCAT `.TcPOU`, `.TcDUT`, or `.TcGVL` file from disk,
     * preserving UTF-8 BOM, line endings, XML declaration, attributes, and unknown XML nodes.
     */
    fun parseFile(path: Path): TcObjectModel {
        val bytes = try {
            Files.readAllBytes(path)
        } catch (e: IOException) {
            throw TcXmlParseException("Failed to read TwinCAT XML file '$path': ${e.message}", e)
        }
        return parseBytes(bytes, fileName = path.fileName?.toString())
    }

    /**
     * Parses raw UTF-8 [bytes] of a TwinCAT XML file, detecting and preserving any UTF-8 BOM.
     */
    fun parseBytes(bytes: ByteArray, fileName: String? = null): TcObjectModel {
        val (decodedText, hasBom) = TcXmlPreservation.decodeUtf8WithBom(bytes)
        return parseString(decodedText, hasBom = hasBom, fileName = fileName)
    }

    /**
     * Parses a TwinCAT XML string into a [TcPouModel], [TcDutModel], or [TcGvlModel].
     */
    fun parseString(xmlText: String, hasBom: Boolean = false, fileName: String? = null): TcObjectModel {
        val (cleanXml, strippedBom) = TcXmlPreservation.stripLeadingBomChar(xmlText)
        val effectiveHasBom = hasBom || strippedBom

        if (cleanXml.isBlank()) {
            throw TcXmlParseException(formatMessage("TwinCAT XML content is empty or blank", fileName))
        }

        val lineEnding = TcXmlPreservation.detectLineEnding(cleanXml)
        val xmlDeclaration = TcXmlPreservation.extractXmlDeclaration(cleanXml)
        val document = parseDom(cleanXml, fileName)

        val root = document.documentElement
            ?: throw TcXmlParseException(formatMessage("XML document has no root element", fileName))

        if (root.tagName != ROOT_TAG) {
            throw TcXmlParseException(
                formatMessage("Expected root element <$ROOT_TAG>, found <${root.tagName}>", fileName),
            )
        }

        val rawRootAttributes = TcXmlPreservation.extractAttributes(
            root,
            preferredOrder = listOf(ATTR_VERSION, ATTR_PRODUCT_VERSION),
        )
        val version = rawRootAttributes[ATTR_VERSION] ?: DEFAULT_VERSION
        val productVersion = rawRootAttributes[ATTR_PRODUCT_VERSION] ?: DEFAULT_PRODUCT_VERSION

        var primaryElement: Element? = null
        val rootExtraNodes = mutableListOf<String>()

        for (child in childElements(root)) {
            if (child.tagName in PRIMARY_OBJECT_TAGS) {
                if (primaryElement != null) {
                    throw TcXmlParseException(
                        formatMessage(
                            "Expected a single <$TAG_POU>, <$TAG_DUT>, or <$TAG_GVL> element inside <$ROOT_TAG>, " +
                                "found both <${primaryElement.tagName}> and <${child.tagName}>",
                            fileName,
                        ),
                    )
                }
                primaryElement = child
            } else {
                rootExtraNodes.add(TcXmlPreservation.serializeNode(child))
            }
        }

        val objectElement = primaryElement ?: throw TcXmlParseException(
            formatMessage(
                "Missing <$TAG_POU>, <$TAG_DUT>, or <$TAG_GVL> element inside <$ROOT_TAG>",
                fileName,
            ),
        )

        val metadata = TcXmlMetadata(
            version = version,
            productVersion = productVersion,
            hasBom = effectiveHasBom,
            xmlDeclaration = xmlDeclaration,
            lineEnding = lineEnding,
            rawRootAttributes = rawRootAttributes,
            preservedExtraNodes = rootExtraNodes,
        )

        return when (objectElement.tagName) {
            TAG_POU -> parsePou(objectElement, metadata, fileName)
            TAG_DUT -> parseDut(objectElement, metadata, fileName)
            TAG_GVL -> parseGvl(objectElement, metadata, fileName)
            else -> throw TcXmlParseException(
                formatMessage("Unsupported TwinCAT object element <${objectElement.tagName}>", fileName),
            )
        }
    }

    private fun parsePou(pouElement: Element, metadata: TcXmlMetadata, fileName: String?): TcPouModel {
        val name = requireNonBlankAttribute(pouElement, ATTR_NAME, "<$TAG_POU>", fileName)
        val id = pouElement.getAttribute(ATTR_ID)
        val specialFunc = pouElement.getAttribute(ATTR_SPECIAL_FUNC).ifEmpty { DEFAULT_SPECIAL_FUNC }
        val objectAttributes = TcXmlPreservation.extractAttributes(
            pouElement,
            preferredOrder = listOf(ATTR_NAME, ATTR_ID, ATTR_SPECIAL_FUNC),
        )

        var declaration = ""
        var implementation = ""
        val methods = mutableListOf<TcMethodModel>()
        val properties = mutableListOf<TcPropertyModel>()
        val actions = mutableListOf<TcActionModel>()
        val memberOrder = mutableListOf<TcMemberRef>()
        val pouLevelLineIds = mutableListOf<Pair<String, String>>()
        val preservedObjectExtraNodes = mutableListOf<String>()

        for (child in childElements(pouElement)) {
            when (child.tagName) {
                TAG_DECLARATION -> {
                    declaration = TcXmlPreservation.extractElementText(child)
                }

                TAG_IMPLEMENTATION -> {
                    implementation = extractImplementationSt(child)
                }

                TAG_METHOD -> {
                    val method = parseMethod(child, name, fileName)
                    methods.add(method)
                    memberOrder.add(TcMemberRef(TcMemberKind.METHOD, method.name))
                }

                TAG_PROPERTY -> {
                    val property = parseProperty(child, name, fileName)
                    properties.add(property)
                    memberOrder.add(TcMemberRef(TcMemberKind.PROPERTY, property.name))
                }

                TAG_ACTION -> {
                    val action = parseAction(child, name, fileName)
                    actions.add(action)
                    memberOrder.add(TcMemberRef(TcMemberKind.ACTION, action.name))
                }

                TAG_LINE_IDS -> {
                    pouLevelLineIds.add(child.getAttribute(ATTR_NAME) to TcXmlPreservation.serializeNode(child))
                }

                else -> {
                    preservedObjectExtraNodes.add(TcXmlPreservation.serializeNode(child))
                }
            }
        }

        val pouLineIdsXml = distributePouLevelLineIds(
            pouName = name,
            pouLevelLineIds = pouLevelLineIds,
            methods = methods,
            properties = properties,
            actions = actions,
            preservedObjectExtraNodes = preservedObjectExtraNodes,
        )

        return TcPouModel(
            name = name,
            id = id,
            pouKind = TcXmlPreservation.detectPouKind(declaration),
            declaration = declaration,
            implementation = implementation,
            specialFunc = specialFunc,
            lineIdsXml = pouLineIdsXml,
            methods = methods,
            properties = properties,
            actions = actions,
            memberOrder = memberOrder,
            metadata = metadata,
            objectAttributes = objectAttributes,
            preservedObjectExtraNodes = preservedObjectExtraNodes,
        )
    }

    private fun distributePouLevelLineIds(
        pouName: String,
        pouLevelLineIds: List<Pair<String, String>>,
        methods: MutableList<TcMethodModel>,
        properties: MutableList<TcPropertyModel>,
        actions: MutableList<TcActionModel>,
        preservedObjectExtraNodes: MutableList<String>,
    ): String? {
        var pouLineIdsXml: String? = null

        for ((lineIdsName, lineIdsXml) in pouLevelLineIds) {
            if ((lineIdsName.isEmpty() || lineIdsName.equals(pouName, ignoreCase = true)) && pouLineIdsXml == null) {
                pouLineIdsXml = lineIdsXml
                continue
            }

            val methodIndex = methods.indexOfFirst { method ->
                method.lineIdsXml == null && lineIdsName.equals("$pouName.${method.name}", ignoreCase = true)
            }
            if (methodIndex >= 0) {
                methods[methodIndex] = methods[methodIndex].copy(lineIdsXml = lineIdsXml)
                continue
            }

            val getterIndex = properties.indexOfFirst { prop ->
                val getter = prop.getter
                getter != null &&
                    getter.lineIdsXml == null &&
                    lineIdsName.equals("$pouName.${prop.name}.Get", ignoreCase = true)
            }
            if (getterIndex >= 0) {
                val prop = properties[getterIndex]
                val getter = prop.getter
                if (getter != null) {
                    properties[getterIndex] = prop.copy(getter = getter.copy(lineIdsXml = lineIdsXml))
                }
                continue
            }

            val setterIndex = properties.indexOfFirst { prop ->
                val setter = prop.setter
                setter != null &&
                    setter.lineIdsXml == null &&
                    lineIdsName.equals("$pouName.${prop.name}.Set", ignoreCase = true)
            }
            if (setterIndex >= 0) {
                val prop = properties[setterIndex]
                val setter = prop.setter
                if (setter != null) {
                    properties[setterIndex] = prop.copy(setter = setter.copy(lineIdsXml = lineIdsXml))
                }
                continue
            }

            val actionIndex = actions.indexOfFirst { action ->
                action.lineIdsXml == null && lineIdsName.equals("$pouName.${action.name}", ignoreCase = true)
            }
            if (actionIndex >= 0) {
                actions[actionIndex] = actions[actionIndex].copy(lineIdsXml = lineIdsXml)
                continue
            }

            preservedObjectExtraNodes.add(lineIdsXml)
        }

        return pouLineIdsXml
    }

    private fun parseMethod(methodElement: Element, pouName: String, fileName: String?): TcMethodModel {
        val name = requireNonBlankAttribute(methodElement, ATTR_NAME, "<$TAG_METHOD> in <$TAG_POU Name=\"$pouName\">", fileName)
        val id = methodElement.getAttribute(ATTR_ID)
        val extraAttributes = TcXmlPreservation.extractAttributes(
            methodElement,
            exclude = setOf(ATTR_NAME, ATTR_ID),
        )

        var declaration = ""
        var implementation = ""
        var lineIdsXml: String? = null
        val preservedExtraNodes = mutableListOf<String>()

        for (child in childElements(methodElement)) {
            when (child.tagName) {
                TAG_DECLARATION -> declaration = TcXmlPreservation.extractElementText(child)
                TAG_IMPLEMENTATION -> implementation = extractImplementationSt(child)
                TAG_LINE_IDS -> {
                    val serialized = TcXmlPreservation.serializeNode(child)
                    if (lineIdsXml == null) {
                        lineIdsXml = serialized
                    } else {
                        preservedExtraNodes.add(serialized)
                    }
                }

                else -> preservedExtraNodes.add(TcXmlPreservation.serializeNode(child))
            }
        }

        return TcMethodModel(
            name = name,
            id = id,
            declaration = declaration,
            implementation = implementation,
            lineIdsXml = lineIdsXml,
            extraAttributes = extraAttributes,
            preservedExtraNodes = preservedExtraNodes,
        )
    }

    private fun parseProperty(propertyElement: Element, pouName: String, fileName: String?): TcPropertyModel {
        val name = requireNonBlankAttribute(propertyElement, ATTR_NAME, "<$TAG_PROPERTY> in <$TAG_POU Name=\"$pouName\">", fileName)
        val id = propertyElement.getAttribute(ATTR_ID)
        val extraAttributes = TcXmlPreservation.extractAttributes(
            propertyElement,
            exclude = setOf(ATTR_NAME, ATTR_ID),
        )

        var declaration = ""
        var getter: TcPropertyAccessorModel? = null
        var setter: TcPropertyAccessorModel? = null
        val preservedExtraNodes = mutableListOf<String>()

        for (child in childElements(propertyElement)) {
            when (child.tagName) {
                TAG_DECLARATION -> declaration = TcXmlPreservation.extractElementText(child)
                TAG_GET -> getter = parsePropertyAccessor(child)
                TAG_SET -> setter = parsePropertyAccessor(child)
                else -> preservedExtraNodes.add(TcXmlPreservation.serializeNode(child))
            }
        }

        return TcPropertyModel(
            name = name,
            id = id,
            declaration = declaration,
            getter = getter,
            setter = setter,
            extraAttributes = extraAttributes,
            preservedExtraNodes = preservedExtraNodes,
        )
    }

    private fun parsePropertyAccessor(accessorElement: Element): TcPropertyAccessorModel {
        val id = accessorElement.getAttribute(ATTR_ID).takeIf { it.isNotEmpty() }
        val extraAttributes = TcXmlPreservation.extractAttributes(
            accessorElement,
            preferredOrder = listOf(ATTR_NAME),
            exclude = setOf(ATTR_ID),
        )

        var declaration = ""
        var implementation = ""
        var lineIdsXml: String? = null

        for (child in childElements(accessorElement)) {
            when (child.tagName) {
                TAG_DECLARATION -> declaration = TcXmlPreservation.extractElementText(child)
                TAG_IMPLEMENTATION -> implementation = extractImplementationSt(child)
                TAG_LINE_IDS -> {
                    if (lineIdsXml == null) {
                        lineIdsXml = TcXmlPreservation.serializeNode(child)
                    }
                }
            }
        }

        return TcPropertyAccessorModel(
            declaration = declaration,
            implementation = implementation,
            id = id,
            lineIdsXml = lineIdsXml,
            extraAttributes = extraAttributes,
        )
    }

    private fun parseAction(actionElement: Element, pouName: String, fileName: String?): TcActionModel {
        val name = requireNonBlankAttribute(actionElement, ATTR_NAME, "<$TAG_ACTION> in <$TAG_POU Name=\"$pouName\">", fileName)
        val id = actionElement.getAttribute(ATTR_ID)
        val extraAttributes = TcXmlPreservation.extractAttributes(
            actionElement,
            exclude = setOf(ATTR_NAME, ATTR_ID),
        )

        var implementation = ""
        var lineIdsXml: String? = null

        for (child in childElements(actionElement)) {
            when (child.tagName) {
                TAG_IMPLEMENTATION -> implementation = extractImplementationSt(child)
                TAG_LINE_IDS -> {
                    if (lineIdsXml == null) {
                        lineIdsXml = TcXmlPreservation.serializeNode(child)
                    }
                }
            }
        }

        return TcActionModel(
            name = name,
            id = id,
            implementation = implementation,
            lineIdsXml = lineIdsXml,
            extraAttributes = extraAttributes,
        )
    }

    private fun parseDut(dutElement: Element, metadata: TcXmlMetadata, fileName: String?): TcDutModel {
        val name = requireNonBlankAttribute(dutElement, ATTR_NAME, "<$TAG_DUT>", fileName)
        val id = dutElement.getAttribute(ATTR_ID)
        val objectAttributes = TcXmlPreservation.extractAttributes(
            dutElement,
            preferredOrder = listOf(ATTR_NAME, ATTR_ID),
        )

        var declaration = ""
        val preservedObjectExtraNodes = mutableListOf<String>()

        for (child in childElements(dutElement)) {
            when (child.tagName) {
                TAG_DECLARATION -> declaration = TcXmlPreservation.extractElementText(child)
                else -> preservedObjectExtraNodes.add(TcXmlPreservation.serializeNode(child))
            }
        }

        return TcDutModel(
            name = name,
            id = id,
            dutKind = TcXmlPreservation.detectDutKind(declaration),
            declaration = declaration,
            metadata = metadata,
            objectAttributes = objectAttributes,
            preservedObjectExtraNodes = preservedObjectExtraNodes,
        )
    }

    private fun parseGvl(gvlElement: Element, metadata: TcXmlMetadata, fileName: String?): TcGvlModel {
        val name = requireNonBlankAttribute(gvlElement, ATTR_NAME, "<$TAG_GVL>", fileName)
        val id = gvlElement.getAttribute(ATTR_ID)
        val objectAttributes = TcXmlPreservation.extractAttributes(
            gvlElement,
            preferredOrder = listOf(ATTR_NAME, ATTR_ID),
        )

        var declaration = ""
        val preservedObjectExtraNodes = mutableListOf<String>()

        for (child in childElements(gvlElement)) {
            when (child.tagName) {
                TAG_DECLARATION -> declaration = TcXmlPreservation.extractElementText(child)
                else -> preservedObjectExtraNodes.add(TcXmlPreservation.serializeNode(child))
            }
        }

        return TcGvlModel(
            name = name,
            id = id,
            declaration = declaration,
            qualifiedOnly = TcXmlPreservation.isQualifiedOnly(declaration),
            metadata = metadata,
            objectAttributes = objectAttributes,
            preservedObjectExtraNodes = preservedObjectExtraNodes,
        )
    }

    private fun extractImplementationSt(implementationElement: Element): String {
        val stElement = childElements(implementationElement).firstOrNull { it.tagName == TAG_ST }
        return if (stElement != null) {
            TcXmlPreservation.extractElementText(stElement)
        } else {
            ""
        }
    }

    private fun parseDom(xmlText: String, fileName: String?): Document {
        try {
            val factory = createSecureDocumentBuilderFactory()
            val builder = factory.newDocumentBuilder()
            builder.setErrorHandler(ThrowingSilentErrorHandler)
            return builder.parse(InputSource(StringReader(xmlText)))
        } catch (e: SAXException) {
            throw TcXmlParseException(formatMessage("Invalid TwinCAT XML syntax: ${e.message}", fileName), e)
        } catch (e: ParserConfigurationException) {
            throw TcXmlParseException(formatMessage("Failed to configure secure XML parser: ${e.message}", fileName), e)
        } catch (e: IOException) {
            throw TcXmlParseException(formatMessage("I/O error while parsing TwinCAT XML: ${e.message}", fileName), e)
        }
    }

    private fun createSecureDocumentBuilderFactory(): DocumentBuilderFactory {
        val factory = DocumentBuilderFactory.newDefaultInstance()
        factory.isNamespaceAware = false
        factory.isCoalescing = false
        factory.isExpandEntityReferences = false
        factory.isXIncludeAware = false
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        return factory
    }

    private fun childElements(parent: Element): List<Element> {
        val children = parent.childNodes
        val result = ArrayList<Element>(children.length)
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                result.add(node as Element)
            }
        }
        return result
    }

    private fun requireNonBlankAttribute(
        element: Element,
        attrName: String,
        contextDescription: String,
        fileName: String?,
    ): String {
        val value = element.getAttribute(attrName).trim()
        if (value.isEmpty()) {
            throw TcXmlParseException(
                formatMessage("$contextDescription is missing required non-empty '$attrName' attribute", fileName),
            )
        }
        return value
    }

    private fun formatMessage(detail: String, fileName: String?): String =
        if (fileName.isNullOrBlank()) detail else "[$fileName] $detail"
}
