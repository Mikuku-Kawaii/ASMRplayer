//! Prepare transparent WebViews on the UI thread before any native region changes.
use crate::domain::{AppError, AppResult, ErrorCode};
use tauri::{Manager, WebviewWindow};

fn error(e: impl std::fmt::Display) -> AppError {
    AppError::new(ErrorCode::InternalError, format!("桌面浮窗初始化失败：{e}"))
}

pub fn prepare(win: &WebviewWindow) -> AppResult<()> {
    #[cfg(windows)]
    {
        let app = win.app_handle().clone();
        super::island_window::prepare(win.hwnd().map_err(error)?, move |action| {
            if let Some(state) = app.try_state::<crate::commands::AppState>() {
                let playback = state.playback.clone();
                tauri::async_runtime::spawn(async move {
                    let _ = playback.handle_smtc_action(action, None).await;
                });
            }
        }).map_err(error)?;
    }
    // Native clipping accounts for monitor DPI; browser zoom must
    // stay neutral rather than adding a third, independently restored scale.
    if let Err(e) = win.set_zoom(1.) {
        eprintln!("Overlay WebView zoom: {e}");
    }
    // Tao's native background brush ignores alpha. Only WebView gets an
    // RGBA background; the host must not erase transparent pixels with GDI.
    // Keep the transparent HWND's initial DWM setup instead of clearing
    // effects that were never installed on this window.
    let webview: &tauri::Webview = win.as_ref();
    webview.window().set_background_color(None).map_err(error)?;
    webview.set_background_color(Some(tauri::window::Color(0, 0, 0, 0))).map_err(error)?;
    #[cfg(windows)]
    if let Ok(hwnd) = win.hwnd() {
        let raw = hwnd.0 as isize;
        let _ = win.run_on_main_thread(move || unsafe {
            use windows::Win32::{
                Foundation::HWND,
                Graphics::Dwm::{
                    DwmSetWindowAttribute, DWMWA_BORDER_COLOR, DWMWA_COLOR_NONE,
                    DWMWA_WINDOW_CORNER_PREFERENCE, DWMWCP_DONOTROUND,
                },
            };
            // The overlay owns its rounding; Windows must not add its own
            // focus border/corners to the changing input region. Older
            // Windows versions may not support these optional attributes.
            let border = DWMWA_COLOR_NONE;
            let corners = DWMWCP_DONOTROUND.0;
            let _ = DwmSetWindowAttribute(
                HWND(raw as *mut _),
                DWMWA_BORDER_COLOR,
                (&border as *const u32).cast(),
                size_of_val(&border) as u32,
            );
            let _ = DwmSetWindowAttribute(
                HWND(raw as *mut _),
                DWMWA_WINDOW_CORNER_PREFERENCE,
                (&corners as *const i32).cast(),
                size_of_val(&corners) as u32,
            );
        });
    }
    Ok(())
}
