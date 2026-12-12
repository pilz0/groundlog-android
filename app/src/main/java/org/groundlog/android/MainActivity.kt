package org.groundlog.android

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException

class MainActivity : ComponentActivity() {
    private val model: JournalModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { Groundlog(model) }
    }

    override fun onPause() {
        model.checkpoint()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        model.checkpoint()
        super.onSaveInstanceState(outState)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Groundlog(model: JournalModel) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark ->
                dynamicDarkColorScheme(context)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
            dark -> darkColorScheme(primary = Color(0xFFA9D7AC))
            else -> lightColorScheme(primary = Color(0xFF315943), background = Color(0xFFF9F9F1))
        }
    MaterialTheme(colorScheme = scheme) {
        val host = remember { SnackbarHostState() }
        val message = model.message
        LaunchedEffect(message) {
            if (message.isNotBlank()) {
                host.showSnackbar(message)
                model.clearMessage()
            }
        }
        if (!model.ready) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@MaterialTheme
        }
        BackHandler(model.page != Page.Explore) { model.back() }
        BoxWithConstraints(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
            val wide = maxWidth >= 700.dp
            val tabs =
                listOf(
                    Page.Explore to "Explore",
                    Page.Map to "Map",
                    Page.Mine to "My finds",
                    Page.Settings to "Settings",
                )
            Scaffold(
                snackbarHost = { SnackbarHost(host) },
                bottomBar = {
                    if (!wide && model.page in tabs.map { it.first })
                        NavigationBar {
                            for ((page, label) in tabs) NavigationBarItem(
                                selected = model.page == page,
                                onClick = { model.go(page) },
                                icon = { NavGlyph(page) },
                                label = { Text(label) },
                            )
                        }
                },
                floatingActionButton = {
                    if (model.page == Page.Explore || model.page == Page.Mine) {
                        ExtendedFloatingActionButton(onClick = { model.openDraft() }) {
                            Text("＋  Log a find")
                        }
                    }
                },
            ) { inset ->
                Row(Modifier.fillMaxSize().padding(inset).consumeWindowInsets(inset).imePadding()) {
                    if (wide)
                        NavigationRail {
                            tabs.forEach { (page, label) ->
                                NavigationRailItem(
                                    selected = model.page == page,
                                    onClick = { model.go(page) },
                                    icon = { NavGlyph(page) },
                                    label = { Text(label) },
                                )
                            }
                        }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        when (model.page) {
                            Page.Explore,
                            Page.Mine -> Feed(model)
                            Page.Map -> FindsMap(model)
                            Page.Settings -> SettingsScreen(model)
                            Page.Compose -> ComposeFind(model)
                            Page.Detail -> Detail(model)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavGlyph(page: Page) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val u = size.width / 24
        val stroke = Stroke(width = 1.8f * u)
        when (page) {
            Page.Explore ->
                for (x in listOf(3, 13)) for (y in listOf(3, 13)) {
                    drawRect(ink, Offset(x * u, y * u), Size(7 * u, 7 * u), style = stroke)
                }
            Page.Map -> {
                drawCircle(ink, 3f * u, Offset(12 * u, 9 * u), style = stroke)
                drawLine(ink, Offset(12 * u, 12 * u), Offset(12 * u, 21 * u), 1.8f * u)
                drawArc(ink, 150f, 240f, false, Offset(6 * u, 3 * u), Size(12 * u, 12 * u), style = stroke)
            }
            Page.Mine -> {
                drawCircle(ink, 3.4f * u, Offset(12 * u, 7 * u), style = stroke)
                drawArc(
                    ink,
                    180f,
                    180f,
                    false,
                    Offset(4 * u, 13 * u),
                    Size(16 * u, 14 * u),
                    style = stroke,
                )
            }
            else ->
                for ((y, x) in listOf(6 to 8, 12 to 16, 18 to 10)) {
                    drawLine(ink, Offset(3 * u, y * u), Offset(21 * u, y * u), 1.8f * u)
                    drawCircle(ink, 2.4f * u, Offset(x * u, y * u))
                }
        }
    }
}

@Composable
internal fun Title(text: String) {
    Text(text, style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Serif)
}

@Composable
internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.widthIn(max = 720.dp)
            .fillMaxHeight()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

internal fun Modifier.fieldTag(label: String): Modifier =
    testTag(
        "field_" +
            label.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trimEnd('_')
    )

@Composable
internal fun FullField(
    label: String,
    value: String,
    update: (String) -> Unit,
    enabled: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = update,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth().fieldTag(label),
        singleLine = true,
        enabled = enabled,
    )
}

@Composable
internal fun JournalPhoto(
    key: Any,
    desc: String,
    modifier: Modifier,
    scale: ContentScale = ContentScale.Crop,
    fetch: suspend () -> Bitmap?,
) {
    val bitmap by
        produceState<Bitmap?>(null, key) {
            value = null
            try {
                value = fetch()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                /* Metadata remains readable if image retrieval fails. */
            }
        }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), desc, modifier, contentScale = scale)
    else
        Box(
            modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text("Photograph", style = MaterialTheme.typography.labelMedium)
        }
}

private fun date(value: String): String =
    runCatching {
            OffsetDateTime.parse(value)
                .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        }
        .getOrDefault(value.take(10))

@Composable
private fun Feed(vm: JournalModel) {
    val mine = vm.page == Page.Mine
    val scope = vm.settings.scope
    LazyVerticalGrid(
        columns = GridCells.Adaptive(155.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 100.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Groundlog",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Title(if (mine) "My finds" else "Field finds")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!mine) {
                        FilterChip(vm.photosOnly, { vm.filter(true) }, { Text("Photos") })
                        FilterChip(!vm.photosOnly, { vm.filter(false) }, { Text("All entries") })
                    }
                    TextButton(onClick = { vm.refresh() }, enabled = !vm.loading) {
                        Text("Refresh")
                    }
                }
            }
        }
        items(vm.entries, key = { it.id }) { f ->
            ElevatedCard(onClick = { vm.openFind(f) }, modifier = Modifier.fillMaxWidth()) {
                if (f.photo)
                    JournalPhoto(
                        scope to f.id,
                        "Photograph of ${f.substance}",
                        Modifier.fillMaxWidth().aspectRatio(1.35f),
                    ) {
                        vm.photo(f.id, maxDim = Photos.GRID_SIZE)
                    }
                Column(Modifier.padding(12.dp)) {
                    Text(f.substance, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                    Text("@${f.username}", style = MaterialTheme.typography.labelMedium)
                    Text(date(f.createdAt), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            when {
                vm.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                vm.settings.server.isBlank() ->
                    TextButton(onClick = { vm.go(Page.Settings) }) {
                        Text("Set your server in Settings")
                    }
                mine && !vm.configuration.hasToken(vm.settings) ->
                    TextButton(onClick = { vm.go(Page.Settings) }) {
                        Text("Connect a device token in Settings")
                    }
                vm.entries.isEmpty() ->
                    Text(
                        if (mine) "Your published observations will appear here."
                        else "No published finds to show."
                    )
                vm.more -> OutlinedButton(onClick = { vm.refresh(true) }) { Text("Load more") }
            }
        }
    }
}

@Composable
private fun Detail(vm: JournalModel) {
    val f = vm.selected ?: return
    var confirmation by remember(f.id) { mutableStateOf("") }
    ScreenColumn {
        TextButton(onClick = vm::back, enabled = !vm.pending) { Text("← Back") }
        Title(f.substance)
        Text("@${f.username} · ${date(f.createdAt)}", style = MaterialTheme.typography.labelLarge)
        if (f.photo)
            JournalPhoto(
                vm.settings.scope to f.id,
                "Photograph of ${f.substance}",
                Modifier.fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .aspectRatio(1.3f)
                    .clip(RoundedCornerShape(12.dp)),
                scale = ContentScale.Fit,
            ) {
                vm.photo(f.id)
            }
        for ((key, value) in
            listOf(
                "Reported substance" to f.substance,
                "Dose on label" to f.dose,
                "Brand" to f.brand,
                "Location" to f.location,
            )) if (value.isNotBlank()) {
            Text(
                key,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(value, style = MaterialTheme.typography.bodyLarge)
        }
        if (f.latitude != null && f.longitude != null) {
            val context = LocalContext.current
            val label = "%.5f, %.5f".format(java.util.Locale.ROOT, f.latitude, f.longitude)
            TextButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("geo:0,0?q=$label"),
                            )
                        )
                    }
                }
            ) {
                Text("Open $label in maps ↗")
            }
        }
        if (vm.configuration.hasToken(vm.settings))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.settings.username == f.username) {
                    Button(onClick = { vm.openDraft(f) }, enabled = !vm.pending) { Text("Edit") }
                    OutlinedButton(onClick = { confirmation = "Delete" }, enabled = !vm.pending) {
                        Text("Delete")
                    }
                } else {
                    OutlinedButton(onClick = { confirmation = "Report" }, enabled = !vm.pending) {
                        Text("Report")
                    }
                    OutlinedButton(
                        onClick = { confirmation = "Block author" },
                        enabled = !vm.pending,
                    ) {
                        Text("Block author")
                    }
                }
            }
    }
    if (confirmation.isNotEmpty())
        AlertDialog(
            onDismissRequest = { confirmation = "" },
            title = { Text(confirmation) },
            text = {
                Text(
                    when (confirmation) {
                        "Delete" -> "Permanently remove this find and its photograph?"
                        "Report" -> "Send this find to the server’s moderation queue?"
                        else -> "Hide posts by @${f.username} from your feed?"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.action(confirmation, f)
                        confirmation = ""
                    }
                ) {
                    Text(confirmation)
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = "" }) { Text("Cancel") } },
        )
}
