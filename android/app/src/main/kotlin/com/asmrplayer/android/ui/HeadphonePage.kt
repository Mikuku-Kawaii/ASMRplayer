package com.asmrplayer.android.ui

import androidx.compose.foundation.layout.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.PlayerScreenState
import com.asmrplayer.android.PlayerViewModel

@UnstableApi
@Composable
internal fun HeadphonePage(state: PlayerScreenState, model: PlayerViewModel, effects: () -> Unit) {
    val data = state.headphones
    val enabled = state.connected && state.headphonesReady && !state.headphonesBusy
    var name by rememberSaveable { mutableStateOf("") }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var replacing by rememberSaveable { mutableStateOf<String?>(null) }
    val active = data.profiles.firstOrNull { it.id == data.activeId }
    var unlinking by rememberSaveable { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    BackHandler(creating && !state.headphonesBusy) { creating = false }
    if (creating) PlayerAlertDialog(onDismissRequest={if(!state.headphonesBusy)creating=false}, title={Text("保存耳机方案")}, text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            MaintenanceHint("保存当前均衡器、音效、响度和平衡设置。")
            OutlinedTextField(name,{name=it.take(80)},label={Text("方案名称")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!state.headphonesBusy)
        }
    },confirmButton={MotionTextButton({model.headphoneAction("save",name=name.trim(),onSuccess={name="";creating=false})},enabled=enabled&&name.isNotBlank()&&data.profiles.size<32){Text("保存")}},
        dismissButton={MotionTextButton({creating=false},enabled=!state.headphonesBusy){Text("取消")}})
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            val route = data.route?.takeIf { state.connected }
            val nameAndType = route?.label?.split(" · ", limit = 2)
            val device = nameAndType?.first() ?: if (state.connected) "播放后确认" else "等待播放服务"
            val kind = nameAndType?.getOrNull(1)?.removeSuffix("音频")
            val output = if (route != null && !state.playing) "最近输出" else "当前输出"
            SettingsHero(if (kind == "蓝牙") Glyph.Device else Glyph.Headphones,
                if (kind.isNullOrBlank()) output else "$output · $kind", device,
                when {
                    !state.headphonesReady || !state.connected -> ""
                    data.modified -> "当前调整尚未保存到方案。"
                    active == null -> "正在使用通用音效。"
                    else -> "正在使用「${active.name}」方案。"
                }) {
                SettingsAction("调整当前音效", icon = Glyph.Sliders, tone = ActionTone.Accent, click = effects)
            }
        }
        if (!state.headphonesReady || state.headphonesBusy) item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LoadingRing()
                MaintenanceHint(if (!state.headphonesReady) "正在连接耳机偏好…" else "正在更新耳机偏好…")
            }
        }
        data.warning?.let { message -> item {
            MaintenanceStatus(message, error = message.startsWith("未完成"))
        } }
        item {
            PreferenceSection("设备切换") {
                SettingsToggle("按设备自动切换", data.automatic, "切换输出时应用关联方案。", enabled = enabled) {
                    model.headphoneAction("automatic", enabled = it)
                }
            }
            Spacer(Modifier.height(10.dp))
            SettingsNote(when {
                data.route == null -> "播放后可关联输出设备，未关联时使用通用音效。"
                data.route.key == null -> "此输出没有设备标识，可手动选择下方方案。"
                data.route.sharedPort -> "未关联时用通用音效，同一接口共用方案。"
                else -> "在方案菜单中关联当前输出，未关联时使用通用音效。"
            }, null)
        }
        item {
            PreferenceSection("已保存的方案", "${data.profiles.size} 个自建方案") {
                val common = state.connected && data.activeId == null
                SettingsRow(Glyph.Volume, "通用音效", when {
                    common && data.modified -> "已调整"
                    common -> "使用中"
                    else -> "默认"
                }, accent = common, trailing = {
                    MoreActions("通用音效选项") { close ->
                        DropdownMenuItem(text = { Text("应用通用音效") }, enabled = enabled, onClick = { close(); model.headphoneAction("select") })
                        DropdownMenuItem(text = { Text("将当前音效设为通用") }, enabled = enabled, onClick = { close(); model.headphoneAction("common") })
                    }
                })
                data.profiles.forEach { profile ->
                    val selected = state.connected && profile.id == data.activeId
                    val actions: CardMenu = { close ->
                        if (!selected || data.modified) DropdownMenuItem(text = { Text(if (selected) "还原" else "应用") },
                            enabled = enabled, onClick = { close(); model.headphoneAction("select", id = profile.id) })
                        DropdownMenuItem(text = { Text("用当前音效更新") }, enabled = enabled, onClick = { close(); replacing = profile.id })
                        DropdownMenuItem(text = { Text("关联当前输出") }, enabled = enabled && data.route?.key != null,
                            onClick = { close(); model.headphoneAction("bind", id = profile.id, route = data.route?.key) })
                        DropdownMenuItem(text = { Text("删除方案", color = MaterialTheme.colorScheme.error) }, enabled = enabled,
                            onClick = { close(); deleting = profile.id })
                    }
                    PreferenceLine(inset = true)
                    key(profile.id) {
                        CardActions(profile.name, menu = actions) {
                            SettingsRow(if (selected) Glyph.Dot else Glyph.Headphones, profile.name, when {
                                !selected -> ""
                                data.modified -> "使用中 · 已调整"
                                else -> "使用中"
                            }, accent = selected, trailing = { MoreActions("方案选项 ${profile.name}", content = actions) })
                        }
                    }
                }
                if (data.profiles.size >= 32) SettingsNote("已保存 32 个自建方案，可更新或删除已有方案。")
                SettingsPanelAction("保存为新方案", Glyph.Plus, ActionTone.Accent,
                    enabled = enabled && data.profiles.size < 32) { creating = true }
            }
        }
        if (data.bindings.isNotEmpty()) item {
            PreferenceSection("已关联设备", "${data.bindings.size} 台") {
                data.bindings.forEachIndexed { index, binding ->
                    if (index > 0) PreferenceLine(inset = true)
                    val wireless = binding.label.endsWith("蓝牙音频")
                    SettingsRow(if (wireless) Glyph.Device else Glyph.Headphones, binding.label.removeSuffix(" · 蓝牙音频"),
                        data.profiles.firstOrNull { it.id == binding.profileId }?.name ?: "通用音效", enabled = enabled) {
                        unlinking = binding.key
                    }
                }
            }
        }
    }

    data.bindings.firstOrNull { it.key == unlinking }?.let { binding ->
        SettingsConfirm(Glyph.Headphones, "解除关联？", "「${binding.label}」将不再自动应用此方案。", "解除关联", { unlinking = null }, enabled) {
            model.headphoneAction("unbind", route = binding.key)
            unlinking = null
        }
    }
    data.profiles.firstOrNull { it.id == deleting }?.let { profile -> PlayerAlertDialog(onDismissRequest = { deleting = null },
        title = { Text("删除“${profile.name}”？") }, text = { Text("同时移除此方案的设备关联。若正在使用，会切换到通用音效。") },
        confirmButton = { MotionTextButton({ model.headphoneAction("remove", id = profile.id); deleting = null }) { Text("删除") } },
        dismissButton = { MotionTextButton({ deleting = null }) { Text("取消") } }) }
    data.profiles.firstOrNull { it.id == replacing }?.let { profile -> PlayerAlertDialog(onDismissRequest = { replacing = null },
        title = { Text("更新“${profile.name}”？") }, text = { Text("用当前完整音效覆盖此方案，保留已有设备关联。") },
        confirmButton = { MotionTextButton({ model.headphoneAction("save", id = profile.id, name = profile.name); replacing = null }) { Text("更新方案") } },
        dismissButton = { MotionTextButton({ replacing = null }) { Text("取消") } }) }
}
