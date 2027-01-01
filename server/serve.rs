// Server mode for Bob on Android (`bob serve`): serves the live 3D viewer + editor UI
// and a Streamable-HTTP MCP endpoint on 127.0.0.1, then prints the URL as the first
// stdout line so the Android host app opens it full-screen in a WebView.
//
// Uses only Rust's standard library: HTTP/1.1 + SSE server, JSON parser/serializer,
// style hint scanner, live build/render jobs, and MCP JSON-RPC 2.0 over Streamable HTTP.
// Re-executes this binary (`bob eval` / `bob spec` / `bob inspect`) for isolated runs.
#![allow(dead_code, unused_variables, unused_mut, unused_imports, unused_assignments)]

use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read as IoRead, Write as IoWrite};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const SERVER_VERSION: &str = "0.4.0";
const MODERN: &[&str] = &["2026-07-28"];
const LEGACY: &[&str] = &["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];
const IMAGE_BYTES: usize = 4_000_000;
const SHOW_WIDTH: usize = 512;
const MESH_EXTS: &[&str] = &["glb", "stl", "obj", "3mf"];
const PICTURE_EXTS: &[&str] = &["png", "gif", "y4m"];
// (format, Content-Type, download filename) for the in-app export endpoint.
const EXPORT_FORMATS: &[(&str, &str, &str)] = &[
    ("glb", "model/gltf-binary", "bob-model.glb"),
    ("stl", "model/stl", "bob-model.stl"),
    ("obj", "model/obj", "bob-model.obj"),
    ("3mf", "model/3mf", "bob-model.3mf"),
    ("png", "image/png", "bob-render.png"),
    ("gif", "image/gif", "bob-clip.gif"),
    ("y4m", "video/x-y4m", "bob-clip.y4m"),
    ("html", "text/html; charset=utf-8", "bob-viewer.html"),
];
const INSTRUCTIONS: &str = "Bob builds solid parts and renders scenes from short scripts. Read spec once. eval checks every part: fix leaks, stray pieces and warnings. render with preview=true to check the look. Relative paths are in cwd.";

const INDEX_HTML: &str = include_str!("index.html");
const VIEW_HTML: &str = include_str!("bob-live.html");

// ---------------------------------------------------------------------------
// JSON

#[derive(Clone, Debug)]
pub enum J {
    Null,
    Bool(bool),
    Num(f64),
    S(String),
    A(Vec<J>),
    O(Vec<(String, J)>),
}

impl J {
    pub fn obj() -> J {
        J::O(Vec::new())
    }
    pub fn set(&mut self, key: &str, val: J) {
        if let J::O(pairs) = self {
            if let Some(p) = pairs.iter_mut().find(|(k, _)| k == key) {
                p.1 = val;
            } else {
                pairs.push((key.to_string(), val));
            }
        }
    }
    pub fn get(&self, key: &str) -> Option<&J> {
        match self {
            J::O(pairs) => pairs.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }
    pub fn as_str(&self) -> Option<&str> {
        match self {
            J::S(s) => Some(s),
            _ => None,
        }
    }
    pub fn as_bool(&self) -> Option<bool> {
        match self {
            J::Bool(b) => Some(*b),
            _ => None,
        }
    }
    pub fn as_f64(&self) -> Option<f64> {
        match self {
            J::Num(n) => Some(*n),
            _ => None,
        }
    }
    pub fn as_arr(&self) -> Option<&Vec<J>> {
        match self {
            J::A(a) => Some(a),
            _ => None,
        }
    }
    pub fn as_obj(&self) -> Option<&Vec<(String, J)>> {
        match self {
            J::O(o) => Some(o),
            _ => None,
        }
    }
    pub fn str_of(&self, key: &str) -> Option<&str> {
        self.get(key).and_then(|v| v.as_str())
    }
    pub fn to_json(&self) -> String {
        let mut out = String::new();
        self.write(&mut out);
        out
    }
    fn write(&self, out: &mut String) {
        match self {
            J::Null => out.push_str("null"),
            J::Bool(true) => out.push_str("true"),
            J::Bool(false) => out.push_str("false"),
            J::Num(n) => {
                if n.is_finite() {
                    if *n == n.trunc() && n.abs() < 1e15 {
                        out.push_str(&format!("{}", *n as i64));
                    } else {
                        out.push_str(&format!("{}", n));
                    }
                } else {
                    out.push_str("null");
                }
            }
            J::S(s) => write_json_string(s, out),
            J::A(items) => {
                out.push('[');
                for (i, v) in items.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    v.write(out);
                }
                out.push(']');
            }
            J::O(pairs) => {
                out.push('{');
                for (i, (k, v)) in pairs.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    write_json_string(k, out);
                    out.push(':');
                    v.write(out);
                }
                out.push('}');
            }
        }
    }
}

fn write_json_string(s: &str, out: &mut String) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '<' => out.push_str("\\u003c"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
}

pub fn parse_json(s: &str) -> Result<J, String> {
    let b = s.as_bytes();
    let mut i = 0usize;
    let v = parse_value(b, &mut i)?;
    skip_ws(b, &mut i);
    if i < b.len() {
        return Err(format!("trailing data at byte {}", i));
    }
    Ok(v)
}

fn skip_ws(b: &[u8], i: &mut usize) {
    while *i < b.len() && (b[*i] == b' ' || b[*i] == b'\t' || b[*i] == b'\n' || b[*i] == b'\r') {
        *i += 1;
    }
}

fn parse_value(b: &[u8], i: &mut usize) -> Result<J, String> {
    skip_ws(b, i);
    if *i >= b.len() {
        return Err("unexpected end of input".into());
    }
    match b[*i] {
        b'{' => {
            *i += 1;
            let mut pairs = Vec::new();
            skip_ws(b, i);
            if *i < b.len() && b[*i] == b'}' {
                *i += 1;
                return Ok(J::O(pairs));
            }
            loop {
                skip_ws(b, i);
                let key = match parse_value(b, i)? {
                    J::S(s) => s,
                    _ => return Err("object key must be a string".into()),
                };
                skip_ws(b, i);
                if *i >= b.len() || b[*i] != b':' {
                    return Err("expected ':'".into());
                }
                *i += 1;
                let val = parse_value(b, i)?;
                pairs.push((key, val));
                skip_ws(b, i);
                if *i >= b.len() {
                    return Err("unterminated object".into());
                }
                match b[*i] {
                    b',' => *i += 1,
                    b'}' => {
                        *i += 1;
                        return Ok(J::O(pairs));
                    }
                    _ => return Err("expected ',' or '}'".into()),
                }
            }
        }
        b'[' => {
            *i += 1;
            let mut items = Vec::new();
            skip_ws(b, i);
            if *i < b.len() && b[*i] == b']' {
                *i += 1;
                return Ok(J::A(items));
            }
            loop {
                let val = parse_value(b, i)?;
                items.push(val);
                skip_ws(b, i);
                if *i >= b.len() {
                    return Err("unterminated array".into());
                }
                match b[*i] {
                    b',' => *i += 1,
                    b']' => {
                        *i += 1;
                        return Ok(J::A(items));
                    }
                    _ => return Err("expected ',' or ']'".into()),
                }
            }
        }
        b'"' => {
            *i += 1;
            let mut s = String::new();
            loop {
                if *i >= b.len() {
                    return Err("unterminated string".into());
                }
                match b[*i] {
                    b'"' => {
                        *i += 1;
                        return Ok(J::S(s));
                    }
                    b'\\' => {
                        *i += 1;
                        if *i >= b.len() {
                            return Err("unterminated escape".into());
                        }
                        match b[*i] {
                            b'"' => s.push('"'),
                            b'\\' => s.push('\\'),
                            b'/' => s.push('/'),
                            b'b' => s.push('\u{8}'),
                            b'f' => s.push('\u{c}'),
                            b'n' => s.push('\n'),
                            b'r' => s.push('\r'),
                            b't' => s.push('\t'),
                            b'u' => {
                                let cp = parse_hex4(b, *i)?;
                                *i += 4;
                                let c = if (0xD800..0xDC00).contains(&cp) {
                                    if *i + 2 < b.len() && b[*i + 1] == b'\\' && b[*i + 2] == b'u' {
                                        let lo = parse_hex4(b, *i + 2)?;
                                        if !(0xDC00..0xE000).contains(&lo) {
                                            return Err("bad low surrogate".into());
                                        }
                                        *i += 6;
                                        let c = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                                        char::from_u32(c).ok_or_else(|| "bad codepoint".to_string())?
                                    } else {
                                        return Err("unmatched surrogate".into());
                                    }
                                } else {
                                    char::from_u32(cp).ok_or_else(|| "bad codepoint".to_string())?
                                };
                                s.push(c);
                                continue;
                            }
                            _ => return Err("bad escape".into()),
                        }
                        *i += 1;
                    }
                    _ => {
                        let start = *i;
                        while *i < b.len() && b[*i] != b'"' && b[*i] != b'\\' {
                            *i += 1;
                        }
                        let chunk = std::str::from_utf8(&b[start..*i])
                            .map_err(|_| "bad UTF-8".to_string())?;
                        s.push_str(chunk);
                    }
                }
            }
        }
        b't' => {
            if b.len() >= *i + 4 && &b[*i..*i + 4] == b"true" {
                *i += 4;
                Ok(J::Bool(true))
            } else {
                Err("bad literal".into())
            }
        }
        b'f' => {
            if b.len() >= *i + 5 && &b[*i..*i + 5] == b"false" {
                *i += 5;
                Ok(J::Bool(false))
            } else {
                Err("bad literal".into())
            }
        }
        b'n' => {
            if b.len() >= *i + 4 && &b[*i..*i + 4] == b"null" {
                *i += 4;
                Ok(J::Null)
            } else {
                Err("bad literal".into())
            }
        }
        _ => {
            let start = *i;
            if b[*i] == b'-' || b[*i] == b'+' {
                *i += 1;
            }
            while *i < b.len()
                && (b[*i].is_ascii_digit()
                    || b[*i] == b'.'
                    || b[*i] == b'e'
                    || b[*i] == b'E'
                    || b[*i] == b'-'
                    || b[*i] == b'+')
            {
                *i += 1;
            }
            let text = std::str::from_utf8(&b[start..*i]).map_err(|_| "bad number".to_string())?;
            text.parse::<f64>()
                .map(J::Num)
                .map_err(|_| format!("bad number {:?}", text))
        }
    }
}

fn parse_hex4(b: &[u8], i: usize) -> Result<u32, String> {
    if i + 5 > b.len() {
        return Err("short \\u escape".into());
    }
    let mut v = 0u32;
    for c in &b[i + 1..i + 5] {
        let d = match c {
            b'0'..=b'9' => c - b'0',
            b'a'..=b'f' => c - b'a' + 10,
            b'A'..=b'F' => c - b'A' + 10,
            _ => return Err("bad hex".into()),
        };
        v = v * 16 + d as u32;
    }
    Ok(v)
}

// ---------------------------------------------------------------------------
// HTTP

struct Req {
    method: String,
    path: String,
    query: Vec<(String, String)>,
    host: String,
    origin: Option<String>,
    fetch_site: Option<String>,
    authorization: Option<String>,
    keep_alive: bool,
    body: Vec<u8>,
}

fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' if i + 2 < b.len() => {
                let hi = (b[i + 1] as char).to_digit(16);
                let lo = (b[i + 2] as char).to_digit(16);
                if let (Some(h), Some(l)) = (hi, lo) {
                    out.push((h * 16 + l) as u8);
                    i += 3;
                    continue;
                }
                out.push(b[i]);
                i += 1;
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn find_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn read_request(stream: &mut TcpStream) -> std::io::Result<Option<Req>> {
    let mut buf: Vec<u8> = Vec::with_capacity(4096);
    let mut tmp = [0u8; 8192];
    let head_end = loop {
        if buf.len() > 64 * 1024 {
            return Ok(None);
        }
        let n = stream.read(&mut tmp)?;
        if n == 0 {
            return Ok(None);
        }
        buf.extend_from_slice(&tmp[..n]);
        if let Some(p) = find_subsequence(&buf, b"\r\n\r\n") {
            break p;
        }
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
    let mut lines = head.split("\r\n");
    let request_line = lines.next().unwrap_or("");
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_uppercase();
    let target = parts.next().unwrap_or("/");
    let version = parts.next().unwrap_or("HTTP/1.1");
    let mut host = String::new();
    let mut origin = None;
    let mut fetch_site = None;
    let mut authorization = None;
    let mut keep_alive = version.ends_with("1.1");
    let mut content_length = 0usize;
    for line in lines {
        let Some((k, v)) = line.split_once(':') else { continue };
        let k = k.trim().to_ascii_lowercase();
        let v = v.trim();
        match k.as_str() {
            "host" => host = v.to_string(),
            "origin" => origin = Some(v.to_string()),
            "sec-fetch-site" => fetch_site = Some(v.to_string()),
            "authorization" => authorization = Some(v.to_string()),
            "connection" => {
                if v.to_ascii_lowercase().contains("close") {
                    keep_alive = false;
                }
            }
            "content-length" => content_length = v.parse().unwrap_or(0),
            _ => {}
        }
    }
    if content_length > 32 * 1024 * 1024 {
        return Ok(None);
    }
    let mut body = buf[head_end + 4..].to_vec();
    while body.len() < content_length {
        let n = stream.read(&mut tmp)?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&tmp[..n]);
    }
    body.truncate(content_length);
    let (path, query_str) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), q.to_string()),
        None => (target.to_string(), String::new()),
    };
    let mut query = Vec::new();
    for pair in query_str.split('&') {
        if pair.is_empty() {
            continue;
        }
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        query.push((percent_decode(k), percent_decode(v)));
    }
    Ok(Some(Req {
        method,
        path: percent_decode(&path),
        query,
        host,
        origin,
        fetch_site,
        authorization,
        keep_alive,
        body,
    }))
}

fn status_text(code: u16) -> &'static str {
    match code {
        200 => "OK",
        202 => "Accepted",
        204 => "No Content",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        421 => "Misdirected Request",
        500 => "Internal Server Error",
        _ => "OK",
    }
}

fn write_response(
    stream: &mut TcpStream,
    code: u16,
    ctype: &str,
    body: &[u8],
    extra: &[(&str, &str)],
    keep_alive: bool,
    head_only: bool,
) -> std::io::Result<()> {
    let mut head = format!("HTTP/1.1 {} {}\r\n", code, status_text(code));
    head.push_str(&format!("Content-Type: {}\r\n", ctype));
    head.push_str(&format!("Content-Length: {}\r\n", body.len()));
    head.push_str("Cache-Control: no-store\r\n");
    head.push_str("X-Content-Type-Options: nosniff\r\n");
    head.push_str("Referrer-Policy: no-referrer\r\n");
    head.push_str(&format!(
        "Connection: {}\r\n",
        if keep_alive { "keep-alive" } else { "close" }
    ));
    for (k, v) in extra {
        head.push_str(&format!("{}: {}\r\n", k, v));
    }
    head.push_str("\r\n");
    stream.write_all(head.as_bytes())?;
    if !head_only && !body.is_empty() {
        stream.write_all(body)?;
    }
    stream.flush()
}

// ---------------------------------------------------------------------------
// Shared state

struct State {
    v: u64,
    rev: u64,
    status: String, // "building" | "ok" | "error"
    error: Option<J>,
    parts: J,
    warnings: Vec<String>,
    ms: u64,
    hints: J,
    src_id: String,
    render: J, // {} or {status, n, rev, what, ms, error}
    export: J, // {} or {status, pct, text, format} for the active/last export
    model: Vec<u8>,
    picture: Vec<u8>,
}

struct Shared {
    st: Mutex<State>,
    cv: Condvar,
    work: PathBuf,
    key: Mutex<String>,
    port: u16,
    job: Mutex<Option<Arc<Mutex<Child>>>>,
    out_count: AtomicU64,
    spec_cache: Mutex<HashMap<String, String>>,
    mcp_lock: Mutex<()>,
    export_lock: Mutex<()>,
    export_job: Mutex<String>,
    export_cancel: AtomicBool,
    mcp_enabled: AtomicBool,
    mcp_token: Mutex<String>,
    mcp_rotated: AtomicBool,
    settings: Mutex<J>,
    settings_path: PathBuf,
    pose_lock: Mutex<()>,
    pose_cache: Mutex<Vec<(String, Vec<u8>)>>,
}

fn default_settings() -> J {
    let mut o = J::obj();
    o.set("exportSize", J::S("1280x720".into()));
    o.set("exportSpp", J::Num(32.0));
    o.set("exportFrames", J::Num(24.0));
    o.set("exportFps", J::Num(12.0));
    o.set("exportFast", J::Bool(false));
    o.set("exportTimeMode", J::S("current".into()));
    o.set("autoRun", J::Bool(true));
    o.set("renderCamera", J::S("view".into()));
    o.set("renderSpp", J::Num(16.0));
    o.set("mcpEnabled", J::Bool(false));
    o.set("mcpHideToken", J::Bool(false));
    // Chat & Export options (Enter key sends, warning confirmation, background rendering)
    o.set("enterKeySends", J::Bool(false));
    o.set("askExportWarnings", J::Bool(true));
    o.set("backgroundRender", J::Bool(false));
    o.set("modelName", J::S("bob-model".into()));
    o
}

fn valid_size(s: &str) -> bool {
    let Some((a, b)) = s.split_once('x') else { return false };
    if a.is_empty() || b.is_empty() || a.len() > 5 || b.len() > 5 {
        return false;
    }
    match (a.parse::<u32>(), b.parse::<u32>()) {
        (Ok(w), Ok(h)) => (16..=8192).contains(&w) && (16..=8192).contains(&h),
        _ => false,
    }
}

/// Merges a settings patch over `base`, keeping only known keys with valid types.
fn merge_settings(base: &J, incoming: &J) -> J {
    let mut out = J::obj();
    let defaults = default_settings();
    let get = |k: &str| -> J {
        incoming
            .get(k)
            .or_else(|| base.get(k))
            .or_else(|| defaults.get(k))
            .cloned()
            .unwrap_or(J::Null)
    };
    let bool_set = |k: &str, out: &mut J| {
        let v = get(k);
        if let Some(b) = v.as_bool() {
            out.set(k, J::Bool(b));
        }
    };
    let choice = |k: &str, allowed: &[&str], out: &mut J| {
        if let Some(s) = get(k).as_str() {
            if allowed.contains(&s) {
                out.set(k, J::S(s.to_string()));
            }
        }
    };
    let int_range = |k: &str, lo: f64, hi: f64, out: &mut J| {
        if let Some(n) = get(k).as_f64() {
            if n.is_finite() {
                out.set(k, J::Num(n.round().clamp(lo, hi)));
            }
        }
    };
    if let Some(s) = get("exportSize").as_str() {
        out.set(
            "exportSize",
            J::S(if valid_size(s) { s.to_string() } else { "1280x720".into() }),
        );
    }
    int_range("exportSpp", 1.0, 4096.0, &mut out);
    int_range("exportFrames", 1.0, 600.0, &mut out);
    int_range("exportFps", 1.0, 120.0, &mut out);
    bool_set("exportFast", &mut out);
    choice("exportTimeMode", &["current", "default"], &mut out);
    bool_set("autoRun", &mut out);
    choice("renderCamera", &["view", "script"], &mut out);
    int_range("renderSpp", 1.0, 512.0, &mut out);
    bool_set("mcpEnabled", &mut out);
    bool_set("mcpHideToken", &mut out);
    bool_set("enterKeySends", &mut out);
    bool_set("askExportWarnings", &mut out);
    bool_set("backgroundRender", &mut out);
    if let Some(s) = get("modelName").as_str() {
        let clean: String = s
            .trim()
            .trim_end_matches(".glb")
            .trim_end_matches(".pipe")
            .chars()
            .filter(|c| !matches!(c, '\\' | '/' | ':' | '*' | '?' | '"' | '<' | '>' | '|') && !c.is_control())
            .take(60)
            .collect();
        out.set(
            "modelName",
            J::S(if clean.trim().is_empty() { "bob-model".into() } else { clean.trim().to_string() }),
        );
    }
    // Legacy keys (haptics, loop) are intentionally dropped if an old settings file still has them.
    out
}

fn save_settings(path: &Path, settings: &J) {
    let _ = std::fs::write(path, settings.to_json().as_bytes());
}

impl Shared {
    fn put(&self, f: impl FnOnce(&mut State)) {
        let mut st = self.st.lock().unwrap();
        f(&mut st);
        st.v += 1;
        self.cv.notify_all();
    }

    fn state_json(&self, st: &State) -> J {
        let mut o = Shared::state_json_from(st);
        if let Some(name) = self.settings.lock().unwrap().get("modelName").and_then(|v| v.as_str()) {
            let name = name.trim();
            if !name.is_empty() {
                o.set("name", J::S(format!("{}.pipe", name)));
            }
        }
        let mut m = J::obj();
        let en = self.mcp_enabled.load(Ordering::Relaxed);
        m.set("enabled", J::Bool(en));
        m.set("running", J::Bool(en));
        o.set("mcp", m);
        o
    }

    fn mcp_info(&self) -> J {
        let enabled = self.mcp_enabled.load(Ordering::Relaxed);
        let token = self.mcp_token.lock().unwrap().clone();
        let mut m = J::obj();
        m.set("enabled", J::Bool(enabled));
        m.set("running", J::Bool(enabled));
        m.set("token", J::S(token.clone()));
        m.set(
            "url",
            J::S(format!("http://127.0.0.1:{}/mcp?k={}", self.port, token)),
        );
        m
    }

    fn settings_payload(&self) -> J {
        let mut o = J::obj();
        o.set("settings", self.settings.lock().unwrap().clone());
        o.set("mcp", self.mcp_info());
        o
    }

    fn state_json_from(st: &State) -> J {
        let mut o = J::obj();
        o.set("name", J::S("scene.pipe".into()));
        o.set("status", J::S(st.status.clone()));
        o.set("rev", J::Num(st.rev as f64));
        o.set("v", J::Num(st.v as f64));
        o.set("src", J::S(st.src_id.clone()));
        o.set("parts", st.parts.clone());
        o.set(
            "warnings",
            J::A(st.warnings.iter().map(|w| J::S(w.clone())).collect()),
        );
        o.set("ms", J::Num(st.ms as f64));
        o.set("hints", st.hints.clone());
        o.set("render", st.render.clone());
        o.set("export", st.export.clone());
        if let Some(e) = &st.error {
            o.set("error", e.clone());
        }
        o
    }
}

fn hash_id(text: &str) -> String {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in text.as_bytes() {
        h ^= *b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    format!("{:016x}", h)
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// ---------------------------------------------------------------------------
// Script error excerpt (ports bob-live.py)

fn error_pos(message: &str) -> (usize, usize) {
    let mut n = 0usize;
    let mut col = 0usize;
    let bytes = message.as_bytes();
    let needle = b"line ";
    let mut i = 0;
    while i + needle.len() <= bytes.len() {
        if &bytes[i..i + needle.len()] == needle {
            let mut j = i + needle.len();
            let start = j;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j > start {
                n = message[start..j].parse().unwrap_or(0);
                let rest = &message[j..];
                if let Some(after) = rest.strip_prefix(" col ") {
                    let cs: String = after.chars().take_while(|c| c.is_ascii_digit()).collect();
                    if !cs.is_empty() {
                        col = cs.parse().unwrap_or(0);
                    }
                }
            }
            break;
        }
        i += 1;
    }
    (n, col)
}

fn excerpt(src: &str, message: &str) -> String {
    let (n, col) = error_pos(message);
    if n == 0 {
        return String::new();
    }
    let lines: Vec<&str> = src.lines().collect();
    if n > lines.len() {
        return String::new();
    }
    let line = lines[n - 1];
    let a = col.saturating_sub(60);
    let head = format!("{}  ", n);
    let shown: String = line
        .chars()
        .skip(a)
        .take(120)
        .map(|c| if c == '\t' { ' ' } else { c })
        .collect();
    let mut out = format!("{}{}", head, shown);
    if col > 0 && col <= line.chars().count() + 1 {
        out.push('\n');
        out.push_str(&" ".repeat(head.len() + col - 1 - a));
        out.push('^');
    }
    out
}

// ---------------------------------------------------------------------------
// Style hints for the viewer (ports bob-live.py hints())

fn srgb_to_linear(c: f64) -> f64 {
    if c <= 0.04045 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

fn strip_comments(src: &str) -> String {
    let mut out = String::with_capacity(src.len());
    let mut chars = src.chars();
    let mut in_string: Option<char> = None;
    while let Some(c) = chars.next() {
        if let Some(q) = in_string {
            out.push(c);
            if c == q {
                in_string = None;
            }
            continue;
        }
        if c == '"' || c == '\'' {
            in_string = Some(c);
            out.push(c);
            continue;
        }
        if c == '#' {
            for c2 in chars.by_ref() {
                if c2 == '\n' {
                    out.push('\n');
                    break;
                }
            }
            continue;
        }
        if c == '\n' {
            in_string = None;
        }
        out.push(c);
    }
    out
}

fn is_value_char(c: char) -> bool {
    c != ',' && c != '(' && c != ')' && !c.is_whitespace()
}

/// True when the source uses `t` or `frame` as a bare identifier (not inside a string).
fn animation_idents(src: &str) -> (bool, bool) {
    let chars: Vec<char> = src.chars().collect();
    let mut i = 0usize;
    let (mut uses_t, mut uses_frame) = (false, false);
    while i < chars.len() {
        let c = chars[i];
        if c == '"' || c == '\'' {
            let q = c;
            i += 1;
            while i < chars.len() && chars[i] != q {
                if chars[i] == '\\' && i + 1 < chars.len() {
                    i += 1;
                }
                i += 1;
            }
            i += 1;
            continue;
        }
        if c.is_ascii_alphabetic() || c == '_' {
            let start = i;
            while i < chars.len() && (chars[i].is_ascii_alphanumeric() || chars[i] == '_') {
                i += 1;
            }
            let word: String = chars[start..i].iter().collect();
            if word == "t" {
                uses_t = true;
            } else if word == "frame" {
                uses_frame = true;
            }
            continue;
        }
        i += 1;
    }
    (uses_t, uses_frame)
}

/// Top-level `name = ...` definitions with 1-based line and column, for jump-to-part.
fn part_defs(src: &str) -> J {
    let mut out = J::obj();
    for (idx, line) in src.lines().enumerate() {
        let bytes = line.as_bytes();
        let mut i = 0usize;
        while i < bytes.len() && (bytes[i] == b' ' || bytes[i] == b'\t') {
            i += 1;
        }
        let start = i;
        if i >= bytes.len() || !(bytes[i].is_ascii_alphabetic() || bytes[i] == b'_') {
            continue;
        }
        while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
            i += 1;
        }
        let name = &line[start..i];
        let mut j = i;
        while j < bytes.len() && (bytes[j] == b' ' || bytes[j] == b'\t') {
            j += 1;
        }
        if j >= bytes.len() || bytes[j] != b'=' || (j + 1 < bytes.len() && bytes[j + 1] == b'=') {
            continue;
        }
        let mut d = J::obj();
        d.set("line", J::Num((idx + 1) as f64));
        d.set("col", J::Num((start + 1) as f64));
        out.set(name, d);
    }
    out
}

fn hints(src: &str) -> J {
    let raw_src = src;
    let src = strip_comments(src);
    let (uses_t, uses_frame) = animation_idents(&src);
    let mut out = J::obj();
    let mut i = 0usize;
    let chars: Vec<char> = src.chars().collect();

    while i < chars.len() {
        let line_start = i == 0 || chars[i - 1] == '\n';
        if !line_start {
            i += 1;
            continue;
        }
        let line_at = i;
        while i < chars.len() && (chars[i] == ' ' || chars[i] == '\t') {
            i += 1;
        }
        let name_start = i;
        while i < chars.len() && chars[i].is_ascii_alphabetic() {
            i += 1;
        }
        let name: String = chars[name_start..i].iter().collect();
        if !matches!(name.as_str(), "world" | "sky" | "render" | "ground" | "units") {
            // Make progress even on blank lines, comment leftovers, or a line
            // starting with a non-letter (e.g. a leading newline from strip_comments).
            if i == line_at {
                i += 1;
            }
            continue;
        }
        let save = i;
        while i < chars.len() && chars[i] == ' ' {
            i += 1;
        }
        if i >= chars.len() || chars[i] != '(' {
            i = save;
            continue;
        }
        i += 1; // '('

        if name == "units" {
            if i < chars.len() && (chars[i] == '"' || chars[i] == '\'') {
                let q = chars[i];
                let mut word = String::new();
                i += 1;
                while i < chars.len() && chars[i] != q {
                    word.push(chars[i]);
                    i += 1;
                }
                if word.chars().count() <= 4 && word.chars().all(|c| c.is_alphanumeric()) {
                    out.set("unit", J::S(word));
                }
            }
            continue;
        }

        let mut args: Vec<(String, J)> = Vec::new();
        let mut depth = 1i32;
        while i < chars.len() && depth > 0 {
            let c = chars[i];
            if c == '(' {
                depth += 1;
                i += 1;
                continue;
            }
            if c == ')' {
                depth -= 1;
                i += 1;
                continue;
            }
            if c == '"' || c == '\'' {
                let q = c;
                let mut s = String::new();
                i += 1;
                while i < chars.len() && chars[i] != q {
                    s.push(chars[i]);
                    i += 1;
                }
                if i < chars.len() {
                    i += 1;
                }
                if i < chars.len() && chars[i] == '=' {
                    // handled below on key=val; ignore positional strings
                }
                let _ = s;
                continue;
            }
            if c.is_ascii_alphabetic() || c == '_' {
                let ks = i;
                while i < chars.len() && (chars[i].is_ascii_alphanumeric() || chars[i] == '_') {
                    i += 1;
                }
                let key: String = chars[ks..i].iter().collect();
                let save2 = i;
                while i < chars.len() && chars[i] == ' ' {
                    i += 1;
                }
                if i < chars.len() && chars[i] == '=' {
                    i += 1;
                    while i < chars.len() && chars[i] == ' ' {
                        i += 1;
                    }
                    if i >= chars.len() {
                        continue;
                    }
                    let val = if chars[i] == '"' || chars[i] == '\'' {
                        let q = chars[i];
                        let mut s = String::new();
                        i += 1;
                        while i < chars.len() && chars[i] != q {
                            s.push(chars[i]);
                            i += 1;
                        }
                        if i < chars.len() {
                            i += 1;
                        }
                        Some(J::S(s))
                    } else if chars[i] == '(' {
                        i += 1;
                        let mut nums: Vec<f64> = Vec::new();
                        let mut cur = String::new();
                        while i < chars.len() && chars[i] != ')' {
                            let ch = chars[i];
                            if ch == ',' {
                                if let Ok(f) = cur.trim().parse::<f64>() {
                                    nums.push(f);
                                }
                                cur.clear();
                            } else {
                                cur.push(ch);
                            }
                            i += 1;
                        }
                        if let Ok(f) = cur.trim().parse::<f64>() {
                            nums.push(f);
                        }
                        if i < chars.len() {
                            i += 1;
                        }
                        if !nums.is_empty() && nums.iter().all(|f| f.is_finite()) {
                            Some(J::A(nums.into_iter().map(J::Num).collect()))
                        } else {
                            None
                        }
                    } else {
                        let vs = i;
                        while i < chars.len() && is_value_char(chars[i]) {
                            i += 1;
                        }
                        let word: String = chars[vs..i].iter().collect();
                        if word == "true" {
                            Some(J::Bool(true))
                        } else if word == "false" {
                            Some(J::Bool(false))
                        } else if let Ok(f) = word.parse::<f64>() {
                            if f.is_finite() {
                                Some(J::Num(f))
                            } else {
                                None
                            }
                        } else {
                            None
                        }
                    };
                    if let Some(v) = val {
                        args.push((key, v));
                    }
                } else {
                    i = save2;
                }
            } else {
                i += 1;
            }
        }

        let rgb = |key: &str| -> Option<Vec<f64>> {
            args.iter()
                .find(|(k, _)| k == key)
                .and_then(|(_, v)| v.as_arr())
                .filter(|a| a.len() == 3)
                .map(|a| a.iter().filter_map(|x| x.as_f64()).collect::<Vec<f64>>())
                .filter(|v| v.len() == 3)
        };
        let num = |key: &str| -> Option<f64> {
            args.iter()
                .find(|(k, _)| k == key)
                .and_then(|(_, v)| v.as_f64())
        };
        let flag = |key: &str| -> Option<bool> {
            args.iter()
                .find(|(k, _)| k == key)
                .and_then(|(_, v)| v.as_bool())
        };
        let linearize = |v: Vec<f64>| J::A(v.into_iter().map(srgb_to_linear).map(J::Num).collect());

        if name == "world" || name == "sky" {
            let mut w = out.get("world").cloned().unwrap_or_else(J::obj);
            let mut any = false;
            for k in ["top", "horizon", "bottom", "color"] {
                if let Some(v) = rgb(k) {
                    w.set(k, linearize(v));
                    any = true;
                }
            }
            for k in ["strength", "physical", "sun_strength"] {
                if let Some(v) = num(k) {
                    w.set(k, J::Num(v));
                    any = true;
                }
            }
            if any {
                out.set("world", w);
            }
        } else if name == "render" {
            if let Some(e) = num("exposure") {
                out.set("exposure", J::Num(e.max(-10.0).min(10.0)));
            }
            if let Some(n) = num("frames") {
                if n.is_finite() && n >= 1.0 && n <= 10000.0 {
                    out.set("frames", J::Num(n.trunc()));
                }
            }
            if let Some(s) = num("spp") {
                if s.is_finite() && s >= 1.0 && s <= 65536.0 {
                    out.set("spp", J::Num(s.trunc()));
                }
            }
            if let Some(a) = args
                .iter()
                .find(|(k, _)| k == "size")
                .and_then(|(_, v)| v.as_arr())
            {
                if a.len() == 2 {
                    if let (Some(w), Some(h)) = (a[0].as_f64(), a[1].as_f64()) {
                        if w.is_finite() && h.is_finite() && w >= 16.0 && h >= 16.0 && w <= 8192.0 && h <= 4096.0 {
                            out.set("size", J::S(format!("{}x{}", w as i64, h as i64)));
                        }
                    }
                }
            }
            if let Some(f) = num("fps") {
                if f.is_finite() && f >= 1.0 && f <= 1000.0 {
                    out.set("fps", J::Num(f.trunc()));
                }
            }
            if let Some(t) = args
                .iter()
                .find(|(k, _)| k == "tonemap")
                .and_then(|(_, v)| v.as_str())
            {
                let code = match t {
                    "aces" => 0.0,
                    "agx" => 1.0,
                    "filmic" => 2.0,
                    _ => 3.0,
                };
                out.set("tone", J::Num(code));
            }
            if flag("ground") == Some(false) || flag("transparent") == Some(true) {
                out.set("floor", J::Bool(false));
            }
            if flag("studio") == Some(true) {
                out.set("studio", J::Bool(true));
            }
        } else if name == "ground" {
            if let Some(v) = rgb("color") {
                out.set("ground", linearize(v));
            }
        }
    }
    let frames = out.get("frames").and_then(|v| v.as_f64()).unwrap_or(1.0);
    out.set("timed", J::Bool(uses_t || uses_frame));
    out.set("animated", J::Bool(uses_t || uses_frame || frames > 1.0));
    out.set("defs", part_defs(raw_src));
    out
}

// ---------------------------------------------------------------------------
// Child process runner

fn bob_exe() -> PathBuf {
    // Testing affordance: point the server's child processes at a specific bob
    // binary (e.g. a Windows build when developing on the host). On Android this
    // is unset and children re-exec this same ELF.
    if let Ok(exe) = std::env::var("BOB_EXE") {
        if !exe.is_empty() {
            return PathBuf::from(exe);
        }
    }
    std::env::current_exe().unwrap_or_else(|_| PathBuf::from("bob"))
}

struct RunOutcome {
    code: i32,
    stdout: Vec<u8>,
    stderr: String,
}

fn kill_child(handle: &Arc<Mutex<Child>>) {
    if let Ok(mut c) = handle.lock() {
        let _ = c.kill();
    }
}

type ProgressFn = Arc<dyn Fn(&str) + Send + Sync>;

fn run_bob(
    shared: &Shared,
    argv: &[String],
    stdin_data: Option<&[u8]>,
    cwd: &Path,
    timeout_ms: u64,
    register: bool,
) -> Result<RunOutcome, String> {
    run_bob_inner(shared, argv, stdin_data, cwd, timeout_ms, register, None, false)
}

fn run_bob_inner(
    shared: &Shared,
    argv: &[String],
    stdin_data: Option<&[u8]>,
    cwd: &Path,
    timeout_ms: u64,
    register: bool,
    progress: Option<ProgressFn>,
    cancelable: bool,
) -> Result<RunOutcome, String> {
    let exe = bob_exe();
    let mut cmd = std::process::Command::new(&exe);
    cmd.args(argv)
        .current_dir(cwd)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    let mut child = cmd.spawn().map_err(|e| format!("could not start bob: {}", e))?;

    let stdin_pipe = child.stdin.take();
    let stdout_pipe = child.stdout.take();
    let stderr_pipe = child.stderr.take();
    let handle = Arc::new(Mutex::new(child));

    if register {
        let mut slot = shared.job.lock().unwrap();
        if let Some(old) = slot.take() {
            kill_child(&old);
        }
        *slot = Some(handle.clone());
    }

    let stdin_thread = stdin_data.map(|data| {
        let data = data.to_vec();
        let mut w = stdin_pipe;
        std::thread::spawn(move || {
            if let Some(pipe) = w.as_mut() {
                let _ = pipe.write_all(&data);
            }
            drop(w);
        })
    });
    let out_progress = progress.clone();
    let out_thread = std::thread::spawn(move || {
        let mut buf: Vec<u8> = Vec::new();
        if let Some(p) = stdout_pipe {
            let mut reader = BufReader::new(p);
            let mut raw = Vec::new();
            if let Ok(n) = reader.read_until(b'\n', &mut raw) {
                if n > 0 {
                    buf.extend_from_slice(&raw);
                    let text = String::from_utf8_lossy(&raw);
                    let line = text.trim_end_matches(&['\r', '\n'][..]);
                    if let Some(cb) = &out_progress {
                        if !line.is_empty() {
                            cb(line);
                        }
                    }
                }
            }
            loop {
                raw.clear();
                match reader.read_until(b'\n', &mut raw) {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {
                        buf.extend_from_slice(&raw);
                        let text = String::from_utf8_lossy(&raw);
                        let line = text.trim_end_matches(&['\r', '\n'][..]);
                        if let Some(cb) = &out_progress {
                            if !line.is_empty() {
                                cb(line);
                            }
                        }
                    }
                }
            }
        }
        buf
    });
    let err_progress = progress.clone();
    let err_thread = std::thread::spawn(move || {
        let mut buf = String::new();
        if let Some(p) = stderr_pipe {
            let reader = BufReader::new(p);
            for line in reader.lines().flatten() {
                if let Some(cb) = &err_progress {
                    if !line.trim().is_empty() {
                        cb(&line);
                    }
                }
                buf.push_str(&line);
                buf.push('\n');
            }
        }
        buf
    });

    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    let code = loop {
        let status = {
            let mut c = handle.lock().unwrap();
            c.try_wait()
        };
        match status {
            Ok(Some(st)) => break st.code().unwrap_or(1),
            Ok(None) => {
                if cancelable && shared.export_cancel.load(Ordering::Relaxed) {
                    kill_child(&handle);
                    if let Ok(mut c) = handle.lock() {
                        let _ = c.wait();
                    }
                    break 137;
                }
                if Instant::now() >= deadline {
                    kill_child(&handle);
                    if let Ok(mut c) = handle.lock() {
                        let _ = c.wait();
                    }
                    break 137;
                }
                std::thread::sleep(Duration::from_millis(80));
            }
            Err(_) => break 1,
        }
    };
    if let Some(t) = stdin_thread {
        let _ = t.join();
    }
    let stdout = out_thread.join().unwrap_or_default();
    let stderr = err_thread.join().unwrap_or_default();
    if register {
        let mut slot = shared.job.lock().unwrap();
        if let Some(cur) = slot.as_ref() {
            if Arc::ptr_eq(cur, &handle) {
                *slot = None;
            }
        }
    }
    Ok(RunOutcome {
        code,
        stdout,
        stderr,
    })
}

fn next_out(shared: &Shared, ext: &str) -> PathBuf {
    let n = shared.out_count.fetch_add(1, Ordering::SeqCst) + 1;
    let dir = shared.work.join(".bob-live");
    let _ = std::fs::create_dir_all(&dir);
    dir.join(format!("{}.{}", n, ext))
}

// ---------------------------------------------------------------------------
// Build job (script -> GLB + report)

fn error_obj(message: &str, source: &str) -> J {
    let mut o = J::obj();
    o.set("message", J::S(message.to_string()));
    o.set("source", J::S(source.to_string()));
    let (line, col) = error_pos(message);
    if line > 0 {
        o.set("line", J::Num(line as f64));
        if col > 0 {
            o.set("col", J::Num(col as f64));
        }
    }
    o
}

fn filter_parts(parts: J) -> J {
    match parts {
        J::O(pairs) => J::O(
            pairs
                .into_iter()
                .filter_map(|(name, v)| {
                    let mut o = J::obj();
                    if let Some(f) = v.get("faces") {
                        o.set("faces", f.clone());
                    }
                    if let Some(w) = v.get("watertight") {
                        o.set("watertight", w.clone());
                    }
                    match &o {
                        J::O(p) if !p.is_empty() => Some((name, o)),
                        _ => None,
                    }
                })
                .collect(),
        ),
        _ => J::obj(),
    }
}

fn start_build(shared: &Arc<Shared>, script: String) {
    let script_path = shared.work.join("scene.pipe");
    if let Err(e) = std::fs::write(&script_path, script.as_bytes()) {
        eprintln!("serve: cannot write scene.pipe: {}", e);
        return;
    }
    let src_id = hash_id(&script);
    shared.put(|st| {
        st.status = "building".into();
        st.src_id = src_id;
        st.error = None;
    });

    let shared2 = shared.clone();
    std::thread::spawn(move || {
        let t0 = Instant::now();
        let glb_path = next_out(&shared2, "glb");
        let argv = vec![
            "eval".to_string(),
            "--json".to_string(),
            "--scene".to_string(),
            "--out".to_string(),
            glb_path.to_string_lossy().into_owned(),
            "-".to_string(),
        ];
        let out = match run_bob(&shared2, &argv, Some(script.as_bytes()), &shared2.work, 300_000, true) {
            Ok(o) => o,
            Err(e) => {
                shared2.put(|st| {
                    st.status = "error".into();
                    st.error = Some(error_obj(&e, ""));
                });
                return;
            }
        };
        let current_src = std::fs::read_to_string(shared2.work.join("scene.pipe")).unwrap_or_default();
        if hash_id(&current_src) != hash_id(&script) {
            let _ = std::fs::remove_file(&glb_path);
            return; // superseded by a newer script save
        }
        let ms = t0.elapsed().as_millis() as u64;
        let text = String::from_utf8_lossy(&out.stdout).into_owned();
        let rep = parse_json(text.trim()).ok();
        let ok = rep
            .as_ref()
            .and_then(|r| r.get("ok"))
            .and_then(|v| v.as_bool())
            == Some(true);
        if out.code == 0 && ok {
            let model = std::fs::read(&glb_path).unwrap_or_default();
            let _ = std::fs::remove_file(&glb_path);
            let parts = filter_parts(
                rep.as_ref()
                    .and_then(|r| r.get("parts"))
                    .cloned()
                    .unwrap_or_else(J::obj),
            );
            let warnings = rep
                .as_ref()
                .and_then(|r| r.get("warnings"))
                .and_then(|w| w.as_arr())
                .map(|a| {
                    a.iter()
                        .filter_map(|w| w.as_str().map(|s| s.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            let hints = hints(&script);
            shared2.put(|st| {
                st.status = "ok".into();
                st.error = None;
                st.parts = parts;
                st.warnings = warnings;
                st.ms = ms;
                st.hints = hints;
                st.model = model;
                st.rev += 1;
            });
        } else {
            let _ = std::fs::remove_file(&glb_path);
            let msg = rep
                .as_ref()
                .and_then(|r| r.get("error"))
                .and_then(|e| e.as_str())
                .map(|s| s.to_string())
                .unwrap_or_else(|| {
                    let e = out.stderr.trim();
                    let e = e.strip_prefix("error: ").unwrap_or(e);
                    if e.is_empty() {
                        format!("bob stopped (exit code {})", out.code)
                    } else {
                        e.to_string()
                    }
                });
            let src = excerpt(&script, &msg);
            shared2.put(|st| {
                st.status = "error".into();
                st.error = Some(error_obj(&msg, &src));
            });
        }
    });
}

// ---------------------------------------------------------------------------
// Viewer render job

fn finite_num(v: &J) -> Option<f64> {
    let n = v.as_f64()?;
    if !n.is_finite() || n.abs() > 1e9 {
        return None;
    }
    Some(n)
}

fn read_scene(shared: &Shared) -> Result<String, String> {
    let path = shared.work.join("scene.pipe");
    std::fs::read_to_string(&path).map_err(|e| format!("cannot read scene.pipe: {}", e))
}

fn set_render_state(shared: &Arc<Shared>, r: J) {
    shared.put(|st| st.render = r);
}

fn fmt_num(x: f64) -> String {
    if (x - x.round()).abs() < 1e-9 {
        format!("{}", x.round() as i64)
    } else {
        let s = format!("{:.6}", x);
        s.trim_end_matches('0').trim_end_matches('.').to_string()
    }
}

/// Prefix injected before a script to pin Bob's time builtins (t, frame, frames, fps).
fn time_prefix(ask: &J, script: &str) -> Result<String, String> {
    let has_time = ask.get("time").is_some();
    let has_frame = ask.get("frame").is_some();
    if !has_time && !has_frame {
        return Ok(String::new());
    }
    let time_val = if has_time {
        Some(finite_num(ask.get("time").unwrap()).ok_or("time must be a finite number")?)
    } else {
        None
    };
    let frame_val = if has_frame {
        Some(finite_num(ask.get("frame").unwrap()).ok_or("frame must be a finite number")?)
    } else {
        None
    };
    let h = hints(script);
    let fps = ask
        .get("fps")
        .and_then(finite_num)
        .or_else(|| h.get("fps").and_then(|v| v.as_f64()))
        .unwrap_or(24.0)
        .clamp(1.0, 1000.0);
    let frames_in = ask
        .get("frames")
        .and_then(finite_num)
        .or_else(|| h.get("frames").and_then(|v| v.as_f64()));
    let time = match time_val {
        Some(t) => t,
        None => frame_val.unwrap_or(0.0) / fps,
    };
    let frame = match frame_val {
        Some(f) => f,
        None => time * fps,
    };
    if !time.is_finite() || time < 0.0 || time > 100_000.0 {
        return Err("time must be between 0 and 100000 seconds".into());
    }
    if !frame.is_finite() || frame < 0.0 || frame > 1_000_000.0 {
        return Err("frame must be between 0 and 1000000".into());
    }
    let frames = frames_in
        .filter(|x| x.is_finite() && *x >= 1.0 && *x <= 10000.0)
        .unwrap_or_else(|| (frame.floor() + 1.0).max(1.0));
    Ok(format!(
        "t = {}\nframe = {}\nframes = {}\nfps = {}\n",
        fmt_num(time),
        fmt_num(frame),
        fmt_num(frames),
        fmt_num(fps)
    ))
}

/// Appends camera(at, look, fov) overriding the script's camera with the viewer's camera.
fn camera_override(v: &J) -> Result<String, String> {
    let at = v
        .get("at")
        .and_then(|x| x.as_arr())
        .ok_or("at must be three numbers")?;
    let look = v
        .get("look")
        .and_then(|x| x.as_arr())
        .ok_or("look must be three numbers")?;
    let fov = v.get("fov").and_then(finite_num).ok_or("fov must be a number")?;
    let fov = fov.min(170.0).max(1.0);
    let f3 = |a: &[J]| -> Result<String, String> {
        if a.len() != 3 {
            return Err("expected three numbers".into());
        }
        let mut out = Vec::new();
        for x in a {
            let n = finite_num(x).ok_or("expected finite numbers")?;
            out.push(format!("{:.9}", n));
        }
        Ok(out.join(", "))
    };
    Ok(format!(
        "\ncamera(({}), ({}), fov={:.9}, aperture=0, ortho=false)\n",
        f3(at)?,
        f3(look)?,
        fov
    ))
}

fn render_active(shared: &Shared, id: u64) -> bool {
    let st = shared.st.lock().unwrap();
    st.render.get("id").and_then(|v| v.as_f64()) == Some(id as f64)
        && st.render.str_of("status") == Some("busy")
}

fn set_render_progress(shared: &Shared, id: u64, phase: &str, pct: f64, text: &str) {
    shared.put(|st| {
        if st.render.get("id").and_then(|v| v.as_f64()) == Some(id as f64)
            && st.render.str_of("status") == Some("busy")
        {
            let cur = st.render.get("pct").and_then(|v| v.as_f64()).unwrap_or(0.0);
            st.render.set("pct", J::Num(pct.max(cur).round()));
            st.render.set("phase", J::S(phase.to_string()));
            st.render.set("text", J::S(text.to_string()));
        }
    });
}

fn start_render(shared: &Arc<Shared>, ask: &J) -> Result<(), String> {
    let aspect = match ask.get("aspect") {
        Some(v) => finite_num(v).ok_or("aspect must be a number")?,
        None => 1.5,
    };
    let aspect = aspect.min(2.5).max(0.4);
    let fine = ask.get("fine").and_then(|v| v.as_bool()).unwrap_or(false);
    let spp_req = match ask.get("spp") {
        Some(v) => Some(whole_number(v, "spp", 1, 65536)?),
        None => None,
    };
    let spp = spp_req.or(if fine { Some(64) } else { None });
    let hi = fine || spp.unwrap_or(0) >= 48;
    let (extra, view) = match ask.get("view") {
        Some(v) => (camera_override(v)?, true),
        None => (String::new(), false),
    };

    let long: usize = if hi { 1100 } else { 560 };
    let (w, h) = if aspect >= 1.0 {
        (long, (long as f64 / aspect).round() as usize)
    } else {
        ((long as f64 * aspect).round() as usize, long)
    };

    let script = read_scene(shared)?;
    if script.trim().is_empty() {
        return Err("there is no model yet".into());
    }
    let tprefix = time_prefix(ask, &script)?;
    let what = format!(
        "{}, {} x {}{}{}",
        if view { "this view" } else { "the script's camera" },
        w,
        h,
        if hi { "" } else { ", preview" },
        if tprefix.is_empty() {
            String::new()
        } else {
            match ask.get("time").and_then(|v| v.as_f64()) {
                Some(t) => format!(", {:.2} s", t),
                None => String::new(),
            }
        }
    );

    let id = shared.out_count.fetch_add(1, Ordering::Relaxed) + 1;
    let mut old_n = 0.0;
    let mut cur_rev = 0u64;
    let start_text = match spp {
        Some(s) => format!("Preparing {}×{} render at {} spp…", w, h, s),
        None => format!("Preparing {}×{} render…", w, h),
    };
    shared.put(|st| {
        old_n = st.render.get("n").and_then(|v| v.as_f64()).unwrap_or(0.0);
        cur_rev = st.rev;
        let mut r = J::obj();
        r.set("status", J::S("busy".into()));
        r.set("id", J::Num(id as f64));
        r.set("n", J::Num(old_n));
        r.set("rev", J::Num(cur_rev as f64));
        r.set("what", J::S(what.clone()));
        r.set("view", J::Bool(view));
        r.set("pct", J::Num(2.0));
        r.set("phase", J::S("prepare".into()));
        r.set("text", J::S(start_text));
        r.set("width", J::Num(w as f64));
        r.set("height", J::Num(h as f64));
        if let Some(s) = spp {
            r.set("spp", J::Num(s as f64));
        }
        st.render = r;
    });

    let shared2 = shared.clone();
    std::thread::spawn(move || {
        let t0 = Instant::now();
        let done = Arc::new(AtomicBool::new(false));
        {
            let d2 = done.clone();
            let sh_tick = shared2.clone();
            let hi_flag = hi;
            let spp_n = spp;
            std::thread::spawn(move || {
                while !d2.load(Ordering::Relaxed) {
                    std::thread::sleep(Duration::from_millis(160));
                    if d2.load(Ordering::Relaxed) {
                        break;
                    }
                    if !render_active(&sh_tick, id) {
                        break;
                    }
                    let el = t0.elapsed().as_secs_f64() * 1000.0;
                    let expected = if hi_flag { 16000.0 } else { 2600.0 };
                    let pct = (3.0 + 87.0 * (1.0 - (-el / expected).exp())).min(90.0);
                    let (phase, text) = if el < 320.0 {
                        ("prepare".to_string(), "Building geometry and lights…".to_string())
                    } else if hi_flag {
                        (
                            "trace".to_string(),
                            match spp_n {
                                Some(s) => format!("Path tracing {}×{} at {} spp…", w, h, s),
                                None => format!("Path tracing {}×{}…", w, h),
                            },
                        )
                    } else {
                        (
                            "render".to_string(),
                            match spp_n {
                                Some(s) => format!("Rendering {}×{} preview at {} spp…", w, h, s),
                                None => format!("Rendering {}×{} preview…", w, h),
                            },
                        )
                    };
                    set_render_progress(&sh_tick, id, &phase, pct, &text);
                }
            });
        }
        let png_path = next_out(&shared2, "png");
        let mut argv = vec![
            "eval".to_string(),
            "--json".to_string(),
            "--preview".to_string(),
            "--frames".to_string(),
            "1".to_string(),
            "--size".to_string(),
            format!("{}x{}", w, h),
        ];
        if let Some(s) = spp {
            argv.push("--spp".to_string());
            argv.push(s.to_string());
        }
        argv.push("--render".to_string());
        argv.push(png_path.to_string_lossy().into_owned());
        argv.push("-".to_string());
        let stdin = format!("{}{}{}", tprefix, script, extra);
        let sh_prog = shared2.clone();
        let progress: Option<ProgressFn> = Some(Arc::new(move |line: &str| {
            let l = line.trim();
            if l.starts_with("render ") {
                set_render_progress(&sh_prog, id, "encode", 94.0, "Denoising and encoding PNG…");
            } else if l.starts_with("wrote ") {
                set_render_progress(&sh_prog, id, "encode", 98.0, "Writing rendered image…");
            }
        }));
        let result = run_bob_inner(
            &shared2,
            &argv,
            Some(stdin.as_bytes()),
            &shared2.work,
            900_000,
            false,
            progress,
            false,
        );
        done.store(true, Ordering::Relaxed);
        let ms = t0.elapsed().as_millis() as u64;
        match result {
            Ok(out) if out.code == 0 => {
                let picture = std::fs::read(&png_path).unwrap_or_default();
                let _ = std::fs::remove_file(&png_path);
                if picture.is_empty() {
                    shared2.put(|st| {
                        let mut r = J::obj();
                        r.set("status", J::S("error".into()));
                        r.set("id", J::Num(id as f64));
                        r.set("error", J::S("bob did not write a rendered image".into()));
                        r.set("text", J::S("Render failed: no image was written.".into()));
                        r.set("pct", J::Num(0.0));
                        st.render = r;
                    });
                } else {
                    shared2.put(|st| {
                        st.picture = picture;
                        let mut r = J::obj();
                        r.set("status", J::S("ok".into()));
                        r.set("id", J::Num(id as f64));
                        r.set("n", J::Num(old_n + 1.0));
                        r.set("rev", J::Num(cur_rev as f64));
                        r.set("what", J::S(what));
                        r.set("ms", J::Num(ms as f64));
                        r.set("pct", J::Num(100.0));
                        r.set("phase", J::S("done".into()));
                        r.set("text", J::S("Render ready.".into()));
                        if let Some(s) = spp {
                            r.set("spp", J::Num(s as f64));
                        }
                        st.render = r;
                    });
                }
            }
            Ok(out) => {
                let _ = std::fs::remove_file(&png_path);
                let rep = parse_json(String::from_utf8_lossy(&out.stdout).trim()).ok();
                let msg = rep
                    .as_ref()
                    .and_then(|r| r.get("error"))
                    .and_then(|e| e.as_str())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| {
                        let e = out.stderr.trim();
                        let e = e.strip_prefix("error: ").unwrap_or(e);
                        if e.is_empty() {
                            format!("bob stopped (exit code {})", out.code)
                        } else {
                            e.to_string()
                        }
                    });
                shared2.put(|st| {
                    let mut r = J::obj();
                    r.set("status", J::S("error".into()));
                    r.set("id", J::Num(id as f64));
                    r.set("error", J::S(msg.clone()));
                    r.set("text", J::S(format!("Render failed: {}", msg)));
                    r.set("pct", J::Num(0.0));
                    st.render = r;
                });
            }
            Err(e) => {
                shared2.put(|st| {
                    let mut r = J::obj();
                    r.set("status", J::S("error".into()));
                    r.set("id", J::Num(id as f64));
                    r.set("error", J::S(e.clone()));
                    r.set("text", J::S(format!("Render failed: {}", e)));
                    r.set("pct", J::Num(0.0));
                    st.render = r;
                });
            }
        }
    });
    Ok(())
}

// ---------------------------------------------------------------------------
// One-shot exports for the in-app Export sheet

struct ExportData {
    bytes: Vec<u8>,
    ctype: &'static str,
    filename: &'static str,
    warnings: Vec<String>,
}

fn json_warnings(rep: &J) -> Vec<String> {
    rep.get("warnings")
        .and_then(|w| w.as_arr())
        .map(|a| {
            a.iter()
                .filter_map(|x| x.as_str().map(|s| s.to_string()))
                .collect()
        })
        .unwrap_or_default()
}

fn collect_warning_lines(out: &RunOutcome) -> Vec<String> {
    let mut v: Vec<String> = Vec::new();
    for bytes in [out.stderr.as_bytes(), out.stdout.as_slice()] {
        let s = String::from_utf8_lossy(bytes);
        for line in s.lines() {
            let t = line.trim();
            let low = t.to_ascii_lowercase();
            if (low.starts_with("warning:") || low.starts_with("warning ")) && !t.is_empty() {
                let txt = t.strip_prefix("warning:").unwrap_or(t).trim().to_string();
                if !txt.is_empty() && !v.iter().any(|x| x == &txt) {
                    v.push(txt);
                }
            }
        }
    }
    v
}

fn sanitize_model_name(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    for ext in [".glb", ".pipe"] {
        if s.to_ascii_lowercase().ends_with(ext) {
            s.truncate(s.len() - ext.len());
        }
    }
    let cleaned: String = s
        .chars()
        .filter(|c| !matches!(c, '\\' | '/' | ':' | '*' | '?' | '"' | '<' | '>' | '|') && !c.is_control())
        .take(60)
        .collect();
    let cleaned = cleaned.trim().to_string();
    if cleaned.is_empty() {
        "bob-model".to_string()
    } else {
        cleaned
    }
}

fn url_encode_component(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        let keep = b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if keep {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn whole_number(v: &J, name: &str, min: i64, max: i64) -> Result<i64, String> {
    let n = v
        .as_f64()
        .ok_or_else(|| format!("{} must be a whole number", name))?;
    if !n.is_finite() || n != n.trunc() || n < min as f64 || n > max as f64 {
        return Err(format!(
            "{} must be a whole number from {} to {}",
            name, min, max
        ));
    }
    Ok(n as i64)
}

fn parse_size(v: &str) -> Result<String, String> {
    let s = v.trim();
    let (ws, hs) = s.split_once('x').ok_or("size must look like 720x520")?;
    let parse = |p: &str| -> Option<u32> {
        if p.is_empty() || p.len() > 5 || !p.chars().all(|c| c.is_ascii_digit()) {
            return None;
        }
        p.parse().ok()
    };
    let w = parse(ws).ok_or("size must look like 720x520")?;
    let h = parse(hs).ok_or("size must look like 720x520")?;
    if w == 0 || h == 0 || w > 8192 || h > 4096 {
        return Err("size must be up to 8192x4096".into());
    }
    Ok(format!("{}x{}", w, h))
}

fn export_failure(out: &RunOutcome, text: &str) -> Option<String> {
    let rep = parse_json(text.trim()).ok();
    let ok = rep
        .as_ref()
        .and_then(|r| r.get("ok"))
        .and_then(|v| v.as_bool());
    if out.code == 0 && ok == Some(true) {
        return None;
    }
    if out.code == 0 && rep.is_none() {
        // Human-readable Bob output from a successful picture export. Non-fatal warnings on
        // stderr (e.g. "warning: part ... is empty" or material hints) never fail the export.
        let err = out.stderr.trim();
        let only_warnings = err.is_empty()
            || err.lines().all(|l| {
                let t = l.trim();
                let low = t.to_ascii_lowercase();
                t.is_empty() || low.starts_with("warning:") || low.starts_with("warning ")
            });
        if only_warnings {
            return None;
        }
    }
    let msg = rep
        .as_ref()
        .and_then(|r| r.get("error"))
        .and_then(|e| e.as_str())
        .map(|s| s.to_string())
        .unwrap_or_else(|| {
            let e = out.stderr.trim();
            let e = e.strip_prefix("error: ").unwrap_or(e);
            if e.is_empty() {
                let tail = out
                    .stdout
                    .iter()
                    .rev()
                    .take(400)
                    .copied()
                    .collect::<Vec<u8>>();
                let tail = String::from_utf8_lossy(&tail);
                let tail = tail.trim();
                if out.code == 0 && !tail.is_empty() {
                    String::new()
                } else if !tail.is_empty() {
                    tail.lines().last().unwrap_or("").to_string()
                } else {
                    format!("bob stopped (exit code {})", out.code)
                }
            } else {
                e.to_string()
            }
        });
    if msg.is_empty() {
        None
    } else {
        Some(msg)
    }
}

fn set_export_progress_phase(
    shared: &Arc<Shared>,
    id: u64,
    status: &str,
    pct: f64,
    text: String,
    fmt: &str,
    phase: &str,
) {
    let job = shared.export_job.lock().unwrap().clone();
    shared.put(|st| {
        let cur_id = st.export.get("id").and_then(|v| v.as_f64());
        let cur_busy = st.export.str_of("status") == Some("busy");
        let cur_phase = st.export.str_of("phase").unwrap_or("");
        if status == "busy" {
            // Only the active export job may update busy progress, and a late render-phase
            // callback can never overwrite a later phase (encode/save).
            if cur_busy && cur_id != Some(id as f64) {
                return;
            }
            if cur_id == Some(id as f64) && matches!(cur_phase, "encode" | "save" | "done") {
                return;
            }
            if cur_id == Some(id as f64) && phase == "render" && matches!(cur_phase, "encode" | "save") {
                return;
            }
        }
        let same_active = cur_id == Some(id as f64) && cur_busy && status == "busy";
        let prev = if same_active {
            st.export.get("pct").and_then(|v| v.as_f64()).unwrap_or(0.0)
        } else {
            0.0
        };
        let p = if status == "busy" { pct.max(prev) } else { pct };
        let mut o = J::obj();
        o.set("id", J::Num(id as f64));
        o.set("job", J::S(job));
        o.set("phase", J::S(phase.to_string()));
        o.set("status", J::S(status.to_string()));
        o.set("pct", J::Num(p.round().clamp(0.0, 100.0)));
        o.set("text", J::S(text));
        o.set("format", J::S(fmt.to_string()));
        st.export = o;
    });
}

fn set_export_progress(shared: &Arc<Shared>, id: u64, status: &str, pct: f64, text: String, fmt: &str) {
    let phase = if status == "busy" { "render" } else { "done" };
    set_export_progress_phase(shared, id, status, pct, text, fmt, phase);
}

fn export_progress_active(shared: &Shared, id: u64) -> bool {
    let st = shared.st.lock().unwrap();
    st.export.get("id").and_then(|v| v.as_f64()) == Some(id as f64)
        && st.export.str_of("status") == Some("busy")
}

fn parse_frame_line(line: &str) -> Option<(u32, u32)> {
    let rest = line.trim().strip_prefix("frame ")?;
    let (a, b) = rest.split_once('/')?;
    let k: u32 = a.trim().parse().ok()?;
    let n: u32 = b.split_whitespace().next()?.parse().ok()?;
    if n == 0 {
        return None;
    }
    Some((k, n))
}

fn base64_encode(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(T[((n >> 18) & 63) as usize] as char);
        out.push(T[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 { T[((n >> 6) & 63) as usize] as char } else { '=' });
        out.push(if chunk.len() > 2 { T[(n & 63) as usize] as char } else { '=' });
    }
    out
}

/// One self-contained HTML page: the viewer, the GLB model, and no network access.
fn export_html_page(
    shared: &Arc<Shared>,
    script: &str,
    id: u64,
    model_name: &str,
) -> Result<(Vec<u8>, Vec<String>), String> {
    set_export_progress(
        shared,
        id,
        "busy",
        12.0,
        "Building the 3D model for the HTML viewer…".into(),
        "html",
    );
    let tmp = next_out(shared, "glb");
    let tmp_s = tmp.to_string_lossy().into_owned();
    let argv = vec![
        "eval".to_string(),
        "--json".to_string(),
        "--scene".to_string(),
        "--out".to_string(),
        tmp_s,
        "-".to_string(),
    ];
    let out = match run_bob(shared, &argv, Some(script.as_bytes()), &shared.work, 120_000, false) {
        Ok(o) => o,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            return Err(e);
        }
    };
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    if let Some(msg) = export_failure(&out, &text) {
        let _ = std::fs::remove_file(&tmp);
        return Err(msg);
    }
    let glb = match std::fs::read(&tmp) {
        Ok(b) => b,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            return Err(format!("cannot read the HTML viewer model: {}", e));
        }
    };
    let _ = std::fs::remove_file(&tmp);
    if glb.is_empty() {
        return Err("bob wrote an empty model".into());
    }
    set_export_progress(
        shared,
        id,
        "busy",
        86.0,
        "Packing the standalone HTML viewer…".into(),
        "html",
    );
    let rep = parse_json(text.trim()).ok();
    let parts = rep
        .as_ref()
        .and_then(|r| r.get("parts").cloned())
        .unwrap_or_else(|| J::obj());
    let warnings = rep.as_ref().map(json_warnings).unwrap_or_default();
    let mut st = J::obj();
    st.set("name", J::S(model_name.to_string()));
    st.set("status", J::S("ok".into()));
    st.set("error", J::Null);
    st.set("rev", J::Num(0.0));
    st.set("parts", parts);
    st.set(
        "warnings",
        J::A(warnings.iter().map(|w| J::S(w.clone())).collect()),
    );
    st.set("hints", hints(script));
    let mut data = J::obj();
    data.set("state", st);
    data.set("model", J::S(base64_encode(&glb)));
    data.set("gz", J::Bool(false));
    data.set("picture", J::Null);
    // "<" is written as an escape so no script text can end the data element early.
    let json = data.to_json().replace('<', "\\u003c");
    let head = "<meta charset=\"utf-8\">\n<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; base-uri 'none'; form-action 'none'\">";
    let page = VIEW_HTML.replacen("<meta charset=\"utf-8\">", head, 1);
    let inject = format!(
        "<script type=\"application/json\" id=\"saved\">{}</script>\n<script>",
        json
    );
    let page = page.replacen("<script>", &inject, 1);
    let safe_title = model_name
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;");
    let page = page.replacen(
        "<title>Bob live preview</title>",
        &format!("<title>{} - Bob 3D</title>", safe_title),
        1,
    );
    Ok((page.into_bytes(), warnings))
}

fn export_media(shared: &Arc<Shared>, ask: &J) -> Result<ExportData, String> {
    let _guard = shared.export_lock.lock().unwrap();
    shared.export_cancel.store(false, Ordering::Relaxed);
    {
        let job = match ask.get("job") {
            Some(J::S(s)) => s.clone(),
            Some(v) if v.as_f64().is_some() => v.to_json(),
            _ => String::new(),
        };
        *shared.export_job.lock().unwrap() = job;
    }
    let fmt = ask
        .str_of("format")
        .ok_or("missing format")?
        .trim()
        .trim_start_matches('.')
        .to_ascii_lowercase();
    let &(ext, ctype, filename) = EXPORT_FORMATS
        .iter()
        .find(|(f, _, _)| *f == fmt)
        .ok_or_else(|| {
            format!(
                "format must be one of {}",
                EXPORT_FORMATS
                    .iter()
                    .map(|(f, _, _)| *f)
                    .collect::<Vec<_>>()
                    .join(", ")
            )
        })?;
    let script = match ask.str_of("script") {
        Some(s) if !s.trim().is_empty() => s.to_string(),
        _ => read_scene(shared)?,
    };
    if script.trim().is_empty() {
        return Err("there is no script to export".into());
    }
    let model_name = {
        let from_ask = ask.str_of("name").map(|s| sanitize_model_name(s)).filter(|s| !s.is_empty());
        match from_ask {
            Some(n) => n,
            None => {
                let s = shared
                    .settings
                    .lock()
                    .unwrap()
                    .get("modelName")
                    .and_then(|v| v.as_str())
                    .map(|s| sanitize_model_name(s))
                    .unwrap_or_default();
                if s.is_empty() { "bob-model".to_string() } else { s }
            }
        }
    };

    let id = shared.out_count.fetch_add(1, Ordering::Relaxed) + 1;
    let label = ext.to_uppercase();
    let tmp = next_out(shared, ext);
    if ext == "html" {
        return match export_html_page(shared, &script, id, &model_name) {
            Ok((page, warnings)) => {
                set_export_progress(shared, id, "ok", 100.0, "HTML viewer ready.".into(), "html");
                Ok(ExportData { bytes: page, ctype, filename, warnings })
            }
            Err(e) => {
                set_export_progress(shared, id, "error", 0.0, format!("HTML viewer failed: {}", e), "html");
                Err(e)
            }
        };
    }
    let is_picture = PICTURE_EXTS.contains(&ext);
    let tprefix = time_prefix(ask, &script)?;
    let done = Arc::new(AtomicBool::new(false));
    let est_size = ask
        .str_of("size")
        .and_then(|s| s.split_once('x'))
        .and_then(|(a, b)| Some((a.trim().parse::<f64>().ok()?, b.trim().parse::<f64>().ok()?)));
    let (est_w, est_h) = est_size.unwrap_or((960.0, 540.0));
    let est_spp = ask.get("spp").and_then(|v| v.as_f64()).unwrap_or(16.0).max(1.0);
    let est_fast = ask.get("fast").and_then(|v| v.as_bool()).unwrap_or(false);
    let kind_text = match ext {
        "gif" => "GIF animation",
        "y4m" => "Y4M video",
        "png" => "PNG image",
        "glb" => "GLB model",
        "stl" => "STL mesh",
        "obj" => "OBJ mesh",
        "3mf" => "3MF model",
        _ => "file",
    };
    let expected_ms = if is_picture {
        (est_w * est_h * est_spp / 18_000.0 * if est_fast { 0.35 } else { 1.0 }).clamp(700.0, 240_000.0)
    } else {
        1400.0
    };
    let size_desc = est_size
        .map(|(w, h)| format!(" ({}×{}, {} spp)", w as u32, h as u32, est_spp as u32))
        .unwrap_or_default();
    let (argv, timeout_ms) = if !is_picture {
        (
            vec![
                "eval".to_string(),
                "--json".to_string(),
                "--out".to_string(),
                tmp.to_string_lossy().into_owned(),
                "-".to_string(),
            ],
            120_000,
        )
    } else {
        let mut argv = vec![
            "eval".to_string(),
            "--render".to_string(),
            tmp.to_string_lossy().into_owned(),
        ];
        if let Some(size) = ask.str_of("size") {
            argv.push("--size".into());
            argv.push(parse_size(size)?);
        }
        if let Some(spp) = ask.get("spp") {
            argv.push("--spp".into());
            argv.push(whole_number(spp, "spp", 1, 65536)?.to_string());
        }
        let frames = match ask.get("frames") {
            Some(v) => Some(whole_number(v, "frames", 1, 10000)?),
            None => None,
        };
        if ext == "png" {
            if frames.unwrap_or(1) > 1 {
                return Err("PNG export is a single image; use GIF or Y4M for animation".into());
            }
            // A PNG export is always one picture, even if the script renders a clip.
            argv.push("--frames".into());
            argv.push("1".into());
        } else if let Some(n) = frames {
            argv.push("--frames".into());
            argv.push(n.to_string());
        }
        if let Some(fps) = ask.get("fps") {
            argv.push("--fps".into());
            argv.push(whole_number(fps, "fps", 1, 1000)?.to_string());
        }
        if ask.get("fast").and_then(|v| v.as_bool()) == Some(true) {
            argv.push("--fast".into());
        }
        argv.push("-".into());
        (argv, 900_000)
    };
    let extra = match ask.get("view") {
        Some(v) if is_picture => camera_override(v)?,
        _ => String::new(),
    };
    let stdin = format!("{}{}{}", tprefix, script, extra);

    let start_text = if is_picture {
        format!("Rendering {}{}…", kind_text, size_desc)
    } else {
        format!("Building {} geometry…", label)
    };
    set_export_progress(shared, id, "busy", if is_picture { 5.0 } else { 10.0 }, start_text, ext);
    // Multi-frame picture exports (GIF/Y4M) report frame-accurate progress from Bob's own
    // "frame k/n" lines; only single-shot work uses the estimate thread.
    if !(is_picture && ext != "png") {
        let d2 = done.clone();
        let sh = shared.clone();
        let kind = kind_text.to_string();
        let lb = label.clone();
        let fmt = ext.to_string();
        let is_pic = is_picture;
        let multi = ext != "png";
        std::thread::spawn(move || {
            let t0 = Instant::now();
            while !d2.load(Ordering::Relaxed) {
                std::thread::sleep(Duration::from_millis(150));
                if d2.load(Ordering::Relaxed) {
                    break;
                }
                if !export_progress_active(&sh, id) {
                    break;
                }
                let el = t0.elapsed().as_secs_f64() * 1000.0;
                let frac = 1.0 - (-el / expected_ms).exp();
                let (base, span) = if is_pic { (5.0, 83.0) } else { (10.0, 76.0) };
                let pct = base + span * frac;
                let text = if is_pic {
                    if el < 260.0 {
                        format!("Preparing {} render.", kind)
                    } else if multi {
                        format!("Rendering {}.", kind)
                    } else {
                        format!("Rendering {}{}.", kind, size_desc)
                    }
                } else if frac < 0.55 {
                    format!("Building {} geometry.", lb)
                } else {
                    format!("Writing {} file.", lb)
                };
                set_export_progress(&sh, id, "busy", pct, text, &fmt);
            }
        });
    }
    let export_t0 = Instant::now();
    let progress: Option<ProgressFn> = if is_picture {
        let sh = shared.clone();
        let lb = label.clone();
        let fmt = ext.to_string();
        let frame_mode = ext != "png";
        Some(Arc::new(move |line: &str| {
            let line = line.trim();
            if let Some((k, n)) = parse_frame_line(line) {
                let el = export_t0.elapsed().as_secs_f64();
                let eta = if k > 0 { el * (n.saturating_sub(k)) as f64 / k as f64 } else { 0.0 };
                let pct = 100.0 * (k as f64) / (n as f64);
                let text = format!(
                    "Rendering frames {}/{} ({:.1}s · ETA {:.1}s)",
                    k, n, el, eta.max(0.0)
                );
                set_export_progress_phase(&sh, id, "busy", pct, text, &fmt, "render");
            } else if frame_mode {
                // Frame-accurate mode: only Bob's frame lines update the bar.
            } else if line.starts_with("render ") {
                set_export_progress(&sh, id, "busy", 95.0, format!("Encoding {}.", lb), &lb.to_lowercase());
            } else if line.starts_with("wrote ") {
                set_export_progress(&sh, id, "busy", 99.0, format!("Saving {}.", lb), &lb.to_lowercase());
            }
        }))
    } else {
        None
    };

    let result = run_bob_inner(
        shared,
        &argv,
        Some(stdin.as_bytes()),
        &shared.work,
        timeout_ms,
        false,
        progress,
        true,
    );
    done.store(true, Ordering::Relaxed);
    if shared.export_cancel.load(Ordering::Relaxed) {
        let _ = std::fs::remove_file(&tmp);
        set_export_progress_phase(shared, id, "cancelled", 0.0, "Export cancelled.".into(), ext, "done");
        return Err("export cancelled".into());
    }
    let out = match result {
        Ok(o) => o,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            if shared.export_cancel.load(Ordering::Relaxed) {
                set_export_progress_phase(shared, id, "cancelled", 0.0, "Export cancelled.".into(), ext, "done");
                return Err("export cancelled".into());
            }
            set_export_progress(shared, id, "error", 0.0, format!("{} failed: {}", kind_text, e), ext);
            return Err(e);
        }
    };
    if shared.export_cancel.load(Ordering::Relaxed) {
        let _ = std::fs::remove_file(&tmp);
        set_export_progress_phase(shared, id, "cancelled", 0.0, "Export cancelled.".into(), ext, "done");
        return Err("export cancelled".into());
    }
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    if let Some(msg) = export_failure(&out, &text) {
        let _ = std::fs::remove_file(&tmp);
        set_export_progress(shared, id, "error", 0.0, format!("{} failed: {}", kind_text, msg), ext);
        return Err(msg);
    }
    let bytes = match std::fs::read(&tmp) {
        Ok(b) => b,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            let msg = format!("cannot read exported {}: {}", ext, e);
            set_export_progress(shared, id, "error", 0.0, format!("{} failed: {}", kind_text, msg), ext);
            return Err(msg);
        }
    };
    let _ = std::fs::remove_file(&tmp);
    if bytes.is_empty() {
        let e = format!("bob wrote an empty {} file", ext);
        set_export_progress(shared, id, "error", 0.0, format!("{} failed: {}", kind_text, e), ext);
        return Err(e);
    }
    set_export_progress(shared, id, "ok", 100.0, format!("{} ready.", kind_text), ext);
    let mut warnings = collect_warning_lines(&out);
    if let Ok(rep) = parse_json(text.trim()) {
        for w in json_warnings(&rep) {
            if !warnings.iter().any(|x| x == &w) {
                warnings.push(w);
            }
        }
    }
    Ok(ExportData {
        bytes,
        ctype,
        filename,
        warnings,
    })
}

// ---------------------------------------------------------------------------
// Paths

fn resolve_in_work(work: &Path, p: &str) -> Result<PathBuf, String> {
    let p = p.trim();
    if p.is_empty() {
        return Err("empty path".into());
    }
    if p.starts_with('/') || p.starts_with('\\') || (p.len() > 1 && p.as_bytes()[1] == b':') {
        return Err(format!("{}: paths are relative to the workspace", p));
    }
    let mut out = work.to_path_buf();
    for comp in Path::new(p).components() {
        match comp {
            std::path::Component::Normal(c) => out.push(c),
            std::path::Component::CurDir => {}
            _ => return Err(format!("{}: paths may not leave the workspace", p)),
        }
    }
    Ok(out)
}

// ---------------------------------------------------------------------------
// Edits / scripts (ports bob-mcp.py)

fn edited(script: &str, edits: &J) -> Result<String, String> {
    let items = edits.as_arr().ok_or("edits is a list of [old, new]")?;
    let list: Vec<&J> = if items.len() == 2 && items.iter().all(|x| matches!(x, J::S(_))) {
        vec![edits]
    } else {
        items.iter().collect()
    };
    let mut s = script.to_string();
    for (i, e) in list.iter().enumerate() {
        let pair = e.as_arr().ok_or(format!("edit {} is not [old, new]", i + 1))?;
        if pair.len() != 2 {
            return Err(format!("edit {} is not [old, new]", i + 1));
        }
        let old = pair[0].as_str().ok_or(format!("edit {} is not [old, new]", i + 1))?;
        let new = pair[1].as_str().ok_or(format!("edit {} is not [old, new]", i + 1))?;
        if old.is_empty() {
            return Err(format!("edit {} is not [old, new]; nothing was changed", i + 1));
        }
        let n = s.matches(old).count();
        if n > 1 {
            return Err(format!(
                "edit {}: its old text is there {} times: give more of it; nothing was changed",
                i + 1,
                n
            ));
        }
        if n == 0 {
            return Err(format!(
                "edit {}: its old text is not in the script; nothing was changed",
                i + 1
            ));
        }
        s = s.replacen(old, new, 1);
    }
    Ok(s)
}

fn get_script(args: &J, work: &Path) -> Result<String, String> {
    let script = args.str_of("script");
    let path = args.str_of("path");
    let edits = args.get("edits");
    if path.is_none() {
        let script = script.ok_or("missing argument: script, or path of a .pipe file that has it")?;
        return match edits {
            None => Ok(script.to_string()),
            Some(e) => edited(script, e),
        };
    }
    let path = path.unwrap();
    if !path.to_lowercase().ends_with(".pipe") {
        return Err("path must be a .pipe file".into());
    }
    let full = resolve_in_work(work, path)?;
    let old = if full.is_file() {
        std::fs::read_to_string(&full).map_err(|e| format!("{}: {}", path, e))?
    } else {
        if script.is_none() {
            return Err(format!("{}: no such file; send script too, once", path));
        }
        String::new()
    };
    let new = match script {
        None => old.clone(),
        Some(s) => s.to_string(),
    };
    let new = match edits {
        None => new,
        Some(e) => edited(&new, e)?,
    };
    if new != old {
        if let Some(parent) = full.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        std::fs::write(&full, new.as_bytes()).map_err(|e| format!("{}: {}", path, e))?;
    }
    Ok(new)
}

fn prepare_out(work: &Path, p: &str, exts: &[&str]) -> Result<String, String> {
    let lower = p.to_lowercase();
    let ok = exts.iter().any(|e| lower.ends_with(&format!(".{}", e)));
    if !ok {
        return Err(format!("{}: the file must end in {}", p, exts.join(" ")));
    }
    let full = resolve_in_work(work, p)?;
    if let Some(parent) = full.parent() {
        if !parent.is_dir() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("cannot create {}: {}", parent.display(), e))?;
        }
    }
    Ok(full.to_string_lossy().into_owned())
}

fn bob_value(v: &J) -> Result<String, String> {
    match v {
        J::Bool(b) => Ok(if *b { "true" } else { "false" }.into()),
        J::Num(n) => Ok(format!("{}", n)),
        J::S(s) => {
            let q = if s.contains('"') && !s.contains('\'') { '\'' } else { '"' };
            if s.contains(q) {
                return Err("a string value with both ' and \" cannot be written as a Bob string".into());
            }
            Ok(format!("{}{}{}", q, s, q))
        }
        J::A(items) => {
            let mut parts = Vec::new();
            for x in items {
                parts.push(bob_value(x)?);
            }
            let comma = if items.len() == 1 { "," } else { "" };
            Ok(format!("({}{})", parts.join(", "), comma))
        }
        _ => Err("set values are numbers, strings, booleans or lists".into()),
    }
}

fn variant(d: &J) -> Result<String, String> {
    match d {
        J::S(s) => Ok(s.clone()),
        J::O(pairs) => {
            if pairs.is_empty() {
                return Err("each item of sets is an object such as {\"w\": 1.2} or a string w=1.2;h=2".into());
            }
            let mut out = Vec::new();
            for (k, v) in pairs {
                let ok = !k.is_empty()
                    && k.chars()
                        .next()
                        .map(|c| c.is_ascii_alphabetic() || c == '_')
                        .unwrap_or(false)
                    && k.chars().all(|c| c.is_ascii_alphanumeric() || c == '_');
                if !ok {
                    return Err(format!("{:?} is not a variable name", k));
                }
                out.push(format!("{}={}", k, bob_value(v)?));
            }
            Ok(out.join(";"))
        }
        _ => Err("each item of sets is an object such as {\"w\": 1.2} or a string w=1.2;h=2".into()),
    }
}

// ---------------------------------------------------------------------------
// Report formatting

const PART_KEYS: &[(&str, &str)] = &[
    ("faces", "F"),
    ("watertight", "WT"),
    ("components", "pieces"),
    ("genus", "g"),
    ("volume", "vol"),
    ("boundary_edges", "B"),
    ("non_manifold_edges", "NM"),
];

fn part_line(name: &str, part: &J) -> String {
    let mut line = format!("{}:", name);
    if let J::O(pairs) = part {
        for (k, v) in pairs {
            if k == "bbox_min" || k == "bbox_max" || k == "material" {
                continue;
            }
            let key = PART_KEYS
                .iter()
                .find(|(a, _)| *a == k)
                .map(|(_, b)| *b)
                .unwrap_or(k.as_str());
            let val = match v {
                J::Bool(b) => {
                    if k == "watertight" {
                        if *b { "ok".to_string() } else { "NO".to_string() }
                    } else {
                        b.to_string()
                    }
                }
                other => other.to_json(),
            };
            line.push_str(&format!(" {}={}", key, val));
        }
        if let (Some(lo), Some(hi)) = (part.get("bbox_min"), part.get("bbox_max")) {
            line.push_str(&format!(" bbox={}..{}", lo.to_json(), hi.to_json()));
        }
    }
    line
}

fn told(rep: &J, name: &str, brief: bool) -> Vec<String> {
    let at = if name.is_empty() {
        String::new()
    } else {
        format!("{}: ", name)
    };
    let mut lines = Vec::new();
    if let Some(e) = rep.get("error").and_then(|e| e.as_str()) {
        lines.push(format!("{}error: {}", at, e));
    }
    if let Some(ws) = rep.get("warnings").and_then(|w| w.as_arr()) {
        for w in ws {
            if let Some(s) = w.as_str() {
                lines.push(format!("{}warning: {}", at, s));
            }
        }
    }
    if let Some(parts) = rep.get("parts").and_then(|p| p.as_obj()) {
        for (k, v) in parts {
            let watertight = v.get("watertight").and_then(|w| w.as_bool()).unwrap_or(true);
            if brief && watertight {
                continue;
            }
            let full = if name.is_empty() {
                format!("- {}", k)
            } else {
                format!("{} {}", name, k)
            };
            lines.push(part_line(&full, v));
        }
    }
    let skip = [
        "ok", "elapsed_ms", "eval_ms", "written", "set", "lights", "render", "error", "warnings", "parts", "log",
    ];
    if let J::O(pairs) = rep {
        for (k, v) in pairs {
            if skip.contains(&k.as_str()) {
                continue;
            }
            lines.push(format!("{}{}: {}", at, k, v.to_json()));
        }
    }
    lines
}

// ---------------------------------------------------------------------------
// MCP over Streamable HTTP

fn s(v: &str) -> J {
    J::S(v.to_string())
}

fn string_schema() -> J {
    let mut o = J::obj();
    o.set("type", s("string"));
    o
}

fn strings_schema() -> J {
    let mut o = J::obj();
    o.set("type", s("array"));
    o.set("items", string_schema());
    o
}

fn boolean_schema() -> J {
    let mut o = J::obj();
    o.set("type", s("boolean"));
    o
}

fn int_schema() -> J {
    let mut o = J::obj();
    o.set("type", s("integer"));
    o
}

fn tools_schema() -> J {
    let tool = |name: &str, desc: &str, props: Vec<(&str, J)>, required: Vec<&str>| -> J {
        let mut t = J::obj();
        t.set("name", s(name));
        t.set("description", s(desc));
        let mut schema = J::obj();
        schema.set("type", s("object"));
        let mut p = J::obj();
        for (k, v) in props {
            p.set(k, v);
        }
        schema.set("properties", p);
        if !required.is_empty() {
            schema.set("required", J::A(required.into_iter().map(|r| s(r)).collect()));
        }
        t.set("inputSchema", schema);
        t
    };

    let mut spec = tool(
        "spec",
        "Bob's language reference. topic: none for the core; names (gear thread) for just these; or materials, scene, anim, rig, sculta, cli, all.",
        vec![("topic", string_schema())],
        vec![],
    );
    let mut ro = J::obj();
    ro.set("readOnlyHint", J::Bool(true));
    spec.set("annotations", ro.clone());

    let eval = tool(
        "eval",
        "Run a script: warnings, then a line per part (see Check in spec). path (.pipe) keeps the script: then send only path and edits [[old, new], ...]. out: files to write (.glb .stl .obj .3mf), the last part or all with scene=true, or merge=true: a GLB of one mesh. Many models: scripts {name: script} and/or sets [{var: value}, ...]; writes out_dir/<name>[_k].<ext> (glb).",
        vec![
            ("script", string_schema()),
            ("path", string_schema()),
            ("edits", strings_schema()),
            ("out", strings_schema()),
            ("scene", boolean_schema()),
            ("merge", boolean_schema()),
            ("scripts", {
                let mut o = J::obj();
                o.set("type", s("object"));
                o.set("additionalProperties", string_schema());
                o
            }),
            ("sets", strings_schema()),
            ("out_dir", string_schema()),
            ("ext", strings_schema()),
            ("cwd", string_schema()),
        ],
        vec![],
    );

    let render = tool(
        "render",
        "Render script (or path, edits) to out (.png .gif .y4m) and show the PNG. preview: small. fast: drawn, not ray traced (see Check in spec). size: WxH. show: width sent back (512; 0: none). frames>1 animates.",
        vec![
            ("script", string_schema()),
            ("path", string_schema()),
            ("edits", strings_schema()),
            ("out", string_schema()),
            ("preview", boolean_schema()),
            ("fast", boolean_schema()),
            ("size", string_schema()),
            ("spp", int_schema()),
            ("frames", int_schema()),
            ("show", int_schema()),
            ("cwd", string_schema()),
        ],
        vec!["out"],
    );

    let mut inspect = tool(
        "inspect",
        "Check an .stl or .obj mesh (watertight, genus, volume, bbox).",
        vec![("path", string_schema()), ("cwd", string_schema())],
        vec!["path"],
    );
    inspect.set("annotations", ro);

    J::A(vec![spec, eval, render, inspect])
}

fn text_content(text: &str) -> J {
    let mut o = J::obj();
    o.set("type", s("text"));
    o.set("text", s(text));
    o
}

fn image_content(data: &[u8]) -> J {
    let mut o = J::obj();
    o.set("type", s("image"));
    o.set("data", s(&b64_encode(data)));
    o.set("mimeType", s("image/png"));
    o
}

fn b64_encode(data: &[u8]) -> String {
    const TABLE: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[(n >> 18) as usize & 63] as char);
        out.push(TABLE[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            TABLE[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

struct ToolError(String);

fn work_dir_of(shared: &Shared, args: &J) -> Result<PathBuf, ToolError> {
    match args.str_of("cwd") {
        None => Ok(shared.work.clone()),
        Some(cwd) => resolve_in_work(&shared.work, cwd).map_err(|e| ToolError(format!("cwd {}: {}", cwd, e))),
    }
}

fn mcp_spec(shared: &Shared, args: &J) -> Result<(String, bool), ToolError> {
    let topic = args.str_of("topic").unwrap_or("");
    let ok = topic
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '=' || c == ',' || c == ' ' || c == '-')
        && topic.len() <= 200;
    if !ok {
        return Err(ToolError("topic is a word such as materials or gear, or several".into()));
    }
    let mut words: Vec<String> = Vec::new();
    for w in topic.split(|c| c == ',' || c == ' ') {
        if !w.is_empty() && !words.iter().any(|x| x == w) {
            words.push(w.to_string());
        }
    }
    if words.is_empty() {
        words.push(String::new());
    }
    let mut said: Vec<String> = Vec::new();
    for w in &words {
        let cached = shared.spec_cache.lock().unwrap().get(w).cloned();
        let text = match cached {
            Some(t) => t,
            None => {
                let mut argv = vec!["spec".to_string()];
                if !w.is_empty() {
                    argv.push(w.clone());
                }
                let out = run_bob(shared, &argv, None, &shared.work, 60_000, false).map_err(ToolError)?;
                if out.code != 0 {
                    let e = if out.stderr.trim().is_empty() {
                        String::from_utf8_lossy(&out.stdout).trim().to_string()
                    } else {
                        out.stderr.trim().to_string()
                    };
                    return Err(ToolError(if e.is_empty() { "bob spec failed".into() } else { e }));
                }
                let t = String::from_utf8_lossy(&out.stdout)
                    .trim_end_matches('\n')
                    .to_string();
                shared.spec_cache.lock().unwrap().insert(w.clone(), t.clone());
                t
            }
        };
        for line in text.split('\n') {
            if !said.iter().any(|x| x == line) {
                said.push(line.to_string());
            }
        }
    }
    Ok((said.join("\n"), false))
}

fn mcp_eval(shared: &Shared, args: &J) -> Result<(String, bool), ToolError> {
    let has_batch = args.get("scripts").is_some()
        || args.get("sets").is_some()
        || args.get("out_dir").is_some()
        || args.get("ext").is_some();
    let cwd = work_dir_of(shared, args)?;
    if has_batch {
        return mcp_batch(shared, args, &cwd);
    }
    let script = get_script(args, &cwd).map_err(ToolError)?;
    let mut argv = vec!["eval".to_string()];
    if let Some(outs) = args.get("out") {
        let outs = match outs {
            J::S(s0) => vec![J::S(s0.clone())],
            J::A(a) => a.clone(),
            _ => return Err(ToolError("out must be a list of file paths".into())),
        };
        for o in &outs {
            let p = o
                .as_str()
                .ok_or_else(|| ToolError("out must be a list of file paths".into()))?;
            let arg = prepare_out(&cwd, p, MESH_EXTS).map_err(ToolError)?;
            argv.push("--out".into());
            argv.push(arg);
        }
    }
    for k in ["scene", "merge"] {
        if args.get(k).and_then(|v| v.as_bool()) == Some(true) {
            argv.push(format!("--{}", k));
        }
    }
    argv.push("-".into());
    let out = run_bob(shared, &argv, Some(script.as_bytes()), &cwd, 120_000, false).map_err(ToolError)?;
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    let report_lines: Vec<&str> = text
        .lines()
        .filter(|l| !l.starts_with("OK [") && !l.starts_with("wrote "))
        .collect();
    let err = out.stderr.trim();
    let mut msg = if !err.is_empty() {
        format!("{}\n{}", err, report_lines.join("\n"))
    } else {
        report_lines.join("\n")
    };
    if msg.trim().is_empty() {
        msg = format!("(no output, exit code {})", out.code);
    }
    let failed = out.code != 0;
    let outs_named: Vec<String> = args
        .get("out")
        .and_then(|o| o.as_arr())
        .map(|a| {
            a.iter()
                .filter_map(|x| x.as_str())
                .map(|p| {
                    resolve_in_work(&cwd, p)
                        .map(|f| f.to_string_lossy().into_owned())
                        .unwrap_or_else(|_| p.to_string())
                })
                .collect()
        })
        .unwrap_or_default();
    if !outs_named.is_empty() && !failed {
        msg = format!("{}\nwrote: {}", msg, outs_named.join(", "));
    }
    Ok((msg, failed))
}

fn mcp_batch(shared: &Shared, args: &J, cwd: &Path) -> Result<(String, bool), ToolError> {
    let scripts: Vec<(String, J)> = match args.get("scripts") {
        None => {
            let script = get_script(args, cwd).map_err(ToolError)?;
            vec![("model".to_string(), J::S(script))]
        }
        Some(J::O(pairs)) if !pairs.is_empty() => {
            pairs.iter().map(|(k, v)| (k.clone(), v.clone())).collect()
        }
        Some(_) => return Err(ToolError("scripts must be an object {name: script}".into())),
    };
    for (name, v) in &scripts {
        if !matches!(v, J::S(_)) {
            return Err(ToolError("scripts must be an object {name: script}".into()));
        }
        let ok = !name.is_empty()
            && name
                .chars()
                .next()
                .map(|c| c.is_ascii_alphanumeric() || c == '_')
                .unwrap_or(false)
            && name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '.' || c == '-')
            && name.len() <= 100;
        if !ok {
            return Err(ToolError(format!("{:?}: a name is letters, digits, _ . -", name)));
        }
    }
    let sets: Vec<J> = match args.get("sets") {
        None => Vec::new(),
        Some(J::A(a)) => a.clone(),
        Some(_) => return Err(ToolError("sets must be a list".into())),
    };
    if args.get("out").is_some() {
        return Err(ToolError("a batch writes with out_dir and ext, not out".into()));
    }
    let out_dir = match args.str_of("out_dir") {
        Some(d) => {
            let full = resolve_in_work(cwd, d).map_err(ToolError)?;
            std::fs::create_dir_all(&full)
                .map_err(|e| ToolError(format!("cannot create {}: {}", full.display(), e)))?;
            Some(full)
        }
        None => None,
    };
    let exts: Vec<String> = match args.get("ext") {
        None => {
            if out_dir.is_some() {
                vec!["glb".into()]
            } else {
                Vec::new()
            }
        }
        Some(J::S(s0)) => vec![s0.to_lowercase().trim_start_matches('.').to_string()],
        Some(J::A(a)) => a
            .iter()
            .filter_map(|x| x.as_str())
            .map(|e| e.to_lowercase().trim_start_matches('.').to_string())
            .collect(),
        Some(_) => return Err(ToolError("ext must be a list of file types".into())),
    };
    let batch_exts: Vec<&str> = MESH_EXTS.iter().copied().chain(["png"]).collect();
    for e in &exts {
        if !batch_exts.contains(&e.as_str()) {
            return Err(ToolError(format!(
                "ext is {} or png",
                batch_exts[..batch_exts.len() - 1].join(" ")
            )));
        }
    }

    let tmp = cwd.join(format!(".bob-batch-{}", now_ms()));
    std::fs::create_dir_all(&tmp).map_err(|e| ToolError(format!("cannot create {}: {}", tmp.display(), e)))?;
    let mut argv = vec!["eval".to_string(), "--json".into()];
    for v in &sets {
        argv.push("--variant".into());
        match variant(v) {
            Ok(v) => argv.push(v),
            Err(e) => {
                let _ = std::fs::remove_dir_all(&tmp);
                return Err(ToolError(e));
            }
        }
    }
    if let Some(d) = &out_dir {
        argv.push("--out-dir".into());
        argv.push(d.to_string_lossy().into_owned());
    }
    for e in &exts {
        argv.push("--ext".into());
        argv.push(e.clone());
    }
    for k in ["scene", "merge"] {
        if args.get(k).and_then(|v| v.as_bool()) == Some(true) {
            argv.push(format!("--{}", k));
        }
    }
    for (name, script) in &scripts {
        let p = tmp.join(format!("{}.pipe", name));
        if p.is_file() {
            let _ = std::fs::remove_dir_all(&tmp);
            return Err(ToolError(format!(
                "{:?}: same file as another script here; choose distinct names",
                name
            )));
        }
        let text = script.as_str().unwrap_or("");
        if std::fs::write(&p, text.as_bytes()).is_err() {
            let _ = std::fs::remove_dir_all(&tmp);
            return Err(ToolError(format!("{}: cannot write", p.display())));
        }
        argv.push(p.to_string_lossy().into_owned());
    }
    let n = scripts.len() * sets.len().max(1);
    let timeout = std::cmp::max(120_000, 30_000 * n as u64);
    let out = run_bob(shared, &argv, None, cwd, timeout, false).map_err(|e| {
        let _ = std::fs::remove_dir_all(&tmp);
        ToolError(e)
    })?;
    let _ = std::fs::remove_dir_all(&tmp);
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    let mut lines_out: Vec<String> = Vec::new();
    let mut good = 0usize;
    let mut count = 0usize;
    let only = if scripts.len() == 1 { Some(scripts[0].0.clone()) } else { None };
    for line in text.lines() {
        let Ok(rep) = parse_json(line.trim()) else { continue };
        let named = rep.str_of("script").map(|x| x.to_string());
        let base = named
            .as_ref()
            .map(|x| {
                Path::new(x)
                    .file_stem()
                    .map(|f| f.to_string_lossy().into_owned())
                    .unwrap_or_default()
            })
            .or(only.clone())
            .unwrap_or_default();
        let name = if !sets.is_empty() {
            format!("{}_{}", base, count % sets.len())
        } else {
            base
        };
        if rep.get("ok").and_then(|x| x.as_bool()) == Some(true) {
            good += 1;
        }
        count += 1;
        lines_out.extend(told(&rep, &name, false));
    }
    let mut head = format!("{}/{} ok", good, n);
    if !exts.is_empty() {
        let where_ = match &out_dir {
            Some(d) => d.to_string_lossy().into_owned(),
            None => cwd.to_string_lossy().into_owned(),
        };
        head.push_str(&format!("; files: {}/<name>.{}", where_, exts.join("|")));
    }
    let err = out.stderr.trim().to_string();
    let mut body = vec![head];
    if !err.is_empty() {
        body.push(err);
    }
    body.extend(lines_out);
    Ok((body.join("\n"), good < n))
}

fn mcp_render(shared: &Shared, args: &J) -> Result<(String, bool, Vec<J>), ToolError> {
    let out_arg = args
        .str_of("out")
        .ok_or_else(|| ToolError("missing argument: out".into()))?
        .to_string();
    let cwd = work_dir_of(shared, args)?;
    let script = get_script(args, &cwd).map_err(ToolError)?;
    let out_full = prepare_out(&cwd, &out_arg, PICTURE_EXTS).map_err(ToolError)?;
    let mut argv = vec![
        "eval".to_string(),
        "--json".to_string(),
        "--render".to_string(),
        out_full.clone(),
    ];
    if let Some(size) = args.str_of("size") {
        let size = size.trim();
        let ok = {
            let parts: Vec<&str> = size.split('x').collect();
            parts.len() == 2
                && parts.iter().all(|p| {
                    !p.is_empty() && p.chars().all(|c| c.is_ascii_digit()) && p.len() <= 5
                })
        };
        if !ok {
            return Err(ToolError("size must look like 640x360".into()));
        }
        argv.push("--size".into());
        argv.push(size.to_string());
    }
    if let Some(spp) = args.get("spp").and_then(|x| x.as_f64()) {
        if spp < 1.0 || spp > 65536.0 || spp != spp.trunc() {
            return Err(ToolError("spp must be a whole number from 1 to 65536".into()));
        }
        argv.push("--spp".into());
        argv.push(format!("{}", spp as i64));
    }
    if let Some(frames) = args.get("frames").and_then(|x| x.as_f64()) {
        if frames < 1.0 || frames > 10000.0 || frames != frames.trunc() {
            return Err(ToolError("frames must be a whole number from 1 to 10000".into()));
        }
        argv.push("--frames".into());
        argv.push(format!("{}", frames as i64));
    }
    if args.get("preview").and_then(|x| x.as_bool()) == Some(true) {
        argv.push("--preview".into());
    }
    if args.get("fast").and_then(|x| x.as_bool()) == Some(true) {
        argv.push("--fast".into());
    }
    argv.push("-".into());
    let out = run_bob(shared, &argv, Some(script.as_bytes()), &cwd, 900_000, false).map_err(ToolError)?;
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    let rep = parse_json(text.trim()).ok();
    let mut content: Vec<J> = Vec::new();
    let failed = out.code != 0
        || rep
            .as_ref()
            .and_then(|r| r.get("ok"))
            .and_then(|x| x.as_bool())
            == Some(false);
    let mut msg = match &rep {
        Some(r) => told(r, "", true).join("\n"),
        None => text.trim().to_string(),
    };
    let err = out.stderr.trim().to_string();
    if !err.is_empty() {
        msg = if msg.is_empty() {
            err
        } else {
            format!("{}\n{}", err, msg)
        };
    }
    if !failed {
        let written: Vec<String> = rep
            .as_ref()
            .and_then(|r| r.get("written"))
            .and_then(|w| w.as_arr())
            .map(|a| {
                a.iter()
                    .filter_map(|x| x.as_str())
                    .map(|x| x.to_string())
                    .collect()
            })
            .unwrap_or_default();
        let first = written
            .first()
            .map(|w| {
                let target = Path::new(&out_full)
                    .parent()
                    .unwrap_or(cwd.as_path())
                    .to_path_buf();
                let base = Path::new(w)
                    .file_name()
                    .map(|f| f.to_string_lossy().into_owned())
                    .unwrap_or_default();
                target.join(base)
            })
            .unwrap_or_else(|| PathBuf::from(&out_full));
        if !msg.is_empty() {
            msg = format!("wrote: {}\n{}", first.display(), msg);
        } else {
            msg = format!("wrote: {}", first.display());
        }
        let show = args
            .get("show")
            .and_then(|x| x.as_f64())
            .map(|x| x as usize)
            .unwrap_or(SHOW_WIDTH);
        if show > 0 && first.to_string_lossy().to_lowercase().ends_with(".png") {
            match std::fs::read(&first) {
                Ok(data) if data.len() <= IMAGE_BYTES => content.push(image_content(&data)),
                Ok(_) => msg.push_str("\nthe PNG is too large to show; open the file instead"),
                Err(_) => {}
            }
        }
    }
    if msg.is_empty() && !failed {
        msg = format!("(no output, exit code {})", out.code);
    }
    Ok((msg, failed, content))
}

fn mcp_inspect(shared: &Shared, args: &J) -> Result<(String, bool), ToolError> {
    let p = args
        .str_of("path")
        .ok_or_else(|| ToolError("missing argument: path".into()))?
        .to_string();
    let cwd = work_dir_of(shared, args)?;
    let full = resolve_in_work(&cwd, &p).map_err(ToolError)?;
    if !full.is_file() {
        return Err(ToolError(format!("{}: no such file", p)));
    }
    let argv = vec!["inspect".to_string(), full.to_string_lossy().into_owned()];
    let out = run_bob(shared, &argv, None, &cwd, 120_000, false).map_err(ToolError)?;
    let text = String::from_utf8_lossy(&out.stdout).trim().to_string();
    let err = out.stderr.trim().to_string();
    let failed = match parse_json(&text) {
        Ok(rep) => out.code != 0 || rep.get("ok").and_then(|x| x.as_bool()) == Some(false),
        Err(_) => out.code != 0,
    };
    let msg = [err, text]
        .into_iter()
        .filter(|x| !x.is_empty())
        .collect::<Vec<_>>()
        .join("\n");
    let msg = if msg.is_empty() {
        format!("(no output, exit code {})", out.code)
    } else {
        msg
    };
    Ok((msg, failed))
}

fn handle_tool(shared: &Shared, name: &str, args: &J) -> J {
    let _guard = shared.mcp_lock.lock().unwrap();
    let result: Result<(Vec<J>, bool), ToolError> = match name {
        "spec" => mcp_spec(shared, args).map(|(t, f)| (vec![text_content(&t)], f)),
        "eval" => mcp_eval(shared, args).map(|(t, f)| (vec![text_content(&t)], f)),
        "render" => mcp_render(shared, args).map(|(t, f, mut extra)| {
            extra.insert(0, text_content(&t));
            (extra, f)
        }),
        "inspect" => mcp_inspect(shared, args).map(|(t, f)| (vec![text_content(&t)], f)),
        _ => Err(ToolError(format!("Unknown tool: {}", name))),
    };
    match result {
        Ok((content, failed)) => {
            let mut res = J::obj();
            res.set("content", J::A(content));
            res.set("isError", J::Bool(failed));
            res
        }
        Err(ToolError(e)) => {
            let mut res = J::obj();
            res.set("content", J::A(vec![text_content(&e)]));
            res.set("isError", J::Bool(true));
            res
        }
    }
}

fn rpc_result(id: J, mut res: J) -> J {
    res.set("resultType", s("complete"));
    let mut meta = J::obj();
    let mut si = J::obj();
    si.set("name", s("bob"));
    si.set("version", s(SERVER_VERSION));
    meta.set("io.modelcontextprotocol/serverInfo", si);
    res.set("_meta", meta);
    let mut m = J::obj();
    m.set("jsonrpc", s("2.0"));
    m.set("id", id);
    m.set("result", res);
    m
}

fn rpc_error(id: J, code: i64, message: &str) -> J {
    let mut e = J::obj();
    e.set("code", J::Num(code as f64));
    e.set("message", s(message));
    let mut m = J::obj();
    m.set("jsonrpc", s("2.0"));
    m.set("id", id);
    m.set("error", e);
    m
}

fn supported_versions() -> J {
    J::A(MODERN.iter().chain(LEGACY.iter()).map(|x| s(x)).collect())
}

fn capabilities() -> J {
    let mut caps = J::obj();
    let mut tools = J::obj();
    tools.set("listChanged", J::Bool(false));
    caps.set("tools", tools);
    caps
}

fn handle_mcp_message(shared: &Shared, msg: &J) -> Option<J> {
    if !matches!(msg, J::O(_)) || msg.str_of("jsonrpc") != Some("2.0") {
        let id = msg.get("id").cloned().unwrap_or(J::Null);
        return Some(rpc_error(id, -32600, "Invalid Request"));
    }
    let id = msg.get("id").cloned();
    let method = match msg.str_of("method") {
        Some(m) => m.to_string(),
        None => return None, // a response to nothing we sent; ignore
    };
    let id = id?; // notification: no reply
    let params = msg.get("params").cloned().unwrap_or_else(J::obj);
    if !matches!(params, J::O(_)) {
        return Some(rpc_error(id, -32602, "params must be an object"));
    }
    if let Some(meta) = params.get("_meta") {
        if let Some(v) = meta.str_of("io.modelcontextprotocol/protocolVersion") {
            if !MODERN.contains(&v) && !LEGACY.contains(&v) {
                let mut data = J::obj();
                data.set("supported", supported_versions());
                data.set("requested", s(v));
                let mut e = J::obj();
                e.set("code", J::Num(-32022.0));
                e.set("message", s("Unsupported protocol version"));
                e.set("data", data);
                let mut m = J::obj();
                m.set("jsonrpc", s("2.0"));
                m.set("id", id);
                m.set("error", e);
                return Some(m);
            }
        }
    }
    match method.as_str() {
        "initialize" => {
            let asked = params.str_of("protocolVersion").unwrap_or("");
            let version = if LEGACY.contains(&asked) {
                asked.to_string()
            } else {
                LEGACY[0].to_string()
            };
            let mut res = J::obj();
            res.set("protocolVersion", s(&version));
            res.set("capabilities", capabilities());
            let mut si = J::obj();
            si.set("name", s("bob"));
            si.set("title", s("Bob"));
            si.set("version", s(SERVER_VERSION));
            res.set("serverInfo", si);
            res.set("instructions", s(INSTRUCTIONS));
            Some(rpc_result(id, res))
        }
        "server/discover" => {
            let mut res = J::obj();
            res.set("supportedVersions", supported_versions());
            res.set("capabilities", capabilities());
            res.set("instructions", s(INSTRUCTIONS));
            res.set("ttlMs", J::Num(3600000.0));
            res.set("cacheScope", s("public"));
            Some(rpc_result(id, res))
        }
        "ping" => Some(rpc_result(id, J::obj())),
        "tools/list" => {
            let mut res = J::obj();
            res.set("tools", tools_schema());
            res.set("ttlMs", J::Num(3600000.0));
            res.set("cacheScope", s("public"));
            Some(rpc_result(id, res))
        }
        "tools/call" => {
            let name = params.str_of("name").unwrap_or("").to_string();
            if !matches!(name.as_str(), "spec" | "eval" | "render" | "inspect") {
                return Some(rpc_error(id, -32602, &format!("Unknown tool: {}", name)));
            }
            let args = params.get("arguments").cloned().unwrap_or_else(J::obj);
            if !matches!(args, J::O(_)) {
                return Some(rpc_error(id, -32602, "arguments must be an object"));
            }
            let res = handle_tool(shared, &name, &args);
            Some(rpc_result(id, res))
        }
        "resources/list" | "prompts/list" => {
            let key = method.split('/').next().unwrap_or("resources");
            let mut res = J::obj();
            res.set(key, J::A(Vec::new()));
            res.set("ttlMs", J::Num(3600000.0));
            res.set("cacheScope", s("public"));
            Some(rpc_result(id, res))
        }
        _ => Some(rpc_error(id, -32601, &format!("Method not found: {}", method))),
    }
}

// ---------------------------------------------------------------------------
// Auth & routing

fn constant_eq(a: &str, b: &str) -> bool {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    let mut diff = (a.len() as u64) ^ (b.len() as u64);
    for i in 0..a.len().max(b.len()) {
        let x = *a.get(i).unwrap_or(&0) as u64;
        let y = *b.get(i).unwrap_or(&0) as u64;
        diff |= x ^ y;
    }
    diff == 0
}

fn is_loopback_host(host: &str) -> bool {
    let h = host.to_ascii_lowercase();
    if h == "127.0.0.1" || h == "localhost" {
        return true;
    }
    if let Some((name, port)) = h.rsplit_once(':') {
        return (name == "127.0.0.1" || name == "localhost")
            && !port.is_empty()
            && port.chars().all(|c| c.is_ascii_digit());
    }
    false
}

fn check_auth(shared: &Shared, req: &Req) -> Option<u16> {
    if !is_loopback_host(&req.host) {
        return Some(421);
    }
    let query_key = req
        .query
        .iter()
        .find(|(k, _)| k == "k")
        .map(|(_, v)| v.as_str());
    let bearer_key = req
        .authorization
        .as_deref()
        .and_then(|a| a.strip_prefix("Bearer ").or_else(|| a.strip_prefix("bearer ")));
    let is_mcp = req.path == "/mcp";
    let key_ok = {
        let session = shared.key.lock().unwrap();
        let token = shared.mcp_token.lock().unwrap();
        let rotated = shared.mcp_rotated.load(Ordering::Relaxed);
        let matches = |cand: &str| -> bool {
            if is_mcp && rotated {
                constant_eq(cand, &token)
            } else if is_mcp {
                constant_eq(cand, &session) || constant_eq(cand, &token)
            } else {
                constant_eq(cand, &session)
            }
        };
        query_key.map_or(false, |k| matches(k)) || bearer_key.map_or(false, |k| matches(k))
    };
    if !key_ok {
        return Some(403);
    }
    // Block cross-origin browser requests (DNS rebinding / CSRF) while still allowing
    // non-browser MCP clients (which omit Origin) to POST /mcp with the secret key.
    let ok_origins = [
        format!("http://127.0.0.1:{}", shared.port),
        format!("http://localhost:{}", shared.port),
    ];
    if let Some(origin) = &req.origin {
        if !ok_origins.iter().any(|o| o.eq_ignore_ascii_case(origin)) {
            return Some(403);
        }
    }
    let opening = req.path == "/" && req.method != "POST";
    if let Some(site) = &req.fetch_site {
        if !matches!(site.as_str(), "same-origin" | "none") && !opening {
            return Some(403);
        }
    }
    None
}

fn serve_connection(shared: Arc<Shared>, mut stream: TcpStream) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(120)));
    let _ = stream.set_nodelay(true);
    loop {
        let req = match read_request(&mut stream) {
            Ok(Some(r)) => r,
            _ => return,
        };
        if let Some(code) = check_auth(&shared, &req) {
            let msg = match code {
                421 => "Open the exact link that Bob printed.\n",
                _ => "This link needs its key: open the full link that Bob printed.\n",
            };
            let _ = write_response(&mut stream, code, "text/plain; charset=utf-8", msg.as_bytes(), &[], false, false);
            return;
        }
        let keep = req.keep_alive;
        let result = route(&shared, &req, &mut stream);
        if result.is_err() || !keep {
            return;
        }
    }
}

fn route(shared: &Arc<Shared>, req: &Req, stream: &mut TcpStream) -> std::io::Result<()> {
    let head_only = req.method == "HEAD";
    match (req.method.as_str(), req.path.as_str()) {
        ("GET", "/") | ("HEAD", "/") | ("GET", "/index") => {
            let csp = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; frame-src 'self'; base-uri 'none'; form-action 'none'";
            write_response(
                stream,
                200,
                "text/html; charset=utf-8",
                INDEX_HTML.as_bytes(),
                &[("Content-Security-Policy", csp)],
                req.keep_alive,
                head_only,
            )
        }
        ("GET", "/view") | ("HEAD", "/view") => {
            // bob-live.html embeds its own inline <script> and <style>.
            let csp = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'; frame-ancestors 'self'";
            write_response(
                stream,
                200,
                "text/html; charset=utf-8",
                VIEW_HTML.as_bytes(),
                &[("Content-Security-Policy", csp)],
                req.keep_alive,
                head_only,
            )
        }
        ("GET", "/state") | ("HEAD", "/state") => {
            let body = {
                let st = shared.st.lock().unwrap();
                shared.state_json(&st).to_json()
            };
            write_response(stream, 200, "application/json", body.as_bytes(), &[], req.keep_alive, head_only)
        }
        ("GET", "/settings") | ("HEAD", "/settings") => {
            let body = shared.settings_payload().to_json();
            write_response(stream, 200, "application/json", body.as_bytes(), &[], req.keep_alive, head_only)
        }
        ("POST", "/settings") => {
            let body = String::from_utf8_lossy(&req.body).into_owned();
            match parse_json(&body) {
                Ok(patch) => {
                    let merged = {
                        let mut cur = shared.settings.lock().unwrap();
                        let merged = merge_settings(&cur, &patch);
                        *cur = merged.clone();
                        save_settings(&shared.settings_path, &merged);
                        merged
                    };
                    let enabled = merged.get("mcpEnabled").and_then(|v| v.as_bool()).unwrap_or(true);
                    shared.mcp_enabled.store(enabled, Ordering::Relaxed);
                    shared.put(|_| {});
                    let body = shared.settings_payload().to_json();
                    write_response(stream, 200, "application/json", body.as_bytes(), &[], req.keep_alive, false)
                }
                Err(e) => write_response(
                    stream,
                    400,
                    "text/plain; charset=utf-8",
                    format!("{}\n", e).as_bytes(),
                    &[],
                    req.keep_alive,
                    false,
                ),
            }
        }
        ("POST", "/mcp/regenerate") => {
            let token = random_key();
            {
                let mut t = shared.mcp_token.lock().unwrap();
                *t = token;
            }
            shared.mcp_rotated.store(true, Ordering::Relaxed);
            let mut o = J::obj();
            o.set("mcp", shared.mcp_info());
            let body = o.to_json();
            write_response(stream, 200, "application/json", body.as_bytes(), &[], req.keep_alive, false)
        }
        ("GET", "/model.glb") | ("HEAD", "/model.glb") => {
            let qnum = |name: &str| -> Result<Option<f64>, String> {
                match req.query.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str()) {
                    Some(v) => match v.parse::<f64>() {
                        Ok(n) if n.is_finite() => Ok(Some(n)),
                        _ => Err(format!("{} must be a finite number", name)),
                    },
                    None => Ok(None),
                }
            };
            let mut extra_q = Vec::new();
            if let Some((_, v)) = req.query.iter().find(|(k, _)| k == "time") {
                extra_q.push(("time", v.clone()));
            }
            if let Some((_, v)) = req.query.iter().find(|(k, _)| k == "frame") {
                extra_q.push(("frame", v.clone()));
            }
            if extra_q.is_empty() {
                let model = {
                    let st = shared.st.lock().unwrap();
                    st.model.clone()
                };
                if model.is_empty() {
                    write_response(stream, 404, "text/plain; charset=utf-8", b"Not found.\n", &[], req.keep_alive, head_only)
                } else {
                    write_response(stream, 200, "model/gltf-binary", &model, &[("Cache-Control", "no-store")], req.keep_alive, head_only)
                }
            } else {
                let built = (|| -> Result<Vec<u8>, String> {
                    let mut ask = J::obj();
                    if let Some(t) = qnum("time")? {
                        ask.set("time", J::Num(t));
                    }
                    if let Some(f) = qnum("frame")? {
                        ask.set("frame", J::Num(f));
                    }
                    if let Some(f) = qnum("fps")? {
                        ask.set("fps", J::Num(f));
                    }
                    if let Some(n) = qnum("frames")? {
                        ask.set("frames", J::Num(n));
                    }
                    let script = read_scene(shared)?;
                    if script.trim().is_empty() {
                        return Err("there is no model yet".into());
                    }
                    let tprefix = time_prefix(&ask, &script)?;
                    let src_id = shared.st.lock().unwrap().src_id.clone();
                    let cache_key = format!("{}|{}", src_id, tprefix);
                    if let Some(hit) = shared
                        .pose_cache
                        .lock()
                        .unwrap()
                        .iter()
                        .find(|(k, _)| *k == cache_key)
                        .map(|(_, b)| b.clone())
                    {
                        return Ok(hit);
                    }
                    let _guard = shared.pose_lock.lock().unwrap();
                    if let Some(hit) = shared
                        .pose_cache
                        .lock()
                        .unwrap()
                        .iter()
                        .find(|(k, _)| *k == cache_key)
                        .map(|(_, b)| b.clone())
                    {
                        return Ok(hit);
                    }
                    let tmp = next_out(shared, "glb");
                    let argv = vec![
                        "eval".to_string(),
                        "--json".to_string(),
                        "--scene".to_string(),
                        "--out".to_string(),
                        tmp.to_string_lossy().into_owned(),
                        "-".to_string(),
                    ];
                    let stdin = format!("{}{}", tprefix, script);
                    let result = run_bob(shared, &argv, Some(stdin.as_bytes()), &shared.work, 60_000, false);
                    let out = match result {
                        Ok(o) => o,
                        Err(e) => {
                            let _ = std::fs::remove_file(&tmp);
                            return Err(e);
                        }
                    };
                    let text = String::from_utf8_lossy(&out.stdout).into_owned();
                    if let Some(msg) = export_failure(&out, &text) {
                        let _ = std::fs::remove_file(&tmp);
                        return Err(msg);
                    }
                    let bytes = std::fs::read(&tmp).map_err(|e| format!("cannot read posed model: {}", e))?;
                    let _ = std::fs::remove_file(&tmp);
                    if bytes.is_empty() {
                        return Err("bob wrote an empty posed model".into());
                    }
                    let mut cache = shared.pose_cache.lock().unwrap();
                    cache.retain(|(k, _)| *k != cache_key);
                    cache.insert(0, (cache_key, bytes.clone()));
                    cache.truncate(16);
                    Ok(bytes)
                })();
                match built {
                    Ok(bytes) => write_response(
                        stream,
                        200,
                        "model/gltf-binary",
                        &bytes,
                        &[("Cache-Control", "no-store")],
                        req.keep_alive,
                        head_only,
                    ),
                    Err(e) => write_response(
                        stream,
                        400,
                        "text/plain; charset=utf-8",
                        format!("{}\n", e).as_bytes(),
                        &[],
                        req.keep_alive,
                        head_only,
                    ),
                }
            }
        }
        ("GET", "/render.png") => {
            let picture = {
                let st = shared.st.lock().unwrap();
                st.picture.clone()
            };
            if picture.is_empty() {
                write_response(stream, 404, "text/plain; charset=utf-8", b"Not found.\n", &[], req.keep_alive, head_only)
            } else {
                write_response(stream, 200, "image/png", &picture, &[], req.keep_alive, head_only)
            }
        }
        ("GET", "/events") => sse(shared, stream),
        ("GET", "/script") => {
            let script = read_scene(shared).unwrap_or_default();
            write_response(stream, 200, "text/plain; charset=utf-8", script.as_bytes(), &[], req.keep_alive, head_only)
        }
        ("POST", "/script") => {
            let body = String::from_utf8_lossy(&req.body).into_owned();
            match parse_json(&body).and_then(|p| {
                p.str_of("script")
                    .map(|x| x.to_string())
                    .ok_or_else(|| "missing script".to_string())
            }) {
                Ok(script) => {
                    start_build(shared, script);
                    write_response(stream, 202, "text/plain; charset=utf-8", b"Building.\n", &[], req.keep_alive, false)
                }
                Err(e) => write_response(
                    stream,
                    400,
                    "text/plain; charset=utf-8",
                    format!("{}\n", e).as_bytes(),
                    &[],
                    req.keep_alive,
                    false,
                ),
            }
        }
        ("POST", "/render") => {
            let body = String::from_utf8_lossy(&req.body).into_owned();
            match parse_json(&body) {
                Ok(parsed) => match start_render(shared, &parsed) {
                    Ok(()) => write_response(
                        stream,
                        202,
                        "text/plain; charset=utf-8",
                        b"Rendering.\n",
                        &[],
                        req.keep_alive,
                        false,
                    ),
                    Err(e) => write_response(
                        stream,
                        400,
                        "text/plain; charset=utf-8",
                        format!("{}\n", e).as_bytes(),
                        &[],
                        req.keep_alive,
                        false,
                    ),
                },
                Err(e) => write_response(
                    stream,
                    400,
                    "text/plain; charset=utf-8",
                    format!("{}\n", e).as_bytes(),
                    &[],
                    req.keep_alive,
                    false,
                ),
            }
        }
        ("POST", "/export/cancel") => {
            shared.export_cancel.store(true, Ordering::Relaxed);
            let busy = shared.st.lock().unwrap().export.str_of("status") == Some("busy");
            let body = format!("{{\"ok\":true,\"cancelling\":{}}}", if busy { "true" } else { "false" });
            write_response(
                stream,
                200,
                "application/json",
                body.as_bytes(),
                &[],
                req.keep_alive,
                false,
            )
        }
        ("POST", "/export") => {
            let body = String::from_utf8_lossy(&req.body).into_owned();
            let result = parse_json(&body).and_then(|p| export_media(shared, &p));
            match result {
                Ok(data) => {
                    let disp = format!("attachment; filename=\"{}\"", data.filename);
                    let warn_json = J::A(data.warnings.iter().map(|w| J::S(w.clone())).collect()).to_json();
                    let warn_hdr = url_encode_component(&warn_json);
                    let extra = [
                        ("Content-Disposition", disp.as_str()),
                        ("X-Bob-Filename", data.filename),
                        ("X-Bob-Warnings", warn_hdr.as_str()),
                        ("Access-Control-Expose-Headers", "X-Bob-Filename, X-Bob-Warnings"),
                    ];
                    write_response(
                        stream,
                        200,
                        data.ctype,
                        &data.bytes,
                        &extra,
                        req.keep_alive,
                        false,
                    )
                }
                Err(e) => write_response(
                    stream,
                    400,
                    "text/plain; charset=utf-8",
                    format!("{}\n", e).as_bytes(),
                    &[],
                    req.keep_alive,
                    false,
                ),
            }
        }
        ("POST", "/mcp") => {
            if !shared.mcp_enabled.load(Ordering::Relaxed) {
                return write_response(
                    stream,
                    503,
                    "text/plain; charset=utf-8",
                    b"MCP server is off. Turn it on in Settings.\n",
                    &[],
                    req.keep_alive,
                    false,
                );
            }
            let body = String::from_utf8_lossy(&req.body).into_owned();
            let reply = match parse_json(&body) {
                Ok(msg) => match &msg {
                    J::A(items) => {
                        let mut replies: Vec<J> = Vec::new();
                        if items.is_empty() {
                            replies.push(rpc_error(J::Null, -32600, "Invalid Request"));
                        }
                        for m in items {
                            if let Some(r) = handle_mcp_message(shared, m) {
                                replies.push(r);
                            }
                        }
                        if replies.is_empty() {
                            None
                        } else {
                            Some(J::A(replies))
                        }
                    }
                    single => handle_mcp_message(shared, single),
                },
                Err(_) => Some(rpc_error(J::Null, -32700, "Parse error")),
            };
            match reply {
                Some(r) => {
                    let body = r.to_json();
                    write_response(stream, 200, "application/json", body.as_bytes(), &[], req.keep_alive, false)
                }
                None => write_response(stream, 202, "application/json", b"", &[], req.keep_alive, false),
            }
        }
        ("GET", "/mcp") | ("DELETE", "/mcp") => write_response(
            stream,
            405,
            "text/plain; charset=utf-8",
            b"MCP over Streamable HTTP: POST JSON-RPC 2.0 here.\n",
            &[("Allow", "POST")],
            req.keep_alive,
            head_only,
        ),
        _ => write_response(stream, 404, "text/plain; charset=utf-8", b"Not found.\n", &[], req.keep_alive, head_only),
    }
}

fn sse(shared: &Arc<Shared>, stream: &mut TcpStream) -> std::io::Result<()> {
    let head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n";
    stream.write_all(head.as_bytes())?;
    stream.write_all(b"retry: 1000\n\n")?;
    stream.flush()?;
    let mut sent: u64 = u64::MAX;
    loop {
        let payload = {
            let st = shared.st.lock().unwrap();
            let (guard, _) = shared
                .cv
                .wait_timeout_while(st, Duration::from_secs(15), |s| s.v == sent)
                .unwrap();
            if guard.v != sent {
                sent = guard.v;
                format!("data: {}\n\n", shared.state_json(&guard).to_json())
            } else {
                ": still here\n\n".to_string()
            }
        };
        stream.write_all(payload.as_bytes())?;
        stream.flush()?;
    }
}

// ---------------------------------------------------------------------------
// Entry

fn random_key() -> String {
    let mut bytes = [0u8; 12];
    match std::fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut bytes)) {
        Ok(()) => {}
        Err(_) => {
            let t = now_ms();
            let p = std::process::id() as u64;
            let mut h = t.wrapping_mul(0x9E3779B97F4A7C15) ^ p.rotate_left(32);
            for b in &mut bytes {
                h = h
                    .wrapping_mul(6364136223846793005)
                    .wrapping_add(1442695040888963407);
                *b = (h >> 33) as u8;
            }
        }
    }
    bytes.iter().map(|b| format!("{:02x}", b)).collect()
}

fn default_script() -> String {
    // Bob-Pipe uses # comments (Sculta-Pipe compatible). The README's plate
    // example, sized for a phone.
    r#"# Welcome to Bob on Android.
# Edit this script and press Run; switch to 3D View to orbit and path trace.
plate = box(4.0, 2.0, 0.4)
  | bevel(vertical, 0.3, segs=6)
  | cut(cyl(0.5, 0.6, segs=64))
  | cut(cyl(0.25, 0.6, segs=48), at=[(1.4,0.5,0),(-1.4,0.5,0),(1.4,-0.5,0),(-1.4,-0.5,0)])
  | mat("steel", metallic=1, roughness=0.3)
light("area", at=(-3,-4,5), look=(0,0,0), power=900, size=3)
camera((4.2,-5.0,3.4), (0,0,0), fov=34)
render(size=(720,480), spp=32)
"#
    .to_string()
}

pub fn run(args: &[String]) {
    let mut port: u16 = 0;
    let mut dir: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--port" if i + 1 < args.len() => {
                port = args[i + 1].parse().unwrap_or(0);
                i += 1;
            }
            "--dir" if i + 1 < args.len() => {
                dir = Some(PathBuf::from(&args[i + 1]));
                i += 1;
            }
            _ => {}
        }
        i += 1;
    }
    let work = dir.unwrap_or_else(|| {
        if let Ok(w) = std::env::var("BOB_WORK_DIR") {
            if !w.is_empty() {
                return PathBuf::from(w);
            }
        }
        let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
        PathBuf::from(home).join("workspace")
    });
    if let Err(e) = std::fs::create_dir_all(&work) {
        eprintln!("serve: cannot create {}: {}", work.display(), e);
        std::process::exit(1);
    }

    let listener = match TcpListener::bind(("127.0.0.1", port)) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("serve: cannot bind 127.0.0.1:{}: {}", port, e);
            std::process::exit(1);
        }
    };
    let port = listener.local_addr().map(|a| a.port()).unwrap_or(port);
    let key = random_key();

    // First stdout line: the Android host opens this in a WebView.
    println!("http://127.0.0.1:{}/?k={}", port, key);
    let _ = std::io::stdout().flush();
    eprintln!("serve: Bob {} ({})", SERVER_VERSION, bob_exe().display());
    eprintln!("serve: workspace {}", work.display());
    eprintln!("serve: viewer   http://127.0.0.1:{}/?k={}", port, key);
    eprintln!(
        "serve: mcp      http://127.0.0.1:{}/mcp?k={}  (POST, Streamable HTTP)",
        port, key
    );

    let script_path = work.join("scene.pipe");
    let script = match std::fs::read_to_string(&script_path) {
        Ok(x) if !x.trim().is_empty() => x,
        _ => {
            let x = default_script();
            let _ = std::fs::write(&script_path, x.as_bytes());
            x
        }
    };

    let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
    let settings_path = PathBuf::from(home).join(".bob-android-settings.json");
    let mut settings = default_settings();
    if let Ok(txt) = std::fs::read_to_string(&settings_path) {
        if let Ok(saved) = parse_json(txt.trim()) {
            settings = merge_settings(&default_settings(), &saved);
        }
    }
    let mcp_on = settings.get("mcpEnabled").and_then(|v| v.as_bool()).unwrap_or(false);

    let shared = Arc::new(Shared {
        st: Mutex::new(State {
            v: 0,
            rev: 0,
            status: "building".into(),
            error: None,
            parts: J::obj(),
            warnings: Vec::new(),
            ms: 0,
            hints: J::obj(),
            src_id: hash_id(&script),
            render: J::obj(),
            export: J::obj(),
            model: Vec::new(),
            picture: Vec::new(),
        }),
        cv: Condvar::new(),
        work: work.clone(),
        key: Mutex::new(key.clone()),
        port,
        job: Mutex::new(None),
        out_count: AtomicU64::new(0),
        spec_cache: Mutex::new(HashMap::new()),
        mcp_lock: Mutex::new(()),
        export_lock: Mutex::new(()),
        export_job: Mutex::new(String::new()),
        export_cancel: AtomicBool::new(false),
        mcp_enabled: AtomicBool::new(mcp_on),
        mcp_token: Mutex::new(key),
        mcp_rotated: AtomicBool::new(false),
        settings: Mutex::new(settings),
        settings_path,
        pose_lock: Mutex::new(()),
        pose_cache: Mutex::new(Vec::new()),
    });
    start_build(&shared, script);

    for stream in listener.incoming() {
        match stream {
            Ok(x) => {
                let shared2 = shared.clone();
                std::thread::spawn(move || serve_connection(shared2, x));
            }
            Err(_) => continue,
        }
    }
}
