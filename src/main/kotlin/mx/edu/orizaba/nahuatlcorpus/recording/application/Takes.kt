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
import mx.edu.orizaba.nahuatlcorpus.shared.audio.WavParser
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MAX_TAKE_MS
import mx.edu.orizaba.nahuatlcorpus.shared.domain.MIN_TAKE_MS
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.dsp.AudioMetrics
import mx.edu.orizaba.nahuatlcorpus.shared.dsp.Pcm16
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome

class UploadTake(
    private val repository: ContributionRepository,
    private val storage: AudioStore,
    private val transactions: Transactions,
    private val clock: Clock,
    private val maxDurationMs: Int = MAX_TAKE_MS,
) {
    init {
        require(maxDurationMs in MIN_TAKE_MS..MAX_TAKE_MS)
    }

    operator fun invoke(
        owner: UserId, id: ContributionId, number: TakeNumber, expected: Sha256, input: InputStream,
    ): RecordingResult<Take> {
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
            val take = when (val inspected = inspect(audio, number)) {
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
                Outcome.Success(take)
            }
        }
    }

    private fun inspect(audio: StagedAudio, number: TakeNumber): RecordingResult<Take> {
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
            metrics.clippedRatio > 0, clock.instant().truncatedTo(ChronoUnit.MICROS),
        ))
    }
}

class GetTakeAudio(
    private val repository: ContributionRepository,
    private val storage: AudioStore,
    private val transactions: Transactions,
) {
    operator fun invoke(owner: UserId, id: ContributionId, number: TakeNumber): RecordingResult<AudioContent> =
        transactions.run {
            val current = repository.find(owner, id, lock = true) ?: return@run notFound()
            val take = current.takes.firstOrNull { it.number == number } ?: return@run notFound()
            val audio = storage.original(take.digest) ?: return@run notFound()
            Outcome.Success(audio)
        }
}
