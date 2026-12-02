package io.legado.app.help.book

import android.content.Context
import io.legado.app.R
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.MD5Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.commons.text.StringEscapeUtils

internal val Book.supportsChapterTransfer: Boolean
    get() = supportsReadAloud

internal enum class ChapterFileFormat(val extension: String, val mimeType: String) {
    TXT("txt", "text/plain"),
    MARKDOWN("md", "text/markdown"),
}

internal data class ChapterText(val title: String, val body: String) {
    val wordCount: Int
        get() = countChapterCharacters(body)

    fun appendTo(output: Appendable, format: ChapterFileFormat, first: Boolean) {
        if (!first) output.append("\n\n")
        if (format == ChapterFileFormat.MARKDOWN) {
            output.append("## ").append(escapeHeading(title))
        } else {
            output.append(title)
        }
        if (body.isNotEmpty()) output.append("\n\n").append(body)
    }
}

private val headingBreaks = Regex("[\r\n]+")
private val imageTag = Regex("""(?is)<img\b(?:[^>"']|"[^"]*"|'[^']*')*>""")
private val altAttribute = Regex("""(?is)\s+alt\s*=\s*(?:"([^"]*)"|'([^']*)')""")

private fun escapeHeading(title: String): String = buildString {
    for (character in title.replace(headingBreaks, " ")) {
        if (character in "\\*_[]<>#&") append('\\')
        append(character)
    }
}

internal fun countChapterCharacters(text: String): Int {
    var count = 0
    var offset = 0
    while (offset < text.length) {
        val codePoint = text.codePointAt(offset)
        if (!Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint)) count++
        offset += Character.charCount(codePoint)
    }
    return count
}

internal fun chapterTransferBody(content: String, plain: Boolean): String =
    if (plain) content else imageTag.replace(content) { match ->
        altAttribute.find(match.value)?.let {
            StringEscapeUtils.unescapeHtml4(it.groupValues[1].ifEmpty { it.groupValues[2] })
        }.orEmpty()
    }

internal fun chaptersInSourceOrder(chapters: List<BookChapter>, reversed: Boolean): List<BookChapter> =
    if (reversed) chapters.sortedByDescending(BookChapter::index) else chapters.sortedBy(BookChapter::index)

internal fun chapterRange(chapters: List<BookChapter>, start: BookChapter, end: BookChapter): Set<String> {
    val range = minOf(start.index, end.index)..maxOf(start.index, end.index)
    return chapters.asSequence().filter { it.index in range }.map(BookChapter::url).toSet()
}

internal class ChapterTransferException(val chapterTitle: String, cause: Exception) : Exception(cause)

internal class ChapterTextLoader(private val context: Context, private val book: Book) {
    private val source by lazy { appDb.bookSourceDao.getBookSource(book.origin) }

    suspend fun load(chapter: BookChapter, allowNetwork: Boolean): ChapterText? {
        try {
            if ((!book.isLocal && chapter.isVolume && chapter.url.startsWith(chapter.title)) ||
                (book.isLocalTxt && chapter.isVolume && chapter.start == chapter.end)
            ) return ChapterText(chapter.title, "")

            val raw = if (book.isLocal) {
                LocalBook.getContent(book, chapter, preserveOriginal = true)
            } else {
                withChapterCachePublication(book.bookUrl) {
                    BookHelp.getContent(book, chapter)
                }?.takeUnless {
                    it.startsWith("获取正文失败\n") || it.startsWith("获取本地书籍内容失败\n")
                } ?: if (allowNetwork) fetch(chapter) else return null
            }
            val body = raw?.let { chapterTransferBody(it, book.isLocalTxt || book.isUmd) }
            if (body == null || (body.isBlank() && !chapter.isVolume)) {
                throw NoStackTraceException(context.getString(R.string.chapter_transfer_empty))
            }
            return ChapterText(chapter.title, body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw ChapterTransferException(chapter.title, error)
        }
    }

    private suspend fun fetch(chapter: BookChapter): String {
        val bookSource = source
            ?: throw NoStackTraceException(context.getString(R.string.chapter_transfer_no_source))
        val nextIndex = chapter.index + if (book.getReverseToc()) -1 else 1
        val firstIndex = if (book.getReverseToc()) book.totalChapterNum - 1 else 0
        val nextUrl = (appDb.bookChapterDao.getChapter(book.bookUrl, nextIndex)
            ?: appDb.bookChapterDao.getChapter(book.bookUrl, firstIndex))?.url

        return withTimeoutOrNull(60_000) {
            WebBook.getContentAwait(
                bookSource, book, chapter.copy(), nextUrl, requireComplete = true,
            )
        } ?: throw NoStackTraceException(context.getString(R.string.chapter_transfer_timeout))
    }
}

/** Isolate history by book, using chapter URLs so display sorting and catalog reindexing keep it. */
internal object ChapterCopyHistory {
    private const val COPIED = "copied"

    private fun preferences(context: Context, bookUrl: String) =
        context.getSharedPreferences("chapter_copy_" + MD5Utils.md5Encode(bookUrl), Context.MODE_PRIVATE)

    @Synchronized
    fun get(context: Context, bookUrl: String): Set<String> =
        preferences(context, bookUrl).getStringSet(COPIED, emptySet()).orEmpty().toSet()

    @Synchronized
    fun markCopied(context: Context, bookUrl: String, chapterUrls: Set<String>): Boolean =
        preferences(context, bookUrl).edit()
            .putStringSet(COPIED, get(context, bookUrl) + chapterUrls)
            .commit()

    @Synchronized
    fun reset(context: Context, bookUrl: String): Boolean =
        preferences(context, bookUrl).edit().remove(COPIED).commit()
}
