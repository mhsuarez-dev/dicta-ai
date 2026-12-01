package dev.dictaai

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dictaai.core.repository.DictationHistoryRepository
import dev.dictaai.core.repository.InMemoryDictationHistoryRepository
import dev.dictaai.ui.theme.DictaTheme

class MainActivity : ComponentActivity() {
    private val historyRepository: DictationHistoryRepository = InMemoryDictationHistoryRepository()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DictaTheme {
                DictaHomeScreen(entryCount = historyRepository.listAll().size)
            }
        }
    }
}

@Composable
fun DictaHomeScreen(entryCount: Int) {
    Scaffold { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "dicta-ai",
                    style = MaterialTheme.typography.headlineMedium,
                )
                Text(
                    text = "Modo activo: 100% Local (STT offline)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Historial local: $entryCount dictados",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
