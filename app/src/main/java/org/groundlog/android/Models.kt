package org.groundlog.android

import java.net.URI
import java.util.UUID
import org.json.JSONObject

/** Canonical credential scope. Preserve the case and escaping of the server's base path. */
internal fun httpsBase(value: String): String {
    val raw = value.trim().trimEnd('/')
    val uri = runCatching { URI(raw) }.getOrNull()
    require(
        uri != null &&
            uri.scheme.equals("https", true) &&
            uri.host != null &&
            uri.rawUserInfo == null &&
            uri.rawQuery == null &&
            uri.rawFragment == null &&
            !uri.rawAuthority.endsWith(':') &&
            uri.normalize() == uri &&
            (uri.port == -1 || uri.port in 1..65535)
    ) {
        "Enter an HTTPS base URL without credentials, a query, or a fragment."
    }
    val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
    return "https://${uri.host.lowercase(java.util.Locale.ROOT)}$port${uri.rawPath}"
}

internal fun anodyneBase(value: String): String {
    val raw = value.trim()
    require(raw.codePointCount(0, raw.length) <= 240) {
        "The Anodyne base URL must be at most 240 characters."
    }
    val result = httpsBase(raw)
    require(URI(result).port == -1) { "Use an HTTPS Anodyne base URL with the default port 443." }
    return result
}

internal fun requirePrintableFindFields(draft: Draft) {
    for (field in listOf(draft.substance, draft.dose, draft.brand, draft.location, draft.source)) {
        require(field.none(Char::isISOControl)) { "Fields must contain printable text." }
        require(field.codePointCount(0, field.length) <= 240) { "Field exceeds 240 characters." }
    }
    require(draft.substance.isNotBlank()) { "Enter a substance or choose Unknown." }
}

internal enum class Provider(val label: String, val defaultBase: String, val defaultModel: String) {
    Gemini("Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-flash-latest"),
    Anthropic("Anthropic", "https://api.anthropic.com/v1", "claude-sonnet-4-6"),
    Compatible("OpenAI compatible", "https://api.openai.com/v1", "gpt-4o-mini"),
}

internal data class Profile(val provider: Provider, val base: String, val model: String)

internal data class Settings(
    val server: String = "",
    val source: String = "https://anodyne.wiki",
    val username: String = "",
    val provider: Provider = Provider.Gemini,
) {
    val scope: String
        get() = "$server\n$username"
}

internal data class Find(
    val id: Long,
    val username: String,
    val substance: String,
    val dose: String,
    val brand: String,
    val location: String,
    val source: String,
    val photo: Boolean,
    val createdAt: String,
    val latitude: Double? = null,
    val longitude: Double? = null,
) {
    companion object {
        fun from(j: JSONObject) =
            Find(
                j.getLong("id"),
                j.getString("username"),
                j.getString("substance"),
                j.optString("dose"),
                j.optString("brand"),
                j.optString("location"),
                j.optString("source"),
                j.optBoolean("hasPhoto"),
                j.optString("createdAt"),
                j.coordinate("latitude"),
                j.coordinate("longitude"),
            )
    }
}

internal data class Draft(
    val requestId: String = UUID.randomUUID().toString(),
    val id: Long = 0,
    val substance: String = "",
    val dose: String = "",
    val brand: String = "",
    val location: String = "",
    val source: String = "",
    val existingPhoto: Boolean = false,
    val removePhoto: Boolean = false,
    val file: String = "",
    val latitude: Double? = null,
    val longitude: Double? = null,
) {
    fun json() =
        JSONObject()
            .put("requestId", requestId)
            .put("id", id)
            .put("substance", substance)
            .put("dose", dose)
            .put("brand", brand)
            .put("location", location)
            .put("source", source)
            .put("existingPhoto", existingPhoto)
            .put("removePhoto", removePhoto)
            .put("file", file)
            .put("latitude", latitude)
            .put("longitude", longitude)

    companion object {
        fun from(j: JSONObject) =
            Draft(
                j.getString("requestId"),
                j.optLong("id"),
                j.optString("substance"),
                j.optString("dose"),
                j.optString("brand"),
                j.optString("location"),
                j.optString("source"),
                j.optBoolean("existingPhoto"),
                j.optBoolean("removePhoto"),
                j.optString("file"),
                j.coordinate("latitude"),
                j.coordinate("longitude"),
            )

        fun editing(f: Find) =
            Draft(
                id = f.id,
                substance = f.substance,
                dose = f.dose,
                brand = f.brand,
                location = f.location,
                source = f.source,
                existingPhoto = f.photo,
                latitude = f.latitude,
                longitude = f.longitude,
            )
    }
}

internal enum class LabelField(val title: String, val jsonKey: String) {
    Substance("Substance", "substance"),
    Dose("Printed dose", "dose"),
    Brand("Brand", "brand");

    fun current(draft: Draft): String =
        when (this) {
            Substance -> draft.substance
            Dose -> draft.dose
            Brand -> draft.brand
        }
}

internal data class Suggestion(val field: LabelField, val value: String, val evidence: String)

/** Absent and JSON null both mean no coordinate. */
internal fun JSONObject.coordinate(key: String): Double? =
    if (isNull(key)) null else optDouble(key).takeUnless { it.isNaN() }
