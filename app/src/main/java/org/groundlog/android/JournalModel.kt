package org.groundlog.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.LocationManager
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import java.io.File
import java.security.MessageDigest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext

internal enum class Page {
    Explore,
    Map,
    Mine,
    Detail,
    Compose,
    Settings,
}

internal class JournalModel(private val app: Application, private val state: SavedStateHandle) :
    AndroidViewModel(app) {
    private val storage = Storage(app)
    var configuration by mutableStateOf(Storage.Configuration())
        private set

    val settings
        get() = configuration.settings

    var ready by mutableStateOf(false)
        private set

    var page by mutableStateOf(Page.Settings)
        private set

    var leaveTarget by mutableStateOf<Page?>(null)
        private set

    var dirty by mutableStateOf(false)
        private set

    private var draftVersion = 0L
    private var draftBaseline = Draft()
    private var debounce: Job? = null
    private var testJob: Job? = null
    private var detailJob: Job? = null
    private var testGeneration = 0L
    var message by mutableStateOf("")
        private set

    var photosOnly by mutableStateOf(true)
        private set

    var entries by mutableStateOf(emptyList<Find>())
        private set

    var located by mutableStateOf(emptyList<Find>())
        private set

    var more by mutableStateOf(false)
        private set

    var loading by mutableStateOf(false)
        private set

    var selected by mutableStateOf<Find?>(null)
        private set

    var draft by mutableStateOf(Draft())
        private set

    var pending by mutableStateOf(false)
        private set

    var readingPhoto by mutableStateOf(false)
        private set

    var readingAI by mutableStateOf(false)
        private set

    var suggestions by mutableStateOf(emptyList<Suggestion>())
        private set

    var testing by mutableStateOf(false)
        private set

    private var feedJob: Job? = null
    private var visionJob: Job? = null
    private var photoJob: Job? = null
    private var fetchGeneration = 0
    private var draftGeneration = 0
    private var selectionGeneration = 0
    private var returnPage = Page.Explore
    private var cacheGeneration = 0L
    private val cache =
        object :
            LruCache<String, Bitmap>(
                (Runtime.getRuntime().maxMemory() / 8).coerceIn(12L shl 20, 48L shl 20).toInt()
            ) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }

    init {
        viewModelScope.launch {
            try {
                configuration = storage.ordered { configuration() }.await()
                page = if (settings.server.isBlank()) Page.Settings else Page.Explore
                val recovery = state.get<Bundle>("editorDraft")
                val recoverScope =
                    recovery?.getString("scope")?.let { canonicalCredentialSlot("device\n$it") }
                if (
                    recovery != null &&
                        recoverScope != null &&
                        recoverScope == canonicalCredentialSlot(Storage.tokenSlot(settings))
                )
                    restoreEditor(recovery)
                state.remove<Bundle>("editorDraft")
                if (page == Page.Explore) refresh()
            } catch (e: Exception) {
                failed(e)
            } finally {
                ready = true
            }
        }
    }

    private fun cancelFeed() {
        fetchGeneration++
        feedJob?.cancel()
        loading = false
    }

    private fun cancelTest() {
        testGeneration++
        testJob?.cancel()
        testing = false
    }

    private fun transition(next: Page) {
        cancelFeed()
        detailJob?.cancel()
        selectionGeneration++
        if (page == Page.Settings) cancelTest()
        if (page == Page.Compose && next != Page.Compose) resetDraftJobs()
        page = next
        leaveTarget = null
        if (next == Page.Mine || next == Page.Explore) {
            selected = null
            refresh()
        }
        if (next == Page.Map) loadMap()
    }

    fun notify(value: String) {
        message = value
    }

    fun clearMessage() {
        message = ""
    }

    private fun failed(e: Exception) {
        if (e is CancellationException) throw e
        notify(e.localizedMessage?.take(200) ?: "The request could not be completed.")
    }

    fun go(next: Page) {
        if (pending || !ready) return
        if (page == Page.Compose && next != Page.Compose && dirty) {
            leaveTarget = next
        } else {
            if (page == Page.Compose && debounce?.isActive == true) {
                debounce?.cancel()
                queueDraft(settings, draft, draftVersion)
            }
            transition(next)
        }
    }

    private fun editorDestination() =
        if (draft.id != 0L && selected != null) Page.Detail else returnPage

    fun back() {
        when (page) {
            Page.Detail -> go(returnPage)
            Page.Compose -> go(editorDestination())
            Page.Settings,
            Page.Map,
            Page.Mine -> go(Page.Explore)
            else -> Unit
        }
    }

    fun requestDiscard() {
        if (!pending) leaveTarget = editorDestination()
    }

    fun continueEditing() {
        if (!pending) leaveTarget = null
    }

    fun finishEditor(discard: Boolean) {
        val target = leaveTarget ?: return
        if (pending) return
        val s = settings
        val snapshot = draft
        val version = ++draftVersion
        resetDraftJobs()
        debounce?.cancel()
        pending = true
        viewModelScope.launch {
            try {
                storage
                    .ordered {
                        if (discard) clearDraft(s, snapshot, version)
                        else saveDraft(s, snapshot, version)
                    }
                    .await()
                state.remove<Bundle>("editorDraft")
                dirty = false
                transition(target)
            } catch (e: Exception) {
                failed(e)
            } finally {
                pending = false
            }
        }
    }

    fun filter(photos: Boolean) {
        if (photosOnly != photos) {
            photosOnly = photos
            refresh()
        }
    }

    fun refresh(next: Boolean = false) {
        if (next && (loading || !more)) return
        feedJob?.cancel()
        val generation = ++fetchGeneration
        val s = settings
        if (s.server.isBlank() || page == Page.Mine && !configuration.hasToken(s)) {
            entries = emptyList()
            more = false
            loading = false
            return
        }
        val mine = page == Page.Mine
        val usePhotos = !mine && photosOnly
        val cursor = if (next) entries.lastOrNull()?.id else null
        if (!next) {
            entries = emptyList()
            more = false
        }
        loading = true
        feedJob =
            viewModelScope.launch {
                try {
                    val rows = Journal(s, storage).list(usePhotos, mine, cursor)
                    if (generation == fetchGeneration) {
                        entries = (if (next) entries + rows else rows).distinctBy { it.id }
                        more = rows.size == 25
                    }
                } catch (e: Exception) {
                    if (generation == fetchGeneration) failed(e)
                } finally {
                    if (generation == fetchGeneration) loading = false
                }
            }
    }

    fun loadMap() {
        feedJob?.cancel()
        val generation = ++fetchGeneration
        val s = settings
        if (s.server.isBlank()) return
        loading = true
        feedJob =
            viewModelScope.launch {
                try {
                    val rows = Journal(s, storage).located()
                    if (generation == fetchGeneration) located = rows
                } catch (e: Exception) {
                    if (generation == fetchGeneration) failed(e)
                } finally {
                    if (generation == fetchGeneration) loading = false
                }
            }
    }

    fun openFind(f: Find) {
        returnPage = page.takeIf { it == Page.Mine || it == Page.Map } ?: Page.Explore
        if (pending) return
        transition(Page.Detail)
        selected = f
        val generation = ++selectionGeneration
        val api = Journal(settings, storage)
        detailJob =
            viewModelScope.launch {
                try {
                    val current = api.detail(f.id)
                    if (
                        generation == selectionGeneration &&
                            page == Page.Detail &&
                            selected?.id == f.id
                    )
                        selected = current
                } catch (e: Exception) {
                    if (generation == selectionGeneration && page == Page.Detail) failed(e)
                }
            }
    }

    /** Drops decoded bitmaps, and the on-disk copy of [id] whose photo may have changed. */
    private fun invalidatePhotos(id: Long = 0) {
        synchronized(cache) {
            cacheGeneration++
            cache.evictAll()
            if (id != 0L) diskPhoto(settings, id).delete()
        }
    }

    private val photoDir by lazy { File(app.cacheDir, "photos") }

    private fun diskPhoto(s: Settings, id: Long): File {
        val name = MessageDigest.getInstance("SHA-256").digest("${s.scope}\n$id".toByteArray())
        return File(photoDir, name.joinToString("") { "%02x".format(it) })
    }

    // ponytail: another author's replaced photo shows until the copy is a week old; add a server
    // ETag or photo version if that staleness matters.
    private fun cachedPhoto(file: File): ByteArray? =
        file
            .takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() < PHOTO_MAX_AGE }
            ?.let { runCatching { it.readBytes() }.getOrNull() }

    private fun storePhoto(file: File, data: ByteArray) {
        runCatching {
            photoDir.mkdirs()
            val tmp = File(photoDir, file.name + ".tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(file)) tmp.delete()
            // Keep the newest photos within the budget; the OS may also clear cacheDir.
            val files = photoDir.listFiles().orEmpty().sortedByDescending { it.lastModified() }
            var total = 0L
            for (f in files) {
                total += f.length()
                if (total > PHOTO_CACHE_BYTES) f.delete()
            }
        }
    }

    suspend fun photo(id: Long, maxDim: Int = Photos.DETAIL_SIZE): Bitmap? {
        val s = settings
        val generation = synchronized(cache) { cacheGeneration }
        val key = "${s.scope}:$id:$maxDim"
        cache.get(key)?.let {
            return it
        }
        return withContext(Dispatchers.IO) {
            val file = diskPhoto(s, id)
            val disk = cachedPhoto(file)
            val data = disk ?: Journal(s, storage).image(id)
            val bitmap = safeBitmap(data, maxDim)
            synchronized(cache) {
                if (cacheGeneration == generation) {
                    if (bitmap == null) file.delete()
                    else {
                        cache.put(key, bitmap)
                        if (disk == null) storePhoto(file, data)
                    }
                }
            }
            bitmap
        }
    }

    suspend fun draftPhoto(name: String): Bitmap? =
        withContext(Dispatchers.IO) { safeBitmap(storage.loadPhoto(name), Photos.DETAIL_SIZE) }

    private fun safeBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return null
        val options = BitmapFactory.Options()
        while (
            maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize.coerceAtLeast(1) >
                maxDim
        ) options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    fun openDraft(f: Find? = null) {
        if (pending) return
        val s = settings
        if (s.server.isBlank() || s.username.isBlank() || !configuration.hasToken(s)) {
            go(Page.Settings)
            notify("Connect a server and device token to log a find.")
            return
        }
        if (f == null) returnPage = page.takeIf { it == Page.Mine } ?: Page.Explore
        pending = true
        viewModelScope.launch {
            try {
                val record = storage.ordered { draft(s, f?.id ?: 0L) }.await()
                val base = f?.let(Draft::editing) ?: Draft()
                draft = record.draft ?: base
                draftBaseline = base.copy(requestId = draft.requestId)
                dirty = draft != draftBaseline
                draftVersion = record.version
                transition(Page.Compose)
            } catch (e: Exception) {
                failed(e)
            } finally {
                pending = false
            }
        }
    }

    /**
     * Flush written on a process-lifetime serial worker plus a small framework-state checkpoint.
     */
    fun checkpoint() {
        if (page != Page.Compose || pending) return
        if (!dirty) {
            state.remove<Bundle>("editorDraft")
            if (debounce?.isActive == true) {
                debounce?.cancel()
                queueDraft(settings, draft, draftVersion)
            }
            return
        }
        debounce?.cancel()
        val d = draft
        val s = settings
        val version = draftVersion
        state["editorDraft"] =
            Bundle().apply {
                putString("scope", s.scope)
                putLong("version", version)
                putLong("id", d.id)
                putString("request", d.requestId)
                putString("substance", d.substance)
                putString("dose", d.dose)
                putString("brand", d.brand)
                putString("location", d.location)
                putString("source", d.source)
                putString("file", d.file)
                putBoolean("existing", d.existingPhoto)
                putBoolean("remove", d.removePhoto)
                d.latitude?.let { putDouble("lat", it) }
                d.longitude?.let { putDouble("lon", it) }
            }
        queueDraft(s, d, version)
    }

    override fun onCleared() {
        debounce?.cancel()
        if (page == Page.Compose && !pending && draftVersion > 0) {
            val s = settings
            val d = draft
            val v = draftVersion
            storage.ordered { saveDraft(s, d, v) }
        }
        super.onCleared()
    }

    private suspend fun restoreEditor(data: Bundle) {
        val s = settings
        val d =
            Draft(
                requestId = data.getString("request") ?: return,
                id = data.getLong("id"),
                substance = data.getString("substance").orEmpty(),
                dose = data.getString("dose").orEmpty(),
                brand = data.getString("brand").orEmpty(),
                location = data.getString("location").orEmpty(),
                source = data.getString("source").orEmpty(),
                file = data.getString("file").orEmpty(),
                existingPhoto = data.getBoolean("existing"),
                removePhoto = data.getBoolean("remove"),
                latitude = if (data.containsKey("lat")) data.getDouble("lat") else null,
                longitude = if (data.containsKey("lon")) data.getDouble("lon") else null,
            )
        val version = data.getLong("version")
        val stored =
            storage
                .ordered {
                    val current = draft(s, d.id)
                    if (version > current.version) {
                        saveDraft(s, d, version)
                        Storage.DraftRecord(d, version)
                    } else current
                }
                .await()
        draft = stored.draft ?: return
        draftVersion = stored.version
        draftBaseline = Draft(requestId = draft.requestId, id = draft.id)
        dirty = true
        returnPage = Page.Mine
        page = Page.Compose
    }

    private fun queueDraft(s: Settings, d: Draft, version: Long, retired: String = "") {
        // Enqueue before launching the waiter so edits, publication and discard have a total order.
        val write = storage.ordered { saveDraft(s, d, version, retired) }
        viewModelScope.launch {
            try {
                write.await()
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    private fun resetDraftJobs() {
        draftGeneration++
        visionJob?.cancel()
        photoJob?.cancel()
        readingAI = false
        readingPhoto = false
        suggestions = emptyList()
    }

    fun change(value: Draft, photoChanged: Boolean = false) {
        if (pending || page != Page.Compose || value == draft) return
        val old = draft
        val s = settings
        draft = value
        dirty = value != draftBaseline
        val version = ++draftVersion
        debounce?.cancel()
        if (photoChanged) queueDraft(s, value, version, old.file)
        else
            debounce =
                viewModelScope.launch {
                    delay(350)
                    queueDraft(s, value, version)
                }
    }

    fun setField(field: LabelField, text: String, catalogue: Boolean = false) {
        val clipped = clipFindText(text)
        change(
            when (field) {
                LabelField.Substance ->
                    draft.copy(substance = clipped, source = if (catalogue) settings.source else "")
                LabelField.Brand -> draft.copy(brand = clipped)
                LabelField.Dose -> draft.copy(dose = clipped)
            }
        )
        suggestions = suggestions.filter { it.field != field }
    }

    suspend fun autocomplete(text: String): List<String> =
        Journal(settings, storage).suggestions(text)

    fun selectPhoto(uri: Uri) {
        if (pending) return
        resetDraftJobs()
        val generation = draftGeneration
        readingPhoto = true
        val name = UUID.randomUUID().toString()
        photoJob =
            viewModelScope.launch {
                var adopted = false
                try {
                    withContext(Dispatchers.IO) {
                        val bytes =
                            Photos.import(getApplication<Application>().contentResolver, uri)
                        storage.savePhoto(name, bytes)
                    }
                    if (generation == draftGeneration && page == Page.Compose && !pending) {
                        change(draft.copy(file = name, removePhoto = false), photoChanged = true)
                        adopted = true
                    }
                } catch (e: Exception) {
                    if (generation == draftGeneration) failed(e)
                } finally {
                    if (!adopted)
                        withContext(NonCancellable + Dispatchers.IO) { storage.discardPhoto(name) }
                    if (generation == draftGeneration) readingPhoto = false
                }
            }
    }

    fun removePhoto() {
        if (pending) return
        resetDraftJobs()
        change(draft.copy(file = "", removePhoto = true), photoChanged = true)
    }

    fun setCoordinates(latitude: Double?, longitude: Double?) {
        change(draft.copy(latitude = latitude, longitude = longitude))
    }

    /** Typed place name to coordinates via the platform geocoder. */
    fun geocode(query: String) {
        val text = query.trim()
        if (text.isEmpty() || pending) return
        viewModelScope.launch {
            try {
                val hit =
                    withContext(Dispatchers.IO) {
                        require(Geocoder.isPresent()) { "No geocoder is available on this device." }
                        @Suppress("DEPRECATION")
                        Geocoder(getApplication()).getFromLocationName(text, 1)?.firstOrNull()
                    }
                requireNotNull(hit) { "No place found for “$text”." }
                if (page == Page.Compose) setCoordinates(hit.latitude, hit.longitude)
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    /** Call after the location permission is granted. */
    @SuppressLint("MissingPermission")
    fun useCurrentLocation() {
        val app = getApplication<Application>()
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!fine && !granted(Manifest.permission.ACCESS_COARSE_LOCATION))
            return notify("Allow location access to use your current position.")
        val manager = app.getSystemService(LocationManager::class.java)
        // GPS requires precise permission; the user may grant only approximate location.
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val provider =
            candidates.firstOrNull { it in manager.allProviders && manager.isProviderEnabled(it) }
                ?: return notify("Turn on location services to use your current position.")
        viewModelScope.launch {
            try {
                val location = suspendCancellableCoroutine { result ->
                    val signal = CancellationSignal()
                    result.invokeOnCancellation { signal.cancel() }
                    LocationManagerCompat.getCurrentLocation(
                        manager,
                        provider,
                        signal,
                        ContextCompat.getMainExecutor(app),
                    ) {
                        result.resume(it)
                    }
                }
                if (location == null) notify("Current location unavailable. Try again outside.")
                else if (page == Page.Compose) setCoordinates(location.latitude, location.longitude)
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    fun readLabel() {
        if (readingAI || readingPhoto || pending || draft.file.isBlank()) return
        val p = configuration.profile(settings.provider)
        val snapshot = draft
        val generation = draftGeneration
        readingAI = true
        suggestions = emptyList()
        visionJob =
            viewModelScope.launch {
                try {
                    val key = withContext(Dispatchers.IO) { storage.providerKey(p) }
                    val image = withContext(Dispatchers.IO) { storage.loadPhoto(snapshot.file) }
                    val result = Vision.read(p, key, image)
                    if (generation == draftGeneration && snapshot.file == draft.file) {
                        suggestions =
                            result.filter { it.field.current(snapshot) == it.field.current(draft) }
                        if (suggestions.isEmpty()) notify("No new legible label details to review.")
                    }
                } catch (e: Exception) {
                    if (generation == draftGeneration) failed(e)
                } finally {
                    if (generation == draftGeneration) readingAI = false
                }
            }
    }

    fun dismissSuggestions() {
        suggestions = emptyList()
    }

    fun publish() {
        if (pending || readingPhoto || draft.substance.isBlank()) return
        val s = settings
        val snapshot = draft
        // Persist the original request ID before posting, including across a lost response.
        debounce?.cancel()
        val version = ++draftVersion
        val write = storage.ordered { saveDraft(s, snapshot, version) }
        resetDraftJobs()
        pending = true
        viewModelScope.launch {
            try {
                write.await()
                Journal(s, storage).submit(snapshot)
                storage.ordered { clearDraft(s, snapshot, version + 1) }.await()
                state.remove<Bundle>("editorDraft")
                dirty = false
                invalidatePhotos(snapshot.id)
                draft = Draft()
                pending = false
                go(Page.Mine)
                notify("Find saved.")
            } catch (e: Exception) {
                failed(e)
            } finally {
                pending = false
            }
        }
    }

    fun action(action: String, f: Find) {
        if (pending) return
        pending = true
        viewModelScope.launch {
            try {
                val api = Journal(settings, storage)
                when (action) {
                    "Delete" -> {
                        api.delete(f.id)
                        val s = settings
                        storage
                            .ordered {
                                val record = draft(s, f.id)
                                record.draft?.let { clearDraft(s, it, record.version + 1) }
                            }
                            .await()
                    }
                    "Block author" -> api.block(f.username)
                    "Report" -> api.report(f.id)
                    else -> return@launch
                }
                pending = false
                invalidatePhotos(if (action == "Delete") f.id else 0)
                if (action != "Report") go(returnPage)
                notify(
                    when (action) {
                        "Delete" -> "Find deleted."
                        "Report" -> "Report received."
                        else -> "Author blocked."
                    }
                )
            } catch (e: Exception) {
                failed(e)
            } finally {
                pending = false
            }
        }
    }

    fun saveSettings(s: Settings, p: Profile, token: String?, apiKey: String?, after: () -> Unit) {
        if (pending || page != Page.Settings) return
        cancelTest()
        pending = true
        viewModelScope.launch {
            try {
                val verified =
                    s.copy(
                        server = httpsBase(s.server),
                        source = anodyneBase(s.source),
                        username = s.username.trim(),
                    )
                require(
                    verified.username.isBlank() ||
                        verified.username.matches(Regex("[a-z0-9_]{3,30}"))
                ) {
                    "Use your Groundlog username from the server’s account page."
                }
                require(
                    token.isNullOrBlank() ||
                        (verified.username.isNotBlank() &&
                            token.matches(Regex("[A-Za-z0-9_-]{43}")))
                ) {
                    "Enter the 43-character device token issued for this username."
                }
                val profile = p.copy(base = httpsBase(p.base), model = p.model.trim())
                require(profile.model.isNotBlank() && profile.model.length <= 140) {
                    "Enter a provider model ID."
                }
                require(
                    apiKey == null || apiKey.length <= 4096 && apiKey.all { it.code in 33..126 }
                ) {
                    "Invalid API key."
                }
                configuration =
                    storage
                        .ordered {
                            save(verified, profile, token, apiKey)
                            configuration()
                        }
                        .await()
                cancelFeed()
                invalidatePhotos()
                selectionGeneration++
                notify("Settings saved.")
                pending = false
                after()
            } catch (e: Exception) {
                failed(e)
            } finally {
                pending = false
            }
        }
    }

    fun settingsEdited() {
        if (testing) cancelTest()
    }

    fun test(provider: Boolean) {
        if (testing) return
        val s = settings
        testing = true
        val gen = ++testGeneration
        testJob =
            viewModelScope.launch {
                try {
                    if (provider) {
                        val p = configuration.profile(s.provider)
                        val key = withContext(Dispatchers.IO) { storage.providerKey(p) }
                        val sample = withContext(Dispatchers.Default) { Photos.sample() }
                        val result = Vision.read(p, key, sample)
                        require(
                            result.any { it.field == LabelField.Dose && it.value.contains("20") }
                        ) {
                            "The model did not read the sample strength."
                        }
                        notify("The provider read the sample label.")
                    } else {
                        val api = Journal(s, storage)
                        if (configuration.hasToken(s)) notify("Connected as @${api.me()}.")
                        else {
                            api.list(false, false, null)
                            notify("Public feed connected.")
                        }
                    }
                } catch (e: Exception) {
                    failed(e)
                } finally {
                    if (gen == testGeneration) testing = false
                }
            }
    }
}

private const val PHOTO_MAX_AGE = 7L * 24 * 60 * 60 * 1000
private const val PHOTO_CACHE_BYTES = 64L shl 20

internal fun clipFindText(value: String): String {
    if (value.length <= 240 || value.codePointCount(0, value.length) <= 240) return value
    return value.substring(0, value.offsetByCodePoints(0, 240))
}
