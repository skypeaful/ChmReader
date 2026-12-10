use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::Mutex;

use encoding_rs::Encoding;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::JNIEnv;
use libchm::{ChmFile, EntrySel};
use once_cell::sync::Lazy;
use serde::Serialize;

#[derive(Serialize, Clone)]
struct TocItem {
    title: String,
    path: String,
    level: u32,
}

#[derive(Serialize)]
struct ChmInfo {
    title: String,
    #[serde(rename = "defaultTopic")]
    default_topic: String,
    #[serde(rename = "entryCount")]
    entry_count: usize,
}

#[derive(Serialize)]
struct SearchHit {
    title: String,
    path: String,
    snippet: String,
}

struct ChmSession {
    chm: ChmFile,
    entries: Vec<String>,
    path_map: HashMap<String, String>,
    lcid: u32,
    title: String,
    default_topic: String,
    toc: Vec<TocItem>,
    path_titles: HashMap<String, String>,
}

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static SESSIONS: Lazy<Mutex<HashMap<i64, ChmSession>>> =
    Lazy::new(|| Mutex::new(HashMap::new()));

fn normalize_path(path: &str) -> String {
    let clean = path.split('#').next().unwrap_or(path);
    let clean = clean.split('?').next().unwrap_or(clean);
    let clean = clean.replace('\\', "/");
    let decoded = percent_decode(&clean);
    if decoded.starts_with('/') {
        decoded
    } else {
        format!("/{}", decoded)
    }
}

fn resolve_entry_path(session: &ChmSession, raw_path: &str) -> String {
    let norm = normalize_path(raw_path);
    if let Some(exact) = session.path_map.get(&norm.to_ascii_lowercase()) {
        return exact.clone();
    }
    norm
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((h << 4) | l);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn detect_charset_label(bytes: &[u8]) -> Option<String> {
    let head_len = bytes.len().min(4096);
    let head = String::from_utf8_lossy(&bytes[..head_len]).to_ascii_lowercase();
    if let Some(idx) = head.find("charset=") {
        let rest = &head[idx + 8..];
        let trimmed = rest.trim_start_matches(|c: char| c == '"' || c == '\'' || c.is_whitespace());
        let label: String = trimmed
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
            .collect();
        if !label.is_empty() {
            return Some(label);
        }
    }
    None
}

fn encoding_from_lcid(lcid: u32) -> &'static Encoding {
    match lcid & 0xFFFF {
        0x042A => encoding_rs::WINDOWS_1258, // Vietnamese
        0x0804 => encoding_rs::GBK,          // Chinese Simplified
        0x0404 => encoding_rs::BIG5,         // Chinese Traditional
        0x0411 => encoding_rs::SHIFT_JIS,    // Japanese
        0x0412 => encoding_rs::EUC_KR,       // Korean
        0x0419 => encoding_rs::WINDOWS_1251, // Russian
        0x041E => encoding_rs::WINDOWS_874,  // Thai
        _ => encoding_rs::WINDOWS_1252,
    }
}

fn decode_bytes_to_utf8_with_lcid(bytes: &[u8], lcid: u32) -> String {
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if bytes.starts_with(&[0xFF, 0xFE]) {
        let (cow, _, _) = encoding_rs::UTF_16LE.decode(&bytes[2..]);
        return cow.into_owned();
    }
    if bytes.starts_with(&[0xFE, 0xFF]) {
        let (cow, _, _) = encoding_rs::UTF_16BE.decode(&bytes[2..]);
        return cow.into_owned();
    }
    if let Ok(s) = std::str::from_utf8(bytes) {
        return s.to_owned();
    }
    if let Some(label) = detect_charset_label(bytes) {
        if let Some(enc) = Encoding::for_label(label.as_bytes()) {
            let (cow, _, _) = enc.decode(bytes);
            return cow.into_owned();
        }
    }
    let enc = encoding_from_lcid(lcid);
    let (cow, _, _) = enc.decode(bytes);
    cow.into_owned()
}

fn decode_html_entities(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let chars: Vec<char> = input.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '&' {
            if let Some(semi) = chars[i..].iter().position(|&c| c == ';') {
                if semi > 1 && semi <= 10 {
                    let entity: String = chars[i + 1..i + semi].iter().collect();
                    let decoded = match entity.as_str() {
                        "amp" => Some("&".to_string()),
                        "lt" => Some("<".to_string()),
                        "gt" => Some(">".to_string()),
                        "quot" => Some("\"".to_string()),
                        "apos" | "#39" => Some("'".to_string()),
                        "nbsp" => Some(" ".to_string()),
                        s if s.starts_with("#x") || s.starts_with("#X") => {
                            u32::from_str_radix(&s[2..], 16)
                                .ok()
                                .and_then(char::from_u32)
                                .map(|c| c.to_string())
                        }
                        s if s.starts_with('#') => s[1..]
                            .parse::<u32>()
                            .ok()
                            .and_then(char::from_u32)
                            .map(|c| c.to_string()),
                        _ => None,
                    };
                    if let Some(rep) = decoded {
                        out.push_str(&rep);
                        i += semi + 1;
                        continue;
                    }
                }
            }
        }
        out.push(chars[i]);
        i += 1;
    }
    out
}

fn parse_system_metadata(
    chm: &mut ChmFile,
) -> (Option<String>, Option<String>, Option<String>, u32) {
    let mut title = None;
    let mut default_topic = None;
    let mut contents_file = None;
    let mut lcid: u32 = 0x042A; // Default Windows-1258 (Vietnamese) if LCID missing

    if let Ok(data) = chm.read_path("/#SYSTEM") {
        if data.len() >= 4 {
            // Pass 1: Read LCID (code 4) first
            let mut pos = 4;
            while pos + 4 <= data.len() {
                let code = u16::from_le_bytes([data[pos], data[pos + 1]]);
                let len = u16::from_le_bytes([data[pos + 2], data[pos + 3]]) as usize;
                pos += 4;
                if pos + len > data.len() {
                    break;
                }
                if code == 4 && len >= 4 {
                    lcid = u32::from_le_bytes([
                        data[pos],
                        data[pos + 1],
                        data[pos + 2],
                        data[pos + 3],
                    ]);
                }
                pos += len;
            }

            // Pass 2: Decode metadata strings with detected LCID
            pos = 4;
            while pos + 4 <= data.len() {
                let code = u16::from_le_bytes([data[pos], data[pos + 1]]);
                let len = u16::from_le_bytes([data[pos + 2], data[pos + 3]]) as usize;
                pos += 4;
                if pos + len > data.len() {
                    break;
                }
                let raw = &data[pos..pos + len];
                let trimmed: Vec<u8> = raw.iter().take_while(|&&b| b != 0).copied().collect();
                let text = decode_bytes_to_utf8_with_lcid(&trimmed, lcid)
                    .trim()
                    .to_string();
                if !text.is_empty() {
                    match code {
                        0 => contents_file = Some(normalize_path(&text)),
                        2 => default_topic = Some(normalize_path(&text)),
                        3 => title = Some(text),
                        _ => {}
                    }
                }
                pos += len;
            }
        }
    }
    (title, default_topic, contents_file, lcid)
}

fn extract_attr(tag: &str, attr_name: &str) -> Option<String> {
    let lower = tag.to_ascii_lowercase();
    let needle = format!("{}=", attr_name.to_ascii_lowercase());
    let mut search_from = 0;
    while let Some(rel) = lower[search_from..].find(&needle) {
        let pos = search_from + rel;
        let prev_ok = pos == 0
            || lower.as_bytes()[pos - 1].is_ascii_whitespace()
            || lower.as_bytes()[pos - 1] == b'<';
        if prev_ok {
            let val_start = pos + needle.len();
            let rest = tag[val_start..].trim_start();
            if let Some(first) = rest.chars().next() {
                if first == '"' || first == '\'' {
                    let inner = &rest[first.len_utf8()..];
                    if let Some(end) = inner.find(first) {
                        return Some(decode_html_entities(&inner[..end]).trim().to_string());
                    }
                } else {
                    let val: String = rest
                        .chars()
                        .take_while(|c| !c.is_whitespace() && *c != '>')
                        .collect();
                    return Some(decode_html_entities(&val).trim().to_string());
                }
            }
        }
        search_from = pos + needle.len();
    }
    None
}

fn parse_hhc(hhc_text: &str) -> Vec<TocItem> {
    let mut items = Vec::new();
    let mut level: u32 = 0;
    let mut in_object = false;
    let mut cur_name = String::new();
    let mut cur_local = String::new();

    let mut pos = 0;
    let bytes = hhc_text.as_bytes();
    while pos < bytes.len() {
        if let Some(lt) = hhc_text[pos..].find('<') {
            let start = pos + lt;
            if let Some(gt) = hhc_text[start..].find('>') {
                let end = start + gt + 1;
                let tag = &hhc_text[start..end];
                let lower = tag.to_ascii_lowercase();

                if lower.starts_with("<ul") {
                    level = level.saturating_add(1);
                } else if lower.starts_with("</ul") {
                    level = level.saturating_sub(1);
                } else if lower.starts_with("<object") {
                    in_object = true;
                    cur_name.clear();
                    cur_local.clear();
                } else if lower.starts_with("</object") {
                    if in_object && !cur_name.is_empty() {
                        let norm_path = if cur_local.is_empty() {
                            String::new()
                        } else {
                            normalize_path(&cur_local)
                        };
                        items.push(TocItem {
                            title: cur_name.clone(),
                            path: norm_path,
                            level: level.saturating_sub(1),
                        });
                    }
                    in_object = false;
                } else if in_object && lower.starts_with("<param") {
                    if let (Some(name), Some(val)) =
                        (extract_attr(tag, "name"), extract_attr(tag, "value"))
                    {
                        match name.to_ascii_lowercase().as_str() {
                            "name" => cur_name = val,
                            "local" => cur_local = val,
                            _ => {}
                        }
                    }
                }
                pos = end;
            } else {
                break;
            }
        } else {
            break;
        }
    }
    items
}

fn is_html_path(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    lower.ends_with(".htm") || lower.ends_with(".html") || lower.ends_with(".xhtml")
}

// CHM authors frequently package whole chapters as MHTML rather than HTML.
// These entries are navigable documents and must be eligible as the home page.
fn is_document_path(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    is_html_path(&lower) || lower.ends_with(".mht") || lower.ends_with(".mhtml")
}

fn is_mhtml_path(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    lower.ends_with(".mht") || lower.ends_with(".mhtml")
}

fn find_bytes(haystack: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    if needle.is_empty() || from > haystack.len() || needle.len() > haystack.len().saturating_sub(from) {
        return None;
    }
    haystack[from..]
        .windows(needle.len())
        .position(|window| window == needle)
        .map(|offset| from + offset)
}

fn find_mime_header_separator(bytes: &[u8], from: usize) -> Option<(usize, usize)> {
    let crlf = find_bytes(bytes, b"\r\n\r\n", from).map(|at| (at, at + 4));
    let lf = find_bytes(bytes, b"\n\n", from).map(|at| (at, at + 2));
    match (crlf, lf) {
        (Some(a), Some(b)) => Some(if a.0 <= b.0 { a } else { b }),
        (Some(a), None) => Some(a),
        (None, Some(b)) => Some(b),
        (None, None) => None,
    }
}

fn parse_mime_headers(bytes: &[u8]) -> HashMap<String, String> {
    let raw = String::from_utf8_lossy(bytes).replace("\r\n", "\n");
    let mut headers = HashMap::new();
    let mut current_name = String::new();
    for line in raw.lines() {
        if line.starts_with(' ') || line.starts_with('\t') {
            if !current_name.is_empty() {
                let value = headers.entry(current_name.clone()).or_insert_with(String::new);
                value.push(' ');
                value.push_str(line.trim());
            }
            continue;
        }
        if let Some((name, value)) = line.split_once(':') {
            current_name = name.trim().to_ascii_lowercase();
            headers.insert(current_name.clone(), value.trim().to_string());
        }
    }
    headers
}

fn mime_parameter(value: &str, wanted: &str) -> Option<String> {
    for item in value.split(';').skip(1) {
        if let Some((name, parameter)) = item.split_once('=') {
            if name.trim().eq_ignore_ascii_case(wanted) {
                return Some(parameter.trim().trim_matches('"').trim_matches('\'').to_string());
            }
        }
    }
    None
}

fn decode_base64_mime(bytes: &[u8]) -> Vec<u8> {
    let mut output = Vec::with_capacity(bytes.len() * 3 / 4);
    let mut accumulator: u32 = 0;
    let mut bits: u32 = 0;
    for &byte in bytes {
        let value = match byte {
            b'A'..=b'Z' => (byte - b'A') as u32,
            b'a'..=b'z' => (byte - b'a' + 26) as u32,
            b'0'..=b'9' => (byte - b'0' + 52) as u32,
            b'+' => 62,
            b'/' => 63,
            b'=' => break,
            b' ' | b'\t' | b'\r' | b'\n' => continue,
            _ => continue,
        };
        accumulator = (accumulator << 6) | value;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            output.push(((accumulator >> bits) & 0xff) as u8);
        }
    }
    output
}

fn decode_quoted_printable_mime(bytes: &[u8]) -> Vec<u8> {
    fn hex(byte: u8) -> Option<u8> {
        match byte {
            b'0'..=b'9' => Some(byte - b'0'),
            b'a'..=b'f' => Some(byte - b'a' + 10),
            b'A'..=b'F' => Some(byte - b'A' + 10),
            _ => None,
        }
    }
    let mut output = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'=' {
            if index + 2 < bytes.len() && bytes[index + 1] == b'\r' && bytes[index + 2] == b'\n' {
                index += 3;
                continue;
            }
            if index + 1 < bytes.len() && bytes[index + 1] == b'\n' {
                index += 2;
                continue;
            }
            if index + 2 < bytes.len() {
                if let (Some(high), Some(low)) = (hex(bytes[index + 1]), hex(bytes[index + 2])) {
                    output.push((high << 4) | low);
                    index += 3;
                    continue;
                }
            }
        }
        output.push(bytes[index]);
        index += 1;
    }
    output
}

fn decode_mime_body(bytes: &[u8], transfer_encoding: Option<&str>) -> Vec<u8> {
    match transfer_encoding.unwrap_or("").trim().to_ascii_lowercase().as_str() {
        "base64" => decode_base64_mime(bytes),
        "quoted-printable" => decode_quoted_printable_mime(bytes),
        _ => bytes.to_vec(),
    }
}

fn decode_mime_text(bytes: &[u8], charset: Option<&str>, lcid: u32) -> String {
    if bytes.starts_with(&[0xef, 0xbb, 0xbf])
        || bytes.starts_with(&[0xff, 0xfe])
        || bytes.starts_with(&[0xfe, 0xff])
    {
        return decode_bytes_to_utf8_with_lcid(bytes, lcid);
    }
    if let Some(label) = charset {
        if let Some(encoding) = Encoding::for_label(label.trim().as_bytes()) {
            let (text, _, _) = encoding.decode(bytes);
            return text.into_owned();
        }
    }
    decode_bytes_to_utf8_with_lcid(bytes, lcid)
}

/// Extract the root HTML entity from a MHTML document for full-text search.
/// The Android renderer has a richer MIME converter; this native helper only
/// needs the decoded HTML part and deliberately ignores binary attachments.
fn extract_mhtml_html(bytes: &[u8], lcid: u32) -> Option<String> {
    let (top_header_end, top_body_start) = find_mime_header_separator(bytes, 0)?;
    let top_headers = parse_mime_headers(&bytes[..top_header_end]);
    let top_type = top_headers.get("content-type").cloned().unwrap_or_default();
    let boundary = mime_parameter(&top_type, "boundary");
    if boundary.as_deref().unwrap_or("").is_empty() {
        let body = decode_mime_body(
            &bytes[top_body_start..],
            top_headers.get("content-transfer-encoding").map(String::as_str),
        );
        return Some(decode_mime_text(
            &body,
            mime_parameter(&top_type, "charset").as_deref(),
            lcid,
        ));
    }

    let marker = format!("--{}", boundary.unwrap()).into_bytes();
    let start_content_id = mime_parameter(&top_type, "start")
        .map(|value| value.trim().trim_matches('<').trim_matches('>').to_ascii_lowercase());
    let mut position = top_body_start;
    let mut first_html: Option<String> = None;

    while let Some(marker_at) = find_bytes(bytes, &marker, position) {
        let mut header_start = marker_at + marker.len();
        if bytes
            .get(header_start..header_start.saturating_add(2))
            .map(|value| value == b"--")
            .unwrap_or(false)
        {
            break;
        }
        if bytes
            .get(header_start..header_start.saturating_add(2))
            .map(|value| value == b"\r\n")
            .unwrap_or(false)
        {
            header_start += 2;
        } else if bytes.get(header_start) == Some(&b'\n') {
            header_start += 1;
        }
        let Some((header_end, body_start)) = find_mime_header_separator(bytes, header_start) else {
            break;
        };
        let headers = parse_mime_headers(&bytes[header_start..header_end]);
        let content_type = headers.get("content-type").cloned().unwrap_or_default();
        let type_lower = content_type.to_ascii_lowercase();
        let is_html = type_lower.starts_with("text/html") || type_lower.starts_with("application/xhtml+xml");
        let next_boundary = find_bytes(bytes, &marker, body_start).unwrap_or(bytes.len());
        let mut body_end = next_boundary;
        if body_end >= 2 && &bytes[body_end - 2..body_end] == b"\r\n" {
            body_end -= 2;
        } else if body_end >= 1 && bytes[body_end - 1] == b'\n' {
            body_end -= 1;
        }

        if is_html {
            let decoded = decode_mime_body(
                &bytes[body_start..body_end],
                headers.get("content-transfer-encoding").map(String::as_str),
            );
            let html = decode_mime_text(
                &decoded,
                mime_parameter(&content_type, "charset").as_deref(),
                lcid,
            );
            let content_id = headers
                .get("content-id")
                .map(|value| value.trim().trim_matches('<').trim_matches('>').to_ascii_lowercase());
            if start_content_id.as_ref().is_some_and(|start| content_id.as_ref() == Some(start)) {
                return Some(html);
            }
            if first_html.is_none() {
                first_html = Some(html);
            }
        }
        if next_boundary >= bytes.len() {
            break;
        }
        position = next_boundary;
    }
    first_html
}

fn extract_html_title(html: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let start = lower.find("<title")?;
    let after_open = lower[start..].find('>')? + start + 1;
    let end = lower[after_open..].find("</title>")? + after_open;
    let title = decode_html_entities(html[after_open..end].trim());
    let collapsed: String = title.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        None
    } else {
        Some(collapsed)
    }
}

fn strip_html_to_text(html: &str) -> String {
    let mut out = String::with_capacity(html.len() / 2);
    let mut in_tag = false;
    let mut in_script_or_style = false;
    let mut tag_buf = String::new();

    for ch in html.chars() {
        if in_tag {
            if ch == '>' {
                in_tag = false;
                let lower = tag_buf.trim().to_ascii_lowercase();
                if lower.starts_with("script") || lower.starts_with("style") {
                    in_script_or_style = true;
                } else if lower.starts_with("/script") || lower.starts_with("/style") {
                    in_script_or_style = false;
                }
                tag_buf.clear();
                out.push(' ');
            } else if tag_buf.len() < 32 {
                tag_buf.push(ch);
            }
        } else if ch == '<' {
            in_tag = true;
            tag_buf.clear();
        } else if !in_script_or_style {
            out.push(ch);
        }
    }
    decode_html_entities(&out)
}

fn is_word_char(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

fn find_match_byte_pos(haystack: &str, needle: &str, whole_word: bool) -> Option<usize> {
    if needle.is_empty() {
        return None;
    }
    let mut offset = 0;
    while let Some(rel) = haystack[offset..].find(needle) {
        let pos = offset + rel;
        if !whole_word {
            return Some(pos);
        }
        let before_ok = haystack[..pos]
            .chars()
            .next_back()
            .map(|c| !is_word_char(c))
            .unwrap_or(true);
        let after_pos = pos + needle.len();
        let after_ok = haystack[after_pos..]
            .chars()
            .next()
            .map(|c| !is_word_char(c))
            .unwrap_or(true);
        if before_ok && after_ok {
            return Some(pos);
        }
        offset = pos + needle.len();
    }
    None
}

fn make_snippet(text: &str, match_byte_pos: usize, query_len: usize) -> String {
    let start_target = match_byte_pos.saturating_sub(45);
    let end_target = (match_byte_pos + query_len + 75).min(text.len());

    let mut start = start_target;
    while start > 0 && !text.is_char_boundary(start) {
        start -= 1;
    }
    let mut end = end_target;
    while end < text.len() && !text.is_char_boundary(end) {
        end += 1;
    }
    let raw = &text[start..end];
    let collapsed: String = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    if start > 0 {
        format!("...{}...", collapsed)
    } else {
        collapsed
    }
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeOpen(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jlong {
    let path_str: String = match env.get_string(&path) {
        Ok(s) => s.into(),
        Err(_) => return -1,
    };

    let mut chm = match ChmFile::open(&path_str) {
        Ok(c) => c,
        Err(_) => return -1,
    };

    let entries: Vec<String> = match chm.entries(EntrySel::NORMAL | EntrySel::FILES) {
        Ok(list) => list.into_iter().map(|e| e.path).collect(),
        Err(_) => Vec::new(),
    };

    let mut path_map = HashMap::with_capacity(entries.len());
    for e in &entries {
        path_map.insert(e.to_ascii_lowercase(), e.clone());
    }

    let (sys_title, sys_default, sys_hhc, lcid) = parse_system_metadata(&mut chm);

    let hhc_path = sys_hhc
        .and_then(|p| path_map.get(&p.to_ascii_lowercase()).cloned().or(Some(p)))
        .or_else(|| {
            entries
                .iter()
                .find(|p| p.to_ascii_lowercase().ends_with(".hhc"))
                .cloned()
        });

    let mut toc = Vec::new();
    if let Some(hp) = hhc_path {
        if let Ok(bytes) = chm.read_path(&hp) {
            let text = decode_bytes_to_utf8_with_lcid(&bytes, lcid);
            toc = parse_hhc(&text);
        }
    }

    if toc.is_empty() {
        for p in &entries {
            if is_document_path(p) {
                let name = p.rsplit('/').next().unwrap_or(p).to_string();
                toc.push(TocItem {
                    title: name,
                    path: p.clone(),
                    level: 0,
                });
            }
        }
    }

    let mut path_titles = HashMap::new();
    for item in &toc {
        if !item.path.is_empty() {
            path_titles
                .entry(item.path.to_ascii_lowercase())
                .or_insert_with(|| item.title.clone());
        }
    }

    let default_topic = sys_default
        .and_then(|p| path_map.get(&p.to_ascii_lowercase()).cloned().or(Some(p)))
        .filter(|p| chm.read_path(p).is_ok())
        .or_else(|| {
            toc.iter()
                .find(|t| !t.path.is_empty())
                .map(|t| t.path.clone())
        })
        .or_else(|| {
            entries
                .iter()
                .find(|p| {
                    let l = p.to_ascii_lowercase();
                    l.ends_with("/index.htm") || l.ends_with("/index.html") || l.ends_with("/index.mht")
                })
                .cloned()
        })
        .or_else(|| entries.iter().find(|p| is_document_path(p)).cloned())
        .unwrap_or_default();

    let title = sys_title.unwrap_or_else(|| {
        std::path::Path::new(&path_str)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("CHM Document")
            .to_string()
    });

    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    let session = ChmSession {
        chm,
        entries,
        path_map,
        lcid,
        title,
        default_topic,
        toc,
        path_titles,
    };

    if let Ok(mut map) = SESSIONS.lock() {
        map.insert(handle, session);
        handle
    } else {
        -1
    }
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeClose(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Ok(mut map) = SESSIONS.lock() {
        map.remove(&handle);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeGetInfoJson(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let json = if let Ok(map) = SESSIONS.lock() {
        if let Some(session) = map.get(&handle) {
            let info = ChmInfo {
                title: session.title.clone(),
                default_topic: session.default_topic.clone(),
                entry_count: session.entries.len(),
            };
            serde_json::to_string(&info).unwrap_or_else(|_| "{}".to_string())
        } else {
            "{}".to_string()
        }
    } else {
        "{}".to_string()
    };

    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeGetTocJson(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let json = if let Ok(map) = SESSIONS.lock() {
        if let Some(session) = map.get(&handle) {
            serde_json::to_string(&session.toc).unwrap_or_else(|_| "[]".to_string())
        } else {
            "[]".to_string()
        }
    } else {
        "[]".to_string()
    };

    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeReadFile(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    path: JString,
) -> jbyteArray {
    let path_str: String = match env.get_string(&path) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };

    let data_opt = if let Ok(mut map) = SESSIONS.lock() {
        map.get_mut(&handle).and_then(|session| {
            let exact = resolve_entry_path(session, &path_str);
            session.chm.read_path(&exact).ok()
        })
    } else {
        None
    };

    match data_opt {
        Some(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeReadHtmlUtf8(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    path: JString,
) -> jstring {
    let path_str: String = match env.get_string(&path) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };

    let html_opt = if let Ok(mut map) = SESSIONS.lock() {
        map.get_mut(&handle).and_then(|session| {
            let lcid = session.lcid;
            let exact = resolve_entry_path(session, &path_str);
            session
                .chm
                .read_path(&exact)
                .ok()
                .map(|bytes| decode_bytes_to_utf8_with_lcid(&bytes, lcid))
        })
    } else {
        None
    };

    match html_opt {
        Some(text) => env
            .new_string(text)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeGetCharsetName(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let charset = if let Ok(map) = SESSIONS.lock() {
        map.get(&handle)
            .map(|session| encoding_from_lcid(session.lcid).name().to_string())
            .unwrap_or_else(|| "UTF-8".to_string())
    } else {
        "UTF-8".to_string()
    };

    env.new_string(charset)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_rustchm_reader_ChmNative_nativeSearchJson(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    query: JString,
    whole_word: jboolean,
    max_results: jint,
) -> jstring {
    let query_str: String = match env.get_string(&query) {
        Ok(s) => s.into(),
        Err(_) => {
            return env
                .new_string("[]")
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut());
        }
    };
    let needle = query_str.trim().to_lowercase();
    let is_whole = whole_word != 0;
    let limit = max_results.max(1) as usize;

    let mut hits: Vec<SearchHit> = Vec::new();

    if !needle.is_empty() {
        if let Ok(mut map) = SESSIONS.lock() {
            if let Some(session) = map.get_mut(&handle) {
                let lcid = session.lcid;
                let document_paths: Vec<String> = session
                    .entries
                    .iter()
                    .filter(|p| is_document_path(p))
                    .cloned()
                    .collect();

                for p in document_paths {
                    if hits.len() >= limit {
                        break;
                    }
                    if let Ok(bytes) = session.chm.read_path(&p) {
                        let html = if is_mhtml_path(&p) {
                            extract_mhtml_html(&bytes, lcid)
                                .unwrap_or_else(|| decode_bytes_to_utf8_with_lcid(&bytes, lcid))
                        } else {
                            decode_bytes_to_utf8_with_lcid(&bytes, lcid)
                        };
                        let plain = strip_html_to_text(&html);
                        let lower = plain.to_lowercase();
                        if let Some(pos) = find_match_byte_pos(&lower, &needle, is_whole) {
                            let title = session
                                .path_titles
                                .get(&p.to_ascii_lowercase())
                                .cloned()
                                .or_else(|| extract_html_title(&html))
                                .unwrap_or_else(|| {
                                    p.rsplit('/').next().unwrap_or(&p).to_string()
                                });
                            let snippet = make_snippet(&plain, pos, needle.len());
                            hits.push(SearchHit {
                                title,
                                path: p,
                                snippet,
                            });
                        }
                    }
                }
            }
        }
    }

    let json = serde_json::to_string(&hits).unwrap_or_else(|_| "[]".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod mhtml_search_tests {
    use super::*;

    #[test]
    fn extracts_quoted_printable_root_html_from_mhtml() {
        let source = b"MIME-Version: 1.0\r\nContent-Type: multipart/related; boundary=\"mix\"; start=\"<root>\"\r\n\r\n--mix\r\nContent-Type: text/html; charset=\"UTF-8\"\r\nContent-ID: <root>\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n<html><body>Xin ch=C3=A0o Vi=E1=BB=87t Nam</body></html>\r\n--mix--\r\n";
        let html = extract_mhtml_html(source, 0x042a).expect("root HTML part should be extracted");
        assert!(html.contains("Xin chào Việt Nam"));
    }

    #[test]
    fn decodes_base64_mime_body() {
        assert_eq!(decode_base64_mime(b"SGVsbG8gVmlldCBOb20h\r\n"), b"Hello Viet Nam!");
    }
}
