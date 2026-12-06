package io.github.kid141252010.fantastic.ui.settings

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.LyricPhraseDictionaryCodec
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LyricPhraseDictionaryScreen(app: FantasticApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dictionary by app.lyricPhraseDictionary.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var query by remember { mutableStateOf("") }
    var menuExpanded by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<String?>(null) }
    var clearConfirmation by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use(::readPhraseImport)
                        ?: error(context.getString(R.string.phrase_file_open_error))
                }
                val result = app.lyricPhraseDictionary.mergeImported(text)
                snackbar.showSnackbar(context.getString(R.string.phrase_import_result, result.added, result.duplicates))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val detail = if (error is IllegalArgumentException || error is CharacterCodingException)
                    context.getString(R.string.phrase_invalid_file) else error.message.orEmpty()
                snackbar.showSnackbar(context.getString(R.string.phrase_import_error, detail))
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri != null) exportPhraseFile(context, uri, dictionary.phrases, dictionary.updatedAt, json = false, scope = scope, snackbar = snackbar)
    }
    val exportJsonLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) exportPhraseFile(context, uri, dictionary.phrases, dictionary.updatedAt, json = true, scope = scope, snackbar = snackbar)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.settings_back))
                    }
                },
                title = { Text(stringResource(R.string.phrase_dictionary_title)) },
                actions = {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.phrase_menu))
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.phrase_import)) },
                            enabled = dictionary.ready,
                            onClick = { menuExpanded = false; importLauncher.launch(arrayOf("*/*")) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.phrase_export_txt)) },
                            enabled = dictionary.ready && !dictionary.loadFailed,
                            onClick = { menuExpanded = false; exportLauncher.launch("custom-phrases.txt") },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.phrase_export_json)) },
                            enabled = dictionary.ready && !dictionary.loadFailed,
                            onClick = { menuExpanded = false; exportJsonLauncher.launch("custom-phrases.json") },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.phrase_clear)) },
                            enabled = dictionary.phrases.isNotEmpty(),
                            onClick = { menuExpanded = false; clearConfirmation = true },
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (dictionary.ready) FloatingActionButton(onClick = { adding = true }) {
                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.phrase_add))
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                stringResource(R.string.phrase_count, dictionary.phrases.size),
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.phrase_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
            val visible by produceState(initialValue = emptyList<String>(), dictionary.phrases, query) {
                value = withContext(Dispatchers.Default) {
                    val search = query.trim()
                    if (search.isEmpty()) dictionary.phrases else dictionary.phrases.filter { it.contains(search, ignoreCase = true) }
                }
            }
            if (!dictionary.ready) {
                Text(stringResource(R.string.phrase_loading), Modifier.fillMaxWidth().padding(32.dp), textAlign = TextAlign.Center)
            } else if (dictionary.loadFailed) {
                Text(stringResource(R.string.phrase_load_error), Modifier.fillMaxWidth().padding(32.dp),
                    textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.error)
            } else if (visible.isEmpty()) {
                Text(
                    stringResource(if (dictionary.phrases.isEmpty()) R.string.phrase_empty else R.string.phrase_no_results),
                    Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(visible, key = { it }) { phrase ->
                        Row(
                            Modifier.fillMaxWidth().clickable { editing = phrase }.padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(phrase, Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
                            IconButton(onClick = {
                                scope.launch {
                                    try {
                                        app.lyricPhraseDictionary.delete(phrase)
                                        snackbar.showSnackbar(context.getString(R.string.phrase_deleted))
                                    } catch (error: CancellationException) {
                                        throw error
                                    } catch (error: Exception) {
                                        snackbar.showSnackbar(context.getString(R.string.phrase_save_error, error.message.orEmpty()))
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.phrase_delete, phrase))
                            }
                        }
                    }
                }
            }
        }
    }

    if (adding) PhraseEditDialog(
        title = stringResource(R.string.phrase_add),
        initial = "",
        allowBatch = true,
        onDismiss = { adding = false },
        onSave = { raw ->
            scope.launch {
                try {
                    val result = withContext(Dispatchers.Default) {
                        app.lyricPhraseDictionary.add(raw.lineSequence().toList())
                    }
                    adding = false
                    snackbar.showSnackbar(context.getString(R.string.phrase_add_result, result.added, result.duplicates))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val detail = if (error is IllegalArgumentException) context.getString(R.string.phrase_invalid_input) else error.message.orEmpty()
                    snackbar.showSnackbar(context.getString(R.string.phrase_save_error, detail))
                }
            }
        },
    )
    editing?.let { phrase ->
        PhraseEditDialog(
            title = stringResource(R.string.phrase_edit),
            initial = phrase,
            allowBatch = false,
            onDismiss = { editing = null },
            onSave = { value ->
                scope.launch {
                    try {
                        val result = app.lyricPhraseDictionary.edit(phrase, value)
                        if (result.duplicate) snackbar.showSnackbar(context.getString(R.string.phrase_duplicate))
                        else {
                            editing = null
                            snackbar.showSnackbar(context.getString(R.string.phrase_saved))
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        val detail = if (error is IllegalArgumentException) context.getString(R.string.phrase_invalid_input) else error.message.orEmpty()
                        snackbar.showSnackbar(context.getString(R.string.phrase_save_error, detail))
                    }
                }
            },
        )
    }
    if (clearConfirmation) {
        AlertDialog(
            onDismissRequest = { clearConfirmation = false },
            title = { Text(stringResource(R.string.phrase_clear)) },
            text = { Text(stringResource(R.string.phrase_clear_confirmation)) },
            confirmButton = {
                TextButton(onClick = {
                    clearConfirmation = false
                    scope.launch {
                        try {
                            app.lyricPhraseDictionary.clear()
                            snackbar.showSnackbar(context.getString(R.string.phrase_cleared))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            snackbar.showSnackbar(context.getString(R.string.phrase_save_error, error.message.orEmpty()))
                        }
                    }
                }) { Text(stringResource(R.string.phrase_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirmation = false }) { Text(stringResource(R.string.provider_cancel)) }
            },
        )
    }
}

@Composable
private fun PhraseEditDialog(
    title: String,
    initial: String,
    allowBatch: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var value by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(if (allowBatch) R.string.phrase_input_batch else R.string.phrase_input_single)) },
                    singleLine = !allowBatch,
                    minLines = if (allowBatch) 3 else 1,
                    maxLines = if (allowBatch) 8 else 1,
                )
                if (allowBatch) Text(
                    stringResource(R.string.phrase_batch_hint),
                    Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(value) }, enabled = value.isNotBlank()) {
                Text(stringResource(R.string.phrase_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.provider_cancel)) } },
    )
}

private fun exportPhraseFile(
    context: Context,
    uri: Uri,
    phrases: List<String>,
    updatedAt: Long,
    json: Boolean,
    scope: kotlinx.coroutines.CoroutineScope,
    snackbar: androidx.compose.material3.SnackbarHostState,
) {
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                val content = if (json) LyricPhraseDictionaryCodec.exportJson(phrases, updatedAt)
                    else LyricPhraseDictionaryCodec.exportText(phrases)
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    ?: error(context.getString(R.string.phrase_file_open_error))
            }
            snackbar.showSnackbar(context.getString(R.string.phrase_exported))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            snackbar.showSnackbar(context.getString(R.string.phrase_export_error, error.message.orEmpty()))
        }
    }
}

private fun readPhraseImport(input: InputStream): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        require(total <= MAX_PHRASE_IMPORT_BYTES)
        output.write(buffer, 0, count)
    }
    return InputStreamReader(ByteArrayInputStream(output.toByteArray()), Charsets.UTF_8.newDecoder()).use { it.readText() }
}

private const val MAX_PHRASE_IMPORT_BYTES = 16 * 1024 * 1024
