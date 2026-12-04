package io.github.koollsl.lsl.preprocessor

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.util.Alarm
import io.github.koollsl.lsl.viewer.LslProjectDeploymentService
import io.github.koollsl.lsl.utils.LslFileTypeUtils

@Service(Service.Level.PROJECT)
class LslFileSaveListener(private val project: Project) : FileDocumentManagerListener {

    private val pendingFiles = LinkedHashSet<VirtualFile>()
    private val nestedSavedFiles = LinkedHashSet<VirtualFile>()
    private val pendingLock = Any()
    private val saveAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, project)

    @Volatile
    private var suppressNestedSaves = false

    override fun beforeDocumentSaving(document: Document) {
        // Do nothing if file is explicitly excluded in IDE, or not part of THIS project
        val file: VirtualFile = FileDocumentManager.getInstance().getFile(document) ?: return
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        if (fileIndex.isExcluded(file) || !fileIndex.isInContent(file)) {
            return
        }

        if (!LslFileTypeUtils.isLslSource(file) && !LslFileTypeUtils.isSluaSource(file)) return

        if (project.isDisposed) return

        if (suppressNestedSaves) {
            synchronized(pendingLock) {
                nestedSavedFiles.add(file)
            }
            return
        }

        synchronized(pendingLock) {
            pendingFiles.add(file)
            saveAlarm.cancelAllRequests()
            saveAlarm.addRequest({
                flushPendingFiles()
            }, DEBOUNCE_MS)
        }
    }

    private fun flushPendingFiles() {
        if (project.isDisposed) return

        val files = synchronized(pendingLock) {
            if (pendingFiles.isEmpty()) return
            pendingFiles.toList().also { pendingFiles.clear() }
        }

        WriteCommandAction.runWriteCommandAction(project, "LSL Preprocess Files", null, Runnable {
            suppressNestedSaves = true
            try {
                FileDocumentManager.getInstance().saveAllDocuments()
            } finally {
                suppressNestedSaves = false
            }
            PsiDocumentManager.getInstance(project).commitAllDocuments()
            val filesSavedDuringFlush = synchronized(pendingLock) {
                nestedSavedFiles.toList().also { nestedSavedFiles.clear() }
            }
            val savedFiles = (files + filesSavedDuringFlush).distinct()
            val lslFiles = savedFiles.filter(LslFileTypeUtils::isLslSource)
            project.service<LslPreprocessorEngine>().processFilesOnSave(lslFiles)
            savedFiles.filter(LslFileTypeUtils::isSluaSource).forEach { file ->
                project.service<LslProjectDeploymentService>().autoPushSavedScript(file)
            }
        })
    }

    private companion object {
        const val DEBOUNCE_MS = 200
    }
}
