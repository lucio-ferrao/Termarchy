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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.mrndtvndv.term.browser.CdpSession
import com.mrndtvndv.term.browser.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One line of the page as text: a heading, a run of text, an image, or something to act on, by its DOM node [node]. */
internal class TextLine(
    val role: String,
    val name: String,
    val value: String?,
    val level: Int?,
    val checked: Boolean?,
    val node: Int?,
)

/** Roles shown; the others (groups, sections, lists) only hold them. */
private val SHOWN = setOf(
    "heading", "link", "button", "textbox", "searchbox", "combobox", "checkbox", "radio", "switch", "StaticText",
    "image", "img", "tab", "menuitem", "option", "columnheader",
)

/** Roles shown as one line: their name already says what the text inside them says. */
private val WHOLE = setOf(
    "heading", "link", "button", "textbox", "searchbox", "combobox", "checkbox", "radio", "switch", "tab", "menuitem",
    "option", "columnheader",
)

/** Fields: shown even without a name. */
private val FIELDS = setOf("textbox", "searchbox", "combobox")

/** The page as text, in its order, from the browser's accessibility tree: what a screen reader (or the agent) reads. */
internal suspend fun readPageText(session: CdpSession): List<TextLine> {
    val nodes = session.call("Accessibility.getFullAXTree")["nodes"]?.jsonArray.orEmpty().map { it.jsonObject }
    val byId = nodes.associateBy { it.string("nodeId") }
    val lines = mutableListOf<TextLine>()
    fun JsonObject.inner(field: String) = this[field]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull
    fun walk(node: JsonObject) {
        val role = node.inner("role").orEmpty()
        val name = node.inner("name").orEmpty().trim()
        val ignored = node["ignored"]?.jsonPrimitive?.booleanOrNull == true
        if (!ignored && role in SHOWN && (name.isNotEmpty() || role in FIELDS)) {
            val properties = node["properties"]?.jsonArray.orEmpty().map { it.jsonObject }
                .associate { it.string("name").orEmpty() to it["value"]?.jsonObject?.get("value")?.jsonPrimitive }
            lines += TextLine(
                role = role,
                name = name,
                value = node.inner("value"),
                level = properties["level"]?.intOrNull,
                checked = properties["checked"]?.contentOrNull?.let { it == "true" },
                node = node["backendDOMNodeId"]?.jsonPrimitive?.intOrNull,
            )
            if (role in WHOLE) return
        }
        node["childIds"]?.jsonArray.orEmpty().forEach { child -> byId[child.jsonPrimitive.content]?.let(::walk) }
    }
    nodes.firstOrNull()?.let(::walk)
    return lines
}

/** Clicks the middle of DOM node [node], brought into sight first. */
private suspend fun clickNode(page: FollowedPage, session: CdpSession, node: Int) {
    val id = buildJsonObject { put("backendNodeId", node) }
    session.call("DOM.scrollIntoViewIfNeeded", id)
    val quad = session.call("DOM.getBoxModel", id)["model"]?.jsonObject?.get("content")?.jsonArray
        ?.map { it.jsonPrimitive.content.toFloat() } ?: return
    if (quad.size < 8) return
    page.click((quad[0] + quad[2] + quad[4] + quad[6]) / 4, (quad[1] + quad[3] + quad[5] + quad[7]) / 4)
}

/**
 * The page as text: headings, text, images by their description, and what can be acted on as buttons, a field shown
 * with what it holds. Read again once the page changes (a new picture of it), at most every [TEXT_REFRESH_MS]. A link,
 * button or box tapped is clicked in the page; a field tapped takes the page's focus and [onTypeInto] brings the
 * keyboard up to write in it.
 */
@Composable
internal fun PageTextView(page: FollowedPage, onTypeInto: () -> Unit, modifier: Modifier = Modifier) {
    var lines by remember { mutableStateOf<List<TextLine>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val session = page.session
    LaunchedEffect(session) {
        val connected = session ?: return@LaunchedEffect
        while (true) {
            try {
                lines = readPageText(connected)
                problem = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                problem = error.message ?: "Could not read the page"
            }
            delay(TEXT_REFRESH_MS)
            // the page changed: a new picture of it came
            snapshotFlow { page.frame }.drop(1).first()
        }
    }
    val scope = rememberCoroutineScope()
    val act = { line: TextLine, focus: Boolean ->
        val connected = page.session
        val node = line.node
        if (connected != null && node != null) {
            scope.launch {
                runCatching {
                    if (focus) {
                        connected.call("DOM.focus", buildJsonObject { put("backendNodeId", node) })
                        onTypeInto()
                    } else {
                        clickNode(page, connected, node)
                    }
                }
            }
        }
    }
    Box(modifier = modifier) {
        val shown = lines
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
                itemsIndexed(shown, key = { index, line -> "${line.node ?: "t"}:$index" }) { _, line ->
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
        "image", "img" -> Text(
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

/** The text is read again at most this often, while the page keeps changing. */
private const val TEXT_REFRESH_MS = 1_500L
