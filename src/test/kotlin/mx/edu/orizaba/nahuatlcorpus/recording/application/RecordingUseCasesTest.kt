package mx.edu.orizaba.nahuatlcorpus.recording.application

import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import java.nio.file.Path
import java.time.Clock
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
    private val transactions = object : Transactions {
        override fun <T : Any> run(block: () -> T) = block()
    }
    private val create = CreateContribution(repository, repository, transactions)
    private val submit = SubmitContribution(repository, transactions)
    private val delete = DeleteContribution(repository, transactions)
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
    }

    @Test
    fun verifiesWavReplaysSameDigestAndSubmitsOnlyOnce() {
        create(actor, contribution, draft())
        val original = FileSystemAudioStore(root)
        val upload = UploadTake(repository, original, transactions, Clock.systemUTC())
        fun take(index: Int, bytes: ByteArray) = upload(actor, contribution, number(index), digest(bytes), bytes.inputStream())
        assertEquals(ErrorCode.AUDIO_TOO_SHORT, take(1, wav(frames = 14_399)).problem().code)
        assertEquals(ErrorCode.AUDIO_CORRUPT, take(1, wav().dropLast(1).toByteArray()).problem().code)
        assertEquals(ErrorCode.AUDIO_SILENT, take(1, wav(0)).problem().code)
        val bytes = wav(1024)
        val first = take(1, bytes)
        assertIs<Outcome.Success<Take>>(first)
        assertEquals(first, take(1, bytes))
        assertEquals(JsonPrimitive(1), take(2, bytes).problem().meta?.get("sameAs"))
        assertIs<Outcome.Success<Take>>(take(2, wav(2048)))
        assertIs<Outcome.Success<Take>>(take(3, wav(4096)))
        val submitted = assertNotNull(submit(actor, contribution, 3).getOrNull())
        assertEquals(ContributionStatus.SUBMITTED, submitted.status)
        assertEquals(submitted, submit(actor, contribution, 3).getOrNull())
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, delete(actor, contribution).problem().code)
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, take(1, wav(3072)).problem().code)
        assertTrue(submitted.takes.all { original.original(it.digest) != null })
        assertEquals(listOf("CREATED", "TAKE_UPLOADED", "TAKE_UPLOADED", "TAKE_UPLOADED", "SUBMITTED"), repository.events)
    }

    @Test
    fun storesEachTakeWithTheStyleFixedForItsNumber() {
        create(actor, contribution, draft())
        val upload = UploadTake(repository, FileSystemAudioStore(root), transactions, Clock.systemUTC())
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

        override fun idExists(id: ContributionId) = id in rows

        override fun findExpression(owner: UserId, normalized: String, variant: String) =
            rows.values.find {
                it.owner == owner && it.normalized == normalized && it.record.draft.fields.variantCode == variant
            }?.record?.id

        override fun insert(owner: UserId, id: ContributionId, draft: Draft, normalized: String): Boolean {
            if (idExists(id) || findExpression(owner, normalized, requireNotNull(draft.fields.variantCode)) != null) {
                return false
            }
            rows[id] = Row(owner, normalized, Contribution(id, rows.size + 1L, draft,
                ContributionStatus.RECEIVING, 0, emptyList()))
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
