//! Темы Tune: свой вид поверх обычного — палитра, фон окна, стекло и эффекты.
//!
//! Видео темы Aquarium (20 МБ) в программу не вшито: при первом включении копируется
//! из папки Tune Client или скачивается из репозитория тем. Пока видео нет или живой фон
//! выключен, на фоне стоит первый кадр — он вшит, как и фоны остальных тем.

use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use iced::widget::image;
use iced::Color;

use crate::settings::Skin;
use crate::video::{Particles, StaticFrame};

const VIDEO_URL: &str = "https://raw.githubusercontent.com/tune-music/next-music-themes/main/themes/Aquarium/assets/bg.mp4";
/// Короче — файл недокачан.
const VIDEO_MIN: u64 = 1024 * 1024;
const DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(600);

const AQUARIUM_BYTES: &[u8] = include_bytes!("../assets/aquarium-poster.jpg");
const FREEZE_BYTES: &[u8] = include_bytes!("../assets/themes/everything-will-freeze.jpg");
const AERO_BYTES: &[u8] = include_bytes!("../assets/themes/frutiger-aero.jpg");
const KOKOU_BYTES: &[u8] = include_bytes!("../assets/themes/kokou-no-sousei.jpg");
const AKANE_BYTES: &[u8] = include_bytes!("../assets/themes/akane.png");
const SAKURA_BYTES: &[u8] = include_bytes!("../assets/themes/sakura.png");
const ECLIPSE_BYTES: &[u8] = include_bytes!("../assets/themes/eclipse.png");
const LANTERN_BYTES: &[u8] = include_bytes!("../assets/themes/lantern.png");
const ORBIT_BYTES: &[u8] = include_bytes!("../assets/themes/orbit.png");
const WINTER_BYTES: &[u8] = include_bytes!("../assets/themes/winter.png");
const KNIGHTS_BYTES: &[u8] = include_bytes!("../assets/themes/night-of-knights.jpg");
const KNIGHTS_EYES_BYTES: &[u8] = include_bytes!("../assets/themes/night-of-knights-eyes.png");

/// Характеристики темы для фона, стекла и карточки в «Кастомизации».
#[derive(Clone, Copy, Debug)]
pub struct Spec {
    pub about: &'static str,
    pub focus: (f32, f32),
    pub saturation: f32,
    pub contrast: f32,
    pub vignette_center: (f32, f32),
    pub vignette_edge: f32,
    pub dim_color: Color,
    pub panel_color: Color,
    pub panel_preview_alpha: f32,
    pub glass_glow: [f32; 3],
    pub aero_sheen: f32,
    pub particles: Particles,
    pub eyes_reactive: bool,
    pub has_live_video: bool,
    pub particles_label: &'static str,
    pub particles_about: &'static str,
}

pub fn spec(skin: Skin) -> Spec {
    match skin {
        Skin::Standard => Spec {
            about: "Как в Яндекс Музыке: тёмная, светлая или как в системе",
            focus: (0.5, 0.5),
            saturation: 1.0,
            contrast: 1.0,
            vignette_center: (0.5, 0.5),
            vignette_edge: 0.0,
            dim_color: Color::BLACK,
            panel_color: Color::BLACK,
            panel_preview_alpha: 1.0,
            glass_glow: [1.0, 1.0, 1.0],
            aero_sheen: 0.0,
            particles: Particles::None,
            eyes_reactive: false,
            has_live_video: false,
            particles_label: "",
            particles_about: "",
        },
        Skin::Aquarium => Spec {
            about: "Живой аквариум с обложки sqwore, бирюзовое стекло и пузыри",
            focus: (0.4, 0.5),
            saturation: 0.8,
            contrast: 1.05,
            vignette_center: (0.45, 0.35),
            vignette_edge: 0.35,
            dim_color: Color::from_rgb8(3, 30, 40),
            panel_color: Color::from_rgb8(6, 46, 58),
            panel_preview_alpha: 0.55,
            glass_glow: [0.55, 0.97, 0.91],
            aero_sheen: 0.0,
            particles: Particles::Bubbles { color: [0.63, 1.0, 0.94], count: 14.0 },
            eyes_reactive: false,
            has_live_video: true,
            particles_label: "Пузыри",
            particles_about: "Медленно поднимаются по фону",
        },
        Skin::EverythingWillFreeze => Spec {
            about: "Чёрно-белый монохром с матовым стеклом и строгим контрастом",
            focus: (0.5, 0.42),
            saturation: 0.0,
            contrast: 1.12,
            vignette_center: (0.5, 0.42),
            vignette_edge: 0.42,
            dim_color: Color::from_rgb8(8, 8, 8),
            panel_color: Color::from_rgb8(10, 10, 10),
            panel_preview_alpha: 0.72,
            glass_glow: [0.92, 0.92, 0.92],
            aero_sheen: 0.0,
            particles: Particles::None,
            eyes_reactive: false,
            has_live_video: false,
            particles_label: "",
            particles_about: "",
        },
        Skin::FrutigerAero => Spec {
            about: "Голубое небо, зелёные холмы, глянец Windows 7 и воздушные пузыри",
            focus: (0.72, 0.85),
            saturation: 1.1,
            contrast: 1.02,
            vignette_center: (0.7, 0.2),
            vignette_edge: 0.18,
            dim_color: Color::from_rgb8(6, 48, 96),
            panel_color: Color::from_rgb8(12, 70, 130),
            panel_preview_alpha: 0.34,
            glass_glow: [0.49, 0.83, 1.0],
            aero_sheen: 1.0,
            particles: Particles::Bubbles { color: [0.63, 0.88, 1.0], count: 14.0 },
            eyes_reactive: false,
            has_live_video: false,
            particles_label: "Пузыри",
            particles_about: "Медленно поднимаются по небу Aero",
        },
        Skin::KokouNoSousei => Spec {
            about: "Холодное кристальное стекло, дымка и прозрачные панели",
            focus: (0.5, 0.38),
            saturation: 0.95,
            contrast: 1.06,
            vignette_center: (0.5, 0.4),
            vignette_edge: 0.35,
            dim_color: Color::from_rgb8(11, 12, 17),
            panel_color: Color::from_rgb8(14, 17, 26),
            panel_preview_alpha: 0.42,
            glass_glow: [0.74, 0.80, 0.85],
            aero_sheen: 0.0,
            particles: Particles::None,
            eyes_reactive: false,
            has_live_video: false,
            particles_label: "",
            particles_about: "",
        },
        Skin::Akane => Spec {
            about: "«Звёздное дитя» · Аканэ в свете софитов и розовый акцент",
            focus: (0.73, 0.34), saturation: 1.03, contrast: 1.02,
            vignette_center: (0.73, 0.35), vignette_edge: 0.29,
            dim_color: Color::from_rgb8(7, 7, 28), panel_color: Color::from_rgb8(12, 11, 35),
            panel_preview_alpha: 0.28, glass_glow: [0.73, 0.46, 0.84],
            particles: Particles::Sakura, particles_label: "Лепестки сакуры",
            particles_about: "Розовые лепестки на фоне плеера",
            ..spec(Skin::Standard)
        },
        Skin::Sakura => Spec {
            about: "Последняя электричка, огни у реки и цветущая сакура",
            focus: (0.68, 0.45), saturation: 1.02, contrast: 1.02,
            vignette_center: (0.70, 0.36), vignette_edge: 0.28,
            dim_color: Color::from_rgb8(20, 10, 28), panel_color: Color::from_rgb8(30, 16, 34),
            panel_preview_alpha: 0.30, glass_glow: [1.0, 0.58, 0.71],
            particles: Particles::Sakura, particles_label: "Лепестки сакуры",
            particles_about: "Лепестки подхватывает вечерний ветер",
            ..spec(Skin::Standard)
        },
        Skin::Lantern => Spec {
            about: "Отражения тёплых огней после дождя",
            focus:(0.64,0.20),
            glass_glow: [1., 0.65, 0.42],
            ..spec(Skin::Eclipse)
        },
        Skin::Orbit => Spec {
            about: "Тихая ночь в лунном свете",
            focus:(0.50,0.40),
            glass_glow: [1., 0.81, 0.47],
            ..spec(Skin::Eclipse)
        },
        Skin::Eclipse => Spec {
            about: "Чёрное небо, малиновая корона и мерцающие звёзды",
            focus: (0.55, 0.16), saturation: 1.0, contrast: 1.02,
            vignette_center: (0.72, 0.46), vignette_edge: 0.18,
            dim_color: Color::from_rgb8(9, 2, 8), panel_color: Color::from_rgb8(12, 6, 13),
            panel_preview_alpha: 0.30, glass_glow: [1.0, 0.19, 0.48],
            particles: Particles::Stars, particles_label: "Звёзды",
            particles_about: "Мягкое мерцание на тёмных участках фона",
            ..spec(Skin::Standard)
        },
        Skin::Winter => Spec {
            about: "Северное сияние, ёлка в огнях и снег над горным озером",
            focus: (0.66, 0.43), saturation: 1.0, contrast: 1.0,
            vignette_center: (0.64, 0.44), vignette_edge: 0.24,
            dim_color: Color::from_rgb8(5, 15, 33), panel_color: Color::from_rgb8(7, 22, 39),
            panel_preview_alpha: 0.42, glass_glow: [0.28, 0.80, 0.94],
            particles: Particles::Snow, particles_label: "Снегопад",
            particles_about: "Два слоя снежинок плавно движутся с ветром",
            ..spec(Skin::Standard)
        },
        Skin::NightOfKnights => Spec {
            about: "Сакуя под луной: алые лепестки, стекло и глаза, горящие под музыку",
            focus: (0.75, 0.25),
            saturation: 1.05,
            contrast: 1.06,
            vignette_center: (0.7, 0.3),
            vignette_edge: 0.45,
            dim_color: Color::from_rgb8(4, 6, 18),
            panel_color: Color::from_rgb8(12, 18, 48),
            panel_preview_alpha: 0.46,
            glass_glow: [1.0, 0.30, 0.44],
            aero_sheen: 0.0,
            particles: Particles::Petals { count: 18.0 },
            eyes_reactive: true,
            has_live_video: false,
            particles_label: "Лепестки",
            particles_about: "Алые лепестки плавно падают по экрану",
        },
    }
}

pub fn video_path() -> PathBuf {
    crate::api::data_dir().join("themes").join("aquarium").join("bg.mp4")
}

/// Видео уже на диске.
pub fn video_ready() -> bool {
    fs::metadata(video_path()).is_ok_and(|meta| meta.len() >= VIDEO_MIN)
}

/// Кладёт видео темы на диск: из папки Tune Client или из сети. Блокирует: зовётся в фоне.
pub fn ensure_video() -> Result<PathBuf, String> {
    let path = video_path();
    if video_ready() {
        return Ok(path);
    }
    let dir = path.parent().ok_or("Нет папки темы")?;
    fs::create_dir_all(dir).map_err(|e| format!("Не удалось создать папку темы: {e}"))?;
    let part = path.with_extension("part");
    let client = std::env::var_os("APPDATA").map(|appdata| PathBuf::from(appdata).join("dev.tune.music").join("addons").join("Aquarium").join("assets").join("bg.mp4"));
    let copied = client.filter(|source| fs::metadata(source).is_ok_and(|meta| meta.len() >= VIDEO_MIN)).is_some_and(|source| fs::copy(source, &part).is_ok());
    if !copied {
        download(&part)?;
    }
    if fs::metadata(&part).map_or(0, |meta| meta.len()) < VIDEO_MIN {
        let _ = fs::remove_file(&part);
        return Err("Видео темы скачалось не целиком".to_string());
    }
    fs::rename(&part, &path).map_err(|e| format!("Не удалось сохранить видео темы: {e}"))?;
    Ok(path)
}

fn download(part: &std::path::Path) -> Result<(), String> {
    let agent: ureq::Agent = ureq::Agent::config_builder().timeout_global(Some(DOWNLOAD_TIMEOUT)).build().into();
    let response = agent.get(VIDEO_URL).header("User-Agent", "TuneNative").call().map_err(|e| format!("Видео темы не скачалось: {e}"))?;
    let mut body = response.into_body();
    let mut reader = body.as_reader();
    let mut file = File::create(part).map_err(|e| e.to_string())?;
    let mut buffer = vec![0u8; 256 * 1024];
    loop {
        let n = reader.read(&mut buffer).map_err(|e| format!("Видео темы не скачалось: {e}"))?;
        if n == 0 {
            return Ok(());
        }
        file.write_all(&buffer[..n]).map_err(|e| e.to_string())?;
    }
}

/// Картинка темы для запасного фона.
// Landscape canvas shared by the GPU, fallback and thumbnail. The portrait
// artwork sits on a soft extension of its own edges, without stretching subjects.
fn landscape(skin: Skin) -> Option<&'static ::image::RgbaImage> {
    use ::image::imageops::{resize,blur,FilterType};
    type Cache=OnceLock<::image::RgbaImage>;
    static CAT:Cache=Cache::new();
    static RAIN:Cache=Cache::new();
    static MOON:Cache=Cache::new();
    let (cache,src,start,height,center)=match skin {
        Skin::Orbit => (&CAT,ORBIT_BYTES,0,770,0.52),
        Skin::Eclipse => (&MOON,ECLIPSE_BYTES,0,790,0.56),
        Skin::Lantern => (&RAIN,LANTERN_BYTES,0,875,0.64),
        _=>return None,
    };
    Some(cache.get_or_init(||{
        let img=::image::load_from_memory(src).unwrap();
        let crop=img.crop_imm(0,start,img.width(),height).to_rgba8();
        let small=blur(&resize(&crop,128,72,FilterType::Triangle),6.0);
        let width=height*16/9;
        let mut canvas=resize(&small,width,height,FilterType::Triangle);
        let left=((width-crop.width()) as f32*center) as u32;
        for (x,y,p) in crop.enumerate_pixels(){
            let alpha=(x.min(crop.width()-1-x) as f32/110.).min(1.);
            let base=canvas.get_pixel_mut(left+x,y);
            for k in 0..3{base[k]=(base[k] as f32*(1.-alpha)+p[k] as f32*alpha).round() as u8;}
        }
        canvas
    }))
}

pub fn poster(skin: Skin) -> Option<image::Handle> {
    static AQUARIUM: OnceLock<image::Handle> = OnceLock::new();
    static FREEZE: OnceLock<image::Handle> = OnceLock::new();
    static AERO: OnceLock<image::Handle> = OnceLock::new();
    static KOKOU: OnceLock<image::Handle> = OnceLock::new();
    static KNIGHTS: OnceLock<image::Handle> = OnceLock::new();
    static AKANE: OnceLock<image::Handle> = OnceLock::new();
    static SAKURA: OnceLock<image::Handle> = OnceLock::new();
    static ECLIPSE: OnceLock<image::Handle> = OnceLock::new();
    static LANTERN: OnceLock<image::Handle> = OnceLock::new();
    static ORBIT: OnceLock<image::Handle> = OnceLock::new();
    static WINTER: OnceLock<image::Handle> = OnceLock::new();
    if let Some(pic)=landscape(skin){
        let cache=match skin{Skin::Orbit=>&ORBIT,Skin::Lantern=>&LANTERN,_=>&ECLIPSE};
        return Some(cache.get_or_init(|| image::Handle::from_rgba(pic.width(),pic.height(),pic.as_raw().clone())).clone());
    }
    match skin {
        Skin::Standard => None,
        Skin::Aquarium => Some(AQUARIUM.get_or_init(|| image::Handle::from_bytes(AQUARIUM_BYTES)).clone()),
        Skin::EverythingWillFreeze => Some(FREEZE.get_or_init(|| image::Handle::from_bytes(FREEZE_BYTES)).clone()),
        Skin::FrutigerAero => Some(AERO.get_or_init(|| image::Handle::from_bytes(AERO_BYTES)).clone()),
        Skin::KokouNoSousei => Some(KOKOU.get_or_init(|| image::Handle::from_bytes(KOKOU_BYTES)).clone()),
        Skin::NightOfKnights => Some(KNIGHTS.get_or_init(|| image::Handle::from_bytes(KNIGHTS_BYTES)).clone()),
        Skin::Akane => Some(AKANE.get_or_init(|| image::Handle::from_bytes(AKANE_BYTES)).clone()),
        Skin::Sakura => Some(SAKURA.get_or_init(|| image::Handle::from_bytes(SAKURA_BYTES)).clone()),
        Skin::Eclipse => Some(ECLIPSE.get_or_init(|| image::Handle::from_bytes(ECLIPSE_BYTES)).clone()),
        Skin::Lantern => Some(LANTERN.get_or_init(|| image::Handle::from_bytes(LANTERN_BYTES)).clone()),
        Skin::Orbit => Some(ORBIT.get_or_init(|| image::Handle::from_bytes(ORBIT_BYTES)).clone()),
        Skin::Winter => Some(WINTER.get_or_init(|| image::Handle::from_bytes(WINTER_BYTES)).clone()),
    }
}

fn decode_preview(bytes: &[u8]) -> image::Handle {
    let img = ::image::load_from_memory(bytes).expect("встроенный фон темы читается");
    let small = img.resize(360, 360, ::image::imageops::FilterType::Triangle).to_rgba8();
    let (w, h) = small.dimensions();
    image::Handle::from_rgba(w, h, small.into_raw())
}

/// Уменьшенная миниатюра для карточек в «Кастомизации», чтобы не тратить видеопамять на полные фоны.
pub fn preview(skin: Skin) -> Option<image::Handle> {
    static AQUARIUM: OnceLock<image::Handle> = OnceLock::new();
    static FREEZE: OnceLock<image::Handle> = OnceLock::new();
    static AERO: OnceLock<image::Handle> = OnceLock::new();
    static KOKOU: OnceLock<image::Handle> = OnceLock::new();
    static KNIGHTS: OnceLock<image::Handle> = OnceLock::new();
    static AKANE: OnceLock<image::Handle> = OnceLock::new();
    static SAKURA: OnceLock<image::Handle> = OnceLock::new();
    static ECLIPSE: OnceLock<image::Handle> = OnceLock::new();
    static LANTERN: OnceLock<image::Handle> = OnceLock::new();
    static ORBIT: OnceLock<image::Handle> = OnceLock::new();
    static WINTER: OnceLock<image::Handle> = OnceLock::new();
    if let Some(pic)=landscape(skin){
        let cache=match skin{Skin::Orbit=>&ORBIT,Skin::Lantern=>&LANTERN,_=>&ECLIPSE};
        return Some(cache.get_or_init(|| {let scaled=::image::imageops::resize(pic,360,203,::image::imageops::FilterType::Triangle);image::Handle::from_rgba(360,203,scaled.into_raw())}).clone());
    }
    match skin {
        Skin::Standard => None,
        Skin::Aquarium => Some(AQUARIUM.get_or_init(|| decode_preview(AQUARIUM_BYTES)).clone()),
        Skin::EverythingWillFreeze => Some(FREEZE.get_or_init(|| decode_preview(FREEZE_BYTES)).clone()),
        Skin::FrutigerAero => Some(AERO.get_or_init(|| decode_preview(AERO_BYTES)).clone()),
        Skin::KokouNoSousei => Some(KOKOU.get_or_init(|| decode_preview(KOKOU_BYTES)).clone()),
        Skin::NightOfKnights => Some(KNIGHTS.get_or_init(|| decode_preview(KNIGHTS_BYTES)).clone()),
        Skin::Akane => Some(AKANE.get_or_init(|| decode_preview(AKANE_BYTES)).clone()),
        Skin::Sakura => Some(SAKURA.get_or_init(|| decode_preview(SAKURA_BYTES)).clone()),
        Skin::Eclipse => Some(ECLIPSE.get_or_init(|| decode_preview(ECLIPSE_BYTES)).clone()),
        Skin::Lantern => Some(LANTERN.get_or_init(|| decode_preview(LANTERN_BYTES)).clone()),
        Skin::Orbit => Some(ORBIT.get_or_init(|| decode_preview(ORBIT_BYTES)).clone()),
        Skin::Winter => Some(WINTER.get_or_init(|| decode_preview(WINTER_BYTES)).clone()),
    }
}

fn decode_frame(bytes: &[u8], mask_bytes: Option<&[u8]>) -> Arc<StaticFrame> {
    let rgba = ::image::load_from_memory(bytes).expect("встроенный фон темы читается").to_rgba8();
    let (width, height) = rgba.dimensions();
    let mut pixels = rgba.into_raw();
    if let Some(mask) = mask_bytes {
        let mask_rgba = ::image::load_from_memory(mask).expect("маска глаз темы читается").to_rgba8();
        if mask_rgba.dimensions() == (width, height) {
            let mask_raw = mask_rgba.into_raw();
            for (dst, src) in pixels.chunks_exact_mut(4).zip(mask_raw.chunks_exact(4)) {
                dst[3] = src[3];
            }
        }
    } else {
        for px in pixels.chunks_exact_mut(4) {
            px[3] = 0;
        }
    }
    Arc::new(StaticFrame { width, height, pixels })
}

/// Раскодированный кадр темы для шейдера (фон и размытие/преломление стекла).
pub fn backdrop_frame(skin: Skin) -> Option<Arc<StaticFrame>> {
    static AQUARIUM: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static FREEZE: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static AERO: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static KOKOU: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static KNIGHTS: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static AKANE: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static SAKURA: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static ECLIPSE: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static LANTERN: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static ORBIT: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    static WINTER: OnceLock<Arc<StaticFrame>> = OnceLock::new();
    if let Some(pic)=landscape(skin){
        let cache=match skin{Skin::Orbit=>&ORBIT,Skin::Lantern=>&LANTERN,_=>&ECLIPSE};
        return Some(cache.get_or_init(|| {let mut pixels=pic.as_raw().clone();for p in pixels.chunks_exact_mut(4){p[3]=0;}Arc::new(StaticFrame{width:pic.width(),height:pic.height(),pixels})}).clone());
    }
    match skin {
        Skin::Standard => None,
        Skin::Aquarium => Some(AQUARIUM.get_or_init(|| decode_frame(AQUARIUM_BYTES, None)).clone()),
        Skin::EverythingWillFreeze => Some(FREEZE.get_or_init(|| decode_frame(FREEZE_BYTES, None)).clone()),
        Skin::FrutigerAero => Some(AERO.get_or_init(|| decode_frame(AERO_BYTES, None)).clone()),
        Skin::KokouNoSousei => Some(KOKOU.get_or_init(|| decode_frame(KOKOU_BYTES, None)).clone()),
        Skin::NightOfKnights => Some(KNIGHTS.get_or_init(|| decode_frame(KNIGHTS_BYTES, Some(KNIGHTS_EYES_BYTES))).clone()),
        Skin::Akane => Some(AKANE.get_or_init(|| decode_frame(AKANE_BYTES, None)).clone()),
        Skin::Sakura => Some(SAKURA.get_or_init(|| decode_frame(SAKURA_BYTES, None)).clone()),
        Skin::Eclipse => Some(ECLIPSE.get_or_init(|| decode_frame(ECLIPSE_BYTES, None)).clone()),
        Skin::Lantern => Some(LANTERN.get_or_init(|| decode_frame(LANTERN_BYTES, None)).clone()),
        Skin::Orbit => Some(ORBIT.get_or_init(|| decode_frame(ORBIT_BYTES, None)).clone()),
        Skin::Winter => Some(WINTER.get_or_init(|| decode_frame(WINTER_BYTES, None)).clone()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn embedded_theme_assets_decode_and_knights_has_eyes_mask() {
        assert!(poster(Skin::Standard).is_none());
        assert!(preview(Skin::Standard).is_none());
        assert!(backdrop_frame(Skin::Standard).is_none());
        for skin in Skin::ALL.into_iter().filter(|s| s.has_backdrop()) {
            assert!(poster(skin).is_some(), "missing poster for {skin:?}");
            assert!(preview(skin).is_some(), "missing preview for {skin:?}");
            let frame = backdrop_frame(skin).expect("missing backdrop frame");
            assert!(frame.width > 0 && frame.height > 0);
            assert_eq!(frame.pixels.len(), (frame.width * frame.height * 4) as usize);
        }
        let knights = backdrop_frame(Skin::NightOfKnights).unwrap();
        let eye_pixels = knights.pixels.chunks_exact(4).filter(|px| px[3] > 10).count();
        assert!(eye_pixels > 500, "expected eye mask alpha pixels, got {eye_pixels}");
    }
}
