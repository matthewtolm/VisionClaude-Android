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

/// Pydantic v2 (lax mode) `float` from a query string: without underscores,
/// surrounding Unicode whitespace is trimmed; with underscores, the text is
/// not trimmed and single underscores between characters are removed; then the text is parsed as a Rust `f64` (which, like pydantic, accepts
/// `inf`, `infinity` and `nan` in any case, with an optional sign).
pub fn pydantic_float(raw: &str) -> Option<f64> {
    if raw.contains('_') {
        // With underscores pydantic does not trim: " 1_0" is rejected.
        if raw.starts_with('_') || raw.ends_with('_') || raw.contains("__") {
            return None;
        }
        return raw.replace('_', "").parse::<f64>().ok();
    }
    raw.trim().parse::<f64>().ok()
}

/// Pydantic v2 (lax mode) `int` from a query string: trimmed, an all-zero
/// fractional part (`"1.00"`) is accepted, then an optional sign and ASCII
/// digits with single underscores between digits. Values outside `i64` are
/// saturated (they are valid Python integers, rejected later by range checks).
pub fn pydantic_int(raw: &str) -> Option<i64> {
    let mut s = raw.trim();
    if let Some(dot) = s.find('.') {
        let fraction = &s[dot + 1..];
        if fraction.is_empty() || !fraction.bytes().all(|b| b == b'0') {
            return None;
        }
        s = &s[..dot];
    }
    let (negative, digits) = match s.as_bytes().first() {
        Some(b'-') => (true, &s[1..]),
        Some(b'+') => (false, &s[1..]),
        _ => (false, s),
    };
    if digits.is_empty()
        || digits.starts_with('_')
        || digits.ends_with('_')
        || digits.contains("__")
        || !digits.bytes().all(|b| b.is_ascii_digit() || b == b'_')
    {
        return None;
    }
    let mut value: i128 = 0;
    for b in digits.bytes().filter(|b| *b != b'_') {
        value = (value * 10 + i128::from(b - b'0')).min(i128::from(i64::MAX) + 1);
    }
    let value = if negative { -value } else { value };
    Some(value.clamp(i128::from(i64::MIN), i128::from(i64::MAX)) as i64)
}

/// Pydantic v2 (lax mode) `bool` from a query string (case-insensitive, no trimming).
pub fn pydantic_bool(raw: &str) -> Option<bool> {
    match raw.to_lowercase().as_str() {
        "1" | "on" | "t" | "true" | "y" | "yes" => Some(true),
        "0" | "off" | "f" | "false" | "n" | "no" => Some(false),
        _ => None,
    }
}

/// Python `repr(float)` for the finite, non-exponent range used by file
/// modification times (`1765606375.5`, `1765606375.0`).
pub fn py_float_repr(value: f64) -> String {
    let text = format!("{value}");
    if text.contains('.') || text.contains("inf") || text.contains("NaN") {
        text
    } else {
        text + ".0"
    }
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

    #[test]
    fn query_numbers_match_pydantic() {
        // Values verified against pydantic 2.14 TypeAdapter(float/int/bool).
        for (raw, expected) in [
            ("1", Some(1.0)),
            (" 1.5 ", Some(1.5)),
            ("\u{a0}1", Some(1.0)),
            ("1_000.5", Some(1000.5)),
            ("+_1", Some(1.0)),
            ("1_e5", Some(100000.0)),
            (".5", Some(0.5)),
            ("1.", Some(1.0)),
            ("1e+2", Some(100.0)),
            ("1__0", None),
            ("_1", None),
            ("1_", None),
            ("0x1", None),
            ("", None),
            (".", None),
            ("1e", None),
            ("\u{1c}1", None),
            ("\u{661}", None),
            (" 1_0", None),
            ("1_0 ", None),
            ("1_0e-1", Some(1.0)),
        ] {
            assert_eq!(pydantic_float(raw), expected, "{raw:?}");
        }
        for raw in ["nan", "NaN", "+nan", "-nan", "n_a_n"] {
            assert!(pydantic_float(raw).unwrap().is_nan(), "{raw}");
        }
        for raw in ["inf", "Infinity", "-inf", "+inf", "1e400", "i_nf"] {
            assert!(pydantic_float(raw).unwrap().is_infinite(), "{raw}");
        }
        for (raw, expected) in [
            ("5", Some(5)),
            ("+5", Some(5)),
            (" 5", Some(5)),
            ("5_0", Some(50)),
            ("1.0", Some(1)),
            ("1.00", Some(1)),
            ("1_0.0", Some(10)),
            ("-0", Some(0)),
            ("-0.0", Some(0)),
            ("007", Some(7)),
            ("99999999999999999999999", Some(i64::MAX)),
            ("-99999999999999999999999", Some(i64::MIN)),
            ("1.", None),
            ("1.5", None),
            ("1.0_0", None),
            ("1_.0", None),
            ("+_1", None),
            ("1__0", None),
            ("0x10", None),
            ("1e2", None),
            ("", None),
            ("+", None),
            ("1 0", None),
            ("\u{2460}", None),
            ("\u{661}", None),
        ] {
            assert_eq!(pydantic_int(raw), expected, "{raw:?}");
        }
        for (raw, expected) in [
            ("true", Some(true)),
            ("TRUE", Some(true)),
            ("1", Some(true)),
            ("yes", Some(true)),
            ("On", Some(true)),
            ("y", Some(true)),
            ("t", Some(true)),
            ("false", Some(false)),
            ("oFF", Some(false)),
            ("N", Some(false)),
            ("0", Some(false)),
            ("2", None),
            ("", None),
            (" true", None),
            ("yes ", None),
        ] {
            assert_eq!(pydantic_bool(raw), expected, "{raw:?}");
        }
    }

    #[test]
    fn float_repr_matches_python() {
        assert_eq!(py_float_repr(1765606375.5), "1765606375.5");
        assert_eq!(py_float_repr(1765606375.0), "1765606375.0");
        assert_eq!(py_float_repr(1765606375.1234567), "1765606375.1234567");
    }
}
