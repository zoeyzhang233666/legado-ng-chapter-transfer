package io.legado.app.help.book

import android.app.Activity
import android.content.ClipData
import android.graphics.Rect
import android.os.Bundle
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.net.toUri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.ui.book.toc.TocActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ChapterTransferDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun txtUsesTheLocalChapterParserAndKeepsIndentAndParagraphBreaks() = runBlocking(Dispatchers.IO) {
        val file = File.createTempFile("transfer-", ".txt", context.cacheDir)
        try {
            file.writeText("第1章 开始\n  第一段。\n\n  第二段。\n第2章 中间\n另一段。\n第3章 结束\n最终段。")
            val book = localBook(file)
            val chapters = LocalBook.getChapterList(book)
            assertEquals(3, chapters.size)
            val loader = ChapterTextLoader(context, book)
            val first = checkNotNull(loader.load(chapters.first(), allowNetwork = false))
            assertEquals("第1章 开始", first.title)
            assertTrue(first.body.contains("  第一段。\n\n  第二段。"))
            assertFalse(first.body.contains("另一段。"))
            assertEquals(8, first.wordCount)
        } finally {
            file.delete()
        }
    }

    @Test
    fun epubUsesSpineToGetTheWholeChapterOffline() = runBlocking(Dispatchers.IO) {
        val file = File.createTempFile("transfer-", ".epub", context.cacheDir)
        try {
            writeEpub(file)
            val book = localBook(file)
            val chapters = LocalBook.getChapterList(book)
            assertEquals(listOf("Section One", "Section Two"), chapters.map { it.title })
            val loader = ChapterTextLoader(context, book)
            val first = checkNotNull(loader.load(chapters.first(), allowNetwork = false))
            assertTrue(first.body.indexOf("First paragraph.") >= 0)
            assertTrue(first.body.substringAfter("First paragraph.").substringBefore("Second paragraph.").contains('\n'))
            assertTrue(first.body.contains("Second paragraph."))
            assertFalse(first.body.contains("Another chapter."))
        } finally {
            file.delete()
        }
    }

    @Test
    fun onlineChaptersAreUnknownUntilFetchedAndHttpFailureOnPageTwoKeepsItUncached() =
        runBlocking(Dispatchers.IO) {
            ChapterServer().use { server ->
                val source = BookSource(
                    bookSourceUrl = server.url,
                    bookSourceName = "Chapter transfer test",
                    ruleContent = ContentRule(content = "@css:#text@html", nextContentUrl = "@css:a.next@href"),
                )
                val book = Book(
                    name = UUID.randomUUID().toString(),
                    origin = source.bookSourceUrl,
                    tocUrl = server.url,
                    bookUrl = server.url + "/book",
                    totalChapterNum = 2,
                    type = BookType.text,
                )
                val chapters = listOf(
                    BookChapter(title = "Good", index = 0, url = server.url + "/good", bookUrl = book.bookUrl),
                    BookChapter(title = "Broken", index = 1, url = server.url + "/broken", bookUrl = book.bookUrl),
                )
                appDb.bookSourceDao.insert(source)
                appDb.bookDao.insert(book)
                appDb.bookChapterDao.insert(*chapters.toTypedArray())
                try {
                    val loader = ChapterTextLoader(context, book)
                    assertNull(loader.load(chapters[0], allowNetwork = false))
                    val full = checkNotNull(loader.load(chapters[0], allowNetwork = true))
                    assertTrue(full.body.indexOf("First page.") in 0 until full.body.indexOf("Second page."))
                    assertEquals(full, loader.load(chapters[0], allowNetwork = false))
                    val failure = runCatching { loader.load(chapters[1], allowNetwork = true) }.exceptionOrNull()
                    assertTrue(failure.toString(), failure is ChapterTransferException)
                    assertNull(loader.load(chapters[1], allowNetwork = false))
                } finally {
                    chapters.forEach { BookHelp.delContent(book, it) }
                    appDb.bookDao.delete(book)
                    appDb.bookSourceDao.delete(source)
                }
            }
        }

    @Test
    fun catalogLongPressCopiesAndMultiselectTracksRangeAndHistory() {
        val file = File.createTempFile("transfer-ui-", ".txt", context.cacheDir)
        file.writeText("第1章 开始\n第一正文。\n第2章 中间\n第二正文。\n第3章 结束\n第三正文。")
        val book = localBook(file)
        val chapters = LocalBook.getChapterList(book)
        val titles = chapters.map { it.title }
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        val intent = Intent(context, TocActivity::class.java).putExtra("bookUrl", book.bookUrl)
        try {
            ActivityScenario.launch<TocActivity>(intent).use { scenario ->
                click(titles[2], AccessibilityNodeInfo.ACTION_LONG_CLICK)
                click(context.getString(R.string.chapter_transfer_copy))
                waitUntil { ChapterCopyHistory.get(context, book.bookUrl) == setOf(chapters[2].url) }
                assertTrue(clipboard(scenario).contains("第三正文。"))

                click(titles[2], AccessibilityNodeInfo.ACTION_LONG_CLICK)
                click(context.getString(R.string.chapter_transfer_select))
                click(titles[0])
                click(context.getString(R.string.chapter_transfer_copy_selected))
                waitUntil { ChapterCopyHistory.get(context, book.bookUrl).size == 2 }
                val selected = clipboard(scenario)
                assertTrue(selected.indexOf("第一正文。") in 0 until selected.indexOf("第三正文。"))
                assertFalse(selected.contains("第二正文。"))

                click(context.getString(R.string.menu))
                click(context.getString(R.string.chapter_transfer_clear))
                click(context.getString(R.string.menu))
                click(context.getString(R.string.select_all))
                waitForLabel(context.getString(R.string.chapter_transfer_total, 3, 15))
                click(context.getString(R.string.menu))
                click(context.getString(R.string.chapter_transfer_invert))
                waitForLabel(context.getString(R.string.chapter_transfer_total, 0, 0))
                click(context.getString(R.string.menu))
                click(context.getString(R.string.chapter_transfer_range))
                click(titles[2])
                click(titles[0])
                click(context.getString(R.string.chapter_transfer_copy_selected))
                waitUntil { ChapterCopyHistory.get(context, book.bookUrl).size == 3 }
                assertTrue(clipboard(scenario).contains("第二正文。"))

                verifyExport(file.nameWithoutExtension, "TXT", "txt", "第一正文。")
                verifyExport(file.nameWithoutExtension, "Markdown", "md", "## " + titles[0])
                assertEquals(3, ChapterCopyHistory.get(context, book.bookUrl).size)

                click(context.getString(R.string.menu))
                click(context.getString(R.string.chapter_transfer_exit))
                click(context.getString(R.string.menu))
                click(context.getString(R.string.chapter_transfer_uncopied))
                waitUntil { findNode(instrumentation.uiAutomation.rootInActiveWindow, titles[0]) == null }
                click(context.getString(R.string.menu))
                click(context.getString(R.string.chapter_transfer_reset))
                click(context.getString(android.R.string.ok))
                waitUntil { ChapterCopyHistory.get(context, book.bookUrl).isEmpty() }
                waitUntil { findNode(instrumentation.uiAutomation.rootInActiveWindow, titles[0]) != null }
            }
        } finally {
            ChapterCopyHistory.reset(context, book.bookUrl)
            appDb.bookDao.delete(book)
            file.delete()
        }
    }

    @Test
    fun tooMuchTextKeepsThePreviousClipboardAndOffersFileExport() {
        val file = File.createTempFile("transfer-large-", ".txt", context.cacheDir)
        file.writeText("第1章 大章节\n" + ("正文".repeat(50) + "\n").repeat(2_500) + "\n最后一行。")
        val book = localBook(file).apply { setSplitLongChapter(false) }
        val chapters = LocalBook.getChapterList(book)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        val intent = Intent(context, TocActivity::class.java).putExtra("bookUrl", book.bookUrl)
        try {
            ActivityScenario.launch<TocActivity>(intent).use { scenario ->
                waitForLabel(chapters.single().title)
                scenario.onActivity {
                    it.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("fixture", "previous clipboard"))
                }
                click(chapters.single().title, AccessibilityNodeInfo.ACTION_LONG_CLICK)
                click(context.getString(R.string.chapter_transfer_copy))
                waitForLabel(context.getString(R.string.chapter_transfer_clipboard_large))
                waitForLabel(context.getString(R.string.export))
                click(context.getString(android.R.string.cancel))
                assertEquals("previous clipboard", clipboard(scenario))
                assertTrue(ChapterCopyHistory.get(context, book.bookUrl).isEmpty())
            }
        } finally {
            ChapterCopyHistory.reset(context, book.bookUrl)
            appDb.bookDao.delete(book)
            file.delete()
        }
    }

    @Test
    fun readerToolbarsAndDrawerCopyWithOrWithoutAPrompt() {
        val file = File.createTempFile("reader-copy-", ".txt", context.cacheDir)
        file.writeText("第1章 第一节\n第一正文。\n第2章 第二节\n第二正文。")
        val book = localBook(file)
        val chapters = LocalBook.getChapterList(book)
        assertEquals(2, chapters.size)
        val preferences = context.defaultSharedPreferences
        val priorRailOrder = preferences.getString(PreferKey.readFloatingToolOrder, null)
        val priorBottomOrder = preferences.getString(PreferKey.readBottomToolbarOrder, null)
        val priorRailVisibility = preferences.getBoolean(PreferKey.showBrightnessView, true)
        preferences.edit()
            .putString(PreferKey.readFloatingToolOrder, "brightness,search,replace,theme,ai")
            .putString(PreferKey.readBottomToolbarOrder, "catalog,read_aloud,interface,more")
            .putBoolean(PreferKey.showBrightnessView, true)
            .commit()
        val library = ChapterPromptLibrary(context)
        val priorPrompt = library.selectedId()
        var createdPromptId: String? = null
        library.select(null)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        val intent = Intent(context, ReadBookActivity::class.java).putExtra("bookUrl", book.bookUrl)
        try {
            ActivityScenario.launch<ReadBookActivity>(intent).use { scenario ->
                waitUntil("reader content") { ReadBook.curTextChapter?.chapter?.bookUrl == book.bookUrl }
                scenario.onActivity { it.showActionMenu() }
                waitForLabel("ll_copy_chapter")
                val copyLabel = context.getString(R.string.chapter_transfer_copy_short)
                val dockLabel = context.getString(R.string.adjust_pos)
                fun railButton(label: String) = checkNotNull(findNode(
                    instrumentation.uiAutomation.rootInActiveWindow, label,
                ) { it.viewIdResourceName == null && it.contentDescription?.toString() == label })
                fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
                val initialX = bounds(railButton(copyLabel)).centerX()

                click("ll_copy_chapter")
                waitUntil("bottom toolbar copied the chapter") {
                    chapters.first().url in ChapterCopyHistory.get(context, book.bookUrl)
                }
                val plain = clipboard(scenario) { it.startsWith(chapters.first().title) }
                assertTrue(plain.contains("第一正文。"))
                touch(railButton(copyLabel), long = true)
                waitForLabel(context.getString(R.string.chapter_prompt_library))
                click(context.getString(R.string.chapter_prompt_add))
                val name = "Reader fixture " + UUID.randomUUID().toString().take(8)
                val prefix = "先列出大纲，再逐段解释。"
                enterText(context.getString(R.string.chapter_prompt_name), name)
                enterText(context.getString(R.string.chapter_prompt_body), prefix)
                click(context.getString(R.string.chapter_prompt_save))
                waitUntil("saved prompt") {
                    createdPromptId = library.entries().find { it.name == name }?.id
                    createdPromptId != null
                }
                click(name)
                waitForLabel(copyLabel)
                touch(railButton(copyLabel))
                assertTrue(clipboard(scenario) { it.startsWith(prefix) }.contains("第一正文。"))
                touch(railButton(dockLabel))
                waitUntil("copy moved to opposite side") {
                    runCatching { bounds(railButton(copyLabel)).centerX() }.getOrDefault(initialX) != initialX
                }
                scenario.onActivity {
                    it.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("fixture", "opposite side"))
                }
                touch(railButton(copyLabel))
                assertTrue(clipboard(scenario) { it.startsWith(prefix) }.contains("第一正文。"))

                click("ll_catalog")
                waitForLabel(chapters[1].title)
                val chapterRow = checkNotNull(findNode(
                    instrumentation.uiAutomation.rootInActiveWindow, chapters[1].title,
                ))
                touch(chapterRow, long = true)
                waitForLabel(context.getString(R.string.chapter_transfer_copy_selected))
                click(chapters.first().title)
                click(context.getString(R.string.chapter_transfer_copy_selected))
                val batch = clipboard(scenario) { it.startsWith(prefix) && it.contains("第二正文。") }
                assertEquals(1, batch.split(prefix).size - 1)
                assertTrue(batch.indexOf("第一正文。") in 0 until batch.indexOf("第二正文。"))
                assertEquals(0, ReadBook.durChapterIndex)
                shell("input keyevent KEYCODE_BACK")
                waitUntil("return to reader") { scenario.state == Lifecycle.State.RESUMED }
                scenario.onActivity { it.showActionMenu() }
                click("ll_copy_chapter", AccessibilityNodeInfo.ACTION_LONG_CLICK)
                click(context.getString(R.string.chapter_prompt_none))
                click("ll_copy_chapter")
                assertTrue(clipboard(scenario) { it.startsWith(chapters.first().title) }.contains("第一正文。"))

                click("ll_copy_chapter", AccessibilityNodeInfo.ACTION_LONG_CLICK)
                click(context.getString(R.string.chapter_prompt_manage))
                click(name)
                val edited = "请翻译成英文。"
                enterText(prefix, edited)
                click(context.getString(R.string.chapter_prompt_save))
                click(name)
                click("ll_copy_chapter")
                assertTrue(clipboard(scenario) { it.startsWith(edited) }.contains("第一正文。"))
                click("ll_copy_chapter", AccessibilityNodeInfo.ACTION_LONG_CLICK)
                click(context.getString(R.string.chapter_prompt_manage))
                click(name)
                click(context.getString(R.string.chapter_prompt_delete))
                waitForLabel(context.getString(R.string.chapter_prompt_delete_confirm))
                click(context.getString(R.string.chapter_prompt_delete))
                waitUntil("delete the prompt") { library.entries().none { it.name == name } }
                assertNull(library.selectedId())
            }
        } finally {
            createdPromptId?.let(library::remove)
            library.select(priorPrompt)
            preferences.edit()
                .putString(PreferKey.readFloatingToolOrder, priorRailOrder)
                .putString(PreferKey.readBottomToolbarOrder, priorBottomOrder)
                .putBoolean(PreferKey.showBrightnessView, priorRailVisibility)
                .commit()
            ChapterCopyHistory.reset(context, book.bookUrl)
            appDb.bookDao.delete(book)
            file.delete()
        }
    }

    @Test
    fun leavingAnOnlineBookSkipsTheOldShelfPromptAndManualAddStillWorks() {
        ChapterServer().use { server ->
            val source = BookSource(
                bookSourceUrl = server.url,
                bookSourceName = "Reader shelf fixture",
                ruleContent = ContentRule(content = "@css:#text@html"),
            )
            val book = Book(
                name = UUID.randomUUID().toString(),
                origin = source.bookSourceUrl,
                tocUrl = server.url,
                bookUrl = server.url + "/book",
                totalChapterNum = 1,
                type = BookType.text or BookType.notShelf,
            )
            val chapter = BookChapter(title = "Shelf fixture chapter", index = 0, url = server.url + "/good", bookUrl = book.bookUrl)
            val preferences = context.defaultSharedPreferences
            val hadPreference = preferences.contains(PreferKey.showAddToShelfAlert)
            val previous = preferences.getBoolean(PreferKey.showAddToShelfAlert, false)
            preferences.edit().putBoolean(PreferKey.showAddToShelfAlert, true).commit()
            appDb.bookSourceDao.insert(source)
            val intent = Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", book.bookUrl)
                .putExtra("inBookshelf", false)
            try {
                appDb.bookDao.insert(book)
                appDb.bookChapterDao.insert(chapter)
                ActivityScenario.launch<ReadBookActivity>(intent).use { scenario ->
                    waitUntil("online reader content") { ReadBook.curTextChapter?.chapter?.bookUrl == book.bookUrl }
                    scenario.onActivity { it.finish() }
                    waitUntil("exit without bookshelf prompt") { scenario.state == Lifecycle.State.DESTROYED }
                    assertNull(appDb.bookDao.getBook(book.bookUrl))
                }
                appDb.bookDao.insert(book)
                appDb.bookChapterDao.insert(chapter)
                ActivityScenario.launch<ReadBookActivity>(intent).use { scenario ->
                    waitUntil("online reader content") { ReadBook.curTextChapter?.chapter?.bookUrl == book.bookUrl }
                    scenario.onActivity { it.showActionMenu() }
                    click(context.getString(androidx.appcompat.R.string.abc_action_menu_overflow_description))
                    click(context.getString(R.string.add_to_bookshelf))
                    waitUntil("manually added book") { appDb.bookDao.getBook(book.bookUrl)?.isNotShelf == false }
                    scenario.onActivity { it.finish() }
                    waitUntil("exit after manual add") { scenario.state == Lifecycle.State.DESTROYED }
                    assertEquals(false, appDb.bookDao.getBook(book.bookUrl)?.isNotShelf)
                }
            } finally {
                preferences.edit().apply {
                    if (hadPreference) putBoolean(PreferKey.showAddToShelfAlert, previous)
                    else remove(PreferKey.showAddToShelfAlert)
                }.commit()
                BookHelp.delContent(book, chapter)
                appDb.bookDao.delete(book)
                appDb.bookSourceDao.delete(source)
            }
        }
    }

    private fun touch(node: AccessibilityNodeInfo, long: Boolean = false) {
        val bounds = Rect().also(node::getBoundsInScreen)
        val x = bounds.centerX()
        val y = bounds.centerY()
        shell(if (long) "input swipe $x $y $x $y 650" else "input tap $x $y")
    }

    private fun enterText(hint: String, text: String) {
        waitUntil(hint) {
            findNode(instrumentation.uiAutomation.rootInActiveWindow, hint)?.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
            ) == true
        }
    }

    private fun waitForLabel(label: String) {
        waitUntil(description = label) {
            findNode(instrumentation.uiAutomation.rootInActiveWindow, label) != null
        }
    }

    private fun verifyExport(name: String, format: String, extension: String, prefix: String) {
        val path = "/sdcard/Download/" + name + "." + extension
        try {
            click(context.getString(R.string.chapter_transfer_export))
            click(format)
            click("action_menu_save")
            var output = ""
            waitUntil(description = "exported " + extension) {
                output = shell("cat " + path)
                output.contains("第三正文。")
            }
            assertTrue(output, output.contains(prefix))
            assertTrue(output.indexOf("第一正文。") in 0 until output.indexOf("第二正文。"))
            assertTrue(output.indexOf("第二正文。") in 0 until output.indexOf("第三正文。"))
        } finally {
            shell("rm -f " + path)
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun <A : Activity> clipboard(
        scenario: ActivityScenario<A>,
        matches: (String) -> Boolean = { true },
    ): String {
        var text: CharSequence? = null
        waitUntil {
            scenario.onActivity {
                text = it.getSystemService(ClipboardManager::class.java)
                    .primaryClip?.getItemAt(0)?.text
            }
            text?.toString()?.let(matches) == true
        }
        return text.toString()
    }

    private fun click(label: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK) {
        waitUntil(description = label) {
            var node = findNode(instrumentation.uiAutomation.rootInActiveWindow, label)
            while (node != null) {
                if (node.performAction(action)) return@waitUntil true
                node = node.parent
            }
            false
        }
    }

    private fun findNode(
        node: AccessibilityNodeInfo?,
        label: String,
        matches: (AccessibilityNodeInfo) -> Boolean = { true },
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if ((node.text?.toString().equals(label, ignoreCase = true) ||
                node.contentDescription?.toString().equals(label, ignoreCase = true) ||
                node.viewIdResourceName?.substringAfterLast('/') == label ||
                (android.os.Build.VERSION.SDK_INT >= 26 && node.hintText?.toString() == label) ||
                (label == "action_menu_save" && node.text?.toString().equals("save", ignoreCase = true))) &&
            matches(node)
        ) return node
        for (index in 0 until node.childCount) {
            findNode(node.getChild(index), label, matches)?.let { return it }
        }
        return null
    }

    private fun waitUntil(description: String = "condition", condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            if (condition()) return
            SystemClock.sleep(120)
        } while (SystemClock.uptimeMillis() < deadline)
        val activeWindow = instrumentation.uiAutomation.rootInActiveWindow
        val labels = mutableListOf<String>()
        fun collectLabels(node: AccessibilityNodeInfo?) {
            if (node == null || labels.size >= 25) return
            node.text?.toString()?.takeIf(String::isNotBlank)?.let(labels::add)
            for (index in 0 until node.childCount) collectLabels(node.getChild(index))
        }
        collectLabels(activeWindow)
        error("Timed out waiting for " + description + " in " + activeWindow?.packageName + ": " + labels)
    }

    private fun localBook(file: File) = Book(
        name = file.nameWithoutExtension,
        originName = file.name,
        tocUrl = if (file.extension == "txt") """^第[0-9]+章[^\r\n]*""" else "",
        charset = if (file.extension == "txt") "UTF-8" else null,
        bookUrl = file.toUri().toString(),
        type = BookType.text or BookType.local,
    )

    private fun writeEpub(file: File) {
        val entries = linkedMapOf(
            "mimetype" to "application/epub+zip",
            "META-INF/container.xml" to """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent(),
            "book.opf" to """
                <?xml version="1.0"?>
                <package version="2.0" unique-identifier="id" xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="id">urn:chapter-transfer-test</dc:identifier>
                    <dc:title>Transfer Test</dc:title><dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>
                    <item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="one"/><itemref idref="two"/></spine>
                </package>
            """.trimIndent(),
            "toc.ncx" to """
                <?xml version="1.0"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                 <head><meta name="dtb:uid" content="urn:chapter-transfer-test"/></head>
                 <docTitle><text>Transfer Test</text></docTitle>
                 <navMap>
                  <navPoint id="one" playOrder="1"><navLabel><text>Section One</text></navLabel><content src="one.xhtml"/></navPoint>
                  <navPoint id="two" playOrder="2"><navLabel><text>Section Two</text></navLabel><content src="two.xhtml"/></navPoint>
                 </navMap>
                </ncx>
            """.trimIndent(),
            "one.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Section One</title></head>
                <body><p>First paragraph.</p><p>Second paragraph.</p></body></html>""",
            "two.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Section Two</title></head>
                <body><p>Another chapter.</p></body></html>""",
        )
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private class ChapterServer : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:" + socket.localPort

        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val request = runCatching { socket.accept() }.getOrNull() ?: break
                request.use {
                    val input = request.getInputStream().bufferedReader()
                    val path = input.readLine().orEmpty().split(' ').getOrNull(1)
                    while (!input.readLine().isNullOrEmpty()) Unit
                    val html = when (path) {
                        "/good" -> """<div id="text"><p>First page.</p></div><a class="next" href="/good2">Next</a>"""
                        "/good2" -> """<div id="text"><p>Second page.</p></div>"""
                        "/broken" -> """<div id="text"><p>Incomplete text.</p></div><a class="next" href="/fail">Next</a>"""
                        else -> null
                    }
                    val status = if (html == null) "503 Service Unavailable" else "200 OK"
                    val payload = html.orEmpty().toByteArray()
                    request.getOutputStream().apply {
                        write(("HTTP/1.1 " + status + "\r\nContent-Type: text/html; charset=UTF-8\r\nContent-Length: " +
                            payload.size + "\r\nConnection: close\r\n\r\n").toByteArray())
                        write(payload)
                        flush()
                    }
                }
            }
        }

        override fun close() {
            socket.close()
            worker.join(2_000)
        }
    }
}
