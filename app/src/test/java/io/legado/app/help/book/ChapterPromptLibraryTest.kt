package io.legado.app.help.book

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.ui.design.theme.InterfaceFontTestApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = InterfaceFontTestApplication::class)
class ChapterPromptLibraryTest {
    @Test
    fun selectedPromptPersistsAndEditingAndDeletionPreserveSelectionRules() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("chapter_copy_prompts", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val library = ChapterPromptLibrary(context)
            assertNull(library.selectedPrompt())
            val first = library.save(null, "Outline", "第一行\n第二行")
            val second = library.save(null, "Translate", "Translate this")
            library.select(first.id)
            val reopened = ChapterPromptLibrary(context)
            assertEquals(first, reopened.selectedPrompt())
            reopened.save(first.id, "Revised", "Updated\nPrompt")
            assertEquals("Updated\nPrompt", reopened.selectedPrompt()?.body)
            reopened.select(null)
            assertNull(reopened.selectedPrompt())
            reopened.select(second.id)
            reopened.remove(second.id)
            assertNull(reopened.selectedPrompt())
            assertEquals(listOf(first.id), reopened.entries().map { it.id })
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun promptPrefixIsOptionalAndAppearsOnlyOnceBeforeAllChapters() {
        assertEquals("", chapterPromptPrefix(null))
        assertEquals("", chapterPromptPrefix("  "))
        val result = buildString {
            append(chapterPromptPrefix("Analyze\ncarefully"))
            ChapterText("Chapter 1", "Text A").appendTo(this, ChapterFileFormat.TXT, first = true)
            ChapterText("Chapter 2", "Text B").appendTo(this, ChapterFileFormat.TXT, first = false)
        }
        assertEquals("Analyze\ncarefully\n\nChapter 1\n\nText A\n\nChapter 2\n\nText B", result)
    }
}
