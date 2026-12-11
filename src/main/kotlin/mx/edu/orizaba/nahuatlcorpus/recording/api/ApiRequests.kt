package mx.edu.orizaba.nahuatlcorpus.recording.api

import mx.edu.orizaba.nahuatlcorpus.recording.config.recordingRoles
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Reader
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Collections
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Draft
import mx.edu.orizaba.nahuatlcorpus.shared.api.ContributionAttributes
import mx.edu.orizaba.nahuatlcorpus.shared.api.toDraft
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ResourceObject
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt

internal val jsonApiMedia = MediaType.parseMediaType(JSON_API_MEDIA_TYPE)
internal val wavMedia = MediaType.parseMediaType("audio/wav")
private val requiredCreateFields = setOf("kind", "nahuatlText", "translationState")
private val recordedAtRange = Instant.parse("0001-01-01T00:00:00Z")..Instant.parse("9999-12-31T23:59:59.999999Z")
private val createFields = setOf("kind", "nahuatlText", "translationState", "spanishText", "knownWord",
    "knownWordMeaning", "notes", "recordedAt", "deviceInfo")

internal fun HttpServletRequest.accepts(target: MediaType = jsonApiMedia) {
    val header = Collections.list(getHeaders("Accept")).joinToString(",")
    if (header.isBlank()) return
    val ranges = try {
        MediaType.parseMediaTypes(header)
    } catch (_: IllegalArgumentException) {
        reject(ErrorCode.NOT_ACCEPTABLE)
    }
    val candidates = ranges.filter {
        it.includes(target) && it.parameters.keys.all { param -> param == "q" || (target == jsonApiMedia && param == "profile") }
    }
    if (target == jsonApiMedia && ranges.any { it.type == target.type && it.subtype == target.subtype } &&
        candidates.none { it.type == target.type && it.subtype == target.subtype }
    ) reject(ErrorCode.NOT_ACCEPTABLE)
    val preferred = candidates.maxWithOrNull(compareBy<MediaType> {
        if (it.isWildcardType) 0 else if (it.subtype == "*") 1 else if (it.isWildcardSubtype) 2 else 3
    }.thenBy { it.qualityValue })
    if (preferred == null || preferred.qualityValue <= 0) reject(ErrorCode.NOT_ACCEPTABLE)
}

internal fun HttpServletRequest.requireBodyType(expected: MediaType) {
    val type = try {
        MediaType.parseMediaType(contentType.orEmpty())
    } catch (_: IllegalArgumentException) {
        reject(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
    }
    if (type.type != expected.type || type.subtype != expected.subtype ||
        type.parameters.keys.any { it != "profile" || expected != jsonApiMedia }
    ) reject(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
}

internal fun HttpServletRequest.query(vararg allowed: String) {
    parameterMap.entries.forEach { (name, values) ->
        val safe = name.takeIf { it.matches(Regex("[a-zA-Z0-9_.\\[\\]-]{1,64}")) }
        if (name !in allowed) reject(ErrorCode.UNSUPPORTED_QUERY_PARAMETER, ErrorSource(parameter = safe))
        if (values.size != 1) reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = safe))
    }
}

internal fun HttpServletRequest.resource(): JsonObject {
    requireBodyType(jsonApiMedia)
    accepts()
    val body = inputStream.readNBytes(65_537)
    if (body.size > 65_536) reject(ErrorCode.REQUEST_TOO_LARGE)
    val text = try {
        body.decodeToString(throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        reject(ErrorCode.MALFORMED_JSON)
    }
    val element = try {
        JsonApiJson.parseToJsonElement(text)
    } catch (_: SerializationException) {
        reject(ErrorCode.MALFORMED_JSON)
    }
    if (element !is JsonObject || "errors" in element) invalid("")
    val doc = try {
        JsonApiJson.decodeFromJsonElement<JsonApiDocument>(element)
    } catch (_: IllegalArgumentException) {
        invalid("")
    }
    if (doc.included?.isNotEmpty() == true) invalid("/included")
    val data = doc.data as? JsonObject ?: invalid("/data")
    val type = data["type"].string() ?: invalid("/data/type")
    if (type != "contributions") reject(ErrorCode.RESOURCE_TYPE_CONFLICT, ErrorSource(pointer = "/data/type"))
    return data
}

internal fun JsonObject.attributes(): JsonObject = this["attributes"] as? JsonObject ?: invalid("/data/attributes")

internal fun JsonObject.createDraft(): Draft {
    val attrs = attributes()
    if (attrs.keys.any { it !in createFields }) {
        reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/attributes"))
    }
    val links = this["relationships"]
    if (links != null && (links !is JsonObject || links.keys.any { it !in setOf("category", "variant") })) {
        reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/relationships"))
    }
    for (field in requiredCreateFields) {
        if (field !in attrs) reject(ErrorCode.REQUIRED_FIELD, ErrorSource(pointer = "/data/attributes"))
    }
    for ((key, element) in attrs) {
        if ((key in requiredCreateFields || element !== JsonNull) && element.string() == null) {
            reject(ErrorCode.INVALID_TYPE, ErrorSource(pointer = "/data/attributes/$key"))
        }
        if (element.string()?.contains('\u0000') == true) {
            reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes/$key"))
        }
    }
    val resource = try {
        JsonApiJson.decodeFromJsonElement<ResourceObject<ContributionAttributes>>(this)
    } catch (_: SerializationException) {
        reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes"))
    }
    val fields = resource.toDraft().getOrNull() ?: invalid("/data/relationships")
    val recorded = resource.attributes?.recordedAt?.let {
        try {
            Instant.parse(it).truncatedTo(ChronoUnit.MICROS)
        } catch (_: DateTimeParseException) {
            reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes/recordedAt"))
        }
    }
    if (recorded != null && recorded !in recordedAtRange) {
        reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes/recordedAt"))
    }
    return Draft(fields, recorded, resource.attributes?.deviceInfo)
}

internal fun JsonObject.id(): ContributionId {
    if ("id" !in this) reject(ErrorCode.REQUIRED_FIELD, ErrorSource(pointer = "/data"))
    val raw = this["id"].string() ?: reject(ErrorCode.INVALID_TYPE, ErrorSource(pointer = "/data/id"))
    return ContributionId.parse(raw).getOrNull()
        ?: reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/id"))
}

internal fun JsonObject.submitVersion(target: ContributionId): Int {
    if (id() != target) reject(ErrorCode.RESOURCE_TYPE_CONFLICT, ErrorSource(pointer = "/data/id"))
    if ("relationships" in this) reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/relationships"))
    val attrs = attributes()
    if (attrs.keys.any { it != "status" }) reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/attributes"))
    if (attrs["status"].string() != "SUBMITTED") {
        reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes/status"))
    }
    val meta = this["meta"] as? JsonObject ?: invalid("/data/meta")
    return (meta["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        ?.takeIf { it >= 0 } ?: invalid("/data/meta/version")
}

internal fun Jwt.owner(): UserId =
    subject?.let { UserId.parse(it).getOrNull() } ?: reject(ErrorCode.AUTHENTICATION_REQUIRED)

internal fun String.uriId(): ContributionId =
    ContributionId.parse(this).getOrNull() ?: reject(ErrorCode.RESOURCE_NOT_FOUND)

internal fun String.takeNumber(): TakeNumber = toIntOrNull()?.let { TakeNumber.of(it).getOrNull() }
    ?: reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = "n"))

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun invalid(pointer: String): Nothing = reject(ErrorCode.INVALID_DOCUMENT, ErrorSource(pointer = pointer))

internal fun Jwt.reader(): Reader =
    if ("SPECIALIST" in recordingRoles()) Reader.Specialist else Reader.Owner(owner())
