package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer

class OutboxMigrationIT {
    @Test
    fun replaysExistingContributionsAndTheirTakesInOrder() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            postgres.start()
            val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            fun migration() = Flyway.configure().dataSource(source)
                .schemas("recording_service").defaultSchema("recording_service")
            migration().target("4").load().migrate()
            val jdbc = JdbcClient.create(source)
            val owner = UUID.randomUUID()
            val receiving = UUID.randomUUID()
            val submitted = UUID.randomUUID()

            fun seed(id: UUID, code: Int, status: String, count: Int) {
                jdbc.sql("""
                    INSERT INTO recording_service.contributions (
                      id, contributor_id, public_code, kind, nahuatl_text, nahuatl_normalized,
                      translation_state, category_code, variant_code, status, version, created_at, updated_at
                    ) VALUES (
                      :id, :owner, :code, 'WORD', 'Atl', :normalized, 'PENDING', 'naturaleza',
                      'zongolica-ver', :status, :version, '2026-12-07 12:00:00Z', '2026-12-07 13:00:00Z'
                    )
                """).param("id", id).param("owner", owner).param("code", code).param("normalized", "atl-$code")
                    .param("status", status).param("version", count + if (status == "SUBMITTED") 1 else 0).update()
                val styles = listOf("NORMAL", "SLOWER", "EXPRESSIVE")
                for (number in count downTo 1) jdbc.sql("""
                    INSERT INTO recording_service.takes (contribution_id, number, sha256, size_bytes,
                      duration_ms, sample_rate, peak_dbfs, clipped, uploaded_at, style)
                    VALUES (:id, :number, :digest, 32044, 333, 48000, -12, false, '2026-12-07 12:30:00Z', :style)
                """).param("id", id).param("number", number).param("digest", ByteArray(32) { number.toByte() })
                    .param("style", styles[number - 1]).update()
            }
            // Same created_at, and inserts reversed to exercise the public_code tie breaker.
            seed(submitted, 2, "SUBMITTED", 3)
            seed(receiving, 1, "RECEIVING", 2)
            migration().load().migrate()
            val events = JdbcOutbox(jdbc).unpublished(500).map { it.event }
            assertEquals((1L..8L).toList(), events.map { it.seq })
            assertEquals(8, events.map { UUID.fromString(it.eventId) }.toSet().size)
            assertTrue(events.all { it.version == 1 })
            assertEquals(listOf("ContributionAnnounced", "TakeStored", "TakeStored",
                "ContributionAnnounced", "TakeStored", "TakeStored", "TakeStored", "ContributionSubmitted"),
                events.map { it.type })
            assertEquals(JsonPrimitive(receiving.toString()), events[0].data["id"])
            assertEquals(JsonPrimitive(submitted.toString()), events[3].data["id"])
            assertEquals(JsonPrimitive(owner.toString()), events[0].data["contributorId"])
            assertEquals(JsonNull, events[0].data["contributorName"])
            assertEquals(JsonNull, events[0].data["recordedAt"])
            assertEquals(Instant.parse("2026-12-07T12:00:00Z"), Instant.parse(events[0].occurredAt))
            assertEquals(listOf(1, 2, 1, 2, 3).map(::JsonPrimitive),
                events.filter { it.type == "TakeStored" }.map { it.data["number"] })
            assertEquals(JsonPrimitive("01".repeat(32)), events[1].data["sha256"])
            assertEquals(JsonPrimitive("EXPRESSIVE"), events[6].data["style"])
            assertEquals(JsonPrimitive(4), events.last().data["version"])
            assertEquals(JsonPrimitive(submitted.toString()), events.last().data["contributionId"])
            assertEquals(Instant.parse("2026-12-07T13:00:00Z"), Instant.parse(events.last().occurredAt))
        }
    }
}
