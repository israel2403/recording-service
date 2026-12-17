package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.recording.ports.EventPublisher
import mx.edu.orizaba.nahuatlcorpus.recording.ports.PendingEvent
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord

class KafkaEventPublisher(
    private val producer: Producer<String, String>,
    private val topic: String,
) : EventPublisher {
    override fun publish(event: PendingEvent) {
        val value = event.event
        val envelope = buildJsonObject {
            put("eventId", value.eventId)
            put("type", value.type)
            put("version", value.version)
            put("occurredAt", value.occurredAt)
            put("data", value.data)
        }
        val record = ProducerRecord(topic, event.aggregateId.toString(), envelope.toString())
        record.headers().add("eventId", value.eventId.toByteArray()).add("type", value.type.toByteArray())
        try {
            producer.send(record).get()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
    }
}
