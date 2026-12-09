package mx.edu.orizaba.nahuatlcorpus.recording.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.encodeToJsonElement
import mx.edu.orizaba.nahuatlcorpus.recording.draft
import mx.edu.orizaba.nahuatlcorpus.recording.id
import mx.edu.orizaba.nahuatlcorpus.shared.api.toResource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import org.springframework.mock.web.MockHttpServletRequest

class ApiRequestsTest {
    @Test
    fun parsesTheSharedDraftResource() {
        val id = id()
        val input = draft()
        val fields = input.fields.toResource(id, input.recordedAt?.toString(), input.deviceInfo)
        val payload = JsonApiJson.encodeToString(JsonApiDocument(data = JsonApiJson.encodeToJsonElement(fields)))
        val resource = request(payload).resource()
        assertEquals(id, resource.id())
        assertEquals(input, resource.createDraft())
    }

    @Test
    fun rejectsMalformedAndNonJsonApiInputsWithCatalogCodes() {
        val tests = mapOf(
            "{" to ErrorCode.MALFORMED_JSON,
            """{"errors":[]}""" to ErrorCode.INVALID_DOCUMENT,
            """{"data":{"type":"takes"}}""" to ErrorCode.RESOURCE_TYPE_CONFLICT,
            """{"data":{"type":"contributions","id":123}}""" to ErrorCode.INVALID_TYPE,
        )
        for ((input, code) in tests) {
            assertEquals(code, assertFailsWith<ApiError> { request(input).resource().id() }.problems.single().code)
        }
        val wrong = request("{}").apply { contentType = "application/json" }
        assertEquals(415, assertFailsWith<ApiError> { wrong.resource() }.status)
        val unacceptable = request("{}").apply { addHeader("Accept", "$JSON_API_MEDIA_TYPE;q=0, */*;q=1") }
        assertEquals(406, assertFailsWith<ApiError> { unacceptable.resource() }.status)
    }

    private fun request(body: String) = MockHttpServletRequest().apply {
        contentType = JSON_API_MEDIA_TYPE
        setContent(body.encodeToByteArray())
    }
}
