// Sample the art once per image. The ambient backdrop still uses average_color.
// Sample both axes instead of a fixed byte stride, which can miss whole columns.
pub fn sample(pixels: &[u8], width: usize, height: usize) -> Option<[u8; 3]> {
    if width == 0 || height == 0 || width.checked_mul(height)?.checked_mul(4)? > pixels.len() {
        return None;
    }
    let mut bins = [[0f64; 4]; 12];
    let mut opacity = 0f64;
    let (nx, ny) = (width.min(64), height.min(64));
    for iy in 0..ny {
        let y = (2 * iy + 1) * height / (2 * ny);
        for ix in 0..nx {
            let x = (2 * ix + 1) * width / (2 * nx);
            let start = (y * width + x) * 4;
            let [r, g, b, a] = std::array::from_fn(|i| pixels[start + i] as f64);
            if a == 0. { continue; }
            opacity += a;
            let high = r.max(g).max(b);
            let span = high - r.min(g).min(b);
            if span < 8. || high < 15. { continue; }
            let hue = if high == r { (g - b) / span }
                else if high == g { 2. + (b - r) / span }
                else { 4. + (r - g) / span };
            let bin = &mut bins[((hue + 6.) * 2. + 0.5) as usize % 12];
            let weight = span * span.sqrt() * a;
            bin[0] += r * weight;
            bin[1] += g * weight;
            bin[2] += b * weight;
            bin[3] += weight;
        }
    }
    if opacity == 0. { return None; }
    let mut best = &bins[0];
    for bin in &bins[1..] {
        if bin[3] > best[3] { best = bin; }
    }
    // Reject isolated compression noise. Use off-white controls even on a pitch-black cover.
    if best[3] < opacity * 0.4 { return Some([242; 3]); }
    let factor = (235. / best[0].max(best[1]).max(best[2])).max(1. / best[3]);
    Some(std::array::from_fn(|i| (best[i] * factor).round() as u8))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ignore_padding_and_distinguish_black_from_missing() {
        assert_eq!(sample(&[255,0,0,0],1,1), None);
        for v in 0..=255 {
            assert_eq!(sample(&[v,v,v,255],1,1), Some([242;3]));
        }
        assert_eq!(sample(&[0,0,0,255,255,255,255,255],2,1), Some([242;3]));
        assert_eq!(sample(&[76,76,76,255,255,0,0,0],2,1), Some([242;3]));
        assert_eq!(sample(&[1,2],20,20), None);
    }
    #[test]
    fn preserve_small_warm_patch_on_dark_cover() {
        let mut pixels = [6u8,6,6,255].repeat(4096);
        for p in pixels.chunks_exact_mut(4).skip(1000).take(200) { p.copy_from_slice(&[50,29,18,255]); }
        let [r,g,b] = sample(&pixels,64,64).unwrap();
        assert!(r > 210 && r > g && g > b);
    }
    #[test]
    fn opposing_colors_do_not_cancel_to_gray() {
        let pixels = [200,100,0,255,0,100,200,255].repeat(128);
        let [r,_,b] = sample(&pixels,16,16).unwrap();
        assert!(r.abs_diff(b) > 160);
    }
}
