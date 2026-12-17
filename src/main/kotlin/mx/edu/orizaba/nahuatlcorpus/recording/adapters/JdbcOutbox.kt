package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.recording.ports.EventFeed
import mx.edu.orizaba.nahuatlcorpus.recording.ports.FeedEvent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Outbox
import mx.edu.orizaba.nahuatlcorpus.recording.ports.PendingEvent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.RelayOutbox
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import org.springframework.jdbc.core.simple.JdbcClient

class JdbcOutbox(private val jdbc: JdbcClient) : Outbox, EventFeed, RelayOutbox {
    override fun append(type: String, aggregateId: ContributionId, payload: JsonObject) {
        // Serialize allocation through commit so paging cannot skip a lower, uncommitted sequence.
        // This lock is compatible with the feed's plain SELECT.
        jdbc.sql("LOCK TABLE recording_service.outbox IN SHARE ROW EXCLUSIVE MODE").update()
        jdbc.sql("""
            INSERT INTO recording_service.outbox (event_id, type, aggregate_id, payload)
            VALUES (:eventId, :type, :aggregateId, CAST(:payload AS jsonb))
        """).param("eventId", UUID.randomUUID()).param("type", type)
            .param("aggregateId", UUID.fromString(aggregateId.value)).param("payload", payload.toString()).update()
    }

    override fun after(seq: Long, limit: Int): List<FeedEvent> = jdbc.sql("""
        SELECT seq, event_id, type, payload, created_at
        FROM recording_service.outbox WHERE seq > :after ORDER BY seq LIMIT :limit
    """).param("after", seq).param("limit", limit).query { row, _ -> event(row) }.list()

    override fun tryAcquireRelay(): Boolean =
        // Serialize relays across replicas without blocking appenders during sends.
        jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext('recording_service.outbox.relay')::bigint)")
            .query(Boolean::class.javaObjectType).single()

    override fun unpublished(limit: Int): List<PendingEvent> = jdbc.sql("""
        SELECT seq, event_id, type, aggregate_id, payload, created_at
        FROM recording_service.outbox WHERE published_at IS NULL ORDER BY seq LIMIT :limit
    """).param("limit", limit).query { row, _ ->
        PendingEvent(row.getObject("aggregate_id", UUID::class.java), event(row))
    }.list()

    override fun markPublished(sequences: List<Long>) {
        val updated = jdbc.sql("""
            UPDATE recording_service.outbox SET published_at = clock_timestamp()
            WHERE published_at IS NULL AND seq IN (:sequences)
        """).param("sequences", sequences).update()
        check(updated == sequences.size)
    }

    private fun event(row: ResultSet) = FeedEvent(
        seq = row.getLong("seq"),
        eventId = row.getString("event_id"),
        type = row.getString("type"),
        version = 1,
        occurredAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant().toString(),
        data = Json.decodeFromString<JsonObject>(row.getString("payload")),
    )
}
