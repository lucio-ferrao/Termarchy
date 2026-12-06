package com.mrndtvndv.term.ui.settings.categories

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.mrndtvndv.term.TermApplication
import com.mrndtvndv.term.ui.settings.SettingsGroup
import com.mrndtvndv.term.ui.settings.SettingsState
import com.mrndtvndv.term.ui.settings.SwitchRow

fun LazyListScope.displaySettings(state: SettingsState) {
    item {
        SettingsGroup(
            rows = listOf { shapes ->
                SwitchRow(
                    title = "Show sessions on a tablet",
                    checked = state.settings.tabletDisplay,
                    onChange = { enabled -> state.onUpdate { it.copy(tabletDisplay = enabled) } },
                    shapes = shapes,
                    summary = "A browser on the same Wi-Fi shows the skiff sessions worked in before the one on screen",
                )
            },
        )
    }
    if (state.settings.tabletDisplay) item { DisplayAddress() }
}

/** The address of the display, as a QR code for the tablet's camera and as text. */
@Composable
private fun DisplayAddress() {
    val context = LocalContext.current
    val address = remember { (context.applicationContext as TermApplication).container.tabletDisplay.address() }
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (address == null) {
            Text("The phone has no address on a Wi-Fi network", style = MaterialTheme.typography.bodyMedium)
            return
        }
        QrCode(address, Modifier.size(240.dp))
        SelectionContainer {
            Text(
                address,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun QrCode(text: String, modifier: Modifier) {
    val matrix = remember(text) {
        QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to QR_MARGIN))
    }
    Canvas(modifier.background(Color.White)) {
        val cell = size.minDimension / matrix.width
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell, cell))
            }
        }
    }
}

/** The quiet zone around the code, in cells. */
private const val QR_MARGIN = 2
