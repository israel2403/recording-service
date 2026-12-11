package mx.edu.orizaba.nahuatlcorpus.recording.domain

import java.time.Instant
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionDraft
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome

data class Draft(val fields: ContributionDraft, val recordedAt: Instant?, val deviceInfo: String?)
data class Contribution(
    val id: ContributionId,
    val publicCode: Long,
    val draft: Draft,
    val status: ContributionStatus,
    val version: Int,
    val takes: List<Take>,
    val createdAt: Instant,
    val updatedAt: Instant,
    val contributorName: String?,
)

sealed interface Reader {
    data class Owner(val id: UserId) : Reader
    data object Specialist : Reader
}

data class Take(
    val number: TakeNumber,
    val digest: Sha256,
    val size: Long,
    val durationMs: Long,
    val sampleRate: Int,
    val peakDbfs: Double,
    val clipped: Boolean,
    val uploadedAt: Instant,
    val style: TakeStyle,
)

data class CatalogEntry(val code: String, val label: String, val order: Int, val region: String? = null)
enum class Catalog { CATEGORIES, VARIANTS }

data class Problem(val code: ErrorCode, val source: ErrorSource? = null, val meta: JsonObject? = null)

typealias RecordingResult<T> = Outcome<T, List<Problem>>

fun failure(code: ErrorCode, source: ErrorSource? = null, meta: JsonObject? = null): Outcome.Failure<List<Problem>> =
    Outcome.Failure(listOf(Problem(code, source, meta)))
