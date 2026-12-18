package com.lagradost.cloudstream3.ui.livetv

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.Repository
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class LiveChannel(
    val apiName: String,
    val url: String,
    val name: String,
    val poster: String?,
    val posterHeaders: Map<String, String>?,
    val category: String?,
)

/** One category from a source plugin (a main page row). */
class LiveCategory(
    val key: String,
    val title: String,
    val apiName: String,
    val request: MainPageRequest,
) {
    @Volatile
    var channels: List<LiveChannel> = emptyList()

    @Volatile
    var loading = false

    @Volatile
    var loaded = false

    @Volatile
    var error: String? = null
}

data class FavoriteChannel(
    @JsonProperty("apiName") val apiName: String,
    @JsonProperty("url") val url: String,
    @JsonProperty("name") val name: String,
    @JsonProperty("poster") val poster: String?,
    @JsonProperty("category") val category: String?,
)

fun foldText(s: String): String = s.lowercase(Locale.ROOT).replace("\u0307", "")
    .replace('ı', 'i').replace('ş', 's').replace('ç', 'c').replace('ğ', 'g')
    .replace('ö', 'o').replace('ü', 'u').trim()

object LiveFavorites {
    private const val KEY = "LIVE_TV_FAVORITES"
    private var cache: MutableList<FavoriteChannel>? = null

    @Synchronized
    fun all(): List<FavoriteChannel> {
        return cache ?: (getKey<Array<FavoriteChannel>>(KEY)?.toMutableList()
            ?: mutableListOf()).also { cache = it }
    }

    fun isFavorite(url: String) = all().any { it.url == url }

    /** @return true if the channel is now a favorite */
    @Synchronized
    fun toggle(channel: LiveChannel): Boolean {
        val list = all().toMutableList()
        val added = if (list.removeAll { it.url == channel.url }) {
            false
        } else {
            list.add(
                FavoriteChannel(
                    channel.apiName,
                    channel.url,
                    channel.name,
                    channel.poster,
                    channel.category
                )
            )
            true
        }
        cache = list
        setKey(KEY, list.toTypedArray())
        return added
    }
}

/**
 * Keeps the channel lists in memory so going to the player and back is instant,
 * and makes sure the default live TV plugin is installed.
 */
object LiveTvRepository {
    const val REPO_NAME = "NRTV"
    const val REPO_URL = "https://raw.githubusercontent.com/nuriodaci/nrtv-cs3/main/repo.json"
    const val PLUGIN_NAME = "NRTV"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installMutex = Mutex()

    /** Called on the main thread whenever something changed. */
    var listener: (() -> Unit)? = null

    val categories = CopyOnWriteArrayList<LiveCategory>()

    @Volatile
    var installing = false
        private set

    @Volatile
    var installFailed = false
        private set

    private fun notifyChanged() {
        mainHandler.post { listener?.invoke() }
    }

    fun liveApis(): List<MainAPI> =
        APIHolder.apis.filter { it.hasMainPage && it.supportedTypes.contains(TvType.Live) }

    private fun prettify(name: String): String {
        val trimmed = name.trim()
        // "SELCUKSPORT" -> "Selcuksport", keep mixed case names untouched
        return if (trimmed.isNotEmpty() && trimmed == trimmed.uppercase(Locale.ROOT)) {
            trimmed.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        } else trimmed
    }

    /** The plugin instances the categories were loaded from, to detect plugin updates. */
    private var lastApis: List<MainAPI> = emptyList()

    /** Rebuilds the category list from the loaded plugins. @return true if it changed */
    fun syncCategories(): Boolean {
        val apis = liveApis()
        val pluginReloaded = lastApis.isNotEmpty() &&
                (apis.size != lastApis.size || apis.zip(lastApis).any { (a, b) -> a !== b })
        lastApis = apis
        if (pluginReloaded) {
            // The plugin was updated, the old lists came from the old code
            categories.clear()
        }
        val fresh = apis.flatMap { api ->
            api.mainPage.map { page ->
                val key = "${api.name}|${page.name}|${page.data}"
                categories.firstOrNull { it.key == key } ?: LiveCategory(
                    key = key,
                    title = prettify(page.name.ifBlank { api.name }),
                    apiName = api.name,
                    request = MainPageRequest(page.name, page.data, page.horizontalImages)
                )
            }
        }
        if (fresh.map { it.key } == categories.map { it.key }) return false
        categories.clear()
        categories.addAll(fresh)
        return true
    }

    fun loadAll(force: Boolean = false) {
        for (cat in categories) load(cat, force)
    }

    fun load(cat: LiveCategory, force: Boolean = false) {
        if (cat.loading) return
        if (cat.loaded && cat.error == null && !force) return
        cat.loading = true
        cat.error = null
        notifyChanged()
        scope.launch {
            try {
                val api = APIHolder.getApiFromNameNull(cat.apiName)
                    ?: throw IllegalStateException("Kaynak bulunamadı")
                val response = api.getMainPage(1, cat.request)
                cat.channels = response?.items.orEmpty()
                    .flatMap { it.list }
                    .distinctBy { it.url }
                    .map {
                        LiveChannel(
                            apiName = api.name,
                            url = it.url,
                            name = it.name,
                            poster = it.posterUrl,
                            posterHeaders = it.posterHeaders,
                            category = cat.title
                        )
                    }
                cat.loaded = true
            } catch (t: Throwable) {
                logError(t)
                cat.error = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            } finally {
                cat.loading = false
                notifyChanged()
            }
        }
    }

    fun allChannels(): List<LiveChannel> =
        categories.flatMap { it.channels }.distinctBy { it.url }

    @Volatile
    private var lastUpdateCheck = 0L
    private const val UPDATE_INTERVAL_MS = 3L * 60 * 60 * 1000

    /**
     * MainActivity already updates plugins on every app start, but TV boxes keep the app
     * open for days, so check again from time to time while the app is used.
     */
    fun checkForUpdate(activity: Activity) {
        val now = System.currentTimeMillis()
        if (lastUpdateCheck == 0L) {
            // App start, MainActivity is doing the update right now
            lastUpdateCheck = now
            return
        }
        if (now - lastUpdateCheck < UPDATE_INTERVAL_MS || installing) return
        lastUpdateCheck = now
        scope.launch {
            try {
                installMutex.withLock {
                    val saved = PluginManager.getPluginsOnline().firstOrNull {
                        it.internalName == PLUGIN_NAME && File(it.filePath).exists()
                    } ?: return@withLock
                    val online = RepositoryManager.getRepoPlugins(RepositoryData(null, REPO_NAME, REPO_URL))
                        ?.firstOrNull { it.plugin.internalName == PLUGIN_NAME }?.plugin ?: return@withLock
                    if (online.version <= saved.version && online.version != -1) return@withLock
                    val ok = PluginManager.downloadPlugin(
                        activity,
                        online.url,
                        online.fileHash,
                        PLUGIN_NAME,
                        File(saved.filePath),
                        true
                    )
                    if (ok) MainActivity.afterPluginsLoadedEvent.invoke(false)
                }
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }

    @Volatile
    var updating = false
        private set

    /** Version of the installed plugin, null if not installed. */
    fun installedVersion(): Int? = PluginManager.getPluginsOnline().firstOrNull {
        it.internalName == PLUGIN_NAME && File(it.filePath).exists()
    }?.version?.takeIf { it > 0 }

    /**
     * Manual update from the menu: downloads the newest plugin from the repo (skipping caches),
     * reloads it and loads every channel list again.
     * @param done called on the main thread with a message for the user
     */
    fun updateNow(activity: Activity, done: (String) -> Unit) {
        if (updating || installing) return
        val saved = PluginManager.getPluginsOnline().firstOrNull {
            it.internalName == PLUGIN_NAME && File(it.filePath).exists()
        }
        if (saved == null) {
            ensureSource(activity)
            return
        }
        updating = true
        notifyChanged()
        scope.launch {
            var message: String
            try {
                message = installMutex.withLock {
                    val oldVersion = saved.version
                    val online = fetchOnlinePlugin()
                    val file = File(saved.filePath)
                    val ok = if (online != null) {
                        PluginManager.downloadPlugin(
                            activity, online.url, online.fileHash, PLUGIN_NAME, file, true
                        )
                    } else false
                    if (!ok) {
                        // Offline or repo down: at least reload what we have
                        PluginManager.unloadPlugin(file.absolutePath)
                        PluginManager.loadPlugin(activity, file, saved)
                    }
                    val newVersion = installedVersion() ?: oldVersion
                    when {
                        !ok -> "Güncelleme indirilemedi, kanallar yenilendi"
                        newVersion > oldVersion -> "Eklenti güncellendi: v$oldVersion → v$newVersion"
                        else -> "Eklenti güncel (v$newVersion), kanallar yenilendi"
                    }
                }
            } catch (t: Throwable) {
                logError(t)
                message = "Güncelleme başarısız: ${t.message ?: t.javaClass.simpleName}"
            }
            // New plugin instance: drop the old lists so they are loaded again
            categories.clear()
            lastApis = emptyList()
            updating = false
            MainActivity.afterPluginsLoadedEvent.invoke(false)
            val text = message
            mainHandler.post {
                listener?.invoke()
                done(text)
            }
        }
    }

    private suspend fun fetchOnlinePlugin(): SitePlugin? {
        val bust = "t=${System.currentTimeMillis()}"
        fun withBust(url: String) = url + (if (url.contains('?')) "&" else "?") + bust
        val repo = app.get(withBust(RepositoryManager.convertRawGitUrl(REPO_URL)), cacheTime = 0)
            .parsedSafe<Repository>() ?: return null
        for (list in repo.pluginLists) {
            val plugins = app.get(withBust(RepositoryManager.convertRawGitUrl(list)), cacheTime = 0)
                .parsedSafe<Array<SitePlugin>>() ?: continue
            plugins.firstOrNull { it.internalName == PLUGIN_NAME }?.let { return it }
        }
        return null
    }

    /** Installs the default plugin if no live source is available. */
    fun ensureSource(activity: Activity) {
        if (installing || liveApis().isNotEmpty()) return
        installing = true
        installFailed = false
        notifyChanged()
        scope.launch {
            val ok = try {
                installMutex.withLock { install(activity) }
            } catch (t: Throwable) {
                logError(t)
                false
            }
            installing = false
            installFailed = !ok && liveApis().isEmpty()
            if (ok) MainActivity.afterPluginsLoadedEvent.invoke(false)
            notifyChanged()
        }
    }

    private suspend fun install(activity: Activity): Boolean {
        val repo = RepositoryData(null, REPO_NAME, REPO_URL)
        if (RepositoryManager.getRepositories().none { it.url == REPO_URL }) {
            RepositoryManager.addRepository(repo)
        }

        val saved = PluginManager.getPluginsOnline().firstOrNull {
            it.internalName == PLUGIN_NAME && File(it.filePath).exists()
        }
        if (saved != null) {
            // MainActivity loads downloaded plugins on start, give it a moment
            repeat(20) {
                if (liveApis().isNotEmpty()) return true
                delay(500)
            }
            return PluginManager.loadSinglePlugin(activity, PLUGIN_NAME) || liveApis().isNotEmpty()
        }

        val wrapper = RepositoryManager.getRepoPlugins(repo)
            ?.firstOrNull { it.plugin.internalName == PLUGIN_NAME } ?: return false
        return PluginManager.downloadPlugin(
            activity,
            wrapper.plugin.url,
            wrapper.plugin.fileHash,
            PLUGIN_NAME,
            REPO_URL,
            true
        )
    }
}
