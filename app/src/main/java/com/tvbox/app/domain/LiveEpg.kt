package com.tvbox.app.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 电视节目单条目。 */
data class LiveEpgProgram(
    val start: LocalDateTime,
    val end: LocalDateTime,
    val title: String,
) {
    val isPast: Boolean get() = LocalDateTime.now() >= end
    val isLiveNow: Boolean get() = LocalDateTime.now() >= start && LocalDateTime.now() < end
}

/**
 * EPG 节目单获取器（移植自 TVBox osc 的 diyp JSON 协议）。
 * 模板示例：https://epg.cdn.loc.cc/?ch={name}&date={date}
 */
object LiveEpg {
    /** m3u 未声明 EPG 地址时的默认节目单服务。 */
    const val DEFAULT_TEMPLATE = "https://epg.cdn.loc.cc/?ch={name}&date={date}"

    /** 支持的占位符：{name} 频道名，{date} yyyy-MM-dd 日期。 */
    fun resolveUrl(template: String, channelName: String, date: LocalDate): String =
        template
            .replace("{name}", java.net.URLEncoder.encode(channelName, "UTF-8"))
            .replace("{date}", date.format(DateTimeFormatter.ISO_LOCAL_DATE))

    /** jun 版 catchup 模板 → 实际回看 URL。模板示例：?playseek=${(b)yyyyMMddHHmmss}-${(e)yyyyMMddHHmmss} */
    fun buildCatchupUrl(template: String, channelUrl: String, program: LiveEpgProgram): String? {
        val fmtRegex = Regex("""\$\{\((b|e)\)([^}]+)}""")
        if (!fmtRegex.containsMatchIn(template)) return null
        val body = template.trimStart('?')
        var valid = true
        val filled = fmtRegex.replace(body) { m ->
            val time = if (m.groupValues[1] == "b") program.start else program.end
            val formatter = runCatching { DateTimeFormatter.ofPattern(m.groupValues[2]) }.getOrNull()
            if (formatter == null) { valid = false; "" } else time.format(formatter)
        }
        if (!valid) return null
        val separator = if (channelUrl.contains('?')) '&' else '?'
        return channelUrl + separator + filled
    }

    /** 是否可用播放器侧 playseek 兜底回看（对齐 TVBoxOS：/PLTV/ 或 live.php 源）。 */
    fun canCatchupFallback(lineUrl: String): Boolean =
        lineUrl.contains("/PLTV/") || lineUrl.contains("live.php")

    /**
     * 频道回看 URL 构造（含兜底）：
     * 1) 源声明了 catchup 模板 → 按模板填充；
     * 2) live.php 风格接口 → 追加 ?playseek=起-止；
     * 3) IPTV 组播 /PLTV/ → playseek 并替换为 /TVOD/ 路径；
     * 4) 其余返回 null（不支持回看）。
     */
    fun buildCatchupUrlForLine(template: String?, lineUrl: String, program: LiveEpgProgram): String? {
        if (lineUrl.isBlank()) return null
        if (!template.isNullOrBlank()) {
            buildCatchupUrl(template, lineUrl, program)?.let { return it }
        }
        val fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
        val playseek = "?playseek=" + program.start.format(fmt) + "-" + program.end.format(fmt)
        return when {
            lineUrl.contains("live.php") -> appendCatchupQuery(lineUrl, playseek)
            lineUrl.contains("/PLTV/") -> appendCatchupQuery(lineUrl.replace("/PLTV/", "/TVOD/"), playseek)
            else -> null
        }
    }

    private fun appendCatchupQuery(url: String, source: String): String {
        val q = url.indexOf('?')
        return if (q >= 0 && q < url.length - 1) url + source.replace('?', '&') else url + source
    }

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val cache = mutableMapOf<String, List<LiveEpgProgram>>()
    private val mutex = Mutex()

    /** 拉取节目单：按频道名多变体逐个尝试，diyp JSON 失败时回退 XMLTV。 */
    suspend fun fetch(
        template: String,
        channelName: String,
        date: LocalDate,
        loader: suspend (String) -> String = ::httpGet,
    ): List<LiveEpgProgram> = fetch(listOf(template), channelName, date, loader)

    /**
     * 按模板优先级链拉取节目单：首个返回非空节目单的模板生效。
     * 顺序（对齐 TVBoxOS：源显式声明优先于内置默认）：
     * ① JSON lives[].epg ② M3U url-tvg ③ 设置项 ④ 内置默认。
     */
    suspend fun fetch(
        templates: List<String>,
        channelName: String,
        date: LocalDate,
        loader: suspend (String) -> String = ::httpGet,
    ): List<LiveEpgProgram> {
        for (template in templates.filter { it.isNotBlank() }.distinct()) {
            val programs = fetchSingle(template, channelName, date, loader)
            if (programs.isNotEmpty()) return programs
        }
        return emptyList()
    }

    private suspend fun fetchSingle(
        template: String,
        channelName: String,
        date: LocalDate,
        loader: suspend (String) -> String,
    ): List<LiveEpgProgram> {
        for (name in queryNames(channelName)) {
            val url = resolveUrl(template, name, date)
            val cached = mutex.withLock { cache[url] }
            if (cached != null) return cached
            val programs = withContext(Dispatchers.IO) {
                runCatching {
                    val text = loader(url)
                    if (isUnavailableEpgText(text)) emptyList()
                    else parseDiyp(text, date).ifEmpty { parseXmltv(text, name) }
                }.getOrDefault(emptyList())
            }
            if (programs.isNotEmpty()) {
                mutex.withLock { cache[url] = programs }
                return programs
            }
        }
        return emptyList()
    }

    /** epg.cdn.loc.cc 等服务大小写敏感：生成频道名的多种查询变体（含小写）。 */
    internal fun queryNames(channelName: String): List<String> = buildList {
        fun addName(n: String?) {
            if (n.isNullOrBlank()) return
            if (!contains(n)) add(n)
        }
        val trimmed = channelName.trim()
        val compact = trimmed.replace("-", "").replace(" ", "")
        val firstPart = trimmed.substringBefore(" ").trim()
        val cctv = Regex("^(CCTV\\d+(?:\\+|K)?)(?:[\\u4e00-\\u9fa5].*)?$", RegexOption.IGNORE_CASE).find(compact)?.groupValues?.get(1)
        addName(cctv?.uppercase())
        if (compact.startsWith("CCTV", ignoreCase = true)) addName(compact.uppercase())
        addName(firstPart)
        addName(compact)
        addName(trimmed)
        // 部分 EPG 接口（如 epg.cdn.loc.cc）大小写敏感且部分频道为小写存储，追加小写变体
        for (name in toList()) addName(name.lowercase())
        if (isEmpty()) addName("")
    }

    /** 接口返回"未提供/暂无"等占位文本时视为无数据。 */
    private fun isUnavailableEpgText(text: String): Boolean =
        text.contains("未提供") || text.contains("暂无")

    fun clearCache() = cache.clear()

    private suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.setRequestProperty("User-Agent", com.tvbox.app.data.LIVE_UA)
        try {
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** diyp 格式：{"epg_data":[{"start":"yyyy-MM-dd HH:mm:ss","end":"...","title":"..."}]} */
    private fun parseDiyp(text: String, date: LocalDate): List<LiveEpgProgram> {
        val root = json.parseToJsonElement(text).jsonObject
        val array = root["epg_data"]?.jsonArray ?: return emptyList()
        return array.mapNotNull { el ->
            runCatching {
                val obj = el.jsonObject
                LiveEpgProgram(
                    start = parseDiypTime(obj["start"]?.jsonPrimitive?.content ?: return@mapNotNull null, date),
                    end = run {
                        val end = parseDiypTime(obj["end"]?.jsonPrimitive?.content ?: return@mapNotNull null, date)
                        val start = parseDiypTime(obj["start"]?.jsonPrimitive?.content ?: return@mapNotNull null, date)
                        // 跨午夜节目（end <= start）顺延一天
                        if (end <= start) end.plusDays(1) else end
                    },
                    title = obj["title"]?.jsonPrimitive?.content.orEmpty().trim(),
                )
            }.getOrNull()
        }.sortedBy { it.start }
    }

    private fun parseDiypTime(raw: String, date: LocalDate): LocalDateTime {
        // "yyyy-MM-dd HH:mm:ss" 或 "HH:mm:ss"（补日期）
        return if (raw.length > 10) {
            LocalDateTime.parse(raw.replace(' ', 'T'))
        } else {
            LocalDateTime.of(date, LocalTime.parse(raw))
        }
    }

    /** XMLTV（xmltv programmes）兜底解析。 */
    private fun parseXmltv(text: String, channelName: String): List<LiveEpgProgram> {
        if (!text.contains("<programme")) return emptyList()
        val programs = mutableListOf<LiveEpgProgram>()
        val regex = Regex(
            """<programme\s+start="(\d{14})[^"]*"\s+stop="(\d{14})[^"]*"[^>]*>.*?<title[^>]*>(.*?)</title>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val normalized = channelName.replace(Regex("[\\s·]"), "").lowercase()
        regex.findAll(text).forEach { m ->
            val channel = Regex("""channel="([^"]*)"""").find(m.value)?.groupValues?.get(1) ?: return@forEach
            if (channel.replace(Regex("[\\s·]"), "").lowercase() != normalized) return@forEach
            programs += LiveEpgProgram(
                start = parseXmltvTime(m.groupValues[1]),
                end = parseXmltvTime(m.groupValues[2]),
                title = m.groupValues[3].trim(),
            )
        }
        return programs.sortedBy { it.start }
    }

    private fun parseXmltvTime(raw: String): LocalDateTime =
        LocalDateTime.parse(raw.take(14), DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
}
