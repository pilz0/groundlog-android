package org.groundlog.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.json.JSONObject

/**
 * Ciphertext is authenticated against its account/provider slot to prevent accidental reassignment.
 */
internal class Storage(context: Context) {
    private val prefs by lazy { context.getSharedPreferences("journal", Context.MODE_PRIVATE) }
    private val directory by lazy { File(context.noBackupFilesDir, "draft-photos") }
    private val secretKey by lazy { loadKey() }

    // Submissions are ordered before dispatch. A lifecycle flush survives ViewModel cancellation.
    fun <T> ordered(operation: Storage.() -> T): Deferred<T> {
        val result = CompletableDeferred<T>()
        writer.execute {
            try {
                result.complete(operation())
            } catch (e: Exception) {
                result.completeExceptionally(e)
            }
        }
        return result
    }

    companion object {
        private val writer =
            Executors.newSingleThreadExecutor { task -> Thread(task, "Groundlog storage") }

        fun tokenSlot(s: Settings) = "device\n${s.scope}"

        fun providerSlot(p: Profile) = "ai\n${p.provider.name}\n${p.base}"
    }

    data class Configuration(
        val settings: Settings = Settings(),
        val profiles: Map<Provider, Profile> = emptyMap(),
        val credentialSlots: Set<String> = emptySet(),
    ) {
        fun profile(kind: Provider) =
            profiles[kind] ?: Profile(kind, kind.defaultBase, kind.defaultModel)

        fun hasToken(s: Settings) = canonicalCredentialSlot(tokenSlot(s)) in credentialSlots

        fun hasKey(p: Profile) = canonicalCredentialSlot(providerSlot(p)) in credentialSlots
    }

    fun configuration() =
        Configuration(
            settings(),
            Provider.entries.associateWith(::profile),
            prefs.all.keys.mapNotNullTo(mutableSetOf(), ::canonicalCredentialSlot),
        )

    data class DraftRecord(val draft: Draft?, val version: Long)

    private val alias = "groundlog.device.v1"

    fun settings() =
        Settings(
            prefs.getString("server", "")!!,
            prefs.getString("source", "https://anodyne.wiki")!!,
            prefs.getString("username", "")!!,
            runCatching { Provider.valueOf(prefs.getString("provider", "")!!) }
                .getOrDefault(Provider.Gemini),
        )

    fun profile(provider: Provider) =
        Profile(
            provider,
            prefs.getString("base.${provider.name}", provider.defaultBase)!!,
            prefs.getString("model.${provider.name}", provider.defaultModel)!!,
        )

    fun token(s: Settings): String = readSecret(tokenSlot(s))

    fun providerKey(p: Profile): String = readSecret(providerSlot(p))

    fun save(s: Settings, p: Profile, token: String?, apiKey: String?) {
        val edit =
            prefs
                .edit()
                .putString("server", s.server)
                .putString("source", s.source)
                .putString("username", s.username)
                .putString("provider", p.provider.name)
                .putString("base.${p.provider.name}", p.base)
                .putString("model.${p.provider.name}", p.model)
        val names = prefs.all.keys
        // Initially drafts were hashed from the literal URL. Retain the old spelling even
        // when this very edit clears its credential, so a later lookup can locate the draft.
        val account = tokenSlot(s)
        val canon = canonicalCredentialSlot(account)
        val historical =
            (names + tokenSlot(settings()))
                .filter { canon != null && canonicalCredentialSlot(it) == canon }
                .map { it.split('\n')[1] }
                .filter { it != s.server }
        if (historical.isNotEmpty()) {
            val aliasKey = "aliases." + digest(s.scope)
            edit.putStringSet(
                aliasKey,
                prefs.getStringSet(aliasKey, emptySet()).orEmpty() + historical,
            )
        }
        for ((slot, newValue) in listOf(tokenSlot(s) to token, providerSlot(p) to apiKey)) {
            val same = canonicalCredentialSlot(slot)
            val aliases = names.filter { same != null && canonicalCredentialSlot(it) == same }
            // AAD binds ciphertext to its original literal slot. Re-encrypt for the canonical
            // spelling.
            val value =
                newValue
                    ?: if (!prefs.contains(slot)) {
                        aliases.sorted().firstOrNull()?.let(::readExactSecret)
                    } else null
            if (value != null) {
                aliases.forEach(edit::remove)
                if (value.isNotBlank()) edit.putString(slot, encrypt(slot, value))
                else edit.remove(slot)
            }
        }
        check(edit.commit()) { "Could not save the connection settings." }
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    private fun loadKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(slot: String, value: String): String {
        val cipher =
            cipher().apply {
                init(Cipher.ENCRYPT_MODE, secretKey)
                updateAAD(slot.toByteArray())
            }
        return Base64.encodeToString(
            cipher.iv + cipher.doFinal(value.toByteArray()),
            Base64.NO_WRAP,
        )
    }

    private fun readSecret(slot: String): String {
        if (prefs.contains(slot)) return readExactSecret(slot)
        val canonical = canonicalCredentialSlot(slot) ?: return ""
        val source =
            prefs.all.keys.firstOrNull { canonicalCredentialSlot(it) == canonical } ?: return ""
        return readExactSecret(source)
    }

    private fun readExactSecret(slot: String): String {
        val encoded = prefs.getString(slot, null) ?: return ""
        return try {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher =
                cipher().apply {
                    init(
                        Cipher.DECRYPT_MODE,
                        secretKey,
                        GCMParameterSpec(128, data.copyOfRange(0, 12)),
                    )
                    updateAAD(slot.toByteArray())
                }
            String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
        } catch (_: Exception) {
            throw IllegalStateException(
                "Unlock the device or enter this credential again in Settings."
            )
        }
    }

    private fun digest(raw: String): String =
        Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()),
            Base64.NO_WRAP,
        )

    private fun draftSlot(s: Settings, id: Long): String =
        "draft." + digest(httpsBase(s.server) + "\n" + s.username) + ".$id"

    fun draft(s: Settings, id: Long): DraftRecord {
        val slot = draftSlot(s, id)
        if (!prefs.contains(slot) && !prefs.contains("$slot.rev")) {
            val canonicalServer = httpsBase(s.server)
            val canonicalScope = canonicalServer + "\n" + s.username
            val known =
                prefs.getStringSet("aliases." + digest(canonicalScope), emptySet()).orEmpty()
            val account = canonicalCredentialSlot(tokenSlot(s))
            val fromTokens =
                prefs.all.keys
                    .filter { account != null && canonicalCredentialSlot(it) == account }
                    .map { it.split('\n')[1] }
            val candidates =
                (known + s.server + fromTokens).filter { raw ->
                    raw != canonicalServer &&
                        runCatching { httpsBase(raw) == canonicalServer }.getOrDefault(false)
                }
            for (raw in candidates.sorted()) {
                val legacy = "draft." + digest(raw + "\n" + s.username) + ".$id"
                val old = prefs.getString(legacy, null) ?: continue
                check(
                    prefs
                        .edit()
                        .putString(slot, old)
                        .putLong("$slot.rev", prefs.getLong("$legacy.rev", 0))
                        .remove(legacy)
                        .remove("$legacy.rev")
                        .commit()
                ) {
                    "Could not migrate the draft."
                }
                break
            }
        }
        val serialized = prefs.getString(slot, null)
        return DraftRecord(
            serialized?.let { Draft.from(JSONObject(it)) },
            prefs.getLong("$slot.rev", 0),
        )
    }

    fun saveDraft(s: Settings, d: Draft, version: Long, retired: String = "") {
        val slot = draftSlot(s, d.id)
        if (prefs.contains("$slot.rev") && prefs.getLong("$slot.rev", 0) >= version) return
        val old = prefs.getString(slot, null)?.let { JSONObject(it).optString("file") }.orEmpty()
        check(
            prefs.edit().putString(slot, d.json().toString()).putLong("$slot.rev", version).commit()
        ) {
            "Could not save the draft."
        }
        for (file in setOf(old, retired)) if (file != d.file) discardPhoto(file)
    }

    fun clearDraft(s: Settings, d: Draft, version: Long) {
        val previous = draft(s, d.id)
        val slot = draftSlot(s, d.id)
        check(
            prefs
                .edit()
                .remove(slot)
                .putLong("$slot.rev", maxOf(version, previous.version + 1))
                .commit()
        ) {
            "Could not discard the draft."
        }
        for (file in setOf(previous.draft?.file.orEmpty(), d.file)) discardPhoto(file)
    }

    fun savePhoto(name: String, bytes: ByteArray) {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) {
            "Could not create photo storage."
        }
        photoFile(name).outputStream().use { it.write(bytes) }
    }

    fun loadPhoto(name: String): ByteArray = photoFile(name).readBytes()

    fun discardPhoto(name: String) {
        if (name.isNotBlank()) photoFile(name).delete()
    }

    private fun photoFile(name: String): File {
        require(runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false))
        return File(directory, name)
    }
}

/** Keep the path, user, provider and port while normalizing HTTPS origin spelling. */
internal fun canonicalCredentialSlot(slot: String): String? {
    val parts = slot.split('\n')
    if (parts.size != 3) return null
    return runCatching {
            when (parts[0]) {
                "device" -> "device\n${httpsBase(parts[1])}\n${parts[2]}"
                "ai" -> "ai\n${parts[1]}\n${httpsBase(parts[2])}"
                else -> null
            }
        }
        .getOrNull()
}
