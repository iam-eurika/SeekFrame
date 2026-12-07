package com.lucrativeworm.seekframe.ml.lite

import org.json.JSONArray
import org.json.JSONObject

/**
 * Mirage's JSON as one plain sentence for the text encoder: the scene, the objects (with their
 * colours and materials, repeats counted), what's happening, then any text it read. Masks, boxes
 * and scores are dropped: they say where, not what.
 *
 * Example: "kitchen, warm, photograph. Objects: 2 silver metal sink, brown wood counter. Text: …"
 */
object Description {

    fun toText(json: JSONObject): String {
        val parts = ArrayList<String>()
        json.optJSONObject("scene")?.let { scene ->
            scene.keys().asSequence().map { scene.opt(it) }.filter { it is String || it is Number }
                .joinToString(", ").takeIf { it.isNotBlank() }?.let(parts::add)
        } ?: json.optString("scene").takeIf { it.isNotBlank() }?.let(parts::add)

        val counts = LinkedHashMap<String, Int>()
        json.optJSONArray("objects").forEachObject { o ->
            val name = o.optString("name").trim()
            if (name.isEmpty() || name == "text" || name == "text block") return@forEachObject
            val attrs = when (val d = o.opt("description")) {
                is JSONObject -> d.keys().asSequence().map { d.opt(it) }.filter { it is String }.joinToString(" ")
                is String -> d
                else -> ""
            }
            val label = "$attrs $name".trim()
            counts[label] = (counts[label] ?: 0) + 1
        }
        if (counts.isNotEmpty()) {
            parts += "Objects: " + counts.entries.joinToString(", ") { (label, n) -> if (n == 1) label else "$n $label" }
        }

        val actions = LinkedHashSet<String>()
        json.optJSONArray("events").forEachObject { e -> e.optString("action").takeIf { it.isNotBlank() }?.let(actions::add) }
        if (actions.isNotEmpty()) parts += "Actions: " + actions.sorted().joinToString(", ")

        val words = ArrayList<String>()
        json.optJSONArray("text").forEachObject { t -> t.optString("string").takeIf { it.isNotBlank() }?.let(words::add) }
        if (words.isNotEmpty()) parts += "Text: " + words.joinToString(" ")

        return parts.joinToString(". ")
    }

    private inline fun JSONArray?.forEachObject(block: (JSONObject) -> Unit) {
        if (this == null) return
        for (i in 0 until length()) optJSONObject(i)?.let(block)
    }
}
