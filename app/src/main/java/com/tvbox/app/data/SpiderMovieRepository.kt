package com.tvbox.app.data

import android.content.Context
import com.github.catvod.crawler.JarLoader
import com.github.catvod.crawler.JsLoader
import com.github.catvod.crawler.Spider
import com.github.tvbox.osc.base.App
import com.tvbox.app.domain.ApiLine
import com.tvbox.app.domain.Category
import com.tvbox.app.domain.Movie
import com.tvbox.app.domain.PagedMovies
import com.tvbox.app.domain.PlayEpisode
import com.tvbox.app.domain.PlaySource
import com.tvbox.app.domain.WatchHistoryItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** 配置里的爬虫型源（type 3，api = csp_XXX / xxx.js）。 */
data class SpiderSite(
    val key: String,
    val name: String,
    val api: String,
    val ext: String? = null,
    val jar: String? = null,
)

/**
 * Spider 爬虫仓库：桥接 jun 引擎（JarLoader/JsLoader/QuickJS）到 ZxxXinI 的
 * MovieRepository 接口。字符串 id ↔ Int id 用稳定哈希 + 反查表转换。
 */
class SpiderMovieRepository(private val appContext: Context) : MovieRepository {

    private val jarLoader = JarLoader()
    private val jsLoader = JsLoader()
    private val pyLoader = com.github.catvod.crawler.pyLoader()
    private val sites = ConcurrentHashMap<String, SpiderSite>()
    private val vodIdMap = ConcurrentHashMap<String, String>()   // "line|movieHash" -> vod_id
    private val typeIdMap = ConcurrentHashMap<String, String>()  // "line|typeHash"  -> type_id
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override val apiLines: List<ApiLine>
        get() = sites.values.map { ApiLine(id = it.key, name = it.name, baseUrls = emptyList()) }

    fun registerJar(jarUrl: String?) {
        jarUrl?.takeIf { it.startsWith("http") }?.let { jarLoader.loadLiveJar(it) }
    }

    fun registerSites(newSites: List<SpiderSite>) {
        newSites.forEach { sites[it.key] = it }
    }

    override fun updateCustomApiLines(customApiLines: List<ApiLine>) {
        // Spider 站点由 registerSites/importFull 管理，此处忽略
    }

    private fun spider(apiLineId: String): Spider? {
        val site = sites[apiLineId] ?: return null
        App.init(appContext)
        return runCatching {
            if (site.api.endsWith(".py", true)) {
                // chaquopy 要求 API 24+；Android 6 上降级为空源，避免崩溃
                if (android.os.Build.VERSION.SDK_INT >= 24) {
                    pyLoader.getSpider(site.key, site.api, site.ext ?: "")
                } else {
                    null
                }
            } else if (site.api.endsWith(".js", true)) {
                jsLoader.getSpider(site.key, site.api, site.ext ?: "", site.jar ?: "")
            } else {
                val cls = site.api.removePrefix("csp_")
                jarLoader.getSpider(site.key, "csp_$cls", site.ext ?: "", site.jar ?: "")
            }
        }.getOrNull()?.takeIf { it.javaClass != Spider::class.java } // SpiderNull 过滤
    }

    // ---- id 映射 ----
    private fun intId(apiLineId: String, raw: String, kind: String): Int {
        val stable = abs("$apiLineId|$kind|$raw".hashCode())
        return stable
    }

    private fun rememberVod(line: String, movieId: Int, vodId: String) { vodIdMap["$line|$movieId"] = vodId }
    private fun recallVod(line: String, movieId: Int): String? = vodIdMap["$line|$movieId"]
    private fun rememberType(line: String, typeId: Int, raw: String) { typeIdMap["$line|$typeId"] = raw }
    private fun recallType(line: String, typeId: Int): String? = typeIdMap["$line|$typeId"]

    // ---- MovieRepository ----
    override suspend fun getCategories(apiLineId: String): List<Category> = withContext(Dispatchers.IO) {
        val sp = spider(apiLineId) ?: return@withContext emptyList()
        val root = runCatching { sp.homeContent(true).toJsonObject() }.getOrNull() ?: return@withContext emptyList()
        root["class"]?.jsonArray?.mapNotNull { el ->
            runCatching {
                val obj = el.jsonObject
                val name = obj["type_name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val rawId = obj["type_id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val id = intId(apiLineId, rawId, "t")
                rememberType(apiLineId, id, rawId)
                Category(id = id, parentId = 0, name = name)
            }.getOrNull()
        }.orEmpty()
    }

    override suspend fun getMovies(apiLineId: String, page: Int, typeId: Int?, keyword: String?): PagedMovies =
        withContext(Dispatchers.IO) {
            val sp = spider(apiLineId)
            val apiLine = apiLines.firstOrNull { it.id == apiLineId } ?: ApiLine(apiLineId, apiLineId, emptyList())
            if (sp == null) return@withContext PagedMovies(page, 1, 0, apiLine, emptyList(), emptyList())
            val raw = runCatching {
                val extend = java.util.HashMap<String, String>()
                if (!keyword.isNullOrBlank()) {
                    sp.searchContent(keyword, false)
                } else {
                    val tid = typeId?.let { recallType(apiLineId, it) }.orEmpty()
                    sp.categoryContent(tid, page.toString(), false, extend)
                }
            }.getOrNull().toJsonObject()
            val movies = parseMovieList(apiLineId, apiLine, raw)
            PagedMovies(page = page, pageCount = if (movies.isEmpty()) 1 else page + 1, total = movies.size, apiLine = apiLine, categories = emptyList(), movies = movies)
        }

    override suspend fun getMoviesByTypeIds(
        apiLineId: String,
        page: Int,
        typeIds: List<Int>,
        filters: com.tvbox.app.domain.HomeCatalogFilters,
    ): PagedMovies = getMovies(apiLineId, page, typeIds.firstOrNull(), null)

    override suspend fun getDetail(apiLineId: String, id: Int): Movie? = withContext(Dispatchers.IO) {
        val sp = spider(apiLineId) ?: return@withContext null
        val apiLine = apiLines.firstOrNull { it.id == apiLineId } ?: ApiLine(apiLineId, apiLineId, emptyList())
        val vodId = recallVod(apiLineId, id) ?: return@withContext null
        val root = runCatching { sp.detailContent(java.util.Collections.singletonList(vodId)).toJsonObject() }.getOrNull() ?: return@withContext null
        parseMovieList(apiLineId, apiLine, root).firstOrNull()
    }

    override fun searchProgressively(apiLineId: String, page: Int, keyword: String, retryUnavailableSources: Boolean): Flow<MultiSourceSearchUpdate> = flow {
        val result = getMovies(apiLineId, page, keyword = keyword)
        emit(MultiSourceSearchUpdate(result.movies, completedSources = 1, totalSources = 1, successfulSources = if (result.movies.isEmpty()) 0 else 1))
    }

    override fun getDetailProgressively(apiLineId: String, id: Int): Flow<MovieDetailUpdate> = flow {
        getDetail(apiLineId, id)?.let { emit(MovieDetailUpdate(it, completedSources = 1, totalSources = 1)) }
    }

    // ---- 解析 ----
    private suspend fun parseMovieList(apiLineId: String, apiLine: ApiLine, root: JsonObject?): List<Movie> {
        val list = root?.get("list")?.jsonArray ?: return emptyList()
        val types = root["class"]?.jsonArray
        return list.mapNotNull { el ->
            runCatching {
                val obj = el.jsonObject
                val vodId = obj["vod_id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val movieId = intId(apiLineId, vodId, "m")
                rememberVod(apiLineId, movieId, vodId)
                val typeName = obj["vod_class"]?.jsonPrimitive?.content
                    ?: obj["type_name"]?.jsonPrimitive?.content.orEmpty()
                val typeId = obj["type_id"]?.jsonPrimitive?.content?.let {
                    val hid = intId(apiLineId, it, "t"); rememberType(apiLineId, hid, it); hid
                } ?: typeName.let { val hid = intId(apiLineId, it, "t"); rememberType(apiLineId, hid, it); hid }
                Movie(
                    id = movieId,
                    apiLineId = apiLineId,
                    apiLineName = apiLine.name,
                    name = obj["vod_name"]?.jsonPrimitive?.content.orEmpty().trim(),
                    typeId = typeId,
                    typeName = typeName,
                    posterUrl = obj["vod_pic"]?.jsonPrimitive?.content.orEmpty(),
                    remarks = obj["vod_remarks"]?.jsonPrimitive?.content.orEmpty(),
                    year = obj["vod_year"]?.jsonPrimitive?.content.orEmpty(),
                    area = obj["vod_area"]?.jsonPrimitive?.content.orEmpty(),
                    language = obj["vod_lang"]?.jsonPrimitive?.content.orEmpty(),
                    actor = obj["vod_actor"]?.jsonPrimitive?.content.orEmpty(),
                    director = obj["vod_director"]?.jsonPrimitive?.content.orEmpty(),
                    duration = obj["vod_duration"]?.jsonPrimitive?.content.orEmpty(),
                    description = obj["vod_content"]?.jsonPrimitive?.content.orEmpty(),
                    playSources = parsePlaySources(apiLineId, obj),
                    genres = listOfNotNull(typeName.takeIf { it.isNotBlank() }),
                )
            }.getOrNull()
        }
    }

    /** vod_play_from="$名称1$$$名称2" + vod_play_url="第01集$url1#第02集$url2$$$..." → 解析并尝试 playerContent 解析真实地址。 */
    private suspend fun parsePlaySources(apiLineId: String, obj: JsonObject): List<PlaySource> {
        val sp = spider(apiLineId) ?: return emptyList()
        val playFrom = obj["vod_play_from"]?.jsonPrimitive?.content.orEmpty()
        val playUrl = obj["vod_play_url"]?.jsonPrimitive?.content.orEmpty()
        if (playUrl.isBlank()) return emptyList()
        val names = playFrom.split("$$$").map { it.trim().ifBlank { "源" } }
        val groups = playUrl.split("$$$")
        return names.mapIndexed { index, name ->
            val episodes = groups.getOrNull(index)?.split("#")?.mapNotNull { seg ->
                val i = seg.indexOf('$')
                val title = (if (i >= 0) seg.substring(0, i) else seg).trim()
                var url = (if (i >= 0) seg.substring(i + 1) else "").trim()
                if (url.isBlank()) return@mapNotNull null
                if (!url.startsWith("http")) {
                    // 需要 playerContent 解析：格式 flag$episodeId
                    url = runCatching {
                        val resolved = sp.playerContent(name, url, java.util.ArrayList()).toJsonObject()
                        val parsed = resolved?.get("play_url")?.jsonPrimitive?.content.orEmpty().trim()
                        if (resolved?.get("parse")?.jsonPrimitive?.content == "1") "" else parsed
                    }.getOrDefault("")
                }
                if (!url.startsWith("http")) null else PlayEpisode(title = title, url = url)
            }.orEmpty()
            PlaySource(name = name, episodes = episodes, sourceName = name)
        }.filter { it.episodes.isNotEmpty() }
    }

    private fun String?.toJsonObject(): JsonObject? {
        val t = this?.trim().orEmpty()
        if (t.isEmpty()) return null
        val el = runCatching { json.parseToJsonElement(t) }.getOrNull() ?: return null
        return (el as? JsonObject) ?: runCatching { // 包一层 {list:[...]} 的数组响应
            JsonObject(mapOf("list" to el.jsonArray))
        }.getOrNull()
    }
}
