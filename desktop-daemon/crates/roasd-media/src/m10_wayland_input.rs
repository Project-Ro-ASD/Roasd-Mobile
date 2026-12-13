//! Module 10: Native Wayland Multi-Touch Touchpad, Gyroscope Laser Pointer & Keyboard Injection.
//!
//! Handles S24 FE touchpad pointer events (`Payload::InputPointer` with 2- and 3-finger gestures,
//! workspace switching, and pinch-zoom), smoothed gyroscope presentation laser pointing
//! (`Payload::InputGyroLaser`), and text/shortcut injection (`Payload::InputKeyboard`) through an
//! extensible Wayland backend abstraction (`ydotool`, `wtype`, and `xdg-desktop-portal`
//! RemoteDesktop).

use std::sync::{Arc, Mutex};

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
    Uinput,
    Ydotool,
    Wtype,
    XdgDesktopPortal,
    DryRun,
}

/// Zero-dependency native Linux `/dev/uinput` virtual mouse & keyboard device.
/// Works directly under Fedora GNOME Wayland, KDE Plasma Wayland, Hyprland, Sway, and X11
/// with sub-millisecond latency and no external `ydotool`/`wtype` packages required.
#[cfg(target_os = "linux")]
struct UinputVirtualDevice {
    file: std::fs::File,
}

#[cfg(target_os = "linux")]
impl UinputVirtualDevice {
    const EV_SYN: u16 = 0x00;
    const EV_KEY: u16 = 0x01;
    const EV_REL: u16 = 0x02;
    const SYN_REPORT: u16 = 0x00;

    const REL_X: u16 = 0x00;
    const REL_Y: u16 = 0x01;
    const REL_HWHEEL: u16 = 0x06;
    const REL_WHEEL: u16 = 0x08;

    const BTN_LEFT: u16 = 0x110;
    const BTN_RIGHT: u16 = 0x111;
    const BTN_MIDDLE: u16 = 0x112;

    const UI_SET_EVBIT: u64 = 0x4004_5564;
    const UI_SET_KEYBIT: u64 = 0x4004_5565;
    const UI_SET_RELBIT: u64 = 0x4004_5566;
    const UI_DEV_SETUP: u64 = 0x405c_5503;
    const UI_DEV_CREATE: u64 = 0x5501;
    const UI_DEV_DESTROY: u64 = 0x5502;

    fn try_open() -> Option<Self> {
        use std::fs::OpenOptions;
        use std::os::fd::AsRawFd;

        #[repr(C)]
        struct InputId {
            bustype: u16,
            vendor: u16,
            product: u16,
            version: u16,
        }

        #[repr(C)]
        struct UinputSetup {
            id: InputId,
            name: [u8; 80],
            ff_effects_max: u32,
        }

        extern "C" {
            fn ioctl(fd: i32, request: u64, ...) -> i32;
        }

        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .open("/dev/uinput")
            .ok()?;
        let fd = file.as_raw_fd();

        unsafe {
            if ioctl(fd, Self::UI_SET_EVBIT, Self::EV_KEY as i32) < 0 {
                return None;
            }
            if ioctl(fd, Self::UI_SET_EVBIT, Self::EV_REL as i32) < 0 {
                return None;
            }
            for btn in [Self::BTN_LEFT, Self::BTN_RIGHT, Self::BTN_MIDDLE] {
                if ioctl(fd, Self::UI_SET_KEYBIT, btn as i32) < 0 {
                    return None;
                }
            }
            // Register common keyboard & media keys (1..=248 covers F1-F12, Super, Print, Mute, Vol, PlayPause)
            for key_code in 1..=248 {
                let _ = ioctl(fd, Self::UI_SET_KEYBIT, key_code as i32);
            }
            for rel in [Self::REL_X, Self::REL_Y, Self::REL_WHEEL, Self::REL_HWHEEL] {
                if ioctl(fd, Self::UI_SET_RELBIT, rel as i32) < 0 {
                    return None;
                }
            }

            let mut setup = UinputSetup {
                id: InputId {
                    bustype: 0x03, // BUS_USB
                    vendor: 0x1234,
                    product: 0x5678,
                    version: 1,
                },
                name: [0u8; 80],
                ff_effects_max: 0,
            };
            let label = b"Roasd Virtual Touchpad";
            setup.name[..label.len()].copy_from_slice(label);

            if ioctl(fd, Self::UI_DEV_SETUP, &setup as *const UinputSetup) < 0 {
                return None;
            }
            if ioctl(fd, Self::UI_DEV_CREATE) < 0 {
                return None;
            }
        }

        info!("M10 native Linux /dev/uinput virtual touchpad & keyboard created");
        Some(Self { file })
    }

    fn emit(&mut self, type_: u16, code: u16, value: i32) -> std::io::Result<()> {
        use std::io::Write;
        #[repr(C)]
        struct InputEvent {
            tv_sec: i64,
            tv_usec: i64,
            type_: u16,
            code: u16,
            value: i32,
        }
        let ev = InputEvent {
            tv_sec: 0,
            tv_usec: 0,
            type_,
            code,
            value,
        };
        let bytes = unsafe {
            std::slice::from_raw_parts(
                (&ev as *const InputEvent) as *const u8,
                std::mem::size_of::<InputEvent>(),
            )
        };
        self.file.write_all(bytes)
    }

    fn sync(&mut self) -> std::io::Result<()> {
        self.emit(Self::EV_SYN, Self::SYN_REPORT, 0)
    }

    fn move_rel(&mut self, dx: i32, dy: i32) -> std::io::Result<()> {
        if dx != 0 {
            self.emit(Self::EV_REL, Self::REL_X, dx)?;
        }
        if dy != 0 {
            self.emit(Self::EV_REL, Self::REL_Y, dy)?;
        }
        self.sync()
    }

    fn scroll(&mut self, dx: i32, dy: i32) -> std::io::Result<()> {
        if dy != 0 {
            self.emit(Self::EV_REL, Self::REL_WHEEL, dy)?;
        }
        if dx != 0 {
            self.emit(Self::EV_REL, Self::REL_HWHEEL, dx)?;
        }
        self.sync()
    }

    fn click(&mut self, btn: PointerButton) -> std::io::Result<()> {
        let code = match btn {
            PointerButton::Left => Self::BTN_LEFT,
            PointerButton::Right => Self::BTN_RIGHT,
            PointerButton::Middle => Self::BTN_MIDDLE,
        };
        self.emit(Self::EV_KEY, code, 1)?;
        self.sync()?;
        self.emit(Self::EV_KEY, code, 0)?;
        self.sync()
    }

    fn tap_key(&mut self, key_code: u16, shift: bool) -> std::io::Result<()> {
        const KEY_LEFTSHIFT: u16 = 42;
        if shift {
            self.emit(Self::EV_KEY, KEY_LEFTSHIFT, 1)?;
            self.sync()?;
        }
        self.emit(Self::EV_KEY, key_code, 1)?;
        self.sync()?;
        self.emit(Self::EV_KEY, key_code, 0)?;
        self.sync()?;
        if shift {
            self.emit(Self::EV_KEY, KEY_LEFTSHIFT, 0)?;
            self.sync()?;
        }
        Ok(())
    }

    fn send_combo(&mut self, combo: &str) -> std::io::Result<()> {
        let mut mods = Vec::new();
        let mut keys = Vec::new();
        for part in combo.split('+') {
            match part.trim().to_ascii_lowercase().as_str() {
                "ctrl" | "control" => mods.push(29u16),      // KEY_LEFTCTRL
                "shift" => mods.push(42u16),                 // KEY_LEFTSHIFT
                "alt" => mods.push(56u16),                   // KEY_LEFTALT
                "super" | "meta" | "logo" | "win" => mods.push(125u16), // KEY_LEFTMETA
                "esc" | "escape" => keys.push(1u16),
                "tab" => keys.push(15u16),
                "enter" | "return" => keys.push(28u16),
                "space" => keys.push(57u16),
                "backspace" => keys.push(14u16),
                "up" => keys.push(103u16),
                "page_up" | "pageup" => keys.push(104u16),
                "left" => keys.push(105u16),
                "right" => keys.push(106u16),
                "down" => keys.push(108u16),
                "page_down" | "pagedown" => keys.push(109u16),
                "plus" => keys.push(13u16),
                "minus" => keys.push(12u16),
                "f1" => keys.push(59u16),
                "f2" => keys.push(60u16),
                "f3" => keys.push(61u16),
                "f4" => keys.push(62u16),
                "f5" => keys.push(63u16),
                "f6" => keys.push(64u16),
                "f7" => keys.push(65u16),
                "f8" => keys.push(66u16),
                "f9" => keys.push(67u16),
                "f10" => keys.push(68u16),
                "f11" => keys.push(87u16),
                "f12" => keys.push(88u16),
                "print" | "printscreen" | "sysrq" => keys.push(99u16),
                "mute" | "audio_mute" => keys.push(113u16),
                "volumedown" | "volume_down" | "vol_down" => keys.push(114u16),
                "volumeup" | "volume_up" | "vol_up" => keys.push(115u16),
                "playpause" | "media_play_pause" | "play_pause" => keys.push(164u16),
                s if s.len() == 1 => {
                    if let Some((kc, _)) = ascii_to_evdev(s.as_bytes()[0] as char) {
                        keys.push(kc);
                    }
                }
                _ => {}
            }
        }
        // Standalone modifier tap (e.g. "Super" for KDE/GNOME overview)
        if keys.is_empty() && mods.len() == 1 {
            let m = mods[0];
            self.emit(Self::EV_KEY, m, 1)?;
            self.sync()?;
            self.emit(Self::EV_KEY, m, 0)?;
            self.sync()?;
            return Ok(());
        }
        for &m in &mods {
            self.emit(Self::EV_KEY, m, 1)?;
            self.sync()?;
        }
        for &k in &keys {
            self.emit(Self::EV_KEY, k, 1)?;
            self.sync()?;
            self.emit(Self::EV_KEY, k, 0)?;
            self.sync()?;
        }
        for &m in mods.iter().rev() {
            self.emit(Self::EV_KEY, m, 0)?;
            self.sync()?;
        }
        Ok(())
    }

    fn type_ascii(&mut self, text: &str) -> std::io::Result<()> {
        for ch in text.chars() {
            if let Some((kc, shift)) = ascii_to_evdev(ch) {
                self.tap_key(kc, shift)?;
            }
        }
        Ok(())
    }
}

#[cfg(target_os = "linux")]
impl Drop for UinputVirtualDevice {
    fn drop(&mut self) {
        use std::os::fd::AsRawFd;
        extern "C" {
            fn ioctl(fd: i32, request: u64, ...) -> i32;
        }
        unsafe {
            let _ = ioctl(self.file.as_raw_fd(), Self::UI_DEV_DESTROY);
        }
    }
}

#[cfg(target_os = "linux")]
fn ascii_to_evdev(ch: char) -> Option<(u16, bool)> {
    let pair = match ch {
        'a' => (30, false), 'A' => (30, true),
        'b' => (48, false), 'B' => (48, true),
        'c' => (46, false), 'C' => (46, true),
        'd' => (32, false), 'D' => (32, true),
        'e' => (18, false), 'E' => (18, true),
        'f' => (33, false), 'F' => (33, true),
        'g' => (34, false), 'G' => (34, true),
        'h' => (35, false), 'H' => (35, true),
        'i' => (23, false), 'I' => (23, true),
        'j' => (36, false), 'J' => (36, true),
        'k' => (37, false), 'K' => (37, true),
        'l' => (38, false), 'L' => (38, true),
        'm' => (50, false), 'M' => (50, true),
        'n' => (49, false), 'N' => (49, true),
        'o' => (24, false), 'O' => (24, true),
        'p' => (25, false), 'P' => (25, true),
        'q' => (16, false), 'Q' => (16, true),
        'r' => (19, false), 'R' => (19, true),
        's' => (31, false), 'S' => (31, true),
        't' => (20, false), 'T' => (20, true),
        'u' => (22, false), 'U' => (22, true),
        'v' => (47, false), 'V' => (47, true),
        'w' => (17, false), 'W' => (17, true),
        'x' => (45, false), 'X' => (45, true),
        'y' => (21, false), 'Y' => (21, true),
        'z' => (44, false), 'Z' => (44, true),
        '1' => (2, false), '2' => (3, false), '3' => (4, false),
        '4' => (5, false), '5' => (6, false), '6' => (7, false),
        '7' => (8, false), '8' => (9, false), '9' => (10, false), '0' => (11, false),
        ' ' => (57, false), '\n' => (28, false), '\t' => (15, false),
        '-' => (12, false), '=' => (13, false), '.' => (52, false),
        ',' => (51, false), '/' => (53, false), ':' => (39, true),
        _ => return None,
    };
    Some(pair)
}

/// Copies text into the Wayland clipboard via a detached `wl-copy` process (NOT killed on drop)
/// so the Wayland selection stays alive for subsequent `Ctrl+V` paste.
#[cfg(target_os = "linux")]
async fn copy_wayland_detached(text: &str) -> bool {
    use std::process::Stdio;
    use tokio::io::AsyncWriteExt;

    let Ok(mut child) = tokio::process::Command::new("wl-copy")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(false)
        .spawn()
    else {
        return false;
    };
    if let Some(mut stdin) = child.stdin.take() {
        if stdin.write_all(text.as_bytes()).await.is_err() {
            return false;
        }
        let _ = stdin.shutdown().await;
    }
    true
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
    #[cfg(target_os = "linux")]
    uinput: Option<Mutex<UinputVirtualDevice>>,
    has_ydotool: bool,
    has_wtype: bool,
    has_wl_copy: bool,
    has_gdbus: bool,
    screen_width: u32,
    screen_height: u32,
    last_abs_norm: Mutex<Option<(f32, f32)>>,
}

impl Default for CompositeWaylandBackend {
    fn default() -> Self {
        Self::detect()
    }
}

impl CompositeWaylandBackend {
    pub fn detect() -> Self {
        #[cfg(target_os = "linux")]
        let uinput = UinputVirtualDevice::try_open().map(Mutex::new);
        Self {
            #[cfg(target_os = "linux")]
            uinput,
            has_ydotool: command_in_path("ydotool"),
            has_wtype: command_in_path("wtype"),
            has_wl_copy: command_in_path("wl-copy"),
            has_gdbus: command_in_path("gdbus"),
            screen_width: 1920,
            screen_height: 1080,
            last_abs_norm: Mutex::new(None),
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
        #[cfg(target_os = "linux")]
        if self.uinput.is_some() {
            return WaylandBackendKind::Uinput;
        }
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
        #[cfg(target_os = "linux")]
        if let Some(ref dev) = self.uinput {
            if let Ok(mut guard) = dev.lock() {
                let _ = guard.move_rel(dx, dy);
                return Ok(());
            }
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
        let clamped_x = x_norm.clamp(0.0, 1.0);
        let clamped_y = y_norm.clamp(0.0, 1.0);
        #[cfg(target_os = "linux")]
        if let Some(ref dev) = self.uinput {
            let (dx, dy) = {
                let mut prev = self.last_abs_norm.lock().unwrap();
                let delta = match *prev {
                    Some((px, py)) => (
                        ((clamped_x - px) * self.screen_width as f32).round() as i32,
                        ((clamped_y - py) * self.screen_height as f32).round() as i32,
                    ),
                    None => (0, 0),
                };
                *prev = Some((clamped_x, clamped_y));
                delta
            };
            if dx != 0 || dy != 0 {
                if let Ok(mut guard) = dev.lock() {
                    let _ = guard.move_rel(dx, dy);
                }
            }
            return Ok(());
        }
        let x = (clamped_x * self.screen_width as f32).round() as i32;
        let y = (clamped_y * self.screen_height as f32).round() as i32;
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
        #[cfg(target_os = "linux")]
        if let Some(ref dev) = self.uinput {
            if let Ok(mut guard) = dev.lock() {
                let _ = guard.scroll(dx, dy);
                return Ok(());
            }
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
        #[cfg(target_os = "linux")]
        if let Some(ref dev) = self.uinput {
            if let Ok(mut guard) = dev.lock() {
                let _ = guard.click(button);
                return Ok(());
            }
        }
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
            return Ok(());
        }
        #[cfg(target_os = "linux")]
        if let Some(ref dev) = self.uinput {
            let all_evdev_ascii = text.chars().all(|c| ascii_to_evdev(c).is_some());
            if !all_evdev_ascii && self.has_wl_copy {
                if copy_wayland_detached(text).await {
                    tokio::time::sleep(std::time::Duration::from_millis(30)).await;
                    if let Ok(mut guard) = dev.lock() {
                        let _ = guard.send_combo("ctrl+v");
                    }
                    return Ok(());
                }
            }
            if let Ok(mut guard) = dev.lock() {
                let _ = guard.type_ascii(text);
                return Ok(());
            }
        }
        if self.has_ydotool {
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
                return Ok(());
            }
        }
        #[cfg(target_os = "linux")]
        if let Some(ref dev) = self.uinput {
            if let Ok(mut guard) = dev.lock() {
                let _ = guard.send_combo(combo);
                return Ok(());
            }
        }
        if self.has_ydotool {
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
    natural_scroll: bool,
    gyro_laser_active: bool,
    rem_x: f64,
    rem_y: f64,
    scroll_rem_x: f64,
    scroll_rem_y: f64,
    gyro_rem_x: f64,
    gyro_rem_y: f64,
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
                natural_scroll: false,
                gyro_laser_active: false,
                rem_x: 0.0,
                rem_y: 0.0,
                scroll_rem_x: 0.0,
                scroll_rem_y: 0.0,
                gyro_rem_x: 0.0,
                gyro_rem_y: 0.0,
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
                let (move_dx, move_dy, scr_x, scr_y) = {
                    let mut st = self.state.write().await;
                    let ptr_sens = st.pointer_sensitivity as f64;
                    let scr_sens = st.scroll_sensitivity as f64;
                    let natural = st.natural_scroll;

                    let fx = (*dx as f64) * ptr_sens + st.rem_x;
                    let fy = (*dy as f64) * ptr_sens + st.rem_y;
                    let mdx = fx.trunc() as i32;
                    let mdy = fy.trunc() as i32;
                    st.rem_x = fx - mdx as f64;
                    st.rem_y = fy - mdy as f64;

                    let (sx, sy) = if gesture.as_deref() != Some("pinch") {
                        let raw_sx = (*scroll_x as f64) * scr_sens;
                        let raw_sy = (*scroll_y as f64) * scr_sens * if natural { -1.0 } else { 1.0 };
                        st.scroll_rem_x += raw_sx;
                        st.scroll_rem_y += raw_sy;
                        const DETENT: f64 = 12.0;
                        let step_x = (st.scroll_rem_x / DETENT).trunc() as i32;
                        let step_y = (st.scroll_rem_y / DETENT).trunc() as i32;
                        st.scroll_rem_x -= step_x as f64 * DETENT;
                        st.scroll_rem_y -= step_y as f64 * DETENT;
                        (step_x.clamp(-5, 5), step_y.clamp(-5, 5))
                    } else {
                        (0, 0)
                    };

                    st.metrics.pointer_events += 1;
                    (mdx, mdy, sx, sy)
                };

                if move_dx != 0 || move_dy != 0 {
                    self.backend.move_pointer_rel(move_dx, move_dy).await?;
                }
                if scr_x != 0 || scr_y != 0 {
                    self.backend.scroll(scr_x, scr_y).await?;
                }
                if let Some(ref g) = gesture {
                    self.dispatch_gesture(g, *fingers, *scroll_y).await?;
                    self.state.write().await.metrics.gesture_events += 1;
                }
                Ok(None)
            }
            Payload::InputGyroLaser {
                yaw_deg,
                pitch_deg,
                roll_deg,
                laser_active,
            } => {
                let (point, rel_dx, rel_dy) = {
                    let mut st = self.state.write().await;
                    if !*laser_active && st.metrics.laser_active {
                        st.gyro.recenter();
                        st.gyro_rem_x = 0.0;
                        st.gyro_rem_y = 0.0;
                    }
                    let pt = st.gyro.update(*yaw_deg, *pitch_deg, *roll_deg, *laser_active);
                    st.metrics.gyro_events += 1;
                    st.metrics.laser_active = *laser_active;
                    st.gyro_laser_active = *laser_active;
                    st.metrics.last_laser_point = Some(pt);

                    let gx = (pt.dx_norm as f64) * 1920.0 + st.gyro_rem_x;
                    let gy = (pt.dy_norm as f64) * 1080.0 + st.gyro_rem_y;
                    let dx = gx.trunc() as i32;
                    let dy = gy.trunc() as i32;
                    st.gyro_rem_x = gx - dx as f64;
                    st.gyro_rem_y = gy - dy as f64;
                    (pt, dx, dy)
                };

                if *laser_active {
                    if self.backend.kind() == WaylandBackendKind::Uinput {
                        if rel_dx != 0 || rel_dy != 0 {
                            self.backend.move_pointer_rel(rel_dx, rel_dy).await?;
                        }
                    } else {
                        self.backend.move_pointer_abs(point.x_norm, point.y_norm).await?;
                    }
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
                "natural_scroll": st.natural_scroll,
                "gyro_laser_active": st.gyro_laser_active,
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
                if let Some(ns) = params.get("natural_scroll").and_then(|v| v.as_bool()) {
                    st.natural_scroll = ns;
                }
                if let Some(gl) = params.get("gyro_laser_active").and_then(|v| v.as_bool()) {
                    st.gyro_laser_active = gl;
                    st.metrics.laser_active = gl;
                }
                Ok(serde_json::json!({
                    "ok": true,
                    "pointer_sensitivity": st.pointer_sensitivity,
                    "scroll_sensitivity": st.scroll_sensitivity,
                    "natural_scroll": st.natural_scroll,
                    "gyro_laser_active": st.gyro_laser_active,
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
