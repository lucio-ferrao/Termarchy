package com.mrndtvndv.term

import android.app.ActivityManager.TaskDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mrndtvndv.term.ui.browser.BrowserWindowScreen

/**
 * A tab of the server's browser in a window of its own, as a skiff session has one ([SessionActivity]): its page live,
 * touched and written in alongside the agent that drives it. In the recents with the page's title; Back goes to the
 * list in the main window, and the window stays; a swipe to the right brings the sessions in from the left, as in a
 * session's window. It closes when the tab does.
 */
class BrowserActivity : ComponentActivity() {

    private val container by lazy { (application as TermApplication).container }

    private val viewModel: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                AppViewModel(
                    container.sessionManager, container.sessionManager.notificationState, container.workspaceRepository,
                    main = false,
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tab = browserTabOf(intent.data) ?: run {
            finishAndRemoveTask()
            return
        }
        WindowCompat.enableEdgeToEdge(window)
        name(tab.pageId)
        onBackPressedDispatcher.addCallback(this) { startActivity(mainWindow(this@BrowserActivity)) }
        setContent {
            BrowserWindowScreen(
                serverId = tab.serverId,
                pageId = tab.pageId,
                container = container,
                appViewModel = viewModel,
                onTitle = ::name,
                onOpenList = { startActivity(mainWindow(this)) },
                onOpenSettings = { startActivity(mainWindow(this).putExtra(MainActivity.EXTRA_SETTINGS, true)) },
                onClosed = ::finishAndRemoveTask,
            )
        }
    }

    /** The name the recents show above the window. */
    private fun name(title: String) {
        setTitle(title)
        setTaskDescription(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                TaskDescription.Builder().setLabel(title).build()
            } else {
                @Suppress("DEPRECATION")
                TaskDescription(title)
            },
        )
    }
}

/** The tab [pageId] of the browser of server [serverId]. */
data class BrowserTab(val serverId: String, val pageId: String)

private const val SCHEME = "termarchy-browser"

/** Tells the windows apart: the system finds a tab's task by it (documentLaunchMode intoExisting). */
val BrowserTab.uri: Uri
    get() = Uri.Builder().scheme(SCHEME).authority("browser").appendPath(serverId).appendPath(pageId).build()

/** The tab that [uri] opens, if it is one. */
fun browserTabOf(uri: Uri?): BrowserTab? {
    if (uri?.scheme != SCHEME) return null
    val path = uri.pathSegments
    return if (path.size == 2) BrowserTab(path[0], path[1]) else null
}

/** Opens [tab]'s window, or brings it to the front: one task per tab, found by its address. */
fun openBrowserTab(context: Context, tab: BrowserTab) {
    context.startActivity(Intent(context, BrowserActivity::class.java).setData(tab.uri))
}
