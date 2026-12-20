package mx.edu.orizaba.nahuatlcorpus.recording.integration

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.recording.digest
import mx.edu.orizaba.nahuatlcorpus.recording.draft
import mx.edu.orizaba.nahuatlcorpus.shared.api.toResource
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import org.springframework.test.context.DynamicPropertyRegistry

internal const val CONTRIBUTIONS = "/api/v1/contributions"
internal const val CATEGORIES = "/api/v1/catalog/categories"
internal const val VARIANTS = "/api/v1/catalog/variants"

internal class RecordingTestEnvironment : AutoCloseable {
    private val signing = ECKeyGenerator(Curve.P_384).keyID("fixture").generate()
    private val wiremock = WireMockServer(WireMockConfiguration.options().dynamicPort())
    private var root: java.nio.file.Path? = null

    fun configure(registry: DynamicPropertyRegistry) {
        if (!wiremock.isRunning) {
            wiremock.start()
            wiremock.stubFor(WireMock.get("/jwks").willReturn(WireMock.okJson(JWKSet(signing.toPublicJWK()).toString())))
        }
        val storage = root ?: Files.createTempDirectory("recording-test-").also { root = it }
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri") { "${wiremock.baseUrl()}/jwks" }
        registry.add("recording.storage-root") { storage.toString() }
    }

    /** What identity gives a freed phone: no roles, its own audience, and when the phone was freed. */
    fun uploadGrant(owner: UserId, recordedBefore: Instant?, audience: List<String> = listOf("nahuatl-corpus-uploads"),
                    roles: List<String>? = null): String {
        val claims = JWTClaimsSet.Builder().subject(owner.value).issuer("nahuatl-corpus").audience(audience)
            .expirationTime(Date.from(Instant.now().plusSeconds(300))).claim("device", UUID.randomUUID().toString())
            .apply {
                if (recordedBefore != null) claim("recorded_before", recordedBefore.epochSecond)
                if (roles != null) claim("roles", roles)
            }.build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES384).keyID(signing.keyID).build(), claims)
        jwt.sign(ECDSASigner(signing))
        return jwt.serialize()
    }

    fun token(owner: UserId, role: String = "CONTRIBUTOR", issuer: String = "nahuatl-corpus",
              audience: String = "nahuatl-corpus", expires: Instant = Instant.now().plusSeconds(300), name: String? = null): String {
        val claims = JWTClaimsSet.Builder().subject(owner.value).issuer(issuer)
            .audience(audience).expirationTime(Date.from(expires)).claim("roles", listOf(role)).apply { if (name != null) claim("name", name) }.build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES384).keyID(signing.keyID).build(), claims)
        jwt.sign(ECDSASigner(signing))
        return jwt.serialize()
    }

    override fun close() {
        if (wiremock.isRunning) wiremock.stop()
        root?.toFile()?.deleteRecursively()
    }
}

internal class RecordingHttp(private val port: Int) {
    fun request(
        method: String,
        path: String,
        token: String? = null,
        body: ByteArray? = null,
        contentType: String = JSON_API_MEDIA_TYPE,
        accept: String = JSON_API_MEDIA_TYPE,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port$path")).timeout(Duration.ofSeconds(15))
            .header("Accept", accept)
        token?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", contentType)
        headers.forEach { (key, value) -> builder.header(key, value) }
        val publisher = body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody()
        return HttpClient.newHttpClient().use {
            it.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray())
        }
    }

    fun create(token: String, id: ContributionId, text: String = "Ātl", recordedAt: Instant? = null): HttpResponse<ByteArray> {
        val draft = draft(text).let { if (recordedAt != null) it.copy(recordedAt = recordedAt) else it }
        val resource = draft.fields.toResource(id, draft.recordedAt?.toString(), draft.deviceInfo)
        return request("POST", CONTRIBUTIONS, token, JsonApiJson.encodeToString(
            JsonApiDocument(data = JsonApiJson.encodeToJsonElement(resource)),
        ).encodeToByteArray())
    }

    fun upload(token: String, id: ContributionId, number: Int, wav: ByteArray, style: String? = null): HttpResponse<ByteArray> =
        request("PUT", path(id, number) + (style?.let { "?style=$it" } ?: ""), token, wav, "audio/wav",
            headers = mapOf("Content-Digest" to digest(wav).toContentDigest()))

    fun submit(token: String, id: ContributionId, version: Int): HttpResponse<ByteArray> =
        request("PATCH", "$CONTRIBUTIONS/${id.value}", token, """
            {"data":{"type":"contributions","id":"${id.value}","attributes":{"status":"SUBMITTED"},"meta":{"version":$version}}}
        """.trimIndent().encodeToByteArray())
}

internal fun path(id: ContributionId, number: Int) = "$CONTRIBUTIONS/${id.value}/takes/$number/audio"

internal fun HttpResponse<ByteArray>.document(): JsonApiDocument = JsonApiJson.decodeFromString(body().decodeToString())
internal fun HttpResponse<ByteArray>.data(): JsonObject = assertNotNull(document().data).jsonObject

internal fun HttpResponse<ByteArray>.assertError(code: ErrorCode, status: Int = code.httpStatus): JsonObject? {
    assertEquals(status, statusCode())
    assertEquals(JSON_API_MEDIA_TYPE, headers().firstValue("Content-Type").orElse("").substringBefore(';'))
    assertTrue(headers().firstValue("X-Request-Id").isPresent)
    val document = document()
    assertNull(document.data)
    assertEquals("1.1", document.jsonapi.version)
    val error = assertNotNull(document.errors).first()
    UUID.fromString(assertNotNull(error.id))
    assertEquals(code.name, error.code)
    assertEquals(code.title, error.title)
    assertEquals(status.toString(), error.status)
    return error.meta
}

internal fun HttpResponse<ByteArray>.sameContent(expected: Boolean) {
    assertEquals(JsonPrimitive(expected), assertError(ErrorCode.RESOURCE_ALREADY_EXISTS)?.get("sameContent"))
}

internal fun HttpResponse<ByteArray>.contributionVersion(): Int = data().getValue("meta").jsonObject
    .getValue("version").jsonPrimitive.content.toInt()

/** Asserts a JSON:API error and returns the query parameter it points at. */
internal fun HttpResponse<ByteArray>.assertErrorSource(code: ErrorCode): String? {
    assertError(code)
    return document().errors?.first()?.source?.parameter
}
