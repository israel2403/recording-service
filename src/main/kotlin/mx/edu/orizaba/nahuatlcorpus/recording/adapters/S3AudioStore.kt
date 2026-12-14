package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioContent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioStore
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_BYTES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectResponse
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception

class S3AudioStore(
    private val client: S3Client,
    private val bucket: String,
    temporaryRoot: Path,
    maxBytes: Int = MAX_TAKE_BYTES,
) : AudioStore {
    private val staging = AudioStaging(temporaryRoot, maxBytes)

    override fun stage(input: InputStream, expected: Sha256) =
        staging.stage(input, expected) { path, digest, size -> putVerified(path, digest, size) }

    override fun original(digest: Sha256): AudioContent? =
        head(digest)?.let { content(digest, it.contentLength()) }

    // True only when a new object was written. The caller has verified the file's digest.
    internal fun putVerified(path: Path, digest: Sha256, size: Long): Boolean {
        head(digest)?.let {
            verifyExisting(digest, size, it)
            return false
        }
        val request = PutObjectRequest.builder().bucket(bucket).key(audioKey(digest))
            .contentType("audio/wav").metadata(mapOf("sha256" to digest.toHex()))
            .checksumAlgorithm(ChecksumAlgorithm.SHA256)
            .checksumSHA256(digest.toBase64())
            .ifNoneMatch("*").build()
        try {
            client.putObject(request, RequestBody.fromFile(path))
            return true
        } catch (failure: S3Exception) {
            if (failure.statusCode() != 412 && failure.statusCode() != 409) throw storageFailure()
            val existing = head(digest) ?: throw storageFailure()
            verifyExisting(digest, size, existing)
            return false
        } catch (_: SdkException) {
            throw storageFailure()
        }
    }

    private fun verifyExisting(digest: Sha256, size: Long, existing: HeadObjectResponse) {
        if (existing.contentLength() != size) throw AudioDigestConflict()
        val metadata = existing.metadata()["sha256"]
        // Older or manually restored objects can lack digest metadata.
        val sameDigest = if (metadata == null) {
            content(digest, size).open(0).use(::sha256) == digest
        } else {
            metadata == digest.toHex()
        }
        if (!sameDigest) throw AudioDigestConflict()
    }

    private fun head(digest: Sha256): HeadObjectResponse? = try {
        client.headObject(HeadObjectRequest.builder().bucket(bucket).key(audioKey(digest)).build())
    } catch (failure: S3Exception) {
        if (failure.statusCode() == 404) null else throw storageFailure()
    } catch (_: SdkException) {
        throw storageFailure()
    }

    private fun content(digest: Sha256, length: Long): AudioContent = object : AudioContent {
        override val size = length

        override fun open(offset: Long): InputStream {
            require(offset >= 0)
            if (offset > size) throw IOException("Audio offset exceeds object size")
            if (offset == size) return InputStream.nullInputStream()
            val request = GetObjectRequest.builder().bucket(bucket).key(audioKey(digest))
                .range("bytes=$offset-").build()
            val stream = try {
                client.getObject(request)
            } catch (_: SdkException) {
                throw storageFailure()
            }
            if (stream.response().contentRange() != "bytes $offset-${size - 1}/$size") {
                stream.abort()
                throw storageFailure()
            }
            return object : FilterInputStream(stream) {
                private var remaining = size - offset

                override fun read(): Int = super.read().also { if (it >= 0) remaining-- }

                override fun read(buffer: ByteArray, start: Int, count: Int): Int =
                    super.read(buffer, start, count).also { if (it > 0) remaining -= it }

                override fun close() {
                    // Closing an unread Apache response would drain the rest of the object.
                    if (remaining > 0) stream.abort() else stream.close()
                }
            }
        }
    }
}

internal class AudioDigestConflict : IOException("Stored audio does not match its digest")

private fun storageFailure() = IOException("Audio storage I/O failed")
