package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.domain.failure
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioContent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioStore
import mx.edu.orizaba.nahuatlcorpus.recording.ports.StagedAudio
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

class FileSystemAudioStore(private val root: Path, private val maxBytes: Int = MAX_TAKE_BYTES) : AudioStore {
    init {
        require(maxBytes in 1..MAX_TAKE_BYTES)
    }

    override fun stage(input: InputStream, expected: Sha256): RecordingResult<StagedAudio> {
        val incoming = Files.createDirectories(
            root.resolve(".incoming"),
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
            return Outcome.Success(TemporaryAudio(path, digest, size))
        } finally {
            if (!retained) Files.deleteIfExists(path)
        }
    }

    override fun original(digest: Sha256): AudioContent? {
        val file = destination(digest)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        return object : AudioContent {
            override val size = Files.size(file)

            override fun open(offset: Long): InputStream {
                val input = Files.newInputStream(file, NOFOLLOW_LINKS)
                try {
                    input.skipNBytes(offset)
                    return input
                } catch (failure: IOException) {
                    input.close()
                    throw failure
                }
            }
        }
    }

    private fun destination(digest: Sha256): Path {
        val hex = digest.toHex()
        return root.resolve("original").resolve(hex.take(2)).resolve(hex.substring(2, 4)).resolve("$hex.wav")
    }

    private inner class TemporaryAudio(
        private val path: Path, override val digest: Sha256, override val size: Long,
    ) : StagedAudio {
        override fun open(): InputStream = Files.newInputStream(path)

        override fun publish() {
            val destination = destination(digest)
            Files.createDirectories(destination.parent)
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("r--r-----"))
            // Link then unlink on the same volume. ATOMIC_MOVE may replace an existing target.
            try {
                Files.createLink(destination, path)
            } catch (failure: FileAlreadyExistsException) {
                if (!Files.isRegularFile(destination, NOFOLLOW_LINKS) || Files.size(destination) != size) {
                    throw failure
                }
            }
        }

        override fun close() {
            Files.deleteIfExists(path)
        }
    }
}
