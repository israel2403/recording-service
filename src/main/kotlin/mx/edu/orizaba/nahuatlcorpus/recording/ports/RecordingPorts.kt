package mx.edu.orizaba.nahuatlcorpus.recording.ports

import java.io.InputStream
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.CatalogEntry
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Draft
import mx.edu.orizaba.nahuatlcorpus.recording.domain.RecordingResult
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId

interface ContributionRepository {
    fun find(owner: UserId, id: ContributionId, lock: Boolean = false): Contribution?
    fun findAny(id: ContributionId, lock: Boolean = false): Contribution?
    fun insert(owner: UserId, id: ContributionId, draft: Draft, normalized: String, contributorName: String? = null): Boolean
    fun idExists(id: ContributionId): Boolean
    fun findExpression(owner: UserId, normalized: String, variant: String): ContributionId?
    fun storeTake(id: ContributionId, take: Take)
    fun submit(id: ContributionId)
    fun delete(id: ContributionId)
    fun event(id: ContributionId, owner: UserId, event: String, takeNumber: Int? = null)
}

interface CatalogRepository {
    fun list(catalog: Catalog): List<CatalogEntry>
    fun active(catalog: Catalog, code: String): Boolean
}

interface Transactions {
    fun <T : Any> run(block: () -> T): T
}

interface AudioStore {
    fun stage(input: InputStream, expected: Sha256): RecordingResult<StagedAudio>
    fun original(digest: Sha256): AudioContent?
}

interface StagedAudio : AutoCloseable {
    val digest: Sha256
    val size: Long
    fun open(): InputStream
    fun publish()
}

interface AudioContent {
    val size: Long
    fun open(offset: Long): InputStream
}
