use crate::{
    db::Database,
    domain::{
        is_valid_normal_window_bounds, resolve_window_restore_placement, MonitorDescriptorDto,
        WindowPlacementDto,
    },
};
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use tauri::Manager;

const HISTORY_KEY: &str = "window_placement_history_json";
const LEGACY_KEY: &str = "window_placement_json";

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlacementHistory {
    last: Option<WindowPlacementDto>,
    monitors: Vec<WindowPlacementDto>,
}

fn same_monitor(saved: &WindowPlacementDto, monitor: &MonitorDescriptorDto) -> bool {
    match (&saved.monitor_name, &monitor.name) {
        (Some(a), Some(b)) => a == b,
        _ => saved.monitor_x == Some(monitor.x) && saved.monitor_y == Some(monitor.y),
    }
}

fn centered(
    monitor: &MonitorDescriptorDto,
    width: u32,
    height: u32,
    maximized: bool,
) -> WindowPlacementDto {
    let width = width.min(monitor.width);
    let height = height.min(monitor.height);
    WindowPlacementDto {
        x: monitor.x + ((monitor.width - width) / 2) as i32,
        y: monitor.y + ((monitor.height - height) / 2) as i32,
        width,
        height,
        maximized,
        monitor_name: monitor.name.clone(),
        monitor_x: Some(monitor.x),
        monitor_y: Some(monitor.y),
        monitor_width: Some(monitor.width),
        monitor_height: Some(monitor.height),
    }
}

impl PlacementHistory {
    fn resolve_layout(
        &self,
        monitors: &[MonitorDescriptorDto],
    ) -> Option<(WindowPlacementDto, f64)> {
        let saved = self.restore(monitors)?;
        let dpi = monitors
            .iter()
            .find(|monitor| same_monitor(&saved, monitor))
            .map(|monitor| monitor.scale_factor)
            .filter(|scale| scale.is_finite() && *scale > 0.0)
            .unwrap_or(1.0);
        Some((saved, dpi))
    }

    fn record(&mut self, mut placement: WindowPlacementDto, monitor: &MonitorDescriptorDto) {
        let index = self
            .monitors
            .iter()
            .position(|saved| same_monitor(saved, monitor));
        if placement.maximized {
            // Maximized bounds are not the restore rectangle. Keep this screen's
            // last normal rectangle, including its position, instead of recentering it.
            placement = if let Some(index) = index {
                let mut normal = self.monitors[index].clone();
                normal.maximized = false;
                resolve_window_restore_placement(&normal, std::slice::from_ref(monitor))
            } else {
                centered(monitor, 1280, 820, false)
            };
            placement.maximized = true;
        }
        if let Some(index) = index {
            self.monitors[index] = placement.clone();
        } else {
            self.monitors.push(placement.clone());
        }
        self.last = Some(placement);
    }

    fn restore(&self, monitors: &[MonitorDescriptorDto]) -> Option<WindowPlacementDto> {
        let last = self.last.as_ref()?;
        if monitors.is_empty() || monitors.iter().any(|m| same_monitor(last, m)) {
            return Some(resolve_window_restore_placement(last, monitors));
        }
        // Last screen is disconnected. Reuse the available primary screen's own
        // layout without deleting the disconnected screen's saved rectangle.
        let primary = &monitors[0];
        Some(
            if let Some(saved) = self.monitors.iter().find(|p| same_monitor(p, primary)) {
                resolve_window_restore_placement(saved, std::slice::from_ref(primary))
            } else {
                centered(primary, last.width, last.height, last.maximized)
            },
        )
    }
}

struct Runtime {
    history: PlacementHistory,
    mini: bool,
    restoring: bool,
}

pub struct WindowPlacementService {
    db: Database,
    runtime: Mutex<Runtime>,
}

impl WindowPlacementService {
    pub fn new(db: Database) -> Self {
        let history = db
            .get_setting(HISTORY_KEY)
            .ok()
            .flatten()
            .and_then(|raw| serde_json::from_str(&raw).ok())
            .unwrap_or_else(|| {
                let last = db
                    .get_setting(LEGACY_KEY)
                    .ok()
                    .flatten()
                    .and_then(|raw| serde_json::from_str::<WindowPlacementDto>(&raw).ok());
                PlacementHistory {
                    monitors: last.iter().cloned().collect(),
                    last,
                }
            });
        Self {
            db,
            runtime: Mutex::new(Runtime {
                history,
                mini: false,
                restoring: false,
            }),
        }
    }

    pub fn set_mini_mode(&self, mini: bool) {
        self.runtime.lock().mini = mini;
    }

    /// Only the full window contributes to placement history. A drawer change
    /// resizes the current mini window without re-entering it or resetting pinning.
    pub fn switch_mini_window(
        &self,
        window: &tauri::WebviewWindow,
        mini: bool,
        expanded: bool,
        pinned: bool,
    ) -> tauri::Result<()> {
        use tauri::LogicalSize;

        let was_mini = self.runtime.lock().mini;
        if !mini {
            window.set_always_on_top(pinned)?;
            window.set_resizable(true)?;
            window.set_min_size(Some(LogicalSize::new(960.0, 640.0)))?;
            if !self.restore(window) {
                window.set_size(LogicalSize::new(1280.0, 820.0))?;
            }
            self.set_mini_mode(false);
            return Ok(());
        }

        let previous_pin = window.is_always_on_top()?;
        let zoom = super::interface_scale::read(&self.db).unwrap_or(1.0);
        if !was_mini {
            self.capture(window);
            self.set_mini_mode(true);
        }
        let result = (|| {
            if !was_mini {
                if window.is_maximized()? {
                    window.unmaximize()?;
                }
                window.set_min_size(Some(LogicalSize::new(320.0 * zoom, 84.0 * zoom)))?;
                window.set_always_on_top(pinned)?;
                window.set_resizable(false)?;
            }
            let height = if expanded { 210.0 } else { 88.0 };
            let size = LogicalSize::new(340.0 * zoom, height * zoom);
            let origin = window.outer_position()?;
            if let Some(monitor) = window.current_monitor()? {
                let area = monitor.work_area();
                let position = mini_origin(
                    origin,
                    size.to_physical(monitor.scale_factor()),
                    area.position,
                    area.size,
                );
                if position != origin {
                    window.set_position(position)?;
                }
            }
            window.set_size(size)
        })();
        if result.is_err() && !was_mini {
            let _ = window.set_resizable(true);
            let _ = window.set_min_size(Some(LogicalSize::new(960.0, 640.0)));
            let _ = window.set_always_on_top(previous_pin);
            self.restore(window);
            self.set_mini_mode(false);
        }
        result
    }

    pub fn capture(&self, window: &tauri::WebviewWindow) {
        {
            let state = self.runtime.lock();
            if state.mini || state.restoring {
                return;
            }
        }
        if window.is_minimized().unwrap_or(true) {
            return;
        }
        let (Ok(pos), Ok(size), Ok(maximized), Ok(Some(monitor))) = (
            window.outer_position(),
            window.inner_size(),
            window.is_maximized(),
            window.current_monitor(),
        ) else {
            return;
        };
        if !maximized
            && !is_valid_normal_window_bounds(pos.x, pos.y, size.width, size.height, false)
        {
            return;
        }
        let monitor = describe(&monitor);
        let placement = WindowPlacementDto {
            x: pos.x,
            y: pos.y,
            width: size.width,
            height: size.height,
            maximized,
            monitor_name: monitor.name.clone(),
            monitor_x: Some(monitor.x),
            monitor_y: Some(monitor.y),
            monitor_width: Some(monitor.width),
            monitor_height: Some(monitor.height),
        };
        self.remember(placement, &monitor);
    }

    fn remember(&self, placement: WindowPlacementDto, monitor: &MonitorDescriptorDto) {
        if !placement.maximized
            && !is_valid_normal_window_bounds(
                placement.x,
                placement.y,
                placement.width,
                placement.height,
                false,
            )
        {
            return;
        }
        let mut state = self.runtime.lock();
        if state.mini || state.restoring {
            return;
        }
        state.history.record(placement, monitor);
        if let Ok(raw) = serde_json::to_string(&state.history) {
            if let Err(error) = self.db.set_setting(HISTORY_KEY, &raw) {
                self.db
                    .append_log("WARN", &format!("保存窗口布局失败: {error}"));
            }
        }
    }

    fn saved_layout(&self, app: &tauri::AppHandle) -> Option<(WindowPlacementDto, f64)> {
        let mut monitors: Vec<_> = app
            .available_monitors()
            .unwrap_or_default()
            .iter()
            .map(describe)
            .collect();
        if let Ok(Some(primary)) = app.primary_monitor() {
            let primary = describe(&primary);
            if let Some(index) = monitors
                .iter()
                .position(|m| m.name == primary.name && m.x == primary.x && m.y == primary.y)
            {
                monitors.swap(0, index);
            }
        }
        self.runtime.lock().history.resolve_layout(&monitors)
    }

    /// The builder uses logical units, history uses physical pixels. Start at
    /// the restore size before the other WebViews begin pumping messages.
    pub fn build_main<M: tauri::Manager<tauri::Wry>>(
        &self,
        app: &tauri::AppHandle,
        mut builder: tauri::WebviewWindowBuilder<'_, tauri::Wry, M>,
        zoom: f64,
    ) -> tauri::Result<tauri::WebviewWindow> {
        let layout = self.saved_layout(app);
        if let Some((saved, dpi)) = &layout {
            builder = builder
                .position(saved.x as f64 / dpi, saved.y as f64 / dpi)
                .inner_size(saved.width as f64 / dpi, saved.height as f64 / dpi);
        }
        let window = builder.build()?;
        // Win32 can still include the standard title bar in the first client
        // rect. Recalculate the frameless insets before measuring or resizing.
        #[cfg(windows)]
        unsafe {
            use windows::Win32::UI::WindowsAndMessaging::{
                SetWindowPos, SWP_FRAMECHANGED, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE,
                SWP_NOZORDER,
            };
            SetWindowPos(
                window.hwnd()?,
                None,
                0,
                0,
                0,
                0,
                SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE,
            )
            .map_err(std::io::Error::other)?;
        }
        if let Some((saved, _)) = layout {
            self.apply_placement(&window, &saved);
        }
        // A monitor change or the OS minimum size can override the requested
        // bounds. Use the resulting client area for WebView2 before page zoom.
        let webview: &tauri::Webview = window.as_ref();
        webview.set_bounds(tauri::Rect {
            position: tauri::PhysicalPosition::new(0, 0).into(),
            size: window.inner_size()?.into(),
        })?;
        window.set_zoom(zoom)?;
        Ok(window)
    }

    /// Returns false only when no saved layout is available.
    pub fn restore(&self, window: &tauri::WebviewWindow) -> bool {
        let Some((saved, _)) = self.saved_layout(window.app_handle()) else {
            return false;
        };
        self.apply_placement(window, &saved);
        true
    }

    fn apply_placement(&self, window: &tauri::WebviewWindow, saved: &WindowPlacementDto) {
        self.runtime.lock().restoring = true;
        // Never hold runtime across native calls: native move/size events can reenter capture.
        if window.is_maximized().unwrap_or(false) {
            let _ = window.unmaximize();
        }
        let position = tauri::PhysicalPosition::new(saved.x, saved.y);
        let size = tauri::PhysicalSize::new(saved.width, saved.height);
        if window.outer_position().ok() != Some(position) {
            let _ = window.set_position(position);
        }
        if window.inner_size().ok() != Some(size) {
            let _ = window.set_size(size);
        }
        if saved.maximized {
            let _ = window.maximize();
        }
        self.runtime.lock().restoring = false;
    }
}

fn mini_origin(
    origin: tauri::PhysicalPosition<i32>,
    size: tauri::PhysicalSize<u32>,
    top_left: tauri::PhysicalPosition<i32>,
    available: tauri::PhysicalSize<u32>,
) -> tauri::PhysicalPosition<i32> {
    let right = top_left.x + available.width.saturating_sub(size.width) as i32;
    let bottom = top_left.y + available.height.saturating_sub(size.height) as i32;
    tauri::PhysicalPosition::new(
        origin.x.clamp(top_left.x, right),
        origin.y.clamp(top_left.y, bottom),
    )
}

fn describe(monitor: &tauri::Monitor) -> MonitorDescriptorDto {
    MonitorDescriptorDto {
        name: monitor.name().cloned(),
        x: monitor.position().x,
        y: monitor.position().y,
        width: monitor.size().width,
        height: monitor.size().height,
        scale_factor: monitor.scale_factor(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn mini_window_stays_visible_when_expanded_on_a_scaled_secondary_display() {
        use tauri::{PhysicalPosition as Pos, PhysicalSize as Size};
        let start = Pos::new(-1920, 40);
        let area = Size::new(1920, 1000);
        let pos = Pos::new(-510, 908);
        assert_eq!(mini_origin(pos, Size::new(510, 132), start, area), pos);
        assert_eq!(
            mini_origin(pos, Size::new(510, 315), start, area),
            Pos::new(-510, 725)
        );
        assert_eq!(
            mini_origin(Pos::new(-2010, 20), Size::new(510, 315), start, area),
            start
        );
    }

    fn monitor(name: &str, x: i32) -> MonitorDescriptorDto {
        MonitorDescriptorDto {
            name: Some(name.into()),
            x,
            y: 0,
            width: 2560,
            height: 1440,
            scale_factor: 1.0,
        }
    }
    fn rect(
        m: &MonitorDescriptorDto,
        x: i32,
        y: i32,
        width: u32,
        height: u32,
    ) -> WindowPlacementDto {
        let mut p = centered(m, width, height, false);
        p.x = m.x + x;
        p.y = y;
        p
    }
    fn database() -> (tempfile::TempDir, Database) {
        let dir = tempdir().unwrap();
        let db = Database::open_and_migrate(&dir.path().join("data"), &dir.path().join("cache"))
            .unwrap();
        (dir, db)
    }

    #[test]
    fn startup_layout_uses_target_screen_dpi_and_primary_fallback() {
        let mut a = monitor("A", 0);
        a.scale_factor = 1.25;
        let mut b = monitor("B", -2560);
        b.scale_factor = 1.5;
        let mut history = PlacementHistory::default();
        assert!(history.resolve_layout(&[a.clone()]).is_none());
        let first = rect(&a, 50, 25, 1500, 875);
        let second = rect(&b, 210, 90, 1715, 1217);
        history.record(first.clone(), &a);
        history.record(second.clone(), &b);
        let (saved, dpi) = history.resolve_layout(&[a.clone(), b]).unwrap();
        assert_eq!(saved, second);
        assert_eq!(dpi, 1.5);
        assert_eq!(history.resolve_layout(&[a]), Some((first, 1.25)));
    }

    #[cfg(target_os = "windows")]
    #[test]
    #[ignore = "requires a Windows desktop and WebView2"]
    fn startup_webview_matches_restored_window_before_show() {
        let (dir, db) = database();
        let app = tauri::Builder::default()
            .any_thread()
            .register_uri_scheme_protocol("viewport", |_, _| {
                tauri::http::Response::builder()
                    .header("Content-Type", "text/html")
                    .body(br#"<!doctype html><script>
                        requestAnimationFrame(() => {
                            document.title = JSON.stringify([innerWidth, innerHeight, devicePixelRatio]);
                        });
                    </script>"#.to_vec())
                    .unwrap()
            })
            .build(tauri::test::mock_context(tauri::test::noop_assets()))
            .unwrap();
        let monitor = describe(&app.primary_monitor().unwrap().unwrap());
        let expected = centered(&monitor, 1715, 1217, false);
        WindowPlacementService::new(db.clone()).remember(expected.clone(), &monitor);
        let service = WindowPlacementService::new(db);
        let (tx, rx) = std::sync::mpsc::channel();
        let builder = tauri::WebviewWindowBuilder::new(
            &app,
            "startup-test",
            tauri::WebviewUrl::CustomProtocol("viewport://localhost/".parse().unwrap()),
        )
        .on_document_title_changed(move |window, title| {
            if title.starts_with('[') {
                // The system text scale also contributes to devicePixelRatio.
                // Check the app zoom independently from the physical bounds.
                let tx = tx.clone();
                window
                    .with_webview(move |view| {
                        let mut zoom = 0.0;
                        let mut bounds = windows::Win32::Foundation::RECT::default();
                        unsafe {
                            view.controller().ZoomFactor(&mut zoom).unwrap();
                            view.controller().Bounds(&mut bounds).unwrap();
                        }
                        let _ = tx.send((title, zoom, bounds));
                    })
                    .unwrap();
            }
        })
        .data_directory(dir.path().join("startup-webview"))
        .visible(false)
        .skip_taskbar(true)
        .decorations(false)
        .inner_size(1280.0, 820.0);
        let zoom = 1.1;
        let win = service.build_main(app.handle(), builder, zoom).unwrap();
        let size = win.inner_size().unwrap();
        assert!(!win.is_visible().unwrap());
        let handle = app.handle().clone();
        let check = std::thread::spawn(move || {
            let result = rx.recv_timeout(std::time::Duration::from_secs(10));
            handle.exit(0);
            result
        });
        app.run_return(|_, _| {});
        let (sample, actual_zoom, bounds) = check.join().unwrap().unwrap();
        assert_eq!((size.width, size.height), (expected.width, expected.height));
        assert_eq!((bounds.left, bounds.top), (0, 0));
        assert_eq!(
            (bounds.right, bounds.bottom),
            (size.width as i32, size.height as i32)
        );
        assert!((actual_zoom - zoom).abs() < 0.01);
        // WebView2 rounds both the scaled viewport and the zoomed CSS size.
        let [width, height, ratio]: [f64; 3] = serde_json::from_str(&sample).unwrap();
        assert!(
            (width * ratio - size.width as f64).abs() <= 2.0 * ratio,
            "{sample}"
        );
        assert!(
            (height * ratio - size.height as f64).abs() <= 2.0 * ratio,
            "{sample}"
        );
    }

    /// Exercises real DPI conversion and native flags without opening a user's profile.
    #[cfg(target_os = "windows")]
    #[test]
    #[ignore = "requires a Windows desktop and WebView2"]
    fn mini_player_webview_round_trip() {
        let (dir, db) = database();
        let service = WindowPlacementService::new(db);
        let context = tauri::test::mock_context(tauri::test::noop_assets());
        let app = tauri::Builder::default()
            .any_thread()
            .build(context)
            .unwrap();
        let window = tauri::WebviewWindowBuilder::new(
            &app,
            "mini-test",
            tauri::WebviewUrl::External("about:blank".parse().unwrap()),
        )
        .data_directory(dir.path().join("webview"))
        .visible(false)
        .skip_taskbar(true)
        .decorations(false)
        .inner_size(980.0, 660.0)
        .build()
        .unwrap();
        let handle = app.handle().clone();
        let check = std::thread::spawn(move || {
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                let initial = window.inner_size().unwrap();
                let rounded = || {
                    use windows::Win32::Graphics::Gdi::{
                        CreateRectRgn, DeleteObject, GetWindowRgn, PtInRegion,
                    };
                    let size = window.outer_size().unwrap();
                    let hwnd = window.hwnd().unwrap();
                    unsafe {
                        let region = CreateRectRgn(0, 0, 0, 0);
                        let cut = GetWindowRgn(hwnd, region).0 != 0
                            && !PtInRegion(region, 0, 0).as_bool()
                            && PtInRegion(region, size.width as i32 / 2, size.height as i32 - 2)
                                .as_bool()
                            && !PtInRegion(region, size.width as i32 - 1, size.height as i32 - 1)
                                .as_bool();
                        let _ = DeleteObject(region.into());
                        cut
                    }
                };
                let check_size = |w: f64, h: f64| {
                    let size = window
                        .inner_size()
                        .unwrap()
                        .to_logical::<f64>(window.scale_factor().unwrap());
                    assert!(
                        (size.width - w).abs() <= 1.0 && (size.height - h).abs() <= 1.0,
                        "{size:?}"
                    );
                    assert!(!window.is_visible().unwrap());
                    assert!(!rounded(), "unexpected rounded region for {size:?}");
                };
                service
                    .switch_mini_window(&window, true, false, true)
                    .unwrap();
                check_size(340.0, 88.0);
                assert!(window.is_always_on_top().unwrap());
                window.set_always_on_top(false).unwrap();
                service
                    .switch_mini_window(&window, true, true, false)
                    .unwrap();
                check_size(340.0, 210.0);
                assert!(!window.is_always_on_top().unwrap());
                service
                    .switch_mini_window(&window, true, false, false)
                    .unwrap();
                check_size(340.0, 88.0);
                service
                    .switch_mini_window(&window, false, false, false)
                    .unwrap();
                assert_eq!(window.inner_size().unwrap(), initial);
                assert!(!rounded());
                assert!(window.is_resizable().unwrap());
                super::super::interface_scale::save(&service.db, 1.5, |_| Ok(())).unwrap();
                service
                    .switch_mini_window(&window, true, false, true)
                    .unwrap();
                check_size(510.0, 132.0);
                service
                    .switch_mini_window(&window, true, true, true)
                    .unwrap();
                check_size(510.0, 315.0);
                service
                    .switch_mini_window(&window, false, false, false)
                    .unwrap();
                assert_eq!(window.inner_size().unwrap(), initial);
                assert!(!rounded());
                assert!(!window.is_visible().unwrap());
            }));
            handle.exit(0);
            result
        });
        app.run_return(|_, _| {});
        if let Err(panic) = check.join().unwrap() {
            std::panic::resume_unwind(panic);
        }
    }

    #[test]
    fn window_placement_restores_last_screen_and_keeps_each_screen_rectangle() {
        let (_dir, db) = database();
        let service = WindowPlacementService::new(db.clone());
        let a = monitor("A", 0);
        let b = monitor("B", -2560);
        let first = rect(&a, 100, 80, 1000, 700);
        let second = rect(&b, 220, 110, 1500, 900);
        service.remember(first.clone(), &a);
        service.remember(second.clone(), &b);
        let reopened = WindowPlacementService::new(db.clone());
        assert_eq!(
            reopened
                .runtime
                .lock()
                .history
                .restore(&[a.clone(), b.clone()]),
            Some(second.clone())
        );
        assert_eq!(reopened.runtime.lock().history.monitors.len(), 2);
        reopened.remember(first.clone(), &a);
        let reopened = WindowPlacementService::new(db);
        assert_eq!(
            reopened.runtime.lock().history.restore(&[a, b]),
            Some(first)
        );
        assert_eq!(reopened.runtime.lock().history.monitors[1], second);
    }

    #[test]
    fn window_placement_maximized_keeps_normal_position_and_ignores_mini_or_minimized() {
        let (_dir, db) = database();
        let service = WindowPlacementService::new(db.clone());
        let m = monitor("A", 0);
        let normal = rect(&m, 0, 70, 1000, 700);
        service.remember(normal.clone(), &m);
        let mut maximized = rect(&m, -8, -8, 2576, 1456);
        maximized.maximized = true;
        service.remember(maximized, &m);
        let mut expected = normal.clone();
        expected.maximized = true;
        assert_eq!(
            service
                .runtime
                .lock()
                .history
                .restore(std::slice::from_ref(&m)),
            Some(expected.clone())
        );
        service.remember(rect(&m, -32000, -32000, 1000, 700), &m);
        service.set_mini_mode(true);
        // Even a mini window on a high-DPI screen must not overwrite normal bounds.
        service.remember(rect(&m, 30, 30, 1020, 630), &m);
        service.set_mini_mode(false);
        service.runtime.lock().restoring = true;
        service.remember(rect(&m, 300, 150, 1200, 800), &m);
        assert_eq!(
            WindowPlacementService::new(db).runtime.lock().history.last,
            Some(expected)
        );
    }

    #[test]
    fn window_placement_falls_back_to_primary_saved_layout_without_forgetting_secondary() {
        let mut history = PlacementHistory::default();
        let a = monitor("A", 0);
        let b = monitor("B", 2560);
        let first = rect(&a, 50, 60, 1100, 750);
        let second = rect(&b, 300, 100, 1400, 900);
        history.record(first.clone(), &a);
        history.record(second.clone(), &b);
        assert_eq!(history.restore(std::slice::from_ref(&a)), Some(first));
        assert_eq!(history.restore(&[a, b]), Some(second));
        assert_eq!(history.monitors.len(), 2);
    }

    #[test]
    fn window_placement_tracks_monitor_identity_after_virtual_desktop_rearrangement() {
        let mut history = PlacementHistory::default();
        let b = monitor("B", 2560);
        history.record(rect(&b, 200, 120, 1400, 900), &b);
        let b_moved = monitor("B", -2560);
        let restored = history
            .restore(&[monitor("A", 2560), b_moved.clone()])
            .unwrap();
        assert_eq!(restored, rect(&b_moved, 200, 120, 1400, 900));
    }

    #[test]
    fn window_placement_migrates_legacy_single_screen_when_next_saved() {
        let (_dir, db) = database();
        let m = monitor("A", 0);
        let original = rect(&m, 150, 90, 1300, 850);
        db.set_setting(LEGACY_KEY, &serde_json::to_string(&original).unwrap())
            .unwrap();
        let service = WindowPlacementService::new(db.clone());
        assert_eq!(
            service
                .runtime
                .lock()
                .history
                .restore(std::slice::from_ref(&m)),
            Some(original.clone())
        );
        service.remember(original.clone(), &m);
        assert!(db.get_setting(HISTORY_KEY).unwrap().is_some());
        assert_eq!(
            WindowPlacementService::new(db).runtime.lock().history.last,
            Some(original)
        );
    }
}
