package com.mrndtvndv.term.ui.workspace

import com.mrndtvndv.term.AppViewModel
import com.mrndtvndv.term.skiff.shownName
import com.mrndtvndv.term.skiff.suggestedSkiffTitle
import com.mrndtvndv.term.TabType
import com.mrndtvndv.term.navigation.AppRoute
import com.mrndtvndv.term.server.Server
import com.mrndtvndv.term.workspace.Tab
import com.mrndtvndv.term.workspace.Workspace

/** Dialog actions for the workspace screen. Each confirmed action closes its dialog, then acts. */
internal class WorkspaceDialogController(
    private val appViewModel: AppViewModel,
    private val serverId: String,
    private val workspaceId: String,
    private val setDialog: (WorkspaceDialogs?) -> Unit,
    private val setGridVisible: (Boolean) -> Unit,
) : WorkspaceDialogActions {
    override fun dismiss() = setDialog(null)

    override fun show(dialog: WorkspaceDialogs) = setDialog(dialog)

    override fun createWorkspace(name: String, root: String) {
        setDialog(null)
        appViewModel.createWorkspace(serverId, name, root)
    }

    override fun renameWorkspace(workspaceId: String, name: String) {
        setDialog(null)
        appViewModel.renameWorkspace(workspaceId, name)
    }

    override fun renameTerminal(tabId: String, name: String?) {
        setDialog(null)
        appViewModel.renameTerminal(tabId, name)
    }

    override fun deleteWorkspace(workspaceId: String) {
        setDialog(null)
        setGridVisible(false)
        appViewModel.deleteWorkspace(workspaceId)
    }

    override fun newSkiffSession(title: String, space: String?) {
        setDialog(null)
        setGridVisible(false)
        appViewModel.newSkiffSession(workspaceId, title, space)
    }

    override fun updateSkiffSession(name: String, title: String, space: String?) {
        setDialog(null)
        appViewModel.updateSkiffSession(serverId, name, title, space)
    }

    override fun endSkiffSession(name: String) {
        setDialog(null)
        appViewModel.endSkiffSession(serverId, name)
    }
}

/** Actions for the tabs grid on the workspace screen. The route only lays out; behaviour lives here. */
internal class WorkspaceGridController(
    private val appViewModel: AppViewModel,
    private val workspace: Workspace,
    private val server: Server,
    private val setDialog: (WorkspaceDialogs?) -> Unit,
    private val setGridVisible: (Boolean) -> Unit,
) : TabsGridActions {
    override fun onSelectTab(id: String) {
        appViewModel.selectTab(workspace.id, id)
        setGridVisible(false)
    }

    override fun onCloseTab(id: String) {
        appViewModel.closeTab(id)
    }

    override fun onMoveTab(id: String, targetId: String, after: Boolean) {
        val others = workspace.tabs.map { it.id }.filter { it != id }
        val target = others.indexOf(targetId)
        if (target >= 0) appViewModel.moveTab(id, if (after) target + 1 else target)
    }

    override fun onRenameTab(id: String) {
        val tab = workspace.tabs.firstOrNull { it.id == id } as? Tab.Terminal ?: return
        // A skiff session is named on the server, where it is moved between spaces or ended instead.
        val name = tab.skiffSession
        if (name != null) {
            val session = server.skiff?.state?.value?.sessions?.firstOrNull { it.name == name }
            setDialog(WorkspaceDialogs.SkiffSession(name, session?.shownName ?: name, session?.space))
            return
        }
        setDialog(WorkspaceDialogs.RenameTerminal(tab.id, tab.name))
    }

    override fun onNewTab(type: TabType) {
        // On a skiff server a new terminal is a new session, named first.
        if (type == TabType.Terminal && server.skiff != null) {
            setDialog(WorkspaceDialogs.NewSkiffSession(suggestedSkiffTitle(server.skiff?.state?.value?.sessions.orEmpty())))
            return
        }
        appViewModel.addTab(workspace.id, type)
        setGridVisible(false)
    }

    override fun onWorkspaceMenu(action: WorkspaceMenuAction) {
        when (action) {
            is WorkspaceMenuAction.Select -> {
                appViewModel.switchWorkspace(action.workspaceId)
                setGridVisible(false)
            }
            WorkspaceMenuAction.New -> setDialog(WorkspaceDialogs.NewWorkspace(defaultRoot = server.homeDir))
            WorkspaceMenuAction.Rename -> setDialog(WorkspaceDialogs.RenameWorkspace(workspace.id, workspace.name))
            WorkspaceMenuAction.Delete -> setDialog(
                WorkspaceDialogs.DeleteWorkspace(workspace.id, workspace.name, bound = workspace.herdr != null),
            )
            // Herdr binding and its remote menu moved to the Herdr session route, so the grid never offers them.
            is WorkspaceMenuAction.Bind, WorkspaceMenuAction.ShowHidden, WorkspaceMenuAction.CloseOnServer -> Unit
        }
    }

    override fun onOpenSettings() {
        setGridVisible(false)
        appViewModel.navigator.navigate(AppRoute.Settings)
    }

    override fun onDismiss() = setGridVisible(false)
}
