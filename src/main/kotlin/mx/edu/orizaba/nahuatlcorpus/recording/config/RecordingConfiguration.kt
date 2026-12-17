package mx.edu.orizaba.nahuatlcorpus.recording.config

import java.nio.file.Path
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.JdbcOutbox
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Outbox
import java.time.Clock
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.FileSystemAudioStore
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.JdbcRecordingRepository
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.recording.application.CreateContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.DeleteContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.GetContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.GetTakeAudio
import mx.edu.orizaba.nahuatlcorpus.recording.application.ListCatalog
import mx.edu.orizaba.nahuatlcorpus.recording.application.SubmitContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.UploadTake
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioStore
import mx.edu.orizaba.nahuatlcorpus.recording.ports.CatalogRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.ContributionRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_MS
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@ConfigurationProperties("recording")
data class RecordingProperties(
    val storageRoot: String = "/var/lib/recordings",
    val maxTakeBytes: Int = MAX_TAKE_BYTES,
    val maxDurationMs: Int = MAX_TAKE_MS,
)

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RecordingProperties::class)
class RecordingConfiguration {
    @Bean
    fun recordingRepository(jdbc: JdbcClient) = JdbcRecordingRepository(jdbc)

    @Bean
    fun outbox(jdbc: JdbcClient) = JdbcOutbox(jdbc)

    @Bean
    fun transactions(manager: PlatformTransactionManager): Transactions = JdbcTransactions(TransactionTemplate(manager))

    @Bean
    @ConditionalOnProperty(prefix = "recording.audio", name = ["backend"], havingValue = "filesystem", matchIfMissing = true)
    fun audioStore(properties: RecordingProperties): AudioStore =
        FileSystemAudioStore(Path.of(properties.storageRoot), properties.maxTakeBytes)

    @Bean
    fun createContribution(repo: ContributionRepository, catalog: CatalogRepository, tx: Transactions, outbox: Outbox) =
        CreateContribution(repo, catalog, tx, outbox)

    @Bean
    fun getContribution(repo: ContributionRepository, tx: Transactions) = GetContribution(repo, tx)

    @Bean
    fun submitContribution(repo: ContributionRepository, tx: Transactions, outbox: Outbox) = SubmitContribution(repo, tx, outbox)

    @Bean
    fun deleteContribution(repo: ContributionRepository, tx: Transactions, outbox: Outbox) = DeleteContribution(repo, tx, outbox)

    @Bean
    fun listCatalog(repo: CatalogRepository) = ListCatalog(repo)

    @Bean
    fun uploadTake(repo: ContributionRepository, audio: AudioStore, tx: Transactions, properties: RecordingProperties, outbox: Outbox) =
        UploadTake(repo, audio, tx, Clock.systemUTC(), outbox, properties.maxDurationMs)

    @Bean
    fun getTakeAudio(repo: ContributionRepository, audio: AudioStore, tx: Transactions) = GetTakeAudio(repo, audio, tx)
}
