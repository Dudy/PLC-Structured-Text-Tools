package de.podolak.tools.twincat.st.lang

import com.intellij.ide.FileIconProvider
import com.intellij.ide.IconProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPouKind
import java.io.IOException
import java.nio.charset.StandardCharsets
import javax.swing.Icon

/**
 * Provides TwinCAT-specific file icons in the Project View, navigation popups, and editor tabs.
 *
 * For `.TcPOU` files, inspects only the leading header prefix of the file to distinguish
 * `PROGRAM`, `FUNCTION_BLOCK`, and `FUNCTION` declarations without parsing the entire XML document.
 */
class TcIconProvider : IconProvider(), FileIconProvider, DumbAware {

    override fun getIcon(element: PsiElement, flags: Int): Icon? {
        if (element !is PsiFile) return null
        val virtualFile = element.virtualFile ?: element.originalFile.virtualFile ?: return null
        return iconForVirtualFile(virtualFile)
    }

    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? =
        iconForVirtualFile(file)

    companion object {
        private const val MAX_HEADER_BYTES = 4096
        private const val DECLARATION_OPEN_TAG = "<declaration"
        private const val DECLARATION_CLOSE_TAG = "</declaration>"
        private const val CDATA_OPEN = "<![CDATA["
        private const val CDATA_CLOSE = "]]>"

        /**
         * Resolves the TwinCAT icon for [file], or returns `null` if [file] is not a recognized TwinCAT file.
         */
        fun iconForVirtualFile(file: VirtualFile): Icon? {
            if (file.isDirectory) return null
            if (TcFileTypes.isPlcProjectFile(file)) return TcIcons.TC_PLCPROJ

            return when (TcFileTypes.kindOf(file)) {
                TcFileKind.POU -> iconForPouKind(detectPouKind(file))
                TcFileKind.DUT -> TcIcons.TC_DUT
                TcFileKind.GVL -> TcIcons.TC_GVL
                null -> null
            }
        }

        /**
         * Maps a [TcPouKind] to its corresponding icon, falling back to [TcIcons.TC_POU].
         */
        fun iconForPouKind(pouKind: TcPouKind): Icon = when (pouKind) {
            TcPouKind.PROGRAM -> TcIcons.TC_PRG
            TcPouKind.FUNCTION_BLOCK -> TcIcons.TC_FB
            TcPouKind.FUNCTION -> TcIcons.TC_FUN
            TcPouKind.UNKNOWN -> TcIcons.TC_POU
        }

        /**
         * Fast header-only detection of [TcPouKind] from a `.TcPOU` [VirtualFile].
         */
        fun detectPouKind(file: VirtualFile): TcPouKind {
            val header = readHeaderPrefix(file) ?: return TcPouKind.UNKNOWN
            return detectPouKind(header)
        }

        /**
         * Detects [TcPouKind] from the leading keyword inside `<Declaration>` of a TwinCAT `.TcPOU`
         * XML prefix, skipping leading whitespace, comments, and `{attribute ...}` pragmas.
         */
        fun detectPouKind(xmlHeader: CharSequence): TcPouKind {
            val declaration = extractDeclarationSlice(xmlHeader) ?: return TcPouKind.UNKNOWN
            val keyword = readFirstIdentifier(declaration) ?: return TcPouKind.UNKNOWN

            return when {
                keyword.equals("FUNCTION_BLOCK", ignoreCase = true) -> TcPouKind.FUNCTION_BLOCK
                keyword.equals("PROGRAM", ignoreCase = true) -> TcPouKind.PROGRAM
                keyword.equals("FUNCTION", ignoreCase = true) -> TcPouKind.FUNCTION
                else -> TcPouKind.UNKNOWN
            }
        }

        private fun readHeaderPrefix(file: VirtualFile): String? {
            if (!file.isValid || file.isDirectory) return null
            return try {
                file.inputStream.use { stream ->
                    val buffer = ByteArray(MAX_HEADER_BYTES)
                    var totalRead = 0
                    while (totalRead < buffer.size) {
                        val read = stream.read(buffer, totalRead, buffer.size - totalRead)
                        if (read <= 0) break
                        totalRead += read
                    }
                    if (totalRead == 0) "" else String(buffer, 0, totalRead, StandardCharsets.UTF_8)
                }
            } catch (_: IOException) {
                null
            }
        }

        private fun extractDeclarationSlice(xml: CharSequence): CharSequence? {
            val tagStart = findDeclarationStartTag(xml)
            if (tagStart < 0) return null

            val tagEnd = xml.indexOf('>', startIndex = tagStart + DECLARATION_OPEN_TAG.length)
            if (tagEnd < 0) return null

            // Self-closing <Declaration/> contains no declaration body.
            var beforeClose = tagEnd - 1
            while (beforeClose > tagStart && xml[beforeClose].isWhitespace()) {
                beforeClose--
            }
            if (xml[beforeClose] == '/') return null

            var contentStart = tagEnd + 1
            val closeTag = xml.indexOf(DECLARATION_CLOSE_TAG, startIndex = contentStart, ignoreCase = true)
            var contentEnd = if (closeTag >= 0) closeTag else xml.length

            while (contentStart < contentEnd && xml[contentStart].isWhitespace()) {
                contentStart++
            }

            if (contentStart + CDATA_OPEN.length <= contentEnd &&
                xml.regionMatches(contentStart, CDATA_OPEN, 0, CDATA_OPEN.length, ignoreCase = false)
            ) {
                contentStart += CDATA_OPEN.length
                val cdataClose = xml.indexOf(CDATA_CLOSE, startIndex = contentStart)
                if (cdataClose in contentStart until contentEnd) {
                    contentEnd = cdataClose
                }
            }

            return if (contentStart < contentEnd) xml.subSequence(contentStart, contentEnd) else null
        }

        private fun findDeclarationStartTag(xml: CharSequence): Int {
            var index = 0
            val tagLen = DECLARATION_OPEN_TAG.length
            while (index <= xml.length - tagLen) {
                val candidate = xml.indexOf(DECLARATION_OPEN_TAG, startIndex = index, ignoreCase = true)
                if (candidate < 0) return -1
                val afterTag = candidate + tagLen
                if (afterTag < xml.length) {
                    val nextChar = xml[afterTag]
                    if (nextChar == '>' || nextChar == '/' || nextChar.isWhitespace()) {
                        return candidate
                    }
                }
                index = candidate + tagLen
            }
            return -1
        }

        private fun readFirstIdentifier(declaration: CharSequence): String? {
            val len = declaration.length
            var i = 0

            while (i < len) {
                val ch = declaration[i]
                when {
                    ch.isWhitespace() || ch == '\uFEFF' -> i++

                    // Single-line comment: // ...
                    ch == '/' && i + 1 < len && declaration[i + 1] == '/' -> {
                        i += 2
                        while (i < len && declaration[i] != '\n' && declaration[i] != '\r') {
                            i++
                        }
                    }

                    // C-style block comment: /* ... */
                    ch == '/' && i + 1 < len && declaration[i + 1] == '*' -> {
                        i += 2
                        var closed = false
                        while (i + 1 < len) {
                            if (declaration[i] == '*' && declaration[i + 1] == '/') {
                                i += 2
                                closed = true
                                break
                            }
                            i++
                        }
                        if (!closed) return null
                    }

                    // IEC 61131-3 nestable block comment: (* ... *)
                    ch == '(' && i + 1 < len && declaration[i + 1] == '*' -> {
                        i += 2
                        var depth = 1
                        while (i + 1 < len && depth > 0) {
                            if (declaration[i] == '(' && declaration[i + 1] == '*') {
                                depth++
                                i += 2
                            } else if (declaration[i] == '*' && declaration[i + 1] == ')') {
                                depth--
                                i += 2
                            } else {
                                i++
                            }
                        }
                        if (depth != 0) return null
                    }

                    // TwinCAT attribute pragma: {attribute '...'}
                    ch == '{' -> {
                        i++
                        var inSingleQuote = false
                        var closed = false
                        while (i < len) {
                            val cur = declaration[i]
                            if (inSingleQuote && cur == '$' && i + 1 < len) {
                                i += 2
                                continue
                            }
                            if (cur == '\'') {
                                inSingleQuote = !inSingleQuote
                            } else if (cur == '}' && !inSingleQuote) {
                                i++
                                closed = true
                                break
                            }
                            i++
                        }
                        if (!closed) return null
                    }

                    else -> break
                }
            }

            if (i >= len || !isIdentifierStart(declaration[i])) return null
            val start = i
            i++
            while (i < len && isIdentifierPart(declaration[i])) {
                i++
            }
            return declaration.subSequence(start, i).toString()
        }

        private fun isIdentifierStart(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_'

        private fun isIdentifierPart(ch: Char): Boolean =
            isIdentifierStart(ch) || ch in '0'..'9'
    }
}
