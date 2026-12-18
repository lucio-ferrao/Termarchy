package com.mrndtvndv.term.ui.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.statusBars
import com.mrndtvndv.term.ui.workspace.rememberSessionsDrawerState
import com.mrndtvndv.term.ui.workspace.BrowserSessionsDrawer
import com.mrndtvndv.term.ui.keyboard.LocalKeyBarTitle
import com.mrndtvndv.term.ui.keyboard.KeyBarTitle
import com.mrndtvndv.term.AppViewModel
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrndtvndv.term.AppContainer
import com.mrndtvndv.term.RemoteDesktopActivity
import com.mrndtvndv.term.data.prefs.ArrowJoystickMode
import com.mrndtvndv.term.data.prefs.KeyBarLayout
import com.mrndtvndv.term.data.prefs.MacroStep
import com.mrndtvndv.term.data.prefs.withoutPhysicalKeys
import com.mrndtvndv.term.rdp.RemoteDesktop
import com.mrndtvndv.term.ui.keyboard.KeyBar
import com.mrndtvndv.term.ui.keyboard.KeyboardRowColors
import com.mrndtvndv.term.ui.keyboard.ModifierKeys
import com.mrndtvndv.term.ui.theme.TermuxGhosttyTheme
import com.mrndtvndv.term.ui.theme.resolveAppTheme
import com.mrndtvndv.term.ui.workspace.hasPhysicalKeyboard

/**
 * A janela do "Ecrã do PC": o ambiente de trabalho ([DesktopPicture]) com a barra de teclas por baixo, ou o passo em
 * que vai a ligação, ou o erro com "Retry". Sem barra de cima nem botão de fechar (fecha-se na lista das sessões, com o
 * toque longo): na barra de baixo, o nome "Ecrã do PC" abre a lista das sessões, que um deslize para a direita na barra
 * também traz, como na janela do browser; à direita, o botão que mostra ou esconde o teclado. [onClosed] fecha a
 * janela quando a ligação foi fechada noutro sítio (a lista das sessões).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteDesktopScreen(
    desktop: RemoteDesktop,
    container: AppContainer,
    serverId: String,
    appViewModel: AppViewModel,
    onOpenList: () -> Unit,
    onOpenSettings: () -> Unit,
    onClosed: () -> Unit,
) {
    val settings by container.preferences.settings.collectAsStateWithLifecycle()
    val state by desktop.state.collectAsStateWithLifecycle()
    LaunchedEffect(state) { if (state is RemoteDesktop.State.Closed) onClosed() }
    TermuxGhosttyTheme(theme = resolveAppTheme(settings.theme), amoledBlack = settings.amoledBlack) {
        Surface(modifier = Modifier.fillMaxSize()) {
            val sessions = rememberSessionsDrawerState()
            BrowserSessionsDrawer(serverId, appViewModel, container, sessions, onOpenList, onOpenSettings) {
              Box(modifier = Modifier.fillMaxSize()) {
                // o ambiente de trabalho ocupa o ecrã todo, por baixo das barras do sistema; a barra de teclas, translúcida,
                // é que se afasta da navegação e do teclado
                Column(modifier = Modifier.fillMaxSize()) {
                    var input by remember { mutableStateOf<DesktopKeyInput?>(null) }
                    val imeVisible = WindowInsets.isImeVisible
                    // um deslize para a direita na barra de baixo traz a lista das sessões
                    val barDrag = Modifier.draggable(
                        state = rememberDraggableState { sessions.dragBy(it) },
                        orientation = Orientation.Horizontal,
                        onDragStopped = { velocity -> sessions.settle(velocity) },
                    )
                    val title = KeyBarTitle(title = RemoteDesktopActivity.TITLE, onOpen = { sessions.open() })
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when (val current = state) {
                            is RemoteDesktop.State.Connected -> ConnectedDesktop(
                                current,
                                settings.keyBarLayout.let { layout ->
                                    if (LocalConfiguration.current.hasPhysicalKeyboard() && !imeVisible) {
                                        layout.withoutPhysicalKeys()
                                    } else {
                                        layout
                                    }
                                },
                                settings.arrowJoystickMode,
                                title = title,
                                barModifier = barDrag,
                                imeVisible = imeVisible,
                                onInput = { input = it },
                                onKeyboard = { input?.showKeyboard(!imeVisible) },
                            )
                            is RemoteDesktop.State.Connecting -> Progress(current.step)
                            is RemoteDesktop.State.Failed -> Failure(current.message, desktop::retry)
                            RemoteDesktop.State.Closed -> Unit
                        }
                    }
                    // a ligar ou com erro não há barra de teclas: só o nome, que abre a lista, numa barra das mesmas cores
                    if (state !is RemoteDesktop.State.Connected) {
                        Row(
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(KeyboardRowColors.background.copy(alpha = BOTTOM_BAR_ALPHA))
                                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                                .height(48.dp)
                                .then(barDrag),
                        ) {
                            Text(
                                text = title.title,
                                color = KeyboardRowColors.keyText,
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier
                                    .clickable(role = Role.Button, onClick = { sessions.open() })
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
                // a barra de estado fica por cima da imagem, translúcida, para os ícones se lerem
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsTopHeight(WindowInsets.statusBars)
                        .background(Color.Black.copy(alpha = STATUS_BAR_SCRIM)),
                )
              }
            }
        }
    }
}

/** A opacidade do véu por baixo dos ícones da barra de estado, por cima do ambiente de trabalho. */
private const val STATUS_BAR_SCRIM = 0.35f

/** A opacidade da barra de teclas por cima do ambiente de trabalho. */
private const val BOTTOM_BAR_ALPHA = 0.6f

/** O ambiente de trabalho com a barra de teclas translúcida por cima, em baixo, e a vista que recebe o teclado. */
@Composable
private fun ConnectedDesktop(
    state: RemoteDesktop.State.Connected,
    layout: KeyBarLayout,
    joystickMode: ArrowJoystickMode,
    title: KeyBarTitle,
    barModifier: Modifier,
    imeVisible: Boolean,
    onInput: (DesktopKeyInput?) -> Unit,
    onKeyboard: () -> Unit,
) {
    val rdp = state.rdp
    val modifiers = remember(rdp) { ModifierKeys() }
    val keys = remember(rdp) { DesktopKeys(rdp, modifiers) }
    Box(modifier = Modifier.fillMaxSize()) {
        DesktopPicture(
            rdp = rdp,
            rightClickArmed = {
                val armed = modifiers.readRightClick()
                modifiers.clearConsumed()
                armed
            },
            modifier = Modifier.fillMaxSize(),
        )
        // invisível: só para ter o foco do teclado (o do ecrã e o físico)
        AndroidView(
            // com o foco desde o início, um teclado físico escreve logo no ambiente de trabalho
            factory = { context ->
                DesktopKeyInput(context).also { view ->
                    onInput(view)
                    view.post { view.requestFocus() }
                }
            },
            update = { view -> view.keys = keys },
            onRelease = { onInput(null) },
            modifier = Modifier.size(1.dp),
        )
        // a barra de teclas por cima da imagem, translúcida, até ao fundo (por trás da navegação); acima do teclado
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(KeyboardRowColors.background.copy(alpha = BOTTOM_BAR_ALPHA))
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .then(barModifier),
        ) {
            // o nome no fim das teclas abre a lista das sessões, como num terminal
            CompositionLocalProvider(LocalKeyBarTitle provides title) {
                KeyBar(
                    modifiers = modifiers,
                    layout = layout,
                    onKey = { keyCode -> keys.press(keyCode) },
                    onText = keys::type,
                    onMacro = { steps -> macro(keys, steps) },
                    joystickMode = joystickMode,
                    tabsButton = null,
                    agents = null,
                    modifier = Modifier.weight(1f),
                    background = Color.Transparent,
                )
            }
            IconButton(onClick = onKeyboard) {
                Icon(
                    if (imeVisible) Icons.Default.KeyboardHide else Icons.Default.Keyboard,
                    contentDescription = if (imeVisible) "Hide the keyboard" else "Show the keyboard",
                    tint = KeyboardRowColors.keyText,
                )
            }
        }
    }
}

private fun macro(keys: DesktopKeys, steps: List<MacroStep>) {
    steps.forEach { step ->
        when (step) {
            is MacroStep.Text -> keys.type(step.text)
            is MacroStep.Key -> keys.press(step.keyCode, step.ctrl, step.alt, step.shift)
        }
    }
}

@Composable
private fun Progress(step: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Text(step, modifier = Modifier.padding(top = 16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

/** O erro, e "Retry"; fechar é o botão de cima. */
@Composable
private fun Failure(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = onRetry, modifier = Modifier.padding(top = 16.dp)) { Text("Retry") }
    }
}
