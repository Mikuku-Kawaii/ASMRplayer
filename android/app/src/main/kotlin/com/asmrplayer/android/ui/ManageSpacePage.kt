package com.asmrplayer.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.asmrplayer.android.ManageSpaceState
import com.asmrplayer.android.sync.Storage

@Composable
internal fun ManageSpacePage(
    state: ManageSpaceState,
    choose: (Storage, Boolean) -> Unit,
    clear: () -> Unit,
    back: () -> Unit,
) {
    val busy = state.progress != null
    val accounts = state.plan?.accounts.orEmpty()
    val selected = state.selected.joinToString("、") { it.title }
    val feedback = remember { BringIntoViewRequester() }
    var confirm by remember { mutableStateOf(false) }
    BackHandler(enabled = busy) { /* Android closes this process after accepting the request. */ }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 600.dp).fillMaxWidth()
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(Glyph.Back, "返回", back, !busy)
                Text("清除应用数据", style = MaterialTheme.typography.headlineSmall)
            }
            PreferenceSection("ASMR Player · 本机") {
                SettingsRow(Glyph.Smartphone, "清除后应用将关闭", arrow = false,
                    detail = "本机的登录信息、设置、音频库记录和应用内下载都会删除。外部原始文件会保留，需要重新授权访问。下次同步会生成新的设备 ID。")
            }
            when {
                state.loading -> LoadingRing("正在读取本机同步信息…")
                state.plan == null -> SettingsNote("无法读取同步信息。只能清除本机数据，云端文件会保留。", error = true)
                accounts.isEmpty() -> SettingsNote("没有可管理的本机同步文件。清除本机数据不会删除云端资料。")
                else -> {
                    PreferenceSection("同时删除本机的云端同步文件", "可选") {
                        accounts.entries.forEachIndexed { index, (id, label) ->
                            if (index > 0) PreferenceLine()
                            val checked = id in state.selected
                            Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                                choose(id, it)
                            }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Checkbox(checked, onCheckedChange = null, enabled = !busy)
                                Column(Modifier.weight(1f)) {
                                    Text(id.title, style = MaterialTheme.typography.bodyLarge)
                                    val info = listOfNotNull(label, if (id == Storage.SUPABASE) "本机同步记录" else "本机同步文件").joinToString(" · ")
                                    Text(info, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    SettingsNote("不勾选会保留云端副本，继续占用空间。勾选后只删除本机当前 ID（尾号 ${state.plan.device?.takeLast(8)}）的独立副本。其他设备的文件和历史 ID 会保留。" +
                        if (Storage.WEBDAV in accounts) "WebDAV 共享文件也会保留。" else "")
                    if (selected.isNotEmpty()) SettingsNote("尚未传到其他设备的收藏、歌单和收听记录可能永久丢失。请先同步或备份。", Glyph.Warning, error = true)
                }
            }
            Column(Modifier.bringIntoViewRequester(feedback), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                val message = state.error ?: state.progress
                if (message != null) {
                    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                        if (busy) LoadingRing(message)
                        else SettingsNote(message, Glyph.Warning, error = true)
                    }
                    LaunchedEffect(message) { feedback.bringIntoView() }
                }
                SettingsActions { mod ->
                    SettingsAction("取消", mod, tone = ActionTone.Neutral, enabled = !busy, click = back)
                    SettingsAction(if (selected.isEmpty()) "仅清除本机数据" else "清除并删除副本", mod,
                        tone = ActionTone.Danger, enabled = !busy && !state.loading) { confirm = true }
                }
            }
        }
    }
    if (confirm) SettingsConfirm(Glyph.Trash, "确认清除应用数据？",
        "本机数据和应用内下载将永久删除，应用会关闭。" +
            if (selected.isEmpty()) "本次不会删除云端同步文件。"
            else "还将删除 $selected 中本机的同步副本。尚未传到其他设备的资料可能永久丢失。此操作无法撤销。",
        "确认清除", cancel = { confirm = false }, tone = ActionTone.Danger) {
        confirm = false
        clear()
    }
}
