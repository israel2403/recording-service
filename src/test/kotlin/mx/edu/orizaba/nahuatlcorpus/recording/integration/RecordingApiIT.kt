package mx.edu.orizaba.nahuatlcorpus.recording.integration

import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.recording.RecordingServiceApplicationIT
import mx.edu.orizaba.nahuatlcorpus.recording.digest
import mx.edu.orizaba.nahuatlcorpus.recording.id
import mx.edu.orizaba.nahuatlcorpus.recording.owner
import mx.edu.orizaba.nahuatlcorpus.recording.wav
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.JdbcOutbox
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RecordingServiceApplicationIT.Containers::class)
@ExtendWith(OutputCaptureExtension::class)
abstract class RecordingApiContract {
    internal abstract val environment: RecordingTestEnvironment
    @LocalServerPort
    private var port: Int = 0

    @Autowired lateinit var outbox: JdbcOutbox

    private val client get() = RecordingHttp(port)
    private val user = owner()
    private val token get() = environment.token(user)

    @Test
    fun uploadLogsCarryTheRequestIdWithoutAudioOrCredentials(output: CapturedOutput) {
        val id = id()
        val email = "upload-testing@example.invalid"
        val access = environment.token(user, name = email)
        assertEquals(201, client.create(access, id).statusCode())
        val requestId = "abc12345-${UUID.randomUUID()}"
        val audioMarker = "synthetic-pcm-leak-check"
        val bytes = wav().also { audioMarker.encodeToByteArray().copyInto(it, destinationOffset = 44) }
        val stdoutStart = output.out.length
        val stderrStart = output.err.length
        val upload = client.request("PUT", path(id, 1), access, bytes, "audio/wav",
            headers = mapOf("Content-Digest" to digest(bytes).toContentDigest(), "X-Request-Id" to requestId))
        assertEquals(200, upload.statusCode())
        assertEquals(requestId, upload.headers().firstValue("X-Request-Id").orElseThrow())

        val completion = "HTTP request completed with status 200"
        fun hasCompletionRecord(): Boolean = output.out.substring(stdoutStart).lineSequence()
            .filter { it.startsWith("{") && requestId in it && completion in it }
            .map { Json.parseToJsonElement(it).jsonObject }
            .any {
                it["request"]?.jsonObject?.get("id")?.jsonPrimitive?.content == requestId &&
                    it["service"]?.jsonObject?.get("name")?.jsonPrimitive?.content == "recording-service" &&
                    it["message"]?.jsonPrimitive?.content == completion
            }
        val deadline = System.nanoTime() + 2_000_000_000L
        while (!hasCompletionRecord() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(hasCompletionRecord(), "Expected a correlated JSON upload completion record")

        val logs = output.out.substring(stdoutStart) + output.err.substring(stderrStart)
        for (value in listOf(access, "Bearer $access", "Authorization", email, "RIFF", audioMarker,
            Base64.getEncoder().encodeToString(bytes))) {
            assertFalse(logs.contains(value, ignoreCase = true), "Captured upload logs exposed fixture data")
        }
    }

    @Test
    fun aFreedPhoneSendsItsOlderRecordingsAndNothingElse() {
        val freedAt = Instant.parse("2026-12-10T00:00:00Z")
        val grant = environment.uploadGrant(user, freedAt)

        // Started before the phone was freed with the ordinary token, finished with the grant.
        val started = id()
        assertEquals(201, client.create(token, started, recordedAt = freedAt.minusSeconds(3600)).statusCode())
        assertEquals(200, client.request("GET", "$CONTRIBUTIONS/${started.value}?include=takes", grant).statusCode())
        assertEquals(200, client.upload(grant, started, 1, wav()).statusCode())

        val queued = id()
        assertEquals(201, client.create(grant, queued, "Tletl", recordedAt = freedAt.minusSeconds(60)).statusCode())
        listOf<Short>(1024, 4096, 8192).forEachIndexed { index, amplitude ->
            assertEquals(200, client.upload(grant, queued, index + 1, wav(amplitude)).statusCode())
        }
        assertEquals(200, client.submit(grant, queued, client.request("GET", "$CONTRIBUTIONS/${queued.value}", grant)
            .contributionVersion()).statusCode())

        // Anything recorded after it was freed, or without a time, is not covered.
        client.create(grant, id(), recordedAt = freedAt).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.create(grant, id(), recordedAt = freedAt.plusSeconds(60)).assertError(ErrorCode.INSUFFICIENT_ROLE)
        val later = id()
        assertEquals(201, client.create(token, later, "Calli", recordedAt = freedAt.plusSeconds(3600)).statusCode())
        client.upload(grant, later, 1, wav()).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.submit(grant, later, 1).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.request("GET", "$CONTRIBUTIONS/${later.value}", grant).assertError(ErrorCode.INSUFFICIENT_ROLE)

        // Someone else's recording stays invisible.
        val other = environment.uploadGrant(owner(), freedAt)
        client.upload(other, queued, 1, wav()).assertError(ErrorCode.RESOURCE_NOT_FOUND)

        // Nothing beyond sending: no deleting, no catalog, no listening to audio.
        client.request("DELETE", "$CONTRIBUTIONS/${started.value}", grant).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.request("GET", CATEGORIES, grant).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.request("GET", path(queued, 1), grant).assertError(ErrorCode.INSUFFICIENT_ROLE)
    }

    @Test
    fun aGrantCannotBeStretchedIntoAnOrdinaryToken() {
        // Roles inside a grant are ignored, and a grant without its cut-off, or mixed with the
        // ordinary audience, is not accepted at all.
        val withRole = environment.uploadGrant(user, Instant.now(), roles = listOf("CONTRIBUTOR", "SPECIALIST"))
        client.request("GET", CATEGORIES, withRole).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.create(withRole, id(), recordedAt = Instant.now().plusSeconds(60)).assertError(ErrorCode.INSUFFICIENT_ROLE)
        for (invalid in listOf(
            environment.uploadGrant(user, null),
            environment.uploadGrant(user, Instant.now(), audience = listOf("nahuatl-corpus-uploads", "nahuatl-corpus")),
        )) {
            client.request("GET", CATEGORIES, invalid).assertError(ErrorCode.AUTHENTICATION_REQUIRED)
        }
    }

    @Test
    fun catalogAuthenticatesAndSupportsConditionalRequests() {
        val anonymous = client.request("GET", CATEGORIES)
        anonymous.assertError(ErrorCode.AUTHENTICATION_REQUIRED)
        assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElseThrow())
        client.request("GET", CATEGORIES, environment.token(user, role = "ADMIN"))
            .assertError(ErrorCode.INSUFFICIENT_ROLE)
        for (invalid in listOf(
            "synthetic",
            environment.token(user, issuer = "wrong"),
            environment.token(user, audience = "wrong"),
            environment.token(user, expires = Instant.now().minusSeconds(300)),
        )) {
            client.request("GET", CATEGORIES, invalid).assertError(ErrorCode.AUTHENTICATION_REQUIRED)
        }
        for (uri in listOf(CATEGORIES, VARIANTS)) {
            val list = client.request("GET", uri, token)
            assertEquals(200, list.statusCode())
            assertTrue((list.document().data as JsonArray).isNotEmpty())
            val tag = list.headers().firstValue("ETag").orElseThrow()
            val cached = client.request("GET", uri, token, headers = mapOf("If-None-Match" to tag))
            assertEquals(304, cached.statusCode())
            assertTrue(cached.body().isEmpty())
            client.request("GET", "$uri?bad=1", token).assertError(ErrorCode.UNSUPPORTED_QUERY_PARAMETER)
        }
        client.request("GET", "/api/v1/nonexistent", token).assertError(ErrorCode.RESOURCE_NOT_FOUND)
        client.request("POST", CATEGORIES, token).assertError(ErrorCode.METHOD_NOT_ALLOWED)
        client.request("GET", CATEGORIES, token, accept = "application/json").assertError(ErrorCode.NOT_ACCEPTABLE)
    }

    @Test
    fun createsRetriesReadsAndDeletesOwnedDrafts() {
        val id = id()
        val created = client.create(token, id)
        assertEquals(201, created.statusCode())
        assertEquals("$CONTRIBUTIONS/${id.value}", created.headers().firstValue("Location").orElseThrow())
        assertEquals(0, created.contributionVersion())
        assertEquals(JsonPrimitive("RECEIVING"), created.data().getValue("attributes").jsonObject["status"])
        client.create(token, id).sameContent(true)
        client.create(token, id, "Different").sameContent(false)
        client.create(token, id(), " āTL ").assertError(ErrorCode.DUPLICATE_EXPRESSION)
        val other = environment.token(owner())
        client.create(other, id).assertError(ErrorCode.RESOURCE_NOT_FOUND)
        client.request("GET", "$CONTRIBUTIONS/${id.value}", other).assertError(ErrorCode.RESOURCE_NOT_FOUND)
        client.request("DELETE", "$CONTRIBUTIONS/${id.value}", other).assertError(ErrorCode.RESOURCE_NOT_FOUND)
        client.submit(token, id, 0).assertError(ErrorCode.TAKES_INCOMPLETE)
        client.submit(token, id, 99).assertError(ErrorCode.VERSION_CONFLICT)
        assertEquals(200, client.request("GET", "$CONTRIBUTIONS/${id.value}?include=takes", token).statusCode())
        assertEquals(204, client.request("DELETE", "$CONTRIBUTIONS/${id.value}", token).statusCode())
        client.request("GET", "$CONTRIBUTIONS/${id.value}", token).assertError(ErrorCode.RESOURCE_NOT_FOUND)
    }

    @Test
    fun takesCarryTheStyleFixedForTheirNumber() {
        val id = id()
        assertEquals(201, client.create(token, id).statusCode())
        val upload = client.upload(token, id, 2, wav(2048), "SLOWER")
        assertEquals(200, upload.statusCode())
        assertEquals(JsonPrimitive("SLOWER"), upload.data().getValue("attributes").jsonObject["style"])
        assertEquals(JsonPrimitive("NORMAL"),
            client.upload(token, id, 1, wav(1024)).data().getValue("attributes").jsonObject["style"])
        assertEquals("style", client.upload(token, id, 3, wav(4096), "SLOWER").assertErrorSource(ErrorCode.INVALID_VALUE))
        assertEquals("style", client.upload(token, id, 3, wav(4096), "LOUD").assertErrorSource(ErrorCode.INVALID_VALUE))
        val included = client.request("GET", "$CONTRIBUTIONS/${id.value}?include=takes", token)
        assertTrue(included.body().decodeToString().contains("\"style\":\"SLOWER\""))
    }

    @Test
    fun validatesUploadStreamsRangesAndSupportsTakeReplacement() {
        val id = id()
        assertEquals(201, client.create(token, id).statusCode())
        val bytes = wav()
        val upload = client.upload(token, id, 1, bytes)
        assertEquals(200, upload.statusCode())
        assertEquals(JsonNull, upload.data().getValue("attributes").jsonObject["cleaned"])
        assertEquals(upload.data(), client.upload(token, id, 1, bytes).data())
        assertEquals(JsonPrimitive(1), client.upload(token, id, 2, bytes).assertError(ErrorCode.DUPLICATE_TAKE)?.get("sameAs"))

        val audio = client.request("GET", path(id, 1), token, accept = "audio/wav")
        assertEquals(200, audio.statusCode())
        assertContentEquals(bytes, audio.body())
        val range = client.request("GET", path(id, 1) + "?version=original", token,
            accept = "audio/wav", headers = mapOf("Range" to "bytes=4-15"))
        assertEquals(206, range.statusCode())
        assertEquals("bytes 4-15/${bytes.size}", range.headers().firstValue("Content-Range").orElseThrow())
        assertContentEquals(bytes.copyOfRange(4, 16), range.body())
        val invalidRange = client.request("GET", path(id, 1), token, accept = "audio/wav",
            headers = mapOf("Range" to "bytes=999999-"))
        invalidRange.assertError(ErrorCode.INVALID_VALUE, 416)
        assertEquals("bytes */${bytes.size}", invalidRange.headers().firstValue("Content-Range").orElseThrow())
        client.request("GET", path(id, 1) + "?version=cleaned", token, accept = "audio/wav")
            .assertError(ErrorCode.RESOURCE_NOT_FOUND)
        client.request("GET", path(id, 1), environment.token(owner()), accept = "audio/wav")
            .assertError(ErrorCode.RESOURCE_NOT_FOUND)

        assertEquals(200, client.upload(token, id, 1, wav(4096)).statusCode())
        assertEquals(200, client.upload(token, id, 2, bytes).statusCode())
        assertEquals(200, client.upload(token, id, 3, wav(8192)).statusCode())
        val before = client.request("GET", "$CONTRIBUTIONS/${id.value}?include=takes", token)
        assertEquals(3, assertNotNull(before.document().included).size)
        assertEquals(4, before.contributionVersion())
        val submitted = client.submit(token, id, before.contributionVersion())
        assertEquals(200, submitted.statusCode())
        assertEquals(5, submitted.contributionVersion())
        assertEquals(submitted.data(), client.submit(token, id, before.contributionVersion()).data())
        client.upload(token, id, 3, wav(12_000)).assertError(ErrorCode.INVALID_STATE_TRANSITION)
        client.request("DELETE", "$CONTRIBUTIONS/${id.value}", token)
            .assertError(ErrorCode.INVALID_STATE_TRANSITION)
    }

    @Test
    fun malformedMetadataAndRejectedWavReturnCatalogErrors() {
        val actor = token
        val id = id()
        val malformed = client.request("POST", CONTRIBUTIONS, actor, "{".encodeToByteArray())
        malformed.assertError(ErrorCode.MALFORMED_JSON)
        client.request("POST", CONTRIBUTIONS, actor, "{}".encodeToByteArray()).assertError(ErrorCode.INVALID_DOCUMENT)
        client.request("POST", CONTRIBUTIONS, actor, "{}".encodeToByteArray(), "application/json")
            .assertError(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
        client.request("POST", CONTRIBUTIONS, actor, """{"data":{"type":"takes"}}""".encodeToByteArray())
            .assertError(ErrorCode.RESOURCE_TYPE_CONFLICT)
        client.request("POST", CONTRIBUTIONS, actor,
            """{"data":{"type":"contributions","attributes":{}}}""".encodeToByteArray())
            .assertError(ErrorCode.REQUIRED_FIELD)
        client.request("POST", CONTRIBUTIONS, actor,
            """{"data":{"id":"${id.value}","type":"contributions","attributes":{"status":"SUBMITTED"}}}""".encodeToByteArray())
            .assertError(ErrorCode.UNSUPPORTED_FIELD)
        for ((relationship, code) in listOf(
            "category" to ErrorCode.UNKNOWN_CATEGORY, "variant" to ErrorCode.UNKNOWN_VARIANT,
        )) {
            val type = if (relationship == "category") "categories" else "variants"
            val category = if (relationship == "category") "unlisted" else "naturaleza"
            val variant = if (relationship == "variant") "unlisted" else "zongolica-ver"
            val document = """
                {"data":{"id":"${id.value}","type":"contributions",
                  "attributes":{"kind":"WORD","nahuatlText":"Tletl","translationState":"PENDING"},
                  "relationships":{"category":{"data":{"type":"categories","id":"$category"}},
                    "variant":{"data":{"type":"variants","id":"$variant"}}}}}
            """.trimIndent()
            val denied = client.request("POST", CONTRIBUTIONS, actor, document.encodeToByteArray())
            denied.assertError(code)
            assertEquals("/data/relationships/$relationship/data/id",
                denied.document().errors?.first()?.source?.pointer, type)
        }
        client.request("POST", CONTRIBUTIONS, actor, """
            {"data":{"id":"${id.value}","type":"contributions",
              "attributes":{"kind":"WORD","nahuatlText":100,"translationState":"PENDING"}}}
        """.trimIndent().encodeToByteArray()).assertError(ErrorCode.INVALID_TYPE)
        assertEquals(201, client.create(actor, id).statusCode())

        val byteArray = wav()
        val path = path(id, 1)
        client.request("PUT", path, actor, byteArray, "audio/wav").assertError(ErrorCode.DIGEST_REQUIRED)
        client.request("PUT", path, actor, byteArray, "audio/wav",
            headers = mapOf("Content-Digest" to digest(wav(4096)).toContentDigest())).assertError(ErrorCode.DIGEST_MISMATCH)
        client.upload(actor, id, 0, byteArray).assertError(ErrorCode.INVALID_VALUE)
        client.upload(actor, id, 1, byteArray.copyOf(byteArray.size - 1)).assertError(ErrorCode.AUDIO_CORRUPT)
        client.upload(actor, id, 1, byteArray.copyOf().apply { this[22] = 2 }).assertError(ErrorCode.AUDIO_FORMAT_UNSUPPORTED)
        client.upload(actor, id, 1, wav(frames = 100)).assertError(ErrorCode.AUDIO_TOO_SHORT)
        client.upload(actor, id, 1, wav(frames = 48_000 * 31)).assertError(ErrorCode.AUDIO_TOO_LONG)
        client.upload(actor, id, 1, wav(0)).assertError(ErrorCode.AUDIO_SILENT)
        client.request("PUT", path, actor, ByteArray(MAX_TAKE_BYTES + 1), "audio/wav",
            headers = mapOf("Content-Digest" to digest(byteArray).toContentDigest())).assertError(ErrorCode.REQUEST_TOO_LARGE)
        assertFalse(client.request("GET", "$CONTRIBUTIONS/${id.value}?include=takes", actor)
            .document().included.orEmpty().isNotEmpty())
    }

    @Test
    fun specialistsCanReadOtherContributorsAndRangeRequestsButCannotWrite() {
        val id = id()
        assertEquals(201, client.create(token, id).statusCode())
        val bytes = wav()
        assertEquals(200, client.upload(token, id, 1, bytes).statusCode())
        val specialist = environment.token(owner(), role = "SPECIALIST")
        val resource = "$CONTRIBUTIONS/${id.value}"
        assertEquals(200, client.request("GET", CATEGORIES, specialist).statusCode())
        val read = client.request("GET", "$resource?include=takes", specialist)
        assertEquals(200, read.statusCode())
        assertEquals(1, assertNotNull(read.document().included).size)
        assertContentEquals(bytes, client.request("GET", path(id, 1), specialist, accept = "audio/wav").also {
            assertEquals(200, it.statusCode())
        }.body())
        val range = client.request("GET", path(id, 1), specialist, accept = "audio/wav",
            headers = mapOf("Range" to "bytes=4-15"))
        assertEquals(206, range.statusCode())
        assertContentEquals(bytes.copyOfRange(4, 16), range.body())
        client.create(specialist, id()).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.submit(specialist, id, 1).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.request("DELETE", resource, specialist).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.upload(specialist, id, 2, wav()).assertError(ErrorCode.INSUFFICIENT_ROLE)
        val other = environment.token(owner())
        client.request("GET", resource, other).assertError(ErrorCode.RESOURCE_NOT_FOUND)
        client.request("GET", path(id, 1), other, accept = "audio/wav").assertError(ErrorCode.RESOURCE_NOT_FOUND)
    }

    @Test
    fun retiredEndpointIsDeniedAndOutboxStillRecordsEvents() {
        val url = "/internal/v1/events"
        client.request("GET", url).assertError(ErrorCode.AUTHENTICATION_REQUIRED)
        client.request("GET", url, "fixture-service-token").assertError(ErrorCode.AUTHENTICATION_REQUIRED)
        client.request("GET", url, token).assertError(ErrorCode.INSUFFICIENT_ROLE)
        client.request("GET", "/internal/v1/unknown", token).assertError(ErrorCode.INSUFFICIENT_ROLE)
        val id = id()
        val name = "Á".repeat(201)
        assertEquals(201, client.create(environment.token(user, name = "  $name  "), id).statusCode())
        assertEquals(204, client.request("DELETE", "$CONTRIBUTIONS/${id.value}", token).statusCode())
        val events = outbox.unpublished(500).filter { it.aggregateId.toString() == id.value }.map { it.event }
        assertEquals(listOf("ContributionAnnounced", "ContributionDeleted"), events.map { it.type })
        assertEquals(JsonPrimitive(name.take(200)), events.first().data["contributorName"])
        assertTrue(events.all { it.version == 1 })
    }

}

class RecordingApiIT : RecordingApiContract() {
    internal override val environment get() = fixture

    companion object {
        private val fixture = RecordingTestEnvironment()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = fixture.configure(registry)

        @AfterAll
        @JvmStatic
        fun cleanup() = fixture.close()
    }
}

class S3RecordingApiIT : RecordingApiContract() {
    internal override val environment get() = fixture

    companion object {
        private val fixture = RecordingTestEnvironment()
        private val storage = SeaweedAudioFixture()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            storage.start()
            storage.configure(registry)
            fixture.configure(registry)
        }

        @AfterAll
        @JvmStatic
        fun cleanup() {
            storage.use { fixture.close() }
        }
    }
}
