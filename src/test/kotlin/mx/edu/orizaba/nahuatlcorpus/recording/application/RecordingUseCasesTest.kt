package mx.edu.orizaba.nahuatlcorpus.recording.application

import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Outbox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.FileSystemAudioStore
import mx.edu.orizaba.nahuatlcorpus.recording.digest
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.CatalogEntry
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Draft
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.recording.draft
import mx.edu.orizaba.nahuatlcorpus.recording.id
import mx.edu.orizaba.nahuatlcorpus.recording.owner
import mx.edu.orizaba.nahuatlcorpus.recording.ports.CatalogRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.ContributionRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.recording.wav
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.junit.jupiter.api.io.TempDir

class RecordingUseCasesTest {
    @TempDir
    lateinit var root: Path
    private val repository = FakeRepository()
    private var inTransaction = false
    private val published = mutableListOf<Triple<String, ContributionId, JsonObject>>()
    private val outbox = Outbox { type, id, payload ->
        assertTrue(inTransaction)
        published += Triple(type, id, payload)
    }
    private val transactions = object : Transactions {
        override fun <T : Any> run(block: () -> T): T {
            inTransaction = true
            try { return block() } finally { inTransaction = false }
        }
    }
    private val create = CreateContribution(repository, repository, transactions, outbox)
    private val submit = SubmitContribution(repository, transactions, outbox)
    private val delete = DeleteContribution(repository, transactions, outbox)
    private val actor = owner()
    private val contribution = id()

    @Test
    fun detectsSameIdDifferentContentAndNormalizedDuplicatesWithoutLeakingAnotherOwner() {
        assertIs<Outcome.Success<Contribution>>(create(actor, contribution, draft()))
        assertEquals(JsonPrimitive(true), create(actor, contribution, draft()).problem().meta?.get("sameContent"))
        assertEquals(JsonPrimitive(false),
            create(actor, contribution, draft("Another")).problem().meta?.get("sameContent"))
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, create(owner(), contribution, draft()).problem().code)
        val duplicate = create(actor, id(), draft(" ĀTL ")).problem()
        assertEquals(ErrorCode.DUPLICATE_EXPRESSION, duplicate.code)
        assertEquals(JsonPrimitive(contribution.value), duplicate.meta?.get("existingContributionId"))
        assertIs<Outcome.Success<Contribution>>(create(actor, id(), draft("Atl")))
        assertIs<Outcome.Success<Contribution>>(create(owner(), id(), draft()))
        assertEquals(List(3) { "ContributionAnnounced" }, published.map { it.first })
        assertEquals(JsonNull, published.first().third["contributorName"])
    }

    @Test
    fun validatesCatalogAndReportsMissingTakesAndStateConflicts() {
        val original = draft()
        val invalid = original.copy(fields = original.fields.copy(categoryCode = "bad", variantCode = "bad"))
        val errors = assertIs<Outcome.Failure<List<Problem>>>(create(actor, contribution, invalid)).error
        assertEquals(listOf(ErrorCode.UNKNOWN_CATEGORY, ErrorCode.UNKNOWN_VARIANT), errors.map { it.code })
        create(actor, contribution, original)
        assertEquals(ErrorCode.VERSION_CONFLICT, submit(actor, contribution, 10).problem().code)
        assertEquals(ErrorCode.TAKES_INCOMPLETE, submit(actor, contribution, 0).problem().code)
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, delete(owner(), contribution).problem().code)
        assertEquals(Outcome.Success(Unit), delete(actor, contribution))
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, submit(actor, contribution, 0).problem().code)
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, delete(actor, contribution).problem().code)
        assertEquals(listOf("ContributionAnnounced", "ContributionDeleted"), published.map { it.first })
        assertEquals(JsonObject(mapOf("contributionId" to JsonPrimitive(contribution.value))), published.last().third)
    }

    @Test
    fun verifiesWavReplaysSameDigestAndSubmitsOnlyOnce() {
        create(actor, contribution, draft(), "  Ana López  ")
        val original = FileSystemAudioStore(root)
        val upload = UploadTake(repository, original, transactions, Clock.systemUTC(), outbox)
        fun take(index: Int, bytes: ByteArray) = upload(actor, contribution, number(index), digest(bytes), bytes.inputStream())
        assertEquals(ErrorCode.AUDIO_TOO_SHORT, take(1, wav(frames = 14_399)).problem().code)
        assertEquals(ErrorCode.AUDIO_CORRUPT, take(1, wav().dropLast(1).toByteArray()).problem().code)
        assertEquals(ErrorCode.AUDIO_SILENT, take(1, wav(0)).problem().code)
        val bytes = wav(1024)
        val first = take(1, bytes)
        val stored = assertIs<Outcome.Success<Take>>(first).value
        assertEquals(first, take(1, bytes))
        assertEquals(JsonPrimitive(1), take(2, bytes).problem().meta?.get("sameAs"))
        assertIs<Outcome.Success<Take>>(take(2, wav(2048)))
        assertIs<Outcome.Success<Take>>(take(3, wav(4096)))
        val submitted = assertNotNull(submit(actor, contribution, 3).getOrNull())
        assertEquals(ContributionStatus.SUBMITTED, submitted.status)
        assertEquals(submitted, submit(actor, contribution, 3).getOrNull())
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, delete(actor, contribution).problem().code)
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, take(1, wav(3072)).problem().code)
        assertEquals(listOf("ContributionAnnounced", "TakeStored", "TakeStored", "TakeStored", "ContributionSubmitted"),
            published.map { it.first })
        assertTrue(published.all { it.second == contribution })
        val announcement = published.first().third
        assertEquals(JsonPrimitive("Ana López"), announcement["contributorName"])
        assertEquals(JsonPrimitive(actor.value), announcement["contributorId"])
        assertEquals(JsonPrimitive(contribution.value), announcement["id"])
        assertEquals(JsonPrimitive(1), announcement["publicCode"])
        assertEquals(JsonNull, announcement["knownWord"])
        assertEquals(JsonPrimitive(draft().recordedAt.toString()), announcement["recordedAt"])
        assertEquals(JsonObject(mapOf(
            "contributionId" to JsonPrimitive(contribution.value), "number" to JsonPrimitive(1),
            "style" to JsonPrimitive("NORMAL"), "durationMs" to JsonPrimitive(stored.durationMs),
            "sha256" to JsonPrimitive(stored.digest.toHex()), "sizeBytes" to JsonPrimitive(stored.size),
            "sampleRate" to JsonPrimitive(48_000), "peakDbfs" to JsonPrimitive(stored.peakDbfs),
            "clipped" to JsonPrimitive(false), "uploadedAt" to JsonPrimitive(stored.uploadedAt.toString()),
        )), published[1].third)
        assertEquals(JsonObject(mapOf(
            "contributionId" to JsonPrimitive(contribution.value), "version" to JsonPrimitive(4),
            "submittedAt" to JsonPrimitive(submitted.updatedAt.toString()),
        )), published.last().third)
        assertTrue(submitted.takes.all { original.original(it.digest) != null })
        assertEquals(listOf("CREATED", "TAKE_UPLOADED", "TAKE_UPLOADED", "TAKE_UPLOADED", "SUBMITTED"), repository.events)
    }

    @Test
    fun storesEachTakeWithTheStyleFixedForItsNumber() {
        create(actor, contribution, draft())
        val upload = UploadTake(repository, FileSystemAudioStore(root), transactions, Clock.systemUTC(), outbox)
        fun take(index: Int, bytes: ByteArray, style: String?) =
            upload(actor, contribution, number(index), digest(bytes), bytes.inputStream(), style)

        assertEquals(TakeStyle.NORMAL, assertNotNull(take(1, wav(1024), null).getOrNull()).style)
        assertEquals(TakeStyle.SLOWER, assertNotNull(take(2, wav(2048), "SLOWER").getOrNull()).style)
        for (wrong in listOf("NORMAL", "slower", "FAST")) {
            val problem = take(3, wav(4096), wrong).problem()
            assertEquals(ErrorCode.INVALID_VALUE, problem.code)
            assertEquals("style", problem.source?.parameter)
        }
        assertEquals(TakeStyle.EXPRESSIVE, assertNotNull(take(3, wav(4096), "EXPRESSIVE").getOrNull()).style)
        assertEquals(listOf(TakeStyle.NORMAL, TakeStyle.SLOWER, TakeStyle.EXPRESSIVE),
            repository.find(actor, contribution)?.takes?.map { it.style })
    }

    private fun number(value: Int) = requireNotNull(TakeNumber.of(value).getOrNull())
    private fun RecordingResult<*>.problem() = assertIs<Outcome.Failure<List<Problem>>>(this).error.single()

    private class FakeRepository : ContributionRepository, CatalogRepository {
        private data class Row(val owner: UserId, val normalized: String, val record: Contribution)
        private val rows = mutableMapOf<ContributionId, Row>()
        val events = mutableListOf<String>()

        override fun find(owner: UserId, id: ContributionId, lock: Boolean) =
            rows[id]?.takeIf { it.owner == owner }?.record

        override fun findAny(id: ContributionId, lock: Boolean) = rows[id]?.record

        override fun idExists(id: ContributionId) = id in rows

        override fun findExpression(owner: UserId, normalized: String, variant: String) =
            rows.values.find {
                it.owner == owner && it.normalized == normalized && it.record.draft.fields.variantCode == variant
            }?.record?.id

        override fun insert(owner: UserId, id: ContributionId, draft: Draft, normalized: String, contributorName: String?): Boolean {
            if (idExists(id) || findExpression(owner, normalized, requireNotNull(draft.fields.variantCode)) != null) {
                return false
            }
            rows[id] = Row(owner, normalized, Contribution(id, rows.size + 1L, draft,
                ContributionStatus.RECEIVING, 0, emptyList(), Instant.EPOCH, Instant.EPOCH, contributorName))
            return true
        }

        override fun storeTake(id: ContributionId, take: Take) {
            val row = rows.getValue(id)
            rows[id] = row.copy(record = row.record.copy(
                takes = row.record.takes.filterNot { it.number == take.number } + take,
                version = row.record.version + 1,
            ))
        }

        override fun submit(id: ContributionId) {
            val row = rows.getValue(id)
            rows[id] = row.copy(record = row.record.copy(
                status = ContributionStatus.SUBMITTED, version = row.record.version + 1,
            ))
        }

        override fun delete(id: ContributionId) { rows.remove(id) }
        override fun event(id: ContributionId, owner: UserId, event: String, takeNumber: Int?) { events.add(event) }
        override fun list(catalog: Catalog) = emptyList<CatalogEntry>()
        override fun active(catalog: Catalog, code: String) = code == when (catalog) {
            Catalog.CATEGORIES -> "naturaleza"
            Catalog.VARIANTS -> "zongolica-ver"
        }
    }
}
