package com.mrndtvndv.term.ui.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.put
import com.mrndtvndv.term.browser.TextLine

/**
 * The page as text, as the controller reads it from the browser's accessibility tree: headings, text, images by their
 * description, and what can be acted on as buttons, a field shown with what it holds. The controller sends it again
 * once the page changes. A link, button or box tapped is clicked in the page; a field tapped takes the page's focus
 * and [onTypeInto] brings the keyboard up to write in it.
 */
@Composable
internal fun PageTextView(page: FollowedPage, onTypeInto: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(page) { page.readText() }
    val act = { line: TextLine, focus: Boolean ->
        val ref = line.ref
        if (ref != null) {
            page.act(if (focus) "ref_focus" else "ref_click") { put("ref", ref) }
            if (focus) onTypeInto()
        }
    }
    Box(modifier = modifier) {
        val shown = page.text
        val problem = page.problem
        if (shown == null || problem != null) {
            Text(
                text = problem ?: "Reading the page…",
                modifier = Modifier.align(if (shown == null) Alignment.Center else Alignment.TopCenter).padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (shown != null) {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(shown, key = { index, line -> "${line.ref ?: "t"}:$index" }) { _, line ->
                    TextLineView(line, onClick = { act(line, false) }, onField = { act(line, true) })
                }
            }
        }
    }
}

@Composable
private fun TextLineView(line: TextLine, onClick: () -> Unit, onField: () -> Unit) {
    val typography = MaterialTheme.typography
    when (line.role) {
        "heading" -> Text(
            text = line.name,
            modifier = Modifier.padding(top = 8.dp),
            style = when (line.level) {
                1 -> typography.titleLarge
                2 -> typography.titleMedium
                else -> typography.titleSmall
            },
            fontWeight = FontWeight.Bold,
        )
        "StaticText" -> Text(line.name, style = typography.bodyMedium)
        "image" -> Text(
            text = "Image: ${line.name}",
            style = typography.bodySmall,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        "columnheader" -> Text(line.name, style = typography.labelLarge, fontWeight = FontWeight.Bold)
        "link" -> TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
            Text(line.name, style = typography.bodyMedium, textDecoration = TextDecoration.Underline)
        }
        "checkbox", "radio", "switch" -> Row(verticalAlignment = Alignment.CenterVertically) {
            val checked = line.checked == true
            when (line.role) {
                "checkbox" -> Checkbox(checked = checked, onCheckedChange = { onClick() })
                "radio" -> RadioButton(selected = checked, onClick = onClick)
                else -> Switch(checked = checked, onCheckedChange = { onClick() })
            }
            Text(line.name, style = typography.bodyMedium, modifier = Modifier.padding(start = 4.dp))
        }
        "textbox", "searchbox", "combobox" -> Surface(
            onClick = onField,
            shape = MaterialTheme.shapes.extraSmall,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (line.name.isNotEmpty()) {
                    Text(line.name, style = typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(line.value.orEmpty(), style = typography.bodyMedium)
            }
        }
        else -> OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text(line.name, style = typography.bodyMedium)
        }
    }
}
