package mx.edu.orizaba.nahuatlcorpus.recording.api

import java.util.Locale
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.CatalogEntry
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.shared.api.CategoryAttributes
import mx.edu.orizaba.nahuatlcorpus.shared.api.TakeAttributes
import mx.edu.orizaba.nahuatlcorpus.shared.api.VariantAttributes
import mx.edu.orizaba.nahuatlcorpus.shared.api.toResource
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Relationship
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ResourceIdentifier
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ResourceObject

internal fun Contribution.document(includeTakes: Boolean = false): JsonApiDocument {
    val base = draft.fields.toResource(id, draft.recordedAt?.toString(), draft.deviceInfo)
    val attributes = requireNotNull(base.attributes).copy(
        publicCode = String.format(Locale.ROOT, "REG-%06d", publicCode), status = status,
    )
    val links = buildJsonArray {
        takes.forEach { add(JsonApiJson.encodeToJsonElement(ResourceIdentifier("takes", takeId(id, it)))) }
    }
    val resource = base.copy(
        attributes = attributes,
        relationships = base.relationships.orEmpty() + ("takes" to Relationship(data = links)),
        meta = buildJsonObject { put("version", version) },
    )
    return JsonApiDocument(
        data = JsonApiJson.encodeToJsonElement(resource),
        included = if (includeTakes) takes.map { it.resource(id) } else null,
    )
}

internal fun Take.resource(id: ContributionId): ResourceObject<JsonObject> {
    val attributes = TakeAttributes(
        number.value, digest.toHex(), durationMs, sampleRate, peakDbfs, clipped, uploadedAt.toString(),
        style = style,
    )
    val fields = JsonApiJson.encodeToJsonElement(attributes).jsonObject + ("cleaned" to JsonNull)
    return ResourceObject(type = "takes", id = takeId(id, this), attributes = JsonObject(fields))
}

internal fun List<CatalogEntry>.document(catalog: Catalog): JsonApiDocument = JsonApiDocument(
    data = buildJsonArray {
        for (item in this@document) {
            val resource = when (catalog) {
                Catalog.CATEGORIES -> JsonApiJson.encodeToJsonElement(ResourceObject(
                    "categories", item.code, CategoryAttributes(item.label, item.order, true),
                ))
                Catalog.VARIANTS -> JsonApiJson.encodeToJsonElement(ResourceObject(
                    "variants", item.code, VariantAttributes(item.label, item.region, item.order, true),
                ))
            }
            add(resource)
        }
    },
)

private fun takeId(id: ContributionId, take: Take) = "${id.value}-${take.number.value}"
