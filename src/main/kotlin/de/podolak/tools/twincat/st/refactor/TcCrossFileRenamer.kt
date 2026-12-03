package de.podolak.tools.twincat.st.refactor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiReference
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.listeners.RefactoringElementListener
import com.intellij.ui.EditorNotifications
import com.intellij.util.IncorrectOperationException
import de.podolak.tools.twincat.st.editor.TcEditorRegistry
import de.podolak.tools.twincat.st.editor.TcOpenEditorRegistry
import de.podolak.tools.twincat.st.editor.TcStFileEditor
import de.podolak.tools.twincat.st.editor.TcSyncStatus
import de.podolak.tools.twincat.st.editor.TcVirtualStFile
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.index.TcVarScope
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.TcDutFileType
import de.podolak.tools.twincat.st.lang.TcFileTypes
import de.podolak.tools.twincat.st.lang.TcGvlFileType
import de.podolak.tools.twincat.st.lang.TcPouFileType
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMemberKind
import de.podolak.tools.twincat.st.model.TcMemberRef
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StPropertyGetDecl
import de.podolak.tools.twincat.st.psi.StPropertySetDecl
import de.podolak.tools.twincat.st.psi.StQualifiedName
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.psi.StTypeDefinition
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import de.podolak.tools.twincat.st.resolve.StReference
import de.podolak.tools.twincat.st.resolve.StReferenceResolver
import de.podolak.tools.twincat.st.resolve.TcBuiltinDocElement
import de.podolak.tools.twincat.st.resolve.TcProjectedNavigationTarget
import de.podolak.tools.twincat.st.resolve.TcResolvedSymbolElement
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcStSplitter
import de.podolak.tools.twincat.st.xml.TcXmlParseException
import de.podolak.tools.twincat.st.xml.TcXmlParser
import de.podolak.tools.twincat.st.xml.TcXmlPreservation
import de.podolak.tools.twincat.st.xml.TcXmlSerializer
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Canonical semantic identity of a rename target across standalone `.st` files and projected
 * TwinCAT XML (`.TcPOU`, `.TcDUT`, `.TcGVL`) documents.
 */
sealed interface TcRenameTarget {
    val oldName: String
    val declaringFilePath: String?

    data class TopLevelType(
        override val oldName: String,
        override val declaringFilePath: String?,
        val kind: TcSymbolKind? = null,
    ) : TcRenameTarget

    data class PouMember(
        override val oldName: String,
        override val declaringFilePath: String?,
        val ownerTypeName: String,
        val memberKind: TcSymbolKind? = null,
    ) : TcRenameTarget

    data class EnumValue(
        override val oldName: String,
        override val declaringFilePath: String?,
        val ownerEnumName: String,
    ) : TcRenameTarget

    data class StructField(
        override val oldName: String,
        override val declaringFilePath: String?,
        val ownerTypeName: String,
    ) : TcRenameTarget

    data class GlobalVar(
        override val oldName: String,
        override val declaringFilePath: String?,
        val ownerGvlName: String?,
    ) : TcRenameTarget

    data class PouVariable(
        override val oldName: String,
        override val declaringFilePath: String?,
        val ownerPouName: String,
        val scope: TcVarScope? = null,
    ) : TcRenameTarget

    data class MemberVariable(
        override val oldName: String,
        override val declaringFilePath: String?,
        val ownerPouName: String,
        val ownerMemberName: String,
        val accessorKind: String? = null,
    ) : TcRenameTarget

    data class LocalPsiElement(
        override val oldName: String,
        override val declaringFilePath: String?,
        val element: StNamedElement,
    ) : TcRenameTarget
}

/**
 * Summary returned after a successful atomic rename transaction.
 */
data class TcRenameSummary(
    val modifiedFilesCount: Int,
    val totalOccurrences: Int,
    val updatedFiles: List<VirtualFile>,
)

/**
 * Atomic, case-insensitive, scope-aware cross-file rename engine for TwinCAT 3.1 Structured Text
 * (`.st` files and `.TcPOU` / `.TcDUT` / `.TcGVL` XML files).
 *
 * All affected TwinCAT XML files are projected, rewritten, split via [TcStSplitter.split], and
 * serialized via [TcXmlSerializer.serializeToBytes] in memory **before** any byte is written to
 * disk or any open [TcStFileEditor] document is modified. Any [StSplitResult.StructuralError],
 * XML parse error, read-only target, or I/O error aborts or rolls back the entire transaction so
 * zero files or open buffers are left partially updated.
 */
object TcCrossFileRenamer {

    private val LOG: Logger = Logger.getInstance(TcCrossFileRenamer::class.java)
    private val namesValidator = StNamesValidator()
    private val selfWriteRequestor = Any()
    private val LINE_IDS_NAME_ATTR_REGEX = Regex("""(<LineIds\b[^>]*?\bName\s*=\s*")([^"]*)(")""")

    private data class PlannedXmlEdit(
        val vf: VirtualFile,
        val backingPath: String,
        val originalDiskBytes: ByteArray,
        val newXmlBytes: ByteArray,
        val finalModel: TcObjectModel,
        val finalSourceMap: StXmlSourceMap,
        val reprojectedStText: String,
        val openEditors: List<TcStFileEditor>,
        val occurrenceCount: Int,
    )

    private data class PlannedStEdit(
        val vf: VirtualFile,
        val path: String,
        val document: Document?,
        val originalText: String,
        val updatedText: String,
        val occurrenceCount: Int,
    )

    private data class RenamePlan(
        val target: TcRenameTarget,
        val newName: String,
        val xmlEdits: List<PlannedXmlEdit>,
        val stEdits: List<PlannedStEdit>,
    )

    private data class XmlBackup(
        val vf: VirtualFile,
        val originalBytes: ByteArray,
    )

    private data class StBackup(
        val vf: VirtualFile,
        val document: Document?,
        val originalText: String,
        val originalBytes: ByteArray,
    )

    private data class EditorBackup(
        val editor: TcStFileEditor,
        val originalStText: String,
        val originalModel: TcObjectModel,
        val originalSourceMap: StXmlSourceMap,
        val originalDiskHash: String,
        val originalStatus: TcSyncStatus,
        val originalStatusMessage: String?,
    )

    /**
     * Executes an atomic cross-file rename of [targetElement] to [newName] across all `.st`,
     * `.TcPOU`, `.TcDUT`, and `.TcGVL` files (and open [TcStFileEditor] buffers) in [project].
     *
     * @throws IncorrectOperationException if [targetElement] cannot be renamed, [newName] is not
     *   a valid non-keyword IEC 61131-3 identifier, any affected file fails [TcStSplitter.split]
     *   with [StSplitResult.StructuralError], or an I/O error occurs.
     */
    @Throws(IncorrectOperationException::class)
    @JvmOverloads
    fun rename(
        project: Project,
        targetElement: PsiElement,
        newName: String,
        listener: RefactoringElementListener? = null,
    ): TcRenameSummary {
        val unwrapped = unwrapTargetElement(targetElement)
            ?: throw IncorrectOperationException("Unsupported rename target: ${targetElement.javaClass.simpleName}")
        if (unwrapped is TcBuiltinDocElement) {
            throw IncorrectOperationException("Built-in TwinCAT symbol '${unwrapped.name}' cannot be renamed")
        }
        if (!namesValidator.isIdentifier(newName, project)) {
            throw IncorrectOperationException("Invalid Structured Text identifier: '$newName'")
        }

        val target = ReadAction.compute<TcRenameTarget?, RuntimeException> {
            describeTarget(unwrapped)
        } ?: throw IncorrectOperationException("Cannot determine rename target identity for '$unwrapped'")

        if (target.oldName == newName) {
            return TcRenameSummary(0, 0, emptyList())
        }

        val plan = ReadAction.compute<RenamePlan, RuntimeException> {
            buildAndValidatePlan(project, unwrapped, target, newName)
        }

        if (plan.xmlEdits.isEmpty() && plan.stEdits.isEmpty()) {
            return TcRenameSummary(0, 0, emptyList())
        }

        executeAtomicCommit(project, plan)

        if (listener != null) {
            val postElement = ReadAction.compute<PsiElement, RuntimeException> {
                findPostRenameElement(project, unwrapped, plan, newName) ?: targetElement
            }
            listener.elementRenamed(postElement)
        }

        val updatedFiles = plan.xmlEdits.map { it.vf } + plan.stEdits.map { it.vf }
        val totalOccurrences = plan.xmlEdits.sumOf { it.occurrenceCount } + plan.stEdits.sumOf { it.occurrenceCount }
        return TcRenameSummary(
            modifiedFilesCount = updatedFiles.size,
            totalOccurrences = totalOccurrences,
            updatedFiles = updatedFiles,
        )
    }

    /**
     * Collects [PsiReference] occurrences for [targetElement] within [searchScope] across `.st`
     * files and open projected ST editors (used by [StRenamePsiElementProcessor.findReferences]).
     */
    fun collectPsiReferences(
        project: Project,
        targetElement: PsiElement,
        searchScope: SearchScope,
    ): List<PsiReference> {
        val unwrapped = unwrapTargetElement(targetElement) ?: return emptyList()
        if (unwrapped is TcBuiltinDocElement) return emptyList()
        val target = describeTarget(unwrapped) ?: return emptyList()

        val result = mutableListOf<PsiReference>()
        val psiManager = PsiManager.getInstance(project)
        val visitedPathKeys = HashSet<String>()

        if (searchScope is GlobalSearchScope && !DumbService.isDumb(project)) {
            val stFiles = try {
                FileTypeIndex.getFiles(StFileType, searchScope)
            } catch (_: IndexNotReadyException) {
                emptyList()
            }
            for (vf in stFiles) {
                if (!vf.isValid || vf.isDirectory) continue
                val key = TcVirtualStFile.pathLookupKey(vf.path)
                if (!visitedPathKeys.add(key)) continue
                val psiFile = psiManager.findFile(vf) as? StFile ?: continue
                collectReferencesInPsiFile(psiFile, target, result)
            }
        }

        val containingFile = unwrapped.containingFile
        if (containingFile is StFile) {
            val path = StReferenceResolver.resolvePsiFilePath(containingFile)
            val key = path?.let(TcVirtualStFile::pathLookupKey)
            if (key == null || visitedPathKeys.add(key)) {
                collectReferencesInPsiFile(containingFile, target, result)
            }
        }

        return result
    }

    /**
     * Unwraps [TcProjectedNavigationTarget] to its underlying [StNamedElement], returning
     * `null` for unsupported elements.
     */
    fun unwrapTargetElement(element: PsiElement?): PsiElement? = when (element) {
        null -> null
        is TcRenameableSymbolElement -> element.resolved.takeIf { it.isValid && it.name.isNotBlank() }
        is TcProjectedNavigationTarget -> element.targetElement.takeIf { it.isValid }
        is TcResolvedSymbolElement -> element.takeIf { it.isValid && it.name.isNotBlank() }
        is StNamedElement -> element.takeIf { it.isValid && !it.name.isNullOrBlank() }
        is TcBuiltinDocElement -> element
        else -> null
    }

    // -------------------------------------------------------------------------
    // Phase 1 & 2: Discovery, Occurrence Resolution & Full Split Validation
    // -------------------------------------------------------------------------

    private fun buildAndValidatePlan(
        project: Project,
        unwrappedElement: PsiElement,
        target: TcRenameTarget,
        newName: String,
    ): RenamePlan {
        val candidateFiles = discoverCandidateFiles(project, unwrappedElement, target)
        val openEditorsByKey = collectOpenEditorsByPathKey(project)

        val xmlEdits = mutableListOf<PlannedXmlEdit>()
        val stEdits = mutableListOf<PlannedStEdit>()
        val psiFileFactory = PsiFileFactory.getInstance(project)
        val psiDocumentManager = PsiDocumentManager.getInstance(project)
        val psiManager = PsiManager.getInstance(project)
        val fileDocManager = FileDocumentManager.getInstance()

        for (vf in candidateFiles) {
            if (!vf.isValid || vf.isDirectory) continue
            val normalizedPath = TcVirtualStFile.normalizePath(vf.path)
            val pathKey = TcVirtualStFile.pathLookupKey(normalizedPath)
            val fileKind = TcFileTypes.kindOf(vf)

            if (fileKind != null) {
                val openEditors = openEditorsByKey[pathKey].orEmpty().filter { !it.isDisposed() }
                val originalDiskBytes = try {
                    vf.contentsToByteArray()
                } catch (e: IOException) {
                    throw IncorrectOperationException(
                        "Failed to read TwinCAT XML file '${vf.name}': ${e.message ?: "I/O error"}",
                        e,
                    )
                }

                val isTargetDeclaringFile = target.declaringFilePath != null &&
                    sameNormalizedPath(normalizedPath, target.declaringFilePath!!)

                val baseModel: TcObjectModel
                val stText: String
                val effectivePsi: StFile

                if (openEditors.isNotEmpty()) {
                    val primaryEditor = openEditors.first()
                    baseModel = primaryEditor.getOriginalModel()
                    stText = primaryEditor.getStDocument().text
                    val editorDoc = primaryEditor.getStDocument()
                    val existingPsi = if (!psiDocumentManager.isUncommited(editorDoc)) {
                        psiDocumentManager.getPsiFile(editorDoc) as? StFile
                    } else {
                        null
                    }
                    effectivePsi = existingPsi ?: createEphemeralProjectedPsiFile(
                        psiFileFactory = psiFileFactory,
                        backingFile = vf,
                        backingPath = normalizedPath,
                        stText = stText,
                        model = baseModel,
                    )
                } else {
                    baseModel = try {
                        TcXmlParser.parseBytes(originalDiskBytes, fileName = vf.name)
                    } catch (e: TcXmlParseException) {
                        if (isTargetDeclaringFile) {
                            throw IncorrectOperationException(
                                "Cannot rename inside invalid TwinCAT XML file '${vf.name}': ${e.message}",
                                e,
                            )
                        }
                        continue
                    }
                    stText = TcStProjector.project(baseModel).stText
                    effectivePsi = createEphemeralProjectedPsiFile(
                        psiFileFactory = psiFileFactory,
                        backingFile = vf,
                        backingPath = normalizedPath,
                        stText = stText,
                        model = baseModel,
                    )
                }

                val ranges = findMatchingTextRanges(
                    psiFile = effectivePsi,
                    target = target,
                    backingPath = normalizedPath,
                    modelHint = baseModel,
                )

                val declaringPath = target.declaringFilePath
                val isDeclaringGvl = target is TcRenameTarget.TopLevelType &&
                    baseModel is TcGvlModel &&
                    baseModel.name.equals(target.oldName, ignoreCase = true) &&
                    (declaringPath == null || sameNormalizedPath(normalizedPath, declaringPath))

                if (ranges.isEmpty() && !isDeclaringGvl) {
                    continue
                }

                if (!vf.isWritable) {
                    throw IncorrectOperationException("TwinCAT XML file '${vf.name}' is read-only")
                }
                val conflictEditor = openEditors.firstOrNull { it.getSyncStatus() == TcSyncStatus.EXTERNAL_CONFLICT }
                if (conflictEditor != null) {
                    throw IncorrectOperationException(
                        "Cannot rename while '${vf.name}' has an unresolved external conflict",
                    )
                }

                val updatedStText = applyReplacements(stText, ranges, newName)
                val preparedModel = prepareModelForRename(baseModel, target, newName, normalizedPath)

                val splitResult = TcStSplitter.split(updatedStText, preparedModel)
                if (splitResult is StSplitResult.StructuralError) {
                    val lineSuffix = splitResult.stLine?.let { " at line $it" }.orEmpty()
                    throw IncorrectOperationException(
                        "Cannot complete rename because '${vf.name}' has a structural error$lineSuffix: ${splitResult.message}",
                    )
                }
                val success = splitResult as StSplitResult.Success
                val finalModel = finalizeModelAfterRename(success.model, baseModel, target, newName, normalizedPath)
                val finalProjection = TcStProjector.project(finalModel)
                val newXmlBytes = TcXmlSerializer.serializeToBytes(finalModel)

                xmlEdits.add(
                    PlannedXmlEdit(
                        vf = vf,
                        backingPath = normalizedPath,
                        originalDiskBytes = originalDiskBytes,
                        newXmlBytes = newXmlBytes,
                        finalModel = finalModel,
                        finalSourceMap = finalProjection.sourceMap,
                        reprojectedStText = finalProjection.stText,
                        openEditors = openEditors,
                        occurrenceCount = ranges.size,
                    ),
                )
            } else if (vf.name.endsWith(".st", ignoreCase = true)) {
                val doc = fileDocManager.getDocument(vf)
                val originalText = doc?.text ?: try {
                    String(vf.contentsToByteArray(), StandardCharsets.UTF_8)
                } catch (e: IOException) {
                    throw IncorrectOperationException(
                        "Failed to read Structured Text file '${vf.name}': ${e.message ?: "I/O error"}",
                        e,
                    )
                }

                val existingPsi = when {
                    doc != null && !psiDocumentManager.isUncommited(doc) -> psiDocumentManager.getPsiFile(doc) as? StFile
                    doc == null -> psiManager.findFile(vf) as? StFile
                    else -> null
                }
                val effectivePsi = existingPsi ?: createEphemeralStPsiFile(
                    psiFileFactory = psiFileFactory,
                    file = vf,
                    path = normalizedPath,
                    text = originalText,
                )

                val ranges = findMatchingTextRanges(
                    psiFile = effectivePsi,
                    target = target,
                    backingPath = normalizedPath,
                    modelHint = null,
                )
                if (ranges.isEmpty()) continue

                if (!vf.isWritable) {
                    throw IncorrectOperationException("Structured Text file '${vf.name}' is read-only")
                }

                val updatedText = applyReplacements(originalText, ranges, newName)
                stEdits.add(
                    PlannedStEdit(
                        vf = vf,
                        path = normalizedPath,
                        document = doc,
                        originalText = originalText,
                        updatedText = updatedText,
                        occurrenceCount = ranges.size,
                    ),
                )
            }
        }

        return RenamePlan(
            target = target,
            newName = newName,
            xmlEdits = xmlEdits,
            stEdits = stEdits,
        )
    }

    // -------------------------------------------------------------------------
    // Phase 3: Atomic Commit & Rollback
    // -------------------------------------------------------------------------

    private fun executeAtomicCommit(project: Project, plan: RenamePlan) {
        val app = ApplicationManager.getApplication()
        val commitBlock = {
            performCommitWithRollback(project, plan)
        }

        when {
            app == null || app.isWriteAccessAllowed -> commitBlock()
            app.isDispatchThread -> WriteCommandAction.runWriteCommandAction(project, "Rename '${plan.target.oldName}' to '${plan.newName}'", null, commitBlock)
            else -> app.invokeAndWait {
                WriteCommandAction.runWriteCommandAction(project, "Rename '${plan.target.oldName}' to '${plan.newName}'", null, commitBlock)
            }
        }
    }

    private fun performCommitWithRollback(project: Project, plan: RenamePlan) {
        val xmlBackups = ArrayList<XmlBackup>(plan.xmlEdits.size)
        val stBackups = ArrayList<StBackup>(plan.stEdits.size)
        val editorBackups = ArrayList<EditorBackup>()
        val psiDocumentManager = PsiDocumentManager.getInstance(project)
        val fileDocumentManager = FileDocumentManager.getInstance()

        try {
            for (edit in plan.xmlEdits) {
                val newDiskHash = TcStFileEditor.computeSha256(edit.newXmlBytes)

                // Snapshot and pre-update open editors BEFORE writing XML so lastDiskHash matches
                // during VFS_CHANGES and TcDocumentSyncService never flags EXTERNAL_CONFLICT.
                for (editor in edit.openEditors) {
                    if (editor.isDisposed()) continue
                    val stDoc = editor.getStDocument()
                    editorBackups.add(
                        EditorBackup(
                            editor = editor,
                            originalStText = stDoc.text,
                            originalModel = editor.getOriginalModel(),
                            originalSourceMap = editor.getCurrentSourceMap(),
                            originalDiskHash = editor.lastDiskHash,
                            originalStatus = editor.getSyncStatus(),
                            originalStatusMessage = editor.getSyncStatusMessage(),
                        ),
                    )
                    updateEditorBufferText(editor, edit.reprojectedStText)
                    editor.updateAfterSave(
                        newModel = edit.finalModel,
                        newSourceMap = edit.finalSourceMap,
                        newDiskHash = newDiskHash,
                        xmlBytes = edit.newXmlBytes,
                    )
                }

                xmlBackups.add(XmlBackup(edit.vf, edit.originalDiskBytes))
                if (!edit.originalDiskBytes.contentEquals(edit.newXmlBytes)) {
                    edit.vf.setBinaryContent(edit.newXmlBytes, -1L, -1L, selfWriteRequestor)
                }

                for (editor in edit.openEditors) {
                    if (editor.isDisposed()) continue
                    editor.updateAfterSave(
                        newModel = edit.finalModel,
                        newSourceMap = edit.finalSourceMap,
                        newDiskHash = newDiskHash,
                        xmlBytes = edit.newXmlBytes,
                    )
                    psiDocumentManager.commitDocument(editor.getStDocument())
                }
            }

            for (edit in plan.stEdits) {
                val doc = edit.document
                val originalBytes = edit.vf.contentsToByteArray()
                stBackups.add(StBackup(edit.vf, doc, edit.originalText, originalBytes))

                if (doc != null) {
                    if (doc.text != edit.updatedText) {
                        doc.setText(edit.updatedText)
                    }
                    psiDocumentManager.commitDocument(doc)
                    fileDocumentManager.saveDocument(doc)
                } else {
                    edit.vf.setBinaryContent(edit.updatedText.toByteArray(StandardCharsets.UTF_8), -1L, -1L, selfWriteRequestor)
                }
            }
        } catch (err: Throwable) {
            if (err is CancellationException || err is ControlFlowException) throw err
            rollbackChanges(project, xmlBackups, stBackups, editorBackups)
            if (err is IncorrectOperationException) throw err
            throw IncorrectOperationException(
                "Cross-file rename failed and was rolled back: ${err.message ?: err.javaClass.simpleName}",
                err,
            )
        }

        // Refresh TcSymbolService and editor notifications cleanly after full commit
        refreshSymbolsAndNotifications(project, plan)
    }

    private fun rollbackChanges(
        project: Project,
        xmlBackups: List<XmlBackup>,
        stBackups: List<StBackup>,
        editorBackups: List<EditorBackup>,
    ) {
        val psiDocumentManager = PsiDocumentManager.getInstance(project)
        val fileDocumentManager = FileDocumentManager.getInstance()

        for (backup in stBackups.asReversed()) {
            runCatching {
                val doc = backup.document
                if (doc != null) {
                    if (doc.text != backup.originalText) {
                        doc.setText(backup.originalText)
                    }
                    psiDocumentManager.commitDocument(doc)
                    fileDocumentManager.saveDocument(doc)
                } else if (backup.vf.isValid) {
                    backup.vf.setBinaryContent(backup.originalBytes, -1L, -1L, selfWriteRequestor)
                }
            }.onFailure { LOG.warn("Rollback failed for ST file '${backup.vf.path}'", it) }
        }

        for (backup in xmlBackups.asReversed()) {
            runCatching {
                if (backup.vf.isValid) {
                    backup.vf.setBinaryContent(backup.originalBytes, -1L, -1L, selfWriteRequestor)
                }
            }.onFailure { LOG.warn("Rollback failed for TwinCAT XML file '${backup.vf.path}'", it) }
        }

        for (backup in editorBackups.asReversed()) {
            runCatching {
                val editor = backup.editor
                if (editor.isDisposed()) return@runCatching
                if (backup.originalStatus == TcSyncStatus.CLEAN) {
                    editor.reloadFromBackingFile()
                } else {
                    updateEditorBufferText(editor, backup.originalStText)
                    editor.updateSyncState(
                        status = backup.originalStatus,
                        message = backup.originalStatusMessage,
                        model = backup.originalModel,
                        sourceMap = backup.originalSourceMap,
                    )
                    psiDocumentManager.commitDocument(editor.getStDocument())
                }
            }.onFailure { LOG.warn("Rollback failed for open editor '${backup.editor.backingFilePath}'", it) }
        }
    }

    private fun refreshSymbolsAndNotifications(project: Project, plan: RenamePlan) {
        val symbolService = TcSymbolService.getInstance(project)
        val notifications = runCatching { EditorNotifications.getInstance(project) }.getOrNull()

        for (edit in plan.xmlEdits) {
            runCatching {
                symbolService.clearLiveBuffer(edit.backingPath)
                symbolService.invalidate(edit.backingPath)
                if (edit.openEditors.isNotEmpty()) {
                    symbolService.updateFromProjectedSt(edit.backingPath, edit.reprojectedStText)
                }
            }.onFailure { err ->
                if (err is CancellationException || err is ControlFlowException) throw err
                LOG.warn("Failed to refresh TcSymbolService after rename for '${edit.backingPath}'", err)
            }
            if (notifications != null && edit.vf.isValid) {
                notifications.updateNotifications(edit.vf)
                for (editor in edit.openEditors) {
                    if (!editor.isDisposed() && editor.getVirtualStFile().isValid) {
                        notifications.updateNotifications(editor.getVirtualStFile())
                    }
                }
            }
        }

        for (edit in plan.stEdits) {
            runCatching {
                symbolService.clearLiveBuffer(edit.path)
                symbolService.invalidate(edit.path)
            }.onFailure { err ->
                if (err is CancellationException || err is ControlFlowException) throw err
                LOG.warn("Failed to refresh TcSymbolService after rename for '${edit.path}'", err)
            }
        }
    }

    private fun updateEditorBufferText(editor: TcStFileEditor, newText: String) {
        val stDoc = editor.getStDocument()
        val wasReadOnly = !stDoc.isWritable
        if (wasReadOnly) {
            stDoc.setReadOnly(false)
        }
        try {
            if (stDoc.text != newText) {
                stDoc.setText(newText)
            }
        } finally {
            if (wasReadOnly) {
                stDoc.setReadOnly(true)
            }
        }
    }

    // -------------------------------------------------------------------------
    // TwinCAT XML Model & <LineIds Name="..."> Preservation Helpers
    // -------------------------------------------------------------------------

    private fun prepareModelForRename(
        baseModel: TcObjectModel,
        target: TcRenameTarget,
        newName: String,
        filePath: String,
    ): TcObjectModel {
        if (baseModel !is TcPouModel) return baseModel

        return when (target) {
            is TcRenameTarget.TopLevelType -> {
                val matchesPou = baseModel.name.equals(target.oldName, ignoreCase = true) &&
                    (target.declaringFilePath == null || sameNormalizedPath(filePath, target.declaringFilePath))
                if (!matchesPou) return baseModel

                baseModel.copy(
                    lineIdsXml = updateLineIdsName(baseModel.lineIdsXml, newName),
                    methods = baseModel.methods.map { method ->
                        method.copy(lineIdsXml = updateLineIdsName(method.lineIdsXml, "$newName.${method.name}"))
                    },
                    properties = baseModel.properties.map { prop ->
                        prop.copy(
                            getter = prop.getter?.let { getter ->
                                getter.copy(lineIdsXml = updateLineIdsName(getter.lineIdsXml, "$newName.${prop.name}.Get"))
                            },
                            setter = prop.setter?.let { setter ->
                                setter.copy(lineIdsXml = updateLineIdsName(setter.lineIdsXml, "$newName.${prop.name}.Set"))
                            },
                        )
                    },
                    actions = baseModel.actions.map { action ->
                        action.copy(lineIdsXml = updateLineIdsName(action.lineIdsXml, "$newName.${action.name}"))
                    },
                )
            }

            is TcRenameTarget.PouMember -> {
                if (!baseModel.name.equals(target.ownerTypeName, ignoreCase = true)) return baseModel

                var updated = false
                val newMethods = baseModel.methods.map { method ->
                    if (method.name.equals(target.oldName, ignoreCase = true)) {
                        updated = true
                        method.copy(
                            name = newName,
                            lineIdsXml = updateLineIdsName(method.lineIdsXml, "${baseModel.name}.$newName"),
                        )
                    } else {
                        method
                    }
                }
                val newProperties = baseModel.properties.map { prop ->
                    if (prop.name.equals(target.oldName, ignoreCase = true)) {
                        updated = true
                        prop.copy(
                            name = newName,
                            getter = prop.getter?.let { getter ->
                                getter.copy(lineIdsXml = updateLineIdsName(getter.lineIdsXml, "${baseModel.name}.$newName.Get"))
                            },
                            setter = prop.setter?.let { setter ->
                                setter.copy(lineIdsXml = updateLineIdsName(setter.lineIdsXml, "${baseModel.name}.$newName.Set"))
                            },
                        )
                    } else {
                        prop
                    }
                }
                val newActions = baseModel.actions.map { action ->
                    if (action.name.equals(target.oldName, ignoreCase = true)) {
                        updated = true
                        action.copy(
                            name = newName,
                            lineIdsXml = updateLineIdsName(action.lineIdsXml, "${baseModel.name}.$newName"),
                        )
                    } else {
                        action
                    }
                }
                if (!updated) return baseModel

                val newMemberOrder = baseModel.memberOrder.map { ref ->
                    if (ref.name.equals(target.oldName, ignoreCase = true)) {
                        TcMemberRef(ref.kind, newName)
                    } else {
                        ref
                    }
                }
                baseModel.copy(
                    methods = newMethods,
                    properties = newProperties,
                    actions = newActions,
                    memberOrder = newMemberOrder,
                )
            }

            else -> baseModel
        }
    }

    private fun finalizeModelAfterRename(
        splitModel: TcObjectModel,
        originalModel: TcObjectModel,
        target: TcRenameTarget,
        newName: String,
        filePath: String,
    ): TcObjectModel {
        if (target is TcRenameTarget.TopLevelType &&
            splitModel is TcGvlModel &&
            originalModel.name.equals(target.oldName, ignoreCase = true) &&
            (target.declaringFilePath == null || sameNormalizedPath(filePath, target.declaringFilePath))
        ) {
            return splitModel.copy(
                name = newName,
                objectAttributes = updateNameAttribute(splitModel.objectAttributes, newName),
            )
        }
        return splitModel
    }

    private fun updateLineIdsName(lineIdsXml: String?, newLineIdsName: String): String? {
        if (lineIdsXml.isNullOrBlank()) return lineIdsXml
        val match = LINE_IDS_NAME_ATTR_REGEX.find(lineIdsXml) ?: return lineIdsXml
        val nameGroup = match.groups[2] ?: return lineIdsXml
        val escaped = TcXmlPreservation.escapeXmlAttribute(newLineIdsName)
        return lineIdsXml.replaceRange(nameGroup.range, escaped)
    }

    private fun updateNameAttribute(
        attributes: Map<String, String>,
        updatedName: String,
    ): Map<String, String> {
        if ("Name" !in attributes) return LinkedHashMap<String, String>(attributes).apply { put("Name", updatedName) }
        val updated = LinkedHashMap<String, String>(attributes.size)
        for ((k, v) in attributes) {
            updated[k] = if (k == "Name") updatedName else v
        }
        return updated
    }

    // -------------------------------------------------------------------------
    // Target Identity & PSI Occurrence Matching
    // -------------------------------------------------------------------------

    internal fun describeTarget(
        element: PsiElement,
        filePathOverride: String? = null,
        modelHint: TcObjectModel? = null,
    ): TcRenameTarget? {
        return when (element) {
            is TcProjectedNavigationTarget -> describeTarget(element.targetElement, filePathOverride, modelHint)

            is TcResolvedSymbolElement -> {
                val path = filePathOverride
                    ?: element.targetFile?.path?.let(TcVirtualStFile::normalizePath)
                    ?: element.location?.filePath?.let(TcVirtualStFile::normalizePath)

                element.memberSymbol?.let { member ->
                    val owner = element.ownerTypeSymbol?.name ?: member.ownerName
                    return TcRenameTarget.PouMember(
                        oldName = member.name,
                        declaringFilePath = path,
                        ownerTypeName = owner,
                        memberKind = member.kind,
                    )
                }

                element.enumValueSymbol?.let { enumVal ->
                    return TcRenameTarget.EnumValue(
                        oldName = enumVal.name,
                        declaringFilePath = path,
                        ownerEnumName = enumVal.ownerEnumName,
                    )
                }

                element.variableSymbol?.let { variable ->
                    when (variable.scope) {
                        TcVarScope.FIELD -> {
                            val owner = element.ownerTypeSymbol?.name ?: variable.ownerName.orEmpty()
                            return TcRenameTarget.StructField(
                                oldName = variable.name,
                                declaringFilePath = path,
                                ownerTypeName = owner,
                            )
                        }

                        TcVarScope.VAR_GLOBAL -> {
                            val owner = element.ownerTypeSymbol?.name ?: variable.ownerName
                            return TcRenameTarget.GlobalVar(
                                oldName = variable.name,
                                declaringFilePath = path,
                                ownerGvlName = owner,
                            )
                        }

                        else -> {
                            val rawOwner = variable.ownerName.orEmpty()
                            if ('.' in rawOwner) {
                                val ownerPou = rawOwner.substringBefore('.').trim()
                                val ownerMember = rawOwner.substringAfter('.').trim()
                                return TcRenameTarget.MemberVariable(
                                    oldName = variable.name,
                                    declaringFilePath = path,
                                    ownerPouName = ownerPou,
                                    ownerMemberName = ownerMember,
                                )
                            }
                            val ownerPou = element.ownerTypeSymbol?.name ?: rawOwner
                            return TcRenameTarget.PouVariable(
                                oldName = variable.name,
                                declaringFilePath = path,
                                ownerPouName = ownerPou,
                                scope = variable.scope,
                            )
                        }
                    }
                }

                element.typeSymbol?.let { typeSym ->
                    return TcRenameTarget.TopLevelType(
                        oldName = typeSym.name,
                        declaringFilePath = path,
                        kind = typeSym.kind,
                    )
                }

                null
            }

            is StNamedElement -> {
                val name = element.name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val psiFile = element.containingFile
                val path = filePathOverride ?: psiFile?.let(StReferenceResolver::resolvePsiFilePath)
                val effectiveModel = modelHint
                    ?: psiFile?.getUserData(TcVirtualStFile.TC_OBJECT_MODEL_KEY)
                    ?: psiFile?.virtualFile?.let(TcVirtualStFile::getObjectModel)

                when (element) {
                    is StProgramDecl -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.PROGRAM)
                    is StFunctionBlockDecl -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.FUNCTION_BLOCK)
                    is StFunctionDecl -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.FUNCTION)
                    is StInterfaceDecl -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.INTERFACE)
                    is StStructTypeDef -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.STRUCT)
                    is StUnionTypeDef -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.UNION)
                    is StEnumTypeDef -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.ENUM)
                    is StAliasTypeDef -> TcRenameTarget.TopLevelType(name, path, TcSymbolKind.ALIAS)
                    is StTypeDefinition -> TcRenameTarget.TopLevelType(name, path, null)

                    is StMethodDecl -> {
                        val owner = findEnclosingPouOrInterface(element)?.name.orEmpty()
                        TcRenameTarget.PouMember(name, path, owner, TcSymbolKind.METHOD)
                    }

                    is StPropertyDecl -> {
                        val owner = findEnclosingPouOrInterface(element)?.name.orEmpty()
                        TcRenameTarget.PouMember(name, path, owner, TcSymbolKind.PROPERTY)
                    }

                    is StActionDecl -> {
                        val owner = findEnclosingPouOrInterface(element)?.name.orEmpty()
                        TcRenameTarget.PouMember(name, path, owner, TcSymbolKind.ACTION)
                    }

                    is StEnumValue -> {
                        val ownerEnum = PsiTreeUtil.getParentOfType(element, StEnumTypeDef::class.java)?.name.orEmpty()
                        TcRenameTarget.EnumValue(name, path, ownerEnum)
                    }

                    is StVarNameDecl -> describeVarNameDecl(element, name, path, effectiveModel)

                    else -> TcRenameTarget.LocalPsiElement(name, path, element)
                }
            }

            else -> null
        }
    }

    private fun describeVarNameDecl(
        element: StVarNameDecl,
        name: String,
        path: String?,
        modelHint: TcObjectModel?,
    ): TcRenameTarget {
        val structOrUnion = PsiTreeUtil.getParentOfType(
            element,
            StStructTypeDef::class.java,
            StUnionTypeDef::class.java,
        )
        if (structOrUnion != null) {
            return TcRenameTarget.StructField(
                oldName = name,
                declaringFilePath = path,
                ownerTypeName = structOrUnion.name.orEmpty(),
            )
        }

        val varBlock = PsiTreeUtil.getParentOfType(element, StVarBlock::class.java)
        val scope = classifyVarBlockScope(varBlock)
        if (scope == TcVarScope.VAR_GLOBAL || modelHint is TcGvlModel) {
            val gvlOwner = (modelHint as? TcGvlModel)?.name
                ?: path?.takeIf { TcFileKind.fromFileName(it) == TcFileKind.GVL }?.let(::deriveBaseName)
            return TcRenameTarget.GlobalVar(
                oldName = name,
                declaringFilePath = path,
                ownerGvlName = gvlOwner,
            )
        }

        val enclosingPou = findEnclosingPouOrInterface(element)
        val pouName = enclosingPou?.name.orEmpty()

        val propGet = PsiTreeUtil.getParentOfType(element, StPropertyGetDecl::class.java)
        if (propGet != null) {
            val propName = PsiTreeUtil.getParentOfType(propGet, StPropertyDecl::class.java)?.name.orEmpty()
            return TcRenameTarget.MemberVariable(
                oldName = name,
                declaringFilePath = path,
                ownerPouName = pouName,
                ownerMemberName = propName,
                accessorKind = "GET",
            )
        }

        val propSet = PsiTreeUtil.getParentOfType(element, StPropertySetDecl::class.java)
        if (propSet != null) {
            val propName = PsiTreeUtil.getParentOfType(propSet, StPropertyDecl::class.java)?.name.orEmpty()
            return TcRenameTarget.MemberVariable(
                oldName = name,
                declaringFilePath = path,
                ownerPouName = pouName,
                ownerMemberName = propName,
                accessorKind = "SET",
            )
        }

        val methodDecl = PsiTreeUtil.getParentOfType(element, StMethodDecl::class.java)
        if (methodDecl != null) {
            return TcRenameTarget.MemberVariable(
                oldName = name,
                declaringFilePath = path,
                ownerPouName = pouName,
                ownerMemberName = methodDecl.name.orEmpty(),
            )
        }

        if (enclosingPou != null) {
            return TcRenameTarget.PouVariable(
                oldName = name,
                declaringFilePath = path,
                ownerPouName = pouName,
                scope = scope,
            )
        }

        return TcRenameTarget.LocalPsiElement(name, path, element)
    }

    internal fun matchesTarget(candidate: TcRenameTarget, target: TcRenameTarget): Boolean {
        if (!candidate.oldName.equals(target.oldName, ignoreCase = true)) return false

        return when {
            candidate is TcRenameTarget.TopLevelType && target is TcRenameTarget.TopLevelType -> {
                if (candidate.declaringFilePath != null && target.declaringFilePath != null &&
                    !sameNormalizedPath(candidate.declaringFilePath, target.declaringFilePath)
                ) {
                    // Different physical paths only conflict if both are distinct files; same name still matches
                    // when e.g. one path is ephemeral, otherwise require same path if both are real files.
                    false
                } else {
                    true
                }
            }

            candidate is TcRenameTarget.PouMember && target is TcRenameTarget.PouMember -> {
                candidate.ownerTypeName.equals(target.ownerTypeName, ignoreCase = true)
            }

            candidate is TcRenameTarget.EnumValue && target is TcRenameTarget.EnumValue -> {
                candidate.ownerEnumName.equals(target.ownerEnumName, ignoreCase = true)
            }

            candidate is TcRenameTarget.StructField && target is TcRenameTarget.StructField -> {
                candidate.ownerTypeName.equals(target.ownerTypeName, ignoreCase = true)
            }

            candidate is TcRenameTarget.GlobalVar && target is TcRenameTarget.GlobalVar -> {
                when {
                    candidate.ownerGvlName != null && target.ownerGvlName != null ->
                        candidate.ownerGvlName.equals(target.ownerGvlName, ignoreCase = true)
                    candidate.declaringFilePath != null && target.declaringFilePath != null ->
                        sameNormalizedPath(candidate.declaringFilePath, target.declaringFilePath)
                    else -> true
                }
            }

            candidate is TcRenameTarget.PouVariable && target is TcRenameTarget.PouVariable -> {
                val sameOwner = candidate.ownerPouName.equals(target.ownerPouName, ignoreCase = true)
                if (!sameOwner) return false
                if (candidate.declaringFilePath != null && target.declaringFilePath != null) {
                    sameNormalizedPath(candidate.declaringFilePath, target.declaringFilePath)
                } else {
                    true
                }
            }

            candidate is TcRenameTarget.MemberVariable && target is TcRenameTarget.MemberVariable -> {
                val samePou = candidate.ownerPouName.equals(target.ownerPouName, ignoreCase = true)
                val sameMember = candidate.ownerMemberName.equals(target.ownerMemberName, ignoreCase = true)
                val sameAccessor = candidate.accessorKind == null ||
                    target.accessorKind == null ||
                    candidate.accessorKind.equals(target.accessorKind, ignoreCase = true)
                val sameFile = candidate.declaringFilePath == null ||
                    target.declaringFilePath == null ||
                    sameNormalizedPath(candidate.declaringFilePath, target.declaringFilePath)
                samePou && sameMember && sameAccessor && sameFile
            }

            candidate is TcRenameTarget.LocalPsiElement && target is TcRenameTarget.LocalPsiElement -> {
                candidate.element === target.element ||
                    (candidate.element.textOffset == target.element.textOffset &&
                        candidate.declaringFilePath != null &&
                        target.declaringFilePath != null &&
                        sameNormalizedPath(candidate.declaringFilePath, target.declaringFilePath))
            }

            else -> false
        }
    }

    internal fun findMatchingTextRanges(
        psiFile: PsiFile,
        target: TcRenameTarget,
        backingPath: String? = null,
        modelHint: TcObjectModel? = null,
    ): List<TextRange> {
        val ranges = ArrayList<TextRange>()
        val targetName = target.oldName

        psiFile.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    val node = element.node
                    if (node != null && node.elementType == StTokenTypes.IDENTIFIER) {
                        if (element.text.equals(targetName, ignoreCase = true)) {
                            if (isMatchingOccurrence(element, target, backingPath, modelHint)) {
                                ranges.add(element.textRange)
                            }
                        }
                        return
                    }
                    super.visitElement(element)
                }
            },
        )

        return ranges.distinctBy { it.startOffset to it.endOffset }.sortedBy { it.startOffset }
    }

    private fun collectReferencesInPsiFile(
        psiFile: StFile,
        target: TcRenameTarget,
        out: MutableList<PsiReference>,
    ) {
        val targetName = target.oldName
        val backingPath = StReferenceResolver.resolvePsiFilePath(psiFile)
        val modelHint = psiFile.getUserData(TcVirtualStFile.TC_OBJECT_MODEL_KEY)

        psiFile.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    val node = element.node
                    if (node != null && node.elementType == StTokenTypes.IDENTIFIER) {
                        if (element.text.equals(targetName, ignoreCase = true)) {
                            val parent = element.parent
                            if (!(parent is StNamedElement && parent.nameIdentifier === element)) {
                                if (isMatchingOccurrence(element, target, backingPath, modelHint)) {
                                    if (parent != null) {
                                        val start = element.startOffsetInParent
                                        val end = start + element.textLength
                                        if (start >= 0 && end <= parent.textLength) {
                                            out.add(StReference(parent, TextRange(start, end)))
                                        }
                                    }
                                }
                            }
                        }
                        return
                    }
                    super.visitElement(element)
                }
            },
        )
    }

    private fun isMatchingOccurrence(
        leaf: PsiElement,
        target: TcRenameTarget,
        backingPath: String?,
        modelHint: TcObjectModel?,
    ): Boolean {
        val parent = leaf.parent ?: return false
        if (parent is StNamedElement && parent.nameIdentifier === leaf) {
            val candidate = describeTarget(parent, backingPath, modelHint) ?: return false
            return matchesTarget(candidate, target)
        }

        if (parent is StQualifiedName && leaf !== parent.lastChild) {
            return false
        }

        val resolved = StReferenceResolver.resolveAtLeaf(leaf)
        val unwrapped = unwrapTargetElement(resolved) ?: return false
        if (unwrapped is TcBuiltinDocElement) return false
        val candidate = describeTarget(unwrapped) ?: return false
        return matchesTarget(candidate, target)
    }

    // -------------------------------------------------------------------------
    // Project File Discovery & Ephemeral PSI Helpers
    // -------------------------------------------------------------------------

    private fun discoverCandidateFiles(
        project: Project,
        targetElement: PsiElement,
        target: TcRenameTarget,
    ): List<VirtualFile> {
        val byKey = LinkedHashMap<String, VirtualFile>()

        fun addVf(vf: VirtualFile?) {
            if (vf == null || !vf.isValid || vf.isDirectory) return
            val name = vf.name
            if (TcFileTypes.kindOf(vf) == null && !name.endsWith(".st", ignoreCase = true)) return
            val key = TcVirtualStFile.pathLookupKey(vf.path)
            byKey.putIfAbsent(key, vf)
        }

        // 1. Target element's own file (if any)
        when (targetElement) {
            is TcResolvedSymbolElement -> addVf(targetElement.targetFile)
            is StNamedElement -> {
                val cf = targetElement.containingFile
                addVf(TcVirtualStFile.resolveBackingFile(cf) ?: cf?.virtualFile ?: cf?.originalFile?.virtualFile)
            }
        }
        target.declaringFilePath?.let { addVf(StReferenceResolver.findVirtualFile(project, it)) }

        // 2. All open TcStFileEditors
        for (editor in collectAllOpenEditors(project)) {
            if (!editor.isDisposed()) {
                addVf(editor.backingFile)
            }
        }

        // 3. Project FileTypeIndex
        if (!DumbService.isDumb(project)) {
            val scope = GlobalSearchScope.projectScope(project)
            for (ft in listOf(TcPouFileType, TcDutFileType, TcGvlFileType, StFileType)) {
                val files = try {
                    FileTypeIndex.getFiles(ft, scope)
                } catch (_: IndexNotReadyException) {
                    emptyList()
                }
                files.forEach(::addVf)
            }
        }

        // 4. TcSymbolService indexed files
        for (fs in TcSymbolService.getInstance(project).getAllFileSymbols()) {
            addVf(StReferenceResolver.findVirtualFile(project, fs.filePath))
        }

        // 5. VFS walk from anchor directory (supports light temp:// fixtures)
        val anchorVf = byKey.values.firstOrNull()
        val scanRoots = LinkedHashSet<VirtualFile>()
        if (anchorVf != null) {
            (anchorVf.parent?.parent ?: anchorVf.parent)?.let { scanRoots.add(it) }
        }
        project.basePath?.takeIf { it.isNotBlank() }?.let { base ->
            StReferenceResolver.findVirtualFile(project, base)?.takeIf { it.isDirectory }?.let { scanRoots.add(it) }
        }

        for (scanRoot in scanRoots) {
            if (!scanRoot.isValid || !scanRoot.isDirectory) continue
            var visitedCount = 0
            VfsUtilCore.visitChildrenRecursively(
                scanRoot,
                object : VirtualFileVisitor<Unit>(limit(6)) {
                    override fun visitFile(file: VirtualFile): Boolean {
                        if (++visitedCount > 500) return false
                        if (!file.isValid || file.isDirectory) return true
                        addVf(file)
                        return true
                    }
                },
            )
        }

        return byKey.values.toList()
    }

    private fun collectOpenEditorsByPathKey(project: Project): Map<String, List<TcStFileEditor>> {
        val map = LinkedHashMap<String, MutableList<TcStFileEditor>>()
        for (editor in collectAllOpenEditors(project)) {
            if (editor.isDisposed()) continue
            val key = TcVirtualStFile.pathLookupKey(editor.backingFilePath)
            map.computeIfAbsent(key) { mutableListOf() }.add(editor)
        }
        return map
    }

    private fun collectAllOpenEditors(project: Project): List<TcStFileEditor> {
        val merged = LinkedHashSet<TcStFileEditor>()
        merged.addAll(TcEditorRegistry.getInstance(project).getAllOpenEditors())
        runCatching { TcOpenEditorRegistry.getInstance(project).getAllOpenEditors() }
            .getOrNull()
            ?.let { merged.addAll(it) }
        return merged.toList()
    }

    private fun createEphemeralProjectedPsiFile(
        psiFileFactory: PsiFileFactory,
        backingFile: VirtualFile,
        backingPath: String,
        stText: String,
        model: TcObjectModel,
    ): StFile {
        val stName = TcVirtualStFile.projectedFileName(backingFile)
        val psiFile = psiFileFactory.createFileFromText(stName, StFileType, stText) as StFile
        psiFile.putUserData(TcVirtualStFile.BACKING_FILE_KEY, backingFile)
        psiFile.putUserData(TcVirtualStFile.BACKING_PATH_KEY, backingPath)
        psiFile.putUserData(TcVirtualStFile.BACKING_XML_FILE_KEY, backingFile)
        psiFile.putUserData(TcVirtualStFile.FILE_KIND_KEY, model.kind)
        psiFile.putUserData(TcVirtualStFile.TC_OBJECT_MODEL_KEY, model)
        return psiFile
    }

    private fun createEphemeralStPsiFile(
        psiFileFactory: PsiFileFactory,
        file: VirtualFile,
        path: String,
        text: String,
    ): StFile {
        val psiFile = psiFileFactory.createFileFromText(file.name, StFileType, text) as StFile
        psiFile.putUserData(TcVirtualStFile.BACKING_FILE_KEY, file)
        psiFile.putUserData(TcVirtualStFile.BACKING_PATH_KEY, path)
        return psiFile
    }

    private fun applyReplacements(text: String, ranges: List<TextRange>, newName: String): String {
        if (ranges.isEmpty()) return text
        val sb = StringBuilder(text)
        for (range in ranges.sortedByDescending { it.startOffset }) {
            if (range.startOffset >= 0 && range.endOffset <= sb.length && range.startOffset <= range.endOffset) {
                sb.replace(range.startOffset, range.endOffset, newName)
            }
        }
        return sb.toString()
    }

    private fun findPostRenameElement(
        project: Project,
        originalElement: PsiElement,
        plan: RenamePlan,
        newName: String,
    ): PsiElement? {
        if (originalElement.isValid) return originalElement
        val targetPath = plan.target.declaringFilePath ?: return null
        val xmlEdit = plan.xmlEdits.firstOrNull { sameNormalizedPath(it.backingPath, targetPath) }
        if (xmlEdit != null) {
            val openEditor = xmlEdit.openEditors.firstOrNull { !it.isDisposed() }
            if (openEditor != null) {
                val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(openEditor.getStDocument())
                if (psiFile is StFile) {
                    return PsiTreeUtil.collectElementsOfType(psiFile, StNamedElement::class.java)
                        .firstOrNull { it.name.equals(newName, ignoreCase = true) }
                }
            }
        }
        val stEdit = plan.stEdits.firstOrNull { sameNormalizedPath(it.path, targetPath) }
        if (stEdit != null) {
            val psiFile = PsiManager.getInstance(project).findFile(stEdit.vf)
            if (psiFile is StFile) {
                return PsiTreeUtil.collectElementsOfType(psiFile, StNamedElement::class.java)
                    .firstOrNull { it.name.equals(newName, ignoreCase = true) }
            }
        }
        return null
    }

    private fun findEnclosingPouOrInterface(element: PsiElement): StNamedElement? =
        PsiTreeUtil.getParentOfType(
            element,
            StFunctionBlockDecl::class.java,
            StProgramDecl::class.java,
            StFunctionDecl::class.java,
            StInterfaceDecl::class.java,
        )

    private fun classifyVarBlockScope(varBlock: StVarBlock?): TcVarScope {
        val header = varBlock?.varBlockHeader?.text?.uppercase(Locale.ROOT).orEmpty()
        return when {
            header.startsWith("VAR_INPUT") -> TcVarScope.VAR_INPUT
            header.startsWith("VAR_OUTPUT") -> TcVarScope.VAR_OUTPUT
            header.startsWith("VAR_IN_OUT") -> TcVarScope.VAR_IN_OUT
            header.startsWith("VAR_TEMP") -> TcVarScope.VAR_TEMP
            header.startsWith("VAR_STAT") -> TcVarScope.VAR_STAT
            header.startsWith("VAR_INST") -> TcVarScope.VAR_INST
            header.startsWith("VAR_GLOBAL") -> TcVarScope.VAR_GLOBAL
            header.startsWith("VAR_EXTERNAL") -> TcVarScope.VAR_EXTERNAL
            header.startsWith("VAR_CONSTANT") -> TcVarScope.VAR_CONSTANT
            else -> TcVarScope.VAR
        }
    }

    private fun deriveBaseName(filePath: String): String {
        val fileName = filePath.substringAfterLast('/').substringAfterLast('\\')
        return fileName.substringBeforeLast('.')
    }

    private fun sameNormalizedPath(a: String, b: String): Boolean =
        TcVirtualStFile.pathLookupKey(a) == TcVirtualStFile.pathLookupKey(b)
}
