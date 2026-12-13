//! Photo enhancement for `POST /photos` and frame normalization for the
//! WebSocket recorder, mirroring the Pillow code in `media/app.py` and
//! `media/transport.py`.
//!
//! `ImageEnhance.Contrast` and `ImageEnhance.Brightness` are reproduced
//! exactly on decoded pixels: Pillow's fixed-point luma conversion, the
//! histogram mean rounded with `int(mean + 0.5)`, and `ImagingBlend` in
//! single-precision float with truncation and clipping. The decoded input
//! (zune-jpeg vs libjpeg IDCT) and the JPEG encoder differ from Pillow, so the
//! output bytes are not identical; dimensions and acceptance are.

use crate::vision;
use image::RgbImage;

pub const PHOTO_MAX_PIXELS: u64 = 12_000_000;
pub const PHOTO_QUALITY: u8 = 92;
pub const FRAME_MAX_BYTES: usize = 2 * 1024 * 1024;
pub const FRAME_MAX_PIXELS: u64 = 2_100_000;
pub const FRAME_QUALITY: u8 = 85;

/// Pillow `RGB -> L`: `(r*19595 + g*38470 + b*7471 + 0x8000) >> 16`.
fn luma(p: &[u8]) -> u8 {
    ((u32::from(p[0]) * 19595 + u32::from(p[1]) * 38470 + u32::from(p[2]) * 7471 + 0x8000) >> 16)
        as u8
}

/// `ImagingBlend(in1, in2, alpha)` for one channel value.
fn blend(in1: u8, in2: u8, alpha: f32) -> u8 {
    let temp = f32::from(in1) + alpha * (f32::from(in2) - f32::from(in1));
    if (0.0..=1.0).contains(&alpha) {
        temp as u8
    } else if temp <= 0.0 {
        0
    } else if temp >= 255.0 {
        255
    } else {
        temp as u8
    }
}

/// `ImageEnhance.Contrast(image).enhance(factor)`.
pub fn contrast(image: &mut RgbImage, factor: f64) {
    let mut histogram = [0u64; 256];
    for p in image.pixels() {
        histogram[usize::from(luma(&p.0))] += 1;
    }
    let count: u64 = histogram.iter().sum();
    let total: u64 = histogram
        .iter()
        .enumerate()
        .map(|(i, n)| i as u64 * n)
        .sum();
    let mean = if count == 0 {
        0.0
    } else {
        total as f64 / count as f64
    };
    let degenerate = (mean + 0.5) as u8;
    let alpha = factor as f32;
    for value in image.iter_mut() {
        *value = blend(degenerate, *value, alpha);
    }
}

/// `ImageEnhance.Brightness(image).enhance(factor)` (blend with black).
pub fn brightness(image: &mut RgbImage, factor: f64) {
    let alpha = factor as f32;
    for value in image.iter_mut() {
        *value = blend(0, *value, alpha);
    }
}

/// Baseline JPEG, 4:2:0 (Pillow's default for RGB). `jpeg-encoder` with SIMD
/// is about 3.5x faster than the `image` crate's encoder (720p: ~5 ms vs
/// ~19 ms per frame, rough local release-build numbers).
fn encode(image: &RgbImage, quality: u8) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut encoder = jpeg_encoder::Encoder::new(&mut out, quality);
    encoder.set_sampling_factor(jpeg_encoder::SamplingFactor::F_2_2);
    let (width, height) = (
        u16::try_from(image.width()).ok()?,
        u16::try_from(image.height()).ok()?,
    );
    encoder
        .encode(image.as_raw(), width, height, jpeg_encoder::ColorType::Rgb)
        .ok()?;
    Some(out)
}

/// `save_photo` minus the file write: strict JPEG decode (≤ 12 MP), EXIF
/// transpose, RGB, contrast then brightness, re-encode at quality 92.
/// `None` is "Invalid or oversized JPEG" (400).
pub fn enhance(
    data: &[u8],
    contrast_factor: f64,
    brightness_factor: f64,
) -> Option<(Vec<u8>, u32, u32)> {
    let (mut image, orientation) = vision::decode_strict(data, PHOTO_MAX_PIXELS)?;
    image.apply_orientation(orientation);
    let mut rgb = image.into_rgb8();
    contrast(&mut rgb, contrast_factor);
    brightness(&mut rgb, brightness_factor);
    let encoded = encode(&rgb, PHOTO_QUALITY)?;
    Some((encoded, rgb.width(), rgb.height()))
}

/// `validated_frame`: ≤ 2 MiB, strict JPEG decode (≤ 2.1 MP), no EXIF
/// transpose, RGB, re-encoded at quality 85.
pub fn validated_frame(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > FRAME_MAX_BYTES {
        return None;
    }
    let (image, _) = vision::decode_strict(data, FRAME_MAX_PIXELS)?;
    encode(&image.into_rgb8(), FRAME_QUALITY)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vision::tests::{jpeg, with_orientation};
    use image::Rgb;

    #[test]
    fn blend_matches_pillow() {
        // Interpolation truncates; extrapolation clips.
        assert_eq!(blend(100, 200, 0.5), 150);
        assert_eq!(blend(100, 201, 0.5), 150);
        assert_eq!(blend(0, 255, 1.0), 255);
        assert_eq!(blend(0, 200, 1.2), 240);
        assert_eq!(blend(0, 250, 1.2), 255);
        assert_eq!(blend(128, 0, 3.0), 0);
        assert_eq!(blend(0, 3, 0.25), 0);
        assert_eq!(blend(0, 7, 0.25), 1);
    }

    #[test]
    fn enhancement_matches_pillow_on_known_pixels() {
        // Reference values from Pillow 11.3:
        // im = Image.new("RGB", (2, 1)); im.putpixel((0,0),(10,20,30)); im.putpixel((1,0),(200,150,100))
        // ImageEnhance.Contrast(im).enhance(1.5).getdata() -> [(0, 0, 0), (255, 180, 105)]
        // ImageEnhance.Brightness(im).enhance(0.5).getdata() -> [(5, 10, 15), (100, 75, 50)]
        let mut im = RgbImage::from_vec(2, 1, vec![10, 20, 30, 200, 150, 100]).unwrap();
        contrast(&mut im, 1.5);
        assert_eq!(im.into_raw(), vec![0, 0, 0, 255, 180, 105]);
        let mut im = RgbImage::from_vec(2, 1, vec![10, 20, 30, 200, 150, 100]).unwrap();
        brightness(&mut im, 0.5);
        assert_eq!(im.into_raw(), vec![5, 10, 15, 100, 75, 50]);
        // 7x5 random image (random.seed(1)), Contrast(c) then Brightness(b), from Pillow 11.3.
        let enhanced = |source: &[u8], c: f64, b: f64| {
            let mut im = RgbImage::from_vec(7, 5, source.to_vec()).unwrap();
            contrast(&mut im, c);
            brightness(&mut im, b);
            im.into_raw()
        };
        let source: Vec<u8> = vec![
            68, 32, 130, 60, 253, 230, 241, 194, 107, 48, 249, 14, 199, 221, 1, 228, 136, 117, 52,
            162, 15, 11, 13, 4, 195, 110, 216, 14, 113, 224, 253, 119, 176, 118, 112, 235, 148, 11,
            213, 51, 95, 151, 61, 170, 216, 97, 155, 145, 255, 201, 17, 245, 124, 206, 212, 88,
            187, 191, 44, 224, 55, 83, 201, 189, 250, 15, 240, 22, 157, 201, 87, 86, 116, 6, 102,
            118, 207, 176, 180, 235, 137, 2, 196, 66, 105, 218, 28, 246, 186, 102, 211, 248, 182,
            212, 177, 0, 169, 234, 14, 117, 90, 92, 46, 130, 16,
        ];
        assert_eq!(
            enhanced(&source, 0.25, 3.0),
            vec![
                255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 255, 255, 255
            ]
        );
        assert_eq!(
            enhanced(&source, 2.7, 0.3),
            vec![
                0, 0, 34, 0, 76, 76, 76, 76, 15, 0, 76, 0, 76, 76, 0, 76, 39, 23, 0, 60, 0, 0, 0,
                0, 76, 18, 76, 0, 20, 76, 76, 25, 71, 24, 19, 76, 48, 0, 76, 0, 6, 51, 0, 66, 76,
                7, 54, 46, 76, 76, 0, 76, 29, 76, 76, 0, 76, 76, 0, 76, 0, 0, 76, 76, 76, 0, 76, 0,
                56, 76, 0, 0, 22, 0, 11, 24, 76, 71, 74, 76, 39, 0, 76, 0, 14, 76, 0, 76, 76, 11,
                76, 76, 76, 76, 72, 0, 66, 76, 0, 23, 1, 3, 0, 34, 0
            ]
        );
        assert_eq!(
            enhanced(&source, 0.6, 1.7),
            vec![
                163, 125, 226, 154, 255, 255, 255, 255, 202, 142, 255, 108, 255, 255, 95, 255, 232,
                212, 146, 255, 108, 105, 107, 98, 255, 205, 255, 108, 209, 255, 255, 215, 255, 214,
                207, 255, 244, 105, 255, 146, 190, 248, 156, 255, 255, 192, 251, 241, 255, 255,
                110, 255, 221, 255, 255, 183, 255, 255, 139, 255, 149, 178, 255, 255, 255, 108,
                255, 115, 253, 255, 181, 181, 212, 100, 197, 214, 255, 255, 255, 255, 232, 95, 255,
                161, 200, 255, 122, 255, 255, 197, 255, 255, 255, 255, 255, 93, 255, 255, 108, 212,
                185, 187, 141, 226, 110
            ]
        );
        // Identity factors leave pixels unchanged.
        let mut im = RgbImage::from_fn(5, 3, |x, y| Rgb([x as u8 * 40, y as u8 * 70, 9]));
        let original = im.clone();
        contrast(&mut im, 1.0);
        brightness(&mut im, 1.0);
        assert_eq!(im, original);
    }

    fn dims(data: &[u8]) -> (u32, u32) {
        let img = image::load_from_memory_with_format(data, image::ImageFormat::Jpeg).unwrap();
        (img.width(), img.height())
    }

    #[test]
    fn enhance_applies_orientation_and_limits() {
        let (out, w, h) = enhance(&with_orientation(&jpeg(40, 20), 6), 1.2, 0.8).unwrap();
        assert_eq!((w, h), (20, 40));
        assert_eq!(dims(&out), (20, 40));
        assert!(enhance(b"invalid", 1.0, 1.0).is_none());
        let valid = jpeg(64, 64);
        assert!(enhance(&valid[..valid.len() - 2], 1.0, 1.0).is_none());
        // 4000 x 3000 = 12 MP is accepted by the header check; 4000 x 3001 is not.
        assert!(vision::decode_strict(&jpeg(4000, 3001), PHOTO_MAX_PIXELS).is_none());
    }

    #[test]
    fn frames_are_reencoded_without_transpose() {
        let out = validated_frame(&with_orientation(&jpeg(40, 20), 6)).unwrap();
        assert_eq!(dims(&out), (40, 20));
        assert!(out.starts_with(b"\xff\xd8") && out.ends_with(b"\xff\xd9"));
        assert!(validated_frame(&jpeg(1500, 1500)).is_none());
        assert!(validated_frame(b"\xff\xd8garbage").is_none());
        let mut big = jpeg(16, 16);
        big.resize(FRAME_MAX_BYTES + 1, 0);
        assert!(validated_frame(&big).is_none());
    }
}
