package io.github.koollsl.lsl.inspections

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.DAEMON_EVENT_TOPIC
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.DaemonListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import io.github.koollsl.lsl.preprocessor.LslIncludesCollector
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine
import io.github.koollsl.lsl.psi.LslElementFactory
import io.github.koollsl.lsl.psi.LslFunction
import io.github.koollsl.lsl.psi.LslGlobalVariable
import java.util.WeakHashMap

@Service(Service.Level.PROJECT)
class LslInspectionSymbolCache(private val project: Project) {
    private data class FileVersion(val file: PsiFile, val modificationStamp: Long)

    private data class Snapshot(
        val directiveLines: List<String>,
        val includedFiles: List<FileVersion>,
        val structureModificationCount: Long,
        val activeIncludedFunctions: List<LslFunction>,
        val activeIncludedGlobals: List<LslGlobalVariable>
    )

    private val snapshots = WeakHashMap<VirtualFile, Snapshot>()
    private val pendingRoots = LinkedHashSet<VirtualFile>()
    private val queueLock = Any()
    private var workerRunning = false
    private val pendingReanalysis = LinkedHashSet<VirtualFile>()

    init {
        project.messageBus.connect(project).subscribe(DAEMON_EVENT_TOPIC, object : DaemonListener {
            override fun daemonFinished() {
                ApplicationManager.getApplication().invokeLater(::restartPendingFiles)
            }
        })
    }

    fun getActiveIncludedFunctions(rootFile: PsiFile): List<LslFunction> {
        return getSnapshot(rootFile)?.activeIncludedFunctions.orEmpty().filter { it.isValid }
    }

    fun getActiveIncludedGlobals(rootFile: PsiFile): List<LslGlobalVariable> {
        return getSnapshot(rootFile)?.activeIncludedGlobals.orEmpty().filter { it.isValid }
    }

    private fun getSnapshot(rootFile: PsiFile): Snapshot? {
        val rootVirtualFile = rootFile.virtualFile ?: return null
        if (!rootVirtualFile.extension.equals("lslp", ignoreCase = true)) return null

        val directiveLines = getDirectiveLines(rootFile.text)
        val structureModificationCount = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount

        val cached = synchronized(snapshots) { snapshots[rootVirtualFile] }
        if (cached != null && isCurrent(cached, directiveLines, structureModificationCount)) return cached

        enqueueRefresh(rootVirtualFile)
        return cached
    }

    private fun isCurrent(
        snapshot: Snapshot,
        directiveLines: List<String>,
        structureModificationCount: Long
    ): Boolean =
        snapshot.directiveLines == directiveLines &&
                snapshot.structureModificationCount == structureModificationCount &&
                snapshot.includedFiles.all { it.file.isValid && it.file.modificationStamp == it.modificationStamp }

    private fun enqueueRefresh(rootFile: VirtualFile) {
        if (project.isDisposed) return

        val shouldStartWorker = synchronized(queueLock) {
            pendingRoots.add(rootFile)
            if (workerRunning) {
                false
            } else {
                workerRunning = true
                true
            }
        }

        if (shouldStartWorker) {
            startRefreshWorker()
        }
    }

    private fun startRefreshWorker() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val previousPriority = Thread.currentThread().priority
            try {
                Thread.currentThread().priority = Thread.MIN_PRIORITY
                processRefreshQueue()
            } finally {
                Thread.currentThread().priority = previousPriority
            }
        }
    }

    private fun processRefreshQueue() {
        try {
            while (!project.isDisposed) {
                val rootFile = synchronized(queueLock) {
                    pendingRoots.firstOrNull()?.also {
                        pendingRoots.remove(it)
                    }
                } ?: break

                val refresh = ReadAction.compute<Pair<PsiFile, Snapshot>?, RuntimeException> {
                    val psiFile = PsiManager.getInstance(project).findFile(rootFile)
                        ?.takeIf { it.isValid }
                        ?: return@compute null
                    val directiveLines = getDirectiveLines(psiFile.text)
                    val structureModificationCount =
                        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
                    val cached = synchronized(snapshots) { snapshots[rootFile] }
                    if (cached != null && isCurrent(cached, directiveLines, structureModificationCount)) {
                        null
                    } else {
                        psiFile to buildSnapshot(psiFile)
                    }
                } ?: continue

                synchronized(snapshots) {
                    snapshots[rootFile] = refresh.second
                }

                if (FileEditorManager.getInstance(project).isFileOpen(rootFile)) {
                    requestReanalysis(rootFile)
                }
            }
        } finally {
            val restartWorker = synchronized(queueLock) {
                workerRunning = false
                if (pendingRoots.isNotEmpty() && !project.isDisposed) {
                    workerRunning = true
                    true
                } else {
                    false
                }
            }
            if (restartWorker) startRefreshWorker()
        }
    }

    private fun buildSnapshot(rootFile: PsiFile): Snapshot {
        val directiveLines = getDirectiveLines(rootFile.text)
        val includedFiles = LslIncludesCollector.getInstance(project).getIncludedFiles(rootFile)
        val processed = project.getService(LslPreprocessorEngine::class.java).processDirectives(
            LslPreprocessorEngine.SourceContext(file = rootFile, project = project),
            markIncludes = true
        )
        val processedFile = LslElementFactory.createFile(project, processed.expandedText)
        val activeIncludedFunctions = linkedSetOf<LslFunction>()
        val activeIncludedGlobals = linkedSetOf<LslGlobalVariable>()
        val includeStack = mutableListOf<Int>()

        for (child in processedFile.children) {
            if (child is PsiComment) {
                val marker = child.text.removePrefix("// __LSL_INC_START__:").takeIf {
                    child.text.startsWith("// __LSL_INC_START__:")
                }
                if (marker != null) {
                    marker.substringBefore(':').toIntOrNull()?.let(includeStack::add)
                    continue
                }
                if (child.text.startsWith("// __LSL_INC_END__:")) {
                    val markerId = child.text.removePrefix("// __LSL_INC_END__:").substringBefore(':').toIntOrNull()
                    if (markerId != null && includeStack.lastOrNull() == markerId) {
                        includeStack.removeAt(includeStack.lastIndex)
                    }
                }
            } else if (includeStack.isNotEmpty() && child is LslFunction) {
                val sourceFile = processed.includeFilesById[includeStack.last()] ?: continue
                val name = child.name ?: continue
                val candidates = PsiTreeUtil.findChildrenOfType(sourceFile, LslFunction::class.java)
                    .filter { it.name == name }
                val matchingSignature = candidates.firstOrNull {
                    it.lslType == child.lslType &&
                            it.arguments.map { argument -> argument.text } ==
                            child.arguments.map { argument -> argument.text }
                }
                (matchingSignature ?: candidates.firstOrNull())?.let(activeIncludedFunctions::add)
            } else if (includeStack.isNotEmpty() && child is LslGlobalVariable) {
                val sourceFile = processed.includeFilesById[includeStack.last()] ?: continue
                val name = child.name ?: continue
                val candidates = PsiTreeUtil.findChildrenOfType(sourceFile, LslGlobalVariable::class.java)
                    .filter { it.name == name }
                val matchingDeclaration = candidates.firstOrNull {
                    it.lslType == child.lslType && it.expression?.text == child.expression?.text
                }
                (matchingDeclaration ?: candidates.firstOrNull())?.let(activeIncludedGlobals::add)
            }
        }

        return Snapshot(
            directiveLines = directiveLines,
            includedFiles = includedFiles.map { FileVersion(it, it.modificationStamp) },
            structureModificationCount = VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount,
            activeIncludedFunctions = activeIncludedFunctions.toList(),
            activeIncludedGlobals = activeIncludedGlobals.toList()
        )
    }

    private fun requestReanalysis(rootFile: VirtualFile) {
        synchronized(pendingReanalysis) {
            pendingReanalysis.add(rootFile)
        }
        ApplicationManager.getApplication().invokeLater(::restartPendingFiles)
    }

    private fun restartPendingFiles() {
        if (project.isDisposed || DaemonCodeAnalyzer.getInstance(project).isRunning) return

        val files = synchronized(pendingReanalysis) {
            pendingReanalysis.toList().also { pendingReanalysis.clear() }
        }
        for (virtualFile in files) {
            if (!FileEditorManager.getInstance(project).isFileOpen(virtualFile)) continue
            val psiFile = PsiManager.getInstance(project).findFile(virtualFile) ?: continue
            if (psiFile.isValid) {
                DaemonCodeAnalyzer.getInstance(project).restart(psiFile, "LSL include symbols refreshed")
            }
        }
    }

    fun getActiveIncludedFunctionNames(rootFile: PsiFile): Set<String> =
        getActiveIncludedFunctions(rootFile).mapNotNullTo(mutableSetOf()) { it.name }

    private fun getDirectiveLines(text: String): List<String> =
        text.lineSequence().filter { it.trimStart().startsWith("#") }.toList()
}
