package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import mx.edu.orizaba.nahuatlcorpus.recording.digest
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.recording.wav
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.junit.jupiter.api.io.TempDir

class FileSystemAudioStoreTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun publishesAtomicallyAndRetainsImmutableOriginalAcrossRetries() {
        val bytes = wav()
        val hash = digest(bytes)
        val store = FileSystemAudioStore(root)
        val hex = hash.toHex()
        val locator = root.resolve("original/${hex.take(2)}/${hex.substring(2, 4)}/$hex.wav")
        repeat(2) {
            assertNotNull(store.stage(bytes.inputStream(), hash).getOrNull()).use { staged ->
                assertEquals(bytes.size.toLong(), staged.size)
                if (it == 0) assertFalse(Files.exists(locator))
                staged.publish()
            }
        }
        assertEquals("r--r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(locator)))
        assertContentEquals(bytes.copyOfRange(44, bytes.size),
            assertNotNull(store.original(hash)).open(44).use { it.readAllBytes() })
        Files.list(root.resolve(".incoming")).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun rejectsMismatchAndOverflowAndCleansUpStagingFiles() {
        val bytes = ByteArray(256)
        val store = FileSystemAudioStore(root, maxBytes = 256)
        val hash = digest(bytes)
        val mismatch = assertIs<Outcome.Failure<List<Problem>>>(store.stage(ByteArray(128).inputStream(), hash))
        val large = assertIs<Outcome.Failure<List<Problem>>>(store.stage(ByteArray(257).inputStream(), hash))
        assertEquals(ErrorCode.DIGEST_MISMATCH, mismatch.error.single().code)
        assertEquals(ErrorCode.REQUEST_TOO_LARGE, large.error.single().code)
        Files.list(root.resolve(".incoming")).use { assertEquals(0L, it.count()) }
    }
}
