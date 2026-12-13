//! File transfer, folder sync, live WebDAV filesystem, and smart rich clipboard modules
//! for Roasd-Mobile (Modules M02, M03, M04, and M05).

use std::path::Path;
use std::process::{Command as StdCommand, Stdio};

pub mod m02_resumable;
pub mod m03_dropzone;
pub mod m04_filesystem;
pub mod m05_clipboard;

pub use m02_resumable::{
    PartSidecarMeta, ResumableTransferModule, TransferDirection, TransferRecord, TransferState,
};
pub use m03_dropzone::{
    DropZoneConfig, DropZoneSyncModule, EchoSuppressor, ManifestDiff, SyncConflict,
};
pub use m04_filesystem::{LiveFilesystemModule, MountHelperCommands, RemoteMountInfo};
pub use m05_clipboard::{
    ClipboardBackend, ClipboardHistoryEntry, PrivacyDecision, PrivacyFilter, SmartClipboardModule,
};

/// Spawns a detached Fedora desktop notification (`notify-send -a "Roasd-Mobile"`).
pub(crate) fn spawn_notify(title: &str, body: &str) -> bool {
    if cfg!(test) {
        return false;
    }
    StdCommand::new("notify-send")
        .args(["-a", "Roasd-Mobile", title, body])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
}

/// Reveals a file in Dolphin (`dolphin --select <path>`), falling back to `xdg-open <parent_dir>`.
pub(crate) fn spawn_reveal_file(path: &Path) -> bool {
    if cfg!(test) {
        return false;
    }
    if StdCommand::new("dolphin")
        .arg("--select")
        .arg(path)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
    {
        return true;
    }
    let fallback = path.parent().unwrap_or(path);
    StdCommand::new("xdg-open")
        .arg(fallback)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
}

/// Opens a folder or path with `xdg-open`, falling back to `dolphin`.
pub(crate) fn spawn_open_dir(path: &Path) -> bool {
    if cfg!(test) {
        return false;
    }
    if StdCommand::new("xdg-open")
        .arg(path)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
    {
        return true;
    }
    StdCommand::new("dolphin")
        .arg(path)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
}

/// Opens a URI (such as `dav://...` or `webdav://...`) in Dolphin, falling back to `xdg-open`.
pub(crate) fn spawn_open_uri_in_file_manager(uri: &str) -> bool {
    if cfg!(test) {
        return false;
    }
    if StdCommand::new("dolphin")
        .arg(uri)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
    {
        return true;
    }
    StdCommand::new("xdg-open")
        .arg(uri)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .is_ok()
}
