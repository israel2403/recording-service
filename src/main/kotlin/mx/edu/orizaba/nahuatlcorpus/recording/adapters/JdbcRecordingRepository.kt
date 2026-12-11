package mx.edu.orizaba.nahuatlcorpus.recording.adapters

import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.CatalogEntry
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Draft
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Take
import mx.edu.orizaba.nahuatlcorpus.recording.ports.CatalogRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.ContributionRepository
import mx.edu.orizaba.nahuatlcorpus.recording.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionDraft
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionStatus
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

class JdbcTransactions(private val transactions: TransactionTemplate) : Transactions {
    override fun <T : Any> run(block: () -> T): T = requireNotNull(transactions.execute { block() })
}

class JdbcRecordingRepository(private val jdbc: JdbcClient) : ContributionRepository, CatalogRepository {
    override fun find(owner: UserId, id: ContributionId, lock: Boolean) = findRecord(id, owner, lock)

    override fun findAny(id: ContributionId, lock: Boolean) = findRecord(id, null, lock)

    private fun findRecord(id: ContributionId, owner: UserId?, lock: Boolean): Contribution? {
        val suffix = if (lock) " FOR UPDATE" else ""
        val predicate = if (owner == null) "" else " AND contributor_id = :owner"
        val query = jdbc.sql("SELECT * FROM recording_service.contributions WHERE id = :id" + predicate + suffix)
            .param("id", id.uuid())
        if (owner != null) query.param("owner", owner.uuid())
        val record = query.query { row, _ -> row.contribution(id) }.optional().orElse(null) ?: return null
        return record.copy(takes = jdbc.sql("""
            SELECT * FROM recording_service.takes WHERE contribution_id = :id ORDER BY number
        """).param("id", id.uuid()).query { row, _ -> row.take() }.list())
    }

    override fun insert(owner: UserId, id: ContributionId, draft: Draft, normalized: String, contributorName: String?): Boolean {
        val fields = draft.fields
        return jdbc.sql("""
            INSERT INTO recording_service.contributions (
              id, contributor_id, kind, nahuatl_text, nahuatl_normalized, translation_state,
              spanish_text, known_word, known_word_meaning, category_code, variant_code, notes,
              recorded_at, device_info, contributor_name
            ) VALUES (
              :id, :owner, :kind, :text, :normalized, :translation,
              :spanish, :word, :meaning, :category, :variant, :notes, :recorded, :device, :name
            ) ON CONFLICT DO NOTHING
        """).param("id", id.uuid()).param("owner", owner.uuid()).param("kind", fields.kind.name)
            .param("text", fields.nahuatlText).param("normalized", normalized)
            .param("translation", fields.translationState.name).param("spanish", fields.spanishText)
            .param("word", fields.knownWord).param("meaning", fields.knownWordMeaning)
            .param("category", fields.categoryCode).param("variant", fields.variantCode)
            .param("notes", fields.notes).param("device", draft.deviceInfo).param("name", contributorName)
            .param("recorded", draft.recordedAt?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
            .update() == 1
    }

    override fun idExists(id: ContributionId): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM recording_service.contributions WHERE id = :id)")
            .param("id", id.uuid()).query(Boolean::class.javaObjectType).single()

    override fun findExpression(owner: UserId, normalized: String, variant: String): ContributionId? =
        jdbc.sql("""
            SELECT id FROM recording_service.contributions
            WHERE contributor_id = :owner AND nahuatl_normalized = :normalized AND variant_code = :variant
        """).param("owner", owner.uuid()).param("normalized", normalized).param("variant", variant)
            .query(UUID::class.java).optional().orElse(null)?.let { requireNotNull(ContributionId.parse(it.toString()).getOrNull()) }

    override fun storeTake(id: ContributionId, take: Take) {
        jdbc.sql("""
            INSERT INTO recording_service.takes (contribution_id, number, sha256, size_bytes,
              duration_ms, sample_rate, peak_dbfs, clipped, uploaded_at, style)
            VALUES (:id, :number, :digest, :size, :duration, :rate, :peak, :clipped, :uploaded, :style)
            ON CONFLICT (contribution_id, number) DO UPDATE SET
              sha256 = excluded.sha256, size_bytes = excluded.size_bytes,
              duration_ms = excluded.duration_ms, sample_rate = excluded.sample_rate,
              peak_dbfs = excluded.peak_dbfs, clipped = excluded.clipped, uploaded_at = excluded.uploaded_at,
              style = excluded.style
        """).param("id", id.uuid()).param("number", take.number.value)
            .param("digest", take.digest.toByteArray()).param("size", take.size)
            .param("duration", take.durationMs).param("rate", take.sampleRate).param("peak", take.peakDbfs)
            .param("clipped", take.clipped).param("style", take.style.name)
            .param("uploaded", take.uploadedAt.atOffset(ZoneOffset.UTC)).update()
        updateContribution(id)
    }

    override fun submit(id: ContributionId) = updateContribution(id, ContributionStatus.SUBMITTED)

    private fun updateContribution(id: ContributionId, status: ContributionStatus? = null) {
        val prefix = if (status == null) "" else "status = :status, "
        val statement = jdbc.sql("""
            UPDATE recording_service.contributions
            SET ${prefix}version = version + 1, updated_at = now() WHERE id = :id
        """).param("id", id.uuid())
        if (status != null) statement.param("status", status.name)
        check(statement.update() == 1)
    }

    override fun delete(id: ContributionId) {
        check(jdbc.sql("DELETE FROM recording_service.contributions WHERE id = :id").param("id", id.uuid()).update() == 1)
    }

    override fun event(id: ContributionId, owner: UserId, event: String, takeNumber: Int?) {
        jdbc.sql("""
            INSERT INTO recording_service.contribution_events (id, contribution_id, type, actor_id, payload)
            VALUES (:eventId, :id, :type, :owner, CAST(:payload AS jsonb))
        """).param("eventId", UUID.randomUUID()).param("id", id.uuid()).param("type", event)
            .param("owner", owner.uuid()).param("payload", takeNumber?.let { """{"number":$it}""" } ?: "{}").update()
    }

    override fun list(catalog: Catalog): List<CatalogEntry> {
        val region = if (catalog == Catalog.VARIANTS) "region" else "NULL AS region"
        return jdbc.sql("""
            SELECT code, label_es, sort_order, $region FROM recording_service.${catalog.table()}
            WHERE active ORDER BY sort_order, code
        """).query { row, _ ->
            CatalogEntry(row.getString("code"), row.getString("label_es"), row.getInt("sort_order"), row.getString("region"))
        }.list()
    }

    override fun active(catalog: Catalog, code: String): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM recording_service.${catalog.table()} WHERE code = :code AND active)")
            .param("code", code).query(Boolean::class.javaObjectType).single()

    private fun Catalog.table() = when (this) {
        Catalog.CATEGORIES -> "categories"
        Catalog.VARIANTS -> "variants"
    }

    private fun ContributionId.uuid() = UUID.fromString(value)
    private fun UserId.uuid() = UUID.fromString(value)

    private fun ResultSet.contribution(id: ContributionId) = Contribution(
        id, getLong("public_code"),
        Draft(
            ContributionDraft(
                ContributionKind.valueOf(getString("kind")), getString("nahuatl_text"),
                TranslationState.valueOf(getString("translation_state")), getString("spanish_text"),
                getString("known_word"), getString("known_word_meaning"), getString("notes"),
                getString("category_code"), getString("variant_code"),
            ),
            getObject("recorded_at", OffsetDateTime::class.java)?.toInstant(), getString("device_info"),
        ),
        ContributionStatus.valueOf(getString("status")), getInt("version"), emptyList(),
        getObject("created_at", OffsetDateTime::class.java).toInstant(),
        getObject("updated_at", OffsetDateTime::class.java).toInstant(),
        getString("contributor_name"),
    )

    private fun ResultSet.take() = Take(
        requireNotNull(TakeNumber.of(getInt("number")).getOrNull()),
        requireNotNull(Sha256.fromBytes(getBytes("sha256")).getOrNull()),
        getLong("size_bytes"), getLong("duration_ms"), getInt("sample_rate"), getDouble("peak_dbfs"),
        getBoolean("clipped"), getObject("uploaded_at", OffsetDateTime::class.java).toInstant(),
        TakeStyle.valueOf(getString("style")),
    )
}
