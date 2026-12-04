package io.github.koollsl.lsl.viewer

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.OnePixelSplitter
import io.github.koollsl.lsl.settings.LslSettings
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.net.ConnectException
import java.util.Locale
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JCheckBox
import javax.swing.JButton
import javax.swing.Icon
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTree
import javax.swing.ToolTipManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeSelectionModel

class LslViewerManagerAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let(::showViewerManager)
    }
}

internal fun showViewerManager(project: Project) {
    if (project.isDisposed) return
    ToolWindowManager.getInstance(project)
        .getToolWindow(LslViewerToolWindowFactory.TOOL_WINDOW_ID)
        ?.show()
}

internal class ViewerObjectsPanel(
    private val project: Project
) : JPanel(BorderLayout(0, 8)), Disposable {
    private val connection = project.service<LslViewerConnectionService>()
    private val rootNode = DefaultMutableTreeNode("Explored Objects")
    private val treeModel = DefaultTreeModel(rootNode)
    private val inventoryTree = JTree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = ViewerObjectTreeCellRenderer()
        selectionModel.selectionMode = TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION
    }
    private val connectionStatus = JLabel()
    private val connectionButton = JButton()
    private val autoPushSettings = project.service<LslViewerAutoPushSettings>()
    private val autoPushCheckBox = JCheckBox("Auto-push on save", autoPushSettings.autoPushEnabled).apply {
        alignmentX = Component.LEFT_ALIGNMENT
        toolTipText = VIEWER_INFORMATION_HINT
        addActionListener { autoPushSettings.autoPushEnabled = isSelected }
    }
    private val activityLog = JTextArea().apply {
        isEditable = false
        lineWrap = false
        rows = 5
    }
    private var lastConnected = connection.isConnected
    private var removeConnectionListener: (() -> Unit)? = null
    private var removeViewerStateListener: (() -> Unit)? = null
    private var panelDisposed = false
    private var viewerActionInProgress = false
    private var displayedObjects: List<ViewerObject>? = null
    private var mappingGeneration = 0L

    init {
        border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
        connectionButton.addActionListener { toggleConnection() }
        inventoryTree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.button != MouseEvent.BUTTON1 || event.clickCount != 2 || panelDisposed) return
                val path = inventoryTree.getPathForLocation(event.x, event.y) ?: return
                val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
                val entry = node.userObject as? ViewerTreeEntry ?: return
                val scriptName = entry.scriptSelection?.scriptName ?: return
                openProjectScripts(listOf(scriptName))
            }

            override fun mousePressed(event: MouseEvent) = showContextMenu(event)
            override fun mouseReleased(event: MouseEvent) = showContextMenu(event)
        })
        inventoryTree.addTreeSelectionListener { updateSelectedCreateTargets() }
        ToolTipManager.sharedInstance().registerComponent(inventoryTree)
        add(createViewerPanel(), BorderLayout.CENTER)
        removeConnectionListener = connection.addConnectionStateListener(::connectionStateChanged)
        removeViewerStateListener = connection.addPublishedObjectsListener { objects ->
            updateObjects(objects)
            updateActivityLog(connection.getActivityLogSnapshot())
        }
        updateConnectionControls()
        updateObjects(connection.getPublishedObjects())
        updateActivityLog(connection.getActivityLogSnapshot())
        if (connection.isConnected) refreshObjects()
    }

    private fun createViewerPanel(): JPanel =
        JPanel(BorderLayout(0, 8)).apply {
            add(JPanel(BorderLayout(0, 6)).apply {
                add(JPanel(BorderLayout(8, 0)).apply {
                    add(connectionStatus, BorderLayout.CENTER)
                    add(connectionButton, BorderLayout.EAST)
                }, BorderLayout.NORTH)
                add(JPanel(BorderLayout()).apply {
                    add(autoPushCheckBox, BorderLayout.WEST)
                }, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)

            val logScrollPane = JScrollPane(activityLog).apply {
                val fiveLogLinesHeight = activityLog.getFontMetrics(activityLog.font).height * 5 + 8
                preferredSize = Dimension(0, 120)
                minimumSize = Dimension(0, fiveLogLinesHeight)
            }
            val logPanel = JPanel(BorderLayout(0, 4)).apply {
                add(JLabel("Log"), BorderLayout.NORTH)
                add(logScrollPane, BorderLayout.CENTER)
                minimumSize = Dimension(0, logScrollPane.minimumSize.height + 24)
            }
            val treeScrollPane = JScrollPane(inventoryTree).apply {
                preferredSize = Dimension(0, 300)
                minimumSize = Dimension(0, 100)
            }
            add(OnePixelSplitter(true, 0.75f).apply {
                firstComponent = treeScrollPane
                secondComponent = logPanel
                isOpaque = false
            }, BorderLayout.CENTER)
        }

    override fun dispose() {
        panelDisposed = true
        removeConnectionListener?.invoke()
        removeViewerStateListener?.invoke()
        removeConnectionListener = null
        removeViewerStateListener = null
    }

    private fun showContextMenu(event: MouseEvent) {
        if (!event.isPopupTrigger || panelDisposed) return
        val clickedPath = inventoryTree.getPathForLocation(event.x, event.y)
        if (clickedPath != null && clickedPath !in inventoryTree.selectionPaths.orEmpty()) {
            inventoryTree.selectionPath = clickedPath
        }
        val clickedNode = clickedPath?.lastPathComponent as? DefaultMutableTreeNode
        val clickedEntry = clickedNode?.userObject as? ViewerTreeEntry
        val menu = JPopupMenu()
        val scriptEntries = when {
            clickedEntry?.scriptSelection != null -> selectedScriptEntries()
            clickedEntry?.pushAllTarget != null || clickedEntry?.selectionKey?.startsWith("linked:") == true ->
                scriptEntries(clickedNode)
            else -> selectedScriptEntries()
        }
        val rootObject = clickedEntry?.pushAllTarget
        if (rootObject != null) {
            menu.add(JMenuItem("Unexplore").apply {
                isEnabled = !viewerActionInProgress
                addActionListener {
                    connection.unexploreObject(rootObject.objectId)
                }
            })
            menu.addSeparator()
            if (rootObject.canSaveBack) {
                addSaveBackAction(menu, rootObject)
                menu.addSeparator()
            }
            addScriptControlActions(menu, scriptEntries, objectScope = true)
            if (scriptEntries.isNotEmpty()) menu.addSeparator()
            if (hasMappedScriptDescendant(clickedNode)) {
                menu.add(JMenuItem("Push all matching scripts in '${rootObject.objectName}'").apply {
                    isEnabled = connection.isConnected && !viewerActionInProgress
                    addActionListener {
                        runManualDeployment(
                            listOf(ViewerDeploymentRequest(rootObject, null)),
                            "Pushing all matching scripts in '${rootObject.objectName}'."
                        )
                    }
                })
                menu.addSeparator()
            }
            addRootObjectNavigationActions(menu, rootObject)
        } else if (clickedEntry?.selectionKey?.startsWith("linked:") == true) {
            addScriptControlActions(menu, scriptEntries, objectScope = true)
            if (scriptEntries.isNotEmpty()) menu.addSeparator()
            addSelectedScriptsAction(menu, deploymentRequests(scriptEntries(clickedNode, mappedOnly = true)))
        } else if (clickedEntry?.scriptSelection != null) {
            addOpenScriptsAction(menu, scriptEntries.ifEmpty { listOfNotNull(clickedEntry) })
            menu.addSeparator()
            addScriptControlActions(menu, scriptEntries, objectScope = false)
            menu.addSeparator()
            addSelectedScriptsAction(menu, deploymentRequests(selectedScriptEntries(mappedOnly = true)))
        } else if (clickedPath == null) {
            if (scriptEntries.isNotEmpty()) {
                addOpenScriptsAction(menu, scriptEntries)
                menu.addSeparator()
                addScriptControlActions(menu, scriptEntries, objectScope = false)
                menu.addSeparator()
                addSelectedScriptsAction(menu, deploymentRequests(selectedScriptEntries(mappedOnly = true)))
                menu.addSeparator()
            }
            addExploredObjectsPushAction(menu)
        }

        while (menu.componentCount > 0 && menu.getComponent(menu.componentCount - 1) is JPopupMenu.Separator) {
            menu.remove(menu.componentCount - 1)
        }

        if (menu.componentCount > 0) menu.show(inventoryTree, event.x, event.y)
    }

    private fun addSaveBackAction(menu: JPopupMenu, target: ViewerObject) {
        menu.add(JMenuItem("Save Back to Contents").apply {
            isEnabled = connection.isConnected && !viewerActionInProgress
            addActionListener {
                runViewerObjectCommand(
                    target,
                    "viewer.object.save_back_to_contents",
                    "Saved '${target.objectName}' back to contents."
                )
            }
        })
    }

    private fun addRootObjectNavigationActions(menu: JPopupMenu, target: ViewerObject) {
        menu.add(JMenuItem("Teleport To").apply {
            isEnabled = connection.isConnected && !viewerActionInProgress
            addActionListener {
                runViewerObjectCommand(target, "viewer.teleport", "Teleported to '${target.objectName}'.")
            }
        })
        menu.add(JMenuItem("Zoom In").apply {
            isEnabled = connection.isConnected && !viewerActionInProgress
            addActionListener {
                runViewerObjectCommand(target, "viewer.camera.focus", "Focused camera on '${target.objectName}'.")
            }
        })
    }

    private fun addExploredObjectsPushAction(menu: JPopupMenu) {
        val requests = rootNode.children().toList()
            .mapNotNull { it as? DefaultMutableTreeNode }
            .mapNotNull { node ->
                (node.userObject as? ViewerTreeEntry)
                    ?.takeIf { it.pushAllTarget != null && hasMappedScriptDescendant(node) }
                    ?.pushAllTarget
            }
            .distinctBy { it.objectId }
            .map { ViewerDeploymentRequest(it, null) }
        if (requests.isNotEmpty()) {
            menu.add(JMenuItem("Push all matching scripts in explored objects").apply {
                isEnabled = connection.isConnected && !viewerActionInProgress
                addActionListener {
                    runManualDeployment(requests, "Pushing all matching scripts in explored objects.")
                }
            })
        }
    }

    private fun runViewerObjectCommand(target: ViewerObject, command: String, successMessage: String) {
        if (viewerActionInProgress || !connection.isConnected) return
        viewerActionInProgress = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = try {
                connection.executeViewerCommand(command, target.objectId)
                successMessage
            } catch (error: Exception) {
                "Could not run '$command' for '${target.objectName}': " +
                    (error.message ?: error.javaClass.simpleName)
            }
            connection.logActivity(result)
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed && !panelDisposed) viewerActionInProgress = false
            }, ModalityState.any())
        }
    }

    private fun addSelectedScriptsAction(
        menu: JPopupMenu,
        requests: List<ViewerDeploymentRequest>
    ) {
        if (requests.isEmpty()) return
        val count = requests.sumOf { it.selectedScripts?.size ?: 0 }
        menu.add(JMenuItem("Push $count selected script${if (count == 1) "" else "s"}").apply {
            isEnabled = connection.isConnected && !viewerActionInProgress
            addActionListener {
                runManualDeployment(requests, "Pushing $count selected script${if (count == 1) "" else "s"}.")
            }
        })
    }

    private fun addOpenScriptsAction(menu: JPopupMenu, entries: List<ViewerTreeEntry>) {
        val scriptNames = entries.mapNotNull { it.scriptSelection?.scriptName }.distinct()
        if (scriptNames.isEmpty()) return
        menu.add(JMenuItem(if (scriptNames.size == 1) "Open '${scriptNames.single()}'" else "Open selected scripts").apply {
            addActionListener {
                openProjectScripts(scriptNames)
            }
        })
        if (menu.componentCount > 1) menu.addSeparator()
    }

    private fun addScriptControlActions(
        menu: JPopupMenu,
        entries: List<ViewerTreeEntry>,
        objectScope: Boolean
    ) {
        val scripts = entries.mapNotNull { it.scriptSelection }.distinctBy { it.primId to it.itemId }
        if (scripts.isEmpty()) return
        val running = entries.filter { it.running == true }.mapNotNull { it.scriptSelection }
            .distinctBy { it.primId to it.itemId }
        val notRunning = entries.filter { it.running != true }.mapNotNull { it.scriptSelection }
            .distinctBy { it.primId to it.itemId }

        if (notRunning.isNotEmpty()) {
            val text = when {
                objectScope && notRunning.size == scripts.size -> "Start all"
                objectScope -> "Start stopped scripts"
                scripts.size == 1 -> "Start"
                else -> "Start selected scripts"
            }
            addScriptControlAction(menu, text, notRunning, LslProjectDeploymentService.ScriptControlAction.START)
        }
        if (running.isNotEmpty()) {
            val text = when {
                objectScope && running.size == scripts.size -> "Stop all"
                objectScope -> "Stop running scripts"
                scripts.size == 1 -> "Stop"
                else -> "Stop selected scripts"
            }
            addScriptControlAction(menu, text, running, LslProjectDeploymentService.ScriptControlAction.STOP)
        }
        val resetText = when {
            objectScope -> "Reset all"
            scripts.size == 1 -> "Reset"
            else -> "Reset selected scripts"
        }
        addScriptControlAction(menu, resetText, scripts, LslProjectDeploymentService.ScriptControlAction.RESET)
    }

    private fun addScriptControlAction(
        menu: JPopupMenu,
        text: String,
        scripts: List<ViewerScriptSelection>,
        action: LslProjectDeploymentService.ScriptControlAction
    ) {
        menu.add(JMenuItem(text).apply {
            isEnabled = connection.isConnected && !viewerActionInProgress
            addActionListener { runScriptAction(scripts, action) }
        })
    }

    private fun runScriptAction(
        scripts: List<ViewerScriptSelection>,
        action: LslProjectDeploymentService.ScriptControlAction
    ) {
        if (viewerActionInProgress || !connection.isConnected) return
        viewerActionInProgress = true
        project.service<LslProjectDeploymentService>().runScriptActions(scripts, action) {
            if (!project.isDisposed && !panelDisposed) viewerActionInProgress = false
        }
    }

    private fun openProjectScripts(scriptNames: List<String>) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val deployment = project.service<LslProjectDeploymentService>()
            val files = scriptNames.mapNotNull { scriptName ->
                val file = try {
                    deployment.findProjectScriptFile(scriptName)
                } catch (error: Exception) {
                    appendLog("Could not locate '$scriptName' in the project: ${error.message ?: error.javaClass.simpleName}")
                    null
                }
                if (file == null) {
                    appendLog("No matching project script found for '$scriptName'.")
                }
                file
            }
            if (files.isEmpty()) return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed) {
                    val validFiles = files.filter { it.isValid }
                    validFiles.forEachIndexed { index, file ->
                        val requestFocus = index == validFiles.lastIndex
                        FileEditorManager.getInstance(project).openFile(file, requestFocus)
                        if (requestFocus) OpenFileDescriptor(project, file).navigate(true)
                    }
                }
            }, ModalityState.any())
        }
    }

    private fun selectedScriptEntries(mappedOnly: Boolean = false): List<ViewerTreeEntry> =
        inventoryTree.selectionPaths.orEmpty().mapNotNull { path ->
            val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return@mapNotNull null
            (node.userObject as? ViewerTreeEntry)?.takeIf { entry ->
                entry.scriptSelection != null && (!mappedOnly || entry.isMappedScript)
            }
        }

    private fun scriptEntries(
        node: DefaultMutableTreeNode,
        mappedOnly: Boolean = false
    ): List<ViewerTreeEntry> {
        val entries = mutableListOf<ViewerTreeEntry>()
        val descendants = node.breadthFirstEnumeration()
        while (descendants.hasMoreElements()) {
            val child = descendants.nextElement() as? DefaultMutableTreeNode ?: continue
            val entry = child.userObject as? ViewerTreeEntry ?: continue
            if (entry.scriptSelection != null && (!mappedOnly || entry.isMappedScript)) entries.add(entry)
        }
        return entries
    }

    private fun deploymentRequests(entries: List<ViewerTreeEntry>): List<ViewerDeploymentRequest> =
        entries.mapNotNull { entry ->
            val target = entry.pushTarget ?: return@mapNotNull null
            val selection = entry.scriptSelection ?: return@mapNotNull null
            target to selection
        }.groupBy { it.first.objectId }
            .values
            .map { scripts ->
                ViewerDeploymentRequest(
                    scripts.first().first,
                    scripts.map { it.second }.distinctBy { it.primId to it.itemId }
                )
            }

    private fun runManualDeployment(
        requests: List<ViewerDeploymentRequest>,
        activity: String
    ) {
        if (viewerActionInProgress || requests.isEmpty()) return
        if (!connection.isConnected) {
            appendLog("Cannot push scripts while disconnected from the viewer.")
            return
        }
        viewerActionInProgress = true
        try {
            ApplicationManager.getApplication().runWriteAction {
                FileDocumentManager.getInstance().saveAllDocuments()
            }
        } catch (error: Exception) {
            viewerActionInProgress = false
            appendLog("Could not save documents: ${error.message ?: error.javaClass.simpleName}")
            return
        }

        appendLog(activity)
        project.service<LslProjectDeploymentService>().launchDeployments(
            requests,
            ModalityState.stateForComponent(activityLog)
        ) {
            if (!project.isDisposed && !panelDisposed) {
                viewerActionInProgress = false
                refreshActivityLog()
            }
        }
    }

    private fun hasMappedScriptDescendant(node: DefaultMutableTreeNode): Boolean =
        scriptEntries(node, mappedOnly = true).isNotEmpty()

    private fun toggleConnection() {
        if (connection.isConnecting) return
        if (connection.isConnected) {
            connection.disconnect()
            return
        }
        connectionButton.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                connection.connect()
            } catch (error: Exception) {
                val message = connectionFailureMessage(error)
                appendLog("Connection failed: $message")
                showNotification(
                    project,
                    message,
                    NotificationType.WARNING
                )
            } finally {
                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed && !panelDisposed) updateConnectionControls()
                }, ModalityState.any())
            }
        }
    }

    private fun connectionStateChanged() {
        if (project.isDisposed || panelDisposed) return
        val connectedNow = connection.isConnected
        updateConnectionControls()
        if (connectedNow != lastConnected) {
            appendLog(
                if (connectedNow) {
                    "Connected to the viewer on port ${LslSettings.instance.viewerWebSocketPort}."
                } else {
                    "Disconnected from the viewer."
                }
            )
        }
        if (connectedNow && !lastConnected) refreshObjects()
        if (!connectedNow) updateObjects(emptyList())
        lastConnected = connectedNow
    }

    private fun updateConnectionControls() {
        val connected = connection.isConnected
        connectionStatus.text = when {
            connection.isConnecting -> "Connecting to the viewer..."
            connected -> {
                val regions = connection.getPublishedObjects()
                    .mapNotNull { it.region?.trim()?.takeIf(String::isNotEmpty) }
                    .distinct()
                when (regions.size) {
                    0 -> "Connected — region unavailable"
                    1 -> "Connected — ${regions.single()}"
                    else -> "Connected — ${regions.joinToString(", ")}"
                }
            }
            else -> "Disconnected from the viewer"
        }
        connectionButton.text = when {
            connection.isConnecting -> "Connecting..."
            connected -> "Disconnect"
            else -> "Connect"
        }
        connectionButton.isEnabled = !connection.isConnecting
    }

    private fun refreshObjects() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val objects = connection.refreshPublishedObjects()
                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed && !panelDisposed) updateObjects(objects)
                }, ModalityState.any())
            } catch (error: Exception) {
                appendLog(
                    "Could not refresh viewer objects: ${error.message ?: error.javaClass.simpleName}"
                )
                showNotification(
                    project,
                    error.message ?: error.javaClass.simpleName,
                    NotificationType.WARNING
                )
            }
        }
    }

    private fun updateObjects(objects: List<ViewerObject>) {
        if (project.isDisposed || panelDisposed) return
        if (displayedObjects == objects) {
            return
        }
        displayedObjects = objects
        val selectedKeys = inventoryTree.selectionPaths.orEmpty().mapNotNull { path ->
            val node = path.lastPathComponent as? DefaultMutableTreeNode
            (node?.userObject as? ViewerTreeEntry)?.selectionKey
        }.toSet()
        rootNode.removeAllChildren()
        objects.forEach { target ->
            val objectNode = DefaultMutableTreeNode(ViewerTreeEntry(
                target.objectName,
                selectionKey = "object:${target.objectId}",
                pushTarget = target,
                pushAllTarget = target,
                createTargetPrimId = target.objectId,
                icon = if (target.linkedObjects.isNotEmpty()) {
                    ViewerTreeIcon.OBJECT_WITH_CHILDREN
                } else {
                    ViewerTreeIcon.OBJECT
                }
            ))
            addInventory(objectNode, target, target.objectId, target.objectName, target.inventory)
            target.linkedObjects.forEach { linked ->
                val linkedNode = DefaultMutableTreeNode(ViewerTreeEntry(
                    linked.linkName,
                    selectionKey = "linked:${target.objectId}:${linked.linkId}",
                    pushTarget = target,
                    createTargetPrimId = linked.linkId,
                    icon = ViewerTreeIcon.OBJECT
                ))
                addInventory(linkedNode, target, linked.linkId, linked.linkName, linked.inventory)
                objectNode.add(linkedNode)
            }
            rootNode.add(objectNode)
        }
        if (rootNode.childCount == 0) {
            rootNode.add(DefaultMutableTreeNode("No explored objects"))
        }
        treeModel.reload()
        var expansionRow = 0
        while (expansionRow < inventoryTree.rowCount) {
            inventoryTree.expandRow(expansionRow)
            expansionRow++
        }
        val selectionPaths = (0 until inventoryTree.rowCount).mapNotNull { selectionRow ->
            val path = inventoryTree.getPathForRow(selectionRow) ?: return@mapNotNull null
            val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return@mapNotNull null
            val key = (node.userObject as? ViewerTreeEntry)?.selectionKey
            if (key in selectedKeys) path else null
        }
        if (selectionPaths.isNotEmpty()) {
            inventoryTree.selectionPaths = selectionPaths.toTypedArray()
        }
        updateSelectedCreateTargets()
        updateConnectionControls()
        refreshMappingIndicators()
    }

    private fun updateSelectedCreateTargets() {
        val targets = inventoryTree.selectionPaths.orEmpty().mapNotNull { path ->
            val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return@mapNotNull null
            val entry = node.userObject as? ViewerTreeEntry ?: return@mapNotNull null
            val target = entry.pushTarget ?: return@mapNotNull null
            val primId = entry.createTargetPrimId ?: return@mapNotNull null
            ViewerCreateTargetId(target.objectId, primId)
        }
        connection.setSelectedCreateTargetIds(targets)
    }

    private fun refreshMappingIndicators() {
        val scriptEntries = mutableListOf<ViewerTreeEntry>()
        val nodes = rootNode.breadthFirstEnumeration()
        while (nodes.hasMoreElements()) {
            val node = nodes.nextElement() as? DefaultMutableTreeNode ?: continue
            val entry = node.userObject as? ViewerTreeEntry ?: continue
            if (entry.scriptSelection != null) scriptEntries.add(entry)
        }
        if (scriptEntries.isEmpty()) return

        val generation = ++mappingGeneration
        val scriptNames = scriptEntries.mapNotNull { it.scriptSelection?.scriptName }.distinct()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val matches = project.service<LslProjectDeploymentService>()
                    .findProjectScriptMatches(scriptNames)
                ApplicationManager.getApplication().invokeLater({
                    if (project.isDisposed || panelDisposed || generation != mappingGeneration) return@invokeLater
                    scriptEntries.forEach { entry ->
                        entry.projectMatch = entry.scriptSelection?.scriptName
                            ?.lowercase(Locale.ROOT)
                            ?.let(matches::get)
                        entry.mappingResolved = true
                    }
                    inventoryTree.repaint()
                }, ModalityState.any())
            } catch (error: Exception) {
                connection.logActivity(
                    "Could not resolve project script matches: ${error.message ?: error.javaClass.simpleName}"
                )
            }
        }
    }

    private fun addInventory(
        parent: DefaultMutableTreeNode,
        target: ViewerObject,
        primId: String,
        objectName: String,
        inventory: List<ViewerInventoryItem>
    ) {
        if (inventory.isEmpty()) {
            parent.add(DefaultMutableTreeNode("(empty)"))
            return
        }
        inventory.sortedBy { it.name.lowercase() }.forEach { item ->
            val isScript = item.type.equals("script", ignoreCase = true)
            val details = buildString {
                append(item.name)
                if (isScript) {
                    item.vm?.let { append(" — $it") }
                    item.nextOwnerPermissionFlags?.let { append(" — $it") }
                }
            }
            val icon = if (isScript) ViewerTreeIcon.SCRIPT else ViewerTreeIcon.ITEM
            val scriptSelection = if (isScript) {
                ViewerScriptSelection(primId, item.itemId, item.name, objectName)
            } else {
                null
            }
            parent.add(DefaultMutableTreeNode(ViewerTreeEntry(
                details,
                selectionKey = "script:${target.objectId}:$primId:${item.itemId}",
                pushTarget = target,
                scriptSelection = scriptSelection,
                running = item.running,
                icon = icon
            )))
        }
    }

    private fun appendLog(message: String) {
        connection.logActivity(message)
    }

    private fun updateActivityLog(entries: List<String>) {
        if (project.isDisposed || panelDisposed) return
        val text = entries.joinToString("\n", postfix = if (entries.isEmpty()) "" else "\n")
        if (activityLog.text != text) {
            activityLog.text = text
            activityLog.caretPosition = activityLog.document.length
        }
    }

    private fun refreshActivityLog() {
        updateActivityLog(connection.getActivityLogSnapshot())
    }

}

private data class ViewerTreeEntry(
    val label: String,
    val selectionKey: String,
    val pushTarget: ViewerObject? = null,
    val pushAllTarget: ViewerObject? = null,
    val createTargetPrimId: String? = null,
    val scriptSelection: ViewerScriptSelection? = null,
    val running: Boolean? = null,
    val icon: ViewerTreeIcon,
    var projectMatch: ProjectScriptMatch? = null,
    var mappingResolved: Boolean = false
) {
    val hasProjectMatch: Boolean
        get() = mappingResolved && (projectMatch?.matchCount ?: 0) > 0

    val isMappedScript: Boolean
        get() = pushTarget != null && hasProjectMatch

    override fun toString(): String = label
}

private enum class ViewerTreeIcon {
    OBJECT,
    OBJECT_WITH_CHILDREN,
    SCRIPT,
    ITEM
}

private class ViewerObjectTreeCellRenderer : DefaultTreeCellRenderer() {
    override fun getTreeCellRendererComponent(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean
    ): Component {
        val component = super.getTreeCellRendererComponent(
            tree,
            value,
            selected,
            expanded,
            leaf,
            row,
            hasFocus
        )
        val node = value as? DefaultMutableTreeNode
        val entry = node?.userObject as? ViewerTreeEntry
        val scriptIcon = when (entry?.icon) {
            ViewerTreeIcon.OBJECT -> OBJECT_ICON
            ViewerTreeIcon.OBJECT_WITH_CHILDREN -> OBJECT_WITH_CHILDREN_ICON
            ViewerTreeIcon.SCRIPT -> {
                when {
                    !entry.mappingResolved || entry.projectMatch?.matchCount == 0 -> SCRIPT_DISABLED_ICON
                    (entry.projectMatch?.matchCount ?: 0) > 1 -> SCRIPT_WARNING_ICON
                    else -> SCRIPT_OK_ICON
                }
            }
            ViewerTreeIcon.ITEM -> AllIcons.FileTypes.Any_type
            null -> AllIcons.Nodes.Folder
        }
        icon = if (entry?.icon == ViewerTreeIcon.SCRIPT && entry.running == false) {
            ScriptStatusIcon(scriptIcon)
        } else {
            scriptIcon
        }
        toolTipText = when {
            entry?.icon != ViewerTreeIcon.SCRIPT -> null
            !entry.mappingResolved -> "Checking project for a matching script..."
            entry.projectMatch == null || entry.projectMatch?.matchCount == 0 ->
                "No matching .lsl build output or .luau file in the project."
            (entry.projectMatch?.matchCount ?: 0) > 1 ->
                "Multiple project matches (${entry.projectMatch?.matchCount}); updating ${entry.projectMatch?.relativePath}."
            else -> "Matches ${entry.projectMatch?.relativePath}"
        }
        return component
    }

    private class ScriptStatusIcon(private val scriptIcon: Icon) : Icon {
        override fun getIconWidth(): Int = scriptIcon.iconWidth + STATUS_GAP + STATUS_SIZE

        override fun getIconHeight(): Int = maxOf(scriptIcon.iconHeight, STATUS_SIZE)

        override fun paintIcon(component: Component, graphics: Graphics, x: Int, y: Int) {
            scriptIcon.paintIcon(component, graphics, x, y)
            val dotGraphics = graphics.create()
            try {
                dotGraphics.color = STOPPED_COLOR
                dotGraphics.fillOval(
                    x + scriptIcon.iconWidth + STATUS_GAP,
                    y + (iconHeight - STATUS_SIZE) / 2,
                    STATUS_SIZE,
                    STATUS_SIZE
                )
            } finally {
                dotGraphics.dispose()
            }
        }
    }

    companion object {
        private const val STATUS_SIZE = 7
        private const val STATUS_GAP = 3
        private val STOPPED_COLOR = Color(0xD9, 0x5C, 0x5C)
        private val OBJECT_ICON = IconLoader.getIcon(
            "/icons/viewer-object.svg",
            ViewerObjectTreeCellRenderer::class.java
        )
        private val OBJECT_WITH_CHILDREN_ICON = IconLoader.getIcon(
            "/icons/viewer-object-multi.svg",
            ViewerObjectTreeCellRenderer::class.java
        )
        private val SCRIPT_OK_ICON = IconLoader.getIcon(
            "/icons/script-ok.svg",
            ViewerObjectTreeCellRenderer::class.java
        )
        private val SCRIPT_DISABLED_ICON = IconLoader.getIcon(
            "/icons/script-disabled.svg",
            ViewerObjectTreeCellRenderer::class.java
        )
        private val SCRIPT_WARNING_ICON = IconLoader.getIcon(
            "/icons/script-warning.svg",
            ViewerObjectTreeCellRenderer::class.java
        )
    }
}

private fun showNotification(project: Project, message: String, type: NotificationType) {
    if (project.isDisposed) return
    NotificationGroupManager.getInstance()
        .getNotificationGroup("LSL Viewer Integration")
        .createNotification("Second Life Viewer", message, type)
        .notify(project)
}

private const val VIEWER_INFORMATION_HINT =
    "<html>Connect to the viewer's Script Editor Server to explore objects in the IDE.<br>" +
        "Matching project scripts are pushed on save when auto-push is enabled.<br>" +
        "(i.e., 'build/Script A.lsl' matches 'Script A' in object, 'lib/Script B.luau' matches 'Script B')." +
        "</html>"

private fun connectionFailureMessage(error: Throwable): String {
    if (generateSequence(error) { it.cause }.any { it is ConnectException }) {
        return "Make sure the Second Life viewer is running and its External Editor Server is enabled on port ${LslSettings.instance.viewerWebSocketPort}."
    }
    return error.cause?.message ?: error.message ?: error.javaClass.simpleName
}
