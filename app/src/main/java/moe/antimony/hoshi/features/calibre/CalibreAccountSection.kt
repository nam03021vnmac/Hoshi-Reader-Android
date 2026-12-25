package moe.antimony.hoshi.features.calibre

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsActionRow
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.features.settings.settingsSegment
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiRemovalDialog
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.hoshiOutlinedTextFieldColors
import moe.antimony.hoshi.ui.hoshiSingleLineTextFieldLineLimits
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

/** The server form, or the connected library. Used by the Sync page and the browser without a connection. */
@Composable
internal fun CalibreAccountSection(modifier: Modifier = Modifier, model: CalibreAccountViewModel = hiltViewModel()) {
    val settings by model.settings.collectAsStateWithLifecycle()
    val state by model.state.collectAsStateWithLifecycle()
    if (!settings.loaded) return
    val connection = settings.connection
    if (connection == null) Connect(state, model, modifier) else Connected(connection, state, model, modifier)
    state.choice?.let { probe ->
        HoshiAlertDialog(
            onDismissRequest = { model.choose(null) },
            title = { Text(stringResource(R.string.calibre_library)) },
            text = {
                // The server's own default comes first.
                val libraries = probe.info.libraries.sortedByDescending { it.id == probe.info.defaultLibrary }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    libraries.forEach { library ->
                        TextButton(onClick = { model.choose(library) }, Modifier.fillMaxWidth()) {
                            Text(library.name, Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { model.choose(null) }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun Connect(state: CalibreAccountState, model: CalibreAccountViewModel, modifier: Modifier) {
    val server = rememberTextFieldState()
    val username = rememberTextFieldState()
    // Not saveable: a password must not reach the saved instance state.
    val password = remember { TextFieldState() }
    val editable = !state.connecting
    val ready = editable && server.text.isNotBlank()
    fun connect() {
        if (ready) model.connect(server.text.toString(), username.text.toString(), password.text.toString()) { password.clearText() }
    }
    SettingsSection(modifier, stringResource(R.string.calibre_title), stringResource(R.string.calibre_connect_description)) {
        Column(
            Modifier.settingsSegment().fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                state = server,
                label = { Text(stringResource(R.string.abs_server_url)) },
                placeholder = { Text(stringResource(R.string.calibre_server_url_hint)) },
                enabled = editable,
                lineLimits = hoshiSingleLineTextFieldLineLimits(),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                onKeyboardAction = { connect() },
                colors = hoshiOutlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                state = username,
                label = { Text(stringResource(R.string.calibre_username_optional)) },
                enabled = editable,
                lineLimits = hoshiSingleLineTextFieldLineLimits(),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Next,
                ),
                colors = hoshiOutlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (username.text.isNotBlank()) {
                OutlinedSecureTextField(
                    state = password,
                    label = { Text(stringResource(R.string.abs_password)) },
                    enabled = editable,
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                    onKeyboardAction = { connect() },
                    colors = hoshiOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            state.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
            HoshiButton(onClick = ::connect, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (state.connecting) R.string.abs_connecting else R.string.action_connect))
            }
        }
    }
}

@Composable
private fun Connected(
    connection: CalibreConnection,
    state: CalibreAccountState,
    model: CalibreAccountViewModel,
    modifier: Modifier,
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(connection) { model.check() }
    SettingsSection(modifier, stringResource(R.string.calibre_title)) {
        Value(R.string.abs_server, connection.serverUrl)
        Value(R.string.calibre_library, connection.library.name)
        connection.username?.let { Value(R.string.abs_user, it) }
        Value(R.string.abs_tab_library, state.bookCount?.toString() ?: "–")
        state.checkError?.let { error ->
            SettingsItem(headlineContent = { Text(error.asString(), color = MaterialTheme.colorScheme.error) })
        }
        SettingsActionRow(
            stringResource(if (state.checking) R.string.abs_connecting else R.string.calibre_check_connection),
            enabled = !state.checking,
        ) { model.check() }
        SettingsActionRow(stringResource(R.string.calibre_disconnect), color = MaterialTheme.colorScheme.error) { confirm = true }
    }
    if (confirm) {
        HoshiRemovalDialog(
            title = stringResource(R.string.calibre_disconnect_title),
            message = stringResource(R.string.abs_sign_out_message),
            label = stringResource(R.string.calibre_disconnect),
            onDismiss = { confirm = false },
            onConfirm = model::disconnect,
        )
    }
}

@Composable
private fun Value(label: Int, value: String) = SettingsItem(
    headlineContent = { Text(stringResource(label)) },
    supportingContent = { Text(value, color = hoshiSurfaces.muted) },
)
