package org.sunsetware.phocid

import org.assertj.core.api.Assertions.assertThat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.sunsetware.phocid.agent.SortKeyBatch
import org.sunsetware.phocid.agent.SortKeyRequest
import org.sunsetware.phocid.agent.SortKeyRequestResult

@RunWith(RobolectricTestRunner::class)
class SortKeyRequestTest {
    private fun request(vararg items: JSONObject): String =
        JSONObject().put("items", JSONArray().apply { items.forEach { put(it) } }).toString()

    private fun item(id: Long, key: Any?): JSONObject =
        JSONObject().put("libraryId", id).put("sortKey", key ?: JSONObject.NULL)

    @Test
    fun parse_validBatch() {
        val parsed = SortKeyRequest.parse(request(item(1, "  Ａ   b  "), item(2, null)))
        assertThat(parsed).isInstanceOf(SortKeyRequestResult.Ok::class.java)
        val batch = (parsed as SortKeyRequestResult.Ok).batch
        assertThat(batch.items)
            .containsExactly(
                org.sunsetware.phocid.agent.SortKeyItem(1, "A b"),
                org.sunsetware.phocid.agent.SortKeyItem(2, null),
            )
        assertThat(batch.errors).isEmpty()
    }

    @Test
    fun parse_missingItems_fails() {
        assertThat(SortKeyRequest.parse("{}"))
            .isInstanceOf(SortKeyRequestResult.Failure::class.java)
    }

    @Test
    fun parse_emptyItems_fails() {
        assertThat(SortKeyRequest.parse("""{"items":[]}"""))
            .isInstanceOf(SortKeyRequestResult.Failure::class.java)
    }

    @Test
    fun parse_tooManyItems_truncates() {
        val array = JSONArray()
        repeat(SortKeyRequest.MAX_ITEMS + 1) { array.put(item(it.toLong() + 1, "x")) }
        val raw = JSONObject().put("items", array).toString()
        val parsed = SortKeyRequest.parse(raw)
        assertThat(parsed).isInstanceOf(SortKeyRequestResult.Ok::class.java)
        val batch = (parsed as SortKeyRequestResult.Ok).batch
        assertThat(batch.items).hasSize(SortKeyRequest.MAX_ITEMS)
        assertThat(batch.truncated).isTrue()
        assertThat(batch.remaining).isEqualTo(1)
    }

    @Test
    fun parse_dryRun() {
        val raw =
            JSONObject().put("items", JSONArray().put(item(1, "x"))).put("dryRun", true).toString()
        val batch = (SortKeyRequest.parse(raw) as SortKeyRequestResult.Ok).batch
        assertThat(batch.dryRun).isTrue()
    }

    @Test
    fun parse_invalidSortKeyShapes_arePerItemErrors() {
        // A missing sortKey, a control character and a non-string value all fail the same
        // per-item check. The parser keeps every error instead of stopping at the first one,
        // so each item must still be attributed to its own libraryId.
        val parsed =
            SortKeyRequest.parse(
                request(
                    JSONObject().put("libraryId", 1),
                    item(2, "a\nb"),
                    item(3, 42),
                ),
            )
        val batch = (parsed as SortKeyRequestResult.Ok).batch
        assertThat(batch.items).isEmpty()
        assertThat(batch.errors.map { it.code })
            .containsExactly("invalid_sort_key", "invalid_sort_key", "invalid_sort_key")
        assertThat(batch.errors.map { it.libraryId }).containsExactly(1L, 2L, 3L)
    }

    private fun parseLibraryIdLiteral(literal: String): SortKeyBatch {
        val parsed = SortKeyRequest.parse("""{"items":[{"libraryId":$literal,"sortKey":"x"}]}""")
        assertThat(parsed).isInstanceOf(SortKeyRequestResult.Ok::class.java)
        return (parsed as SortKeyRequestResult.Ok).batch
    }

    private fun assertRejectedLibraryId(literal: String) {
        val batch = parseLibraryIdLiteral(literal)
        assertThat(batch.items).describedAs("items for libraryId=$literal").isEmpty()
        assertThat(batch.errors.single().code)
            .describedAs("error code for libraryId=$literal")
            .isEqualTo("invalid_library_id")
        assertThat(batch.errors.single().libraryId)
            .describedAs("error libraryId for libraryId=$literal")
            .isNull()
        assertThat(batch.errors.single().message)
            .describedAs("error message for libraryId=$literal")
            .contains("positive integer")
    }

    @Test
    fun parse_rejectedLibraryIdShapes_arePerItemErrors() {
        // Only the literal differs between these cases: every non-integer or non-positive
        // libraryId must become one invalid_library_id error with no parsed item.
        for (literal in listOf("1.9", "\"1\"", "true", "null", "9223372036854775808", "0", "-1")) {
            assertRejectedLibraryId(literal)
        }

        val omitted =
            (SortKeyRequest.parse("""{"items":[{"sortKey":"x"}]}""") as SortKeyRequestResult.Ok)
                .batch
        assertThat(omitted.items).isEmpty()
        assertThat(omitted.errors.single().code).isEqualTo("invalid_library_id")
        assertThat(omitted.errors.single().libraryId).isNull()
    }

    @Test
    fun parse_integerLibraryIds_acceptsIntAndLong() {
        val batch = parseLibraryIdLiteral("1")
        assertThat(batch.errors).isEmpty()
        assertThat(batch.items.single().libraryId).isEqualTo(1L)

        val parsed =
            SortKeyRequest.parse(
                """{"items":[{"libraryId":2147483648,"sortKey":"a"},{"libraryId":9223372036854775807,"sortKey":"b"}]}""",
            )
        val longBatch = (parsed as SortKeyRequestResult.Ok).batch
        assertThat(longBatch.errors).isEmpty()
        assertThat(longBatch.items.map { it.libraryId })
            .containsExactly(2147483648L, Long.MAX_VALUE)
    }
}
