package mx.edu.orizaba.nahuatlcorpus.recording.config

import mx.edu.orizaba.nahuatlcorpus.recording.adapters.KafkaEventPublisher
import mx.edu.orizaba.nahuatlcorpus.recording.application.OutboxRelay
import mx.edu.orizaba.nahuatlcorpus.recording.ports.RelayOutbox
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

@ConfigurationProperties("recording.kafka")
class KafkaRelayProperties(
    val bootstrap: String,
    val username: String,
    val password: String,
    val caPath: String,
    val topic: String = "recording.contributions",
    val batchSize: Int = 100,
) {
    init {
        require(listOf(bootstrap, username, password, caPath, topic).none(String::isBlank))
        require(batchSize in 1..1000)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "recording.kafka", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(KafkaRelayProperties::class)
class KafkaRelayConfiguration {
    @Bean(destroyMethod = "close")
    fun kafkaProducer(properties: KafkaRelayProperties): KafkaProducer<String, String> = KafkaProducer(
        mapOf(
            "bootstrap.servers" to properties.bootstrap,
            "security.protocol" to "SASL_SSL",
            "sasl.mechanism" to "SCRAM-SHA-512",
            "sasl.jaas.config" to scramLogin(properties.username, properties.password),
            "ssl.truststore.type" to "PEM",
            "ssl.truststore.location" to properties.caPath,
            "enable.idempotence" to true,
            "acks" to "all",
            "max.in.flight.requests.per.connection" to 5,
            "max.block.ms" to 10_000,
            "request.timeout.ms" to 10_000,
            "delivery.timeout.ms" to 30_000,
        ), StringSerializer(), StringSerializer(),
    )

    @Bean
    fun kafkaRelaySchedule(
        properties: KafkaRelayProperties,
        outbox: RelayOutbox,
        producer: KafkaProducer<String, String>,
        transactions: Transactions,
    ) = KafkaRelaySchedule(OutboxRelay(outbox, KafkaEventPublisher(producer, properties.topic), transactions, properties.batchSize))
}

class KafkaRelaySchedule(private val relay: OutboxRelay) {
    // Fixed delay also backs off a failed batch before the next attempt.
    @Scheduled(fixedDelayString = "\${recording.kafka.interval:2s}")
    fun relay() = relay.publishBatch()
}

private fun scramLogin(username: String, password: String): String {
    fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    return "org.apache.kafka.common.security.scram.ScramLoginModule required " +
        "username=${quote(username)} password=${quote(password)};"
}
