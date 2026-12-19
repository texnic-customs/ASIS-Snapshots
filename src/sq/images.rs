//! Local stereo image steering. This cannot recover stems. Coherent partials
//! between a hard side and centre are selected independently in each FFT bin.
//! Add to one side only what is removed from the other, preserving the mono sum.
use crate::player::fft_in_place;
const N: usize = 512;
const H: usize = N / 2;
static HANN: std::sync::LazyLock<[f32; N]> = std::sync::LazyLock::new(|| {
    std::array::from_fn(|i| 0.5 - 0.5 * (i as f32 * std::f32::consts::TAU / N as f32).cos())
});

pub(super) struct Images {
    history: [[f32; 2]; N],
    delta: [f32; N],
    re: [f32; N],
    im: [f32; N],
    stats: [[f32; 3]; H],
    index: usize,
    age: usize,
    wet: f32,
    ramp: f32,
}
impl Images {
    pub(super) fn new(rate: f32) -> Self {
        std::sync::LazyLock::force(&HANN);
        Self {
            history: [[0.; 2]; N],
            delta: [0.; N],
            re: [0.; N],
            im: [0.; N],
            stats: [[0.; 3]; H],
            index: 0,
            age: 0,
            wet: 0.,
            ramp: 1. / (rate * 0.025).max(1.),
        }
    }
    pub(super) fn clear(&mut self) {
        self.history.fill([0.; 2]);
        self.delta.fill(0.);
        self.stats.fill([0.; 3]);
        self.index = 0;
        self.age = 0;
        self.wet = 0.;
    }
    fn analyze(&mut self, shift: [i16; 2]) {
        let w = &*HANN;
        for i in 0..N {
            let [x, y] = self.history[(self.index + i) & (N - 1)];
            self.re[i] = w[i] * x;
            self.im[i] = w[i] * y;
        }
        // Two real signals in one complex transform. No allocation or locks.
        let (re, im) = (&mut self.re, &mut self.im);
        fft_in_place(re, im);
        re[0] = 0.;
        im[0] = 0.;
        re[H] = 0.;
        im[H] = 0.;
        for k in 1..H {
            let j = N - k;
            let lr = (re[k] + re[j]) * 0.5;
            let li = (im[k] - im[j]) * 0.5;
            let rr = (im[k] + im[j]) * 0.5;
            let ri = (re[j] - re[k]) * 0.5;
            let a = lr * lr + li * li;
            let b = rr * rr + ri * ri;
            let cross = lr * rr + li * ri;
            let s = &mut self.stats[k];
            for (v, input) in s.iter_mut().zip([a, b, cross]) {
                *v = *v * 0.65 + input * 0.35;
                if v.abs() < 1e-20 {
                    *v = 0.
                }
            }
            let [al, br, ab] = *s;
            let mut gain = 0.;
            if ab > 0. && cross > 0. && a + b > 1e-10 && (a - b) * (al - br) > 0. {
                // Energy-derived pan for in-phase components. Guard both the
                // current frame and history against mono, stereo ambience,
                // anti-phase components, hard-panned sources and rapid swaps.
                let pos = (al - br).abs() / (al + br + 2. * ab);
                let now = (a - b).abs() / (a + b + 2. * cross);
                let coherence = ((ab * ab / (al * br).max(1e-20) - 0.8) * 5.).clamp(0., 1.);
                let windows = |p: f32| ((p - 0.08) / 0.34).min((0.85 - p) / 0.43).clamp(0., 1.);
                let mask = windows(pos).min(windows(now)) * coherence;
                let amount = shift[usize::from(al < br)] as f32;
                // Keep the original ±100 intact. Continue to equal channels
                // inward, or zero on the weaker channel outward.
                let transfer = if amount.abs() <= 100. {
                    0.00075 * amount
                } else {
                    let inward = (amount > 0.) == (al > br);
                    let distance = if inward { pos.min(now) } else { 1. - pos.max(now) };
                    let fraction = (amount.abs() - 100.) / (super::Adjustment::MAX_SHIFT as f32 - 100.);
                    (0.075 + fraction * (0.5 * distance - 0.075).max(0.)).copysign(amount)
                };
                gain = transfer * mask * mask * (3. - 2. * mask);
            }
            // Conjugate the symmetric correction spectrum for inverse FFT.
            re[k] = (lr + rr) * gain;
            re[j] = re[k];
            im[k] = -(li + ri) * gain;
            im[j] = -im[k];
        }
        fft_in_place(re, im);
        for i in 0..N {
            let other = w[i ^ H];
            let norm = w[i] / ((w[i] * w[i] + other * other) * N as f32);
            self.delta[(self.index + i) & (N - 1)] += re[i] * norm;
        }
    }
    pub(super) fn apply(&mut self, input: [f32; 2], shift: [i16; 2]) -> [f32; 2] {
        if shift == [0, 0] && self.wet == 0. {
            if self.age != 0 {
                self.clear()
            }
            return input;
        }
        let i = self.index;
        let [l, r] = self.history[i];
        let d = self.delta[i];
        self.history[i] = input;
        self.delta[i] = 0.;
        self.index = (i + 1) & (N - 1);
        if self.index % H == 0 {
            self.analyze(shift)
        }
        if self.age < N {
            self.age += 1;
            return input;
        }
        self.wet = if shift == [0, 0] {
            (self.wet - self.ramp).max(0.)
        } else {
            (self.wet + self.ramp).min(1.)
        };
        // Don't increase existing overload or clip either channel.
        let d = d.clamp((l - 1.).max(-1. - r).min(0.), (l + 1.).min(1. - r).max(0.));
        let dry = 1. - self.wet;
        [
            input[0] * dry + (l - d) * self.wet,
            input[1] * dry + (r + d) * self.wet,
        ]
    }
}
