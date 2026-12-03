package de.podolak.tools.twincat.st.ui

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import de.podolak.tools.twincat.st.editor.TcStFileEditor
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcSymbolLocation
import de.podolak.tools.twincat.st.index.TcSymbolService
import java.nio.file.Path

/**
 * IntelliJ console [Filter] that scans TwinCAT ADS log lines for references to indexed
 * POUs, DUTs, GVLs, or `POU.Method` / `GVL.Member` identifiers (with optional `:line` suffix,
 * e.g. `FB_Conveyor:42`, `MAIN`, or `GVL_Plant.bEmergencyStop`) and turns them into clickable
 * navigation hyperlinks into the Structured Text editor.
 */
class AdsLogPouLinkFilter(
    private val project: Project,
    private val symbolLookup: (String) -> TcSymbolLocation? = { identifier ->
        resolveSymbolLocation(project, identifier)
    },
    private val navigator: (Project, TcSymbolLocation) -> Unit = ::navigateToSymbolLocation,
) : Filter, DumbAware {

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        if (line.isBlank()) return null

        val lineStartOffset = (entireLength - line.length).coerceAtLeast(0)
        val resultItems = mutableListOf<Filter.ResultItem>()

        for (match in IDENTIFIER_WITH_OPTIONAL_LINE_REGEX.findAll(line)) {
            val symbolName = match.groupValues[1]
            if (symbolName.isEmpty()) continue

            val baseLocation = symbolLookup(symbolName) ?: continue
            val explicitLineText = match.groupValues[2]
            val targetLocation = if (explicitLineText.isNotEmpty()) {
                val parsedLine = explicitLineText.toIntOrNull()?.coerceAtLeast(1) ?: baseLocation.stLine
                baseLocation.copy(stLine = parsedLine, stColumn = 1)
            } else {
                baseLocation
            }

            val startOffset = lineStartOffset + match.range.first
            val endOffset = lineStartOffset + match.range.last + 1
            resultItems.add(
                Filter.ResultItem(
                    startOffset,
                    endOffset,
                    HyperlinkInfo { targetProject ->
                        navigator(targetProject, targetLocation)
                    },
                ),
            )
        }

        return if (resultItems.isEmpty()) null else Filter.Result(resultItems)
    }

    companion object {
        private val IDENTIFIER_WITH_OPTIONAL_LINE_REGEX = Regex(
            """(?<![A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*)(?::(\d+))?""",
        )

        /**
         * Resolves a TwinCAT identifier (POU, DUT, GVL, `POU.Method`, `GVL.Variable`, `ENUM.Value`,
         * or a TwinCAT source filename like `FB_Conveyor.TcPOU`) to its [TcSymbolLocation] in the project.
         * Never resolves built-in catalog definitions (`<builtin>`).
         */
        fun resolveSymbolLocation(project: Project, identifier: String): TcSymbolLocation? {
            if (project.isDisposed) return null
            val trimmed = identifier.trim()
            if (trimmed.isEmpty()) return null

            val symbolService = runCatching { TcSymbolService.getInstance(project) }.getOrNull() ?: return null

            if ('.' in trimmed) {
                val parts = trimmed.split('.').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    if (parts.size == 2) {
                        val directMember = symbolService.resolveMember(parts[0], parts[1])
                        if (directMember != null) {
                            val memberLocation = directMember.location
                            if (memberLocation != null && isProjectFilePath(memberLocation.filePath)) {
                                return memberLocation
                            }
                            resolveTopLevelSymbol(symbolService, parts[0])?.let { return it }
                        }
                    } else {
                        resolveMemberChain(symbolService, parts)?.let { return it }
                    }
                }

                val ext = trimmed.substringAfterLast('.', "")
                if (isTwinCatSourceExtension(ext)) {
                    return resolveTopLevelSymbol(symbolService, trimmed.substringBeforeLast('.'))
                }
                return null
            }

            return resolveTopLevelSymbol(symbolService, trimmed)
        }

        /**
         * Opens [location] in IntelliJ IDEA, selecting the Structured Text tab and moving the caret
         * to `[TcSymbolLocation.stLine]` / `[TcSymbolLocation.stColumn]` via [TcStFileEditor.navigateToStLine]
         * when a projected editor is active.
         */
        fun navigateToSymbolLocation(project: Project, location: TcSymbolLocation) {
            if (project.isDisposed || !isProjectFilePath(location.filePath)) return

            val path = runCatching { Path.of(location.filePath).toAbsolutePath().normalize() }.getOrNull() ?: return
            val localFs = LocalFileSystem.getInstance()
            val virtualFile = localFs.findFileByNioFile(path)
                ?: localFs.refreshAndFindFileByNioFile(path)
                ?: return

            val targetLine1Based = location.stLine.coerceAtLeast(1)
            val targetColumn1Based = location.stColumn.coerceAtLeast(1)
            val descriptor = OpenFileDescriptor(
                project,
                virtualFile,
                targetLine1Based - 1,
                targetColumn1Based - 1,
            )

            val fileEditorManager = FileEditorManager.getInstance(project)
            val openedEditors = fileEditorManager.openEditor(descriptor, true)
            val tcEditor = openedEditors.filterIsInstance<TcStFileEditor>().firstOrNull()
                ?: fileEditorManager.getEditors(virtualFile).filterIsInstance<TcStFileEditor>().firstOrNull()

            if (tcEditor != null) {
                tcEditor.navigateToStLine(targetLine1Based, targetColumn1Based)
            } else if (openedEditors.isEmpty()) {
                descriptor.navigate(true)
            }
        }

        private fun resolveTopLevelSymbol(symbolService: TcSymbolService, name: String): TcSymbolLocation? {
            val type = symbolService.findType(name)
            if (type != null && !type.isBuiltin && isProjectFilePath(type.filePath)) {
                val loc = type.location
                if (loc != null && isProjectFilePath(loc.filePath)) {
                    return loc
                }
                return TcSymbolLocation(
                    filePath = type.filePath,
                    stLine = 1,
                    stColumn = 1,
                )
            }

            val filePath = symbolService.findFileForObjectName(name)
            if (filePath != null && isProjectFilePath(filePath)) {
                return TcSymbolLocation(
                    filePath = filePath,
                    stLine = 1,
                    stColumn = 1,
                )
            }
            return null
        }

        private fun resolveMemberChain(symbolService: TcSymbolService, parts: List<String>): TcSymbolLocation? {
            val rootType = symbolService.findType(parts[0]) ?: return null
            if (rootType.isBuiltin || !isProjectFilePath(rootType.filePath)) return null

            var currentOwnerName = rootType.name
            var lastLocation: TcSymbolLocation? = null

            for (index in 1 until parts.size) {
                val member = symbolService.resolveMember(currentOwnerName, parts[index]) ?: return null
                val loc = member.location
                if (loc != null && isProjectFilePath(loc.filePath)) {
                    lastLocation = loc
                }
                if (index < parts.lastIndex) {
                    val rawMemberType = member.typeName ?: return null
                    val nextTypeName = symbolService.resolveVariableType(rawMemberType)
                    if (nextTypeName.isEmpty()) return null
                    currentOwnerName = nextTypeName
                }
            }

            return lastLocation ?: resolveTopLevelSymbol(symbolService, parts[0])
        }

        private fun isProjectFilePath(filePath: String): Boolean =
            filePath.isNotBlank() &&
                filePath != TcBuiltinCatalog.BUILTIN_FILE_PATH &&
                !filePath.startsWith("<")

        private fun isTwinCatSourceExtension(extension: String): Boolean =
            extension.equals("TcPOU", ignoreCase = true) ||
                extension.equals("TcDUT", ignoreCase = true) ||
                extension.equals("TcGVL", ignoreCase = true) ||
                extension.equals("st", ignoreCase = true)
    }
}
