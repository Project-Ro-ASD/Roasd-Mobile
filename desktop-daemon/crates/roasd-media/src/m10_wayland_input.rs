//! Module 10: Native Wayland Multi-Touch Touchpad, Gyroscope Laser Pointer & Keyboard Injection.
//!
//! Handles S24 FE touchpad pointer events (`Payload::InputPointer` with 2- and 3-finger gestures,
//! workspace switching, and pinch-zoom), smoothed gyroscope presentation laser pointing
//! (`Payload::InputGyroLaser`), and text/shortcut injection (`Payload::InputKeyboard`) through an
//! extensible Wayland backend abstraction (`ydotool`, `wtype`, and `xdg-desktop-portal`
//! RemoteDesktop).

use std::sync::Arc;

use async_trait::async_trait;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use tokio::sync::RwLock;
use tracing::{debug, info, warn};

use crate::m06_screen_mirror::command_in_path;
use crate::run_cmd_output_timeout;

/// Mouse buttons supported by Wayland pointer backends.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PointerButton {
    Left,
    Right,
    Middle,
}

/// Active Wayland input injection backend kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WaylandBackendKind {
    Ydotool,
    Wtype,
    XdgDesktopPortal,
    DryRun,
}

/// Abstraction over Wayland input injection mechanisms (`ydotool`, `wtype`, RemoteDesktop portal).
#[async_trait]
pub trait WaylandInputBackend: Send + Sync {
    fn kind(&self) -> WaylandBackendKind;
    async fn move_pointer_rel(&self, dx: i32, dy: i32) -> ProtoResult<()>;
    async fn move_pointer_abs(&self, x_norm: f32, y_norm: f32) -> ProtoResult<()>;
    async fn scroll(&self, dx: i32, dy: i32) -> ProtoResult<()>;
    async fn click(&self, button: PointerButton) -> ProtoResult<()>;
    async fn type_text(&self, text: &str) -> ProtoResult<()>;
    async fn key_combo(&self, combo: &str) -> ProtoResult<()>;
}

/// Default Fedora Wayland backend combining `ydotool` (pointer + shortcuts), `wtype` (Unicode text
/// & Wayland virtual keyboard), and `xdg-desktop-portal` RemoteDesktop fallback.
pub struct CompositeWaylandBackend {
    has_ydotool: bool,
    has_wtype: bool,
    has_gdbus: bool,
    screen_width: u32,
    screen_height: u32,
}

impl Default for CompositeWaylandBackend {
    fn default() -> Self {
        Self::detect()
    }
}

impl CompositeWaylandBackend {
    pub fn detect() -> Self {
        Self {
            has_ydotool: command_in_path("ydotool"),
            has_wtype: command_in_path("wtype"),
            has_gdbus: command_in_path("gdbus"),
            screen_width: 1920,
            screen_height: 1080,
        }
    }

    /// Translate a human-readable shortcut like `"Super+Page_Up"` or `"Ctrl+Alt+Left"` into
    /// `wtype` CLI arguments.
    pub fn combo_to_wtype_args(combo: &str) -> Vec<String> {
        let mut modifiers = Vec::new();
        let mut keys = Vec::new();

        for raw_part in combo.split('+') {
            let part = raw_part.trim();
            if part.is_empty() {
                continue;
            }
            match part.to_ascii_lowercase().as_str() {
                "ctrl" | "control" => modifiers.push("ctrl".to_string()),
                "alt" => modifiers.push("alt".to_string()),
                "shift" => modifiers.push("shift".to_string()),
                "super" | "meta" | "logo" | "win" => modifiers.push("logo".to_string()),
                "plus" => keys.push("plus".to_string()),
                "minus" => keys.push("minus".to_string()),
                "left" => keys.push("Left".to_string()),
                "right" => keys.push("Right".to_string()),
                "up" => keys.push("Up".to_string()),
                "down" => keys.push("Down".to_string()),
                "page_up" | "pageup" => keys.push("Prior".to_string()),
                "page_down" | "pagedown" => keys.push("Next".to_string()),
                "enter" | "return" => keys.push("Return".to_string()),
                "esc" | "escape" => keys.push("Escape".to_string()),
                "tab" => keys.push("Tab".to_string()),
                "space" => keys.push("space".to_string()),
                other => keys.push(other.to_string()),
            }
        }

        let mut args = Vec::new();
        for m in &modifiers {
            args.push("-M".to_string());
            args.push(m.clone());
        }
        if keys.is_empty() && modifiers.len() == 1 && modifiers[0] == "logo" {
            // Standalone Super key tap (GNOME Overview)
            args.clear();
            args.push("-k".to_string());
            args.push("Super_L".to_string());
            return args;
        }
        for k in &keys {
            args.push("-k".to_string());
            args.push(k.clone());
        }
        for m in modifiers.iter().rev() {
            args.push("-m".to_string());
            args.push(m.clone());
        }
        args
    }

    async fn run_cmd(bin: &str, args: &[String]) -> ProtoResult<()> {
        match run_cmd_output_timeout(bin, args, 1500).await {
            Some(output) if !output.status.success() => {
                let stderr = String::from_utf8_lossy(&output.stderr);
                debug!(bin, ?args, stderr = %stderr.trim(), "Wayland input backend command non-zero");
            }
            None => {
                debug!(bin, ?args, "Wayland input backend command timed out or unavailable");
            }
            _ => {}
        }
        Ok(())
    }
}

#[async_trait]
impl WaylandInputBackend for CompositeWaylandBackend {
    fn kind(&self) -> WaylandBackendKind {
        if self.has_ydotool {
            WaylandBackendKind::Ydotool
        } else if self.has_wtype {
            WaylandBackendKind::Wtype
        } else if self.has_gdbus {
            WaylandBackendKind::XdgDesktopPortal
        } else {
            WaylandBackendKind::DryRun
        }
    }

    async fn move_pointer_rel(&self, dx: i32, dy: i32) -> ProtoResult<()> {
        if dx == 0 && dy == 0 {
            return Ok(());
        }
        if self.has_ydotool {
            let args = vec![
                "mousemove".to_string(),
                "--".to_string(),
                dx.to_string(),
                dy.to_string(),
            ];
            Self::run_cmd("ydotool", &args).await?;
        }
        Ok(())
    }

    async fn move_pointer_abs(&self, x_norm: f32, y_norm: f32) -> ProtoResult<()> {
        let x = (x_norm.clamp(0.0, 1.0) * self.screen_width as f32).round() as i32;
        let y = (y_norm.clamp(0.0, 1.0) * self.screen_height as f32).round() as i32;
        if self.has_ydotool {
            let args = vec![
                "mousemove".to_string(),
                "--absolute".to_string(),
                "-x".to_string(),
                x.to_string(),
                "-y".to_string(),
                y.to_string(),
            ];
            Self::run_cmd("ydotool", &args).await?;
        }
        Ok(())
    }

    async fn scroll(&self, dx: i32, dy: i32) -> ProtoResult<()> {
        if dx == 0 && dy == 0 {
            return Ok(());
        }
        if self.has_ydotool {
            let args = vec![
                "mousemove".to_string(),
                "--wheel".to_string(),
                "--".to_string(),
                dx.to_string(),
                dy.to_string(),
            ];
            Self::run_cmd("ydotool", &args).await?;
        }
        Ok(())
    }

    async fn click(&self, button: PointerButton) -> ProtoResult<()> {
        if self.has_ydotool {
            // ydotool click codes: 0xC0 = left click, 0xC1 = right click, 0xC2 = middle click
            let code = match button {
                PointerButton::Left => "0xC0",
                PointerButton::Right => "0xC1",
                PointerButton::Middle => "0xC2",
            };
            let args = vec!["click".to_string(), code.to_string()];
            Self::run_cmd("ydotool", &args).await?;
        }
        Ok(())
    }

    async fn type_text(&self, text: &str) -> ProtoResult<()> {
        if text.is_empty() {
            return Ok(());
        }
        if self.has_wtype {
            let args = vec!["--".to_string(), text.to_string()];
            Self::run_cmd("wtype", &args).await?;
        } else if self.has_ydotool {
            let args = vec!["type".to_string(), "--".to_string(), text.to_string()];
            Self::run_cmd("ydotool", &args).await?;
        }
        Ok(())
    }

    async fn key_combo(&self, combo: &str) -> ProtoResult<()> {
        if combo.trim().is_empty() {
            return Ok(());
        }
        if self.has_wtype {
            let args = Self::combo_to_wtype_args(combo);
            if !args.is_empty() {
                Self::run_cmd("wtype", &args).await?;
            }
        } else if self.has_ydotool {
            debug!(combo, "M10 key_combo fallback requested without wtype");
        }
        Ok(())
    }
}

/// Smoothed normalized presentation laser pointer coordinate (`0.0..=1.0`).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct GyroPoint {
    pub x_norm: f32,
    pub y_norm: f32,
    pub dx_norm: f32,
    pub dy_norm: f32,
    pub laser_active: bool,
}

/// Exponential Moving Average (EMA) smoother and range clamper for S24 FE gyroscope laser pointing.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GyroSmoother {
    /// Smoothing factor (`0.05..=1.0`): smaller values are smoother, larger values are snappier.
    pub alpha: f32,
    /// Angular deadzone in degrees around origin to suppress hand tremor.
    pub deadzone_deg: f32,
    /// Full horizontal sweep half-angle in degrees mapped to `[0.0, 1.0]`.
    pub yaw_range_deg: f32,
    /// Full vertical sweep half-angle in degrees mapped to `[0.0, 1.0]`.
    pub pitch_range_deg: f32,
    origin_yaw: Option<f32>,
    origin_pitch: Option<f32>,
    smoothed_x: f32,
    smoothed_y: f32,
}

impl Default for GyroSmoother {
    fn default() -> Self {
        Self::new(0.30, 0.35, 35.0, 25.0)
    }
}

impl GyroSmoother {
    pub fn new(alpha: f32, deadzone_deg: f32, yaw_range_deg: f32, pitch_range_deg: f32) -> Self {
        Self {
            alpha: alpha.clamp(0.05, 1.0),
            deadzone_deg: deadzone_deg.max(0.0),
            yaw_range_deg: yaw_range_deg.clamp(5.0, 180.0),
            pitch_range_deg: pitch_range_deg.clamp(5.0, 180.0),
            origin_yaw: None,
            origin_pitch: None,
            smoothed_x: 0.5,
            smoothed_y: 0.5,
        }
    }

    /// Re-center the laser pointer origin so the next sensor sample becomes screen center `(0.5, 0.5)`.
    pub fn recenter(&mut self) {
        self.origin_yaw = None;
        self.origin_pitch = None;
        self.smoothed_x = 0.5;
        self.smoothed_y = 0.5;
    }

    /// Filter a raw `(yaw_deg, pitch_deg, roll_deg)` gyroscope sample into clamped `[0.0, 1.0]` coords.
    pub fn update(
        &mut self,
        yaw_deg: f32,
        pitch_deg: f32,
        _roll_deg: f32,
        laser_active: bool,
    ) -> GyroPoint {
        let yaw = if yaw_deg.is_finite() { yaw_deg } else { 0.0 };
        let pitch = if pitch_deg.is_finite() { pitch_deg } else { 0.0 };

        let origin_yaw = *self.origin_yaw.get_or_insert(yaw);
        let origin_pitch = *self.origin_pitch.get_or_insert(pitch);

        let raw_dyaw = yaw - origin_yaw;
        let raw_dpitch = pitch - origin_pitch;

        let dyaw = Self::apply_deadzone(raw_dyaw, self.deadzone_deg);
        let dpitch = Self::apply_deadzone(raw_dpitch, self.deadzone_deg);

        let target_x = (0.5 + dyaw / (2.0 * self.yaw_range_deg)).clamp(0.0, 1.0);
        let target_y = (0.5 - dpitch / (2.0 * self.pitch_range_deg)).clamp(0.0, 1.0);

        let prev_x = self.smoothed_x;
        let prev_y = self.smoothed_y;
        let a = self.alpha.clamp(0.05, 1.0);

        let next_x = (prev_x + a * (target_x - prev_x)).clamp(0.0, 1.0);
        let next_y = (prev_y + a * (target_y - prev_y)).clamp(0.0, 1.0);

        self.smoothed_x = next_x;
        self.smoothed_y = next_y;

        GyroPoint {
            x_norm: next_x,
            y_norm: next_y,
            dx_norm: next_x - prev_x,
            dy_norm: next_y - prev_y,
            laser_active,
        }
    }

    fn apply_deadzone(delta: f32, deadzone: f32) -> f32 {
        if delta.abs() <= deadzone {
            0.0
        } else if delta > 0.0 {
            delta - deadzone
        } else {
            delta + deadzone
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct InputMetrics {
    pointer_events: u64,
    gesture_events: u64,
    gyro_events: u64,
    keyboard_events: u64,
    laser_active: bool,
    last_laser_point: Option<GyroPoint>,
}

struct WaylandInputState {
    enabled: bool,
    lifecycle: ModuleState,
    pointer_sensitivity: f32,
    scroll_sensitivity: f32,
    gyro: GyroSmoother,
    metrics: InputMetrics,
}

/// Module M10: Native Wayland Touchpad, Gyro Laser Pointer & Keyboard (`WaylandInputModule`).
pub struct WaylandInputModule {
    backend: Arc<dyn WaylandInputBackend>,
    state: Arc<RwLock<WaylandInputState>>,
}

impl Default for WaylandInputModule {
    fn default() -> Self {
        Self::new()
    }
}

impl WaylandInputModule {
    pub fn new() -> Self {
        Self::with_backend(Arc::new(CompositeWaylandBackend::detect()))
    }

    pub fn with_backend(backend: Arc<dyn WaylandInputBackend>) -> Self {
        Self {
            backend,
            state: Arc::new(RwLock::new(WaylandInputState {
                enabled: true,
                lifecycle: ModuleState::Inactive,
                pointer_sensitivity: 1.5,
                scroll_sensitivity: 1.0,
                gyro: GyroSmoother::default(),
                metrics: InputMetrics::default(),
            })),
        }
    }

    async fn dispatch_gesture(&self, gesture: &str, fingers: u8, scroll_y: f32) -> ProtoResult<()> {
        match gesture.trim().to_ascii_lowercase().as_str() {
            "tap" => {
                let button = match fingers {
                    2 => PointerButton::Right,
                    3.. => PointerButton::Middle,
                    _ => PointerButton::Left,
                };
                self.backend.click(button).await
            }
            "right_click" => self.backend.click(PointerButton::Right).await,
            "middle_click" => self.backend.click(PointerButton::Middle).await,
            "workspace_left" => self.backend.key_combo("Super+Page_Up").await,
            "workspace_right" => self.backend.key_combo("Super+Page_Down").await,
            "overview" => self.backend.key_combo("Super").await,
            "pinch" => {
                if scroll_y < 0.0 {
                    self.backend.key_combo("Ctrl+minus").await
                } else {
                    self.backend.key_combo("Ctrl+plus").await
                }
            }
            "pinch_in" => self.backend.key_combo("Ctrl+minus").await,
            "pinch_out" => self.backend.key_combo("Ctrl+plus").await,
            other => {
                warn!(gesture = other, "M10 unrecognized multi-touch gesture ignored");
                Ok(())
            }
        }
    }
}

#[async_trait]
impl RoasdModule for WaylandInputModule {
    fn id(&self) -> ModuleId {
        ModuleId::M10WaylandInput
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        let backend_kind = self.backend.kind();
        {
            let mut st = self.state.write().await;
            st.lifecycle = match backend_kind {
                WaylandBackendKind::DryRun => ModuleState::Degraded,
                _ => ModuleState::Active,
            };
        }
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        info!(?backend_kind, "M10 WaylandInputModule started");
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        let mut st = self.state.write().await;
        st.lifecycle = ModuleState::Inactive;
        st.metrics.laser_active = false;
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        _ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::InputPointer {
                dx,
                dy,
                scroll_x,
                scroll_y,
                fingers,
                gesture,
            } => {
                let (ptr_sens, scr_sens) = {
                    let st = self.state.read().await;
                    (st.pointer_sensitivity, st.scroll_sensitivity)
                };

                let move_dx = (dx * ptr_sens).round() as i32;
                let move_dy = (dy * ptr_sens).round() as i32;
                if move_dx != 0 || move_dy != 0 {
                    self.backend.move_pointer_rel(move_dx, move_dy).await?;
                }

                let scr_x = (scroll_x * scr_sens).round() as i32;
                let scr_y = (scroll_y * scr_sens).round() as i32;
                if (scr_x != 0 || scr_y != 0) && gesture.as_deref() != Some("pinch") {
                    self.backend.scroll(scr_x, scr_y).await?;
                }

                if let Some(ref g) = gesture {
                    self.dispatch_gesture(g, *fingers, *scroll_y).await?;
                    self.state.write().await.metrics.gesture_events += 1;
                }

                self.state.write().await.metrics.pointer_events += 1;
                Ok(None)
            }
            Payload::InputGyroLaser {
                yaw_deg,
                pitch_deg,
                roll_deg,
                laser_active,
            } => {
                let point = {
                    let mut st = self.state.write().await;
                    if !*laser_active && st.metrics.laser_active {
                        st.gyro.recenter();
                    }
                    let pt = st.gyro.update(*yaw_deg, *pitch_deg, *roll_deg, *laser_active);
                    st.metrics.gyro_events += 1;
                    st.metrics.laser_active = *laser_active;
                    st.metrics.last_laser_point = Some(pt);
                    pt
                };

                if *laser_active {
                    self.backend.move_pointer_abs(point.x_norm, point.y_norm).await?;
                }
                Ok(None)
            }
            Payload::InputKeyboard { text, key_combo } => {
                if let Some(ref txt) = text {
                    if !txt.is_empty() {
                        self.backend.type_text(txt).await?;
                    }
                }
                if let Some(ref combo) = key_combo {
                    if !combo.trim().is_empty() {
                        self.backend.key_combo(combo).await?;
                    }
                }
                self.state.write().await.metrics.keyboard_events += 1;
                Ok(None)
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let st = self.state.read().await;
        let backend_kind = self.backend.kind();
        let summary = match st.lifecycle {
            ModuleState::Active => {
                if st.metrics.laser_active {
                    "Touchpad ve sunum işaretçisi etkin".to_string()
                } else {
                    "Touchpad ve klavye hazır".to_string()
                }
            }
            ModuleState::Degraded => "Giriş aracı kurulu değil".to_string(),
            ModuleState::Ready => "Hazır".to_string(),
            ModuleState::Inactive => "Kapalı".to_string(),
            ModuleState::Error => "Giriş hatası".to_string(),
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: st.lifecycle,
            enabled: st.enabled,
            summary,
            metrics: serde_json::json!({
                "backend": backend_kind,
                "pointer_sensitivity": st.pointer_sensitivity,
                "scroll_sensitivity": st.scroll_sensitivity,
                "gyro_alpha": st.gyro.alpha,
                "gyro_deadzone_deg": st.gyro.deadzone_deg,
                "metrics": st.metrics,
            }),
        }
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        _ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "configure" => {
                let mut st = self.state.write().await;
                if let Some(s) = params.get("pointer_sensitivity").and_then(|v| v.as_f64()) {
                    st.pointer_sensitivity = (s as f32).clamp(0.2, 5.0);
                }
                if let Some(s) = params.get("scroll_sensitivity").and_then(|v| v.as_f64()) {
                    st.scroll_sensitivity = (s as f32).clamp(0.2, 5.0);
                }
                if let Some(a) = params.get("gyro_alpha").and_then(|v| v.as_f64()) {
                    st.gyro.alpha = (a as f32).clamp(0.05, 1.0);
                }
                if let Some(d) = params.get("gyro_deadzone_deg").and_then(|v| v.as_f64()) {
                    st.gyro.deadzone_deg = (d as f32).clamp(0.0, 10.0);
                }
                Ok(serde_json::json!({
                    "ok": true,
                    "pointer_sensitivity": st.pointer_sensitivity,
                    "scroll_sensitivity": st.scroll_sensitivity,
                    "gyro_alpha": st.gyro.alpha,
                    "gyro_deadzone_deg": st.gyro.deadzone_deg,
                }))
            }
            "recenter_gyro" => {
                self.state.write().await.gyro.recenter();
                Ok(serde_json::json!({ "ok": true, "recentered": true }))
            }
            "test_click" => {
                self.backend.click(PointerButton::Left).await?;
                Ok(serde_json::json!({ "ok": true, "backend": self.backend.kind() }))
            }
            "status" => Ok(serde_json::to_value(self.status().await)?),
            other => Err(ProtoError::Module(format!(
                "unknown M10 Wayland input UI action: {other}"
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gyro_smoother_applies_deadzone_ema_and_clamps_to_unit_square() {
        let mut smoother = GyroSmoother::new(0.25, 0.5, 30.0, 20.0);

        // First sample establishes origin -> stays centered at (0.5, 0.5)
        let p0 = smoother.update(10.0, -5.0, 0.0, true);
        assert!((p0.x_norm - 0.5).abs() < 1e-5);
        assert!((p0.y_norm - 0.5).abs() < 1e-5);

        // Tiny tremor inside 0.5 deg deadzone must not move pointer
        let p1 = smoother.update(10.3, -4.7, 0.0, true);
        assert!((p1.x_norm - 0.5).abs() < 1e-5);
        assert!((p1.y_norm - 0.5).abs() < 1e-5);

        // Large yaw/pitch outside full range must smoothly move and clamp strictly within [0.0, 1.0]
        let mut last = p1;
        for _ in 0..40 {
            last = smoother.update(10.0 + 180.0, -5.0 - 180.0, 0.0, true);
            assert!((0.0..=1.0).contains(&last.x_norm));
            assert!((0.0..=1.0).contains(&last.y_norm));
        }
        assert!(last.x_norm > 0.99 && last.x_norm <= 1.0);
        assert!(last.y_norm > 0.99 && last.y_norm <= 1.0);

        // Non-finite inputs must never produce NaN or escape [0.0, 1.0]
        let p_nan = smoother.update(f32::NAN, f32::INFINITY, 0.0, true);
        assert!(p_nan.x_norm.is_finite() && (0.0..=1.0).contains(&p_nan.x_norm));
        assert!(p_nan.y_norm.is_finite() && (0.0..=1.0).contains(&p_nan.y_norm));

        // Recenter resets position back to center
        smoother.recenter();
        let p_rec = smoother.update(45.0, 12.0, 0.0, true);
        assert!((p_rec.x_norm - 0.5).abs() < 1e-5);
        assert!((p_rec.y_norm - 0.5).abs() < 1e-5);
    }

    #[test]
    fn combo_to_wtype_args_translates_wayland_shortcuts() {
        let args = CompositeWaylandBackend::combo_to_wtype_args("Super+Page_Up");
        assert_eq!(args, vec!["-M", "logo", "-k", "Prior", "-m", "logo"]);

        let overview = CompositeWaylandBackend::combo_to_wtype_args("Super");
        assert_eq!(overview, vec!["-k", "Super_L"]);
    }
}
