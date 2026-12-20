package com.nodal.app.presentation.screens.initialization

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nodal.app.presentation.theme.NodalTheme

internal data class InitializationContent(
    val title: String = "Nodal",
    val description: String = "Offline peer-to-peer messaging for nearby devices.",
    val status: String = "Development initialization — Phase 0 foundation",
)

@Composable
fun InitializationRoute() {
    InitializationScreen(content = InitializationContent())
}

@Composable
internal fun InitializationScreen(
    content: InitializationContent,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = content.title, style = MaterialTheme.typography.displaySmall)
        Text(
            text = content.description,
            modifier = Modifier.padding(top = 16.dp),
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            text = content.status,
            modifier = Modifier.padding(top = 24.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun InitializationScreenPreview() {
    NodalTheme {
        InitializationScreen(content = InitializationContent())
    }
}

