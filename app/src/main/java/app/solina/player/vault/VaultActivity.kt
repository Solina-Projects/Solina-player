package app.solina.player.vault

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import app.solina.player.R
import app.solina.player.ui.theme.SolinaPlayerTheme
import kotlinx.coroutines.*

@UnstableApi
class VaultActivity : ComponentActivity() {
    private var store by mutableStateOf<VaultStore?>(null)
    private var entries by mutableStateOf(emptyList<VaultItem>())
    private var playing by mutableStateOf<VaultItem?>(null)
    private var busy by mutableStateOf(false)
    private var job: Job? = null
    private var prompt: CancellationSignal? = null
    private var exportId: String? = null
    private var pending: (suspend (VaultStore) -> Unit)? = null

    private val credential = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) unlock() else pending = null
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && uri.scheme == "content") {
            pending = { vault ->
                val type = contentResolver.getType(uri).orEmpty()
                require(type.startsWith("video/") || type.startsWith("audio/"))
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }.orEmpty().ifBlank { getString(R.string.vault_media) }
                checkNotNull(contentResolver.openInputStream(uri)).use { vault.add(name, it) }
            }
            authenticate()
        }
    }

    private val target = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = exportId
        exportId = null
        if (uri != null && uri.scheme == "content" && id != null) {
            pending = { vault ->
                checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { vault.export(id, it) }
            }
            authenticate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            SolinaPlayerTheme {
                Surface(Modifier.fillMaxSize()) { Content() }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun authenticate() {
        if (prompt != null || busy) return
        val manager = getSystemService(KeyguardManager::class.java)
        if (manager?.isDeviceSecure != true) {
            pending = null
            message(R.string.vault_setup)
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val signal = CancellationSignal()
                prompt = signal
                BiometricPrompt.Builder(this)
                    .setTitle(getString(R.string.vault_title))
                    .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    .build().authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (prompt !== signal) return
                            prompt = null
                            unlock()
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (prompt !== signal) return
                            prompt = null
                            pending = null
                        }
                    })
            } else {
                credential.launch(checkNotNull(manager.createConfirmDeviceCredentialIntent(getString(R.string.vault_title), null)))
            }
        } catch (_: Exception) {
            pending = null
            prompt = null
            message(R.string.vault_error)
        }
    }

    private fun unlock() {
        if (isFinishing || isDestroyed) return
        val action = pending
        pending = null
        runTask(null, action)
    }

    private fun runTask(session: VaultStore?, action: (suspend (VaultStore) -> Unit)?) {
        if (busy) return
        busy = true
        job = lifecycleScope.launch {
            try {
                val vault = session ?: withContext(Dispatchers.IO) { VaultKeys.unlock(applicationContext) }
                entries = withContext(Dispatchers.IO) {
                    action?.invoke(vault)
                    vault.list()
                }
                store = vault
                if (action != null) message(R.string.vault_done)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message(R.string.vault_error)
            } finally {
                if (isActive) busy = false
            }
        }
    }

    private fun lock() {
        job?.cancel()
        job = null
        busy = false
        playing = null
        entries = emptyList()
        store = null
    }

    override fun onPause() {
        lock()
        super.onPause()
    }

    override fun onDestroy() {
        prompt?.cancel()
        prompt = null
        pending = null
        super.onDestroy()
    }

    private fun message(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    @Composable
    private fun Content() {
        val vault = store
        val selected = playing
        BackHandler(enabled = selected != null) { playing = null }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(stringResource(R.string.vault_title), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { lock(); finish() }) { Text(stringResource(R.string.cd_close)) }
            }
            when {
                busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                vault == null -> {
                    Text(stringResource(R.string.vault_info))
                    Button(onClick = { authenticate() }) { Text(stringResource(R.string.vault_unlock)) }
                }
                selected != null -> {
                    TextButton(onClick = { playing = null }) { Text(stringResource(R.string.vault_back)) }
                    VaultPlayback(vault, selected.id, Modifier.fillMaxWidth().weight(1f)) {
                        playing = null
                        message(R.string.vault_error)
                    }
                }
                else -> Library(vault)
            }
        }
    }

    @Composable
    private fun Library(vault: VaultStore) {
        var deleting by remember(vault) { mutableStateOf<VaultItem?>(null) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(stringResource(R.string.vault_warning), style = MaterialTheme.typography.bodySmall)
                Button(onClick = { lock(); picker.launch(arrayOf("audio/*", "video/*")) }) {
                    Text(stringResource(R.string.vault_import))
                }
            }
            items(entries, key = { it.id }) { item ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(item.title, maxLines = 2)
                        FlowRow {
                            TextButton(onClick = { playing = item }) { Text(stringResource(R.string.cd_play)) }
                            TextButton(onClick = {
                                exportId = item.id
                                lock()
                                target.launch(item.title.substringAfterLast('/').take(120))
                            }) { Text(stringResource(R.string.vault_export)) }
                            TextButton(onClick = { deleting = item }) { Text(stringResource(R.string.vault_remove)) }
                        }
                    }
                }
            }
        }
        deleting?.let { item ->
            AlertDialog(onDismissRequest = { deleting = null },
                title = { Text(stringResource(R.string.vault_confirm)) },
                text = { Text(item.title) },
                confirmButton = {
                    TextButton(onClick = {
                        deleting = null
                        runTask(vault) { it.remove(item.id) }
                    }) { Text(stringResource(R.string.vault_remove)) }
                },
                dismissButton = {
                    TextButton(onClick = { deleting = null }) { Text(stringResource(android.R.string.cancel)) }
                })
        }
    }
}
