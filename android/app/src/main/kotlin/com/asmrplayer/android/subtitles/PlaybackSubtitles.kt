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
    val packMessage: String? = null,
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
            emitAll(combine(session.state, session.packMessage) { text, message -> text.copy(packMessage = message) })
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

    fun refreshPacks(version: String) {
        synchronized(sessions) { sessions[version] }?.refresh?.update { it + 1 }
    }

    private inner class Session(version: String, work: String?) {
        var readers = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val state = MutableStateFlow(PlaybackText())
        val packMessage = MutableStateFlow<String?>(null)
        val refresh = MutableStateFlow(0)
        private val reload = MutableStateFlow(0)

        init {
            // Lookups never hold up existing subtitles or playback.
            scope.launch {
                val repository = backend.subtitles
                var previousRefresh = 0
                combine(repository.packs.enabled, refresh) { enabled, n -> enabled to n }
                    .collectLatest { (enabled, n) ->
                        packMessage.value = null
                        val force = n != previousRefresh
                        previousRefresh = n
                        if (!enabled && !force) return@collectLatest
                        try {
                            if (!force && (repository.explicitlyHidden(version) ||
                                state.first { !it.loading }.subtitles?.original != null)) return@collectLatest
                            val code = repository.code(version)
                            packMessage.value = "正在匹配字幕，优先官中和人工汉化…"
                            coroutineScope {
                                var siteHasFiles = false
                                val site = async { result("ASMR.one", "个文件") {
                                    repository.refreshOnlineSources(version, force).also { siteHasFiles = (it ?: 0) > 0 }
                                } }
                                val packs = async {
                                    var verification = false
                                    val summary = result("字幕包", "个") {
                                        code?.let {
                                            repository.packs.lookup(it, force, repository.packTarget(version), needsAi = {
                                                // A parallel ASMR.one lookup may have filled this track.
                                                site.await()
                                                val loaded = state.first { text -> !text.loading }
                                                if (loaded.subtitles?.original != null) false
                                                else !siteHasFiles || repository.load(version, allowPartial = true).original == null
                                            }, onVerification = { verification = true })
                                        }
                                    }
                                    if (verification) "$summary · YAAS 需要验证，可手动导入 ZIP" else summary
                                }
                                val message = "${site.await()} · ${packs.await()}"
                                ensureActive()
                                if (force) reload.update { it + 1 }
                                packMessage.value = message
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            packMessage.value = "抓取失败，请重试或导入 ZIP 字幕包。"
                        }
                    }
            }
            scope.launch {
                val attachments = if (work == null) flowOf(Unit) else combine(
                    backend.library.assets(work).distinctUntilChanged(),
                    backend.online.assets(work).distinctUntilChanged(),
                ) { _, _ -> Unit }
                reload.collectLatest {
                    // A replacement ZIP may change cues without changing any filenames.
                    combine(backend.subtitles.sources(version),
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

        private suspend fun result(source: String, unit: String, fetch: suspend () -> Int?): String = try {
            fetch()?.let { "$source $it $unit" } ?: "$source 缺少作品编号"
        } catch (e: CancellationException) { throw e }
        catch (e: PackLookupFailure) { "$source ${e.reason}" }
        catch (_: Exception) { "$source 抓取失败" }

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
