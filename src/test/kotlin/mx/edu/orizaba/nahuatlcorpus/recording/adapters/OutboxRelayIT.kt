package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.recording.application.OutboxRelay
import mx.edu.orizaba.nahuatlcorpus.recording.config.KafkaRelayConfiguration
import mx.edu.orizaba.nahuatlcorpus.recording.config.KafkaRelaySchedule
import mx.edu.orizaba.nahuatlcorpus.recording.ports.RelayOutbox
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.flywaydb.core.Flyway
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer

class OutboxRelayIT {
    @Test
    fun acknowledgesOrderedHistoryAndReplaysTheSameIdsAfterMarkFailure() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            KafkaContainer("apache/kafka:4.0.0").use { kafka ->
                postgres.start()
                kafka.start()
                assertRelay(postgres, kafka)
            }
        }
    }

    private fun assertRelay(postgres: PostgreSQLContainer, kafka: KafkaContainer) {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        fun flyway() = Flyway.configure().dataSource(source)
            .schemas("recording_service").defaultSchema("recording_service")
        flyway().target("5").load().migrate()
        val db = JdbcClient.create(source)
        val id = UUID.randomUUID()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        db.sql("""
            INSERT INTO recording_service.outbox(event_id, type, aggregate_id, created_at, payload)
            VALUES (:first, 'ContributionAnnounced', :id, '2026-01-01 01:02:03+01', '{"publicCode":42}'),
                   (:second, 'ContributionSubmitted', :id, '2026-01-01 01:03:03+01', '{"version":2}')
        """).param("first", first).param("second", second).param("id", id).update()
        flyway().load().migrate()

        val bootstrap = mapOf("bootstrap.servers" to kafka.bootstrapServers)
        Admin.create(bootstrap).use { it.createTopics(listOf(NewTopic(topic, 3, 1.toShort()))).all().get() }
        val store = JdbcOutbox(db)
        val tx = JdbcTransactions(TransactionTemplate(DataSourceTransactionManager(source)))
        val failing = object : RelayOutbox by store {
            override fun markPublished(sequences: List<Long>) {
                store.markPublished(sequences)
                error("Simulate failure before the database transaction commits")
            }
        }

        val consumerConfig = bootstrap + mapOf(
            "group.id" to "publication-test", "auto.offset.reset" to "earliest", "enable.auto.commit" to false,
        )
        KafkaConsumer(consumerConfig, StringDeserializer(), StringDeserializer()).use { consumer ->
            consumer.subscribe(listOf(topic))
            for (properties in listOf(emptyArray<String>(), arrayOf("recording.kafka.enabled=false"))) {
                ApplicationContextRunner().withUserConfiguration(KafkaRelayConfiguration::class.java)
                    .withPropertyValues(*properties).run { context ->
                        assertNull(context.startupFailure)
                        assertFalse(context.containsBean("kafkaProducer"))
                        assertTrue(context.getBeansOfType(KafkaRelaySchedule::class.java).isEmpty())
                    }
            }
            assertTrue(consumer.poll(Duration.ofSeconds(2)).isEmpty())
            assertEquals(2, store.unpublished(10).size)

            val producerConfig = bootstrap + mapOf("enable.idempotence" to true, "acks" to "all")
            KafkaProducer(producerConfig, StringSerializer(), StringSerializer()).use { producer ->
                val publisher = KafkaEventPublisher(producer, topic)
                OutboxRelay(failing, publisher, tx, 10).publishBatch()
                assertEquals(2, store.unpublished(10).size)
                OutboxRelay(store, publisher, tx, 10).publishBatch()
                assertTrue(store.unpublished(10).isEmpty())
                OutboxRelay(store, publisher, tx, 10).publishBatch()
            }
            val records = mutableListOf<ConsumerRecord<String, String>>()
            val deadline = Instant.now().plusSeconds(20)
            while (records.size < 4 && Instant.now().isBefore(deadline)) {
                records.addAll(consumer.poll(Duration.ofMillis(500)))
            }
            assertEquals(4, records.size)
            assertTrue(consumer.poll(Duration.ofMillis(500)).isEmpty())
            assertTrue(records.all { it.key() == id.toString() && it.partition() == records.first().partition() })
            val envelopes = records.map { Json.decodeFromString<JsonObject>(it.value()) }
            assertEquals(listOf(first, second, first, second).map(UUID::toString),
                envelopes.map { it.getValue("eventId").jsonPrimitive.content })
            assertEquals(envelopes.take(2), envelopes.drop(2))
            assertEquals(
                Json.decodeFromString<JsonObject>("""{
                  "eventId":"$first", "type":"ContributionAnnounced", "version":1,
                  "occurredAt":"2026-01-01T00:02:03Z", "data":{"publicCode":42}
                }"""), envelopes.first(),
            )
            records.zip(envelopes).forEach { (record, envelope) ->
                for (key in listOf("eventId", "type")) {
                    assertEquals(envelope.getValue(key).jsonPrimitive.content, record.headers().lastHeader(key).value().decodeToString())
                }
            }
        }
    }

    private companion object { const val topic = "recording.contributions" }
}
