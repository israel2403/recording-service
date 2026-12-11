package mx.edu.orizaba.nahuatlcorpus.recording.api

import jakarta.servlet.http.HttpServletRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.recording.ports.EventFeed
import mx.edu.orizaba.nahuatlcorpus.recording.ports.FeedEvent
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class EventFeedController(private val feed: EventFeed) {
    @GetMapping("/internal/v1/events")
    fun events(request: HttpServletRequest): ResponseEntity<String> {
        val after = request.number("after", 0, 0..Long.MAX_VALUE)
        val limit = request.number("limit", 200, 1L..500L).toInt()
        val events = feed.after(after, limit)
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store")
            .body(Json.encodeToString(Page(events, events.lastOrNull()?.seq ?: after)))
    }

    private fun HttpServletRequest.number(name: String, default: Long, allowed: LongRange): Long {
        val values = getParameterValues(name) ?: return default
        return values.singleOrNull()?.toLongOrNull()?.takeIf { it in allowed }
            ?: throw ApiError(listOf(Problem(ErrorCode.INVALID_VALUE, ErrorSource(parameter = name))), status = 400)
    }

    @Serializable
    private data class Page(val events: List<FeedEvent>, val lastSeq: Long)
}
