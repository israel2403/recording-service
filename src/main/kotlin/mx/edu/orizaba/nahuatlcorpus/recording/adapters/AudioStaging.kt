package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlinx.io.asSource
import kotlinx.io.buffered
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.domain.failure
import mx.edu.orizaba.nahuatlcorpus.recording.ports.StagedAudio
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

internal class AudioStaging(private val incoming: Path, private val maxBytes: Int) {
    init {
        require(maxBytes in 1..MAX_TAKE_BYTES)
    }

    fun stage(input: InputStream, expected: Sha256, publish: (Path, Sha256, Long) -> Unit): RecordingResult<StagedAudio> {
        Files.createDirectories(
            incoming,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
        )
        val path = Files.createTempFile(incoming, "upload-", ".wav")
        var retained = false
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var size = 0L
            Files.newOutputStream(path).use { output ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = try {
                        input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - size + 1).toInt())
                    } catch (_: IOException) {
                        return failure(ErrorCode.AUDIO_CORRUPT)
                    }
                    if (count < 0) break
                    size += count
                    if (size > maxBytes) return failure(ErrorCode.REQUEST_TOO_LARGE)
                    hash.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            val digest = requireNotNull(Sha256.fromBytes(hash.digest()).getOrNull())
            if (digest != expected) return failure(
                ErrorCode.DIGEST_MISMATCH, ErrorSource(header = "Content-Digest"),
            )
            retained = true
            return Outcome.Success(TemporaryAudio(path, digest, size, publish))
        } finally {
            if (!retained) Files.deleteIfExists(path)
        }
    }

    private class TemporaryAudio(
        private val path: Path, override val digest: Sha256, override val size: Long,
        private val publish: (Path, Sha256, Long) -> Unit,
    ) : StagedAudio {
        override fun open(): InputStream = Files.newInputStream(path)
        override fun publish() = publish(path, digest, size)
        override fun close() {
            Files.deleteIfExists(path)
        }
    }
}

internal fun audioKey(digest: Sha256): String {
    val hex = digest.toHex()
    return "original/${hex.take(2)}/${hex.substring(2, 4)}/$hex.wav"
}

internal fun sha256(input: InputStream): Sha256 =
    input.asSource().buffered().use { source ->
        Sha256.compute(source).getOrNull() ?: throw IOException("Could not hash audio")
    }
