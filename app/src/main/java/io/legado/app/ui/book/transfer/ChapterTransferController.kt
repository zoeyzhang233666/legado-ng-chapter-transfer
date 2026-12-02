package io.legado.app.ui.book.transfer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.ChapterCopyHistory
import io.legado.app.help.book.ChapterPromptLibrary
import io.legado.app.help.book.chapterPromptPrefix
import io.legado.app.help.book.ChapterFileFormat
import io.legado.app.help.book.ChapterTextLoader
import io.legado.app.help.book.ChapterTransferException
import io.legado.app.help.book.chaptersInSourceOrder
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class ChapterTransferController(private val activity: ComponentActivity) {
    private val stagingDir get() = File(activity.cacheDir, "chapter-exports")
    private var job: Job? = null
    private var pendingFile: File? = null
    private var lastProgressUpdate = 0L
    private val txtDocument = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument(ChapterFileFormat.TXT.mimeType),
        ::saveDocument,
    )
    private val markdownDocument = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument(ChapterFileFormat.MARKDOWN.mimeType),
        ::saveDocument,
    )
    private val busy get() = job?.isActive == true || pendingFile != null

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply { putString(STATE_KEY, pendingFile?.name) }
        }
    }

    fun restore() {
        pendingFile = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)
            ?.getString(STATE_KEY)?.let { File(stagingDir, it) }
    }

    fun copy(
        book: Book,
        chapters: () -> List<BookChapter>,
        onCounts: (Map<String, Int>) -> Unit = {},
        onCopied: () -> Unit = {},
    ) {
        if (busy) return
        val prefix = chapterPromptPrefix(ChapterPromptLibrary(activity).selectedPrompt()?.body)
        job = activity.lifecycleScope.launch {
            val dialog = showProgress()
            val results = linkedMapOf<String, Int>()
            try {
                val selected = withContext(IO) { chapters() }
                val text = withContext(IO) {
                    val buffer = StringBuilder(prefix)
                    val loader = ChapterTextLoader(activity, book)
                    val ordered = chaptersInSourceOrder(selected, book.getReverseToc())
                    check(ordered.isNotEmpty()) { activity.getString(R.string.chapter_transfer_missing) }
                    ordered.forEachIndexed { index, chapter ->
                        updateProgress(dialog, index, ordered.size)
                        val part = checkNotNull(loader.load(chapter, allowNetwork = true))
                        results[chapter.url] = part.wordCount
                        // Binder's 1 MiB buffer is shared. Leave room for UTF-16 parcel overhead.
                        if (buffer.length.toLong() + part.title.length + part.body.length + 4 > MAX_CLIPBOARD_CHARS) {
                            throw ClipboardUnavailable()
                        }
                        part.appendTo(buffer, ChapterFileFormat.TXT, first = index == 0)
                    }
                    buffer.toString()
                }
                try {
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(book.name, text))
                } catch (error: RuntimeException) {
                    throw ClipboardUnavailable(error)
                }
                val recorded = withContext(NonCancellable + IO) {
                    ChapterCopyHistory.markCopied(activity, book.bookUrl, results.keys)
                }
                onCopied()
                activity.toastOnUi(
                    if (recorded) activity.getString(R.string.chapter_transfer_copied, results.size)
                    else activity.getString(R.string.chapter_transfer_history_failed),
                )
            } catch (error: ClipboardUnavailable) {
                dialog.dismiss()
                AlertDialog.Builder(activity)
                    .setMessage(
                        if (error.cause == null) R.string.chapter_transfer_clipboard_large
                        else R.string.chapter_transfer_clipboard_failed,
                    )
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.export) { _, _ ->
                        chooseExport(book, chapters, onCounts, prefix)
                    }.show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showError(error)
            } finally {
                // Only successful chapter retrieval contributes to the TOC counts.
                onCounts(results)
                dialog.dismiss()
            }
        }
    }

    fun chooseExport(
        book: Book,
        chapters: () -> List<BookChapter>,
        onCounts: (Map<String, Int>) -> Unit = {},
        prefix: String = "",
    ) {
        if (busy) return
        val formats = ChapterFileFormat.entries
        AlertDialog.Builder(activity)
            .setTitle(R.string.chapter_transfer_export)
            .setItems(arrayOf("TXT", "Markdown")) { _, index ->
                prepareExport(book, chapters, formats[index], onCounts, prefix)
            }.show()
    }

    fun count(
        book: Book,
        chapters: List<BookChapter>,
        onCounts: (Map<String, Int>) -> Unit,
    ) {
        if (busy || chapters.isEmpty()) return
        job = activity.lifecycleScope.launch {
            val dialog = showProgress()
            val counts = linkedMapOf<String, Int>()
            try {
                withContext(IO) {
                    val loader = ChapterTextLoader(activity, book)
                    val ordered = chaptersInSourceOrder(chapters, book.getReverseToc())
                    ordered.forEachIndexed { index, chapter ->
                        updateProgress(dialog, index, ordered.size)
                        counts[chapter.url] = checkNotNull(loader.load(chapter, allowNetwork = true)).wordCount
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showError(error)
            } finally {
                onCounts(counts)
                dialog.dismiss()
            }
        }
    }

    private fun prepareExport(
        book: Book,
        chapters: () -> List<BookChapter>,
        format: ChapterFileFormat,
        onCounts: (Map<String, Int>) -> Unit,
        prefix: String,
    ) {
        if (busy) return
        job = activity.lifecycleScope.launch {
            val dialog = showProgress()
            val counts = linkedMapOf<String, Int>()
            var staged: File? = null
            try {
                withContext(IO) {
                    val ordered = chaptersInSourceOrder(chapters(), book.getReverseToc())
                    check(ordered.isNotEmpty()) { activity.getString(R.string.chapter_transfer_missing) }
                    stagingDir.mkdirs()
                    val old = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L
                    stagingDir.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
                    val file = File.createTempFile("chapters-", ".tmp", stagingDir)
                    staged = file
                    file.bufferedWriter(Charsets.UTF_8).use { output ->
                        output.write(prefix)
                        val loader = ChapterTextLoader(activity, book)
                        ordered.forEachIndexed { index, chapter ->
                            updateProgress(dialog, index, ordered.size)
                            val part = checkNotNull(loader.load(chapter, allowNetwork = true))
                            counts[chapter.url] = part.wordCount
                            part.appendTo(output, format, first = index == 0)
                        }
                    }
                }
                val name = book.name.replace(Regex("""[\x00-\x1f/\\:*?"<>|]"""), "_").take(100)
                val launcher = if (format == ChapterFileFormat.TXT) txtDocument else markdownDocument
                pendingFile = staged
                dialog.dismiss()
                launcher.launch(name + "." + format.extension)
                staged = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                pendingFile = null
                showError(error)
            } finally {
                if (staged != null) withContext(NonCancellable + IO) { staged?.delete() }
                onCounts(counts)
                dialog.dismiss()
            }
        }
    }

    private fun saveDocument(uri: Uri?) {
        val file = pendingFile
        pendingFile = null
        if (file == null) {
            if (uri != null) activity.toastOnUi(R.string.chapter_transfer_failed)
            return
        }
        job = activity.lifecycleScope.launch {
            val dialog = if (uri != null) showProgress().setText(R.string.chapter_transfer_saving) else null
            var saved = false
            try {
                if (uri != null) {
                    withContext(IO) {
                        val resolver = activity.contentResolver
                        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException()
                        output.use {
                            file.inputStream().use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val size = input.read(buffer)
                                    if (size < 0) break
                                    output.write(buffer, 0, size)
                                }
                            }
                        }
                        saved = true
                    }
                    activity.toastOnUi(R.string.chapter_transfer_exported)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showError(error)
            } finally {
                withContext(NonCancellable + IO) {
                    file.delete()
                    if (uri != null && !saved) {
                        runCatching { DocumentsContract.deleteDocument(activity.contentResolver, uri) }
                    }
                }
                dialog?.dismiss()
            }
        }
    }

    private fun showProgress(): WaitDialog = WaitDialog(activity).apply {
        lastProgressUpdate = 0L
        setOnCancelListener { job?.cancel() }
        show()
    }

    private suspend fun updateProgress(dialog: WaitDialog, index: Int, size: Int) {
        currentCoroutineContext().ensureActive()
        val now = SystemClock.elapsedRealtime()
        if (index != 0 && index != size - 1 && now - lastProgressUpdate < 100) return
        lastProgressUpdate = now
        withContext(Main) {
            dialog.setText(activity.getString(R.string.chapter_transfer_progress, index + 1, size))
        }
    }

    private fun showError(error: Exception) {
        val message = if (error is ChapterTransferException) {
            activity.getString(
                R.string.chapter_transfer_chapter_failed, error.chapterTitle,
                error.cause?.localizedMessage.orEmpty().lineSequence().first().take(200),
            )
        } else error.localizedMessage?.take(200).orEmpty()
        AlertDialog.Builder(activity)
            .setTitle(R.string.chapter_transfer_failed)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private class ClipboardUnavailable(cause: Throwable? = null) : Exception(cause)

    private companion object {
        const val MAX_CLIPBOARD_CHARS = 240_000
        const val STATE_KEY = "chapter-export"
    }
}
