package com.tvbox.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import com.tvbox.app.domain.LiveChannel
import com.tvbox.app.domain.LiveEpg
import com.tvbox.app.domain.LiveEpgProgram
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 直播节目单（EPG）面板：扁平式多栏布局，左栏频道/日期，右栏节目单。 */
@Composable
internal fun LiveEpgPanel(
    channel: LiveChannel,
    epgUrlTemplate: String?,
    onCatchupSelected: (LiveEpgProgram) -> Unit,
    onLiveSelected: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    var selectedDate by remember(channel.name) { mutableStateOf(LocalDate.now()) }
    val epgCache = remember(channel.name) { mutableMapOf<LocalDate, List<LiveEpgProgram>>() }
    var programs by remember(channel.name) { mutableStateOf<List<LiveEpgProgram>?>(null) }
    // 修复：之前默认 EPG 被 `channel.catchup != null` 门控，绝大多数直播源不带 catchup 声明，
    // 导致 template 永远为 null，节目单面板恒显示"未配置 EPG 地址"。改为无条件回退到
    // 默认 diyp EPG 服务；catchup 仅决定「回看」条目是否可点击。
    val template = epgUrlTemplate?.takeIf { it.contains("{name}") }
        ?: LiveEpg.DEFAULT_TEMPLATE

    suspend fun loadPrograms(date: LocalDate): List<LiveEpgProgram> =
        epgCache.getOrPut(date) {
            runCatching { LiveEpg.fetch(template, channel.name, date) }.getOrDefault(emptyList())
        }

    LaunchedEffect(channel.name, template, selectedDate) {
        programs = loadPrograms(selectedDate)
    }

    Surface(
        modifier = modifier
            .fillMaxHeight()
            .width(820.dp)
            .onKeyEvent { if (it.key == Key.DirectionLeft || it.key == Key.Escape) { onClose(); true } else false }
            .windowInsetsSafe(),
        shape = RoundedCornerShape(0.dp),
        color = Color(0xF0101514),
        contentColor = Color.White,
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("节目单", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("关闭", Modifier.clickable { onClose() }.padding(6.dp), color = Color(0xFF9ECFE8), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.height(8.dp))

            // 三栏扁平布局：左栏频道信息+日期，右栏节目单列表
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                // 左栏：频道名 + 当前日期 + 日期选择列表（竖排）
                Column(
                    Modifier.width(150.dp).fillMaxHeight().padding(top = 4.dp),
                ) {
                    Text(channel.name, style = MaterialTheme.typography.titleMedium, color = Color(0xFF9EE8B7), maxLines = 2)
                    Spacer(Modifier.height(8.dp))
                    val label = when (selectedDate) {
                        LocalDate.now() -> "今天"
                        LocalDate.now().minusDays(1) -> "昨天"
                        else -> selectedDate.format(DateTimeFormatter.ofPattern("M/d EEE"))
                    }
                    Text(label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFF9ECFE8))
                    Spacer(Modifier.height(8.dp))
                    val dates = remember { (13 downTo 0).map { LocalDate.now().minusDays(it.toLong()) } }
                    LazyColumn(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        itemsIndexed(dates) { _, date ->
                            val sel = date == selectedDate
                            val dLabel = when (date) {
                                LocalDate.now() -> "今天"
                                LocalDate.now().minusDays(1) -> "昨天"
                                else -> date.format(DateTimeFormatter.ofPattern("M/d EEE"))
                            }
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                                    .clickable { selectedDate = date }
                                    .background(
                                        if (sel) Color(0xFF9ECFE8) else Color(0xFF1C2422),
                                        RoundedCornerShape(8.dp),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    dLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (sel) Color(0xFF101514) else Color(0xFFB8BFC4),
                                )
                            }
                        }
                    }
                }

                Box(Modifier.width(1.dp).fillMaxHeight().background(Color.White.copy(alpha = 0.08f)))

                // 右栏：节目单列表（时间 + 节目名）
                Column(
                    Modifier.weight(1f).fillMaxHeight(),
                ) {
                    when {
                        template == null -> EpgHint("未配置 EPG 地址")
                        programs == null -> EpgHint("正在加载节目单…")
                        programs!!.isEmpty() -> EpgHint("暂无节目单数据")
                        else -> {
                            LazyColumn(Modifier.fillMaxSize()) {
                                itemsIndexed(programs!!) { index, program ->
                                    val clickable = program.isPast && channel.catchup != null
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .focusRequester(if (index == firstPastIndex(programs!!)) focusRequester else FocusRequester.Default)
                                            .then(
                                                if (clickable) Modifier.clickable {
                                                    onCatchupSelected(program)
                                                } else Modifier
                                            )
                                            .background(
                                                when {
                                                    program.isLiveNow -> Color(0xFF2A5C3F)
                                                    else -> Color.Transparent
                                                },
                                                RoundedCornerShape(6.dp),
                                            )
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            program.start.format(DateTimeFormatter.ofPattern("HH:mm")),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = when {
                                                program.isLiveNow -> Color(0xFF7CE49B)
                                                program.isPast -> Color(0xFFB8BFC4)
                                                else -> Color(0xFF6A7278)
                                            },
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            program.title,
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = when {
                                                program.isLiveNow -> Color.White
                                                program.isPast -> Color(0xFFD4D9DD)
                                                else -> Color(0xFF6A7278)
                                            },
                                            maxLines = 1,
                                        )
                                        if (program.isLiveNow) {
                                            Text("直播中", style = MaterialTheme.typography.labelSmall, color = Color(0xFF7CE49B))
                                        } else if (program.isPast && channel.catchup != null) {
                                            Text("回看", style = MaterialTheme.typography.labelSmall, color = Color(0xFF9ECFE8))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(programs) {
        if (!programs.isNullOrEmpty()) focusRequester.requestFocus()
    }
}

private fun firstPastIndex(programs: List<LiveEpgProgram>): Int =
    programs.indexOfFirst { it.isPast }.coerceAtLeast(0)

@Composable
private fun EpgHint(text: String) {
    Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.TopStart) {
        Text(text, color = Color(0xFF8A9298), style = MaterialTheme.typography.bodyMedium)
    }
}

private fun Modifier.windowInsetsSafe(): Modifier = this
