package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.springframework.jdbc.core.simple.JdbcClient

internal class AudioMigration(
    private val root: Path,
    private val s3: S3AudioStore,
    private val db: JdbcClient,
    private val maxBytes: Int,
) {
    fun upload(counts: MigrationCounts) {
        val original = root.resolve("original")
        if (!Files.notExists(original, NOFOLLOW_LINKS)) {
            Files.walk(original).use { files ->
                files.filter { !Files.isDirectory(it, NOFOLLOW_LINKS) }.forEach { path ->
                    counts.filesSeen++
                    val digest = Sha256.fromHex(path.fileName.toString().removeSuffix(".wav")).getOrNull()
                    if (digest == null || path != root.resolve(audioKey(digest)) ||
                        !Files.isRegularFile(path, NOFOLLOW_LINKS) || fileDigest(path) != digest
                    ) {
                        counts.mismatched++
                    } else {
                        try {
                            if (s3.putVerified(path, digest, Files.size(path))) counts.copied++ else counts.alreadyPresent++
                        } catch (_: AudioDigestConflict) {
                            counts.mismatched++
                        }
                    }
                }
            }
        }
        eachRequired { digest -> if (s3.original(digest) == null) counts.missing++ }
    }

    // Explicit rollback mode. The database and bucket are read-only in this direction.
    fun restore(counts: MigrationCounts) {
        val filesystem = FileSystemAudioStore(root, maxBytes)
        eachRequired { digest ->
            counts.filesSeen++
            val destination = root.resolve(audioKey(digest))
            if (!Files.notExists(destination, NOFOLLOW_LINKS)) {
                if (Files.isRegularFile(destination, NOFOLLOW_LINKS) && fileDigest(destination) == digest) {
                    counts.alreadyPresent++
                } else {
                    counts.mismatched++
                }
                return@eachRequired
            }
            val source = s3.original(digest)
            if (source == null) {
                counts.missing++
                return@eachRequired
            }
            val staged = source.open(0).use { filesystem.stage(it, digest).getOrNull() }
            if (staged == null) {
                counts.mismatched++
            } else {
                staged.use { it.publish() }
                counts.copied++
            }
        }
    }

    private fun eachRequired(action: (Sha256) -> Unit) {
        db.sql("SELECT DISTINCT sha256 FROM recording_service.takes")
            .query { row, _ -> Sha256.fromBytes(row.getBytes("sha256")).getOrNull()
                ?: throw IOException("Invalid stored audio digest") }
            .stream().use { rows -> rows.forEach(action) }
    }

    private fun fileDigest(path: Path): Sha256 = Files.newInputStream(path, NOFOLLOW_LINKS).use(::sha256)
}

internal class MigrationCounts {
    var filesSeen = 0L
    var copied = 0L
    var alreadyPresent = 0L
    var mismatched = 0L
    var missing = 0L
}
