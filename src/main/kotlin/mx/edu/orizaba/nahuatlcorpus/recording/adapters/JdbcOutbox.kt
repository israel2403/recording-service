package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.recording.ports.EventFeed
import mx.edu.orizaba.nahuatlcorpus.recording.ports.FeedEvent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Outbox
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import org.springframework.jdbc.core.simple.JdbcClient

class JdbcOutbox(private val jdbc: JdbcClient) : Outbox, EventFeed {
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
    """).param("after", seq).param("limit", limit).query { row, _ ->
        FeedEvent(
            seq = row.getLong("seq"),
            eventId = row.getString("event_id"),
            type = row.getString("type"),
            version = 1,
            occurredAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant().toString(),
            data = Json.decodeFromString<JsonObject>(row.getString("payload")),
        )
    }.list()
}
