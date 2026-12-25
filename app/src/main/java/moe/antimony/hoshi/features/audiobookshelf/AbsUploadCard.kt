package moe.antimony.hoshi.features.audiobookshelf

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.features.sasayaki.SasayakiResourceCard
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.asString

/** Shown only for a book that is linked to an Audiobookshelf item. */
@Composable
internal fun AbsUploadCard(bookRoot: File, match: SasayakiMatchData, enabled: Boolean, model: AbsUploadViewModel = hiltViewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(model, bookRoot) { model.check(bookRoot) }
    val check = state.check ?: return
    SasayakiResourceCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(
                onClick = { model.upload(bookRoot, match) },
                enabled = enabled && check.allowed && !state.checking && !state.uploading,
                contentPadding = PaddingValues(vertical = 8.dp),
            ) { Text(stringResource(if (state.uploading) R.string.abs_uploading else R.string.abs_upload)) }
            Text(
                (state.result ?: check.message).asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }
    }
    state.confirmReplace?.let { name ->
        HoshiAlertDialog(
            onDismissRequest = { model.answerReplace(false, bookRoot, match) },
            title = { Text(stringResource(R.string.abs_upload_replace_title)) },
            text = { Text(stringResource(R.string.abs_upload_exists_format, name)) },
            confirmButton = {
                TextButton(onClick = { model.answerReplace(true, bookRoot, match) }) {
                    Text(stringResource(R.string.abs_replace), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { model.answerReplace(false, bookRoot, match) }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
