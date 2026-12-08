package com.mrndtvndv.term

import android.content.res.Configuration
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.mrndtvndv.term.clipboard.FileUploadService
import com.mrndtvndv.term.clipboard.UploadController
import com.mrndtvndv.term.clipboard.UploadTarget
import com.mrndtvndv.term.server.AppSessionManager
import com.mrndtvndv.term.server.SessionHost
import com.mrndtvndv.term.ui.notification.NotificationDestination
import com.termux.shared.interact.ShareUtils
import com.termux.terminal.TerminalSession

/**
 * A window showing terminals: the main one ([MainActivity]) or a skiff session's own ([SessionActivity]). The one
 * last resumed is the sessions' host: it copies and pastes for them and shows their notifications.
 */
abstract class TerminalWindowActivity : ComponentActivity(), SessionHost {

    protected val container by lazy { (application as TermApplication).container }
    protected val sessionManager: AppSessionManager get() = container.sessionManager

    protected abstract val viewModel: AppViewModel

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uploads.onFilePicked(uri) }
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uploads.onFilePicked(uri) }

    protected val uploads: UploadController by lazy {
        UploadController(
            context = this,
            scope = lifecycleScope,
            fileUploadService = FileUploadService(applicationContext),
            resolveTarget = ::resolveUploadTarget,
            pickMedia = {
                imagePickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                )
            },
            pickFile = { filePickerLauncher.launch(arrayOf("*/*")) },
            showToast = { message -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show() },
        )
    }

    private var windowHasFocus = false
    private var focusedTerminalSession: TerminalSession? = null

    override fun onFrameAvailable(session: TerminalSession) {
        // Backend now observes TerminalSession.FrameCallback directly; no host routing required.
    }

    override fun copyToClipboard(text: String) {
        ShareUtils.copyTextToClipboard(this, text)
    }

    override fun handlePaste(session: TerminalSession?) = uploads.handlePaste(session)

    override fun isAtLeast(state: Lifecycle.State): Boolean =
        lifecycle.currentState.isAtLeast(state)

    override fun showInAppNotification(title: String?, body: String?, destination: NotificationDestination?) {
        viewModel.notificationState.post(title, body, destination)
    }

    private fun resolveUploadTarget(session: TerminalSession?): UploadTarget {
        val target = session ?: focusedTerminalSession
        val serverId = target?.let(sessionManager::serverIdForSession)
        val server = serverId?.let(sessionManager.coordinator::getServer)
        val config = server?.config ?: serverId?.let(sessionManager.serverRepository::get)
        return UploadTarget(target, server, config)
    }

    /** Edge-to-edge with system bar icons matched to the configuration night mode. */
    protected fun applyEdgeToEdge() {
        WindowCompat.enableEdgeToEdge(window)
        val darkConfiguration =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkConfiguration
            isAppearanceLightNavigationBars = !darkConfiguration
        }
    }

    override fun onResume() {
        super.onResume()
        sessionManager.setHost(this)
    }

    override fun onDestroy() {
        updateFocusedTerminalSession(null)
        sessionManager.clearHost(this)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowHasFocus = hasFocus
        focusedTerminalSession?.sendTerminalFocus(hasFocus)
    }

    protected fun updateFocusedTerminalSession(session: TerminalSession?) {
        if (focusedTerminalSession === session) return

        focusedTerminalSession?.sendTerminalFocus(false)
        focusedTerminalSession = session
        session?.sendTerminalFocus(windowHasFocus)
    }

    protected fun openUrl(url: String) = ShareUtils.openUrl(this, url)
}
