package com.asmrplayer.android.subtitles

import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.data.SubtitlePreference
import com.asmrplayer.android.data.SubtitleSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class PlaybackText(
    val sources: List<SubtitleSource> = emptyList(),
    val preference: SubtitlePreference? = null,
    val subtitles: BilingualSubtitles? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

/** One live load per version, shared by the ViewModel and the playback service.
 * The last subscriber releases both the Room observers and the parsed text. */
internal class PlaybackSubtitles(private val backend: AndroidBackend) {
    private val sessions = mutableMapOf<String, Session>()

    fun observe(version: String, work: String?): Flow<PlaybackText> = flow {
        val session = synchronized(sessions) {
            sessions.getOrPut(version) { Session(version, work) }.also { it.readers++ }
        }
        try {
            emitAll(session.state)
        } finally {
            synchronized(sessions) {
                if (--session.readers == 0) {
                    sessions.remove(version)
                    session.scope.cancel()
                }
            }
        }
    }

    fun retry(version: String, translation: Boolean? = null) {
        synchronized(sessions) { sessions[version] }?.retry(translation)
    }

    private inner class Session(version: String, work: String?) {
        var readers = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val state = MutableStateFlow(PlaybackText())
        private val reload = MutableStateFlow(0)

        init {
            scope.launch {
                val attachments = if (work == null) flowOf(Unit) else combine(
                    backend.library.assets(work).distinctUntilChanged(),
                    backend.online.assets(work).distinctUntilChanged(),
                ) { _, _ -> Unit }
                reload.collectLatest {
                    combine(backend.subtitles.sources(version).distinctUntilChanged(),
                        backend.subtitles.preference(version).distinctUntilChanged(), attachments
                    ) { sources, pref, _ -> PlaybackText(sources, pref ?: SubtitlePreference(version)) }
                        .catch { state.value = PlaybackText(loading = false, error = "字幕列表无法读取，请重试。") }
                        .collectLatest { pending ->
                            state.value = pending
                            try {
                                val loaded = backend.subtitles.load(version, allowPartial = true)
                                ensureActive()
                                state.value = pending.copy(preference = loaded.preference, subtitles = loaded, loading = false)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) {
                                state.value = pending.copy(loading = false, error = "字幕无法读取，请检查授权、文件编码和格式，或重新选择字幕。")
                            }
                        }
                }
            }
        }

        fun retry(translation: Boolean?) {
            val previous = state.value.subtitles
            if (previous == null || translation == null) { reload.value++; return }
            if (state.value.loading) return
            state.update { it.copy(loading = true) }
            scope.launch {
                val next = try { backend.subtitles.retryRole(previous, translation) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { previous }
                state.update {
                    if (it.subtitles === previous) it.copy(subtitles = next, preference = next.preference, loading = false) else it
                }
            }
        }
    }
}
