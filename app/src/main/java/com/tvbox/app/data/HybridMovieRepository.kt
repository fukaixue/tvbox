package com.tvbox.app.data

import android.content.Context
import com.tvbox.app.domain.ApiLine
import com.tvbox.app.domain.Category
import com.tvbox.app.domain.Movie
import com.tvbox.app.domain.MovieDetailUpdate
import com.tvbox.app.domain.MovieRepository
import com.tvbox.app.domain.MultiSourceSearchUpdate
import com.tvbox.app.domain.PagedMovies
import com.tvbox.app.domain.WatchHistoryItem
import kotlinx.coroutines.flow.Flow

/**
 * 委托仓库：按 apiLineId 路由——`csp_` 前缀（或注册过的爬虫 key）走 Spider 引擎，
 * 其余走原 MacCms 仓库。apiLines = 两者并集。
 */
class HybridMovieRepository(
    context: Context,
    private val mac: MovieRepository = DefaultMovieRepository(),
) : MovieRepository {

    val spider = SpiderMovieRepository(context.applicationContext)

    private fun isSpider(apiLineId: String) = apiLineId.startsWith("csp_")

    override val apiLines: List<ApiLine>
        get() = mac.apiLines + spider.apiLines.filter { spiderLine ->
            mac.apiLines.none { it.id == spiderLine.id }
        }

    override fun updateCustomApiLines(customApiLines: List<ApiLine>) {
        mac.updateCustomApiLines(customApiLines.filterNot { isSpider(it.id) })
        // 爬虫线路由 TvBoxConfig 导入时通过 spider.registerSites 注册
    }

    override fun replaceDefaultApiLines(defaultApiLines: List<ApiLine>) {
        mac.replaceDefaultApiLines(defaultApiLines.filterNot { isSpider(it.id) })
    }

    private fun route(apiLineId: String): MovieRepository =
        if (isSpider(apiLineId) || spider.apiLines.any { it.id == apiLineId }) spider else mac

    override suspend fun getCategories(apiLineId: String): List<Category> = route(apiLineId).getCategories(apiLineId)
    override suspend fun getMovies(apiLineId: String, page: Int, typeId: Int?, keyword: String?): PagedMovies =
        route(apiLineId).getMovies(apiLineId, page, typeId, keyword)
    override suspend fun getHomeCatalogMovies(apiLineId: String, page: Int): PagedMovies =
        route(apiLineId).getHomeCatalogMovies(apiLineId, page)
    override suspend fun probeHomeCatalog(apiLineId: String): PagedMovies =
        route(apiLineId).probeHomeCatalog(apiLineId)
    override suspend fun getMoviesByTypeIds(apiLineId: String, page: Int, typeIds: List<Int>, filters: com.tvbox.app.domain.HomeCatalogFilters): PagedMovies =
        route(apiLineId).getMoviesByTypeIds(apiLineId, page, typeIds, filters)
    override suspend fun getDetail(apiLineId: String, id: Int): Movie? = route(apiLineId).getDetail(apiLineId, id)
    override suspend fun getResumeDetail(apiLineId: String, id: Int): Movie? = route(apiLineId).getResumeDetail(apiLineId, id)
    override fun findResumeSources(item: WatchHistoryItem): Flow<Movie> = route(item.playedApiLineId ?: item.apiLineId).findResumeSources(item)
    override fun searchProgressively(apiLineId: String, page: Int, keyword: String, retryUnavailableSources: Boolean): Flow<MultiSourceSearchUpdate> =
        route(apiLineId).searchProgressively(apiLineId, page, keyword, retryUnavailableSources)
    override fun getDetailProgressively(apiLineId: String, id: Int): Flow<MovieDetailUpdate> =
        route(apiLineId).getDetailProgressively(apiLineId, id)
}
