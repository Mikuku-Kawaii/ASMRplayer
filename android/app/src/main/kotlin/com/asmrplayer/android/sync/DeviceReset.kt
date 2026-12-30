package com.asmrplayer.android.sync

import kotlinx.coroutines.CancellationException

internal data class ResetPlan(
    val device: String?,
    val accounts: Map<Storage, String?>,
    val bindingGeneration: Long,
)

internal class ResetFailed(val explanation: String) : Exception(explanation)

// Remote removal requires the original credentials and the original ID.
// A local-only reset must still work offline or when the journal is damaged.
internal fun clearDeviceData(
    plan: ResetPlan?,
    remove: Set<Storage>,
    current: () -> ResetPlan,
    progress: (Storage?) -> Unit,
    delete: (Storage, String) -> Unit,
    clearLocal: () -> Boolean,
) {
    val completed = mutableListOf<String>()
    fun fail(reason: String): Nothing {
        val done = if (completed.isEmpty()) "" else "已处理 ${completed.joinToString("、")}，已删除的文件无法撤回。"
        throw ResetFailed("本机数据尚未清除。$reason$done")
    }
    if (remove.isNotEmpty()) {
        if (plan?.device == null || !plan.accounts.keys.containsAll(remove) || current() != plan) {
            fail("同步账号或设备 ID 已变化，请重新打开此页。")
        }
        deviceFileForDeletion(plan.device)
        for (id in remove) {
            progress(id)
            try {
                delete(id, plan.device)
                completed += id.title
            } catch (e: CancellationException) {
                throw e
            } catch (_: SharedWebDavFile) {
                fail("WebDAV 不支持列出文件。为保护共享文件，请取消勾选 WebDAV 后重试。")
            } catch (_: Exception) {
                fail("无法确认 ${id.title} 的删除结果。请检查网络、登录状态和删除权限后重试，也可以取消勾选该项。")
            }
        }
    }
    progress(null)
    val accepted = try {
        clearLocal()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
    if (!accepted) fail("系统未接受清除请求，请稍后重试。")
}
