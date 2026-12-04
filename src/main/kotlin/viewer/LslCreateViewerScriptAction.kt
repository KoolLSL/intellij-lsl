package io.github.koollsl.lsl.viewer

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.VirtualFile
import LslIcons
import io.github.koollsl.lsl.utils.LslFileTypeUtils
import java.util.Locale

class LslCreateViewerScriptAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.icon = LslIcons.VIEWER_OBJECT
        val project = event.project
        val source = getTargetFile(event)?.takeIf(::isSupportedSource)
        event.presentation.isEnabledAndVisible = project != null && source != null
        if (project == null || source == null) return

        val connection = project.service<LslViewerConnectionService>()
        val targets = connection.getSelectedCreateTargets()
        val scriptName = source.nameWithoutExtension
        event.presentation.text = when (targets.size) {
            1 -> "Create '$scriptName' in '${targets.single().primName}'"
            0 -> "Create '$scriptName' in selected objects"
            else -> "Create '$scriptName' in ${targets.size} objects"
        }

        val alreadyExists = targets.any { target ->
            target.itemNames.any { it.equals(scriptName, ignoreCase = true) }
        }
        event.presentation.isEnabled = connection.isConnected &&
            targets.isNotEmpty() &&
            !alreadyExists &&
            !project.service<LslProjectDeploymentService>().isCreateScriptInProgress
        event.presentation.description = when {
            !connection.isConnected -> "Connect to the viewer to create this script."
            targets.isEmpty() -> "Select one or more objects in the viewer tree."
            alreadyExists -> "An item named '$scriptName' already exists in a selected object."
            else -> "Create and push '$scriptName' to the selected viewer objects."
        }
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val source = getTargetFile(event)?.takeIf(::isSupportedSource) ?: return
        val connection = project.service<LslViewerConnectionService>()
        val targets = connection.getSelectedCreateTargets()
        if (!connection.isConnected || targets.isEmpty() || targets.any { target ->
                target.itemNames.any { it.equals(source.nameWithoutExtension, ignoreCase = true) }
            }
        ) return

        val started = project.service<LslProjectDeploymentService>()
            .createScriptInTargets(source, targets, ModalityState.any())
        if (!started) {
            connection.logActivity(
                "\u274C Could not create '${source.nameWithoutExtension}': another create action is in progress."
            )
        }
    }

    private fun getTargetFile(event: AnActionEvent): VirtualFile? {
        val selectedItem = event.getData(PlatformCoreDataKeys.SELECTED_ITEM)
        if (selectedItem is VirtualFile) return selectedItem
        return event.getData(CommonDataKeys.VIRTUAL_FILE)
            ?: event.getData(CommonDataKeys.PSI_FILE)?.virtualFile
    }

    private fun isSupportedSource(file: VirtualFile): Boolean =
        file.isValid &&
            !LslFileTypeUtils.isBuildFile(file) &&
            file.extension?.lowercase(Locale.ROOT) in setOf("lslp", "luau")
}
