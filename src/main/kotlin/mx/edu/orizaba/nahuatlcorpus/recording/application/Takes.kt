package mx.edu.orizaba.nahuatlcorpus.recording.application

import java.io.InputStream
import java.time.Clock
import java.time.temporal.ChronoUnit
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.io.readShortLe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.recording.domain.failure
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioContent
import mx.edu.orizaba.nahuatlcorpus.recording.ports.AudioStore
import mx.edu.orizaba.nahuatlcorpus.recording.ports.ContributionRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.StagedAudio
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Outbox
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Reader
import mx.edu.orizaba.nahuatlcorpus.shared.audio.WavParser
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_MS
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MIN_TAKE_MS
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.dsp.AudioMetrics
import mx.edu.orizaba.nahuatlcorpus.shared.dsp.Pcm16
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome

class UploadTake(
    private val repository: ContributionRepository,
    private val storage: AudioStore,
    private val transactions: Transactions,
    private val clock: Clock,
    private val outbox: Outbox,
    private val maxDurationMs: Int = MAX_TAKE_MS,
) {
    init {
        require(maxDurationMs in MIN_TAKE_MS..MAX_TAKE_MS)
    }

    /**
     * Stores take [number]. [style] is the style the client named for it; when the client
     * names none, the take gets the style fixed for its number.
     */
    operator fun invoke(
        owner: UserId, id: ContributionId, number: TakeNumber, expected: Sha256, input: InputStream,
        style: String? = null,
    ): RecordingResult<Take> {
        val requested = when (val resolved = resolveStyle(number, style)) {
            is Outcome.Failure -> return resolved
            is Outcome.Success -> resolved.value
        }
        val initial = repository.find(owner, id) ?: return notFound()
        if (initial.status != ContributionStatus.RECEIVING &&
            initial.takes.none { it.number == number && it.digest == expected }
        ) return invalidTransition(initial.status)

        val staged = when (val result = storage.stage(input, expected)) {
            is Outcome.Failure -> return result
            is Outcome.Success -> result.value
        }
        return staged.use { audio ->
            // Only bounded, validated PCM frames are materialized for the shared DSP metrics.
            val take = when (val inspected = inspect(audio, number, requested)) {
                is Outcome.Failure -> return@use inspected
                is Outcome.Success -> inspected.value
            }
            transactions.run {
                val current = repository.find(owner, id, lock = true) ?: return@run notFound()
                current.takes.firstOrNull { it.number == number && it.digest == expected }?.let {
                    return@run Outcome.Success(it)
                }
                if (current.status != ContributionStatus.RECEIVING) return@run invalidTransition(current.status)
                current.takes.firstOrNull { it.digest == expected }?.let { duplicate ->
                    return@run failure(ErrorCode.DUPLICATE_TAKE, meta = buildJsonObject {
                        put("sameAs", duplicate.number.value)
                    })
                }
                audio.publish()
                repository.storeTake(id, take)
                repository.event(id, owner, "TAKE_UPLOADED", number.value)
                outbox.stored(id, take)
                Outcome.Success(take)
            }
        }
    }

    /**
     * The style a take is stored with: the fixed style of its number, which the client
     * may name but cannot change.
     */
    private fun resolveStyle(number: TakeNumber, requested: String?): RecordingResult<TakeStyle> {
        val fixed = TakeStyle.forTake(number)
        if (requested == null) return Outcome.Success(fixed)
        val style = TakeStyle.parse(requested)
        return if (style == fixed) Outcome.Success(fixed) else {
            failure(ErrorCode.INVALID_VALUE, ErrorSource(parameter = "style"))
        }
    }

    private fun inspect(audio: StagedAudio, number: TakeNumber, style: TakeStyle): RecordingResult<Take> {
        val info = audio.open().asSource().buffered().use { source ->
            when (val parsed = WavParser.parse(source)) {
                is Outcome.Failure -> return failure(parsed.error)
                is Outcome.Success -> parsed.value
            }
        }
        val rate = info.format.sampleRate
        val frames = info.dataSize / 2
        val frameMillis = frames * 1000
        if (frameMillis < MIN_TAKE_MS.toLong() * rate) return failure(ErrorCode.AUDIO_TOO_SHORT)
        if (frameMillis > maxDurationMs.toLong() * rate) return failure(ErrorCode.AUDIO_TOO_LONG)
        val samples = audio.open().asSource().buffered().use { source ->
            source.skip(info.dataOffset)
            ShortArray(frames.toInt()) { source.readShortLe() }
        }
        val metrics = AudioMetrics.of(Pcm16.toFloat(samples), rate)
        if (metrics.peakDbfs <= -50) return failure(ErrorCode.AUDIO_SILENT)
        return Outcome.Success(Take(
            number, audio.digest, audio.size, info.durationMs, rate, metrics.peakDbfs,
            metrics.clippedRatio > 0, clock.instant().truncatedTo(ChronoUnit.MICROS), style,
        ))
    }
}

class GetTakeAudio(
    private val repository: ContributionRepository,
    private val storage: AudioStore,
    private val transactions: Transactions,
) {
    operator fun invoke(reader: Reader, id: ContributionId, number: TakeNumber): RecordingResult<AudioContent> =
        transactions.run {
            val current = repository.findFor(reader, id) ?: return@run notFound()
            val take = current.takes.firstOrNull { it.number == number } ?: return@run notFound()
            val audio = storage.original(take.digest) ?: return@run notFound()
            Outcome.Success(audio)
        }
}
