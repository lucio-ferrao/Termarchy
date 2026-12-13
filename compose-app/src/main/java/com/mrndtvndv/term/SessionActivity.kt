package com.mrndtvndv.term

import android.app.ActivityManager.TaskDescription
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mrndtvndv.term.ui.notification.NotificationDestination
import com.mrndtvndv.term.ui.notification.NotificationDestinationCodec
import com.mrndtvndv.term.ui.workspace.SessionWindowScreen

/**
 * A skiff session's own window ([SessionWindows]): its terminal alone, in a task of its own, with the session's name in
 * the recents. Back, or its name on the key bar, goes to the list in the main window, and the window stays; it closes
 * when the session ends, or when taken out of the recents.
 */
class SessionActivity : TerminalWindowActivity() {

    override val viewModel: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                AppViewModel(
                    sessionManager, sessionManager.notificationState, container.workspaceRepository,
                    main = false,
                )
            }
        }
    }

    private var session: SessionWindow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = sessionWindowOf(intent.data) ?: run {
            finishAndRemoveTask()
            return
        }
        this.session = session
        applyEdgeToEdge()
        name(session.name)
        onBackPressedDispatcher.addCallback(this) { openList() }
        setContent {
            SessionWindowScreen(
                window = session,
                appViewModel = viewModel,
                container = container,
                uploads = uploads,
                onActiveTerminalSessionChanged = ::updateFocusedTerminalSession,
                onOpenUrl = ::openUrl,
                onTitle = ::name,
                onOpenList = ::openList,
                onOpenSettings = ::openSettings,
                onOpenNotification = ::openNotification,
                onEnded = ::finishAndRemoveTask,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        session?.let(container.sessionWindows::shown)
    }

    override fun onStop() {
        session?.let(container.sessionWindows::hidden)
        super.onStop()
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

    /** The main window, as it was: its task comes to the front. */
    private fun openList() {
        startActivity(mainWindow(this))
    }

    /** The settings, in the main window. */
    private fun openSettings() {
        startActivity(mainWindow(this).putExtra(MainActivity.EXTRA_SETTINGS, true))
    }

    /** A notification tapped here is taken where the main window takes it: a session's goes to its window. */
    private fun openNotification(destination: NotificationDestination) {
        val intent = mainWindow(this)
        NotificationDestinationCodec.encode(destination).forEach { (key, value) -> intent.putExtra(key, value) }
        startActivity(intent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            // Hide the keyboard before the IME can consume the event, so that the same press goes to the list.
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(currentFocus?.windowToken, 0)
        }
        return super.dispatchKeyEvent(event)
    }
}

/** Brings the main window's task to the front, without a new main window on top of it. */
internal fun mainWindow(context: Context): Intent =
    Intent(context, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
