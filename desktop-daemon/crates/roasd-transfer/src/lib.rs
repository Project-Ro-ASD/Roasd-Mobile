//! File transfer, folder sync, live WebDAV filesystem, and smart rich clipboard modules
//! for Roasd-Mobile (Modules M02, M03, M04, and M05).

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
