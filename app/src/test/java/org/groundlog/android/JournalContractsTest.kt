package org.groundlog.android

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JournalContractsTest {
    @Test
    fun allProvidersSendACopyOfThePhotoOnlyToTheSelectedEndpoint() {
        for (provider in Provider.entries) {
            val p = Profile(provider, "https://vision.example/api", "test-model")
            val request = Vision.build(p, "example-device-key", "anBlZw==")
            val expected =
                when (provider) {
                    Provider.Gemini -> "/models/test-model:generateContent"
                    Provider.Anthropic -> "/messages"
                    Provider.Compatible -> "/chat/completions"
                }
            assertEquals("https://vision.example/api$expected", request.url)
            assertFalse(request.url.contains("example-device-key"))
            assertTrue(request.headers.values.any { it.contains("example-device-key") })
            assertTrue(request.body.toString().contains("anBlZw=="))
            assertFalse(request.body.toString().contains("example-device-key"))
        }
    }

    private fun response(provider: Provider, result: JSONObject): JSONObject {
        val text = result.toString()
        val parts = JSONArray().put(JSONObject().put("text", text))
        return when (provider) {
            Provider.Gemini ->
                JSONObject()
                    .put(
                        "candidates",
                        JSONArray()
                            .put(JSONObject().put("content", JSONObject().put("parts", parts))),
                    )
            Provider.Anthropic -> JSONObject().put("content", parts)
            Provider.Compatible ->
                JSONObject()
                    .put(
                        "choices",
                        JSONArray()
                            .put(JSONObject().put("message", JSONObject().put("content", text))),
                    )
        }
    }

    @Test
    fun onlyConfirmedPrintedValuesAreProposed() {
        val result =
            JSONObject()
                .put(
                    "substance",
                    JSONObject().put("value", "Ibuprofen").put("evidence", "Ibuprofen 5 mg/mL"),
                )
                .put(
                    "dose",
                    JSONObject().put("value", "5 mg/mL").put("evidence", "Ibuprofen 5 mg/mL"),
                )
                .put(
                    "brand",
                    JSONObject().put("value", "An estimate").put("evidence", "Unreadable"),
                )
        for (p in Provider.entries) {
            val values = Vision.parse(p, response(p, result))
            assertEquals(listOf("Ibuprofen", "5 mg/mL"), values.map { it.value })
            assertEquals(emptyList<Suggestion>(), Vision.parse(p, response(p, JSONObject())))
        }
    }

    @Test
    fun httpsConfigurationRejectsEmbeddedCredentialsAndNonHttps() {
        assertEquals("https://example.test/api", httpsBase(" https://example.test/api/ "))
        for (value in
            listOf(
                "http://example.test",
                "https://user:pw@example.test",
                "https://x.test?q=key",
                "https://x.test/a/../b",
                "https://x.test/#key",
                "https://x.test:99999",
            )) {
            assertTrue(value, runCatching { httpsBase(value) }.isFailure)
        }
    }

    @Test
    fun boundedReadAndDraftRoundTrip() {
        assertArrayEquals(byteArrayOf(1, 2), ByteArrayInputStream(byteArrayOf(1, 2)).readBounded(2))
        assertTrue(
            runCatching { ByteArrayInputStream(ByteArray(20)).readBounded(10) }.exceptionOrNull()
                is IOException
        )
        val find = Find(42, "user", "Unknown", "", "", "Exchange", "", true, "2026-01-03T13:00:00Z")
        val draft = Draft.editing(find).copy(dose = "5 mg/mL", removePhoto = true)
        val recovered = Draft.from(JSONObject(draft.json().toString()))
        assertEquals(draft, recovered)
        assertEquals(42L, recovered.id)
        assertEquals(draft.requestId, recovered.requestId)
    }

    @Test
    fun canonicalEndpointsAndCatalogueLimits() {
        assertEquals(
            "https://example.test/Path%20Name",
            httpsBase(" HTTPS://EXAMPLE.TEST:443/Path%20Name/// "),
        )
        assertEquals("https://example.test:7443", httpsBase("https://EXAMPLE.TEST:7443/"))
        assertEquals("https://[::1]:7443", httpsBase("https://[::1]:7443"))
        assertEquals("https://example.test/w", anodyneBase("HTTPS://EXAMPLE.TEST:443/w/"))
        assertTrue(runCatching { anodyneBase("https://example.test:7443") }.isFailure)
        assertTrue(runCatching { anodyneBase("https://example.test/" + "a".repeat(240)) }.isFailure)
        val prefix = "https://example.test"
        val boundary = "a".repeat(240 - prefix.length - 1)
        assertEquals("$prefix/$boundary", anodyneBase("  $prefix/$boundary  "))
        assertTrue(runCatching { anodyneBase("$prefix:443/$boundary/") }.isFailure)
        assertTrue(runCatching { anodyneBase("$prefix/$boundary/") }.isFailure)
        assertTrue(runCatching { httpsBase("https://example.test:") }.isFailure)
    }

    @Test
    fun findValidationIsSharedByNewAndEditedRequests() {
        val clean = Draft(substance = "Unknown", dose = "5 mg/mL", location = "West")
        for (f in listOf(clean, clean.copy(id = 7))) {
            requirePrintableFindFields(f)
            for (bad in
                listOf(
                    f.copy(substance = "A\u0000B"),
                    f.copy(dose = "10\nmg"),
                    f.copy(brand = "A\u0085B"),
                    f.copy(location = "A\u0007B"),
                    f.copy(source = "https://example.test/\r"),
                    f.copy(brand = "x".repeat(241)),
                )) {
                assertTrue(runCatching { requirePrintableFindFields(bad) }.isFailure)
            }
        }
    }

    @Test
    fun providerEnvelopesFencesAndWhitespace() {
        val payload = """{"dose":{"value":"20   mg","evidence":"20\nmg / tablet"}}"""
        val framed = "From the label: ```json $payload```."
        val parts =
            JSONArray()
                .put(JSONObject().put("type", "image").put("text", "invalid"))
                .put(JSONObject().put("text", 23))
                .put(JSONObject().put("thought", true).put("text", "hidden"))
                .put(JSONObject().put("type", "text").put("text", framed))
        val compatible =
            JSONObject()
                .put(
                    "choices",
                    JSONArray().put(JSONObject().put("message", JSONObject().put("content", parts))),
                )
        val parsed = Vision.parse(Provider.Compatible, compatible).single()
        assertEquals("20 mg", parsed.value)
        assertEquals("20 mg / tablet", parsed.evidence)
        val plain =
            JSONObject()
                .put(
                    "content",
                    JSONArray().put(JSONObject().put("text", "Answer: $payload. Done.")),
                )
        assertEquals(parsed, Vision.parse(Provider.Anthropic, plain).single())
        val doubled =
            JSONObject().put("content", JSONArray().put(JSONObject().put("text", "$payload {}")))
        assertTrue(runCatching { Vision.parse(Provider.Anthropic, doubled) }.isFailure)
        for (p in Provider.entries) {
            val req = Vision.build(Profile(p, p.defaultBase, p.defaultModel), "test", "abc")
            // Room for thinking tokens; reasoning-model endpoints reject max_tokens.
            when (p) {
                Provider.Gemini ->
                    assertEquals(
                        8192,
                        req.body.getJSONObject("generationConfig").getInt("maxOutputTokens"),
                    )
                Provider.Anthropic -> assertEquals(1024, req.body.getInt("max_tokens"))
                Provider.Compatible -> assertFalse(req.body.has("max_tokens"))
            }
        }
        // A thinking model that exhausts its budget returns a candidate without parts.
        val truncated =
            JSONObject()
                .put("candidates", JSONArray().put(JSONObject().put("finishReason", "MAX_TOKENS")))
        val error = runCatching { Vision.parse(Provider.Gemini, truncated) }.exceptionOrNull()
        assertTrue(error is IllegalStateException && "output tokens" in error.message!!)
    }

    private class Body(data: ByteArray) : ByteArrayInputStream(data) {
        var closed = false

        override fun close() {
            closed = true
            super.close()
        }

        val readCount
            get() = pos
    }

    private class Connection(
        private val status: Int,
        val stream: InputStream,
        val abort: () -> Unit = {},
    ) : HttpsURLConnection(URL("https://example.test")) {
        @Volatile var disconnected = false

        override fun getResponseCode() = status

        override fun getContentType() = "application/json; charset=utf-8"

        override fun getInputStream(): InputStream = stream

        override fun getErrorStream(): InputStream? = if (status >= 400) stream else null

        override fun disconnect() {
            disconnected = true
            abort()
        }

        override fun usingProxy() = false

        override fun connect() {}

        override fun getCipherSuite() = "test"

        override fun getLocalCertificates(): Array<Certificate>? = null

        override fun getServerCertificates(): Array<Certificate>? = null
    }

    @Test
    fun successfulConnectionsCanBeReusedAndEmptyStreamsClose() = runBlocking {
        for (status in listOf(200, 204)) {
            val data = if (status == 204) byteArrayOf() else "ok".toByteArray()
            val body = Body(data)
            val conn = Connection(status, body)
            assertArrayEquals(data, Http.bytes("https://example.test", open = { conn }))
            assertTrue(body.closed)
            assertFalse(conn.disconnected)
        }
    }

    @Test
    fun malformedLargeAndProviderErrorsStayBoundedAndMasked() = runBlocking {
        val message = """{"error":"Choose a username."}"""
        suspend fun failure(data: String, groundlog: Boolean): String {
            val stream = Body(data.toByteArray())
            val c = Connection(400, stream)
            val err =
                runCatching {
                        Http.bytes(
                            "https://example.test",
                            groundlogErrors = groundlog,
                            open = { c },
                        )
                    }
                    .exceptionOrNull()
            assertTrue(err is IOException)
            assertTrue(c.disconnected)
            assertTrue(stream.closed)
            assertTrue(stream.readCount <= 4097)
            return err!!.message!!
        }
        assertEquals("Choose a username.", failure(message, true))
        val generic = failure(message, false)
        assertFalse(generic.contains("username."))
        assertEquals(generic, failure("x".repeat(10000), true))
        assertEquals(generic, failure("""{"error":"ok\nbad"}""", true))
        val over = Connection(200, Body(byteArrayOf(1, 2)))
        assertTrue(
            runCatching { Http.bytes("https://example.test", max = 1, open = { over }) }.isFailure
        )
        assertTrue(over.disconnected)
        assertTrue((over.stream as Body).closed)
    }

    @Test
    fun cancellingAnInflightReadDisconnectsIt() = runBlocking {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val stream =
            object : InputStream() {
                override fun read(): Int {
                    started.countDown()
                    if (!released.await(5, TimeUnit.SECONDS))
                        throw IOException("Disconnect did not release the reader")
                    throw IOException("Closed")
                }
            }
        val connection = Connection(200, stream) { released.countDown() }
        val job =
            launch(Dispatchers.IO) { Http.bytes("https://example.test", open = { connection }) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(connection.disconnected)
    }

    @Test
    fun credentialScopePreservesAccountProviderPathAndPort() {
        val scope = canonicalCredentialSlot("device\nHTTPS://EXAMPLE.org:443/base/\nalice")
        assertEquals("device\nhttps://example.org/base\nalice", scope)
        for (different in
            listOf(
                "device\nhttps://example.org:8443/base\nalice",
                "device\nhttps://example.org/other\nalice",
                "device\nhttps://example.org/base\nother",
            )) {
            assertNotEquals(scope, canonicalCredentialSlot(different))
        }
        assertEquals(
            "ai\nGemini\nhttps://vision.example/v1",
            canonicalCredentialSlot("ai\nGemini\nHTTPS://VISION.EXAMPLE:443/v1/"),
        )
        assertNotEquals(
            canonicalCredentialSlot("ai\nGemini\nhttps://vision.example/v1"),
            canonicalCredentialSlot("ai\nCompatible\nhttps://vision.example/v1"),
        )
        assertNull(canonicalCredentialSlot("device\nhttp://unsafe.example\nalice"))
    }

    @Test
    fun fieldClippingPreservesTheLastUnicodeCodePoint() {
        val atLimit = "a".repeat(239) + "\uD83C\uDF31"
        assertEquals(atLimit, clipFindText(atLimit + "suffix"))
        assertEquals(atLimit, clipFindText(atLimit))
        requirePrintableFindFields(Draft(substance = atLimit))
    }

    @Test
    fun providerModelDefaultsMatchBothClients() {
        assertEquals("gemini-flash-latest", Provider.Gemini.defaultModel)
        assertEquals("claude-sonnet-4-6", Provider.Anthropic.defaultModel)
        assertEquals("gpt-4o-mini", Provider.Compatible.defaultModel)
    }
}
