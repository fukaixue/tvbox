package com.tvbox.app.data

import com.tvbox.app.domain.CustomVideoApiLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * TVBox 配置（JSON）导入：解析 sites[]，把 MacCms 型采集接口（type 0/1 且 api 为 http 地址）
 * 转换为 CustomVideoApiLine。爬虫型源（csp_/js/py）暂不支持，跳过。
 * 兼容多仓格式（storeHouse / urls 数组，自动逐个拉取合并）。
 */
object TvBoxConfig {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val client by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** 判断 URL 是否是 TVBox 配置；不是返回 null（走原 MacCms 逻辑）。 */
    suspend fun importIfTvBoxConfig(url: String): List<CustomVideoApiLine>? =
        importFull(url)?.let { it.macLines }

    /** 完整导入：MacCms 行 + Spider 爬虫站点 + 主 jar 地址。 */
    suspend fun importFull(url: String): ImportResult? = withContext(Dispatchers.IO) {
        val raw = runCatching { fetchText(url) }.getOrNull() ?: return@withContext null
        val trimmed = raw.trimStart().removePrefix("\uFEFF")
        if (!trimmed.startsWith("{")) return@withContext null
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
            ?: return@withContext null
        when {
            root.containsKey("sites") -> parseSites(root)
            root.containsKey("urls") || root.containsKey("storeHouse") -> parseMultiRepo(root)
            else -> null
        }
    }

    data class ImportResult(
        val macLines: List<CustomVideoApiLine>,
        val spiderSites: List<SpiderSite>,
        val spiderJar: String?,
    ) {
        val isEmpty: Boolean get() = macLines.isEmpty() && spiderSites.isEmpty()
    }

    private fun parseSites(root: JsonObject): ImportResult? {
        val sites = root["sites"]?.jsonArray ?: return null
        // 主 jar：configs spider 字段可能为 "url;md5;xxx" 形式
        val mainJar = root["spider"]?.jsonPrimitive?.content?.trim()
            ?.substringBefore(';')?.takeIf { it.startsWith("http") }
        val macLines = mutableListOf<CustomVideoApiLine>()
        val spiderSites = mutableListOf<SpiderSite>()
        val seen = mutableSetOf<String>()
        for (element in sites) {
            val obj = runCatching { element.jsonObject }.getOrNull() ?: continue
            val type = obj["type"]?.jsonPrimitive?.content?.toIntOrNull() ?: continue
            val api = obj["api"]?.jsonPrimitive?.content?.trim().orEmpty()
            // 规范要求 key 必填且唯一；name 只是显示名，可能缺失或重复
            val siteKey = obj["key"]?.jsonPrimitive?.content?.trim().orEmpty()
            val name = obj["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val displayName = name.ifBlank { siteKey }
            if (siteKey.isBlank()) continue
            val jar = obj["jar"]?.jsonPrimitive?.content?.trim()?.substringBefore(';')
                ?.takeIf { it.startsWith("http") } ?: mainJar
            if (type == 0 || type == 1) {
                if (!api.startsWith("http://", true) && !api.startsWith("https://", true)) continue
                if (api.contains(".js") || api.contains(".py")) continue
                val baseUrl = api.trimEnd('/')
                if (!seen.add("m:$" + baseUrl.lowercase())) continue
                macLines += CustomVideoApiLine(
                    id = customVideoApiLineId(baseUrl),
                    name = displayName,
                    baseUrl = baseUrl,
                )
            } else if (type == 3 && seen.add("s:$siteKey")) {
                // 爬虫源：key = 配置的 key（唯一）；对齐 TVBoxOS getCSP 的判定用 contains。
                // csp_ 走 jar（DexClassLoader）；.js 走 QuickJS（drpy 生态）；.py 走 chaquopy（API 24+）。
                val isJar = api.startsWith("csp_")
                val isJs = api.contains(".js")
                val isPy = api.contains(".py")
                if (isJar || isJs || isPy) {
                    // 字符串型 ext 必须去 JSON 引号（对齐 TVBoxOS safeJsonString），对象/数组保留原样
                    val ext = obj["ext"]?.let { el ->
                        val prim = el as? kotlinx.serialization.json.JsonPrimitive
                        if (prim != null && prim.isString) prim.content else el.toString()
                    }?.takeIf { it != "null" && it.isNotBlank() }
                    spiderSites += SpiderSite(
                        key = siteKey,
                        name = displayName,
                        api = api,
                        ext = ext,
                        jar = jar,
                    )
                }
            }
        }
        val result = ImportResult(macLines, spiderSites, mainJar)
        return result.takeUnless { it.isEmpty }
    }

    private suspend fun parseMultiRepo(root: JsonObject): ImportResult? {
        val subUrls = mutableListOf<String>()
        root["urls"]?.jsonArray?.forEach { el ->
            runCatching { subUrls += el.jsonObject["sourceUrl"]?.jsonPrimitive?.content.orEmpty() }
        }
        root["storeHouse"]?.jsonArray?.forEach { el ->
            runCatching { subUrls += el.jsonObject["sourceUrl"]?.jsonPrimitive?.content.orEmpty() }
        }
        var macLines = mutableListOf<CustomVideoApiLine>()
        var spiderSites = mutableListOf<SpiderSite>()
        var spiderJar: String? = null
        for (sub in subUrls.filter { it.startsWith("http") }.take(20)) {
            val imported = importFull(sub.trim()) ?: continue
            macLines += imported.macLines
            spiderSites += imported.spiderSites
            spiderJar = spiderJar ?: imported.spiderJar
        }
        val result = ImportResult(macLines.distinctBy { it.id }, spiderSites.distinctBy { it.key }, spiderJar)
        return result.takeUnless { it.isEmpty }
    }

    private fun fetchText(url: String): String {
        val request = okhttp3.Request.Builder().url(url).header("User-Agent", "okhttp/3.15").build()
        client.newCall(request).execute().use { response ->
            val body = response.body ?: return ""
            val text = body.string()
            // 仿 jun：部分配置以 GBK 存储，UTF-8 解码出乱码时尝试 GBK
            if (text.contains('\uFFFD')) {
                return runCatching { String(body.bytes(), Charsets.UTF_8) }.getOrDefault(text)
            }
            return text
        }
    }

    private fun String.toUriHost(): String? =
        substringAfter("//").substringBefore('/').substringBefore(':').takeIf { it.contains('.') }

    internal fun customVideoApiLineId(url: String): String =
        "custom_" + Integer.toUnsignedString(url.lowercase().hashCode(), 36)
}
