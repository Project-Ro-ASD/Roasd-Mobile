//! Module M04: Live Filesystem Mount — High-speed local WebDAV server (Axum on port 47893)
//! with per-session Bearer/Basic authentication and GNOME GVFS / Dolphin mount helpers.

use std::net::SocketAddr;
use std::path::{Component, Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use axum::body::Body;
use axum::extract::State;
use axum::http::{header, HeaderMap, Request, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Router;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chrono::{DateTime, Utc};
use directories::ProjectDirs;
use roasd_proto::ports;
use roasd_proto::{
    DaemonEvent, Envelope, ModuleContext, ModuleId, ModuleState, ModuleStatus, Payload, ProtoError,
    ProtoResult, RoasdModule,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::fs;
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::net::TcpListener;
use tokio::process::Command;
use tokio::sync::{oneshot, Mutex, RwLock};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};
use uuid::Uuid;

const MAX_UPLOAD_BYTES: usize = 512 * 1024 * 1024; // 512 MiB per WebDAV PUT request

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RemoteMountInfo {
    pub webdav_url: String,
    pub auth_token: String,
    pub root_label: String,
    pub read_only: bool,
    pub updated_at: DateTime<Utc>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MountHelperCommands {
    pub webdav_url: String,
    pub gvfs_uri: String,
    pub gvfs_auth_uri: String,
    pub gio_mount_cmd: String,
    pub gio_unmount_cmd: String,
    pub dolphin_url: String,
    pub nautilus_cmd: String,
    pub rclone_mount_cmd: String,
}

struct WebDavState {
    root_dir: PathBuf,
    auth_token: RwLock<String>,
    read_only: AtomicBool,
    requests_served: AtomicU64,
    bytes_served: AtomicU64,
    bytes_written: AtomicU64,
}

struct FilesystemInner {
    state: ModuleState,
    enabled: bool,
    bind_port: u16,
    bound_addr: Option<SocketAddr>,
    root_label: String,
    gvfs_mounted: bool,
    remote_mount: Option<RemoteMountInfo>,
}

pub struct LiveFilesystemModule {
    inner: Arc<RwLock<FilesystemInner>>,
    webdav: Arc<WebDavState>,
    shutdown_tx: Arc<Mutex<Option<oneshot::Sender<()>>>>,
    server_task: Arc<Mutex<Option<JoinHandle<()>>>>,
}

impl Default for LiveFilesystemModule {
    fn default() -> Self {
        Self::new()
    }
}

impl LiveFilesystemModule {
    pub fn new() -> Self {
        Self::with_config(default_webdav_root(), ports::WEBDAV_FS_HTTP, "S24 FE Live FS")
    }

    pub fn with_config(root_dir: PathBuf, bind_port: u16, root_label: impl Into<String>) -> Self {
        let token = generate_session_token();
        Self {
            inner: Arc::new(RwLock::new(FilesystemInner {
                state: ModuleState::Inactive,
                enabled: true,
                bind_port,
                bound_addr: None,
                root_label: root_label.into(),
                gvfs_mounted: false,
                remote_mount: None,
            })),
            webdav: Arc::new(WebDavState {
                root_dir,
                auth_token: RwLock::new(token),
                read_only: AtomicBool::new(false),
                requests_served: AtomicU64::new(0),
                bytes_served: AtomicU64::new(0),
                bytes_written: AtomicU64::new(0),
            }),
            shutdown_tx: Arc::new(Mutex::new(None)),
            server_task: Arc::new(Mutex::new(None)),
        }
    }

    pub async fn auth_token(&self) -> String {
        self.webdav.auth_token.read().await.clone()
    }

    pub async fn bound_addr(&self) -> Option<SocketAddr> {
        self.inner.read().await.bound_addr
    }

    pub async fn mount_commands(&self) -> MountHelperCommands {
        let port = {
            let guard = self.inner.read().await;
            guard
                .bound_addr
                .map(|a| a.port())
                .unwrap_or(guard.bind_port)
        };
        let token = self.webdav.auth_token.read().await.clone();
        build_mount_commands("127.0.0.1", port, &token)
    }

    async fn build_mount_info_payload(&self) -> Payload {
        let (port, root_label) = {
            let guard = self.inner.read().await;
            let p = guard
                .bound_addr
                .map(|a| a.port())
                .unwrap_or(guard.bind_port);
            (p, guard.root_label.clone())
        };
        let auth_token = self.webdav.auth_token.read().await.clone();
        let read_only = self.webdav.read_only.load(Ordering::SeqCst);

        Payload::FilesystemMountInfo {
            webdav_url: format!("http://127.0.0.1:{}/", port),
            auth_token,
            root_label,
            read_only,
        }
    }
}

pub fn build_mount_commands(host: &str, port: u16, token: &str) -> MountHelperCommands {
    let webdav_url = format!("http://{}:{}/", host, port);
    let gvfs_uri = format!("dav://{}:{}/", host, port);
    let gvfs_auth_uri = format!("dav://roasd:{}@{}:{}/", token, host, port);
    MountHelperCommands {
        webdav_url,
        gvfs_uri: gvfs_uri.clone(),
        gvfs_auth_uri: gvfs_auth_uri.clone(),
        gio_mount_cmd: format!("gio mount '{}'", gvfs_uri),
        gio_unmount_cmd: format!("gio mount -u '{}'", gvfs_uri),
        dolphin_url: format!("webdav://{}:{}/", host, port),
        nautilus_cmd: format!("nautilus '{}'", gvfs_uri),
        rclone_mount_cmd: format!(
            "rclone mount :webdav: ~/RoasdPhone --webdav-url http://{}:{}/ --webdav-user roasd --vfs-cache-mode writes",
            host, port
        ),
    }
}

#[async_trait]
impl RoasdModule for LiveFilesystemModule {
    fn id(&self) -> ModuleId {
        ModuleId::M04LiveFilesystem
    }

    async fn start(&self, ctx: ModuleContext) -> ProtoResult<()> {
        fs::create_dir_all(&self.webdav.root_dir).await?;

        let port = self.inner.read().await.bind_port;
        let bind_addr = SocketAddr::from(([127, 0, 0, 1], port));
        let listener = TcpListener::bind(bind_addr).await?;
        let actual_addr = listener.local_addr()?;

        let router = build_webdav_router(Arc::clone(&self.webdav));
        let (tx, rx) = oneshot::channel::<()>();

        let handle = tokio::spawn(async move {
            let serve_res = axum::serve(listener, router)
                .with_graceful_shutdown(async move {
                    let _ = rx.await;
                })
                .await;
            if let Err(err) = serve_res {
                warn!(error = %err, "M04 WebDAV server exited with error");
            }
        });

        *self.shutdown_tx.lock().await = Some(tx);
        *self.server_task.lock().await = Some(handle);

        {
            let mut guard = self.inner.write().await;
            guard.bound_addr = Some(actual_addr);
            guard.state = ModuleState::Active;
        }

        info!(
            addr = %actual_addr,
            root = %self.webdav.root_dir.display(),
            "M04 LiveFilesystemModule WebDAV server started"
        );

        let mount_payload = self.build_mount_info_payload().await;
        let _ = ctx.outbound_tx.send(Envelope::new(
            ModuleId::M04LiveFilesystem,
            &ctx.local_device.device_id,
            mount_payload,
        ));
        let _ = ctx
            .event_tx
            .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
        Ok(())
    }

    async fn stop(&self) -> ProtoResult<()> {
        if let Some(tx) = self.shutdown_tx.lock().await.take() {
            let _ = tx.send(());
        }
        if let Some(handle) = self.server_task.lock().await.take() {
            let _ = handle.await;
        }
        let mut guard = self.inner.write().await;
        guard.state = ModuleState::Inactive;
        guard.bound_addr = None;
        Ok(())
    }

    async fn handle_envelope(
        &self,
        envelope: &Envelope,
        ctx: &ModuleContext,
    ) -> ProtoResult<Option<Envelope>> {
        match &envelope.payload {
            Payload::FilesystemMountInfo {
                webdav_url,
                auth_token,
                root_label,
                read_only,
            } => {
                {
                    let mut guard = self.inner.write().await;
                    guard.remote_mount = Some(RemoteMountInfo {
                        webdav_url: webdav_url.clone(),
                        auth_token: auth_token.clone(),
                        root_label: root_label.clone(),
                        read_only: *read_only,
                        updated_at: Utc::now(),
                    });
                }
                info!(
                    remote_url = %webdav_url,
                    label = %root_label,
                    "Updated remote S24 FE FilesystemMountInfo"
                );
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));

                let reply = Envelope::new(
                    ModuleId::M04LiveFilesystem,
                    &ctx.local_device.device_id,
                    self.build_mount_info_payload().await,
                );
                Ok(Some(reply))
            }
            _ => Err(ProtoError::UnsupportedPayload(self.id())),
        }
    }

    async fn status(&self) -> ModuleStatus {
        let guard = self.inner.read().await;
        let port = guard
            .bound_addr
            .map(|a| a.port())
            .unwrap_or(guard.bind_port);
        let read_only = self.webdav.read_only.load(Ordering::SeqCst);
        let requests = self.webdav.requests_served.load(Ordering::Relaxed);
        let bytes_served = self.webdav.bytes_served.load(Ordering::Relaxed);
        let bytes_written = self.webdav.bytes_written.load(Ordering::Relaxed);

        let summary = if guard.state == ModuleState::Active {
            if read_only {
                "Canlı dosya erişimi açık (salt okunur)".to_string()
            } else {
                "Canlı dosya erişimi açık".to_string()
            }
        } else {
            "Kapalı".to_string()
        };

        ModuleStatus {
            id: self.id(),
            number: self.id().number(),
            title: self.id().title().to_string(),
            state: guard.state,
            enabled: guard.enabled,
            summary,
            metrics: json!({
                "webdav_url": format!("http://127.0.0.1:{}/", port),
                "gvfs_uri": format!("dav://127.0.0.1:{}/", port),
                "dolphin_url": format!("webdav://127.0.0.1:{}/", port),
                "root_dir": self.webdav.root_dir,
                "root_label": guard.root_label,
                "read_only": read_only,
                "gvfs_mounted": guard.gvfs_mounted,
                "requests_served": requests,
                "bytes_served": bytes_served,
                "bytes_written": bytes_written,
                "remote_mount_available": guard.remote_mount.is_some(),
            }),
        }
    }

    async fn handle_ui_action(
        &self,
        action: &str,
        params: serde_json::Value,
        ctx: &ModuleContext,
    ) -> ProtoResult<serde_json::Value> {
        match action {
            "mount_info" | "status" => {
                let cmds = self.mount_commands().await;
                let token = self.auth_token().await;
                let guard = self.inner.read().await;
                Ok(json!({
                    "root_label": guard.root_label,
                    "root_dir": self.webdav.root_dir,
                    "read_only": self.webdav.read_only.load(Ordering::SeqCst),
                    "auth_token": token,
                    "gvfs_mounted": guard.gvfs_mounted,
                    "commands": cmds,
                    "remote_mount": guard.remote_mount,
                }))
            }
            "mount" => {
                let cmds = self.mount_commands().await;
                let remote_mount = self.inner.read().await.remote_mount.clone();
                let explicit_raw = params
                    .get("uri")
                    .or_else(|| params.get("url"))
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty());

                let uri = match explicit_raw {
                    Some(raw) => {
                        let token = remote_mount
                            .as_ref()
                            .map(|rm| rm.auth_token.as_str())
                            .filter(|t| !t.is_empty());
                        build_authenticated_dav_uri(raw, token)
                    }
                    None => {
                        if let Some(ref rm) = remote_mount {
                            build_authenticated_dav_uri(&rm.webdav_url, Some(&rm.auth_token))
                        } else {
                            cmds.gvfs_auth_uri.clone()
                        }
                    }
                };

                let (ok, stdout, stderr) = run_gio_command(&["mount", &uri]).await;
                let stderr_lower = stderr.to_ascii_lowercase();
                let already_mounted = stderr_lower.contains("already mounted")
                    || stderr_lower.contains("zaten bağlı");
                let mounted = ok || already_mounted;

                let mut opened = false;
                if mounted {
                    {
                        let mut guard = self.inner.write().await;
                        guard.gvfs_mounted = true;
                    }
                    opened = crate::spawn_open_uri_in_file_manager(&uri);
                }
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(json!({
                    "mounted": mounted,
                    "uri": uri,
                    "opened": opened,
                    "command": format!("gio mount '{}'", uri),
                    "stdout": stdout,
                    "stderr": stderr,
                    "commands": cmds,
                }))
            }
            "unmount" => {
                let cmds = self.mount_commands().await;
                let remote_mount = self.inner.read().await.remote_mount.clone();
                let explicit_raw = params
                    .get("uri")
                    .or_else(|| params.get("url"))
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty());

                let uri = match explicit_raw {
                    Some(raw) => {
                        let token = remote_mount
                            .as_ref()
                            .map(|rm| rm.auth_token.as_str())
                            .filter(|t| !t.is_empty());
                        build_authenticated_dav_uri(raw, token)
                    }
                    None => {
                        if let Some(ref rm) = remote_mount {
                            build_authenticated_dav_uri(&rm.webdav_url, Some(&rm.auth_token))
                        } else {
                            cmds.gvfs_auth_uri.clone()
                        }
                    }
                };

                let (ok, stdout, stderr) = run_gio_command(&["mount", "-u", &uri]).await;
                if ok {
                    let mut guard = self.inner.write().await;
                    guard.gvfs_mounted = false;
                }
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(json!({
                    "unmounted": ok,
                    "uri": uri,
                    "stdout": stdout,
                    "stderr": stderr,
                }))
            }
            "set_read_only" => {
                let ro = params
                    .get("read_only")
                    .and_then(|v| v.as_bool())
                    .ok_or_else(|| {
                        ProtoError::Module("missing boolean 'read_only' parameter".to_string())
                    })?;
                self.webdav.read_only.store(ro, Ordering::SeqCst);
                let _ = ctx
                    .event_tx
                    .send(DaemonEvent::ModuleStatusUpdated(self.status().await));
                Ok(json!({ "read_only": ro }))
            }
            "rotate_token" => {
                let new_token = generate_session_token();
                *self.webdav.auth_token.write().await = new_token.clone();
                let payload = self.build_mount_info_payload().await;
                let _ = ctx.outbound_tx.send(Envelope::new(
                    ModuleId::M04LiveFilesystem,
                    &ctx.local_device.device_id,
                    payload,
                ));
                Ok(json!({
                    "auth_token": new_token,
                    "commands": self.mount_commands().await,
                }))
            }
            other => Err(ProtoError::Module(format!(
                "unknown M04 UI action '{}'",
                other
            ))),
        }
    }
}

fn build_webdav_router(state: Arc<WebDavState>) -> Router {
    Router::new().fallback(webdav_handler).with_state(state)
}

async fn webdav_handler(State(state): State<Arc<WebDavState>>, req: Request<Body>) -> Response {
    state.requests_served.fetch_add(1, Ordering::Relaxed);

    let method = req.method().as_str().to_uppercase();
    let raw_path = req.uri().path().to_string();

    if !is_authorized(req.headers(), &state).await {
        return Response::builder()
            .status(StatusCode::UNAUTHORIZED)
            .header(
                header::WWW_AUTHENTICATE,
                "Bearer realm=\"Roasd-FS\", Basic realm=\"Roasd-FS\"",
            )
            .body(Body::from("Unauthorized"))
            .unwrap_or_else(|_| StatusCode::UNAUTHORIZED.into_response());
    }

    if method == "OPTIONS" {
        return Response::builder()
            .status(StatusCode::OK)
            .header("DAV", "1, 2")
            .header("MS-Author-Via", "DAV")
            .header(
                header::ALLOW,
                "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, PROPFIND, MOVE",
            )
            .body(Body::empty())
            .unwrap_or_else(|_| StatusCode::OK.into_response());
    }

    let (norm_rel, target_path) = match resolve_safe_path(&state.root_dir, &raw_path) {
        Ok(pair) => pair,
        Err(status) => return status.into_response(),
    };

    debug!(method = %method, path = %norm_rel, "Handling WebDAV request");

    match method.as_str() {
        "PROPFIND" => handle_propfind(&target_path, &norm_rel, req.headers()).await,
        "GET" => handle_get_or_head(&state, &target_path, req.headers(), false).await,
        "HEAD" => handle_get_or_head(&state, &target_path, req.headers(), true).await,
        "PUT" => handle_put(&state, &target_path, req).await,
        "MKCOL" => handle_mkcol(&state, &target_path).await,
        "DELETE" => handle_delete(&state, &target_path).await,
        "MOVE" => handle_move(&state, &target_path, req.headers()).await,
        _ => StatusCode::METHOD_NOT_ALLOWED.into_response(),
    }
}

async fn is_authorized(headers: &HeaderMap, state: &WebDavState) -> bool {
    let expected = state.auth_token.read().await;
    let Some(auth_val) = headers.get(header::AUTHORIZATION).and_then(|v| v.to_str().ok()) else {
        return false;
    };

    if let Some(bearer) = auth_val.strip_prefix("Bearer ").or_else(|| auth_val.strip_prefix("bearer ")) {
        return constant_time_eq(bearer.trim().as_bytes(), expected.as_bytes());
    }

    if let Some(basic_b64) = auth_val.strip_prefix("Basic ").or_else(|| auth_val.strip_prefix("basic ")) {
        if let Ok(decoded) = B64.decode(basic_b64.trim()) {
            if let Ok(creds) = String::from_utf8(decoded) {
                if let Some((_, pass)) = creds.split_once(':') {
                    return constant_time_eq(pass.as_bytes(), expected.as_bytes());
                }
            }
        }
    }

    false
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

async fn handle_propfind(target_path: &Path, norm_rel: &str, headers: &HeaderMap) -> Response {
    let meta = match fs::metadata(target_path).await {
        Ok(m) => m,
        Err(_) => return StatusCode::NOT_FOUND.into_response(),
    };

    let depth = headers
        .get("Depth")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("1")
        .trim();

    let mut xml = String::from(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:multistatus xmlns:D=\"DAV:\">\n",
    );

    let root_href = build_href(norm_rel, meta.is_dir());
    let root_name = if norm_rel.is_empty() {
        "/"
    } else {
        norm_rel.rsplit('/').next().unwrap_or(norm_rel)
    };
    append_propfind_response(&mut xml, &root_href, root_name, &meta);

    if meta.is_dir() && depth != "0" {
        if let Ok(mut rd) = fs::read_dir(target_path).await {
            let mut children = Vec::new();
            while let Ok(Some(entry)) = rd.next_entry().await {
                if let Ok(cmeta) = entry.metadata().await {
                    let name = entry.file_name().to_string_lossy().to_string();
                    children.push((name, cmeta));
                }
            }
            children.sort_by(|a, b| a.0.cmp(&b.0));

            for (name, cmeta) in children {
                let child_rel = if norm_rel.is_empty() {
                    name.clone()
                } else {
                    format!("{}/{}", norm_rel, name)
                };
                let href = build_href(&child_rel, cmeta.is_dir());
                append_propfind_response(&mut xml, &href, &name, &cmeta);
            }
        }
    }

    xml.push_str("</D:multistatus>\n");

    Response::builder()
        .status(StatusCode::MULTI_STATUS)
        .header(header::CONTENT_TYPE, "application/xml; charset=\"utf-8\"")
        .body(Body::from(xml))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

fn append_propfind_response(
    xml: &mut String,
    href: &str,
    display_name: &str,
    meta: &std::fs::Metadata,
) {
    let is_dir = meta.is_dir();
    let last_mod = meta
        .modified()
        .ok()
        .map(format_http_date)
        .unwrap_or_else(|| format_http_date(std::time::SystemTime::now()));

    xml.push_str("  <D:response>\n");
    xml.push_str(&format!("    <D:href>{}</D:href>\n", xml_escape(href)));
    xml.push_str("    <D:propstat>\n");
    xml.push_str("      <D:prop>\n");
    xml.push_str(&format!(
        "        <D:displayname>{}</D:displayname>\n",
        xml_escape(display_name)
    ));
    if is_dir {
        xml.push_str("        <D:resourcetype><D:collection/></D:resourcetype>\n");
    } else {
        xml.push_str("        <D:resourcetype/>\n");
        xml.push_str(&format!(
            "        <D:getcontentlength>{}</D:getcontentlength>\n",
            meta.len()
        ));
        xml.push_str(&format!(
            "        <D:getcontenttype>{}</D:getcontenttype>\n",
            guess_mime(display_name)
        ));
    }
    xml.push_str(&format!(
        "        <D:getlastmodified>{}</D:getlastmodified>\n",
        last_mod
    ));
    xml.push_str("      </D:prop>\n");
    xml.push_str("      <D:status>HTTP/1.1 200 OK</D:status>\n");
    xml.push_str("    </D:propstat>\n");
    xml.push_str("  </D:response>\n");
}

async fn handle_get_or_head(
    state: &WebDavState,
    target_path: &Path,
    headers: &HeaderMap,
    head_only: bool,
) -> Response {
    let meta = match fs::metadata(target_path).await {
        Ok(m) => m,
        Err(_) => return StatusCode::NOT_FOUND.into_response(),
    };

    if meta.is_dir() {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }

    let file_len = meta.len();
    let mime = target_path
        .file_name()
        .and_then(|n| n.to_str())
        .map(guess_mime)
        .unwrap_or("application/octet-stream");
    let last_mod = meta
        .modified()
        .ok()
        .map(format_http_date)
        .unwrap_or_else(|| format_http_date(std::time::SystemTime::now()));

    if let Some(range_hdr) = headers.get(header::RANGE).and_then(|v| v.to_str().ok()) {
        if let Some((start, end)) = parse_byte_range(range_hdr, file_len) {
            let slice_len = end - start + 1;
            if head_only {
                return Response::builder()
                    .status(StatusCode::PARTIAL_CONTENT)
                    .header(header::CONTENT_TYPE, mime)
                    .header(header::CONTENT_LENGTH, slice_len.to_string())
                    .header(
                        header::CONTENT_RANGE,
                        format!("bytes {}-{}/{}", start, end, file_len),
                    )
                    .header(header::ACCEPT_RANGES, "bytes")
                    .header(header::LAST_MODIFIED, last_mod)
                    .body(Body::empty())
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }

            if slice_len > MAX_UPLOAD_BYTES as u64 {
                return StatusCode::PAYLOAD_TOO_LARGE.into_response();
            }

            let mut file = match fs::File::open(target_path).await {
                Ok(f) => f,
                Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
            };
            if file.seek(std::io::SeekFrom::Start(start)).await.is_err() {
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            }
            let mut buf = vec![0u8; slice_len as usize];
            if file.read_exact(&mut buf).await.is_err() {
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            }
            state
                .bytes_served
                .fetch_add(buf.len() as u64, Ordering::Relaxed);

            return Response::builder()
                .status(StatusCode::PARTIAL_CONTENT)
                .header(header::CONTENT_TYPE, mime)
                .header(header::CONTENT_LENGTH, buf.len().to_string())
                .header(
                    header::CONTENT_RANGE,
                    format!("bytes {}-{}/{}", start, end, file_len),
                )
                .header(header::ACCEPT_RANGES, "bytes")
                .header(header::LAST_MODIFIED, last_mod)
                .body(Body::from(buf))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
        } else {
            return Response::builder()
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::CONTENT_RANGE, format!("bytes */{}", file_len))
                .body(Body::empty())
                .unwrap_or_else(|_| StatusCode::RANGE_NOT_SATISFIABLE.into_response());
        }
    }

    if head_only {
        return Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, mime)
            .header(header::CONTENT_LENGTH, file_len.to_string())
            .header(header::ACCEPT_RANGES, "bytes")
            .header(header::LAST_MODIFIED, last_mod)
            .body(Body::empty())
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
    }

    if file_len > MAX_UPLOAD_BYTES as u64 {
        return StatusCode::PAYLOAD_TOO_LARGE.into_response();
    }

    match fs::read(target_path).await {
        Ok(data) => {
            state
                .bytes_served
                .fetch_add(data.len() as u64, Ordering::Relaxed);
            Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, mime)
                .header(header::CONTENT_LENGTH, data.len().to_string())
                .header(header::ACCEPT_RANGES, "bytes")
                .header(header::LAST_MODIFIED, last_mod)
                .body(Body::from(data))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
        }
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

async fn handle_put(state: &WebDavState, target_path: &Path, req: Request<Body>) -> Response {
    if state.read_only.load(Ordering::SeqCst) {
        return StatusCode::FORBIDDEN.into_response();
    }

    if let Some(parent) = target_path.parent() {
        if !parent.exists() {
            return StatusCode::CONFLICT.into_response();
        }
    }

    let existed = target_path.exists();
    let bytes = match axum::body::to_bytes(req.into_body(), MAX_UPLOAD_BYTES).await {
        Ok(b) => b,
        Err(_) => return StatusCode::PAYLOAD_TOO_LARGE.into_response(),
    };

    if let Err(err) = fs::write(target_path, &bytes).await {
        warn!(path = %target_path.display(), error = %err, "WebDAV PUT failed");
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }

    state
        .bytes_written
        .fetch_add(bytes.len() as u64, Ordering::Relaxed);

    if existed {
        StatusCode::NO_CONTENT.into_response()
    } else {
        StatusCode::CREATED.into_response()
    }
}

async fn handle_mkcol(state: &WebDavState, target_path: &Path) -> Response {
    if state.read_only.load(Ordering::SeqCst) {
        return StatusCode::FORBIDDEN.into_response();
    }
    if target_path.exists() {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }
    if let Some(parent) = target_path.parent() {
        if !parent.exists() {
            return StatusCode::CONFLICT.into_response();
        }
    }
    match fs::create_dir(target_path).await {
        Ok(()) => StatusCode::CREATED.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

async fn handle_delete(state: &WebDavState, target_path: &Path) -> Response {
    if state.read_only.load(Ordering::SeqCst) {
        return StatusCode::FORBIDDEN.into_response();
    }
    if target_path == state.root_dir {
        return StatusCode::FORBIDDEN.into_response();
    }
    let meta = match fs::metadata(target_path).await {
        Ok(m) => m,
        Err(_) => return StatusCode::NOT_FOUND.into_response(),
    };
    let res = if meta.is_dir() {
        fs::remove_dir_all(target_path).await
    } else {
        fs::remove_file(target_path).await
    };
    match res {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

async fn handle_move(state: &WebDavState, source_path: &Path, headers: &HeaderMap) -> Response {
    if state.read_only.load(Ordering::SeqCst) {
        return StatusCode::FORBIDDEN.into_response();
    }
    if !source_path.exists() {
        return StatusCode::NOT_FOUND.into_response();
    }
    let Some(dest_hdr) = headers.get("Destination").and_then(|v| v.to_str().ok()) else {
        return StatusCode::BAD_REQUEST.into_response();
    };

    let dest_uri_path = extract_path_from_destination(dest_hdr);
    let (_, dest_path) = match resolve_safe_path(&state.root_dir, dest_uri_path) {
        Ok(p) => p,
        Err(status) => return status.into_response(),
    };

    if let Some(parent) = dest_path.parent() {
        if !parent.exists() {
            return StatusCode::CONFLICT.into_response();
        }
    }

    let existed = dest_path.exists();
    match fs::rename(source_path, &dest_path).await {
        Ok(()) => {
            if existed {
                StatusCode::NO_CONTENT.into_response()
            } else {
                StatusCode::CREATED.into_response()
            }
        }
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

fn extract_path_from_destination(dest: &str) -> &str {
    if let Some(idx) = dest.find("://") {
        let rest = &dest[idx + 3..];
        if let Some(slash) = rest.find('/') {
            return &rest[slash..];
        }
        return "/";
    }
    dest
}

fn resolve_safe_path(root: &Path, raw_uri_path: &str) -> Result<(String, PathBuf), StatusCode> {
    let decoded = percent_decode(raw_uri_path).ok_or(StatusCode::BAD_REQUEST)?;
    if decoded.contains('\0') {
        return Err(StatusCode::BAD_REQUEST);
    }
    let trimmed = decoded.trim_matches('/');
    if trimmed.is_empty() {
        return Ok((String::new(), root.to_path_buf()));
    }

    let mut clean_segments = Vec::new();
    let mut full = root.to_path_buf();
    for comp in Path::new(trimmed).components() {
        match comp {
            Component::Normal(seg) => {
                let s = seg.to_string_lossy();
                if s.contains('\\') {
                    return Err(StatusCode::BAD_REQUEST);
                }
                clean_segments.push(s.to_string());
                full.push(seg);
            }
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(StatusCode::FORBIDDEN);
            }
        }
    }

    Ok((clean_segments.join("/"), full))
}

fn percent_decode(input: &str) -> Option<String> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            if i + 2 >= bytes.len() {
                return None;
            }
            let hi = hex_nibble(bytes[i + 1])?;
            let lo = hex_nibble(bytes[i + 2])?;
            out.push((hi << 4) | lo);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn percent_encode_segment(seg: &str) -> String {
    let mut out = String::with_capacity(seg.len());
    for &b in seg.as_bytes() {
        let is_unreserved =
            b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if is_unreserved {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn build_href(norm_rel: &str, is_dir: bool) -> String {
    if norm_rel.is_empty() {
        return "/".to_string();
    }
    let encoded = norm_rel
        .split('/')
        .map(percent_encode_segment)
        .collect::<Vec<_>>()
        .join("/");
    if is_dir {
        format!("/{}/", encoded)
    } else {
        format!("/{}", encoded)
    }
}

fn xml_escape(input: &str) -> String {
    input
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

fn format_http_date(time: std::time::SystemTime) -> String {
    DateTime::<Utc>::from(time)
        .format("%a, %d %b %Y %H:%M:%S GMT")
        .to_string()
}

fn parse_byte_range(header_val: &str, file_len: u64) -> Option<(u64, u64)> {
    if file_len == 0 {
        return None;
    }
    let spec = header_val.strip_prefix("bytes=")?.split(',').next()?.trim();
    let (start_s, end_s) = spec.split_once('-')?;
    if start_s.is_empty() {
        let suffix: u64 = end_s.parse().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = file_len.saturating_sub(suffix);
        Some((start, file_len - 1))
    } else {
        let start: u64 = start_s.parse().ok()?;
        if start >= file_len {
            return None;
        }
        let end = if end_s.is_empty() {
            file_len - 1
        } else {
            end_s.parse::<u64>().ok()?.min(file_len - 1)
        };
        if start <= end {
            Some((start, end))
        } else {
            None
        }
    }
}

fn guess_mime(filename: &str) -> &'static str {
    let ext = filename
        .rsplit('.')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    match ext.as_str() {
        "txt" | "md" | "log" | "rs" | "kt" | "ts" | "js" => "text/plain; charset=utf-8",
        "json" => "application/json",
        "xml" => "application/xml",
        "html" | "htm" => "text/html; charset=utf-8",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "mp4" => "video/mp4",
        "mkv" => "video/x-matroska",
        "mp3" => "audio/mpeg",
        "ogg" | "opus" => "audio/ogg",
        "pdf" => "application/pdf",
        "zip" => "application/zip",
        _ => "application/octet-stream",
    }
}

pub fn build_authenticated_dav_uri(raw_url: &str, token: Option<&str>) -> String {
    let trimmed = raw_url.trim();
    let token = token.map(str::trim).filter(|t| !t.is_empty());

    let (scheme, rest) = if let Some(r) = trimmed.strip_prefix("http://") {
        ("dav://", r)
    } else if let Some(r) = trimmed.strip_prefix("https://") {
        ("davs://", r)
    } else if let Some(r) = trimmed.strip_prefix("dav://") {
        ("dav://", r)
    } else if let Some(r) = trimmed.strip_prefix("davs://") {
        ("davs://", r)
    } else if let Some(r) = trimmed.strip_prefix("webdav://") {
        ("dav://", r)
    } else {
        return trimmed.to_string();
    };

    let authority = rest.split('/').next().unwrap_or(rest);
    if authority.contains('@') {
        format!("{}{}", scheme, rest)
    } else if let Some(tok) = token {
        format!("{}roasd:{}@{}", scheme, tok, rest)
    } else {
        format!("{}{}", scheme, rest)
    }
}

fn generate_session_token() -> String {
    format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple())
}

async fn run_gio_command(args: &[&str]) -> (bool, String, String) {
    let mut cmd = Command::new("gio");
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    match tokio::time::timeout(Duration::from_secs(5), cmd.output()).await {
        Ok(Ok(out)) => (
            out.status.success(),
            String::from_utf8_lossy(&out.stdout).trim().to_string(),
            String::from_utf8_lossy(&out.stderr).trim().to_string(),
        ),
        Ok(Err(err)) => (
            false,
            String::new(),
            format!("gio komutu kullanılamıyor: {}", err),
        ),
        Err(_) => (
            false,
            String::new(),
            "gio komutu zaman aşımına uğradı".to_string(),
        ),
    }
}

fn default_webdav_root() -> PathBuf {
    if let Some(proj) = ProjectDirs::from("io", "roasd", "roasd-mobile") {
        return proj.cache_dir().join("webdav-root");
    }
    std::env::temp_dir().join("roasd-webdav-root")
}

#[cfg(test)]
mod tests {
    use super::*;
    use roasd_proto::DeviceInfo;
    use tokio::io::AsyncWriteExt;
    use tokio::net::TcpStream;
    use tokio::sync::broadcast;

    fn test_ctx() -> ModuleContext {
        let (outbound_tx, _) = broadcast::channel(32);
        let (event_tx, _) = broadcast::channel(32);
        ModuleContext {
            local_device: DeviceInfo {
                device_id: "fedora-test".to_string(),
                name: "Fedora".to_string(),
                os: "linux".to_string(),
                model: "VM".to_string(),
                public_key_b64: "AAAA".to_string(),
                fingerprint: "00:11".to_string(),
                protocol_version: 1,
            },
            outbound_tx,
            event_tx,
        }
    }

    async fn raw_http_request(
        addr: SocketAddr,
        method: &str,
        path: &str,
        headers: &[(&str, &str)],
        body: &[u8],
    ) -> (u16, String) {
        let mut stream = TcpStream::connect(addr).await.unwrap();
        let mut req = format!(
            "{} {} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\nContent-Length: {}\r\n",
            method,
            path,
            body.len()
        );
        for (k, v) in headers {
            req.push_str(&format!("{}: {}\r\n", k, v));
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).await.unwrap();
        if !body.is_empty() {
            stream.write_all(body).await.unwrap();
        }
        stream.flush().await.unwrap();

        let mut resp = Vec::new();
        stream.read_to_end(&mut resp).await.unwrap();
        let text = String::from_utf8_lossy(&resp).to_string();
        let status_code = text
            .lines()
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|c| c.parse::<u16>().ok())
            .unwrap_or(0);
        let resp_body = text
            .split_once("\r\n\r\n")
            .map(|(_, b)| b.to_string())
            .unwrap_or_default();
        (status_code, resp_body)
    }

    #[tokio::test]
    async fn test_webdav_propfind_mkcol_put_get_delete_with_bearer_auth() {
        let tmp = std::env::temp_dir().join(format!("roasd-m04-test-{}", Uuid::new_v4()));
        fs::create_dir_all(&tmp).await.unwrap();

        let module = LiveFilesystemModule::with_config(tmp.clone(), 0, "Test FS");
        let ctx = test_ctx();
        module.start(ctx).await.unwrap();

        let addr = module.bound_addr().await.expect("server should bind");
        let token = module.auth_token().await;
        let auth_hdr = format!("Bearer {}", token);

        // 1. Unauthenticated request must return 401.
        let (code, _) = raw_http_request(addr, "PROPFIND", "/", &[], &[]).await;
        assert_eq!(code, 401);

        // 2. MKCOL creates collection.
        let (code, _) =
            raw_http_request(addr, "MKCOL", "/DCIM", &[("Authorization", &auth_hdr)], &[]).await;
        assert_eq!(code, 201);

        // 3. PUT uploads file.
        let payload = b"Hello Galaxy S24 FE WebDAV!";
        let (code, _) = raw_http_request(
            addr,
            "PUT",
            "/DCIM/note.txt",
            &[("Authorization", &auth_hdr)],
            payload,
        )
        .await;
        assert_eq!(code, 201);

        // 4. GET retrieves exact file bytes.
        let (code, body) = raw_http_request(
            addr,
            "GET",
            "/DCIM/note.txt",
            &[("Authorization", &auth_hdr)],
            &[],
        )
        .await;
        assert_eq!(code, 200);
        assert_eq!(body.as_bytes(), payload);

        // 5. PROPFIND returns 207 Multi-Status XML listing note.txt.
        let (code, xml) = raw_http_request(
            addr,
            "PROPFIND",
            "/DCIM",
            &[("Authorization", &auth_hdr), ("Depth", "1")],
            &[],
        )
        .await;
        assert_eq!(code, 207);
        assert!(xml.contains("D:multistatus"));
        assert!(xml.contains("note.txt"));

        // 6. Path traversal must be rejected.
        let (code, _) = raw_http_request(
            addr,
            "GET",
            "/../../etc/passwd",
            &[("Authorization", &auth_hdr)],
            &[],
        )
        .await;
        assert_eq!(code, 403);

        // 7. DELETE removes file.
        let (code, _) = raw_http_request(
            addr,
            "DELETE",
            "/DCIM/note.txt",
            &[("Authorization", &auth_hdr)],
            &[],
        )
        .await;
        assert_eq!(code, 204);

        let (code, _) = raw_http_request(
            addr,
            "GET",
            "/DCIM/note.txt",
            &[("Authorization", &auth_hdr)],
            &[],
        )
        .await;
        assert_eq!(code, 404);

        module.stop().await.unwrap();
        let _ = fs::remove_dir_all(&tmp).await;
    }

    #[test]
    fn test_build_authenticated_dav_uri() {
        assert_eq!(
            build_authenticated_dav_uri("http://192.168.1.42:47893/", Some("secret123")),
            "dav://roasd:secret123@192.168.1.42:47893/"
        );
        assert_eq!(
            build_authenticated_dav_uri("dav://192.168.1.42:47893/", Some("tok")),
            "dav://roasd:tok@192.168.1.42:47893/"
        );
        assert_eq!(
            build_authenticated_dav_uri("dav://roasd:already@192.168.1.42:47893/", Some("tok")),
            "dav://roasd:already@192.168.1.42:47893/"
        );
    }
}
