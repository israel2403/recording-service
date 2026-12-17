package mx.edu.orizaba.nahuatlcorpus.recording.ports

import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId

fun interface Outbox {
    fun append(type: String, aggregateId: ContributionId, payload: JsonObject)
}

interface EventFeed {
    fun after(seq: Long, limit: Int): List<FeedEvent>
}

@Serializable
data class FeedEvent(
    val seq: Long,
    val eventId: String,
    val type: String,
    val version: Int,
    val occurredAt: String,
    val data: JsonObject,
)

data class PendingEvent(val aggregateId: UUID, val event: FeedEvent)

interface RelayOutbox {
    fun tryAcquireRelay(): Boolean
    fun unpublished(limit: Int): List<PendingEvent>
    fun markPublished(sequences: List<Long>)
}

fun interface EventPublisher {
    fun publish(event: PendingEvent)
}
