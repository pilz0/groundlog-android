package org.groundlog.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun ComposeFind(vm: JournalModel) {
    val d = vm.draft
    val enabled = !vm.pending
    val provider = vm.configuration.profile(vm.settings.provider)
    val choose =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) vm.selectPhoto(uri)
        }
    var choices by remember { mutableStateOf(emptyList<String>()) }
    var catalogueError by remember { mutableStateOf(false) }
    var consent by remember { mutableStateOf(false) }
    LaunchedEffect(d.substance, d.source, vm.settings.source) {
        choices = emptyList()
        catalogueError = false
        if (
            d.substance.trim().length >= 2 &&
                d.source.isEmpty() &&
                !d.substance.equals("Unknown", true)
        ) {
            delay(300)
            try {
                choices = vm.autocomplete(d.substance.trim()).take(6)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                catalogueError = true
            }
        }
    }
    ScreenColumn {
        TextButton(onClick = vm::back, enabled = enabled) { Text("← Back") }
        Title(if (d.id == 0L) "Log a find" else "Edit find")
        Text("Posting as @${vm.settings.username}", style = MaterialTheme.typography.labelLarge)
        if (d.file.isNotEmpty())
            JournalPhoto(d.file, "Selected photograph", Modifier.fillMaxWidth().height(200.dp)) {
                vm.draftPhoto(d.file)
            }
        else if (d.existingPhoto && !d.removePhoto)
            JournalPhoto(
                vm.settings.scope to d.id,
                "Current photograph",
                Modifier.fillMaxWidth().height(200.dp),
            ) {
                vm.photo(d.id)
            }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    choose.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                enabled = enabled && !vm.readingPhoto,
            ) {
                Text(
                    if (d.file.isNotEmpty() || d.existingPhoto && !d.removePhoto) "Replace photo"
                    else "Choose photo"
                )
            }
            if (d.file.isNotEmpty() || d.existingPhoto && !d.removePhoto)
                TextButton(onClick = vm::removePhoto, enabled = enabled) { Text("Remove") }
        }
        if (vm.readingPhoto || vm.readingAI) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (d.file.isNotBlank())
            OutlinedButton(
                onClick = { consent = true },
                enabled = enabled && !vm.readingAI && !vm.readingPhoto,
            ) {
                Text("Read label with ${provider.provider.label}")
            }
        if (vm.suggestions.isNotEmpty())
            OutlinedCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Review label suggestions", style = MaterialTheme.typography.titleMedium)
                    for (s in vm.suggestions) {
                        Text(
                            "${s.field.title} · ${s.value}",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text("“${s.evidence}”", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { vm.setField(s.field, s.value) }, enabled = enabled) {
                            Text("Use ${s.field.title.lowercase()}")
                        }
                    }
                    TextButton(onClick = vm::dismissSuggestions) { Text("Dismiss suggestions") }
                }
            }
        FullField(
            "Reported substance",
            d.substance,
            { vm.setField(LabelField.Substance, it) },
            enabled,
        )
        if (choices.isNotEmpty())
            OutlinedCard {
                Column(Modifier.fillMaxWidth().padding(6.dp)) {
                    choices.forEach { name ->
                        TextButton(
                            onClick = { vm.setField(LabelField.Substance, name, true) },
                            enabled = enabled,
                        ) {
                            Text(name)
                        }
                    }
                }
            }
        if (catalogueError)
            Text(
                "Catalogue unavailable. You can still enter the printed label.",
                style = MaterialTheme.typography.bodySmall,
            )
        TextButton(onClick = { vm.setField(LabelField.Substance, "Unknown") }, enabled = enabled) {
            Text("Use Unknown")
        }
        FullField("Dose on label (optional)", d.dose, { vm.setField(LabelField.Dose, it) }, enabled)
        FullField("Brand (optional)", d.brand, { vm.setField(LabelField.Brand, it) }, enabled)
        FullField(
            "Approximate location (optional)",
            d.location,
            { vm.change(d.copy(location = clipFindText(it))) },
            enabled,
        )
        Text(
            "The entered fields and attached photo will be public.",
            style = MaterialTheme.typography.bodySmall,
        )
        Button(
            onClick = vm::publish,
            enabled = enabled && !vm.readingPhoto && d.substance.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (vm.pending) "Saving…" else if (d.id == 0L) "Publish find" else "Save changes")
        }
        TextButton(onClick = vm::requestDiscard, enabled = enabled) { Text("Discard draft") }
    }
    if (vm.leaveTarget != null)
        AlertDialog(
            onDismissRequest = vm::continueEditing,
            title = { Text("Leave this draft?") },
            text = {
                Text(
                    "Keep it on this device to finish later, or discard the draft and its local photograph."
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.finishEditor(false) }, enabled = enabled) {
                    Text("Keep draft")
                }
            },
            dismissButton = {
                Column {
                    TextButton(onClick = { vm.finishEditor(true) }, enabled = enabled) {
                        Text("Discard draft")
                    }
                    TextButton(onClick = vm::continueEditing, enabled = enabled) {
                        Text("Continue editing")
                    }
                }
            },
        )
    if (consent)
        AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("Read this label?") },
            text = {
                Text(
                    "Send the prepared photograph to ${provider.base} using your ${provider.provider.label} API key. You choose which suggestions to apply."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        consent = false
                        vm.readLabel()
                    }
                ) {
                    Text("Read label")
                }
            },
            dismissButton = { TextButton(onClick = { consent = false }) { Text("Cancel") } },
        )
}
