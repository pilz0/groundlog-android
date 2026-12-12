package org.groundlog.android

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberMarkerState

private fun Find.position(): LatLng? =
    if (latitude != null && longitude != null) LatLng(latitude, longitude) else null

/** Every visible find with coordinates. A marker's info window opens the find. */
@Composable
internal fun FindsMap(vm: JournalModel) {
    val camera = rememberCameraPositionState()
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(vm.located, loaded) {
        val points = vm.located.mapNotNull { it.position() }
        if (!loaded || points.isEmpty()) return@LaunchedEffect
        camera.move(
            if (points.size == 1) CameraUpdateFactory.newLatLngZoom(points[0], 13f)
            else
                CameraUpdateFactory.newLatLngBounds(
                    LatLngBounds.builder().apply { points.forEach(::include) }.build(),
                    120,
                )
        )
    }
    Box(Modifier.fillMaxSize()) {
        GoogleMap(
            modifier = Modifier.fillMaxSize(),
            cameraPositionState = camera,
            onMapLoaded = { loaded = true },
        ) {
            for (f in vm.located) {
                val position = f.position() ?: continue
                key(f.id) {
                    Marker(
                        state = rememberMarkerState(position = position),
                        title = f.substance,
                        snippet = "@${f.username}" + if (f.location.isBlank()) "" else " · ${f.location}",
                        onInfoWindowClick = { vm.openFind(f) },
                    )
                }
            }
        }
        if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
        else if (vm.located.isEmpty())
            Surface(
                Modifier.align(Alignment.TopCenter).padding(16.dp),
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 3.dp,
            ) {
                Text("No finds with a location yet.", Modifier.padding(12.dp))
            }
    }
}

/** Full-screen picker: tap the map to place the pin. */
@Composable
internal fun LocationPickerDialog(
    initial: LatLng?,
    dismiss: () -> Unit,
    done: (LatLng) -> Unit,
) {
    var pin by remember { mutableStateOf(initial) }
    val camera = rememberCameraPositionState {
        position = CameraPosition.fromLatLngZoom(initial ?: LatLng(20.0, 0.0), if (initial == null) 2f else 15f)
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = dismiss) { Text("Cancel") }
                    Text(if (pin == null) "Tap to place the find" else "Tap to move the pin")
                    TextButton(onClick = { pin?.let(done) }, enabled = pin != null) { Text("Done") }
                }
                GoogleMap(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    cameraPositionState = camera,
                    onMapClick = { pin = it },
                ) {
                    pin?.let { key(it) { Marker(state = rememberMarkerState(position = it)) } }
                }
            }
        }
    }
}
