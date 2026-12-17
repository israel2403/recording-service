package mx.edu.orizaba.nahuatlcorpus.recording.config

import java.nio.file.Path
import java.util.Properties
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.AudioMigration
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.MigrationCounts
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.S3AudioStore
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource

// Registered explicitly by the migration launcher, outside normal component scanning.
@Import(S3AudioConfiguration::class)
internal class AudioMigrationConfiguration {
    @Bean
    fun audioMigration(
        s3: S3AudioStore,
        properties: RecordingProperties,
        @Value("\${spring.datasource.url}") url: String,
        @Value("\${spring.datasource.username}") user: String,
        @Value("\${spring.datasource.password}") password: String,
    ): AudioMigration {
        val source = DriverManagerDataSource(url, user, password).apply {
            setConnectionProperties(Properties().apply {
                setProperty("readOnly", "true")
                setProperty("readOnlyMode", "always")
            })
        }
        return AudioMigration(Path.of(properties.storageRoot), s3, JdbcClient.create(source), properties.maxTakeBytes)
    }
}

internal fun runAudioMigration(direction: String): Int {
    val counts = MigrationCounts()
    var errors = 0
    try {
        require(direction == "to-s3" || direction == "to-filesystem")
        SpringApplicationBuilder(AudioMigrationConfiguration::class.java)
            .web(WebApplicationType.NONE)
            .logStartupInfo(false)
            .run("--recording.audio.backend=s3", "--spring.main.banner-mode=off", "--logging.level.root=OFF")
            .use { context ->
                val migration = context.getBean(AudioMigration::class.java)
                if (direction == "to-s3") migration.upload(counts) else migration.restore(counts)
            }
    } catch (error: Exception) {
        errors++
        // Class names only: messages can carry connection details.
        val chain = generateSequence<Throwable>(error) { it.cause }.take(5).joinToString(" <- ") { it.javaClass.name }
        System.err.println("audio migration failed: $chain")
    }
    val copyCount = if (direction == "to-filesystem") "restored" else "uploaded"
    val missingCount = if (direction == "to-filesystem") "missing_in_s3" else "missing_in_bucket"
    println("files_seen=${counts.filesSeen} $copyCount=${counts.copied} already_present=${counts.alreadyPresent} " +
        "mismatched=${counts.mismatched} $missingCount=${counts.missing} errors=$errors")
    return if (errors == 0 && counts.mismatched == 0L && counts.missing == 0L) 0 else 1
}
