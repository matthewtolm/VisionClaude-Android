//! Small helpers that reproduce the Python reference backend's value semantics
//! (`str.strip`, `==` between JSON values, `uuid.UUID(str)`, `json.loads(bytes)`).

use serde_json::Value;

/// Python `str.isspace()` for a single character. Python treats the ASCII
/// information separators U+001C..U+001F as whitespace; Rust does not.
pub fn py_isspace(c: char) -> bool {
    c.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&c)
}

/// Python `not s.strip()`.
pub fn py_is_blank(s: &str) -> bool {
    s.chars().all(py_isspace)
}

/// Python `len(s)` (code points).
pub fn py_len(s: &str) -> usize {
    s.chars().count()
}

/// Python `value == 1` for a decoded JSON value (`True == 1` and `1.0 == 1`).
pub fn py_eq_one(value: Option<&Value>) -> bool {
    match value {
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_f64() == Some(1.0),
        _ => false,
    }
}

/// Python `type(value) is bool`.
pub fn as_bool(value: Option<&Value>) -> Option<bool> {
    value.and_then(Value::as_bool)
}

/// Python `json.loads(bytes)`: a UTF-8 byte order mark is accepted.
/// Known gaps: Python also accepts `NaN`/`Infinity`, UTF-16/UTF-32 input and
/// lone surrogate escapes; serde_json rejects them.
pub fn json_loads(raw: &[u8]) -> Option<Value> {
    let raw = raw.strip_prefix(b"\xef\xbb\xbf").unwrap_or(raw);
    serde_json::from_slice(raw).ok()
}

/// Python `str(uuid.UUID(value))` for a string value. Mirrors CPython's
/// parsing: remove `urn:` and `uuid:`, strip braces, remove hyphens, require
/// 32 characters, then `int(hex, 16)` (whitespace, sign, `0x` prefix and
/// single underscores between digits are accepted, as in CPython).
pub fn py_uuid(value: &str) -> Option<String> {
    let hex = value.replace("urn:", "").replace("uuid:", "");
    let hex = hex.trim_matches(|c| c == '{' || c == '}').replace('-', "");
    if hex.chars().count() != 32 {
        return None;
    }
    let number = py_int_base16(&hex)?;
    let s = format!("{number:032x}");
    Some(format!(
        "{}-{}-{}-{}-{}",
        &s[0..8],
        &s[8..12],
        &s[12..16],
        &s[16..20],
        &s[20..32]
    ))
}

fn py_int_base16(text: &str) -> Option<u128> {
    let mut s = text.trim_matches(py_isspace);
    let mut negative = false;
    if let Some(rest) = s.strip_prefix('-') {
        negative = true;
        s = rest;
    } else if let Some(rest) = s.strip_prefix('+') {
        s = rest;
    }
    let mut allow_leading_underscore = false;
    if let Some(rest) = s.strip_prefix("0x").or_else(|| s.strip_prefix("0X")) {
        s = rest;
        allow_leading_underscore = true;
    }
    if s.is_empty() {
        return None;
    }
    let mut value: u128 = 0;
    let mut previous_underscore = false;
    let mut first = true;
    for c in s.chars() {
        if c == '_' {
            if previous_underscore || (first && !allow_leading_underscore) {
                return None;
            }
            previous_underscore = true;
        } else {
            let digit = c.to_digit(16)?;
            value = value.checked_mul(16)?.checked_add(u128::from(digit))?;
            previous_underscore = false;
        }
        first = false;
    }
    if previous_underscore || (negative && value != 0) {
        return None;
    }
    Some(value)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn whitespace_matches_python() {
        assert!(py_is_blank(" \t\n\u{1c}\u{3000}\u{85}"));
        assert!(py_is_blank(""));
        assert!(!py_is_blank(" a "));
        assert!(!py_is_blank("\u{200b}"));
    }

    #[test]
    fn equality_matches_python() {
        assert!(py_eq_one(Some(&json!(1))));
        assert!(py_eq_one(Some(&json!(1.0))));
        assert!(py_eq_one(Some(&json!(true))));
        assert!(!py_eq_one(Some(&json!("1"))));
        assert!(!py_eq_one(Some(&json!(2))));
        assert!(!py_eq_one(None));
    }

    #[test]
    fn uuid_matches_cpython() {
        let canonical = "12345678-1234-5678-1234-567812345678";
        for input in [
            canonical,
            "12345678123456781234567812345678",
            "{12345678-1234-5678-1234-567812345678}",
            "urn:uuid:12345678-1234-5678-1234-567812345678",
            "12345678-1234-5678-1234-567812345678".to_uppercase().leak(),
        ] {
            assert_eq!(py_uuid(input).as_deref(), Some(canonical), "{input}");
        }
        // Values verified against CPython 3.12 uuid.UUID().
        for (input, expected) in [
            (
                "0x345678123456781234567812345678",
                "00345678-1234-5678-1234-567812345678",
            ),
            (
                " 2345678123456781234567812345678",
                "02345678-1234-5678-1234-567812345678",
            ),
            (
                "1_345678123456781234567812345678",
                "01345678-1234-5678-1234-567812345678",
            ),
        ] {
            assert_eq!(py_uuid(input).as_deref(), Some(expected), "{input}");
        }
        for input in [
            "",
            "xyz",
            "1234567812345678123456781234567g",
            "-1234567812345678123456781234567",
        ] {
            assert_eq!(py_uuid(input), None, "{input}");
        }
    }

    #[test]
    fn json_accepts_bom() {
        assert_eq!(json_loads(b"\xef\xbb\xbf{}"), Some(json!({})));
        assert_eq!(json_loads(b"nope"), None);
    }
}
