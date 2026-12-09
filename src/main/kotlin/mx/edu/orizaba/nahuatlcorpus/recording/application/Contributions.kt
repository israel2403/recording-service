package mx.edu.orizaba.nahuatlcorpus.recording.application

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Draft
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.domain.failure
import mx.edu.orizaba.nahuatlcorpus.recording.ports.CatalogRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.ContributionRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionDraftValidator
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.NahuatlNormalizer
import mx.edu.orizaba.nahuatlcorpus.shared.domain.REQUIRED_TAKES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome

class CreateContribution(
    private val repository: ContributionRepository,
    private val catalog: CatalogRepository,
    private val transactions: Transactions,
) {
    operator fun invoke(owner: UserId, id: ContributionId, draft: Draft): RecordingResult<Contribution> =
        transactions.run {
            existing(owner, id, draft)?.let { return@run it }
            val fields = draft.fields
            val violations = ContributionDraftValidator.validate(fields).map {
                Problem(it.code, ErrorSource(pointer = it.pointer))
            }
            if (violations.isNotEmpty()) return@run Outcome.Failure(violations)
            val category = requireNotNull(fields.categoryCode)
            val variant = requireNotNull(fields.variantCode)
            val catalogProblems = buildList {
                if (!catalog.active(Catalog.CATEGORIES, category)) {
                    add(Problem(ErrorCode.UNKNOWN_CATEGORY, ErrorSource(pointer = "/data/relationships/category/data/id")))
                }
                if (!catalog.active(Catalog.VARIANTS, variant)) {
                    add(Problem(ErrorCode.UNKNOWN_VARIANT, ErrorSource(pointer = "/data/relationships/variant/data/id")))
                }
            }
            if (catalogProblems.isNotEmpty()) return@run Outcome.Failure(catalogProblems)
            val normalized = NahuatlNormalizer.normalize(fields.nahuatlText)
            if (!repository.insert(owner, id, draft, normalized)) {
                return@run existing(owner, id, draft) ?: failure(
                    ErrorCode.DUPLICATE_EXPRESSION,
                    ErrorSource(pointer = "/data/attributes/nahuatlText"),
                    buildJsonObject {
                        repository.findExpression(owner, normalized, variant)?.let {
                            put("existingContributionId", it.value)
                        }
                    },
                )
            }
            repository.event(id, owner, "CREATED")
            Outcome.Success(requireNotNull(repository.find(owner, id)))
        }

    private fun existing(owner: UserId, id: ContributionId, draft: Draft): Outcome.Failure<List<Problem>>? {
        val row = repository.find(owner, id)
        if (row != null) {
            return failure(ErrorCode.RESOURCE_ALREADY_EXISTS, meta = buildJsonObject {
                put("sameContent", row.draft == draft)
            })
        }
        return if (repository.idExists(id)) {
            // A concurrent insert may have committed between the two reads.
            val concurrent = repository.find(owner, id)
            if (concurrent != null) failure(ErrorCode.RESOURCE_ALREADY_EXISTS, meta = buildJsonObject {
                put("sameContent", concurrent.draft == draft)
            }) else notFound()
        } else null
    }
}

class GetContribution(private val repository: ContributionRepository, private val transactions: Transactions) {
    operator fun invoke(owner: UserId, id: ContributionId): RecordingResult<Contribution> = transactions.run {
        repository.find(owner, id, lock = true)?.let { Outcome.Success(it) } ?: notFound()
    }
}

class SubmitContribution(private val repository: ContributionRepository, private val transactions: Transactions) {
    operator fun invoke(owner: UserId, id: ContributionId, version: Int): RecordingResult<Contribution> =
        transactions.run {
            val current = repository.find(owner, id, lock = true) ?: return@run notFound()
            val target = ContributionStatus.SUBMITTED
            if (current.status == target) return@run Outcome.Success(current)
            if (!current.status.canTransitionTo(target)) return@run invalidTransition(current.status, target)
            if (current.version != version) {
                return@run failure(ErrorCode.VERSION_CONFLICT, ErrorSource(pointer = "/data/meta/version"))
            }
            val missing = (1..REQUIRED_TAKES).filter { number -> current.takes.none { it.number.value == number } }
            if (missing.isNotEmpty()) {
                return@run failure(ErrorCode.TAKES_INCOMPLETE, meta = buildJsonObject {
                    putJsonArray("missing") { missing.forEach { add(it) } }
                })
            }
            repository.submit(id)
            repository.event(id, owner, "SUBMITTED")
            Outcome.Success(requireNotNull(repository.find(owner, id)))
        }
}

class DeleteContribution(private val repository: ContributionRepository, private val transactions: Transactions) {
    operator fun invoke(owner: UserId, id: ContributionId): RecordingResult<Unit> = transactions.run {
        val current = repository.find(owner, id, lock = true) ?: return@run notFound()
        if (current.status != ContributionStatus.RECEIVING) return@run invalidTransition(current.status)
        repository.delete(id)
        repository.event(id, owner, "DELETED")
        Outcome.Success(Unit)
    }
}

class ListCatalog(private val catalog: CatalogRepository) {
    operator fun invoke(kind: Catalog) = catalog.list(kind)
}

internal fun notFound() = failure(ErrorCode.RESOURCE_NOT_FOUND)

internal fun invalidTransition(from: ContributionStatus, to: ContributionStatus? = null) =
    failure(ErrorCode.INVALID_STATE_TRANSITION, meta = buildJsonObject {
        put("from", from.name)
        if (to != null) put("to", to.name)
    })
