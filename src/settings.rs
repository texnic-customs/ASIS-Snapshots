//! Настройки, которые переживают перезапуск.

use std::fs;

use serde_json::{json, Value};

use crate::api;
use crate::equalizer::{self, EqSettings};
use crate::spatial::{self, EightDMode, EightDSettings};

/// Тема оформления. «Как в системе» следит за настройкой Windows.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Look {
    Dark,
    Light,
    System,
}

impl Look {
    pub const ALL: [Look; 3] = [Look::Dark, Look::Light, Look::System];

    pub fn label(self) -> &'static str {
        match self {
            Look::Dark => "Тёмная",
            Look::Light => "Светлая",
            Look::System => "Как в системе",
        }
    }

    fn code(self) -> &'static str {
        match self {
            Look::Dark => "dark",
            Look::Light => "light",
            Look::System => "system",
        }
    }
}

/// Those IDs also identify the styles in Android's progressMotion preference.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum TrackStyle {
    Comet,
    Equalizer,
    #[default]
    Ribbon,
    Orbits,
    Metronome,
    Classic,
}

impl TrackStyle {
    pub const ALL: [Self; 6] = [Self::Comet, Self::Equalizer, Self::Ribbon, Self::Orbits, Self::Metronome, Self::Classic];

    pub fn label(self) -> &'static str {
        match self {
            Self::Comet => "Комета",
            Self::Equalizer => "Эквалайзер слева",
            Self::Ribbon => "Лента",
            Self::Orbits => "Орбиты",
            Self::Metronome => "Метроном",
            Self::Classic => "Классика",
        }
    }

    fn code(self) -> &'static str {
        match self {
            Self::Comet => "comet",
            Self::Equalizer => "played",
            Self::Ribbon => "ribbon",
            Self::Orbits => "orbits",
            Self::Metronome => "metronome",
            Self::Classic => "classic",
        }
    }
}

/// Тема Tune поверх оформления: своя палитра и фон.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum Skin {
    Standard = 0,
    Aquarium = 1,
    EverythingWillFreeze = 2,
    KokouNoSousei = 4,
    NightOfKnights = 5,
    Akane = 6,
    Sakura = 7,
    Eclipse = 8,
    Winter = 9,
    Orbit = 11,
}

impl Skin {
    // Display order is independent of the persisted numeric IDs. IDs 3 and 10
    // are retired and must never select another theme in existing installs.
    pub const ALL: [Skin; 10] = [
        Skin::Standard,
        Skin::Eclipse,
        Skin::Winter,
        Skin::Orbit,
        Skin::Akane,
        Skin::Sakura,
        Skin::Aquarium,
        Skin::EverythingWillFreeze,
        Skin::KokouNoSousei,
        Skin::NightOfKnights,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Skin::Standard => "Стандартная",
            Skin::Aquarium => "Aquarium",
            Skin::EverythingWillFreeze => "EVERYTHING WILL FREEZE",
            Skin::KokouNoSousei => "Kokou no Sousei",
            Skin::NightOfKnights => "Night of Knights",
            Skin::Akane => "Аканэ Курокава",
            Skin::Sakura => "Ночная сакура",
            Skin::Eclipse => "Красная луна",
            Skin::Orbit => "Лунный кот",
            Skin::Winter => "Новый год",
        }
    }

    pub fn code(self) -> &'static str {
        match self {
            Skin::Standard => "standard",
            Skin::Aquarium => "aquarium",
            Skin::EverythingWillFreeze => "everything-will-freeze",
            Skin::KokouNoSousei => "kokou-no-sousei",
            Skin::NightOfKnights => "night-of-knights",
            Skin::Akane => "akane",
            Skin::Sakura => "sakura",
            Skin::Eclipse => "eclipse",
            Skin::Orbit => "orbit",
            Skin::Winter => "winter",
        }
    }

    pub fn has_backdrop(self) -> bool {
        self != Skin::Standard
    }

    pub fn to_u8(self) -> u8 {
        self as u8
    }

    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Skin::Aquarium,
            2 => Skin::EverythingWillFreeze,
            4 => Skin::KokouNoSousei,
            5 => Skin::NightOfKnights,
            6 => Skin::Akane,
            7 => Skin::Sakura,
            8 => Skin::Eclipse,
            11 => Skin::Orbit,
            9 => Skin::Winter,
            _ => Skin::Standard,
        }
    }
}

/// Настройки темы с фоном. Ползунки — доли от 0 до 1, в точки и яркость их переводит окно.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ThemePrefs {
    /// Видео плывёт (Aquarium); выключено — стоит один кадр.
    pub live: bool,
    /// Частицы темы: пузыри или лепестки.
    pub particles: bool,
    /// Глаза реагируют на музыку (Night of Knights).
    pub reactive: bool,
    /// Затемнение фона под текст.
    pub dim: f32,
    pub backdrop_blur: f32,
    pub panel_blur: f32,
    /// Насколько плотное стекло панелей: 0 — почти прозрачное.
    pub panel_density: f32,
}

impl ThemePrefs {
    pub fn default_for(skin: Skin) -> Self {
        match skin {
            Skin::Standard | Skin::Aquarium => ThemePrefs { live: true, particles: true, reactive: false, dim: 0.42, backdrop_blur: 0.0, panel_blur: 0.40, panel_density: 0.45 },
            Skin::EverythingWillFreeze => ThemePrefs { live: false, particles: false, reactive: false, dim: 0.44, backdrop_blur: 0.0, panel_blur: 0.28, panel_density: 0.55 },
            Skin::KokouNoSousei => ThemePrefs { live: false, particles: false, reactive: false, dim: 0.22, backdrop_blur: 0.0, panel_blur: 0.25, panel_density: 0.30 },
            Skin::Akane => ThemePrefs { live: false, particles: true, reactive: false, dim: 0.13, backdrop_blur: 0.0, panel_blur: 0.0, panel_density: 0.22 },
            Skin::Sakura => ThemePrefs { live: false, particles: true, reactive: false, dim: 0.24, backdrop_blur: 0.0, panel_blur: 0.06, panel_density: 0.36 },
            Skin::Eclipse => ThemePrefs { live: false, particles: true, reactive: false, dim: 0.10, backdrop_blur: 0.0, panel_blur: 0.10, panel_density: 0.32 },
            Skin::Orbit => ThemePrefs { live: false, particles: true, reactive: false, dim: 0.10, backdrop_blur: 0.0, panel_blur: 0.0, panel_density: 0.30 },
            Skin::Winter => ThemePrefs { live: false, particles: true, reactive: false, dim: 0.22, backdrop_blur: 0.0, panel_blur: 0.0, panel_density: 0.46 },
            Skin::NightOfKnights => ThemePrefs { live: false, particles: true, reactive: true, dim: 0.34, backdrop_blur: 0.0, panel_blur: 0.35, panel_density: 0.40 },
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct SkinPrefs {
    pub aquarium: ThemePrefs,
    pub freeze: ThemePrefs,
    pub kokou: ThemePrefs,
    pub knights: ThemePrefs,
    pub akane: ThemePrefs,
    pub sakura: ThemePrefs,
    pub eclipse: ThemePrefs,
    pub orbit: ThemePrefs,
    pub winter: ThemePrefs,
}

impl Default for SkinPrefs {
    fn default() -> Self {
        Self {
            aquarium: ThemePrefs::default_for(Skin::Aquarium),
            freeze: ThemePrefs::default_for(Skin::EverythingWillFreeze),
            kokou: ThemePrefs::default_for(Skin::KokouNoSousei),
            knights: ThemePrefs::default_for(Skin::NightOfKnights),
            akane: ThemePrefs::default_for(Skin::Akane),
            sakura: ThemePrefs::default_for(Skin::Sakura),
            eclipse: ThemePrefs::default_for(Skin::Eclipse),
            orbit: ThemePrefs::default_for(Skin::Orbit),
            winter: ThemePrefs::default_for(Skin::Winter),
        }
    }
}

impl SkinPrefs {
    pub fn get(&self, skin: Skin) -> ThemePrefs {
        match skin {
            Skin::Standard | Skin::Aquarium => self.aquarium,
            Skin::EverythingWillFreeze => self.freeze,
            Skin::KokouNoSousei => self.kokou,
            Skin::NightOfKnights => self.knights,
            Skin::Akane => self.akane,
            Skin::Sakura => self.sakura,
            Skin::Eclipse => self.eclipse,
            Skin::Orbit => self.orbit,
            Skin::Winter => self.winter,
        }
    }

    pub fn get_mut(&mut self, skin: Skin) -> &mut ThemePrefs {
        match skin {
            Skin::Standard | Skin::Aquarium => &mut self.aquarium,
            Skin::EverythingWillFreeze => &mut self.freeze,
            Skin::KokouNoSousei => &mut self.kokou,
            Skin::NightOfKnights => &mut self.knights,
            Skin::Akane => &mut self.akane,
            Skin::Sakura => &mut self.sakura,
            Skin::Eclipse => &mut self.eclipse,
            Skin::Orbit => &mut self.orbit,
            Skin::Winter => &mut self.winter,
        }
    }
}

/// Liquid Glass, как у Apple: панели — толстое стекло, края преломляют фон, по кромке блики.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct GlassPrefs {
    pub on: bool,
    pub strength: f32,
}

impl Default for GlassPrefs {
    fn default() -> Self {
        GlassPrefs { on: false, strength: 0.7 }
    }
}

/// Доля от 0 до 1 из настроек; другое — значение по умолчанию.
fn unit(v: &Value, default: f32) -> f32 {
    v.as_f64().map(|x| x as f32).filter(|x| (0.0..=1.0).contains(x)).unwrap_or(default)
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Repeat {
    Off,
    All,
    One,
}

impl Repeat {
    /// Порядок как у кнопки в оригинале.
    pub fn next(self) -> Self {
        match self {
            Repeat::Off => Repeat::All,
            Repeat::All => Repeat::One,
            Repeat::One => Repeat::Off,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Quality {
    Low,
    Normal,
    Lossless,
    PreferFlac,
    OnlyFlac,
}

impl Quality {
    pub const ALL: [Quality; 5] = [Quality::Low, Quality::Normal, Quality::Lossless, Quality::PreferFlac, Quality::OnlyFlac];

    /// Как качество называется в запросе файла.
    pub fn code(self) -> &'static str {
        match self {
            Quality::Low => "lq",
            Quality::Normal => "nq",
            Quality::Lossless => "lossless",
            Quality::PreferFlac => "flac-first",
            Quality::OnlyFlac => "flac-only",
        }
    }

    /// Подпись под качеством, как в меню оригинала.
    pub fn about(self) -> &'static str {
        match self {
            Quality::Low => "Стабильное звучание при медленном интернете",
            Quality::Normal => "Сбалансированный звук для большинства устройств",
            Quality::Lossless => "Лучший доступный звук с приоритетом замен",
            Quality::PreferFlac => "Сначала полная запись, для версии Яндекса приоритет FLAC",
            Quality::OnlyFlac => "Остановиться, если FLAC недоступен",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Quality::Low => "Экономичное",
            Quality::Normal => "Оптимальное",
            Quality::Lossless => "Максимум",
            Quality::PreferFlac => "Сначала FLAC",
            Quality::OnlyFlac => "Только FLAC",
        }
    }
}

/// Настройки волны: название группы и варианты. Первый вариант в группе значит «любое»,
/// у него нет зерна. Номера вариантов хранятся в настройках приложения.
pub const WAVE_GROUPS: [(&str, &[(&str, &str)]); 4] = [
    ("Занятие", &[("Любое", ""), ("Просыпаюсь", "activity:wake-up"), ("В дороге", "activity:road-trip"), ("Работаю", "activity:work-background"), ("Тренируюсь", "activity:workout"), ("Засыпаю", "activity:fall-asleep")]),
    ("По характеру", &[("Любое", ""), ("Любимое", "settingDiversity:favorite"), ("Незнакомое", "settingDiversity:discover"), ("Популярное", "settingDiversity:popular")]),
    ("Под настроение", &[("Любое", ""), ("Бодрое", "settingMoodEnergy:active"), ("Весёлое", "settingMoodEnergy:fun"), ("Спокойное", "settingMoodEnergy:calm"), ("Грустное", "settingMoodEnergy:sad")]),
    ("По языку", &[("Любой", ""), ("Русский", "settingLanguage:russian"), ("Иностранный", "settingLanguage:not-russian"), ("Без слов", "settingLanguage:without-words")]),
];

// Идентификаторы соответствуют сохранённому порядку, независимо от порядка кнопок.
pub const ACTIVITY: usize = 0;
pub const QUICK_WAVE: [usize; 3] = [2, 3, 1];
pub fn reset_quick_wave(tuning: &mut [usize; 4]) {
    for group in QUICK_WAVE { tuning[group] = 0; }
}

/// Зёрна выбранных настроек волны.
pub fn wave_seeds(tuning: [usize; 4]) -> Vec<String> {
    WAVE_GROUPS.iter().zip(tuning).filter_map(|((_, options), choice)| options.get(choice)).filter(|(_, seed)| !seed.is_empty()).map(|(_, seed)| seed.to_string()).collect()
}

/// Названия выбранных настроек волны.
pub fn wave_names(tuning: [usize; 4]) -> Vec<&'static str> {
    WAVE_GROUPS.iter().zip(tuning).filter_map(|((_, options), choice)| options.get(choice)).filter(|(_, seed)| !seed.is_empty()).map(|(name, _)| *name).collect()
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Settings {
    pub volume: f32,
    pub muted: bool,
    pub repeat: Repeat,
    pub shuffle: bool,
    pub quality: Quality,
    pub wave: [usize; 4],
    pub wave_mix: crate::mood::Tuning,
    pub eq: EqSettings,
    /// Плавные переходы между треками. В оригинале включены с самого начала.
    pub crossfade: bool,
    pub forward_blend: bool,
    /// Одинаковая громкость треков. В оригинале её нет, поэтому выключена.
    pub normalize: bool,
    pub pure: bool,
    /// Облегчённая версия, как в оригинале: без живого фона и тяжёлых эффектов.
    pub lite: bool,
    /// Пункт «Детям» в боковой панели.
    pub kids: bool,
    /// Пункт «Книги и подкасты» в боковой панели.
    pub books: bool,
    /// Пункт «Концерты» в боковой панели.
    pub concerts: bool,
    /// Карточки «Слов в волне» — короткие ИИ-факты о треке на экране волны.
    pub words: bool,
    /// Колесо подсказок над Моей волной.
    pub wheel: bool,
    /// Скорость подкастов и книг; музыка всегда играет как есть.
    pub speed: f32,
    pub look: Look,
    pub skin: Skin,
    pub cover_theme: bool,
    pub themes: SkinPrefs,
    pub glass: GlassPrefs,
    /// После запуска в плеере трек и очередь, что играли при выходе. Хранятся у Tune,
    /// а не на сервере: Ynison у части аккаунтов их не отдаёт.
    pub keep_track: bool,
    /// Свои загруженные треки иногда попадаются в «Моей волне», как в Tune Client.
    pub own_in_wave: bool,
    /// Удалённые Яндексом треки, которые вернул «Без цензуры», подмешиваются в волну по вкусу.
    pub restored_in_wave: bool,
    /// Без цензуры по списку FckCensor, как в Tune Client.
    pub uncensor: bool,
    /// Включён ли дополнительный каталог Tune (`tune-catalog`).
    pub catalog: bool,
    pub window: WindowPrefs,
    /// Громкость колесом мыши над плеером, как у Tune Client.
    pub volume_wheel: bool,
    /// Шаг громкости в процентах: для колеса и стрелок.
    pub volume_step: u8,
    pub track_style: TrackStyle,
    pub menu_usage: crate::track_menu::Usage,
    /// Кнопка скорости для любых треков, а не только книг и подкастов, как у Tune Client.
    pub speed_control: bool,
    /// Шаг кнопки скорости.
    pub speed_step: f32,
    /// Тон меняется вместе со скоростью: найткор и слоуд.
    pub pitch: bool,
    /// Реверб, 0–100 %: доля зала в звуке.
    pub reverb: u8,
    /// Настройки 8D звука.
    pub eight_d: EightDSettings,
    /// Откуда брать текст песен.
    pub lyrics: crate::lyrics::Sources,
    /// Размер строк текста песен.
    pub lyrics_size: u8,
}

/// Размеры текста песен на выбор.
pub const LYRICS_SIZES: [u8; 4] = [20, 26, 32, 38];

/// Шаги кнопки скорости на выбор, как у Tune Client.
pub const SPEED_STEPS: [f32; 3] = [0.05, 0.1, 0.25];
pub const SPEED_STEP_MIN: f32 = 0.01;
pub const SPEED_STEP_MAX: f32 = 0.5;
/// Пределы скорости с кнопкой для любых треков.
pub const SPEED_MIN: f32 = 0.5;
pub const SPEED_MAX: f32 = 2.0;

/// Шаги громкости на выбор, в процентах; свой — от 1 до `VOLUME_STEP_MAX`.
pub const VOLUME_STEPS: [u8; 4] = [1, 2, 5, 10];
pub const VOLUME_STEP_MAX: u8 = 25;

/// Чем рисуется окно. Меняется только перезапуском: выбирается до создания окна.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Render {
    /// Видеокарта через DirectX 12: меньше всего памяти.
    Auto,
    /// Видеокарта через Vulkan: если у DirectX 12 на этой видеокарте рябь или полосы.
    Vulkan,
    /// Процессор: без видеокарты совсем.
    Cpu,
}

impl Render {
    pub const ALL: [Render; 3] = [Render::Auto, Render::Vulkan, Render::Cpu];

    pub fn code(self) -> &'static str {
        match self {
            Render::Auto => "auto",
            Render::Vulkan => "vulkan",
            Render::Cpu => "cpu",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Render::Auto => if cfg!(windows) { "DirectX 12" } else { "Авто" },
            Render::Vulkan => "Vulkan",
            Render::Cpu => "Процессор",
        }
    }
}

/// Окно и запуск — как во вкладке «Окно» у Tune Client.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct WindowPrefs {
    /// Запускаться вместе с Windows, свёрнутым в трей.
    pub autostart: bool,
    /// Окно не появляется при обычном запуске — его открывают из трея.
    pub start_minimized: bool,
    /// Крестик прячет окно в трей, музыка играет дальше.
    pub close_to_tray: bool,
    /// «Исполнитель — трек» в заголовке окна.
    pub track_title: bool,
    /// «Исполнитель — трек» на панели задач и в Alt+Tab.
    pub track_taskbar: bool,
    /// Ссылки `yandexmusic://` («Открыть в приложении» на сайте) открывает Tune.
    pub yandex_links: bool,
    pub render: Render,
}

impl Default for WindowPrefs {
    fn default() -> Self {
        Self { autostart: false, start_minimized: false, close_to_tray: true, track_title: false, track_taskbar: false, yandex_links: false, render: Render::Auto }
    }
}

/// Скорости, как в оригинале: кнопка перебирает их по кругу.
pub const SPEEDS: [f32; 5] = [1.0, 1.25, 1.5, 1.75, 2.0];

fn parse(v: &Value) -> Settings {
    let wave_mix = crate::mood::Tuning::parse(&v["waveMix"],v["wave"][2].as_u64().unwrap_or_default() as usize);
    let mut wave = std::array::from_fn(|group| v["wave"][group].as_u64().map_or(0, |choice| choice as usize).min(WAVE_GROUPS[group].1.len() - 1));
    wave[2] = wave_mix.point.map_or(0,crate::mood::Mix::choice);
    Settings {
        volume: v["volume"].as_f64().map_or(1.0, |x| x.clamp(0.0, 1.0) as f32),
        muted: v["muted"].as_bool().unwrap_or(false),
        repeat: match v["repeat"].as_str() {
            Some("all") => Repeat::All,
            Some("one") => Repeat::One,
            _ => Repeat::Off,
        },
        shuffle: v["shuffle"].as_bool().unwrap_or(false),
        wave_mix,
        wave,
        quality: Quality::ALL.into_iter().find(|q| v["quality"].as_str() == Some(q.code())).unwrap_or(Quality::Lossless),
        eq: parse_eq(&v["equalizer"]),
        forward_blend: v["forwardBlend"].as_bool().unwrap_or(true),
        crossfade: v["crossfade"].as_bool().unwrap_or(true),
        pure: v["pure"].as_bool().unwrap_or(false),
        normalize: v["normalize"].as_bool().unwrap_or(false),
        lite: v["lite"].as_bool().unwrap_or(false),
        kids: v["kids"].as_bool().unwrap_or(true),
        books: v["books"].as_bool().unwrap_or(true),
        concerts: v["concerts"].as_bool().unwrap_or(true),
        words: v["words"].as_bool().unwrap_or(false),
        wheel: v["wheel"].as_bool().unwrap_or(true),
        speed: v["speed"].as_f64().map(|x| ((x * 100.0).round() / 100.0) as f32).filter(|x| (SPEED_MIN..=SPEED_MAX).contains(x)).unwrap_or(1.0),
        look: Look::ALL.into_iter().find(|look| v["theme"].as_str() == Some(look.code())).unwrap_or(Look::Dark),
        cover_theme:v["coverTheme"]==true,
        skin: Skin::ALL.into_iter().find(|skin| v["skin"].as_str() == Some(skin.code())).unwrap_or(Skin::Standard),
        themes: parse_themes(v),
        glass: GlassPrefs { on: v["liquidGlass"]["on"].as_bool().unwrap_or(false), strength: unit(&v["liquidGlass"]["strength"], GlassPrefs::default().strength) },
        keep_track: v["keepTrack"].as_bool().unwrap_or(true),
        uncensor: v["uncensor"].as_bool().unwrap_or(true),
        catalog: v["catalog"].as_bool().unwrap_or(true),
        own_in_wave: v["ownInWave"].as_bool().unwrap_or(true),
        restored_in_wave: v["restoredInWave"].as_bool().unwrap_or(true),
        volume_wheel: v["volumeWheel"].as_bool().unwrap_or(true),
        speed_control: v["speedControl"].as_bool().unwrap_or(false),
        speed_step: v["speedStep"].as_f64().map(|x| ((x * 100.0).round() / 100.0) as f32).filter(|x| (SPEED_STEP_MIN..=SPEED_STEP_MAX).contains(x)).unwrap_or(0.25),
        pitch: v["pitchWithSpeed"].as_bool().unwrap_or(false),
        reverb: v["reverb"].as_u64().map_or(0, |x| x.min(100) as u8),
        eight_d: parse_eight_d(&v["eightD"]),
        lyrics: {
            let base = crate::lyrics::Sources::default();
            let l = &v["lyrics"];
            // Older clients saved the complete factory preset even if the
            // settings pane was never opened. Only migrate that exact preset.
            let legacy = json!({"enabled":false,"always":false,"lrclib":true,"netease":true,"neteaseFirst":false});
            if *l == legacy { base } else { crate::lyrics::Sources {
                enabled: l["enabled"].as_bool().unwrap_or(base.enabled),
                voice: l["voice"].as_bool().unwrap_or(true),
                always: l["always"].as_bool().unwrap_or(base.always),
                lrclib: l["lrclib"].as_bool().unwrap_or(base.lrclib),
                netease: l["netease"].as_bool().unwrap_or(base.netease),
                mogtext: l["mogtext"].as_bool().unwrap_or(base.mogtext),
                netease_first: l["neteaseFirst"].as_bool().unwrap_or(base.netease_first),
            } }
        },
        lyrics_size: v["lyricsSize"].as_u64().map(|x| x as u8).filter(|x| LYRICS_SIZES.contains(x)).unwrap_or(26),
        volume_step: v["volumeStep"].as_u64().map(|step| step as u8).filter(|step| (1..=VOLUME_STEP_MAX).contains(step)).unwrap_or(5),
        track_style: TrackStyle::ALL.into_iter().find(|style| v["progressMotion"].as_str() == Some(style.code())).unwrap_or_default(),
        menu_usage: crate::track_menu::Usage::load(&v["trackMenuCounts"]),
        window: {
            let base = WindowPrefs::default();
            let w = &v["window"];
            WindowPrefs {
                autostart: w["autostart"].as_bool().unwrap_or(base.autostart),
                start_minimized: w["startMinimized"].as_bool().unwrap_or(base.start_minimized),
                close_to_tray: w["closeToTray"].as_bool().unwrap_or(base.close_to_tray),
                // Ключ новый: прежний «trackTitle» был включён по умолчанию, а у Tune Client трека в
                // заголовке нет — старое значение не переносится.
                track_title: w["trackInTitle"].as_bool().unwrap_or(base.track_title),
                track_taskbar: w["trackInTaskbar"].as_bool().unwrap_or(base.track_taskbar),
                yandex_links: w["yandexLinks"].as_bool().unwrap_or(base.yandex_links),
                render: Render::ALL.into_iter().find(|render| w["render"].as_str() == Some(render.code())).unwrap_or(base.render),
            }
        },
    }
}

fn parse_theme(v: &Value, skin: Skin) -> ThemePrefs {
    let d = ThemePrefs::default_for(skin);
    ThemePrefs {
        live: d.live,
        particles: v["particles"].as_bool().unwrap_or(d.particles),
        reactive: v["reactive"].as_bool().unwrap_or(d.reactive),
        dim: unit(&v["dim"], d.dim),
        backdrop_blur: unit(&v["backdropBlur"], d.backdrop_blur),
        panel_blur: unit(&v["panelBlur"], d.panel_blur),
        panel_density: unit(&v["panelDensity"], d.panel_density),
    }
}

fn parse_themes(v: &Value) -> SkinPrefs {
    let aq = &v["aquarium"];
    let aq_d = ThemePrefs::default_for(Skin::Aquarium);
    let t = &v["themes"];
    SkinPrefs {
        aquarium: ThemePrefs {
            live: aq["live"].as_bool().or(v["liveBackdrop"].as_bool()).unwrap_or(aq_d.live),
            particles: aq["bubbles"].as_bool().or(aq["particles"].as_bool()).unwrap_or(aq_d.particles),
            reactive: aq_d.reactive,
            dim: unit(&aq["dim"], aq_d.dim),
            backdrop_blur: unit(&aq["backdropBlur"], aq_d.backdrop_blur),
            panel_blur: unit(&aq["panelBlur"], aq_d.panel_blur),
            panel_density: unit(&aq["panelDensity"], aq_d.panel_density),
        },
        freeze: parse_theme(&t[Skin::EverythingWillFreeze.code()], Skin::EverythingWillFreeze),
        kokou: parse_theme(&t[Skin::KokouNoSousei.code()], Skin::KokouNoSousei),
        knights: parse_theme(&t[Skin::NightOfKnights.code()], Skin::NightOfKnights),
        akane: parse_theme(&t[Skin::Akane.code()], Skin::Akane),
        sakura: parse_theme(&t[Skin::Sakura.code()], Skin::Sakura),
        eclipse: parse_theme(&t[Skin::Eclipse.code()], Skin::Eclipse),
        orbit: parse_theme(&t[Skin::Orbit.code()], Skin::Orbit),
        winter: parse_theme(&t[Skin::Winter.code()], Skin::Winter),
    }
}

fn theme_json(p: ThemePrefs) -> Value {
    json!({ "particles": p.particles, "reactive": p.reactive, "dim": p.dim, "backdropBlur": p.backdrop_blur, "panelBlur": p.panel_blur, "panelDensity": p.panel_density })
}

fn parse_eq(v: &Value) -> EqSettings {
    let base = EqSettings::default();
    let limit = equalizer::GAIN_LIMIT as f64;
    EqSettings {
        enabled: v["enabled"].as_bool().unwrap_or(base.enabled),
        preset: v["preset"].as_u64().map_or(base.preset, |preset| (preset as usize).min(equalizer::PRESETS.len() - 1)),
        preamp: v["preamp"].as_f64().map_or(base.preamp, |x| x.clamp(equalizer::PREAMP_MIN as f64, equalizer::PREAMP_MAX as f64) as f32),
        gains: std::array::from_fn(|band| v["gains"][band].as_f64().map_or(0.0, |x| x.clamp(-limit, limit) as f32)),
    }
}

fn parse_eight_d(v: &Value) -> EightDSettings {
    let base = EightDSettings::default();
    EightDSettings {
        enabled: v["enabled"].as_bool().unwrap_or(base.enabled),
        mode: v["mode"].as_str().map_or(base.mode, EightDMode::from_code),
        period: v["period"].as_f64().map_or(base.period, |x| (x as f32).clamp(spatial::PERIOD_MIN, spatial::PERIOD_MAX)),
        smoothness: unit(&v["smoothness"], base.smoothness),
        depth: unit(&v["depth"], base.depth),
        sensitivity: v["sensitivity"].as_f64().map_or(base.sensitivity, |x| (x as f32).clamp(spatial::SENSITIVITY_MIN, spatial::SENSITIVITY_MAX)),
    }
}

pub fn load() -> Settings {
    let text = fs::read(api::config_dir().join("settings.json")).unwrap_or_default();
    parse(&serde_json::from_slice(&text).unwrap_or(Value::Null))
}

/// Настройка не стоит того, чтобы мешать музыке: ошибку записи не показываем.
pub fn save(settings: Settings) {
    let value = as_json(settings);
    let dir = api::config_dir();
    if fs::create_dir_all(&dir).is_ok() {
        let _ = fs::write(dir.join("settings.json"), value.to_string());
    }
}

fn as_json(settings: Settings) -> Value {
    let repeat = match settings.repeat {
        Repeat::Off => "off",
        Repeat::All => "all",
        Repeat::One => "one",
    };
    let eq = settings.eq;
    let equalizer = json!({ "enabled": eq.enabled, "preset": eq.preset, "preamp": eq.preamp, "gains": eq.gains });
    let l = settings.lyrics;
    let lyrics = json!({ "defaultsVersion": 2, "voice": l.voice, "enabled": l.enabled, "always": l.always, "lrclib": l.lrclib, "netease": l.netease, "neteaseFirst": l.netease_first, "mogtext": l.mogtext });
    let w = settings.window;
    let window = json!({ "autostart": w.autostart, "startMinimized": w.start_minimized, "closeToTray": w.close_to_tray, "trackInTitle": w.track_title, "trackInTaskbar": w.track_taskbar, "yandexLinks": w.yandex_links, "render": w.render.code() });
    let s8 = settings.eight_d;
    let eight_d = json!({ "enabled": s8.enabled, "mode": s8.mode.code(), "period": s8.period, "smoothness": s8.smoothness, "depth": s8.depth, "sensitivity": s8.sensitivity });
    let aq = settings.themes.aquarium;
    let themes = json!({
        Skin::EverythingWillFreeze.code(): theme_json(settings.themes.freeze),
        Skin::KokouNoSousei.code(): theme_json(settings.themes.kokou),
        Skin::NightOfKnights.code(): theme_json(settings.themes.knights),
        Skin::Akane.code(): theme_json(settings.themes.akane),
        Skin::Sakura.code(): theme_json(settings.themes.sakura),
        Skin::Eclipse.code(): theme_json(settings.themes.eclipse),
        Skin::Orbit.code(): theme_json(settings.themes.orbit),
        Skin::Winter.code(): theme_json(settings.themes.winter),
    });
    let mut value = json!({ "volume": settings.volume, "muted": settings.muted, "repeat": repeat, "shuffle": settings.shuffle, "quality": settings.quality.code(), "wave": settings.wave, "waveMix": settings.wave_mix.as_json(), "equalizer": equalizer, "crossfade": settings.crossfade, "normalize": settings.normalize, "pure": settings.pure, "lite": settings.lite, "kids": settings.kids, "books": settings.books, "concerts": settings.concerts, "words": settings.words, "wheel": settings.wheel, "speed": settings.speed, "theme": settings.look.code(), "skin": settings.skin.code(), "coverTheme": settings.cover_theme, "aquarium": { "live": aq.live, "bubbles": aq.particles, "dim": aq.dim, "backdropBlur": aq.backdrop_blur, "panelBlur": aq.panel_blur, "panelDensity": aq.panel_density }, "themes": themes, "liquidGlass": { "on": settings.glass.on, "strength": settings.glass.strength }, "keepTrack": settings.keep_track, "uncensor": settings.uncensor, "catalog": settings.catalog, "ownInWave": settings.own_in_wave, "restoredInWave": settings.restored_in_wave, "window": window, "volumeWheel": settings.volume_wheel, "volumeStep": settings.volume_step, "progressMotion": settings.track_style.code(), "trackMenuCounts": settings.menu_usage.0, "speedControl": settings.speed_control, "speedStep": settings.speed_step, "pitchWithSpeed": settings.pitch, "reverb": settings.reverb, "eightD": eight_d, "lyrics": lyrics, "lyricsSize": settings.lyrics_size });
    value["forwardBlend"] = Value::Bool(settings.forward_blend);
    value
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn forward_blend_is_independent_of_automatic_fades() {
        for forward in [true, false] {
            for automatic in [false, true] {
                let loaded = parse(&as_json(parse(&json!({"forwardBlend":forward,"crossfade":automatic}))));
                assert_eq!((loaded.forward_blend,loaded.crossfade),(forward,automatic));
            }
        }
        assert!(parse(&json!({})).forward_blend);
    }

    #[test]
    fn wave_mood_does_not_replace_language_activity_or_diversity() {
        let old=parse(&json!({"wave":[1,2,4,3]}));
        assert_eq!(old.wave_mix.point,crate::mood::Mix::from_choice(4));
        assert_eq!(old.wave,[1,2,4,3]);
        let mut v=as_json(old);
        v["waveMix"]=json!({"x":2999,"y":6777});
        let mut edited=parse(&v);
        assert_eq!(edited.wave,[1,2,0,3]);
        edited.wave_mix.sessions.advance(edited.wave_mix.point.unwrap());
        let saved=as_json(edited);
        assert_eq!(saved["waveMix"]["x"],2999);
        assert_eq!(saved["waveMix"]["y"],6777);
        assert_eq!(parse(&saved).wave_mix,edited.wave_mix);
        assert_eq!(parse(&saved).wave,[1,2,0,3]);
    }

    #[test]
    fn track_styles_roundtrip_and_old_settings_keep_comet() {
        for style in TrackStyle::ALL {
            let mut settings = parse(&json!({"volume": 0.25}));
            settings.track_style = style;
            let saved = as_json(settings);
            assert_eq!(saved["progressMotion"], style.code());
            assert_eq!(parse(&saved).track_style, style);
            assert_eq!(parse(&saved).volume, 0.25);
        }
        for bad in [Value::Null, json!({}), json!({"progressMotion": false}), json!({"progressMotion": "x"})] {
            assert_eq!(parse(&bad).track_style, TrackStyle::Ribbon);
        }
    }

    #[test]
    fn menu_usage_is_local_and_round_trips_without_track_metadata() {
        use crate::track_menu::Action;
        let mut s = parse(&json!({"trackMenuCounts":[-1]}));
        assert_eq!(s.menu_usage, Default::default());
        s.menu_usage.record(Action::Next);
        let json = as_json(s);
        assert_eq!(json["trackMenuCounts"][Action::Next as usize], 1);
        assert_eq!(parse(&json).menu_usage, s.menu_usage);
    }

    #[test]
    fn lyric_preset_migration_is_one_time_and_does_not_opt_in_to_netease() {
        let mut config = json!({"lyrics":{"enabled":false,"always":false,"lrclib":true,"netease":true,"neteaseFirst":false}});
        let mut settings = parse(&config);
        assert!(settings.lyrics.enabled && settings.lyrics.lrclib && !settings.lyrics.netease);
        assert!(!settings.lyrics.mogtext);
        assert!(!parse(&json!({"lyrics":{"enabled":true,"mogtext":"true"}})).lyrics.mogtext);
        config["lyrics"]["lrclib"] = json!(false);
        assert!(!parse(&config).lyrics.enabled);
        assert!(settings.lyrics.voice);
        settings.lyrics.voice = false;
        settings.lyrics.enabled = false;
        settings.lyrics.netease = true;
        settings.lyrics.mogtext = true;
        assert_eq!(parse(&as_json(settings)).lyrics, settings.lyrics);
    }

    #[test]
    fn catalog_order_preserves_skin_ids_and_retired_skins_fall_back_to_standard() {
        assert_eq!(Skin::ALL.map(Skin::to_u8), [0, 8, 9, 11, 6, 7, 1, 2, 4, 5]);
        assert_eq!(Skin::Sakura.label(), "Ночная сакура");
        for old_id in [3, 10, u8::MAX] {
            assert_eq!(Skin::from_u8(old_id), Skin::Standard);
        }
        let old = parse(&json!({
            "skin": "retired-skin",
            "themes": {"retired-skin": {"dim": 0.9}, "eclipse": {"dim": 0.4, "panelBlur": 0.0}}
        }));
        assert_eq!(old.skin, Skin::Standard);
        assert!(!old.cover_theme);
        assert!(parse(&json!({"coverTheme":true})).cover_theme);
        let saved = as_json(old);
        assert_eq!(saved["skin"], "standard");
        assert!(saved["themes"].get("retired-skin").is_none());
        let restored = parse(&saved);
        assert_eq!(restored.themes.eclipse.dim, 0.4);
        assert_eq!(restored.themes.eclipse.panel_blur, 0.0);
    }

    #[test]
    fn track_facts_are_optional_and_survive_restarts() {
        assert!(!parse(&Value::Null).words);
        for enabled in [true, false] {
            let old = parse(&json!({"words": enabled, "wheel": !enabled}));
            let saved = parse(&as_json(old));
            assert_eq!((saved.words, saved.wheel), (enabled, !enabled));
        }
    }

    #[test]
    fn reads_saved_and_broken_values() {
        let saved = parse(&json!({ "volume": 0.25, "muted": true, "repeat": "one", "shuffle": true, "quality": "lossless", "normalize": true }));
        assert_eq!(saved, Settings { volume: 0.25, muted: true, repeat: Repeat::One, shuffle: true, wave: [0; 4], wave_mix: Default::default(), quality: Quality::Lossless, eq: EqSettings::default(), crossfade: true, forward_blend: true, normalize: true, pure:false, lite: false, kids: true, books: true, concerts: true, words: false, wheel: true, speed: 1.0, look: Look::Dark, skin: Skin::Standard, cover_theme:false, themes: SkinPrefs::default(), glass: GlassPrefs::default(), keep_track: true, uncensor: true, catalog: true, own_in_wave: true, restored_in_wave: true, window: WindowPrefs::default(), volume_wheel: true, volume_step: 5, track_style: TrackStyle::Ribbon, menu_usage: Default::default(), speed_control: false, speed_step: 0.25, pitch: false, reverb: 0, eight_d: EightDSettings::default(), lyrics: crate::lyrics::Sources::default(), lyrics_size: 26 });
        let empty = parse(&Value::Null);
        assert_eq!(empty, Settings { volume: 1.0, muted: false, repeat: Repeat::Off, shuffle: false, wave: [0; 4], wave_mix: Default::default(), quality: Quality::Lossless, eq: EqSettings::default(), crossfade: true, forward_blend: true, normalize: false, pure:false, lite: false, kids: true, books: true, concerts: true, words: false, wheel: true, speed: 1.0, look: Look::Dark, skin: Skin::Standard, cover_theme:false, themes: SkinPrefs::default(), glass: GlassPrefs::default(), keep_track: true, uncensor: true, catalog: true, own_in_wave: true, restored_in_wave: true, window: WindowPrefs::default(), volume_wheel: true, volume_step: 5, track_style: TrackStyle::Ribbon, menu_usage: Default::default(), speed_control: false, speed_step: 0.25, pitch: false, reverb: 0, eight_d: EightDSettings::default(), lyrics: crate::lyrics::Sources::default(), lyrics_size: 26 });
        assert_eq!(parse(&json!({"volume": 0.8})).volume, 0.8);
        assert_eq!(parse(&json!({"volume": 0})).volume, 0.0);
        assert!(!parse(&json!({ "catalog": false })).catalog);
        let eight_d = parse(&json!({ "eightD": { "enabled": true, "mode": "beats", "period": 12.0, "smoothness": 0.4, "depth": 0.9, "sensitivity": 0.8 } })).eight_d;
        assert_eq!(eight_d, EightDSettings { enabled: true, mode: EightDMode::Beats, period: 12.0, smoothness: 0.4, depth: 0.9, sensitivity: 0.8 });
        assert!(!parse(&json!({ "crossfade": false })).crossfade);
        assert!(!parse(&json!({ "kids": false })).kids);
        assert!(!parse(&json!({ "books": false })).books && !parse(&json!({ "concerts": false })).concerts);
        assert!(!parse(&json!({ "keepTrack": false })).keep_track);
        assert_eq!((parse(&json!({ "volumeStep": 2 })).volume_step, parse(&json!({ "volumeStep": 7 })).volume_step, parse(&json!({ "volumeStep": 40 })).volume_step), (2, 7, 5));
        let window = parse(&json!({ "window": { "autostart": true, "closeToTray": false } })).window;
        assert_eq!(window, WindowPrefs { autostart: true, start_minimized: false, close_to_tray: false, track_title: false, track_taskbar: false, yandex_links: false, render: Render::Auto });
        assert_eq!(parse(&json!({ "window": { "render": "vulkan" } })).window.render, Render::Vulkan);
        assert_eq!(parse(&json!({ "window": { "render": "opengl" } })).window.render, Render::Auto);
        assert!(!parse(&json!({ "words": false })).words);
        assert_eq!((parse(&json!({ "theme": "system" })).look, parse(&json!({ "theme": "pink" })).look), (Look::System, Look::Dark));
        assert_eq!((parse(&json!({ "speed": 1.5 })).speed, parse(&json!({ "speed": 7 })).speed, parse(&json!({ "speed": 0.75 })).speed), (1.5, 1.0, 0.75));
        assert_eq!((parse(&json!({ "reverb": 250 })).reverb, parse(&json!({ "speedStep": 0.1 })).speed_step, parse(&json!({ "speedStep": 3 })).speed_step), (100, 0.1, 0.25));
        assert_eq!(parse(&json!({ "speedStep": 0.05000000074505806 })).speed_step, 0.05);
        let eq = parse(&json!({ "equalizer": { "enabled": true, "preset": 14, "preamp": 9, "gains": [40, -3.5] } })).eq;
        assert_eq!((eq.enabled, eq.preset, eq.preamp, eq.gains[0], eq.gains[1], eq.gains[2]), (true, 14, 1.5, 12.0, -3.5, 0.0));
        assert_eq!(parse(&json!({ "volume": 7 })).volume, 1.0);
        for skin in Skin::ALL {
            assert_eq!(parse(&json!({ "skin": skin.code() })).skin, skin);
            assert_eq!(Skin::from_u8(skin.to_u8()), skin);
        }
        let legacy_aq = parse(&json!({ "aquarium": { "live": false, "bubbles": false, "dim": 0.7, "panelDensity": 0.8 } })).themes.aquarium;
        assert_eq!((legacy_aq.live, legacy_aq.particles, legacy_aq.dim, legacy_aq.panel_density), (false, false, 0.7, 0.8));
        let mut themes = parse(&json!({"skin":"akane","themes":{"akane":{"particles":false},"sakura":{"dim":0.65}}})).themes;
        assert!(!themes.get(Skin::Akane).particles);
        assert!(themes.get(Skin::Eclipse).particles);
        assert!(themes.get(Skin::Winter).particles);
        assert_eq!(themes.get(Skin::Sakura).dim, 0.65);
        themes.get_mut(Skin::Sakura).particles = false;
        assert_eq!(theme_json(themes.get(Skin::Sakura))["particles"],false);
        assert_eq!(Skin::from_u8(5),Skin::NightOfKnights);
        let nok = parse(&json!({ "skin": "night-of-knights", "themes": { "night-of-knights": { "particles": false, "reactive": false, "dim": 0.5, "backdropBlur": 0.2, "panelBlur": 0.6, "panelDensity": 0.7 } } }));
        assert_eq!(nok.skin, Skin::NightOfKnights);
        assert_eq!(nok.themes.knights, ThemePrefs { live: false, particles: false, reactive: false, dim: 0.5, backdrop_blur: 0.2, panel_blur: 0.6, panel_density: 0.7 });
    }
}
