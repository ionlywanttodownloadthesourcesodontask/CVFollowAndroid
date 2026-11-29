package com.cvfollow.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.cvfollow.android.Screen

@Composable
fun HomeScreen(onOpen: (Screen) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("CV Follow Android", style = MaterialTheme.typography.headlineMedium)
        Screen.entries.filter { it != Screen.Home }.forEach { screen ->
            Card(
                onClick = { onOpen(screen) },
                enabled = screen.ready,
                modifier = Modifier.fillMaxWidth().alpha(if (screen.ready) 1f else 0.5f),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(screen.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (screen.ready) screen.description else "Coming soon · ${screen.description}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
