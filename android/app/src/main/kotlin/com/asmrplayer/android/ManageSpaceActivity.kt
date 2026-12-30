package com.asmrplayer.android

import android.app.ActivityManager
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.sync.ResetFailed
import com.asmrplayer.android.sync.ResetPlan
import com.asmrplayer.android.sync.Storage
import com.asmrplayer.android.sync.SyncRepository
import com.asmrplayer.android.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Android Settings and the in-app storage page share the same confirmation.
// No intent extra can supply an ID, select a service or trigger deletion.
class ManageSpaceActivity : ComponentActivity() {
    private val model: ManageSpaceModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val appearance = getSharedPreferences("appearance", MODE_PRIVATE)
        val theme = appearance.getString("theme", DEFAULT_APPEARANCE_MODE)
        val preset = appearance.getString("colorPreset", DEFAULT_COLOR_PRESET) ?: DEFAULT_COLOR_PRESET
        setContent {
            val dark = when (theme) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            MaterialTheme(colorScheme = playerColors(dark, preset), typography = PlayerTypography) {
                val state by model.state.collectAsStateWithLifecycle()
                ManageSpacePage(state, model::choose, model::confirm, ::finish)
            }
        }
    }
}

internal data class ManageSpaceState(
    val loading: Boolean = true,
    val plan: ResetPlan? = null,
    val selected: Set<Storage> = emptySet(),
    val progress: String? = null,
    val error: String? = null,
)

internal class ManageSpaceModel(app: Application) : AndroidViewModel(app) {
    val state = MutableStateFlow(ManageSpaceState())
    private var repository: SyncRepository? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val sync = AndroidBackend.get(app).sync
                repository = sync
                state.value = ManageSpaceState(loading = false, plan = sync.resetPlan())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state.value = ManageSpaceState(loading = false)
            }
        }
    }

    fun choose(id: Storage, checked: Boolean) {
        state.update {
            if (it.progress != null || it.plan?.accounts?.containsKey(id) != true) it
            else it.copy(selected = if (checked) it.selected + id else it.selected - id, error = null)
        }
    }

    fun confirm() {
        val request = state.value
        if (request.loading || request.progress != null) return
        state.value = request.copy(progress = "正在准备清除…", error = null)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val clearLocal = { getApplication<Application>().getSystemService(ActivityManager::class.java).clearApplicationUserData() }
                val sync = repository
                if (sync == null) {
                    // Even a broken installation must offer the platform's local reset.
                    check(request.selected.isEmpty() && clearLocal())
                } else {
                    sync.clearData(request.plan, request.selected, { id ->
                        state.update { it.copy(progress = if (id == null) "正在清除本机数据…" else "正在处理 ${id.title} 的本机同步文件…") }
                    }, clearLocal)
                }
                state.update { it.copy(progress = "已提交清除请求，应用即将关闭。") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = (e as? ResetFailed)?.explanation ?: "未能完成清除，请重新打开此页再试。"
                state.update { it.copy(progress = null, error = message) }
            }
        }
    }
}
