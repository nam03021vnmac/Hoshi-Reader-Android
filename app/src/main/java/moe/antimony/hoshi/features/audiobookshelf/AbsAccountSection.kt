package moe.antimony.hoshi.features.audiobookshelf

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiRemovalDialog
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.hoshiOutlinedTextFieldColors
import moe.antimony.hoshi.ui.hoshiSingleLineTextFieldLineLimits
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

/** Sign-in form, or the signed-in account. Used by the Sync page and the signed-out browser. */
@Composable
internal fun AbsAccountSection(modifier: Modifier = Modifier, model: AbsAccountViewModel = hiltViewModel()) {
    val session by model.session.collectAsStateWithLifecycle()
    LaunchedEffect(session.signedIn) { if (session.signedIn) model.refresh() }
    when (session.state) {
        AbsSignInState.Loading -> Unit
        AbsSignInState.SignedIn -> SignedIn(session, model::signOut, modifier)
        else -> SignIn(session, model, modifier)
    }
}

@Composable
private fun SignIn(session: AbsSession, model: AbsAccountViewModel, modifier: Modifier) {
    val connecting by model.connecting.collectAsStateWithLifecycle()
    val error by model.error.collectAsStateWithLifecycle()
    val server = rememberTextFieldState(session.serverUrl.orEmpty())
    val username = rememberTextFieldState(session.username.orEmpty())
    // Not saveable: a password must not reach the saved instance state.
    val password = remember { TextFieldState() }
    LaunchedEffect(session.serverUrl, session.username) {
        session.serverUrl?.let(server::setTextAndPlaceCursorAtEnd)
        session.username?.let(username::setTextAndPlaceCursorAtEnd)
    }
    val ready = server.text.isNotBlank() && username.text.isNotBlank() && !connecting
    fun connect() {
        if (ready) model.connect(server.text.toString(), username.text.toString(), password.text.toString()) { password.clearText() }
    }
    SettingsSection(modifier, stringResource(R.string.abs_title), stringResource(R.string.abs_sign_in_description)) {
        Column(
            Modifier.settingsSegment().fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (session.state == AbsSignInState.Expired) {
                Text(stringResource(R.string.abs_error_session_expired), color = MaterialTheme.colorScheme.error)
            }
            OutlinedTextField(
                state = server,
                label = { Text(stringResource(R.string.abs_server_url)) },
                placeholder = { Text(stringResource(R.string.abs_server_url_hint)) },
                enabled = !connecting,
                lineLimits = hoshiSingleLineTextFieldLineLimits(),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
                colors = hoshiOutlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                state = username,
                label = { Text(stringResource(R.string.abs_username)) },
                enabled = !connecting,
                lineLimits = hoshiSingleLineTextFieldLineLimits(),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Next,
                ),
                colors = hoshiOutlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedSecureTextField(
                state = password,
                label = { Text(stringResource(R.string.abs_password)) },
                enabled = !connecting,
                textObfuscationMode = TextObfuscationMode.Hidden,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                onKeyboardAction = { connect() },
                colors = hoshiOutlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
            HoshiButton(onClick = ::connect, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (connecting) R.string.abs_connecting else R.string.action_connect))
            }
        }
    }
}

@Composable
private fun SignedIn(session: AbsSession, onSignOut: () -> Unit, modifier: Modifier) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val unknown = "–"
    SettingsSection(
        modifier,
        stringResource(R.string.abs_title),
        // The role is unknown until the first answer of the server.
        if (session.userType != null && !session.isAdmin) stringResource(R.string.abs_not_admin_help) else null,
    ) {
        Value(R.string.abs_server, session.serverUrl.orEmpty())
        Value(R.string.diagnostics_version_name, session.serverVersion ?: unknown)
        Value(R.string.abs_user, session.username.orEmpty())
        Value(
            R.string.abs_role,
            when (session.userType) {
                "root" -> stringResource(R.string.abs_role_root)
                "admin" -> stringResource(R.string.abs_role_admin)
                "user" -> stringResource(R.string.abs_role_user)
                "guest" -> stringResource(R.string.abs_role_guest)
                else -> session.userType ?: unknown
            },
        )
        Value(R.string.abs_book_libraries, session.bookLibraryCount?.toString() ?: unknown)
        Permission(R.string.abs_permission_download, session.canDownload)
        Permission(R.string.abs_permission_upload, session.canUpload)
        session.infoError?.let { error ->
            SettingsItem(headlineContent = { Text(error.asString(), color = MaterialTheme.colorScheme.error) })
        }
        SettingsActionRow(stringResource(R.string.action_sign_out), color = MaterialTheme.colorScheme.error) { confirm = true }
    }
    if (confirm) {
        HoshiRemovalDialog(
            title = stringResource(R.string.abs_sign_out_title),
            message = stringResource(R.string.abs_sign_out_message),
            label = stringResource(R.string.action_sign_out),
            onDismiss = { confirm = false },
            onConfirm = onSignOut,
        )
    }
}

@Composable
private fun Value(label: Int, value: String) = SettingsItem(
    headlineContent = { Text(stringResource(label)) },
    supportingContent = { Text(value, color = hoshiSurfaces.muted) },
)

@Composable
private fun Permission(label: Int, allowed: Boolean) =
    Value(label, stringResource(if (allowed) R.string.abs_allowed else R.string.abs_not_allowed))
