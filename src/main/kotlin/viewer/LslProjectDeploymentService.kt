package io.github.koollsl.lsl.viewer

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine
import io.github.koollsl.lsl.utils.LslFileTypeUtils
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Service(Service.Level.PROJECT)
class LslProjectDeploymentService(
    private val project: Project,
    private val coroutineScope: CoroutineScope
) {
    private val createScriptInProgress = AtomicBoolean(false)

    val isCreateScriptInProgress: Boolean
        get() = createScriptInProgress.get()

    fun launchDeployments(
        requests: List<ViewerDeploymentRequest>,
        modalityState: ModalityState,
        onComplete: () -> Unit
    ) = coroutineScope.launch {
        withContext(Dispatchers.IO) {
            val connection = project.service<LslViewerConnectionService>()
            val retrySession = SaveRetrySession(connection)
            val reports = try {
                val latestTargets = connection.refreshPublishedObjects().associateBy { it.objectId }
                requests.map { request ->
                    val latestTarget = latestTargets[request.target.objectId]
                        ?: error("The selected object is no longer published by the viewer.")
                    if (request.selectedScripts == null) {
                        deployMappedScripts(latestTarget, modalityState, retrySession)
                    } else {
                        deploySelectedScripts(latestTarget, request.selectedScripts, modalityState, retrySession)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                requests.map { request ->
                    DeploymentReport(
                        request.target.objectName,
                        request.target.objectId,
                        listOf(
                            DeploymentLine(
                                "Push",
                                "Could not start push: ${error.message ?: error.javaClass.simpleName}",
                                showRunningState = false
                            )
                        )
                    )
                }
            }

            if (!project.isDisposed) {
                reports.forEach { report ->
                    report.lines.forEach { line ->
                        line.warning?.let(connection::logActivity)
                        val entry = if (line.result == "OK.") {
                            "\u2713 ${line.scriptName}"
                        } else {
                            "\u274C ${line.scriptName}: ${line.result}"
                        }
                        connection.logActivity(entry)
                    }
                    connection.logActivity("--------------------")
                }
                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed) onComplete()
                }, ModalityState.any())
            }
        }
    }

    fun autoPushSavedScript(file: VirtualFile) {
        if (project.isDisposed ||
            !project.service<LslViewerAutoPushSettings>().autoPushEnabled ||
            !project.service<LslViewerConnectionService>().isConnected
        ) return
        coroutineScope.launch {
            withContext(Dispatchers.IO) {
                val connection = project.service<LslViewerConnectionService>()
                if (project.isDisposed ||
                    !project.service<LslViewerAutoPushSettings>().autoPushEnabled ||
                    !connection.isConnected
                ) return@withContext

                val isLuauSource = file.extension.equals("luau", ignoreCase = true) &&
                    !LslFileTypeUtils.isBuildFile(file)
                val isLslOutput = file.extension.equals("lsl", ignoreCase = true) &&
                    LslFileTypeUtils.isBuildFile(file)
                if (!file.isValid || (!isLuauSource && !isLslOutput)) return@withContext

                val scriptName = file.nameWithoutExtension
                if (hasSyntaxErrors(file)) {
                    return@withContext
                }
                val retrySession = SaveRetrySession(connection)
                val targets = connection.getPublishedObjects().flatMap(::targetScripts).filter {
                    it.item.type.equals("script", ignoreCase = true) &&
                        it.item.name.equals(scriptName, ignoreCase = true)
                }
                if (targets.isEmpty() || !connection.isConnected) return@withContext

                val match = findProjectScriptMatches(listOf(scriptName))[scriptName.lowercase(Locale.ROOT)]
                if ((match?.matchCount ?: 0) > 1) {
                    connection.logActivity(
                        "Warning: multiple project scripts are named '$scriptName'; " +
                            "auto-pushing the saved file '${file.path}'."
                    )
                }
                connection.logActivity("Auto-pushing '$scriptName' to ${targets.size} object(s).")
                targets.forEach { target ->
                    if (!connection.isConnected) return@forEach
                    val line = try {
                        deployScriptContent(scriptName, target, file, warning = null)
                    } catch (error: Exception) {
                        DeploymentLine(
                            scriptName,
                            "Failed: ${error.message ?: error.javaClass.simpleName}",
                            target.item.running
                        )
                    }
                    val finalLine = if (line.saveFailed) {
                        retrySession.retry(target, scriptName, file, line)
                    } else {
                        line
                    }
                    finalLine.warning?.let(connection::logActivity)
                    connection.logActivity(
                        if (finalLine.result == "OK.") {
                            "\u2713 ${finalLine.scriptName} --> ${target.primName}"
                        } else {
                            "\u274C ${finalLine.scriptName} --> ${target.primName}: ${finalLine.result}"
                        }
                    )
                }
                connection.logActivity("--------------------")
            }
        }
    }

    private fun hasSyntaxErrors(file: VirtualFile): Boolean = ReadAction.compute<Boolean, RuntimeException> {
        val psiFile = PsiManager.getInstance(project).findFile(file) ?: return@compute false
        PsiTreeUtil.hasErrorElements(psiFile)
    }

    fun runScriptActions(
        entries: List<ViewerScriptSelection>,
        action: ScriptControlAction,
        onComplete: (List<String>) -> Unit
    ) = coroutineScope.launch {
        val connection = project.service<LslViewerConnectionService>()
        val results = withContext(Dispatchers.IO) {
            entries.distinctBy { it.primId to it.itemId }.map { script ->
                try {
                    when (action) {
                        ScriptControlAction.START -> connection.setScriptRunning(script.primId, script.itemId, true)
                        ScriptControlAction.STOP -> connection.setScriptRunning(script.primId, script.itemId, false)
                        ScriptControlAction.RESET -> connection.resetScript(script.primId, script.itemId)
                    }
                    "\u2713 ${action.pastTense} '${script.scriptName}' in '${script.objectName}'"
                } catch (error: Exception) {
                    "\u274C Could not ${action.infinitive} '${script.scriptName}' in '${script.objectName}': " +
                        (error.message ?: error.javaClass.simpleName)
                }
            }
        }
        if (!project.isDisposed) {
            results.forEach(connection::logActivity)
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed) onComplete(results)
            }, ModalityState.any())
        }
    }

    fun createScriptInTargets(
        source: VirtualFile,
        targets: List<ViewerCreateTarget>,
        modalityState: ModalityState
    ): Boolean {
        if (!createScriptInProgress.compareAndSet(false, true)) return false
        coroutineScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    createScriptInTargetsNow(source, targets, modalityState)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!project.isDisposed) {
                    project.service<LslViewerConnectionService>().logActivity(
                        "\u274C Could not create '${source.nameWithoutExtension}': " +
                            (error.message ?: error.javaClass.simpleName)
                    )
                }
            } finally {
                createScriptInProgress.set(false)
            }
        }
        return true
    }

    private fun createScriptInTargetsNow(
        source: VirtualFile,
        targets: List<ViewerCreateTarget>,
        modalityState: ModalityState
    ) {
        val connection = project.service<LslViewerConnectionService>()
        val retrySession = SaveRetrySession(connection)
        val scriptName = source.nameWithoutExtension
        val isLuau = source.extension.equals("luau", ignoreCase = true)

        ApplicationManager.getApplication().invokeAndWait({
            ApplicationManager.getApplication().runWriteAction {
                FileDocumentManager.getInstance().saveAllDocuments()
            }
        }, modalityState)

        val output = if (isLuau) source else buildOutputForNewScript(source, modalityState)
            ?: error("Build failed; no push output was produced.")
        check(output.isValid) { "The generated script output is no longer available." }
        val content = output.contentsToByteArray().toString(StandardCharsets.UTF_8)

        val latestTargets = connection.refreshPublishedObjects().associateBy { it.objectId }
        val plans = mutableListOf<CreateScriptPlan>()
        var preflightFailed = false
        targets.distinctBy { it.objectId to it.primId }.forEach { selected ->
            val root = latestTargets[selected.objectId]
            val targetPrim = when {
                root == null -> null
                selected.primId == root.objectId ->
                    CreateScriptPlan(selected, root.objectName, root.inventory)
                else -> root.linkedObjects.firstOrNull { it.linkId == selected.primId }?.let {
                    CreateScriptPlan(selected, it.linkName, it.inventory)
                }
            }
            when {
                targetPrim == null -> {
                    connection.logActivity(
                        "\u274C Could not create '$scriptName' in '${selected.primName}': " +
                            "the selected object is no longer published by the viewer."
                    )
                    preflightFailed = true
                }
                targetPrim.inventory.any { it.name.equals(scriptName, ignoreCase = true) } -> {
                    connection.logActivity(
                        "\u274C Could not create '$scriptName' in '${targetPrim.primName}': " +
                            "an item with that name already exists."
                    )
                    preflightFailed = true
                }
                else -> plans.add(targetPrim)
            }
        }
        if (preflightFailed) return

        val vm = if (isLuau) "luau" else "lsl2"
        plans.forEach { plan ->
            var createdItem: ViewerInventoryItem? = null
            try {
                createdItem = connection.createScriptItem(plan.selected.primId, scriptName, vm)
                val result = deployScriptContent(
                    scriptName,
                    TargetScript(plan.selected.objectId, plan.selected.primId, plan.primName, createdItem),
                    output,
                    warning = null
                )
                val finalResult = if (result.saveFailed) {
                    retrySession.retry(
                        TargetScript(plan.selected.objectId, plan.selected.primId, plan.primName, createdItem),
                        scriptName,
                        output,
                        result
                    )
                } else {
                    result
                }
                if (finalResult.result == "OK.") {
                    connection.logActivity(
                        "\u2713 Created and pushed '$scriptName' in '${plan.primName}'"
                    )
                } else {
                    connection.logActivity(
                        "\u274C Created '$scriptName' in '${plan.primName}', but push failed: ${finalResult.result}"
                    )
                }
            } catch (error: Exception) {
                val message = error.message ?: error.javaClass.simpleName
                val result = if (createdItem == null) {
                    "\u274C Could not create '$scriptName' in '${plan.primName}': $message"
                } else {
                    "\u274C Created '$scriptName' in '${plan.primName}', but push failed: $message"
                }
                connection.logActivity(result)
            }
        }
    }

    private fun buildOutputForNewScript(source: VirtualFile, modalityState: ModalityState): VirtualFile? {
        if (!source.extension.equals("lslp", ignoreCase = true)) return null
        val output = AtomicReference<VirtualFile?>()
        ApplicationManager.getApplication().invokeAndWait({
            WriteCommandAction.runWriteCommandAction(
                project,
                "Build Script for Viewer Create",
                null,
                Runnable {
                    output.set(project.service<LslPreprocessorEngine>().processFileOnSave(source))
                }
            )
        }, modalityState)
        return output.get()
    }

    private data class CreateScriptPlan(
        val selected: ViewerCreateTarget,
        val primName: String,
        val inventory: List<ViewerInventoryItem>
    )

    fun deployMappedScripts(
        target: ViewerObject,
        modalityState: ModalityState
    ): DeploymentReport = deployMappedScripts(
        target,
        modalityState,
        SaveRetrySession(project.service<LslViewerConnectionService>())
    )

    private fun deployMappedScripts(
        target: ViewerObject,
        modalityState: ModalityState,
        retrySession: SaveRetrySession
    ): DeploymentReport {
        val inventory = targetScripts(target).filter { it.item.type.equals("script", ignoreCase = true) }
        val matches = findProjectScriptMatches(inventory.map { it.item.name })
        val lines = inventory.mapNotNull { targetScript ->
            val match = matches[targetScript.item.name.lowercase(Locale.ROOT)]
            if (match == null || match.matchCount == 0) return@mapNotNull null
            try {
                deployScript(targetScript, match, modalityState, retrySession)
            } catch (error: Exception) {
                LOG.warn("Push failed for '${targetScript.item.name}' to ${target.objectId}", error)
                DeploymentLine(
                    targetScript.item.name,
                    "Failed: ${error.message ?: error.javaClass.simpleName}"
                )
            }
        }
        if (lines.isEmpty()) {
            return DeploymentReport(
                target.objectName,
                target.objectId,
                listOf(
                    DeploymentLine(
                        "-",
                        "No matching project scripts found; nothing was pushed.",
                        showRunningState = false
                    )
                )
            )
        }
        return DeploymentReport(target.objectName, target.objectId, lines)
    }

    private fun deploySelectedScripts(
        target: ViewerObject,
        selections: List<ViewerScriptSelection>,
        modalityState: ModalityState,
        retrySession: SaveRetrySession
    ): DeploymentReport {
        val inventory = targetScripts(target).filter { it.item.type.equals("script", ignoreCase = true) }
        val uniqueSelections = selections.distinctBy { it.primId to it.itemId }
        val targetScripts = uniqueSelections.mapNotNull { selection ->
            inventory.singleOrNull {
                it.primId == selection.primId && it.item.itemId == selection.itemId
            }?.let { selection to it }
        }
        val matches = findProjectScriptMatches(targetScripts.map { it.first.scriptName })
        val targetScriptsByKey = targetScripts.associateBy { it.first.primId to it.first.itemId }
        val lines = uniqueSelections.map { selection ->
            val targetScript = targetScriptsByKey[selection.primId to selection.itemId]?.second
            if (targetScript == null) {
                DeploymentLine(selection.scriptName, "Script is no longer in the explored object.")
            } else {
                deployScript(
                    targetScript,
                    matches[selection.scriptName.lowercase(Locale.ROOT)],
                    modalityState,
                    retrySession
                )
            }
        }
        return DeploymentReport(target.objectName, target.objectId, lines)
    }

    fun findProjectScriptMatches(scriptNames: Collection<String>): Map<String, ProjectScriptMatch> {
        val root = Path.of(checkNotNull(project.basePath) {
            "Open this project from a directory before matching viewer scripts."
        })
        check(Files.isDirectory(root)) { "Project root '$root' is not a directory." }
        val requested = scriptNames.map { it.lowercase(Locale.ROOT) }.toSet()
        if (requested.isEmpty()) return emptyMap()

        val candidates = mutableMapOf<String, MutableList<Path>>()
        Files.walk(root).use { files ->
            files.filter(Files::isRegularFile).forEach { path ->
                val fileName = path.fileName.toString()
                val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (extension != "lsl" && extension != "luau") return@forEach
                if (extension == "lsl" &&
                    path.parent.fileName.toString().equals("build", ignoreCase = true).not()
                ) return@forEach
                val baseName = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
                if (baseName in requested) candidates.getOrPut(baseName) { mutableListOf() }.add(path)
            }
        }

        return requested.associateWith { name ->
            val matches = candidates[name].orEmpty().sortedWith(
                compareBy<Path> { root.relativize(it).nameCount }
                    .thenBy { root.relativize(it).toString().lowercase(Locale.ROOT) }
            )
            matches.firstOrNull()?.let { selected ->
                ProjectScriptMatch(root.relativize(selected).toString(), matches.size)
            } ?: ProjectScriptMatch("", 0)
        }
    }

    fun findProjectScriptFile(scriptName: String): VirtualFile? {
        val match = findProjectScriptMatches(listOf(scriptName))[scriptName.lowercase(Locale.ROOT)]
            ?.takeIf { it.matchCount > 0 }
            ?: return null
        val root = Path.of(checkNotNull(project.basePath))
        val matchPath = root.resolve(match.relativePath)
        val sourcePath = if (matchPath.fileName.toString().endsWith(".lsl", ignoreCase = true) &&
            matchPath.parent?.fileName?.toString()?.equals("build", ignoreCase = true) == true
        ) {
            val sourceDirectory = matchPath.parent.parent
            listOf("lslp", "lsl")
                .map { extension ->
                    sourceDirectory.resolve("${matchPath.fileName.toString().substringBeforeLast('.')}.${extension}")
                }
                .firstOrNull(Files::isRegularFile)
                ?: return null
        } else {
            matchPath
        }
        return LocalFileSystem.getInstance().refreshAndFindFileByIoFile(sourcePath.toFile())
    }

    private fun deployScript(
        targetScript: TargetScript,
        match: ProjectScriptMatch?,
        modalityState: ModalityState,
        retrySession: SaveRetrySession
    ): DeploymentLine {
        val scriptName = targetScript.item.name
        val warning = match?.takeIf { it.matchCount > 1 }?.let {
            "Warning: $scriptName has ${it.matchCount} matches in project; using ${it.relativePath}."
        }
        if (match == null || match.matchCount == 0) {
            return DeploymentLine(scriptName, "Not found in project.", targetScript.item.running, warning = warning)
        }
        val source = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(
            Path.of(checkNotNull(project.basePath), match.relativePath).toFile()
        ) ?: return DeploymentLine(
            scriptName,
            "Mapped project file is unavailable: ${match.relativePath}.",
            targetScript.item.running,
            warning = warning
        )
        return try {
            deployScriptToItem(scriptName, targetScript, source, modalityState, warning, retrySession)
        } catch (error: Exception) {
            LOG.warn("Push failed for '$scriptName'", error)
            DeploymentLine(
                scriptName,
                "Failed: ${error.message ?: error.javaClass.simpleName}",
                targetScript.item.running,
                warning = warning
            )
        }
    }

    private fun deployScriptToItem(
        scriptName: String,
        targetItem: TargetScript,
        mappedFile: VirtualFile,
        modalityState: ModalityState,
        warning: String?,
        retrySession: SaveRetrySession
    ): DeploymentLine {
        val running = targetItem.item.running
        val isLuauSource = mappedFile.extension.equals("luau", ignoreCase = true)
        if (targetItem.item.subtype != null &&
            (targetItem.item.subtype == 1) != isLuauSource
        ) {
            return DeploymentLine(
                scriptName,
                "Project source and object script languages do not match.",
                running,
                warning = warning
            )
        }
        val output = buildOutput(mappedFile, modalityState)
            ?: return DeploymentLine(
                scriptName,
                "Build failed; no push output was produced.",
                running,
                warning = warning
            )
        val line = deployScriptContent(scriptName, targetItem, output, warning)
        return if (line.saveFailed) retrySession.retry(targetItem, scriptName, output, line) else line
    }

    private fun deployScriptContent(
        scriptName: String,
        targetItem: TargetScript,
        output: VirtualFile,
        warning: String?
    ): DeploymentLine {
        val running = targetItem.item.running
        val isLuauSource = output.extension.equals("luau", ignoreCase = true)
        if (targetItem.item.subtype != null &&
            (targetItem.item.subtype == 1) != isLuauSource
        ) {
            return DeploymentLine(
                scriptName,
                "Project source and object script languages do not match.",
                running,
                warning = warning
            )
        }
        val response = try {
            project.service<LslViewerConnectionService>().deployScript(
                targetItem.primId,
                targetItem.item.itemId,
                output.contentsToByteArray().toString(StandardCharsets.UTF_8),
                targetItem.item.vm
            )
        } catch (error: Exception) {
            return DeploymentLine(
                scriptName,
                "Failed: ${error.message ?: error.javaClass.simpleName}",
                running,
                warning = warning,
                saveFailed = true
            )
        }
        if (response.get("success")?.asBoolean != true) {
            return DeploymentLine(
                scriptName,
                "Viewer did not confirm the upload.",
                running,
                warning = warning,
                saveFailed = true
            )
        }
        if (response.get("compiled")?.asBoolean == false) {
            val diagnostics = response.getAsJsonArray("diagnostics")
                ?.mapNotNull { element ->
                    if (!element.isJsonObject) return@mapNotNull null
                    val diagnostic = element.asJsonObject
                    val message = readableDiagnosticText(diagnostic.get("message")) ?: return@mapNotNull null
                    val row = diagnostic.get("row")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
                    val column = diagnostic.get("column")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
                    when {
                        row > 0 && column > 0 -> "line $row, column $column: $message"
                        row > 0 -> "line $row: $message"
                        else -> message
                    }
                }
                .orEmpty()
            val legacyErrors = response.getAsJsonArray("errors")
                ?.mapNotNull(::readableDiagnosticText)
                .orEmpty()
            val details = (diagnostics + legacyErrors).distinct().joinToString("; ")
                .ifEmpty { readableDiagnosticText(response.get("message")).orEmpty() }
            return DeploymentLine(
                scriptName,
                if (details.isEmpty()) {
                    "Uploaded, but compilation failed (viewer returned an unreadable diagnostic)."
                } else {
                    "Uploaded, but compilation failed: $details"
                },
                running,
                warning = warning,
                saveFailed = true
            )
        }
        return DeploymentLine(scriptName, "OK.", running, warning = warning)
    }

    private fun readableDiagnosticText(element: com.google.gson.JsonElement?): String? {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) return null
        val text = element.asString
        if (text.isBlank() || text.any {
                Character.isISOControl(it) && it !in listOf('\n', '\r', '\t')
            }
        ) return null
        return text.replace(Regex("\\s+"), " ").trim()
    }

    private fun buildOutput(mappedFile: VirtualFile, modalityState: ModalityState): VirtualFile? {
        if (mappedFile.extension.equals("luau", ignoreCase = true)) return mappedFile
        if (!LslFileTypeUtils.isBuildFile(mappedFile)) return null

        val output = AtomicReference<VirtualFile?>()
        val buildDirectory = mappedFile.parent ?: return null
        val sourceDirectory = buildDirectory.parent ?: return null
        val source = listOf("lslp", "lsl")
            .mapNotNull { extension ->
                sourceDirectory.children.firstOrNull {
                    it.name.equals("${mappedFile.nameWithoutExtension}.$extension", ignoreCase = true)
                }
            }
            .firstOrNull()
        if (source == null) return mappedFile
        ApplicationManager.getApplication().invokeAndWait({
            WriteCommandAction.runWriteCommandAction(
                project,
                "Build Script for Viewer Push",
                null,
                Runnable {
                    output.set(project.service<LslPreprocessorEngine>().processFileOnSave(source))
                }
            )
        }, modalityState)
        return output.get()
    }

    private fun targetScripts(target: ViewerObject): List<TargetScript> =
        target.inventory.map { TargetScript(target.objectId, target.objectId, target.objectName, it) } +
            target.linkedObjects.flatMap { linked ->
                linked.inventory.map { item ->
                    TargetScript(target.objectId, linked.linkId, linked.linkName, item)
                }
            }

    private inner class SaveRetrySession(
        private val connection: LslViewerConnectionService
    ) {
        private var refreshAttempted = false
        private var refreshedObjects: List<ViewerObject>? = null
        private var refreshFailure: String? = null

        fun retry(
            failedTarget: TargetScript,
            scriptName: String,
            output: VirtualFile,
            originalFailure: DeploymentLine
        ): DeploymentLine {
            if (!refreshAttempted) {
                refreshAttempted = true
                try {
                    refreshedObjects = connection.refreshPublishedObjects(AUTO_PUSH_REFRESH_TIMEOUT_SECONDS)
                } catch (error: Exception) {
                    refreshFailure = error.message ?: error.javaClass.simpleName
                }
            }

            val objects = refreshedObjects ?: return originalFailure.copy(
                result = "${originalFailure.result}; inventory refresh failed: " +
                    (refreshFailure ?: "no objects were returned.")
            )
            val refreshedTarget = objects.firstOrNull { it.objectId == failedTarget.objectId }
                ?.let(::targetScripts)
                ?.firstOrNull {
                    it.primId == failedTarget.primId &&
                        it.item.type.equals("script", ignoreCase = true) &&
                        it.item.name.equals(scriptName, ignoreCase = true)
                }
                ?: return originalFailure.copy(
                    result = "${originalFailure.result}; script not found in refreshed prim inventory."
                )

            val retryLine = deployScriptContent(scriptName, refreshedTarget, output, originalFailure.warning)
            return if (retryLine.result == "OK.") {
                retryLine
            } else {
                retryLine.copy(result = "Retry after inventory refresh failed: ${retryLine.result}")
            }
        }
    }

    private data class TargetScript(
        val objectId: String,
        val primId: String,
        val primName: String,
        val item: ViewerInventoryItem
    )

    enum class ScriptControlAction(val infinitive: String, val pastTense: String) {
        START("start", "Started"),
        STOP("stop", "Stopped"),
        RESET("reset", "Reset")
    }

    companion object {
        private const val AUTO_PUSH_REFRESH_TIMEOUT_SECONDS = 10L
        private val LOG = Logger.getInstance(LslProjectDeploymentService::class.java)
    }
}
