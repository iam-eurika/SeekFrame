package com.lucrativeworm.seekframe.ml.lite

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Mirage's JSON must become the same sentence the lite pipeline was measured with: 40 COCO photos
 * and 8 multilingual signs and receipts, as Mirage described them, with the Python reference text.
 */
@RunWith(RobolectricTestRunner::class)
class DescriptionTest {

    @Test
    fun `matches the reference sentences`() {
        val lines = javaClass.classLoader!!.getResourceAsStream("lite/description-fixture.jsonl")!!
            .bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
        assertEquals(48, lines.size)
        for (line in lines) {
            val o = JSONObject(line)
            assertEquals(o.getString("text"), Description.toText(o.getJSONObject("mirage")))
        }
    }

    @Test
    fun `reads receipt text and skips text boxes as objects`() {
        val json = JSONObject(
            """{"scene":{"background":"white","style":"graphic design"},
               "objects":[{"name":"text"},{"name":"bag","description":{"color":"green"}},{"name":"bag","description":{"color":"green"}}],
               "events":[{"action":"walking"}],
               "text":[{"string":"Holzleim"},{"string":"5,99"}]}"""
        )
        assertEquals("white, graphic design. Objects: 2 green bag. Actions: walking. Text: Holzleim 5,99", Description.toText(json))
    }
}
