package com.mrndtvndv.term.ui.keyboard

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mrndtvndv.term.ui.workspace.herdrStatusColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Claude's asterisk after the name of a skiff session with Claude in it: a tap goes on with the conversation ([url],
 * on claude.ai) in the Claude app, or in the browser without it. While Claude works it turns, in herdr's working color.
 */
@Composable
internal fun ClaudeKey(url: String, working: Boolean) {
    val context = LocalContext.current
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button) { openInClaude(context, url) }
            .semantics { contentDescription = "Open in Claude" },
        contentAlignment = Alignment.Center,
    ) {
        ClaudeAsterisk(
            color = if (working) herdrStatusColors().working else KeyboardRowColors.keyText,
            turning = working,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** The eight rays of the asterisk of the Claude shortcuts (ic_shortcut_claude_glyph), filling [modifier]'s size. */
@Composable
private fun ClaudeAsterisk(color: Color, turning: Boolean, modifier: Modifier) {
    val angle = if (turning) {
        rememberInfiniteTransition(label = "claude")
            .animateFloat(0f, 360f, infiniteRepeatable(tween(TURN_MS, easing = LinearEasing)), label = "turn").value
    } else {
        0f
    }
    Canvas(modifier) {
        val stroke = size.minDimension * STROKE_SHARE
        val reach = size.minDimension / 2 - stroke / 2
        rotate(angle) {
            repeat(4) { ray ->
                val along = Offset(cos(ray * PI / 4).toFloat(), sin(ray * PI / 4).toFloat()) * reach
                drawLine(color, center - along, center + along, strokeWidth = stroke, cap = StrokeCap.Round)
            }
        }
    }
}

private fun openInClaude(context: Context, url: String) {
    val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
    try {
        context.startActivity(Intent(view).setPackage(CLAUDE_PACKAGE))
    } catch (_: ActivityNotFoundException) {
        context.startActivity(view)
    }
}

/** The Claude app, where a claude.ai link of a Claude Code conversation opens it. */
private const val CLAUDE_PACKAGE = "com.anthropic.claude"

/** How long the asterisk takes to turn once while Claude works. */
private const val TURN_MS = 3_000

/** The width of a ray over the asterisk's size, as in ic_shortcut_claude_glyph (7 of 44). */
private const val STROKE_SHARE = 7f / 44f
