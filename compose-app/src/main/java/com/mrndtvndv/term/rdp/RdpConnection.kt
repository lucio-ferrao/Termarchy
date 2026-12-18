package com.mrndtvndv.term.rdp

import android.graphics.Bitmap
import android.system.Os
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Onde e com quem ligar: o servidor RDP, a conta e a impressão digital SHA-256 do seu certificado. */
data class RdpTarget(
    val host: String,
    val port: Int,
    val user: String,
    val password: String,
    val sha256: String,
)

/** O ponteiro do servidor, desenhado por cima da imagem. */
sealed interface RdpPointer {
    data object Hidden : RdpPointer
    data object Default : RdpPointer
    class Image(val image: ImageBitmap, val hotX: Int, val hotY: Int) : RdpPointer
}

/**
 * Uma ligação RDP da libtermarchy-rdp, numa thread sua: [start] liga, [stop] desliga. A imagem é [bitmap], que o código
 * nativo vai pintando; [frames] sobe a cada mudança. A entrada (rato, teclas, texto) vai por ordem numa thread própria,
 * para nunca esperar pela rede na thread da interface.
 */
class RdpConnection(private val configDir: String) : RdpCallbacks {
    sealed interface State {
        data object Connecting : State
        data object Connected : State

        /** Acabou: [reason] é a razão, null quando foi pedido. */
        data class Ended(val reason: String?) : State
    }

    private val _state = MutableStateFlow<State>(State.Connecting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _bitmap = MutableStateFlow<ImageBitmap?>(null)

    /** O ambiente de trabalho; muda de objeto quando muda de tamanho. */
    val bitmap: StateFlow<ImageBitmap?> = _bitmap.asStateFlow()

    private val _frames = MutableStateFlow(0L)

    /** Sobe a cada quadro pintado: quem desenha [bitmap] lê-o para voltar a desenhar. */
    val frames: StateFlow<Long> = _frames.asStateFlow()

    private val _pointer = MutableStateFlow<RdpPointer>(RdpPointer.Default)
    val pointer: StateFlow<RdpPointer> = _pointer.asStateFlow()

    private val _pointerAt = MutableStateFlow<Pair<Int, Int>?>(null)

    /** Onde está o ponteiro no ambiente de trabalho, pelo último movimento enviado ou pelo servidor. */
    val pointerAt: StateFlow<Pair<Int, Int>?> = _pointerAt.asStateFlow()

    private val input: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "rdp-input") }

    /** Guarda [handle] entre [stop] e a libertação no fim da ligação. */
    private val lock = Any()

    @Volatile private var handle = 0L

    @Volatile private var stopped = false

    /** Liga a [target]; pedindo inicialmente um ambiente de trabalho de [width]×[height] (o servidor decide). */
    fun start(target: RdpTarget, width: Int, height: Int) {
        if (!RdpNative.available) {
            _state.value = State.Ended("This build has no RDP client (only arm64-v8a has)")
            return
        }
        // O FreeRDP procura a pasta de casa logo ao criar o cliente (antes de receber a pasta de configuração);
        // no Android não há HOME e a criação falha com "KNOWN_PATH_HOME is nullptr".
        if (Os.getenv("HOME").isNullOrEmpty()) Os.setenv("HOME", configDir, true)
        val created = RdpNative.nativeNew(this)
        if (created == 0L) {
            _state.value = State.Ended("Could not create the RDP client")
            return
        }
        handle = created
        Thread({
            val reason = if (stopped) {
                null
            } else {
                RdpNative.nativeRun(
                    created, target.host, target.port, target.user, target.password, target.sha256, width, height,
                    configDir,
                )
            }
            _state.value = State.Ended(reason)
            // a entrada que ainda falte vê a ligação fechada; só depois se liberta
            input.shutdown()
            input.awaitTermination(INPUT_DRAIN_SECONDS, TimeUnit.SECONDS)
            synchronized(lock) { handle = 0L }
            RdpNative.nativeFree(created)
        }, "rdp").start()
    }

    /** Desliga; o estado passa a [State.Ended] quando a ligação acabar. */
    fun stop() {
        stopped = true
        synchronized(lock) { handle.takeIf { it != 0L }?.let(RdpNative::nativeStop) }
    }

    /** Um evento de rato (PTR_FLAGS_*) no ponto ([x], [y]) do ambiente de trabalho. */
    fun mouse(flags: Int, x: Int, y: Int) {
        _pointerAt.value = x to y
        send { RdpNative.nativeMouse(it, flags, x, y) }
    }

    /** Uma tecla pelo scancode ([RdpKeys]). */
    fun key(down: Boolean, scancode: Int) = send { RdpNative.nativeKey(it, down, scancode) }

    /** Texto em Unicode, cada unidade premida e largada. */
    fun text(text: String) = send { connection ->
        text.forEach { unit ->
            RdpNative.nativeUnicode(connection, true, unit.code)
            RdpNative.nativeUnicode(connection, false, unit.code)
        }
    }

    private fun send(event: (Long) -> Unit) {
        if (_state.value != State.Connected) return
        runCatching {
            input.execute {
                val connection = handle
                if (connection != 0L) event(connection)
            }
        }
    }

    override fun onConnected() {
        _state.value = State.Connected
    }

    override fun onResize(width: Int, height: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        _bitmap.value = created.asImageBitmap()
        return created
    }

    override fun onFrame(x: Int, y: Int, width: Int, height: Int) {
        _frames.value++
    }

    override fun onPointer(pixels: IntArray?, width: Int, height: Int, hotX: Int, hotY: Int) {
        _pointer.value = if (pixels == null || width <= 0 || height <= 0) {
            RdpPointer.Hidden
        } else {
            val image = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            RdpPointer.Image(image.asImageBitmap(), hotX, hotY)
        }
    }

    override fun onPointerDefault() {
        _pointer.value = RdpPointer.Default
    }

    override fun onPointerPosition(x: Int, y: Int) {
        _pointerAt.value = x to y
    }

    private companion object {
        const val INPUT_DRAIN_SECONDS = 2L
    }
}
