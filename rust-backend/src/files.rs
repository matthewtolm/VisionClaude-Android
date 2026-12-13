//! Filesystem helpers shared by the media routes and the recorder: Python
//! `shutil.disk_usage`, `Path.mkdir`, `tempfile.mkdtemp`, `os.stat().st_mtime`,
//! `json.dumps` formatting for the files both backends write, and Starlette's
//! `FileResponse` (validators and single `Range` requests).

use axum::body::{Body, Bytes};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use std::fs;
use std::io::{self, Write};
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use tokio::io::{AsyncReadExt, AsyncSeekExt};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DiskUsage {
    pub total: u64,
    pub used: u64,
    pub free: u64,
}

/// `shutil.disk_usage`: total = f_blocks*f_frsize, free = f_bavail*f_frsize,
/// used = (f_blocks - f_bfree)*f_frsize.
// statvfs field widths differ between targets, so the casts are kept.
#[allow(clippy::unnecessary_cast)]
pub fn disk_usage(path: &Path) -> io::Result<DiskUsage> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let c_path = CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "NUL in path"))?;
    let mut stat = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    // SAFETY: `c_path` is a valid NUL-terminated string and `stat` points to
    // writable memory of the right size; statvfs initializes it on success.
    let rc = unsafe { libc::statvfs(c_path.as_ptr(), stat.as_mut_ptr()) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: statvfs returned 0, so the structure is initialized.
    let stat = unsafe { stat.assume_init() };
    let frsize = stat.f_frsize as u64;
    Ok(DiskUsage {
        total: stat.f_blocks as u64 * frsize,
        used: (stat.f_blocks as u64 - stat.f_bfree as u64) * frsize,
        free: stat.f_bavail as u64 * frsize,
    })
}

/// `Path.mkdir(parents=True, exist_ok=True, mode=mode)`: missing parents get
/// the default mode, the leaf gets `mode` (both filtered by the umask).
pub fn mkdir_p(path: &Path, mode: u32) -> io::Result<()> {
    match fs::DirBuilder::new().mode(mode).create(path) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
                mkdir_p(parent, 0o777)?;
            }
            match fs::DirBuilder::new().mode(mode).create(path) {
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists && path.is_dir() => Ok(()),
                other => other,
            }
        }
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists && path.is_dir() => Ok(()),
        Err(e) => Err(e),
    }
}

/// Random lowercase-alphanumeric/underscore name, as `tempfile` uses.
fn random_name(prefix: &str, length: usize) -> String {
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyz0123456789_";
    let mut name = String::from(prefix);
    while name.len() < prefix.len() + length {
        for byte in uuid::Uuid::new_v4().into_bytes() {
            if name.len() == prefix.len() + length {
                break;
            }
            name.push(ALPHABET[usize::from(byte) % ALPHABET.len()] as char);
        }
    }
    name
}

/// `tempfile.mkdtemp(dir=parent)`: `tmpXXXXXXXX`, mode 0700.
pub fn mkdtemp(parent: &Path) -> io::Result<PathBuf> {
    for _ in 0..100 {
        let path = parent.join(random_name("tmp", 8));
        match fs::DirBuilder::new().mode(0o700).create(&path) {
            Ok(()) => return Ok(path),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    Err(io::Error::new(
        io::ErrorKind::AlreadyExists,
        "No usable temporary directory name",
    ))
}

/// Removes a temporary directory when dropped (`TemporaryDirectory`).
pub struct TempDir(pub PathBuf);

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

/// Python `os.stat().st_mtime`: `sec + nsec * 1e-9` as a double.
pub fn mtime(meta: &fs::Metadata) -> f64 {
    meta.mtime() as f64 + meta.mtime_nsec() as f64 * 1e-9
}

/// Python `os.stat().st_mtime_ns`.
pub fn mtime_ns(meta: &fs::Metadata) -> i128 {
    i128::from(meta.mtime()) * 1_000_000_000 + i128::from(meta.mtime_nsec())
}

/// Python `time.time()`.
pub fn now() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

/// Python `Path.is_file()` (follows symlinks, false on any error).
pub fn is_file(path: &Path) -> bool {
    fs::metadata(path).map(|m| m.is_file()).unwrap_or(false)
}

/// Python `Path.is_symlink()`.
pub fn is_symlink(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|m| m.file_type().is_symlink())
        .unwrap_or(false)
}

/// Python `Path.unlink(missing_ok=True)`.
pub fn remove_missing_ok(path: &Path) -> io::Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        other => other,
    }
}

/// Names in `directory` ending with `suffix` (`Path.glob("*" + suffix)`;
/// pathlib's glob matches hidden files too and ignores listing errors).
pub fn glob_suffix(directory: &Path, suffix: &str) -> Vec<String> {
    let Ok(entries) = fs::read_dir(directory) else {
        return Vec::new();
    };
    entries
        .filter_map(|e| e.ok())
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|name| name.ends_with(suffix))
        .collect()
}

/// Python `json.dumps` string escaping (`ensure_ascii=True`).
pub fn py_json_str(value: &str) -> String {
    let mut out = String::with_capacity(value.len() + 2);
    out.push('"');
    for c in value.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{8}' => out.push_str("\\b"),
            '\u{c}' => out.push_str("\\f"),
            c if (c as u32) < 0x20 || (c as u32) > 0x7e => {
                let mut buf = [0u16; 2];
                for unit in c.encode_utf16(&mut buf) {
                    out.push_str(&format!("\\u{unit:04x}"));
                }
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// Writes `data` to `<target>` through a sibling temporary file with fsync
/// and rename (the manifest persistence of `ContinuousRecorder._persist`).
pub fn write_atomic(target: &Path, temporary: &Path, data: &[u8]) -> io::Result<()> {
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o666)
        .open(temporary)?;
    file.write_all(data)?;
    file.flush()?;
    file.sync_all()?;
    drop(file);
    fs::rename(temporary, target)
}

// ---------------------------------------------------------------------------
// Starlette FileResponse
// ---------------------------------------------------------------------------

/// `email.utils.formatdate(timestamp, usegmt=True)`.
pub fn http_date(timestamp: f64) -> String {
    const DAYS: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
    const MONTHS: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    let secs = timestamp.floor() as i64;
    let days = secs.div_euclid(86400);
    let rem = secs.rem_euclid(86400);
    // Civil-from-days (Howard Hinnant).
    let z = days + 719468;
    let era = z.div_euclid(146097);
    let doe = z.rem_euclid(146097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + i64::from(month <= 2);
    format!(
        "{}, {:02} {} {:04} {:02}:{:02}:{:02} GMT",
        DAYS[days.rem_euclid(7) as usize],
        day,
        MONTHS[(month - 1) as usize],
        year,
        rem / 3600,
        rem % 3600 / 60,
        rem % 60
    )
}

/// MD5 (RFC 1321), used only for Starlette's ETag format; not for security.
pub fn md5_hex(data: &[u8]) -> String {
    const S: [u32; 64] = [
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20, 5,
        9, 14, 20, 5, 9, 14, 20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 6, 10,
        15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
    ];
    let k: Vec<u32> = (0..64)
        .map(|i| ((i as f64 + 1.0).sin().abs() * 4294967296.0) as u32)
        .collect();
    let mut state: [u32; 4] = [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476];
    let mut message = data.to_vec();
    message.push(0x80);
    while message.len() % 64 != 56 {
        message.push(0);
    }
    message.extend_from_slice(&((data.len() as u64).wrapping_mul(8)).to_le_bytes());
    for chunk in message.chunks(64) {
        let m: Vec<u32> = chunk
            .chunks(4)
            .map(|w| u32::from_le_bytes([w[0], w[1], w[2], w[3]]))
            .collect();
        let [mut a, mut b, mut c, mut d] = state;
        for i in 0..64 {
            let (f, g) = match i / 16 {
                0 => ((b & c) | (!b & d), i),
                1 => ((d & b) | (!d & c), (5 * i + 1) % 16),
                2 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | !d), (7 * i) % 16),
            };
            let rotated = a
                .wrapping_add(f)
                .wrapping_add(k[i])
                .wrapping_add(m[g])
                .rotate_left(S[i]);
            a = d;
            d = c;
            c = b;
            b = b.wrapping_add(rotated);
        }
        for (s, v) in state.iter_mut().zip([a, b, c, d]) {
            *s = s.wrapping_add(v);
        }
    }
    state
        .iter()
        .flat_map(|s| s.to_le_bytes())
        .map(|b| format!("{b:02x}"))
        .collect()
}

#[derive(Debug, PartialEq, Eq)]
enum RangeError {
    Malformed(&'static str),
    NotSatisfiable,
}

/// Starlette `_parse_range_header` (ASCII digits only; Python's `\d` also
/// matches other Unicode decimal digits).
fn parse_range(header: &str, size: u64) -> Result<Vec<(u64, u64)>, RangeError> {
    let malformed = RangeError::Malformed("Malformed range header.");
    let (units, spec) = header.split_once('=').ok_or(malformed)?;
    if units.trim().to_lowercase() != "bytes" {
        return Err(RangeError::Malformed("Only support bytes range"));
    }
    let size_i = i128::from(size);
    let number = |digits: &str| -> i128 {
        digits.bytes().fold(0i128, |n, b| {
            (n * 10 + i128::from(b - b'0')).min(i128::MAX / 20)
        })
    };
    // re.findall(r"(\d*)-(\d*)", spec)
    let bytes = spec.as_bytes();
    let mut ranges: Vec<(i128, i128)> = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let mut j = i;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j < bytes.len() && bytes[j] == b'-' {
            let first = &spec[i..j];
            let mut k = j + 1;
            while k < bytes.len() && bytes[k].is_ascii_digit() {
                k += 1;
            }
            let second = &spec[j + 1..k];
            if !(first.is_empty() && second.is_empty()) {
                let start = if first.is_empty() {
                    size_i - number(second)
                } else {
                    number(first)
                };
                let end = if !first.is_empty() && !second.is_empty() && number(second) < size_i {
                    number(second) + 1
                } else {
                    size_i
                };
                ranges.push((start, end));
            }
            i = k;
        } else {
            i += 1;
        }
    }
    if ranges.is_empty() {
        return Err(RangeError::Malformed(
            "Range header: range must be requested",
        ));
    }
    if ranges
        .iter()
        .any(|&(start, _)| !(0 <= start && start < size_i))
    {
        return Err(RangeError::NotSatisfiable);
    }
    if ranges.iter().any(|&(start, end)| start > end) {
        return Err(RangeError::Malformed(
            "Range header: start must be less than end",
        ));
    }
    let ranges: Vec<(u64, u64)> = ranges
        .into_iter()
        .map(|(s, e)| (s as u64, e as u64))
        .collect();
    if ranges.len() == 1 {
        return Ok(ranges);
    }
    // Starlette's merge loop, verbatim.
    let mut result: Vec<(u64, u64)> = Vec::new();
    for (start, end) in ranges {
        let mut placed = false;
        for p in 0..result.len() {
            let (p_start, p_end) = result[p];
            if start > p_end {
                continue;
            } else if end < p_start {
                result.insert(p, (start, end));
            } else {
                result[p] = (start.min(p_start), end.max(p_end));
            }
            placed = true;
            break;
        }
        if !placed {
            result.push((start, end));
        }
    }
    Ok(result)
}

fn file_stream(file: tokio::fs::File, length: u64) -> Body {
    let stream = futures_util::stream::unfold((file, length), |(mut file, remaining)| async move {
        if remaining == 0 {
            return None;
        }
        let mut buffer = vec![0u8; remaining.min(64 * 1024) as usize];
        match file.read(&mut buffer).await {
            Ok(0) => None,
            Ok(n) => {
                buffer.truncate(n);
                Some((
                    Ok::<_, io::Error>(Bytes::from(buffer)),
                    (file, remaining - n as u64),
                ))
            }
            Err(e) => Some((Err(e), (file, 0))),
        }
    });
    Body::from_stream(stream)
}

fn plain(status: StatusCode, text: &'static str) -> Response {
    (
        status,
        [(header::CONTENT_TYPE, "text/plain; charset=utf-8")],
        text,
    )
        .into_response()
}

/// `FileResponse(path, media_type=..., headers={"Cache-Control": "no-store"})`
/// for a path the caller has checked with `is_file()`. Single ranges get 206;
/// a request whose ranges stay disjoint after Starlette's merge gets the
/// whole file with 200 (Starlette 0.46 miscounts the multipart length and
/// aborts the response; see contract/README.md).
pub async fn file_response(path: &Path, media_type: &'static str, request: &HeaderMap) -> Response {
    let opened = async {
        let file = tokio::fs::File::open(path).await?;
        let meta = file.metadata().await?;
        Ok::<_, io::Error>((file, meta))
    };
    let Ok((mut file, meta)) = opened.await else {
        return crate::error::ApiError::internal().into_response();
    };
    if !meta.is_file() {
        return crate::error::ApiError::internal().into_response();
    }
    let size = meta.len();
    let modified = mtime(&meta);
    let last_modified = http_date(modified);
    let etag = format!(
        "\"{}\"",
        md5_hex(format!("{}-{}", crate::pycompat::py_float_repr(modified), size).as_bytes())
    );
    let mut headers = HeaderMap::new();
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static(media_type));
    headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    headers.insert(
        header::LAST_MODIFIED,
        HeaderValue::from_str(&last_modified).expect("ascii"),
    );
    headers.insert(header::ETAG, HeaderValue::from_str(&etag).expect("ascii"));
    let latin1 = |v: &HeaderValue| {
        v.as_bytes()
            .iter()
            .map(|&b| char::from(b))
            .collect::<String>()
    };
    let range = request.get(header::RANGE).map(latin1);
    let if_range = request.get(header::IF_RANGE).map(latin1);
    let use_range = match (&range, &if_range) {
        (None, _) => false,
        (Some(_), Some(v)) => *v == last_modified || *v == etag,
        (Some(_), None) => true,
    };
    let (status, start, length) = if use_range {
        match parse_range(range.as_deref().unwrap_or_default(), size) {
            Err(RangeError::Malformed(text)) => return plain(StatusCode::BAD_REQUEST, text),
            Err(RangeError::NotSatisfiable) => {
                let mut response = plain(StatusCode::RANGE_NOT_SATISFIABLE, "");
                response.headers_mut().insert(
                    header::CONTENT_RANGE,
                    HeaderValue::from_str(&format!("*/{size}")).expect("ascii"),
                );
                return response;
            }
            Ok(ranges) if ranges.len() == 1 => {
                let (start, end) = ranges[0];
                headers.insert(
                    header::CONTENT_RANGE,
                    HeaderValue::from_str(&format!("bytes {start}-{}/{size}", end - 1))
                        .expect("ascii"),
                );
                (StatusCode::PARTIAL_CONTENT, start, end - start)
            }
            Ok(_) => (StatusCode::OK, 0, size),
        }
    } else {
        (StatusCode::OK, 0, size)
    };
    if start > 0 && file.seek(io::SeekFrom::Start(start)).await.is_err() {
        return crate::error::ApiError::internal().into_response();
    }
    headers.insert(header::CONTENT_LENGTH, HeaderValue::from(length));
    (status, headers, file_stream(file, length)).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn md5_vectors() {
        assert_eq!(md5_hex(b""), "d41d8cd98f00b204e9800998ecf8427e");
        assert_eq!(md5_hex(b"abc"), "900150983cd24fb0d6963f7d28e17f72");
        assert_eq!(
            md5_hex(
                b"12345678901234567890123456789012345678901234567890123456789012345678901234567890"
            ),
            "57edf4a22be3c955ac49da2e2107b67a"
        );
    }

    #[test]
    fn http_date_matches_formatdate() {
        assert_eq!(http_date(1765606375.5), "Sat, 13 Dec 2025 06:12:55 GMT");
        assert_eq!(http_date(0.0), "Thu, 01 Jan 1970 00:00:00 GMT");
        assert_eq!(http_date(951782400.0), "Tue, 29 Feb 2000 00:00:00 GMT");
    }

    #[test]
    fn ranges_match_starlette() {
        assert_eq!(parse_range("bytes=1-2", 6), Ok(vec![(1, 3)]));
        assert_eq!(parse_range("bytes=1-", 6), Ok(vec![(1, 6)]));
        assert_eq!(parse_range("bytes=-2", 6), Ok(vec![(4, 6)]));
        assert_eq!(parse_range("bytes=0-100", 6), Ok(vec![(0, 6)]));
        assert_eq!(parse_range(" BYTES =0-0", 6), Ok(vec![(0, 1)]));
        assert_eq!(parse_range("bytes=0-1,0-2", 6), Ok(vec![(0, 3)]));
        assert_eq!(parse_range("bytes=0-1,3-4", 6), Ok(vec![(0, 2), (3, 5)]));
        assert_eq!(parse_range("bytes=x1-2y", 6), Ok(vec![(1, 3)]));
        assert_eq!(
            parse_range("bytes=10-20", 6),
            Err(RangeError::NotSatisfiable)
        );
        assert_eq!(parse_range("bytes=-7", 6), Err(RangeError::NotSatisfiable));
        assert_eq!(
            parse_range("bytes=3-1", 6),
            Err(RangeError::Malformed(
                "Range header: start must be less than end"
            ))
        );
        assert_eq!(
            parse_range("bytes", 6),
            Err(RangeError::Malformed("Malformed range header."))
        );
        assert_eq!(
            parse_range("items=0-1", 6),
            Err(RangeError::Malformed("Only support bytes range"))
        );
        assert_eq!(
            parse_range("bytes=-", 6),
            Err(RangeError::Malformed(
                "Range header: range must be requested"
            ))
        );
    }

    #[test]
    fn json_strings_match_python() {
        assert_eq!(py_json_str("abc"), "\"abc\"");
        assert_eq!(
            py_json_str("a\"b\\\n\u{1}é😀"),
            "\"a\\\"b\\\\\\n\\u0001\\u00e9\\ud83d\\ude00\""
        );
    }

    #[test]
    fn mkdir_and_tempdir() {
        let base = std::env::temp_dir().join(format!("vc-files-{}", uuid::Uuid::new_v4()));
        let leaf = base.join("a").join("b");
        mkdir_p(&leaf, 0o700).unwrap();
        mkdir_p(&leaf, 0o700).unwrap();
        assert!(leaf.is_dir());
        let tmp = mkdtemp(&leaf).unwrap();
        let name = tmp.file_name().unwrap().to_str().unwrap().to_owned();
        assert!(name.starts_with("tmp") && name.len() == 11, "{name}");
        drop(TempDir(tmp.clone()));
        assert!(!tmp.exists());
        fs::write(base.join("file"), b"x").unwrap();
        assert!(mkdir_p(&base.join("file"), 0o700).is_err());
        assert!(disk_usage(&base).unwrap().total > 0);
        assert_eq!(glob_suffix(&base, "file"), vec!["file".to_owned()]);
        fs::remove_dir_all(&base).unwrap();
    }
}
