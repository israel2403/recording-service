package mx.edu.orizaba.nahuatlcorpus.recording.application

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Outbox
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId

internal fun Outbox.announce(owner: UserId, contribution: Contribution) =
    append("ContributionAnnounced", contribution.id, buildJsonObject {
        val fields = contribution.draft.fields
        put("id", contribution.id.value)
        put("publicCode", contribution.publicCode)
        put("contributorId", owner.value)
        put("contributorName", contribution.contributorName)
        put("kind", fields.kind.name)
        put("nahuatlText", fields.nahuatlText)
        put("spanishText", fields.spanishText)
        put("translationState", fields.translationState.name)
        put("knownWord", fields.knownWord)
        put("knownWordMeaning", fields.knownWordMeaning)
        put("categoryCode", fields.categoryCode)
        put("variantCode", fields.variantCode)
        put("notes", fields.notes)
        put("recordedAt", contribution.draft.recordedAt?.toString())
        put("createdAt", contribution.createdAt.toString())
    })

internal fun Outbox.stored(id: ContributionId, take: Take) = append("TakeStored", id, buildJsonObject {
    put("contributionId", id.value)
    put("number", take.number.value)
    put("style", take.style.name)
    put("durationMs", take.durationMs)
    put("sha256", take.digest.toHex())
    put("sizeBytes", take.size)
    put("sampleRate", take.sampleRate)
    put("peakDbfs", take.peakDbfs)
    put("clipped", take.clipped)
    put("uploadedAt", take.uploadedAt.toString())
})

internal fun Outbox.submitted(contribution: Contribution) = append("ContributionSubmitted", contribution.id, buildJsonObject {
    put("contributionId", contribution.id.value)
    put("submittedAt", contribution.updatedAt.toString())
    put("version", contribution.version)
})

internal fun Outbox.deleted(id: ContributionId) = append("ContributionDeleted", id, buildJsonObject {
    put("contributionId", id.value)
})
