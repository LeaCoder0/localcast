package io.github.leacoder0.localcast.tv.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import io.github.leacoder0.localcast.tv.LocalcastApp

val Context.app: LocalcastApp get() = applicationContext as LocalcastApp

val Accent = Color(0xFFFF8C3C)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LocalcastTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color.Black,
            background = Color(0xFF0E1116),
            surface = Color(0xFF1A1F27),
            onSurface = Color(0xFFE8EAED),
            surfaceVariant = Color(0xFF242B35),
            onSurfaceVariant = Color(0xFFB0B7C3),
            border = Color.White,
        ),
    ) {
        // tv-material Text defaults to black outside a Surface; make it readable everywhere.
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
    }
}

/** Centered message with an optional focused action button (Retry etc.). */
@Composable
fun MessageState(title: String, detail: String? = null, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        if (detail != null) {
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            val fr = remember { FocusRequester() }
            Button(onClick = onAction, modifier = Modifier.focusRequester(fr)) { Text(action) }
            LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
        }
    }
}
