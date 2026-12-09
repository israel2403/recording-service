package mx.edu.orizaba.nahuatlcorpus.recording

import java.time.Instant
import java.util.UUID
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Draft
import mx.edu.orizaba.nahuatlcorpus.shared.audio.WavFormat
import mx.edu.orizaba.nahuatlcorpus.shared.audio.WavWriter
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionDraft
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

internal fun id() = requireNotNull(ContributionId.parse(UUID.randomUUID().toString()).getOrNull())
internal fun owner() = requireNotNull(UserId.parse(UUID.randomUUID().toString()).getOrNull())
internal fun draft(text: String = "Ātl") = Draft(
    ContributionDraft(
        ContributionKind.WORD, text, TranslationState.COMPLETE, "Agua",
        categoryCode = "naturaleza", variantCode = "zongolica-ver",
    ),
    Instant.parse("2026-12-07T23:15:05Z"), "Synthetic fixture",
)

internal fun wav(amplitude: Short = 2048, frames: Int = 16_000): ByteArray {
    val sink = Buffer()
    val writer = requireNotNull(WavWriter.start(WavFormat(48_000), sink) { header ->
        sink.skip(44)
        val pcm = sink.readByteArray()
        sink.write(header)
        sink.write(pcm)
        Outcome.Success(Unit)
    }.getOrNull())
    check(writer.appendFrames(ShortArray(frames) { amplitude }) is Outcome.Success)
    check(writer.finish() is Outcome.Success)
    return sink.readByteArray()
}

internal fun digest(bytes: ByteArray): Sha256 = requireNotNull(
    Sha256.compute(Buffer().apply { write(bytes) }).getOrNull(),
)
