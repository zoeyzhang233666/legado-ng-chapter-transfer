package io.legado.app.help.book

import io.legado.app.data.entities.BookChapter
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterTransferTest {
    @Test
    fun nonconsecutiveChoicesKeepOriginalOrderEvenAfterReversingTheCatalog() {
        val chapters = listOf(chapter("third", 0), chapter("first", 2))
        assertEquals(listOf("first", "third"), chaptersInSourceOrder(chapters, reversed = true).map { it.url })
        assertEquals(listOf("third", "first"), chaptersInSourceOrder(chapters, reversed = false).map { it.url })
    }

    @Test
    fun rangeUsesTheWholeCatalogAndIncludesBothEndpointsRegardlessOfTapOrder() {
        val first = chapter("first", 5)
        val middle = chapter("middle-hidden-by-search", 6)
        val last = chapter("last", 7)
        val all = listOf(chapter("outside", 0), first, middle, last)
        assertEquals(setOf(first.url, middle.url, last.url), chapterRange(all, last, first))
        assertEquals(setOf(first.url), chapterRange(all, first, first))
    }

    @Test
    fun clipboardAndMarkdownKeepEveryTextLine() {
        val first = ChapterText("第 1 章 #标题", "  缩进\r\n\r\n第二段\n")
        val last = ChapterText("第 3 章", "尾部")
        fun merged(format: ChapterFileFormat) = buildString {
            first.appendTo(this, format, first = true)
            last.appendTo(this, format, first = false)
        }
        assertEquals(
            "第 1 章 #标题\n\n  缩进\r\n\r\n第二段\n\n\n第 3 章\n\n尾部",
            merged(ChapterFileFormat.TXT),
        )
        assertEquals(
            "## 第 1 章 \\#标题\n\n  缩进\r\n\r\n第二段\n\n\n## 第 3 章\n\n尾部",
            merged(ChapterFileFormat.MARKDOWN),
        )
    }

    @Test
    fun countsUnicodeCharactersWithoutWhitespaceAndKeepsLiteralTxtMarkup() {
        val text = "　甲𠀀!\r\n A\u00a0"
        assertEquals(4, countChapterCharacters(text))
        val content = "一\n<img src=\"data:image/png;base64,abc>def\" alt=\"A &amp; B\">\n二"
        assertEquals(content, chapterTransferBody(content, plain = true))
        assertEquals("一\nA & B\n二", chapterTransferBody(content, plain = false))
    }

    private fun chapter(url: String, index: Int) = BookChapter(url = url, index = index)
}
