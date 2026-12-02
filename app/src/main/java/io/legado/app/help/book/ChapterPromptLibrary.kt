package io.legado.app.help.book

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ChapterPrompt(val id: String, val name: String, val body: String)

/** Local-only library, independent of model settings or API keys. */
internal class ChapterPromptLibrary(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chapter_copy_prompts", Context.MODE_PRIVATE)

    fun entries(): List<ChapterPrompt> = runCatching {
        val array = JSONArray(prefs.getString("entries", "[]") ?: "[]")
        List(array.length()) { index ->
            val item = array.getJSONObject(index)
            ChapterPrompt(item.getString("id"), item.getString("name"), item.getString("body"))
        }.filter { it.id.isNotBlank() && it.name.isNotBlank() && it.body.isNotBlank() }
    }.getOrDefault(emptyList())

    fun selectedId(): String? = prefs.getString("active", null)
        ?.takeIf { id -> entries().any { it.id == id } }

    fun selectedPrompt(): ChapterPrompt? = entries().firstOrNull { it.id == selectedId() }

    fun select(id: String?) {
        require(id == null || entries().any { it.id == id })
        prefs.edit().putString("active", id).apply()
    }

    fun save(id: String?, name: String, body: String): ChapterPrompt {
        require(name.isNotBlank() && body.isNotBlank())
        val prompt = ChapterPrompt(id ?: UUID.randomUUID().toString(), name.trim(), body)
        val items = entries().toMutableList()
        val index = items.indexOfFirst { it.id == prompt.id }
        if (index >= 0) items[index] = prompt else items.add(prompt)
        write(items, selectedId())
        return prompt
    }

    fun remove(id: String) {
        write(entries().filterNot { it.id == id }, selectedId()?.takeUnless { it == id })
    }

    private fun write(items: List<ChapterPrompt>, active: String?) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("id", item.id).put("name", item.name).put("body", item.body))
        }
        prefs.edit().putString("entries", array.toString()).putString("active", active).apply()
    }
}

internal fun chapterPromptPrefix(body: String?): String =
    if (body.isNullOrBlank()) "" else body + "\n\n"
