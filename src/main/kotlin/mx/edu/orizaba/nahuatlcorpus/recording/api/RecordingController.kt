package mx.edu.orizaba.nahuatlcorpus.recording.api

import jakarta.servlet.http.HttpServletRequest
import java.io.EOFException
import java.security.MessageDigest
import java.time.Instant
import java.util.Collections
import kotlinx.serialization.json.encodeToJsonElement
import mx.edu.orizaba.nahuatlcorpus.recording.application.CreateContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.DeleteContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.GetContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.GetTakeAudio
import mx.edu.orizaba.nahuatlcorpus.recording.application.ListCatalog
import mx.edu.orizaba.nahuatlcorpus.recording.application.SubmitContribution
import mx.edu.orizaba.nahuatlcorpus.recording.application.UploadTake
import mx.edu.orizaba.nahuatlcorpus.recording.config.uploadCutoff
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Catalog
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Reader
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.Sha256
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import org.springframework.http.HttpRange
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.ServletWebRequest
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

@RestController
class RecordingController(
    private val catalogs: ListCatalog,
    private val createContribution: CreateContribution,
    private val getContribution: GetContribution,
    private val submitContribution: SubmitContribution,
    private val deleteContribution: DeleteContribution,
    private val uploadTake: UploadTake,
    private val getTakeAudio: GetTakeAudio,
) {
    @GetMapping("/api/v1/catalog/categories")
    fun categories(web: ServletWebRequest) = catalog(web, Catalog.CATEGORIES)

    @GetMapping("/api/v1/catalog/variants")
    fun variants(web: ServletWebRequest) = catalog(web, Catalog.VARIANTS)

    private fun catalog(web: ServletWebRequest, kind: Catalog): ResponseEntity<String> {
        web.request.accepts()
        web.request.query()
        val body = JsonApiJson.encodeToString(catalogs(kind).document(kind))
        val tag = "\"${MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).toHexString()}\""
        if (web.checkNotModified(tag)) {
            return ResponseEntity.status(304).eTag(tag).header("Cache-Control", "private, max-age=300")
                .header("Vary", "Accept").build()
        }
        return ResponseEntity.ok().contentType(jsonApiMedia).eTag(tag)
            .header("Cache-Control", "private, max-age=300").header("Vary", "Accept").body(body)
    }

    @PostMapping("/api/v1/contributions")
    fun create(@AuthenticationPrincipal actor: Jwt, request: HttpServletRequest): ResponseEntity<String> {
        val data = request.resource()
        request.query()
        val draft = data.createDraft()
        actor.uploadCutoff()?.let { cutoff -> draft.recordedAt.requireBefore(cutoff) }
        val created = createContribution(actor.owner(), data.id(), draft, actor.claims["name"] as? String).value()
        return json(201, created.document(), "/api/v1/contributions/${created.id.value}")
    }

    @GetMapping("/api/v1/contributions/{id}")
    fun get(
        @AuthenticationPrincipal actor: Jwt, @PathVariable("id") id: String, request: HttpServletRequest,
    ): ResponseEntity<String> {
        request.accepts()
        request.query("include")
        val include = request.getParameter("include")
        if (include != null && include != "takes") {
            reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = "include"))
        }
        val found = getContribution(actor.reader(), id.uriId()).value()
        actor.uploadCutoff()?.let { cutoff -> found.draft.recordedAt.requireBefore(cutoff) }
        return json(200, found.document(includeTakes = include != null))
    }

    @PatchMapping("/api/v1/contributions/{id}")
    fun submit(
        @AuthenticationPrincipal actor: Jwt, @PathVariable("id") id: String, request: HttpServletRequest,
    ): ResponseEntity<String> {
        val target = id.uriId()
        actor.requireGrantCovers(target)
        val version = request.resource().submitVersion(target)
        request.query()
        return json(200, submitContribution(actor.owner(), target, version).value().document())
    }

    @DeleteMapping("/api/v1/contributions/{id}")
    fun delete(
        @AuthenticationPrincipal actor: Jwt, @PathVariable("id") id: String, request: HttpServletRequest,
    ): ResponseEntity<Void> {
        request.accepts()
        request.query()
        deleteContribution(actor.owner(), id.uriId()).value()
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build()
    }

    @PutMapping("/api/v1/contributions/{id}/takes/{n}/audio")
    fun upload(
        @AuthenticationPrincipal actor: Jwt, @PathVariable("id") id: String,
        @PathVariable("n") number: String, request: HttpServletRequest,
    ): ResponseEntity<String> {
        request.requireBodyType(wavMedia)
        request.accepts()
        request.query("style")
        val values = Collections.list(request.getHeaders("Content-Digest"))
        val source = ErrorSource(header = "Content-Digest")
        if (values.size > 1) reject(ErrorCode.INVALID_VALUE, source)
        val digest = when (val parsed = Sha256.parseContentDigest(values.singleOrNull())) {
            is Outcome.Success -> parsed.value
            is Outcome.Failure -> reject(parsed.error, source)
        }
        val contribution = id.uriId()
        actor.requireGrantCovers(contribution)
        val take = uploadTake(
            actor.owner(), contribution, number.takeNumber(), digest, request.inputStream, request.getParameter("style"),
        ).value()
        return json(200, JsonApiDocument(data = JsonApiJson.encodeToJsonElement(take.resource(contribution))))
    }

    @GetMapping("/api/v1/contributions/{id}/takes/{n}/audio")
    fun download(
        @AuthenticationPrincipal actor: Jwt, @PathVariable("id") id: String,
        @PathVariable("n") number: String, request: HttpServletRequest,
    ): ResponseEntity<StreamingResponseBody> {
        request.accepts(wavMedia)
        request.query("version")
        when (request.getParameter("version")) {
            null, "original" -> Unit
            "cleaned" -> reject(ErrorCode.RESOURCE_NOT_FOUND)
            else -> reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = "version"))
        }
        val audio = getTakeAudio(actor.reader(), id.uriId(), number.takeNumber()).value()
        val range = range(request, audio.size)
        val offset = range?.first ?: 0L
        val length = range?.let { it.last - it.first + 1 } ?: audio.size
        val builder = ResponseEntity.status(if (range == null) 200 else 206)
            .contentType(wavMedia).contentLength(length).header("Accept-Ranges", "bytes")
            .header("Cache-Control", "no-store").header("Vary", "Accept")
        if (range != null) builder.header("Content-Range", "bytes ${range.first}-${range.last}/${audio.size}")
        return builder.body(StreamingResponseBody { output ->
            audio.open(offset).use { input ->
                var remaining = length
                val buffer = ByteArray(8192)
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (read < 0) throw EOFException("Audio stream ended early")
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
        })
    }

    private fun range(request: HttpServletRequest, size: Long): LongRange? {
        val header = request.getHeader("Range") ?: return null
        // No validators are advertised for audio; an If-Range request gets the entire file.
        if (request.getHeader("If-Range") != null || !header.startsWith("bytes=")) return null
        try {
            val ranges = HttpRange.parseRanges(header)
            if (ranges.size > 1) return null // Multiple ranges may be ignored.
            val range = ranges.single()
            val start = range.getRangeStart(size)
            val end = range.getRangeEnd(size)
            if (start >= 0 && end >= start && end < size) return start..end
        } catch (_: IllegalArgumentException) {
            // A byte range that cannot be satisfied returns the complete size to the caller.
        } catch (_: NoSuchElementException) {
            // Empty ranges are invalid.
        }
        throw ApiError(listOf(Problem(ErrorCode.INVALID_VALUE, ErrorSource(header = "Range"))),
            status = 416, contentRange = "bytes */$size")
    }

    private fun json(status: Int, document: JsonApiDocument, location: String? = null): ResponseEntity<String> {
        val response = ResponseEntity.status(status).contentType(jsonApiMedia)
            .header("Cache-Control", "no-store").header("Vary", "Accept")
        location?.let { response.header("Location", it) }
        return response.body(JsonApiJson.encodeToString(document))
    }

    /** An upload grant only reaches the person's recordings made before the phone was freed. */
    private fun Jwt.requireGrantCovers(id: ContributionId) {
        val cutoff = uploadCutoff() ?: return
        getContribution(Reader.Owner(owner()), id).value().draft.recordedAt.requireBefore(cutoff)
    }

    private fun Instant?.requireBefore(cutoff: Instant) {
        if (this == null || !isBefore(cutoff)) reject(ErrorCode.INSUFFICIENT_ROLE)
    }
}
