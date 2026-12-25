package com.mrndtvndv.term.ui.desktop

import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrndtvndv.term.rdp.RdpConnection
import com.mrndtvndv.term.rdp.RdpKeys
import com.mrndtvndv.term.rdp.RdpPointer
import kotlin.math.abs
import kotlin.math.roundToInt

/** Até onde se aproxima a imagem, em vezes do tamanho em que cabe toda. */
private const val MAX_ZOOM = 16f

/** O dedo percorre isto, com dois dedos, por cada passo da roda. */
private val WHEEL_STEP_DISTANCE = 32.dp

/**
 * Onde está a imagem: [zoom] sobre o tamanho em que cabe toda na vista, com o canto superior esquerdo em [origin]
 * (píxeis da vista). Pode sair da parte visível da vista até meio dela, para que os limites do ambiente de trabalho
 * se possam ver (e aproximar) no meio do ecrã. A parte visível é a vista sem os [obscured] píxeis de baixo, que o
 * teclado do ecrã tapa.
 */
private class PictureFrame {
    var zoom by mutableFloatStateOf(1f)
    var origin by mutableStateOf(Offset.Zero)
    var view by mutableStateOf(IntSize.Zero)
    var desktop by mutableStateOf(IntSize.Zero)
    var obscured by mutableFloatStateOf(0f)
        private set

    /** A altura da vista que não está tapada. */
    private val visibleHeight: Float get() = (view.height - obscured).coerceAtLeast(0f)

    /**
     * O teclado tapa agora [bottom] píxeis: a imagem sobe (ou desce) metade do que a parte visível encolheu (ou
     * cresceu), para o que estava no meio dela continuar no meio.
     */
    fun obscure(bottom: Float) {
        if (bottom == obscured) return
        origin -= Offset(0f, (bottom - obscured) / 2)
        obscured = bottom
        clamp()
    }

    val scale: Float
        get() = if (desktop.width == 0 || desktop.height == 0 || view.width == 0) {
            1f
        } else {
            minOf(view.width / desktop.width.toFloat(), view.height / desktop.height.toFloat()) * zoom
        }

    /** O ponto do ambiente de trabalho sob [point] da vista, dentro dele. */
    fun toDesktop(point: Offset): Pair<Int, Int> {
        val at = (point - origin) / scale
        return at.x.toInt().coerceIn(0, (desktop.width - 1).coerceAtLeast(0)) to
            at.y.toInt().coerceIn(0, (desktop.height - 1).coerceAtLeast(0))
    }

    fun toView(x: Int, y: Int): Offset = origin + Offset(x * scale, y * scale)

    /** Aproxima por [factor] à volta de [center] (vista) e desloca por [pan]. */
    fun transform(center: Offset, factor: Float, pan: Offset) {
        val before = scale
        zoom = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        val ratio = scale / before
        origin = center - (center - origin) * ratio + pan
        clamp()
    }

    fun pan(by: Offset) {
        origin += by
        clamp()
    }

    /** Pede o enquadramento inicial (altura total) logo que se saibam os tamanhos da vista e do ambiente de trabalho. */
    var fitPending = true

    /**
     * Altura total: o ambiente de trabalho ocupa a altura da vista, encostado à esquerda (num telemóvel ao alto um
     * ambiente de trabalho deitado cabia todo, mas pequeno). Só quando foi pedido ([fitPending]): o teclado a aparecer
     * muda a altura da vista e não deve mudar o zoom.
     */
    fun fitHeightIfPending() {
        if (!fitPending || view.width == 0 || view.height == 0 || desktop.width == 0 || desktop.height == 0) return
        fitPending = false
        val whole = minOf(view.width / desktop.width.toFloat(), view.height / desktop.height.toFloat())
        zoom = ((view.height / desktop.height.toFloat()) / whole).coerceIn(1f, MAX_ZOOM)
        origin = Offset.Zero
        clamp()
    }

    /** Cada limite da imagem chega, no máximo, ao meio da parte visível. */
    fun clamp() {
        val width = desktop.width * scale
        val height = desktop.height * scale
        val middleX = view.width / 2f
        val middleY = visibleHeight / 2
        origin = Offset(origin.x.coerceIn(middleX - width, middleX), origin.y.coerceIn(middleY - height, middleY))
    }
}

/**
 * O ambiente de trabalho de [rdp], com o ponteiro do servidor por cima. No toque: um toque é um clique esquerdo no
 * ponto (direito com a tecla "clique direito" da barra armada, [rightClickArmed]); um toque longo é um clique direito,
 * e se o dedo depois se move arrasta com o botão esquerdo; um dedo a arrastar desloca a imagem aproximada; com dois
 * dedos, afastá-los ou juntá-los aproxima e afasta, arrastando a imagem com eles, e deslizá-los juntos é a roda. Um
 * rato (modo de computador) é um rato: move, botões e roda vão tal e qual.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
@Composable
internal fun DesktopPicture(
    rdp: RdpConnection,
    rightClickArmed: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    val image by rdp.bitmap.collectAsStateWithLifecycle()
    val frames = rdp.frames.collectAsStateWithLifecycle()
    val pointer by rdp.pointer.collectAsStateWithLifecycle()
    val pointerAt by rdp.pointerAt.collectAsStateWithLifecycle()
    val frame = remember { PictureFrame() }
    // inércia do arrastar: continua com a velocidade do dedo e trava como uma lista do Android
    val decay = rememberSplineBasedDecay<Offset>()
    val scope = rememberCoroutineScope()
    var fling by remember { mutableStateOf<Job?>(null) }
    val haptics = LocalHapticFeedback.current
    val armed by rememberUpdatedState(rightClickArmed)
    val context = LocalContext.current
    // o rato do telemóvel some por cima da imagem: o do servidor é que conta
    val noIcon = remember(context) {
        PointerIcon(android.view.PointerIcon.getSystemIcon(context, android.view.PointerIcon.TYPE_NULL))
    }
    // o teclado do ecrã tapa o fundo da vista, que ocupa a janela toda (por baixo das barras do sistema)
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current).toFloat()
    LaunchedEffect(imeBottom) { frame.obscure(imeBottom) }
    image?.let { current ->
        val size = IntSize(current.width, current.height)
        if (frame.desktop != size) {
            frame.desktop = size
            frame.fitPending = true
            frame.fitHeightIfPending()
        }
    }

    Canvas(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged {
                frame.view = it
                frame.clamp()
                frame.fitHeightIfPending()
            }
            .pointerHoverIcon(noIcon)
            .pointerInput(rdp) { mouse(rdp, frame) }
            .pointerInput(rdp) {
                val wheelStep = WHEEL_STEP_DISTANCE.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (down.type == PointerType.Mouse) return@awaitEachGesture
                    // tocar trava a imagem que ainda desliza
                    fling?.cancel()
                    fling = null
                    val velocity = VelocityTracker()
                    velocity.addPosition(down.uptimeMillis, down.position)
                    val start = down.position
                    val longPressAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                    var gesture = TouchGesture.UNDECIDED
                    var longPressed = false
                    var last = start
                    var twoStart: Pair<Offset, Float>? = null
                    var twoLast: Pair<Offset, Float>? = null
                    var wheel = Offset.Zero
                    while (true) {
                        val waitFor = longPressAt - currentEvent.changes.first().uptimeMillis
                        val event = if (gesture == TouchGesture.UNDECIDED && !longPressed && waitFor > 0) {
                            withTimeoutOrNull(waitFor) { awaitPointerEvent() }
                        } else {
                            awaitPointerEvent()
                        }
                        if (event == null) {
                            longPressed = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            continue
                        }
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            val now = centroidAndSpan(pressed)
                            if (gesture == TouchGesture.LEFT_DRAG) rdp.mouse(RdpKeys.PTR_BUTTON1, frame.toDesktop(last))
                            if (twoStart == null || gesture !in TWO_FINGER) {
                                twoStart = now
                                twoLast = now
                                gesture = TouchGesture.TWO_UNDECIDED
                            }
                            val (center, span) = now
                            val (lastCenter, lastSpan) = twoLast ?: now
                            if (gesture == TouchGesture.TWO_UNDECIDED) {
                                val (startCenter, startSpan) = twoStart
                                val slop = viewConfiguration.touchSlop
                                gesture = when {
                                    abs(span - startSpan) > slop -> TouchGesture.ZOOM
                                    (center - startCenter).getDistance() > slop -> TouchGesture.WHEEL
                                    else -> TouchGesture.TWO_UNDECIDED
                                }
                            }
                            when (gesture) {
                                TouchGesture.ZOOM -> frame.transform(
                                    center,
                                    if (lastSpan > 0f) span / lastSpan else 1f,
                                    center - lastCenter,
                                )
                                TouchGesture.WHEEL -> {
                                    wheel += center - lastCenter
                                    val at = frame.toDesktop(center)
                                    wheel = sendWheel(rdp, wheel, wheelStep, at)
                                }
                                else -> Unit
                            }
                            twoLast = now
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        val finger = pressed.first()
                        if (gesture == TouchGesture.UNDECIDED &&
                            (finger.position - start).getDistance() > viewConfiguration.touchSlop
                        ) {
                            gesture = if (longPressed) {
                                rdp.mouse(RdpKeys.PTR_MOVE, frame.toDesktop(start))
                                rdp.mouse(RdpKeys.PTR_DOWN or RdpKeys.PTR_BUTTON1, frame.toDesktop(start))
                                TouchGesture.LEFT_DRAG
                            } else {
                                TouchGesture.PAN
                            }
                        }
                        velocity.addPosition(finger.uptimeMillis, finger.position)
                        when (gesture) {
                            TouchGesture.PAN -> frame.pan(finger.position - last)
                            TouchGesture.LEFT_DRAG -> rdp.mouse(RdpKeys.PTR_MOVE, frame.toDesktop(finger.position))
                            else -> Unit
                        }
                        last = finger.position
                        finger.consume()
                    }
                    when (gesture) {
                        TouchGesture.UNDECIDED -> {
                            val right = longPressed || armed()
                            click(rdp, frame.toDesktop(start), if (right) RdpKeys.PTR_BUTTON2 else RdpKeys.PTR_BUTTON1)
                        }
                        TouchGesture.LEFT_DRAG -> rdp.mouse(RdpKeys.PTR_BUTTON1, frame.toDesktop(last))
                        TouchGesture.PAN -> {
                            val speed = velocity.calculateVelocity()
                            fling = scope.launch {
                                var previous = Offset.Zero
                                Animatable(Offset.Zero, Offset.VectorConverter)
                                    .animateDecay(Offset(speed.x, speed.y), decay) {
                                        frame.pan(value - previous)
                                        previous = value
                                    }
                            }
                        }
                        else -> Unit
                    }
                }
            },
    ) {
        val current = image ?: return@Canvas
        // lido aqui para que cada quadro novo volte a desenhar só isto
        frames.value
        val scale = frame.scale
        drawImage(
            current,
            dstOffset = IntOffset(frame.origin.x.roundToInt(), frame.origin.y.roundToInt()),
            dstSize = IntSize((current.width * scale).roundToInt(), (current.height * scale).roundToInt()),
            filterQuality = if (scale >= 1f) FilterQuality.None else FilterQuality.Low,
        )
        pointerAt?.let { (x, y) -> drawPointer(pointer, frame.toView(x, y), scale) }
    }
}

private enum class TouchGesture { UNDECIDED, PAN, LEFT_DRAG, TWO_UNDECIDED, ZOOM, WHEEL }

private val TWO_FINGER = setOf(TouchGesture.TWO_UNDECIDED, TouchGesture.ZOOM, TouchGesture.WHEEL)

private fun RdpConnection.mouse(flags: Int, at: Pair<Int, Int>) = mouse(flags, at.first, at.second)

/** Um clique do botão [button] (PTR_FLAGS_BUTTON*) em [at]: chega lá, prime e larga. */
private fun click(rdp: RdpConnection, at: Pair<Int, Int>, button: Int) {
    rdp.mouse(RdpKeys.PTR_MOVE, at)
    rdp.mouse(RdpKeys.PTR_DOWN or button, at)
    rdp.mouse(button, at)
}

/** O centro e a distância média ao centro dos dedos [pressed]. */
private fun centroidAndSpan(pressed: List<PointerInputChange>): Pair<Offset, Float> {
    val center = pressed.fold(Offset.Zero) { sum, change -> sum + change.position } / pressed.size.toFloat()
    val span = pressed.sumOf { (it.position - center).getDistance().toDouble() }.toFloat() / pressed.size
    return center to span
}

/**
 * Manda os passos da roda que [travelled] (o que os dedos andaram) já faz, com o conteúdo a seguir os dedos: descer
 * os dedos é rodar para cima. Devolve o que sobra.
 */
private fun sendWheel(rdp: RdpConnection, travelled: Offset, step: Float, at: Pair<Int, Int>): Offset {
    var left = travelled
    while (abs(left.y) >= step) {
        val up = left.y > 0f
        rdp.mouse(RdpKeys.wheelFlags(if (up) RdpKeys.WHEEL_STEP else -RdpKeys.WHEEL_STEP, false), at)
        left = left.copy(y = left.y - if (up) step else -step)
    }
    while (abs(left.x) >= step) {
        val toLeft = left.x > 0f
        rdp.mouse(RdpKeys.wheelFlags(if (toLeft) -RdpKeys.WHEEL_STEP else RdpKeys.WHEEL_STEP, true), at)
        left = left.copy(x = left.x - if (toLeft) step else -step)
    }
    return left
}

/** O rato físico: movimento, botões e roda, tal e qual. Consome os seus eventos, que o toque nunca vê. */
@Suppress("LoopWithTooManyJumpStatements")
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.mouse(rdp: RdpConnection, frame: PictureFrame) {
    var buttons = 0
    var wheel = 0f
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull() ?: continue
            if (change.type != PointerType.Mouse) continue
            val at = frame.toDesktop(change.position)
            when (event.type) {
                PointerEventType.Scroll -> {
                    // positivo é a roda virada para quem a usa: para baixo
                    wheel += change.scrollDelta.y
                    val notches = wheel.toInt()
                    if (notches != 0) {
                        wheel -= notches
                        rdp.mouse(RdpKeys.wheelFlags(-notches * RdpKeys.WHEEL_STEP, false), at)
                    }
                    val sideways = change.scrollDelta.x.toInt()
                    if (sideways != 0) rdp.mouse(RdpKeys.wheelFlags(sideways * RdpKeys.WHEEL_STEP, true), at)
                }
                PointerEventType.Press, PointerEventType.Release -> {
                    val now = mouseButtons(event)
                    for (button in MOUSE_BUTTONS) {
                        val before = buttons and button != 0
                        val after = now and button != 0
                        if (before != after) rdp.mouse(if (after) RdpKeys.PTR_DOWN or button else button, at)
                    }
                    buttons = now
                }
                PointerEventType.Move, PointerEventType.Enter -> rdp.mouse(RdpKeys.PTR_MOVE, at)
                else -> Unit
            }
            event.changes.forEach { it.consume() }
        }
    }
}

private val MOUSE_BUTTONS = intArrayOf(RdpKeys.PTR_BUTTON1, RdpKeys.PTR_BUTTON2, RdpKeys.PTR_BUTTON3)

private fun mouseButtons(event: PointerEvent): Int {
    var mask = 0
    if (event.buttons.isPrimaryPressed) mask = mask or RdpKeys.PTR_BUTTON1
    if (event.buttons.isSecondaryPressed) mask = mask or RdpKeys.PTR_BUTTON2
    if (event.buttons.isTertiaryPressed) mask = mask or RdpKeys.PTR_BUTTON3
    return mask
}

/** O ponteiro do servidor em [at] (vista), à escala da imagem; o por omissão é uma seta. */
private fun DrawScope.drawPointer(pointer: RdpPointer, at: Offset, scale: Float) {
    when (pointer) {
        RdpPointer.Hidden -> Unit
        is RdpPointer.Image ->
            drawPointerImage(pointer.image, at - Offset(pointer.hotX * scale, pointer.hotY * scale), scale)
        RdpPointer.Default -> {
            val size = DEFAULT_ARROW_PX * scale.coerceAtLeast(MIN_ARROW_SCALE)
            val arrow = Path().apply {
                moveTo(at.x, at.y)
                lineTo(at.x, at.y + size)
                lineTo(at.x + size * ARROW_NOTCH_X, at.y + size * ARROW_NOTCH_Y)
                lineTo(at.x + size * ARROW_WING, at.y + size * ARROW_WING)
                close()
            }
            drawPath(arrow, Color.White)
            drawPath(arrow, Color.Black, style = Stroke(width = 1.dp.toPx()))
        }
    }
}

private fun DrawScope.drawPointerImage(image: ImageBitmap, topLeft: Offset, scale: Float) {
    drawImage(
        image,
        dstOffset = IntOffset(topLeft.x.roundToInt(), topLeft.y.roundToInt()),
        dstSize = IntSize(
            (image.width * scale).roundToInt().coerceAtLeast(1),
            (image.height * scale).roundToInt().coerceAtLeast(1),
        ),
    )
}

private const val DEFAULT_ARROW_PX = 20f
private const val MIN_ARROW_SCALE = 0.75f
private const val ARROW_NOTCH_X = 0.3f
private const val ARROW_NOTCH_Y = 0.75f
private const val ARROW_WING = 0.7f
