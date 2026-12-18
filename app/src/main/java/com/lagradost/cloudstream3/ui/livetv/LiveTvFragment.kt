package com.lagradost.cloudstream3.ui.livetv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import android.content.pm.ActivityInfo
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.databinding.FragmentLiveTvBinding
import com.lagradost.cloudstream3.databinding.LiveTvCategoryItemBinding
import com.lagradost.cloudstream3.databinding.LiveTvChannelItemBinding
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.buildResultEpisode
import coil3.dispose
import coil3.request.CachePolicy
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate

/**
 * Simple TiviMate like channel list: categories on the left, channels on the right.
 * OK plays, long OK / menu toggles favorite. Playback uses the normal CloudStream player.
 */
class LiveTvFragment : Fragment() {
    companion object {
        private const val KEY_SEARCH = "#search"
        private const val KEY_FAVORITES = "#favorites"
        private const val KEY_UPDATE = "#update"

        // Kept while the app lives, so coming back from the player restores the screen
        private var selectedKey: String? = null

        // True while the selection was picked by us and not by the user
        private var autoSelected = true
        private var lastChannelUrl: String? = null
        private var searchQuery: String = ""
    }

    private enum class CatType { SEARCH, FAVORITES, SOURCE, UPDATE }

    private data class CatItem(
        val key: String,
        val title: String,
        val type: CatType,
        val count: String,
        val source: LiveCategory? = null,
    )

    private var binding: FragmentLiveTvBinding? = null
    private val handler = Handler(Looper.getMainLooper())

    private var cats: List<CatItem> = emptyList()
    private var channels: List<LiveChannel> = emptyList()
    private var renderedKey: String? = null
    private var pendingSelect: Runnable? = null
    private var pendingSearch: Runnable? = null
    private var restoreFocus = true

    private val catAdapter = CategoryAdapter()
    private val channelAdapter = ChannelAdapter()

    private val pluginsLoaded: (Boolean) -> Unit = {
        handler.post { refreshAll() }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val b = FragmentLiveTvBinding.inflate(inflater, container, false)
        binding = b
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding ?: return
        restoreFocus = true
        renderedKey = null

        b.liveCategories.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = catAdapter
            itemAnimator = null
            setHasFixedSize(true)
        }
        b.liveChannels.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = channelAdapter
            itemAnimator = null
            setHasFixedSize(true)
        }

        b.liveStatusRetry.setOnClickListener { retry() }
        b.liveStatusRetry.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_DOWN) focusSelectedCategory()
                true
            } else false
        }

        setupSearch(b)

        LiveTvRepository.listener = { refreshAll() }
        MainActivity.afterPluginsLoadedEvent += pluginsLoaded
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        activity?.let { act ->
            enforceTvWindow()
            LiveTvRepository.checkForUpdate(act)
        }
    }

    /**
     * Like a TV app: always landscape, no clock, battery or navigation bar on top of the list.
     */
    private fun enforceTvWindow() {
        if (!isResumed) return
        val act = activity ?: return
        if (act.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        val window = act.window ?: return
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onDestroyView() {
        MainActivity.afterPluginsLoadedEvent -= pluginsLoaded
        if (LiveTvRepository.listener != null) LiveTvRepository.listener = null
        handler.removeCallbacksAndMessages(null)
        binding = null
        super.onDestroyView()
    }

    // ---------------------------------------------------------------- state

    private fun refreshAll() {
        val b = binding ?: return
        // While updating the plugin is briefly unloaded, keep showing the old lists
        if (!LiveTvRepository.updating) {
            if (LiveTvRepository.syncCategories()) renderedKey = null
            LiveTvRepository.loadAll()
            if (LiveTvRepository.liveApis().isEmpty()) {
                activity?.let { LiveTvRepository.ensureSource(it) }
            }
        }

        cats = buildCategories()
        if (autoSelected || selectedKey == null || cats.none { it.key == selectedKey }) {
            val wanted = if (LiveFavorites.all().isNotEmpty()) KEY_FAVORITES
            else cats.firstOrNull { it.type == CatType.SOURCE }?.key ?: KEY_FAVORITES
            if (wanted != selectedKey) {
                selectedKey = wanted
                restoreFocus = true
            }
            autoSelected = true
        }
        catAdapter.notifyDataSetChanged()
        renderChannels()

        if (restoreFocus) restoreInitialFocus()
    }

    private fun buildCategories(): List<CatItem> {
        val list = mutableListOf(
            CatItem(KEY_SEARCH, getString(R.string.lt_search), CatType.SEARCH, ""),
            CatItem(
                KEY_FAVORITES,
                getString(R.string.lt_favorites),
                CatType.FAVORITES,
                LiveFavorites.all().size.toString()
            )
        )
        for (cat in LiveTvRepository.categories) {
            val count = when {
                cat.loading && cat.channels.isEmpty() -> "…"
                cat.error != null && cat.channels.isEmpty() -> "!"
                else -> cat.channels.size.toString()
            }
            list += CatItem(cat.key, cat.title, CatType.SOURCE, count, cat)
        }
        val updateInfo = when {
            LiveTvRepository.updating || LiveTvRepository.installing -> "…"
            else -> LiveTvRepository.installedVersion()?.let { "v$it" } ?: ""
        }
        list += CatItem(KEY_UPDATE, getString(R.string.lt_update), CatType.UPDATE, updateInfo)
        return list
    }

    private fun selectedCat(): CatItem? = cats.firstOrNull { it.key == selectedKey }

    private fun favoritesAsChannels(): List<LiveChannel> {
        val loaded = LiveTvRepository.allChannels().associateBy { it.url }
        return LiveFavorites.all().map { fav ->
            loaded[fav.url] ?: LiveChannel(
                fav.apiName, fav.url, fav.name, fav.poster, null, fav.category
            )
        }
    }

    private fun renderChannels() {
        val b = binding ?: return
        val cat = selectedCat() ?: return
        val isSearch = cat.type == CatType.SEARCH
        b.liveSearch.isVisible = isSearch
        b.liveHeaderTitle.text = cat.title

        var status: String? = null
        var showProgress = false
        var showRetry = false

        val newList: List<LiveChannel> = when (cat.type) {
            CatType.SEARCH -> {
                val q = foldText(searchQuery)
                if (q.isEmpty()) {
                    status = getString(R.string.lt_search_empty)
                    emptyList()
                } else {
                    LiveTvRepository.allChannels().filter { foldText(it.name).contains(q) }
                        .also { if (it.isEmpty()) status = getString(R.string.lt_search_none) }
                }
            }

            CatType.FAVORITES -> favoritesAsChannels()
                .also { if (it.isEmpty()) status = getString(R.string.lt_fav_empty) }

            // Never selected, it is an action
            CatType.UPDATE -> emptyList()

            CatType.SOURCE -> {
                val src = cat.source
                val list = src?.channels.orEmpty()
                if (list.isEmpty()) {
                    when {
                        src == null || src.loading || !src.loaded && src.error == null -> {
                            status = getString(R.string.lt_loading); showProgress = true
                        }

                        src.error != null -> {
                            status = src.error; showRetry = true
                        }

                        else -> status = getString(R.string.lt_empty)
                    }
                }
                list
            }
        }

        // No plugin yet: explain what is happening instead of an empty list
        if (LiveTvRepository.categories.isEmpty() && newList.isEmpty()) {
            when {
                LiveTvRepository.installFailed -> {
                    status = getString(R.string.lt_no_source); showProgress = false; showRetry = true
                }

                cat.type != CatType.SEARCH -> {
                    status = getString(
                        if (LiveTvRepository.installing) R.string.lt_installing else R.string.lt_loading
                    )
                    showProgress = true; showRetry = false
                }
            }
        }

        b.liveHeaderCount.text =
            if (newList.isEmpty()) "" else getString(R.string.lt_channels, newList.size)

        b.liveStatus.isGone = status == null
        b.liveStatusText.text = status
        b.liveStatusProgress.isVisible = showProgress
        b.liveStatusRetry.isVisible = showRetry

        if (renderedKey == cat.key && newList == channels) return
        val channelsHadFocus = b.liveChannels.hasFocus()
        renderedKey = cat.key
        channels = newList
        channelAdapter.notifyDataSetChanged()
        if (channelsHadFocus && newList.isEmpty()) focusSelectedCategory()
    }

    private fun retry() {
        if (LiveTvRepository.liveApis().isEmpty()) {
            activity?.let { LiveTvRepository.ensureSource(it) }
        } else {
            selectedCat()?.source?.let { LiveTvRepository.load(it, true) }
                ?: LiveTvRepository.loadAll(true)
        }
        refreshAll()
    }

    private fun runUpdate() {
        val act = activity ?: return
        if (LiveTvRepository.updating || LiveTvRepository.installing) return
        showToast(getString(R.string.lt_updating), Toast.LENGTH_SHORT)
        LiveTvRepository.updateNow(act) { message ->
            showToast(message, Toast.LENGTH_LONG)
        }
        cats = buildCategories()
        catAdapter.notifyDataSetChanged()
    }

    private fun select(key: String) {
        pendingSelect?.let { handler.removeCallbacks(it) }
        pendingSelect = null
        if (key == KEY_UPDATE) return
        if (selectedKey == key) return
        autoSelected = false
        selectedKey = key
        // Do not let the channel list keep an old scroll position
        binding?.liveChannels?.scrollToPosition(0)
        catAdapter.notifyDataSetChanged()
        renderChannels()
    }

    // ---------------------------------------------------------------- focus

    private fun restoreInitialFocus() {
        val b = binding ?: return
        val index = channels.indexOfFirst { it.url == lastChannelUrl }
        if (index >= 0) {
            restoreFocus = false
            focusChannel(index)
        } else if (cats.isNotEmpty()) {
            // Keep trying until the last played channel shows up in its list
            restoreFocus = channels.isEmpty() && lastChannelUrl != null &&
                    selectedCat()?.source?.loaded != true
            // Android gives the first item focus by itself, do not let that select "Ara"
            pendingSelect?.let { handler.removeCallbacks(it) }
            pendingSelect = null
            if (!b.liveChannels.hasFocus() && !b.liveSearch.hasFocus()) focusSelectedCategory()
        }
    }

    private fun focusSelectedCategory() {
        val b = binding ?: return
        val index = cats.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
        focusPosition(b.liveCategories, index)
    }

    private fun focusChannel(index: Int) {
        val b = binding ?: return
        if (channels.isEmpty()) {
            if (b.liveStatusRetry.isVisible) b.liveStatusRetry.requestFocus()
            return
        }
        focusPosition(b.liveChannels, index.coerceIn(0, channels.size - 1))
    }

    private fun focusChannels() {
        val b = binding ?: return
        if (selectedCat()?.type == CatType.SEARCH && (channels.isEmpty() || b.liveSearch.text.isNullOrEmpty())) {
            b.liveSearch.requestFocus()
            return
        }
        val index = channels.indexOfFirst { it.url == lastChannelUrl }
        focusChannel(if (index >= 0) index else 0)
    }

    private fun focusPosition(rv: RecyclerView, pos: Int, attempt: Int = 0) {
        val holder = rv.findViewHolderForAdapterPosition(pos)
        if (holder != null) {
            holder.itemView.requestFocus()
            return
        }
        if (attempt == 0) (rv.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset(pos, rv.height / 3)
        if (attempt < 5) rv.post { focusPosition(rv, pos, attempt + 1) }
    }

    // ---------------------------------------------------------------- search

    private fun setupSearch(b: FragmentLiveTvBinding) {
        b.liveSearch.setText(searchQuery)
        b.liveSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                pendingSearch?.let { handler.removeCallbacks(it) }
                pendingSearch = Runnable { renderChannels() }.also { handler.postDelayed(it, 200) }
            }
        })
        b.liveSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard(v)
                renderChannels()
                if (channels.isNotEmpty()) focusChannel(0)
                true
            } else false
        }
        b.liveSearch.setOnKeyListener { v, keyCode, event ->
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && channels.isNotEmpty()) {
                        hideKeyboard(v)
                        focusChannel(0)
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> true
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (b.liveSearch.selectionStart <= 0) {
                        if (event.action == KeyEvent.ACTION_DOWN) focusSelectedCategory()
                        true
                    } else false
                }

                KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_UP) focusSelectedCategory()
                    true
                }

                else -> false
            }
        }
    }

    // ---------------------------------------------------------------- actions

    private fun channelId(ch: LiveChannel): Int {
        // Same id CloudStream gives a load response with this url
        val mainUrl = getApiFromNameNull(ch.apiName)?.mainUrl ?: ""
        return ch.url.replace(mainUrl, "").replace("/", "").hashCode()
    }

    private fun play(index: Int) {
        val list = channels
        val channel = list.getOrNull(index) ?: return
        lastChannelUrl = channel.url
        restoreFocus = true
        val episodes = list.mapIndexed { i, ch ->
            val id = channelId(ch)
            buildResultEpisode(
                headerName = ch.name,
                name = ch.name,
                poster = ch.poster,
                episode = i + 1,
                data = ch.url,
                apiName = ch.apiName,
                id = id,
                index = i,
                tvType = TvType.Live,
                parentId = id,
            )
        }
        activity?.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(RepoLinkGenerator(episodes), index)
        )
    }

    private fun toggleFavorite(index: Int) {
        val channel = channels.getOrNull(index) ?: return
        val added = LiveFavorites.toggle(channel)
        showToast(
            getString(if (added) R.string.lt_fav_added else R.string.lt_fav_removed, channel.name),
            Toast.LENGTH_SHORT
        )
        cats = buildCategories()
        catAdapter.notifyDataSetChanged()
        if (selectedCat()?.type == CatType.FAVORITES) {
            renderChannels()
            if (channels.isNotEmpty()) focusChannel(index) else focusSelectedCategory()
        } else {
            channelAdapter.notifyItemChanged(index)
        }
    }

    // ---------------------------------------------------------------- adapters

    private inner class CategoryHolder(val b: LiveTvCategoryItemBinding) :
        RecyclerView.ViewHolder(b.root)

    private inner class CategoryAdapter : RecyclerView.Adapter<CategoryHolder>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int) = cats[position].key.hashCode().toLong()
        override fun getItemCount() = cats.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryHolder {
            val holder = CategoryHolder(
                LiveTvCategoryItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
            val root = holder.b.root
            root.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) return@setOnFocusChangeListener
                val key = cats.getOrNull(holder.bindingAdapterPosition)?.key
                    ?: return@setOnFocusChangeListener
                pendingSelect?.let { handler.removeCallbacks(it) }
                pendingSelect = null
                if (key == KEY_UPDATE) return@setOnFocusChangeListener
                pendingSelect = Runnable { select(key) }.also { handler.postDelayed(it, 250) }
            }
            root.setOnClickListener {
                val key = cats.getOrNull(holder.bindingAdapterPosition)?.key ?: return@setOnClickListener
                if (key == KEY_UPDATE) {
                    runUpdate()
                    return@setOnClickListener
                }
                select(key)
                focusChannels()
            }
            root.setOnKeyListener { _, keyCode, event ->
                val pos = holder.bindingAdapterPosition
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val key = cats.getOrNull(pos)?.key
                        if (event.action == KeyEvent.ACTION_DOWN && key != null && key != KEY_UPDATE) {
                            select(key)
                            focusChannels()
                        }
                        true
                    }

                    KeyEvent.KEYCODE_DPAD_LEFT -> true
                    KeyEvent.KEYCODE_DPAD_UP -> pos <= 0
                    KeyEvent.KEYCODE_DPAD_DOWN -> pos >= cats.size - 1
                    else -> false
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: CategoryHolder, position: Int) {
            val item = cats[position]
            holder.b.apply {
                catTitle.text = item.title
                catCount.text = item.count
                root.isActivated = item.key == selectedKey
                when (item.type) {
                    CatType.SEARCH -> {
                        catIcon.isVisible = true
                        catIcon.setImageResource(R.drawable.search_icon)
                    }

                    CatType.FAVORITES -> {
                        catIcon.isVisible = true
                        catIcon.setImageResource(R.drawable.ic_baseline_star_24)
                    }

                    CatType.UPDATE -> {
                        catIcon.isVisible = true
                        catIcon.setImageResource(R.drawable.ic_baseline_restart_24)
                    }

                    CatType.SOURCE -> catIcon.isVisible = false
                }
            }
        }
    }

    private inner class ChannelHolder(val b: LiveTvChannelItemBinding) :
        RecyclerView.ViewHolder(b.root) {
        var logoUrl: String? = null
        var logoHeaders: Map<String, String>? = null
        var pendingDownload: Runnable? = null

        /** Not in the cache, download it once the row is really on screen. */
        var needsDownload = false

        fun cancelDownload() {
            pendingDownload?.let { itemView.removeCallbacks(it) }
            pendingDownload = null
        }

        /**
         * Logos are lazy: first only the memory/disk cache is asked, no network.
         * Only rows that stay on screen for a moment download their logo, so scrolling
         * through 1000 channels does not download 1000 images.
         */
        fun bindLogo(url: String?, headers: Map<String, String>?) {
            cancelDownload()
            needsDownload = false
            logoUrl = url
            logoHeaders = headers
            b.chLogo.loadImage(url, headers) {
                networkCachePolicy(CachePolicy.DISABLED)
                listener(onError = { _, _ ->
                    if (logoUrl == url && url != null) {
                        needsDownload = true
                        scheduleDownload()
                    }
                })
            }
        }

        fun scheduleDownload() {
            if (!needsDownload || !itemView.isAttachedToWindow) return
            cancelDownload()
            val url = logoUrl
            pendingDownload = Runnable {
                pendingDownload = null
                if (!needsDownload || logoUrl != url || !itemView.isAttachedToWindow) return@Runnable
                needsDownload = false
                b.chLogo.loadImage(url, logoHeaders)
            }.also { itemView.postDelayed(it, 150) }
        }

        fun unbindLogo() {
            cancelDownload()
            needsDownload = false
            logoUrl = null
            b.chLogo.dispose()
            b.chLogo.setImageDrawable(null)
        }
    }

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelHolder>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int) = channels[position].url.hashCode().toLong()
        override fun getItemCount() = channels.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            val holder = ChannelHolder(
                LiveTvChannelItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
            // Rounded corners for the cover cropped logo
            holder.b.chLogo.clipToOutline = true
            val root = holder.b.root
            root.setOnClickListener { play(holder.bindingAdapterPosition) }
            root.setOnLongClickListener {
                toggleFavorite(holder.bindingAdapterPosition)
                true
            }
            root.setOnKeyListener { _, keyCode, event ->
                val pos = holder.bindingAdapterPosition
                val down = event.action == KeyEvent.ACTION_DOWN
                when (keyCode) {
                    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BOOKMARK, KeyEvent.KEYCODE_PROG_YELLOW -> {
                        if (down && event.repeatCount == 0) toggleFavorite(pos)
                        true
                    }

                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (down) focusSelectedCategory()
                        true
                    }

                    KeyEvent.KEYCODE_BACK -> {
                        if (event.action == KeyEvent.ACTION_UP) focusSelectedCategory()
                        true
                    }

                    KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (pos <= 0) {
                            if (down && binding?.liveSearch?.isVisible == true) {
                                binding?.liveSearch?.requestFocus()
                            }
                            true
                        } else false
                    }

                    KeyEvent.KEYCODE_DPAD_DOWN -> pos >= channels.size - 1
                    else -> false
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: ChannelHolder, position: Int) {
            val ch = channels[position]
            val showCategory = selectedCat()?.type != CatType.SOURCE
            holder.b.apply {
                chNumber.text = (position + 1).toString()
                chName.text = ch.name
                chSub.text = ch.category
                chSub.isVisible = showCategory && !ch.category.isNullOrBlank()
                chFav.isVisible = LiveFavorites.isFavorite(ch.url)
            }
            if (holder.logoUrl != ch.poster || holder.b.chLogo.drawable == null) {
                holder.bindLogo(ch.poster, ch.posterHeaders)
            }
        }

        override fun onViewAttachedToWindow(holder: ChannelHolder) {
            holder.scheduleDownload()
        }

        override fun onViewDetachedFromWindow(holder: ChannelHolder) {
            // Off screen: never download for it, the cache check runs again on bind
            holder.cancelDownload()
        }

        override fun onViewRecycled(holder: ChannelHolder) {
            holder.unbindLogo()
        }
    }
}
