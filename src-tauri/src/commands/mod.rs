use crate::db::Database;
use crate::db::bulk_library::{BulkAction, BulkReport};
use crate::db::smart_collections::{CollectionFilters, SmartCollection};
use crate::domain::*;
use crate::providers::{AsmrOneProvider, OnlineFilter, ProviderTag, ProviderWork};
use crate::services::download::DownloadService;
use crate::services::library::LibraryService;
use crate::services::playback::PlaybackService;
use crate::services::playback::external_lyrics::LyricsSyncStatus;
use crate::services::session::SessionService;
use crate::services::updater::{UpdateService, UpdateSnapshot};
use tauri::{AppHandle, Emitter, Manager, State};
pub mod recognition;
pub mod device_sync;
pub mod playlists;
pub mod immersion;

pub struct AppState {
    pub device_sync: crate::services::device_sync::SyncService,
    pub window_placement: crate::services::window_placement::WindowPlacementService,
    pub subtitle_tasks: crate::services::subtitle_tasks::SubtitleTaskService,
    pub recognition: crate::services::recognition::RecognitionService,
    pub db: Database,
    pub library: LibraryService,
    pub provider: AsmrOneProvider,
    pub playback: PlaybackService,
    pub downloads: DownloadService,
    pub session: SessionService,
    pub updater: UpdateService,
    pub desktop_lyrics: crate::services::desktop_lyrics::DesktopLyricsService,
    pub island: crate::services::island::IslandService,
}

#[tauri::command]
pub fn get_island_preferences(state: State<'_, AppState>) -> AppResult<crate::services::island::IslandPreferences> { state.island.preferences() }

#[tauri::command]
pub async fn set_island_preferences(state: State<'_, AppState>, compact_scale: Option<f64>, expanded_scale: Option<f64>, monitor_id: Option<String>, font_size: Option<u8>, font_weight: Option<u16>, subtitle_preference: Option<crate::services::island::IslandSubtitlePreference>, expand_mode: Option<crate::services::island::IslandExpandMode>) -> AppResult<crate::services::island::IslandPreferences> { state.island.set_preferences(compact_scale, expanded_scale, monitor_id, font_size, font_weight, subtitle_preference, expand_mode) }

#[tauri::command]
pub async fn island_set_form(state: State<'_, AppState>, form: crate::services::island::IslandForm, animate: Option<bool>, compact_width: Option<f64>) -> AppResult<crate::services::island::IslandLayout> {
    let island = state.island.clone();
    tokio::task::spawn_blocking(move || island.layout_form(form, animate.unwrap_or(true), compact_width)).await
        .map_err(|e| AppError::new(ErrorCode::InternalError, format!("灵动岛过渡失败：{e}")))?
}

#[tauri::command]
pub async fn island_settle_layout(state: State<'_, AppState>, revision: u64) -> AppResult<()> { state.island.settle(revision) }

#[tauri::command]
pub async fn island_layout_ready(state: State<'_, AppState>, revision: u64) -> AppResult<()> { state.island.layout_ready(revision) }

#[tauri::command]
pub async fn island_save_current_position(state: State<'_, AppState>) -> AppResult<()> { state.island.save_position() }

#[tauri::command]
pub async fn island_reset_position(state: State<'_, AppState>) -> AppResult<crate::services::island::IslandLayout> {
    let island = state.island.clone();
    tokio::task::spawn_blocking(move || island.reset_position()).await
        .map_err(|e| AppError::new(ErrorCode::InternalError, format!("恢复灵动岛位置失败：{e}")))?
}

#[tauri::command]
pub fn get_release_history(state: State<'_, AppState>) -> AppResult<crate::services::release_history::ReleaseHistory> { state.updater.history.snapshot() }

#[tauri::command]
pub async fn refresh_release_history(state: State<'_, AppState>) -> AppResult<crate::services::release_history::ReleaseHistory> { state.updater.history.refresh().await }

#[tauri::command]
pub fn claim_upgrade_notice(state: State<'_, AppState>, version: String) -> AppResult<bool> { state.updater.history.claim_notice(&version) }

#[tauri::command]
pub fn get_update_snapshot(state: State<'_, AppState>) -> UpdateSnapshot { state.updater.snapshot() }

#[tauri::command]
pub async fn check_for_updates(state: State<'_, AppState>) -> AppResult<UpdateSnapshot> { state.updater.check(true).await }

#[tauri::command]
pub fn set_update_auto_check(state: State<'_, AppState>, enabled: bool) -> AppResult<UpdateSnapshot> { state.updater.set_auto_check(enabled) }

#[tauri::command]
pub async fn download_update(state: State<'_, AppState>) -> AppResult<UpdateSnapshot> { state.updater.download().await }

#[tauri::command]
pub fn cancel_update_download(state: State<'_, AppState>) -> UpdateSnapshot { state.updater.cancel_download() }

#[tauri::command]
pub async fn dismiss_update(state: State<'_, AppState>, skip: bool) -> AppResult<UpdateSnapshot> { state.updater.dismiss(skip).await }

#[tauri::command]
pub async fn install_update(state: State<'_, AppState>) -> AppResult<UpdateSnapshot> { state.updater.install(&state.playback).await }

#[tauri::command]
pub fn open_release_page() -> AppResult<()> {
    open_update_link(crate::services::updater::RELEASES_URL.to_owned())
}

#[tauri::command]
pub fn open_update_link(url: String) -> AppResult<()> {
    let url = crate::services::updater::validate_web_link(&url)?;
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        std::process::Command::new("explorer.exe")
            .arg(url.as_str()).creation_flags(0x08000000).spawn()?;
    }
    Ok(())
}

#[tauri::command]
pub async fn list_works(
    state: State<'_, AppState>,
    filter: String,
    search: Option<String>,
) -> AppResult<Vec<WorkSummary>> {
    let db = state.db.clone();
    tokio::task::spawn_blocking(move || db.list_works(&filter, search.as_deref()))
        .await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub fn clear_recent_works(state: State<'_, AppState>) -> AppResult<()> {
    state.db.clear_recent_works()?;
    state.playback.notify_affinity("");
    Ok(())
}

#[tauri::command]
pub async fn preview_library_batch(state: State<'_, AppState>, work_ids: Vec<String>, action: BulkAction) -> AppResult<BulkReport> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.preview_library_batch(work_ids, action)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}
#[tauri::command]
pub async fn execute_library_batch(state: State<'_, AppState>, id: String, retry_ids: Option<Vec<String>>) -> AppResult<BulkReport> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.execute_library_batch(&id, retry_ids)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}
#[tauri::command]
pub async fn undo_library_batch(state: State<'_, AppState>, id: String) -> AppResult<BulkReport> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.undo_library_batch(&id)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}
#[tauri::command]
pub fn latest_library_batch(state: State<'_, AppState>) -> AppResult<Option<BulkReport>> { state.db.latest_library_batch() }

#[tauri::command]
pub async fn get_work_detail(state: State<'_, AppState>, work_id: String) -> AppResult<WorkDetailDto> {
    state.provider.library_work_detail(&work_id).await
}

#[tauri::command]
pub fn list_smart_collections(state: State<'_, AppState>) -> AppResult<Vec<SmartCollection>> {
    state.db.list_smart_collections()
}

#[tauri::command]
pub fn save_smart_collection(state: State<'_, AppState>, id: Option<String>, name: String, filters: CollectionFilters) -> AppResult<SmartCollection> {
    state.db.save_smart_collection(id.as_deref(), &name, &filters)
}

#[tauri::command]
pub fn remove_smart_collection(state: State<'_, AppState>, id: String) -> AppResult<()> {
    state.db.remove_smart_collection(&id)
}

#[tauri::command]
pub async fn query_smart_collection(state: State<'_, AppState>, filters: CollectionFilters) -> AppResult<Vec<WorkSummary>> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.query_smart_collection(&filters)).await
        .map_err(|e| AppError::new(ErrorCode::InternalError, format!("集合查询失败：{e}")))?
}

#[tauri::command]
pub fn toggle_favorite(state: State<'_, AppState>, work_id: String) -> AppResult<bool> {
    let result = state.db.toggle_favorite(&work_id)?;
    state.playback.notify_affinity(&work_id);
    Ok(result)
}

#[tauri::command]
pub fn toggle_collected(state: State<'_, AppState>, work_id: String) -> AppResult<bool> {
    let result = state.db.toggle_collected(&work_id)?;
    state.playback.notify_affinity(&work_id);
    Ok(result)
}

#[tauri::command]
pub fn get_media_affinity(state: State<'_, AppState>, version_id: String) -> AppResult<crate::db::affinity::MediaAffinity> { state.db.media_affinity(&version_id) }

#[tauri::command]
pub fn toggle_version_favorite(state: State<'_, AppState>, version_id: String) -> AppResult<crate::db::affinity::MediaAffinity> {
    let result = state.db.toggle_version_favorite(&version_id)?;
    state.playback.notify_affinity(&result.work_id);
    Ok(result)
}

#[tauri::command]
pub fn set_work_override(
    state: State<'_, AppState>,
    work_id: String,
    field: String,
    override_mode: String,
    value_text: Option<String>,
) -> AppResult<WorkDetailDto> {
    state
        .db
        .set_work_override(&work_id, &field, &override_mode, value_text.as_deref())?;
    state.playback.notify_affinity(&work_id);
    state.db.get_work_detail(&work_id)
}

#[tauri::command]
pub fn reset_work_override(
    state: State<'_, AppState>,
    work_id: String,
    field: String,
) -> AppResult<WorkDetailDto> {
    state.db.reset_work_override(&work_id, &field)?;
    state.playback.notify_affinity(&work_id);
    state.db.get_work_detail(&work_id)
}

#[tauri::command]
pub fn list_library_roots(state: State<'_, AppState>) -> AppResult<Vec<LibraryRootDto>> {
    state.library.list_roots()
}

#[tauri::command]
pub async fn remove_library_root(state: State<'_, AppState>, root_id: String) -> AppResult<()> {
    let library = state.library.clone();
    tokio::task::spawn_blocking(move || library.remove_root(&root_id))
        .await
        .map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))??;
    // One invalidation for the whole root, avoiding one list reload per work.
    state.playback.notify_affinity("");
    state.playback.emit_snapshot();
    Ok(())
}

#[tauri::command]
pub fn preview_import(
    state: State<'_, AppState>,
    root_path: String,
    root_mode: String,
) -> AppResult<ImportPreviewDto> {
    state.library.preview_import(&root_path, &root_mode)
}

#[tauri::command]
pub fn preview_smart_import(
    state: State<'_, AppState>,
    selected_path: String,
    shift_level: Option<i32>,
) -> AppResult<ImportPreviewDto> {
    state
        .library
        .preview_smart_import(&selected_path, shift_level.unwrap_or(0))
}

#[tauri::command]
pub async fn scan_and_import(
    state: State<'_, AppState>,
    root_path: String,
    root_mode: String,
    selected_candidates: Option<Vec<(String, String)>>,
) -> AppResult<ScanReportDto> {
    let lib = state.library.clone();
    let report = tokio::task::spawn_blocking(move || {
        lib.scan_and_import(&root_path, &root_mode, selected_candidates)
    })
    .await
    .map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))??;

    enrich_import(&state.provider, &state.playback, &report);

    Ok(report)
}

pub(crate) fn enrich_import(provider: &AsmrOneProvider, playback: &PlaybackService, report: &ScanReportDto) {
    if report.canceled || report.works_added + report.works_updated == 0 { return; }
    let root = report.root_id.clone();
    let provider = provider.clone();
    let playback = playback.clone();
    tauri::async_runtime::spawn(async move {
        provider.auto_enrich_local_works(Some(&root), || playback.notify_affinity("")).await;
    });
}

#[tauri::command]
pub fn get_scan_task(state: State<'_, AppState>) -> serde_json::Value { state.library.task_snapshot() }

#[tauri::command]
pub fn cancel_scan(state: State<'_, AppState>) -> AppResult<()> {
    state.library.cancel_scan();
    Ok(())
}

#[tauri::command]
pub fn relocate_library_root(
    state: State<'_, AppState>,
    root_id: String,
    new_path: String,
) -> AppResult<LibraryRootDto> {
    state.library.relocate_root(&root_id, &new_path)
}

#[tauri::command]
pub async fn open_online_work(
    state: State<'_, AppState>,
    work_id_or_rj: String,
    for_detail: Option<bool>,
) -> AppResult<WorkDetailDto> {
    if for_detail.unwrap_or(false) {
        return state.provider.open_online_work_for_detail(&work_id_or_rj).await;
    }
    state.provider.open_online_work(&work_id_or_rj).await
}

#[tauri::command]
pub async fn sync_work_from_asmr_one(
    state: State<'_, AppState>,
    work_id: String,
    rj_or_id: Option<String>,
    prefer_online_cover: Option<bool>,
) -> AppResult<WorkDetailDto> {
    let detail = state.provider.sync_work_from_asmr_one(
            &work_id,
            rj_or_id.as_deref(),
            prefer_online_cover.unwrap_or(false),
        )
        .await?;
    state.playback.notify_affinity(&work_id);
    Ok(detail)
}

#[tauri::command]
pub async fn browse_online_works(
    state: State<'_, AppState>,
    page: u32,
    order: String,
    sort: String,
    subtitle_only: bool,
) -> AppResult<Page<ProviderWork>> {
    state
        .provider
        .browse_works(page, &order, &sort, subtitle_only)
        .await
}

#[tauri::command]
pub async fn list_online_tags(state: State<'_, AppState>) -> AppResult<Vec<ProviderTag>> {
    state.provider.list_tags().await
}

#[tauri::command]
pub async fn search_online_works(
    state: State<'_, AppState>,
    keyword: String,
    page: u32,
    order: String,
    sort: String,
    subtitle_only: bool,
    filters: Option<Vec<OnlineFilter>>,
) -> AppResult<Page<ProviderWork>> {
    state
        .provider
        .search_filtered_works(&keyword, &filters.unwrap_or_default(), page, &order, &sort, subtitle_only)
        .await
}

#[tauri::command]
pub fn get_playback_snapshot(state: State<'_, AppState>) -> AppResult<PlaybackSnapshot> {
    state.playback.get_snapshot()
}

#[tauri::command]
pub async fn play_version(
    state: State<'_, AppState>,
    version_id: String,
    preferred_source_id: Option<String>,
) -> AppResult<PlaybackSnapshot> {
    state.playback.play(&version_id, preferred_source_id).await
}

#[tauri::command]
pub async fn play_work(
    state: State<'_, AppState>,
    work_id: String,
    group_path: Option<String>,
    from_start: Option<bool>,
) -> AppResult<PlaybackSnapshot> {
    state.playback.play_work(&work_id, group_path, from_start.unwrap_or(false)).await
}

#[tauri::command]
pub async fn play_directory_group(
    state: State<'_, AppState>,
    work_id: String,
    group_path: String,
    start_version_id: Option<String>,
    from_start: Option<bool>,
) -> AppResult<PlaybackSnapshot> {
    state.playback.play_directory_group(
        &work_id, &group_path, start_version_id, from_start.unwrap_or(false),
    ).await
}

#[tauri::command]
pub async fn play_favorites_queue(
    state: State<'_, AppState>,
    work_ids: Option<Vec<String>>,
) -> AppResult<PlaybackSnapshot> {
    state.playback.play_favorites_queue(work_ids).await
}

#[tauri::command]
pub async fn toggle_pause(state: State<'_, AppState>) -> AppResult<PlaybackSnapshot> {
    state.playback.toggle_pause().await
}

#[tauri::command]
pub async fn seek_ms(state: State<'_, AppState>, position_ms: i64) -> AppResult<PlaybackSnapshot> {
    state.playback.seek_ms(position_ms).await
}

#[tauri::command]
pub async fn set_volume(state: State<'_, AppState>, volume: f64) -> AppResult<PlaybackSnapshot> {
    state.playback.set_volume(volume).await
}

#[tauri::command]
pub fn set_loop_mode(state: State<'_, AppState>, loop_mode: String) -> AppResult<PlaybackSnapshot> {
    state.playback.set_loop_mode(&loop_mode)
}

#[tauri::command]
pub async fn step_queue(state: State<'_, AppState>, delta: isize) -> AppResult<PlaybackSnapshot> {
    state.playback.step_queue(delta).await
}

#[tauri::command]
pub fn append_to_queue(
    state: State<'_, AppState>,
    version_id: String,
    preferred_source_id: Option<String>,
) -> AppResult<PlaybackSnapshot> {
    state
        .db
        .append_queue_items(&[(version_id, preferred_source_id)])?;
    state.playback.emit_snapshot();
    state.playback.get_snapshot()
}

#[tauri::command]
pub async fn append_works_to_queue(state: State<'_, AppState>, work_ids: Vec<String>) -> AppResult<PlaybackSnapshot> {
    state.playback.append_works_to_queue(work_ids).await
}

#[tauri::command]
pub fn remove_from_queue(
    state: State<'_, AppState>,
    queue_item_id: String,
) -> AppResult<PlaybackSnapshot> {
    state.db.remove_queue_item(&queue_item_id)?;
    state.playback.emit_snapshot();
    state.playback.get_snapshot()
}

#[tauri::command]
pub fn move_in_queue(
    state: State<'_, AppState>,
    queue_item_id: String,
    target_index: usize,
) -> AppResult<PlaybackSnapshot> {
    state.db.move_queue_item(&queue_item_id, target_index)?;
    state.playback.emit_snapshot();
    state.playback.get_snapshot()
}

#[tauri::command]
pub fn clear_queue(state: State<'_, AppState>) -> AppResult<PlaybackSnapshot> {
    state.db.clear_queue_items()?;
    state.playback.on_queue_cleared();
    state.playback.get_snapshot()
}

#[tauri::command]
pub async fn list_queue_plans(state: State<'_, AppState>) -> AppResult<Vec<QueuePlanDto>> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.list_queue_plans()).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn save_queue_plan(state: State<'_, AppState>, name: String) -> AppResult<QueuePlanDto> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.save_queue_plan(&name)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn rename_queue_plan(state: State<'_, AppState>, plan_id: String, name: String) -> AppResult<QueuePlanDto> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.rename_queue_plan(&plan_id, &name)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn preview_queue_plan(state: State<'_, AppState>, plan_id: String) -> AppResult<QueuePlanPreviewDto> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.preview_queue_plan(&plan_id)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn apply_queue_plan(state: State<'_, AppState>, request: ApplyQueuePlanRequest) -> AppResult<PlaybackSnapshot> {
    let playback = state.playback.clone();
    tauri::async_runtime::spawn_blocking(move || playback.apply_queue_plan(&request)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn restart_player_engine(state: State<'_, AppState>) -> AppResult<PlaybackSnapshot> {
    state.playback.restart_engine().await
}

#[tauri::command]
pub fn get_engine_maintenance(state: State<'_, AppState>) -> crate::services::engine_maintenance::EngineMaintenanceSettings {
    state.playback.engine_maintenance_settings()
}

#[tauri::command]
pub fn set_engine_maintenance(state: State<'_, AppState>, settings: crate::services::engine_maintenance::EngineMaintenanceSettings) -> AppResult<crate::services::engine_maintenance::EngineMaintenanceSettings> {
    state.playback.set_engine_maintenance_settings(settings)
}

#[tauri::command]
pub fn set_sleep_timer(
    state: State<'_, AppState>,
    mode: String,
    minutes: Option<u32>,
    fade_out_seconds: Option<i64>,
) -> AppResult<PlaybackSnapshot> {
    state
        .playback
        .set_sleep_timer_with_fade(&mode, minutes, fade_out_seconds)
}

#[tauri::command]
pub fn set_ab_loop(
    state: State<'_, AppState>,
    start_ms: i64,
    end_ms: i64,
    label: Option<String>,
    save_to_db: bool,
) -> AppResult<PlaybackSnapshot> {
    state
        .playback
        .set_active_ab_loop(start_ms, end_ms, label, save_to_db)
}

#[tauri::command]
pub fn clear_ab_loop(state: State<'_, AppState>) -> AppResult<PlaybackSnapshot> {
    state.playback.clear_active_ab_loop()
}

#[tauri::command]
pub fn list_ab_loops(state: State<'_, AppState>, version_id: String) -> AppResult<Vec<AbLoopDto>> {
    state.db.list_ab_loops(&version_id)
}

#[tauri::command]
pub fn delete_ab_loop(state: State<'_, AppState>, loop_id: String) -> AppResult<()> {
    state.db.delete_ab_loop(&loop_id)
}

#[tauri::command]
pub async fn list_bookmarks(
    state: State<'_, AppState>,
    work_id: Option<String>,
    version_id: Option<String>,
) -> AppResult<Vec<BookmarkDto>> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.list_bookmarks(work_id.as_deref(), version_id.as_deref()))
        .await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn add_bookmark(
    state: State<'_, AppState>,
    version_id: String,
    position_ms: i64,
    note: String,
    tags: Option<Vec<String>>,
) -> AppResult<BookmarkDto> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.add_bookmark_note(&version_id, position_ms, &note, &tags.unwrap_or_default()))
        .await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub fn update_bookmark(
    state: State<'_, AppState>,
    bookmark_id: String,
    note: String,
    tags: Option<Vec<String>>,
) -> AppResult<()> {
    state.db.update_bookmark_note(&bookmark_id, &note, tags.as_deref())
}

#[tauri::command]
pub async fn search_bookmarks(state: State<'_, AppState>, work_id: Option<String>, version_id: Option<String>, query: String, offset: usize) -> AppResult<BookmarkSearchPage> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.search_bookmarks(work_id.as_deref(),version_id.as_deref(),&query,offset)).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}

#[tauri::command]
pub async fn play_bookmark(state: State<'_, AppState>, bookmark_id: String) -> AppResult<PlaybackSnapshot> {
    state.playback.play_bookmark(&bookmark_id).await
}

#[tauri::command]
pub async fn export_bookmark_notes(state: State<'_, AppState>, target_path: Option<String>) -> AppResult<BookmarkBundle> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let bundle = db.export_bookmark_notes()?;
        if let Some(path) = target_path {
            if !path.to_lowercase().ends_with(".json") { return Err(AppError::new(ErrorCode::InvalidInput,"请选择 .json 标记备份文件")); }
            let bytes = serde_json::to_vec_pretty(&bundle).map_err(|_| AppError::new(ErrorCode::InternalError,"标记备份编码失败"))?;
            std::fs::write(path,bytes)?;
        }
        Ok(bundle)
    }).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}

#[tauri::command]
pub async fn restore_bookmark_notes(state: State<'_, AppState>, bundle: BookmarkBundle, apply: bool) -> AppResult<BookmarkRestoreReport> {
    let db = state.db.clone();
    tauri::async_runtime::spawn_blocking(move || db.restore_bookmark_notes(&bundle,apply)).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}

#[tauri::command]
pub fn delete_bookmark(state: State<'_, AppState>, bookmark_id: String) -> AppResult<()> {
    state.db.delete_bookmark(&bookmark_id)
}

#[tauri::command]
pub async fn load_subtitle_cues(
    state: State<'_, AppState>,
    attachment_id: String,
    version_id: Option<String>,
) -> AppResult<Vec<SubtitleCueDto>> {
    let (generation, current, expected, _) = state.playback.subtitle_context();
    let _ = state
        .provider
        .ensure_online_subtitle_cached(&attachment_id)
        .await;
    let mut cues = state.library.load_subtitle_cues(&attachment_id)?;
    if let Some(current) = current.filter(|id| version_id.as_ref().map(|v| v == id).unwrap_or(true)) {
        cues = state.db.subtitle_overlay(&current, cues);
        state.playback.publish_generated_subtitles(&current, generation, &expected, cues.clone());
    }
    Ok(cues)
}

#[tauri::command]
pub async fn auto_match_subtitle_for_version(
    state: State<'_, AppState>,
    version_id: String,
) -> AppResult<Option<AutoMatchedSubtitleDto>> {
    let (generation, _, expected, _) = state.playback.subtitle_context();
    let Some(mut attachment) = state.library.find_best_subtitle_for_version(&version_id)? else {
        state.playback.publish_generated_subtitles(&version_id, generation, &expected, state.db.subtitle_overlay(&version_id, Vec::new()));
        return Ok(None);
    };
    if let Ok(cached_path) = state
        .provider
        .ensure_online_subtitle_cached(&attachment.id)
        .await
    {
        attachment.absolute_path = Some(cached_path);
        attachment.availability = "ready".into();
    }
    match state.library.load_subtitle_cues(&attachment.id) {
        Ok(cues) => {
            let cues = state.db.subtitle_overlay(&version_id, cues);
            state.playback.publish_generated_subtitles(&version_id, generation, &expected, cues.clone());
            Ok(Some(AutoMatchedSubtitleDto { attachment, cues }))
        }
        Err(_) => Ok(None),
    }
}

#[tauri::command]
pub fn bind_subtitle_to_version(
    state: State<'_, AppState>,
    attachment_id: String,
    version_id: Option<String>,
    offset_ms: i64,
) -> AppResult<()> {
    state
        .library
        .bind_subtitle_to_version(&attachment_id, version_id.as_deref(), offset_ms)?;
    if let Some(ref vid) = version_id {
        if let Ok(cues) = state.library.load_subtitle_cues(&attachment_id) {
            state
                .playback
                .set_active_subtitle_cues_for_version(Some(vid), cues);
        }
    } else {
        state
            .playback
            .set_active_subtitle_cues_for_version(None, Vec::new());
    }
    Ok(())
}

#[derive(serde::Serialize)]
pub struct SubtitleFetchResult {
    detail: WorkDetailDto,
    message: String,
}

#[tauri::command]
pub async fn fetch_online_subtitles_for_work(
    state: State<'_, AppState>,
    work_id: String,
    rj_or_id: Option<String>,
) -> AppResult<SubtitleFetchResult> {
    use crate::services::subtitle_packs;
    let (generation, current, expected, _) = state.playback.subtitle_context();
    let db = state.db.clone();
    let work = work_id.clone();
    let input = rj_or_id.clone();
    let library = state.library.clone();
    let local_work = work.clone();
    let task = tauri::async_runtime::spawn_blocking(move || library.auto_pair_subtitles_for_work(&local_work));
    let site = state.provider.fetch_online_subtitles_for_work(&work_id, rj_or_id.as_deref()).await;
    let local = task.await.map_err(|_| AppError::new(ErrorCode::InternalError, "扫描字幕失败"))?;
    let packs = tauri::async_runtime::spawn_blocking(move || subtitle_packs::fetch_work(&db, &work, input.as_deref()))
        .await.map_err(|_| AppError::new(ErrorCode::InternalError, "抓取字幕包失败"))?;
    let detail = state.db.get_work_detail(&work_id)?;
    let local = match local {
        Ok(_) => {
            let count = detail.attachments.iter().filter(|a| a.attachment_type == "subtitle"
                && a.remote_file_id.is_none() && a.availability == "available").count();
            format!("本地 {count} 个文件")
        }
        Err(_) => "本地扫描失败".into(),
    };
    let site = match site {
        Ok(n) => format!("ASMR.one {n} 个文件"),
        Err(e) if matches!(e.code, ErrorCode::InvalidInput) => "ASMR.one 缺少有效编号".into(),
        Err(_) => "ASMR.one 抓取失败".into(),
    };
    let packs = match packs {
        Ok(Some(r)) => format!("可用字幕包 {} 个{}", r.count, if r.verification { " · YAAS 需要验证，可手动导入 ZIP" } else { "" }),
        Ok(None) => "字幕包缺少作品编号".into(),
        Err(e) if matches!(e.code, ErrorCode::InvalidInput) => e.message,
        Err(_) => "字幕包抓取失败".into(),
    };
    if let Some(version) = current.filter(|v| detail.tracks.iter().flat_map(|t| &t.versions).any(|item| item.id == *v)
        && state.playback.current_version_for_generation(generation).as_ref() == Some(v)) {
        let best = state.library.find_best_subtitle_for_version(&version)?;
        let upgrade = best.as_ref().is_some_and(|item| item.id.starts_with("pack:official:")
            || item.id.starts_with("pack:manual:") || item.id.starts_with("pack:arctic:")
            || item.id.starts_with("pack:fenghua:"));
        let cues = best
            .filter(|_| expected.is_empty() || upgrade)
            .and_then(|a| state.library.load_subtitle_cues(&a.id).ok())
            .filter(|c| !c.is_empty())
            .or_else(|| expected.is_empty().then(|| subtitle_packs::fallback_cues(&state.db, &version)).flatten());
        if let Some(cues) = cues {
            state.playback.publish_generated_subtitles(&version, generation, &expected,
                state.db.subtitle_overlay(&version, cues));
        }
    }
    Ok(SubtitleFetchResult { detail, message: format!("{local} · {site} · {packs}") })
}

#[tauri::command]
pub fn analyze_track_acoustics(
    state: State<'_, AppState>,
    version_id: String,
) -> AppResult<TrackAcousticMetricsDto> {
    state.library.analyze_track_acoustics(&version_id)
}

#[tauri::command]
pub fn preview_download(
    state: State<'_, AppState>,
    work_id: String,
    source_ids: Option<Vec<String>>,
) -> AppResult<DownloadPreviewDto> {
    state.downloads.preview_download(&work_id, source_ids)
}

#[tauri::command]
pub async fn prepare_work_download(
    state: State<'_, AppState>,
    work_id: String,
    rj_or_id: Option<String>,
) -> AppResult<DownloadPreviewDto> {
    state
        .provider
        .ensure_work_download_files(&work_id, rj_or_id.as_deref())
        .await?;
    state.downloads.preview_download(&work_id, None)
}

#[tauri::command]
pub async fn delete_work_from_library(
    state: State<'_, AppState>,
    work_id: String,
    delete_downloaded_files: Option<bool>,
) -> AppResult<PlaybackSnapshot> {
    if delete_downloaded_files.unwrap_or(false) {
        let _ = state.downloads.delete_downloaded_files_for_work(&work_id);
    } else {
        let _ = state.downloads.cancel_all_tasks_for_work(&work_id);
    }
    state.playback.stop_if_playing_work(&work_id).await;
    state.db.delete_work(&work_id)?;
    state.playback.emit_snapshot();
    state.playback.get_snapshot()
}

#[tauri::command]
pub fn delete_work_downloaded_files(
    state: State<'_, AppState>,
    work_id: String,
) -> AppResult<WorkDetailDto> {
    state.downloads.delete_downloaded_files_for_work(&work_id)?;
    state.db.get_work_detail(&work_id)
}

#[tauri::command]
pub fn enqueue_downloads(
    state: State<'_, AppState>,
    work_id: String,
    source_ids: Option<Vec<String>>,
) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.enqueue_downloads(&work_id, source_ids)
}

#[tauri::command]
pub fn get_download_policy(state: State<'_, AppState>) -> AppResult<serde_json::Value> {
    state.downloads.policy_status()
}

#[tauri::command]
pub fn set_download_policy(state: State<'_, AppState>, policy: crate::services::download::scheduling::DownloadPolicy) -> AppResult<serde_json::Value> {
    state.downloads.set_policy(policy)?;
    state.downloads.policy_status()
}

#[tauri::command]
pub fn set_download_priority(state: State<'_, AppState>, task_id: String, priority: i32) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.set_priority(&task_id, priority)
}

#[tauri::command]
pub fn list_download_tasks(state: State<'_, AppState>) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.list_tasks()
}

#[tauri::command]
pub async fn open_download_directory(state: State<'_, AppState>) -> AppResult<()> {
    let downloads = state.downloads.clone();
    tokio::task::spawn_blocking(move || downloads.open_download_directory()).await
        .map_err(|e| AppError::new(ErrorCode::InternalError, format!("无法打开下载目录：{e}")))?
}

#[tauri::command]
pub fn pause_download_task(
    state: State<'_, AppState>,
    task_id: String,
) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.pause_task(&task_id)
}

#[tauri::command]
pub fn resume_download_task(
    state: State<'_, AppState>,
    task_id: String,
) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.resume_task(&task_id)
}

#[tauri::command]
pub fn cancel_download_task(
    state: State<'_, AppState>,
    task_id: String,
) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.cancel_task(&task_id)
}

#[tauri::command]
pub fn resume_all_download_tasks(state: State<'_, AppState>) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.resume_all_tasks()
}
#[tauri::command]
pub fn pause_all_download_tasks(state: State<'_, AppState>) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.pause_all_tasks()
}
#[tauri::command]
pub fn cancel_all_download_tasks(state: State<'_, AppState>) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.cancel_all_tasks()
}

#[tauri::command]
pub fn clear_completed_download_tasks(state: State<'_, AppState>) -> AppResult<Vec<DownloadTaskDto>> {
    state.downloads.clear_completed_tasks()
}

#[tauri::command]
pub fn associate_works(
    state: State<'_, AppState>,
    local_work_id: String,
    online_work_id: String,
) -> AppResult<String> {
    state.db.associate_works(&local_work_id, &online_work_id)
}

#[tauri::command]
pub fn associate_versions(
    state: State<'_, AppState>,
    target_version_id: String,
    source_version_id: String,
) -> AppResult<String> {
    state
        .db
        .associate_versions(&target_version_id, &source_version_id)
}

#[tauri::command]
pub fn undo_association(state: State<'_, AppState>, history_id: String) -> AppResult<()> {
    state.db.undo_association(&history_id)
}

#[tauri::command]
pub fn list_association_history(
    state: State<'_, AppState>,
) -> AppResult<Vec<AssociationHistoryDto>> {
    state.db.list_association_history()
}

#[tauri::command]
pub fn get_app_settings(state: State<'_, AppState>) -> AppResult<AppSettingsDto> {
    state.session.get_settings()
}

#[tauri::command]
pub async fn login_asmr_one(app: AppHandle, state: State<'_, AppState>, api_base: String, name: String, password: String) -> AppResult<AppSettingsDto> {
    state.provider.login_site_account(&api_base, &name, &password).await?;
    let settings = state.session.get_settings()?;
    let _ = app.emit("settings:updated", &settings);
    Ok(settings)
}

#[tauri::command]
pub fn logout_asmr_one(app: AppHandle, state: State<'_, AppState>, api_base: String) -> AppResult<AppSettingsDto> {
    state.provider.logout_site_account(&api_base)?;
    let settings = state.session.get_settings()?;
    let _ = app.emit("settings:updated", &settings);
    Ok(settings)
}

#[tauri::command]
pub async fn preview_asmr_one_library(state: State<'_, AppState>) -> AppResult<crate::providers::AccountLibraryPreview> {
    state.provider.preview_account_library().await
}

#[tauri::command]
pub async fn decide_asmr_one_library(
    app: AppHandle, state: State<'_, AppState>, id: String, accept: bool,
    keep_playlists: Option<bool>, selection: Option<crate::providers::AccountLibrarySelection>,
) -> AppResult<usize> {
    let provider = state.provider.clone();
    let keep_lists = keep_playlists.unwrap_or(false);
    let save_lists = selection.as_ref().map_or(keep_lists, |s| !s.playlist_ids.is_empty());
    let count = tauri::async_runtime::spawn_blocking(move || provider.apply_account_library(&id, accept, keep_lists, selection.as_ref()))
        .await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))??;
    if count > 0 { let _ = app.emit("library:affinity", ""); }
    if accept && save_lists { let _ = app.emit("playlists:updated", ()); }
    Ok(count)
}

#[tauri::command]
pub async fn work_playback_order(
    state: State<'_, AppState>,
    work_id: String,
    edits: Option<crate::services::work_order::WorkOrder>,
    save: Option<bool>,
) -> AppResult<crate::services::work_order::Preview> {
    crate::services::work_order::preview(&state.db, &work_id, edits, save.unwrap_or(false))
}

#[tauri::command]
pub fn get_file_preferences(state: State<'_, AppState>) -> AppResult<crate::services::file_preferences::FilePreferences> {
    crate::services::file_preferences::read(&state.db)
}

#[tauri::command]
pub fn set_file_preferences(state: State<'_, AppState>, preferences: crate::services::file_preferences::FilePreferences) -> AppResult<crate::services::file_preferences::FilePreferences> {
    crate::services::file_preferences::save(&state.db, preferences)
}

#[tauri::command]
pub fn get_theme_preset(state: State<'_, AppState>) -> AppResult<crate::services::theme::ThemePreset> {
    crate::services::theme::read(&state.db)
}

#[tauri::command]
pub fn set_theme_preset(app: AppHandle, state: State<'_, AppState>, preset: crate::services::theme::ThemePreset) -> AppResult<crate::services::theme::ThemePreset> {
    let saved = crate::services::theme::save(&state.db, preset)?;
    let _ = app.emit("theme:updated", saved);
    Ok(saved)
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct InterfaceScaleDto { scale: f64, system_scale: f64 }

#[tauri::command]
pub fn get_interface_scale(app: AppHandle, state: State<'_, AppState>) -> AppResult<InterfaceScaleDto> {
    let window = app.get_webview_window("main")
        .ok_or_else(|| AppError::new(ErrorCode::InternalError, "主窗口尚未创建"))?;
    Ok(InterfaceScaleDto {
        scale: crate::services::interface_scale::read(&state.db)?,
        system_scale: window.scale_factor().map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?,
    })
}

#[tauri::command]
pub fn set_interface_scale(app: AppHandle, state: State<'_, AppState>, scale: f64) -> AppResult<InterfaceScaleDto> {
    let window = app.get_webview_window("main")
        .ok_or_else(|| AppError::new(ErrorCode::InternalError, "主窗口尚未创建"))?;
    crate::services::interface_scale::save(&state.db, scale, |value| {
        window.set_zoom(value).map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))
    })?;
    get_interface_scale(app, state)
}

#[tauri::command]
pub fn get_window_maximized(window: tauri::WebviewWindow) -> AppResult<bool> {
    window.is_maximized().map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))
}

#[tauri::command]
pub fn get_shortcut_bindings(state: State<'_, AppState>) -> AppResult<crate::db::shortcuts::ShortcutBindings> {
    state.db.get_shortcut_bindings()
}

#[tauri::command]
pub fn save_shortcut_bindings(state: State<'_, AppState>, bindings: crate::db::shortcuts::ShortcutBindings) -> AppResult<crate::db::shortcuts::ShortcutBindings> {
    state.db.save_shortcut_bindings(bindings)
}

#[tauri::command]
pub async fn update_app_settings(
    app: AppHandle,
    state: State<'_, AppState>,
    download_dir: String,
    api_base_url: String,
    proxy_url: Option<String>,
    close_behavior: String,
    hardware_acceleration: Option<bool>,
    auth_token: Option<String>,
    audio_exclusive: Option<bool>,
    smtc_mode: Option<String>,
    realtime_watch_enabled: Option<bool>,
    webdav_url: Option<String>,
    nsfw_enabled: Option<bool>,
    island_fullscreen_avoidance: Option<bool>,
    island_edge_snap: Option<bool>,
    island_always_on_top: Option<bool>,
    island_scroll_volume: Option<bool>,
    island_toast_enabled: Option<bool>,
    island_toast_duration_sec: Option<f64>,
    island_privacy_mode: Option<bool>,
) -> AppResult<AppSettingsDto> {
    state.session.update_settings(
        &download_dir,
        &api_base_url,
        proxy_url,
        &close_behavior,
        hardware_acceleration,
        auth_token,
        None,
        smtc_mode,
        realtime_watch_enabled,
        webdav_url,
        nsfw_enabled,
        island_fullscreen_avoidance,
        island_edge_snap,
        island_always_on_top,
        island_scroll_volume,
        island_toast_enabled,
        island_toast_duration_sec,
        island_privacy_mode,
    )?;
    if let Some(exclusive) = audio_exclusive {
        if let Err(error) = state.playback.set_audio_exclusive(exclusive).await {
            if let Ok(settings) = state.session.get_settings() { let _ = app.emit("settings:updated", &settings); }
            return Err(error);
        }
    }
    let settings = state.session.get_settings()?;
    let _ = app.emit("settings:updated", &settings);
    Ok(settings)
}

#[tauri::command]
pub fn set_nsfw_enabled(app: AppHandle, state: State<'_, AppState>, enabled: bool) -> AppResult<bool> {
    state.provider.set_nsfw_enabled(enabled)?;
    if let Ok(settings) = state.session.get_settings() {
        let _ = app.emit("settings:updated", settings);
    }
    Ok(state.provider.nsfw_enabled())
}

#[tauri::command]
pub async fn sync_watched_roots_now(
    state: State<'_, AppState>,
) -> AppResult<Vec<ScanReportDto>> {
    let lib = state.library.clone();
    let reports = tokio::task::spawn_blocking(move || lib.poll_and_sync_watched_roots())
        .await
        .map_err(|e| AppError::new(ErrorCode::InternalError, format!("目录监听同步线程失败: {}", e)))??;
    for report in &reports { enrich_import(&state.provider, &state.playback, report); }
    Ok(reports)
}

#[tauri::command]
pub async fn get_storage_overview(state: State<'_, AppState>) -> AppResult<crate::services::storage::StorageOverview> {
    let storage = state.session.storage.clone();
    tokio::task::spawn_blocking(move || storage.overview()).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn preview_storage_cleanup(state: State<'_, AppState>, category: crate::services::storage::Category, ids: Vec<String>) -> AppResult<crate::services::storage::CleanupPreview> {
    let storage = state.session.storage.clone();
    tokio::task::spawn_blocking(move || storage.preview(category, ids)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub async fn execute_storage_cleanup(state: State<'_, AppState>, token: String) -> AppResult<crate::services::storage::CleanupResult> {
    let storage = state.session.storage.clone();
    tokio::task::spawn_blocking(move || storage.execute(&token)).await.map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}

#[tauri::command]
pub fn get_diagnostic_logs(state: State<'_, AppState>) -> AppResult<Vec<String>> {
    state.session.get_diagnostics()
}

#[tauri::command]
pub async fn preview_diagnostic_bundle(state: State<'_, AppState>) -> AppResult<crate::services::diagnostics::DiagnosticPreview> {
    let audio = tokio::time::timeout(std::time::Duration::from_secs(3), state.playback.get_audio_output()).await
        .unwrap_or_else(|_| Err(AppError::new(ErrorCode::MpvIpcError, "音频设备信息读取超时")));
    let diagnostics = state.session.diagnostics.clone();
    let playback = state.playback.clone();
    tokio::task::spawn_blocking(move || diagnostics.preview(audio, playback.get_snapshot())).await
        .map_err(|_| AppError::new(ErrorCode::InternalError, "生成诊断预览失败"))?
}

#[tauri::command]
pub async fn export_diagnostic_bundle(state: State<'_, AppState>, token: String, target_path: String) -> AppResult<()> {
    let diagnostics = state.session.diagnostics.clone();
    tokio::task::spawn_blocking(move || diagnostics.export(&token, std::path::Path::new(&target_path))).await
        .map_err(|_| AppError::new(ErrorCode::InternalError, "导出诊断包失败"))?
}

#[tauri::command]
pub fn export_user_backup(
    state: State<'_, AppState>,
    target_path: Option<String>,
) -> AppResult<UserBackupBundleDto> {
    let bundle = state.db.export_user_backup()?;
    if let Some(ref p) = target_path {
        let trimmed = p.trim();
        if !trimmed.is_empty() {
            let json_bytes = serde_json::to_vec_pretty(&bundle).map_err(|e| {
                AppError::new(
                    ErrorCode::InternalError,
                    format!("序列化用户备份失败: {}", e),
                )
            })?;
            crate::services::backup::write_export(std::path::Path::new(trimmed), &json_bytes)?;
        }
    }
    Ok(bundle)
}

#[tauri::command]
pub async fn get_backup_status(state: State<'_, AppState>) -> AppResult<crate::services::backup::BackupStatus> {
    let svc=state.session.backups.clone();tokio::task::spawn_blocking(move ||svc.status()).await.map_err(|e|AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn set_backup_policy(state: State<'_, AppState>, policy: crate::services::backup::BackupPolicy) -> AppResult<crate::services::backup::BackupStatus> {
    let svc=state.session.backups.clone();tokio::task::spawn_blocking(move ||svc.set_policy(policy)).await.map_err(|e|AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn create_user_backup(state: State<'_, AppState>) -> AppResult<crate::services::backup::BackupFile> {
    let svc=state.session.backups.clone();tokio::task::spawn_blocking(move ||svc.create(false)).await.map_err(|e|AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn preview_user_backup(state: State<'_, AppState>, raw: Option<String>, file_id: Option<String>, passphrase: Option<String>) -> AppResult<crate::services::backup::RestorePreview> {
    let svc=state.session.backups.clone();tokio::task::spawn_blocking(move ||svc.preview(raw,file_id,passphrase)).await.map_err(|e|AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn apply_user_backup(app: tauri::AppHandle, state: State<'_, AppState>, token: String, scopes: Vec<crate::services::backup::RestoreScope>) -> AppResult<crate::services::backup::RestoreResult> {
    let svc=state.session.backups.clone();
    let subtitle_tasks=state.subtitle_tasks.clone();
    let mut result=tokio::task::spawn_blocking(move || {
        if scopes.contains(&crate::services::backup::RestoreScope::Subtitles) {
            subtitle_tasks.with_idle(|| svc.restore(&token,scopes))
        } else { svc.restore(&token,scopes) }
    }).await.map_err(|e|AppError::new(ErrorCode::InternalError,e.to_string()))??;
    if result.report.playlists_restored > 0 { let _ = app.emit("playlists:updated", ()); }
    if result.report.subtitles_restored > 0 { state.subtitle_tasks.refresh_restored_subtitles(); }
    if result.dsp_changed {
        if let Err(e) = state.playback.reload_restored_dsp().await {
            state.db.append_log("WARN", &format!("备份已恢复，音效运行态刷新失败：{}", e.message));
            result.runtime_warning = Some("数据已恢复，但当前播放音效刷新失败，请重新选择音效预设。".into());
        }
    }
    state.playback.emit_snapshot();Ok(result)
}

#[tauri::command]
pub fn export_encrypted_sync_bundle(
    state: State<'_, AppState>,
    passphrase: String,
    target_path: Option<String>,
) -> AppResult<EncryptedSyncEnvelopeDto> {
    let bundle = state.db.export_user_backup()?;
    let env = encrypt_backup_bundle(&bundle, &passphrase)?;
    if let Some(ref p) = target_path {
        let trimmed = p.trim();
        if !trimmed.is_empty() {
            let json_bytes = serde_json::to_vec_pretty(&env).map_err(|e| {
                AppError::new(
                    ErrorCode::InternalError,
                    format!("序列化加密同步包失败: {}", e),
                )
            })?;
            crate::services::backup::write_export(std::path::Path::new(trimmed), &json_bytes)?;
        }
    }
    Ok(env)
}

#[tauri::command]
pub fn get_dsp_state(
    state: State<'_, AppState>,
    work_id: Option<String>,
) -> AppResult<DspStateDto> {
    state.playback.get_dsp_state(work_id)
}

#[tauri::command]
pub async fn update_dsp_config(
    state: State<'_, AppState>,
    config: DspConfigDto,
    preset_id: Option<String>,
) -> AppResult<DspStateDto> {
    state.playback.update_dsp_config(config, preset_id).await
}

#[tauri::command]
pub async fn apply_dsp_preset(
    state: State<'_, AppState>,
    preset_id: String,
) -> AppResult<DspStateDto> {
    state.playback.apply_dsp_preset(&preset_id).await
}

#[tauri::command]
pub async fn set_loudness_normalization(
    state: State<'_, AppState>, enabled: bool,
) -> AppResult<PlaybackSnapshot> {
    state.playback.set_loudness_normalization(enabled).await
}

#[tauri::command]
pub async fn set_track_normalization(
    state: State<'_, AppState>, enabled: bool,
) -> AppResult<PlaybackSnapshot> {
    state.playback.set_track_normalization(enabled).await
}

#[tauri::command]
pub async fn import_autoeq_text(
    state: State<'_, AppState>,
    text: String,
) -> AppResult<DspStateDto> {
    state.playback.import_autoeq_text(&text).await
}

#[tauri::command]
pub async fn clear_autoeq_bands(state: State<'_, AppState>) -> AppResult<DspStateDto> {
    state.playback.clear_autoeq_bands().await
}

#[tauri::command]
pub async fn save_custom_dsp_preset(
    state: State<'_, AppState>,
    name: String,
    description: String,
    config: DspConfigDto,
) -> AppResult<DspStateDto> {
    state
        .playback
        .save_custom_dsp_preset(&name, &description, config)
        .await
}

#[tauri::command]
pub async fn delete_custom_dsp_preset(
    state: State<'_, AppState>,
    preset_id: String,
) -> AppResult<DspStateDto> {
    state.playback.delete_custom_dsp_preset(&preset_id).await
}

#[tauri::command]
pub async fn set_work_dsp_override_enabled(
    state: State<'_, AppState>,
    work_id: String,
    enabled: bool,
) -> AppResult<DspStateDto> {
    state
        .playback
        .set_work_dsp_override_enabled(&work_id, enabled)
        .await
}

#[tauri::command]
pub async fn set_audio_exclusive(
    state: State<'_, AppState>,
    exclusive: bool,
) -> AppResult<PlaybackSnapshot> {
    state.playback.set_audio_exclusive(exclusive).await
}

#[tauri::command]
pub fn set_smtc_mode(
    state: State<'_, AppState>,
    mode: String,
) -> AppResult<PlaybackSnapshot> {
    state.playback.set_smtc_mode(&mode)
}

#[tauri::command]
pub fn get_smtc_display_state(state: State<'_, AppState>) -> AppResult<SmtcDisplayStateDto> {
    state.playback.get_smtc_display_state()
}

#[tauri::command]
pub async fn handle_smtc_action(
    state: State<'_, AppState>,
    action: String,
    seek_ms: Option<i64>,
) -> AppResult<PlaybackSnapshot> {
    state.playback.handle_smtc_action(&action, seek_ms).await
}

pub fn capture_and_save_window_placement(window: &tauri::WebviewWindow, _db: &Database) {
    window.app_handle().state::<AppState>().window_placement.capture(window);
}

pub fn restore_window_placement_from_db(window: &tauri::WebviewWindow, _db: &Database) {
    window.app_handle().state::<AppState>().window_placement.restore(window);
}

#[tauri::command]
pub fn window_set_mini_mode(
    window: tauri::WebviewWindow,
    state: State<'_, AppState>,
    mini_mode: bool,
    expanded_height: Option<bool>,
    always_on_top: Option<bool>,
) -> AppResult<bool> {
    state.window_placement.switch_mini_window(
        &window,
        mini_mode,
        expanded_height.unwrap_or(false),
        always_on_top.unwrap_or(mini_mode),
    ).map_err(|e| AppError::new(ErrorCode::InternalError, format!("切换迷你播放器失败：{e}")))?;
    Ok(mini_mode)
}

#[tauri::command]
pub fn window_minimize(window: tauri::WebviewWindow) -> AppResult<()> {
    let _ = window.minimize();
    Ok(())
}

#[tauri::command]
pub fn window_toggle_maximize(window: tauri::WebviewWindow, state: State<'_, AppState>) -> AppResult<bool> {
    let is_max = window.is_maximized().unwrap_or(false);
    if is_max {
        let _ = window.unmaximize();
        Ok(false)
    } else {
        state.window_placement.capture(&window);
        let _ = window.maximize();
        Ok(true)
    }
}

#[tauri::command]
pub fn window_set_always_on_top(
    window: tauri::WebviewWindow,
    always_on_top: bool,
) -> AppResult<bool> {
    window.set_always_on_top(always_on_top)
        .map_err(|e| AppError::new(ErrorCode::InternalError, format!("设置窗口置顶失败：{e}")))?;
    Ok(always_on_top)
}

#[tauri::command]
pub async fn window_close(
    window: tauri::WebviewWindow,
    state: State<'_, AppState>,
) -> AppResult<()> {
    capture_and_save_window_placement(&window, &state.db);
    let close_behavior = state
        .db
        .get_setting("close_behavior")
        .ok()
        .flatten()
        .unwrap_or_else(|| "minimize_to_tray".into());
    if close_behavior == "minimize_to_tray" {
        let _ = window.hide();
    } else {
        state.subtitle_tasks.shutdown();
        state.playback.shutdown().await;
        window.app_handle().exit(0);
    }
    Ok(())
}

const ISLAND_PLACEMENT_SETTING_KEY: &str = "island_placement_json";

#[tauri::command]
pub async fn window_toggle_island(
    state: State<'_, AppState>,
    open: Option<bool>,
) -> AppResult<bool> {
    state.island.show(open.unwrap_or(!state.island.is_open()))
}

#[tauri::command]
pub fn is_island_open(state: State<'_, AppState>) -> AppResult<bool> {
    Ok(state.island.is_open())
}

#[tauri::command]
pub fn island_set_size_and_position(
    app: AppHandle,
    width: f64,
    height: f64,
    x: Option<f64>,
    y: Option<f64>,
) -> AppResult<()> {
    use tauri::{LogicalPosition, LogicalSize, Position, Size};
    if let Some(win) = app.get_webview_window("island") {
        let _ = win.set_size(Size::Logical(LogicalSize::new(width, height)));
        if let (Some(px), Some(py)) = (x, y) {
            let _ = win.set_position(Position::Logical(LogicalPosition::new(px, py)));
        }
    }
    Ok(())
}

#[tauri::command]
pub fn island_focus_main_window(app: AppHandle) -> AppResult<()> {
    if let Some(main_win) = app.get_webview_window("main") {
        if main_win.is_minimized().unwrap_or(false) {
            let _ = main_win.unminimize();
        }
        let _ = main_win.show();
        let _ = main_win.set_focus();
    }
    Ok(())
}

#[tauri::command]
pub fn island_set_always_on_top(
    app: AppHandle,
    state: State<'_, AppState>,
    always_on_top: bool,
) -> AppResult<bool> {
    if let Some(win) = app.get_webview_window("island") {
        let _ = win.set_always_on_top(always_on_top);
    }
    let _ = state.db.set_setting(
        "island_always_on_top",
        if always_on_top { "true" } else { "false" },
    );
    let _ = app.emit("island:always_on_top_changed", always_on_top);
    if let Ok(settings) = state.session.get_settings() { let _ = app.emit("settings:updated", settings); }
    Ok(always_on_top)
}

#[tauri::command]
pub fn island_save_placement(state: State<'_, AppState>, x: i32, y: i32) -> AppResult<()> {
    let placement = IslandPlacementDto { x, y };
    if let Ok(raw) = serde_json::to_string(&placement) {
        let _ = state.db.set_setting(ISLAND_PLACEMENT_SETTING_KEY, &raw);
    }
    Ok(())
}

#[tauri::command]
pub fn island_get_placement(state: State<'_, AppState>) -> AppResult<Option<IslandPlacementDto>> {
    let saved = state
        .db
        .get_setting(ISLAND_PLACEMENT_SETTING_KEY)
        .ok()
        .flatten()
        .and_then(|raw| serde_json::from_str::<IslandPlacementDto>(&raw).ok());
    Ok(saved)
}

#[tauri::command]
pub fn island_set_privacy_mode(
    app: AppHandle,
    state: State<'_, AppState>,
    enabled: bool,
) -> AppResult<bool> {
    let _ = state
        .db
        .set_setting("island_privacy_mode", if enabled { "true" } else { "false" });
    let _ = app.emit("island:privacy_changed", enabled);
    if let Ok(settings) = state.session.get_settings() { let _ = app.emit("settings:updated", settings); }
    Ok(enabled)
}

#[cfg(windows)]
pub fn is_foreground_window_fullscreen(app: &AppHandle) -> bool {
    use windows::Win32::Foundation::RECT;
    use windows::Win32::Graphics::Gdi::{
        GetMonitorInfoW, MonitorFromWindow, MONITORINFO, MONITOR_DEFAULTTONEAREST,
    };
    use windows::Win32::UI::WindowsAndMessaging::{
        GetDesktopWindow, GetForegroundWindow, GetShellWindow, GetWindowRect,
    };

    unsafe {
        let fg = GetForegroundWindow();
        if fg.0.is_null() {
            return false;
        }
        let desktop = GetDesktopWindow();
        let shell = GetShellWindow();
        if fg == desktop || fg == shell {
            return false;
        }

        let mut window_rect = RECT::default();
        if GetWindowRect(fg, &mut window_rect).is_err() {
            return false;
        }

        let monitor = MonitorFromWindow(fg, MONITOR_DEFAULTTONEAREST);
        let mut mi = MONITORINFO {
            cbSize: std::mem::size_of::<MONITORINFO>() as u32,
            ..Default::default()
        };
        if !GetMonitorInfoW(monitor, &mut mi).as_bool() {
            return false;
        }

        let m_rect = mi.rcMonitor;
        if let Some(island_monitor) = app.get_webview_window("island").and_then(|w| w.current_monitor().ok().flatten()) {
            if island_monitor.position().x != m_rect.left || island_monitor.position().y != m_rect.top { return false; }
        }
        window_rect.left <= m_rect.left
            && window_rect.top <= m_rect.top
            && window_rect.right >= m_rect.right
            && window_rect.bottom >= m_rect.bottom
    }
}

#[cfg(not(windows))]
pub fn is_foreground_window_fullscreen(_app: &AppHandle) -> bool {
    false
}

#[tauri::command]
pub fn check_fullscreen_avoidance(app: AppHandle, state: State<'_, AppState>) -> AppResult<bool> {
    let avoidance_en = state
        .db
        .get_setting("island_fullscreen_avoidance")
        .ok()
        .flatten()
        .map(|v| v != "false" && v != "0")
        .unwrap_or(true);
    if avoidance_en && is_foreground_window_fullscreen(&app) {
        Ok(true)
    } else {
        Ok(false)
    }
}





#[tauri::command]
pub async fn get_audio_output(state: State<'_, AppState>) -> AppResult<AudioOutputStateDto> {
    state.playback.get_audio_output().await
}

#[tauri::command]
pub async fn set_audio_device(state: State<'_, AppState>, device_id: String) -> AppResult<AudioOutputStateDto> {
    state.playback.set_audio_device(&device_id).await
}

#[tauri::command]
pub fn get_desktop_lyrics_settings(state: State<'_, AppState>) -> AppResult<crate::services::desktop_lyrics::LyricsSettings> { state.desktop_lyrics.settings() }
#[tauri::command]
pub async fn update_desktop_lyrics_settings(state: State<'_, AppState>, patch: crate::services::desktop_lyrics::LyricsPatch) -> AppResult<crate::services::desktop_lyrics::LyricsSettings> {
    let svc=state.desktop_lyrics.clone();
    let playback = state.playback.clone();
    tokio::task::spawn_blocking(move || {
        let language_changed = patch.language_mode.is_some() || patch.show_translation.is_some();
        let settings = svc.update(patch)?;
        if language_changed { playback.refresh_lyrics_language(); }
        Ok(settings)
    }).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}

#[tauri::command]
pub fn get_lyrics_sync_status(state: State<'_, AppState>) -> LyricsSyncStatus {
    state.playback.lyrics_sync_status()
}

#[tauri::command]
pub async fn set_lyrics_sync(state: State<'_, AppState>, enabled: bool) -> AppResult<LyricsSyncStatus> {
    let playback = state.playback.clone();
    tokio::task::spawn_blocking(move || playback.set_lyrics_sync(enabled)).await
        .map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}

#[tauri::command]
pub async fn add_lyrics_to_brim_deck(state: State<'_, AppState>) -> AppResult<LyricsSyncStatus> {
    let playback = state.playback.clone();
    tokio::task::spawn_blocking(move || playback.add_lyrics_to_brim_deck()).await
        .map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn desktop_lyrics_ready(state: State<'_, AppState>) -> AppResult<()> {
    let svc=state.desktop_lyrics.clone();
    tokio::task::spawn_blocking(move || svc.ready()).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn desktop_lyrics_reset_position(state: State<'_, AppState>) -> AppResult<()> {
    let svc=state.desktop_lyrics.clone();
    tokio::task::spawn_blocking(move || svc.reset_position()).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub async fn desktop_lyrics_save_position(state: State<'_, AppState>) -> AppResult<()> { state.desktop_lyrics.save_position() }
#[tauri::command]
pub async fn desktop_lyrics_open_menu(state: State<'_, AppState>, x: f64, y: f64) -> AppResult<()> {
    let svc=state.desktop_lyrics.clone();
    tokio::task::spawn_blocking(move || svc.open_menu(x,y)).await.map_err(|e| AppError::new(ErrorCode::InternalError,e.to_string()))?
}
#[tauri::command]
pub fn desktop_lyrics_close_menu(state: State<'_, AppState>) -> AppResult<()> { state.desktop_lyrics.close_menu() }

#[tauri::command]
pub async fn desktop_lyrics_set_content_bounds(state: State<'_, AppState>, revision: u64, bounds: crate::services::desktop_lyrics::LyricsContentBounds) -> AppResult<()> {
    let service = state.desktop_lyrics.clone();
    tauri::async_runtime::spawn_blocking(move || service.set_content_bounds(revision, bounds)).await
        .map_err(|e| AppError::new(ErrorCode::InternalError, e.to_string()))?
}
#[tauri::command]
pub fn get_active_subtitles(state: State<'_, AppState>) -> serde_json::Value { state.playback.active_subtitles() }
