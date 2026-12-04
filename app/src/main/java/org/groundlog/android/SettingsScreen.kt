package org.groundlog.android

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation

@Composable
private fun SecretField(
    label: String,
    value: String,
    saved: Boolean,
    change: (String) -> Unit,
    enabled: Boolean,
    clear: () -> Unit,
) {
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedTextField(
            enabled = enabled,
            value = value,
            onValueChange = change,
            singleLine = true,
            label = { Text(label) },
            modifier = Modifier.fillMaxWidth().fieldTag(label),
            supportingText =
                if (saved) {
                    { Text("A key is saved for this connection.") }
                } else null,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
    }
    if (saved) TextButton(onClick = clear, enabled = enabled) { Text("Remove saved credential") }
}

@Composable
internal fun SettingsScreen(vm: JournalModel) {
    val context = LocalContext.current
    val initial = vm.settings
    var server by rememberSaveable { mutableStateOf(initial.server) }
    var source by rememberSaveable { mutableStateOf(initial.source) }
    var user by rememberSaveable { mutableStateOf(initial.username) }
    var selected by rememberSaveable { mutableStateOf(initial.provider) }
    var token by remember(server, user) { mutableStateOf("") }
    var forgetToken by rememberSaveable(server, user) { mutableStateOf(false) }
    val previous = remember(selected) { vm.configuration.profile(selected) }
    var base by rememberSaveable(selected) { mutableStateOf(previous.base) }
    var model by rememberSaveable(selected) { mutableStateOf(previous.model) }
    var key by remember(selected, base) { mutableStateOf("") }
    var forgetKey by rememberSaveable(selected, base) { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val settings = Settings(server.trim().trimEnd('/'), source.trim(), user.trim(), selected)
    val profile = Profile(selected, base.trim().trimEnd('/'), model.trim())
    val hasDeviceKey = vm.configuration.hasToken(settings)
    val hasAIKey = vm.configuration.hasKey(profile)
    fun save(after: () -> Unit) {
        vm.saveSettings(
            settings,
            profile,
            if (forgetToken && token.isBlank()) "" else token.ifBlank { null },
            if (forgetKey && key.isBlank()) "" else key.ifBlank { null },
        ) {
            token = ""
            key = ""
            forgetKey = false
            forgetToken = false
            after()
        }
    }
    ScreenColumn {
        Title("Settings")
        Text("Finds server", style = MaterialTheme.typography.titleLarge)
        FullField(
            "Finds API base URL",
            server,
            {
                vm.settingsEdited()
                server = it
            },
            enabled = !vm.pending,
        )
        FullField(
            "Anodyne base URL",
            source,
            {
                vm.settingsEdited()
                source = it
            },
            enabled = !vm.pending,
        )
        FullField(
            "Local username",
            user,
            {
                vm.settingsEdited()
                user = it
            },
            enabled = !vm.pending,
        )
        SecretField(
            "Device API token",
            token,
            hasDeviceKey && !forgetToken,
            {
                vm.settingsEdited()
                token = it.trim()
                forgetToken = false
            },
            !vm.pending,
            {
                vm.settingsEdited()
                token = ""
                forgetToken = true
            },
        )
        if (forgetToken) Text("Device token will be removed when saved.")
        TextButton(
            onClick = {
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(httpsBase(server) + "/settings"))
                    )
                } catch (_: Exception) {
                    vm.notify("Enter a valid server URL and open its account page in a browser.")
                }
            }
        ) {
            Text("Register or manage device tokens ↗")
        }
        OutlinedButton(
            onClick = { save { vm.test(false) } },
            enabled = !vm.testing && !vm.pending,
        ) {
            Text("Save and test server")
        }
        HorizontalDivider()
        Text("Photo label reader", style = MaterialTheme.typography.titleLarge)
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = !vm.pending) {
                Text("Provider · ${selected.label} ▾")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                Provider.entries.forEach { kind ->
                    DropdownMenuItem(
                        text = { Text(kind.label) },
                        onClick = {
                            vm.settingsEdited()
                            selected = kind
                            expanded = false
                        },
                    )
                }
            }
        }
        FullField(
            "Provider API base URL",
            base,
            {
                vm.settingsEdited()
                base = it
            },
            enabled = !vm.pending,
        )
        FullField(
            "Vision model ID",
            model,
            {
                vm.settingsEdited()
                model = it
            },
            enabled = !vm.pending,
        )
        SecretField(
            "Provider API key",
            key,
            hasAIKey && !forgetKey,
            {
                vm.settingsEdited()
                key = it.trim()
                forgetKey = false
            },
            !vm.pending,
            {
                vm.settingsEdited()
                key = ""
                forgetKey = true
            },
        )
        if (forgetKey) Text("Provider key will be removed when saved.")
        Text(
            "Test sends a built-in sample label to this provider and may use your API credit.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = { save { vm.test(true) } }, enabled = !vm.testing && !vm.pending) {
            Text("Save and test reader")
        }
        if (vm.testing) LinearProgressIndicator(Modifier.fillMaxWidth())
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = !vm.pending,
            onClick = { save { vm.go(Page.Explore) } },
        ) {
            Text("Save settings")
        }
    }
}
