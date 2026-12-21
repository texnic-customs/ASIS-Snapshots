//! Rank 12 hue families at two brightness levels, plus neutral paper.
//! Evaluate once per artwork. No model runtime, I/O or image-sized allocation.
const SIDE: usize = 48;
const WHITE: usize = 24;
const OFF_WHITE: [u8; 3] = [242; 3];

#[derive(Default, Clone, Copy)]
struct Bin {
    count: f64,
    mass: f64,
    sum: [f64; 3],
    center: f64,
    bright: f64,
}

fn quantize(x: f64) -> i32 {
    (x * 1000.0 + 0.50000001) as i32
}

fn score(f: [i32; 13]) -> i32 {
    let mut total = 0;
    for t in MODEL {
        let i = if f[t[0] as usize] <= t[1] { 2 } else { 6 };
        total += if f[t[i] as usize] <= t[i + 1] { t[i + 2] } else { t[i + 3] };
    }
    total
}

pub fn sample(pixels: &[u8], width: usize, height: usize) -> Option<[u8; 3]> {
    if width == 0 || height == 0 || width.checked_mul(height)?.checked_mul(4)? > pixels.len() {
        return None;
    }
    let mut bins = [Bin::default(); 25];
    let (nx, ny) = (width.min(SIDE), height.min(SIDE));
    let mut total = 0.0;
    let mut mean = [0.0; 3];
    let mut chroma = 0.0;
    for iy in 0..ny {
        let y = ((2 * iy + 1) as u64 * height as u64 / (2 * ny) as u64) as usize;
        for ix in 0..nx {
            let x = ((2 * ix + 1) as u64 * width as u64 / (2 * nx) as u64) as usize;
            let start = (y * width + x) * 4;
            let [r, g, b, a] = std::array::from_fn(|i| pixels[start + i] as i32);
            if a == 0 { continue; }
            let alpha = a as f64 / 255.0;
            let high = r.max(g).max(b);
            let span = high - r.min(g).min(b);
            total += alpha;
            chroma += span as f64 * alpha;
            let rgb = [r, g, b];
            for j in 0..3 { mean[j] += rgb[j] as f64 * alpha; }
            let (index, mass) = if span >= 14 && span * 7 >= high && high >= 24 {
                let hue = if high == r { g - b }
                    else if high == g { b - r + 2 * span } else { r - g + 4 * span };
                let family = ((hue * 12 + 75 * span) / (6 * span)) as usize % 12;
                (family + if high >= 155 { 12 } else { 0 }, span as f64 * alpha)
            } else if high >= 154 { (WHITE, alpha) } else { continue };
            let bin = &mut bins[index];
            bin.count += alpha;
            bin.mass += mass;
            for j in 0..3 { bin.sum[j] += rgb[j] as f64 * mass; }
            if high >= 190 { bin.bright += alpha; }
            if (2 * ix + 1).abs_diff(nx) * 5 <= 3 * nx && (2 * iy + 1).abs_diff(ny) * 5 <= 3 * ny {
                bin.center += alpha;
            }
        }
    }
    if total == 0.0 { return None; }
    let threshold = (total / 500.0).floor().max(total.min(1.0));
    let largest = bins[..WHITE].iter().map(|b| b.count).fold(0., f64::max);
    if largest < threshold || (quantize((bins[WHITE].count / total).sqrt()) >= 740
        && quantize(chroma / total / 100.) < 300 && quantize((largest / total).sqrt()) < 260) {
        return Some(OFF_WHITE);
    }
    let mean = mean.map(|v| (v / total).round());
    let mass = bins.iter().map(|b| b.mass).sum::<f64>().max(1.);
    let coverage = largest.max(bins[WHITE].count).max(1.);
    let mut vivid = [0.; 25];
    let mut colors = [OFF_WHITE; 25];
    let mut strongest = 0.0_f64;
    for i in 0..WHITE {
        let bin = bins[i];
        if bin.mass <= 0. { continue; }
        let rgb = bin.sum.map(|v| (v / bin.mass).round() as u8);
        colors[i] = rgb;
        let span = (rgb.iter().max()? - rgb.iter().min()?) as f64;
        vivid[i] = bin.count * span * span.sqrt();
        strongest = strongest.max(vivid[i]);
    }
    let mut winner = WHITE;
    let mut best = i32::MIN;
    for (i, bin) in bins.iter().enumerate() {
        if i != WHITE && bin.count < threshold { continue; }
        let rgb = colors[i];
        let high = *rgb.iter().max()? as f64;
        let span = high - *rgb.iter().min()? as f64;
        let area = bin.count / total;
        let neighbors = if i == WHITE { 0. } else {
            let base = i / 12 * 12;
            bins[base + (i + 11) % 12].count + bins[base + (i + 1) % 12].count
        };
        let contrast: f64 = (0..3).map(|j| (rgb[j] as f64 - mean[j]).abs()).sum();
        let features = [
            area.sqrt(), bin.mass / mass, bin.count / coverage, vivid[i] / strongest.max(1e-9),
            span / 255., high / 255., span / high.max(1.), bin.center / bin.count.max(1.),
            bin.bright / bin.count.max(1.), contrast / 765., (neighbors / total).sqrt(),
            if i == WHITE { chroma / total / 100. } else { 0. },
            if i == 0 || i == 12 { 1. } else { 0. },
        ].map(quantize);
        // Favour a coherent central patch over an almost tied edge colour.
        let rating = score(features) + features[0] * features[7] / 12;
        if rating > best {
            best = rating;
            winner = i;
        }
    }
    let color = colors[winner];
    let high = *color.iter().max()? as f64;
    // Keep dark pigments in substantial, saturated central regions. Tiny
    // shadow details still need a lift. Only text needs a contrast floor.
    let bin = &bins[winner];
    let span = high - *color.iter().min()? as f64;
    let area = (quantize((bin.count / total).sqrt()) as f64 / 1000.).powi(2);
    let center = quantize(bin.center / bin.count.max(1.)) as f64;
    let sat = quantize(span / high.max(1.)) as f64;
    let trust = ((area - 0.06) / 0.12).clamp(0., 1.)
        * ((center - 250.) / 210.).clamp(0., 1.)
        * ((sat - 350.) / 250.).clamp(0., 1.)
        * ((high - 42.) / 35.).clamp(0., 1.);
    let floor = (277.0 - 1.2 * high).clamp(135., 212.);
    let scale = (floor + trust * (82. - floor)).max(high) / high.max(1.);
    Some(color.map(|c| (c as f64 * scale).round() as u8))
}

// Leave sufficiently bright colours alone. Raise intensity before adding white,
// preserving red and other saturated accents. Paper text needs dark ink instead.
pub fn readable(rgb: [u8; 3], paper: bool) -> [u8; 3] {
    if rgb[0] == rgb[1] && rgb[1] == rgb[2] {
        return if paper { [89; 3] } else { OFF_WHITE };
    }
    fn luminance(c: [f64; 3]) -> f64 {
        let [r, g, b] = c.map(|v| {
            let x = v / 255.;
            if x <= 0.04045 { x / 12.92 } else { ((x + 0.055) / 1.055).powf(2.4) }
        });
        0.2126 * r + 0.7152 * g + 0.0722 * b
    }
    let c = rgb.map(f64::from);
    let lum = luminance(c);
    if paper {
        // 0.17 retains margin for rounding on a white surface.
        if lum <= 0.17 { return rgb; }
        let mut low = 0.;
        let mut high = 1.;
        for _ in 0..10 {
            let mid = (low + high) / 2.;
            if luminance(c.map(|v| v * mid)) <= 0.17 { low = mid; } else { high = mid; }
        }
        return c.map(|v| (v * low).round() as u8);
    }
    if lum >= 0.18 { return rgb; }
    let gain = 255. / c[0].max(c[1]).max(c[2]).max(1.);
    let at = |t: f64| c.map(|v| {
        let peak = v * gain;
        if t < 1. { v + (peak - v) * t } else { peak + (255. - peak) * (t - 1.) }
    });
    let (mut low, mut high) = (0., 2.);
    for _ in 0..10 {
        let mid = (low + high) / 2.;
        if luminance(at(mid)) < 0.18 { low = mid; } else { high = mid; }
    }
    at(high).map(|v| v.round() as u8)
}

// Trained on 400 choices. Each row is a depth-two tree. Add the selected
// leaf score across rows. Same integer cutoffs and weights on Android and PC.
static MODEL: &[[i32; 10]] = &[
    [1, 146, 1, 10, -15115, -1659, 1, 606, 16632, 51458],
    [1, 146, 1, 8, -14357, -1843, 1, 610, 14782, 45927],
    [1, 191, 1, 27, -10471, 1908, 12, 500, 15214, 43346],
    [1, 265, 1, 27, -9916, 2445, 12, 500, 16049, 44913],
    [1, 146, 1, 9, -12259, -1720, 1, 717, 12500, 46448],
    [1, 84, 10, 356, -8982, 2020, 1, 761, 9941, 45186],
    [1, 268, 12, 500, -5735, 9178, 12, 500, 12809, 38822],
    [1, 477, 1, 27, -7529, 3418, 9, 158, 20448, 42784],
    [1, 146, 1, 3, -11682, -1585, 6, 623, 4939, 24291],
    [1, 96, 11, 198, -3394, -15359, 1, 761, 7826, 35462],
    [1, 610, 6, 585, -4934, 7311, 9, 122, 19120, 39616],
    [1, 601, 12, 500, -3638, 10159, 10, 73, 36559, 18247],
    [1, 190, 1, 3, -10217, -1027, 6, 573, 2907, 22517],
    [1, 146, 1, 3, -9562, -1287, 6, 580, 2183, 18745],
    [1, 88, 10, 333, -5714, 2476, 12, 500, 3332, 19559],
    [1, 339, 11, 317, -917, -14036, 12, 500, 8207, 27729],
    [1, 703, 6, 574, -3616, 5517, 5, 947, 19663, 40727],
    [1, 84, 10, 375, -4899, 3685, 12, 500, 3420, 16723],
    [12, 500, 1, 925, -2342, 34447, 6, 547, -1536, 17265],
    [12, 500, 1, 601, -2935, 15484, 6, 547, -2059, 17284],
    [1, 102, 5, 774, -767, -7324, 4, 543, 3843, 18455],
    [1, 265, 10, 484, -2588, 6622, 12, 500, 4917, 20396],
    [1, 27, 9, 155, 884, -6081, 1, 610, 2524, 16473],
    [1, 27, 10, 686, -4199, 13934, 1, 924, 2779, 26434],
    [1, 601, 12, 500, -1791, 5663, 5, 382, -1484, 18519],
    [6, 594, 1, 683, -2347, 15596, 12, 500, 1774, 13255],
    [1, 45, 5, 767, -631, -7386, 10, 44, 12306, 1663],
    [6, 585, 1, 959, -2208, 26395, 3, 444, -101, 12386],
    [3, 288, 1, 402, -1642, 23277, 4, 104, -24622, 5978],
    [10, 465, 1, 601, -1692, 10069, 8, 548, 11244, -4896],
    [5, 241, 0, 279, -7748, -19436, 1, 479, 255, 10325],
    [1, 45, 9, 149, 1774, -4640, 5, 261, -12911, 3777],
    [12, 500, 5, 265, -8101, -162, 6, 547, -3187, 11933],
    [12, 500, 5, 312, -6384, -211, 6, 678, 693, 12490],
    [11, 317, 5, 241, -7694, 1085, 7, 969, -10976, 7254],
    [10, 485, 1, 340, -1547, 4967, 8, 548, 11192, -6887],
    [10, 395, 1, 950, -1757, 17058, 5, 771, 7782, -6802],
    [7, 879, 9, 68, 4781, -1664, 5, 433, -5568, 9757],
    [4, 574, 11, 417, 59, -8640, 7, 86, -13408, 10899],
    [10, 247, 1, 950, -1855, 16470, 5, 774, 5517, -6420],
    [1, 2, 2, 5, -74, -7024, 5, 265, -6488, 1511],
    [12, 500, 5, 312, -5726, -36, 4, 590, 2609, 19157],
    [12, 500, 9, 855, -905, 21437, 6, 853, 3068, 17288],
    [10, 484, 1, 454, -1086, 6021, 5, 763, 9589, -6153],
    [12, 500, 7, 957, -1541, 6783, 6, 547, -1736, 8235],
    [7, 879, 11, 317, 80, -7203, 1, 7, -1432, 10541],
    [9, 855, 5, 312, -4341, 249, 0, 0, 24777, 24777],
    [10, 484, 11, 317, -16, -6330, 8, 548, 8815, -4690],
    [1, 761, 5, 292, -5743, 9, 4, 316, 15012, 4895],
    [10, 386, 7, 309, -2992, 553, 8, 712, 5621, -7008],
    [3, 289, 2, 78, 356, -3709, 4, 104, -19469, 3819],
    [1, 3, 9, 71, 9211, -3741, 7, 879, 417, 8082],
    [5, 245, 0, 272, -4668, -12621, 8, 729, 1446, -2802],
    [10, 465, 1, 950, -844, 13441, 3, 461, 2342, 16761],
    [3, 290, 1, 285, -926, 17850, 9, 397, 1520, 17808],
    [5, 739, 10, 248, -900, 4735, 1, 481, -3218, 7196],
    [4, 574, 7, 879, -979, 4175, 2, 32, -7935, 9063],
    [5, 182, 3, 136, -6884, -23738, 5, 700, 1454, -1585],
    [5, 312, 1, 287, -2101, -15289, 5, 739, 2078, -1321],
    [10, 247, 5, 469, -4601, 1303, 5, 794, 4421, -6800],
    [7, 879, 9, 68, 4063, -1227, 0, 117, 619, 11407],
    [11, 417, 6, 204, 3748, -456, 9, 566, -3933, -7219],
    [5, 245, 0, 280, -3549, -11878, 6, 623, -117, 3455],
    [10, 395, 1, 601, -1112, 5118, 5, 771, 4602, -5137],
];

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn large_dark_center_keeps_its_pigment() {
        let mut pixels = [17,15,13,255].repeat(48 * 48);
        for (i,p) in pixels.chunks_exact_mut(4).enumerate() {
            if (12..36).contains(&(i%48)) && (12..36).contains(&(i/48)) {
                p.copy_from_slice(&[82,26,47,255]);
            }
        }
        let raw = sample(&pixels,48,48).unwrap();
        assert_eq!(raw,[82,26,47]);
        assert_ne!(raw,readable(raw,false));
    }
    #[test]
    fn accent_prefers_red_band_over_dark_background_and_white_over_sparse_print() {
        let mut dark = [13, 11, 10, 255].repeat(48 * 48);
        let mut paper = [225, 228, 230, 255].repeat(48 * 48);
        for (i,p) in dark.chunks_exact_mut(4).enumerate() {
            if (20..28).contains(&(i%48)) && (7..41).contains(&(i/48)) {
                p.copy_from_slice(&[173, 35, 21, 255]);
            }
        }
        for p in paper.chunks_exact_mut(4).skip(120).take(69) {
            p.copy_from_slice(&[33, 75, 190, 255]);
        }
        let red = sample(&dark,48,48).unwrap();
        assert_eq!(red, [173,35,21]);
        assert_eq!(readable(red,false), [225,46,27]);
        assert_eq!(sample(&paper,48,48),Some(OFF_WHITE));
        assert_eq!(readable(OFF_WHITE,true), [89;3]);
    }
    #[test]
    fn a_single_colored_pixel_does_not_override_a_gray_cover() {
        let mut pixels=[97,97,97,255].repeat(48*48);
        pixels[..4].copy_from_slice(&[255,0,0,255]);
        assert_eq!(sample(&pixels,48,48),Some(OFF_WHITE));
        assert_eq!(sample(&pixels,usize::MAX,123),None);
    }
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
