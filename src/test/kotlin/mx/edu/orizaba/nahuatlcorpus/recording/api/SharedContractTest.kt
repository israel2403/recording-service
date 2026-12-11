package mx.edu.orizaba.nahuatlcorpus.recording.api

import kotlinx.serialization.json.JsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.recording.draft
import mx.edu.orizaba.nahuatlcorpus.shared.api.ContributionAttributes
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ResourceObject
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

class SharedContractTest {
    @Test
    fun roundTripsSharedFixtures() {
        for (name in listOf("contributions", "takes", "categories", "variants", "validation-errors", "conflict-error")) {
            val body = assertNotNull(javaClass.getResourceAsStream("/contracts/$name.json"))
                .bufferedReader().use { it.readText() }
            assertEquals(JsonApiJson.parseToJsonElement(body),
                JsonApiJson.encodeToJsonElement(JsonApiJson.decodeFromString<JsonApiDocument>(body)), name)
        }
    }

    @Test
    fun contributionMapperUsesSharedWireFieldsAndAnExplicitUnprocessedValue() {
        val id = assertNotNull(ContributionId.parse("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee").getOrNull())
        val take = Take(
            assertNotNull(TakeNumber.of(1).getOrNull()),
            assertNotNull(Sha256.fromHex("ab".repeat(32)).getOrNull()),
            48_044, 500, 48_000, -15.5, false, Instant.parse("2026-12-07T23:15:05Z"), TakeStyle.NORMAL,
        )
        val contribution = Contribution(id, 15, draft(), ContributionStatus.SUBMITTED, 4, listOf(take), Instant.EPOCH, Instant.EPOCH, null)
        val document = contribution.document(includeTakes = true)
        val typed = JsonApiJson.decodeFromJsonElement<ResourceObject<ContributionAttributes>>(assertNotNull(document.data))
        assertEquals("contributions", typed.type)
        assertEquals("REG-000015", typed.attributes?.publicCode)
        assertEquals(id.value + "-1", document.included?.single()?.id)
        val attributes = assertNotNull(document.included?.single()?.attributes)
        assertEquals(JsonNull, attributes["cleaned"])
        assertEquals(JsonPrimitive("NORMAL"), attributes["style"])
    }
}
