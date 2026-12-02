package io.legado.app.ui.book.toc

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.ComposeActivityBinding
import io.legado.app.base.VMBaseActivity
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.Theme
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ChapterCopyHistory
import io.legado.app.help.book.ChapterTextLoader
import io.legado.app.help.book.ChapterTransferException
import io.legado.app.help.book.chapterRange
import io.legado.app.help.book.chaptersInSourceOrder
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.supportsChapterTransfer
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isLocalTxt
import io.legado.app.help.book.isVideo
import io.legado.app.help.config.AppConfig
import io.legado.app.help.exoplayer.AudioDownloadCache
import io.legado.app.model.ReadBook
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.about.NetworkLogDialog
import io.legado.app.ui.book.bookmark.BookmarkDialog
import io.legado.app.ui.book.toc.rule.TxtTocRuleDialog
import io.legado.app.ui.book.transfer.ChapterTransferController
import io.legado.app.ui.book.transfer.ChapterPromptDialog
import io.legado.app.ui.design.theme.NgAppTheme
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.SelectDirectoryContract
import io.legado.app.utils.longToastOnUi
import io.legado.app.utils.observeEvent
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun TocUiState.withBookSnapshot(book: Book): TocUiState = copy(
    book = book.copy(),
    reverseToc = book.getReverseToc(),
    splitLongChapter = book.getSplitLongChapter(),
    isLocalTxt = book.isLocalTxt,
)

/** 目录／书签。页面渲染使用 Compose，业务协议沿用原实现。 */
class TocActivity : VMBaseActivity<ComposeActivityBinding, TocViewModel>(
    toolBarTheme = Theme.Dark,
), TxtTocRuleDialog.CallBack {

    override val binding by viewBinding(ComposeActivityBinding::inflate)
    override val viewModel by viewModels<TocViewModel>()
    override val bindNgToolbarMenu: Boolean = false

    private val chapterTransfer = ChapterTransferController(this)
    private val transferOnly get() = intent.getBooleanExtra("chapterTransferMode", false)
    private val waitDialog by lazy { WaitDialog(this) }
    private val exportDir = registerForActivityResult(SelectDirectoryContract()) {
        it.uri?.let { uri ->
            when (it.requestCode) {
                1 -> viewModel.saveBookmark(uri)
                2 -> viewModel.saveBookmarkMd(uri)
            }
        }
    }
    private var uiState by mutableStateOf(
        TocUiState(
            useReplace = AppConfig.tocUiUseReplace,
            loadWordCount = AppConfig.tocCountWords,
        ),
    )
    private var fullChapterList: List<BookChapter> = emptyList()
    private var chapterJob: Job? = null
    private var displayTitleJob: Job? = null
    private var bookmarkJob: Job? = null
    private var cacheJob: Job? = null
    private var countJob: Job? = null
    private var visibleChapterUrls = emptyList<String>()
    private val uncountable = hashSetOf<String>()

    private var selection
        get() = viewModel.transferState
        set(value) { viewModel.transferState = value }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        chapterTransfer.restore()
        if (transferOnly && !selection.active) {
            selection = selection.copy(
                active = true,
                selected = intent.getStringExtra("chapterTransferInitialUrl")?.let { setOf(it) }.orEmpty(),
            )
        }
        uiState = uiState.copy(transferOnly = transferOnly)
        initContent()
        viewModel.bookData.observe(this, ::onBookChanged)
        intent.getStringExtra("bookUrl")?.let(viewModel::initBook)
    }

    private fun initContent() {
        binding.composeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed,
        )
        binding.composeView.setContent {
            NgAppTheme {
                TocScreen(
                    state = uiState.copy(reversing = viewModel.isReversing, transfer = selection),
                    onEvent = ::handleUiEvent,
                )
            }
        }
    }

    private fun onBookChanged(book: Book) {
        uiState = uiState.withBookSnapshot(book)
        selection = selection.copy(counts = emptyMap())
        countJob?.cancel()
        fullChapterList = emptyList()
        uncountable.clear()
        loadCopyHistory(book)
        loadCachedFiles(book)
        if (viewModel.chapterOrderChanged) {
            setResult(RESULT_OK, Intent().apply {
                putExtra("index", book.durChapterIndex)
                putExtra("chapterPos", book.durChapterPos)
                putExtra("chapterChanged", true)
                putExtra("durVolumeIndex", book.durVolumeIndex)
                putExtra("chapterInVolumeIndex", book.chapterInVolumeIndex)
            })
        }
        if (uiState.selectedTab == TOC_TAB_BOOKMARKS) {
            observeBookmarks()
        } else {
            loadChapters()
        }
    }

    private fun handleUiEvent(event: TocUiEvent) {
        when (event) {
            TocUiEvent.Back -> if (selection.active) endChapterSelection()
                else onBackPressedDispatcher.onBackPressed()
            TocUiEvent.CopySelected -> withSelectedChapters { book, chapters ->
                copyChapters(book, chapters)
            }
            TocUiEvent.ExportSelected -> withSelectedChapters { book, chapters ->
                chapterTransfer.chooseExport(book, { chapters }, ::updateChapterCounts)
            }
            is TocUiEvent.VisibleChapters -> {
                visibleChapterUrls = event.urls
                refreshChapterCounts()
            }
            TocUiEvent.ToggleSort -> uiState = uiState.copy(catalogDescending = !uiState.catalogDescending)
            is TocUiEvent.TabChange -> changeTab(event.tab)
            is TocUiEvent.SearchExpandedChange -> {
                if (event.expanded) {
                    uiState = uiState.copy(searchExpanded = true)
                } else {
                    closeSearch()
                }
            }
            is TocUiEvent.QueryChange -> changeQuery(event.query)
            is TocUiEvent.Menu -> handleMenuAction(event.action)
            is TocUiEvent.ChapterClick -> if (selection.active) selectChapter(event.chapter)
                else openChapter(event.chapter)
            is TocUiEvent.ChapterLongClick -> showChapterActions(event.item)
            is TocUiEvent.BookmarkClick -> openBookmark(event.bookmark)
            is TocUiEvent.BookmarkLongClick -> showDialogFragment(
                BookmarkDialog(event.bookmark, event.position),
            )
        }
    }

    private fun changeTab(tab: Int) {
        if (uiState.selectedTab == tab) return
        uiState = uiState.copy(selectedTab = tab)
        if (tab == TOC_TAB_BOOKMARKS) {
            endChapterSelection()
            countJob?.cancel()
            chapterJob?.cancel()
            displayTitleJob?.cancel()
            observeBookmarks()
        } else {
            bookmarkJob?.cancel()
            loadChapters()
        }
    }

    private fun changeQuery(query: String) {
        if (uiState.query == query) return
        uiState = uiState.copy(query = query)
        if (uiState.selectedTab == TOC_TAB_BOOKMARKS) observeBookmarks() else loadChapters()
    }

    private fun closeSearch() {
        val clearQuery = uiState.query.isNotEmpty()
        uiState = uiState.copy(searchExpanded = false, query = "")
        if (clearQuery) {
            if (uiState.selectedTab == TOC_TAB_BOOKMARKS) observeBookmarks() else loadChapters()
        }
    }

    private fun loadChapters() {
        val book = viewModel.bookData.value ?: return
        val query = uiState.query
        chapterJob?.cancel()
        chapterJob = lifecycleScope.launch {
            val chapters = viewModel.loadChapters(query)
            if (uiState.query != query || uiState.selectedTab != TOC_TAB_CHAPTERS) return@launch
            val catalog = when {
                query.isBlank() -> chapters
                fullChapterList.isNotEmpty() -> fullChapterList
                else -> viewModel.loadChapters(null)
            }
            if (uiState.query != query || uiState.selectedTab != TOC_TAB_CHAPTERS) return@launch
            fullChapterList = catalog
            val selectedUrls = if (selection.active) {
                fullChapterList.asSequence().map(BookChapter::url).filter { it in selection.selected }.toSet()
            } else emptySet()
            val scrollIndex = chapters.indexOfLast { it.index < book.durChapterIndex }
                .coerceAtLeast(0)
            uiState = uiState.copy(
                chapters = chapters.map(::TocChapterUiItem),
                totalChapterCount = fullChapterList.size,
                chapterScrollIndex = scrollIndex,
                chapterScrollToken = uiState.chapterScrollToken + 1,
            )
            selection = selection.copy(selected = selectedUrls)
            updateDisplayTitles(book, query, chapters)
            refreshChapterCounts()
        }
    }

    private fun updateDisplayTitles(
        book: Book,
        query: String,
        chapters: List<BookChapter>,
    ) {
        displayTitleJob?.cancel()
        displayTitleJob = lifecycleScope.launch {
            val useReplace = AppConfig.tocUiUseReplace && book.getUseReplaceRule()
            val displayItems = withContext(Default) {
                val replaceRules = ContentProcessor.get(book.name, book.origin)
                    .getTitleReplaceRules()
                val replaceBook = book.toReplaceBook()
                chapters.map { chapter ->
                    TocChapterUiItem(
                        chapter = chapter,
                        displayTitle = chapter.getDisplayTitle(
                            replaceRules = replaceRules,
                            useReplace = useReplace,
                            replaceBook = replaceBook,
                        ),
                    )
                }
            }
            if (
                uiState.query == query &&
                uiState.selectedTab == TOC_TAB_CHAPTERS &&
                uiState.chapters.map { it.chapter.primaryStr() } ==
                displayItems.map { it.chapter.primaryStr() }
            ) {
                uiState = uiState.copy(chapters = displayItems)
            }
        }
    }

    private fun observeBookmarks() {
        val book = viewModel.bookData.value ?: return
        val query = uiState.query
        bookmarkJob?.cancel()
        bookmarkJob = lifecycleScope.launch {
            viewModel.bookmarkFlow(query)
                .catch {
                    AppLog.put("目录界面获取书签数据失败\n${it.localizedMessage}", it)
                }
                .flowOn(IO)
                .collect { bookmarks ->
                    if (
                        uiState.query != query ||
                        uiState.selectedTab != TOC_TAB_BOOKMARKS
                    ) return@collect
                    val scrollIndex = bookmarks.indexOfLast {
                        it.chapterIndex < book.durChapterIndex
                    }.coerceAtLeast(0)
                    uiState = uiState.copy(
                        bookmarks = bookmarks,
                        bookmarkScrollIndex = scrollIndex,
                        bookmarkScrollToken = uiState.bookmarkScrollToken + 1,
                    )
                }
        }
    }

    private fun loadCachedFiles(book: Book) {
        cacheJob?.cancel()
        cacheJob = lifecycleScope.launch {
            val cacheFiles = withContext(IO) {
                if (book.isAudio) {
                    appDb.bookSourceDao.getBookSource(book.origin)?.let {
                        AudioDownloadCache.getCachedChapterFileNames(it, book)
                    }.orEmpty()
                } else {
                    BookHelp.getChapterFiles(book).toSet()
                }
            }
            if (viewModel.bookData.value?.bookUrl == book.bookUrl) {
                uiState = uiState.copy(cachedFileNames = cacheFiles)
                refreshChapterCounts()
            }
        }
    }

    private fun handleMenuAction(action: TocMenuAction) {
        when (action) {
            TocMenuAction.TocRegex -> showDialogFragment(
                TxtTocRuleDialog(viewModel.bookData.value?.tocUrl),
            )
            TocMenuAction.SplitLongChapter -> toggleSplitLongChapter()
            TocMenuAction.ReverseToc -> reverseToc()
            TocMenuAction.UseReplace -> {
                AppConfig.tocUiUseReplace = !AppConfig.tocUiUseReplace
                uiState = uiState.copy(useReplace = AppConfig.tocUiUseReplace)
                viewModel.bookData.value?.let {
                    updateDisplayTitles(it, uiState.query, uiState.chapters.map { item -> item.chapter })
                }
            }
            TocMenuAction.LoadWordCount -> {
                AppConfig.tocCountWords = !AppConfig.tocCountWords
                uiState = uiState.copy(loadWordCount = AppConfig.tocCountWords)
                refreshChapterCounts()
            }
            TocMenuAction.ExportBookmark -> exportDir.launch(
                SelectDirectoryContract.Request(requestCode = 1),
            )
            TocMenuAction.ExportMarkdown -> exportDir.launch(
                SelectDirectoryContract.Request(requestCode = 2),
            )
            TocMenuAction.CopyPromptLibrary -> ChapterPromptDialog(this).show()
            TocMenuAction.SelectChapters -> {
                selection = selection.copy(active = true)
                refreshChapterCounts()
            }
            TocMenuAction.SelectAllChapters -> setChapterSelection(selection.selected + selectableChapterUrls())
            TocMenuAction.InvertChapters -> {
                val candidates = selectableChapterUrls()
                setChapterSelection((selection.selected - candidates) + (candidates - selection.selected))
            }
            TocMenuAction.ClearChapters -> setChapterSelection(emptySet())
            TocMenuAction.ExitChapterSelection -> endChapterSelection()
            TocMenuAction.SelectChapterRange -> {
                selection = selection.copy(choosingRange = !selection.choosingRange, rangeStart = null)
            }
            TocMenuAction.ShowUncopied -> selection = selection.copy(uncopiedOnly = !selection.uncopiedOnly)
            TocMenuAction.ResetChapterHistory -> resetChapterHistory()
            TocMenuAction.CountSelectedChapters -> withSelectedChapters { book, chapters ->
                chapterTransfer.count(book, chapters.filter { it.url !in selection.counts }, ::updateChapterCounts)
            }
            TocMenuAction.Log -> showDialogFragment<AppLogDialog>()
            TocMenuAction.NetworkLog -> showDialogFragment<NetworkLogDialog>()
        }
    }

    private fun toggleSplitLongChapter() {
        viewModel.bookData.value?.let { book ->
            val enabled = !book.getSplitLongChapter()
            book.setSplitLongChapter(enabled)
            uiState = uiState.copy(splitLongChapter = enabled)
            upBookAndToc(book)
        }
    }

    private fun reverseToc() {
        viewModel.reverseToc()
    }

    override fun onTocRegexDialogResult(tocRegex: String) {
        viewModel.bookData.value?.let { book ->
            book.tocUrl = tocRegex
            upBookAndToc(book)
        }
    }

    private fun upBookAndToc(book: Book) {
        waitDialog.show()
        viewModel.upBookTocRule(book) {
            waitDialog.dismiss()
            if (ReadBook.book == book) {
                if (it == null) {
                    ReadBook.upMsg(null)
                } else {
                    ReadBook.upMsg("LoadTocError:${it.localizedMessage}")
                }
            }
        }
    }

    private fun showChapterActions(item: TocChapterUiItem) {
        if (viewModel.isReversing) return
        val book = uiState.book ?: return
        if (!book.supportsChapterTransfer) {
            longToastOnUi(item.displayTitle)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(item.displayTitle)
            .setItems(
                arrayOf(getString(R.string.chapter_transfer_copy), getString(R.string.chapter_transfer_select)),
            ) { _, action ->
                when (action) {
                    0 -> copyChapters(book, listOf(item.chapter))
                    1 -> {
                        selection = selection.copy(active = true)
                        setChapterSelection(selection.selected + item.chapter.url)
                    }
                }
            }.show()
    }

    private fun copyChapters(book: Book, chapters: List<BookChapter>) {
        chapterTransfer.copy(book, { chapters }, ::updateChapterCounts) { loadCopyHistory(book) }
    }

    private fun loadCopyHistory(book: Book) {
        if (!book.supportsChapterTransfer) return
        lifecycleScope.launch {
            val copied = withContext(IO) { ChapterCopyHistory.get(this@TocActivity, book.bookUrl) }
            if (uiState.book?.bookUrl == book.bookUrl) {
                selection = selection.copy(copied = copied)
            }
        }
    }

    private fun resetChapterHistory() {
        val book = uiState.book ?: return
        AlertDialog.Builder(this)
            .setMessage(R.string.chapter_transfer_reset_question)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val reset = withContext(IO) { ChapterCopyHistory.reset(this@TocActivity, book.bookUrl) }
                    if (reset) loadCopyHistory(book)
                    else toastOnUi(R.string.chapter_transfer_failed)
                }
            }.show()
    }

    private fun withSelectedChapters(action: (Book, List<BookChapter>) -> Unit) {
        val book = uiState.book ?: return
        if (viewModel.isReversing || selection.selected.isEmpty()) return
        val chapters = fullChapterList.filter { it.url in selection.selected }
        if (chapters.size != selection.selected.size) {
            toastOnUi(R.string.chapter_transfer_missing)
            return
        }
        action(book, chapters)
    }

    private fun selectableChapterUrls(): Set<String> =
        uiState.chapters.asSequence().map { it.chapter.url }
            .filter { !selection.uncopiedOnly || it !in selection.copied }
            .toSet()

    private fun setChapterSelection(urls: Set<String>) {
        selection = selection.copy(selected = urls, choosingRange = false, rangeStart = null)
        refreshChapterCounts()
    }

    private fun endChapterSelection() {
        if (transferOnly) {
            finish()
            return
        }
        if (!selection.active) return
        selection = selection.copy(active = false)
        setChapterSelection(emptySet())
    }

    private fun selectChapter(chapter: BookChapter) {
        if (viewModel.isReversing) return
        val start = selection.rangeStart
        when {
            !selection.choosingRange ->
                setChapterSelection(if (chapter.url in selection.selected) selection.selected - chapter.url
                    else selection.selected + chapter.url)
            start == null -> selection = selection.copy(rangeStart = chapter.url)
            else -> {
                val first = fullChapterList.firstOrNull { it.url == start } ?: return
                setChapterSelection(selection.selected + chapterRange(fullChapterList, first, chapter))
            }
        }
    }

    private fun updateChapterCounts(counts: Map<String, Int>) {
        if (counts.isEmpty()) return
        selection = selection.copy(counts = selection.counts + counts)
    }

    private fun refreshChapterCounts() {
        val book = uiState.book ?: return
        countJob?.cancel()
        if (!book.supportsChapterTransfer || uiState.selectedTab != TOC_TAB_CHAPTERS ||
            (!uiState.loadWordCount && !selection.active)
        ) return
        val targetUrls = (visibleChapterUrls + selection.selected).toSet() - selection.counts.keys - uncountable
        if (targetUrls.isEmpty()) return
        val knownFiles = uiState.cachedFileNames
        val targets = fullChapterList.filter { it.url in targetUrls }
        countJob = lifecycleScope.launch(IO) {
            val loader = ChapterTextLoader(this@TocActivity, book)
            val results = mutableMapOf<String, Int>()
            val failed = mutableSetOf<String>()
            val localFile = book.isLocal && book.getRemoteUrl() == null
            val ordered = chaptersInSourceOrder(targets, book.getReverseToc())
                .filter { localFile || it.getFileName() in knownFiles }
            ordered.forEachIndexed { index, chapter ->
                ensureActive()
                try {
                    loader.load(chapter, allowNetwork = false)?.let { results[chapter.url] = it.wordCount }
                } catch (_: ChapterTransferException) {
                    failed += chapter.url
                }
                if ((index + 1) % 64 == 0 || index == ordered.lastIndex) {
                    withContext(Main) {
                        updateChapterCounts(results.filterKeys { it !in selection.counts })
                        uncountable.addAll(failed)
                    }
                    results.clear()
                    failed.clear()
                }
            }
        }
    }

    private fun openChapter(bookChapter: BookChapter) {
        if (viewModel.isReversing) return
        val book = viewModel.bookData.value ?: return
        val keepChapterPosition = viewModel.chapterOrderChanged && bookChapter.index == book.durChapterIndex
        if (book.isVideo) {
            val chapters = fullChapterList.ifEmpty { uiState.chapters.map { it.chapter } }
            val volumes = chapters.filter(BookChapter::isVolume)
            var chapterInVolumeIndex = bookChapter.index
            var durVolumeIndex = 0
            if (volumes.isNotEmpty()) {
                for ((index, volume) in volumes.reversed().withIndex()) {
                    when {
                        volume.index < bookChapter.index -> {
                            chapterInVolumeIndex = bookChapter.index - volume.index - 1
                            durVolumeIndex = volumes.size - index - 1
                            break
                        }
                        volume.index == bookChapter.index -> {
                            chapterInVolumeIndex = 0
                            durVolumeIndex = volumes.size - index - 1
                            break
                        }
                    }
                }
            }
            setResult(
                RESULT_OK,
                Intent()
                    .putExtra("index", bookChapter.index)
                    .putExtra("chapterChanged", viewModel.chapterOrderChanged || bookChapter.index != book.durChapterIndex)
                    .putExtra("durVolumeIndex", durVolumeIndex)
                    .putExtra("chapterInVolumeIndex", chapterInVolumeIndex)
                    .apply { if (keepChapterPosition) putExtra("chapterPos", book.durChapterPos) },
            )
        } else {
            setResult(
                RESULT_OK,
                Intent()
                    .putExtra("index", bookChapter.index)
                    .putExtra("chapterChanged", viewModel.chapterOrderChanged || bookChapter.index != book.durChapterIndex)
                    .apply { if (keepChapterPosition) putExtra("chapterPos", book.durChapterPos) },
            )
        }
        finish()
    }

    private fun openBookmark(bookmark: Bookmark) {
        if (viewModel.isReversing) return
        setResult(RESULT_OK, Intent().apply {
            putExtra("index", bookmark.chapterIndex)
            putExtra("chapterPos", if (bookmark.isTextHighlight) 0 else bookmark.chapterPos)
            putExtra("chapterChanged", viewModel.chapterOrderChanged)
            if (bookmark.isTextHighlight) putExtra("bookmarkTime", bookmark.time)
        })
        finish()
    }

    override fun observeLiveBus() {
        super.observeLiveBus()
        observeEvent<Pair<Book, BookChapter>>(EventBus.SAVE_CONTENT) { (book, chapter) ->
            if (viewModel.bookData.value?.bookUrl == book.bookUrl) {
                uiState = uiState.copy(
                    cachedFileNames = uiState.cachedFileNames + chapter.getFileName(),
                )
                uncountable.remove(chapter.url)
                if (chapter.url in visibleChapterUrls || chapter.url in selection.selected) refreshChapterCounts()
            }
        }
    }
}
