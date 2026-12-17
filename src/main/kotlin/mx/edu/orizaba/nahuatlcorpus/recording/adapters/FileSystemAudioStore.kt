package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioContent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioStore
import mx.edu.orizaba.nahuatlcorpus.recording.ports.StagedAudio
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256

class FileSystemAudioStore(private val root: Path, maxBytes: Int = MAX_TAKE_BYTES) : AudioStore {
    private val staging = AudioStaging(root.resolve(".incoming"), maxBytes)

    override fun stage(input: InputStream, expected: Sha256): RecordingResult<StagedAudio> =
        staging.stage(input, expected, ::publish)

    override fun original(digest: Sha256): AudioContent? {
        val file = root.resolve(audioKey(digest))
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

    private fun publish(path: Path, digest: Sha256, size: Long) {
        val destination = root.resolve(audioKey(digest))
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
}
