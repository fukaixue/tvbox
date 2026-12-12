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

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val cache = mutableMapOf<String, List<LiveEpgProgram>>()
    private val mutex = Mutex()

    /** 拉取节目单：优先 diyp JSON（epg_data），失败时尝试 XMLTV。 */
    suspend fun fetch(
        template: String,
        channelName: String,
        date: LocalDate,
        loader: suspend (String) -> String = ::httpGet,
    ): List<LiveEpgProgram> {
        val url = resolveUrl(template, channelName, date)
        return mutex.withLock {
            cache[url]
        } ?: withContext(Dispatchers.IO) {
            val programs = runCatching { parseDiyp(loader(url), date) }
                .recoverCatching { parseXmltv(loader(url), channelName) }
                .getOrDefault(emptyList())
            if (programs.isNotEmpty()) mutex.withLock { cache[url] = programs }
            programs
        }
    }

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
                    end = parseDiypTime(obj["end"]?.jsonPrimitive?.content ?: return@mapNotNull null, date),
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
