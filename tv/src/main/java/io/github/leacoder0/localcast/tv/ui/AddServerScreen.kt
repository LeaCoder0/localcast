package io.github.leacoder0.localcast.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.tv.data.parseHostPort
import kotlinx.serialization.Serializable

@Serializable
object AddServerRoute

@Composable
fun AddServerScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var fieldFocused by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }

    fun save() {
        val hp = parseHostPort(text)
        if (hp == null) {
            error = "Enter an address like 192.168.1.100 or 192.168.1.100:8791"
            return
        }
        ctx.app.sources.update { io.github.leacoder0.localcast.tv.data.SourceLogic.upsert(it, hp, null, System.currentTimeMillis(), manual = true) }
        onDone()
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 96.dp, vertical = 64.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text("Add a server by IP", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Use this when your router blocks discovery. Port defaults to ${LocalcastProtocol.LAPTOP_DEFAULT_PORT}.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        BasicTextField(
            value = text,
            onValueChange = { text = it; error = null },
            singleLine = true,
            textStyle = MaterialTheme.typography.titleLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(Accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
            modifier = Modifier
                .width(520.dp)
                .focusRequester(fieldFocus)
                .onFocusChanged { fieldFocused = it.isFocused }
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                .border(
                    if (fieldFocused) 3.dp else 1.dp,
                    if (fieldFocused) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    RoundedCornerShape(8.dp),
                )
                .padding(16.dp),
            decorationBox = { inner ->
                Box {
                    if (text.isEmpty()) Text("192.168.1.100:8790", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    inner()
                }
            },
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(onClick = { save() }) { Text("Save") }
            OutlinedButton(onClick = onDone) { Text("Cancel") }
        }
    }
    LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }
}
