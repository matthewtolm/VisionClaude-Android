//! JPEG normalization for `POST /claude/vision`, mirroring the Pillow code in
//! `media/app.py`: JPEG only, at most 2,100,000 pixels, EXIF orientation
//! applied, fit within 1280x1280 (never enlarged), re-encoded at quality 80,
//! encoded size at most 1 MiB.

use image::codecs::jpeg::JpegEncoder;
use image::imageops::FilterType;
use image::metadata::Orientation;
use image::{DynamicImage, GrayImage, RgbImage};
use zune_core::bytestream::ZCursor;
use zune_core::colorspace::ColorSpace;
use zune_core::options::DecoderOptions;

pub const MAX_PIXELS: u64 = 2_100_000;
pub const MAX_SIDE: u32 = 1280;
pub const MAX_ENCODED_BYTES: usize = 1_048_576;
pub const QUALITY: u8 = 80;

/// Pillow `Image.thumbnail` target size (`preserve_aspect_ratio`), or `None`
/// when the image already fits.
pub fn thumbnail_size(width: u32, height: u32, max_w: u32, max_h: u32) -> Option<(u32, u32)> {
    if max_w >= width && max_h >= height {
        return None;
    }
    let (x, y) = (f64::from(max_w), f64::from(max_h));
    let aspect = f64::from(width) / f64::from(height);
    // round_aspect: max(min(floor(n), ceil(n), key=key), 1); ties keep floor.
    let round_aspect = |n: f64, key: &dyn Fn(f64) -> f64| -> f64 {
        let (lo, hi) = (n.floor(), n.ceil());
        let pick = if key(hi) < key(lo) { hi } else { lo };
        pick.max(1.0)
    };
    if x / y >= aspect {
        let nx = round_aspect(y * aspect, &|n| (aspect - n / y).abs());
        Some((nx as u32, max_h))
    } else {
        let ny = round_aspect(x / aspect, &|n| {
            if n == 0.0 {
                0.0
            } else {
                (aspect - x / n).abs()
            }
        });
        Some((max_w, ny as u32))
    }
}

/// Returns the normalized JPEG bytes, or `None` for "Invalid JPEG".
pub fn normalize(data: &[u8]) -> Option<Vec<u8>> {
    let (image, orientation) = decode_strict(data, MAX_PIXELS)?;
    let mut image = image;
    image.apply_orientation(orientation);
    let mut rgb = image.into_rgb8();
    if let Some((w, h)) = thumbnail_size(rgb.width(), rgb.height(), MAX_SIDE, MAX_SIDE) {
        rgb = image::imageops::resize(&rgb, w, h, FilterType::CatmullRom);
    }
    let mut output = Vec::new();
    JpegEncoder::new_with_quality(&mut output, QUALITY)
        .encode_image(&rgb)
        .ok()?;
    (output.len() <= MAX_ENCODED_BYTES).then_some(output)
}

/// Strict JPEG decode. Pillow refuses truncated or corrupt scans and streams
/// that end before the EOI marker ("image file is truncated"), so this uses
/// zune-jpeg in strict mode and additionally requires an EOI marker after the
/// first SOS. The pixel limit is checked from the frame header before any
/// pixel data is decoded. Shared by `/claude/vision`, `/photos` and the
/// WebSocket frame validator, each with its own pixel limit.
pub fn decode_strict(data: &[u8], max_pixels: u64) -> Option<(DynamicImage, Orientation)> {
    // Pillow's JPEG plugin only accepts the SOI marker followed by a marker byte.
    if !data.starts_with(b"\xff\xd8\xff") {
        return None;
    }
    let options = DecoderOptions::default()
        .set_strict_mode(true)
        .set_max_width(65535)
        .set_max_height(65535);
    let mut decoder = zune_jpeg::JpegDecoder::new_with_options(ZCursor::new(data), options);
    decoder.decode_headers().ok()?;
    let (width, height) = decoder.dimensions()?;
    if (width as u64) * (height as u64) > max_pixels {
        return None;
    }
    let luma = decoder.input_colorspace()? == ColorSpace::Luma;
    let out = if luma {
        ColorSpace::Luma
    } else {
        ColorSpace::RGB
    };
    decoder.set_options(options.jpeg_set_out_colorspace(out));
    let pixels = decoder.decode().ok()?;
    if !has_eoi_after_scan(data) {
        return None;
    }
    let (width, height) = (u32::try_from(width).ok()?, u32::try_from(height).ok()?);
    let image = if luma {
        DynamicImage::ImageLuma8(GrayImage::from_raw(width, height, pixels)?)
    } else {
        DynamicImage::ImageRgb8(RgbImage::from_raw(width, height, pixels)?)
    };
    let orientation = decoder
        .exif()
        .and_then(|chunk| Orientation::from_exif_chunk(chunk))
        .unwrap_or(Orientation::NoTransforms);
    Some((image, orientation))
}

/// Walks the marker segments to the first SOS, then looks for EOI in the
/// entropy-coded data (where 0xFF bytes are always stuffed or RST markers).
fn has_eoi_after_scan(data: &[u8]) -> bool {
    let mut i = 2;
    while i + 4 <= data.len() {
        if data[i] != 0xff {
            return false;
        }
        let marker = data[i + 1];
        if marker == 0xff {
            i += 1;
            continue;
        }
        let length = usize::from(u16::from_be_bytes([data[i + 2], data[i + 3]]));
        if marker == 0xda {
            return data[i + 2..].windows(2).any(|w| w == [0xff, 0xd9]);
        }
        i += 2 + length;
    }
    false
}

/// Standard base64 with padding (Python `base64.b64encode`).
pub fn base64(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [
            chunk[0],
            chunk.get(1).copied().unwrap_or(0),
            chunk.get(2).copied().unwrap_or(0),
        ];
        let n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        for (i, shift) in [18, 12, 6, 0].into_iter().enumerate() {
            if i <= chunk.len() {
                out.push(TABLE[((n >> shift) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use image::Rgb;

    pub fn jpeg(width: u32, height: u32) -> Vec<u8> {
        let img = RgbImage::from_fn(width, height, |x, y| {
            // Left half red, right half blue, so orientation is observable.
            if x < width / 2 {
                Rgb([255, 0, (y % 2) as u8])
            } else {
                Rgb([0, 0, 255])
            }
        });
        let mut out = Vec::new();
        JpegEncoder::new_with_quality(&mut out, 90)
            .encode_image(&img)
            .unwrap();
        out
    }

    /// Insert an APP1 Exif segment carrying the given orientation after SOI.
    pub fn with_orientation(jpeg: &[u8], orientation: u16) -> Vec<u8> {
        let mut tiff = Vec::new();
        tiff.extend_from_slice(b"MM\x00\x2a\x00\x00\x00\x08");
        tiff.extend_from_slice(&1u16.to_be_bytes());
        tiff.extend_from_slice(&0x0112u16.to_be_bytes());
        tiff.extend_from_slice(&3u16.to_be_bytes());
        tiff.extend_from_slice(&1u32.to_be_bytes());
        tiff.extend_from_slice(&orientation.to_be_bytes());
        tiff.extend_from_slice(&[0, 0]);
        tiff.extend_from_slice(&0u32.to_be_bytes());
        let mut segment = b"Exif\x00\x00".to_vec();
        segment.extend_from_slice(&tiff);
        let mut out = jpeg[..2].to_vec();
        out.extend_from_slice(&[0xff, 0xe1]);
        out.extend_from_slice(&((segment.len() + 2) as u16).to_be_bytes());
        out.extend_from_slice(&segment);
        out.extend_from_slice(&jpeg[2..]);
        out
    }

    fn decode(data: &[u8]) -> RgbImage {
        image::load_from_memory_with_format(data, image::ImageFormat::Jpeg)
            .unwrap()
            .into_rgb8()
    }

    #[test]
    fn thumbnail_matches_pillow() {
        // Values computed with Pillow 11.3 Image.thumbnail((1280, 1280)).
        assert_eq!(thumbnail_size(1920, 1080, 1280, 1280), Some((1280, 720)));
        assert_eq!(thumbnail_size(1080, 1920, 1280, 1280), Some((720, 1280)));
        assert_eq!(thumbnail_size(1449, 1449, 1280, 1280), Some((1280, 1280)));
        assert_eq!(thumbnail_size(2000, 1001, 1280, 1280), Some((1280, 641)));
        assert_eq!(thumbnail_size(1281, 3, 1280, 1280), Some((1280, 3)));
        assert_eq!(thumbnail_size(2100, 1, 1280, 1280), Some((1280, 1)));
        assert_eq!(thumbnail_size(1280, 1280, 1280, 1280), None);
        assert_eq!(thumbnail_size(640, 480, 1280, 1280), None);
    }

    #[test]
    fn resizes_large_images() {
        let out = normalize(&jpeg(1600, 900)).unwrap();
        let img = decode(&out);
        assert_eq!((img.width(), img.height()), (1280, 720));
        let small = decode(&normalize(&jpeg(320, 200)).unwrap());
        assert_eq!((small.width(), small.height()), (320, 200));
    }

    #[test]
    fn applies_exif_orientation() {
        let source = jpeg(200, 100);
        // 6 = rotate 90 degrees clockwise: the red left half ends up on top.
        let img = decode(&normalize(&with_orientation(&source, 6)).unwrap());
        assert_eq!((img.width(), img.height()), (100, 200));
        assert!(img.get_pixel(50, 20)[0] > 200 && img.get_pixel(50, 20)[2] < 60);
        assert!(img.get_pixel(50, 180)[2] > 200 && img.get_pixel(50, 180)[0] < 60);
        // 3 = rotate 180: red moves to the right.
        let img = decode(&normalize(&with_orientation(&source, 3)).unwrap());
        assert_eq!((img.width(), img.height()), (200, 100));
        assert!(img.get_pixel(180, 50)[0] > 200);
        assert!(img.get_pixel(20, 50)[2] > 200);
        // 1 = unchanged.
        let img = decode(&normalize(&with_orientation(&source, 1)).unwrap());
        assert!(img.get_pixel(20, 50)[0] > 200);
    }

    #[test]
    fn rejects_invalid_and_oversized() {
        assert!(normalize(b"not a jpeg").is_none());
        assert!(normalize(b"").is_none());
        let png_like = b"\x89PNG\r\n\x1a\n".to_vec();
        assert!(normalize(&png_like).is_none());
        // 1500 x 1500 = 2.25 MP > 2.1 MP.
        assert!(normalize(&jpeg(1500, 1500)).is_none());
        // Truncated scans and a missing EOI marker are rejected, as in Pillow.
        let valid = jpeg(256, 256);
        assert!(normalize(&valid).is_some());
        assert!(normalize(&valid[..valid.len() - 2]).is_none());
        assert!(normalize(&valid[..valid.len() / 2]).is_none());
        // Trailing bytes after EOI are tolerated.
        let mut trailing = valid.clone();
        trailing.extend_from_slice(b"trailer");
        assert!(normalize(&trailing).is_some());
        // Exactly at the limit is accepted.
        assert!(normalize(&jpeg(2100, 1000)).is_some());
    }

    #[test]
    fn base64_matches_python() {
        assert_eq!(base64(b""), "");
        assert_eq!(base64(b"f"), "Zg==");
        assert_eq!(base64(b"fo"), "Zm8=");
        assert_eq!(base64(b"foo"), "Zm9v");
        assert_eq!(base64(b"foobar"), "Zm9vYmFy");
        assert_eq!(base64(&[0xff, 0xfe, 0xfd, 0x00]), "//79AA==");
    }
}
