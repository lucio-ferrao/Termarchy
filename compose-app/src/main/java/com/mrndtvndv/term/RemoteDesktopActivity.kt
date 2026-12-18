package com.mrndtvndv.term

import android.app.ActivityManager.TaskDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.core.view.WindowCompat
import com.mrndtvndv.term.ui.desktop.RemoteDesktopScreen

/**
 * O "Ecrã do PC" de um servidor numa janela sua, como um separador do browser tem ([BrowserActivity]): uma tarefa
 * por servidor, nos recentes com o nome do servidor. Abrir liga ([com.mrndtvndv.term.rdp.RemoteDesktops.open]); o
 * Voltar vai para a lista na janela principal e a ligação fica; fechar a janela (o botão, "Close" na lista ou tirá-la
 * dos recentes) desliga tudo e desliga o servidor RDP.
 */
class RemoteDesktopActivity : ComponentActivity() {

    private val container by lazy { (application as TermApplication).container }

    private var serverId: String? = null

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
        val id = remoteDesktopServerOf(intent.data) ?: run {
            finishAndRemoveTask()
            return
        }
        serverId = id
        WindowCompat.enableEdgeToEdge(window)
        // ícones claros na barra de estado, que fica translúcida por cima do ambiente de trabalho
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        val label = container.sessionManager.coordinator.getServer(id)?.config?.label
        name(if (label.isNullOrBlank()) TITLE else "$TITLE · $label")
        onBackPressedDispatcher.addCallback(this) { startActivity(mainWindow(this@RemoteDesktopActivity)) }
        val desktop = container.remoteDesktops.open(id)
        setContent {
            RemoteDesktopScreen(
                desktop = desktop,
                container = container,
                serverId = id,
                appViewModel = viewModel,
                onOpenList = { startActivity(mainWindow(this)) },
                onOpenSettings = { startActivity(mainWindow(this).putExtra(MainActivity.EXTRA_SETTINGS, true)) },
                onClosed = ::finishAndRemoveTask,
            )
        }
    }

    override fun onDestroy() {
        // tirada dos recentes ou fechada: desliga; recriada (rodar, mudar de ecrã): continua
        if (isFinishing && !isChangingConfigurations) serverId?.let(container.remoteDesktops::close)
        super.onDestroy()
    }

    /** O nome que os recentes mostram por cima da janela. */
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

    companion object {
        const val TITLE = "Desktop"
    }
}

private const val SCHEME = "termarchy-desktop"

/** Distingue as janelas: o sistema encontra a tarefa de um servidor por este endereço (documentLaunchMode). */
private fun remoteDesktopUri(serverId: String): Uri =
    Uri.Builder().scheme(SCHEME).authority("desktop").appendPath(serverId).build()

/** O servidor cujo ecrã [uri] abre, se é um destes endereços. */
private fun remoteDesktopServerOf(uri: Uri?): String? {
    if (uri?.scheme != SCHEME) return null
    return uri.pathSegments.singleOrNull()
}

/** Abre a janela do ecrã do servidor [serverId], ou trá-la para a frente. */
fun openRemoteDesktop(context: Context, serverId: String) {
    context.startActivity(Intent(context, RemoteDesktopActivity::class.java).setData(remoteDesktopUri(serverId)))
}
