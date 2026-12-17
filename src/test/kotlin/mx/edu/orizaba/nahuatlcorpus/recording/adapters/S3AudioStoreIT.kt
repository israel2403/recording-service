package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import mx.edu.orizaba.nahuatlcorpus.recording.digest
import mx.edu.orizaba.nahuatlcorpus.recording.integration.SeaweedAudioFixture
import mx.edu.orizaba.nahuatlcorpus.recording.wav
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest

class S3AudioStoreIT {
    @TempDir lateinit var root: Path

    @Test
    fun uploadsDeduplicatesAndStreamsRanges() {
        SeaweedAudioFixture().use { seaweed ->
            seaweed.start()
            seaweed.client().use { client ->
                val store = S3AudioStore(client, SeaweedAudioFixture.bucket, root)
                val bytes = wav()
                val hash = digest(bytes)
                assertNull(store.original(hash))
                repeat(2) {
                    assertNotNull(store.stage(bytes.inputStream(), hash).getOrNull()).use { it.publish() }
                }
                val versions = client.listObjectVersions(
                    ListObjectVersionsRequest.builder().bucket(SeaweedAudioFixture.bucket).prefix(audioKey(hash)).build(),
                )
                assertEquals(1, versions.versions().size)
                val original = assertNotNull(store.original(hash))
                assertEquals(bytes.size.toLong(), original.size)
                for (offset in listOf(0, 44, bytes.size - 1, bytes.size)) {
                    assertContentEquals(bytes.copyOfRange(offset, bytes.size), original.open(offset.toLong()).use { it.readAllBytes() })
                }
            }
        }
    }

    @Test
    fun migratesChecksReferencesAndRestoresMissingLocalFiles() {
        SeaweedAudioFixture().use { seaweed ->
            seaweed.start()
            PostgreSQLContainer("postgres:17-alpine").use { postgres ->
                postgres.start()
                seaweed.client().use { client ->
                    val db = JdbcClient.create(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
                    db.sql("CREATE SCHEMA recording_service").update()
                    db.sql("CREATE TABLE recording_service.takes (sha256 bytea NOT NULL)").update()
                    val bytes = wav()
                    val hash = digest(bytes)
                    val missing = digest(wav(4096))
                    db.sql("INSERT INTO recording_service.takes VALUES (:present), (:missing), (:missing)")
                        .param("present", hash.toByteArray()).param("missing", missing.toByteArray()).update()
                    val validPath = root.resolve(audioKey(hash))
                    Files.createDirectories(validPath.parent)
                    Files.write(validPath, bytes)
                    val bad = root.resolve(audioKey(digest(byteArrayOf(7))))
                    Files.createDirectories(bad.parent)
                    Files.write(bad, byteArrayOf(8))

                    val store = S3AudioStore(client, SeaweedAudioFixture.bucket, root.resolve("tmp"))
                    val migration = AudioMigration(root, store, db, MAX_TAKE_BYTES)
                    MigrationCounts().also {
                        migration.upload(it)
                        assertEquals(2L, it.filesSeen)
                        assertEquals(1L, it.copied)
                        assertEquals(1L, it.mismatched)
                        assertEquals(1L, it.missing)
                    }
                    MigrationCounts().also {
                        migration.upload(it)
                        assertEquals(0L, it.copied)
                        assertEquals(1L, it.alreadyPresent)
                    }
                    Files.delete(validPath)
                    MigrationCounts().also {
                        migration.restore(it)
                        assertEquals(1L, it.copied)
                        assertEquals(1L, it.missing)
                        assertContentEquals(bytes, Files.readAllBytes(validPath))
                    }
                }
            }
        }
    }
}
