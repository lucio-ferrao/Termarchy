package com.mrndtvndv.term

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mrndtvndv.term.navigation.AppRoute
import com.mrndtvndv.term.server.SavedServersLoad
import com.mrndtvndv.term.server.matchServer
import com.mrndtvndv.term.ui.TermApp
import com.mrndtvndv.term.ui.notification.NotificationDestinationCodec

class MainActivity : TerminalWindowActivity() {

    override val viewModel: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                AppViewModel(
                    sessionManager, sessionManager.notificationState, container.workspaceRepository,
                    localTerminalEnabled = { container.preferences.settings.value.localTerminal },
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logRetentionLifecycle("created restored=${savedInstanceState != null}")
        applyEdgeToEdge()
        sessionManager.setHost(this)
        requestMissingPermissions()

        setContent {
            TermApp(
                appViewModel = viewModel,
                container = container,
                uploads = uploads,
                onActiveTerminalSessionChanged = ::updateFocusedTerminalSession,
                onOpenUrl = ::openUrl,
            )
        }

        handleNotificationTap(intent)
        handleConnect(intent)
        handleSettings(intent)
    }

    override fun onDestroy() {
        logRetentionLifecycle("destroyed changingConfiguration=$isChangingConfigurations finishing=$isFinishing")
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        logRetentionLifecycle("started")
    }

    override fun onStop() {
        logRetentionLifecycle("stopped")
        super.onStop()
        // ON_STOP listeners publish the latest browser scroll before the repository's app-scoped write runs.
        container.workspaceRepository.flush()
    }

    private fun logRetentionLifecycle(event: String) {
        Log.i("SftpRetention", "activity=${System.identityHashCode(this)} $event")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationTap(intent)
        handleConnect(intent)
        handleSettings(intent)
    }

    private fun requestMissingPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) requestIfDenied(POST_NOTIFICATIONS, 101)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) requestIfDenied(WRITE_EXTERNAL_STORAGE, 102)
    }

    private fun requestIfDenied(permission: String, requestCode: Int) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), requestCode)
        }
    }

    private fun handleNotificationTap(intent: Intent?) {
        intent ?: return
        val destination = NotificationDestinationCodec.decode(intent::getStringExtra)
        // Consumed once, so a recreated activity does not replay the tap.
        NotificationDestinationCodec.KEYS.forEach(intent::removeExtra)
        destination?.let(viewModel::openNotification)
    }

    /**
     * "ssh olivais" from Keyarchy, or a port forward waiting for its server: connects to the saved server by id, or by
     * name or host ([matchServer]), and opens it. Connecting to a saved server is harmless, so any app may ask.
     */
    private fun handleConnect(intent: Intent?) {
        if (intent?.action != ACTION_CONNECT) return
        val id = intent.getStringExtra(EXTRA_SERVER_ID)
        val name = intent.getStringExtra(EXTRA_SERVER)
        // Consumed once, so a recreated activity does not connect again.
        intent.action = null
        intent.removeExtra(EXTRA_SERVER_ID)
        intent.removeExtra(EXTRA_SERVER)
        val serverId = id ?: name?.let { query ->
            val saved = (sessionManager.serverRepository.load() as? SavedServersLoad.Loaded)?.servers.orEmpty()
            matchServer(query, saved)?.id
                ?: run {
                    Toast.makeText(this, "No saved server matches \"$query\"", Toast.LENGTH_SHORT).show()
                    null
                }
        }
        serverId?.let(viewModel::connect)
    }

    /** The settings, asked for from a session's window ([EXTRA_SETTINGS]). */
    private fun handleSettings(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_SETTINGS, false) != true) return
        // Consumed once, so a recreated activity does not open them again.
        intent.removeExtra(EXTRA_SETTINGS)
        viewModel.navigator.navigate(AppRoute.Settings)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            // Only intercept when on a terminal screen: a workspace or a Herdr session
            val topRoute = viewModel.navigator.backStack.lastOrNull()
            if (topRoute is AppRoute.Workspace || topRoute is AppRoute.HerdrSession) {
                // Hide keyboard BEFORE the IME can consume the event via onKeyPreIme.
                // This way the back event propagates through to OnBackPressedDispatcher
                // and navigator.goBack() fires on the SAME press.
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(currentFocus?.windowToken, 0)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        /** Connect to a saved server and open it: [EXTRA_SERVER_ID], or [EXTRA_SERVER] with its name or host. */
        const val ACTION_CONNECT = "com.mrndtvndv.term.action.CONNECT"
        const val EXTRA_SERVER_ID = "com.mrndtvndv.term.extra.SERVER_ID"
        const val EXTRA_SERVER = "com.mrndtvndv.term.extra.SERVER"

        /** Opens the settings. */
        const val EXTRA_SETTINGS = "com.mrndtvndv.term.extra.SETTINGS"
    }
}
