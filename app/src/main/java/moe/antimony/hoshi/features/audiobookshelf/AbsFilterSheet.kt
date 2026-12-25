package moe.antimony.hoshi.features.audiobookshelf

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsActionRow
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsNavigationRow
import moe.antimony.hoshi.ui.HoshiModalBottomSheet
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.HoshiSearchInput
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.resolve

/** First the group, then its value. Groups without values apply at once. */
@Composable
internal fun AbsFilterSheet(
    groups: List<AbsFilterGroup>,
    current: AbsFilter?,
    data: AbsFilterData?,
    error: UiText?,
    onRetry: () -> Unit,
    onSelect: (AbsFilter?) -> Unit,
    onDismiss: () -> Unit,
) {
    var group by rememberSaveable { mutableStateOf<AbsFilterGroup?>(null) }
    val check: @Composable () -> Unit = { Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary) }
    HoshiModalBottomSheet(onDismissRequest = onDismiss, fillHeight = true) {
        val opened = group
        if (opened == null) {
            Text(
                stringResource(R.string.abs_filter),
                Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            LazyColumn(Modifier.fillMaxWidth()) {
                if (current != null) {
                    item { SettingsActionRow(stringResource(R.string.abs_filter_clear)) { onSelect(null) } }
                }
                items(groups, key = { it.key }) { entry ->
                    if (entry.hasValues) {
                        SettingsNavigationRow(
                            label = stringResource(entry.label),
                            supportingText = current?.takeIf { it.group == entry }?.label,
                        ) { group = entry }
                    } else {
                        SettingsItem(
                            headlineContent = { Text(stringResource(entry.label)) },
                            onClick = { onSelect(AbsFilter(entry, null, "")) },
                            trailingContent = if (current?.group == entry) check else null,
                        )
                    }
                }
            }
            return@HoshiModalBottomSheet
        }

        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { group = null }) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back))
            }
            Text(stringResource(opened.label), style = MaterialTheme.typography.titleLarge)
        }
        val options = opened.options(data)
        if (options == null) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (error == null) {
                    HoshiPageLoading()
                } else {
                    Text(error.asString(), color = MaterialTheme.colorScheme.error)
                    TextButton(onRetry) { Text(stringResource(R.string.settings_retry)) }
                }
            }
            return@HoshiModalBottomSheet
        }
        val resources = LocalResources.current
        val focus = LocalFocusManager.current
        val query = rememberTextFieldState()
        if (options.size > SearchFrom) {
            HoshiSearchInput(
                state = query,
                placeholder = stringResource(opened.label),
                onSubmit = { focus.clearFocus() },
                onClear = { query.clearText() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        val shown = options.map { it to it.label.resolve(resources) }
            .filter { (_, label) -> label.contains(query.text.trim(), ignoreCase = true) }
        LazyColumn(Modifier.fillMaxWidth()) {
            if (shown.isEmpty()) item { Text(stringResource(R.string.abs_filter_no_values), Modifier.padding(24.dp)) }
            items(shown, key = { (option, _) -> option.value }) { (option, label) ->
                SettingsItem(
                    headlineContent = { Text(label) },
                    onClick = { onSelect(AbsFilter(opened, option.value, label)) },
                    trailingContent = if (current?.group == opened && current.value == option.value) check else null,
                )
            }
        }
    }
}

private const val SearchFrom = 12
