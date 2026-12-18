package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mx.edu.orizaba.nahuatlcorpus.recording.RecordingServiceApplicationIT
import mx.edu.orizaba.nahuatlcorpus.recording.digest
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.recording.draft
import mx.edu.orizaba.nahuatlcorpus.recording.id
import mx.edu.orizaba.nahuatlcorpus.recording.owner
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

@SpringBootTest(properties = ["spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost:1/jwks"])
@Import(RecordingServiceApplicationIT.Containers::class)
class JdbcRecordingRepositoryIT {
    @Autowired lateinit var repo: JdbcRecordingRepository
    @Autowired lateinit var transactions: Transactions
    @Autowired lateinit var jdbc: JdbcClient

    @Autowired lateinit var outbox: JdbcOutbox

    @Test
    fun outboxAppendCommitsAndRollsBackWithItsTransaction() {
        val id = id()
        val payload = buildJsonObject { put("contributionId", id.value) }
        fun events() = outbox.unpublished(500).filter { it.aggregateId.toString() == id.value }.map { it.event }
        assertFailsWith<IllegalStateException> {
            transactions.run {
                outbox.append("ContributionDeleted", id, payload)
                error("Synthetic transaction failure")
            }
        }
        assertTrue(events().isEmpty())
        transactions.run { outbox.append("ContributionDeleted", id, payload) }
        val written = events().single()
        assertEquals(payload, written.data)
        assertEquals("ContributionDeleted", written.type)
        assertTrue(written.seq > 0)
        assertEquals(1, written.version)
        assertEquals(listOf(written), events())
    }

    @Test
    fun usesSchemaConstraintsAndKeepsEventsAfterDeletingADraft() {
        val id = id()
        val owner = owner()
        val other = owner()
        val metadata = draft()
        assertTrue(repo.active(Catalog.CATEGORIES, "naturaleza"))
        assertFalse(repo.active(Catalog.VARIANTS, "nonexistent"))
        assertEquals("zongolica-ver", repo.list(Catalog.VARIANTS).first().code)
        transactions.run {
            assertTrue(repo.insert(owner, id, metadata, "ātl"))
            repo.event(id, owner, "CREATED")
            assertFalse(repo.insert(owner, id(), metadata, "ātl"))
            assertFalse(repo.insert(other, id, metadata, "ātl"))
            assertTrue(repo.insert(other, id(), metadata, "ātl"))
        }
        assertEquals(id, repo.findExpression(owner, "ātl", "zongolica-ver"))
        assertNull(repo.find(other, id))
        val record = assertNotNull(repo.find(owner, id))
        assertEquals(metadata, record.draft)
        assertTrue(record.publicCode > 0)
        assertEquals(ContributionStatus.RECEIVING, record.status)
        transactions.run {
            assertNotNull(repo.find(owner, id, lock = true))
            repo.delete(id)
            repo.event(id, owner, "DELETED")
        }
        assertFalse(repo.idExists(id))
        assertEquals(2L, jdbc.sql("""
            SELECT count(*) FROM recording_service.contribution_events WHERE contribution_id = CAST(:id AS uuid)
        """).param("id", id.value).query(Long::class.javaObjectType).single())
    }

    @Test
    fun rollsBackTakeAndVersionOnFailureAndWritesReplacementAndEventTogether() {
        val id = id()
        val owner = owner()
        assertTrue(repo.insert(owner, id, draft(), "ātl"))
        val take = Take(assertNotNull(TakeNumber.of(1).getOrNull()), digest(byteArrayOf(1)),
            32_044, 333, 48_000, -12.0, false, Instant.parse("2026-12-07T23:15:05Z"), TakeStyle.NORMAL)
        assertFailsWith<IllegalStateException> {
            transactions.run {
                assertNotNull(repo.find(owner, id, lock = true))
                repo.storeTake(id, take)
                repo.event(id, owner, "TAKE_UPLOADED", 1)
                error("Synthetic transaction failure")
            }
        }
        assertEquals(0, repo.find(owner, id)?.version)
        assertTrue(repo.find(owner, id)?.takes.orEmpty().isEmpty())
        val replacement = take.copy(digest = digest(byteArrayOf(2)))
        transactions.run {
            assertNotNull(repo.find(owner, id, lock = true))
            repo.storeTake(id, take)
            repo.storeTake(id, replacement)
            repo.event(id, owner, "TAKE_UPLOADED", 1)
            repo.submit(id)
        }
        val result = assertNotNull(repo.find(owner, id))
        assertEquals(listOf(replacement), result.takes)
        assertEquals(3, result.version)
        assertEquals(ContributionStatus.SUBMITTED, result.status)
    }
}
