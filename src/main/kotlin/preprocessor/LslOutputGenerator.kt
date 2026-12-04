package io.github.koollsl.lsl.preprocessor

import io.github.koollsl.lsl.definitions.DefinitionsSourceManager
import io.github.koollsl.lsl.settings.LslSettings
import LslPrimitiveType
import com.intellij.ide.plugins.PluginDetailsService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.util.*
import io.github.koollsl.lsl.parser.LslTypes
import io.github.koollsl.lsl.psi.*
import io.github.koollsl.lsl.utils.LslFileTypeUtils.BUILD_TARGET_EXTENSIONS
import io.github.koollsl.lsl.utils.LslFileTypeUtils.isBuildFile
import io.github.koollsl.lsl.utils.LslFileTypeUtils.isHeaderModule
import io.github.koollsl.lsl.utils.LslFileTypeUtils.isLslSource
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine.ConstantValue
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import kotlin.collections.ArrayDeque
import kotlin.collections.last

private typealias InliningResult = LslPreprocessorEngine.InliningResult

/**
 * Generates and writes finalized `.lsl` output while leaving shared directive handling to
 * [LslPreprocessorEngine]. Save notifications are queued so rebuilding many scripts that include
 * a changed `.lslm` does not freeze the IDE; one low-priority worker discovers dependents and
 * rebuilds their outputs sequentially. Explicit build-and-open and viewer-push requests remain
 * synchronous so they can use fresh output immediately.
 */
class LslOutputGenerator(
    private val project: Project,
    private val preprocessor: LslPreprocessorEngine
) {
    private val pendingSavedFiles = LinkedHashSet<VirtualFile>()
    private val queueLock = Any()
    private var workerRunning = false

    // Search includes relative to the source file and its owning module roots.
    fun getModuleAndRoots(file: PsiFile, project: Project): List<VirtualFile> {
        val containingVF = file.virtualFile
            ?: file.originalFile.virtualFile
            ?: file.viewProvider.virtualFile

        val parentDir = containingVF.parent

        val module = ModuleUtilCore.findModuleForFile(containingVF, project)
        val moduleRoots = if (module != null) {
            val modRootManager = ModuleRootManager.getInstance(module)
            (modRootManager.contentRoots.toList() + modRootManager.getSourceRoots(true).toList()).distinct()
        } else {
            emptyList()
        }

        return (listOfNotNull(parentDir) + moduleRoots).distinct()
    }

    // Preprocess a root source file and write the generated LSL into its build directory.
    fun processLslpFile(virtualFile: VirtualFile, project: Project): VirtualFile? {
        if (project.isDisposed || !virtualFile.isValid) return null
        if (!isLslSource(virtualFile)) return null
        if (isBuildFile(virtualFile)) return null
        // .lslm files are include-only headers/modules. They are resolved recursively
        // when preprocessing root scripts, but should not generate standalone /build/ outputs.
        if (virtualFile.extension.equals("lslm", ignoreCase = true)) return null

        val parentDir = virtualFile.parent ?: return null
        val fileNameWithoutExtension = virtualFile.nameWithoutExtension
        val outputFileName = "$fileNameWithoutExtension.lsl"
        val isLocal = virtualFile.fileSystem is LocalFileSystem && !ApplicationManager.getApplication().isUnitTestMode

        //println("outputFileName: " + outputFileName.toString()) // DEBUG

        if (isLocal) {
            runCatching {
                val sourceParentFile = File(parentDir.path).canonicalFile
                val buildDir = File(sourceParentFile, "build").canonicalFile
                if (!buildDir.exists()) buildDir.mkdirs()
                purgeNonBuildFiles(buildDir, parentDir)
            }
        } else {
            purgeNonBuildVirtualFiles(parentDir)
        }

        val finalizedCode = ReadAction.compute<String?, RuntimeException> {
            val psiFile = PsiManager.getInstance(project).findFile(virtualFile) ?: return@compute null
            preprocessFile(psiFile, generatedFileName = outputFileName)
        } ?: return null

        var resultFile: VirtualFile? = null
        ApplicationManager.getApplication().runWriteAction {
            runCatching {
                val buildVDir = parentDir.findChild("build") ?: parentDir.createChildDirectory(preprocessor, "build")
                val targetFile = buildVDir.findChild(outputFileName) ?: buildVDir.createChildData(preprocessor, outputFileName)
                VfsUtil.saveText(targetFile, finalizedCode)
                resultFile = targetFile
            }
        }

        if (isLocal) {
            runCatching {
                val sourceParentFile = File(parentDir.path).canonicalFile
                val buildDir = File(sourceParentFile, "build").canonicalFile
                val outputFile = File(buildDir, outputFileName).canonicalFile
                outputFile.writeText(finalizedCode)
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(outputFile)?.refresh(false, false)
            }
        }

        return resultFile
    }

    // Remove stale non-build artifacts from the local output directory.
    fun purgeNonBuildFiles(buildDir: File, parentVirtualDir: VirtualFile? = null) {
        runCatching {
            if (buildDir.exists() && buildDir.isDirectory) {
                buildDir.listFiles()?.forEach { file ->
                    if (file.extension.lowercase() !in BUILD_TARGET_EXTENSIONS) {
                        runCatching { file.delete() }
                    }
                }
            }
            if (parentVirtualDir != null) {
                purgeNonBuildVirtualFiles(parentVirtualDir)
            }
        }
    }

    // Apply the same cleanup through IntelliJ's VFS for non-local filesystems.
    fun purgeNonBuildVirtualFiles(parentVirtualDir: VirtualFile) {
        runCatching {
            val buildVDir = parentVirtualDir.findChild("build")
            buildVDir?.children?.forEach { child ->
                if (child.extension?.lowercase() !in BUILD_TARGET_EXTENSIONS) {
                    ApplicationManager.getApplication().runWriteAction {
                        runCatching { child.delete(preprocessor) }
                    }
                }
            }
        }
    }

    // Queue saved files; dependent-root discovery and output generation happen on the worker.
    fun processFilesOnSave(virtualFiles: Collection<VirtualFile>) {
        if (project.isDisposed) return

        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val filesToEnqueue = virtualFiles.filter {
            it.isValid && !fileIndex.isExcluded(it) && !isBuildFile(it)
        }
        enqueueSavedFiles(filesToEnqueue)

        val publishModification = {
            project.messageBus
                .syncPublisher(PsiModificationTracker.TOPIC)
                .modificationCountChanged()
        }
        val application = ApplicationManager.getApplication()
        if (application.isWriteAccessAllowed) {
            publishModification()
        } else {
            application.runWriteAction(publishModification)
        }
    }

    // Merge saves into the pending set and preserve open saved files ahead of closed files.
    private fun enqueueSavedFiles(files: Collection<VirtualFile>) {
        if (files.isEmpty() || project.isDisposed) return

        val openFiles = FileEditorManager.getInstance(project).openFiles.toSet()
        val orderedFiles = files.sortedBy { if (it in openFiles) 0 else 1 }

        val startWorker = synchronized(queueLock) {
            val filesWithNewInvalidations = LinkedHashSet(pendingSavedFiles)
            filesWithNewInvalidations.addAll(orderedFiles)
            val openSources = filesWithNewInvalidations.filter { it in openFiles }
            val otherSources = filesWithNewInvalidations.filter { it !in openFiles }
            pendingSavedFiles.clear()
            pendingSavedFiles.addAll(openSources)
            pendingSavedFiles.addAll(otherSources)
            if (!workerRunning) {
                workerRunning = true
                true
            } else {
                false
            }
        }

        if (startWorker) {
            startQueueWorker()
        }
    }

    // Run queued generation away from the EDT at the lowest Java thread priority.
    private fun startQueueWorker() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val previousPriority = Thread.currentThread().priority
            try {
                Thread.currentThread().priority = Thread.MIN_PRIORITY
                processQueue()
            } finally {
                Thread.currentThread().priority = previousPriority
            }
        }
    }

    // Discover affected roots for each save batch, then rebuild them sequentially.
    private fun processQueue() {
        try {
            while (!project.isDisposed) {
                val savedFiles = synchronized(queueLock) {
                    if (pendingSavedFiles.isEmpty()) {
                        emptyList()
                    } else {
                        pendingSavedFiles.toList().also { pendingSavedFiles.clear() }
                    }
                }
                if (savedFiles.isEmpty()) break

                for (moduleFile in savedFiles.filter(::isHeaderModule)) {
                    if (moduleFile.isValid) {
                        moduleFile.refresh(false, false)
                    }
                }

                val roots = ReadAction.compute<LinkedHashSet<VirtualFile>, RuntimeException> {
                    getFilesToProcessOnSave(savedFiles)
                }
                val openFiles = FileEditorManager.getInstance(project).openFiles.toSet()
                for (root in roots.sortedBy { if (it in openFiles) 0 else 1 }) {
                    if (project.isDisposed) break
                    if (root.isValid) {
                        val output = processLslpFile(root, project)
                        if (output != null) {
                            project.service<io.github.koollsl.lsl.viewer.LslProjectDeploymentService>()
                                .autoPushSavedScript(output)
                        }
                    }
                }
            }
        } finally {
            val restartWorker = synchronized(queueLock) {
                workerRunning = false
                if (pendingSavedFiles.isNotEmpty() && !project.isDisposed && !workerRunning) {
                    workerRunning = true
                    true
                } else {
                    false
                }
            }
            if (restartWorker) startQueueWorker()
        }
    }

    // Find directly saved roots and roots that transitively depend on saved include modules.
    internal fun getFilesToProcessOnSave(virtualFiles: Collection<VirtualFile>): LinkedHashSet<VirtualFile> {
        if (project.isDisposed) return LinkedHashSet()

        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val savedFiles = virtualFiles.filter {
            it.isValid && !fileIndex.isExcluded(it) && !isBuildFile(it) && isLslSource(it)
        }
        if (savedFiles.isEmpty()) return LinkedHashSet()

        val rootsToProcess = LinkedHashSet<VirtualFile>()
        val collector = LslIncludesCollector.getInstance(project)

        // Gather module dependents first, then union directly saved roots.
        for (moduleFile in savedFiles.filter(::isHeaderModule)) {
            if (moduleFile.isValid) {
                rootsToProcess.addAll(collector.collectDependentSourceFiles(moduleFile))
            }
        }
        rootsToProcess.addAll(savedFiles.filterNot(::isHeaderModule))

        return rootsToProcess
    }

    // Main save hook: refresh dependencies, generate root outputs, then notify PSI listeners.
    fun processFileOnSave(virtualFile: VirtualFile): VirtualFile? {
        val application = ApplicationManager.getApplication()
        if (!application.isWriteAccessAllowed) {
            return application.runWriteAction<VirtualFile?> {
                processFileOnSave(virtualFile)
            }
        }

        if (project.isDisposed || !virtualFile.isValid) return null

        // 1. Guard against excluded or generated build files in /build/
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        if (fileIndex.isExcluded(virtualFile) || isBuildFile(virtualFile)) return null

        // 2. Ensure it's a valid LSL source file (.lsl, .lslp)
        if (!isLslSource(virtualFile)) return null

        val documentManager = PsiDocumentManager.getInstance(project)
        val fileDocumentManager = FileDocumentManager.getInstance()

        // 3. Save all open tabs and sync PSI so preprocessor reads fresh text
        fileDocumentManager.saveAllDocuments()
        if (documentManager.hasUncommitedDocuments()) {
            documentManager.commitAllDocuments()
        }

        // 4. Clean separation between header module (.lslm) and entry point (.lsl / .lslp)
        var generatedFile: VirtualFile? = null
        if (isHeaderModule(virtualFile)) {
            // MODULE HEADER (.lslm): Refresh itself & recompile dependent root scripts
            virtualFile.refresh(false, false)

            val dependentFiles = LslIncludesCollector.getInstance(project)
                .collectDependentSourceFiles(virtualFile)

            for (sourceFile in dependentFiles) {
                processLslpFile(sourceFile, project)
            }
        } else {
            // ROOT SCRIPT (.lsl or .lslp outside /build/): Compile directly into /build/
            generatedFile = processLslpFile(virtualFile, project)
        }

        // 5. Notify IntelliJ of project-wide PSI/macro updates
        project.messageBus
            .syncPublisher(PsiModificationTracker.TOPIC)
            .modificationCountChanged()
        return generatedFile
    }

    private val INC_START_REGEX = Regex("""^//\s*__LSL_INC_START__:(\d+):(.+)$""")
    private val INC_END_REGEX = Regex("""^//\s*__LSL_INC_END__:(\d+):(.+)$""")

    private sealed class PreprocessedItem {
        data class FloatingComment(val text: String) : PreprocessedItem()
        data class Declaration(
            val psiElement: PsiElement,
            val docComments: List<String>,
            val isSurviving: Boolean
        ) : PreprocessedItem()
        data class IncludeSection(
            val id: Int,
            val fileName: String,
            val items: MutableList<PreprocessedItem> = mutableListOf()
        ) : PreprocessedItem()
    }

    private data class ReachabilityResult(
        val visitedStates: Set<LslState>,
        val visitedFunctions: Set<LslFunction>,
        val visitedGlobals: Set<LslGlobalVariable>
    )

    // Walk from state events to find declarations reachable through calls, globals, and state changes.
    private fun analyzeReachability(psiFile: PsiFile): ReachabilityResult {
        val allFunctions = psiFile.children.filterIsInstance<LslFunction>()
        val allGlobals = psiFile.children.filterIsInstance<LslGlobalVariable>()
        val allStates = psiFile.children.filterIsInstance<LslState>()

        val functionsByName = allFunctions.filter { it.name != null }.groupBy { it.name!! }
        val globalsByName = allGlobals.filter { it.name != null }.groupBy { it.name!! }
        val statesByName = allStates.filter { it.name != null }.groupBy { it.name!! }

        val visitedStates = mutableSetOf<LslState>()
        val visitedFunctions = mutableSetOf<LslFunction>()
        val visitedGlobals = mutableSetOf<LslGlobalVariable>()
        val queue = ArrayDeque<PsiElement>()

        for (state in allStates) {
            visitedStates.add(state)
            for (event in state.events) {
                queue.add(event)
            }
        }

        while (queue.isNotEmpty()) {
            val element = queue.removeFirst()

            val calls = PsiTreeUtil.collectElementsOfType(element, LslExpressionFunctionCall::class.java)
            for (call in calls) {
                val name = call.functionName ?: continue
                val funcs = functionsByName[name].orEmpty()
                for (func in funcs) {
                    if (visitedFunctions.add(func)) {
                        queue.add(func)
                    }
                }
            }

            val lValues = PsiTreeUtil.collectElementsOfType(element, LslLValue::class.java)
            for (lValue in lValues) {
                val varName = lValue.variableName ?: continue
                val globals = globalsByName[varName].orEmpty()
                if (globals.isEmpty()) continue

                if (!isShadowedLocally(lValue, varName)) {
                    for (globalVar in globals) {
                        if (visitedGlobals.add(globalVar)) {
                            queue.add(globalVar)
                        }
                    }
                }
            }

            val stateTransitions = PsiTreeUtil.collectElementsOfType(element, LslStatementState::class.java)
            for (stateTransition in stateTransitions) {
                val targetStateName = stateTransition.stateName ?: continue
                val targetStates = statesByName[targetStateName].orEmpty()
                for (targetState in targetStates) {
                    if (visitedStates.add(targetState)) {
                        for (event in targetState.events) {
                            queue.add(event)
                        }
                    }
                }
            }
        }

        return ReachabilityResult(visitedStates, visitedFunctions, visitedGlobals)
    }

    // Emit surviving declarations and comments while retaining include boundaries in the output.
    private fun emitSection(
        section: PreprocessedItem.IncludeSection,
        isRoot: Boolean,
        sb: StringBuilder,
        usedConstantNames: Set<String>
    ) {
        // Returns true if the section directly contains any surviving declarations.
        fun hasDirectSurvivingDeclarations(sec: PreprocessedItem.IncludeSection): Boolean {
            return sec.items.any { item ->
                when (item) {
                    is PreprocessedItem.Declaration -> item.isSurviving
                    else -> false
                }
            }
        }

        // Recursively checks if the section or any of its nested includes contain surviving content.
        fun hasAnySurvivingContent(sec: PreprocessedItem.IncludeSection): Boolean {
            return sec.items.any { item ->
                when (item) {
                    is PreprocessedItem.Declaration -> item.isSurviving
                    // Recurse on included
                    is PreprocessedItem.IncludeSection -> hasAnySurvivingContent(item)
                    else -> false
                }
            }
        }

        // Formats a summary string counting surviving variables, functions, and inlined constants.
        fun getSectionStatsText(sec: PreprocessedItem.IncludeSection): String {
            val declarations = sec.items.filterIsInstance<PreprocessedItem.Declaration>()
            val vars = declarations.count { it.isSurviving && it.psiElement is LslGlobalVariable }
            val funcs = declarations.count { it.isSurviving && it.psiElement is LslFunction }
            val consts = declarations.count { d ->
                val elem = d.psiElement
                elem is LslGlobalVariable && !d.isSurviving && elem.name in usedConstantNames
            }
            return "$vars variables, $funcs functions, $consts constants"
        }

        // Replace tabs and non-breaking spaces characters with standard ASCII spaces
        fun StringBuilder.appendCleanLine(text: String = ""): StringBuilder {
            val cleanText = text
                .replace("\t", "    ")   // Fixes Second Life viewer crossed-box icon
                .replace('\u00A0', ' ')  // Non-breaking space (from web copy-paste)
                .replace('\u202F', ' ')  // Narrow non-breaking space (from web copy-paste)
            return this.appendLine(cleanText)
        }

        // Emit root declarations directly; included sections get boundaries only when content survives.
        if (isRoot) {
            // Append main source
            for (item in section.items) {
                when (item) {
                    is PreprocessedItem.FloatingComment -> {
                        sb.appendCleanLine(item.text).appendLine()
                    }
                    is PreprocessedItem.Declaration -> {
                        if (item.isSurviving) {
                            for (doc in item.docComments) {
                                sb.appendCleanLine(doc)
                            }
                            sb.appendCleanLine(item.psiElement.text).appendLine()
                        }
                    }
                    is PreprocessedItem.IncludeSection -> {
                        emitSection(item, false, sb, usedConstantNames)
                    }
                }
            }
        } else {
            // Append include section
            val hasDirect = hasDirectSurvivingDeclarations(section)
            val hasAny = hasAnySurvivingContent(section)
            val statsText = getSectionStatsText(section)

            if (!hasAny) {
                sb.appendCleanLine("// --- CONSUMED INCLUDE: ${section.fileName.substringBeforeLast('.')} ($statsText) ---").appendLine()
                return
            }

            if (hasDirect) {
                sb.appendCleanLine("// --- BEGIN INCLUDE: ${section.fileName.substringBeforeLast('.')} ($statsText) ---")

                for (item in section.items) {
                    when (item) {
                        is PreprocessedItem.FloatingComment -> {}
                        is PreprocessedItem.Declaration -> {
                            if (item.isSurviving) {
                                for (doc in item.docComments) {
                                    sb.appendCleanLine(doc)
                                }
                                sb.appendCleanLine(item.psiElement.text).appendLine()
                            }
                        }
                        is PreprocessedItem.IncludeSection -> {
                            emitSection(item, false, sb, usedConstantNames)
                        }
                    }
                }
                val current = sb.toString().trimEnd()
                sb.setLength(0)
                sb.appendCleanLine(current)
                sb.appendCleanLine("// --- END INCLUDE: ${section.fileName.substringBeforeLast('.')} ---").appendLine()
            } else {
                for (item in section.items) {
                    if (item is PreprocessedItem.IncludeSection) {
                        emitSection(item, false, sb, usedConstantNames)
                    }
                }
            }
        }
    }

    // Run expansion, inlining, code optimization, reachability analysis, and final output emission.
    fun preprocessFile(
        file: PsiFile,
        initialDefinitions: Map<String, String> = emptyMap(),
        generatedFileName: String = "${file.name.substringBeforeLast('.')}.lsl"
    ): String {
        if (file.project.isDisposed || !file.isValid) return ""

        // 1. Expand includes and directives into text
        val sourceCtx = LslPreprocessorEngine.SourceContext(
            file = file,
            project = file.project,
            definitions = initialDefinitions,
            visitedFiles = mutableSetOf(), // Mutable set shared across all includes
            depth = 0,
            includeCounter = 0
        )
        // Direct call to not use the cache and force markIncludes
        val processed = preprocessor.processDirectives(sourceCtx, true)
        val expandedCode = processed.expandedText


        // 2. Perform function inlining
        val inliningResult = performInlining(expandedCode, file.project)
        val inlinedCode = inliningResult.transformedCode
        val inlinedGlobals = inliningResult.inlinedGlobals
        val inlinedFunctions = inliningResult.inlinedFunctions

        // 3. Construct initial PSI Tree
        val psiFile = LslElementFactory.createFile(file.project, inlinedCode)

        // 4. Fold constants, then remove only unused locals with provably pure initializers.
        // Keep this pass behind the existing setting so users can disable optimization as a whole.
        val isCodeOptimized = LslSettings.instance.optimizeConstants
        val usedConstantNames = if (isCodeOptimized) {
            applyConstantsOptimization(psiFile, file.project)
        } else {
            emptySet()
        }
        if (isCodeOptimized) {
            // Remove unused locals only when their initializers are provably side-effect-free.
            removeUnusedLocalVariables(psiFile)
        }

        // 5. Reachability Analysis (Dead Code Elimination Tracking)
        val reachability = analyzeReachability(psiFile)

        // 6. Build PreprocessedItem Hierarchy
        val mainFileName = file.name
        val rootSection = PreprocessedItem.IncludeSection(-1, mainFileName)
        val scopeStack = mutableListOf(rootSection)
        val pendingComments = mutableListOf<String>()
        var consecutiveNewlines = 0

        var curr = psiFile.firstChild
        while (curr != null) {
            val element = curr

            if (element is PsiWhiteSpace) {
                consecutiveNewlines += element.text.count { it == '\n' }
                if (consecutiveNewlines > 1 && pendingComments.isNotEmpty()) {
                    val currentScope = scopeStack.last()
                    for (c in pendingComments) {
                        if (!isInlineDirectiveComment(c)) {
                            currentScope.items.add(PreprocessedItem.FloatingComment(c))
                        }
                    }
                    pendingComments.clear()
                }
                curr = curr.nextSibling
                continue
            }

            if (element is PsiComment) {
                val text = element.text.trim()
                val startMatch = INC_START_REGEX.find(text)
                val endMatch = INC_END_REGEX.find(text)

                if (startMatch != null) {
                    val currentScope = scopeStack.last()
                    for (c in pendingComments) {
                        if (!isInlineDirectiveComment(c)) {
                            currentScope.items.add(PreprocessedItem.FloatingComment(c))
                        }
                    }
                    pendingComments.clear()
                    consecutiveNewlines = 0

                    val id = startMatch.groupValues[1].toInt()
                    val fileName = startMatch.groupValues[2].trim()
                    val newSection = PreprocessedItem.IncludeSection(id, fileName)
                    currentScope.items.add(newSection)
                    scopeStack.add(newSection)
                } else if (endMatch != null) {
                    val currentScope = scopeStack.last()
                    for (c in pendingComments) {
                        if (!isInlineDirectiveComment(c)) {
                            currentScope.items.add(PreprocessedItem.FloatingComment(c))
                        }
                    }
                    pendingComments.clear()
                    consecutiveNewlines = 0

                    if (scopeStack.size > 1) {
                        scopeStack.removeAt(scopeStack.size - 1)
                    }
                } else {
                    pendingComments.add(element.text)
                    consecutiveNewlines = 0
                }
                curr = curr.nextSibling
                continue
            }

            if (element is LslGlobalVariable || element is LslFunction || element is LslState) {
                val currentScope = scopeStack.last()
                val docComments = pendingComments.filter { !isInlineDirectiveComment(it) }
                pendingComments.clear()
                consecutiveNewlines = 0

                val isSurviving = when (element) {
                    is LslFunction -> element in reachability.visitedFunctions && element.name !in inlinedFunctions
                    is LslGlobalVariable -> element in reachability.visitedGlobals && element.name !in inlinedGlobals
                    is LslState -> element in reachability.visitedStates
                    else -> true
                }

                currentScope.items.add(
                    PreprocessedItem.Declaration(
                        psiElement = element,
                        docComments = docComments,
                        isSurviving = isSurviving
                    )
                )
                curr = curr.nextSibling
                continue
            }

            consecutiveNewlines = 0
            curr = curr.nextSibling
        }

        val currentScope = scopeStack.last()
        for (c in pendingComments) {
            if (!isInlineDirectiveComment(c)) {
                currentScope.items.add(PreprocessedItem.FloatingComment(c))
            }
        }
        pendingComments.clear()

        // 7. Emit output header & run section emitter
        val sb = StringBuilder()

        val pluginId = PluginId.getId("io.github.koollsl.intellij-lsl")
        val pluginDetails = PluginDetailsService.getInstance().findDetails(pluginId)
        val pluginName = pluginDetails?.name ?: "unknown"
        val version = pluginDetails?.version ?: "UNKNOWN"

        // Keep generated headers readable by shortening paths relative to project roots.
        fun shortenPath(project: Project, path: String): String {
            val base = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return path
            val target = path.replace('\\', '/').trimEnd('/')

            // Exact match for project root folder (e.g., "K1000 DOOR")
            if (target.equals(base, ignoreCase = true)) {
                return base.substringAfterLast('/')
            }

            // Inside project root (e.g., "K1000 DOOR/subfolder")
            if (target.startsWith("$base/", ignoreCase = true)) {
                return target.substring(base.length + 1)
            }

            // Sibling directory under common parent (e.g., "JetScripts/Lib")
            val parentBase = base.substringBeforeLast('/', "")
            if (parentBase.isNotEmpty() && target.startsWith("$parentBase/", ignoreCase = true)) {
                return target.substring(parentBase.length + 1)
            }

            return target
        }


        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date())
        val kwdbInfo = DefinitionsSourceManager.getLslDefinitionsInfo()

        // 1. Find the specific module that owns the file being compiled/processed
        // File's parent directory comes FIRST, followed by module roots (no project-wide fallback)
        val allRoots = getModuleAndRoots(file, project)

        sb.appendLine("// ---------------------------------------------------------------")
        sb.appendLine("// Generated by '$pluginName' Preprocessor (JetBrains IDE)")
        sb.appendLine("// ---------------------------------------------------------------")
        sb.appendLine("// Project                : ${project.name}")
        sb.appendLine("// Source file            : $mainFileName")
        sb.appendLine("// Output file            : build/$generatedFileName")
        sb.appendLine("// Generated on           : $timestamp")

        // List defines
        if (processed.definitions.isNotEmpty()) {
            val defines = processed.definitions.map { (key, value) ->
                val formattedValue = if (!value.isNullOrBlank()) "=$value" else ""
                "#define $key$formattedValue"
            }

            sb.appendLine("// Active Definitions     : ${defines.first()}")
            defines.drop(1).forEach { line ->
                sb.appendLine("//                          $line")
            }
        }

        sb.appendLine("// LSL code optimization  : ${if (isCodeOptimized) "ON" else "OFF [debug]"} ")

        // List Content roots from project structure
        val rootsText = if (allRoots.isNotEmpty()) "\\${shortenPath(project, allRoots[0].path)}" else ""
        sb.appendLine("// Content roots          : $rootsText")
        for (i in 1 until allRoots.size) {
            sb.appendLine("//                          \\${shortenPath(project, allRoots[i].path)}")
        }

        sb.appendLine("// ---------------------------------------------------------------")
        sb.appendLine("// LSL plugin version     : ${pluginId.idString} $version")
        sb.appendLine("// LSL definitions        : ${kwdbInfo.source} ${kwdbInfo.datetime}")
        sb.appendLine("// ---------------------------------------------------------------")
        sb.appendLine()

        emitSection(rootSection, isRoot = true, sb = sb, usedConstantNames = usedConstantNames)

        return sb.toString().replace(Regex("(\\r?\\n){3,}"), "\n\n").trimEnd() + "\n"
    }



    // Recognize both source directives and the synthetic marker emitted during expansion.
    private fun isInlineDirectiveComment(commentText: String): Boolean {
        val trimmed = commentText.trim()
        return trimmed.contains("__LSL_INLINE__") || trimmed.matches(Regex("""^#\s*inline(\s.*)?$"""))
    }

    // Decode the string escapes supported by the constant evaluator.
    private fun unescapeLslString(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    else -> { sb.append(c); sb.append(next); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    // Negate supported numeric, vector, and rotation constants; reject other types.
    private fun negateConstantValue(v: ConstantValue): ConstantValue? = when (v) {
        is ConstantValue.IntVal -> ConstantValue.IntVal(-v.value)
        is ConstantValue.FloatVal -> ConstantValue.FloatVal(-v.value)
        is ConstantValue.VectorVal -> {
            val nx = negateConstantValue(v.x)
            val ny = negateConstantValue(v.y)
            val nz = negateConstantValue(v.z)
            if (nx != null && ny != null && nz != null) ConstantValue.VectorVal(nx, ny, nz) else null
        }

        is ConstantValue.RotationVal -> {
            val nx = negateConstantValue(v.x)
            val ny = negateConstantValue(v.y)
            val nz = negateConstantValue(v.z)
            val ns = negateConstantValue(v.s)
            if (nx != null && ny != null && nz != null && ns != null) ConstantValue.RotationVal(
                nx,
                ny,
                nz,
                ns
            ) else null
        }

        else -> null
    }

    // Evaluate only side-effect-free expressions whose values can be represented as literals.
    fun evaluateConstantExpression(
        expr: PsiElement?,
        resolvedConstants: Map<String, ConstantValue> = emptyMap()
    ): ConstantValue? {
        if (expr == null) return null
        return when (expr) {
            is LslConstant -> {
                when {
                    expr.integerValue != null -> {
                        val text = expr.integerValue!!.text.trim()
                        val v = if (text.startsWith("0x", ignoreCase = true) || text.startsWith("0X")) {
                            text.substring(2).toLongOrNull(16)?.toInt()
                        } else {
                            text.toLongOrNull()?.toInt()
                        }
                        v?.let { ConstantValue.IntVal(it) }
                    }
                    expr.floatValue != null -> {
                        val text = expr.floatValue!!.text.trim()
                        val v = text.toFloatOrNull()
                        v?.let { ConstantValue.FloatVal(it) }
                    }
                    expr.stringValue != null -> {
                        val text = expr.stringValue!!.text
                        val unquoted = if (text.startsWith("\"") && text.endsWith("\"") && text.length >= 2) {
                            text.substring(1, text.length - 1)
                        } else if (text.startsWith("\"")) {
                            text.substring(1)
                        } else {
                            text
                        }
                        ConstantValue.StrVal(unescapeLslString(unquoted))
                    }
                    else -> null
                }
            }
            is LslExpressionParentheses -> evaluateConstantExpression(expr.expression, resolvedConstants)
            is LslExpressionVector -> {
                val exprs = expr.expressions
                if (exprs.size != 3) return null
                val x = evaluateConstantExpression(exprs[0], resolvedConstants) ?: return null
                val y = evaluateConstantExpression(exprs[1], resolvedConstants) ?: return null
                val z = evaluateConstantExpression(exprs[2], resolvedConstants) ?: return null
                ConstantValue.VectorVal(x, y, z)
            }

            is LslExpressionQuaternion -> {
                val exprs = expr.expressions
                if (exprs.size != 4) return null
                val x = evaluateConstantExpression(exprs[0], resolvedConstants) ?: return null
                val y = evaluateConstantExpression(exprs[1], resolvedConstants) ?: return null
                val z = evaluateConstantExpression(exprs[2], resolvedConstants) ?: return null
                val s = evaluateConstantExpression(exprs[3], resolvedConstants) ?: return null
                ConstantValue.RotationVal(x, y, z, s)
            }

            is LslExpressionList -> {
                val elements = mutableListOf<ConstantValue>()
                for (e in expr.expressions) {
                    val evaluated = evaluateConstantExpression(e, resolvedConstants) ?: return null
                    elements.add(evaluated)
                }
                ConstantValue.ListVal(elements)
            }
            is LslExpressionTypeCast -> {
                val inner = evaluateConstantExpression(expr.expression, resolvedConstants) ?: return null
                when (expr.lslType) {
                    LslPrimitiveType.INTEGER -> when (inner) {
                        is ConstantValue.IntVal -> inner
                        is ConstantValue.FloatVal -> ConstantValue.IntVal(inner.value.toInt())
                        is ConstantValue.StrVal -> inner.value.toIntOrNull()?.let { ConstantValue.IntVal(it) }
                        else -> null
                    }
                    LslPrimitiveType.FLOAT -> when (inner) {
                        is ConstantValue.FloatVal -> inner
                        is ConstantValue.IntVal -> ConstantValue.FloatVal(inner.value.toFloat())
                        is ConstantValue.StrVal -> inner.value.toFloatOrNull()?.let { ConstantValue.FloatVal(it) }
                        else -> null
                    }
                    LslPrimitiveType.STRING -> when (inner) {
                        is ConstantValue.StrVal -> inner
                        is ConstantValue.IntVal -> ConstantValue.StrVal(inner.value.toString())
                        is ConstantValue.FloatVal -> ConstantValue.StrVal(inner.value.toString())
                        is ConstantValue.VectorVal -> ConstantValue.StrVal(inner.toLiteralString())
                        is ConstantValue.RotationVal -> ConstantValue.StrVal(inner.toLiteralString())
                        else -> null
                    }

                    LslPrimitiveType.KEY -> when (inner) {
                        is ConstantValue.StrVal -> inner
                        else -> null
                    }

                    LslPrimitiveType.LIST -> when (inner) {
                        is ConstantValue.ListVal -> inner
                        else -> ConstantValue.ListVal(listOf(inner))
                    }
                    else -> null
                }
            }
            is LslLValue -> {
                val varName = expr.variableName ?: return null
                if (expr.item != null) return null
                if (isShadowedLocally(expr, varName)) return null
                resolvedConstants[varName]
            }
            is LslExpressionUnaryPrefix -> {
                val inner = evaluateConstantExpression(expr.expression, resolvedConstants) ?: return null
                when (expr.operator) {
                    LslTypes.PLUS -> when (inner) {
                        is ConstantValue.IntVal,
                        is ConstantValue.FloatVal,
                        is ConstantValue.VectorVal,
                        is ConstantValue.RotationVal -> inner
                        else -> null
                    }

                    LslTypes.MINUS -> negateConstantValue(inner)
                    LslTypes.BITWISE_NOT -> when (inner) {
                        is ConstantValue.IntVal -> ConstantValue.IntVal(inner.value.inv())
                        else -> null
                    }
                    LslTypes.BOOLEAN_NOT -> when (inner) {
                        is ConstantValue.IntVal -> ConstantValue.IntVal(if (inner.value == 0) 1 else 0)
                        else -> null
                    }
                    else -> null
                }
            }
            is LslExpressionBinary -> {
                val left = evaluateConstantExpression(expr.expressionLeft, resolvedConstants)
                val right = evaluateConstantExpression(expr.expressionRight, resolvedConstants)
                val op = expr.operator

                if (left != null && right != null && op != null) {
                    when (op) {
                        LslTypes.BITWISE_AND -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            left.value and right.value
                        ) else null

                        LslTypes.BITWISE_OR -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            left.value or right.value
                        ) else null

                        LslTypes.BITWISE_XOR -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            left.value xor right.value
                        ) else null

                        LslTypes.SHIFT_LEFT -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            left.value shl right.value
                        ) else null

                        LslTypes.SHIFT_RIGHT -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            left.value shr right.value
                        ) else null

                        LslTypes.PLUS -> when {
                            left is ConstantValue.IntVal && right is ConstantValue.IntVal -> ConstantValue.IntVal(left.value + right.value)
                            left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> ConstantValue.FloatVal(left.value.toFloat() + right.value)
                            left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> ConstantValue.FloatVal(left.value + right.value.toFloat())
                            left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> ConstantValue.FloatVal(left.value + right.value)
                            left is ConstantValue.StrVal && right is ConstantValue.StrVal -> ConstantValue.StrVal(left.value + right.value)
                            left is ConstantValue.ListVal && right is ConstantValue.ListVal -> ConstantValue.ListVal(
                                left.elements + right.elements
                            )

                            left is ConstantValue.ListVal -> ConstantValue.ListVal(left.elements + listOf(right))
                            right is ConstantValue.ListVal -> ConstantValue.ListVal(listOf(left) + right.elements)
                            else -> null
                        }

                        LslTypes.MINUS -> when {
                            left is ConstantValue.IntVal && right is ConstantValue.IntVal -> ConstantValue.IntVal(left.value - right.value)
                            left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> ConstantValue.FloatVal(left.value.toFloat() - right.value)
                            left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> ConstantValue.FloatVal(left.value - right.value.toFloat())
                            left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> ConstantValue.FloatVal(left.value - right.value)
                            else -> null
                        }

                        LslTypes.MULTIPLE -> when {
                            left is ConstantValue.IntVal && right is ConstantValue.IntVal -> ConstantValue.IntVal(left.value * right.value)
                            left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> ConstantValue.FloatVal(left.value.toFloat() * right.value)
                            left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> ConstantValue.FloatVal(left.value * right.value.toFloat())
                            left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> ConstantValue.FloatVal(left.value * right.value)
                            else -> null
                        }

                        LslTypes.DIVIDE -> when {
                            left is ConstantValue.IntVal && right is ConstantValue.IntVal -> if (right.value == 0) null else ConstantValue.IntVal(
                                left.value / right.value
                            )

                            left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> if (right.value == 0f) null else ConstantValue.FloatVal(
                                left.value.toFloat() / right.value
                            )

                            left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> if (right.value == 0) null else ConstantValue.FloatVal(
                                left.value / right.value.toFloat()
                            )

                            left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> if (right.value == 0f) null else ConstantValue.FloatVal(
                                left.value / right.value
                            )
                            else -> null
                        }

                        LslTypes.MODULUS -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) if (right.value == 0) null else ConstantValue.IntVal(
                            left.value % right.value
                        ) else null

                        LslTypes.EQUAL -> {
                            val eq = when {
                                left is ConstantValue.IntVal && right is ConstantValue.IntVal -> left.value == right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> left.value == right.value
                                left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> left.value.toFloat() == right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> left.value == right.value.toFloat()
                                left is ConstantValue.StrVal && right is ConstantValue.StrVal -> left.value == right.value
                                left is ConstantValue.VectorVal && right is ConstantValue.VectorVal -> left == right
                                left is ConstantValue.RotationVal && right is ConstantValue.RotationVal -> left == right
                                left is ConstantValue.ListVal && right is ConstantValue.ListVal -> left == right
                                else -> false
                            }
                            ConstantValue.IntVal(if (eq) 1 else 0)
                        }

                        LslTypes.NOT_EQUAL -> {
                            val eq = when {
                                left is ConstantValue.IntVal && right is ConstantValue.IntVal -> left.value == right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> left.value == right.value
                                left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> left.value.toFloat() == right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> left.value == right.value.toFloat()
                                left is ConstantValue.StrVal && right is ConstantValue.StrVal -> left.value == right.value
                                left is ConstantValue.VectorVal && right is ConstantValue.VectorVal -> left == right
                                left is ConstantValue.RotationVal && right is ConstantValue.RotationVal -> left == right
                                left is ConstantValue.ListVal && right is ConstantValue.ListVal -> left == right
                                else -> true
                            }
                            ConstantValue.IntVal(if (!eq) 1 else 0)
                        }

                        LslTypes.LESS -> {
                            val res = when {
                                left is ConstantValue.IntVal && right is ConstantValue.IntVal -> left.value < right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> left.value < right.value
                                left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> left.value.toFloat() < right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> left.value < right.value.toFloat()
                                else -> null
                            }
                            res?.let { ConstantValue.IntVal(if (it) 1 else 0) }
                        }

                        LslTypes.LESS_EQUAL -> {
                            val res = when {
                                left is ConstantValue.IntVal && right is ConstantValue.IntVal -> left.value <= right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> left.value <= right.value
                                left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> left.value.toFloat() <= right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> left.value <= right.value.toFloat()
                                else -> null
                            }
                            res?.let { ConstantValue.IntVal(if (it) 1 else 0) }
                        }

                        LslTypes.GREATER -> {
                            val res = when {
                                left is ConstantValue.IntVal && right is ConstantValue.IntVal -> left.value > right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> left.value > right.value
                                left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> left.value.toFloat() > right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> left.value > right.value.toFloat()
                                else -> null
                            }
                            res?.let { ConstantValue.IntVal(if (it) 1 else 0) }
                        }

                        LslTypes.GREATER_EQUAL -> {
                            val res = when {
                                left is ConstantValue.IntVal && right is ConstantValue.IntVal -> left.value >= right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.FloatVal -> left.value >= right.value
                                left is ConstantValue.IntVal && right is ConstantValue.FloatVal -> left.value.toFloat() >= right.value
                                left is ConstantValue.FloatVal && right is ConstantValue.IntVal -> left.value >= right.value.toFloat()
                                else -> null
                            }
                            res?.let { ConstantValue.IntVal(if (it) 1 else 0) }
                        }

                        LslTypes.BOOLEAN_AND -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            if (left.value != 0 && right.value != 0) 1 else 0
                        ) else null

                        LslTypes.BOOLEAN_OR -> if (left is ConstantValue.IntVal && right is ConstantValue.IntVal) ConstantValue.IntVal(
                            if (left.value != 0 || right.value != 0) 1 else 0
                        ) else null

                        else -> null
                    }
                } else null
            }
            else -> null
        }
    }

    // Find initialized globals that are never mutated and resolve their constant values.
    fun identifyConstantVariables(psiFile: PsiFile): Map<String, ConstantValue> {
        val allGlobals = psiFile.children.filterIsInstance<LslGlobalVariable>()
        val candidateGlobals = allGlobals.filter {
            it.name != null && it.expression != null && it.lslType in setOf(
                LslPrimitiveType.INTEGER,
                LslPrimitiveType.FLOAT,
                LslPrimitiveType.STRING,
                LslPrimitiveType.KEY,
                LslPrimitiveType.VECTOR,
                LslPrimitiveType.QUATERNION,
                LslPrimitiveType.LIST
            )
        }
        if (candidateGlobals.isEmpty()) return emptyMap()

        val candidateNames = candidateGlobals.mapNotNull { it.name }.toSet()
        val mutatedVars = mutableSetOf<String>()

        val assignments = PsiTreeUtil.collectElementsOfType(psiFile, LslExpressionAssignment::class.java)
        for (assignment in assignments) {
            val varName = assignment.lValue?.variableName ?: continue
            if (varName in candidateNames && !isShadowedLocally(assignment.lValue!!, varName)) {
                mutatedVars.add(varName)
            }
        }

        val prefixes = PsiTreeUtil.collectElementsOfType(psiFile, LslExpressionUnaryPrefix::class.java)
        for (prefix in prefixes) {
            if (prefix.operator == LslTypes.PLUS_PLUS || prefix.operator == LslTypes.MINUS_MINUS) {
                val lVal = prefix.expression as? LslLValue ?: continue
                val varName = lVal.variableName ?: continue
                if (varName in candidateNames && !isShadowedLocally(lVal, varName)) {
                    mutatedVars.add(varName)
                }
            }
        }

        val postfixes = PsiTreeUtil.collectElementsOfType(psiFile, LslExpressionUnaryPostfix::class.java)
        for (postfix in postfixes) {
            if (postfix.operator == LslTypes.PLUS_PLUS || postfix.operator == LslTypes.MINUS_MINUS) {
                val lVal = postfix.expression as? LslLValue ?: continue
                val varName = lVal.variableName ?: continue
                if (varName in candidateNames && !isShadowedLocally(lVal, varName)) {
                    mutatedVars.add(varName)
                }
            }
        }

        val validCandidates = candidateGlobals.filter { it.name !in mutatedVars }.associateBy { it.name!! }
        val resolved = mutableMapOf<String, ConstantValue>()
        val resolving = mutableSetOf<String>()

        // Resolve dependencies recursively while the resolving set prevents constant cycles.
        fun resolve(name: String): ConstantValue? {
            if (resolved.containsKey(name)) return resolved[name]
            if (resolving.contains(name)) return null
            val globalVar = validCandidates[name] ?: return null
            val initExpr = globalVar.expression ?: return null

            resolving.add(name)
            val eval = evaluateConstantExpression(initExpr, resolved)
            resolving.remove(name)

            if (eval != null) {
                val coerced = when (globalVar.lslType) {
                    LslPrimitiveType.INTEGER -> when (eval) {
                        is ConstantValue.IntVal -> eval
                        is ConstantValue.FloatVal -> ConstantValue.IntVal(eval.value.toInt())
                        else -> null
                    }
                    LslPrimitiveType.FLOAT -> when (eval) {
                        is ConstantValue.FloatVal -> eval
                        is ConstantValue.IntVal -> ConstantValue.FloatVal(eval.value.toFloat())
                        else -> null
                    }
                    LslPrimitiveType.STRING, LslPrimitiveType.KEY -> when (eval) {
                        is ConstantValue.StrVal -> eval
                        else -> null
                    }

                    LslPrimitiveType.VECTOR -> when (eval) {
                        is ConstantValue.VectorVal -> eval
                        else -> null
                    }

                    LslPrimitiveType.QUATERNION -> when (eval) {
                        is ConstantValue.RotationVal -> eval
                        else -> null
                    }

                    LslPrimitiveType.LIST -> when (eval) {
                        is ConstantValue.ListVal -> eval
                        else -> null
                    }
                    else -> null
                }
                if (coerced != null) {
                    resolved[name] = coerced
                    return coerced
                }
            }
            return null
        }

        var changed = true
        while (changed) {
            changed = false
            for (name in validCandidates.keys) {
                if (!resolved.containsKey(name) && resolve(name) != null) {
                    changed = true
                }
            }
        }

        return resolved
    }

    // Replace evaluable constant expressions in-place and record globals still referenced.
    private fun applyConstantsOptimization(psiFile: PsiFile, project: Project): Set<String> {
        if (project.isDisposed || !psiFile.isValid) return emptySet()

        val resolvedConstants = identifyConstantVariables(psiFile)
        val usedConstantNames = mutableSetOf<String>()

        // Top-down recursive traversal mirroring your original collectReplacements logic
        // Replace a whole evaluable expression before descending into its children.
        fun processElement(element: PsiElement) {
            if (element is LslExpression) {
                val isAssignmentTarget = (element.parent as? LslExpressionAssignment)?.lValue == element
                if (!isAssignmentTarget) {
                    val value = evaluateConstantExpression(element, resolvedConstants)
                    if (value != null) {
                        val isAlreadySimpleLiteral = element is LslConstant
                        val isLValueRef = element is LslLValue && element.variableName?.let {
                            resolvedConstants.containsKey(it) && !isShadowedLocally(element, it) && element.item == null
                        } == true

                        if (isLValueRef || !isAlreadySimpleLiteral) {
                            if (isLValueRef && element is LslLValue) {
                                element.variableName?.let { usedConstantNames.add(it) }
                            }

                            // Replace node directly in AST
                            val replacementLeaf = LslElementFactory.createExpression(project, value.toLiteralString())
                            element.replace(replacementLeaf)

                            // RETURN EARLY: Prune child traversal just like your original `return`
                            return
                        }
                    }
                }
            }

            // Recurse down children only if the parent was not replaced
            for (child in element.children) {
                processElement(child)
            }
        }

        for (child in psiFile.children) {
            processElement(child)
        }

        return usedConstantNames
    }

    // Drop unread locals whose initializer uses only pure operators and variable reads.
    private fun removeUnusedLocalVariables(psiFile: PsiFile) {
        if (!psiFile.isValid) return

        val referencedVariables = PsiTreeUtil.collectElementsOfType(psiFile, LslLValue::class.java)
            .mapNotNull { it.reference?.resolve() }
            .toSet()
        val variables = PsiTreeUtil.collectElementsOfType(psiFile, LslStatementVariable::class.java)
            .sortedByDescending { it.textOffset }
        for (variable in variables) {
            val initializer = variable.expression
            if (initializer != null && hasSideEffects(initializer)) continue

            if (variable !in referencedVariables) {
                variable.delete()
            }
        }
    }

    // Calls, printing, assignments, and increment/decrement may change observable state.
    private fun hasSideEffects(expression: PsiElement): Boolean {
        if (PsiTreeUtil.collectElementsOfType(expression, LslExpressionFunctionCall::class.java).isNotEmpty()) return true
        if (PsiTreeUtil.collectElementsOfType(expression, LslExpressionPrint::class.java).isNotEmpty()) return true
        if (PsiTreeUtil.collectElementsOfType(expression, LslExpressionAssignment::class.java).isNotEmpty()) return true
        if (PsiTreeUtil.collectElementsOfType(expression, LslExpressionUnaryPostfix::class.java).isNotEmpty()) return true

        return PsiTreeUtil.collectElementsOfType(expression, LslExpressionUnaryPrefix::class.java)
            .any { it.operator == LslTypes.PLUS_PLUS || it.operator == LslTypes.MINUS_MINUS }
    }

    // Substitute opted-in globals and functions, expanding nested calls from the inside out.
    fun performInlining(code: String, project: Project): InliningResult {
        if (project.isDisposed || code.isBlank()) {
            return InliningResult(code, emptySet(), emptySet())
        }

        val initialPsi = runCatching { LslElementFactory.createFile(project, code) }.getOrNull()
            ?: return InliningResult(code, emptySet(), emptySet())

        val candidateGlobals = mutableMapOf<String, LslGlobalVariable>()
        val candidateFunctions = mutableMapOf<String, LslFunction>()
        val pendingComments = mutableListOf<String>()

        var curr = initialPsi.firstChild
        while (curr != null) {
            when (curr) {
                is PsiWhiteSpace -> {}
                is PsiComment -> pendingComments.add(curr.text)
                is LslGlobalVariable -> {
                    val isInline = pendingComments.any { isInlineDirectiveComment(it) }
                    pendingComments.clear()
                    if (isInline && curr.name != null) {
                        candidateGlobals[curr.name!!] = curr
                    }
                }
                is LslFunction -> {
                    val isInline = pendingComments.any { isInlineDirectiveComment(it) }
                    pendingComments.clear()
                    if (isInline && curr.name != null) {
                        candidateFunctions[curr.name!!] = curr
                    }
                }
                is LslState -> pendingComments.clear()
            }
            curr = curr.nextSibling
        }

        val validInlinedFunctions = candidateFunctions.toMutableMap()
        val callGraph = mutableMapOf<String, MutableSet<String>>()
        for ((name, func) in candidateFunctions) {
            val calls = PsiTreeUtil.collectElementsOfType(func.body, LslExpressionFunctionCall::class.java)
            val called = calls.mapNotNull { it.functionName }.filter { it in candidateFunctions.keys }.toMutableSet()
            callGraph[name] = called
        }

        // Exclude recursive inline functions, which cannot be safely expanded to a fixed point.
        fun hasCycle(current: String, target: String, visited: MutableSet<String>): Boolean {
            val targets = callGraph[current] ?: return false
            for (next in targets) {
                if (next == target) return true
                if (visited.add(next) && hasCycle(next, target, visited)) return true
            }
            return false
        }

        for (funcName in candidateFunctions.keys) {
            if (hasCycle(funcName, funcName, mutableSetOf())) {
                validInlinedFunctions.remove(funcName)
            }
        }

        var currentCode = code
        val inlinedGlobalNames = candidateGlobals.keys.toSet()

        if (inlinedGlobalNames.isNotEmpty()) {
            val psi = runCatching { LslElementFactory.createFile(project, currentCode) }.getOrNull()
            if (psi != null) {
                val globalsMap = psi.children.filterIsInstance<LslGlobalVariable>()
                    .filter { it.name in inlinedGlobalNames }
                    .associateBy { it.name!! }

                val lValuesToReplace = mutableListOf<Pair<TextRange, String>>()
                val allLValues = PsiTreeUtil.collectElementsOfType(psi, LslLValue::class.java)

                for (lValue in allLValues) {
                    val varName = lValue.variableName ?: continue
                    val globalVar = globalsMap[varName] ?: continue
                    if (PsiTreeUtil.isAncestor(globalVar, lValue, false)) continue
                    if (isShadowedLocally(lValue, varName)) continue

                    val rawExpr = globalVar.expression?.text ?: defaultForType(globalVar.lslType)
                    val replacement = if (isSimpleAtomicExpression(globalVar.expression)) rawExpr else "($rawExpr)"
                    lValuesToReplace.add(lValue.textRange to replacement)
                }

                if (lValuesToReplace.isNotEmpty()) {
                    val sorted = lValuesToReplace.sortedByDescending { it.first.startOffset }
                    val sb = StringBuilder(currentCode)
                    for ((range, repl) in sorted) {
                        if (range.startOffset in 0..sb.length && range.endOffset in 0..sb.length && range.startOffset <= range.endOffset) {
                            sb.replace(range.startOffset, range.endOffset, repl)
                        }
                    }
                    currentCode = sb.toString()
                }
            }
        }

        val inlinedFunctionNames = validInlinedFunctions.keys.toSet()
        val callsiteCounter = AtomicInteger(0)

        if (inlinedFunctionNames.isNotEmpty()) {
            var maxPasses = 50
            while (maxPasses-- > 0) {
                val psi = runCatching { LslElementFactory.createFile(project, currentCode) }.getOrNull() ?: break
                val funcsMap = psi.children.filterIsInstance<LslFunction>()
                    .filter { it.name in inlinedFunctionNames }
                    .associateBy { it.name!! }
                if (funcsMap.isEmpty()) break

                val allCalls = PsiTreeUtil.collectElementsOfType(psi, LslExpressionFunctionCall::class.java)
                val targetCalls = allCalls.filter { call -> call.functionName in inlinedFunctionNames }
                if (targetCalls.isEmpty()) break

                val callToInline = targetCalls.firstOrNull { call ->
                    val innerCalls = PsiTreeUtil.collectElementsOfType(call, LslExpressionFunctionCall::class.java)
                    innerCalls.all { it == call || it.functionName !in inlinedFunctionNames }
                } ?: targetCalls.first()

                val funcName = callToInline.functionName!!
                val func = funcsMap[funcName] ?: break

                if (isSingleExpressionReturn(func)) {
                    currentCode = expandSingleExpressionCall(currentCode, callToInline, func)
                } else {
                    currentCode = expandBlockFunctionCall(currentCode, callToInline, func, callsiteCounter.incrementAndGet())
                }
            }
        }

        return InliningResult(
            transformedCode = currentCode,
            inlinedGlobals = inlinedGlobalNames,
            inlinedFunctions = inlinedFunctionNames
        )
    }

    // Identify expressions that do not need extra parentheses when substituted.
    private fun isSimpleAtomicExpression(expr: LslExpression?): Boolean {
        if (expr == null) return true
        if (expr is LslConstant || expr is LslExpressionParentheses) return true
        val text = expr.text.trim()
        if (text.startsWith("\"") && text.endsWith("\"")) return true
        if (text.startsWith("<") && text.endsWith(">")) return true
        if (text.startsWith("[") && text.endsWith("]")) return true
        if (text.matches(Regex("""^-?\d+(\.\d+)?([eE][+-]?\d+)?$"""))) return true
        return false
    }

    // Select direct substitution only when the function body is exactly one value return.
    private fun isSingleExpressionReturn(func: LslFunction): Boolean {
        val block = func.body as? LslStatementBlock ?: return false
        val stmts = block.statements
        if (stmts.size != 1) return false
        val ret = stmts[0] as? LslStatementReturn ?: return false
        return ret.expression != null
    }

    // Check whether the outer parentheses enclose the entire expression.
    private fun isBalanced(s: String): Boolean {
        if (!s.startsWith("(") || !s.endsWith(")")) return false
        var depth = 0
        for (i in s.indices) {
            if (s[i] == '(') depth++
            else if (s[i] == ')') {
                depth--
                if (depth == 0 && i < s.length - 1) return false
            }
        }
        return depth == 0
    }

    // Parenthesize substituted arguments unless they are already fully grouped.
    private fun formatArgument(argText: String): String {
        val trimmed = argText.trim()
        if (trimmed.startsWith("(") && trimmed.endsWith(")") && isBalanced(trimmed)) {
            return trimmed
        }
        return "($trimmed)"
    }

    // Substitute parameters directly into a single returned expression.
    private fun expandSingleExpressionCall(
        code: String,
        call: LslExpressionFunctionCall,
        func: LslFunction
    ): String {
        val block = func.body as LslStatementBlock
        val retStmt = block.statements[0] as LslStatementReturn
        val retExpr = retStmt.expression!!

        val paramNames = func.arguments.mapNotNull { it.name }
        val argTexts = call.expressions.map { it.text }

        val paramValues = mutableMapOf<String, String>()
        for ((idx, paramName) in paramNames.withIndex()) {
            val argText = argTexts.getOrNull(idx) ?: defaultForType(func.arguments[idx].lslType)
            paramValues[paramName] = formatArgument(argText)
        }

        val lValues = PsiTreeUtil.collectElementsOfType(retExpr, LslLValue::class.java)
        val replacements = mutableListOf<Pair<TextRange, String>>()
        for (lValue in lValues) {
            val vName = lValue.variableName ?: continue
            val paramVal = paramValues[vName] ?: continue
            val parent = lValue.parent
            if (parent is LslExpressionParentheses && parent.expression == lValue) {
                replacements.add(parent.textRange to paramVal)
            } else {
                replacements.add(lValue.textRange to paramVal)
            }
        }

        val exprStart = retExpr.textRange.startOffset
        val rawExprText = retExpr.text

        val sbExpr = StringBuilder(rawExprText)
        for ((range, repl) in replacements.sortedByDescending { it.first.startOffset }) {
            val startInExpr = range.startOffset - exprStart
            val endInExpr = range.endOffset - exprStart
            if (startInExpr in 0..sbExpr.length && endInExpr in 0..sbExpr.length && startInExpr <= endInExpr) {
                sbExpr.replace(startInExpr, endInExpr, repl)
            }
        }

        val rawExpanded = sbExpr.toString().trim()
        val expandedExpr = if (isBalanced(rawExpanded)) rawExpanded else "($rawExpanded)"
        val callRange = call.textRange

        val sbCode = StringBuilder(code)
        if (callRange.startOffset in 0..sbCode.length && callRange.endOffset in 0..sbCode.length) {
            sbCode.replace(callRange.startOffset, callRange.endOffset, expandedExpr)
        }
        return sbCode.toString()
    }

    // Expand a statement-bodied call with unique locals, parameters, labels, and return flow.
    private fun expandBlockFunctionCall(
        code: String,
        call: LslExpressionFunctionCall,
        func: LslFunction,
        callsiteId: Int
    ): String {
        val paramMap = mutableMapOf<String, String>()
        val localMap = mutableMapOf<String, String>()
        val labelMap = mutableMapOf<String, String>()

        val prefix = "_i${callsiteId}_"

        val passThroughParams = mutableMapOf<String, String>()
        for ((idx, arg) in func.arguments.withIndex()) {
            val argName = arg.name
            val expression = call.expressions.getOrNull(idx)
            if (argName != null && expression != null && !isParameterWritten(func, argName)) {
                findEnclosingParameter(call, expression.text)?.let { passThroughParams[argName] = it }
            }
            if (argName != null) {
                paramMap[argName] = passThroughParams[argName] ?: "${prefix}$argName"
            }
        }

        val localVars = PsiTreeUtil.collectElementsOfType(func.body, LslStatementVariable::class.java)
        for (localVar in localVars) {
            val varName = localVar.name
            if (varName != null) {
                localMap[varName] = "${prefix}$varName"
            }
        }

        val labels = PsiTreeUtil.collectElementsOfType(func.body, LslStatementLabel::class.java)
        for (lbl in labels) {
            val lblName = lbl.name
            if (lblName != null) {
                labelMap[lblName] = "${prefix}l_$lblName"
            }
        }

        val jumps = PsiTreeUtil.collectElementsOfType(func.body, LslStatementJump::class.java)
        for (jmp in jumps) {
            val jmpName = jmp.labelName
            if (jmpName != null) {
                labelMap[jmpName] = "${prefix}l_$jmpName"
            }
        }

        val isVoid = func.lslType == LslPrimitiveType.VOID || func.typeNameEl == null
        val bodyBlock = func.body as? LslStatementBlock
        val bodyStatements = bodyBlock?.statements.orEmpty()
        val returnStatements = bodyBlock?.let {
            PsiTreeUtil.collectElementsOfType(it, LslStatementReturn::class.java)
        }.orEmpty()
        // Reuse a same-typed outer local only for one final return of that local; other shapes
        // retain the separate result temporary to preserve their existing control flow.
        val reusableReturnVariableName = if (!isVoid && returnStatements.size == 1 &&
            returnStatements.single() == bodyStatements.lastOrNull()
        ) {
            val returnLValue = returnStatements.single().expression as? LslLValue
            val localVariable = returnLValue
                ?.takeIf { it.item == null && it.dot == null }
                ?.let { lValue ->
                    bodyStatements.filterIsInstance<LslStatementVariable>().firstOrNull {
                        it.name == lValue.variableName && it.lslType == func.lslType
                    }
                }
            localVariable?.name?.let { localMap[it] }
        } else {
            null
        }
        val returnVarName = reusableReturnVariableName ?: "${prefix}ret"
        val endLabelName = "${prefix}end"

        val stmts = mutableListOf<String>()
        for ((idx, arg) in func.arguments.withIndex()) {
            val expr = call.expressions.getOrNull(idx)
            val argVal = expr?.text ?: defaultForType(arg.lslType)
            val formattedArg = if (isSimpleAtomicExpression(expr)) argVal else "($argVal)"
            val argName = arg.name
            if (argName != null && argName !in passThroughParams) {
                val renamed = paramMap[argName]!!
                stmts.add("${arg.lslType} $renamed = $formattedArg;")
            }
        }

        if (!isVoid && reusableReturnVariableName == null) {
            stmts.add("${func.lslType} $returnVarName;")
        }

        var usedEndLabel = false

        for (stmt in bodyStatements) {
            if (stmt is LslStatementReturn) {
                if (stmt.expression != null && reusableReturnVariableName == null) {
                    val transformedExpr = transformExpressionText(stmt.expression!!, paramMap, localMap)
                    stmts.add("$returnVarName = $transformedExpr;")
                }
                if (stmt != bodyStatements.lastOrNull()) {
                    stmts.add("jump $endLabelName;")
                    usedEndLabel = true
                }
            } else {
                val transformedStmt = transformStatementWithReturns(
                    stmt = stmt,
                    paramMap = paramMap,
                    localMap = localMap,
                    labelMap = labelMap,
                    returnVarName = returnVarName,
                    endLabelName = endLabelName,
                    onUsedEndLabel = { usedEndLabel = true }
                )
                stmts.add(transformedStmt)
            }
        }

        if (usedEndLabel) {
            stmts.add("@$endLabelName;")
        }

        var enclosingStmt: LslStatement? = PsiTreeUtil.getParentOfType(call, LslStatement::class.java)
        while (enclosingStmt != null && enclosingStmt.parent !is LslStatementBlock) {
            val parent = PsiTreeUtil.getParentOfType(enclosingStmt, LslStatement::class.java) ?: break
            enclosingStmt = parent
        }

        val sbCode = StringBuilder(code)
        if (enclosingStmt != null) {
            val isDirectExprStmt = enclosingStmt is LslStatementExpression &&
                    enclosingStmt.text.trim().removeSuffix(";").trim() == call.text.trim()

            if (isDirectExprStmt) {
                // Find the statement's line start so generated blocks keep the caller's indentation.
                fun originalLineOffset(sb: CharSequence, offset: Int): Int {
                    var i = offset
                    while (i > 0 && sb[i - 1] != '\n') {
                        i--
                    }
                    return i
                }

                val range = enclosingStmt.textRange
                val lineStart = originalLineOffset(sbCode, range.startOffset)

                // Extract actual indentation from the file text
                val indent = sbCode.substring(lineStart, range.startOffset)

                if (lineStart in 0..sbCode.length && range.endOffset in 0..sbCode.length) {
                    val singleLineSignature = func.text.lines().firstOrNull()?.trim() ?: func.name

                    val blockText = buildString {
                        appendLine("$indent// --- BEGIN INLINE: $singleLineSignature ---")
                        appendLine(stmts.joinToString("\n") { "$indent$it" })
                        appendLine("$indent// --- END INLINE: ${func.name} ---")
                    }

                    sbCode.replace(lineStart, range.endOffset, blockText)
                }
            } else {
                val callRange = call.textRange
                if (callRange.startOffset in 0..sbCode.length && callRange.endOffset in 0..sbCode.length) {
                    sbCode.replace(callRange.startOffset, callRange.endOffset, returnVarName)
                    val insertionPos = enclosingStmt.textRange.startOffset
                    sbCode.insert(insertionPos, stmts.joinToString("\n") + "\n")
                }
            }
        } else {
            val callRange = call.textRange
            if (callRange.startOffset in 0..sbCode.length && callRange.endOffset in 0..sbCode.length) {
                sbCode.replace(callRange.startOffset, callRange.endOffset, if (!isVoid) returnVarName else "")
            }
        }

        return sbCode.toString()
    }

    // Reuse a caller parameter only when the argument is that parameter and no local shadows it.
    private fun findEnclosingParameter(call: LslExpressionFunctionCall, expressionText: String): String? {
        val name = expressionText.trim()
        if (!name.matches(Regex("""[A-Za-z_][A-Za-z_0-9]*"""))) return null

        var scope: PsiElement? = call.parent
        while (scope != null && scope !is LslFunction && scope !is LslEvent) {
            scope = scope.parent
        }
        val enclosingScope = scope ?: return null
        val parameterNames = when (enclosingScope) {
            is LslFunction -> enclosingScope.arguments.mapNotNull { it.name }
            is LslEvent -> enclosingScope.arguments.mapNotNull { it.name }
            else -> return null
        }
        if (name !in parameterNames) return null

        var node: PsiElement? = call.parent
        while (node != null && node != enclosingScope) {
            if (node is LslStatementBlock &&
                node.children.filterIsInstance<LslStatementVariable>().any { it.name == name }
            ) {
                return null
            }
            node = node.parent
        }
        return name
    }

    // Avoid pass-through substitution when the inlined body mutates the parameter.
    private fun isParameterWritten(func: LslFunction, parameterName: String): Boolean {
        val body = func.body ?: return false

        if (PsiTreeUtil.collectElementsOfType(body, LslExpressionAssignment::class.java)
                .any { it.lValue?.variableName == parameterName }
        ) {
            return true
        }

        val prefixes = PsiTreeUtil.collectElementsOfType(body, LslExpressionUnaryPrefix::class.java)
        if (prefixes.any {
                (it.operator == LslTypes.PLUS_PLUS || it.operator == LslTypes.MINUS_MINUS) &&
                        (it.expression as? LslLValue)?.variableName == parameterName
            }
        ) {
            return true
        }

        val postfixes = PsiTreeUtil.collectElementsOfType(body, LslExpressionUnaryPostfix::class.java)
        return postfixes.any {
            (it.operator == LslTypes.PLUS_PLUS || it.operator == LslTypes.MINUS_MINUS) &&
                    (it.expression as? LslLValue)?.variableName == parameterName
        }
    }

    // Rename local references and turn nested returns into assignments followed by an inline exit.
    private fun transformStatementWithReturns(
        stmt: LslStatement,
        paramMap: Map<String, String>,
        localMap: Map<String, String>,
        labelMap: Map<String, String>,
        returnVarName: String,
        endLabelName: String,
        onUsedEndLabel: () -> Unit
    ): String {
        val replacements = mutableListOf<Pair<TextRange, String>>()

        val returns = PsiTreeUtil.collectElementsOfType(stmt, LslStatementReturn::class.java)
        for (ret in returns) {
            val retText = if (ret.expression != null) {
                val transformedExpr = transformExpressionText(ret.expression!!, paramMap, localMap)
                "{ $returnVarName = $transformedExpr; jump $endLabelName; }"
            } else {
                "{ jump $endLabelName; }"
            }
            onUsedEndLabel()
            replacements.add(ret.textRange to retText)
        }

        val lValues = PsiTreeUtil.collectElementsOfType(stmt, LslLValue::class.java)
        for (lValue in lValues) {
            if (returns.any { PsiTreeUtil.isAncestor(it, lValue, false) }) continue
            val varName = lValue.variableName ?: continue
            val renamed = localMap[varName] ?: paramMap[varName] ?: continue
            val idEl = lValue.variableNameIdentifier ?: lValue
            replacements.add(idEl.textRange to renamed)
        }

        val variables = PsiTreeUtil.collectElementsOfType(stmt, LslStatementVariable::class.java)
        for (variable in variables) {
            if (returns.any { PsiTreeUtil.isAncestor(it, variable, false) }) continue
            val varName = variable.name ?: continue
            val renamed = localMap[varName] ?: continue
            val idEl = variable.nameIdentifier ?: variable
            replacements.add(idEl.textRange to renamed)
        }

        val labels = PsiTreeUtil.collectElementsOfType(stmt, LslStatementLabel::class.java)
        for (lbl in labels) {
            if (returns.any { PsiTreeUtil.isAncestor(it, lbl, false) }) continue
            val lblName = lbl.name ?: continue
            val renamed = labelMap[lblName] ?: continue
            val idEl = lbl.nameIdentifier ?: lbl
            replacements.add(idEl.textRange to renamed)
        }

        val jumps = PsiTreeUtil.collectElementsOfType(stmt, LslStatementJump::class.java)
        for (jmp in jumps) {
            if (returns.any { PsiTreeUtil.isAncestor(it, jmp, false) }) continue
            val lblName = jmp.labelName ?: continue
            val renamed = labelMap[lblName] ?: continue
            val idEl = jmp.labelNameIdentifier ?: jmp
            replacements.add(idEl.textRange to renamed)
        }

        val stmtStart = stmt.textRange.startOffset
        val sb = StringBuilder(stmt.text)
        for ((range, repl) in replacements.sortedByDescending { it.first.startOffset }) {
            val startInStmt = range.startOffset - stmtStart
            val endInStmt = range.endOffset - stmtStart
            if (startInStmt in 0..sb.length && endInStmt in 0..sb.length && startInStmt <= endInStmt) {
                sb.replace(startInStmt, endInStmt, repl)
            }
        }
        return sb.toString()
    }

    // Rename parameter and local references while preserving the original expression text.
    private fun transformExpressionText(
        expr: LslExpression,
        paramMap: Map<String, String>,
        localMap: Map<String, String>
    ): String {
        val lValues = PsiTreeUtil.collectElementsOfType(expr, LslLValue::class.java)
        val replacements = mutableListOf<Pair<TextRange, String>>()
        for (lValue in lValues) {
            val varName = lValue.variableName ?: continue
            val renamed = localMap[varName] ?: paramMap[varName] ?: continue
            val idEl = lValue.variableNameIdentifier ?: lValue
            replacements.add(idEl.textRange to renamed)
        }

        val exprStart = expr.textRange.startOffset
        val sb = StringBuilder(expr.text)
        for ((range, repl) in replacements.sortedByDescending { it.first.startOffset }) {
            val startInExpr = range.startOffset - exprStart
            val endInExpr = range.endOffset - exprStart
            if (startInExpr in 0..sb.length && endInExpr in 0..sb.length && startInExpr <= endInExpr) {
                sb.replace(startInExpr, endInExpr, repl)
            }
        }
        return sb.toString()
    }

    // Supply the language's zero/default literal when an inlined argument is omitted.
    private fun defaultForType(type: LslPrimitiveType?): String {
        return when (type) {
            LslPrimitiveType.INTEGER -> "0"
            LslPrimitiveType.FLOAT -> "0.0"
            LslPrimitiveType.STRING -> "\"\""
            LslPrimitiveType.KEY -> "NULL_KEY"
            LslPrimitiveType.VECTOR -> "<0.0, 0.0, 0.0>"
            LslPrimitiveType.QUATERNION -> "<0.0, 0.0, 0.0, 1.0>"
            LslPrimitiveType.LIST -> "[]"
            else -> "0"
        }
    }

    // Detect preceding block locals and enclosing parameters that shadow a global name.
    private fun isShadowedLocally(from: PsiElement, name: String): Boolean {
        var node: PsiElement? = from.parent
        while (node != null && node !is LslFile) {
            when (node) {
                is LslStatementBlock -> {
                    val shadowed = node.children
                        .takeWhile { child -> child != from && (child.textOffset < from.textOffset) }
                        .filterIsInstance<LslStatementVariable>()
                        .any { it.name == name }
                    if (shadowed) return true
                }
                is LslEvent -> if (node.arguments.any { it.name == name }) return true
                is LslFunction -> if (node.arguments.any { it.name == name }) return true
            }
            node = node.parent
        }
        return false
    }


}
