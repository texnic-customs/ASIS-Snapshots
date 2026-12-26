#![cfg_attr(all(windows,not(debug_assertions)), windows_subsystem = "windows")]

#[cfg(target_os = "linux")]
mod linux;
#[cfg(target_os = "linux")]
use linux::{caption,protocol,tray,set_autostart,local_today,system_light,open_in_browser,wait_for_exit};
mod volume_scale;
mod cover_fetch;
mod frame_budget;
mod mood;
mod song_match;
mod api;
mod hires;
mod studio;
mod studio_grant;
mod sq;
mod sq_archive;
mod artist_wave;
mod album_wave;
mod anim;
mod audio_profile;
mod clips;
mod concerts;
mod sync;
mod video;
mod ynison;
mod discord;
#[path = "keyboard/mod.rs"]
mod keylight;
#[cfg(windows)]
mod shell;
#[cfg(windows)]
mod tray;
mod uncensor;
mod export;
mod skin;
mod update;
mod everywhere;
#[cfg(windows)]
mod placement;
mod taste;
#[cfg(windows)]
mod protocol;
#[cfg(windows)]
mod dpi;
#[cfg(windows)]
mod caption;
#[cfg_attr(target_os="linux",path="linux/pipe.rs")]
mod pipe;
mod glow;
mod login;
mod lyrics;
mod lyric_pane;
mod manual_lyrics;
mod personal_song;
mod song_editor;
mod library_mp3;
mod library_editor;
mod legal;
mod bridge;
mod smart_wave;
mod audio_pin;
mod library;
mod source_plan;
mod traffic;
mod wave_calibration;
mod rhythm;
mod media;
#[cfg_attr(target_os="linux",path="linux/heaac.rs")]
mod heaac;
mod player;
mod speech;
mod dj;
mod monitor;
mod seek;
mod queue_order;
mod wave_home;
use wave_home::{WaveLayout, WaveViewport, sidebar_width};
mod wave_return;
mod track_menu;
mod session;
mod sharing;
mod crossfade;
mod fit;
mod offline;
mod download_queue;
mod shortcuts;
mod stretch;
use fit::{fit, fit_row};
#[cfg_attr(target_os="linux",path="linux/pick.rs")]
mod pick;
mod equalizer;
mod reverb;
mod spatial;
mod settings;
mod stations;
mod editions;
mod settings_find;
mod cover_accent;
mod ui;
mod vibe;
mod wheel;

use std::cell::RefCell;
use std::collections::{HashMap, HashSet, VecDeque};
use std::future::Future;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::ops::Range;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use iced::futures::channel::{mpsc, oneshot};
use iced::widget::text::Wrapping;
use iced::keyboard;
use iced::widget::{button, canvas, column, container, image, mouse_area, operation, pick_list, responsive, row, scrollable, slider, stack, text, text_input, tooltip, vertical_slider, Id, Space};
use anim::{hover_line, reveal, smooth, Fade};
use glow::{glow, shine};
use iced::{event, mouse, time, window, Alignment, Event, Element, Length, Padding, Size, Subscription, Task};

use api::discography::{self, Kind as ReleaseKind};
use api::{Album, AlbumKind, Artist, Card, Found, Home, HomeBlock, HomeItem, Pin, PinRef, PinTarget, Playlist, Profile, Source, Track, Wave, NEED_LOGIN};
use media::Media;
use player::Player;
use raw_window_handle::RawWindowHandle;
use settings::{GlassPrefs, Look, Quality, Repeat, Settings, Skin, SkinPrefs};

/// Шаг перерисовки, пока идёт клип и больше ничего не движется.
const CLIP_FRAME: Duration = Duration::from_micros(16_667);
/// Экран загрузки: держится не меньше, чтобы не мигнуть, не дольше, если сеть молчит, и уходит плавно.
const SPLASH_MIN: Duration = Duration::from_millis(600);
const SPLASH_MAX: Duration = Duration::from_secs(10);
const SPLASH_FADE: Duration = Duration::from_millis(350);
const SPLASH_BAR: f32 = 180.0;
const TICK: Duration = Duration::from_millis(500);
const TICK_HIDDEN: Duration = Duration::from_secs(1);
const CROSS_TICK: Duration = Duration::from_millis(50);
const COVER: f32 = 40.0;
const BAR_COVER: f32 = 52.0;
const OPEN_PLAYER_HINT: &str = "Развернуть плеер на всё окно";
/// Не скачавшуюся обложку просим снова через столько.
const COVER_RETRY: Duration = Duration::from_secs(20);
const BAR_HEIGHT: f32 = 68.0;
const SEEK_HEIGHT: f32 = 20.0;
const TRACK_SEEK_HEIGHT: f32 = 24.0;
/// Кнопки трекбара: ширина с полями и расстояние между ними.
const BAR_MODE: f32 = 38.0;
const BAR_SIDE: f32 = 38.0;
const BAR_TOGGLE: f32 = 40.0;
const BAR_GAP: f32 = 14.0;
/// Сколько места нужно названию рядом с обложкой. Меньше — оно уезжает в строку сверху.
const BAR_TITLE_ROOM: f32 = 150.0;
/// Верхняя строка трекбара с названием: высота, размер текста и время выезда.
const BAR_TOP_LINE: f32 = 24.0;
const BAR_TOP_SIZE: f32 = 14.0;
/// Громкость в верхней строке узкого трекбара: значок и ползунок.
const BAR_TOP_VOLUME_ICON: f32 = 16.0;
const BAR_TOP_SLIDER: f32 = 90.0;
const BAR_TOP_FADE: f32 = 0.2;
const BAR_TOOL: f32 = 30.0;
/// Кнопка скорости шире значков: в ней «1,75×».
const SPEED_TOOL: f32 = 52.0;
const BAR_VOLUME_ICON: f32 = 32.0;
const BAR_SLIDER_MIN: f32 = 30.0;
const BAR_SLIDER_MAX: f32 = 110.0;
const CARD: f32 = 190.0;
const CARD_PAD: f32 = 8.0;
const CARD_GAP: f32 = 4.0;
/// Волна: что занято по высоте кроме обложки, пределы обложки и ширина подписей под ней.
const WAVE_COVER_MIN: f32 = 140.0;
const WAVE_COLUMN: f32 = 560.0;
/// Обложка играющего трека в волне крупнее, чем в списках.
const WAVE_BIG: &str = "wave-big:";
/// За сколько секунд проявляется загруженная обложка.
const COVER_FADE: f32 = 0.25;
const MENU_WIDTH: f32 = 314.0;
const MENU_ITEM: f32 = 40.0;
const NOTICE_TIME: Duration = Duration::from_secs(4);
/// Сколько видно уведомление о громкости или скорости.
const QUICK_NOTICE_TIME: Duration = Duration::from_millis(1200);
/// Сколько пикселей прокрутки — один щелчок колеса. Колесо проходит через плавную прокрутку
/// (`anim::smooth`): она дробит щелчок на порции ровно на столько пикселей.
const WHEEL_PIXELS: f32 = anim::WHEEL_STEP;
/// Через сколько после наведения появляется подсказка у кнопки.
const HINT_DELAY: Duration = Duration::from_millis(600);
/// Сколько держится уведомление об удалении с кнопкой отмены.
const UNDO_TIME: Duration = Duration::from_secs(5);

/// Где курсор и какого размера окно. Меняются постоянно, поэтому не идут через сообщения:
/// иначе интерфейс перестраивался бы от каждого движения мыши.
static CURSOR: Mutex<(f32, f32)> = Mutex::new((0.0, 0.0));
/// Окно должно появиться при запуске (не свёрнутым в трей): его показывает `placement`.
static START_VISIBLE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);
static WINDOW: Mutex<(f32, f32)> = Mutex::new((1280.0, 820.0));
const PIN_COVER_PREFIX: &str = "pin:";
const AVATAR_COVER: &str = "avatar";
const AVATAR_SIZE: f32 = 42.0;
const ACCOUNT_AVATAR: f32 = 72.0;
const ACCOUNT_LINK: &str = "https://id.yandex.ru/";
const PLUS_LINK: &str = "https://plus.yandex.ru/my";
/// Самое низкое окно: ниже не помещаются боковая панель и плеер.
const MIN_HEIGHT: f32 = 600.0;
const LIKE: f32 = 32.0;
/// Постоянное место под полосу прокрутки: колонка времени не прыгает на коротких списках.
const SCROLLBAR: f32 = 14.0;
const SEARCH_INPUT: &str = "search";
const FILTER_INPUT: &str = "filter";
const FILTER_WIDTH: f32 = 240.0;
const FILTER_WIDTH_SMALL: f32 = 180.0;
/// Уже этого заголовку нужно больше места, и поле поиска становится короче.
const FILTER_WIDE: f32 = 800.0;
const COVER_WORKERS: usize = 6;

// Reserve one worker for player art across all lists. Idle workers exit.
#[derive(Default)]
struct CoverJobs {
    waiting:VecDeque<Box<dyn FnOnce()+Send>>,
    running:usize,
}
fn queue_cover(priority:bool,job:impl FnOnce()+Send+'static){
    static JOBS:std::sync::OnceLock<Mutex<CoverJobs>>=std::sync::OnceLock::new();
    let pool=JOBS.get_or_init(Default::default);
    let mut jobs=pool.lock().unwrap();
    if priority {jobs.waiting.push_front(Box::new(job));}
    else {jobs.waiting.push_back(Box::new(job));}
    if jobs.running>=COVER_WORKERS-usize::from(!priority){return}
    jobs.running+=1;
    drop(jobs);
    std::thread::spawn(move||loop{
        let mut jobs=pool.lock().unwrap();
        let Some(next)=jobs.waiting.pop_front() else{jobs.running-=1;break};
        drop(jobs);
        next();
    });
}
const LIKES_PAGE: usize = 100;
/// Сколько треков до конца очереди оставить, прежде чем просить у волны новые.
const WAVE_MARGIN: usize = 2;
const WAVE_HISTORY: usize = 50;
/// Сколько сбойных треков подряд пропустить, прежде чем остановиться: сеть могла пропасть.
/// Сколько сбойных треков подряд пропускается, как в оригинале (`ErrorAutoSkipPlugin`).
const MAX_FAILURES: u32 = 10;
/// Высота строки трека. Одинаковая у всех: по ней считается, какие строки видны.
const ROW: f32 = 58.0;
/// Выравнивание громкости: цель в LUFS, как у большинства стримингов, и потолок пика в dBTP.
const LOUDNESS_TARGET: f32 = -14.0;
const LOUDNESS_PEAK: f32 = -1.0;
/// Полоса у края списка, где перетаскивание само прокручивает его, и скорость у самого края.
const DRAG_EDGE: f32 = 64.0;
/// Сверху списки начинаются под заголовком страницы.
const DRAG_EDGE_TOP: f32 = 180.0;
const DRAG_SCROLL_SPEED: f32 = 900.0;
/// Как часто сверяется тема Windows, когда выбрано «Как в системе».
const SYSTEM_LOOK_CHECK: Duration = Duration::from_secs(2);
/// Повторная проверка после старта.
const UPDATE_EVERY: Duration = Duration::from_secs(6 * 3600);
/// Сколько треков «Знакомо вам» видно на странице исполнителя; играют все.
const FAMILIAR_SHOWN: usize = 5;
/// Заголовок дня и заголовок блока «откуда слушали» в истории.
const HISTORY_DAY: f32 = 64.0;
const HISTORY_HEAD: f32 = 40.0;
/// Сколько строк держать готовыми за краем экрана.
const ROW_MARGIN: usize = 6;
const LIST: &str = "list";
const WAVE_SCROLL: &str = "wave-home";
const WAVE_QUEUE: &str = "wave-up-next";
/// Ширина окна настроек волны.
const TUNE_WIDTH: f32 = 560.0;
/// Страница текста: размер строк и как быстро она догоняет звучащую строку.
/// Насколько текст песни всплывает при открытии и уходит вниз при закрытии, как у Tune Client.
const LYRICS_RISE: f32 = 16.0;
/// Сколько длится закрытие текста.
const LYRICS_CLOSE: f32 = 0.25;
/// Как часто запоминать место в треке.
const SESSION_SAVE: Duration = Duration::from_secs(10);
/// Шаг перемотки и громкости с клавиатуры.
const SEEK_STEP: f32 = 5.0;
/// Сколько других альбомов исполнителя показать под альбомом.
const ALBUM_OTHERS: usize = 8;
const DIALOG_INPUT: &str = "dialog";
const DIALOG_WIDTH: f32 = 400.0;
/// Окно Моей волны на двоих с тремя кнопками.
const VIBE_DIALOG_WIDE: f32 = 540.0;
/// Сколько окна остаётся вокруг сведений о треке.
const INFO_MARGIN: f32 = 80.0;
/// Сколько последних треков показать в истории.
const HISTORY_LIMIT: usize = 200;
/// Сколько подсказок колеса видно сразу: о них Яндекс узнаёт как о показанных.
const WHEEL_SEEN: usize = 8;
/// На сколько шагов колесо может убежать вперёд от видимого.
const WHEEL_RUN: f32 = 8.0;
/// Высота свёрнутой карточки «Слов в волне»: столько места оставлено под неё заранее.
const WORD_SLOT: f32 = 158.0;
/// За сколько секунд проявляются стрелка колеса и карточка «Слов в волне».
const APPEAR: f32 = 0.35;
/// За сколько секунд раскрывается рассказ «Слов в волне» и сколько места под строкой «Свернуть».
const WORD_GROW_TIME: f32 = 0.32;
/// Высота строки с оценками внизу карточки.
const WORD_ACTIONS: f32 = 36.0;
/// Обложки подсказок колеса.
const WHEEL_COVER: &str = "wheel:";
/// Обложки Моих волн на двоих.
const VIBE_COVER: &str = "vibe:";
/// Размытые обложки подсказок колеса и сила размытия.
const WHEEL_BLUR: &str = "wheel-blur:";
const WHEEL_BLUR_SIGMA: f32 = 7.0;
/// К скольким трекам волны вперёд просить карточки «Слов в волне».
const WORDS_AHEAD: usize = 10;
/// Ширина карточки «Слов в волне».
const WORD_WIDTH: f32 = 560.0;
/// Что пишет оригинал, пока готовит рассказ к карточке.
const WORD_LOADING: [&str; 5] = ["Изучаю звучание", "Настраиваюсь", "Собираю интересное силой ИИ", "Читаю про артиста", "Ловлю ритм"];
/// Сколько последних треков очереди отдать Яндексу, продолжая волну, как оригинал.
const WAVE_CLONE_QUEUE: usize = 100;
/// Качество, в котором Яндекс отдаёт отрывки трейлера.
const SMART_PREVIEW: &str = "smart_preview";
/// Фильтр над списком показывается, если в нём столько треков; всего фильтров не больше стольких.
const CHIP_TRACKS: usize = 8;
const CHIPS_MAX: usize = 7;
/// Сколько плейлистов видно в меню трека без прокрутки.
const MENU_LISTS: usize = 8;
/// Плейлист «Мне нравится»: его нельзя ни менять, ни удалять как обычный.
const FAVORITES_KIND: &str = "3";
/// Сколько исполнителей проверить, когда страницу ищем по имени.
const ARTIST_SEARCH: u32 = 5;
/// Длительность появления страницы и выезда очереди, в секундах.
const PAGE_FADE: f32 = 0.26;
/// На сколько точек новая страница сдвинута в начале появления.
const PAGE_SHIFT: f32 = 22.0;
const UNAVAILABLE: &str = "Трек недоступен для прослушивания";
/// Подписи и обложка недоступного трека.
const UNAVAILABLE_COVER: f32 = 0.35;
/// Как часто во время звучания уходит промежуточный отчёт о прослушивании.
const LISTEN_REPORT: f32 = 30.0;
/// За сколько секунд проявляется содержимое другой вкладки.
const AREA_FADE: f32 = 0.2;
/// Смена трека в Моей волне.
const TRACK_FADE: f32 = 0.3;
/// Появление и исчезновение меню, окон и уведомлений, в секундах.
const POPUP_OPEN: f32 = 0.16;
const POPUP_CLOSE: f32 = 0.1;
const DIALOG_OPEN: f32 = 0.2;
/// Плеер на всё окно: место под шапку, название, перемотку и кнопки; предел обложки; насколько темнеет цвет фона.
const FULL_CHROME: f32 = 330.0;
/// Высота ползунков эквалайзера.
const EQ_HEIGHT: f32 = 150.0;
/// Эквалайзер из трекбара: ширина и высота окна, высота ползунков в нём.
const EQ_POPUP_WIDTH: f32 = 520.0;
const EQ_POPUP_SLIDER: f32 = 120.0;
const FULL_COVER_MAX: f32 = 560.0;
const FULL_TINT: f32 = 0.55;
/// Как быстро фон перетекает в цвет обложки нового трека: чем больше, тем короче переход.
const FULL_TINT_SPEED: f32 = 5.0;
/// Живой фон: как быстро он оживает и замирает, как быстро уровни подхватывают удар и
/// отпускают его и во сколько раз усилить басы, середину и верха, чтобы громкая музыка была около 1.
const VIBE_EASE: f32 = 2.0;
const VIBE_ATTACK: f32 = 18.0;
const VIBE_RELEASE: f32 = 4.0;
const VIBE_BOOST: [f32; 3] = [2.5, 8.0, 20.0];
const DIALOG_CLOSE: f32 = 0.13;
/// За сколько секунд плеер на всё окно выезжает и уезжает.
const FULL_OPEN: f32 = 0.32;
const FULL_CLOSE: f32 = 0.24;
const NOTICE_OPEN: f32 = 0.22;
const NOTICE_CLOSE: f32 = 0.18;
/// Сколько времени самое большее учитывает один кадр: первый кадр страницы бывает долгим.
const FRAME_LIMIT: f32 = 0.05;
/// Самая длинная подпись волны.
const WAVE_LABEL: usize = 56;
const WAVE_CARD: &str = "wave:";
/// Сколько треков показать в блоке главной.
const HOME_TRACKS: usize = 5;
/// Сколько места занимает карточка вместе с отступами.
const CARD_SLOT: f32 = CARD + CARD_PAD * 2.0 + CARD_GAP;
/// Ширина содержимого, на которой нижний плеер отказывается от лишнего.
/// Уже этой ширины в строке трека нет места для длительности.
const TRACK_TIME_WIDTH: f32 = 520.0;
/// Место под значок «E» после названия: сам значок и отступ.
const EXPLICIT_RESERVE: f32 = 22.0;
/// Место под значок Плюса после названия.
const PLUS_RESERVE: f32 = 46.0;
/// Как часто без сети проверять, не вернулась ли она.
const ONLINE_CHECK: Duration = Duration::from_secs(10);
/// Как часто сверять «Мне нравится» с Яндексом: лайки с других устройств.
const SYNC_EVERY: Duration = Duration::from_secs(30);
const SYNC_HIDDEN: Duration = Duration::from_secs(120);
/// Альбомы, исполнители и плейлисты ревизий не знают: их перечитываем реже, раз в столько сверок.
const SYNC_PAGES_EVERY: u32 = 10;
/// Место под «123 трека» после названия плейлиста.
const PLAYLIST_COUNT_RESERVE: f32 = 110.0;
/// Ширина колонки времени: у музыки «03:25», у выпусков «осталось 1:47:20».
const TIME_WIDTH: f32 = 72.0;
const TIME_WIDTH_EPISODE: f32 = 150.0;
/// От этой ширины коллекция показывает треки в две колонки.
const COLLECTION_COLUMNS: f32 = 860.0;
/// Сколько раз сами повторяем загрузку аккаунта (через 2, 4, 8… секунд).
const ACCOUNT_TRIES: u32 = 6;
/// С какой ширины основной части ссылки коллекции помещаются в строку с заголовком.
const COLLECTION_HEADER: f32 = 880.0;
const PAGE_COVER_SMALL: f32 = 120.0;
const PAGE_COVER_WIDTH: f32 = 640.0;
/// Сколько результатов просить: на вкладке «Всё» и на отдельной вкладке.
const SEARCH_ALL: u32 = 30;
const SEARCH_TAB: u32 = 100;
/// Сколько треков показать на вкладке «Всё», а карточек — в блоках коллекции.
const SEARCH_ALL_TRACKS: usize = 5;
/// Пауза после нажатия клавиши, прежде чем искать.
const SEARCH_DELAY: Duration = Duration::from_millis(350);
/// Высота шапки альбома и исполнителя: альбом считает видимые строки с её учётом.
const PAGE_HEADER: f32 = 240.0;

fn disc_header_height(disk: usize) -> f32 {
    if disk == 1 { 40.0 } else { 52.0 }
}

fn linked_track_offset(id: &str, tracks: &[Track], volumes: &[usize]) -> Option<f32> {
    let index = tracks.iter().position(|track| track.id == id && !track.ugc)?;
    let mut above = PAGE_HEADER + index as f32 * ROW;
    if volumes.len() > 1 {
        let mut left = index;
        for (disk, size) in volumes.iter().enumerate() {
            above += disc_header_height(disk + 1);
            if left < *size { break; }
            left -= size;
        }
    }
    // Сохраняем одну соседнюю строку сверху, даже в невысоком окне.
    Some((above - ROW).max(0.0))
}
/// Отступ внутри шапки: обложка не прилипает к краю цветного фона.
const PAGE_HEADER_PAD: f32 = 20.0;
const PAGE_COVER: f32 = PAGE_HEADER - PAGE_HEADER_PAD * 2.0;
const ALBUM_COVER: &str = "album:";
const ARTIST_COVER: &str = "artist:";
/// Обложки клипов и фотографии исполнителя.
const VIDEO_COVER: &str = "video:";
const PHOTO_COVER: &str = "photo:";
/// За сколько до конца трека начать качать следующий.
/// Свои треки в волне: с такой вероятностью в новую пачку встаёт один свой трек.
const OWN_WAVE_CHANCE: u64 = 25;
/// Список своих треков для волны перечитывается раз в полчаса.
const OWN_WAVE_TTL: Duration = Duration::from_secs(30 * 60);
/// Список удалённых треков для волны перечитывается раз в сутки.
const RESTORED_TTL: Duration = Duration::from_secs(24 * 3600);
/// Сколько номеров спрашивать у Яндекса за раз.
const RESTORED_CHUNK: usize = 200;
/// Сколько последних треков очереди считаются «текущей волной» для оценки.
const RECENT_WAVE: usize = 30;
/// Выпуски и книги: шаг кнопок перемотки, как часто место уходит Яндексу, и границы,
/// внутри которых выпуск продолжается с места, а не с начала.
const PODCAST_STEP: f32 = 15.0;
const PROGRESS_SAVE: Duration = Duration::from_secs(30);
const PROGRESS_MIN: f32 = 5.0;
const PROGRESS_TAIL: f32 = 10.0;
/// Высота шапки страницы очереди: заголовок, играющий трек и «Далее в очереди».
/// Сколько карточек показываем в «Похожем».
const SIMILAR_LIMIT: usize = 12;
const QUEUE_HEADER: f32 = 200.0;
/// За сколько секунд очередь доезжает до начала, когда включили трек ниже.
const QUEUE_SCROLL: f32 = 0.45;
/// Подпись источника начинается под заголовком, правее кнопки «назад».
const QUEUE_SOURCE_INSET: f32 = 48.0;
const QUEUE_SOURCE_SIZE: f32 = 14.0;
const QUEUE_SOURCE_LABEL: usize = 60;
const SKELETON_ROWS: usize = 10;
const SKELETON_BLOCKS: usize = 3;
/// Высота строк настоящей страницы, чтобы после загрузки ничего не сдвигалось.
const SKELETON_HEAD: f32 = 32.0;
const SKELETON_TITLE: f32 = 21.0;
const SKELETON_SUBTITLE: f32 = 17.0;
const SKELETON_TAB: f32 = 35.0;
const SKELETON_TABS: [f32; 2] = [89.0, 87.0];
/// После скольких обложек убирать те, что далеко от экрана.
const COVERS_LIMIT: usize = 400;
const COVERS_AROUND: usize = 100;
const QUEUE_COVERS_AROUND: usize = 5;
/// С этой секунды «предыдущий» возвращает к началу трека, как в оригинале.
const PREVIOUS_RESTART: Duration = Duration::from_secs(3);
const PLAYLIST_COVER: &str = "playlist:";

/// The first child owns the Iced scroll offset and any focused inputs. Only the
/// second child may come and go when scrolling across the threshold.
fn page_with_top_button(page: Element<'_, Message>, offset: f32, allowed: bool) -> Element<'_, Message> {
    let layers = stack![page];
    if allowed && offset >= 300.0 {
        let top = button(text("↑ Наверх").size(14))
            .style(ui::accent)
            .padding([9, 16])
            .on_press(Message::CollectionTop);
        layers.push(container(top).center_x(Length::Fill).align_bottom(Length::Fill)).into()
    } else {
        layers.into()
    }
}

/// Какие строки длинного списка надо построить при такой прокрутке.
fn visible_rows(offset: f32, height: f32, len: usize) -> Range<usize> {
    let first = (offset.max(0.0) / ROW) as usize;
    let last = ((offset.max(0.0) + height) / ROW).ceil() as usize;
    let end = last.saturating_add(ROW_MARGIN).min(len);
    first.saturating_sub(ROW_MARGIN).min(end)..end
}

/// При движении окна одного размера новые строки появляются с одного края.
/// При скачке или расширении с обеих сторон проверяем всё новое окно.
fn entered_rows(old: Range<usize>, new: Range<usize>) -> Range<usize> {
    if new.start >= old.start {
        new.start.max(old.end).min(new.end)..new.end
    } else if new.end <= old.end {
        new.start..new.end.min(old.start)
    } else {
        new
    }
}

fn near_page_end(shown_end: usize, loaded: usize) -> bool {
    shown_end.saturating_add(ROW_MARGIN) >= loaded
}

/// Случайный порядок: выбранный трек становится первым, остальные перемешиваются.
fn shuffled<T>(items: &mut [T], keep: usize, mut seed: u64) {
    if items.is_empty() {
        return;
    }
    items.swap(0, keep);
    seed |= 1;
    for i in (2..items.len()).rev() {
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        items.swap(i, 1 + (seed % i as u64) as usize);
    }
}

fn random_seed() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(1, |t| t.as_nanos() as u64)
}

/// Блокирующая работа в отдельном потоке, чтобы не останавливать интерфейс.
fn background<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> impl Future<Output = T> {
    let (tx, rx) = oneshot::channel();
    std::thread::spawn(move || {
        let _ = tx.send(f());
    });
    async move { rx.await.expect("фоновая задача завершилась") }
}

enum Screen {
    /// true — открыто окно входа.
    Login(bool),
    Main(String),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum Section {
    Home,
    Wave,
    /// Книги и подкасты: такая же страница из блоков, как главная.
    Books,
    /// Детский раздел, тоже страница из блоков.
    Kids,
    /// Скачанные треки: играют и без интернета.
    Downloads,
    Collection,
    Likes,
    Playlists,
    Artist,
    Albums,
    Artists,
    Queue,
    History,
    Dislikes,
    Search,
    Lyrics,
    Settings,
    /// Все релизы исполнителя или сборники с ним.
    Discography,
    /// Плейлисты микса.
    Tag,
    /// Все карточки блока, открытые из «Показать все».
    Block,
    /// Другая страница из блоков: «Жанры», жанр, настроение.
    Landing,
    /// Клипы: свои и «Вам понравится».
    Clips,
    /// Концерты: «Топ для вас» и «Концерты для вас» в выбранном городе.
    Concerts,
    /// Страница одного концерта.
    Concert,
    /// Темы с превью, их настройки и Liquid Glass.
    Customize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PlaylistFilter {
    All,
    Mine,
    Liked,
}

/// Карусель, у которой есть «Показать все».
#[derive(Clone, Copy, Debug)]
enum Shelf {
    Home(usize),
    Similar,
    LikedLists,
}

const HOME_SHELF: &str = "home:";

/// Список, в котором перетаскивают трек.
#[derive(Clone, Copy, Debug, PartialEq)]
enum DragList {
    Queue,
    Playlist,
    /// Свои плейлисты на странице «Плейлисты».
    Lists,
}

/// Идёт перетаскивание: подписка ловит отпускание кнопки где угодно в окне.
static DRAGGING: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// Удаление, которое ещё можно отменить: в окне элемента уже нет, на сервер оно уйдёт
/// по истечении уведомления. Место нужно, чтобы вернуть элемент туда же.
#[derive(Clone, Debug)]
enum Pending {
    Playlist(Playlist, usize),
    Track(Playlist, Track, usize),
}

/// Окно поверх страницы.
/// Откуда взята очередь: подпись на её странице и переход обратно.
#[derive(Clone, Debug, Default)]
enum QueueFrom {
    /// Подборка с главной или очередь, восстановленная после запуска.
    #[default]
    Unknown,
    List(Playlist),
    Artist(String),
    /// «Знакомое вам» на странице исполнителя.
    Familiar(String),
    Likes,
    History,
    Dislikes,
    Search,
    Downloads,
}

/// Окно «Подменить…», как у FckCensor: название, исполнители, обложка, свой аудиофайл и
/// выключатель автоподмены из списка. Пустое поле — как у Яндекса.
/// Строка списка в «Подменить…»: трек альбома или вставка исполнителя.
#[derive(Clone, Debug, PartialEq)]
struct SpoofItem {
    id: String,
    title: String,
    sub: String,
    /// Нет у Яндекса: подсвечивается.
    added: bool,
    disc: usize,
}

/// Какой список правится: треки (альбома или профиля исполнителя) или альбомы исполнителя.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SpoofList {
    Tracks,
    Albums,
}

#[derive(Clone, Debug, PartialEq, Default)]
struct SpoofLists {
    /// Треки альбома у Яндекса: для «Как в Яндексе».
    yandex: Vec<SpoofItem>,
    tracks: Vec<SpoofItem>,
    albums: Vec<SpoofItem>,
    /// Что было при открытии: не меняли — не сохраняется.
    start: Vec<Vec<String>>,
}

impl SpoofLists {
    /// Альбом — номера по дискам, исполнитель — треки и альбомы.
    fn ids(&self, kind: uncensor::Kind) -> Vec<Vec<String>> {
        match kind {
            uncensor::Kind::Album => spoof_volumes(&self.tracks),
            _ => vec![self.tracks.iter().map(|item| item.id.clone()).collect(), self.albums.iter().map(|item| item.id.clone()).collect()],
        }
    }

    fn list(&mut self, which: SpoofList) -> &mut Vec<SpoofItem> {
        match which {
            SpoofList::Tracks => &mut self.tracks,
            SpoofList::Albums => &mut self.albums,
        }
    }
}

/// Треки по дискам в порядке списка.
fn spoof_volumes(items: &[SpoofItem]) -> Vec<Vec<String>> {
    let mut out: Vec<Vec<String>> = Vec::new();
    for item in items {
        if out.len() <= item.disc {
            out.resize(item.disc + 1, Vec::new());
        }
        out[item.disc].push(item.id.clone());
    }
    out.retain(|disk| !disk.is_empty());
    out
}

/// Номер трека или альбома из ссылки или длинного числа; иначе это поиск по названию.
fn spoof_link_id(text: &str, kind: &str) -> Option<String> {
    let text = text.trim();
    if text.len() >= 6 && text.bytes().all(|b| b.is_ascii_digit()) {
        return Some(text.to_string());
    }
    let rest = &text[text.find(&format!("{kind}/"))? + kind.len() + 1..];
    let id: String = rest.chars().take_while(char::is_ascii_digit).collect();
    (!id.is_empty()).then_some(id)
}

/// Списки для окна подмены альбома или исполнителя, с названиями.
fn spoof_lists_load(kind: uncensor::Kind, id: &str, token: &str) -> Result<SpoofLists, String> {
    let item = |id: &str, names: &HashMap<String, (String, String)>, added: bool, disc: usize| {
        let (title, sub) = names.get(id).cloned().unwrap_or_default();
        SpoofItem { id: id.to_string(), title, sub, added, disc }
    };
    let track_names = |ids: &[String]| -> Result<HashMap<String, (String, String)>, String> {
        let mut names = HashMap::new();
        for chunk in ids.chunks(RESTORED_CHUNK) {
            names.extend(api::tracks_by_ids(chunk, token)?.into_iter().map(|track| (track.id.clone(), (track.title, track.artists))));
        }
        Ok(names)
    };
    let mut lists = SpoofLists::default();
    if kind == uncensor::Kind::Album {
        let raw = api::album_track_ids(id, token)?;
        let current = uncensor::album_volumes(id).unwrap_or_else(|| raw.clone());
        let mut ids: Vec<String> = Vec::new();
        for track in raw.iter().chain(current.iter()).flatten() {
            if !ids.contains(track) {
                ids.push(track.clone());
            }
        }
        let names = track_names(&ids)?;
        let known: HashSet<&String> = raw.iter().flatten().collect();
        lists.yandex = raw.iter().enumerate().flat_map(|(disc, disk)| disk.iter().map(move |track| (disc, track))).map(|(disc, track)| item(track, &names, false, disc)).collect();
        lists.tracks = current.iter().enumerate().flat_map(|(disc, disk)| disk.iter().map(move |track| (disc, track))).map(|(disc, track)| item(track, &names, !known.contains(track), disc)).collect();
    } else {
        let (tracks, albums) = uncensor::artist_inserts(id);
        let names = track_names(&tracks)?;
        lists.tracks = tracks.iter().map(|track| item(track, &names, false, 0)).collect();
        let names: HashMap<String, (String, String)> = api::albums_by_ids(&albums, token)?.into_iter().map(|(card, artists)| (card.id, (card.title, artists))).collect();
        lists.albums = albums.iter().map(|album| item(album, &names, false, 0)).collect();
    }
    lists.start = lists.ids(kind);
    Ok(lists)
}

/// Поиск для добавления в список подмены: по названию, ссылке или номеру.
fn spoof_search(which: SpoofList, text: &str, token: &str) -> Result<Vec<SpoofItem>, String> {
    let added = |id: String, title: String, sub: String| SpoofItem { id, title, sub, added: true, disc: 0 };
    Ok(match which {
        SpoofList::Tracks => {
            let tracks = match spoof_link_id(text, "track") {
                Some(id) => api::tracks_by_ids(&[id], token)?,
                None => api::search(text, token)?,
            };
            tracks.into_iter().take(SPOOF_FOUND).map(|track| added(track.id, track.title, track.artists)).collect()
        }
        SpoofList::Albums => {
            let albums = match spoof_link_id(text, "album") {
                Some(id) => api::albums_by_ids(&[id], token)?,
                None => api::search_albums(text, token)?,
            };
            albums.into_iter().take(SPOOF_FOUND).map(|(card, artists)| added(card.id, card.title, if artists.is_empty() { card.subtitle } else { format!("{artists} · {}", card.subtitle) })).collect()
        }
    })
}

/// Переключатели темы с фоном.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ThemeSwitch {
    Live,
    Particles,
    Reactive,
}

/// Ползунки «Кастомизации».
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ThemeKnob {
    Dim,
    BackdropBlur,
    PanelBlur,
    PanelDensity,
    GlassStrength,
}

/// Самое сильное размытие фона и панелей, в точках.
const BACKDROP_BLUR_MAX: f32 = 24.0;
const PANEL_BLUR_MAX: f32 = 40.0;

/// Что с треком в «Без цензуры на всех устройствах».
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum UcState {
    Free,
    Busy,
    Done,
}

/// Сколько найденных показывать под полем добавления.
const SPOOF_FOUND: usize = 8;
/// Поиск в «Подменить…» ждёт, пока перестанут печатать.
const SPOOF_SEARCH_DELAY: Duration = Duration::from_millis(300);

#[derive(Clone, Debug, PartialEq)]
struct SpoofForm {
    kind: uncensor::Kind,
    id: String,
    title: String,
    /// Исполнители через запятую; у исполнителя поля нет.
    artists: String,
    /// Ссылка на обложку; своя картинка с диска — `local:` и путь.
    cover: String,
    /// Свой аудиофайл, скопированный в папку подмен.
    audio: Option<String>,
    /// Автоподмена из списка FckCensor для этого id.
    auto: bool,
    /// Название и исполнители при открытии: что не меняли, то не сохраняется.
    start: (String, String),
    /// Имена и номера прежних исполнителей: совпавшее имя ведёт на ту же страницу.
    artist_ids: Vec<(String, String)>,
    /// Треки альбома или вставки исполнителя; `None`, пока грузятся.
    lists: Option<SpoofLists>,
    /// Текст в полях добавления: треков и альбомов.
    search: [String; 2],
    search_seq: u64,
    /// Найденное под одним из полей.
    found: Option<(SpoofList, Vec<SpoofItem>)>,
}

impl SpoofForm {
    fn new(kind: uncensor::Kind, id: &str, title: &str, artists: &[(String, String)], line: &str) -> Self {
        let own = uncensor::own(kind, id);
        Self {
            kind,
            id: id.to_string(),
            title: title.to_string(),
            artists: line.to_string(),
            cover: own.get("coverUri").and_then(serde_json::Value::as_str).unwrap_or_default().to_string(),
            audio: own.get("audio").and_then(|audio| audio["file"].as_str()).map(str::to_string),
            auto: own.get("noAuto").and_then(serde_json::Value::as_bool) != Some(true),
            start: (title.to_string(), line.to_string()),
            artist_ids: artists.to_vec(),
            lists: None,
            search: Default::default(),
            search_seq: 0,
            found: None,
        }
    }

    fn track(track: &Track) -> Self {
        Self::new(uncensor::Kind::Track, &track.id, &track.title, &track.artist_list, &track.artists)
    }

    fn album(album: &api::Album) -> Self {
        let line = album.artists.iter().map(|(name, _)| name.as_str()).collect::<Vec<_>>().join(", ");
        Self::new(uncensor::Kind::Album, &album.id, &album.title, &album.artists, &line)
    }

    fn artist(artist: &api::Artist) -> Self {
        Self::new(uncensor::Kind::Artist, &artist.id, &artist.name, &[], "")
    }

    /// Своя подмена после правки: прежние свои поля, поверх — изменённые.
    fn fields(&self) -> serde_json::Map<String, serde_json::Value> {
        use serde_json::{json, Value};
        let mut fields = uncensor::own(self.kind, &self.id);
        let name = if self.kind == uncensor::Kind::Artist { "name" } else { "title" };
        let title = self.title.trim();
        if title.is_empty() {
            fields.remove(name);
        } else if title != self.start.0.trim() {
            fields.insert(name.into(), title.into());
        }
        let artists = self.artists.trim();
        if self.kind != uncensor::Kind::Artist && artists != self.start.1.trim() {
            let list: Vec<Value> = artists
                .split(',')
                .map(str::trim)
                .filter(|name| !name.is_empty())
                .map(|name| match self.artist_ids.iter().find(|(known, id)| known == name && !id.is_empty()) {
                    Some((_, id)) => json!({ "id": id, "name": name }),
                    None => json!({ "name": name }),
                })
                .collect();
            if list.is_empty() {
                fields.remove("artists");
            } else {
                fields.insert("artists".into(), Value::Array(list));
            }
        }
        match self.cover.trim() {
            "" => fields.remove("coverUri"),
            cover => fields.insert("coverUri".into(), cover.into()),
        };
        match &self.audio {
            Some(path) => fields.insert("audio".into(), json!({ "file": path, "codec": audio_codec(path).unwrap_or("mp3") })),
            None => fields.remove("audio"),
        };
        if self.auto {
            fields.remove("noAuto");
        } else {
            fields.insert("noAuto".into(), Value::Bool(true));
        }
        // Список меняли: совпал с тем, что и так стоит (Яндекс или список FckCensor), — своя
        // правка не нужна.
        if let Some(lists) = self.lists.as_ref().filter(|lists| lists.ids(self.kind) != lists.start) {
            let now = lists.ids(self.kind);
            match self.kind {
                uncensor::Kind::Album => {
                    let base = self.auto.then(|| uncensor::listed_volumes(&self.id)).flatten().unwrap_or_else(|| spoof_volumes(&lists.yandex));
                    match now == base {
                        true => fields.remove("volumes"),
                        false => fields.insert("volumes".into(), json!(now)),
                    };
                }
                uncensor::Kind::Artist => {
                    let (tracks, albums) = if self.auto { uncensor::listed_inserts(&self.id) } else { Default::default() };
                    match now == [tracks, albums] {
                        true => fields.remove("insert"),
                        false => fields.insert("insert".into(), json!({ "tracks": now[0], "albums": now[1] })),
                    };
                }
                uncensor::Kind::Track => {}
            }
        }
        fields
    }
}

/// Формат своего аудиофайла по расширению; `None` — такой Tune не играет.
fn audio_codec(path: &str) -> Option<&'static str> {
    match std::path::Path::new(path).extension()?.to_str()?.to_lowercase().as_str() {
        "mp3" => Some("mp3"),
        "flac" => Some("flac"),
        "aac" => Some("aac"),
        "m4a" | "mp4" => Some("aac-mp4"),
        _ => None,
    }
}

/// Копирует свой файл в папку подмен: исходный можно переносить и удалять.
fn spoof_copy(prefix: &str, id: &str, path: &std::path::Path) -> Result<String, String> {
    let ext = path.extension().and_then(|ext| ext.to_str()).unwrap_or("bin").to_lowercase();
    let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
    let dir = uncensor::own_dir();
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let target = dir.join(format!("{prefix}-{id}-{stamp}.{ext}"));
    std::fs::copy(path, &target).map_err(|e| format!("Не удалось скопировать файл: {e}"))?;
    Ok(target.to_string_lossy().into_owned())
}

/// Окно «Без цензуры на всех устройствах»: треки страницы с версией без цензуры.
#[derive(Clone, Debug, PartialEq)]
struct UcPick {
    /// `None`, пока треки и «Загруженное» не сверены.
    tracks: Option<Vec<Track>>,
    picked: HashSet<String>,
    /// Удалены Яндексом: отмечены сразу.
    gone: HashSet<String>,
}

#[derive(Clone, Debug, PartialEq)]
enum Dialog {
    StreamInfo,
    OutputProfiles,
    Songs,
    Library,
    Spoof,
    UcPick,
    Create,
    Rename(Playlist),
    Describe(Playlist),
    Delete(Playlist),
    /// Убрать трек из своего плейлиста.
    RemoveTrack(Track),
    WaveTune,
    Calibration,
    SourceChoice(u64, source_plan::Conflict),
    TrackInfo(Track),
    Logout,
    Account,
    /// Удалить всё скачанное с компьютера.
    ClearDownloads,
    /// Скачать все треки «Мне нравится».
    DownloadLikes,
    /// Мастер первого запуска: выбрать любимых исполнителей.
    Wizard,
    /// Название и исполнитель своего загруженного трека.
    EditTrack(Track),
    /// HTML-код для сайта: адрес плеера и подпись со ссылками.
    Embed(Embed),
    ShareTitle(String),
    PersonalUpload(String, Vec<std::path::PathBuf>),
    TrackReport(sharing::Report),
    /// Предупреждение перед альбомом или исполнителем: что открыть и что показать.
    Unsafe(String, &'static str, api::Modal),
    /// Моя волна на двоих: позвать второго, принять приглашение или управлять волной.
    Vibe(VibeDialog),
    /// «Найти город» для концертов.
    ConcertCity,
    /// «Что нового»: версии и их изменения.
    News(Vec<(String, Vec<String>)>),
}

/// Что сейчас с обновлением.
#[derive(Clone, Debug, PartialEq)]
enum UpdStatus {
    Idle,
    Checking,
    /// Проверили по кнопке: новее нет.
    Latest,
    Failed(String),
    /// Скачано и всего, в байтах.
    Loading(u64, u64),
    /// Установщик запущен, Tune закрывается.
    Installing,
}

#[derive(Clone, Debug, PartialEq)]
enum VibeDialog {
    Promo,
    Invite(api::VibeRoom),
    Room(api::VibeRoom),
}

/// Что вставить на сайт: адрес плеера Яндекса и подпись «Слушайте … на Яндекс Музыке».
#[derive(Clone, Debug, PartialEq)]
struct Embed {
    src: String,
    listen: String,
    width: &'static str,
    height: &'static str,
}

impl Embed {
    fn album(id: &str, title: &str, artists: &[(String, String)]) -> Self {
        let listen = listen_html(&format!("{YANDEX}/album/{id}"), title, artists.first());
        Embed { src: format!("{YANDEX}/iframe/album/{id}"), listen, width: "614", height: "556" }
    }

    fn playlist(owner: &str, kind: &str, title: &str) -> Self {
        let listen = listen_html(&format!("{YANDEX}/users/{owner}/playlists/{kind}"), title, None);
        Embed { src: format!("{YANDEX}/iframe/playlist/{owner}/{kind}"), listen, width: "614", height: "556" }
    }

    fn track(track: &Track) -> Self {
        let src = match &track.album {
            Some(album) => format!("{YANDEX}/iframe/album/{album}/track/{}", track.id),
            None => format!("{YANDEX}/iframe/track/{}", track.id),
        };
        Embed { src, listen: listen_html(&track.share_link(), &track.title, track.artist_list.first()), width: "614", height: "244" }
    }
}

const YANDEX: &str = "https://music.yandex.ru";

/// `<a href="…">Название</a> — <a href="…">Исполнитель</a>`, как в подписи оригинала.
fn listen_html(link: &str, title: &str, artist: Option<&(String, String)>) -> String {
    let escape = |text: &str| text.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;");
    let main = format!("<a href=\"{link}\">{}</a>", escape(title));
    match artist.filter(|(_, id)| !id.is_empty()) {
        Some((name, id)) => format!("{main} — <a href=\"{YANDEX}/artist/{id}\">{}</a>", escape(name)),
        None => main,
    }
}

/// Код вставки, как его собирает оригинал: размер без единиц — в пикселях, с `%` — как есть.
fn embed_code(embed: &Embed, width: &str, height: &str) -> String {
    let bare = |size: &str| size.trim().trim_end_matches("px").to_string();
    let css = |size: &str| if size.trim().ends_with('%') { size.trim().to_string() } else { format!("{}px", bare(size)) };
    format!(
        "<iframe frameborder=\"0\" allow=\"clipboard-write\" style=\"border:none;width:{};height:{};\" width=\"{}\" height=\"{}\" src=\"{}\">Слушайте {} на Яндекс Музыке</iframe>",
        css(width), css(height), bare(width), bare(height), embed.src, embed.listen
    )
}

/// Мастер первого запуска: жанры, исполнители каждого жанра и выбранные.
#[derive(Default)]
struct Wizard {
    genres: Vec<(String, String)>,
    genre: usize,
    artists: HashMap<String, Vec<Card>>,
    liked: Vec<String>,
    loading: bool,
    sending: bool,
}

/// Сколько исполнителей приходит в мастер за раз, как в оригинале.
const WIZARD_BATCH: usize = 60;
const WIZARD_WIDTH: f32 = 760.0;
const WIZARD_HEIGHT: f32 = 640.0;
const WIZARD_CARD: f32 = 104.0;

/// Вкладка поиска.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum SearchTab {
    All,
    Tracks,
    Albums,
    Artists,
    Playlists,
    Clips,
    Podcasts,
    Books,
    Waves,
}

/// Вкладки с фильтром Яндекс ищет по всем типам сразу, а отбирает сам.
const SEARCH_FILTERED_TYPES: &str = "album,artist,playlist,track,wave,podcast,podcast_episode";

impl SearchTab {
    const ALL: [SearchTab; 9] = [
        SearchTab::All,
        SearchTab::Tracks,
        SearchTab::Albums,
        SearchTab::Artists,
        SearchTab::Playlists,
        SearchTab::Clips,
        SearchTab::Podcasts,
        SearchTab::Books,
        SearchTab::Waves,
    ];

    fn label(self) -> &'static str {
        match self {
            SearchTab::All => "Всё",
            SearchTab::Tracks => "Треки",
            SearchTab::Albums => "Альбомы",
            SearchTab::Artists => "Исполнители",
            SearchTab::Playlists => "Плейлисты",
            SearchTab::Clips => "Клипы",
            SearchTab::Podcasts => "Подкасты",
            SearchTab::Books => "Аудиокниги",
            SearchTab::Waves => "Волны",
        }
    }

    fn types(self) -> &'static str {
        match self {
            SearchTab::All => "album,artist,playlist,track,clip",
            SearchTab::Clips => "clip",
            SearchTab::Tracks => "track",
            SearchTab::Albums => "album",
            SearchTab::Artists => "artist",
            SearchTab::Playlists => "playlist",
            SearchTab::Podcasts | SearchTab::Books | SearchTab::Waves => SEARCH_FILTERED_TYPES,
        }
    }

    fn filter(self) -> Option<&'static str> {
        match self {
            SearchTab::Podcasts => Some("podcast"),
            SearchTab::Books => Some("book"),
            SearchTab::Waves => Some("waves"),
            _ => None,
        }
    }
}

/// Вкладка боковой панели, из которой ушли: открытая страница и её история.
struct TabMemory {
    here: Place,
    history: Vec<Place>,
    forward: Vec<Place>,
}

/// Корни вкладок боковой панели: у каждой своя история, как у вкладок браузера.
fn is_tab(section: Section) -> bool {
    matches!(section, Section::Home | Section::Search | Section::Wave | Section::Books | Section::Kids | Section::Concerts | Section::Collection | Section::Settings | Section::Customize)
}

/// Текст песни и очередь открываются поверх страницы и сменяют друг друга, а не копятся в истории.
fn is_overlay(section: Section) -> bool {
    matches!(section, Section::Lyrics | Section::Queue)
}

enum LyricHeader {
    Track,
    WithCover,
    FullPlayer,
}

/// Куда возвращает кнопка «назад».
#[derive(Clone)]
struct Place {
    discography: (ReleaseKind, bool),
    section: Section,
    playlist: Option<Playlist>,
    artist: Option<Artist>,
    block: Option<HomeBlock>,
    landing: Option<(String, String)>,
    concert: Option<api::ConcertPage>,
}

/// Запуск с готовым разделом: первый трек показывается в плеере, но не играет.
#[derive(Clone)]
enum Preview {
    /// Окно «Что нового» со всеми версиями.
    News,
    /// Страница «Клипы».
    Clips,
    /// Страница текста: у трека без текста Яндекса (`true`) или с ним, на такой секунде.
    LyricsOf(bool, u64),
    /// Раздел «Концерты»; с `city` — окно выбора города.
    Concerts(bool),
    /// Страница концерта по номеру.
    Concert(String),
    /// Открытый клип по номеру.
    Clip(String),
    /// Коллекция с окном «Моя волна на двоих».
    VibePromo,
    /// Волна с раскрытым колесом.
    WaveWheel,
    /// Колесо застыло на полпути: видно, где обрезается движение.
    WaveWheelHalf,
    /// Волна на треке с карточкой «Слов в волне» и открытым рассказом.
    WaveWords,
    /// Мастер первого запуска поверх главной, без отправки.
    Wizard,
    /// Страница из блоков по её адресу у Яндекса: `landing:music_genres`.
    Landing(String),
    Dislikes,
    History,
    /// История, прокрученная до доли высоты: середина или конец.
    HistoryAt(f32),
    /// «Мне нравится», прокрученное до доли высоты.
    LikesAt(f32),
    Dialog,
    Home,
    /// Вторая вкладка главной.
    HomeTrends,
    Wave,
    /// Главная с перемоткой в самом начале трека.
    WaveSeek,
    /// Волна по исполнителю.
    WaveSeeded,
    WaveTune,
    Lyrics,
    LyricsFull,
    Collection,
    /// Коллекция открыта до прихода аккаунта (с `TUNE_SLOW_ACCOUNT`).
    CollectionEarly,
    /// Исполнители коллекции с топом месяца.
    CollectionArtists,
    /// «Мне нравится» с выбранным первым фильтром.
    LikesChip,
    Likes,
    /// Открытые очередь и выбор качества.
    Panels,
    /// Лайки, прокрученные до конца.
    LikesEnd,
    Playlists,
    /// Сразу открыть первый плейлист.
    Playlist,
    Album(String),
    Artist(String),
    /// Исполнитель, прокрученный до описания.
    ArtistAbout(String),
    /// Страница исполнителя с открытым меню «…».
    ArtistMenu(String),
    /// Страница исполнителя, прокрученная до «Знакомо вам».
    ArtistFamiliar(String),
    /// Страница дизлайков на вкладке исполнителей.
    DislikedArtists,
    /// Микс по тегу.
    Tag(String),
    /// Пустой поиск с недавними запросами; в файл они не пишутся.
    SearchHistory,
    /// Поиск сам перебирает вкладки: номер следующей.
    SearchTabs(usize),
    /// Поиск сразу во вкладке: подкасты, книги, волны.
    SearchIn(SearchTab, &'static str),
    /// Выпуск подкаста в трекбаре на скорости 1,5×.
    Speed,
    /// Поиск набирает запрос по буквам и пишет в stderr, где фокус.
    SearchFocus,
    /// Лайки прокручиваются, открывается главная и снова лайки: в stderr — где прокрутка.
    ScrollReturn,
    /// Восстановленная очередь и плеер на всё окно.
    Full,
    EqBar,
    PageMenu,
    Books,
    Downloads,
    Kids,
    /// Восстановленная очередь на странице волны, без звука.
    WaveRestored,
    /// В лайках набирается фильтр по буквам: в stderr — остался ли фокус.
    FilterFocus,
    /// Все релизы исполнителя.
    Discography(String),
    /// Первый плейлист в очереди, открыта главная.
    PlaylistHome,
    /// Открытое меню первого трека.
    Menu,
    Search(String),
    /// Поиск внутри лайков.
    Filter(String),
    /// Сведения о первом треке лайков.
    TrackInfo,
    Spoof,
    /// «Подменить…» альбома или исполнителя по номеру: списки треков и вставок.
    SpoofOf(uncensor::Kind, String),
    /// Окно «Без цензуры на всех устройствах» для всех лайков.
    UcPick(Vec<String>),
    /// Экран загрузки, не уходит.
    Splash,
    Customize,
    Account,
    LogoutAsk,
    /// Вкладка настроек.
    /// Настройки на вкладке по номеру.
    Settings(usize),
    /// Очередь, сохранённая при прошлом выходе.
    Restored,
    PinMenu,
    /// Нажатие на закреп под этим номером, без звука.
    PinPlay(usize),
    /// Плейлист по владельцу и номеру или альбом, прокрученные до «Похожего».
    SimilarOf(Playlist),
    /// Очередь, прокрученная вниз, в которой включается трек ниже.
    QueueJump,
}

struct Portrait {
    id:String, name:String, urls:Vec<String>, index:usize, image:Option<image::Handle>, zoom:bool,
}

/// The playing source owns the output until EOF, even if the radio is ready.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum WaveBoundary { Listening, Skip, Finished, Ready }

struct AfterTrack {
    id: String,
    phase: WaveBoundary,
    search: bool,
}

impl AfterTrack {
    fn request(seeds: &[String], current: Option<&Track>) -> Option<Self> {
        let song = current?;
        if seeds.len() != 1 || seeds[0].strip_prefix("track:") != Some(song.id.as_str()) { return None; }
        Some(Self { id: song.id.clone(), phase: WaveBoundary::Listening, search: false })
    }

    fn search_seed(song: &Track) -> Option<String> {
        (!song.remember && !song.id.is_empty() && song.id.bytes().all(|c| c.is_ascii_digit())
            && !uncensor::is_synthetic_track_id(&song.id))
            .then(|| format!("track:{}", song.id))
    }

    fn merge(&self, queue: &mut Vec<Track>, index: usize, mut tracks: Vec<Track>) {
        if self.search {
            // Search starts with a single item. Everything subsequently added is a manual choice.
            tracks.retain(|t| !queue[index+1..].iter().any(|m| m.id == t.id));
            queue.extend(tracks);
        } else {
            Self::attach(queue, index, tracks);
        }
    }

    fn filter(&self, tracks: &mut Vec<Track>) {
        tracks.retain(|t| t.id != self.id && App::is_track_playable(t));
    }

    fn attach(queue: &mut Vec<Track>, index: usize, tracks: Vec<Track>) {
        queue.truncate(index + 1);
        queue.extend(tracks);
    }
}

#[cfg(test)]
mod track_wave_tests {
    use super::*;
    fn song(id: &str) -> Track { Track { id: id.into(), ..Default::default() } }

    #[test]
    fn search_uses_id_not_title_and_respects_manual_next() {
        assert_eq!(AfterTrack::search_seed(&song("11")).as_deref(), Some("track:11"));
        assert_eq!(AfterTrack::search_seed(&song("12")).as_deref(), Some("track:12"));
        for track in [song(""), song("local:42"), Track { remember: true, ..song("11") }] {
            assert!(AfterTrack::search_seed(&track).is_none());
        }
        let mut queue = vec![song("11"), song("77")];
        let mut request = AfterTrack::request(&["track:11".into()], queue.first()).unwrap();
        request.search = true;
        let mut batch = vec![song("11"), song("42"), song("77")];
        request.filter(&mut batch);
        request.merge(&mut queue, 0, batch);
        assert_eq!(queue.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(), ["11","77","42"]);
    }

    #[test]
    fn only_defer_exact_current_track() {
        let current = song("11");
        for seed in ["track:1", "artist:11", api::MY_WAVE] {
            assert!(AfterTrack::request(&[seed.into()], Some(&current)).is_none());
        }
        assert!(AfterTrack::request(&["track:11".into()], None).is_none());
        let request = AfterTrack::request(&["track:11".into()], Some(&current)).unwrap();
        assert_eq!(request.phase, WaveBoundary::Listening);
    }

    #[test]
    fn preserve_history_and_exclude_seed() {
        let mut queue = vec![song("7"), song("11"), song("9")];
        let request = AfterTrack::request(&["track:11".into()], queue.get(1)).unwrap();
        let mut tracks = vec![song("11"), song("5"), song("11"), song("6")];
        request.filter(&mut tracks);
        AfterTrack::attach(&mut queue, 1, tracks);
        assert_eq!(queue.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(), ["7", "11", "5", "6"]);
        let mut duplicate = vec![song("11")];
        request.filter(&mut duplicate);
        assert!(duplicate.is_empty());
    }
}

struct App {
    after_track: Option<AfterTrack>,
    legal:Option<usize>,
    studio: studio::Studio,
    screen: Screen,
    section: Section,
    /// Откуда пришли: кнопка «назад» и боковая кнопка мыши.
    history: Vec<Place>,
    profile: Option<Profile>,
    query: String,
    results: Vec<Track>,
    home: Home,
    home_tab: usize,
    home_loading: bool,
    chart_loading: bool,
    /// Чья страница из блоков сейчас загружена: главная или книги и подкасты.
    home_page: Section,
    /// Последняя открытая вкладка главной и книг с подкастами.
    landing_tabs: [usize; 4],
    wizard: Wizard,
    /// Открытая страница из блоков вне разделов: её адрес у Яндекса и название.
    landing: Option<(String, String)>,
    /// Скелет, чьи блоки сейчас в `home`.
    home_skeleton: String,
    /// Меню «…» страницы плейлиста, альбома или исполнителя открыто в этой точке.
    page_menu: Option<(f32, f32)>,
    page_menu_fade: Fade<(f32, f32)>,
    /// Удаление, которое пока можно отменить, и номер его уведомления.
    pending: Option<(u64, Pending)>,
    /// Окно приложения: к нему привязываются системные окна.
    hwnd: Option<isize>,
    /// Обновления: настройки, найденный релиз и что сейчас происходит.
    upd: update::State,
    upd_found: Option<update::Release>,
    #[cfg(windows)]
    upd_dismissed: Option<String>,
    upd_status: UpdStatus,
    /// Перетаскивание: список, откуда взят трек, и над какой строкой он сейчас (ниже ли середины).
    drag: Option<(DragList, usize, Option<(usize, bool)>)>,
    /// Где остановились в выпусках и книгах за этот запуск: свежее ответа сервера.
    progress: HashMap<String, f32>,
    /// Когда место в выпуске последний раз ушло Яндексу.
    progress_at: Option<Instant>,
    /// С какой карточки показана карусель. Ключи главной начинаются с `HOME_SHELF`.
    shelf_pages: HashMap<String, usize>,
    /// Все карточки блока на отдельной странице.
    block: Option<HomeBlock>,
    /// Выбранная вкладка в блоках главной, у которых они есть.
    home_block_tabs: HashMap<usize, usize>,
    found: Found,
    search_tab: SearchTab,
    /// Что уже искали: для вкладок и подсказки.
    searched: bool,
    /// Уже полученные вкладки текущего запроса: возврат на них не ждёт сети.
    search_cache: HashMap<(String, SearchTab), Found>,
    catalog_version: u64,
    liked_albums: Vec<Card>,
    /// Предсохранённые альбомы, которые ещё не вышли.
    presaved: Vec<Card>,
    /// «Ваш топ месяца» на странице исполнителей коллекции.
    top_artists: Vec<Card>,
    liked_artists: Vec<Card>,
    /// Исполнители с дизлайком и открыта ли их вкладка на странице дизлайков.
    disliked_artists: Vec<Card>,
    dislikes_artists: bool,
    /// В «Знакомо вам» открыта вкладка Моей волны.
    familiar_wave: bool,
    /// «Знакомо вам» раскрыто целиком, а не первые пять треков.
    familiar_all: bool,
    extra_tracks_all: bool,
    searching: bool,
    search_id: u64,
    // До входа сохраняем только разобранную ссылку, без параметров браузера.
    pending_link: Option<api::Link>,
    linked_track: Option<Track>,
    link_request: u64,
    uid: Option<String>,
    liked_ids: Vec<String>,
    liked_set: HashSet<String>,
    disliked: HashSet<String>,
    /// Ревизия «Мне нравится» у Яндекса; 0 — ещё не сверяли.
    likes_revision: u64,
    /// Сколько раз лайкали здесь: сверка, начатая до лайка, его не откатит.
    likes_edits: u64,
    sync_ticks: u32,
    /// Открытое меню трека и где его показать.
    menu: Option<(Track, f32, f32)>,
    /// В меню трека открыт список его исполнителей.
    menu_offer:Option<export::Offer>,
    menu_artists: bool,
    menu_lists: bool,
    dialog: Option<Dialog>,
    dialog_text: String,
    report_drafts: sharing::Drafts,
    /// Второе поле окна: исполнитель загруженного трека.
    dialog_artist: String,
    /// Сколько файлов сейчас загружается в плейлисты.
    uploading: usize,
    /// «Без цензуры на всех устройствах»: оригинал → загруженная копия.
    uc_uploaded: HashMap<String, String>,
    uc_queue: VecDeque<Track>,
    uc_now: Option<Track>,
    /// Сколько в пачке всего, сколько загрузилось и не вышло: для «2 из 5» и итога.
    uc_batch: usize,
    uc_done: usize,
    uc_moved: bool,
    uc_failed: Vec<String>,
    uc_pick: Option<UcPick>,
    history_tracks: Vec<Track>,
    /// Дни и места, откуда слушали: строки `history_tracks` по порядку.
    history_blocks: Vec<api::HistoryBlock>,
    /// Границы строк разной высоты обновляются при загрузке страницы истории.
    history_lines: Vec<HistoryLine>,
    /// Ещё не загруженная часть истории.
    history_rest: Vec<api::HistoryPart>,
    history_paging: bool,
    history_loading: bool,
    /// Скачанные треки, их номера и сами треки для списка; новые первыми.
    downloads: Vec<offline::Saved>,
    download_ids: HashSet<String>,
    download_tracks: Vec<Track>,
    /// Версия списка FckCensor / Каталога Tune, для которой уже сверены скачанные треки.
    downloads_uncensor_version: u64,
    /// Что ждёт скачивания, что качается сейчас и итог текущей пачки: скачано и не вышло.
    batch: download_queue::Batch,
    download_queue: VecDeque<Track>,
    download_now: Option<String>,
    download_done: usize,
    download_failed: usize,
    /// Сколько треков в текущей пачке всего: для «Скачиваем 3 из 20».
    download_batch: usize,
    /// Нет сети: вместо ошибок спокойная плашка, играет только скачанное, связь проверяется сама.
    offline: bool,
    online_checking: bool,
    /// Сведения о треке для окна: номер трека и строки. Пока идёт загрузка, строк нет.
    track_info: Option<(String, api::TrackDetails)>,
    /// Поиск внутри открытого плейлиста или лайков.
    filter: String,
    filter_tracks: Vec<Track>,
    /// Альбомы и исполнители, которые после предупреждения решили открыть: второй раз не спрашиваем.
    unsafe_ok: HashSet<String>,
    /// Трейлер открытой страницы: адрес у Яндекса, название и отрывки.
    trailer: Option<(String, String, Vec<Track>)>,
    /// Фильтры Яндекса над списком («Бодрое», «Рэп и хип-хоп»): номер, название, треки.
    chips: Vec<(String, String, Vec<String>)>,
    /// Для какого списка фильтры: «likes» или «владелец:номер» плейлиста.
    chips_key: String,
    /// Фильтры уже открывавшихся страниц: при возврате они на месте сразу, а не грузятся заново.
    chips_cache: HashMap<String, Vec<(String, String, Vec<String>)>>,
    /// Выбранный фильтр каждой страницы: возвращается вместе с ней.
    chip_places: HashMap<String, String>,
    /// Фильтр, который надо выбрать, когда фильтры страницы будут готовы.
    chip_restore: Option<(String, String)>,
    /// Насколько раскрылись фильтры, появившись впервые.
    chips_shown: f32,
    /// Вкладка боковой панели, в которой открыта страница.
    tab: Section,
    /// Остальные вкладки: где каждую оставили и куда из неё ведёт «назад».
    tabs: HashMap<Section, TabMemory>,
    /// Выбранный фильтр; нет — «Всё».
    chip: Option<String>,
    filter_loading: bool,
    filter_id: u64,
    disliked_list: Vec<Track>,
    liked_lists: Vec<Playlist>,
    playlist_filter: PlaylistFilter,
    playlist_likes: Vec<Playlist>,
    playlist_links: Vec<Playlist>,
    /// Описание и приватность открытого плейлиста.
    list_meta: Option<(String, String, String)>,
    /// «Аня обновила плейлист вчера», «Собран для Егора сегодня».
    list_updated: Option<String>,
    notice: Option<(u64, String, bool)>,
    liked: Vec<Track>,
    likes_loading: bool,
    pins: Vec<Pin>,
    /// Меню закрепа: его номер и точка клика.
    pin_menu: Option<(usize, f32, f32)>,
    pin_fade: Fade<(usize, f32, f32)>,
    /// Последний нажатый закреп: ответ на прошлое нажатие уже не нужен.
    pin_wanted: u64,
    /// Сколько запросов на закрепление ещё идёт: пока они идут, старому списку верить нельзя.
    pin_saving: u32,
    playlists: Vec<Playlist>,
    playlists_loading: bool,
    remote_sync_gen: u64,
    /// Открытый плейлист и его треки; показывается только начало списка.
    playlist: Option<Playlist>,
    playlist_tracks: Vec<Track>,
    /// Шапка открытого альбома.
    album: Option<Album>,
    /// Все выпуски подкаста по порядку сервера; на странице — выбранный сезон в выбранном порядке.
    episodes: Vec<Track>,
    /// Выпуски сначала старые; по умолчанию сначала новые.
    episodes_old_first: bool,
    /// Выбранный сезон подкаста, с нуля; `None` — все сезоны.
    season: Option<usize>,
    artist: Option<Artist>,
    /// Какого исполнителя сейчас загружаем.
    artist_loading: Option<String>,
    /// Какой трек качается заранее.
    preloaded: Option<String>,
    covers: HashMap<String, image::Handle>,
    /// Только что загруженные обложки и насколько они проявились.
    cover_fades: HashMap<iced::advanced::image::Id, f32>,
    /// Обложки, что не скачались, и когда: до `COVER_RETRY` их не просим снова.
    cover_failed: RefCell<HashMap<String, Instant>>,
    /// Какие обложки уже просили, чтобы при прокрутке не просить снова.
    requested: RefCell<HashMap<String, Arc<str>>>,
    cover_sources: HashMap<String, Arc<str>>,
    shared_covers: Arc<cover_fetch::Covers>,
    /// Сколько лайков уже запрошено и прокрутка открытого списка.
    likes_from: usize,
    list_offset: f32,
    wave_viewport: Option<WaveViewport>,
    /// Что повторить кнопкой под ошибкой.
    retry: Option<Message>,
    media: Option<Media>,
    failures: u32,
    player: Option<Player>,
    /// Эквалайзер: включён ли, пресет, предусиление и полосы.
    eq: equalizer::EqSettings,
    /// Плавные переходы между треками.
    crossfade: bool,
    forward_blend: bool,
    fade_seconds: u8,
    dj: bool,
    dj_learning: dj::Learning,
    dj_prepared: Option<String>,
    dj_scanned: Option<u64>,
    /// Выравнивать громкость треков по R128.
    normalize: bool,
    /// Облегчённая версия: плеер на весь экран без живого фона.
    lite: bool,
    /// Время живого фона: идёт, пока играет музыка, и плавно замирает на паузе.
    vibe_time: f32,
    vibe_speed: f32,
    /// Басы, середина и верха для живого фона, сглаженные от 0 до 1.
    vibe_levels: [f32; 3],
    /// Показывать пункт «Детям» в боковой панели.
    kids: bool,
    /// Пункты «Книги и подкасты» и «Концерты» в боковой панели.
    books_tab: bool,
    concerts_tab: bool,
    /// Показывать ли карточки «Слов в волне».
    words_on: bool,
    /// Скорость подкастов и книг.
    speed: f32,
    look: Look,
    /// Следующий запуск — переход: окна затухания и нарастания.
    cross_plan: Option<crossfade::FadeWindow>,
    /// Что играет: смена раздела и новый поиск не прерывают музыку.
    queue: Vec<Track>,
    /// Сессия волны, если очередь — это волна.
    wave: Option<String>,
    /// Волна загружена, но ещё не запущена: сессия начнётся с первым треком.
    wave_pending: Option<String>,
    /// Откуда играет очередь, если это не волна.
    queue_title: Option<String>,
    queue_from: QueueFrom,
    /// Похожее на открытый альбом или плейлист.
    similar: Vec<HomeItem>,
    /// Превью: после загрузки похожего перейти в конец страницы.
    preview_end: bool,
    /// Плавный подъём очереди: откуда едем и как далеко прошли, от 0 до 1.
    queue_scroll: Option<(f32, f32)>,
    /// В очереди треки волны. В режиме просмотра они есть и без сессии.
    wave_queue: bool,
    wave_repeat: bool,
    wave_loading: bool,
    wave_fetching: bool,
    /// Свои Мои волны на двоих и идёт ли запрос по ним.
    vibe_rooms: Vec<api::VibeRoom>,
    vibe_busy: bool,
    /// Колесо волны: номер колеса у Яндекса и подсказки.
    wheel: Option<(String, Vec<api::WheelItem>)>,
    /// Для какой волны колесо загружено или грузится.
    wheel_key: Option<Vec<String>>,
    /// Отзывы о колесе: уйдут со следующим запросом колеса.
    wheel_feedbacks: Vec<serde_json::Value>,
    /// Поворот колеса в шагах подсказок и куда оно доворачивается.
    wheel_turn: f32,
    wheel_target: f32,
    /// Показывать ли колесо волны.
    wheel_on: bool,
    keep_track: bool,
    own_in_wave: bool,
    /// Кнопка в уведомлении вместо «Отменить», например «Показать» у сохранённого файла.
    notice_action: Option<(String, Box<Message>)>,
    /// Свои загруженные треки для волны и когда их список прочитан.
    own_wave: Vec<Track>,
    own_wave_at: Option<Instant>,
    /// Свои треки, что уже были в этой волне, и стоял ли свой трек в прошлой пачке.
    own_wave_used: HashSet<String>,
    own_wave_last: bool,
    restored_in_wave: bool,
    /// Удалённые Яндексом треки с версией без цензуры — кандидаты для волны.
    restored_wave: Vec<Track>,
    restored_at: Option<Instant>,
    /// Сколько ещё треков волны до следующего удалённого: не чаще одного на 10–15.
    restored_gap: usize,
    /// Отталкивание артистов/жанров при быстрых скипах и дизлайках в текущей сессии Волны.
    wave_repelled_artists: RefCell<HashSet<String>>,
    wave_repelled_genres: RefCell<HashSet<String>>,
    uncensor: bool,
    catalog: bool,
    /// Запуск, трей и заголовок окна.
    window_prefs: settings::WindowPrefs,
    /// Статус в Discord: настройки, поток связи и что ему отправлено последним —
    /// трек, играл ли, когда и с какой секунды.
    discord_prefs: discord::Prefs,
    keyboard_prefs: keylight::Prefs,
    volume_wheel: bool,
    volume_step: u8,
    track_style: settings::TrackStyle,
    menu_usage: track_menu::Usage,
    queue_menu_index: Option<usize>,
    seek_spectrum: seek::TrackSpectrum,
    speed_control: bool,
    speed_step: f32,
    pitch: bool,
    reverb: u8,
    eight_d: spatial::EightDSettings,
    lyrics_sources: lyrics::Sources,
    lyrics_size: u8,
    skin: Skin,
    cover_theme: bool,
    palette_tint: iced::Color,
    themes: SkinPrefs,
    glass: GlassPrefs,
    /// Видео живого фона темы; `None` — фон неподвижный.
    backdrop: Option<video::Video>,
    backdrop_loading: bool,
    was_visible: bool,
    /// Экран загрузки: когда показан и когда начал уходить.
    splash: Option<(Instant, Option<Instant>)>,
    /// Текст песни или очередь закрываются: насколько ушли вниз и растаяли, потом — «назад».
    lyrics_closing: Option<f32>,
    /// Колесо над плеером и кнопкой скорости: накопленные доли щелчка (тачпад шлёт мелко).
    wheel_rest: f32,
    /// Свои значения в полях настроек, пока их вводят.
    volume_step_text: String,
    speed_step_text: String,
    speed_text: String,
    reverb_text: String,
    /// Уведомление о громкости или скорости: при смене числа оно не мигает.
    notice_quick: bool,
    /// Скрыт ли сейчас текст в заголовке окна.
    /// Мышь над крестиком своей полосы заголовка: он краснеет, значок белеет.
    caption_close_hover: bool,
    /// Окно «Подменить…».
    spoof: Option<SpoofForm>,
    discord: Option<discord::Handle>,
    discord_sent: Option<(String, bool, Instant, f64)>,
    keyboard: Option<keylight::Handle>,
    keyboard_lyrics: Option<std::sync::Arc<keylight::LyricsSnap>>,
    keyboard_last_sync: Option<(String, bool, Instant, f32, bool, keylight::effects::Rgb, u16)>,
    /// Открытая вкладка настроек.
    keys: shortcuts::Keys,
    settings_tab: SettingsTab,
    settings_find: settings_find::Find,
    /// Раскрыто ли колесо и насколько оно уже выехало, от 0 до 1.
    wheel_open: bool,
    wave_drawer: Fade<()>,
    station_group:usize,
    station_query:String,
    station_loaded:bool,
    station_list:Vec<stations::Station>,
    wheel_reveal: f32,
    /// Накопленная прокрутка колёсиком, меньше одного шага.
    wheel_scroll: f32,
    /// Насколько проявилась стрелка колеса и карточка «Слов в волне» (её номер).
    wheel_arrow: f32,
    word_for: Option<String>,
    word_level: f32,
    /// Насколько раскрыт рассказ карточки и сворачивается ли он сейчас.
    word_grow: f32,
    word_shut: bool,
    /// Уже полученные рассказы: второй раз раскрываются сразу.
    word_bigs: HashMap<String, api::WordBig>,
    /// «Слова в волне»: карточка к треку по его номеру.
    words: HashMap<String, api::WordCard>,
    /// Треки, о карточках которых уже спросили.
    words_asked: HashSet<String>,
    /// Показанные карточки и рассказы: уйдут со следующим запросом, чтобы Яндекс их не повторял.
    words_viewed: Vec<String>,
    words_viewed_big: Vec<(String, Vec<String>)>,
    /// Открытый рассказ к карточке: её номер и сам рассказ, пока грузится — `None`.
    word_open: Option<(String, Option<api::WordBig>)>,
    play_id: u64,
    current: Option<usize>,
    /// Трек запущен и ещё не доиграл.
    active: bool,
    starting: bool,
    position: Duration,
    /// Куда тянут ползунок: пока его держат, ход песни его не двигает.
    seeking: Option<f32>,
    seeks: crossfade::Seeks,
    volume: f32,
    muted: bool,
    repeat: Repeat,
    shuffle: bool,
    queue_order: queue_order::Order,
    quality: Quality,
    /// Формат файла, который играет сейчас: Яндекс может отдать не то, что просили.
    /// Кодек и битрейт играющего файла.
    sound: Option<api::Sound>,
    traffic: traffic::Settings,
    /// Трек перезапускается в другом качестве; внутри — был ли он на паузе.
    restart: Option<bool>,
    /// Pause requested for the pending start, independent of the old audio output.
    starting_paused: bool,
    /// После перемотки на прошлое место трек надо пустить.
    unhold: bool,
    /// Страницы, с которых ушли кнопкой «назад».
    forward: Vec<Place>,
    /// Выбор качества открыт в этой точке.
    /// Эквалайзер из трекбара открыт в этой точке.
    eq_menu: Option<(f32, f32)>,
    /// Что ещё закрывает новую страницу, от 1 до 0.
    page_veil: f32,
    /// Текущее прослушивание для отчётов `plays`.
    listen: Option<api::Listen>,
    /// Где была прокрутка на каждой странице.
    scroll_places: HashMap<(Section, Option<String>, Option<String>), f32>,
    /// Прокрутка ждёт, пока страница загрузится.
    scroll_wait: Option<f32>,
    listen_tick: Option<Instant>,
    /// После скольких секунд звучания уйдёт следующий промежуточный отчёт.
    listen_next: f32,
    /// Почему сменится трек: доиграл, пропущен, назад.
    change_reason: Option<&'static str>,
    /// То же для области под вкладками поиска и главной.
    area_veil: f32,
    /// Откуда въезжает страница.
    page_shift: (f32, f32),
    /// Насколько выехала верхняя строка трекбара, от 0 до 1.
    bar_top: f32,
    /// Что ещё закрывает новый трек Моей волны, от 1 до 0.
    track_veil: f32,
    shown_track: Option<String>,
    menu_fade: Fade<(Track, f32, f32, bool, bool)>,
    eq_fade: Fade<(f32, f32)>,
    dialog_fade: Fade<Dialog>,
    /// Плеер на всё окно: открыт ли и как далеко выехал.
    player_full: bool,
    full_lyrics: bool,
    portrait: Option<Portrait>,
    lyric_motion: lyric_pane::Motion,
    full_fade: Fade<()>,
    /// Открытый клип поверх всего окна.
    clip: Option<clips::Watch>,
    clip_ticket: u64,
    account_tries: u32,
    #[cfg(target_os="linux")]
    session_health: SessionHealth,
    /// Связь с Ynison, последнее общее состояние и что мы отправили последним.
    ynison: Option<ynison::Ynison>,
    ynison_state: ynison::Shared,
    ynison_sent: Option<(ynison::Local, Instant)>,
    clips_liked: Vec<api::Clip>,
    clips_like: Vec<api::Clip>,
    clips_loading: bool,
    concerts: Vec<api::Concert>,
    concerts_top: usize,
    concerts_loading: bool,
    concerts_error: bool,
    concert_cities: Vec<(u64, String)>,
    /// Город для концертов; `None` — «Рядом», как определит Яндекс.
    concert_city: Option<(u64, String)>,
    concert: Option<api::ConcertPage>,
    /// Важное сообщение Плюса над страницей.
    red_alert: Option<api::RedAlert>,
    clip_feed: Option<api::ClipFeed>,
    /// Средний цвет крупной обложки трека: им окрашен фон плеера на всё окно.
    cover_tints: HashMap<String, iced::Color>,
    // Cache the actual artwork, including album fallbacks and replacement thumbnails.
    sampled_accents: HashMap<iced::advanced::image::Id, iced::Color>,
    /// Цвет фона плеера на всё окно сейчас: догоняет цвет обложки играющего трека.
    full_tint: iced::Color,
    notice_fade: Fade<(String, bool)>,
    /// От чего запущена волна; пусто у обычной Моей волны.
    wave_title: Option<String>,
    /// Выбранные настройки волны и зёрна, к которым они добавляются.
    wave_tuning: [usize; 4],
    wave_draft: [usize; 4],
    wave_mix: mood::Tuning,
    mood_draft: Option<mood::Mix>,
    local_moods: mood::Cycle,
    wave_genre: String,
    genre_draft: String,
    more_genres: bool,
    calibration: wave_calibration::State,
    wave_base: Vec<String>,
    /// Текст: для какого трека он загружен, что загружается, куда прокручена страница.
    manual: manual_lyrics::State,
    songs: song_editor::State,
    bridge: bridge::State,
    lyrics: Option<(String, Option<api::Lyrics>)>,
    lyrics_rhythm: Option<rhythm::Guide>,
    speech: speech::State,
    /// Сколько строк синхронного текста сменилось на глазах и ушёл ли отчёт о просмотре.
    lyrics_seen: u32,
    lyrics_told: bool,
    lyrics_loading: Option<String>,
    lyrics_line: Option<usize>,
    /// Время следующей сверки с часами плеера, только при открытом тексте.
    lyrics_due: Option<Instant>,
    /// Позиция клика до завершения фонового seek.
    lyrics_jump: Option<(Instant, f32)>,
    /// Место в треке после перезапуска: действует, пока трек не запустили.
    resume: Option<Duration>,
    /// Чей это `resume`: после смены очереди на том же месте стоит другой трек.
    resume_for: Option<String>,
    /// Куда перемотать, как только трек запустится.
    resume_seek: Option<Duration>,
    /// Какая очередь уже на диске и когда запоминали место.
    session_key: Option<u64>,
    session_at: Option<Instant>,
    /// «Меньше ИИ»; пока не знаем ответа сервера, переключатель не работает.
    ai_less: Option<bool>,
    discography: Vec<Card>,
    /// Открытый микс: тег, название и его плейлисты карточками главной.
    tag: Option<(String, String)>,
    tag_lists: Vec<HomeItem>,
    tag_loading: bool,
    searches: Vec<String>,
    /// Другие альбомы исполнителя открытого альбома.
    album_others: Vec<Card>,
    /// Новые альбомы в жанре открытого альбома.
    album_genre: Vec<Card>,
    discography_partial: bool,
    discography_kind: ReleaseKind,
    discography_by_year: bool,
    /// Какой запрос релизов ждём: старые ответы отбрасываются.
    discography_key: Option<String>,
    /// Какую волну ждём: опоздавший ответ о прежней не должен её заменить.
    wave_wanted: u64,
    wave_request: Option<mood::Request>,
    wave_return: Option<wave_return::Standby>,
    album_request: Option<album_wave::AlbumEnd>,
    last_frame: Option<Instant>,
    error: Option<String>,
    preview: Option<Preview>,
}

#[cfg(target_os="linux")]
#[derive(Default)]
struct SessionHealth {
    generation: u64,
    reading: bool,
    temporary: bool,
    saving: bool,
    checking: bool,
    checked: Option<Instant>,
}

// Messages may be logged by the UI runtime. Never format a bearer token.
#[cfg(target_os="linux")]
#[derive(Clone)]
struct RestoredLogin(Option<String>);
#[cfg(target_os="linux")]
impl std::fmt::Debug for RestoredLogin {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str("RestoredLogin") }
}

#[derive(Clone, Debug)]
enum Message {
    KeyChord(String,bool),
    EditKey(&'static str),
    ResetKeys,
    PortraitOpen,
    PortraitList(String,Vec<String>),
    PortraitMove(i32),
    PortraitLoaded(String,Option<image::Handle>),
    PortraitZoom,
    PortraitClose,
    PinCopy,
    PinDone(Option<std::path::PathBuf>),
    ToggleVersion,
    Song(Box<song_editor::Action>),
    Library(Box<library_editor::Action>),
    Bridge(bridge::Action),
    SmartWave(bool),
    Bluetooth(smart_wave::Route),
    Studio(studio::Action),
    SaveFlac(Track),
    Legal(Option<usize>),
    LoginOpen,
    LoginFinished(bool),
    #[cfg(target_os="linux")]
    RestoreLogin,
    #[cfg(target_os="linux")]
    LoginRead(u64, RestoredLogin),
    #[cfg(target_os="linux")]
    KeepLogin(u64),
    #[cfg(target_os="linux")]
    LoginSaved(u64, bool),
    #[cfg(target_os="linux")]
    LoginChecked(u64, bool),
    Logout,
    Account(Result<(Profile, Vec<String>, Vec<String>), String>),
    AccountRetry,
    Back,
    Open(Section),
    ClipsLoaded(Result<(Vec<api::Clip>, Vec<api::Clip>), String>),
    /// Ynison: забрать пришедшее и отправить своё.
    YnisonTick,
    /// Очередь с другого устройства: общее состояние и её треки.
    YnisonResume(Option<String>,ynison::Shared,Option<Track>),
    YnisonQueue(ynison::Shared, Result<Vec<Track>, String>),
    ClipOpen(Vec<api::Clip>, usize),
    /// Клипы по ссылке `/video?ids=…`.
    ClipLink(Result<Vec<api::Clip>, String>, usize),
    ClipStream(u64, Result<Vec<(u32, String)>, String>),
    ClipCredits(u64, Result<Vec<(String, String)>, String>),
    ClipToggle,
    ClipSeek(f32),
    ClipSeekDone,
    ClipSeekBy(f32),
    ClipMove,
    ClipStep(bool),
    ClipPick(usize),
    ClipClose,
    ClipFull,
    ClipMenu(Option<clips::ClipMenu>),
    ClipSpeed(f32),
    ClipQuality(usize),
    ClipLike(api::Clip),
    ClipLiked(api::Clip, bool, Result<(), String>),
    ClipShare(api::Clip),
    ClipShelfPage(String, bool, usize),
    /// Лента концертов для города (`None` — «рядом»): сколько в топе и все концерты.
    ConcertsLoaded(Option<u64>, Result<(usize, Vec<api::Concert>), String>),
    ConcertCities(Result<Vec<(u64, String)>, String>),
    ConcertCityPick(Option<(u64, String)>),
    ConcertOpen(String),
    RedAlert(Result<Option<api::RedAlert>, String>),
    ConcertLoaded(String, Result<api::ConcertPage, String>),
    ClipFeed(Result<api::ClipFeed, String>),
    ClipFeedStart,
    /// Клипы ленты: номер открытия, сессия и клипы.
    ClipFeedLoaded(u64, Result<(String, Vec<api::Clip>), String>),
    Query(String),
    Search,
    Found(u64, SearchTab, String, Result<Found, String>),
    SearchTyped(u64),
    MenuLyrics,
    TrackInfoLoaded(String, Result<api::TrackDetails, String>),
    /// Включить похожий трек из окна сведений.
    TrackInfoPlay(usize),
    TrackInfoOpenPlayer,
    Filter(String),
    FilterTyped(u64),
    FilterLoaded(u64, Result<Vec<Track>, String>),
    SearchTabSet(SearchTab),
    ListOpen(Playlist),
    HomeLoaded(String, usize, Result<Home, String>),
    /// «Все» у блока, который ведёт дальше: на полный список жанра или другую страницу.
    HomeMore(usize),
    ChartRetry,
    ChartLoaded(Result<HomeBlock, String>),
    /// Полный список жанра или подборка редакции: название и карточки.
    CardsLoaded(String, Result<Vec<HomeItem>, String>),
    HomeTab(usize),
    /// Карусель листается на ряд вперёд или назад; число — сколько в ней карточек.
    ShelfPage(String, bool, usize),
    ShowAll(Shelf),
    /// Вкладка внутри блока главной.
    HomeBlockTab(usize, usize),
    HomePlay(usize, usize),
    HomeOpen(HomeItem),
    LikedPages(Result<(Vec<Card>, Vec<Card>, Vec<Card>), String>),
    Presaves(Result<Vec<Card>, String>),
    TopArtists(Result<Vec<Card>, String>),
    /// «Загрузить трек» в свой плейлист: окно выбора файлов.
    UploadPick(Playlist),
    PersonalPick,
    PersonalChosen(String, Vec<std::path::PathBuf>),
    PersonalDone(String, usize, Result<(Playlist, (usize, usize, Option<String>)), String>),
    UploadChosen(Playlist, Vec<std::path::PathBuf>),
    /// Загрузка закончилась: сколько загружено, сколько ещё обрабатывается, первая ошибка.
    UploadDone(Playlist, usize, (usize, usize, Option<String>)),
    DialogArtist(String),
    TrackEdited(Result<(), String>),
    /// Предсохранить альбом или снять предсохранение.
    Presave(Card),
    /// Ссылку или ярлык открыли, когда программа уже работала.
    LinkFromOutside(String),
    /// «Знакомо вам» на странице исполнителя: вкладка (в волне ли) и запуск трека из неё.
    FamiliarTab(bool),
    /// «Показать все» / «Свернуть» у «Знакомо вам».
    FamiliarAll(bool),
    FamiliarPlay(usize),
    ExtraTracksAll(bool),
    ExtraTrackPlay(usize),
    /// Дизлайк исполнителя на открытой странице или его снятие.
    ArtistDislike,
    ArtistDisliked(bool, Result<(), String>),
    /// Вкладка страницы дизлайков: треки или исполнители.
    DislikesTab(bool),
    AlbumLike,
    /// Порядок выпусков (сначала старые) и выбор сезона на странице подкаста.
    EpisodesOrder(bool),
    SeasonPick(Option<usize>),
    /// Отметка «прослушано» у выпуска или главы и у подкаста или книги целиком.
    EpisodeFinished(Track, bool),
    AlbumFinished(bool),
    Marked(Result<(), String>),
    ArtistLike,
    PageLikeSaved(Result<(), String>),
    LikesMore,
    LikesPage(usize, Result<Vec<Track>, String>),
    Scrolled(f32),
    WaveScrolled(WaveViewport),
    WaveDrawer(bool),
    Retry,
    ListReload,
    AlbumOpen(String, String),
    AlbumLoaded(String, Result<(Album, Vec<Track>), String>),
    ArtistOpen(String),
    ArtistByName(String),
    ArtistFound(String, Result<Found, String>),
    ArtistLoad(String),
    ArtistLoaded(String, Result<Artist, String>),
    ArtistTracks,
    ToggleMute,
    RepeatNext,
    ShuffleToggle,
    QualitySet(Quality),
    QueueToggle,
    QueueSource,
    PreviewQueueDown,
    PreviewArtistEnd,
    PreviewSearchTab(usize),
    PreviewType(usize),
    PreviewScroll(usize),
    PreviewFilter(usize),
    PreviewFocused(usize, bool),
    Frame(Instant),
    QueuePlay(usize),
    QueueRemove(usize),
    Like(Track),
    LikeSaved(Track, bool, Result<(), String>),
    WaveStart,
    /// Какая волна играла в прошлый раз.
    WaveLast(u64, Result<(Vec<String>, Option<String>), String>),
    WaveRetry(u64),
    /// Обратно к Моей волне без настроек.
    WaveReset,
    /// Группа настроек и выбранный вариант.
    WaveTune(usize, usize),
    WaveMood(Option<mood::Mix>),
    WaveApply,
    WaveGenre(String),
    WaveMoreGenres,
    WaveTuneReset,
    WaveSettings,
    ProfileSettings(bool),
    Calibration(wave_calibration::Action),
    LyricsToggle,
    LyricsLoaded(String, lyrics::Sources, u64, Result<manual_lyrics::Found, String>),
    ManualLyrics(u64, manual_lyrics::Action),
    LyricsRhythm(String, rhythm::Action),
    Speech(speech::Action),
    LyricsPulse,
    LyricsSeek(String, f32),
    /// Зёрна волны и подпись, откуда она запущена.
    WaveStartSeeds(Vec<String>, Option<String>),
    SearchWaveRetry(u64),
    WaveStarted(u64, bool, Vec<String>, Option<String>, Result<(Vec<String>, Wave, Vec<String>), String>),
    WaveMore(String, Result<Vec<Track>, String>),
    WordsLoaded(Vec<String>, Result<Vec<(String, api::WordCard)>, String>),
    WheelLoaded(Vec<String>, Result<(String, Vec<api::WheelItem>), String>),
    VibeRoomsLoaded(Result<Vec<api::VibeRoom>, String>),
    /// Создать Мою волну на двоих и скопировать ссылку-приглашение.
    VibeCreate,
    VibeCreated(Result<api::VibeRoom, String>),
    /// Пришла комната по ссылке-приглашению.
    VibeInvite(Result<api::VibeRoom, String>),
    VibeJoin(String),
    VibeJoined(Result<api::VibeRoom, String>),
    VibeListen(api::VibeRoom),
    VibeCopy(String),
    VibeExit(String),
    VibeExited(String, Result<(), String>),
    /// Нажата подсказка колеса по её месту.
    WheelPick(usize),
    /// Повернуть колесо на столько шагов.
    WheelSpin(f32),
    WheelToggle,
    KeepTrackToggle,
    UncensorToggle,
    CatalogToggle,
    OwnInWaveToggle,
    RestoredInWaveToggle,
    RestoredWave(Result<Vec<Track>, String>),
    /// «Скачать в файл»: трек с тегами и обложкой в «Загрузки».
    SaveToFile(Track),
    FileSaved(String, Result<std::path::PathBuf, String>),
    /// Показать сохранённый файл в проводнике.
    RevealFile(std::path::PathBuf),
    OwnWave(Result<Vec<Track>, String>),
    /// Клик по вкладке боковой панели.
    TabOpen(Section),
    WindowPrefSet(settings::WindowPrefs),
    DiscordSet(discord::Prefs),
    KeyboardSet(keylight::Prefs),
    KeyboardOpenRgbAddr(String),
    KeyboardReconnect,
    VolumeWheelToggle,
    SpeedControlToggle,
    SpeedStepSet(u8),
    PitchToggle,
    ReverbSet(u8),
    EightDToggle,
    EightDModeSet(spatial::EightDMode),
    EightDPeriod(f32),
    EightDSmoothness(f32),
    EightDDepth(f32),
    EightDSensitivity(f32),
    EightDSave,
    LyricsSourcesSet(lyrics::Sources),
    LyricsSizeSet(u8),
    /// Кнопка скорости: шаг вверх или вниз (колесо), 0 — обычная скорость.
    SpeedStep(i8),
    /// Колесо над кнопкой скорости: на сколько щелчков.
    SpeedWheel(f32),
    VolumeStepSet(u8),
    TrackStyleSet(settings::TrackStyle),
    VolumeStepText(String),
    SpeedStepText(String),
    SpeedText(String),
    ReverbText(String),
    /// Колесо мыши над плеером: на сколько щелчков.
    VolumeWheel(f32),
    SettingsTabSet(SettingsTab),
    SettingsQuery(String),
    FocusSettingsSearch,
    SettingJump(settings_find::Hit),
    SettingOffset(settings_find::Hit, f32),
    SettingInfo(&'static str),
    /// Раскрыть колесо или вернуться к волне.
    WheelShow(bool),
    StationQuery(String),
    StationGroup(usize),
    StationPlay(String,String),
    StationsLoaded(Option<String>,Vec<stations::Station>),
    /// Прокрутка над колесом в щелчках колёсика: дробные копятся до целого шага.
    WheelScroll(f32),
    /// Открыть или свернуть рассказ к карточке трека.
    WordOpen(String),
    WordBigLoaded(String, Result<api::WordBig, String>),
    /// Оценка карточки трека: `like` или `dislike`.
    WordRate(String, &'static str),
    WordRated(String, String, Result<(), String>),
    Cover(String, Arc<str>, image::Handle, Option<iced::Color>),
    /// Обложка не скачалась: её можно будет запросить снова чуть позже.
    CoverFailed(String, Arc<str>),
    PlaylistsLoaded(String, Result<Vec<Playlist>, String>),
    FilterPlaylists(PlaylistFilter),
    PlaylistOpen(usize),
    PinPlay(usize),
    PinPage(usize),
    PinMenu(usize),
    PinTracks(u64, Playlist, String, Result<Vec<Track>, String>),
    OpenLink(&'static str),
    /// Ссылка из ответа Яндекса, например официальная страница исполнителя.
    OpenUrl(String),
    /// Все релизы выбранного типа.
    DiscographyOpen(ReleaseKind),
    ArtistRecords(String, Option<String>, Result<discography::Groups,String>),
    /// Сортировка по дате выхода или по популярности.
    DiscographySort(bool),
    RetryDiscography,
    TagLoaded(String, Result<(Option<String>, Vec<HomeItem>), String>),
    /// Повторить недавний запрос.
    SearchAgain(String),
    SearchHistoryClear,
    DiscographyLoaded(String, Result<discography::Groups, String>),
    /// Другие альбомы исполнителя для страницы альбома.
    AlbumOthers(String, Result<api::Releases, String>),
    AlbumGenre(String, Result<Vec<Card>, String>),
    /// Мастер первого запуска: нужен ли, жанры, выбор жанра, исполнители, выбор и завершение.
    WizardNeeded(Result<bool, String>),
    WizardGenres(Result<Vec<(String, String)>, String>),
    WizardGenre(usize),
    WizardArtists(String, Result<Vec<Card>, String>),
    WizardToggle(String),
    WizardFinish,
    WizardDone(Result<(), String>),
    /// Окно закрывают: сначала надо запомнить, что играло.
    Quit,
    /// Новая сессия для волны, восстановленной после запуска.
    WaveResumed(u64, Vec<String>, Result<(api::Wave, Option<Vec<String>>), String>),
    AiLessLoaded(Result<bool, String>),
    AiLessSet(bool),
    AiLessSaved(Result<(), String>),
    KidsSaved(Result<(), String>),
    PinsLoaded(Result<Vec<Pin>, String>),
    /// Пора сверить коллекцию с Яндексом.
    SyncTick,
    /// Ответ сверки: число лайков здесь на момент запроса и новые номера с ревизией, если что-то менялось.
    LikesSynced(u64, Result<Option<(Vec<String>, u64)>, String>),
    CatalogSynced(Result<bool, String>),
    CatalogTracksMigrated(Vec<Track>),
    Noop,
    PlaylistLoaded(String, Result<Vec<Track>, String>),
    SimilarLoaded(String, Result<Vec<HomeItem>, String>),
    LinkTrack(u64, String, Result<Option<Track>, String>),
    LinkPlaylist(u64, Result<Playlist, String>),
    MenuOpen(Track),
    ExportResolved(Option<String>,Option<export::Offer>),
    QueueMenu(usize),
    MenuAction(track_menu::Action, Box<Message>),
    MenuClose,
    MenuArtists,
    ArtistPicker(Track),
    ArtistPortrait(String, Option<Card>),
    MenuLists,
    DialogOpen(Dialog),
    DialogInput(String),
    DialogConfirm,
    PlaylistCreated(Result<Playlist, String>),
    PlaylistRenamed(String, String, Result<(), String>),
    PlaylistDeleted(String, Result<(), String>),
    TrackAdd(Track, Playlist),
    TrackAdded(String, String, Result<(), String>),
    TrackRemove(Track),
    TrackRemoved(Result<(), String>),
    /// Нажали на недоступный трек.
    Unavailable,
    /// Эквалайзер: открыть из трекбара, включить, выбрать пресет, сдвинуть полосу или предусиление, отпустить ползунок.
    EqOpen,
    /// Перетаскивание трека: взяли за ручку, курсор над строкой (номер и высота в ней), отпустили.
    /// Своя обложка плейлиста: выбрать картинку и загрузить; ответ — адрес новой обложки,
    /// `None` в нём — окно выбора закрыли.
    CoverPick(Playlist),
    /// Меню «…» страницы: открыть и выбрать пункт (меню закрывается, пункт выполняется).
    PageMenuOpen,
    PageMenuPick(Box<Message>),
    /// Отменить удаление; время на отмену вышло.
    Undo,
    UndoExpire(u64),
    CoverUploaded(Playlist, Result<Option<Option<String>>, String>),
    DragStart(DragList, usize),
    /// Tab и Shift+Tab: следующее или предыдущее поле ввода.
    FocusMove(bool),
    Enter,
    /// Курсор над строкой или карточкой: номер и место внутри неё по высоте или ширине.
    DragOver(usize, f32),
    ListsMoved(Result<(), String>),
    DragEnd,
    TrackMoved(Result<(), String>),
    CollectionTop,
    StopScroll,
    CrossfadeToggle,
    ForwardBlendToggle,
    FadeSeconds(u8),
    PersistFade,
    DjToggle,
    NormalizeToggle,
    BoostToggle,
    LiteToggle,
    WordsToggle,
    /// Проверка связи без сети и её итог.
    OnlineCheck,
    OnlineChecked(Result<(), String>),
    /// Скачать треки, итог одного трека, убрать скачанные по номерам, убрать всё.
    Download(Vec<Track>),
    Downloaded(u64, String, Result<std::sync::Arc<offline::Staged>, String>),
    DownloadRemove(Vec<String>),
    DownloadsClear,
    /// Остановить очередь, сохранив оставшиеся номера.
    DownloadStop,
    /// Загружаем «Мне нравится» по одной странице.
    DownloadLikes,
    DownloadResume,
    DismissDownloads,
    LikesForDownload(u64,Vec<Track>),
    KidsToggle,
    BooksToggle,
    ConcertsToggle,
    /// Следующая скорость подкаста или книги по кругу.
    SpeedNext,
    LookSet(Look),
    /// Проверка темы Windows, пока выбрано «Как в системе».
    SystemLookCheck,
    EqToggle,
    EqPreset(usize),
    EqBand(usize, f32),
    EqPreamp(f32),
    EqSave,
    /// Плеер на всё окно: открыть или закрыть.
    FullToggle,

    /// Ответ, какие треки очереди сейчас можно слушать.
    Availability(Result<Vec<(String, bool)>, String>),
    HistoryLoaded(Result<api::History, String>),
    DislikesLoaded(Result<Vec<Track>, String>),
    ChipsLoaded(String, Result<Vec<(String, String, Vec<String>)>, String>),
    TrailerLoaded(String, Result<Option<(String, Vec<Track>)>, String>),
    TrailerPlay,
    /// Ответ на предупреждение: открыть страницу или уйти назад.
    UnsafeAnswer(bool),
    /// Выбрать фильтр над списком; `None` — «Всё».
    Chip(Option<String>),
    /// Следующие треки истории при прокрутке к концу.
    HistoryMore(Result<api::History, String>),
    LikedLists(String, Result<Vec<Playlist>, String>),
    ListLike(Playlist),
    ListMeta(String, Result<(String, String, Option<api::Updated>), String>),
    Visibility(Playlist),
    Pin(PinRef),
    PinSaved(Result<(), String>),
    CopyText(String),
    SimpleSaved(Result<(), String>),
    Dislike(Track),
    DislikeSaved(String, bool, Result<(), String>),
    PlayNext(Track),
    PlayLast(Track),
    TrackWave(Track),
    OpenAlbum(Track),
    CopyLink(Track),
    StartReport(Track),
    ReportReason(sharing::Problem),
    ReportComment(String),
    ForgetReport,
    OpenReport,
    CopyTitle,
    NoticeClear(u64),
    WindowReady(Option<isize>),
    WindowFocus(bool),
    WindowSize(Size),
    /// Крестик окна: во время музыки окно уходит в трей, как у оригинала.
    CloseWindow,
    CaptionMinimize,
    CaptionCloseHover(bool),
    /// Полосу заголовка надо перерисовать: наведение на «развернуть», фокус окна.
    CaptionRefresh,
    SpoofOpen(Box<SpoofForm>),
    SpoofTitle(String),
    SpoofArtists(String),
    SpoofCover(String),
    SpoofCoverPick,
    SpoofCoverChosen(Option<std::path::PathBuf>),
    SpoofAudioPick,
    SpoofAudioChosen(Option<std::path::PathBuf>),
    SpoofAudioClear,
    SpoofAutoToggle,
    SpoofSave,
    SpoofReset,
    SpoofTrack(Result<Vec<Track>, String>),
    SpoofLists(String, Result<SpoofLists, String>),
    SkinSet(Skin),
    CoverThemeToggle,
    ThemeToggle(ThemeSwitch),
    ThemeSet(ThemeKnob, f32),
    GlassToggle,
    /// Проверить обновления; `true` — по кнопке, тогда виден и ответ «новее нет».
    UpdateCheck(bool),
    /// Перезапуск, чтобы применить новую отрисовку.
    RenderRestart,
    UpdateChecked(bool, Result<Option<update::Release>, String>),
    UpdateInstall,
    UpdateProgress(u64, u64),
    UpdateDone(Result<(), String>),
    UpdateSkip,
    #[cfg(windows)]
    UpdateDismiss,
    UpdateAutoToggle,
    NewsOpen,
    /// Ползунок отпустили: настройки на диск.
    CustomSave,
    BackdropReady(Result<std::path::PathBuf, String>),
    /// Загрузить версию без цензуры в «Загруженное»: сначала сверка с ним.
    UcUpload(Vec<Track>),
    UcSynced(Vec<Track>, Result<HashMap<String, String>, String>),
    UcUploaded(String, Result<(String, bool), String>),
    /// Окно выбора по номерам треков страницы.
    UcPickOpen(Vec<String>),
    UcPickLoaded(Result<(HashMap<String, String>, Vec<Track>, HashSet<String>), String>),
    UcPickToggle(String),
    UcPickAll,
    UcPickGo,
    SpoofMove(SpoofList, usize, bool),
    SpoofRemove(SpoofList, usize),
    SpoofSearch(SpoofList, String),
    SpoofSearchRun(SpoofList, u64),
    SpoofFound(SpoofList, u64, Result<Vec<SpoofItem>, String>),
    SpoofAdd(usize),
    SpoofAsYandex,
    Tray(tray::Event),
    Media(media::Event),
    Play(Section, usize),
    Started(u64, source_plan::Choice, Result<api::Sound, source_plan::Failure>),
    SourcePick(u64,source_plan::Choice),
    Traffic(traffic::Action),
    Toggle,
    OutputChanged,
    RetryOutput,
    Next,
    Previous,
    Tick,
    Seek(f32),
    SeekDone,
    /// Горячие клавиши: перемотка и громкость на шаг, оценка играющего трека.
    SeekBy(f32),
    VolumeBy(f32),
    LikeCurrent,
    DislikeCurrent,
    Forward,
    Seeked(u64, Result<(), String>),
    Volume(f32),
}

impl App {
    fn new(preview: Option<Preview>) -> (Self, Task<Message>) {
        let (player, error) = match Player::new() {
            Ok(p) => (Some(p), None),
            Err(e) => (None, Some(e)),
        };
        let mut saved = settings::load();
        // Для проверки оформления тему можно подменить, не трогая настройки: TUNE_LOOK=light.
        if let Some(look) = std::env::var("TUNE_LOOK").ok().and_then(|code| Look::ALL.into_iter().find(|look| look.label() == code || format!("{look:?}").eq_ignore_ascii_case(&code))) {
            saved.look = look;
        }
        if let Some(skin) = std::env::var("TUNE_SKIN").ok().and_then(|code| Skin::ALL.into_iter().find(|skin| skin.code().eq_ignore_ascii_case(&code) || skin.label().eq_ignore_ascii_case(&code))) {
            saved.skin = skin;
        }
        // Тема ставится до первого кадра, чтобы окно не мигнуло чужими цветами.
        ui::set_light(look_light(saved.look) && !saved.skin.has_backdrop());
        ui::set_skin(saved.skin);
        let downloads = offline::load();
        #[cfg(windows)]
        let token = api::load_token();
        #[cfg(target_os="linux")]
        let token: Option<String> = None;
        let token_known = token.is_some();
        let task = match &token {
            Some(token) => load_account(token.clone()),
            #[cfg(target_os="linux")]
            None if api::has_session_file() => Task::done(Message::RestoreLogin),
            None => Task::done(Message::LoginOpen),
        };
        // Проверка запуска: коллекцию открыли раньше, чем пришёл аккаунт.
        let (preview, task) = match preview {
            Some(Preview::CollectionEarly) => (None, Task::batch([task, Task::done(Message::Open(Section::Collection))])),
            preview => (preview, task),
        };
        let app = Self {
            legal:None,
            screen: token.map_or(Screen::Login(false), Screen::Main),
            section: Section::Wave,
            history: Vec::new(),
            profile: None,
            query: String::new(),
            results: Vec::new(),
            home: Home::default(),
            home_tab: 0,
            home_loading: false,
            chart_loading: false,
            home_page: Section::Home,
            landing_tabs: [0; 4],
            wizard: Wizard::default(),
            landing: None,
            home_skeleton: String::new(),
            progress: HashMap::new(),
            progress_at: None,
            drag: None,
            hwnd: None,
            upd: update::load(),
            upd_found: None,
            #[cfg(windows)]
            upd_dismissed: None,
            upd_status: UpdStatus::Idle,
            page_menu: None,
            page_menu_fade: Fade::new(POPUP_OPEN, POPUP_CLOSE),
            pending: None,
            shelf_pages: HashMap::new(),
            block: None,
            home_block_tabs: HashMap::new(),
            found: Found::default(),
            search_tab: SearchTab::All,
            searched: false,
            search_cache: HashMap::new(),
            catalog_version: uncensor::version(),
            liked_albums: Vec::new(),
            presaved: Vec::new(),
            top_artists: Vec::new(),
            liked_artists: Vec::new(),
            disliked_artists: Vec::new(),
            dislikes_artists: false,
            familiar_wave: false,
            familiar_all: false,
            extra_tracks_all: false,
            searching: false,
            search_id: 0,
            pending_link: None,
            linked_track: None,
            link_request: 0,
            uid: None,
            liked_ids: Vec::new(),
            liked_set: HashSet::new(),
            disliked: HashSet::new(),
            likes_revision: 0,
            likes_edits: 0,
            sync_ticks: 0,
            menu: None,
            menu_offer:None,
            menu_artists: false,
            menu_lists: false,
            dialog: None,
            dialog_text: String::new(),
            report_drafts: Default::default(),
            dialog_artist: String::new(),
            uploading: 0,
            uc_uploaded: everywhere::uploaded(),
            uc_queue: VecDeque::new(),
            uc_now: None,
            uc_batch: 0,
            uc_done: 0,
            uc_moved: false,
            uc_failed: Vec::new(),
            uc_pick: None,
            history_tracks: Vec::new(),
            history_blocks: Vec::new(),
            history_lines: Vec::new(),
            history_rest: Vec::new(),
            history_paging: false,
            history_loading: false,
            download_ids: downloads.iter().map(|saved| saved.track.id.clone()).collect(),
            download_tracks: downloads.iter().map(|saved| saved.track.clone()).collect(),

            downloads_uncensor_version: 0,
            downloads,
            batch: download_queue::Batch::default(),
            download_queue: VecDeque::new(),
            download_now: None,
            download_done: 0,
            download_failed: 0,
            download_batch: 0,
            offline: false,
            online_checking: false,
            track_info: None,
            filter: String::new(),
            filter_tracks: Vec::new(),
            chips: Vec::new(),
            trailer: None,
            unsafe_ok: HashSet::new(),
            chips_key: String::new(),
            chips_cache: HashMap::new(),
            chip_places: HashMap::new(),
            chip_restore: None,
            chips_shown: 1.0,
            tab: Section::Wave,
            tabs: HashMap::new(),
            chip: None,
            filter_loading: false,
            filter_id: 0,
            disliked_list: Vec::new(),
            liked_lists: Vec::new(),
            playlist_filter: PlaylistFilter::All,
            playlist_likes: Vec::new(),
            playlist_links: Vec::new(),
            list_meta: None,
            list_updated: None,
            notice: None,
            liked: Vec::new(),
            likes_loading: false,
            pins: Vec::new(),
            pin_menu: None,
            pin_fade: Fade::new(POPUP_OPEN, POPUP_CLOSE),
            pin_wanted: 0,
            pin_saving: 0,
            playlists: Vec::new(),
            playlists_loading: false,
            remote_sync_gen: uncensor::remote_sync_generation(),
            playlist: None,
            playlist_tracks: Vec::new(),
            album: None,
            episodes: Vec::new(),
            episodes_old_first: false,
            season: None,
            artist: None,
            artist_loading: None,
            preloaded: None,
            covers: HashMap::new(),
            cover_fades: HashMap::new(),
            cover_failed: RefCell::new(HashMap::new()),
            requested: RefCell::new(HashMap::new()),
            cover_sources: HashMap::new(),
            shared_covers: Arc::default(),
            likes_from: 0,
            list_offset: 0.0,
            wave_viewport: None,
            retry: None,
            media: None,
            failures: 0,
            player,
            queue: Vec::new(),
            wave: None,
            wave_pending: None,
            queue_title: None,
            queue_from: QueueFrom::Unknown,
            similar: Vec::new(),
            preview_end: false,
            queue_scroll: None,
            wave_queue: false,
            wave_repeat: false,
            after_track: None,
            wave_loading: false,
            wave_fetching: false,
            vibe_rooms: Vec::new(),
            vibe_busy: false,
            wheel: None,
            wheel_key: None,
            wheel_feedbacks: Vec::new(),
            wheel_turn: 0.0,
            wheel_target: 0.0,
            wheel_on: saved.wheel,
            keep_track: saved.keep_track,
            own_in_wave: saved.own_in_wave,
            notice_action: None,
            own_wave: Vec::new(),
            own_wave_at: None,
            own_wave_used: HashSet::new(),
            own_wave_last: true,
            restored_in_wave: saved.restored_in_wave,
            restored_wave: Vec::new(),
            restored_at: None,
            restored_gap: restored_gap(),
            wave_repelled_artists: RefCell::new(HashSet::new()),
            wave_repelled_genres: RefCell::new(HashSet::new()),
            uncensor: { uncensor::set_enabled(saved.uncensor); saved.uncensor },
            catalog: { uncensor::set_catalog_enabled(saved.catalog); saved.catalog },
            window_prefs: saved.window,
            discord_prefs: discord::load(),
            keyboard_prefs: keylight::load(),
            volume_wheel: saved.volume_wheel,
            volume_step: saved.volume_step,
            track_style: saved.track_style,
            menu_usage: saved.menu_usage,
            queue_menu_index: None,
            seek_spectrum: seek::TrackSpectrum::default(),
            speed_control: saved.speed_control,
            speed_step: saved.speed_step,
            pitch: saved.pitch,
            reverb: saved.reverb,
            eight_d: saved.eight_d,
            lyrics_sources: saved.lyrics,
            lyrics_size: saved.lyrics_size,
            skin: saved.skin,
            cover_theme: saved.cover_theme,
            palette_tint: iced::Color::TRANSPARENT,
            themes: saved.themes,
            glass: GlassPrefs { on: saved.glass.on || std::env::var_os("TUNE_GLASS").is_some(), ..saved.glass },
            backdrop: None,
            backdrop_loading: false,
            was_visible: START_VISIBLE.load(Ordering::Relaxed),
            // Экран загрузки, пока не пришёл аккаунт. У предпросмотров его нет: им нужна страница.
            splash: (token_known && matches!(preview, None | Some(Preview::Splash))).then(|| (Instant::now(), None)),
            lyrics_closing: None,
            wheel_rest: 0.0,
            volume_step_text: saved.volume_step.to_string(),
            speed_step_text: speed_label(saved.speed_step),
            speed_text: speed_label(saved.speed),
            reverb_text: saved.reverb.to_string(),
            notice_quick: false,
            caption_close_hover: false,
            spoof: None,
            discord: None,
            discord_sent: None,
            keyboard: None,
            keyboard_lyrics: None,
            keyboard_last_sync: None,
            keys: shortcuts::Keys::load(),
            settings_tab: SettingsTab::Main,
            settings_find: Default::default(),
            wheel_open: false,
            wave_drawer: Fade::new(0.20, 0.15),
            station_group:0,
            station_query:String::new(),
            station_loaded:false,
            station_list:stations::catalogue(&serde_json::Value::Null),
            wheel_reveal: 0.0,
            wheel_scroll: 0.0,
            wheel_arrow: 0.0,
            word_for: None,
            word_level: 0.0,
            word_grow: 0.0,
            word_shut: false,
            word_bigs: HashMap::new(),
            words: HashMap::new(),
            words_asked: HashSet::new(),
            words_viewed: Vec::new(),
            words_viewed_big: Vec::new(),
            word_open: None,
            play_id: 0,
            current: None,
            active: false,
            starting: false,
            position: Duration::ZERO,
            seeking: None,
            seeks: crossfade::Seeks::default(),
            volume: saved.volume,
            muted: saved.muted,
            repeat: saved.repeat,
            shuffle: saved.shuffle,
            queue_order: queue_order::Order::default(),
            studio: studio::Studio::new(saved.pure),
            quality: saved.quality,
            eq: saved.eq,
            crossfade: saved.crossfade,
            forward_blend: saved.forward_blend,
            fade_seconds: dj::fade_seconds(),
            dj: dj::enabled(),
            dj_learning: dj::Learning::load(),
            dj_prepared: None,
            dj_scanned: None,
            normalize: saved.normalize,
            lite: saved.lite,
            vibe_time: 0.0,
            vibe_speed: 0.0,
            vibe_levels: [0.0; 3],
            kids: saved.kids,
            books_tab: saved.books,
            concerts_tab: saved.concerts,
            words_on: saved.words,
            speed: saved.speed,
            look: saved.look,
            cross_plan: None,
            sound: None,
            traffic: traffic::Settings::load(),
            restart: None,
            starting_paused: false,
            unhold: false,
            forward: Vec::new(),
            eq_menu: None,
            page_veil: 0.0,
            listen: None,
            scroll_places: HashMap::new(),
            scroll_wait: None,
            listen_tick: None,
            listen_next: LISTEN_REPORT,
            change_reason: None,
            area_veil: 0.0,
            page_shift: (0.0, 0.0),
            bar_top: 0.0,
            track_veil: 0.0,
            shown_track: None,
            menu_fade: Fade::new(POPUP_OPEN, POPUP_CLOSE),
            eq_fade: Fade::new(POPUP_OPEN, POPUP_CLOSE),
            dialog_fade: Fade::new(DIALOG_OPEN, DIALOG_CLOSE),
            player_full: false,
            full_lyrics: false,
            portrait: None,
            lyric_motion: Default::default(),
            full_fade: Fade::new(FULL_OPEN, FULL_CLOSE),
            clip: None,
            clip_ticket: 0,
            account_tries: 0,
            #[cfg(target_os="linux")]
            session_health: SessionHealth::default(),
            ynison: None,
            ynison_state: ynison::Shared::default(),
            ynison_sent: None,
            clips_liked: Vec::new(),
            clips_like: Vec::new(),
            clips_loading: false,
            concerts: Vec::new(),
            concerts_top: 0,
            concerts_loading: false,
            concerts_error: false,
            concert_cities: Vec::new(),
            concert_city: concerts::load_city(),
            concert: None,
            red_alert: None,
            clip_feed: None,
            cover_tints: HashMap::new(),
            sampled_accents: HashMap::new(),
            full_tint: ui::c().tile,
            notice_fade: Fade::new(NOTICE_OPEN, NOTICE_CLOSE),
            wave_title: None,
            wave_tuning: saved.wave,
            wave_draft: saved.wave,
            wave_mix: saved.wave_mix,
            mood_draft: saved.wave_mix.point,
            local_moods: Default::default(),
            wave_genre: mood::load(),
            genre_draft: String::new(),
            more_genres: false,
            calibration: Default::default(),
            wave_base: vec![api::MY_WAVE.to_string()],
            manual: manual_lyrics::State::default(),
            songs: song_editor::State::default(),
            bridge: bridge::State::default(),
            lyrics: None,
            lyrics_rhythm: None,
            speech: speech::State::load(),
            lyrics_seen: 0,
            lyrics_told: false,
            lyrics_loading: None,
            lyrics_line: None,
            lyrics_due: None,
            lyrics_jump: None,
            resume: None,
            resume_for: None,
            resume_seek: None,
            session_key: None,
            session_at: None,
            ai_less: None,
            discography: Vec::new(),
            tag: None,
            tag_lists: Vec::new(),
            tag_loading: false,
            searches: session::searches(),
            album_others: Vec::new(),
            album_genre: Vec::new(),
            discography_partial: false,
            discography_kind: ReleaseKind::Album,
            discography_by_year: false,
            discography_key: None,
            wave_wanted: 0,
            wave_request: None,
            wave_return: None,
            album_request: None,
            last_frame: None,
            error,
            preview,
        };
        app.apply_volume();
        app.apply_speed();
        if let Some(player) = &app.player {
            player.set_eq(if app.studio.pure { Default::default() } else { app.eq });
        }
        (app, Task::batch([task, window_handle(), window::latest().then(|id| id.map_or(Task::none(), window::size)).map(Message::WindowSize)]))
    }

    fn animating(&self) -> bool {
        if !caption::visible() {
            return false;
        }
        self.ui_animating()
            || self.clip.as_ref().is_some_and(clips::Watch::moving)
            || (self.keyboard_preview_shown() && (self.keyboard_prefs.enabled || self.is_playing()))
    }

    /// Анимации интерфейса: им нужен каждый кадр монитора.
    fn ui_animating(&self) -> bool {
        if !caption::visible() {
            return false;
        }
        if self.lyric_motion.busy() || (self.cover_theme && self.palette_tint!=self.palette_target()) { return true; }
        self.splash.is_some() || self.pin_fade.busy() || self.drag.is_some() || self.queue_scroll.is_some() || self.page_veil > 0.0 || self.area_veil > 0.0 || self.track_veil > 0.0 || self.bar_top != self.bar_top_target() || !self.cover_fades.is_empty() || self.menu_fade.busy() || self.eq_fade.busy() || self.chips_shown < 1.0 || self.lyrics_closing.is_some() || self.page_menu_fade.busy() || self.dialog_fade.busy() || self.full_fade.busy() || self.vibe_moving() || (self.full_fade.item.is_some() && !same_color(self.full_tint, self.full_target())) || self.notice_fade.busy() || self.wheel_turn != self.wheel_target || self.wheel_reveal != if self.wheel_open { 1.0 } else { 0.0 }
            || self.wave_drawer.busy()
            || (self.wheel_ready() && self.wheel_arrow < 1.0)
            || self.word_now() != self.word_for
            || (self.word_for.is_some() && self.word_level < 1.0)
            || self.word_grow != self.word_grow_target()
            || self.word_shut
    }

    /// Рассказ раскрыт, когда он уже пришёл и его не сворачивают.
    fn word_grow_target(&self) -> f32 {
        let ready = self.word_open.as_ref().is_some_and(|(_, big)| big.is_some());
        if ready && !self.word_shut { 1.0 } else { 0.0 }
    }

    /// Сколько места занимает основная часть окна.
    fn main_width(&self) -> f32 {
        let (width, _) = *WINDOW.lock().unwrap();
        width - sidebar_width(width) - 12.0
    }

    /// Свой обычный плейлист: его можно менять.
    fn is_favorites(&self, list: &Playlist) -> bool {
        list.source == Source::Playlist && list.kind == FAVORITES_KIND && self.uid.as_deref() == Some(list.owner.as_str())
    }

    /// Источник очереди для файла сессии: после запуска очередь помнит, откуда играла.
    fn queue_from_value(&self) -> serde_json::Value {
        use serde_json::json;
        match &self.queue_from {
            QueueFrom::Unknown => serde_json::Value::Null,
            QueueFrom::List(list) => json!({
                "type": if list.source == Source::Album { "album" } else { "playlist" },
                "owner": list.owner, "kind": list.kind, "title": list.title, "count": list.count, "cover": list.cover,
            }),
            QueueFrom::Artist(id) => json!({ "type": "artist", "id": id }),
            QueueFrom::Familiar(id) => json!({ "type": "familiar", "id": id }),
            QueueFrom::Likes => json!({ "type": "likes" }),
            QueueFrom::History => json!({ "type": "history" }),
            QueueFrom::Dislikes => json!({ "type": "dislikes" }),
            QueueFrom::Search => json!({ "type": "search" }),
            QueueFrom::Downloads => json!({ "type": "downloads" }),
        }
    }

    fn queue_from_saved(v: &serde_json::Value) -> QueueFrom {
        let text = |key: &str| v[key].as_str().unwrap_or_default().to_string();
        let list = |source| Playlist { source, owner: text("owner"), kind: text("kind"), title: text("title"), count: v["count"].as_u64().unwrap_or(0), cover: v["cover"].as_str().map(str::to_string) };
        match v["type"].as_str() {
            Some("album") => QueueFrom::List(list(Source::Album)),
            Some("playlist") => QueueFrom::List(list(Source::Playlist)),
            Some("artist") => QueueFrom::Artist(text("id")),
            Some("familiar") => QueueFrom::Familiar(text("id")),
            Some("likes") => QueueFrom::Likes,
            Some("history") => QueueFrom::History,
            Some("dislikes") => QueueFrom::Dislikes,
            Some("search") => QueueFrom::Search,
            Some("downloads") => QueueFrom::Downloads,
            _ => QueueFrom::Unknown,
        }
    }

    fn queue_from_list(&self, list: Playlist) -> QueueFrom {
        if self.is_favorites(&list) {
            QueueFrom::Likes
        } else if list.source == Source::Artist {
            QueueFrom::Artist(list.kind)
        } else {
            QueueFrom::List(list)
        }
    }

    /// Что показать из ответа сервера: без повторов.
    fn pins_shown(&self, pins: Vec<Pin>) -> Vec<Pin> {
        let mut seen = HashSet::new();
        pins.into_iter().filter(|pin| seen.insert(pin.key())).collect()
    }

    /// Сразу показывает новый закреп по тому, что уже известно о странице.
    fn pin_show(&mut self, target: &PinRef) -> Task<Message> {
        let pin = match target {
            PinRef::Wave(seeds) => {
                let title = self.wave_title.clone().unwrap_or_else(|| "Волна".to_string());
                Some(Pin { target: PinTarget::Wave(seeds.clone()), title, subtitle: "Волна".to_string(), cover: None, round: true, color: None })
            }
            PinRef::Album(id) => self.album.as_ref().filter(|album| album.id == *id).map(|album| {
                let list = Playlist { cover: album.cover.clone(), ..Playlist::album(id, &album.title) };
                Pin { target: PinTarget::List(list), title: album.title.clone(), subtitle: "Альбом".to_string(), cover: album.cover.clone(), round: false, color: None }
            }),
            PinRef::Artist(id) => self.artist.as_ref().filter(|artist| artist.id == *id).map(|artist| {
                let list = Playlist { cover: artist.cover.clone(), ..Playlist::artist(id, &artist.name) };
                Pin { target: PinTarget::List(list), title: artist.name.clone(), subtitle: "Исполнитель".to_string(), cover: artist.cover.clone(), round: true, color: None }
            }),
            // «Мне нравится» открыто отдельной страницей, а не как плейлист.
            PinRef::Playlist(owner, kind) if kind == FAVORITES_KIND => {
                let list = Playlist { source: Source::Playlist, owner: owner.clone(), kind: kind.clone(), title: "Мне нравится".to_string(), count: 0, cover: None };
                Some(Pin { title: list.title.clone(), subtitle: "Плейлист".to_string(), cover: None, target: PinTarget::List(list), round: false, color: None })
            }
            PinRef::Playlist(..) => self.playlist.clone().map(|list| Pin { title: list.title.clone(), subtitle: "Плейлист".to_string(), cover: list.cover.clone(), target: PinTarget::List(list), round: false, color: None }),
        };
        let Some(pin) = pin else { return Task::none() };
        let job = pin.cover.clone().map(|cover| (format!("{PIN_COVER_PREFIX}{}", pin.key()), cover));
        self.pins.insert(0, pin);
        self.fetch_cover_jobs(job.into_iter().collect(), "100x100")
    }

    /// Сейчас играет то, что на этом закрепе.
    fn pin_active(&self, pin: &Pin) -> bool {
        match &pin.target {
            PinTarget::Wave(seeds) => self.wave_queue && self.wave_base == *seeds,
            PinTarget::List(_) if self.wave_queue => false,
            PinTarget::List(list) => match (&self.queue_from, self.queue_from_list(list.clone())) {
                (QueueFrom::Likes, QueueFrom::Likes) => true,
                (QueueFrom::Artist(a), QueueFrom::Artist(b)) => *a == b,
                (QueueFrom::List(a), QueueFrom::List(b)) => a.source == b.source && a.kind == b.kind && a.owner == b.owner,
                _ => false,
            },
        }
    }

    fn is_own(&self, list: &Playlist) -> bool {
        list.source == Source::Playlist && list.kind != FAVORITES_KIND && self.uid.as_deref() == Some(list.owner.as_str())
    }

    /// Передаёт эквалайзер плееру. Во время перетаскивания ползунка файл не пишется на каждый шаг.
    fn eq_apply(&self, save: bool) {
        if let Some(player) = &self.player {
            player.set_eq(if self.studio.pure { Default::default() } else { self.eq });
        }
        if save {
            self.save_settings();
        }
    }

    /// Тема меняется сразу: стили читают её при каждой отрисовке. Заголовок окна — тоже.
    /// Видео фона стоит на одном кадре: живой фон выключен или лёгкая версия. Кадр нужен и
    /// тогда — его размывает стекло панелей.
    fn backdrop_hold(&self) -> bool {
        !self.themes.aquarium.live || self.lite || !caption::visible()
    }

    fn sync_player_analysis(&mut self) {
        if let Some(p) = &self.player {
            let visible = caption::visible();
            let levels = visible && !self.lite && (self.full_shader() || (self.skin == Skin::NightOfKnights && self.themes.knights.reactive));
            let kb_preview = visible && self.keyboard_preview_shown();
            let meter = self.track_style == settings::TrackStyle::Equalizer && self.active &&
                !self.starting && !self.muted && !self.lite && self.clip.is_none();
            let live = meter && visible && !p.is_paused() && self.seeking.is_none();
            if live {
                self.seek_spectrum.bind(Some(p.spectrum_handle()), p.active_volume());
            } else if meter {
                // На паузе или при перемотке не подменяем последний кадр тишиной микшера.
                self.seek_spectrum.bind(None, 0.0);
            } else {
                self.seek_spectrum.clear();
            }
            let spectrum = self.keyboard_prefs.enabled || kb_preview || live || (visible && self.monitor_visible());
            p.set_analysis(levels, spectrum);
        } else {
            self.seek_spectrum.clear();
        }
    }

    fn sync_visibility(&mut self) -> Task<Message> {
        let visible = caption::visible();
        if visible == self.was_visible {
            return Task::none();
        }
        self.was_visible = visible;
        let bg = self.backdrop_load();
        self.sync_player_analysis();
        if visible {
            if self.look == Look::System {
                self.apply_look();
            }
            let scroll = if self.list_offset > 0.0 {
                operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y: self.list_offset })
            } else {
                Task::none()
            };
            Task::batch([bg, scroll, self.visible_covers()])
        } else {
            bg
        }
    }

    /// Запускает или гасит видео фона под текущие настройки. Видео темы при первом
    /// включении копируется из Tune Client или скачивается.
    fn backdrop_load(&mut self) -> Task<Message> {
        if self.skin != Skin::Aquarium {
            self.backdrop = None;
            return Task::none();
        }
        if let Some(video) = &self.backdrop {
            video.set_hold(self.backdrop_hold());
            return Task::none();
        }
        if self.backdrop_loading {
            return Task::none();
        }
        self.backdrop_loading = true;
        let notice = if skin::video_ready() { Task::none() } else { self.notify_quick("Загружаем живой фон темы Aquarium…".to_string()) };
        Task::batch([notice, Task::perform(background(skin::ensure_video), Message::BackdropReady)])
    }

    fn apply_look(&self) {
        // Темы с фоном всегда тёмные: светлый текст поверх стекла и арта.
        ui::set_light(look_light(self.look) && !self.skin.has_backdrop());
        #[cfg(windows)]
        if let Some(hwnd) = self.hwnd {
            paint_caption(hwnd);
        }
    }

    /// Ускоряются только выпуски и книги: музыка всегда звучит как есть.
    /// Шаг скорости, как у Tune Client: по ровной сетке шага; клик по кнопке — по кругу
    /// (после 2× снова 0,5×), колесо упирается в края. 0 — обычная скорость.
    fn speed_by(&mut self, direction: i8, wrap: bool) -> Task<Message> {
        // Считается в целых сотых: в f32 1,05 — это 1,0499999, и деление на шаг 0,05 давало
        // 20,99999 вместо 21 — скорость застревала на одном значении.
        let hundredths = |value: f32| (value * 100.0).round() as i32;
        let (speed, step) = (hundredths(self.speed), hundredths(self.speed_step).max(1));
        let (min, max) = (hundredths(settings::SPEED_MIN), hundredths(settings::SPEED_MAX));
        let next = match direction {
            0 => 100,
            up if up > 0 => {
                let next = (speed.div_euclid(step) + 1) * step;
                if wrap && next > max { min } else { next }
            }
            _ => (speed + step - 1).div_euclid(step) * step - step,
        };
        self.speed = next.clamp(min, max) as f32 / 100.0;
        self.speed_text = speed_label(self.speed);
        self.apply_speed();
        self.save_settings();
        self.notify_quick(format!("Скорость {}×", speed_label(self.speed)))
    }

    /// Колесо мыши: целые щелчки. Тачпад присылает прокрутку мелкими долями — они копятся,
    /// и шаг делается, когда набрался щелчок; смена направления начинает счёт заново.
    fn wheel_steps(&mut self, notches: f32) -> Option<f32> {
        if notches == 0.0 {
            return None;
        }
        if self.wheel_rest.signum() != notches.signum() {
            self.wheel_rest = 0.0;
        }
        self.wheel_rest += notches;
        // Порции плавной прокрутки в сумме дают щелчок с погрешностью: почти целый — уже щелчок.
        if self.wheel_rest.abs() < 0.9 {
            return None;
        }
        let sign = self.wheel_rest.signum();
        self.wheel_rest = (self.wheel_rest - sign).clamp(-0.5, 0.5);
        Some(sign)
    }

    /// С какой скоростью играет трек: книги и подкасты — всегда со своей, музыка — только с
    /// включённой кнопкой скорости, как у Tune Client.
    fn speed_for(&self, track: &Track) -> f32 {
        if !self.studio.pure && (track.remember || self.speed_control) { self.speed } else { 1.0 }
    }

    fn playback_quality(&self) -> Quality {
        self.studio.quality(self.quality)
    }

    fn refresh_quality(&mut self, previous: Quality) -> Task<Message> {
        self.eq_apply(false);
        self.apply_speed();
        self.apply_volume();
        self.save_settings();
        if previous == self.playback_quality() { return Task::none(); }
        self.invalidate_source();
        self.restart_audio()
    }

    fn apply_speed(&self) {
        if let Some(p) = &self.player {
            p.set_speed(self.current_track().map_or(1.0, |track| self.speed_for(track)));
            p.pan.bind(self.uid.as_deref().filter(|_|self.studio.scene_enabled()));

            p.set_pitch(!self.studio.pure && self.speed_control && self.pitch);
            if self.studio.pure {
                p.cancel_transition();
                p.set_reverb(0.);
                p.set_eight_d(Default::default());
                return;
            }
            let reverb = f32::from(self.reverb) / 100.0;
            p.set_reverb(if self.eight_d.enabled { reverb.max(0.16 * self.eight_d.depth) } else { reverb });
            p.set_eight_d(self.eight_d);
        }
    }

    fn apply_volume(&self) {
        if let Some(p) = &self.player {
            let level = if self.muted { 0.0 } else { self.volume };
            p.reference_volume(level);
            p.set_volume(level, self.normalize, self.studio.pure);
        }
    }

    fn save_settings(&self) {
        settings::save(Settings { volume: self.volume, muted: self.muted, repeat: self.repeat, shuffle: self.shuffle, quality: self.quality, wave: self.wave_tuning, wave_mix: self.wave_mix, eq: self.eq, crossfade: self.crossfade, forward_blend: self.forward_blend, normalize: self.normalize, pure:self.studio.pure, lite: self.lite, kids: self.kids, books: self.books_tab, concerts: self.concerts_tab, words: self.words_on, wheel: self.wheel_on, speed: self.speed, look: self.look, skin: self.skin, cover_theme:self.cover_theme, themes: self.themes, glass: self.glass, keep_track: self.keep_track, own_in_wave: self.own_in_wave, restored_in_wave: self.restored_in_wave, uncensor: self.uncensor, catalog: self.catalog, window: self.window_prefs, volume_wheel: self.volume_wheel, volume_step: self.volume_step, track_style: self.track_style, menu_usage: self.menu_usage, speed_control: self.speed_control, speed_step: self.speed_step, pitch: self.pitch, reverb: self.reverb, eight_d: self.eight_d, lyrics: self.lyrics_sources, lyrics_size: self.lyrics_size });
    }

    /// Куда идти дальше кнопкой или по концу трека. В волне повтора нет: она бесконечна.
    /// Недоступные треки пропускаются.
    fn active_repeat(&self) -> Repeat {
        if !self.wave_queue { self.repeat }
        else if self.wave_repeat { Repeat::One } else { Repeat::Off }
    }

    fn active_shuffle(&self) -> bool {
        if self.wave_queue { self.queue_order.ranks().is_some() } else { self.shuffle }
    }

    fn next_index(&self) -> Option<usize> {
        let index = self.current?;
        let open = |i: &usize| self.queue.get(*i).is_some_and(Self::is_track_playable);
        if let Some(next) = (index + 1..self.queue.len()).find(open) {
            return Some(next);
        }
        (self.repeat == Repeat::All && !self.wave_queue).then(|| (0..=index).find(open)).flatten()
    }

    fn is_track_playable(track: &Track) -> bool {
        !track.unavailable || uncensor::file(&track.id).is_some()
    }

    fn row_count(&self, section: Section) -> usize {
        match section {
            // Ещё не загруженные лайки занимают своё место: полоса прокрутки не прыгает.
            Section::Likes if !self.filtering() => self.liked.len() + self.liked_ids.len().saturating_sub(self.likes_from),
            _ => self.list(section).len(),
        }
    }

    /// Какие строки открытого раздела сейчас строятся.
    fn visible(&self) -> Range<usize> {
        match self.section {
            Section::Wave if !self.player_full && self.wave_drawer.live =>
                wave_home::upcoming(self.current, self.queue.len()),
            Section::Wave => 0..0,
            Section::Collection => 0..self.liked.len().min(8),
            Section::History => {
                let (shown, _, _) = self.history_window();
                let mut tracks = self.history_lines[shown].iter().filter_map(|line| match &line.row {
                    HistoryRow::Track(index) => Some(*index),
                    _ => None,
                });
                let first = tracks.next();
                first.map_or(0..0, |first| first..tracks.last().unwrap_or(first) + 1)
            }
            Section::Artist => 0..self.list(Section::Artist).len(),
            Section::Queue => visible_rows(self.list_offset - QUEUE_HEADER, WINDOW.lock().unwrap().1, self.row_count(Section::Queue)),
            Section::Search if self.search_tab == SearchTab::All => 0..self.results.len().min(SEARCH_ALL_TRACKS),
            Section::Playlists if self.playlist.as_ref().is_some_and(|p| p.source == Source::Album) => {
                visible_rows(self.list_offset - PAGE_HEADER, WINDOW.lock().unwrap().1, self.row_count(Section::Playlists))
            }
            section => visible_rows(self.list_offset, WINDOW.lock().unwrap().1, self.row_count(section)),
        }
    }

    /// Треки открытой вкладки «Знакомо вам».
    fn familiar_tracks<'a>(&self, artist: &'a api::Artist) -> &'a [Track] {
        if self.familiar_wave { &artist.familiar_wave } else { &artist.familiar_collection }
    }

    fn artist_familiar_covers(&self) -> Task<Message> {
        let Some(artist) = &self.artist else { return Task::none() };
        let shown = if self.familiar_all { usize::MAX } else { FAMILIAR_SHOWN };
        let jobs = self.familiar_tracks(artist).iter().take(shown).filter_map(|t| Some((t.id.clone(), t.cover.clone()?))).collect();
        self.fetch_cover_jobs(jobs, "100x100")
    }

    fn artist_extra_covers(&self) -> Task<Message> {
        let Some(artist) = &self.artist else { return Task::none() };
        let shown = if self.extra_tracks_all { usize::MAX } else { FAMILIAR_SHOWN };
        let jobs = artist.extra_tracks.iter().take(shown).filter_map(|t| Some((t.id.clone(), t.cover.clone()?))).collect();
        self.fetch_cover_jobs(jobs, "100x100")
    }

    fn history_window(&self) -> (Range<usize>, f32, f32) {
        history_range(&self.history_lines, self.list_offset, WINDOW.lock().unwrap().1)
    }

    /// Сколько карточек помещается в строку главной.
    fn cards_in_row(&self) -> usize {
        (((self.main_width() - 48.0 - SCROLLBAR) / CARD_SLOT) as usize).max(1)
    }

    /// Сторона обложки: карточки ряда делят ширину поровну, как в сетке оригинала.
    fn card_side(&self) -> f32 {
        let columns = self.cards_in_row() as f32;
        let room = self.main_width() - 48.0 - SCROLLBAR - CARD_GAP * (columns - 1.0);
        (room / columns - CARD_PAD * 2.0).floor().clamp(CARD * 0.75, CARD * 1.5)
    }

    /// Какие карточки карусели видны: ряд с запомненного места.
    fn shelf_shown(&self, key: &str, total: usize) -> Range<usize> {
        let in_row = self.cards_in_row();
        let from = self.shelf_pages.get(key).copied().unwrap_or(0).min(total.saturating_sub(in_row));
        from..(from + in_row).min(total)
    }

    fn home_shown(&self, index: usize, block: &HomeBlock) -> Range<usize> {
        self.shelf_shown(&format!("{HOME_SHELF}{index}"), block.items.len())
    }

    /// Обложки главной: только показанных сейчас карточек.
    fn home_covers(&self) -> Task<Message> {
        if !is_landing(self.section) {
            return Task::none();
        }
        let shown = self.home.blocks.iter().enumerate().flat_map(|(index, block)| block.items[self.home_shown(index, block)].iter());
        let cards = shown.filter_map(|item| Some((home_item_key(item), home_item_cover(item)?)));
        let tracks = self.home.blocks.iter().flat_map(|block| block.tracks.iter().take(HOME_TRACKS)).filter_map(|t| Some((t.id.clone(), t.cover.clone()?)));
        Task::batch([self.fetch_cover_jobs(cards.collect(), "200x200"), self.fetch_cover_jobs(tracks.collect(), "100x100")])
    }

    fn list_covers(&self, range: Range<usize>) -> Task<Message> {
        if range.is_empty() { return Task::none() }
        let jobs = self.list(self.section).iter().skip(range.start).take(range.len()).filter_map(|t| Some((t.id.clone(), t.cover.clone()?))).collect();
        self.fetch_cover_jobs(jobs, "100x100")
    }

    fn track_art_uri(&self,t:&Track)->Option<String>{
        if let Some(uri)=t.cover.as_ref().filter(|v|!v.is_empty()){return Some(uri.clone())}
        let album=t.album.as_ref().filter(|v|!v.is_empty())?;
        self.album.iter().find(|a|&a.id==album).and_then(|a|a.cover.clone())
            .or_else(||self.found.albums.iter().chain(&self.liked_albums)
                .chain(self.artist.iter().flat_map(|page|page.records.iter()))
                .find(|a|&a.id==album).and_then(|a|a.cover.clone()))
    }
    fn visible_covers(&self) -> Task<Message> {
        let list = self.list_covers(self.visible());
        let similar = if self.section == Section::Playlists { self.similar.iter().filter_map(|item| Some((home_item_key(item), home_item_cover(item)?))).collect() } else { Vec::new() };
        let similar = self.fetch_cover_jobs(similar, "200x200");
        let block = match (&self.block, self.section) {
            (Some(block), Section::Block) => block.items.iter().filter_map(|item| Some((home_item_key(item), home_item_cover(item)?))).collect(),
            _ => Vec::new(),
        };
        let similar = Task::batch([similar, self.fetch_cover_jobs(block, "200x200")]);
        let big = self.current_track().filter(|_| self.player_full || matches!(self.section, Section::Wave | Section::Lyrics)).and_then(|t| Some((format!("{WAVE_BIG}{}", t.id), self.track_art_uri(t)?)));
        let big = self.fetch_cover_jobs(big.into_iter().collect(), "600x600");
        // Играющий трек показан и в плеере, и крупно на главной.
        let mut current: Vec<_> = self.current_track().and_then(|t| Some((t.id.clone(), self.track_art_uri(t)?))).into_iter().collect();
        if self.active && !self.starting && !self.offline && !self.lite {
            if let Some(next) = self.current.and_then(|i| self.queue.get(i+1)).filter(|t| !t.unavailable && !self.covers.contains_key(&t.id)) {
                if let Some(uri) = self.track_art_uri(next) { current.push((next.id.clone(), uri)); }
            }
        }
        Task::batch([list, similar, self.home_covers(), self.fetch_cover_jobs(current, "300x300"), big])
    }

    fn token(&self) -> Option<String> {
        match &self.screen {
            Screen::Main(token) => Some(token.clone()),
            Screen::Login(_) => None,
        }
    }

    fn fail_retry(&mut self, error: String, retry: Message) -> Task<Message> {
        let task = self.fail(error);
        // Без сети повтор запомнен и сработает сам, когда связь вернётся.
        if self.error.is_some() || self.offline {
            self.retry = Some(retry);
        }
        task
    }

    fn fail(&mut self, error: String) -> Task<Message> {
        eprintln!("ошибка: {error}");
        api::log(&format!("ошибка: {error}"));
        self.retry = None;
        if error == NEED_LOGIN {
            #[cfg(target_os="linux")]
            {
                // A 401 from a secondary API (lyrics, likes, etc.) says nothing
                // definitive about the account. Only a fresh status can end it.
                let Some(token) = self.token() else { return Task::none() };
                self.error = Some("Запрос отклонён. Повторите попытку.".into());
                let state = &mut self.session_health;
                if state.checking || state.checked.is_some_and(|t| t.elapsed() < Duration::from_secs(15)) {
                    return Task::none();
                }
                state.checking = true;
                let generation = state.generation;
                return Task::perform(background(move || api::session_rejected(&token)),
                    move |invalid| Message::LoginChecked(generation,invalid));
            }
            #[cfg(windows)]
            {
                self.reset();
                self.error = Some("Вход устарел, войдите ещё раз".into());
                return Task::done(Message::LoginOpen);
            }
        }
        if api::network_error(&error) {
            self.offline = true;
            self.wave_return = None;
            self.error = None;
            return Task::none();
        }
        self.error = Some(error);
        Task::none()
    }

    /// Выход из аккаунта: чужих данных в окне оставаться не должно.
    fn reset(&mut self) {
        self.link_request = self.link_request.wrapping_add(1);
        self.linked_track = None;
        self.studio_lock();
        self.manual.invalidate();
        self.lyrics = None;
        self.lyrics_loading = None;
        self.ynison = None;
        self.menu_offer=None;
        self.ynison_state = ynison::Shared::default();
        self.station_list=stations::catalogue(&serde_json::Value::Null);
        self.station_loaded=false;
        self.station_query.clear();
        self.ynison_sent = None;
        if let Some(p) = &self.player {
            self.play_id = p.stop();
        }
        self.seeks = crossfade::Seeks::default();
        #[cfg(target_os="linux")]
        { self.session_health = SessionHealth { generation: self.session_health.generation.wrapping_add(1), ..Default::default() }; }
        api::logout();
        api::clear_sync_session();
        self.screen = Screen::Login(false);
        self.section = Section::Wave;
        self.history.clear();
        self.forward.clear();
        self.tab = Section::Wave;
        self.tabs.clear();
        self.chips_cache.clear();
        self.chip_places.clear();
        self.profile = None;
        self.results.clear();
        self.history_tracks.clear();
        self.history_blocks.clear();
        self.history_lines.clear();
        self.disliked_list.clear();
        self.liked_lists.clear();
        self.playlist_likes.clear();
        self.playlist_links.clear();
        self.playlist_filter = PlaylistFilter::All;
        self.playlists_loading = false;
        self.list_meta = None;
        self.dialog = None;
        self.home = Home::default();
        self.shelf_pages.clear();
        self.block = None;
        self.home_block_tabs.clear();
        self.found = Found::default();
        self.searched = false;
        self.liked_albums.clear();
        self.presaved.clear();
        self.top_artists.clear();
        self.liked_artists.clear();
        self.queue.clear();
        self.liked.clear();
        self.liked_ids.clear();
        self.liked_set.clear();
        self.disliked.clear();
        self.menu = None;
        self.notice = None;
        self.covers.clear();
        self.cover_sources.clear();
        self.shared_covers = Arc::default();
        self.cover_failed.borrow_mut().clear();
        self.sampled_accents.clear();
        self.playlists.clear();
        self.playlist = None;
        self.playlist_tracks.clear();
        self.requested.borrow_mut().clear();
        self.likes_from = 0;
        self.album = None;
        self.artist = None;
        self.artist_loading = None;
        self.preloaded = None;
        self.list_offset = 0.0;
        self.retry = None;
        self.queue_order = Default::default();
        self.eq_menu = None;
        self.page_menu = None;
        self.pending = None;
        self.sound = None;
        self.reset_downloads();
        self.uid = None;
        self.report_drafts=Default::default();
        self.wave_return = None;
        self.songs = Default::default();
        self.bridge.reset();
        smart_wave::bind(None);
        self.bind_calibration(None);
        self.wave = None;
        self.wave_pending = None;
        self.queue_title = None;
        self.queue_from = QueueFrom::Unknown;
        self.wave_title = None;
        self.resume = None;
        self.resume_seek = None;
        self.session_key = None;
        session::clear();
        self.searches.clear();
        session::save_searches(Vec::new());
        self.ai_less = None;
        self.pins.clear();
        self.pin_menu = None;
        self.after_track = None;
        self.wave_queue = false;
        self.wave_request = None;
        self.album_request = None;
        self.wave_wanted = self.wave_wanted.wrapping_add(1);
        self.wave_loading = false;
        self.wave_fetching = false;
        self.current = None;
        self.active = false;
        self.starting = false;
    }

    /// Обложки карточек и плейлистов из результатов поиска и коллекции.
    fn fetch_card_covers<'a>(&self, albums: impl Iterator<Item = &'a Card>, artists: impl Iterator<Item = &'a Card>, playlists: &[Playlist]) -> Task<Message> {
        let albums = albums.filter_map(|c| Some((format!("{ALBUM_COVER}{}", c.id), c.cover.clone()?)));
        let artists = artists.filter_map(|c| Some((format!("{ARTIST_COVER}{}", c.id), c.cover.clone()?)));
        let lists = playlists.iter().filter_map(|p| Some((playlist_cover_key(p), p.cover.clone()?)));
        self.fetch_cover_jobs(albums.chain(artists).chain(lists).collect(), "300x300")
    }

    /// Открывает страницу, на которую ведёт ссылка.
    fn link_open(&mut self, link: api::Link, token: String) -> Task<Message> {
        self.link_request = self.link_request.wrapping_add(1);
        self.pending_link = None;
        self.linked_track = None;
        self.preview = None;
        self.preview_end = false;
        match link {
            api::Link::Album(id) => self.open_list(Playlist::album(&id, "")),
            api::Link::Artist(id) => self.handle(Message::ArtistOpen(id)),
            api::Link::Track(id) => {
                let request = self.link_request;
                let wanted = id.clone();
                let load = move || api::tracks_by_ids(std::slice::from_ref(&wanted), &token)
                    .map(|tracks| sharing::matching_track(&wanted, tracks));
                Task::perform(background(load), move |result| Message::LinkTrack(request, id.clone(), result))
            }
            api::Link::Page(page) => self.handle(Message::Open(page_section(&page))),
            api::Link::Search(query) => {
                let open = self.handle(Message::Open(Section::Search));
                self.query = query;
                Task::batch([open, self.search_run()])
            }
            api::Link::Tag(tag) => self.handle(Message::HomeOpen(HomeItem::Mix { title: String::new(), tag, cover: None })),
            api::Link::Landing(page) => self.landing_open(page, String::new()),
            api::Link::Post(id) => self.handle(Message::HomeOpen(HomeItem::Post { id, title: "Подборка редакции".to_string(), cover: None })),
            api::Link::VibeRoom(id) => Task::perform(background(move || api::vibe_room(&id, &token)), Message::VibeInvite),
            api::Link::Block(path) => self.handle(Message::HomeOpen(HomeItem::Post { id: format!("{}{path}", api::BLOCK), title: "Подборка".to_string(), cover: None })),
            api::Link::Clips(ids, at) => Task::perform(background(move || api::clips_by_id(&ids, &token)), move |result| Message::ClipLink(result, at)),
            link => {
                let request = self.link_request;
                Task::perform(background(move || api::link_playlist(&link, &token)),
                    move |result| Message::LinkPlaylist(request, result))
            }
        }
    }

    // Ссылка изменяет только открытую страницу. Источник и очередь меняет сам слушатель.
    fn show_linked_track(&mut self, track: Track) -> Task<Message> {
        self.player_full = false;
        self.remember();
        if let Some(id) = track.album.as_deref().filter(|id| sharing::public_album(id)) {
            let load = self.load_list(Playlist::album(id, &track.album_title));
            self.filter_reset();
            self.linked_track = Some(track);
            load
        } else {
            self.linked_single(track)
        }
    }

    fn linked_single(&mut self, track: Track) -> Task<Message> {
        self.error = None;
        self.retry = None;
        self.section = Section::Block;
        self.playlist = None;
        self.album = None;
        self.block = Some(HomeBlock {
            title: "Трек по ссылке".into(), tracks: vec![track.clone()], ..HomeBlock::default()
        });
        self.linked_track = Some(track);
        self.list_offset = 0.;
        self.scroll_wait = Some(0.);
        self.visible_covers()
    }

    fn search_run(&mut self) -> Task<Message> {
        let restored = self.restored_load();
        Task::batch([restored, self.search_fetch()])
    }

    /// Удалённые Яндексом треки, которые вернул «Без цензуры» или своя подмена файлом, —
    /// поиск Яндекса их не находит. Подходят, если все слова запроса есть в «исполнитель
    /// название», как «гидропон cupsize».
    fn restored_matches(&self, query: &str, have: &[Track]) -> Vec<Track> {
        let words: Vec<String> = search_words(query);
        if words.iter().map(String::len).sum::<usize>() < 3 {
            return Vec::new();
        }
        self.restored_wave
            .iter()
            .filter(|track| !have.iter().any(|known| known.id == track.id) && uncensor::file(&track.id).is_some())
            .filter(|track| {
                let hay = search_words(&format!("{} {}", track.artists, track.title)).join(" ");
                words.iter().all(|word| hay.contains(word.as_str()))
            })
            .cloned()
            .collect()
    }

    fn search_fetch(&mut self) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        let text = self.query.trim().to_string();
        self.search_id += 1;
        if let Some(link) = api::parse_link(&text) {
            self.query.clear();
            self.searching = false;
            self.searched = false;
            if self.uid.is_none() {
                self.pending_link = Some(link);
                return Task::none();
            }
            return self.link_open(link, token);
        }
        if sharing::looks_like_asis_link(&text) {
            self.searching = false;
            self.searched = false;
            return self.notify("Проверьте ссылку ASIS".into());
        }
        if text.is_empty() {
            self.searching = false;
            self.searched = false;
            self.results.clear();
            self.found = Found::default();
            return Task::none();
        }
        if self.offline && matches!(self.search_tab, SearchTab::All | SearchTab::Tracks) {
            self.searching = false;
            return self.search_show(Found::default());
        }
        let ver = uncensor::version();
        if ver != self.catalog_version {
            self.catalog_version = ver;
            self.search_cache.clear();
        }
        if let Some(found) = self.search_cache.get(&(text.clone(), self.search_tab)).cloned() {
            self.searching = false;
            return self.search_show(found);
        }
        self.searching = true;
        self.error = None;
        let id = self.search_id;
        let tab = self.search_tab;
        let size = if tab == SearchTab::All { SEARCH_ALL } else { SEARCH_TAB };
        let asked = text.clone();
        // Merge personal, restored, playing and shared songs before waiting for the remote provider.
        let local=if matches!(tab,SearchTab::All | SearchTab::Tracks){
            self.search_show(Found::default())
        }else{Task::none()};
        let remote=Task::perform(background(move || api::search_mixed(&asked, tab.types(), tab.filter(), size, &token)), move |r| Message::Found(id, tab, text.clone(), r));
        Task::batch([local,remote])
    }

    fn search_show(&mut self, found: Found) -> Task<Message> {
        let mut found = found;
        if matches!(self.search_tab, SearchTab::All | SearchTab::Tracks) {
            let restored = self.restored_matches(self.query.trim(), &found.tracks);
            found.tracks.splice(0..0, restored);
            self.songs.merge_results(self.query.trim(), &mut found.tracks);
            library::merge(self.query.trim(), &mut found.tracks);
            song_match::merge(self.query.trim(), &mut found.tracks,self.current_track());
        }
        self.results = found.tracks.clone();
        self.found = found;
        self.searched = true;
        self.prune_covers();
        let waves = self.found.waves.iter().filter_map(|item| Some((home_item_key(item), home_item_cover(item)?))).collect();
        Task::batch([self.fetch_card_covers(self.found.albums.iter(), self.found.artists.iter(), &self.found.playlists), self.fetch_cover_jobs(waves, "200x200"), self.clip_covers(&self.found.clips)])
    }

    /// Экран волны показывает обложку крупно.
    fn vibe_rooms_load(&self) -> Task<Message> {
        let Some(token) = self.token().filter(|_| !self.offline) else { return Task::none() };
        Task::perform(background(move || api::vibe_rooms(&token)), Message::VibeRoomsLoaded)
    }

    /// Полка «Моя волна на двоих» в Коллекции: свои волны и карточка, чтобы позвать ещё кого-то.
    fn vibe_cards<'a>(&self, shown: Range<usize>) -> Vec<Element<'a, Message>> {
        shown
            .map(|at| match at.checked_sub(1).and_then(|at| self.vibe_rooms.get(at)) {
                Some(room) => {
                    let subtitle = match room.status.as_str() {
                        "ENABLED" if !room.members.is_empty() => format!("Вы и {}", room.members.join(", ")),
                        "DRAFT" => "Ждёт приглашённого".to_string(),
                        "DISABLED" => "Только вы".to_string(),
                        _ => "Моя волна на двоих".to_string(),
                    };
                    self.card(&format!("{VIBE_COVER}{}", room.id), true, None, room.name.clone(), subtitle, Message::DialogOpen(Dialog::Vibe(VibeDialog::Room(room.clone()))))
                }
                None => {
                    let side = self.card_side();
                    let plus = container(ui::icon(ui::PLUS, 44.0, ui::c().text)).center(side).style(ui::avatar);
                    let body = column![plus, fit("Позвать по ссылке".to_string()).font(ui::font_medium()).color(ui::c().text).lines(2), fit("Новая волна на двоих".to_string()).size(13).color(ui::c().muted)].spacing(6).width(side);
                    glow(button(body).padding(CARD_PAD).style(ui::card).on_press(Message::DialogOpen(Dialog::Vibe(VibeDialog::Promo))), 12.0)
                }
            })
            .collect()
    }

    /// Окна Моей волны на двоих, тексты как у оригинала.
    fn view_vibe<'a>(&'a self, kind: &'a VibeDialog) -> Element<'a, Message> {
        let alpha = self.dialog_fade.shown();
        let busy = self.vibe_busy;
        let side = |label: &'static str, press: Message| shine(button(text(label).color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press_maybe((!busy).then_some(press)), 24.0);
        let main = |label: &'static str, press: Message| shine(button(text(label).font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press_maybe((!busy).then_some(press)), 24.0);
        let (title, description, buttons): (String, String, Vec<Element<'a, Message>>) = match kind {
            VibeDialog::Promo => (
                "Моя волна на двоих".to_string(),
                "Поделитесь ссылкой и слушайте Мою волну, которая совместит ваши вкусы. Персональные рекомендации не изменятся".to_string(),
                vec![side("Не сейчас", Message::MenuClose), main(if busy { "Создаём ссылку…" } else { "Скопировать ссылку" }, Message::VibeCreate)],
            ),
            VibeDialog::Invite(room) => (
                format!("{} приглашает вас в Мою волну для двоих", if room.owner.is_empty() { "Вас" } else { room.owner.as_str() }),
                "Слушайте Мою волну, которая совместит ваши вкусы. Персональные рекомендации не изменятся".to_string(),
                vec![side("Не сейчас", Message::MenuClose), main(if busy { "Присоединяемся…" } else { "Присоединиться" }, Message::VibeJoin(room.id.clone()))],
            ),
            VibeDialog::Room(room) if room.draft() => (
                "Приглашение ещё не приняли".to_string(),
                "Когда приглашение примут, Моя волна для двоих появится в вашей Коллекции".to_string(),
                vec![side("Удалить", Message::VibeExit(room.id.clone())), main("Скопировать ссылку", Message::VibeCopy(room.link()))],
            ),
            VibeDialog::Room(room) if room.enabled() => (
                room.name.clone(),
                match room.members.is_empty() {
                    true => "Слушайте Мою волну с объединёнными рекомендациями".to_string(),
                    false => format!("Вы и {}. Слушайте Мою волну с объединёнными рекомендациями", room.members.join(", ")),
                },
                vec![side("Выйти", Message::VibeExit(room.id.clone())), side("Скопировать ссылку", Message::VibeCopy(room.link())), main("Слушать", Message::VibeListen(room.clone()))],
            ),
            VibeDialog::Room(room) => (
                "В этой Моей волне для двоих только вы".to_string(),
                "Поделитесь ссылкой снова, чтобы слушать Мою волну для двоих".to_string(),
                vec![side("Выйти", Message::VibeExit(room.id.clone())), main("Скопировать ссылку", Message::VibeCopy(room.link()))],
            ),
        };
        // Три кнопки («Выйти», «Скопировать ссылку», «Слушать») в обычное окно не помещаются.
        let width = if buttons.len() > 2 { VIBE_DIALOG_WIDE } else { DIALOG_WIDTH };
        let row_of = buttons.into_iter().fold(row![Space::new().width(Length::Fill)].spacing(8), |line, button| line.push(button));
        let body = column![
            text(title).size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)),
            text(description).color(ui::c().muted.scale_alpha(alpha)),
            Space::new().height(4),
            row_of,
        ]
        .spacing(12);
        let window = reveal(container(body).width(width).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(window).center(Length::Fill).style(move |_| container::Style::default().background(dim)))).inert(!self.dialog_fade.live).into()
    }

    /// Колесо к играющей волне: грузится, когда открыт экран волны, и заново при смене волны.
    fn wheel_load(&mut self) -> Task<Message> {
        if self.section != Section::Wave || self.offline || !self.wheel_on {
            return Task::none();
        }
        let seeds = if self.wave_queue { self.wave_base.clone() } else { vec![api::MY_WAVE.to_string()] };
        if self.wheel_key.as_ref() == Some(&seeds) {
            return Task::none();
        }
        let Some(token) = self.token() else { return Task::none() };
        self.wheel_key = Some(seeds.clone());
        let feedbacks = std::mem::take(&mut self.wheel_feedbacks);
        let key = seeds.clone();
        Task::perform(background(move || api::wheel(&seeds, &feedbacks, &token)), move |r| Message::WheelLoaded(key.clone(), r))
    }

    /// Есть ли что показать в колесе.
    fn wheel_ready(&self) -> bool {
        self.wheel_on && self.wheel.as_ref().is_some_and(|(_, items)| !items.is_empty())
    }

    fn show_wheel(&mut self, open: bool) {
        self.wheel_open = open && self.wheel_ready();
        self.wheel_scroll = 0.0;
    }

    /// Расширенный просмотр подборок. Возврат не меняет музыку и позицию в сетке.
    fn view_wheel(&self) -> Element<'_, Message> {
        let search = text_input("Поиск по подборкам, занятиям и жанрам", &self.station_query)
            .on_input(Message::StationQuery).style(ui::input).size(16).padding([12,16]);
        let header=row![
            text("Подборки").size(26).font(ui::font_headline()),
            Space::new().width(Length::Fill),
            button("К Моей волне").padding([8,14]).style(ui::secondary).on_press(Message::WheelShow(false))
        ].align_y(Alignment::Center);
        let mut tabs=row![].spacing(6);
        for (i,&name) in stations::GROUPS.iter().enumerate() {
            if i>=2 && !self.station_list.iter().any(|s|s.group==i) { continue; }
            tabs=tabs.push(button(text(name).size(14)).padding([7,12]).style(ui::chip(self.station_group==i)).on_press(Message::StationGroup(i)));
        }
        let query=lyrics::norm(&self.station_query);
        let mut body=column![].spacing(15).width(Length::Fill);
        let mut found=false;
        for (i,&name) in stations::GROUPS.iter().enumerate().skip(1) {
            if self.station_group!=0 && self.station_group!=i { continue; }
            let mut rows=row![].spacing(8);
            let mut count=0;
            let mut add=|title:String,action:Message| {
                let item=button(text(title).size(16).font(ui::font_medium()).wrapping(Wrapping::WordOrGlyph))
                    .padding([11,16]).style(ui::secondary).on_press(action);
                rows=std::mem::replace(&mut rows,row![]).push(item);
                count+=1;
            };
            if i==1 {
                if let Some((_,items))=&self.wheel {
                    for (at,item) in items.iter().enumerate() {
                        if query.is_empty() || lyrics::norm(&format!("{} {}",item.title,item.subtitle)).contains(&query) {
                            add(item.title.clone(),Message::WheelPick(at));
                        }
                    }
                }
            } else {
                for station in self.station_list.iter().filter(|s|s.group==i && s.search.contains(&query)) {
                    add(station.name.clone(),Message::StationPlay(station.seed.clone(),station.name.clone()));
                }
            }
            if count!=0 {
                found=true;
                body=body.push(text(name).size(19).font(ui::font_headline()).color(ui::c().accent)).push(rows.wrap());
            }
        }
        if !found {body=body.push(text("Попробуйте другое название или занятие").size(16).color(ui::c().muted));}
        container(column![header,search,ui::scroll_x(tabs),ui::scroll(body).id("wave-stations").height(Length::Fill)].spacing(14))
            .padding([22,28]).width(Length::Fill).height(Length::Fill).into()
    }

    /// Просит карточки «Слов в волне» к ближайшим трекам волны, как оригинал.
    fn words_load(&mut self, from: usize) -> Task<Message> {
        // Карточки есть у любых треков каталога, не только у волны; у своих загруженных их нет.
        if self.offline || !self.words_on {
            return Task::none();
        }
        let Some(token) = self.token() else { return Task::none() };
        let ids: Vec<String> = self.queue.iter().skip(from).take(WORDS_AHEAD).filter(|track| !track.ugc && !personal_song::is_local(&track.id) && !self.words_asked.contains(&track.id)).map(|track| track.id.clone()).collect();
        if ids.is_empty() {
            return Task::none();
        }
        self.words_asked.extend(ids.iter().cloned());
        let viewed = std::mem::take(&mut self.words_viewed);
        let viewed_big = std::mem::take(&mut self.words_viewed_big);
        let asked = ids.clone();
        Task::perform(background(move || api::words_cards(&ids, &viewed, &viewed_big, &token)), move |r| Message::WordsLoaded(asked.clone(), r))
    }

    /// Карточка играющего трека волны: факт, рассказ подробнее и оценка.
    fn view_word(&self, available: f32) -> Option<Element<'_, Message>> {
        if !self.words_on {
            return None;
        }
        let track = self.current_track()?;
        let card = self.words.get(&track.id)?;
        // Карточка проявляется на месте, которое для неё уже оставлено.
        let a = smooth_step(if self.word_for.as_ref() == Some(&card.id) { self.word_level } else { 0.0 });
        let c = |color: iced::Color| color.scale_alpha(a);
        let width = available.min(WORD_WIDTH);
        let open = self.word_open.as_ref().filter(|(id, _)| *id == card.id);
        let story = open.and_then(|(_, big)| big.as_ref());
        // Рассказ выезжает плавно: карточка растёт на его высоту, текст проявляется.
        let grow = smooth_step(if open.is_some() { self.word_grow } else { 0.0 });
        let badge = container(row![
            ui::icon(ui::WAVE, 14.0, c(ui::c().accent)),
            text("ИИ-подсказка о треке").size(12).font(ui::font_medium()).color(c(ui::c().accent))
        ].spacing(6).align_y(Alignment::Center)).padding([4, 10]).style(ui::word_badge(a));
        let close = hint(button(ui::icon(ui::WINDOW_CLOSE, 15.0, c(ui::c().muted)))
            .padding(7).style(ui::ghost).on_press(Message::WordsToggle), "Выключить ИИ-подсказки о треках");
        let header = row![badge, Space::new().width(Length::Fill), close].align_y(Alignment::Center);
        let title = text(&card.text).size(16).font(ui::font_medium()).color(c(ui::c().strong)).wrapping(Wrapping::WordOrGlyph);
        // Длинный текст может растянуть карточку. Прокрутка остаётся только у левой части.
        let head = column![header, title].spacing(7).width(Length::Fill);
        let area: Element<'_, Message> = match story.filter(|_| grow > 0.0) {
            Some(big) => {
                let shown = c(ui::c().text).scale_alpha(grow);
                let mut story = column![text(&big.text).size(15).line_height(1.45).color(shown).wrapping(Wrapping::WordOrGlyph)].spacing(10).width(Length::Fill);
                if let Some((label, url)) = &big.action {
                    let tint = c(ui::c().accent).scale_alpha(grow);
                    story = story.push(hover_line(row![text(label.as_str()).size(13), ui::icon(ui::RIGHT, 14.0, tint)].spacing(2).align_y(Alignment::Center), tint, c(ui::c().strong), Message::OpenUrl(url.clone())));
                }
                anim::grow(container(story).width(Length::Fill).padding(Padding::ZERO.bottom(14)), grow)
            }
            None => Space::new().height(0).into(),
        };
        let narrow = width < 420.0;
        let pill = |icon, label: &'static str, active: bool, press: Message| {
            let tint = c(if active { ui::c().on_accent } else { ui::c().text });
            shine(button(row![ui::icon(icon, 16.0, tint), text(label).size(13).color(tint)].spacing(5).align_y(Alignment::Center)).padding([7, if narrow { 8 } else { 13 }]).style(ui::word_rate(active, a)).on_press(press), 18.0)
        };
        let liked = card.feedback == "like";
        let disliked = card.feedback == "dislike";
        let mut actions = row![
            pill(if liked { ui::HEART } else { ui::HEART_OUTLINE }, if narrow { "Ещё" } else { "Больше такого" }, liked, Message::WordRate(track.id.clone(), "like")),
            pill(ui::DISLIKE, "Мимо", disliked, Message::WordRate(track.id.clone(), "dislike")),
            Space::new().width(Length::Fill),
        ]
        .spacing(8)
        .align_y(Alignment::Center);
        // Справа одно место: «Подробнее», пока готовится — что делает ИИ, раскрытый — «Свернуть».
        match open {
            Some((_, None)) => {
                let phrase = WORD_LOADING[card.id.bytes().map(usize::from).sum::<usize>() % WORD_LOADING.len()];
                actions = actions.push(text(format!("{phrase}…")).size(13).color(c(ui::c().muted)));
            }
            Some((_, Some(_))) if !self.word_shut => {
                actions = actions.push(hover_line(row![text("Свернуть").size(13), ui::icon(ui::COLLAPSE, 14.0, c(ui::c().muted))].spacing(2).align_y(Alignment::Center), c(ui::c().muted), c(ui::c().strong), Message::WordOpen(track.id.clone())));
            }
            _ if card.big.is_some() => {
                actions = actions.push(hover_line(row![text("Подробнее").size(13), ui::icon(ui::RIGHT, 14.0, c(ui::c().accent))].spacing(2).align_y(Alignment::Center), c(ui::c().accent), c(ui::c().strong), Message::WordOpen(track.id.clone())));
            }
            _ => {}
        }
        let actions = container(actions).height(WORD_ACTIONS).align_y(Alignment::Center);
        let card = container(column![head, Space::new().height(10), area, actions]).padding([12, 16]).width(width).style(ui::word_card(a));
        Some(card.into())
    }

    /// Номер карточки играющего трека, если она должна быть видна.
    fn word_now(&self) -> Option<String> {
        let track = self.current_track().filter(|_| self.words_on)?;
        self.words.get(&track.id).map(|card| card.id.clone())
    }

    fn fetch_wave_covers(&self, tracks: &[Track]) -> Task<Message> {
        self.fetch_cover_jobs(tracks.iter().filter_map(|t| Some((t.id.clone(), t.cover.clone()?))).collect(), "300x300")
    }

    fn fetch_cover_jobs(&self, jobs: Vec<(String, String)>, size: &'static str) -> Task<Message> {
        let mut requested = self.requested.borrow_mut();
        let failed = self.cover_failed.borrow();
        let fresh = |id: &String| failed.get(id).is_none_or(|at| at.elapsed() >= COVER_RETRY);
        let current = self.current_track();
        let jobs: Vec<(String, Arc<str>)> = jobs.into_iter().filter_map(|(id, uri)| {
            if uri.is_empty() || !fresh(&id) {return None;}
            // A stale row with the same id must not replace the artwork of the playing edition.
            if current.is_some_and(|t| t.id == id) && current.and_then(|t| self.track_art_uri(t)).is_some_and(|u| u != uri) {
                return None;
            }
            if self.covers.contains_key(&id) && self.cover_sources.get(&id).is_none_or(|u| u.as_ref()==uri) {return None;}
            if requested.get(&id).is_some_and(|u| u.as_ref()==uri) { return None; }
            let uri:Arc<str>=uri.into();
            requested.insert(id.clone(),uri.clone());
            Some((id,uri))
        }).collect();
        if jobs.is_empty() {
            return Task::none();
        }
        let (tx, rx) = mpsc::unbounded();
        for (id,uri) in jobs {
            let uid=self.uid.clone();
            let shared=self.shared_covers.clone();
            let tx=tx.clone();
            let priority=id.starts_with(WAVE_BIG)||self.current_track().is_some_and(|t|t.id==id);
            queue_cover(priority,move||{
                if tx.is_closed(){return}
                // Скачанный трек берёт обложку с диска; закреплённое и аватарка — из сети, а без
                // неё с диска, куда сохраняются при каждой загрузке.
                let blur = id.starts_with(WHEEL_BLUR);
                let decode = |bytes:&[u8]| if blur { decoded_blurred(bytes) } else { decoded(bytes,size) };
                let track = id.strip_prefix(WAVE_BIG).unwrap_or(&id);
                let kept = id.starts_with(PIN_COVER_PREFIX) || id == AVATAR_COVER;
                let handle = if personal_song::is_local(&uri) {
                    uid.as_deref().and_then(|owner| personal_song::cover(owner, &uri)).as_deref().and_then(decode)
                } else {
                    let local = offline::is_track(track).then(||offline::cover(track)).flatten();
                    local.as_deref().and_then(decode).or_else(|| {
                        let bytes = if kept || uri.starts_with(uncensor::LOCAL) {
                            api::cover(&uri,size).map(Arc::<[u8]>::from)
                        } else {
                            shared.read(&uri,size,||api::cover(&uri,size))
                        };
                        let decoded=bytes.as_deref().and_then(decode);
                        if let Some(raw)=bytes.as_deref() {
                            if decoded.is_none() {shared.forget(&uri,size);}
                            else if kept {offline::keep_cover(&id,raw);}
                        }
                        decoded.or_else(|| if kept {offline::cover(&id).as_deref().and_then(decode)} else {None})
                    })
                };
                // Decode and sample on the same worker. The image ID changes
                // on replacement even when the track ID stays the same.
                let accent = match &handle {
                    Some(image::Handle::Rgba { width, height, pixels, .. }) if !blur && !id.starts_with(WHEEL_COVER) &&
                        (priority || id.starts_with(ALBUM_COVER) || !id.contains(':') || personal_song::is_local(&uri)) =>
                        cover_accent::sample(pixels, *width as usize, *height as usize)
                            .map(|[r,g,b]| iced::Color::from_rgb8(r,g,b)),
                    _ => None,
                };
                let _=tx.unbounded_send((id,uri,handle,accent));
            });
        }
        Task::stream(rx).map(|(id, uri, handle, accent)| match handle {
            Some(handle) => Message::Cover(id, uri, handle, accent),
            None => Message::CoverFailed(id, uri),
        })
    }

    /// Обложки остаются только у того, что на экране, рядом с ним и рядом в очереди.
    fn prune_covers(&mut self) {
        let range = self.visible();
        let from = range.start.saturating_sub(COVERS_AROUND);
        let around = self.list(self.section).iter().skip(from).take(range.end + COVERS_AROUND - from);
        let index = self.current.unwrap_or(0);
        let queue = self.queue.iter().skip(index.saturating_sub(QUEUE_COVERS_AROUND)).take(QUEUE_COVERS_AROUND * 2 + 1);
        let home = self.home.blocks.iter().flat_map(|block| block.tracks.iter().take(HOME_TRACKS));
        // Вкладки поиска, где уже были, возвращаются с обложками, а не с пустыми карточками.
        let searched = self.search_cache.values().flat_map(|found| found.tracks.iter().take(SEARCH_ALL_TRACKS * 2));
        let keep: HashSet<String> = around.chain(queue).chain(home).chain(searched).map(|t| t.id.clone()).collect();
        let mut cards: HashSet<String> = HashSet::new();
        let page = self.artist.as_ref();
        cards.extend(self.liked_albums.iter().chain(&self.found.albums).chain(page.into_iter().flat_map(|a| a.records.iter())).map(|c| format!("{ALBUM_COVER}{}", c.id)));
        cards.extend(self.liked_artists.iter().chain(&self.disliked_artists).chain(&self.found.artists).chain(page.into_iter().flat_map(|a| &a.similar)).map(|c| format!("{ARTIST_COVER}{}", c.id)));
        cards.extend(self.home.blocks.iter().enumerate().flat_map(|(index, block)| block.items[self.home_shown(index, block)].iter()).map(home_item_key));
        cards.extend(self.album.iter().map(|a| format!("{ALBUM_COVER}{}", a.id)));
        let album_cards = self.album.iter().flat_map(|a| &a.versions).chain(&self.album_others).chain(&self.discography);
        cards.extend(album_cards.map(|c| format!("{ALBUM_COVER}{}", c.id)));
        cards.extend(self.similar.iter().chain(&self.tag_lists).chain(&self.found.waves).chain(self.block.iter().flat_map(|b| &b.items)).map(home_item_key));
        for found in self.search_cache.values() {
            cards.extend(found.albums.iter().map(|c| format!("{ALBUM_COVER}{}", c.id)));
            cards.extend(found.artists.iter().map(|c| format!("{ARTIST_COVER}{}", c.id)));
        }
        cards.extend(self.current_track().map(|t| format!("{WAVE_BIG}{}", t.id)));
        cards.extend(page.iter().map(|a| format!("{ARTIST_COVER}{}", a.id)));
        cards.extend(self.vibe_rooms.iter().map(|room| format!("{VIBE_COVER}{}", room.id)));
        cards.extend(self.clip_cover_keys());
        cards.extend(self.concert_cover_keys());
        let wheel = self.wheel.iter().flat_map(|(_, items)| items);
        cards.extend(wheel.flat_map(|item| [format!("{WHEEL_COVER}{}", item.id), format!("{WHEEL_BLUR}{}", item.id)]));
        self.covers.retain(|id, _| id == AVATAR_COVER || id.starts_with(PLAYLIST_COVER) || id.starts_with(PIN_COVER_PREFIX) || cards.contains(id) || keep.contains(id));
        if self.sampled_accents.len() > self.covers.len() {
            let kept: std::collections::HashSet<_> = self.covers.values().map(image::Handle::id).collect();
            self.sampled_accents.retain(|id,_|kept.contains(id));
        }
        self.cover_tints.retain(|id,_|keep.contains(id));
        self.cover_sources.retain(|id,_|self.covers.contains_key(id));
        self.cover_failed.borrow_mut().retain(|_,at|at.elapsed()<COVER_RETRY);
        // Запросы в пути остаются помеченными до ответа, иначе очистка запускает их повторно.
    }

    /// Волне важно знать, что с треком стало. Ошибка здесь музыке не мешает.
    /// Без сети отзыв откладывается на диск и уходит пачкой, когда связь вернётся.
    fn feedback(&self, kind: &'static str, track: Option<&Track>, played: Option<f32>) {
        if let Some(t)=track { smart_wave::react(t,kind,played); }
        if track.is_some_and(|t| personal_song::is_local(&t.id)) { return; }
        // Реакции меняют локальный профиль вкуса по трекам, ID и именам артистов (и вне волны тоже).
        if let Some(track) = track {
            let artists: Vec<String> = track
                .artist_list
                .iter()
                .map(|(_, id)| id.clone())
                .filter(|id| !id.is_empty() && !uncensor::is_synthetic_artist_id(id))
                .collect();
            let artist_names: Vec<String> = track
                .artist_list
                .iter()
                .map(|(name, _)| name.clone())
                .filter(|name| !name.is_empty())
                .collect();
            taste::react_track(
                kind,
                &track.id,
                &artists,
                &artist_names,
                played,
                track.duration.as_secs_f32(),
            );
            if self.wave.is_some()
                && (kind == "dislike" || (kind == "skip" && played.is_some_and(|s| s < 30.0)))
            {
                let mut ra = self.wave_repelled_artists.borrow_mut();
                for (_, aid) in &track.artist_list {
                    if !aid.is_empty() {
                        ra.insert(aid.clone());
                    }
                }
                let mut rg = self.wave_repelled_genres.borrow_mut();
                for g in &track.genres {
                    let code = g.trim().to_ascii_lowercase();
                    if !code.is_empty() {
                        rg.insert(code);
                    }
                }
            }
        }
        if kind == "radioStarted" {
            self.wave_repelled_artists.borrow_mut().clear();
            self.wave_repelled_genres.borrow_mut().clear();
        }
        let (Some(session), Some(token)) = (self.wave.clone(), self.token()) else { return };
        if track.is_some_and(|t| uncensor::is_synthetic_track_id(&t.id)) {
            return;
        }
        let body = api::feedback_body(kind, track, played);
        let seeds = self.wave_base.clone();
        if self.offline {
            offline::keep_feedback(&session, &seeds, body);
            return;
        }
        std::thread::spawn(move || {
            if let Err(e) = api::wave_feedback(&session, &body, &token) {
                if api::network_error(&e) {
                    offline::keep_feedback(&session, &seeds, body);
                }
            }
        });
    }

    /// Отчёт о прослушивании уходит в фоне; ошибка на музыку не влияет.
    /// Без сети отчёты откладываются на диск и уходят, когда связь вернётся.
    fn send_plays(&self, reports: Vec<serde_json::Value>) {
        if self.offline {
            offline::keep_plays(reports);
            return;
        }
        let Some(token) = self.token() else { return };
        std::thread::spawn(move || {
            if let Err(e) = api::plays(reports.clone(), &token) {
                if api::network_error(&e) {
                    offline::keep_plays(reports);
                }
            }
        });
    }

    /// Добавляет время звучания с прошлого замера.
    fn listen_count(&mut self) {
        let now = Instant::now();
        let playing = self.active && self.player.as_ref().is_some_and(|p| !p.is_paused());
        if let (Some(listen), Some(last), true) = (self.listen.as_mut(), self.listen_tick, playing) {
            listen.played += now.duration_since(last).as_secs_f32();
        }
        self.listen_tick = Some(now);
    }

    /// Закрывает прослушивание прошлого трека с причиной смены.
    fn listen_finish(&mut self) {
        self.listen_count();
        let reason = self.change_reason.take().unwrap_or("other_track");
        let Some(listen) = self.listen.take().filter(|listen| listen.started.is_some()) else { return };
        let position = if reason == "finish" { listen.length } else { self.player.as_ref().map_or(self.position, |p| p.position()).as_secs_f32() };
        self.send_plays(vec![listen.report(position, Some(reason), false)]);
    }

    /// Удаление с отменой: уведомление с кнопкой «Отменить», по истечении — запрос на сервер.
    /// Прошлое отложенное удаление при этом выполняется сразу.
    fn pending_start(&mut self, pending: Pending, text: String) -> Task<Message> {
        let earlier = self.pending_commit();
        let id = self.notice.as_ref().map_or(1, |(id, _, _)| id + 1);
        self.notice = Some((id, text, true));
        self.pending = Some((id, pending));
        let expire = Task::perform(background(|| std::thread::sleep(UNDO_TIME)), move |()| Message::UndoExpire(id));
        Task::batch([earlier, expire])
    }

    /// Отправляет отложенное удаление на сервер.
    fn pending_commit(&mut self) -> Task<Message> {
        let (Some((_, pending)), Some(uid), Some(token)) = (self.pending.take(), self.uid.clone(), self.token()) else { return Task::none() };
        match pending {
            Pending::Playlist(list, _) => {
                let kind = list.kind;
                let wanted = kind.clone();
                Task::perform(background(move || api::delete_playlist(&uid, &kind, &token)), move |r| Message::PlaylistDeleted(wanted.clone(), r))
            }
            Pending::Track(list, track, _) => Task::perform(background(move || api::remove_from_playlist(&uid, &list.kind, &track, &token)), Message::TrackRemoved),
        }
    }

    /// Пункты меню «…» открытой страницы: значок, подпись, что сделать и опасный ли пункт.
    fn page_menu_items(&self) -> Vec<(ui::Glyph, String, Message, bool)> {
        let link_and_pin = |target: PinRef, link: Option<String>| {
            let pinned = self.pins.iter().any(|pin| target.matches(pin));
            let mut items = vec![(ui::PIN, if pinned { "Открепить" } else { "Закрепить" }.to_string(), Message::Pin(target), false)];
            if let Some(link)=link {
                items.push((ui::LINK, "Скопировать ссылку".to_string(), Message::CopyText(link), false));
            }
            items
        };
        match self.section {
            Section::Artist => {
                let Some(artist) = &self.artist else { return Vec::new() };
                let mut items = link_and_pin(PinRef::Artist(artist.id.clone()), sharing::share_card(api::Link::Artist(artist.id.clone())));
                items.insert(0,(ui::PLUS, "Добавить свою песню".into(), song_editor::new(Some((artist.name.clone(), artist.id.clone()))), false));
                let disliked = self.disliked_artists.iter().any(|c| c.id == artist.id);
                items.push((ui::DISLIKE, if disliked { "Убрать дизлайк" } else { "Не нравится" }.to_string(), Message::ArtistDislike, false));
                items.push((ui::EDIT, "Подменить…".to_string(), Message::SpoofOpen(Box::new(SpoofForm::artist(artist))), false));
                items
            }
            Section::Playlists => {
                let Some(list) = &self.playlist else { return Vec::new() };
                if list.source == Source::Album {
                    let mut items = link_and_pin(PinRef::Album(list.kind.clone()), sharing::album_card(&list.kind, self.album.as_ref()));
                    if let Some(album) = &self.album {
                        if self.studio.admin_stamp().is_some() && album.kind==AlbumKind::Music {
                            items.insert(0,(ui::PLUS,"Добавить трек в библиотеку ASIS".into(),library_editor::create(album),false));
                        }
                        items.push((ui::LINK, "HTML-код".to_string(), Message::DialogOpen(Dialog::Embed(Embed::album(&album.id, &album.title, &album.artists))), false));
                    }
                    if let Some(album) = self.album.as_ref().filter(|album| album.kind != AlbumKind::Music) {
                        let label = if album.finished { "Отметить непрослушанным" } else { "Отметить прослушанным" };
                        items.push((ui::CHECK, label.to_string(), Message::AlbumFinished(!album.finished), false));
                    }
                    items.extend(self.download_item());
                    items.extend(self.archive_item());
                    items.extend(self.uc_item());
                    if let Some(album) = &self.album {
                        items.push((ui::EDIT, "Подменить…".to_string(), Message::SpoofOpen(Box::new(SpoofForm::album(album))), false));
                    }
                    return items;
                }
                let mut items = link_and_pin(PinRef::Playlist(list.owner.clone(), list.kind.clone()), sharing::playlist_card(&list.owner,&list.kind));
                items.push((ui::LINK, "HTML-код".to_string(), Message::DialogOpen(Dialog::Embed(Embed::playlist(&list.owner, &list.kind, &list.title))), false));
                items.extend(self.download_item());
                items.extend(self.archive_item());
                items.extend(self.uc_item());
                if self.is_own(list) {
                    items.push((ui::EDIT, "Переименовать".to_string(), Message::DialogOpen(Dialog::Rename(list.clone())), false));
                    items.push((ui::NOTES, "Изменить описание".to_string(), Message::DialogOpen(Dialog::Describe(list.clone())), false));
                    items.push((ui::IMAGE, if list.cover.is_some() { "Изменить обложку" } else { "Добавить обложку" }.to_string(), Message::CoverPick(list.clone()), false));
                    items.push((ui::PLUS, "Загрузить трек".to_string(), Message::UploadPick(list.clone()), false));
                    if let Some(meta) = &self.list_meta {
                        let private = meta.2 == "private";
                        items.push((if private { ui::GLOBE } else { ui::LOCK }, if private { "Сделать публичным" } else { "Сделать приватным" }.to_string(), Message::Visibility(list.clone()), false));
                    }
                    items.push((ui::DELETE, "Удалить плейлист".to_string(), Message::DialogOpen(Dialog::Delete(list.clone())), true));
                }
                items
            }
            _ => Vec::new(),
        }
    }

    /// Кнопка «…» в шапке страницы.
    fn page_more<'a>(&self) -> Element<'a, Message> {
        hint(shine(button(container(ui::icon(ui::MORE, 22.0, ui::c().text)).center(22)).padding(9).style(ui::secondary).on_press(Message::PageMenuOpen), 24.0), "Ещё")
    }

    fn view_page_menu(&self, x: f32, y: f32) -> Element<'_, Message> {
        let (alpha, live) = (self.page_menu_fade.shown(), self.page_menu_fade.live);
        let items = self.page_menu_items();
        let count = items.len();
        let list = items.into_iter().fold(column![], |list, (icon, label, message, danger)| {
            let tint = if danger { ui::c().danger } else { ui::c().text };
            let mark = if danger { ui::c().danger } else { ui::c().muted };
            list.push(glow(
                button(row![ui::icon(icon, 20.0, mark.scale_alpha(alpha)), text(label).color(tint.scale_alpha(alpha))].spacing(12).align_y(Alignment::Center))
                    .width(Length::Fill)
                    .height(MENU_ITEM)
                    .padding([9, 10])
                    .style(ui::menu_item)
                    .on_press(Message::PageMenuPick(Box::new(message))),
                6.0,
            ))
        });
        popup(list.into(), x, y, MENU_WIDTH, count as f32 * MENU_ITEM, alpha, live)
    }

    /// Скачивает следующий трек из очереди скачивания. Качается по одному, чтобы не мешать звуку.
    fn reset_downloads(&mut self) {
        self.batch.reset();
        self.download_now = None;
        self.download_queue.clear();
        self.download_batch = 0;
        self.download_done = 0;
        self.download_failed = 0;
    }

    fn pending_downloads(&self) -> Vec<String> {
        self.download_now.iter().cloned()
            .chain(self.download_queue.iter().map(|t|t.id.clone()))
            .chain(self.batch.waiting.iter().cloned())
            .chain(self.batch.retry.iter().cloned()).collect()
    }

    fn remember_downloads(&mut self) {
        if let Some(uid) = &self.uid {
            let ids = self.pending_downloads();
            if download_queue::save(uid, &ids.iter().map(String::as_str).collect::<Vec<_>>()).is_err() {
                self.error = Some("Не удалось сохранить очередь. Проверьте место на диске.".into());
            }
        }
    }

    fn finish_downloads(&mut self) -> Task<Message> {
        let mut note = self.batch.status(self.download_done, self.download_batch, self.download_failed);
        if let Some(reason) = &self.batch.reason { note += &format!(" · {reason}"); }
        if self.download_done > 0 { self.downloads_changed(); }
        if !self.batch.retry.is_empty() { note+=&format!(" · в очереди {}",self.batch.retry.len()); }
        self.batch.summary = note.clone();
        self.remember_downloads();
        self.download_done = 0;
        self.download_failed = 0;
        self.download_batch = 0;
        self.notify(note)
    }

    fn download_next(&mut self) -> Task<Message> {
        if self.download_now.is_some() || self.batch.preparing { return Task::none(); }
        if self.download_queue.is_empty() && self.batch.waiting.is_empty() {
            return self.finish_downloads();
        }
        let Some(token) = self.token().filter(|_|!self.offline) else {
            return self.update(Message::DownloadStop);
        };
        let generation = self.batch.generation;
        if let Some(track) = self.download_queue.pop_front() {
            self.download_now = Some(track.id.clone());
            let (quality, id) = (self.playback_quality().code(), track.id.clone());
            return Task::perform(background(move || offline::download(&track, quality, &token)),
                move |result| Message::Downloaded(generation, id.clone(), result));
        }
        self.batch.preparing = true;
        let ids = self.batch.waiting.iter().take(LIKES_PAGE).cloned().collect::<Vec<_>>();
        Task::perform(background(move || download_queue::page(&ids, |page|api::tracks_by_ids(page,&token))),
            move |rows| Message::LikesForDownload(generation,rows))
    }

    fn downloads_changed(&mut self) {
        self.download_ids = self.downloads.iter().map(|saved| saved.track.id.clone()).collect();
        self.download_tracks = self.downloads.iter().map(|saved| saved.track.clone()).collect();
        if offline::save(&self.downloads).is_err() {
            self.error = Some("Не удалось обновить список скачанного. Проверьте место на диске.".into());
        }
    }

    fn sync_catalog_and_downloads(&mut self) -> Task<Message> {
        let mut tasks = Vec::new();
        if let Some(res) = uncensor::reconcile_catalog_lifecycle() {
            if res.changed {
                tasks.push(self.refresh_catalog_library(true));
            }
            if !res.redirected_yandex_likes.is_empty() || !res.redirected_yandex_dislikes.is_empty() {
                let mut likes_changed = false;
                for id in &res.redirected_yandex_likes {
                    if self.liked_set.insert(id.clone()) {
                        self.liked_ids.insert(0, id.clone());
                        likes_changed = true;
                    }
                }
                if likes_changed {
                    self.likes_edits += 1;
                    if !self.liked.is_empty() || self.section == Section::Likes {
                        self.liked.clear();
                        self.likes_from = 0;
                        tasks.push(self.likes_more());
                    }
                }
                for id in &res.redirected_yandex_dislikes {
                    self.disliked.insert(id.clone());
                }
                if let Some(profile) = &self.profile {
                    offline::save_account(profile, &self.liked_ids, &self.disliked.iter().cloned().collect::<Vec<_>>());
                }
            }
            if !self.offline {
                if let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) {
                    if !res.redirected_yandex_likes.is_empty()
                        || !res.redirected_yandex_dislikes.is_empty()
                        || !res.redirected_yandex_playlist_tracks.is_empty()
                    {
                        let likes = res.redirected_yandex_likes.clone();
                        let dislikes = res.redirected_yandex_dislikes.clone();
                        let pl_tracks = res.redirected_yandex_playlist_tracks.clone();
                        tasks.push(Task::perform(
                            background(move || {
                                for id in likes {
                                    let _ = api::set_liked(&uid, &id, true, &token);
                                }
                                for id in dislikes {
                                    let _ = api::set_disliked(&uid, &id, true, &token);
                                }
                                let unique_ids: Vec<String> = {
                                    let mut seen = HashSet::new();
                                    pl_tracks
                                        .iter()
                                        .filter_map(|(_, id)| seen.insert(id.clone()).then(|| id.clone()))
                                        .collect()
                                };
                                if !unique_ids.is_empty() {
                                    if let Ok(tracks) = api::tracks_by_ids(&unique_ids, &token) {
                                        let by_id: HashMap<String, Track> = tracks
                                            .into_iter()
                                            .map(|t| (t.id.clone(), t))
                                            .collect();
                                        for (pl_key, tid) in pl_tracks {
                                            let Some((owner, kind)) = pl_key.split_once(':') else { continue };
                                            if owner != uid {
                                                continue;
                                            }
                                            if let Some(track) = by_id.get(&tid) {
                                                let _ = api::add_to_playlist(&uid, kind, track, &token);
                                            }
                                        }
                                    }
                                }
                            }),
                            |()| Message::Noop,
                        ));
                    }
                }
            }

            let own_ids: HashSet<String> = uncensor::own_audio_ids().into_iter().collect();
            let mut redirected_download_ids: Vec<String> = Vec::new();
            for saved in &self.downloads {
                let id = &saved.track.id;
                let dead = uncensor::is_synthetic_track_id(id)
                    && !res.active_track_ids.contains(id)
                    && !own_ids.contains(id);
                if dead {
                    if let Some(target_id) = res.track_redirects.get(id) {
                        if !redirected_download_ids.contains(target_id) {
                            redirected_download_ids.push(target_id.clone());
                        }
                    }
                }
            }
            self.download_queue.retain(|t| {
                !uncensor::is_synthetic_track_id(&t.id)
                    || res.active_track_ids.contains(&t.id)
                    || own_ids.contains(&t.id)
            });
            redirected_download_ids.retain(|id| {
                !self.download_ids.contains(id)
                    && self.download_now.as_deref() != Some(id.as_str())
                    && !self.download_queue.iter().any(|q| &q.id == id)
            });
            if !redirected_download_ids.is_empty() && !self.offline && self.traffic.cap().is_none() {
                if let Some(token) = self.token() {
                    tasks.push(Task::perform(
                        background(move || api::tracks_by_ids(&redirected_download_ids, &token).unwrap_or_default()),
                        Message::CatalogTracksMigrated,
                    ));
                }
            }
        }
        tasks.push(self.sync_download_replacements());
        Task::batch(tasks)
    }

    /// Обновляет только метаданные. Сохранённые пользователем файлы остаются на диске.
    fn sync_download_replacements(&mut self) -> Task<Message> {
        let mut meta_changed = false;
        for saved in &mut self.downloads {
            let preserved_dur = saved
                .audio_duration_ms
                .or_else(|| Some(saved.track.duration.as_millis() as u64).filter(|&d| d > 0));
            let refreshed = uncensor::refresh_track_metadata(&saved.track);
            if refreshed.title != saved.track.title
                || refreshed.artists != saved.track.artists
                || refreshed.artist_list != saved.track.artist_list
                || refreshed.cover != saved.track.cover
                || refreshed.explicit != saved.track.explicit
                || refreshed.genres != saved.track.genres
                || refreshed.year != saved.track.year
                || refreshed.language != saved.track.language
                || refreshed.similar_artists != saved.track.similar_artists
                || refreshed.unavailable != saved.track.unavailable
            {
                saved.track = refreshed;
                if saved.audio_duration_ms.is_none() {
                    saved.audio_duration_ms = preserved_dur;
                }
                meta_changed = true;
            }
        }
        if meta_changed {
            self.downloads_changed();
        }
        // Never overwrite or remove a user's saved audio in response to a
        // change of catalog or playback settings. Resolve its source at play time.
        self.downloads_uncensor_version = uncensor::version();
        Task::none()
    }

    /// Пункт меню страницы: загрузить её треки без цензуры в «Загруженное».
    fn uc_item(&self) -> Option<(ui::Glyph, String, Message, bool)> {
        let ids: Vec<String> = self.playlist_tracks.iter().filter(|track| everywhere::can(track)).map(|track| track.id.clone()).collect();
        (!ids.is_empty()).then(|| (ui::UPLOAD, "Загрузить без цензуры…".to_string(), Message::UcPickOpen(ids), false))
    }

    fn uc_state(&self, id: &str) -> UcState {
        if self.uc_uploaded.contains_key(id) {
            UcState::Done
        } else if self.uc_now.as_ref().is_some_and(|track| track.id == id) || self.uc_queue.iter().any(|track| track.id == id) {
            UcState::Busy
        } else {
            UcState::Free
        }
    }

    /// Ставит треки в очередь загрузки без цензуры; уже загруженные и загружаемые пропускаются.
    fn uc_enqueue(&mut self, tracks: Vec<Track>) -> Task<Message> {
        let mut fresh: Vec<Track> = Vec::new();
        for track in tracks {
            if self.uc_state(&track.id) == UcState::Free && everywhere::can(&track) && !fresh.iter().any(|known| known.id == track.id) {
                fresh.push(track);
            }
        }
        if fresh.is_empty() {
            return self.notify_quick("Версия без цензуры уже в «Загруженном»".to_string());
        }
        if self.uc_now.is_none() && self.uc_queue.is_empty() {
            self.uc_batch = 0;
            self.uc_done = 0;
            self.uc_moved = false;
            self.uc_failed.clear();
        }
        self.uc_batch += fresh.len();
        self.uc_queue.extend(fresh);
        self.uc_next()
    }

    /// Загружает следующий трек: по одному, Яндексу нужно время на обработку.
    fn uc_next(&mut self) -> Task<Message> {
        if self.uc_now.is_some() {
            return Task::none();
        }
        let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
        let Some(track) = self.uc_queue.pop_front() else { return Task::none() };
        self.uc_now = Some(track.clone());
        let liked = self.liked_set.contains(&track.id);
        let (quality, id) = (self.quality.code(), track.id.clone());
        Task::perform(background(move || everywhere::upload(&track, liked, &uid, quality, &token)), move |result| Message::UcUploaded(id.clone(), result))
    }

    /// Пачка загружена: итог и сверка лайков, если они переехали на копии.
    fn uc_finish(&mut self) -> Task<Message> {
        let (done, failed) = (self.uc_done, self.uc_failed.len());
        let text = match (done, failed) {
            (0, _) => format!("Не удалось загрузить без цензуры: {}", self.uc_failed.first().cloned().unwrap_or_default()),
            (_, 0) if self.uc_batch == 1 => "Трек без цензуры в «Загруженном»: теперь он играет на всех устройствах, и на телефоне тоже".to_string(),
            (_, 0) => format!("Загружено без цензуры: {done}. Такие треки играют на всех устройствах, и на телефоне тоже"),
            _ => format!("Загружено без цензуры: {done}, не вышло: {failed}"),
        };
        let text = if self.uc_moved { format!("{text}. Лайки перенесены на загруженные копии") } else { text };
        let notice = self.notify(text);
        let sync = if self.uc_moved { self.update(Message::SyncTick) } else { Task::none() };
        Task::batch([notice, sync])
    }

    /// Пункт меню страницы: скачать её треки или убрать их, если скачаны все.
    fn download_item(&self) -> Option<(ui::Glyph, String, Message, bool)> {
        let tracks: Vec<&Track> = self.playlist_tracks.iter().filter(|track| !track.unavailable).collect();
        if tracks.is_empty() {
            return None;
        }
        if tracks.iter().all(|track| self.download_ids.contains(&track.id)) {
            let ids = tracks.iter().map(|track| track.id.clone()).collect();
            return Some((ui::DELETE, "Удалить из скачанного".to_string(), Message::DownloadRemove(ids), false));
        }
        Some((ui::DOWNLOAD, "Скачать".to_string(), Message::Download(tracks.into_iter().cloned().collect()), false))
    }

    /// У скачанного трека перед исполнителем значок: он играет и без интернета.
    /// Свой загруженный трек: значок, как в оригинале, — слушать его можете только вы.
    fn ugc_mark<'a>(&self, track: &Track, line: iced::widget::Row<'a, Message>) -> iced::widget::Row<'a, Message> {
        if !track.ugc {
            return line;
        }
        line.push(hint(container(ui::icon(ui::PRIVATE, 18.0, ui::c().muted)).padding(4), "Этот трек можете слушать только вы"))
    }

    fn download_mark<'a>(&self, track: &Track, names: Element<'a, Message>) -> Element<'a, Message> {
        if !self.download_ids.contains(&track.id) {
            return names;
        }
        row![ui::icon(ui::DOWNLOAD_DONE, 14.0, ui::c().accent), names].spacing(4).align_y(Alignment::Center).into()
    }

    /// Переставляет трек: в очереди только в окне, в своём плейлисте ещё и на сервере.
    fn move_track(&mut self, list: DragList, from: usize, to: usize) -> Task<Message> {
        match list {
            DragList::Queue => {
                // Играющий трек и всё, что до него, не двигаются.
                let floor = self.current.map_or(0, |current| current + 1);
                if from < floor || to < floor || from >= self.queue.len() || to >= self.queue.len() {
                    return Task::none();
                }
                let track = self.queue.remove(from);
                self.queue.insert(to, track);
                self.queue_order.moved(floor, from, to);
                self.save_session();
                Task::none()
            }
            DragList::Playlist => {
                let (Some(uid), Some(token), Some(playlist)) = (self.uid.clone(), self.token(), self.playlist.clone()) else { return Task::none() };
                if !self.is_own(&playlist) || from >= self.playlist_tracks.len() || to >= self.playlist_tracks.len() {
                    return Task::none();
                }
                let track = self.playlist_tracks.remove(from);
                self.playlist_tracks.insert(to, track.clone());
                Task::perform(background(move || api::move_in_playlist(&uid, &playlist.kind, &track, from, to, &token)), Message::TrackMoved)
            }
            DragList::Lists => {
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                if from >= self.playlists.len() || to >= self.playlists.len() {
                    return Task::none();
                }
                let list = self.playlists.remove(from);
                self.playlists.insert(to, list.clone());
                Task::perform(background(move || api::move_playlist(&uid, &list.kind, from, to, &token)), Message::ListsMoved)
            }
        }
    }

    /// Карточка своего плейлиста: ручка в углу обложки, взятая карточка бледнеет,
    /// место, куда она встанет, отмечено чертой сбоку.
    fn drag_card<'a>(&self, card: Element<'a, Message>, index: usize) -> Element<'a, Message> {
        let grip = mouse_area(container(ui::icon(ui::GRIP, 18.0, iced::Color::WHITE)).padding(4).style(ui::overlay)).on_press(Message::DragStart(DragList::Lists, index)).interaction(mouse::Interaction::Grab);
        let grip = container(hint(grip, "Перетащить")).padding(CARD_PAD + 8.0);
        let Some((_, from, over)) = self.drag.filter(|(dragged, _, _)| *dragged == DragList::Lists) else { return stack![card, grip].into() };
        let veil = if self.skin.has_backdrop() { iced::Color::BLACK.scale_alpha(0.35) } else { ui::c().content.scale_alpha(0.6) };
        let card: Element<'a, Message> = if index == from { reveal(card).veil(veil).into() } else { card };
        let mut layers = stack![mouse_area(card).on_move(move |point| Message::DragOver(index, point.x)), grip];
        if let Some((_, after)) = over.filter(|(at, after)| *at == index && drop_index(from, *at, *after).is_some()) {
            let line = container(Space::new()).width(3).height(Length::Fill).style(|_| container::Style::default().background(ui::c().accent));
            layers = layers.push(container(line).width(Length::Fill).height(Length::Fill).align_x(if after { Alignment::End } else { Alignment::Start }));
        }
        layers.into()
    }

    /// За эту ручку строку перетаскивают.
    fn grip<'a>(list: DragList, index: usize) -> Element<'a, Message> {
        mouse_area(container(ui::icon(ui::GRIP, 18.0, ui::c().muted)).padding(6)).on_press(Message::DragStart(list, index)).interaction(mouse::Interaction::Grab).into()
    }

    /// Строка во время перетаскивания: ловит курсор, взятая строка бледнеет, место, куда трек
    /// встанет, отмечено линией.
    fn drag_target<'a>(&self, row: Element<'a, Message>, list: DragList, index: usize) -> Element<'a, Message> {
        let Some((_, from, over)) = self.drag.filter(|(dragged, _, _)| *dragged == list) else { return row };
        let veil = if self.skin.has_backdrop() { iced::Color::BLACK.scale_alpha(0.35) } else { ui::c().content.scale_alpha(0.6) };
        let row: Element<'a, Message> = if index == from { reveal(row).veil(veil).into() } else { row };
        let mut layers = stack![mouse_area(row).on_move(move |point| Message::DragOver(index, point.y))];
        if let Some((_, below)) = over.filter(|(at, below)| *at == index && drop_index(from, *at, *below).is_some()) {
            let line = container(Space::new()).width(Length::Fill).height(2).style(|_| container::Style::default().background(ui::c().accent));
            layers = layers.push(container(line).height(ROW).align_y(if below { Alignment::End } else { Alignment::Start }));
        }
        layers.into()
    }

    /// Пока строку или карточку тащат у верхнего или нижнего края списка, он сам едет туда,
    /// тем быстрее, чем ближе курсор к краю.
    fn drag_scroll(&self, elapsed: f32) -> Task<Message> {
        if self.drag.is_none() {
            return Task::none();
        }
        let (_, y) = *CURSOR.lock().unwrap();
        let (_, height) = *WINDOW.lock().unwrap();
        let bottom = height - BAR_HEIGHT - 24.0;
        let push = if y < DRAG_EDGE_TOP { -(DRAG_EDGE_TOP - y) } else if y > bottom - DRAG_EDGE { y - (bottom - DRAG_EDGE) } else { return Task::none() };
        let step = (push / DRAG_EDGE).clamp(-1.0, 1.0) * DRAG_SCROLL_SPEED * elapsed;
        let target = if self.section == Section::Wave { WAVE_QUEUE } else { LIST };
        operation::scroll_by(Id::new(target), scrollable::AbsoluteOffset { x: 0.0, y: step })
    }

    /// Отдаёт Яндексу место в играющем выпуске или книге и запоминает его до конца запуска.
    fn progress_save(&mut self, finished: bool) {
        let (Some(track), Some(token)) = (self.current_track().filter(|track| track.remember).cloned(), self.token()) else { return };
        if !self.active && !finished {
            return;
        }
        let length = track.duration.as_secs_f32();
        let place = if finished { length } else { self.player.as_ref().map_or(self.position, Player::position).as_secs_f32() };
        self.progress.insert(track.id.clone(), place);
        self.progress_at = Some(Instant::now());
        std::thread::spawn(move || {
            if let Err(e) = api::save_progress(&track.id, place, length, finished, &token) {
                eprintln!("место в выпуске не сохранилось: {e}");
            }
        });
    }

    /// Откуда играет трек: контекст, его номер и страница, как их называет официальный клиент.
    fn listen_new(&self, track: &Track) -> api::Listen {
        let screen = |page: &str| format!("desktop-{page}_screen-default");
        if self.wave_queue {
            let mut listen = api::Listen::new(track, screen("wave_landing"), "radio", Some(self.wave_base.join(",")).filter(|seeds| !seeds.is_empty()));
            listen.radio = self.wave.clone().map(|session| (session, track.batch.clone()));
            return listen;
        }
        let (page, context, item, playlist) = match &self.queue_from {
            QueueFrom::List(list) if list.source == Source::Album => ("album", "album", Some(list.kind.clone()), None),
            QueueFrom::List(list) if !list.owner.is_empty() => {
                let id = format!("{}:{}", list.owner, list.kind);
                ("playlist", "playlist", Some(id.clone()), Some(id))
            }
            QueueFrom::Artist(id) | QueueFrom::Familiar(id) => ("artist", "artist", Some(id.clone()), None),
            QueueFrom::Search => ("search", "search", None, None),
            QueueFrom::Likes | QueueFrom::Dislikes => ("playlist", "other", None, None),
            QueueFrom::Downloads => ("downloads", "other", None, None),
            QueueFrom::History => ("history", "other", None, None),
            QueueFrom::List(_) | QueueFrom::Unknown => ("main", "other", None, None),
        };
        let mut listen = api::Listen::new(track, screen(page), context, item);
        listen.playlist = playlist;
        listen
    }

    /// Цвет обложки играющего трека: по крупной, а пока её нет — по уже загруженной мелкой.
    /// Живой фон плеера на весь экран просит кадры, пока играет музыка или он ещё замирает.
    fn full_shader(&self) -> bool {
        self.full_fade.item.is_some() && !self.lite &&
            !matches!(self.skin, Skin::Akane | Skin::Sakura | Skin::Eclipse | Skin::Winter | Skin::Orbit)
    }

    fn vibe_moving(&self) -> bool {
        caption::visible() && self.full_shader() && (self.is_playing() || self.vibe_speed > 0.0)
    }

    fn vibe_step(&mut self, elapsed: f32) {
        if !self.vibe_moving() {
            return;
        }
        let playing = self.is_playing();
        let target = if playing { 1.0 } else { 0.0 };
        self.vibe_speed += (target - self.vibe_speed) * (1.0 - (-elapsed * VIBE_EASE).exp());
        if !playing && self.vibe_speed < 0.01 {
            self.vibe_speed = 0.0;
        }
        self.vibe_time += elapsed * self.vibe_speed;
        // Уровни сняты после громкости плеера: тихая громкость не должна гасить анимацию.
        let gain = self.player.as_ref().map_or(self.volume, Player::active_volume).max(0.05);
        let levels = self.player.as_ref().filter(|_| playing && !self.muted).map_or([0.0; 3], |player| player.levels());
        for ((shown, level), boost) in self.vibe_levels.iter_mut().zip(levels).zip(VIBE_BOOST) {
            let level = (level / gain * boost).min(1.0);
            // Удар подхватывается быстро, затухает плавнее.
            let speed = if level > *shown { VIBE_ATTACK } else { VIBE_RELEASE };
            *shown += (level - *shown) * (1.0 - (-elapsed * speed).exp());
        }
    }

    fn palette_target(&self)->iced::Color {
        let Some(track) = self.current_track() else { return iced::Color::TRANSPARENT };
        let Some(art) = self.covers.get(&format!("{WAVE_BIG}{}", track.id))
            .or_else(|| self.cached_track_art(track)) else { return iced::Color::TRANSPARENT };
        self.sampled_accents.get(&art.id()).copied().unwrap_or(iced::Color::TRANSPARENT)
    }

    fn sync_cover_palette(&mut self) {
        // Open panels and settings reflect the new track immediately. The
        // unobstructed player retains its short, frame-driven transition.
        if !self.cover_theme || (!self.lite && self.dialog.is_none() && self.wave_drawer.item.is_none()
            && self.section == Section::Wave && self.player_full) { return; }
        let target = self.palette_target();
        if self.palette_tint != target {
            self.palette_tint = target;
            ui::tint((target.a > 0.).then_some(target));
        }
    }

    fn full_target(&self) -> iced::Color {
        let Some(track) = self.current_track() else { return ui::c().tile };
        self.cover_tints.get(&track.id).copied().unwrap_or(ui::c().tile)
    }

    fn current_track(&self) -> Option<&Track> {
        self.queue.get(self.current?)
    }

    /// Возвращает очередь прошлого запуска. Музыка не включается сама.
    fn restore(&mut self, saved: session::Saved) -> Task<Message> {
        if saved.tracks.iter().any(|t| personal_song::is_local(&t.id)) &&
            self.uid.as_deref().map(song_editor::queue_owner).as_deref() != saved.from["localOwner"].as_str() {
            return Task::none();
        }
        let ids: Vec<String> = saved.tracks.iter().filter(|t| !personal_song::is_local(&t.id)).map(|track| track.id.clone()).collect();
        let check = match self.token().filter(|_| !ids.is_empty()) {
            Some(token) => Task::perform(background(move || api::availability(&ids, &token)), Message::Availability),
            None => Task::none(),
        };
        Task::batch([check, self.restore_queue(saved)])
    }

    fn restore_queue(&mut self, saved: session::Saved) -> Task<Message> {
        self.queue_order = queue_order::Order::restore(saved.next_count, saved.tracks.len(), saved.current, &saved.from["shuffleOrder"]);
        self.session_key = Some(queue_key(&saved.tracks, &saved.title, self.queue_order.ranks()));
        self.cancel_after_track();
        self.queue = saved.tracks;
        for track in &mut self.queue {
            if uncensor::file(&track.id).is_some() {
                track.original_unavailable |= track.unavailable;
                track.unavailable = false;
            }
        }
        self.queue_from = Self::queue_from_saved(&saved.from);
        self.current = Some(saved.current);
        self.position = saved.position;
        self.resume = Some(saved.position);
        self.resume_for = self.queue.get(saved.current).map(|track| track.id.clone());
        let Some(seeds) = saved.wave else {
            self.queue_title = Some(saved.title);
            self.wave_queue = false;
            return self.wheel_load();
        };
        self.queue_title = None;
        self.wave_title = Some(saved.title).filter(|title| !title.is_empty());
        self.wave_repeat = false;
        self.wave_queue = true;
        self.wave_base = seeds.clone();
        self.wave_wanted = self.wave_wanted.wrapping_add(1);
        // Прежнюю сессию продолжаем, как оригинал; если Яндекс её уже забыл — начинаем новую.
        let Some(token) = self.token() else { return Task::none() };
        let asked = self.wave_asked(&seeds, self.wave_mix.sessions);
        let played: Vec<String> = self.queue.iter().filter(|t| !personal_song::is_local(&t.id)).map(Track::full_id).collect();
        let played = played[played.len().saturating_sub(WAVE_CLONE_QUEUE)..].to_vec();
        let old = saved.wave_session;
        let base = seeds.clone();
        let resume = move || {
            // Забытую сессию Яндекс тоже «продолжает», но уже Моей волной: такую копию не берём.
            let copy = old.and_then(|old| api::wave_clone(&old, &played, &token).inspect_err(|e| eprintln!("волна не продолжилась: {e}")).ok());
            if let Some(wave) = copy.filter(|copy| base.iter().all(|seed| copy.seeds.contains(seed))) {
                return Ok((wave,None));
            }
            api::wave_new(&asked, &token).map(|wave|(wave,Some(asked)))
        };
        // Карточки «Слов в волне» и колесо не ждут продолжения сессии: им хватает треков и затравок.
        let extras = Task::batch([self.words_load(saved.current), self.wheel_load()]);
        let wanted = self.wave_wanted;
        Task::batch([extras, Task::perform(background(resume), move |result| Message::WaveResumed(wanted, seeds.clone(), result))])
    }

    /// Запоминает очередь и место, волну вместе с её зёрнами.
    fn save_session(&mut self) {
        self.session_store(false);
    }

    fn session_store(&mut self, wait: bool) {
        self.session_at = Some(Instant::now());
        let Some(current) = self.current else { return };
        let title = if self.wave_queue { self.wave_title.clone() } else { self.queue_title.clone() }.unwrap_or_default();
        let key = queue_key(&self.queue, &title, self.queue_order.ranks());
        if wait || self.session_key != Some(key) {
            self.session_key = Some(key);
            let mut from = self.queue_from_value();
            if self.queue.iter().any(|t| personal_song::is_local(&t.id)) {
                let Some(uid) = self.uid.as_deref() else { return };
                from["localOwner"] = serde_json::Value::String(song_editor::queue_owner(uid));
            }
            if let Some(ranks) = self.queue_order.ranks() {
                from["shuffleOrder"] = serde_json::json!(ranks);
            }
            session::save_queue(self.queue.clone(), title, self.wave_queue.then(|| (self.wave_base.clone(), self.wave.clone())), from, wait);
        }
        session::save_place(current, self.position, self.queue_order.pending(), wait,self.active);
    }

    fn play(&mut self, index: usize) -> Task<Message> {
        self.play_with_choice(index,source_plan::Choice::Auto)
    }

    fn play_with_choice(&mut self,index:usize,choice:source_plan::Choice) -> Task<Message> {
        if self.current != Some(index) || self.after_track.as_ref().is_some_and(|a| self.queue.get(index).is_none_or(|t| t.id != a.id)) {
            self.cancel_after_track();
        }
        if matches!(self.dialog,Some(Dialog::SourceChoice(..))) {self.dialog=None;}
        self.cancel_album_request();
        // На недоступный трек попадают перемешиванием или сменой очереди: играет следующий доступный.
        if self.queue.get(index).is_some_and(|track| !Self::is_track_playable(track)) {
            return match (index + 1..self.queue.len()).find(|&i| Self::is_track_playable(&self.queue[i])) {
                Some(next) => self.play(next),
                None => self.notify(UNAVAILABLE.to_string()),
            };
        }
        // Без сети звучит только скачанное: остальное в очереди пропускается.
        if self.offline && self.queue.get(index).is_some_and(|track| !personal_song::is_local(&track.id) && !self.download_ids.contains(&track.id)
            && !uncensor::file(&track.id).is_some_and(|(url, _)| url.starts_with(uncensor::LOCAL))) {
            let saved = (index + 1..self.queue.len()).chain(0..index).find(|&i| self.download_ids.contains(&self.queue[i].id) || personal_song::is_local(&self.queue[i].id));
            return match saved {
                Some(next) => {
                    let note = self.notify("Без интернета играет только скачанное".to_string());
                    Task::batch([note, self.play(next)])
                }
                None => self.notify("Нет подключения к интернету, а в очереди нет скачанных треков".to_string()),
            };
        }
        let (Some(player), Some(token), Some(track)) = (self.player.clone(), self.token(), self.queue.get(index).cloned()) else {
            return Task::none();
        };
        if let Some(state) = &mut self.wave_return { state.exclude(&track.id); }
        if let Some(session) = self.after_track.is_none().then(|| self.wave_pending.take()).flatten() {
            self.wave = Some(session);
            self.feedback("radioStarted", None, None);
            // Новая волна: свои треки снова могут попасться, первая пачка — без них.
            self.own_wave_used.clear();
            self.own_wave_last = false;
            self.restored_gap = restored_gap();
        }
        // Карточка трека видна на экране волны: Яндексу скажем, что её уже показали.
        self.word_open = None;
        self.word_shut = false;
        self.word_grow = 0.0;
        if let Some(card) = self.words.get(&track.id) {
            if !self.words_viewed.contains(&card.id) {
                self.words_viewed.push(card.id.clone());
            }
        }
        let restart = self.restart.take();
        // Место прошлого запуска относится только к тому же треку.
        // Сменили волну или плейлист — на том же номере уже другой трек: он играет с начала.
        let resume_for = self.resume_for.take();
        let mut resume = self.resume.take().filter(|_| self.current == Some(index) && resume_for.as_deref() == Some(track.id.as_str()));
        // Выпуск подкаста и глава книги продолжаются там, где остановились, если не дослушаны.
        if resume.is_none() && restart.is_none() && track.remember {
            let place = self.progress.get(&track.id).copied().or(track.progress).unwrap_or(0.0);
            let end = track.duration.as_secs_f32();
            if place > PROGRESS_MIN && place < end - PROGRESS_TAIL {
                resume = Some(Duration::from_secs_f32(place));
            }
        }
        let plan = self.cross_plan.take().filter(|_| !self.studio.pure && restart.is_none() && resume.is_none());
        let adaptive = self.dj && !self.muted && !(self.wave_queue && is_mix(&self.wave_base));
        self.dj_learning.begin(self.current.and_then(|i| self.queue.get(i)), &track, plan.filter(|_| adaptive));
        // В волне-сете обычный старт (без перехода) начинается с начала сведения, как в оригинале.
        if self.dj && !self.studio.pure && plan.is_none() && self.wave_queue && is_mix(&self.wave_base) && restart.is_none() && resume.is_none() {
            let mix_start = track.mix_fade.or(track.fade).map(|fade| fade.in_start).filter(|&start| start >= 0.08);
            resume = mix_start.map(Duration::from_secs_f32);
        }
        // Прошлый трек закрывается, пока плеер ещё знает его место.
        if restart.is_none() {
            self.progress_save(self.change_reason == Some("finish"));
            let again = self.change_reason == Some("finish") && self.listen.as_ref().is_some_and(|listen| listen.track == track.id);
            self.listen_finish();
            let mut listen = self.listen_new(&track);
            listen.restored = resume.is_some();
            listen.repeated = again;
            self.listen = (!personal_song::is_local(&track.id)).then_some(listen);
            self.listen_next = LISTEN_REPORT;
        }
        self.retry = None;
        self.sound = None;
        // Переход: играющий трек затихает сам, новый нарастает поверх него.
        let (generation, start_pos) = match plan {
            Some(plan) => {
                let brake = self.current_track().filter(|_| adaptive && self.speed_for(&track) == 1.)
                    .map_or(0., |prev| dj::brake(prev, &track));
                let correlated = player.repeated_seam().is_some_and(|span| ((plan.out.1-plan.out.0)-span).abs()<0.001);
                // Matched PCM only needs complementary gains. Sweeps change
                // phase and give two identical bass lines a hollow sound.
                let sweep = adaptive && !correlated && plan.fade_in.1-plan.fade_in.0 >= 0.6;
                (player.crossfade(plan.out, plan.fade_in, sweep, brake), Duration::from_secs_f32(plan.fade_in.0))
            }
            None => (player.stop(), resume.unwrap_or(Duration::ZERO)),
        };
        player.set_speed(self.speed_for(&track));
        self.play_id = generation;
        self.seeks = crossfade::Seeks::default();
        self.queue_order.select(self.current, index);
        self.current = Some(index);
        self.active = false;
        self.starting = true;
        self.starting_paused = restart == Some(true);
        self.position = start_pos;
        self.resume_seek = resume.filter(|place| !place.is_zero());
        self.seeking = None;
        self.error = None;
        // Трек с прошлого места стартует на паузе, иначе на миг слышно его начало.
        player.hold_next(restart == Some(true) || self.resume_seek.is_some());
        self.unhold = self.resume_seek.is_some() && restart != Some(true);
        if restart.is_none() {
            self.feedback("trackStarted", Some(&track), None);
        }
        let plan=source_plan::Plan::new(self,&track,choice);
        let requested = plan.choice;
        if self.preloaded.take().is_some_and(|key|key!=plan.key()) {player.invalidate_preload();}
        player.set_strict(plan.strict());
        let local_owner=self.uid.clone();
        let start=Task::perform(
            background(move || plan.play(&player,generation,&track,&token,local_owner.as_deref())),
            move |result| Message::Started(generation,requested,result),
        );
        // Reserve the first network round trip for audio. Secondary requests
        // are dispatched by Started after checking the playback generation.
        start
    }

    fn cross_plan_between(&self, current: &Track, next: &Track) -> Option<crossfade::FadeWindow> {
        let mix = self.wave_queue && is_mix(&self.wave_base);
        if !self.dj { return self.crossfade.then(||dj::plain(current,next,self.fade_seconds)).flatten(); }
        if !self.wave_queue && !self.shuffle && dj::same_album(current, next) {
            let decoded = self.player.as_ref().and_then(Player::recording_duration);
            if let Some(span) = self.player.as_ref().and_then(Player::repeated_seam) {
                let end = decoded.unwrap_or(current.duration).as_secs_f32();
                if self.position.as_secs_f32() <= end - span {
                    return Some(crossfade::FadeWindow {out:(end - span, end), fade_in:(0.,span)});
                }
                // Too late to align both masters. Skip only the verified duplicate.
                return dj::album_handoff(current,next,decoded);
            }
            if current.duration.min(next.duration).as_secs() < 30 {
                return dj::short_join(current,next,decoded);
            }
        }
        let base = crossfade::plan(
            current.duration.as_secs_f32(),
            current.fade.map(fade_marks),
            current.mix_fade.map(fade_marks),
            current.remember || current.smart_preview,
            next.duration.as_secs_f32(),
            next.fade.map(fade_marks),
            next.mix_fade.map(fade_marks),
            next.remember || next.smart_preview,
            mix,
        )?;
        if !self.dj || mix { return Some(base); }
        Some(dj::plan(current, next, base, &self.dj_learning))
    }

    fn dispatch_seek(&self, player: Player, position: Duration) -> Task<Message> {
        let generation = self.play_id;
        Task::perform(background(move || player.seek(generation, position)),
            move |result| Message::Seeked(generation, result))
    }

    /// Пора начинать переход к следующему треку: оба допускают сведение, трек играет и дошёл до окна затухания.
    fn cross_next(&self) -> Option<(usize, crossfade::FadeWindow)> {
        if self.after_track.is_some() { return None; }
        if self.studio.pure || (!self.crossfade && !self.dj) || (self.active_repeat() == Repeat::One) || self.starting || self.seeking.is_some() || self.seeks.pending() || self.resume_seek.is_some() {
            return None;
        }
        if self.player.as_ref().is_none_or(Player::is_paused) {
            return None;
        }
        let current = self.current_track()?;
        let next = self.next_index().filter(|&next| Some(next) != self.current)?;
        let next_track = self.queue.get(next)?;
        let plan = self.cross_plan_between(current, next_track)?;
        let position = self.position.as_secs_f32();
        let adaptive = self.dj && !self.muted && !(self.wave_queue && is_mix(&self.wave_base));
        if adaptive && plan.fade_in.1 > plan.fade_in.0 {
            if let Some(elapsed) = self.seeks.elapsed() {
                return dj::after_seek(current,plan,position,elapsed).map(|p| (next,p));
            }
        }
        if !crossfade::due(plan, position) {
            return None;
        }
        Some((next, plan))
    }

    fn tick_interval(&self) -> Duration {
        if (self.crossfade || self.dj) && !self.studio.pure
            && self.active
            && !(self.active_repeat() == Repeat::One)
            && !self.starting
            && self.seeking.is_none()
            && self.resume_seek.is_none()
            && self.player.as_ref().is_some_and(|p| !p.is_paused())
        {
            if let Some(plan) = self.current_track()
                .zip(self.next_index().filter(|&n| Some(n) != self.current).and_then(|i| self.queue.get(i)))
                .and_then(|(c, n)| self.cross_plan_between(c, n))
            {
                if self.position.as_secs_f32() >= plan.out.0 - 3.0 {
                    return CROSS_TICK;
                }
            }
        }
        frame_budget::playback_tick(frame_budget::playback_visible())
    }

    /// Как только трек заиграл, начинает качать следующий: переключение на него и переход
    /// тогда без ожидания. Ошибка не важна: при запуске файл просто запросится обычным путём.
    fn preload_next(&mut self) {
        if self.after_track.as_ref().is_some_and(|a| a.phase != WaveBoundary::Ready) { return; }
        let Some(player) = self.player.clone() else { return };
        if !self.active || self.starting || (self.active_repeat() == Repeat::One) {
            return;
        }
        // Начало следующего трека читаем из предзагрузки. К концу текущего
        // обращаемся независимым декодером, когда все байты уже на диске.
        let scan = self.dj && !self.studio.pure && !(self.wave_queue && is_mix(&self.wave_base));
        if scan && self.dj_scanned != Some(self.play_id) {
            if let Some(recording) = player.recording().filter(|r| r.complete()) {
                self.dj_scanned = Some(self.play_id);
                if let Some(track) = self.current_track().filter(|t| !t.remember && !t.smart_preview && t.duration.as_secs() >= 30) {
                    let (id, duration) = (track.id.clone(), track.duration);
                    if !dj::has_tail(&id) || !dj::has_head(&id) {
                        std::thread::spawn(move || {
                            if let Ok(mut source) = recording.open() {
                                if !dj::has_head(&id) { dj::analyze(&id, &mut *source, duration, false); }
                                if recording.current() && !dj::has_tail(&id) { dj::analyze(&id, &mut *source, duration, true); }
                            }
                        });
                    }
                }
            }
        }
        if let Some(index)=self.next_index() {self.preload_source(player,index,scan);}
    }

    /// Считаем ключи очереди только в тех пачках, где действительно выбираем вставку.
    fn wave_history_for_pick(&self, fresh: &[Track]) -> taste::WaveHistory {
        let mut known = taste::WaveHistory::new(&self.wave_base);
        for track in self.queue.iter().chain(fresh) {
            known.include(track);
        }
        known
    }

    /// Свой загруженный (UGC) трек для новой пачки волны: учитывает текущее настроение/бас волны и вкус.
    fn own_wave_pick(&mut self, fresh: &[Track]) -> Option<Track> {
        if !self.own_in_wave || std::mem::take(&mut self.own_wave_last) || random_seed() % 100 >= OWN_WAVE_CHANCE {
            return None;
        }
        let ctx = self.wave_context();
        if ctx.blocked_wave || self.own_wave.is_empty() {
            return None;
        }
        let known = self.wave_history_for_pick(fresh);
        let pool: Vec<_> = self.own_wave.iter().filter(|track| {
            !self.own_wave_used.contains(&track.id) && !self.disliked.contains(&track.id) && !known.contains(track)
        }).collect();
        if pool.is_empty() {
            return None;
        }
        if let Some(token) = self.token() {
            let need_profile: Vec<String> = pool.iter()
                .filter(|track| audio_profile::get(&track.id).is_none())
                .map(|track| track.id.clone())
                .collect();
            if self.traffic.cap().is_none() {audio_profile::ensure_analyzed(need_profile, token);}
        }
        let recent_ids = self.recent_wave_artists();
        let recent_names = self.recent_wave_artist_names();
        let liked = self.liked_wave_artists();
        let history_ids = self.known_history_ids();
        let candidates: Vec<(&Track, f64)> = pool.into_iter()
            .filter_map(|track| {
                let artists: Vec<String> = track.artist_list.iter().map(|(_, id)| id.clone()).filter(|id| !id.is_empty()).collect();
                let artist_names: Vec<String> = track.artist_list.iter().map(|(name, _)| name.clone()).filter(|n| !n.is_empty()).collect();
                let meta = taste::CandidateMeta {
                    genres: &track.genres,
                    language: track.language.as_deref(),
                    year: track.year,
                    similar_artists: &track.similar_artists,
                };
                let score = taste::score_wave_candidate(
                    &track.id,
                    &artists,
                    &artist_names,
                    self.liked_set.contains(&track.id),
                    history_ids.contains(&track.id),
                    true,
                    audio_profile::get(&track.id),
                    &meta,
                    &ctx,
                    &recent_ids,
                    &recent_names,
                    &liked,
                )?;
                (score >= taste::WAVE_PASS).then_some((track, score))
            })
            .collect();
        let scores: Vec<f64> = candidates.iter().map(|(_, score)| *score).collect();
        let at = taste::pick_weighted(&scores, (random_seed() % 1_000_000) as f64 / 1_000_000.0)?;
        let track = candidates[at].0.clone();
        self.own_wave_used.insert(track.id.clone());
        self.own_wave_last = true;
        Some(Track { batch: None, ..track })
    }

    /// Свои загруженные треки из «Мне нравится» для волны: у них номер не из одних цифр.
    fn own_wave_load(&mut self) -> Task<Message> {
        if !self.own_in_wave || self.own_wave_at.is_some_and(|at| at.elapsed() < OWN_WAVE_TTL) {
            return Task::none();
        }
        let Some(token) = self.token() else { return Task::none() };
        let ids: Vec<String> = self.liked_ids.iter().filter(|id| !id.bytes().all(|b| b.is_ascii_digit())).cloned().collect();
        self.own_wave_at = Some(Instant::now());
        if ids.is_empty() {
            self.own_wave.clear();
            return Task::none();
        }
        Task::perform(background(move || api::tracks_by_ids(&ids, &token)), Message::OwnWave)
    }

    /// Перед концом очереди просит у волны следующую пачку.
    fn wave_refill(&mut self) -> Task<Message> {
        let own = self.own_wave_load();
        let restored = self.restored_load();
        Task::batch([own, restored, self.wave_refill_batch()])
    }

    /// Исполнители последних треков волны (ID и нормализованные имена).
    fn recent_wave_artists(&self) -> HashSet<String> {
        let end = self.queue.len();
        self.queue[end.saturating_sub(RECENT_WAVE)..].iter().flat_map(|track| track.artist_list.iter().map(|(_, id)| id.clone())).filter(|id| !id.is_empty()).collect()
    }

    fn recent_wave_artist_names(&self) -> HashSet<String> {
        let end = self.queue.len();
        self.queue[end.saturating_sub(RECENT_WAVE)..]
            .iter()
            .flat_map(|track| track.artist_list.iter().map(|(name, _)| name.trim().to_lowercase().replace('ё', "е")))
            .filter(|name| !name.is_empty())
            .collect()
    }

    fn liked_wave_artists(&self) -> Vec<String> {
        let mut out = taste::liked_artists();
        for card in &self.top_artists {
            if !card.id.is_empty() && !out.contains(&card.id) {
                out.push(card.id.clone());
            }
        }
        out
    }

    fn wave_context(&self) -> taste::WaveContext {
        let end = self.queue.len();
        let recent = &self.queue[end.saturating_sub(8)..];
        let asked = self.wave_asked(&self.wave_base, self.local_moods);
        let mut ctx = taste::WaveContext::from_wave(&asked, recent);
        ctx.repelled_artists = self.wave_repelled_artists.borrow().clone();
        ctx.repelled_genres = self.wave_repelled_genres.borrow().clone();
        ctx
    }

    fn known_history_ids(&self) -> HashSet<String> {
        self.history_tracks
            .iter()
            .map(|t| t.id.clone())
            .chain(uncensor::local_history().into_iter().map(|(id, _)| id))
            .collect()
    }

    /// Удалённые треки с версией без цензуры: какие из треков списка FckCensor Яндекс закрыл.
    /// Раз в сутки, в фоне; похожие исполнители для оценки подгружаются заодно.
    fn restored_load(&mut self) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        if self.restored_in_wave && uncensor::enabled() {
            let seeds: Vec<String> = taste::liked_artists().into_iter().chain(self.recent_wave_artists()).collect();
            taste::load_similar(seeds, token.clone());
        }
        if self.restored_at.is_some_and(|at| at.elapsed() < RESTORED_TTL) {
            return Task::none();
        }
        // Удалённые с версией без цензуры и свои подмены файлом — их Яндекс тоже может не знать.
        let listed = uncensor::with_files();
        let own = uncensor::own_audio_ids();
        let mut ids = listed.clone();
        for id in own.clone() {
            if !ids.contains(&id) {
                ids.push(id);
            }
        }
        if ids.is_empty() {
            return Task::none();
        }
        self.restored_at = Some(Instant::now());
        Task::perform(
            background(move || {
                // Какие из 1500 треков списка удалены, помнится на диске сутки: после перезапуска
                // хватает одного запроса за ними самими, и поиск находит их сразу.
                let gone = match restored_cached(&listed) {
                    Some(mut gone) => {
                        let own: Vec<String> = own.into_iter().filter(|id| !gone.contains(id)).collect();
                        for chunk in own.chunks(RESTORED_CHUNK) {
                            gone.extend(api::unavailable_ids(chunk, &token)?);
                        }
                        gone
                    }
                    None => {
                        let mut gone = Vec::new();
                        for chunk in ids.chunks(RESTORED_CHUNK) {
                            gone.extend(api::unavailable_ids(chunk, &token)?);
                        }
                        restored_store(&listed, &gone);
                        gone
                    }
                };
                let mut tracks = Vec::new();
                for chunk in gone.chunks(RESTORED_CHUNK) {
                    tracks.extend(api::tracks_by_ids(chunk, &token)?);
                }
                // These IDs came from the unmodified unavailable list, even
                // when the second request returned only catalog metadata.
                for track in &mut tracks { track.original_unavailable = true; }
                Ok(tracks)
            }),
            Message::RestoredWave,
        )
    }

    /// Удалённый трек или трек из Tune Catalog для новой пачки волны: не чаще одного на 10–15 треков,
    /// по вкусу, настроению волны и без повторов неделю.
    fn restored_pick(&mut self, fresh: &[Track]) -> Option<Track> {
        if !self.restored_in_wave || (!uncensor::enabled() && !uncensor::catalog_enabled()) {
            return None;
        }
        self.restored_gap = self.restored_gap.saturating_sub(fresh.len());
        if self.restored_gap > 0 {
            return None;
        }
        let ctx = self.wave_context();
        if ctx.blocked_wave {
            return None;
        }
        let mut pool: Vec<Track> = Vec::new();
        let mut seen = HashSet::new();
        let known = self.wave_history_for_pick(fresh);
        let eligible = |track: &Track| {
            !self.disliked.contains(&track.id) && !known.contains(track) && uncensor::file(&track.id).is_some()
        };
        if uncensor::enabled() {
            for track in &self.restored_wave {
                if seen.insert(track.id.clone()) && eligible(track) {
                    pool.push(track.clone());
                }
            }
        }
        if uncensor::catalog_enabled() {
            for id in uncensor::catalog_wave_track_ids() {
                if seen.insert(id.clone()) {
                    if let Some(track) = api::catalog_track(&id).filter(eligible) {
                        pool.push(track);
                    }
                }
            }
        }
        if pool.is_empty() {
            return None;
        }
        if let Some(token) = self.token() {
            let need_profile: Vec<String> = pool
                .iter()
                .filter(|track| audio_profile::get(&track.id).is_none())
                .map(|track| track.id.clone())
                .collect();
            if self.traffic.cap().is_none() {audio_profile::ensure_analyzed(need_profile, token);}
        }
        let recent_ids = self.recent_wave_artists();
        let recent_names = self.recent_wave_artist_names();
        let liked = self.liked_wave_artists();
        let history_ids = self.known_history_ids();
        let candidates: Vec<(Track, f64)> = pool
            .into_iter()
            .filter_map(|track| {
                let artists: Vec<String> = track.artist_list.iter().map(|(_, id)| id.clone()).filter(|id| !id.is_empty()).collect();
                let artist_names: Vec<String> = track.artist_list.iter().map(|(name, _)| name.clone()).filter(|n| !n.is_empty()).collect();
                let meta = taste::CandidateMeta {
                    genres: &track.genres,
                    language: track.language.as_deref(),
                    year: track.year,
                    similar_artists: &track.similar_artists,
                };
                let score = taste::score_wave_candidate(
                    &track.id,
                    &artists,
                    &artist_names,
                    self.liked_set.contains(&track.id),
                    history_ids.contains(&track.id),
                    false,
                    audio_profile::get(&track.id),
                    &meta,
                    &ctx,
                    &recent_ids,
                    &recent_names,
                    &liked,
                )?;
                (score >= taste::WAVE_PASS).then_some((track, score))
            })
            .collect();
        let scores: Vec<f64> = candidates.iter().map(|(_, score)| *score).collect();
        let at = taste::pick_weighted(&scores, (random_seed() % 1_000_000) as f64 / 1_000_000.0)?;
        let track = candidates[at].0.clone();
        self.restored_gap = restored_gap();
        Some(Track { batch: None, ..track })
    }

    fn wave_refill_batch(&mut self) -> Task<Message> {
        let (Some(session), Some(token), Some(index)) = (self.wave.clone(), self.token(), self.current) else { return Task::none() };
        if self.wave_fetching || self.queue.len() - index > WAVE_MARGIN + 1 {
            return Task::none();
        }
        self.wave_fetching = true;
        let start = self.queue.len().saturating_sub(WAVE_HISTORY);
        let shown: Vec<String> = self.queue[start..].iter().filter(|t| !personal_song::is_local(&t.id)).map(Track::full_id).collect();
        let requested = session.clone();
        let seeds = self.wave_base.clone();
        Task::perform(background(move || {
            let tracks = api::wave_more(&session, &shown, &token)?;
            taste::filter_wave_page(&seeds, tracks, |skipped| {
                let mut queue = shown;
                queue.extend(skipped);
                api::wave_more(&session, &queue, &token)
            })
        }), move |result| Message::WaveMore(requested.clone(), result))
    }

    fn merge_playlist_likes(&mut self) {
        let mut seen = HashSet::new();
        self.liked_lists = self.playlist_likes.iter().chain(&self.playlist_links)
            .filter(|&p| self.uid.as_deref() != Some(p.owner.as_str()) && seen.insert((&p.owner, &p.kind)))
            .cloned().collect();
    }

    fn liked_pages_load(&self) -> Task<Message> {
        let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
        let (list_uid, list_token) = (uid.clone(), token.clone());
        let account = uid.clone();
        let lists = Task::perform(background(move || api::liked_playlists(&list_uid, &list_token)),
            move |result| Message::LikedLists(account.clone(), result));
        let (presave_uid, presave_token) = (uid.clone(), token.clone());
        let presaves = Task::perform(background(move || api::presaves(&presave_uid, &presave_token)), Message::Presaves);
        let top_token = token.clone();
        let top = Task::perform(background(move || api::top_artists(&top_token)), Message::TopArtists);
        Task::batch([lists, presaves, top, Task::perform(background(move || api::liked_pages(&uid, &token)), Message::LikedPages)])
    }

    /// Включает новый список вместо очереди.
    fn play_search_song(&mut self, song: Track) -> Task<Message> {
        if !Self::is_track_playable(&song) { return self.notify(UNAVAILABLE.to_string()); }
        let id = song.id.clone();
        let can_recommend = AfterTrack::search_seed(&song).is_some();
        self.queue_from = QueueFrom::Search;
        let start = self.play_list(vec![song], "Поиск".into(), 0);
        // Reserve the first network round trip for audio. The generation-checked
        // Started message will launch recommendations, even for an offline copy.
        if can_recommend && self.starting && self.current_track().is_some_and(|t| t.id == id) {
            self.after_track = Some(AfterTrack { id, phase: WaveBoundary::Listening, search: true });
        }
        start
    }

    fn start_search_wave(&mut self) -> Task<Message> {
        if self.wave_loading || !self.active {return Task::none();}
        let Some(song)=self.current_track() else { return Task::none() };
        let Some(after)=self.after_track.as_ref().filter(|a| a.search && a.id==song.id && a.phase!=WaveBoundary::Ready)
            else { return Task::none() };
        let phase=after.phase;
        if self.offline {
            // Offline playback must not wait for a wave response that cannot arrive.
            self.after_track=None;
            self.retry=Some(Message::SearchWaveRetry(self.play_id));
            return Task::none();
        }
        let Some(seed)=AfterTrack::search_seed(song) else {return Task::none()};
        let title=wave_label(&seed,&song.title);
        self.after_track=None;
        let load=self.wave_load(vec![seed],Some(title),true);
        if let Some(after)=&mut self.after_track {after.search=true;after.phase=phase;}
        load
    }

    fn play_list(&mut self, tracks: Vec<Track>, title: String, index: usize) -> Task<Message> {
        // В закрытом альбоме не играет ни один трек: очередь и играющий трек остаются как были.
        // Иначе очередь уже сменилась бы, номер играющего трека смотрел бы мимо неё — и
        // трекбар пропадал, хотя прежний трек играл дальше.
        let playable = |track: &Track| Self::is_track_playable(track);
        let any = if self.shuffle { tracks.iter().any(playable) } else { tracks.iter().skip(index).any(playable) };
        if !any {
            return self.notify(UNAVAILABLE.to_string());
        }
        self.leave_personal_wave();
        self.cancel_after_track();
        self.queue = tracks;
        self.failures = 0;
        self.wave = None;
        self.wave_pending = None;
        self.wave_queue = false;
        self.wave_request = None;
        self.wave_wanted = self.wave_wanted.wrapping_add(1);
        self.wave_loading = false;
        self.wave_fetching = false;
        self.queue_title = Some(title);
        self.queue_order = Default::default();
        if self.shuffle && index < self.queue.len() {
            self.queue_order.shuffle(&mut self.queue, index, random_seed());
            return self.play(0);
        }
        self.play(index)
    }

    fn home_load(&mut self, page: Section, tab: usize) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        self.home_page = page;
        self.home_tab = tab;
        self.landing_tabs[landing_index(page)] = tab;
        self.home_loading = true;
        self.shelf_pages.retain(|key, _| !key.starts_with(HOME_SHELF));
        self.home_block_tabs.clear();
        self.home.blocks.clear();
        self.error = None;
        let skeleton = self.skeleton_of(page);
        // Вкладки остаются, только пока переключают вкладку той же страницы: у другой они свои.
        if skeleton != self.home_skeleton {
            self.home.tabs.clear();
        }
        self.home_skeleton = skeleton.clone();
        let wanted = skeleton.clone();
        Task::perform(background(move || api::landing(&skeleton, tab, &token)), move |r| Message::HomeLoaded(wanted.clone(), tab, r))
    }

    fn skeleton_of(&self, page: Section) -> String {
        match (page, &self.landing) {
            (Section::Landing, Some((skeleton, _))) => skeleton.clone(),
            _ => landing_skeleton(page).to_string(),
        }
    }

    /// Открывает страницу из блоков поверх текущей, с возвратом назад.
    fn landing_open(&mut self, page: String, title: String) -> Task<Message> {
        self.player_full = false;
        self.remember();
        self.landing = Some((page, title));
        self.section = Section::Landing;
        self.error = None;
        self.retry = None;
        self.landing_tabs[landing_index(Section::Landing)] = 0;
        self.home_load(Section::Landing, 0)
    }

    /// Открывает готовые карточки отдельной страницей, как «Показать все».
    fn block_open(&mut self, title: String, items: Vec<HomeItem>) {
        self.player_full = false;
        self.remember();
        self.linked_track = None;
        self.block = Some(HomeBlock { title, items, ..HomeBlock::default() });
        self.section = Section::Block;
        self.error = None;
        self.retry = None;
    }

    /// Открывает раздел без записи в историю: загрузка, фокус и прочее, что ему нужно.
    fn section_enter(&mut self, section: Section) -> Task<Message> {
        self.section = section;
        self.error = None;
        self.retry = None;
        if section == Section::Playlists {
            self.playlist = None;
        }
        match section {
            Section::Home | Section::Books | Section::Kids if self.home_page != section || (self.home.blocks.is_empty() && !self.home_loading) => {
                let tab = self.landing_tabs[landing_index(section)];
                self.home_load(section, tab)
            }
            Section::Dislikes => {
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                self.history_loading = true;
                Task::perform(background(move || api::disliked_tracks(&uid, HISTORY_LIMIT, &token)), Message::DislikesLoaded)
            }
            Section::History => {
                let Some(token) = self.token() else { return Task::none() };
                self.history_loading = true;
                Task::perform(background(move || api::history(HISTORY_LIMIT, &token)), Message::HistoryLoaded)
            }
            Section::Collection => {
                let likes = if self.liked.is_empty() { self.likes_more() } else { Task::none() };
                let lists = if self.playlists.is_empty() { self.playlists_load() } else { Task::none() };
                Task::batch([likes, lists, self.vibe_rooms_load()])
            }
            Section::Likes => {
                let likes = if self.liked.is_empty() { self.likes_more() } else { Task::none() };
                let ids = self.liked_ids.clone();
                Task::batch([likes, self.chips_load("likes".to_string(), ids)])
            }
            Section::Playlists if self.playlists.is_empty() => self.playlists_load(),
            Section::Search => operation::focus(Id::new(SEARCH_INPUT)),
            Section::Wave => Task::batch([self.wheel_load(), self.words_load(self.current.unwrap_or(0))]),
            Section::Discography => self.discography_load(),
            Section::Clips => {
                let covers = Task::batch([self.clip_covers(&self.clips_liked), self.clip_covers(&self.clips_like)]);
                Task::batch([covers, self.clips_load(), self.clip_feed_load()])
            }
            Section::Concerts if !self.concerts_loading => self.concerts_load(),
            Section::Settings if self.ai_less.is_none() => {
                let Some(token) = self.token() else { return Task::none() };
                Task::perform(background(move || api::ai_reduction(&token)), Message::AiLessLoaded)
            }
            _ => Task::none(),
        }
    }

    /// Переход в другую вкладку боковой панели: эта запоминается как есть, другая
    /// открывается там, где её оставили, а впервые — с начала.
    fn tab_switch(&mut self, root: Section) -> Task<Message> {
        self.player_full = false;
        let mut history = std::mem::take(&mut self.history);
        let forward = std::mem::take(&mut self.forward);
        // Текст и очередь — поверх страницы: вкладка запоминает страницу под ними.
        let here = if is_overlay(self.section) { history.pop().unwrap_or_else(|| self.here()) } else { self.here() };
        self.tabs.insert(self.tab, TabMemory { here, history, forward });
        self.tab = root;
        self.error = None;
        self.retry = None;
        match self.tabs.remove(&root) {
            Some(memory) => {
                self.history = memory.history;
                self.forward = memory.forward;
                self.go(memory.here)
            }
            None => self.section_enter(root),
        }
    }

    fn here(&self) -> Place {
        Place { discography: (self.discography_kind,self.discography_by_year), section: self.section, playlist: self.playlist.clone(), artist: self.artist.clone(), block: self.block.clone(), landing: self.landing.clone(), concert: self.concert.clone() }
    }

    fn remember(&mut self) {
        self.history.push(self.here());
        self.forward.clear();
        self.shelf_pages.retain(|key, _| key.starts_with(HOME_SHELF));
    }

    fn artist_record_covers(&self) -> Task<Message> {
        let Some(artist)=&self.artist else {return Task::none()};
        let mut jobs=Vec::new();
        for kind in ReleaseKind::ALL {
            let cards=artist.records.cards(kind);
            jobs.extend(cards[self.shelf_shown(kind.key(),cards.len())].iter().filter_map(|c|
                Some((format!("{ALBUM_COVER}{}",c.id),c.cover.clone()?))));
        }
        self.fetch_cover_jobs(jobs,"300x300")
    }

    fn refresh_artist_records(&mut self) -> Task<Message> {
        let Some(token)=self.token() else {return Task::none()};
        let Some(artist)=&mut self.artist else {return Task::none()};
        if artist.records.complete || uncensor::is_synthetic_artist_id(&artist.id) {return Task::none();}
        artist.records.failed=false;
        let id=artist.id.clone();
        let wanted=id.clone();
        let owner=self.uid.clone();
        Task::perform(background(move || discography::load(&id,false,true,&token)),
            move |r| Message::ArtistRecords(wanted.clone(),owner.clone(),r))
    }

    fn discography_load(&mut self) -> Task<Message> {
        let (Some(artist), Some(token)) = (self.artist.as_ref(), self.token()) else { return Task::none() };
        let (id,kind,by_year)=(artist.id.clone(),self.discography_kind,self.discography_by_year);
        let also=kind==ReleaseKind::Also;
        self.discography=artist.records.cards(kind).to_vec();
        self.discography_partial=false;
        self.discography_key=None;
        let jobs=self.discography.iter().filter_map(|c|Some((format!("{ALBUM_COVER}{}",c.id),c.cover.clone()?))).collect();
        let covers=self.fetch_cover_jobs(jobs,"300x300");
        if uncensor::is_synthetic_artist_id(&id) || (by_year && artist.records.complete && !also) {return covers;}
        let key = format!("{id}:{kind:?}:{by_year}");
        self.discography_key = Some(key.clone());
        let reload=Task::perform(background(move || discography::load(&id,also,by_year,&token)),
            move |result| Message::DiscographyLoaded(key.clone(),result));
        Task::batch([covers,reload])
    }

    fn go(&mut self, place: Place) -> Task<Message> {
        self.section = place.section;
        (self.discography_kind,self.discography_by_year)=place.discography;
        self.artist = place.artist;
        self.songs.attach_artist(&mut self.artist);
        self.block = place.block;
        self.landing = place.landing;
        if place.concert.is_some() {
            self.concert = place.concert;
        }
        // Страницы из блоков делят одно место: вернувшись на другую, грузим её заново.
        if matches!(place.section, Section::Home | Section::Books | Section::Kids | Section::Landing) && self.home_skeleton != self.skeleton_of(place.section) {
            let tab = self.landing_tabs[landing_index(place.section)];
            return self.home_load(place.section, tab);
        }
        self.shelf_pages.retain(|key, _| key.starts_with(HOME_SHELF));
        self.artist_loading = None;
        if place.section == Section::Playlists {
            if let Some(playlist) = place.playlist {
                return self.load_list(playlist);
            }
            self.playlist = None;
            self.album = None;
            self.playlist_tracks.clear();
        }
        self.prune_covers();
        if place.section == Section::Discography {
            return self.discography_load();
        }
        if place.section == Section::Artist {
            return self.artist_record_covers();
        }
        if place.section == Section::Likes {
            let ids = self.liked_ids.clone();
            return self.chips_load("likes".to_string(), ids);
        }
        Task::none()
    }

    fn open_list(&mut self, playlist: Playlist) -> Task<Message> {
        self.remember();
        self.load_list(playlist)
    }

    fn similar_load(&self, list: &Playlist) -> Task<Message> {
        // У своих плейлистов похожего не бывает.
        let (Some(token), false) = (self.token(), self.is_own(list) || list.kind == FAVORITES_KIND) else { return Task::none() };
        let (list, kind) = (list.clone(), list.kind.clone());
        Task::perform(background(move || api::similar(&list, &token)), move |r| Message::SimilarLoaded(kind.clone(), r))
    }

    fn load_list(&mut self, playlist: Playlist) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        self.linked_track = None;
        self.section = Section::Playlists;
        self.error = None;
        self.playlist = Some(playlist.clone());
        self.playlist_tracks.clear();
        self.album = None;
        self.album_others.clear();
        self.album_genre.clear();
        self.similar.clear();
        let similar = self.similar_load(&playlist);
        let kind = playlist.kind.clone();
        let similar = match playlist.source {
            Source::Album => Task::batch([similar, self.trailer_load(format!("albums/{kind}"))]),
            Source::Playlist => Task::batch([similar, self.trailer_load(format!("users/{}/playlists/{kind}", playlist.owner))]),
            Source::Artist => similar,
        };
        if playlist.source == Source::Album {
            return Task::batch([similar, Task::perform(background(move || api::album(&playlist.kind, &token)), move |r| Message::AlbumLoaded(kind.clone(), r))]);
        }
        self.list_meta = None;
        let cover = playlist.cover.clone().map(|cover| (playlist_cover_key(&playlist), cover));
        let cover = self.fetch_cover_jobs(cover.into_iter().collect(), "300x300");
        let meta = if playlist.source == Source::Playlist {
            let (owner, list_kind, meta_token) = (playlist.owner.clone(), kind.clone(), token.clone());
            let wanted = kind.clone();
            Task::perform(background(move || api::playlist_meta(&owner, &list_kind, &meta_token)), move |r| Message::ListMeta(wanted.clone(), r))
        } else {
            Task::none()
        };
        Task::batch([similar, meta, cover, Task::perform(background(move || api::playlist_tracks(&playlist, &token)), move |r| Message::PlaylistLoaded(kind.clone(), r))])
    }

    /// Что просить у Яндекса: зёрна волны и настройки Моей волны. С настройками Яндекс
    /// отбрасывает зёрна волны на двоих и включает обычную Мою волну, поэтому ей их не добавляем.
    fn wave_asked(&self, seeds: &[String], cycle: mood::Cycle) -> Vec<String> {
        let mut asked = seeds.to_vec();
        if !seeds.iter().any(|seed| seed.starts_with("multivibe:")) {
            if !self.wave_genre.is_empty() && seeds == [api::MY_WAVE] &&
                !seeds.iter().any(|s|s.starts_with("genre:")) { asked.push(self.wave_genre.clone()); }
            let has_activity=seeds.iter().any(|s|s.starts_with("activity:"));
            let mut tuning=self.wave_tuning;
            tuning[2]=self.wave_mix.seed_choice(seeds,cycle);
            asked.extend(settings::wave_seeds(tuning).into_iter().filter(|s|!has_activity || !s.starts_with("activity:")));
        }
        asked
    }

    // A clone, a failed request and a refill do not consume a new session.
    fn commit_mood_session(&mut self) {
        self.local_moods = Default::default();
        if let Some(point)=self.wave_mix.point {
            self.wave_mix.sessions.advance(point);
            self.save_settings();
        }
    }

    /// Applying is an explicit playback request, including an unchanged selection.
    /// Keep the current queue intact until the first playable page is ready.
    fn start_tuned_wave(&mut self) -> Task<Message> {
        self.wave_return = None;
        self.player_full = false;
        self.stop_calibration_preview();
        self.stop_issue_preview();
        if self.wheel_open { self.show_wheel(false); }
        let open = if self.tab != Section::Wave { self.tab_switch(Section::Wave) } else { Task::none() };
        let start = self.handle(Message::WaveStartSeeds(vec![api::MY_WAVE.to_owned()], None));
        Task::batch([open, start, operation::snap_to(Id::new(WAVE_SCROLL), scrollable::RelativeOffset::START)])
    }

    fn cancel_wave_search(&mut self) {
        if self.wave_request.as_ref().is_some_and(|r| r.is_pending(self.wave_wanted)
            || (r.id == self.wave_wanted && r.phase == mood::Phase::Failed)) {
            self.wave_wanted = self.wave_wanted.wrapping_add(1);
            self.wave_request = None;
            self.wave_loading = false;
        }
    }

    /// Downloaded music can play without a Rotor session. Never send feedback
    /// to a made-up session or cache a local page as a resumable Rotor session.
    fn local_wave(&self) -> Option<api::Wave> {
        let mut tracks: Vec<_> = self.download_tracks.iter()
            .filter(|t| !t.remember && !self.disliked.contains(&t.id) && Self::is_track_playable(t))
            .filter(|t| !t.artist_list.iter().any(|(_, id)| self.disliked_artists.iter().any(|a| &a.id == id)))
            .take(128).cloned().collect();
        smart_wave::filter(&mut tracks);
        (!tracks.is_empty()).then_some(api::Wave {
            approximate: true, session: String::new(), seeds: Vec::new(), tracks,
        })
    }

    fn wave_load(&mut self, seeds: Vec<String>, title: Option<String>, autoplay: bool) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        self.album_request = None;
        let after = if autoplay && (self.active || self.starting || self.resume.is_some()) {
            AfterTrack::request(&seeds, self.current_track())
        } else { None };
        if let (Some(old), Some(new)) = (&self.after_track, &after) {
            if old.id == new.id { return self.notify_quick("Моя волна уже выбрана".into()); }
        }
        let notice = if after.is_some() {
            self.notify_quick("Моя волна начнётся после этого трека".into())
        } else { Task::none() };
        self.after_track = after;
        self.wave_loading = true;
        self.error = None;
        self.retry = None;
        if autoplay { self.pin_wanted = self.pin_wanted.wrapping_add(1); }
        self.wave_wanted = self.wave_wanted.wrapping_add(1);
        let request = self.wave_wanted;
        let asked = self.wave_asked(&seeds, self.wave_mix.sessions);
        let personal = seeds == [api::MY_WAVE];
        self.wave_request = (autoplay && personal).then(||
            mood::Request::new(request, &asked, self.wave_mix.point, &self.station_list));
        if self.offline && autoplay && personal {
            if let Some(page) = self.local_wave() {
                let result = Ok((seeds.clone(), page, asked));
                return self.handle(Message::WaveStarted(request, true, seeds, title, result));
            }
        }
        let (base, name) = (seeds.clone(), title.clone());
        let exclude = self.after_track.as_ref().map(|a| a.id.clone());
        let offline = self.offline.then(|| self.download_ids.clone());
        let load = Task::perform(background(move || {
            let (resolved, mut wave) = artist_wave::load(base, name.as_deref(), asked.clone(), &token, |track| {
                Self::is_track_playable(track) && offline.as_ref().is_none_or(|ids| ids.contains(&track.id))
            })?;
            if personal { wave.tracks.retain(Self::is_track_playable); }
            let original = personal.then(|| wave.tracks.clone());
            let filtered = taste::filter_wave_page(&resolved, wave.tracks, |skipped| {
                api::wave_more(&wave.session, &skipped, &token)
            });
            wave.tracks = match (filtered, original) {
                (Ok(mut tracks), Some(original)) => {
                    tracks.retain(Self::is_track_playable);
                    if tracks.is_empty() { original } else { tracks }
                }
                (Err(_), Some(original)) if !original.is_empty() => original,
                (other, _) => other?,
            };
            if let Some(id) = exclude {
                let allowed = |t: &Track| t.id != id && Self::is_track_playable(t) &&
                    offline.as_ref().is_none_or(|ids| ids.contains(&t.id));
                wave.tracks.retain(allowed);
                if wave.tracks.is_empty() && !wave.session.is_empty() {
                    wave.tracks = api::wave_more(&wave.session, std::slice::from_ref(&id), &token)?;
                    wave.tracks.retain(allowed);
                }
            }
            Ok((resolved, wave, asked))
        }), move |r| Message::WaveStarted(request, autoplay, seeds.clone(), title.clone(), r));
        Task::batch([notice, load])
    }

    fn cancel_after_track(&mut self) {
        if let Some(after) = self.after_track.take() {
            if after.phase != WaveBoundary::Ready {
                self.wave_wanted = self.wave_wanted.wrapping_add(1);
                self.wave_loading = false;
            }
        }
    }

    fn cancel_album_request(&mut self) {
        if self.album_request.take().is_some() {
            self.wave_wanted = self.wave_wanted.wrapping_add(1);
            self.wave_loading = false;
        }
    }

    fn album_end(&self, manual: bool) -> Option<album_wave::AlbumEnd> {
        if self.next_index().is_some() { return None; }
        album_wave::AlbumEnd::from_queue(&self.queue_from, self.current_track()?, self.repeat, manual, self.wave_queue, self.offline)
    }

    fn continue_album(&mut self, manual: bool) -> Task<Message> {
        if self.wave_loading { return Task::none(); }
        let Some(album) = self.album_end(manual) else { return Task::none() };
        let Some(token) = self.token() else { return Task::none() };
        self.wave_loading = true;
        self.wave_wanted = self.wave_wanted.wrapping_add(1);
        let request = self.wave_wanted;
        let title = wave_label(&album.seed, &album.title);
        let seeds = vec![album.seed.clone()];
        self.album_request = Some(album.clone());
        Task::perform(background(move || album.start(&token, Self::is_track_playable)), move |result| {
            Message::WaveStarted(request, true, seeds.clone(), Some(title.clone()), result.map(|wave| (seeds.clone(), wave, seeds.clone())))
        })
    }

    /// Показывает уведомление и убирает его через несколько секунд.
    fn notify(&mut self, text: String) -> Task<Message> {
        self.notice_quick = false;
        self.notice_action = None;
        let id = self.notice.as_ref().map_or(1, |(id, _, _)| id + 1);
        self.notice = Some((id, text, false));
        Task::perform(
            background(|| std::thread::sleep(NOTICE_TIME)),
            move |()| Message::NoticeClear(id),
        )
    }

    /// Короткое уведомление о громкости или скорости, как у Tune Client: новое число
    /// встаёт на место прежнего, не мигая.
    fn notify_quick(&mut self, text: String) -> Task<Message> {
        let id = self.notice.as_ref().map_or(1, |(id, _, _)| id + 1);
        self.notice = Some((id, text, false));
        self.notice_quick = true;
        self.notice_action = None;
        Task::perform(background(|| std::thread::sleep(QUICK_NOTICE_TIME)), move |()| Message::NoticeClear(id))
    }

    fn chips_place(&self) -> Option<String> {
        match (self.section, &self.playlist) {
            (Section::Likes, _) => Some("likes".to_string()),
            (Section::Playlists, Some(list)) if list.source == Source::Playlist => Some(format!("{}:{}", list.owner, list.kind)),
            _ => None,
        }
    }

    fn trailer_load(&mut self, path: String) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        self.trailer = None;
        Task::perform(background({
            let path = path.clone();
            move || api::trailer(&path, &token)
        }), move |r| Message::TrailerLoaded(path.clone(), r))
    }

    /// Адрес трейлера открытой страницы.
    fn trailer_place(&self) -> Option<String> {
        match (self.section, &self.playlist, &self.artist) {
            (Section::Artist, _, Some(artist)) => Some(format!("artists/{}", artist.id)),
            (Section::Playlists, Some(list), _) if list.source == Source::Album => Some(format!("albums/{}", list.kind)),
            (Section::Playlists, Some(list), _) if list.source == Source::Playlist => Some(format!("users/{}/playlists/{}", list.owner, list.kind)),
            _ => None,
        }
    }

    /// Фильтры для списка, как в оригинале: по жанрам и настроениям его треков.
    fn chips_load(&mut self, key: String, ids: Vec<String>) -> Task<Message> {
        let ids: Vec<_> = ids.into_iter().filter(|id| !personal_song::is_local(id)).collect();
        let Some(token) = self.token() else { return Task::none() };
        if (key == self.chips_key && !self.chips.is_empty()) || ids.len() < CHIP_TRACKS * 2 {
            return Task::none();
        }
        self.chips_key = key.clone();
        // Уже открывавшаяся страница: фильтры сразу на месте, а свежие тихо заменят их.
        match self.chips_cache.get(&key) {
            Some(cached) => {
                self.chips = cached.clone();
                self.chips_shown = 1.0;
            }
            None => self.chips.clear(),
        }
        Task::perform(background(move || api::track_filters(&ids, &token)), move |r| Message::ChipsLoaded(key.clone(), r))
    }

    fn history_more(&mut self) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        if self.history_paging || self.history_loading || self.history_rest.is_empty() {
            return Task::none();
        }
        self.history_paging = true;
        let rest = self.history_rest.clone();
        Task::perform(background(move || api::history_more(rest, HISTORY_LIMIT, &token)), Message::HistoryMore)
    }

    fn likes_more(&mut self) -> Task<Message> {
        let Some(token) = self.token() else { return Task::none() };
        let from = self.likes_from;
        if self.likes_loading || from >= self.liked_ids.len() || self.uid.is_none() {
            return Task::none();
        }
        self.likes_loading = true;
        let page = self.liked_ids[from..(from + LIKES_PAGE).min(self.liked_ids.len())].to_vec();
        let size = page.len();
        Task::perform(background(move || api::tracks_by_ids(&page, &token)), move |r| Message::LikesPage(size, r))
    }

    fn apply_like(&mut self, track: &Track, liked: bool) {
        self.likes_edits += 1;
        if liked {
            self.liked_set.insert(track.id.clone());
            self.liked_ids.insert(0, track.id.clone());
            // Пока список не загружали, трек придёт вместе с первой страницей.
            if !self.liked.is_empty() {
                self.liked.insert(0, track.clone());
                self.likes_from += 1;
            }
        } else {
            self.liked_set.remove(&track.id);
            self.liked_ids.retain(|id| *id != track.id);
            if self.liked.iter().any(|t| t.id == track.id) {
                self.likes_from = self.likes_from.saturating_sub(1);
            }
            self.liked.retain(|t| t.id != track.id);
        }
    }

    /// Возвращает странице фильтр, выбранный на ней до ухода, если её фильтры уже готовы.
    fn chip_restored(&mut self) -> Option<Task<Message>> {
        let (key, id) = self.chip_restore.as_ref()?;
        if self.chips_place().as_ref() != Some(key) {
            self.chip_restore = None;
            return None;
        }
        if !self.chips.iter().any(|chip| chip.0 == *id) {
            return None;
        }
        let id = id.clone();
        self.chip_restore = None;
        Some(self.update(Message::Chip(Some(id))))
    }

    fn filtering(&self) -> bool {
        !self.filter.trim().is_empty() || self.chip.is_some()
    }

    fn filter_reset(&mut self) {
        self.chip = None;
        // Фильтры той же страницы остаются: их просят, пока она открывается.
        if self.chips_place().as_deref() != Some(self.chips_key.as_str()) {
            self.chips.clear();
            self.chips_key.clear();
        }
        self.filter.clear();
        self.filter_tracks.clear();
        self.filter_loading = false;
        self.filter_id += 1;
    }

    /// Где искать: в лайках или в открытом плейлисте.
    fn filter_place(&self) -> Option<(String, String)> {
        match self.section {
            Section::Likes => Some((self.uid.clone()?, FAVORITES_KIND.to_string())),
            Section::Playlists => self.playlist.as_ref().filter(|p| p.source == Source::Playlist).map(|p| (p.owner.clone(), p.kind.clone())),
            _ => None,
        }
    }

    fn list(&self, section: Section) -> &[Track] {
        match section {
            Section::Likes | Section::Playlists if self.filtering() => &self.filter_tracks,
            Section::Wave => &self.queue,
            Section::Likes | Section::Collection => &self.liked,
            Section::Playlists => &self.playlist_tracks,
            Section::Artist => self.artist.as_ref().map_or(&[], |a| a.popular.as_slice()),
            Section::Block => self.block.as_ref().map_or(&[], |b| b.tracks.as_slice()),
            Section::Albums | Section::Artists | Section::Home | Section::Books | Section::Kids | Section::Landing | Section::Discography | Section::Tag => &[],
            // На странице очереди список — то, что будет после играющего трека.
            Section::History => &self.history_tracks,
            Section::Dislikes => &self.disliked_list,
            Section::Downloads => &self.download_tracks,
            Section::Queue => self.current.and_then(|i| self.queue.get(i + 1..)).unwrap_or(&[]),
            Section::Lyrics | Section::Settings | Section::Customize | Section::Clips | Section::Concerts => &[],
            Section::Concert => self.concert.as_ref().map_or(&[], |page| page.tracks.as_slice()),
            Section::Search => &self.results,
        }
    }

    /// Общая проверка и для прокрутки, и для ответа с очередной страницей.
    /// Второй случай нужен при перетаскивании ползунка далеко за загруженные лайки.
    fn load_more_visible(&mut self, shown_end: usize) -> Task<Message> {
        match self.section {
            Section::Likes if !self.filtering() && near_page_end(shown_end, self.liked.len())
                && !matches!(self.retry, Some(Message::LikesMore)) => self.likes_more(),
            Section::History if !self.filtering() && near_page_end(shown_end, self.history_tracks.len()) => self.history_more(),
            _ => Task::none(),
        }
    }

    fn scroll_update(&mut self, offset: f32) -> Task<Message> {
        if !offset.is_finite() || self.list_offset == offset { return Task::none() }
        let previous = self.visible();
        // Запоминаем точную позицию даже внутри строки для возврата по кнопке «Назад».
        self.list_offset = offset;
        let shown = self.visible();
        if previous == shown { return Task::none() }
        let more = self.load_more_visible(shown.end);
        let entered = entered_rows(previous, shown);
        if entered.is_empty() || !caption::visible() { return more }
        Task::batch([more, self.list_covers(entered)])
    }

    fn player_hint<'a>(&self, content: impl Into<Element<'a, Message>>, label: &str, slots: &[&str]) -> Element<'a, Message> {
        let keys=slots.iter().map(|s|self.keys.label(s)).collect::<Vec<_>>().join(" / ");
        let title=if keys.is_empty() { label.to_owned() } else { format!("{label} · {keys}") };
        let tip=container(text(title).size(13).color(ui::c().text))
            .padding([6,10]).style(ui::tip);
        tooltip(content,tip,tooltip::Position::Top).gap(6).delay(Duration::from_millis(180)).into()
    }

    fn update(&mut self, message: Message) -> Task<Message> {
        match message {
            Message::WaveScrolled(view) => return self.wave_view_changed(view),
            Message::EditKey(slot) => {
                self.keys.editing = if self.keys.editing==Some(slot) {None} else {Some(slot)};
                return Task::none();
            }
            Message::ResetKeys => {
                return match self.keys.save(None) {
                    Ok(())=> self.notify("Стандартные клавиши восстановлены".into()),
                    Err(e)=> self.notify(e),
                };
            }
            Message::KeyChord(ref chord,repeat) => {
                if let Some(slot)=self.keys.editing {
                    if self.section==Section::Settings && self.settings_tab==SettingsTab::Hotkeys {
                        if repeat {return Task::none();}
                        return match self.keys.save(Some((slot,chord.clone()))) {
                            Ok(())=>self.notify("Сочетание сохранено".into()),
                            Err(e)=>self.notify(e),
                        };
                    }
                    self.keys.editing=None;
                }
                if let Some(action)=self.keys.resolve(chord,repeat) {return self.update(action);}
                return Task::none();
            }
            Message::MenuClose if self.keys.editing.take().is_some()=>return Task::none(),
            Message::WindowFocus(false) | Message::SettingsTabSet(_) | Message::FocusMove(_) | Message::Enter => self.keys.editing=None,
            _ if self.section!=Section::Settings => self.keys.editing=None,
            _=>{}
        }
        // Прокрутка не меняет воспроизведение. Ожидающее восстановление позиции
        // оставляем общему пути, где после загрузки страницы выполняется scroll_to.
        if self.scroll_wait.is_none() {
            if let Message::Scrolled(offset) = message {
                return self.scroll_update(offset);
            }
            // По ответу с миниатюрой достаточно обновить кэш и запустить её проявление.
            // Большая обложка меняет также цвет подсветки клавиатуры.
            if matches!(&message, Message::CoverFailed(..))
                || matches!(&message, Message::Cover(id, ..) if !id.starts_with(WAVE_BIG)) {
                let task = self.handle(message);
                if self.covers.len() > COVERS_LIMIT { self.prune_covers() }
                return task;
            }
        }
        // Локальные часы подсветки не запускают сетевые задачи обычного Tick.
        if matches!(message, Message::LyricsPulse) {
            self.lyrics_follow();
            return Task::none();
        }
        if matches!(message, Message::Account(_)) {
            self.splash_close();
        }
        // Запрос запоминается, когда по нему что-то открыли или нажали Enter, а не на каждой букве.
        let chosen = matches!(message, Message::Search | Message::Play(Section::Search, _) | Message::ArtistOpen(_) | Message::AlbumOpen(..) | Message::ListOpen(_));
        if chosen && self.section == Section::Search && self.searched && api::parse_link(&self.query).is_none()
            && !sharing::looks_like_asis_link(&self.query) {
            let list = session::remember_search(&self.searches, &self.query);
            if list != self.searches {
                self.searches = list.clone();
                session::save_searches(list);
            }
        }
        if let Message::Quit = message {
            // Удаление, которое ещё можно было отменить, при выходе всё же выполняется.
            if let (Some((_, pending)), Some(uid), Some(token)) = (self.pending.take(), self.uid.clone(), self.token()) {
                let _ = match pending {
                    Pending::Playlist(list, _) => api::delete_playlist(&uid, &list.kind, &token),
                    Pending::Track(list, track, _) => api::remove_from_playlist(&uid, &list.kind, &track, &token),
                };
            }
            self.session_store(true);
            if let Some(mut kb) = self.keyboard.take() {
                kb.shutdown();
            }
            keylight::restore_from_backup();
            tray::sync(false, ui::is_light());
            tray::remove();
            return iced::exit();
        }
        if let Message::Frame(now) = message {
            if self.page_veil.max(self.area_veil) > 0.0 && std::env::var_os("TUNE_FRAMES").is_some() {
                eprintln!("кадр {:.1} мс, переход {:.2}, вкладка {:.2}", self.last_frame.map_or(0.0, |last| now.duration_since(last).as_secs_f32() * 1000.0), self.page_veil, self.area_veil);
            }
            let elapsed = self.last_frame.map_or(0.0, |last| now.duration_since(last).as_secs_f32()).min(FRAME_LIMIT);
            self.page_veil = (self.page_veil - elapsed / PAGE_FADE).max(0.0);
            self.area_veil = (self.area_veil - elapsed / AREA_FADE).max(0.0);
            self.track_veil = (self.track_veil - elapsed / TRACK_FADE).max(0.0);
            let bar_top = self.bar_top_target();
            self.bar_top = if bar_top > self.bar_top { (self.bar_top + elapsed / BAR_TOP_FADE).min(bar_top) } else { (self.bar_top - elapsed / BAR_TOP_FADE).max(bar_top) };
            self.cover_fades.retain(|_, level| {
                *level += elapsed / COVER_FADE;
                *level < 1.0
            });
            self.menu_fade.step(elapsed);
            self.pin_fade.step(elapsed);
            self.wave_drawer.step(elapsed);
            self.eq_fade.step(elapsed);
            self.chips_shown = (self.chips_shown + elapsed / APPEAR).min(1.0);
            if let Some(level) = self.lyrics_closing {
                let level = level + elapsed / LYRICS_CLOSE;
                if level >= 1.0 {
                    self.lyrics_closing = None;
                    if is_overlay(self.section) {
                        return self.update(Message::Back);
                    }
                } else {
                    self.lyrics_closing = Some(level);
                }
            }
            self.page_menu_fade.step(elapsed);
            self.dialog_fade.step(elapsed);
            self.full_fade.step(elapsed);
            self.lyric_motion.advance(elapsed);
            if self.cover_theme {
                let to=self.palette_target();
                let from=self.palette_tint;
                if from!=to {
                    // Settings recompose several independent panels. Commit the
                    // same final swatch in one frame, keep the player transition.
                    let step=if self.lite || matches!(self.section,Section::Settings|Section::Customize) {1.}else{1.-(-elapsed*15.).exp()};
                    let mix=|a:f32,b:f32| if (a-b).abs()<0.004 || step==1. {b}else{a+(b-a)*step};
                    let rgb=if from.a==0. {to}else{from};
                    self.palette_tint=iced::Color::from_rgba(mix(rgb.r,to.r),mix(rgb.g,to.g),
                        mix(rgb.b,to.b),mix(from.a,to.a));
                    ui::tint((self.palette_tint.a>0.).then_some(self.palette_tint));
                }
            }
            self.vibe_step(elapsed);
            self.wheel_arrow = if self.wheel_ready() { (self.wheel_arrow + elapsed / APPEAR).min(1.0) } else { 0.0 };
            let word = self.word_now();
            if word != self.word_for {
                self.word_for = word;
                self.word_level = 0.0;
            } else if self.word_for.is_some() {
                self.word_level = (self.word_level + elapsed / APPEAR).min(1.0);
            }
            let grow = self.word_grow_target();
            if self.word_grow != grow {
                let step = elapsed / WORD_GROW_TIME;
                self.word_grow = if grow > self.word_grow { (self.word_grow + step).min(1.0) } else { (self.word_grow - step).max(0.0) };
            }
            if self.word_shut && self.word_grow == 0.0 {
                self.word_shut = false;
                self.word_open = None;
            }
            let reveal = if self.wheel_open { 1.0 } else { 0.0 };
            if self.wheel_reveal != reveal && !matches!(self.preview, Some(Preview::WaveWheelHalf)) {
                let step = elapsed / wheel::REVEAL;
                self.wheel_reveal = if reveal > self.wheel_reveal { (self.wheel_reveal + step).min(1.0) } else { (self.wheel_reveal - step).max(0.0) };
            }
            if self.wheel_turn != self.wheel_target {
                self.wheel_turn += (self.wheel_target - self.wheel_turn) * (1.0 - (-elapsed * wheel::SPEED).exp());
                if (self.wheel_target - self.wheel_turn).abs() < 0.001 {
                    self.wheel_turn = self.wheel_target;
                }
            }
            // Палитра меняется на середине появления плеера, когда он уже закрывает почти всё.
            ui::set_full_dark(self.full_fade.item.is_some() && self.full_fade.shown() >= 0.5);
            if self.full_fade.item.is_some() {
                let target = self.full_target();
                let part = 1.0 - (-elapsed * FULL_TINT_SPEED).exp();
                let mix = |from: f32, to: f32| from + (to - from) * part;
                self.full_tint = if same_color(self.full_tint, target) { target } else { iced::Color::from_rgb(mix(self.full_tint.r, target.r), mix(self.full_tint.g, target.g), mix(self.full_tint.b, target.b)) };
            }
            self.notice_fade.step(elapsed);
            let queue = self.queue_scroll_step(elapsed);
            let edge = self.drag_scroll(elapsed);
            let clip = self.clip_step();
            if let Some((shown, closing)) = self.splash {
                match closing {
                    Some(at) if at.elapsed() >= SPLASH_FADE => self.splash = None,
                    Some(_) => {}
                    None if shown.elapsed() >= SPLASH_MAX => self.splash_close(),
                    None => {}
                }
            }
            self.last_frame = Some(now).filter(|_| self.animating());
            return Task::batch([queue, edge, clip]);
        }
        let place = self.list_place();
        let offset = self.list_offset;
        let back = matches!(message, Message::Back);
        let travel = match &message {
            Message::Back | Message::Forward => true,
            // Текст и очередь закрываются вложенным «назад»: это тоже возврат.
            _ if is_overlay(self.section) => true,
            // Вернулись в другую вкладку — страница встаёт, как её оставили.
            Message::TabOpen(section) | Message::Open(section) => is_tab(*section) && *section != self.tab && self.tabs.contains_key(section),
            _ => false,
        };
        let chip_left = (self.chips_place(), self.chip.clone());
        let rank = self.section as u8;
        let tab = (self.search_tab, self.home_tab);
        let ready = self.page_ready();
        let loading = self.area_loading();
        let old_target = self.settings_target();
        if matches!(message, Message::Toggle | Message::Next | Message::Previous | Message::Seek(_) | Message::SeekDone) {
            self.stop_calibration_preview();
            self.stop_issue_preview();
        }
        let task = self.handle(message);
        if !matches!(self.section, Section::Playlists | Section::Block) {
            self.linked_track = None;
        }
        self.sync_cover_palette();
        if self.wave_drawer.item.is_some() && (self.section != Section::Wave || self.player_full || self.wheel_open) {
            self.wave_drawer.sync(None);
            self.wave_drawer.step(1.0);
        }
        self.check_calibration();
        self.check_issue_preview();
        // Другая страница открывается там, где её оставили; новая — с начала.
        if place.0 != self.section && self.section != Section::Customize {
            self.settings_find = Default::default();
        }
        let task = match (old_target, self.settings_target()) {
            (Some((before, parent)), Some((after, target))) if before == after && parent != target =>
                Task::batch([task, Self::reveal_setting(after)]),
            _ => task,
        };
        let mut snap = if place == self.list_place() {
            Task::none()
        } else {
            self.wave_viewport = None;
            if remembers_scroll(place.0) {
                self.scroll_places.insert(place.clone(), offset);
            }
            // Открыли исполнителя, альбом или другую страницу из плеера на всё окно — он уезжает.
            self.player_full = false;
            let here = self.list_place();
            let section_root = matches!(here.0, Section::Home | Section::Books | Section::Kids | Section::Likes | Section::Collection | Section::Albums | Section::Artists | Section::History | Section::Dislikes | Section::Downloads | Section::Search | Section::Settings)
                || (here.0 == Section::Playlists && here.1.is_none());
            let restore = self.scroll_places.get(&here).copied().filter(|_| remembers_scroll(here.0) && (section_root || travel));
            self.scroll_wait = restore.filter(|_| !self.page_ready());
            self.list_offset = restore.unwrap_or(0.0);
            self.queue_scroll = None;
            match chip_left {
                (Some(key), Some(id)) => {
                    self.chip_places.insert(key, id);
                }
                (Some(key), None) => {
                    self.chip_places.remove(&key);
                }
                _ => {}
            }
            self.filter_reset();
            self.chip_restore = self.chips_place().filter(|_| travel).and_then(|key| Some((key.clone(), self.chip_places.get(&key)?.clone())));
            self.page_veil = 1.0;
            self.lyrics_line = None;
            let down = back || (self.section as u8) < rank;
            self.page_shift = (0.0, if down { -PAGE_SHIFT } else { PAGE_SHIFT });
            self.lyrics_closing = None;
            // Текст песни и очередь, как текст у Tune Client, всплывают снизу.
            if is_overlay(self.section) {
                self.page_shift = (0.0, LYRICS_RISE);
            }
            let scroll = match restore {
                Some(y) => operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y }),
                None => operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START),
            };
            match self.chip_restored() {
                Some(chip) => Task::batch([scroll, chip]),
                None => scroll,
            }
        };
        // Страница дождалась данных: прокрутка встаёт на прежнее место.
        if place == self.list_place() && self.page_ready() {
            if let Some(y) = self.scroll_wait.take() {
                self.list_offset = y;
                snap = operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y });
            }
        }
        if place == self.list_place() {
            let tabbed = matches!(self.section, Section::Search | Section::Home | Section::Books | Section::Kids | Section::Landing);
            if !self.skin.has_backdrop() {
                if tabbed && (self.search_tab, self.home_tab) != tab {
                    // Другая вкладка проявляется на месте, без сдвига: шапка и кнопки не трогаются.
                    self.area_veil = 1.0;
                } else if tabbed {
                    // Результаты пришли: они проявляются, если переход вкладки уже закончился.
                    if loading && !self.area_loading() && self.area_veil == 0.0 {
                        self.area_veil = 0.85;
                    }
                } else if !ready && self.page_ready() && self.page_veil == 0.0 {
                    // Страница дождалась данных: они проявляются, а не выскакивают. Если переход
                    // ещё идёт, второй не начинается, иначе страница дёрнется дважды.
                    self.page_veil = 0.85;
                    self.page_shift = (0.0, PAGE_SHIFT / 2.0);
                }
            }
        }
        self.sync_overlays();
        let lyrics = self.lyrics_sync();
        self.lyrics_follow();
        let more = if matches!(self.section, Section::Likes | Section::History) {
            self.load_more_visible(self.visible().end)
        } else { Task::none() };
        if self.covers.len() > COVERS_LIMIT {
            self.prune_covers();
        }
        let covers = if caption::visible() { self.visible_covers() } else { Task::none() };
        let track = self.current_track().cloned();
        let playing = self.active && !self.player.as_ref().is_none_or(Player::is_paused);
        let position = self.player.as_ref().filter(|_| self.active).map_or(Duration::ZERO, Player::position);
        if let Some(media) = &mut self.media {
            media.sync(track.as_ref(), playing, position);
        }
        tray::sync(self.is_playing(), ui::is_light());
        self.discord_sync(track.as_ref(), playing, position);
        self.keyboard_sync(track.as_ref(), playing, position);
        self.sync_player_analysis();
        if self.ynison.is_some() {
            let _ = self.ynison_push();
        }
        Task::batch([task, snap, more, covers, lyrics, self.speech_task()])
    }

    /// Открытые меню и окна: каждое появляется само и дорисовывает исчезновение после закрытия.
    fn sync_overlays(&mut self) {
        self.menu_fade.sync(self.menu.as_ref().map(|(track, x, y)| (track.clone(), *x, *y, self.menu_artists, self.menu_lists)));
        self.eq_fade.sync(self.eq_menu);
        self.pin_fade.sync(self.pin_menu);
        self.dialog_fade.sync(self.dialog.clone());
        self.full_fade.sync(self.player_full.then_some(()));
        if self.player_full {
            self.lyric_motion.target(self.full_lyrics, self.lite || !motion_allowed());
        }
        let notice = self.notice.as_ref().map(|(_, text, undo)| (text.clone(), *undo));
        if self.notice_quick && self.notice_fade.live && self.notice_fade.item.is_some() {
            self.notice_fade.item.clone_from(&notice);
        }
        self.notice_fade.sync(notice);
        self.page_menu_fade.sync(self.page_menu);
        let track = self.current_track().map(|track| track.id.clone());
        if track != self.shown_track {
            if self.player_full && self.shown_track.is_some() {
                self.track_veil = 1.0;
            }
            self.shown_track = track;
        }
    }

    /// Есть ли что показать на странице, или она ещё ждёт данных.
    /// Грузится содержимое под вкладками поиска или главной.
    fn area_loading(&self) -> bool {
        match self.section {
            Section::Search => self.searching && (self.results.is_empty() || !matches!(self.search_tab,SearchTab::All | SearchTab::Tracks)),
            Section::Home | Section::Books | Section::Kids | Section::Landing => self.home_loading,
            _ => false,
        }
    }

    /// Пелена над областью под вкладками.
    fn area<'a>(&self, content: impl Into<Element<'a, Message>>) -> Element<'a, Message> {
        if self.skin.has_backdrop() || self.area_veil <= 0.0 {
            return content.into();
        }
        let rest = 1.0 - anim::ease_out(1.0 - self.area_veil);
        reveal(content).veil(ui::c().content.scale_alpha(rest)).into()
    }

    fn page_ready(&self) -> bool {
        match self.section {
            Section::Likes | Section::Playlists if self.filtering() => true,
            Section::Home | Section::Books | Section::Kids | Section::Landing => self.home_page == self.section && !self.home.blocks.is_empty(),
            Section::Wave => self.current_track().is_some(),
            Section::Collection | Section::Settings | Section::Customize => true,
            Section::Lyrics => self.lyrics.as_ref().is_some_and(|(id, _)| self.current_track().is_some_and(|track| track.id == *id)),
            Section::Albums => !self.liked_albums.is_empty(),
            Section::Artists => !self.liked_artists.is_empty(),
            Section::Artist => self.artist.is_some(),
            Section::Discography => self.discography_key.is_none(),
            Section::Tag => !self.tag_loading,
            Section::Block => true,
            Section::Concerts => !self.concerts_loading,
            Section::Concert => self.concert.is_some(),
            Section::Playlists if self.playlist.is_none() => !self.playlists.is_empty(),
            section => !self.list(section).is_empty(),
        }
    }

    fn list_place(&self) -> (Section, Option<String>, Option<String>) {
        (self.section, self.playlist.as_ref().map(|p| p.kind.clone()), self.artist_loading.clone().or(self.artist.as_ref().map(|a| a.id.clone())))
    }

    fn playlists_load(&mut self) -> Task<Message> {
        let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
        if self.playlists_loading {
            return Task::none();
        }
        self.playlists_loading = true;
        let account = uid.clone();
        Task::perform(background(move || api::collection_playlists(&uid, &token)),
            move |result| Message::PlaylistsLoaded(account.clone(), result))
    }

    fn refresh_catalog_library(&mut self, reload_playlists: bool) -> Task<Message> {
        self.remote_sync_gen = uncensor::remote_sync_generation();
        let mut tasks = Vec::new();

        // Обновляем локальные синтетические лайки, сохраняя хронологические позиции уже известных ID.
        let local_likes = uncensor::local_liked_tracks();
        let local_set: HashSet<String> = local_likes.iter().cloned().collect();
        let mut seen = HashSet::new();
        let mut merged_likes = Vec::with_capacity(local_likes.len() + self.liked_ids.len());
        let mut added_synthetic = false;
        for id in &local_likes {
            if !self.liked_set.contains(id) && seen.insert(id.clone()) {
                merged_likes.push(id.clone());
                added_synthetic = true;
            }
        }
        for id in &self.liked_ids {
            if (!uncensor::is_synthetic_track_id(id) || local_set.contains(id)) && seen.insert(id.clone()) {
                merged_likes.push(id.clone());
            }
        }
        if merged_likes != self.liked_ids {
            self.liked_ids = merged_likes;
            self.liked_set = self.liked_ids.iter().cloned().collect();
            self.likes_edits += 1;
            if added_synthetic && !self.offline {
                if let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) {
                    let (edits, revision) = (self.likes_edits, self.likes_revision);
                    tasks.push(Task::perform(
                        background(move || api::liked_ids(&uid, &token).map(|ids| Some((ids, revision)))),
                        move |r| Message::LikesSynced(edits, r),
                    ));
                }
            }
            if !self.liked.is_empty() || self.section == Section::Likes {
                self.liked.clear();
                self.likes_from = 0;
                tasks.push(self.likes_more());
            }
        }

        // Обновляем дизлайки синтетических треков.
        self.disliked.retain(|id| !uncensor::is_synthetic_track_id(id));
        self.disliked.extend(uncensor::local_disliked_tracks());
        if let Some(profile) = &self.profile {
            offline::save_account(profile, &self.liked_ids, &self.disliked.iter().cloned().collect::<Vec<_>>());
        }
        for track in &mut self.queue {
            if uncensor::file(&track.id).is_some() {
                track.original_unavailable |= track.unavailable;
                track.unavailable = false;
            }
        }
        for track in &mut self.liked {
            if uncensor::file(&track.id).is_some() {
                track.original_unavailable |= track.unavailable;
                track.unavailable = false;
            }
        }
        if self.section == Section::History {
            if let Some(token) = self.token() {
                tasks.push(Task::perform(background(move || api::history(HISTORY_LIMIT, &token)), Message::HistoryLoaded));
            }
        }
        if self.section == Section::Dislikes {
            if let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) {
                tasks.push(Task::perform(background(move || api::disliked_tracks(&uid, HISTORY_LIMIT, &token)), Message::DislikesLoaded));
            }
        }

        tasks.push(self.liked_pages_load());
        if let Some(token) = self.token() {
            tasks.push(Task::perform(background(move || api::pins(&token)), Message::PinsLoaded));
        }
        if reload_playlists {
            tasks.push(self.playlists_load());
        }
        if self.section == Section::Playlists {
            if let Some(list) = self.playlist.clone().filter(|p| p.source == Source::Playlist) {
                tasks.push(self.load_list(list));
            }
        }
        Task::batch(tasks)
    }

    fn handle(&mut self, message: Message) -> Task<Message> {
        if let Some(page)=self.legal {
            if matches!(message, Message::MenuClose | Message::Back) {
                self.legal=(page>0).then_some(0);
                return Task::none()
            }
        }
        let message=if self.portrait.is_some(){match message {
            Message::MenuClose=>Message::PortraitClose,
            Message::SeekBy(d)=>Message::PortraitMove(if d>0. {1}else{-1}),
            rest=>rest
        }}else{message};
        if !self.dj || self.studio.pure || self.muted {
            self.dj_learning.confirm(false);
        }
        if self.dialog==Some(Dialog::Library) {
            match &message {
                Message::MenuClose | Message::Back => return self.close_library(),
                Message::DialogConfirm => return Task::none(),
                _=>{}
            }
        }
        if matches!(&message, Message::MenuClose) && self.dialog == Some(Dialog::Songs) {
            return self.close_song_form();
        }
        let save_flac=matches!(&message,Message::SaveFlac(_));
        if matches!(&message, Message::QueuePlay(_) | Message::QueueRemove(_) | Message::ShuffleToggle)
            || (matches!(&message, Message::PlayNext(_) | Message::PlayLast(_))
                && !self.after_track.as_ref().is_some_and(|a| a.search)) {
            self.cancel_after_track();
        }
        if matches!(&message, Message::Toggle | Message::Seek(_) | Message::SeekDone | Message::Previous
            | Message::Play(..) | Message::Next | Message::QueuePlay(_) | Message::PinPlay(_) | Message::PlayNext(_) |
            Message::PlayLast(_) | Message::QueueRemove(_)) {
            self.cancel_wave_search();
        }
        if matches!(&message, Message::Toggle | Message::Seek(_) | Message::SeekDone | Message::Previous |
            Message::RepeatNext | Message::ShuffleToggle | Message::QueueRemove(_) | Message::PlayNext(_) | Message::PlayLast(_)) {
            self.cancel_album_request();
        }
        // Пока открыт клип, клавиши плеера управляют им, а переход по ссылке закрывает его.
        if let Some(watch) = &self.clip {
            let menus = self.menu.is_some() || self.dialog.is_some();
            let routed = match &message {
                Message::Toggle => Some(Message::ClipToggle),
                Message::SeekBy(step) => Some(Message::ClipSeekBy(*step)),
                Message::Next => Some(Message::ClipStep(true)),
                Message::Previous => Some(Message::ClipStep(false)),
                Message::FullToggle => Some(Message::ClipFull),
                Message::MenuClose if !menus && watch.menu.is_some() => Some(Message::ClipMenu(None)),
                Message::MenuClose if !menus && watch.full => Some(Message::ClipFull),
                Message::MenuClose if !menus => Some(Message::ClipClose),
                _ => None,
            };
            if let Some(routed) = routed {
                return self.clip_handle(routed);
            }
            if matches!(message, Message::ArtistOpen(_) | Message::Open(_) | Message::ListOpen(_) | Message::AlbumOpen(..)) {
                let close = self.clip_close();
                return Task::batch([close, self.handle(message)]);
            }
        }
        match message {
            Message::Song(action) => return self.song_action(*action),
            Message::Library(action) => return self.library_action(*action),
            Message::Bridge(action) => return self.bridge_action(action),
            Message::Bluetooth(action) => {
                smart_wave::change(action);
            }
            Message::SmartWave(reset) => {
                smart_wave::toggle(reset);
                if reset {return self.notify("Обучение волны сброшено".into())}
                return self.notify("Настройка применится к следующим подборкам Моей волны".into());
            }
            Message::Studio(action) => return self.studio_action(action),
            Message::YnisonTick => return self.ynison_tick(),
            message @ (Message::YnisonResume(..) | Message::YnisonQueue(..)) => return self.ynison_handle(message),
            message @ (Message::ClipsLoaded(_)
                | Message::ClipOpen(..)
                | Message::ClipLink(..)
                | Message::ClipStream(..)
                | Message::ClipCredits(..)
                | Message::ClipToggle
                | Message::ClipSeek(_)
                | Message::ClipSeekDone
                | Message::ClipSeekBy(_)
                | Message::ClipMove
                | Message::ClipStep(_)
                | Message::ClipPick(_)
                | Message::ClipClose
                | Message::ClipFull
                | Message::ClipMenu(_)
                | Message::ClipSpeed(_)
                | Message::ClipQuality(_)
                | Message::ClipLike(_)
                | Message::ClipLiked(..)
                | Message::ClipShare(_)
                | Message::ClipShelfPage(..)
                | Message::ClipFeed(_)
                | Message::ClipFeedStart
                | Message::ClipFeedLoaded(..)
            ) => return self.clip_handle(message),
            Message::ConcertsLoaded(..) | Message::ConcertCities(_) | Message::ConcertCityPick(_) | Message::ConcertOpen(_) | Message::ConcertLoaded(..) => return self.concert_handle(message),
            Message::RedAlert(result) => match result {
                Ok(alert) => self.red_alert = alert,
                Err(error) => api::log(&format!("сообщения Плюса: {error}")),
            },
            Message::Legal(page) => {
                self.legal=page;
                if page.is_some() {
                    return operation::scroll_to(Id::new(legal::SCROLLER),scrollable::AbsoluteOffset{x:0.,y:0.});
                }
            }
            #[cfg(target_os="linux")]
            Message::RestoreLogin => {
                if !matches!(self.screen,Screen::Login(false)) || self.session_health.reading { return Task::none(); }
                self.session_health.reading = true;
                self.error = None;
                let generation = self.session_health.generation;
                return Task::perform(background(|| {
                    // Desktop services can be a little later than the UI on autostart.
                    let start = Instant::now();
                    let token = api::load_token().or_else(|| {
                        if start.elapsed() >= Duration::from_secs(1) { return None; }
                        std::thread::sleep(Duration::from_millis(900));
                        api::load_token()
                    });
                    RestoredLogin(token)
                }), move |result| Message::LoginRead(generation,result));
            }
            #[cfg(target_os="linux")]
            Message::LoginRead(gen, result) => {
                if gen != self.session_health.generation || !self.session_health.reading { return Task::none(); }
                self.session_health.reading = false;
                if let Some(token) = result.0 {
                    self.screen = Screen::Main(token.clone());
                    self.splash = Some((Instant::now(), None));
                    return load_account(token);
                }
                self.error = Some("Вход сохранён, но прочитать его не удалось. Разблокируйте связку ключей и повторите попытку.".into());
            }
            #[cfg(target_os="linux")]
            Message::LoginChecked(gen, invalid) => {
                if gen != self.session_health.generation || !self.session_health.checking { return Task::none(); }
                self.session_health.checking = false;
                self.session_health.checked = Some(Instant::now());
                if invalid {
                    self.reset();
                    self.error = Some("Яндекс отклонил сохранённый вход. Войдите ещё раз.".into());
                    return Task::done(Message::LoginOpen);
                }
            }
            #[cfg(target_os="linux")]
            Message::KeepLogin(gen) => {
                let state = &mut self.session_health;
                if state.generation != gen || !state.temporary || state.saving { return Task::none(); }
                state.saving = true;
                return Task::perform(background(api::persist_session),move |ok| Message::LoginSaved(gen,ok));
            }
            #[cfg(target_os="linux")]
            Message::LoginSaved(gen, ok) => {
                if gen != self.session_health.generation { return Task::none(); }
                self.session_health.saving = false;
                self.session_health.temporary = !ok;
                self.error = if ok { None } else { Some("Не удалось сохранить вход. Проверьте Secret Service и secret-tool.".into()) };
            }
            Message::LoginOpen => {
                #[cfg(target_os="linux")]
                if self.session_health.reading || !matches!(self.screen, Screen::Login(false)) { return Task::none(); }
                if matches!(self.screen, Screen::Login(true)) {
                    return Task::none();
                }
                self.screen = Screen::Login(true);
                return Task::perform(background(login_window), Message::LoginFinished);
            }
            Message::LoginFinished(ok) => {
                #[cfg(windows)]
                let _ = ok;
                #[cfg(target_os="linux")]
                if !ok {
                    self.screen = Screen::Login(false);
                    return Task::none();
                }
                if let Some(token) = api::load_token() {
                    self.error = None;
                    self.screen = Screen::Main(token.clone());
                    #[cfg(target_os="linux")]
                    if api::session_only() {
                        self.session_health.temporary = true;
                        let generation = self.session_health.generation;
                        let retry = Task::perform(background(|| std::thread::sleep(Duration::from_secs(6))),
                            move |()| Message::KeepLogin(generation));
                        return Task::batch([load_account(token), retry]);
                    }
                    return load_account(token);
                }
                self.screen = Screen::Login(false);
            }
            Message::Logout => {
                self.pending_link = None;
                self.reset();
                return Task::done(Message::LoginOpen);
            }
            Message::Account(Ok((profile, ids, disliked))) => {
                self.account_tries = 0;
                self.remote_sync_gen = uncensor::remote_sync_generation();
                if let Some(token) = self.token().filter(|_| !self.offline) {
                    api::set_sync_session(&profile.uid, &token);
                }
                offline::save_account(&profile, &ids, &disliked);
                if let Some(token) = self.token().filter(|_| !self.offline) {
                    offline::flush_plays(token);
                }
                self.disliked = disliked.into_iter().collect();
                if self.uid.as_ref() != Some(&profile.uid) {
                    if matches!(self.dialog,Some(Dialog::TrackReport(_))) {self.dialog=None;}
                    self.report_drafts=Default::default();
                    self.bridge.reset();
                    if self.uid.is_some() { self.studio_lock(); }
                    self.restore_studio(&profile.uid);
                    self.reset_downloads();
                    self.batch.retry=download_queue::restore(&profile.uid,&self.download_ids);
                }
                self.uid = Some(profile.uid.clone());
                smart_wave::bind(self.uid.as_deref());
                if self.uncensor && !self.offline {editions::refresh();}
                self.bind_calibration(Some(&profile.uid));
                let songs = self.load_songs(profile.uid.clone());
                ui::HAS_PLUS.store(profile.plus, Ordering::Relaxed);
                self.profile = Some(profile);
                self.liked_set = ids.iter().cloned().collect();
                self.liked_ids = ids;
                let pins = self.token().map_or(Task::none(), |token| Task::perform(background(move || api::pins(&token)), Message::PinsLoaded));
                let avatar = self.profile.as_ref().and_then(|p| p.avatar.clone()).map_or(Task::none(), |uri| self.fetch_cover_jobs(vec![(AVATAR_COVER.to_string(), uri)], "islands-200"));
                // Новому аккаунту оригинал сразу предлагает выбрать любимых исполнителей.
                let wizard = match (self.token(), self.offline, &self.preview) {
                    (Some(token), false, None) if self.pending_link.is_none() =>
                        Task::perform(background(move || api::wizard_passed(&token).map(|passed| !passed)), Message::WizardNeeded),
                    (_, _, Some(Preview::Wizard)) => Task::done(Message::WizardNeeded(Ok(true))),
                    _ => Task::none(),
                };
                // Экран волны открыт с запуска, без перехода на него: колесо просим сразу.
                let words = self.words_load(self.current.unwrap_or(0));
                let pins = Task::batch([pins, avatar, self.liked_pages_load(), wizard, self.wheel_load(), words, self.vibe_rooms_load()]);
                self.ynison_start();
                let alert = match self.token() {
                    Some(token) if !self.offline => Task::perform(background(move || api::red_alert(&token)), Message::RedAlert),
                    _ => Task::none(),
                };
                let restored = if self.offline { Task::none() } else { self.restored_load() };
                let dl_sync = if self.offline { Task::none() } else { self.sync_catalog_and_downloads() };
                let pins = Task::batch([pins, alert, restored, dl_sync]);
                let page = match self.preview.clone() {
                    Some(Preview::Wave | Preview::WaveSeek | Preview::WaveWords | Preview::WaveWheel | Preview::WaveWheelHalf) => self.wave_load(vec![api::MY_WAVE.to_string()], None, false),
                    Some(Preview::Lyrics | Preview::LyricsFull | Preview::LyricsOf(..)) => self.wave_load(vec!["artist:3121".to_string()], None, false),
                    Some(Preview::WaveTune) => {
                        self.preview = None;
                        self.section = Section::Wave;
                        let wave = self.wave_load(vec![api::MY_WAVE.to_string()], None, false);
                        Task::batch([wave, self.update(Message::DialogOpen(Dialog::WaveTune))])
                    }
                    Some(Preview::WaveSeeded) => self.wave_load(vec!["artist:3121".to_string()], Some(wave_label("artist:3121", "Metallica")), false),
                    Some(Preview::Likes | Preview::LikesEnd | Preview::LikesAt(_) | Preview::Menu | Preview::Panels | Preview::TrackInfo | Preview::Spoof | Preview::QueueJump) => self.update(Message::Open(Section::Likes)),
                    Some(Preview::Collection) => self.update(Message::Open(Section::Collection)),
                    Some(Preview::Splash) => Task::none(),
                    Some(Preview::Customize) => self.update(Message::Open(Section::Customize)),
                    Some(Preview::UcPick(ids)) => {
                        let open = self.update(Message::Open(Section::Likes));
                        let ids = if ids.is_empty() { self.liked_ids.clone() } else { ids };
                        Task::batch([open, self.update(Message::UcPickOpen(ids))])
                    }
                    Some(Preview::SpoofOf(kind, id)) => self.update(Message::SpoofOpen(Box::new(SpoofForm::new(kind, &id, "", &[], "")))),
                    // Превращается в обычный запуск ещё в `new`.
                    Some(Preview::CollectionEarly) => Task::none(),
                    Some(Preview::Clips) => self.update(Message::Open(Section::Clips)),
                    Some(Preview::Concerts(city)) => {
                        let open = self.update(Message::Open(Section::Concerts));
                        // Окно города открывается, когда придёт список городов.
                        let dialog = if city { Task::perform(background(|| std::thread::sleep(Duration::from_secs(3))), |()| Message::DialogOpen(Dialog::ConcertCity)) } else { Task::none() };
                        Task::batch([open, dialog])
                    }
                    Some(Preview::Concert(id)) => self.update(Message::ConcertOpen(id)),
                    Some(Preview::Clip(id)) => match self.token() {
                        Some(token) => Task::perform(background(move || api::clips_by_id(&[id], &token)), |result| Message::ClipLink(result, 0)),
                        None => Task::none(),
                    },
                    Some(Preview::VibePromo) => {
                        let open = self.update(Message::Open(Section::Collection));
                        Task::batch([open, self.update(Message::DialogOpen(Dialog::Vibe(VibeDialog::Promo)))])
                    }
                    Some(Preview::CollectionArtists) => self.update(Message::Open(Section::Artists)),
                    Some(Preview::LikesChip) => self.update(Message::Open(Section::Likes)),
                    Some(Preview::Playlists | Preview::Playlist | Preview::PlaylistHome | Preview::PageMenu) => self.update(Message::Open(Section::Playlists)),
                    Some(Preview::Dislikes) => {
                        self.preview = None;
                        self.update(Message::Open(Section::Dislikes))
                    }
                    Some(Preview::History) => {
                        self.preview = None;
                        self.update(Message::Open(Section::History))
                    }
                    Some(Preview::HistoryAt(_)) => self.update(Message::Open(Section::History)),
                    Some(Preview::Dialog) => {
                        self.preview = None;
                        let page = self.update(Message::Open(Section::Playlists));
                        Task::batch([page, self.update(Message::DialogOpen(Dialog::Create))])
                    }
                    Some(Preview::Wizard) => {
                        self.preview = None;
                        Task::none()
                    }
                    Some(Preview::Home) => {
                        self.preview = None;
                        self.update(Message::Open(Section::Home))
                    }
                    Some(Preview::FilterFocus) => {
                        self.preview = None;
                        let open = self.update(Message::Open(Section::Likes));
                        Task::batch([open, Task::perform(background(|| std::thread::sleep(Duration::from_millis(2500))), |()| Message::PreviewFilter(0))])
                    }
                    Some(Preview::ScrollReturn) => {
                        self.preview = None;
                        let open = self.update(Message::Open(Section::Likes));
                        Task::batch([open, Task::perform(background(|| std::thread::sleep(Duration::from_millis(2500))), |()| Message::PreviewScroll(0))])
                    }
                    Some(Preview::SearchFocus) => {
                        self.preview = None;
                        let open = self.update(Message::Open(Section::Search));
                        Task::batch([open, Task::perform(background(|| std::thread::sleep(Duration::from_millis(800))), |()| Message::PreviewType(0))])
                    }
                    Some(Preview::SearchTabs(_)) => {
                        self.section = Section::Search;
                        self.query = "Queen".to_string();
                        self.update(Message::Search)
                    }
                    Some(Preview::Speed) => {
                        self.section = Section::Search;
                        self.search_tab = SearchTab::Podcasts;
                        self.speed = 1.5;
                        self.query = "гарри поттер".to_string();
                        self.update(Message::Search)
                    }
                    Some(Preview::SearchIn(tab, query)) => {
                        self.preview = None;
                        self.section = Section::Search;
                        self.search_tab = tab;
                        self.query = query.to_string();
                        self.update(Message::Search)
                    }
                    Some(Preview::SearchHistory) => {
                        self.preview = None;
                        self.searches = ["Queen", "Земфира", "Linkin Park Numb", "лоу-фай"].map(String::from).to_vec();
                        self.update(Message::Open(Section::Search))
                    }
                    Some(Preview::Tag(tag)) => {
                        self.preview = None;
                        let title = tag.clone();
                        self.update(Message::HomeOpen(HomeItem::Mix { tag, title, cover: None }))
                    }
                    Some(Preview::HomeTrends) => {
                        self.preview = None;
                        self.section = Section::Home;
                        self.update(Message::HomeTab(1))
                    }
                    Some(Preview::SimilarOf(list)) => {
                        self.preview = None;
                        self.preview_end = true;
                        self.open_list(list)
                    }
                    Some(Preview::Album(id)) => {
                        self.preview = None;
                        self.open_list(Playlist::album(&id, ""))
                    }
                    Some(Preview::Artist(id)) => {
                        self.preview = None;
                        self.update(Message::ArtistOpen(id))
                    }
                    Some(Preview::Landing(page)) => {
                        self.preview = None;
                        self.landing_open(page.clone(), page)
                    }
                    // Подсказка снимается, когда исполнитель загрузится.
                    Some(Preview::ArtistAbout(id) | Preview::Discography(id) | Preview::ArtistMenu(id) | Preview::ArtistFamiliar(id)) => self.update(Message::ArtistOpen(id)),
                    Some(Preview::DislikedArtists) => {
                        self.preview = None;
                        self.dislikes_artists = true;
                        self.update(Message::Open(Section::Dislikes))
                    }
                    Some(Preview::Filter(query)) => {
                        self.preview = None;
                        let page = self.update(Message::Open(Section::Likes));
                        // Отдельным сообщением: смена страницы очищает поиск уже после этого обработчика.
                        Task::batch([page, Task::done(Message::Filter(query))])
                    }
                    Some(Preview::News) => {
                        self.preview = None;
                        self.update(Message::DialogOpen(Dialog::News(update::news_since("0.0.0"))))
                    }
                    Some(Preview::Settings(tab)) => {
                        self.preview = None;
                        self.settings_tab = SettingsTab::ALL[tab.min(SettingsTab::ALL.len() - 1)];
                        self.update(Message::Open(Section::Settings))
                    }
                    Some(Preview::WaveRestored) => {
                        self.preview = None;
                        self.section = Section::Wave;
                        session::load().map_or(Task::none(), |saved| self.restore(saved))
                    }
                    Some(Preview::Books) => {
                        self.preview = None;
                        self.section = Section::Books;
                        self.home_load(Section::Books, 1)
                    }
                    Some(Preview::Downloads) => {
                        self.preview = None;
                        self.update(Message::Open(Section::Downloads))
                    }
                    Some(Preview::Kids) => {
                        self.preview = None;
                        self.section = Section::Kids;
                        self.home_load(Section::Kids, 0)
                    }
                    Some(Preview::EqBar) => {
                        self.preview = None;
                        let (width, height) = *WINDOW.lock().unwrap();
                        self.eq_menu = Some(eq_place((width - 200.0, height - 60.0)));
                        session::load().map_or(Task::none(), |saved| self.restore(saved))
                    }
                    Some(Preview::Full) => {
                        self.preview = None;
                        self.player_full = true;
                        session::load().map_or(Task::none(), |saved| self.restore(saved))
                    }
                    Some(Preview::Restored) => {
                        self.preview = None;
                        self.section = Section::Queue;
                        session::load().map_or(Task::none(), |saved| self.restore(saved))
                    }
                    Some(Preview::Account) => {
                        self.preview = None;
                        self.update(Message::DialogOpen(Dialog::Account))
                    }
                    Some(Preview::LogoutAsk) => {
                        self.preview = None;
                        self.update(Message::DialogOpen(Dialog::Logout))
                    }
                    Some(Preview::PinMenu | Preview::PinPlay(_)) => Task::none(),
                    Some(Preview::Search(query)) => {
                        self.preview = None;
                        self.section = Section::Search;
                        self.query = query;
                        self.update(Message::Search)
                    }
                    // Главная сразу показывает трек и управление, как в оригинале.
                    None if self.queue.is_empty() && !self.wave_loading => match session::load().filter(|_| self.keep_track) {
                        Some(saved) => self.restore(saved),
                        None => {
                            let wanted = self.wave_wanted;
                            self.token().map_or(Task::none(), |token| Task::perform(
                                background(move || api::wave_last(&token)), move |result| Message::WaveLast(wanted, result)))
                        }
                    },
                    None => Task::none(),
                };
                // Страницу открыли раньше, чем пришёл аккаунт: без него она осталась пустой.
                let reload = if self.preview.is_none() && account_page(self.section) && !(self.section == Section::Playlists && self.playlist.is_some()) { self.update(Message::Open(self.section)) } else { Task::none() };
                let link = match (self.token(), self.pending_link.take()) {
                    (Some(token), Some(link)) => self.link_open(link, token),
                    _ => Task::none(),
                };
                return Task::batch([pins, page, reload, link, songs]);
            }
            Message::PinsLoaded(Ok(pins)) => {
                if self.pin_saving > 0 {
                    return Task::none();
                }
                self.pins = self.pins_shown(pins);
                let jobs = self.pins.iter().filter_map(|p| Some((format!("{PIN_COVER_PREFIX}{}", p.key()), p.cover.clone()?))).collect();
                let covers = self.fetch_cover_jobs(jobs, "100x100");
                match self.preview.clone() {
                    Some(Preview::PinMenu) => {
                        self.preview = None;
                        self.pin_menu = Some((0, 200.0, 300.0));
                    }
                    Some(Preview::PinPlay(index)) => {
                        self.preview = None;
                        self.muted = true;
                        self.apply_volume();
                        return Task::batch([covers, self.handle(Message::PinPlay(index))]);
                    }
                    _ => {}
                }
                return covers;
            }
            // Закрепления не должны мешать музыке.
            Message::PinsLoaded(Err(_)) => {}
            // Закреп включает то, что на нём: волну, плейлист, альбом или исполнителя.
            Message::PinPlay(index) => {
                self.pin_menu = None;
                let Some(pin) = self.pins.get(index).cloned() else { return Task::none() };
                if self.pin_active(&pin) && self.current.is_some() {
                    return self.handle(Message::Toggle);
                }
                self.pin_wanted += 1;
                match pin.target {
                    PinTarget::Wave(seeds) => {
                        let title = (seeds != [api::MY_WAVE]).then_some(pin.title);
                        return self.handle(Message::WaveStartSeeds(seeds, title));
                    }
                    PinTarget::List(list) => {
                        let Some(token) = self.token() else { return Task::none() };
                        let (id, title, wanted) = (self.pin_wanted, pin.title, list.clone());
                        return Task::perform(background(move || api::playlist_tracks(&wanted, &token)), move |r| Message::PinTracks(id, list.clone(), title.clone(), r));
                    }
                }
            }
            Message::PinTracks(id, list, title, result) => {
                if id != self.pin_wanted {
                    return Task::none();
                }
                return match result {
                    Ok(tracks) if tracks.is_empty() => self.notify("Здесь пока нет треков".to_string()),
                    Ok(tracks) => {
                        self.queue_from = self.queue_from_list(list);
                        self.play_list(tracks, title, 0)
                    }
                    Err(e) => self.fail(e),
                };
            }
            // Переход со строки или из меню не затрагивает воспроизведение.
            Message::PinPage(index) => {
                self.pin_menu = None;
                let Some(pin) = self.pins.get(index).cloned() else { return Task::none() };
                match pin.target {
                    PinTarget::List(list) if list.source == Source::Artist => return self.handle(Message::ArtistOpen(list.kind)),
                    PinTarget::List(list) if self.is_favorites(&list) => return self.handle(Message::Open(Section::Likes)),
                    PinTarget::List(list) => return self.open_list(list),
                    PinTarget::Wave(seeds) if seeds == [api::MY_WAVE] || (self.wave_queue && seeds == self.wave_base) =>
                        return self.handle(Message::Open(Section::Wave)),
                    PinTarget::Wave(seeds) => {
                        // У тематических волн нет страницы. Показываем обычную карточку
                        // подборки, а запуск оставляем отдельным действием.
                        self.block_open(pin.subtitle, vec![HomeItem::Wave {
                            title: pin.title, seeds, cover: pin.cover, color: pin.color,
                        }]);
                        return self.visible_covers();
                    }
                }
            }
            Message::PinMenu(index) => {
                let (x, y) = *CURSOR.lock().unwrap();
                self.pin_menu = Some((index, x, y));
            }
            Message::Quit => {}
            Message::WaveResumed(wanted, seeds, result) => {
                if self.wave_wanted != wanted { return Task::none(); }
                // Если волну так и не удалось продолжить, очередь всё равно доиграет.
                let Ok((wave,requested)) = result else { return Task::none() };
                if !self.wave_queue || self.wave_base != seeds || self.wave.is_some() || self.wave_pending.is_some() {
                    return Task::none();
                }
                if seeds == [api::MY_WAVE] && requested.is_some_and(|asked|asked == self.wave_asked(&seeds,self.wave_mix.sessions)) {
                    self.commit_mood_session();
                }
                if !self.active {
                    self.wave_pending = Some(wave.session);
                    return self.words_load(self.current.unwrap_or(0));
                }
                self.wave = Some(wave.session);
                self.feedback("radioStarted", None, None);
                // Новая волна: свои треки снова могут попасться, первая пачка — без них.
                self.own_wave_used.clear();
                self.own_wave_last = false;
                self.restored_gap = restored_gap();
                return Task::batch([self.words_load(self.current.unwrap_or(0)), self.wave_refill()]);
            }
            Message::AiLessLoaded(result) => match result {
                Ok(enabled) => self.ai_less = Some(enabled),
                Err(e) => return self.fail_retry(e, Message::Open(Section::Settings)),
            },
            Message::AiLessSet(enabled) => {
                let Some(token) = self.token() else { return Task::none() };
                self.ai_less = Some(enabled);
                return Task::perform(background(move || api::set_ai_reduction(enabled, &token)), Message::AiLessSaved);
            }
            Message::AiLessSaved(result) => {
                if let Err(e) = result {
                    self.ai_less = self.ai_less.map(|enabled| !enabled);
                    return self.fail(e);
                }
            }
            Message::OpenUrl(url) => {
                self.menu = None;
                if !(url.starts_with("https://") || url.starts_with("http://")) {
                    return Task::none();
                }
                if let Err(e) = open_in_browser(&url) {
                    return self.fail(e);
                }
            }
            Message::DiscographyOpen(kind) => {
                self.discography_kind = kind;
                self.discography_by_year = true;
                return self.handle(Message::Open(Section::Discography));
            }
            Message::DiscographySort(by_year) => {
                if by_year != self.discography_by_year {
                    self.discography_by_year = by_year;
                    return self.discography_load();
                }
            }
            Message::SearchAgain(query) => {
                self.query = query;
                return self.handle(Message::Search);
            }
            Message::SearchHistoryClear => {
                self.searches.clear();
                session::save_searches(Vec::new());
            }
            Message::TagLoaded(tag, result) => {
                if self.tag.as_ref().is_none_or(|(open, _)| *open != tag) {
                    return Task::none();
                }
                self.tag_loading = false;
                match result {
                    Ok((name, lists)) => {
                        if let (Some(name), Some((_, title))) = (name, self.tag.as_mut()) {
                            *title = name;
                        }
                        self.tag_lists = lists;
                        let jobs = self.tag_lists.iter().filter_map(|item| Some((home_item_key(item), home_item_cover(item)?))).collect();
                        return self.fetch_cover_jobs(jobs, "200x200");
                    }
                    Err(e) => return self.fail(e),
                }
            }
            Message::RetryDiscography => {
                if self.section==Section::Artist { return self.refresh_artist_records(); }
                if self.discography_key.is_none() { return self.discography_load(); }
            }
            Message::AlbumOthers(id, result) => {
                let Some(album) = self.album.as_ref().filter(|album| album.id == id) else { return Task::none() };
                let skip: HashSet<&str> = album.versions.iter().map(|c| c.id.as_str()).chain([album.id.as_str()]).collect();
                let others: Vec<Card> = result.map(|releases| releases.albums).unwrap_or_default().into_iter().filter(|c| !skip.contains(c.id.as_str())).take(ALBUM_OTHERS).collect();
                let jobs = others.iter().filter_map(|c| Some((format!("{ALBUM_COVER}{}", c.id), c.cover.clone()?))).collect();
                self.album_others = others;
                return self.fetch_cover_jobs(jobs, "300x300");
            }
            Message::WizardNeeded(Ok(true)) => {
                let Some(token) = self.token() else { return Task::none() };
                self.wizard = Wizard { loading: true, ..Wizard::default() };
                let open = self.update(Message::DialogOpen(Dialog::Wizard));
                return Task::batch([open, Task::perform(background(move || api::wizard_genres(&token)), Message::WizardGenres)]);
            }
            Message::WizardNeeded(_) => {}
            Message::WizardGenres(Ok(genres)) if !genres.is_empty() => {
                self.wizard.genres = genres;
                return self.update(Message::WizardGenre(0));
            }
            // Без жанров мастер показать не на чем: тихо закрываем, предложим в другой раз.
            Message::WizardGenres(_) => {
                if self.dialog == Some(Dialog::Wizard) {
                    return self.update(Message::MenuClose);
                }
            }
            Message::WizardGenre(index) => {
                let (Some((genre, _)), Some(token)) = (self.wizard.genres.get(index).cloned(), self.token()) else { return Task::none() };
                self.wizard.genre = index;
                if self.wizard.artists.contains_key(&genre) {
                    return Task::none();
                }
                self.wizard.loading = true;
                let liked = self.wizard.liked.clone();
                let wanted = genre.clone();
                return Task::perform(background(move || api::wizard_artists(&genre, &[], &liked, WIZARD_BATCH, &token)), move |r| Message::WizardArtists(wanted.clone(), r));
            }
            Message::WizardArtists(genre, result) => {
                self.wizard.loading = false;
                let cards = result.unwrap_or_default();
                let jobs = cards.iter().filter_map(|c| Some((format!("{ARTIST_COVER}{}", c.id), c.cover.clone()?))).collect();
                self.wizard.artists.insert(genre, cards);
                return self.fetch_cover_jobs(jobs, "200x200");
            }
            Message::WizardToggle(id) => {
                if let Some(at) = self.wizard.liked.iter().position(|liked| *liked == id) {
                    self.wizard.liked.remove(at);
                } else {
                    self.wizard.liked.push(id);
                }
            }
            Message::WizardFinish => {
                let (Some(token), Some((genre, _))) = (self.token(), self.wizard.genres.get(self.wizard.genre).cloned()) else { return Task::none() };
                if self.wizard.liked.len() < 3 || self.wizard.sending {
                    return Task::none();
                }
                self.wizard.sending = true;
                let liked = self.wizard.liked.clone();
                return Task::perform(background(move || api::wizard_finish(&genre, &liked, &token)), Message::WizardDone);
            }
            Message::WizardDone(result) => {
                self.wizard.sending = false;
                return match result {
                    Ok(()) => {
                        let close = self.update(Message::MenuClose);
                        Task::batch([close, self.liked_pages_load(), self.notify("Рекомендации подстроятся под ваш вкус".to_string())])
                    }
                    Err(e) => self.fail(e),
                };
            }
            Message::AlbumGenre(id, result) => {
                let Some(album) = self.album.as_ref().filter(|album| album.id == id) else { return Task::none() };
                let skip: HashSet<&str> = album.versions.iter().map(|c| c.id.as_str()).chain([album.id.as_str()]).collect();
                let cards: Vec<Card> = result.unwrap_or_default().into_iter().filter(|c| !skip.contains(c.id.as_str())).collect();
                let jobs = cards.iter().filter_map(|c| Some((format!("{ALBUM_COVER}{}", c.id), c.cover.clone()?))).collect();
                self.album_genre = cards;
                return self.fetch_cover_jobs(jobs, "300x300");
            }
            Message::ArtistRecords(id,owner,result) => {
                if self.uid!=owner {return Task::none();}
                let patch=|artist: &mut Artist| {
                    if artist.id!=id || artist.records.complete {return;}
                    if let Ok(ref full)=result {
                        let mut records=full.clone();
                        records.supplement(std::mem::take(&mut artist.records));
                        artist.records=records;
                    }
                    artist.records.failed=!artist.records.complete;
                };
                if let Some(artist)=self.artist.as_mut() {patch(artist);}
                for place in self.history.iter_mut().chain(&mut self.forward).chain(self.tabs.values_mut().flat_map(|tab|
                    std::iter::once(&mut tab.here).chain(&mut tab.history).chain(&mut tab.forward))) {
                    if let Some(a)=place.artist.as_mut() {patch(a);}
                }
                if self.section==Section::Artist && self.artist.as_ref().is_some_and(|a|a.id==id) {
                    return self.artist_record_covers();
                }
            }
            Message::DiscographyLoaded(key, result) => {
                if self.discography_key.as_ref() != Some(&key) {return Task::none();}
                self.discography_key=None;
                let Some(artist)=self.artist.as_ref() else {return Task::none()};
                let kind=self.discography_kind;
                if self.section!=Section::Discography || key!=format!("{}:{kind:?}:{}",artist.id,self.discography_by_year) {
                    return Task::none();
                }
                match result {
                    Ok(mut groups) => {
                        self.discography_partial=!groups.complete;
                        groups.supplement(artist.records.clone());
                        self.discography=groups.cards(kind).to_vec();
                        let jobs=self.discography.iter().filter_map(|c|Some((format!("{ALBUM_COVER}{}",c.id),c.cover.clone()?))).collect();
                        return self.fetch_cover_jobs(jobs,"300x300");
                    }
                    Err(_) => self.discography_partial=true,
                }
            }
            Message::OpenLink(link) => {
                // Покупки и настройки аккаунта живут на сайтах Яндекса.
                if let Err(e) = open_in_browser(link) {
                    return self.fail(e);
                }
            }
            // Без сети приложение открывается с аккаунтом прошлого запуска и сразу на скачанном.
            Message::Account(Err(e)) if api::network_error(&e) && self.profile.is_none() => {
                let Some(account) = offline::load_account() else { return self.fail_retry(e, Message::AccountRetry) };
                self.offline = true;
                self.wave_return = None;
                let opened = self.update(Message::Account(Ok(account)));
                self.offline = true;
                self.wave_return = None;
                self.retry = None;
                let downloads = if self.downloads.is_empty() { Task::none() } else { self.update(Message::Open(Section::Downloads)) };
                return Task::batch([opened, downloads]);
            }
            // Без аккаунта пусты коллекция, лайки и многое другое: повторяем сами, не дожидаясь
            // кнопки, — плашку с ошибкой закрывает любой переход.
            Message::Account(Err(e)) => {
                let shown = self.fail_retry(e, Message::AccountRetry);
                self.account_tries += 1;
                if self.account_tries > ACCOUNT_TRIES || self.token().is_none() {
                    return shown;
                }
                let wait = Duration::from_secs(2u64.pow(self.account_tries.min(5)));
                let again = Task::perform(background(move || std::thread::sleep(wait)), |()| Message::AccountRetry);
                return Task::batch([shown, again]);
            }
            Message::SyncTick => {
                if self.section==Section::Search && !self.searching && self.searched && !self.query.trim().is_empty()
                    && matches!(self.search_tab,SearchTab::All | SearchTab::Tracks) && self.catalog_version!=uncensor::version(){
                    return self.search_fetch()
                }
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                self.sync_ticks += 1;
                let pages = if self.sync_ticks % SYNC_PAGES_EVERY == 0 { self.liked_pages_load() } else { Task::none() };
                let full = self.sync_ticks % SYNC_PAGES_EVERY == 0;
                let (revision, edits) = (self.likes_revision, self.likes_edits);
                let (sync_uid, sync_token) = (uid.clone(), token.clone());
                let catalog = Task::perform(background(move || api::sync_pull(&sync_uid, &sync_token)), Message::CatalogSynced);
                let likes = Task::perform(background(move || {
                    let changed = api::likes_since(&uid, revision, &token)?;
                    if changed.is_none() && full {
                        return api::liked_ids(&uid, &token).map(|ids| Some((ids, revision)));
                    }
                    Ok(changed)
                }), move |r| Message::LikesSynced(edits, r));
                let dl_sync = if uncensor::version() != self.downloads_uncensor_version {
                    self.sync_catalog_and_downloads()
                } else {
                    Task::none()
                };
                return Task::batch([pages, likes, catalog, dl_sync]);
            }
            Message::CatalogSynced(Ok(changed)) => {
                if changed || uncensor::remote_sync_generation() != self.remote_sync_gen {
                    return Task::batch([self.refresh_catalog_library(true), self.sync_catalog_and_downloads()]);
                }
            }
            Message::CatalogSynced(Err(e)) => eprintln!("сверка каталога Tune не удалась: {e}"),
            Message::CatalogTracksMigrated(tracks) => {
                let mut added = 0usize;
                for track in tracks {
                    if !track.unavailable
                        && !self.download_ids.contains(&track.id)
                        && self.download_now.as_deref() != Some(track.id.as_str())
                        && !self.download_queue.iter().any(|q| q.id == track.id)
                    {
                        self.download_queue.push_back(track);
                        added += 1;
                    }
                }
                if added > 0 {
                    self.download_batch += added;
                    return self.download_next();
                }
            }
            Message::Noop => {}
            Message::LikesSynced(edits, Ok(Some((ids, revision)))) => {
                // Пока сверяли, лайкнули здесь или грузится страница списка: подождём следующей сверки.
                if edits != self.likes_edits || self.likes_loading {
                    return Task::none();
                }
                self.likes_revision = revision;
                if ids == self.liked_ids {
                    return Task::none();
                }
                if let Some(profile) = &self.profile {
                    offline::save_account(profile, &ids, &self.disliked.iter().cloned().collect::<Vec<_>>());
                }
                self.liked_set = ids.iter().cloned().collect();
                self.liked_ids = ids;
                // Загруженный список «Мне нравится» собираем заново, с первой страницы.
                if !self.liked.is_empty() || self.section == Section::Likes {
                    self.liked.clear();
                    self.likes_from = 0;
                    return self.likes_more();
                }
            }
            Message::LikesSynced(_, Ok(None)) => {}
            Message::LikesSynced(_, Err(e)) => eprintln!("сверка лайков не удалась: {e}"),
            Message::OnlineCheck => {
                let Some(token) = self.token().filter(|_| self.offline && !self.online_checking) else { return Task::none() };
                self.online_checking = true;
                return Task::perform(background(move || api::profile(&token).map(|_| ())), Message::OnlineChecked);
            }
            Message::OnlineChecked(result) => {
                self.online_checking = false;
                if result.is_err() || !self.offline {
                    return Task::none();
                }
                self.offline = false;
                if let Some(token) = self.token() {
                    offline::flush_plays(token);
                }
                // Обложки, которые не загрузились без сети, можно просить снова.
                self.cover_failed.borrow_mut().clear();
                let back = self.notify("Снова в сети".to_string());
                let reload = match self.retry.take() {
                    Some(retry) => self.update(retry),
                    None if self.profile.is_none() => self.update(Message::AccountRetry),
                    None => Task::none(),
                };
                let dl_sync = self.sync_catalog_and_downloads();
                return Task::batch([back, reload, dl_sync]);
            }
            Message::AccountRetry => {
                if let Some(token) = self.token().filter(|_| self.profile.is_none() || self.offline) {
                    return load_account(token);
                }
            }
            Message::Back => {
                if self.wave_drawer.live {
                    return self.handle(Message::WaveDrawer(false));
                }
                if self.section == Section::Wave && self.wheel_open && !self.player_full {
                    self.show_wheel(false);
                    return Task::none();
                }
                if let Some(place) = self.history.pop() {
                    self.forward.push(self.here());
                    return self.go(place);
                }
            }
            Message::Forward => {
                if let Some(place) = self.forward.pop() {
                    self.history.push(self.here());
                    return self.go(place);
                }
            }
            Message::TabOpen(section) => {
                if self.wave_drawer.live && section == Section::Wave {
                    return self.handle(Message::WaveDrawer(false));
                }
                if self.wheel_open {
                    self.show_wheel(false);
                    if section == Section::Wave && self.section == Section::Wave && self.tab == Section::Wave {
                        self.player_full = false;
                        return Task::none();
                    }
                }
                if section != self.tab {
                    return self.tab_switch(section);
                }
                // Ещё раз по своей вкладке — к её началу; уже в начале — список наверх.
                self.player_full = false;
                if self.section == section {
                    self.list_offset = 0.0;
                    if section == Section::Wave {
                        return Task::batch([WAVE_SCROLL, WAVE_QUEUE].map(|id|
                            operation::snap_to(Id::new(id), scrollable::RelativeOffset::START)));
                    }
                    return operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y: 0.0 });
                }
                self.history.clear();
                self.forward.clear();
                return self.section_enter(section);
            }
            Message::Open(section) => {
                if self.wheel_open { self.show_wheel(false); }
                if is_tab(section) && section != self.tab {
                    return self.tab_switch(section);
                }
                self.player_full = false;
                if self.section != section && !(is_overlay(self.section) && is_overlay(section)) {
                    self.remember();
                }
                return self.section_enter(section);
            }
            Message::Query(query) => {
                if query.trim() != self.query.trim() {
                    self.search_cache.clear();
                }
                self.query = query;
                // Новая буква отменяет поиск, который ещё ждёт паузы.
                self.search_id += 1;
                let id = self.search_id;
                return Task::perform(background(|| std::thread::sleep(SEARCH_DELAY)), move |()| Message::SearchTyped(id));
            }
            Message::SearchTyped(id) => {
                if id == self.search_id {
                    return self.search_run();
                }
            }
            Message::Search => return self.search_run(),
            Message::Filter(filter) => {
                self.chip = None;
                self.filter = filter;
                // Новая буква отменяет поиск, который ещё ждёт паузы или ответа.
                self.filter_id += 1;
                self.list_offset = 0.0;
                let snap = operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
                if !self.filtering() {
                    self.filter_tracks.clear();
                    self.filter_loading = false;
                    return snap;
                }
                self.filter_loading = true;
                let id = self.filter_id;
                return Task::batch([snap, Task::perform(background(|| std::thread::sleep(SEARCH_DELAY)), move |()| Message::FilterTyped(id))]);
            }
            Message::FilterTyped(id) => {
                let (Some((owner, kind)), Some(token)) = (self.filter_place(), self.token()) else { return Task::none() };
                if id == self.filter_id {
                    let part = self.filter.trim().to_string();
                    return Task::perform(background(move || api::search_playlist(&owner, &kind, &part, &token)), move |r| Message::FilterLoaded(id, r));
                }
            }
            Message::FilterLoaded(id, result) => {
                if id == self.filter_id {
                    self.filter_loading = false;
                    self.list_offset = 0.0;
                    // Сервер не ответил — ищем хотя бы среди загруженного.
                    self.filter_tracks = result.unwrap_or_else(|_| {
                        let loaded = if self.section == Section::Likes { &self.liked } else { &self.playlist_tracks };
                        loaded.iter().filter(|track| track_matches(track, &self.filter)).cloned().collect()
                    });
                    return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
                }
            }
            Message::SearchTabSet(tab) => {
                if self.search_tab != tab {
                    self.search_tab = tab;
                    self.list_offset = 0.0;
                    let snap = operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
                    return Task::batch([snap, self.search_run()]);
                }
            }
            Message::ListOpen(playlist) => return self.open_list(playlist),
            Message::HomeLoaded(skeleton, tab, result) => {
                // Пока грузилось, могли выбрать другую вкладку или другую страницу.
                if tab == self.home_tab && skeleton == self.home_skeleton {
                    self.home_loading = false;
                    match result {
                        Ok(home) => {
                            // Название страницы из блоков — у самого Яндекса, а не у карточки, что на неё вела.
                            if let (Some((_, title)), false) = (self.landing.as_mut().filter(|_| self.home_page == Section::Landing), home.title.is_empty()) {
                                *title = home.title.clone();
                            }
                            self.home = home;
                            // Do not block the rest of the landing page on the chart.
                            if self.home.blocks.last().is_some_and(|b| b.chart.is_some()) && !self.chart_loading {
                                if let Some(token) = self.token() {
                                    self.chart_loading = true;
                                    return Task::perform(background(move || api::chart(&token)), Message::ChartLoaded);
                                }
                            }
                        }
                        Err(e) => return self.fail_retry(e, Message::HomeTab(tab)),
                    }
                }
            }
            Message::HomeTab(tab) => return self.home_load(self.home_page, tab),
            Message::HomeBlockTab(index, tab) => {
                let Some(block) = self.home.blocks.get_mut(index) else { return Task::none() };
                let Some((_, items)) = block.tabs.get(tab) else { return Task::none() };
                block.items = items.clone();
                self.home_block_tabs.insert(index, tab);
                self.shelf_pages.remove(&format!("{HOME_SHELF}{index}"));
                return self.home_covers();
            }
            Message::ShelfPage(key, forward, total) => {
                let step = self.cards_in_row();
                let releases=ReleaseKind::ALL.iter().any(|kind|kind.key()==key);
                let from = self.shelf_pages.entry(key).or_insert(0);
                *from = if forward { (*from + step).min(total.saturating_sub(step)) } else { from.saturating_sub(step) };
                if releases { return self.artist_record_covers(); }
            }
            Message::HomeMore(index) => {
                let Some(block) = self.home.blocks.get(index) else { return Task::none() };
                if block.chart.is_some() {
                    let chart = block.clone();
                    let refresh = chart.more.is_none();
                    self.remember();
                    self.block = Some(chart);
                    self.section = Section::Block;
                    self.error = None;
                    self.retry = None;
                    return if refresh { self.handle(Message::ChartRetry) } else { self.visible_covers() };
                }
                let (title, more) = (block.title.clone(), block.more.clone().unwrap_or_default());
                if let Some(page) = more.strip_prefix("/landing/") {
                    return self.landing_open(page.trim_matches('/').to_string(), title);
                }
                // `/genre/<жанр>/<что>`: полный список, сначала популярные.
                let parts: Vec<&str> = more.trim_matches('/').split('/').collect();
                if let (["genre", genre, kind], Some(token)) = (parts.as_slice(), self.token()) {
                    let (genre, kind) = (genre.to_string(), kind.to_string());
                    self.block_open(title.clone(), Vec::new());
                    return Task::perform(background(move || api::genre_list(&genre, &kind, &token)), move |r| Message::CardsLoaded(title.clone(), r));
                }
                return self.update(Message::ShowAll(Shelf::Home(index)));
            }
            Message::ChartRetry => {
                if self.chart_loading || self.section != Section::Block || !self.block.as_ref().is_some_and(|b| b.chart.is_some()) {
                    return Task::none();
                }
                let Some(token) = self.token() else { return Task::none() };
                self.error = None;
                self.chart_loading = true;
                return Task::perform(background(move || api::chart(&token)), Message::ChartLoaded);
            }
            Message::ChartLoaded(result) => {
                self.chart_loading = false;
                let opened = self.section == Section::Block && self.block.as_ref().is_some_and(|b| b.chart.is_some());
                match result {
                    Ok(chart) => {
                        if let Some(home) = self.home.blocks.iter_mut().find(|b| b.chart.is_some()) { *home = chart.clone(); }
                        if opened {
                            self.block = Some(chart);
                            return self.visible_covers();
                        }
                        return self.home_covers();
                    }
                    Err(error) if opened => return self.fail_retry(error, Message::ChartRetry),
                    Err(_) => {}
                }
            }
            Message::CardsLoaded(title, result) => {
                // Пока грузилось, могли уйти на другую страницу.
                if self.section != Section::Block || self.block.as_ref().is_none_or(|block| block.title != title) {
                    return Task::none();
                }
                match result {
                    Ok(items) if items.is_empty() => return self.fail("Здесь пока пусто".to_string()),
                    Ok(items) => {
                        self.block = Some(HomeBlock { title, items, ..HomeBlock::default() });
                        return self.visible_covers();
                    }
                    Err(e) => return self.fail(e),
                }
            }
            Message::ShowAll(shelf) => {
                let (title, items) = match shelf {
                    Shelf::Home(index) => {
                        let Some(block) = self.home.blocks.get(index) else { return Task::none() };
                        (block.title.clone(), block.items.clone())
                    }
                    Shelf::Similar => {
                        let Some(artist) = &self.artist else { return Task::none() };
                        ("Похожие исполнители".to_string(), artist.similar.iter().cloned().map(HomeItem::Artist).collect())
                    }
                    Shelf::LikedLists => ("Понравившиеся плейлисты".to_string(), self.liked_lists.iter().cloned().map(HomeItem::Playlist).collect()),
                };
                self.player_full = false;
                self.remember();
                self.block = Some(HomeBlock { title, items, ..HomeBlock::default() });
                self.section = Section::Block;
                self.error = None;
                self.retry = None;
            }
            Message::HomePlay(block, index) => {
                if let Some(block) = self.home.blocks.get(block) {
                    if opens_current(self.active || self.starting, self.current_track(), block.tracks.get(index)) {
                        return self.handle(Message::FullToggle);
                    }
                    let (tracks, title) = (block.tracks.clone(), block.title.clone());
                    self.queue_from = QueueFrom::Unknown;
                    return self.play_list(tracks, title, index);
                }
            }
            Message::HomeOpen(item) => match item {
                HomeItem::Album(card) => return self.update(open_album(&card)),
                HomeItem::Artist(card) => return self.update(open_artist(&card)),
                HomeItem::Playlist(list) => return self.open_list(list),
                HomeItem::Wave { seeds, title, .. } => return self.update(Message::WaveStartSeeds(seeds, Some(title))),
                HomeItem::Likes { .. } => return self.update(Message::Open(Section::Likes)),
                HomeItem::Mix { tag, title, .. } => {
                    let Some(token) = self.token() else { return Task::none() };
                    if self.tag.as_ref().is_none_or(|(open, _)| *open != tag) {
                        self.tag_lists.clear();
                        self.tag_loading = true;
                    }
                    self.tag = Some((tag.clone(), title));
                    let open = self.handle(Message::Open(Section::Tag));
                    let wanted = tag.clone();
                    // Категория книг и подкастов грузится как страница из блоков, микс — по тегу.
                    let load = move || match tag.strip_prefix(api::CATEGORY) {
                        Some(page) => api::category(page, &token).map(|items| (None, items)),
                        None => api::tag_playlists(&tag, &token).map(|(name, lists)| (name, lists.into_iter().map(HomeItem::Playlist).collect())),
                    };
                    return Task::batch([open, Task::perform(background(load), move |result| Message::TagLoaded(wanted.clone(), result))]);
                }
                HomeItem::History { .. } => return self.update(Message::Open(Section::History)),
                HomeItem::Landing { page, title, .. } => return self.landing_open(page, title),
                HomeItem::Post { id, title, .. } => {
                    let Some(token) = self.token() else { return Task::none() };
                    self.block_open(title.clone(), Vec::new());
                    let load = move || api::editorial_post(&id, &token).map(|post| post.items);
                    return Task::perform(background(load), move |r| Message::CardsLoaded(title.clone(), r));
                }
            },
            #[cfg(target_os="linux")]
            Message::LinkFromOutside(text) => {
                let show = window::latest().then(|id| id.map_or(Task::none(), |id|
                    Task::batch([window::minimize(id,false), window::gain_focus(id)])));
                let Some(link) = api::parse_link(&text) else { return show };
                let Some(token) = self.token().filter(|_| self.uid.is_some()) else {
                    self.pending_link = Some(link);
                    return show;
                };
                self.player_full = false;
                return Task::batch([show,self.link_open(link,token)]);
            }
            #[cfg(windows)]
            Message::LinkFromOutside(text) => {
                #[cfg(windows)]
                if let Some(hwnd) = self.hwnd {
                    show_window(hwnd);
                }
                let Some(link) = api::parse_link(&text) else { return Task::none() };
                let Some(token) = self.token().filter(|_| self.uid.is_some()) else {
                    self.pending_link = Some(link);
                    return Task::none();
                };
                self.player_full = false;
                return self.link_open(link, token);
            }
            Message::LikedPages(Ok((albums, artists, disliked))) => {
                self.liked_albums = albums;
                self.liked_artists = artists;
                self.disliked_artists = disliked;
                return self.fetch_card_covers(self.liked_albums.iter(), self.liked_artists.iter().chain(&self.disliked_artists), &[]);
            }
            Message::ArtistDislike => {
                let (Some(uid), Some(token), Some(artist)) = (self.uid.clone(), self.token(), self.artist.clone()) else { return Task::none() };
                let disliked = !self.disliked_artists.iter().any(|c| c.id == artist.id);
                if disliked {
                    self.disliked_artists.insert(0, Card { id: artist.id.clone(), title: artist.name.clone(), subtitle: "Исполнитель".to_string(), cover: artist.cover.clone() });
                    self.liked_artists.retain(|c| c.id != artist.id);
                } else {
                    self.disliked_artists.retain(|c| c.id != artist.id);
                }
                return Task::perform(background(move || api::set_artist_disliked(&uid, &artist.id, disliked, &token)), move |r| Message::ArtistDisliked(disliked, r));
            }
            Message::ArtistDisliked(disliked, Ok(())) => {
                let text = if disliked { "Исполнитель больше не появится в ваших рекомендациях" } else { "Теперь исполнитель будет появляться в ваших рекомендациях" };
                return self.notify(text.to_string());
            }
            Message::ArtistDisliked(_, Err(e)) => return Task::batch([self.liked_pages_load(), self.fail(e)]),
            Message::FamiliarTab(wave) => {
                self.familiar_wave = wave;
                return self.artist_familiar_covers();
            }
            Message::FamiliarAll(all) => {
                self.familiar_all = all;
                return self.artist_familiar_covers();
            }
            Message::FamiliarPlay(index) => {
                let Some(artist) = &self.artist else { return Task::none() };
                let tracks = self.familiar_tracks(artist).to_vec();
                let (title, id) = (artist.name.clone(), artist.id.clone());
                self.queue_from = QueueFrom::Familiar(id);
                return self.play_list(tracks, title, index);
            }
            Message::ExtraTracksAll(all) => {
                self.extra_tracks_all = all;
                return self.artist_extra_covers();
            }
            Message::ExtraTrackPlay(index) => {
                let Some(artist) = &self.artist else { return Task::none() };
                let tracks = artist.extra_tracks.clone();
                let (title, id) = (artist.name.clone(), artist.id.clone());
                self.queue_from = QueueFrom::Artist(id);
                return self.play_list(tracks, title, index);
            }
            Message::DislikesTab(artists) => {
                self.dislikes_artists = artists;
                if artists {
                    return self.fetch_card_covers(std::iter::empty(), self.disliked_artists.iter(), &[]);
                }
            }
            // Коллекция покажется без этих блоков; музыке это не мешает.
            Message::LikedPages(Err(_)) => {}
            Message::Presaves(Ok(albums)) => {
                self.presaved = albums;
                return self.fetch_card_covers(self.presaved.iter(), std::iter::empty(), &[]);
            }
            Message::Presaves(Err(e)) => eprintln!("предсохранения не загрузились: {e}"),
            Message::TopArtists(Ok(artists)) => {
                self.top_artists = artists;
                return self.fetch_card_covers(std::iter::empty(), self.top_artists.iter(), &[]);
            }
            Message::TopArtists(Err(e)) => eprintln!("топ месяца не загрузился: {e}"),
            Message::PersonalPick => {
                let Some(uid) = self.uid.clone().filter(|_| !self.offline && self.uploading == 0) else { return Task::none() };
                let owner = self.hwnd;
                return Task::perform(background(move || pick::mp3(owner)), move |paths| Message::PersonalChosen(uid.clone(), paths));
            }
            Message::PersonalChosen(uid, paths) => {
                return self.confirm_personal_upload(uid, paths);
            }
            Message::PersonalDone(uid, count, result) => {
                if self.uid.as_ref() != Some(&uid) {
                    self.uploading = self.uploading.saturating_sub(count);
                    return Task::none();
                }
                match result {
                    Ok((list, report)) => return self.handle(Message::UploadDone(list, count, report)),
                    Err(error) => {
                        self.uploading = self.uploading.saturating_sub(count);
                        return self.fail(error);
                    }
                }
            }
            Message::UploadPick(list) => {
                self.page_menu = None;
                let owner = self.hwnd;
                return Task::perform(background(move || pick::audio(owner, "Загрузить трек")), move |paths| Message::UploadChosen(list.clone(), paths));
            }
            Message::UploadChosen(list, paths) => {
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                if paths.is_empty() {
                    return Task::none();
                }
                let count = paths.len();
                self.uploading += count;
                let kind = list.kind.clone();
                return Task::perform(background(move || upload_all(&uid, &kind, &paths, &token, false)), move |report| Message::UploadDone(list.clone(), count, report));
            }
            Message::UploadDone(list, count, (uploaded, processing, error)) => {
                self.uploading = self.uploading.saturating_sub(count);
                let open = self.section == Section::Playlists && self.playlist.as_ref().is_some_and(|open| open.kind == list.kind && open.owner == list.owner);
                let reload = if uploaded > 0 && open { self.handle(Message::ListReload) } else { Task::none() };
                self.playlists_loading = false;
                let lists = if uploaded > 0 { self.playlists_load() } else { Task::none() };
                let said = match error {
                    Some(e) => self.fail(e),
                    None if processing > 0 => self.notify(format!("Треки обрабатываются и скоро появятся в плейлисте «{}»", list.title)),
                    None => self.notify(format!("Загрузили все треки в плейлист «{}»", list.title)),
                };
                return Task::batch([reload, lists, said]);
            }
            Message::DialogArtist(value) => self.dialog_artist = value,
            Message::TrackEdited(Ok(())) => {}
            Message::TrackEdited(Err(e)) => {
                eprintln!("трек не изменён: {e}");
                return self.fail("Не удалось отредактировать трек".to_string());
            }
            Message::Presave(card) => {
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                let presaved = !self.presaved.iter().any(|c| c.id == card.id);
                if presaved {
                    self.presaved.insert(0, card.clone());
                } else {
                    self.presaved.retain(|c| c.id != card.id);
                }
                return Task::perform(background(move || api::set_presaved(&uid, &card.id, presaved, &token)), Message::PageLikeSaved);
            }
            Message::EpisodesOrder(old_first) => {
                self.episodes_old_first = old_first;
                self.playlist_tracks = self.episodes_arranged();
            }
            Message::SeasonPick(season) => {
                self.season = season;
                self.playlist_tracks = self.episodes_arranged();
            }
            Message::EpisodeFinished(track, finished) => {
                self.menu = None;
                let Some(token) = self.token() else { return Task::none() };
                self.progress.insert(track.id.clone(), if finished { track.duration.as_secs_f32() } else { 0.0 });
                let id = track.id.clone();
                return Task::perform(background(move || api::mark_finished(&id, finished, &token)), Message::Marked);
            }
            Message::AlbumFinished(finished) => {
                let (Some(token), Some(album)) = (self.token(), self.album.as_mut()) else { return Task::none() };
                album.finished = finished;
                let id = album.id.clone();
                let all = if self.episodes.is_empty() { &self.playlist_tracks } else { &self.episodes };
                for track in all.iter().filter(|track| track.remember) {
                    self.progress.insert(track.id.clone(), if finished { track.duration.as_secs_f32() } else { 0.0 });
                }
                return Task::perform(background(move || api::mark_album_finished(&id, finished, &token)), Message::Marked);
            }
            Message::Marked(Ok(())) => {}
            Message::Marked(Err(e)) => return self.fail(e),
            Message::AlbumLike => {
                let (Some(uid), Some(token), Some(album)) = (self.uid.clone(), self.token(), self.album.clone()) else { return Task::none() };
                let liked = !self.liked_albums.iter().any(|c| c.id == album.id);
                if liked {
                    let subtitle = album.released.clone().or_else(||album.year.map(|year|year.to_string())).unwrap_or_else(||"Альбом".into());
                    self.liked_albums.insert(0, Card { id: album.id.clone(), title: album.title.clone(), subtitle, cover: album.cover.clone() });
                } else {
                    self.liked_albums.retain(|c| c.id != album.id);
                }
                return Task::perform(background(move || api::set_album_liked(&uid, &album.id, liked, &token)), Message::PageLikeSaved);
            }
            Message::ArtistLike => {
                let (Some(uid), Some(token), Some(artist)) = (self.uid.clone(), self.token(), self.artist.clone()) else { return Task::none() };
                let liked = !self.liked_artists.iter().any(|c| c.id == artist.id);
                if liked {
                    self.disliked_artists.retain(|c| c.id != artist.id);
                    self.liked_artists.insert(0, Card { id: artist.id.clone(), title: artist.name.clone(), subtitle: "Исполнитель".to_string(), cover: artist.cover.clone() });
                } else {
                    self.liked_artists.retain(|c| c.id != artist.id);
                }
                return Task::perform(background(move || api::set_artist_liked(&uid, &artist.id, liked, &token)), Message::PageLikeSaved);
            }
            Message::PageLikeSaved(Ok(())) => {}
            Message::PageLikeSaved(Err(e)) => {
                // Яндекс не сохранил: показываем то, что у него на самом деле.
                let reload = self.liked_pages_load();
                return Task::batch([reload, self.fail(e)]);
            }
            Message::Found(id, tab, text, result) => {
                if id != self.search_id {
                    return Task::none();
                }
                self.searching = false;
                match result {
                    Ok(found) => {
                        self.search_cache.insert((text, tab), found.clone());
                        let covers = self.search_show(found);
                        match self.preview.take() {
                            Some(Preview::Search(_) | Preview::Speed) => {
                                self.queue = self.results.clone();
                                self.current = Some(0).filter(|_| !self.queue.is_empty());
                            }
                            Some(Preview::SearchTabs(step)) => return Task::batch([covers, Task::perform(background(|| std::thread::sleep(Duration::from_millis(1500))), move |()| Message::PreviewSearchTab(step))]),
                            other => self.preview = other,
                        }
                        return covers;
                    }
                    Err(e) => {
                        if (!self.results.is_empty() || self.songs.matches(&self.query) || library::matches(&self.query)) && matches!(tab, SearchTab::All | SearchTab::Tracks) {
                            return self.search_show(Found::default());
                        }
                        return self.fail_retry(e, Message::Search);
                    }
                }
            }
            Message::LikesMore => return self.likes_more(),
            Message::Scrolled(offset) => self.list_offset = offset,
            Message::WaveScrolled(view) => return self.wave_view_changed(view),
            Message::Retry => {
                if let Some(message) = self.retry.take() {
                    self.error = None;
                    return self.update(message);
                }
            }
            Message::ListReload => {
                if let Some(playlist) = self.playlist.clone() {
                    return self.load_list(playlist);
                }
            }
            Message::AlbumOpen(id, title) => return self.open_list(Playlist::album(&id, &title)),
            Message::AlbumLoaded(kind, _) if self.playlist.as_ref().is_none_or(|p| p.kind != kind || p.source != Source::Album) =>
                return Task::none(),
            Message::AlbumLoaded(kind, result) => match result {
                Ok((album, tracks)) => {
                    if let Some(playlist) = &mut self.playlist {
                        playlist.title = album.title.clone();
                    }
                    if let Some(modal) = album.modal.clone().filter(|_| !self.unsafe_ok.contains(&format!("album:{}", album.id))) {
                        self.dialog = Some(Dialog::Unsafe(format!("album:{}", album.id), "К альбому", modal));
                    }
                    let main = album.cover.clone().map(|uri| (format!("{ALBUM_COVER}{}", album.id), uri));
                    let versions = album.versions.iter().filter_map(|c| Some((format!("{ALBUM_COVER}{}", c.id), c.cover.clone()?)));
                    let cover = main.into_iter().chain(versions).collect();
                    // Другие альбомы — дополнение: страница не ждёт их и не ругается без них.
                    let others = match (album.artists.first().map(|(_, id)| id.clone()).filter(|id| !id.is_empty()), self.token()) {
                        (Some(artist), Some(token)) => {
                            let id = album.id.clone();
                            Task::perform(background(move || api::releases(&artist, false, false, 0, &token)), move |result| Message::AlbumOthers(id.clone(), result))
                        }
                        _ => Task::none(),
                    };
                    let genre = match (album.genre.clone().filter(|_| album.kind == AlbumKind::Music), self.token()) {
                        (Some(genre), Some(token)) => {
                            let id = album.id.clone();
                            Task::perform(background(move || api::genre_new_albums(&genre, &token)), move |result| Message::AlbumGenre(id.clone(), result))
                        }
                        _ => Task::none(),
                    };
                    let others = Task::batch([others, genre]);
                    let podcast = album.kind == AlbumKind::Podcast;
                    self.album = Some(album);
                    self.episodes_old_first = false;
                    self.season = None;
                    let tracks = if podcast {
                        self.episodes = tracks;
                        self.episodes_arranged()
                    } else {
                        self.episodes.clear();
                        tracks
                    };
                    let cover = self.fetch_cover_jobs(cover, "300x300");
                    return Task::batch([cover, others, self.handle(Message::PlaylistLoaded(kind, Ok(tracks)))]);
                }
                Err(e) => {
                    if let Some(track) = self.linked_track.take() {
                        if e == NEED_LOGIN {
                            self.pending_link = Some(api::Link::Track(track.id));
                            return self.fail(e);
                        }
                        return self.linked_single(track);
                    }
                    return self.handle(Message::PlaylistLoaded(kind, Err(e)));
                }
            },
            Message::ArtistOpen(id) => {
                self.menu = None;
                self.remember();
                self.section = Section::Artist;
                self.artist = None;
                return self.handle(Message::ArtistLoad(id));
            }
            Message::ArtistByName(name) => {
                self.menu = None;
                let Some(token) = self.token() else { return Task::none() };
                let wanted = name.clone();
                return Task::perform(background(move || api::search_mixed(&name, SearchTab::Artists.types(), None, ARTIST_SEARCH, &token)), move |r| Message::ArtistFound(wanted.clone(), r));
            }
            Message::ArtistFound(name, result) => match result {
                Ok(found) => match pick_artist(&found.artists, &name) {
                    Some(id) => return self.update(Message::ArtistOpen(id)),
                    None => return self.notify(format!("Не удалось точно определить исполнителя «{name}». Выберите его в поиске")),
                },
                Err(e) => return self.fail(e),
            },
            Message::ArtistLoad(id) => {
                let Some(token) = self.token() else { return Task::none() };
                self.error = None;
                self.artist_loading = Some(id.clone());
                let wanted = id.clone();
                let trailer = self.trailer_load(format!("artists/{id}"));
                return Task::batch([trailer, Task::perform(background(move || api::artist(&id, &token)), move |r| Message::ArtistLoaded(wanted.clone(), r))]);
            }
            Message::ArtistLoaded(id, result) => {
                // Пока грузился, могли уйти на другую страницу.
                if self.artist_loading.as_ref() != Some(&id) {
                    return Task::none();
                }
                self.artist_loading = None;
                match result {
                    Ok(artist) => {
                        let albums = artist.records.iter().filter_map(|c| Some((format!("{ALBUM_COVER}{}", c.id), c.cover.clone()?)));
                        let artists = artist.similar.iter().filter_map(|c| Some((format!("{ARTIST_COVER}{}", c.id), c.cover.clone()?)));
                        let main = artist.cover.clone().map(|uri| (format!("{ARTIST_COVER}{}", artist.id), uri));
                        let release = artist.release.iter().chain(&artist.upcoming).filter_map(|c| Some((format!("{ALBUM_COVER}{}", c.id), c.cover.clone()?)));
                        let lists = artist.playlists.iter().filter_map(|item| Some((home_item_key(item), home_item_cover(item)?)));
                        let videos = artist.videos.iter().filter_map(|video| Some((format!("{VIDEO_COVER}{}", video.id), video.cover.clone()?)));
                        let clip_covers = self.clip_covers(&if artist.clips.is_empty() { clips::artist_video_clips(&artist) } else { artist.clips.clone() });
                        let photos = artist.photos.iter().enumerate().map(|(at, uri)| (format!("{PHOTO_COVER}{}:{at}", artist.id), uri.clone()));
                        let concerts = artist.concerts.iter().filter_map(|c| Some((concerts::concert_cover_key(c), c.cover.clone()?))).collect();
                        let clip_covers = Task::batch([clip_covers, self.fetch_cover_jobs(concerts, "400x400")]);
                        let jobs = main.into_iter().chain(artists).chain(albums).chain(release).chain(lists).chain(videos).chain(photos).collect();
                        self.familiar_wave = artist.familiar_collection.is_empty();
                        self.familiar_all = false;
                        self.extra_tracks_all = false;
                        if let Some(modal) = artist.modal.clone().filter(|_| !self.unsafe_ok.contains(&format!("artist:{}", artist.id))) {
                            self.dialog = Some(Dialog::Unsafe(format!("artist:{}", artist.id), "К артисту", modal));
                        }
                        self.artist = Some(artist);
                        self.songs.attach_artist(&mut self.artist);
                        let covers = Task::batch([self.fetch_cover_jobs(jobs, "300x300"), self.artist_familiar_covers(), self.artist_extra_covers(), clip_covers, self.refresh_artist_records()]);
                        return match self.preview.clone() {
                            Some(Preview::Discography(_)) => {
                                self.preview = None;
                                Task::batch([covers, self.handle(Message::DiscographyOpen(ReleaseKind::Album))])
                            }
                            Some(Preview::ArtistFamiliar(_)) => {
                                self.preview = None;
                                let popular = self.artist.as_ref().map_or(0, |artist| artist.popular.len()) as f32;
                                let down = operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y: 300.0 + popular * ROW });
                                Task::batch([covers, down])
                            }
                            Some(Preview::ArtistMenu(_)) => {
                                self.preview = None;
                                self.page_menu = Some((640.0, 330.0));
                                covers
                            }
                            Some(Preview::ArtistAbout(_)) => {
                                self.preview = None;
                                let down = Task::perform(background(|| std::thread::sleep(Duration::from_secs(2))), |()| Message::PreviewArtistEnd);
                                Task::batch([covers, down])
                            }
                            _ => covers,
                        };
                    }
                    Err(e) => return self.fail_retry(e, Message::ArtistLoad(id)),
                }
            }
            Message::ArtistTracks => {
                if let Some(artist) = &self.artist {
                    let list = Playlist::artist(&artist.id, &artist.name);
                    return self.open_list(list);
                }
            }
            Message::ToggleMute => {
                self.muted = !self.muted;
                self.apply_volume();
                self.clip_volume();
                self.save_settings();
            }
            Message::KeyChord(..) | Message::EditKey(_) | Message::ResetKeys => return self.update(message),
            Message::RepeatNext => {
                if self.wave_queue {
                    self.wave_repeat = !self.wave_repeat;
                } else {
                    self.repeat = self.repeat.next();
                    self.save_settings();
                }
            }
            Message::ShuffleToggle => {
                if self.wave_queue {
                    let enable = !self.active_shuffle();
                    if let Some(index) = self.current {
                        self.queue_order.wave_order(&mut self.queue,index,enable,random_seed());
                        self.save_session();
                        return self.words_load(index);
                    }
                    return Task::none();
                }
                self.shuffle = !self.shuffle;
                self.save_settings();
                if let Some(index) = self.current.filter(|&index| index < self.queue.len()) {
                    if self.shuffle {
                        self.queue_order.shuffle(&mut self.queue, index, random_seed());
                        self.current = Some(0);
                    } else {
                        self.current = Some(self.queue_order.unshuffle(&mut self.queue, index));
                    }
                    self.save_session();
                }
            }
            Message::LikesPage(size, result) => {
                self.likes_loading = false;
                match result {
                    Ok(page) => {
                        self.likes_from += size;
                        self.liked.extend(page);
                        if matches!(self.preview, Some(Preview::Collection)) {
                            self.preview = None;
                        }
                        if matches!(self.preview, Some(Preview::Menu)) {
                            self.preview = None;
                            self.menu = self.liked.first().cloned().map(|t| (t, 700.0, 200.0));
                            self.seeking = Some(60.0);
                            self.queue = self.liked.clone();
                            self.current = Some(0).filter(|_| !self.queue.is_empty());
                        }
                        if matches!(self.preview, Some(Preview::Spoof)) {
                            self.preview = None;
                            if let Some(track) = self.liked.first() {
                                let mut form = SpoofForm::track(track);
                                form.title = "Своё название".to_string();
                                return self.handle(Message::SpoofOpen(Box::new(form)));
                            }
                        }
                        if matches!(self.preview, Some(Preview::TrackInfo)) {
                            self.preview = None;
                            if let Some(track) = self.liked.first().cloned() {
                                return self.handle(Message::DialogOpen(Dialog::TrackInfo(track)));
                            }
                        }
                        if matches!(self.preview, Some(Preview::QueueJump)) {
                            self.preview = None;
                            self.queue = self.liked.clone();
                            self.current = Some(0).filter(|_| !self.queue.is_empty());
                            self.muted = true;
                            self.apply_volume();
                            let page = self.handle(Message::Open(Section::Queue));
                            let down = Task::perform(background(|| std::thread::sleep(Duration::from_millis(800))), |()| Message::PreviewQueueDown);
                            return Task::batch([page, down]);
                        }
                        if matches!(self.preview, Some(Preview::Panels)) {
                            self.preview = None;
                            self.queue = self.liked.clone();
                            self.queue_title = Some("Мне нравится".to_string());
                            self.queue_from = QueueFrom::Likes;
                            self.current = Some(20).filter(|i| *i < self.queue.len());
                            return self.update(Message::QueueToggle);
                        }
                        if let Some(Preview::LikesAt(y)) = self.preview {
                            self.preview = None;
                            return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset { x: 0.0, y });
                        }
                        if matches!(self.preview, Some(Preview::LikesEnd)) {
                            self.preview = None;
                            return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset { x: 0.0, y: 1.0 });
                        }
                        if matches!(self.preview.take(), Some(Preview::Likes)) {
                            self.queue = self.liked.clone();
                            self.current = Some(0).filter(|_| !self.queue.is_empty());
                        }
                    }
                    Err(e) => return self.fail_retry(e, Message::LikesMore),
                }
            }
            Message::Like(track) => {
                if personal_song::is_local(&track.id) { return self.notify("Для этой команды откройте загруженную копию в Яндекс Музыке".into()); }
                self.menu = None;
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                let liked = !self.liked_set.contains(&track.id);
                self.apply_like(&track, liked);
                if self.wave.is_some() && self.queue.iter().any(|t| t.id == track.id) {
                    self.feedback(if liked { "like" } else { "unlike" }, Some(&track), None);
                } else {
                    smart_wave::react(&track,if liked {"like"}else{"unlike"},None);
                    let artists: Vec<String> = track.artist_list.iter().map(|(_, id)| id.clone()).filter(|id| !id.is_empty() && !uncensor::is_synthetic_artist_id(id)).collect();
                    let artist_names: Vec<String> = track.artist_list.iter().map(|(name, _)| name.clone()).filter(|n| !n.is_empty()).collect();
                    taste::react_track(if liked { "like" } else { "unlike" }, &track.id, &artists, &artist_names, None, track.duration.as_secs_f32());
                }
                let id = track.id.clone();
                return Task::perform(background(move || api::set_liked(&uid, &id, liked, &token)), move |r| Message::LikeSaved(track.clone(), liked, r));
            }
            Message::LikeSaved(_, _, Ok(())) => {}
            Message::LikeSaved(track, liked, Err(e)) => {
                // Яндекс не сохранил: возвращаем как было.
                self.apply_like(&track, !liked);
                return self.fail(e);
            }
            Message::WaveStart => return self.update(Message::WaveStartSeeds(vec![api::MY_WAVE.to_string()], None)),
            // Не вышло узнать — начинаем обычную Мою волну.
            Message::WaveLast(wanted, result) => {
                if wanted == self.wave_wanted && self.queue.is_empty() && !self.wave_loading {
                    let (mut seeds, mut title) = result.unwrap_or_else(|_| (vec![api::MY_WAVE.to_string()], None));
                    // Rotor may echo our genre next to the personal seed. Restore
                    // it as a filter only if it still matches our own selection.
                    if mood::is_filtered_home(&seeds,&self.wave_genre) {
                        seeds=vec![api::MY_WAVE.to_string()];
                        title=None;
                    }
                    return self.wave_load(seeds, title, false);
                }
            }
            Message::WaveReset => {
                if self.wave_loading && self.wave_request.as_ref().is_some_and(|r| r.is_pending(self.wave_wanted)) {
                    return Task::none();
                }
                // Returning from another station must keep the personal preferences.
                if let Some(resume) = self.resume_personal_wave() { return resume; }
                return self.update(Message::WaveStart);
            }
            Message::ProfileSettings(sound) => {
                let close=self.handle(Message::MenuClose);
                let full=if self.player_full {self.handle(Message::FullToggle)}else{Task::none()};
                let open=self.handle(Message::Open(Section::Settings));
                let tab=self.handle(Message::SettingsTabSet(if sound {SettingsTab::Sound} else {SettingsTab::Recommendations}));
                return Task::batch([close,full,open,tab]);
            }
            Message::WaveSettings => {
                let open = self.handle(Message::Open(Section::Settings));
                let tab = self.handle(Message::SettingsTabSet(SettingsTab::Recommendations));
                return Task::batch([open, tab]);
            }
            Message::Calibration(action) => return self.calibrate(action),
            Message::WaveMood(point) => {
                if matches!(self.dialog,Some(Dialog::WaveTune)) {
                    self.mood_draft=point;
                    self.wave_draft[2]=point.map_or(0,mood::Mix::choice);
                }
            }
            Message::WaveTune(group, choice) => {
                if !settings::WAVE_GROUPS.get(group).is_some_and(|(_, options)| choice < options.len()) {
                    return Task::none();
                }
                if matches!(self.dialog,Some(Dialog::WaveTune)) {
                    self.wave_draft[group] = choice;
                    return Task::none();
                }
                self.wave_tuning[group] = choice;
                self.wave_return=None;
                self.save_settings();
                if group == settings::ACTIVITY { return Task::none(); }
                return self.apply_quick_wave();
            }
            Message::WaveTuneReset => {
                settings::reset_quick_wave(&mut self.wave_draft);
                self.mood_draft=None;
                self.genre_draft.clear();
            }
            Message::WaveGenre(s) => self.genre_draft=s,
            Message::WaveMoreGenres => self.more_genres=!self.more_genres,
            Message::WaveRetry(wanted) => {
                if wanted == self.wave_wanted && self.wave_request.as_ref().is_some_and(|r|
                    r.id == wanted && r.phase == mood::Phase::Failed) {
                    return self.start_tuned_wave();
                }
            }
            Message::WaveApply => {
                if !matches!(self.dialog,Some(Dialog::WaveTune)){return Task::none();}
                let mood_changed=self.wave_mix.point!=self.mood_draft;
                let changed=mood_changed || self.wave_draft!=self.wave_tuning || self.wave_genre!=self.genre_draft;
                if mood_changed {
                    self.wave_mix=mood::Tuning {point:self.mood_draft,..Default::default()};
                    self.local_moods=Default::default();
                }
                self.wave_tuning=self.wave_draft;
                self.wave_genre=self.genre_draft.clone();
                self.dialog=None;
                if changed {
                    self.save_settings();
                    mood::save(&self.wave_genre);
                }
                return self.start_tuned_wave();
            }
            Message::LyricsToggle => {
                if self.player_full {
                    self.full_lyrics = !self.full_lyrics;
                    return Task::none();
                }
                // Как у Tune Client: текст сперва уходит вниз и тает, потом закрывается.
                if self.section == Section::Lyrics {
                    if let Some(level) = self.lyrics_closing.take() {
                        self.page_veil = (level * level).cbrt();
                    } else {
                        self.lyrics_closing = Some(self.page_veil.powf(1.5));
                    }
                    return Task::none();
                }
                return self.handle(Message::Open(Section::Lyrics));
            }
            Message::ManualLyrics(revision, action) => return self.manual_action(revision, action),
            Message::LyricsLoaded(id, sources, revision, result) => {
                if self.lyrics_loading.as_ref() != Some(&id) || sources != self.lyrics_sources || self.manual.revision() != revision {
                    return Task::none();
                }
                self.lyrics_loading = None;
                if self.current_track().is_none_or(|track| track.id != id) {
                    return Task::none();
                }
                self.lyrics_rhythm = None;
                self.speech.reset();
                self.lyrics_line = None;
                self.lyrics_jump = None;
                self.lyrics_seen = 0;
                self.lyrics_told = false;
                return match result {
                    Ok(found) => {
                        self.manual.saved = found.raw;
                        self.manual.failed = false;
                        if let Some(words) = found.lyrics.as_ref().filter(|l| l.synced() && l.lines.iter().any(|(t, _)| t.is_none())) {
                            let duration = self.current_track().map_or(0.0, |t| t.duration.as_secs_f32());
                            self.lyrics_rhythm = rhythm::Guide::from_sync(words, duration);
                        }
                        self.lyrics = Some((id, found.lyrics));
                        self.keyboard_lyrics = None;
                        self.keyboard_last_sync = None;
                        let track = self.current_track().cloned();
                        let playing = self.active && !self.player.as_ref().is_none_or(Player::is_paused);
                        let position = self.player.as_ref().filter(|_| self.active).map_or(Duration::ZERO, Player::position);
                        self.keyboard_sync(track.as_ref(), playing, position);
                        Task::none()
                    }
                    // Текст не главное: хватит надписи, что его нет. Важен только истёкший вход.
                    Err(e) => {
                        self.lyrics = Some((id, None));
                        self.manual.failed = true;
                        if e == api::NEED_LOGIN {
                            self.fail(e)
                        } else {
                            Task::none()
                        }
                    }
                };
            }
            Message::LyricsPulse => return Task::none(),
            Message::Speech(action) => return self.speech_action(action),
            Message::LyricsRhythm(id, action) => {
                use rhythm::Action;
                let Some(track) = self.current_track().filter(|track| track.id == id && self.lyrics_visible()) else {
                    return Task::none();
                };
                let Some((_, Some(lyrics))) = self.lyrics.as_ref().filter(|(known, _)| *known == id) else {
                    return Task::none();
                };
                match action {
                    Action::Start => {
                        self.lyrics_rhythm = rhythm::Guide::new(lyrics, track.duration.as_secs_f32(), track.wave_params.map(|p| p.bpm));
                    }
                    Action::Earlier | Action::Later => {
                        if let Some(guide) = self.lyrics_rhythm.as_mut() {
                            guide.shift(matches!(action, Action::Later));
                        }
                    }
                    Action::Mark(index) => {
                        let time = self.player.as_ref().filter(|_| self.active)
                            .map_or(self.position, Player::position).as_secs_f32();
                        let duration = track.duration.as_secs_f32();
                        let accepted = if let Some(guide) = self.lyrics_rhythm.as_mut() {
                            guide.mark(index, time)
                        } else if let Some(mut guide) = rhythm::Guide::from_sync(lyrics, duration) {
                            let ok = guide.mark(index, time);
                            if ok { self.lyrics_rhythm = Some(guide); }
                            ok
                        } else { false };
                        if !accepted {
                            return self.notify_quick("Проверьте порядок строк и время метки".into());
                        }
                        self.lyrics_jump = None;
                        return self.notify_quick(format!("Строка привязана к {:.1} с", time));
                    }
                    Action::Stop => {
                        self.speech.stop();
                        self.lyrics_rhythm = None;
                    }
                }
                self.lyrics_line = None;
                self.lyrics_jump = None;
                return Task::none();
            }
            Message::LyricsSeek(id, time) => {
                if !self.lyrics_visible() || self.current_track().is_none_or(|t| t.id != id)
                    || self.manual.editing() || !time.is_finite() || !(0.0..86400.0).contains(&time) {
                    return Task::none();
                }
                self.lyrics_jump = Some((Instant::now() + Duration::from_millis(350), time));
                self.seeking = Some(time);
                return self.handle(Message::SeekDone);
            }
            Message::WheelLoaded(key, result) => {
                if self.wheel_key.as_ref() != Some(&key) {
                    return Task::none();
                }
                match result {
                    Ok((id, items)) => {
                        // Подсказки на экране сразу видны: о них Яндекс узнает со следующим колесом.
                        for (position, item) in items.iter().enumerate().take(WHEEL_SEEN) {
                            self.wheel_feedbacks.push(api::wheel_feedback(&id, "VIEW", item, position));
                        }
                        // У каждой подсказки две обложки: чёткая и размытая для краёв полосы.
                        let jobs = items.iter().filter_map(|item| item.cover.clone().map(|uri| (item.id.clone(), uri))).flat_map(|(id, uri)| [(format!("{WHEEL_COVER}{id}"), uri.clone()), (format!("{WHEEL_BLUR}{id}"), uri)]).collect();
                        // Ближней встаёт играющая волна, иначе первая подсказка.
                        let start = items.iter().position(|item| self.wave_queue && matches!(&item.action, api::WheelAction::Wave(seeds) if *seeds == self.wave_base)).unwrap_or(0) as f32;
                        self.wheel_turn = start;
                        self.wheel_target = start;
                        self.wheel = Some((id, items));
                        if !self.wheel_ready() { self.show_wheel(false); }
                        if matches!(self.preview, Some(Preview::WaveWheelHalf)) {
                            self.wheel_open = true;
                            self.wheel_reveal = 0.5;
                        }
                        if matches!(self.preview, Some(Preview::WaveWheel)) {
                            self.preview = None;
                            self.wheel_open = true;
                            self.wheel_reveal = 1.0;
                        }
                        return self.fetch_cover_jobs(jobs, "200x200");
                    }
                    Err(e) => {
                        eprintln!("колесо волны: {e}");
                        self.wheel_key = None;
                    }
                }
            }
            Message::VibeRoomsLoaded(result) => match result {
                Ok(rooms) => {
                    let jobs = rooms.iter().filter_map(|room| Some((format!("{VIBE_COVER}{}", room.id), room.cover.clone()?))).collect();
                    self.vibe_rooms = rooms;
                    return self.fetch_cover_jobs(jobs, "200x200");
                }
                Err(e) => eprintln!("волны на двоих: {e}"),
            },
            Message::VibeCreate => {
                let Some(token) = self.token() else { return Task::none() };
                if self.vibe_busy {
                    return Task::none();
                }
                self.vibe_busy = true;
                return Task::perform(background(move || api::vibe_room_create(&token)), Message::VibeCreated);
            }
            Message::VibeCreated(result) => {
                self.vibe_busy = false;
                return match result {
                    Ok(room) => {
                        let link = room.link();
                        self.vibe_rooms.retain(|known| known.id != room.id);
                        self.vibe_rooms.insert(0, room);
                        self.update(Message::VibeCopy(link))
                    }
                    Err(e) => self.notify(e),
                };
            }
            Message::VibeInvite(result) => {
                return match result {
                    Ok(room) => {
                        // Своя волна или та, где уже участвуешь, — просто открыть её.
                        let mine = room.owner_uid.is_some() && room.owner_uid == self.uid;
                        let known = self.vibe_rooms.iter().any(|known| known.id == room.id);
                        let kind = if mine || known { VibeDialog::Room(room) } else { VibeDialog::Invite(room) };
                        self.update(Message::DialogOpen(Dialog::Vibe(kind)))
                    }
                    Err(e) => self.notify(e),
                };
            }
            Message::VibeJoin(id) => {
                let Some(token) = self.token() else { return Task::none() };
                self.vibe_busy = true;
                return Task::perform(background(move || api::vibe_room_enter(&id, &token)), Message::VibeJoined);
            }
            Message::VibeJoined(result) => {
                self.vibe_busy = false;
                return match result {
                    Ok(room) => {
                        self.vibe_rooms.retain(|known| known.id != room.id);
                        self.vibe_rooms.insert(0, room.clone());
                        let cover = room.cover.clone().map(|uri| vec![(format!("{VIBE_COVER}{}", room.id), uri)]).unwrap_or_default();
                        Task::batch([self.fetch_cover_jobs(cover, "200x200"), self.update(Message::VibeListen(room))])
                    }
                    Err(e) => self.notify(e),
                };
            }
            Message::VibeListen(room) => {
                self.dialog = None;
                if room.seeds.is_empty() {
                    return self.update(Message::DialogOpen(Dialog::Vibe(VibeDialog::Room(room))));
                }
                return self.update(Message::WaveStartSeeds(room.seeds, Some(room.name)));
            }
            Message::VibeCopy(link) => {
                self.dialog = None;
                return Task::batch([iced::clipboard::write(link), self.notify("Ссылка на Мою волну на двоих скопирована".to_string())]);
            }
            Message::VibeExit(id) => {
                let Some(token) = self.token() else { return Task::none() };
                self.vibe_busy = true;
                let room = id.clone();
                return Task::perform(background(move || api::vibe_room_exit(&room, &token)), move |r| Message::VibeExited(id.clone(), r));
            }
            Message::VibeExited(id, result) => {
                self.vibe_busy = false;
                return match result {
                    Ok(()) => {
                        self.vibe_rooms.retain(|room| room.id != id);
                        self.dialog = None;
                        self.notify("Вы вышли из Моей волны на двоих".to_string())
                    }
                    Err(e) => self.notify(e),
                };
            }
            Message::WheelSpin(step) => {
                if step != 0.0 {
                    self.wheel_target = self.wheel_target.round() + step;
                }
            }
            Message::WheelShow(open) => {
                self.show_wheel(open);
                if open {
                    self.station_query.clear();
                    self.station_group=0;
                    if !self.station_loaded {
                        if let Some(token)=self.token() {
                            let owner=self.uid.clone();
                            return Task::perform(background(move || api::stations(&token)),move |items|Message::StationsLoaded(owner.clone(),items));
                        }
                    }
                }
            }
            Message::StationsLoaded(owner,items) => {
                if owner==self.uid {
                    self.station_loaded=items.iter().any(|s|s.group==3);
                    self.station_list=items;
                }
            }
            Message::StationPlay(seed,title) => {
                self.show_wheel(false);
                let mut seeds=Vec::new();
                if seed.starts_with("activity:"){seeds.push(api::MY_WAVE.into());}
                seeds.push(seed);
                return Task::batch([self.update(Message::WaveStartSeeds(seeds,Some(title))),
                    operation::snap_to(Id::new(WAVE_SCROLL),scrollable::RelativeOffset::START)]);
            }
            Message::StationQuery(query) => {
                self.station_query=query;
                return operation::snap_to(Id::new("wave-stations"),scrollable::RelativeOffset::START);
            }
            Message::StationGroup(group) => {
                self.station_group=group;
                return operation::snap_to(Id::new("wave-stations"),scrollable::RelativeOffset::START);
            }
            Message::WheelScroll(lines) => {
                // Сменилось направление — накопленное в другую сторону забывается.
                if lines * self.wheel_scroll < 0.0 {
                    self.wheel_scroll = 0.0;
                }
                self.wheel_scroll += lines;
                let steps = self.wheel_scroll.trunc();
                if steps != 0.0 {
                    self.wheel_scroll -= steps;
                    // Колесо может убежать вперёд от того, что видно, но не бесконечно.
                    let ahead = (self.wheel_target.round() + steps - self.wheel_turn).clamp(-WHEEL_RUN, WHEEL_RUN);
                    self.wheel_target = (self.wheel_turn + ahead).round();
                }
            }
            Message::SaveFlac(track) | Message::SaveToFile(track) => {
                self.menu = None;
                let Some(token) = self.token() else { return Task::none() };
                let quality = if save_flac { "flac-only" } else { self.playback_quality().code() };
                let title = track.title.clone();
                let notice = self.notify_quick(format!("Скачиваем «{title}» в «Загрузки»"));
                let offer=self.menu_offer.take().filter(|o|o.valid(&track.id,quality));
                let save = Task::perform(background(move || match offer {Some(o)=>o.save(&track), None=>export::save(&track, quality, &token)}), move |result| Message::FileSaved(title.clone(), result));
                return Task::batch([notice, save]);
            }
            Message::FileSaved(title, result) => match result {
                Ok(path) => {
                    let task = self.notify(format!("«{title}» сохранён в «Загрузки»"));
                    self.notice_action = Some(("Показать".to_string(), Box::new(Message::RevealFile(path))));
                    return task;
                }
                Err(e) => return self.notify(format!("Не удалось скачать «{title}»: {e}")),
            },
            Message::RevealFile(path) => {
                // Explorer не понимает «/select,путь» целиком в кавычках, как их ставит Rust для
                // пути с пробелами, и открывает «Документы»: кавычки только вокруг пути.
                #[cfg(target_os="linux")]
                if let Some(dir) = path.parent(){ linux::reveal(dir); }
                #[cfg(windows)]
                use std::os::windows::process::CommandExt;
                #[cfg(windows)]
                let _ = std::process::Command::new("explorer").raw_arg(format!("/select,\"{}\"", path.display())).spawn();
            }
            Message::RestoredInWaveToggle => {
                self.restored_in_wave = !self.restored_in_wave;
                self.save_settings();
            }
            Message::RestoredWave(result) => match result {
                Ok(tracks) => {
                    self.restored_wave = tracks;
                    // Список пришёл, когда поиск уже показан: удалённые встают в его начало.
                    if self.section == Section::Search && self.searched {
                        let found = self.found.clone();
                        return self.search_show(found);
                    }
                }
                Err(e) => {
                    api::log(&format!("Удалённые треки для волны: {e}"));
                    // Повтор через час, а не через сутки.
                    self.restored_at = Instant::now().checked_sub(RESTORED_TTL - Duration::from_secs(3600));
                }
            },
            Message::OwnInWaveToggle => {
                self.own_in_wave = !self.own_in_wave;
                self.save_settings();
            }
            Message::OwnWave(result) => match result {
                Ok(tracks) => {
                    self.own_wave = tracks.into_iter().filter(|track| !track.unavailable).collect();
                    if let Some(token) = self.token() {
                        let need_profile: Vec<String> = self
                            .own_wave
                            .iter()
                            .filter(|track| audio_profile::get(&track.id).is_none())
                            .map(|track| track.id.clone())
                            .collect();
                        if self.traffic.cap().is_none() {audio_profile::ensure_analyzed(need_profile, token);}
                    }
                }
                Err(e) => api::log(&format!("Свои треки для волны: {e}")),
            },
            Message::UncensorToggle => {
                self.uncensor = !self.uncensor;
                uncensor::set_enabled(self.uncensor);
                self.search_cache.clear();
                self.save_settings();
                return Task::batch([self.sync_download_replacements(),self.source_changed()]);
            }
            Message::CatalogToggle => {
                self.catalog = !self.catalog;
                uncensor::set_catalog_enabled(self.catalog);
                self.search_cache.clear();
                self.save_settings();
                let pins = self.token().map_or(Task::none(), |token| Task::perform(background(move || api::pins(&token)), Message::PinsLoaded));
                return Task::batch([self.liked_pages_load(), self.playlists_load(), pins, self.sync_catalog_and_downloads(), self.source_changed()]);
            }
            Message::KeepTrackToggle => {
                self.keep_track = !self.keep_track;
                self.save_settings();
            }
            Message::DiscordSet(prefs) => {
                discord::save(&prefs);
                if let Some(handle) = &self.discord {
                    handle.configure(&prefs);
                }
                self.discord_prefs = prefs;
                // Новые настройки — статус собирается заново.
                self.discord_sent = None;
            }
            Message::KeyboardSet(prefs) => {
                keylight::save(&prefs);
                if let Some(handle) = &self.keyboard {
                    handle.set_prefs(prefs.clone());
                }
                self.keyboard_prefs = prefs;
                self.keyboard_last_sync = None;
                return self.lyrics_sync();
            }
            Message::KeyboardOpenRgbAddr(addr) => {
                self.keyboard_prefs.openrgb_addr = addr;
                keylight::save(&self.keyboard_prefs);
                if let Some(handle) = &self.keyboard {
                    handle.set_prefs(self.keyboard_prefs.clone());
                }
            }
            Message::KeyboardReconnect => {
                if let Some(handle) = &self.keyboard {
                    handle.reconnect();
                }
            }
            Message::WindowPrefSet(prefs) => {
                if prefs.autostart != self.window_prefs.autostart {
                    if let Err(e) = set_autostart(prefs.autostart) {
                        return self.notify(e);
                    }
                }
                if prefs.yandex_links != self.window_prefs.yandex_links {
                    if let Err(e) = protocol::set_yandex(prefs.yandex_links) {
                        return self.notify(e);
                    }
                }
                self.window_prefs = prefs;
                self.save_settings();
            }
            Message::SettingsQuery(query) => {
                self.settings_find = settings_find::Find::new(query,self.studio.unlocked());
                self.list_offset = 0.;
                return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
            }
            Message::FocusSettingsSearch => {
                if self.section == Section::Settings && !self.player_full && self.dialog.is_none() {
                    return operation::focus(Id::new(settings_find::FIELD));
                }
            }
            Message::SettingJump(hit) => return self.settings_jump(hit),
            Message::SettingOffset(hit, y) => {
                if self.settings_find.selected == Some(hit) && matches!(self.section, Section::Settings | Section::Customize) {
                    self.list_offset = y;
                    return operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0., y });
                }
            }
            Message::SettingInfo(name) => {
                self.settings_find.help = (self.settings_find.help != Some(name)).then_some(name);
            }
            Message::SettingsTabSet(tab) => {
                if !self.lite && self.settings_tab != tab { self.area_veil = 1.; }
                self.settings_find = Default::default();
                self.settings_tab = tab;
                self.list_offset = 0.0;
                return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
            }
            Message::WheelToggle => {
                self.wheel_on = !self.wheel_on;
                self.show_wheel(false);
                self.save_settings();
                self.wheel_key = None;
                return self.wheel_load();
            }
            Message::WheelPick(at) => {
                let Some((id, item)) = self.wheel.as_ref().and_then(|(id, items)| Some((id.clone(), items.get(at)?.clone()))) else { return Task::none() };
                self.wheel_feedbacks.push(api::wheel_feedback(&id, "CLICK", &item, at));
                self.show_wheel(false);
                return match item.action {
                    api::WheelAction::Wave(seeds) => Task::batch([
                        self.update(Message::WaveStartSeeds(seeds, Some(item.title))),
                        operation::snap_to(Id::new(WAVE_SCROLL), scrollable::RelativeOffset::START),
                    ]),
                    api::WheelAction::Album(album) => self.update(Message::AlbumOpen(album, item.title)),
                    api::WheelAction::WaveForTwo => {
                        let feedbacks = std::mem::take(&mut self.wheel_feedbacks);
                        if let Some(token) = self.token() {
                            std::thread::spawn(move || {
                                let _ = api::wheel_feedbacks(&feedbacks, &token);
                            });
                        }
                        self.update(Message::DialogOpen(Dialog::Vibe(VibeDialog::Promo)))
                    }
                    // Подсказка, которая ничего не включает: отзывы уходят сразу, как у оригинала.
                    api::WheelAction::Setting => {
                        let feedbacks = std::mem::take(&mut self.wheel_feedbacks);
                        if let Some(token) = self.token() {
                            std::thread::spawn(move || {
                                let _ = api::wheel_feedbacks(&feedbacks, &token);
                            });
                        }
                        self.update(Message::DialogOpen(Dialog::WaveTune))
                    }
                };
            }
            Message::WordsLoaded(..) if !self.words_on => return Task::none(),
            Message::WordsLoaded(asked, result) => match result {
                Ok(cards) => {
                    self.words.extend(cards);
                    if matches!(self.preview, Some(Preview::WaveWords)) {
                        if let Some(at) = self.queue.iter().position(|track| self.words.contains_key(&track.id)) {
                            self.preview = None;
                            self.current = Some(at);
                            return self.update(Message::WordOpen(self.queue[at].id.clone()));
                        }
                    }
                }
                // Не загрузились — спросим ещё раз со следующей порцией волны.
                Err(e) => {
                    eprintln!("слова в волне: {e}");
                    for id in asked {
                        self.words_asked.remove(&id);
                    }
                }
            },
            Message::WordOpen(track) => {
                let Some(card) = self.words.get(&track).cloned() else { return Task::none() };
                // Повторное нажатие сворачивает плавно: рассказ убирается, когда карточка сожмётся.
                if self.word_open.as_ref().is_some_and(|(id, _)| *id == card.id) {
                    self.word_shut = !self.word_shut;
                    return Task::none();
                }
                self.word_shut = false;
                self.word_grow = 0.0;
                if let Some(big) = self.word_bigs.get(&card.id).cloned() {
                    self.word_open = Some((card.id.clone(), Some(big)));
                    return Task::none();
                }
                let (Some(big), Some(token)) = (card.big.clone(), self.token()) else { return Task::none() };
                self.word_open = Some((card.id.clone(), None));
                if !self.words_viewed_big.iter().any(|(id, _)| *id == card.id) {
                    self.words_viewed_big.push((card.id.clone(), vec![big.clone()]));
                }
                let id = card.id;
                return Task::perform(background({
                    let id = id.clone();
                    move || api::words_big(&big, &track, &id, &token)
                }), move |r| Message::WordBigLoaded(id.clone(), r));
            }
            Message::WordBigLoaded(card, result) => {
                if self.word_open.as_ref().is_some_and(|(id, _)| *id == card) {
                    match result {
                        Ok(big) => {
                            self.word_bigs.insert(card.clone(), big.clone());
                            self.word_open = Some((card, Some(big)));
                        }
                        Err(e) => {
                            self.word_open = None;
                            return self.fail(e);
                        }
                    }
                }
            }
            Message::WordRate(track, state) => {
                let Some(token) = self.token() else { return Task::none() };
                let Some(card) = self.words.get_mut(&track) else { return Task::none() };
                // Повторное нажатие снимает оценку.
                let state = if card.feedback == state { "neutral" } else { state };
                let before = std::mem::replace(&mut card.feedback, state.to_string());
                let id = card.id.clone();
                let note = match state {
                    "like" => self.notify("Спасибо за оценку".to_string()),
                    "dislike" => self.notify("Спасибо, что помогаете мне стать лучше".to_string()),
                    _ => Task::none(),
                };
                let send = Task::perform(background(move || api::words_feedback(&id, state, &token)), move |r| Message::WordRated(track.clone(), before.clone(), r));
                return Task::batch([note, send]);
            }
            Message::WordRated(track, before, result) => {
                if let Err(e) = result {
                    if let Some(card) = self.words.get_mut(&track) {
                        card.feedback = before;
                    }
                    return self.fail(e);
                }
            }
            Message::SearchWaveRetry(generation) => {
                if self.play_id == generation && matches!(self.queue_from, QueueFrom::Search) && !self.wave_loading {
                    if let Some(song)=self.current_track().cloned() {
                        if let Some(seed)=AfterTrack::search_seed(&song) {
                            let title=wave_label(&seed,&song.title);
                            let wave=self.wave_load(vec![seed],Some(title),true);
                            if let Some(after)=&mut self.after_track {after.search=true;}
                            return wave;
                        }
                    }
                }
            }
            Message::WaveStartSeeds(seeds, title) => {
                if self.section != Section::Wave {
                    self.remember();
                    self.section = Section::Wave;
                }
                return self.wave_load(seeds, title, true);
            }
            Message::WaveStarted(request, ..) if request != self.wave_wanted || !self.wave_loading => {}
            Message::WaveStarted(request, autoplay, seeds, title, result) => {
                self.wave_loading = false;
                if let Some(mut after) = self.after_track.take() {
                    let Some(index) = self.current.filter(|&i| self.queue.get(i).is_some_and(|t| t.id == after.id)) else {
                        return Task::none();
                    };
                    let outcome = result.and_then(|(base, mut wave, _)| {
                        after.filter(&mut wave.tracks);
                        if wave.tracks.is_empty() { Err("Нет новых рекомендаций по этому треку".to_owned()) }
                        else { Ok((base, wave)) }
                    });
                    match outcome {
                        Err(error) => {
                            let retry_generation=self.play_id;
                            let fallback = if after.phase == WaveBoundary::Finished {
                                if self.active_repeat() == Repeat::One { self.play(index) }
                                else if let Some(next) = self.next_index() { self.play(next) }
                                else { self.continue_album(false) }
                            } else { Task::none() };
                            let retry=if after.search {Message::SearchWaveRetry(retry_generation)}
                                else {Message::WaveStartSeeds(seeds, title)};
                            return Task::batch([fallback, self.fail_retry(error, retry)]);
                        }
                        Ok((base, wave)) => {
                            self.wave = None;
                            self.wave_pending = (!wave.session.is_empty()).then_some(wave.session);
                            self.wave_repelled_artists.borrow_mut().clear();
                            self.wave_repelled_genres.borrow_mut().clear();
                            self.wave_fetching = false;
                            self.wave_return = None;
                            self.wave_repeat = after.search && self.active_repeat() == Repeat::One;
                            self.wave_queue = true;
                            self.wave_title = title;
                            self.wave_base = base;
                            self.queue_title = None;
                            self.queue_from = QueueFrom::Unknown;
                            self.queue_order = Default::default();
                            after.merge(&mut self.queue, index, wave.tracks);
                            self.prune_covers();
                            self.save_session();
                            match after.phase {
                                WaveBoundary::Finished if self.wave_repeat => return self.play(index),
                                WaveBoundary::Finished => return self.play(index + 1),
                                WaveBoundary::Skip => return self.handle(Message::Next),
                                _ => {
                                    after.phase = WaveBoundary::Ready;
                                    self.after_track = Some(after);
                                    self.preload_next();
                                    return self.fetch_wave_covers(&self.queue[index + 1..]);
                                }
                            }
                        }
                    }
                }
                let album = self.album_request.take();
                if let Some(request) = &album {
                    if self.album_end(request.manual).as_ref() != Some(request) { return Task::none(); }
                }
                let tuned = self.wave_request.as_ref().is_some_and(|r| r.is_pending(request));
                let result = if tuned {
                    let playable = result.and_then(|(base, mut wave, asked)| {
                        smart_wave::filter(&mut wave.tracks);
                        if wave.tracks.is_empty() { Err("Пока нет доступных треков".to_owned()) }
                        else { Ok((base, wave, asked)) }
                    });
                    match playable {
                        Ok(page) => Ok(page),
                        Err(error) if error == NEED_LOGIN => return self.fail(error),
                        Err(error) => {
                            if api::network_error(&error) { self.offline = true; }
                            match (self.local_wave(), self.wave_request.as_ref()) {
                                (Some(local), Some(r)) => Ok((seeds.clone(), local, r.asked.clone())),
                                _ => {
                                    if let Some(r) = &mut self.wave_request { r.phase = mood::Phase::Failed; }
                                    return self.fail_retry(error, Message::WaveRetry(request));
                                }
                            }
                        }
                    }
                } else { result };
                match result {
                    Ok((_, wave, _)) if autoplay && wave.tracks.is_empty() => {
                        return self.notify("Для этой волны у Яндекса нет треков".to_string());
                    }
                    // Пока грузилась фоновая волна, пользователь мог включить свой список.
                    Ok(_) if !autoplay && self.current.is_some() && !matches!(self.preview, Some(Preview::Wave | Preview::WaveSeek | Preview::WaveSeeded | Preview::Lyrics | Preview::LyricsFull | Preview::LyricsOf(..) | Preview::WaveWords | Preview::WaveWheel | Preview::WaveWheelHalf)) => {}
                    Ok((resolved, wave, asked)) => {
                        if album.as_ref().is_some_and(|request| request.manual) && self.active {
                            self.skip_feedback();
                            self.change_reason = Some("skip");
                        }
                        if album.is_some() && self.repeat == Repeat::One {
                            self.repeat = Repeat::Off;
                            self.save_settings();
                        }
                        if autoplay {
                            self.progress_save(false);
                            self.listen_finish();
                            // Even the same song at index zero is a new selection.
                            // A pending paused restart, seek or DJ handoff belongs to the old list.
                            self.restart = None;
                            self.resume = None;
                            self.resume_for = None;
                            self.resume_seek = None;
                            self.cross_plan = None;
                            self.starting_paused = false;
                            self.failures = 0;
                            if matches!(self.dialog, Some(Dialog::SourceChoice(..))) { self.dialog = None; }
                        }
                        if let Some(p) = &self.player {
                            self.play_id = p.stop();
                        }
                        self.seeks = crossfade::Seeks::default();
                        self.active = false;
                        self.starting = false;
                        self.wave = None;
                        let local = wave.session.is_empty();
                        self.wave_pending = (!local).then_some(wave.session);
                        self.wave_repelled_artists.borrow_mut().clear();
                        self.wave_repelled_genres.borrow_mut().clear();
                        self.queue_title = None;
                        self.queue_from = QueueFrom::Unknown;
                        self.wave_title = title;
                        self.wave_base = resolved;
                        self.queue = wave.tracks;
                        // Apply can run while a request is in flight. Its old seed must
                        // not consume a new mood or get cached under the new filters.
                        let matches_tuning=asked == self.wave_asked(&self.wave_base,self.wave_mix.sessions);
                        if self.wave_base == [api::MY_WAVE] {
                            let selection = self.wave_request.get_or_insert_with(||
                                mood::Request::new(request, &asked, self.wave_mix.point, &self.station_list));
                            selection.phase = if local { mood::Phase::Local }
                                else if wave.approximate { mood::Phase::Approximate } else { mood::Phase::Ready };
                            let point = selection.point;
                            if matches_tuning { self.commit_mood_session(); }
                            if !tuned { smart_wave::filter(&mut self.queue); }
                            smart_wave::sort(&mut self.queue,&self.liked_set,None,&self.calibration.saved,
                                point,&mut self.local_moods);
                            api::rank_wave_match(&mut self.queue, &asked, &self.liked_set);
                            if self.dj && !self.studio.pure { dj::rank(&mut self.queue, None); }
                            taste::mark_played(&self.wave_base, self.queue.iter().filter(|t| t.ugc));
                        }
                        self.wave_repeat = false;
                        self.wave_queue = true;
                        if matches_tuning { self.begin_wave_return(); } else { self.wave_return=None; }
                        self.queue_order = Default::default();
                        self.wave_fetching = false;
                        self.current = Some(0).filter(|_| !self.queue.is_empty());
                        self.prune_covers();
                        // Autoplay gets the visible cover from visible_covers(). Don't
                        // launch a whole batch of downloads before resolving the audio.
                        let covers = if autoplay { Task::none() } else { self.fetch_wave_covers(&self.queue) };
                        if matches!(self.preview, Some(Preview::WaveSeek)) {
                            self.seeking = Some(5.0);
                        }
                        if matches!(self.preview, Some(Preview::Lyrics | Preview::LyricsFull)) {
                            self.section = Section::Lyrics;
                            self.current = self.queue.iter().position(|track| track.lyrics).or(self.current);
                            self.position = Duration::from_secs(60);
                            if matches!(self.preview, Some(Preview::LyricsFull)) {
                                self.preview = None;
                                return Task::batch([covers, Task::done(Message::FullToggle)]);
                            }
                        }
                        // Текст из LRCLIB и NetEase — у трека без текста Яндекса; или начало трека.
                        if let Some(Preview::LyricsOf(external, seconds)) = self.preview {
                            self.section = Section::Lyrics;
                            self.current = self.queue.iter().position(|track| track.lyrics != external).or(self.current);
                            self.position = Duration::from_secs(seconds);
                        }
                        if matches!(self.preview, Some(Preview::Wave | Preview::WaveSeek | Preview::WaveSeeded | Preview::Lyrics | Preview::LyricsOf(..))) {
                            self.preview = None;
                        }
                        if autoplay {
                            return self.play(0);
                        }
                        return Task::batch([covers, self.words_load(0), self.wheel_load()]);
                    }
                    Err(e) => return self.fail_retry(e, Message::WaveStartSeeds(seeds, title)),
                }
            }
            Message::WaveMore(session, _) if self.wave.as_ref() != Some(&session) => {}
            Message::WaveMore(_, result) => {
                self.wave_fetching = false;
                match result {
                    Ok(tracks) if self.wave.is_some() => {
                        let ids: HashSet<_> = self.queue.iter().map(|t| t.id.as_str()).collect();
                        let mut fresh: Vec<Track> = tracks.into_iter().filter(|t| !ids.contains(t.id.as_str())).collect();
                        // Удалённый трек по вкусу, иначе иногда — свой.
                        let extra = self.restored_pick(&fresh).or_else(|| self.own_wave_pick(&fresh));
                        let personal = self.wave_base == [api::MY_WAVE];
                        if personal {
                            let asked = self.wave_asked(&self.wave_base, self.local_moods);
                            smart_wave::sort(&mut fresh,&self.liked_set,self.queue.last(),&self.calibration.saved,
                                self.wave_mix.point,&mut self.local_moods);
                            api::rank_wave_match(&mut fresh, &asked, &self.liked_set);
                        }
                        if personal && self.dj && !self.studio.pure {
                            dj::rank(&mut fresh, extra.as_ref().or_else(|| self.queue.last()));
                        }
                        taste::mark_played(&self.wave_base, extra.iter().chain(fresh.iter().filter(|t| personal && t.ugc)));
                        if personal {
                            if let Some(state) = &mut self.wave_return { state.extend(&fresh); }
                        }
                        if let Some(track) = extra {
                            fresh.insert(0, track);
                        }
                        if personal {smart_wave::filter(&mut fresh);}
                        let task = self.fetch_wave_covers(&fresh);
                        self.queue.extend(fresh);
                        if self.wave_queue && self.active_shuffle() {
                            self.queue_order.wave_order(&mut self.queue,self.current.unwrap_or(0),true,random_seed());
                        }
                        return Task::batch([task, self.words_load(self.current.unwrap_or(0))]);
                    }
                    Ok(_) => {}
                    Err(e) => return self.fail(e),
                }
            }
            Message::FilterPlaylists(filter) => {
                if self.playlist_filter != filter {
                    self.playlist_filter = filter;
                    if self.section == Section::Playlists {
                        return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
                    }
                }
            }
            Message::PlaylistsLoaded(account, result) => {
                if self.uid.as_deref() != Some(account.as_str()) { return Task::none(); }
                self.playlists_loading = false;
                match result {
                    Ok(playlists) => {
                        (self.playlists, self.playlist_links) = playlists.into_iter().partition(|p| p.owner == account);
                        self.merge_playlist_likes();
                        let jobs = self.playlists.iter().chain(&self.playlist_links)
                            .filter_map(|p| Some((playlist_cover_key(p), p.cover.clone()?))).collect();
                        let covers = self.fetch_cover_jobs(jobs, "200x200");
                        let sync_refresh = if uncensor::remote_sync_generation() != self.remote_sync_gen {
                            self.refresh_catalog_library(false)
                        } else {
                            Task::none()
                        };
                        if matches!(self.preview, Some(Preview::Playlists)) {
                            self.preview = None;
                        }
                        if matches!(self.preview, Some(Preview::PageMenu)) {
                            let at = self.playlists.iter().position(|p| p.title == "Загруженное").unwrap_or(0);
                            return Task::batch([covers, sync_refresh, self.update(Message::PlaylistOpen(at))]);
                        }
                        if matches!(self.preview, Some(Preview::Playlist | Preview::PlaylistHome)) {
                            return Task::batch([covers, sync_refresh, self.update(Message::PlaylistOpen(0))]);
                        }
                        return Task::batch([covers, sync_refresh]);
                    }
                    Err(e) => return self.fail_retry(e, Message::Open(self.section)),
                }
            }
            Message::PlaylistOpen(index) => {
                if let Some(playlist) = self.playlists.get(index).cloned() {
                    return self.open_list(playlist);
                }
            }
            Message::LinkTrack(request, id, result) => match result {
                _ if request != self.link_request || self.uid.is_none() => return Task::none(),
                Ok(Some(track)) => return self.show_linked_track(track),
                Ok(None) => return self.fail("Этот трек недоступен".to_string()),
                Err(e) => {
                    if e == NEED_LOGIN {
                        self.pending_link = Some(api::Link::Track(id));
                        return self.fail(e);
                    }
                    return self.fail_retry(e, Message::LinkFromOutside(format!("asis://track/{id}")));
                }
            },
            Message::LinkPlaylist(request, _) if request != self.link_request || self.uid.is_none() => return Task::none(),
            Message::LinkPlaylist(_, result) => match result {
                Ok(list) => return self.open_list(list),
                Err(e) => return self.fail(e),
            },
            Message::SimilarLoaded(kind, result) => {
                if self.playlist.as_ref().is_some_and(|list| list.kind == kind) {
                    // Похожее не главное на странице: если не пришло, просто его не показываем.
                    self.similar = result.unwrap_or_default();
                    self.similar.truncate(SIMILAR_LIMIT);
                    if std::mem::take(&mut self.preview_end) {
                        return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset { x: 0.0, y: 1.0 });
                    }
                }
            }
            Message::PlaylistLoaded(kind, result) => {
                // Пока грузился, могли открыть другой.
                if self.playlist.as_ref().is_none_or(|p| p.kind != kind) {
                    return Task::none();
                }
                match result {
                    Ok(tracks) => {
                        self.playlist_tracks = tracks;
                        self.songs.attach_all(&self.playlist, &mut self.playlist_tracks);
                        if let Some(track) = self.linked_track.as_ref().filter(|t| t.album.as_ref() == Some(&kind)) {
                            let offset = self.album.as_ref().filter(|a| a.id == kind)
                                .and_then(|a| linked_track_offset(&track.id, &self.playlist_tracks, &a.volumes));
                            if offset.is_none() {
                                return self.linked_single(track.clone());
                            }
                            self.scroll_wait = offset;
                        }
                        if let Some(playlist) = &mut self.playlist {
                            playlist.count = self.playlist_tracks.len() as u64;
                        }
                        let preview = self.preview.take();
                        if matches!(preview, Some(Preview::Playlist | Preview::PlaylistHome)) {
                            self.queue = self.playlist_tracks.clone();
                            self.current = Some(0).filter(|_| !self.queue.is_empty());
                        }
                        if matches!(preview, Some(Preview::PageMenu)) {
                            self.page_menu = Some((560.0, 175.0));
                        }
                        if matches!(preview, Some(Preview::PlaylistHome)) {
                            self.queue_title = self.playlist.as_ref().map(|p| p.title.clone());
                            self.section = Section::Wave;
                        }
                        if let Some(list) = self.playlist.clone().filter(|list| list.source == Source::Playlist) {
                            let ids = self.playlist_tracks.iter().map(|track| track.id.clone()).collect();
                            return self.chips_load(format!("{}:{}", list.owner, list.kind), ids);
                        }
                    }
                    Err(e) => return self.fail_retry(e, Message::ListReload),
                }
            }
            Message::MenuOpen(track) => {
                let (x, y) = *CURSOR.lock().unwrap();
                self.queue_menu_index = None;
                self.menu = Some((track, x, y));
                self.menu_artists = false;
                self.menu_lists = false;
                self.menu_offer=None;
                if let (false,Some(token),Some((track,_,_)))=(self.offline,self.token(),&self.menu) {
                    if !track.unavailable && !personal_song::is_local(&track.id) {
                        let owner=self.uid.clone();
                        let id=track.id.clone();
                        let quality=self.playback_quality().code();
                        return Task::perform(background(move || export::Offer::lookup(id,quality,&token)),move |offer|Message::ExportResolved(owner.clone(),offer));
                    }
                }
            }
            Message::ExportResolved(owner,Some(offer)) if owner==self.uid && self.menu.as_ref().is_some_and(|(t,_,_)|offer.valid(&t.id,self.playback_quality().code()))=>{
                self.menu_offer=Some(offer);
            }
            Message::ExportResolved(..)=>{}
            Message::QueueMenu(index) => {
                let Some(track) = self.queue.get(index).cloned() else { return Task::none() };
                let task = self.handle(Message::MenuOpen(track));
                self.queue_menu_index = Some(index);
                return task;
            }
            Message::MenuAction(action, command) => {
                self.menu_usage.record(action);
                self.save_settings();
                return self.handle(*command);
            }
            Message::FocusMove(forward) => return if forward { operation::focus_next() } else { operation::focus_previous() },
            Message::Enter => {
                let confirmable = !matches!(self.dialog, None | Some(Dialog::OutputProfiles | Dialog::StreamInfo | Dialog::WaveTune | Dialog::Calibration | Dialog::SourceChoice(..) | Dialog::TrackInfo(_) | Dialog::Account | Dialog::Wizard | Dialog::Unsafe(..) | Dialog::Vibe(_) | Dialog::TrackReport(_) | Dialog::ShareTitle(_) | Dialog::Songs | Dialog::Library | Dialog::PersonalUpload(..)));
                if confirmable {
                    return self.handle(Message::DialogConfirm);
                }
            }
            Message::MenuClose => {
                // Esc сначала закрывает меню и окна, потом плеер на всё окно, потом текст песни и очередь.
                if self.menu.is_none() && self.pin_menu.is_none() && self.eq_menu.is_none() && self.page_menu.is_none() && self.dialog.is_none() {
                    if self.player_full && self.full_lyrics {
                        if self.cancel_lyric_edit() { return Task::none(); }
                        return self.handle(Message::LyricsToggle);
                    }
                    if !self.player_full {
                        match self.section {
                            Section::Settings | Section::Customize if self.settings_find.help.is_some() => {
                                self.settings_find.help = None;
                                return Task::none();
                            }
                            Section::Settings if !self.settings_find.query.is_empty() || self.settings_find.selected.is_some() => {
                                return self.handle(Message::SettingsQuery(String::new()));
                            }
                            Section::Lyrics => {
                                if self.cancel_lyric_edit() { return Task::none(); }
                                return self.handle(Message::LyricsToggle);
                            }
                            Section::Queue => return self.handle(Message::QueueToggle),
                            Section::Wave if self.wave_drawer.live => return self.handle(Message::WaveDrawer(false)),
                            Section::Wave if self.wheel_open => return self.handle(Message::WheelShow(false)),
                            _ => {}
                        }
                    }
                    self.player_full = false;
                }
                self.menu = None;
                self.pin_menu = None;
                self.eq_menu = None;
                self.page_menu = None;
                self.dialog = None;
            }
            Message::ArtistPicker(track) => {
                let (x, y) = *CURSOR.lock().unwrap();
                self.menu = Some((track, x, y));
                self.menu_lists = false;
                return self.handle(Message::MenuArtists);
            }
            Message::MenuArtists => {
                self.menu_artists = true;
                let Some((track, _, _)) = self.menu.as_ref() else { return Task::none() };
                if self.offline || track.ugc {
                    return Task::none();
                }
                let Some(token) = self.token() else { return Task::none() };
                let mut seen = HashSet::new();
                let jobs = track.artist_list.iter().filter(|(_, id)| {
                    !id.is_empty() && !self.covers.contains_key(&format!("{ARTIST_COVER}{id}")) && seen.insert(id.clone())
                }).take(8).map(|(_, id)| {
                    let (id, token, track_id) = (id.clone(), token.clone(), track.id.clone());
                    Task::perform(background(move || api::artist_portrait(&id, &token)),
                        move |portrait| Message::ArtistPortrait(track_id.clone(), portrait))
                });
                return Task::batch(jobs);
            }
            Message::ArtistPortrait(track_id, portrait) => {
                if self.menu_artists && !self.offline && self.menu.as_ref().is_some_and(|(t, _, _)| t.id == track_id) {
                    return self.fetch_card_covers(std::iter::empty(), portrait.iter(), &[]);
                }
            }
            Message::MenuLists => {
                self.menu_lists = true;
                if self.playlists.is_empty() {
                    return self.playlists_load();
                }
            }
            Message::DialogOpen(mut dialog) => {
                self.menu = None;
                self.dialog_text = match &mut dialog {
                    Dialog::Rename(list) => list.title.clone(),
                    Dialog::Describe(_) => self.list_meta.as_ref().map_or_else(String::new, |meta| meta.1.clone()),
                    Dialog::EditTrack(track) => track.title.clone(),
                    Dialog::Embed(embed) => embed.width.to_string(),
                    Dialog::TrackReport(report) => self.report_drafts.restore(self.uid.as_deref(),report),
                    _ => String::new(),
                };
                self.dialog_artist = match &dialog {
                    Dialog::EditTrack(track) => track.artists.clone(),
                    Dialog::Embed(embed) => embed.height.to_string(),
                    _ => String::new(),
                };
                if let Dialog::TrackInfo(track) = &dialog {
                    let id = track.id.clone();
                    let Some(token) = self.token().filter(|_| !self.offline && !track.ugc && sharing::public_track_id(&id)) else {
                        self.track_info = Some((id, api::TrackDetails::default()));
                        self.dialog = Some(dialog);
                        return Task::none();
                    };
                    self.track_info = None;
                    self.dialog = Some(dialog);
                    return Task::perform(background({
                        let id = id.clone();
                        move || api::track_details(&id, &token)
                    }), move |r| Message::TrackInfoLoaded(id.clone(), r));
                }
                let focus = !matches!(dialog, Dialog::OutputProfiles | Dialog::StreamInfo | Dialog::Delete(_) | Dialog::RemoveTrack(_) | Dialog::WaveTune | Dialog::Calibration | Dialog::Logout | Dialog::Account | Dialog::ClearDownloads | Dialog::DownloadLikes | Dialog::ShareTitle(_) | Dialog::Songs | Dialog::Library | Dialog::PersonalUpload(..));
                self.dialog = Some(dialog);
                if matches!(self.dialog,Some(Dialog::WaveTune)){
                    self.wave_draft=self.wave_tuning;
                    self.mood_draft=self.wave_mix.point;
                    self.genre_draft=self.wave_genre.clone();
                    self.more_genres=false;
                    if !self.station_loaded {
                        if let Some(token)=self.token(){
                            let owner=self.uid.clone();
                            return Task::perform(background(move || api::stations(&token)),move |items|Message::StationsLoaded(owner.clone(),items));
                        }
                    }
                }
                if focus {
                    return operation::focus(Id::new(DIALOG_INPUT));
                }
            }
            Message::DialogInput(value) => {
                if let Some(Dialog::TrackReport(report))=&self.dialog {
                    let stamp:String=value.chars().take(7).collect();
                    if stamp!=self.dialog_text {
                        self.report_drafts.remember(self.uid.as_deref(),report,&stamp,false);
                        self.dialog_text=stamp;
                    }
                }else{self.dialog_text=value;}
            }
            Message::TrackInfoLoaded(id, result) => {
                if matches!(&self.dialog, Some(Dialog::TrackInfo(track)) if track.id == id) {
                    self.track_info = Some((id, result.unwrap_or_default()));
                }
            }
            Message::TrackInfoOpenPlayer => {
                let Some(Dialog::TrackInfo(track)) = self.dialog.as_ref() else { return Task::none() };
                let selected = track.clone();
                self.dialog = None;
                if self.current_track().is_some_and(|playing| playing.id == selected.id) {
                    if self.player_full { self.full_lyrics = false; return Task::none(); }
                    return self.handle(Message::FullToggle);
                }
                if !Self::is_track_playable(&selected) { return self.notify(UNAVAILABLE.to_string()); }
                self.queue_from = QueueFrom::Unknown;
                return self.play_list(vec![selected], "Трек".into(), 0);
            }
            Message::TrackInfoPlay(index) => {
                let Some((_, details)) = &self.track_info else { return Task::none() };
                let similar = details.similar.clone();
                self.dialog = None;
                self.queue_from = QueueFrom::Unknown;
                return self.play_list(similar, "Похожие треки".to_string(), index);
            }
            Message::MenuLyrics => {
                self.menu = None;
                return self.handle(Message::LyricsToggle);
            }
            Message::DialogConfirm => {
                let (Some(uid), Some(token), Some(dialog)) = (self.uid.clone(), self.token(), self.dialog.clone()) else { return Task::none() };
                let title = self.dialog_text.trim().to_string();
                if title.is_empty() && matches!(dialog, Dialog::Create | Dialog::Rename(_) | Dialog::EditTrack(_)) {
                    return Task::none();
                }
                self.dialog = None;
                return match dialog {
                    Dialog::Songs | Dialog::Library => Task::none(),
                    Dialog::PersonalUpload(owner, paths) => {
                        if uid != owner || self.offline || self.uploading > 0 || paths.is_empty() {
                            return self.notify("Проверьте аккаунт и подключение, затем выберите файлы заново".into());
                        }
                        let count = paths.len();
                        self.uploading += count;
                        Task::perform(background(move || {
                            // Validate the selection before creating anything on the account.
                            for path in &paths { api::personal::open_mp3(path)?; }
                            let list = api::personal::destination(&uid, &token)?;
                            let report = upload_all(&uid, &list.kind, &paths, &token, true);
                            Ok((list, report))
                        }), move |result| Message::PersonalDone(owner.clone(), count, result))
                    }
                    Dialog::Spoof => self.handle(Message::SpoofSave),
                    Dialog::UcPick => {
                        self.dialog = Some(Dialog::UcPick);
                        self.handle(Message::UcPickGo)
                    }
                    Dialog::OutputProfiles | Dialog::StreamInfo | Dialog::WaveTune | Dialog::Calibration | Dialog::SourceChoice(..) | Dialog::TrackInfo(_) | Dialog::Account | Dialog::Wizard | Dialog::Unsafe(..) | Dialog::Vibe(_) | Dialog::News(_) | Dialog::ShareTitle(_) | Dialog::TrackReport(_) => Task::none(),
                    Dialog::Logout => self.handle(Message::Logout),
                    Dialog::ConcertCity => {
                        let _ = (uid, token);
                        // Ничего не нашлось — окно остаётся, чтобы поправить запрос.
                        match self.concert_city_first() {
                            Some(pick) => self.handle(pick),
                            None => {
                                self.dialog = Some(Dialog::ConcertCity);
                                Task::none()
                            }
                        }
                    }
                    Dialog::ClearDownloads => self.handle(Message::DownloadsClear),
                    Dialog::DownloadLikes => self.handle(Message::DownloadLikes),
                    Dialog::Create => Task::perform(background(move || api::create_playlist(&uid, &title, &token)), Message::PlaylistCreated),
                    Dialog::Rename(list) => {
                        let kind = list.kind;
                        let (wanted, name) = (kind.clone(), title.clone());
                        Task::perform(background(move || api::rename_playlist(&uid, &kind, &title, &token)), move |r| Message::PlaylistRenamed(wanted.clone(), name.clone(), r))
                    }
                    Dialog::Describe(list) => {
                        if let Some(meta) = &mut self.list_meta {
                            meta.1 = title.clone();
                        }
                        Task::perform(background(move || api::set_description(&uid, &list.kind, &title, &token)), Message::SimpleSaved)
                    }
                    // Плейлист сразу пропадает из окна, а удаляется на сервере, когда выйдет время отмены.
                    Dialog::Delete(list) => {
                        let at = self.playlists.iter().position(|p| p.kind == list.kind).unwrap_or(0);
                        self.playlists.retain(|p| p.kind != list.kind);
                        let leave = self.playlist.as_ref().is_some_and(|open| open.kind == list.kind) && self.section == Section::Playlists;
                        let notice = self.pending_start(Pending::Playlist(list.clone(), at), format!("Плейлист «{}» удалён", list.title));
                        let back = if leave { self.handle(Message::Back) } else { Task::none() };
                        let _ = (uid, token);
                        Task::batch([notice, back])
                    }
                    Dialog::RemoveTrack(track) => self.handle(Message::TrackRemove(track)),
                    Dialog::Embed(embed) => {
                        let code = embed_code(&embed, &self.dialog_text, &self.dialog_artist);
                        let _ = (uid, token);
                        Task::batch([iced::clipboard::write(code), self.notify("HTML-код скопирован".to_string())])
                    }
                    Dialog::EditTrack(track) => {
                        let artist = self.dialog_artist.trim().to_string();
                        // Новое имя сразу видно во всех списках, где лежит трек.
                        for found in self.playlist_tracks.iter_mut().chain(self.queue.iter_mut()).chain(self.liked.iter_mut()).filter(|t| t.id == track.id) {
                            found.title = title.clone();
                            if !artist.is_empty() {
                                found.artists = artist.clone();
                            }
                        }
                        let _ = uid;
                        Task::perform(background(move || api::change_uploaded(&track.id, &artist, &title, &token)), Message::TrackEdited)
                    }
                };
            }
            Message::PlaylistCreated(Ok(list)) => {
                self.playlists.insert(0, list.clone());
                return self.open_list(list);
            }
            Message::PlaylistRenamed(kind, title, Ok(())) => {
                for list in self.playlists.iter_mut().chain(self.playlist.as_mut()).filter(|list| list.kind == kind) {
                    list.title = title.clone();
                }
            }
            Message::PlaylistDeleted(kind, Ok(())) => {
                self.playlists.retain(|list| list.kind != kind);
                self.history.retain(|place| place.playlist.as_ref().is_none_or(|list| list.kind != kind));
                self.forward.retain(|place| place.playlist.as_ref().is_none_or(|list| list.kind != kind));
                if self.playlist.as_ref().is_some_and(|list| list.kind == kind) {
                    return self.handle(Message::Back);
                }
            }
            Message::PlaylistCreated(Err(e)) | Message::PlaylistRenamed(_, _, Err(e)) | Message::PlaylistDeleted(_, Err(e)) => return self.fail(e),
            Message::TrackAdd(track, list) => {
                self.menu = None;
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                let (kind, title) = (list.kind.clone(), list.title.clone());
                return Task::perform(background(move || api::add_to_playlist(&uid, &list.kind, &track, &token)), move |r| Message::TrackAdded(kind.clone(), title.clone(), r));
            }
            Message::TrackAdded(kind, title, Ok(())) => {
                let notice = self.notify(format!("Трек добавлен в плейлист {title}"));
                self.playlists_loading = false;
                let lists = self.playlists_load();
                let open = match self.playlist.clone().filter(|list| list.kind == kind) {
                    Some(list) => self.load_list(list),
                    None => Task::none(),
                };
                return Task::batch([notice, lists, open]);
            }
            Message::TrackAdded(_, _, Err(e)) | Message::TrackRemoved(Err(e)) => return self.fail(e),
            Message::TrackRemove(track) => {
                self.menu = None;
                let Some(list) = self.playlist.as_mut() else { return Task::none() };
                list.count = list.count.saturating_sub(1);
                let list = list.clone();
                let at = self.playlist_tracks.iter().position(|t| t.id == track.id).unwrap_or(0);
                self.playlist_tracks.retain(|t| t.id != track.id);
                self.filter_tracks.retain(|t| t.id != track.id);
                return self.pending_start(Pending::Track(list, track, at), "Трек удалён из плейлиста".to_string());
            }
            Message::TrackRemoved(Ok(())) => {
                self.playlists_loading = false;
                return self.playlists_load();
            }
            Message::DislikesLoaded(result) => {
                self.history_loading = false;
                match result {
                    Ok(tracks) => self.disliked_list = tracks,
                    Err(e) => return self.fail_retry(e, Message::Open(Section::Dislikes)),
                }
            }
            Message::LikedLists(account, Ok(lists)) => {
                if self.uid.as_deref() != Some(account.as_str()) { return Task::none(); }
                self.playlist_likes = lists;
                self.merge_playlist_likes();
                return self.fetch_card_covers(std::iter::empty(), std::iter::empty(), &self.liked_lists);
            }
            Message::LikedLists(_, Err(_)) => {}
            Message::ListLike(list) => {
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                if list.owner == uid { return Task::none(); }
                let liked = !self.liked_lists.iter().any(|l| l.kind == list.kind && l.owner == list.owner);
                if liked {
                    self.playlist_likes.insert(0, list.clone());
                } else {
                    self.playlist_likes.retain(|l| l.kind != list.kind || l.owner != list.owner);
                    self.playlist_links.retain(|l| l.kind != list.kind || l.owner != list.owner);
                }
                self.merge_playlist_likes();
                return Task::perform(background(move || api::set_playlist_liked(&uid, &list.owner, &list.kind, liked, &token)), Message::SimpleSaved);
            }
            Message::ListMeta(kind, Ok((description, visibility, updated))) => {
                if self.playlist.as_ref().is_some_and(|list| list.kind == kind) {
                    self.list_meta = Some((kind, description, visibility));
                    self.list_updated = updated.map(|updated| updated_text(&updated, local_today()));
                }
            }
            // Без описания плейлист всё равно работает.
            Message::ListMeta(_, Err(_)) => {}
            Message::Visibility(list) => {
                let (Some(uid), Some(token), Some(meta)) = (self.uid.clone(), self.token(), self.list_meta.as_mut()) else { return Task::none() };
                let value = if meta.2 == "private" { "public" } else { "private" };
                meta.2 = value.to_string();
                return Task::perform(background(move || api::set_visibility(&uid, &list.kind, value, &token)), Message::SimpleSaved);
            }
            // Панель меняется сразу, а сервер догоняет: ответ идёт больше секунды.
            Message::Pin(target) => {
                self.pin_menu = None;
                let Some(token) = self.token() else { return Task::none() };
                let pinned = !self.pins.iter().any(|pin| target.matches(pin));
                if pinned {
                    let covers = self.pin_show(&target);
                    self.pin_saving += 1;
                    return Task::batch([covers, Task::perform(background(move || api::set_pinned(&target, true, &token)), Message::PinSaved)]);
                }
                self.pins.retain(|pin| !target.matches(pin));
                self.pin_saving += 1;
                return Task::perform(background(move || api::set_pinned(&target, false, &token)), Message::PinSaved);
            }
            Message::PinSaved(result) => {
                self.pin_saving = self.pin_saving.saturating_sub(1);
                let reload = if self.pin_saving > 0 { Task::none() } else { self.token().map_or(Task::none(), |token| Task::perform(background(move || api::pins(&token)), Message::PinsLoaded)) };
                return match result {
                    Ok(()) => reload,
                    Err(e) => Task::batch([reload, self.fail(e)]),
                };
            }
            Message::CopyText(link) => {
                let notice = self.notify("Ссылка скопирована".to_string());
                return Task::batch([iced::clipboard::write(link), notice]);
            }
            Message::SimpleSaved(Ok(())) => {}
            Message::SimpleSaved(Err(e)) => {
                let reload = self.liked_pages_load();
                return Task::batch([reload, self.fail(e)]);
            }
            Message::HistoryLoaded(result) => {
                self.history_loading = false;
                match result {
                    Ok(history) => {
                        self.history_tracks = history.tracks;
                        self.history_blocks = history.blocks;
                        self.history_lines = history_index(&self.history_blocks);
                        self.history_rest = history.rest;
                        if let Some(Preview::HistoryAt(y)) = self.preview {
                            self.preview = None;
                            return Task::batch([self.visible_covers(), operation::snap_to(Id::new(LIST), scrollable::RelativeOffset { x: 0.0, y })]);
                        }
                        return self.visible_covers();
                    }
                    Err(e) => return self.fail_retry(e, Message::Open(Section::History)),
                }
            }
            Message::TrailerLoaded(path, result) => {
                if let Ok(Some((title, tracks))) = result {
                    self.trailer = Some((path, title, tracks));
                }
            }
            Message::UnsafeAnswer(open) => {
                let Some(Dialog::Unsafe(key, _, _)) = self.dialog.clone() else { return Task::none() };
                self.dialog = None;
                if open {
                    self.unsafe_ok.insert(key);
                    return Task::none();
                }
                return self.handle(Message::Back);
            }
            Message::TrailerPlay => {
                let Some((_, title, tracks)) = self.trailer.clone() else { return Task::none() };
                self.queue_from = QueueFrom::Unknown;
                return self.play_list(tracks, title, 0);
            }
            Message::ChipsLoaded(key, result) => {
                if key != self.chips_key {
                    return Task::none();
                }
                // Как в оригинале: только заметные фильтры, не меньше двух и не больше семи.
                // Не ответил сервер — остаются прежние фильтры, а не пропадают.
                let Ok(found) = result else { return Task::none() };
                let chips: Vec<_> = found.into_iter().filter(|(id, _, tracks)| id != "all" && tracks.len() >= CHIP_TRACKS).take(CHIPS_MAX).collect();
                let chips = if chips.len() >= 2 { chips } else { Vec::new() };
                if self.chips.is_empty() && !chips.is_empty() {
                    self.chips_shown = 0.0;
                }
                self.chips_cache.insert(key, chips.clone());
                self.chips = chips;
                if let Some(task) = self.chip_restored() {
                    return task;
                }
                if matches!(self.preview, Some(Preview::LikesChip)) {
                    self.preview = None;
                    let first = self.chips.first().map(|chip| chip.0.clone());
                    return self.update(Message::Chip(first));
                }
            }
            Message::Chip(None) => {
                self.chip = None;
                self.filter_tracks.clear();
                self.filter_loading = false;
                self.filter_id += 1;
                self.list_offset = 0.0;
                return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
            }
            Message::Chip(Some(id)) => {
                let Some((_, _, ids)) = self.chips.iter().find(|chip| chip.0 == id).cloned() else { return Task::none() };
                self.filter.clear();
                self.chip = Some(id);
                self.filter_id += 1;
                self.list_offset = 0.0;
                let snap = operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::START);
                let loaded = if self.section == Section::Likes { &self.liked } else { &self.playlist_tracks };
                let found: HashMap<&str, &Track> = loaded.iter().map(|track| (track.id.as_str(), track)).collect();
                // Плейлист загружен целиком, а лайки — по страницам: недостающие треки просим у Яндекса.
                if ids.iter().all(|id| found.contains_key(id.as_str())) {
                    let tracks = ids.iter().filter_map(|id| found.get(id.as_str()).map(|track| (*track).clone())).collect();
                    self.filter_tracks = tracks;
                    self.filter_loading = false;
                    return snap;
                }
                let Some(token) = self.token() else { return snap };
                self.filter_tracks.clear();
                self.filter_loading = true;
                let wanted = self.filter_id;
                return Task::batch([snap, Task::perform(background(move || api::tracks_by_ids(&ids, &token)), move |r| Message::FilterLoaded(wanted, r))]);
            }
            Message::HistoryMore(result) => {
                self.history_paging = false;
                match result {
                    Ok(more) => {
                        let shift = self.history_tracks.len();
                        self.history_tracks.extend(more.tracks);
                        for block in more.blocks {
                            let tracks = block.tracks.start + shift..block.tracks.end + shift;
                            // Блок, разрезанный на границе страницы, снова один.
                            match self.history_blocks.last_mut() {
                                Some(last) if last.date == block.date && last.from == block.from && last.tracks.end == tracks.start => last.tracks.end = tracks.end,
                                _ => self.history_blocks.push(api::HistoryBlock { tracks, ..block }),
                            }
                        }
                        self.history_lines = history_index(&self.history_blocks);
                        self.history_rest = more.rest;
                        return self.visible_covers();
                    }
                    Err(e) => eprintln!("история не догрузилась: {e}"),
                }
            }
            Message::QualitySet(quality) => {
                let previous = self.playback_quality();
                if self.studio.pure && quality == Quality::OnlyFlac { return Task::none(); }
                self.studio.pure = false;
                self.quality = quality;
                return self.refresh_quality(previous);
            }
            Message::PreviewFilter(step) => {
                const WORD: &str = "Mary";
                if step == 0 {
                    let next = Task::perform(background(|| std::thread::sleep(Duration::from_millis(500))), |()| Message::PreviewFilter(1));
                    return Task::batch([operation::focus(Id::new(FILTER_INPUT)), next]);
                }
                let filter = self.filter.clone();
                let check = operation::is_focused(Id::new(FILTER_INPUT)).map(move |focused| {
                    eprintln!("фильтр «{filter}», фокус {focused}");
                    Message::Frame(Instant::now())
                });
                if step > WORD.len() + 2 {
                    return check;
                }
                let typed = if step <= WORD.len() { self.update(Message::Filter(WORD[..step].to_string())) } else { Task::none() };
                let next = Task::perform(background(|| std::thread::sleep(Duration::from_millis(700))), move |()| Message::PreviewFilter(step + 1));
                return Task::batch([check, typed, next]);
            }
            Message::PreviewScroll(step) => {
                eprintln!("шаг {step}: раздел {:?}, прокрутка {:.0}", self.section, self.list_offset);
                let task = match step {
                    0 => operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y: 1500.0 }),
                    1 => self.update(Message::Open(Section::Home)),
                    2 => self.update(Message::Open(Section::Likes)),
                    _ => return Task::none(),
                };
                let next = Task::perform(background(|| std::thread::sleep(Duration::from_millis(2000))), move |()| Message::PreviewScroll(step + 1));
                return Task::batch([task, next]);
            }
            Message::PreviewType(step) => {
                const WORD: &str = "Linkin Park numb";
                let check = operation::is_focused(Id::new(SEARCH_INPUT)).map(move |focused| Message::PreviewFocused(step, focused));
                if step >= WORD.len() + 4 {
                    return check;
                }
                let typed = if step < WORD.len() { self.update(Message::Query(WORD[..=step].to_string())) } else { Task::none() };
                let pause = if step % 4 == 3 { 900 } else { 150 };
                let next = Task::perform(background(move || std::thread::sleep(Duration::from_millis(pause))), move |()| Message::PreviewType(step + 1));
                return Task::batch([check, typed, next]);
            }
            Message::PreviewFocused(step, focused) => eprintln!("шаг {step}: запрос «{}», найдено {}, фокус {focused}", self.query, self.results.len()),
            Message::PreviewSearchTab(step) => {
                // Вперёд по всем вкладкам и обратно: второй круг уже из кэша.
                const ORDER: [usize; 9] = [1, 2, 3, 4, 3, 2, 1, 0, 2];
                let Some(&tab) = ORDER.get(step - 1) else { return Task::none() };
                let next = Task::perform(background(|| std::thread::sleep(Duration::from_millis(1500))), move |()| Message::PreviewSearchTab(step + 1));
                return Task::batch([self.update(Message::SearchTabSet(SearchTab::ALL[tab])), next]);
            }
            Message::PreviewArtistEnd => return operation::snap_to(Id::new(LIST), scrollable::RelativeOffset::END),
            Message::PreviewQueueDown => {
                let down = operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y: 1200.0 });
                let press = Task::perform(background(|| std::thread::sleep(Duration::from_secs(1))), |()| Message::QueuePlay(25));
                return Task::batch([down, press]);
            }
            Message::QueueSource => {
                return match self.queue_from.clone() {
                    QueueFrom::Unknown => Task::none(),
                    QueueFrom::List(list) => self.open_list(list),
                    QueueFrom::Artist(id) | QueueFrom::Familiar(id) => self.handle(Message::ArtistOpen(id)),
                    QueueFrom::Likes => self.handle(Message::Open(Section::Likes)),
                    QueueFrom::History => self.handle(Message::Open(Section::History)),
                    QueueFrom::Dislikes => self.handle(Message::Open(Section::Dislikes)),
                    QueueFrom::Search => self.handle(Message::Open(Section::Search)),
                    QueueFrom::Downloads => self.handle(Message::Open(Section::Downloads)),
                };
            }
            Message::WaveDrawer(open) => {
                self.wave_drawer.sync(open.then_some(()));
                if self.lite || !motion_allowed() || !self.wave_drawer.busy() {
                    self.wave_drawer.step(1.0);
                }
            }
            Message::QueueToggle => {
                // Как текст: очередь сперва уходит вниз и тает, потом закрывается.
                if self.section == Section::Queue {
                    if self.lyrics_closing.is_none() {
                        self.lyrics_closing = Some(0.0);
                    }
                    return Task::none();
                }
                return self.handle(Message::Open(Section::Queue));
            }
            Message::QueuePlay(index) => {
                self.skip_feedback();
                let moved = index.saturating_sub(self.current.unwrap_or(index));
                let task = self.play(index);
                let scroll = if self.section == Section::Wave {
                    operation::snap_to(Id::new(WAVE_QUEUE), scrollable::RelativeOffset::START)
                } else { self.queue_scroll_start(moved) };
                return Task::batch([task, scroll]);
            }
            Message::QueueRemove(index) => {
                self.menu = None;
                if index < self.queue.len() && self.current != Some(index) {
                    if let Some(state) = &mut self.wave_return { state.exclude(&self.queue[index].id); }
                    self.queue_order.remove(self.current, index);
                    self.queue.remove(index);
                    if self.current.is_some_and(|i| index < i) {
                        self.current = self.current.map(|i| i - 1);
                    }
                    self.save_session();
                }
            }
            Message::Dislike(track) => {
                if personal_song::is_local(&track.id) { return self.notify("Для этой команды откройте загруженную копию в Яндекс Музыке".into()); }
                self.menu = None;
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                let disliked = !self.disliked.contains(&track.id);
                if disliked {
                    self.disliked.insert(track.id.clone());
                } else {
                    self.disliked.remove(&track.id);
                    self.disliked_list.retain(|t| t.id != track.id);
                }
                if self.wave.is_some() && self.queue.iter().any(|t| t.id == track.id) {
                    self.feedback(if disliked { "dislike" } else { "undislike" }, Some(&track), None);
                } else {
                    let artists: Vec<String> = track.artist_list.iter().map(|(_, id)| id.clone()).filter(|id| !id.is_empty() && !uncensor::is_synthetic_artist_id(id)).collect();
                    let artist_names: Vec<String> = track.artist_list.iter().map(|(name, _)| name.clone()).filter(|n| !n.is_empty()).collect();
                    taste::react_track(if disliked { "dislike" } else { "undislike" }, &track.id, &artists, &artist_names, None, track.duration.as_secs_f32());
                }
                let text = if disliked { "Трек больше не будет появляться в ваших рекомендациях" } else { "Теперь трек сможет появляться в ваших рекомендациях" };
                let notice = self.notify(text.to_string());
                let id = track.id.clone();
                let saved = id.clone();
                let save = Task::perform(background(move || api::set_disliked(&uid, &id, disliked, &token)), move |r| Message::DislikeSaved(saved.clone(), disliked, r));
                // Как в оригинале: дизлайк играющего трека сразу переключает на следующий.
                let next = if disliked && self.current_track().is_some_and(|t| t.id == track.id) {
                    self.current.filter(|i| i + 1 < self.queue.len()).map_or(Task::none(), |i| self.play(i + 1))
                } else {
                    Task::none()
                };
                return Task::batch([notice, save, next]);
            }
            Message::DislikeSaved(_, _, Ok(())) => {}
            Message::DislikeSaved(id, disliked, Err(e)) => {
                if disliked {
                    self.disliked.remove(&id);
                } else {
                    self.disliked.insert(id);
                }
                return self.fail(e);
            }
            Message::PlayNext(_) | Message::PlayLast(_) => {
                let next = matches!(&message, Message::PlayNext(_));
                let (Message::PlayNext(track) | Message::PlayLast(track)) = message else { unreachable!() };
                self.menu = None;
                if let Some(state) = &mut self.wave_return { state.exclude(&track.id); }
                let number = self.queue_order.insert(&mut self.queue, self.current, track, next);
                if self.current.is_none() { return self.play(0); }
                self.save_session();
                let text = if next { format!("Далее · № {number}") } else { format!("В конце очереди · № {number}") };
                return self.notify_quick(text);
            }
            Message::TrackWave(track) => {
                if personal_song::is_local(&track.id) { return self.notify("Для этой команды откройте загруженную копию в Яндекс Музыке".into()); }
                self.menu = None;
                let seed = format!("track:{}", track.id);
                let title = wave_label(&seed, &track.title);
                return self.update(Message::WaveStartSeeds(vec![seed], Some(title)));
            }
            Message::OpenAlbum(track) => {
                self.menu = None;
                if let Some(album) = &track.album {
                    self.dialog = None;
                    self.player_full = false;
                    // The album can already be visible behind the full player. No page
                    // change will take place then, so close the player explicitly.
                    if self.section == Section::Playlists && self.playlist.as_ref().is_some_and(|open| {
                        open.source == Source::Album && open.kind == *album
                    }) {
                        return Task::none();
                    }
                    return self.open_list(Playlist::album(album, &track.album_title));
                }
            }
            Message::CopyLink(track) => {
                self.menu = None;
                if let Some(link) = sharing::share_link(&track) {
                    let notice = self.notify(if sharing::ASIS_SHARE_LINKS {
                        "Ссылка ASIS на трек скопирована"
                    } else { "Ссылка на трек в Яндекс Музыке скопирована" }.to_string());
                    return Task::batch([iced::clipboard::write(link), notice]);
                }
                let caption = sharing::caption(&track);
                if caption.is_empty() {
                    return self.notify("У записи нет публичной ссылки или названия".to_string());
                }
                return self.handle(Message::DialogOpen(Dialog::ShareTitle(caption)));
            }
            Message::CopyTitle => {
                let Some(Dialog::ShareTitle(title)) = &self.dialog else { return Task::none() };
                let copy = iced::clipboard::write(title.clone());
                self.dialog = None;
                return Task::batch([copy, self.notify("Название скопировано".to_string())]);
            }
            Message::StartReport(track) => {
                let at = if self.current_track().is_some_and(|t| t.id == track.id) { self.position } else { Duration::ZERO };
                return self.handle(Message::DialogOpen(Dialog::TrackReport(sharing::Report::new(&track, at))));
            }
            Message::ReportReason(reason) => {
                if let Some(Dialog::TrackReport(report)) = self.dialog.as_mut() {
                    report.problem = reason;
                    self.report_drafts.remember(self.uid.as_deref(),report,&self.dialog_text,false);
                }
            }
            Message::ReportComment(comment) => {
                if let Some(Dialog::TrackReport(report))=self.dialog.as_mut(){
                    report.comment=comment.chars().filter(|c|!c.is_control()).take(180).collect();
                    self.report_drafts.remember(self.uid.as_deref(),report,&self.dialog_text,false);
                }
            }
            Message::ForgetReport => {
                if let Some(Dialog::TrackReport(report))=&self.dialog {
                    self.report_drafts.forget(self.uid.as_deref(),report);
                    self.dialog=None;
                    self.dialog_text.clear();
                }
            }
            Message::OpenReport => {
                // Only this explicit button can hand the reviewed draft to the browser.
                let Some(Dialog::TrackReport(report)) = &self.dialog else { return Task::none() };
                let Some(url) = report.url(&self.dialog_text) else { return Task::none() };
                self.report_drafts.remember(self.uid.as_deref(),report,&self.dialog_text,true);
                self.dialog = None;
                return self.handle(Message::OpenUrl(url));
            }
            Message::Unavailable => return self.notify(UNAVAILABLE.to_string()),
            Message::PageMenuOpen => self.page_menu = Some(*CURSOR.lock().unwrap()),
            Message::PageMenuPick(message) => {
                self.page_menu = None;
                return self.update(*message);
            }
            Message::Undo => {
                let Some((id, pending)) = self.pending.take() else { return Task::none() };
                if self.notice.as_ref().is_some_and(|(current, _, _)| *current == id) {
                    self.notice = None;
                }
                match pending {
                    Pending::Playlist(list, at) => {
                        let at = at.min(self.playlists.len());
                        self.playlists.insert(at, list);
                    }
                    Pending::Track(list, track, at) => {
                        if let Some(open) = self.playlist.as_mut().filter(|open| open.kind == list.kind && open.owner == list.owner) {
                            open.count += 1;
                            let at = at.min(self.playlist_tracks.len());
                            self.playlist_tracks.insert(at, track);
                        }
                    }
                }
            }
            Message::UndoExpire(id) => {
                if self.notice.as_ref().is_some_and(|(current, _, _)| *current == id) {
                    self.notice = None;
                }
                if self.pending.as_ref().is_some_and(|(current, _)| *current == id) {
                    return self.pending_commit();
                }
            }
            Message::CoverPick(list) => {
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                let owner = self.hwnd;
                let kind = list.kind.clone();
                return Task::perform(
                    background(move || {
                        let Some(path) = pick::image(owner, "Обложка плейлиста") else { return Ok(None) };
                        let (bytes, mime) = api::cover_file(&path)?;
                        api::upload_cover(&uid, &kind, bytes, mime, &token).map(Some)
                    }),
                    move |result| Message::CoverUploaded(list.clone(), result),
                );
            }
            Message::CoverUploaded(_, Ok(None)) => {}
            Message::CoverUploaded(list, Ok(Some(uri))) => {
                // Старая картинка забывается: карточки возьмут новую по свежему списку плейлистов.
                let key = playlist_cover_key(&list);
                self.covers.remove(&key);
                self.requested.borrow_mut().remove(&key);
                if let Some(open) = self.playlist.as_mut().filter(|open| open.kind == list.kind && open.owner == list.owner) {
                    open.cover = uri;
                }
                self.playlists_loading = false;
                return Task::batch([self.notify("Обложка обновлена".to_string()), self.playlists_load()]);
            }
            Message::CoverUploaded(_, Err(e)) => return self.fail(e),
            Message::DragStart(list, index) => {
                self.drag = Some((list, index, None));
                DRAGGING.store(true, Ordering::Release);
            }
            Message::DragOver(index, at) => {
                // Строки делятся пополам по высоте, карточки — по ширине.
                let half = if matches!(self.drag, Some((DragList::Lists, _, _))) { self.card_side() / 2.0 + CARD_PAD } else { ROW / 2.0 };
                if let Some((_, _, over)) = self.drag.as_mut() {
                    *over = Some((index, at > half));
                }
            }
            Message::DragEnd => {
                DRAGGING.store(false, Ordering::Release);
                let Some((list, from, Some((at, below)))) = self.drag.take() else { return Task::none() };
                let Some(to) = drop_index(from, at, below) else { return Task::none() };
                return self.move_track(list, from, to);
            }
            Message::ListsMoved(Ok(())) => {}
            Message::ListsMoved(Err(e)) => {
                self.playlists_loading = false;
                return Task::batch([self.fail(e), self.playlists_load()]);
            }
            Message::TrackMoved(Ok(())) => {}
            Message::TrackMoved(Err(e)) => {
                // Порядок на сервере не поменялся: список перечитывается, чтобы окно не врало.
                let reload = self.playlist.clone().map_or(Task::none(), |list| self.load_list(list));
                return Task::batch([self.fail(e), reload]);
            }
            Message::FadeSeconds(n) => {
                self.fade_seconds=n;
                if n==0 { return self.handle(Message::PersistFade); }
            }
            Message::PersistFade => {
                if !dj::save_seconds(self.fade_seconds) { return self.notify_quick("Не удалось сохранить длительность".into()); }
            }
            Message::StopScroll => {self.queue_scroll=None;}
            Message::CollectionTop => {
                if self.section == Section::Wave {
                    return operation::snap_to(Id::new(WAVE_SCROLL), scrollable::RelativeOffset::START);
                }
                if motion_allowed() { return self.queue_scroll_start(0) }
                self.queue_scroll=None;
                return Task::batch([self.scroll_update(0.),operation::scroll_to(Id::new(LIST),scrollable::AbsoluteOffset{x:0.,y:0.})]);
            }
            Message::ForwardBlendToggle => {
                self.forward_blend = !self.forward_blend;
                self.save_settings();
            }
            Message::CrossfadeToggle => {
                self.crossfade = !self.crossfade;
                self.save_settings();
            }
            Message::DjToggle => {
                if self.studio.pure { return Task::none(); }
                if !dj::save(!self.dj) { return self.notify_quick("Не удалось сохранить режим DJ".into()); }
                self.dj = !self.dj;
                if !self.dj {
                    if let Some(player) = &self.player { player.cancel_transition(); }
                }
                self.dj_prepared = None;
                self.preload_next();
            }
            Message::WordsToggle => {
                self.words_on = !self.words_on;
                self.save_settings();
                if self.words_on {
                    return self.words_load(self.current.unwrap_or(0));
                }
                self.words_asked.clear();
                self.words.clear();
                self.word_bigs.clear();
                self.word_open = None;
                self.word_for = None;
                self.word_shut = false;
                self.word_grow = 0.0;
                self.word_level = 0.0;
                if self.section == Section::Wave {
                    return self.notify("ИИ-подсказки выключены. Включить снова можно в разделе «Рекомендации»".into());
                }
            }
            Message::LiteToggle => {
                self.lite = !self.lite;
                self.save_settings();
                return self.backdrop_load();
            }
            Message::BoostToggle => {
                if !self.studio.pure {
                    if let Some(player) = &self.player { player.toggle_boost(); }
                }
            }
            Message::NormalizeToggle => {
                if self.studio.pure { return Task::none(); }
                self.normalize = !self.normalize;
                self.apply_volume();
                self.save_settings();
            }
            Message::Download(tracks) => {
                self.menu = None;
                let mut seen: HashSet<_> = self.download_queue.iter().map(|t|t.id.clone())
                    .chain(self.batch.waiting.iter().cloned()).chain(self.download_now.iter().cloned()).collect();
                let mut added = 0;
                for track in tracks {
                    if personal_song::is_local(&track.id) || self.download_ids.contains(&track.id)
                        || !seen.insert(track.id.clone()) { continue; }
                    if track.unavailable && uncensor::file(&track.id).is_none() { continue; }
                    self.batch.retry.retain(|id| id != &track.id);
                    self.download_queue.push_back(track);
                    added += 1;
                }
                if added==0 { return self.notify("Треки уже на устройстве, в очереди или недоступны".into()); }
                if self.download_batch == 0 {
                    self.batch.summary.clear();
                    self.batch.already=0;
                    self.batch.duplicates=0;
                    self.batch.unavailable=0;
                    self.batch.reason=None;
                }
                self.download_batch += added;
                self.remember_downloads();
                let note = self.notify(format!("Добавлено в очередь {added}"));
                return Task::batch([note,self.download_next()]);
            }
            Message::Downloaded(generation, id, result) => {
                if generation!=self.batch.generation || self.download_now.as_ref()!=Some(&id) {return Task::none();}
                self.download_now = None;
                match result.and_then(|stage|stage.commit()) {
                    Ok(saved) => {
                        self.download_ids.insert(id);
                        self.download_tracks.insert(0,saved.track.clone());
                        self.downloads.insert(0,saved);
                        self.download_done += 1;
                    }
                    Err(e) => {
                        self.batch.reason=Some(if e.contains("FLAC") || e.contains("кбит/с") { "Проверьте выбор качества".into() }
                            else if e.contains("сохранить") || e.contains("записать") { "Проверьте место на диске".into() }
                            else { "Проверьте сеть и доступность записей".into() });
                        self.batch.retry.push(id);
                        self.download_failed += 1;
                    }
                }
                return self.download_next();
            }
            Message::DownloadRemove(ids) => {
                self.menu = None;
                let (gone, keep): (Vec<_>, Vec<_>) = std::mem::take(&mut self.downloads).into_iter().partition(|saved| ids.contains(&saved.track.id));
                gone.iter().for_each(offline::remove);
                self.downloads = keep;
                let before=self.pending_downloads().len();
                self.download_queue.retain(|track| !ids.contains(&track.id));
                self.batch.retry.retain(|id|!ids.contains(id));
                self.batch.waiting.retain(|id|!ids.contains(id));
                if self.download_now.as_ref().is_some_and(|id|ids.contains(id)) { self.download_now=None; }
                let removed=before-self.pending_downloads().len();
                self.download_batch=self.download_batch.saturating_sub(removed);
                self.downloads_changed();
                self.remember_downloads();
                let note=self.notify(format!("Удалено из скачанного: {}",gone.len()));
                if removed>0 && self.download_now.is_none() {
                    self.batch.generation=self.batch.generation.wrapping_add(1);
                    self.batch.preparing=false;
                    return Task::batch([note,self.download_next()]);
                }
                return note;
            }
            Message::DismissDownloads => {
                if self.download_now.is_none() && !self.batch.preparing {
                    self.reset_downloads();
                    self.remember_downloads();
                }
            }
            Message::DownloadStop => {
                let pending=self.pending_downloads();
                if self.download_done>0 {self.downloads_changed();}
                self.reset_downloads();
                self.batch.retry=pending;
                self.batch.summary=format!("Остановлено · осталось {}",self.batch.retry.len());
                self.remember_downloads();
                return self.notify("Очередь остановлена".into());
            }
            Message::DownloadLikes | Message::DownloadResume => {
                if self.download_now.is_some() || self.batch.preparing || self.token().is_none() || self.offline {
                    return Task::none();
                }
                let likes=matches!(message,Message::DownloadLikes);
                let mut ids=if likes {self.liked_ids.clone()} else {Vec::new()};
                let requested:HashSet<_>=ids.iter().cloned().collect();
                let mut paused=std::mem::take(&mut self.batch.retry);
                if likes {paused.retain(|id|!requested.contains(id));}
                else {ids=std::mem::take(&mut paused);}
                self.reset_downloads();
                self.batch.plan(ids,&self.download_ids);
                self.batch.retry=paused;
                self.download_batch=self.batch.waiting.len();
                self.remember_downloads();
                return self.download_next();
            }
            Message::LikesForDownload(generation, tracks) => {
                if self.batch.generation!=generation || !self.batch.preparing {return Task::none();}
                self.batch.preparing=false;
                let mut found:HashMap<_,_>=tracks.into_iter().map(|t|(t.id.clone(),t)).collect();
                let take=LIKES_PAGE.min(self.batch.waiting.len());
                for id in self.batch.waiting.drain(..take) {
                    if self.download_ids.contains(&id) || self.download_queue.iter().any(|t|t.id==id) {
                        self.download_batch=self.download_batch.saturating_sub(1);
                        self.batch.already+=1;
                        continue;
                    }
                    let row=found.remove(&id).or_else(||self.liked.iter().find(|t|t.id==id).cloned());
                    match row {
                        Some(t) if !t.unavailable || uncensor::file(&id).is_some() => self.download_queue.push_back(t),
                        Some(_) => { self.batch.unavailable+=1; self.batch.retry.push(id); }
                        None => {
                            self.batch.reason=Some("Не получены сведения о части треков".into());
                            self.download_failed+=1;
                            self.batch.retry.push(id);
                        }
                    }
                }
                return self.download_next();
            }
            Message::DownloadsClear => {
                self.reset_downloads();
                self.remember_downloads();
                std::mem::take(&mut self.downloads).iter().for_each(offline::remove);
                self.downloads_changed();
                return self.notify("Скачанное удалено".into());
            }
            Message::BooksToggle => {
                self.books_tab = !self.books_tab;
                self.save_settings();
            }
            Message::ConcertsToggle => {
                self.concerts_tab = !self.concerts_tab;
                self.save_settings();
            }
            Message::KidsToggle => {
                self.kids = !self.kids;
                self.save_settings();
                // Как в оригинале, настройка живёт и в аккаунте; не сохранилась там — здесь всё равно работает.
                let (Some(token), kids) = (self.token(), self.kids) else { return Task::none() };
                return Task::perform(background(move || api::set_child_mode(kids, &token)), Message::KidsSaved);
            }
            Message::KidsSaved(Ok(())) => {}
            Message::KidsSaved(Err(e)) => eprintln!("раздел «Детям» не сохранён в аккаунте: {e}"),
            Message::CoverThemeToggle => {
                self.cover_theme=!self.cover_theme;
                self.palette_tint=if self.cover_theme {self.palette_target()} else {iced::Color::TRANSPARENT};
                ui::tint((self.palette_tint.a>0.).then_some(self.palette_tint));
                self.save_settings();
            }
            Message::SkinSet(skin) => {
                self.skin = skin;
                ui::set_skin(skin);
                self.apply_look();
                self.save_settings();
                return self.backdrop_load();
            }
            Message::ThemeToggle(switch) => {
                let prefs = self.themes.get_mut(self.skin);
                match switch {
                    ThemeSwitch::Live => prefs.live = !prefs.live,
                    ThemeSwitch::Particles => prefs.particles = !prefs.particles,
                    ThemeSwitch::Reactive => prefs.reactive = !prefs.reactive,
                }
                self.save_settings();
                return self.backdrop_load();
            }
            Message::ThemeSet(knob, value) => {
                let value = value.clamp(0.0, 1.0);
                let prefs = self.themes.get_mut(self.skin);
                match knob {
                    ThemeKnob::Dim => prefs.dim = value,
                    ThemeKnob::BackdropBlur => prefs.backdrop_blur = value,
                    ThemeKnob::PanelBlur => prefs.panel_blur = value,
                    ThemeKnob::PanelDensity => prefs.panel_density = value,
                    ThemeKnob::GlassStrength => self.glass.strength = value,
                }
            }
            Message::RenderRestart => {
                restart();
                return self.update(Message::Quit);
            }
            Message::PortraitOpen=>{
                let Some(a)=self.artist.as_ref() else{return Task::none()};
                let id=a.id.clone();
                let photo=self.covers.get(&format!("{ARTIST_COVER}{id}")).cloned();
                self.portrait=Some(Portrait{id:id.clone(),name:a.name.clone(),urls:a.cover.iter().cloned().collect(),index:0,image:photo,zoom:false});
                let Some(token)=self.token().filter(|_|!self.offline) else{return Task::none()};
                return Task::perform(background(move||api::artist_photos(&id,&token)),{let id=a.id.clone();move|list|Message::PortraitList(id.clone(),list)});
            }
            Message::PortraitList(id,urls)=>{
                if let Some(p)=self.portrait.as_mut().filter(|p|p.id==id){
                    if !urls.is_empty(){p.urls=urls;}
                    return self.handle(Message::PortraitMove(0))
                }
            }
            Message::PortraitMove(dir)=>{
                if let Some(p)=self.portrait.as_mut().filter(|p|!p.urls.is_empty()){
                    p.index=(p.index as i32+dir).rem_euclid(p.urls.len() as i32) as usize;
                    p.zoom=false;
                    let uri=p.urls[p.index].clone();
                    if dir!=0{p.image=None;}
                    let link=uri.clone();
                    return Task::perform(background(move||api::cover(&link,"1000x1000").map(image::Handle::from_bytes)),move |handle|Message::PortraitLoaded(uri.clone(),handle))
                }
            }
            Message::PortraitLoaded(uri,handle)=>{
                if let Some(p)=self.portrait.as_mut().filter(|p|p.urls.get(p.index)==Some(&uri)){
                    if handle.is_some(){p.image=handle;}
                }
            }
            Message::PortraitZoom=>{if let Some(p)=self.portrait.as_mut(){p.zoom=!p.zoom;}}
            Message::PortraitClose=>{self.portrait=None;}
            Message::PinCopy=>return Task::perform(background(||update::stable_copy().ok()),Message::PinDone),
            Message::PinDone(Some(path))=>return self.handle(Message::RevealFile(path)),
            Message::PinDone(None)=>return self.notify("Не удалось создать ASIS.exe. Проверьте доступ к папке.".into()),
            Message::UpdateCheck(manual) => {
                if self.preview.is_some() || (!manual && !self.upd.auto) ||
                    matches!(self.upd_status, UpdStatus::Checking | UpdStatus::Loading(..) | UpdStatus::Installing) {
                    return Task::none();
                }
                self.upd_status = UpdStatus::Checking;
                return Task::perform(background(update::check), move |result| Message::UpdateChecked(manual, result));
            }
            Message::UpdateChecked(manual, result) => {
                if matches!(self.upd_status, UpdStatus::Loading(..) | UpdStatus::Installing) {
                    return Task::none();
                }
                self.upd_status = UpdStatus::Idle;
                if !manual && !self.upd.auto { return Task::none(); }
                match result {
                    Ok(Some(release)) => {
                        let skipped = !manual && self.upd.skipped.as_deref() == Some(release.version.as_str());
                        let fresh = self.upd_found.as_ref().is_none_or(|known| known.version != release.version);
                        let version = release.version.clone();
                        self.upd_found = Some(release);
                        // Об одной и той же версии сама проверка напоминает один раз за запуск.
                        if manual || (!cfg!(windows) && !skipped && fresh) {
                            let task = self.notify(format!("Доступна версия ASIS {version}"));
                            self.notice_action = Some(("Обновить".to_string(), Box::new(Message::UpdateInstall)));
                            return task;
                        }
                    }
                    Ok(None) => {
                        self.upd_found = None;
                        if manual {
                            self.upd_status = UpdStatus::Latest;
                        }
                    }
                    Err(e) if manual => self.upd_status = UpdStatus::Failed(e),
                    Err(e) => api::log(&e),
                }
            }
            Message::UpdateInstall => {
                let Some(release) = self.upd_found.clone() else { return Task::none() };
                if matches!(self.upd_status, UpdStatus::Loading(..) | UpdStatus::Installing) {
                    return Task::none();
                }
                self.upd_status = UpdStatus::Loading(0, release.size);
                // Ok — сколько скачано, Err — итог.
                let (tx, rx) = mpsc::unbounded::<Result<(u64, u64), Result<(), String>>>();
                std::thread::spawn(move || {
                    let step = std::cell::Cell::new(u64::MAX);
                    let result = update::install(&release, |loaded, total| {
                        // Шаг в процент: чаще перерисовывать нечего.
                        let mark = if total > 0 { loaded * 100 / total } else { loaded >> 20 };
                        if step.replace(mark) != mark {
                            let _ = tx.unbounded_send(Ok((loaded, total)));
                        }
                    });
                    let _ = tx.unbounded_send(Err(result));
                });
                return Task::stream(rx).map(|step| match step {
                    Ok((loaded, total)) => Message::UpdateProgress(loaded, total),
                    Err(result) => Message::UpdateDone(result),
                });
            }
            Message::UpdateProgress(loaded, total) => {
                if matches!(self.upd_status, UpdStatus::Loading(..)) {
                    self.upd_status = UpdStatus::Loading(loaded, total);
                }
            }
            Message::UpdateDone(result) => match result {
                Ok(()) => {
                    #[cfg(target_os="linux")]
                    if !update::linux_suffix().ends_with(".AppImage"){
                        self.upd_status = UpdStatus::Idle;
                        return self.notify("ASIS проверил подпись и сохранил обновление в загрузках.".into());
                    }
                    self.upd_status = UpdStatus::Installing;
                    // Установщик ждёт, пока Tune закроется, и запускает новую версию сам.
                    return self.update(Message::Quit);
                }
                Err(e) => {
                    self.upd_status = UpdStatus::Failed(e.clone());
                    return self.notify(e);
                }
            },
            Message::UpdateSkip => {
                if let Some(release) = self.upd_found.take() {
                    self.upd.skipped = Some(release.version);
                    update::save(&self.upd);
                }
            }
            #[cfg(windows)]
            Message::UpdateDismiss => {
                self.upd_dismissed = self.upd_found.as_ref().map(|r| r.version.clone());
            }
            Message::UpdateAutoToggle => {
                self.upd.auto = !self.upd.auto;
                update::save(&self.upd);
                if self.upd.auto { return self.update(Message::UpdateCheck(false)); }
            }
            Message::NewsOpen => {
                return self.update(Message::DialogOpen(Dialog::News(update::news_current())));
            }
            Message::GlassToggle => {
                self.glass.on = !self.glass.on;
                self.save_settings();
            }
            Message::CustomSave => self.save_settings(),
            Message::BackdropReady(result) => {
                self.backdrop_loading = false;
                match result {
                    Ok(path) if self.skin == Skin::Aquarium => match video::Video::backdrop(&path.to_string_lossy()) {
                        Ok(video) => {
                            video.set_hold(self.backdrop_hold());
                            self.backdrop = Some(video);
                        }
                        // Нет видеоплеера: остаётся картинка темы.
                        Err(e) => api::log(&format!("Живой фон: {e}")),
                    },
                    Ok(_) => {}
                    Err(e) => {
                        api::log(&format!("Живой фон: {e}"));
                        return self.notify(e);
                    }
                }
            }
            Message::LookSet(look) => {
                self.look = look;
                self.apply_look();
                self.save_settings();
            }
            Message::SystemLookCheck => {
                if look_light(Look::System) != ui::is_light() {
                    self.apply_look();
                }
            }
            Message::SpeedNext => {
                if self.speed_control {
                    return self.speed_by(1, true);
                }
                let at = settings::SPEEDS.iter().position(|&speed| speed == self.speed).unwrap_or(0);
                self.speed = settings::SPEEDS[(at + 1) % settings::SPEEDS.len()];
                self.apply_speed();
                self.save_settings();
            }
            // Как у Tune Client: шаг вверх по кругу от 0,5× до 2×, вниз — до 0,5×, 0 — обычная.
            Message::SpeedStep(direction) => return self.speed_by(direction, false),
            Message::SpeedWheel(notches) => {
                if let Some(steps) = self.wheel_steps(notches) {
                    return self.speed_by(steps as i8, false);
                }
            }
            Message::SpeedControlToggle => {
                self.speed_control = !self.speed_control;
                // Без кнопки музыка снова с обычной скоростью; у книг скорость своя из списка.
                if !self.speed_control && !settings::SPEEDS.contains(&self.speed) {
                    self.speed = 1.0;
                }
                self.apply_speed();
                self.save_settings();
            }
            Message::SpeedStepSet(index) => {
                self.speed_step = settings::SPEED_STEPS[usize::from(index).min(settings::SPEED_STEPS.len() - 1)];
                self.speed_step_text = speed_label(self.speed_step);
                self.save_settings();
            }
            Message::PitchToggle => {
                self.pitch = !self.pitch;
                self.apply_speed();
                self.save_settings();
            }
            Message::LyricsSourcesSet(sources) => {
                self.lyrics_sources = sources;
                self.speech.reset();
                self.manual.invalidate();
                // Текст играющего трека ищется заново уже по новым правилам.
                self.lyrics = None;
                self.lyrics_rhythm = None;
                self.lyrics_loading = None;
                self.save_settings();
            }
            Message::LyricsSizeSet(size) => {
                self.lyrics_size = size;
                self.save_settings();
            }
            Message::ReverbText(value) => {
                if let Some(reverb) = value.trim().trim_end_matches('%').trim().parse::<u8>().ok().filter(|reverb| *reverb <= 100) {
                    self.reverb = reverb;
                    self.apply_speed();
                    self.save_settings();
                }
                self.reverb_text = value;
            }
            Message::ReverbSet(reverb) => {
                self.reverb_text = reverb.to_string();
                self.reverb = reverb;
                self.apply_speed();
                self.save_settings();
            }
            Message::EightDToggle => {
                self.eight_d.enabled = !self.eight_d.enabled;
                self.apply_speed();
                self.save_settings();
            }
            Message::EightDModeSet(mode) => {
                self.eight_d.mode = mode;
                self.apply_speed();
                self.save_settings();
            }
            Message::EightDPeriod(period) => {
                self.eight_d.period = (period * 2.0).round() / 2.0;
                self.apply_speed();
            }
            Message::EightDSmoothness(percent) => {
                self.eight_d.smoothness = (percent / 100.0).clamp(0.0, 1.0);
                self.apply_speed();
            }
            Message::EightDDepth(percent) => {
                self.eight_d.depth = (percent / 100.0).clamp(0.0, 1.0);
                self.apply_speed();
            }
            Message::EightDSensitivity(percent) => {
                self.eight_d.sensitivity = (percent / 100.0).clamp(spatial::SENSITIVITY_MIN, spatial::SENSITIVITY_MAX);
                self.apply_speed();
            }
            Message::EightDSave => {
                self.save_settings();
            }
            Message::EqOpen => self.eq_menu = Some(eq_place(*CURSOR.lock().unwrap())),
            Message::EqToggle => {
                self.eq.enabled = !self.eq.enabled;
                self.eq_apply(true);
            }
            Message::EqPreset(preset) => {
                // Своя настройка хранит то, что выставлено руками, остальные берут числа пресета.
                if preset != equalizer::CUSTOM {
                    self.eq.gains = equalizer::PRESETS[preset].1;
                    self.eq.preamp = 1.0;
                }
                self.eq.preset = preset;
                self.eq.enabled = true;
                self.eq_apply(true);
            }
            Message::EqBand(band, gain) => {
                self.eq.gains[band] = (gain * 2.0).round() / 2.0;
                self.eq.preset = equalizer::CUSTOM;
                self.eq.enabled = true;
                self.eq_apply(false);
            }
            Message::EqPreamp(preamp) => {
                self.eq.preamp = (preamp * 20.0).round() / 20.0;
                self.eq.preset = equalizer::CUSTOM;
                self.eq.enabled = true;
                self.eq_apply(false);
            }
            Message::EqSave => self.save_settings(),
            Message::FullToggle => {
                self.player_full = !self.player_full && self.current_track().is_some();
                self.full_lyrics = self.section == Section::Lyrics;
                if self.player_full { self.lyric_motion.target(self.full_lyrics, true); }
                // Плеер выезжает уже в цвете обложки, без перехода от серого.
                if self.player_full && self.full_fade.item.is_none() {
                    self.full_tint = self.full_target();
                }
            }
            Message::Availability(Ok(found)) => {
                let found: HashMap<String, bool> = found.into_iter().collect();
                for track in &mut self.queue {
                    if let Some(&open) = found.get(&track.id) {
                        track.original_unavailable = !open;
                        track.unavailable = !open && uncensor::file(&track.id).is_none();
                    }
                }
            }
            // Проверка не удалась: треки остаются как были.
            Message::Availability(Err(_)) => {}
            Message::NoticeClear(id) => {
                if self.notice.as_ref().is_some_and(|(current, _, _)| *current == id) {
                    self.notice = None;
                }
            }
            Message::WindowFocus(active) => {
                frame_budget::focus(active);
                frame_budget::refresh_visibility(self.hwnd);
            }
            Message::WindowSize(size) => *WINDOW.lock().unwrap() = (size.width, size.height),
            Message::WindowReady(hwnd) => {
                self.hwnd = hwnd;
                #[cfg(windows)]
                if let Some(hwnd) = hwnd {
                    paint_caption(hwnd);
                    dpi::guard(hwnd);
                    caption::install(hwnd);
                    // Окно создано скрытым и встаёт на прежнее место; места нет — показывается как есть.
                    if self.preview.is_none() {
                        let visible = START_VISIBLE.load(Ordering::Relaxed);
                        if !visible {
                            caption::set_visible(false);
                        }
                        if !placement::restore(hwnd, visible) && visible {
                            show_window(hwnd);
                        }
                    }
                }
                #[cfg(windows)]
                { self.media = hwnd.map(Media::new); }
                #[cfg(target_os="linux")]
                { self.media = Some(Media::new(0)); }
                let vis = self.sync_visibility();
                let backdrop = Task::batch([self.backdrop_load(), self.updates_start(), vis]);
                // У предпросмотров значка нет: их закрывают снаружи, и он оставался бы висеть.
                // Статуса в Discord у них тоже нет: он затёр бы статус настоящего Tune.
                if self.preview.is_none() {
                    #[cfg(windows)]
                    tray::start();
                    self.discord = Some(discord::spawn(self.discord_prefs.clone()));
                    if !self.keyboard_prefs.enabled {
                        std::thread::spawn(|| {
                            keylight::restore_from_backup();
                        });
                    }
                    self.keyboard = Some(keylight::Handle::spawn(
                        self.keyboard_prefs.clone(),
                        self.player.as_ref().map(Player::spectrum_handle),
                    ));
                }
                return backdrop;
            }
            // Как у Tune Client: крестик прячет окно в трей, если это не выключено в настройках.
            #[cfg(target_os="linux")]
            Message::CloseWindow => return self.update(Message::Quit),
            #[cfg(windows)]
            Message::CloseWindow => match self.hwnd.filter(|_| self.window_prefs.close_to_tray) {
                Some(hwnd) => {
                    hide_window(hwnd);
                    return self.sync_visibility();
                }
                None => return self.update(Message::Quit),
            },
            Message::SpoofOpen(form) => {
                self.page_menu = None;
                let (kind, id) = (form.kind, form.id.clone());
                self.spoof = Some(*form);
                let open = self.update(Message::DialogOpen(Dialog::Spoof));
                // У альбома — список треков, у исполнителя — вставки в профиль: их грузим следом.
                let lists = match self.token() {
                    Some(token) if kind != uncensor::Kind::Track => {
                        let asked = id.clone();
                        Task::perform(background(move || spoof_lists_load(kind, &asked, &token)), move |result| Message::SpoofLists(id.clone(), result))
                    }
                    _ => Task::none(),
                };
                return Task::batch([open, lists]);
            }
            Message::UcUpload(tracks) => {
                self.menu = None;
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                return Task::perform(background(move || everywhere::sync(&uid, &token)), move |result| Message::UcSynced(tracks.clone(), result));
            }
            Message::UcSynced(tracks, result) => {
                match result {
                    Ok(map) => self.uc_uploaded = map,
                    Err(e) => return self.notify(e),
                }
                return self.uc_enqueue(tracks);
            }
            Message::UcUploaded(id, result) => {
                self.uc_now = None;
                match result {
                    Ok((copy, moved)) => {
                        self.uc_uploaded.insert(id, copy);
                        self.uc_done += 1;
                        self.uc_moved |= moved;
                    }
                    Err(e) => {
                        api::log(&format!("Без цензуры на всех устройствах: {id}: {e}"));
                        if e == api::TOO_MANY_FILES {
                            self.uc_queue.clear();
                        }
                        self.uc_failed.push(e);
                    }
                }
                if !self.uc_queue.is_empty() {
                    return self.uc_next();
                }
                return self.uc_finish();
            }
            Message::UcPickOpen(ids) => {
                self.page_menu = None;
                let (Some(uid), Some(token)) = (self.uid.clone(), self.token()) else { return Task::none() };
                self.uc_pick = Some(UcPick { tracks: None, picked: HashSet::new(), gone: HashSet::new() });
                let open = self.update(Message::DialogOpen(Dialog::UcPick));
                let ids: Vec<String> = ids.into_iter().filter(|id| id.bytes().all(|b| b.is_ascii_digit()) && uncensor::file(id).is_some()).collect();
                let load = Task::perform(
                    background(move || {
                        let map = everywhere::sync(&uid, &token)?;
                        let (mut tracks, mut gone) = (Vec::new(), HashSet::new());
                        for chunk in ids.chunks(RESTORED_CHUNK) {
                            gone.extend(api::unavailable_ids(chunk, &token)?);
                            tracks.extend(api::tracks_by_ids(chunk, &token)?);
                        }
                        Ok((map, tracks, gone))
                    }),
                    Message::UcPickLoaded,
                );
                return Task::batch([open, load]);
            }
            Message::UcPickLoaded(result) => {
                if self.uc_pick.is_none() {
                    return Task::none();
                }
                match result {
                    Ok((map, tracks, gone)) => {
                        self.uc_uploaded = map;
                        let mut tracks: Vec<Track> = tracks.into_iter().filter(everywhere::can).collect();
                        // Сначала свободные удалённые, потом свободные с цензурой, загружаемые и загруженные.
                        let rank = |track: &Track| match self.uc_state(&track.id) {
                            UcState::Free if gone.contains(&track.id) => 0,
                            UcState::Free => 1,
                            UcState::Busy => 2,
                            UcState::Done => 3,
                        };
                        tracks.sort_by_key(rank);
                        let picked = tracks.iter().filter(|track| rank(track) == 0).map(|track| track.id.clone()).collect();
                        self.uc_pick = Some(UcPick { tracks: Some(tracks), picked, gone });
                    }
                    Err(e) => {
                        self.uc_pick = None;
                        self.dialog = None;
                        return self.notify(e);
                    }
                }
            }
            Message::UcPickToggle(id) => {
                if let Some(pick) = &mut self.uc_pick {
                    if !pick.picked.remove(&id) {
                        pick.picked.insert(id);
                    }
                }
            }
            Message::UcPickAll => {
                let free: Vec<String> = self.uc_pick.as_ref().and_then(|pick| pick.tracks.as_ref()).into_iter().flatten().filter(|track| self.uc_state(&track.id) == UcState::Free).map(|track| track.id.clone()).collect();
                if let Some(pick) = &mut self.uc_pick {
                    pick.picked = if pick.picked.len() == free.len() { HashSet::new() } else { free.into_iter().collect() };
                }
            }
            Message::UcPickGo => {
                let Some(pick) = self.uc_pick.take() else { return Task::none() };
                self.dialog = None;
                let tracks: Vec<Track> = pick.tracks.unwrap_or_default().into_iter().filter(|track| pick.picked.contains(&track.id)).collect();
                return self.uc_enqueue(tracks);
            }
            Message::SpoofLists(id, result) => {
                let Some(form) = self.spoof.as_mut().filter(|form| form.id == id) else { return Task::none() };
                match result {
                    Ok(lists) => form.lists = Some(lists),
                    Err(e) => {
                        api::log(&format!("Подмена: список не загрузился: {e}"));
                        return self.notify_quick("Список треков не загрузился".to_string());
                    }
                }
            }
            Message::SpoofMove(which, at, up) => {
                if let Some(list) = self.spoof.as_mut().and_then(|form| form.lists.as_mut()).map(|lists| lists.list(which)) {
                    let to = if up { at.checked_sub(1) } else { Some(at + 1).filter(|to| *to < list.len()) };
                    if let Some(to) = to.filter(|_| at < list.len()) {
                        // Диск остаётся у места: трек переходит на диск соседа.
                        list.swap(at, to);
                        let (a, b) = (list[at].disc, list[to].disc);
                        (list[at].disc, list[to].disc) = (b, a);
                    }
                }
            }
            Message::SpoofRemove(which, at) => {
                if let Some(list) = self.spoof.as_mut().and_then(|form| form.lists.as_mut()).map(|lists| lists.list(which)).filter(|list| at < list.len()) {
                    list.remove(at);
                }
            }
            Message::SpoofAsYandex => {
                if let Some(lists) = self.spoof.as_mut().and_then(|form| form.lists.as_mut()) {
                    lists.tracks = lists.yandex.clone();
                }
            }
            Message::SpoofSearch(which, text) => {
                let Some(form) = &mut self.spoof else { return Task::none() };
                form.search = Default::default();
                form.search[which as usize] = text.clone();
                form.search_seq += 1;
                form.found = None;
                if text.trim().is_empty() {
                    return Task::none();
                }
                let seq = form.search_seq;
                return Task::perform(background(|| std::thread::sleep(SPOOF_SEARCH_DELAY)), move |()| Message::SpoofSearchRun(which, seq));
            }
            Message::SpoofSearchRun(which, seq) => {
                let (Some(form), Some(token)) = (self.spoof.as_ref(), self.token()) else { return Task::none() };
                if form.search_seq != seq {
                    return Task::none();
                }
                let text = form.search[which as usize].trim().to_string();
                return Task::perform(background(move || spoof_search(which, &text, &token)), move |result| Message::SpoofFound(which, seq, result));
            }
            Message::SpoofFound(which, seq, result) => {
                let Some(form) = self.spoof.as_mut().filter(|form| form.search_seq == seq) else { return Task::none() };
                form.found = Some((which, result.unwrap_or_default()));
            }
            Message::SpoofAdd(at) => {
                let Some(form) = &mut self.spoof else { return Task::none() };
                let Some((which, found)) = form.found.take() else { return Task::none() };
                form.search = Default::default();
                let (Some(mut item), Some(lists)) = (found.into_iter().nth(at), form.lists.as_mut()) else { return Task::none() };
                let list = lists.list(which);
                if list.iter().any(|known| known.id == item.id) {
                    return self.notify_quick("Уже в списке".to_string());
                }
                item.disc = list.last().map_or(0, |last| last.disc);
                // Вставка исполнителя есть и у Яндекса, если трек уже его: подсвечиваем только новые в альбоме.
                item.added = form.kind == uncensor::Kind::Album;
                list.push(item);
            }
            Message::SpoofTitle(value) => {
                if let Some(form) = &mut self.spoof {
                    form.title = value;
                }
            }
            Message::SpoofArtists(value) => {
                if let Some(form) = &mut self.spoof {
                    form.artists = value;
                }
            }
            Message::SpoofCover(value) => {
                if let Some(form) = &mut self.spoof {
                    form.cover = value;
                }
            }
            Message::SpoofAutoToggle => {
                if let Some(form) = &mut self.spoof {
                    form.auto = !form.auto;
                }
            }
            Message::SpoofAudioClear => {
                if let Some(form) = &mut self.spoof {
                    form.audio = None;
                }
            }
            Message::SpoofCoverPick => {
                let owner = self.hwnd;
                return Task::perform(background(move || pick::image(owner, "Своя обложка")), Message::SpoofCoverChosen);
            }
            Message::SpoofAudioPick => {
                let owner = self.hwnd;
                return Task::perform(background(move || pick::audio(owner, "Свой аудиофайл").into_iter().next()), Message::SpoofAudioChosen);
            }
            Message::SpoofCoverChosen(path) => {
                let (Some(path), Some(form)) = (path, &mut self.spoof) else { return Task::none() };
                match spoof_copy("cover", &form.id, &path) {
                    Ok(copy) => form.cover = format!("{}{copy}", uncensor::LOCAL),
                    Err(e) => return self.notify_quick(e),
                }
            }
            Message::SpoofAudioChosen(path) => {
                let (Some(path), Some(form)) = (path, &mut self.spoof) else { return Task::none() };
                if audio_codec(&path.to_string_lossy()).is_none() {
                    return self.notify_quick("ASIS поддерживает MP3, M4A, AAC и FLAC. Выберите один из этих форматов.".to_string());
                }
                match spoof_copy("track", &form.id, &path) {
                    Ok(copy) => form.audio = Some(copy),
                    Err(e) => return self.notify_quick(e),
                }
            }
            Message::SpoofSave | Message::SpoofReset => {
                let Some(form) = self.spoof.clone() else { return Task::none() };
                self.dialog = None;
                let fields = if matches!(message, Message::SpoofReset) { serde_json::Map::new() } else { form.fields() };
                if let Err(e) = uncensor::set_own(form.kind, &form.id, fields) {
                    return self.notify_quick(e);
                }
                return self.spoof_applied(&form);
            }
            Message::SpoofTrack(Ok(tracks)) => {
                for fresh in tracks {
                    for list in [&mut self.queue, &mut self.playlist_tracks, &mut self.episodes] {
                        for track in list.iter_mut().filter(|track| track.id == fresh.id) {
                            let batch = track.batch.take();
                            *track = Track { batch, ..fresh.clone() };
                        }
                    }
                }
                self.save_session();
            }
            Message::SpoofTrack(Err(e)) => api::log(&format!("Подмена: трек не обновился: {e}")),
            Message::CaptionMinimize => {
                #[cfg(target_os="linux")]
                return window::latest().then(|id| id.map_or(Task::none(), |id|window::minimize(id,true)));
                #[cfg(windows)]
                if let Some(hwnd) = self.hwnd {
                    caption::minimize(hwnd);
                }
            }
            Message::CaptionCloseHover(hover) => self.caption_close_hover = hover,
            Message::CaptionRefresh => {
                frame_budget::refresh_visibility(self.hwnd);
                return self.sync_visibility();
            }
            Message::Tray(event) => match event {
                tray::Event::Show => {
                    #[cfg(windows)]
                    if let Some(hwnd) = self.hwnd {
                        show_window(hwnd);
                    }
                    return self.sync_visibility();
                }
                tray::Event::Settings => {
                    #[cfg(windows)]
                    if let Some(hwnd) = self.hwnd {
                        show_window(hwnd);
                    }
                    let vis = self.sync_visibility();
                    self.settings_tab = SettingsTab::Window;
                    return Task::batch([vis, self.update(Message::Open(Section::Settings))]);
                }
                tray::Event::Restart => {
                    restart();
                    return self.update(Message::Quit);
                }
                tray::Event::Toggle => return self.update(Message::Toggle),
                tray::Event::Next => return self.update(Message::Next),
                tray::Event::Previous => return self.update(Message::Previous),
                tray::Event::Quit => return self.update(Message::Quit),
            },
            Message::Media(event) => {
                let playing = self.active && !self.player.as_ref().is_none_or(Player::is_paused);
                match event {
                    media::Event::Play if !playing => return self.update(Message::Toggle),
                    media::Event::Pause if playing => return self.update(Message::Toggle),
                    media::Event::Play | media::Event::Pause => {}
                    media::Event::Toggle => return self.update(Message::Toggle),
                    media::Event::Next => return self.update(Message::Next),
                    media::Event::Previous => return self.update(Message::Previous),
                    #[cfg(target_os="linux")]
                    media::Event::Relative(forward,offset) => {
                        let Some(player)=self.player.as_ref() else { return Task::none() };
                        let current=player.position();
                        let target=if forward {current.saturating_add(offset)} else {current.saturating_sub(offset)};
                        let end=self.current_track().map_or(target,|track|track.duration);
                        return self.update(Message::Media(media::Event::Seek(target.min(end))));
                    }
                    #[cfg(target_os="linux")]
                    media::Event::Raise => return self.update(Message::LinkFromOutside(String::new())),
                    #[cfg(target_os="linux")]
                    media::Event::Quit => return self.update(Message::Quit),
                    media::Event::Seek(position) => {
                        self.seeking = Some(position.as_secs_f32());
                        return self.update(Message::SeekDone);
                    }
                }
            }
            Message::CoverFailed(id, uri) => {
                if !self.requested.borrow().get(&id).is_some_and(|u| Arc::ptr_eq(u,&uri)) {return Task::none();}
                self.requested.borrow_mut().remove(&id);
                self.cover_failed.borrow_mut().insert(id, Instant::now());
            }
            Message::Cover(id, uri, handle, accent) => {
                if !self.requested.borrow().get(&id).is_some_and(|u| Arc::ptr_eq(u,&uri)) {return Task::none();}
                self.requested.borrow_mut().remove(&id);
                self.cover_failed.borrow_mut().remove(&id);
                if let Some(track)=id.strip_prefix(WAVE_BIG) {
                    if self.current_track().is_none_or(|t|t.id!=track){return Task::none()}
                    if let Some(tint)=average_color(&handle){self.cover_tints.insert(track.into(),tint);}
                } else if !id.contains(':') || self.current_track().is_some_and(|t|t.id==id) {
                    if !self.cover_tints.contains_key(&id) {
                        if let Some(tint)=average_color(&handle){self.cover_tints.insert(id.clone(),tint);}
                    }
                }
                if !self.lite {self.cover_fades.insert(handle.id(),0.);}
                if let Some(color) = accent { self.sampled_accents.insert(handle.id(), color); }
                self.cover_sources.insert(id.clone(),uri);
                self.covers.insert(id, handle);
                self.sync_cover_palette();
            }
            Message::Play(section, index) => {
                self.linked_track = None;
                if section == Section::Search && matches!(self.search_tab, SearchTab::All | SearchTab::Tracks) {
                    if let Some(song) = self.results.get(index).filter(|track| !track.remember).cloned() {
                        return self.play_search_song(song);
                    }
                }
                if matches!(section,Section::History | Section::Block)
                    && opens_current(self.active || self.starting, self.current_track(), self.list(section).get(index)) {
                    return self.handle(Message::FullToggle);
                }
                if section == Section::Wave {
                    // Выбрали трек в очереди волны: сессия продолжается.
                    self.skip_feedback();
                } else {
                    let tracks = self.list(section).to_vec();
                    let title = match section {
                        Section::Playlists => match (&self.playlist, &self.album) {
                            (Some(list), Some(album)) if list.title.is_empty() => album.title.clone(),
                            (Some(list), _) => list.title.clone(),
                            _ => "Плейлист".to_string(),
                        },
                        Section::Search => "Поиск".to_string(),
                        Section::Artist => self.artist.as_ref().map_or_else(String::new, |a| a.name.clone()),
                        Section::Concert => self.concert.as_ref().map_or_else(String::new, |page| page.artist_name.clone()),
                        Section::History => "История".to_string(),
                        Section::Block => api::CHART_TITLE.into(),
                        Section::Dislikes => "Дизлайки".to_string(),
                        Section::Downloads => "Скачанное".to_string(),
                        _ => "Мне нравится".to_string(),
                    };
                    self.queue_from = match section {
                        Section::Playlists => self.playlist.clone().map_or(QueueFrom::Unknown, QueueFrom::List),
                        Section::Artist => self.artist.as_ref().map_or(QueueFrom::Unknown, |artist| QueueFrom::Artist(artist.id.clone())),
                        Section::Concert => self.concert.as_ref().and_then(|page| page.artist.clone()).map_or(QueueFrom::Unknown, QueueFrom::Artist),
                        Section::Search => QueueFrom::Search,
                        Section::History => QueueFrom::History,
                        Section::Block => QueueFrom::Unknown,
                        Section::Dislikes => QueueFrom::Dislikes,
                        Section::Downloads => QueueFrom::Downloads,
                        _ => QueueFrom::Likes,
                    };
                    return self.play_list(tracks, title, index);
                }
                return self.play(index);
            }
            Message::Traffic(action)=>return self.traffic_change(action),
            Message::ToggleVersion => return self.toggle_version(),
            Message::SourcePick(generation,action)=>return self.source_pick(generation,action),
            Message::Started(generation, requested, result) => {
                // Пока трек запускался, могли включить другой.
                if generation != self.play_id {
                    return Task::none();
                }
                if result.is_err() && requested == source_plan::Choice::PinService {
                    if let Some(recovery) = self.retry_replacement() { return recovery; }
                }
                self.starting = false;
                match result {
                    Ok(sound) => {
                        let preference = self.confirm_version(requested, &sound);
                        self.dj_learning.confirm(self.player.as_ref().is_some_and(Player::fading));
                        self.sound = Some(sound);
                        self.active = true;
                        // Уровень записи выбран до старта декодера. Не меняем уровень затухающего трека.
                        self.listen_tick = Some(Instant::now());
                        if let Some(listen) = self.listen.as_mut().filter(|listen| listen.started.is_none()) {
                            listen.started = Some(api::now_stamp());
                            uncensor::record_play_time(&listen.track);
                            if uncensor::catalog_enabled()
                                && (uncensor::is_synthetic_track_id(&listen.track) || uncensor::is_catalog_track(&listen.track))
                            {
                                let _ = uncensor::record_local_history(&listen.track);
                            }
                            let report = listen.report(0.0, None, true);
                            self.send_plays(vec![report]);
                        }
                        self.failures = 0;
                        self.save_session();
                        let resume = if let Some(place) = self.resume_seek.take() {
                            self.seeking = Some(place.as_secs_f32());
                            self.update(Message::SeekDone)
                        } else { Task::none() };
                        let index = self.current.unwrap_or(0);
                        let wave = if self.wave_queue {
                            let end = (index + QUEUE_COVERS_AROUND + 1).min(self.queue.len());
                            let covers = self.fetch_wave_covers(&self.queue[index.min(end)..end]);
                            Task::batch([covers, self.wave_refill(), self.wheel_load()])
                        } else { Task::none() };
                        return Task::batch([preference, resume, wave, self.words_load(index), self.start_search_wave()]);
                    }
                    Err(source_plan::Failure::Conflict(problem)) => {
                        self.unhold=false;
                        self.cross_plan=None;
                        self.dialog=Some(Dialog::SourceChoice(generation,problem));
                    }
                    Err(source_plan::Failure::Other(e)) => {
                        self.cancel_after_track();
                        self.unhold = false;
                        let skip = skippable(&e);
                        let task = self.fail(e);
                        self.failures += 1;
                        if let (Screen::Main(_), true, Some(next)) = (&self.screen, skip && self.failures <= MAX_FAILURES, self.next_index()) {
                            // Трек недоступен или сломан: ошибку показываем, а музыка идёт дальше.
                            // Без сети или при сбое Яндекса дальше было бы то же самое, поэтому стоим.
                            let error = self.error.clone();
                            let next = self.play(next);
                            self.error = error;
                            return next;
                        }
                        return task;
                    }
                }
            }
            Message::OutputChanged => {
                // Refresh even on pause. Route events do not advance the playback clock.
                if self.active && !self.seeks.pending() {
                    if let Some(p)=&self.player { self.position=p.position(); }
                }
            }
            Message::RetryOutput => {
                if let Some(p)=&self.player { p.retry_output(); }
            }
            Message::Toggle => {
                if self.active && self.player.as_ref().is_some_and(|p|p.toggle_waiting()) {
                    return Task::none();
                }
                // A user pause during decoder startup or a pending resume
                // must survive the final asynchronous seek completion.
                if self.starting {
                    self.starting_paused = !self.starting_paused;
                    self.unhold = self.resume_seek.is_some() && !self.starting_paused;
                    if let Some(player) = &self.player {
                        player.hold_next(self.starting_paused || self.resume_seek.is_some());
                        if (!player.is_empty() || player.fading()) && player.is_paused() != self.starting_paused {
                            player.toggle();
                        }
                    }
                    return Task::none();
                }
                if self.seeks.pending() && self.unhold {
                    self.unhold = false;
                    return Task::none();
                }
                // Трек доиграл: кнопка запускает его заново.
                if let (false, false, Some(index)) = (self.active, self.starting, self.current) {
                    return self.play(index);
                }
                self.listen_count();
                if let Some(p) = self.player.clone() {
                    p.toggle();
                    if p.is_paused() {
                        // При паузе тики останавливаются до следующего запуска.
                        // Сохраняем реальную позицию для обеих шкал.
                        if !self.seeks.pending() { self.position = p.position(); }
                        self.progress_save(false);
                    }
                    // Пауза у самого конца паузой не считается, как и в официальном клиенте.
                    if p.is_paused() && self.current_track().is_some_and(|t| t.duration.saturating_sub(p.position()) > Duration::from_millis(200)) {
                        if let Some(listen) = self.listen.as_mut() {
                            listen.pause = true;
                        }
                    }
                }
                self.save_session();
            }
            Message::Next => {
                if let Some(after) = self.after_track.as_mut() {
                    if after.phase != WaveBoundary::Ready {
                        if after.phase != WaveBoundary::Finished { after.phase = WaveBoundary::Skip; }
                        return self.notify_quick("Загружаем первый трек волны".into());
                    }
                }
                if self.active && self.dj && !self.studio.pure && !self.muted {
                    if let Some(player) = self.player.as_ref().filter(|p| !p.is_paused()) {
                        self.dj_learning.react(player.position().as_secs_f32(), true);
                    }
                }
                if let Some(next) = self.next_index() {
                    let paused=(self.active && self.player.as_ref().is_some_and(|p|p.is_paused())) || (self.starting && self.starting_paused);
                    self.cross_plan=if self.forward_blend && !paused && self.dj && !self.studio.pure && !self.muted && self.active && !self.seeks.pending() {
                        self.player.as_ref().filter(|p|!p.reconnecting() && !p.is_empty())
                            .and_then(|p|dj::quick(self.current_track()?,self.queue.get(next)?,p.position().as_secs_f32()))
                    }else{None};
                    if paused {self.restart=Some(true);}
                    self.skip_feedback();
                    self.change_reason = Some("skip");
                    return self.play(next);
                }
                return self.continue_album(true);
            }
            Message::Previous => {
                self.cross_plan = None;
                if let Some(player) = &self.player { player.cancel_transition(); }
                if self.active && (self.position >= PREVIOUS_RESTART || self.current == Some(0)) {
                    self.seeking = Some(0.0);
                    return self.update(Message::SeekDone);
                }
                if let Some(i) = self.current.and_then(|i| (0..i).rev().find(|&at| Self::is_track_playable(&self.queue[at]))) {
                    self.skip_feedback();
                    self.change_reason = Some("back_skip");
                    return self.play(i);
                }
            }
            Message::Tick => {
                frame_budget::refresh_visibility(self.hwnd);
                // A queued resume is not audible. Do not report listening, schedule
                // another transition or mistake the stopped output for the end.
                if self.player.as_ref().is_some_and(Player::reconnecting) {return Task::none()}
                let dl_sync = if uncensor::version() != self.downloads_uncensor_version {
                    self.sync_catalog_and_downloads()
                } else {
                    Task::none()
                };
                if self.active && self.progress_at.is_none_or(|at| at.elapsed() >= PROGRESS_SAVE) && self.player.as_ref().is_some_and(|p| !p.is_paused()) {
                    self.progress_save(false);
                }
                self.preload_next();
                self.listen_count();
                // An in-flight seek still exposes the old playhead and can
                // look like EOF. Do not select or start another track yet.
                if self.seeks.pending() { return dl_sync; }
                if let Some(listen) = self.listen.as_ref().filter(|listen| listen.started.is_some() && listen.played >= self.listen_next) {
                    let report = listen.report(self.position.as_secs_f32(), Some("in_progress"), false);
                    self.listen_next += LISTEN_REPORT;
                    self.send_plays(vec![report]);
                }
                if let (true, Some(p)) = (self.active, &self.player) {
                    self.position = p.position();
                    if self.dj && !self.studio.pure && !self.muted && !p.is_paused() {
                        self.dj_learning.react(self.position.as_secs_f32(), false);
                    }
                    if self.session_at.is_none_or(|at| at.elapsed() >= SESSION_SAVE) {
                        self.save_session();
                    }
                    if let Some((next, plan)) = self.cross_next() {
                        if let Some(track) = self.current_track().cloned() {
                            self.feedback("trackFinished", Some(&track), Some(self.position.as_secs_f32()));
                        }
                        self.change_reason = Some("finish");
                        self.cross_plan = Some(plan);
                        return Task::batch([self.play(next), dl_sync]);
                    }
                    let Some(p) = &self.player else { return dl_sync };
                    if p.is_empty() && self.seeking.is_none() {
                        self.active = false;
                        if let Some(track) = self.current_track().cloned() {
                            self.feedback("trackFinished", Some(&track), Some(track.duration.as_secs_f32()));
                        }
                        self.change_reason = Some("finish");
                        if let Some(after) = self.after_track.as_mut() {
                            if after.phase != WaveBoundary::Ready {
                                after.phase = WaveBoundary::Finished;
                                self.listen_finish();
                                return dl_sync;
                            }
                        }
                        if self.album_request.is_some() {
                            self.listen_finish();
                            return dl_sync;
                        }
                        if let (Repeat::One, Some(index)) = (self.active_repeat(), self.current) {
                            return Task::batch([self.play(index), dl_sync]);
                        }
                        if let Some(next) = self.next_index() {
                            return Task::batch([self.play(next), dl_sync]);
                        }
                        self.listen_finish();
                        return Task::batch([self.continue_album(false), dl_sync]);
                    }
                }
                return dl_sync;
            }
            Message::Seek(value) => {
                self.dj_learning.interrupt();
                self.seeking = Some(value);
            }
            // Трек после перезапуска ещё не запущен: перемотка только запоминает место.
            Message::SeekDone if self.resume.is_some() => {
                if let Some(value) = self.seeking.take() {
                    let place = Duration::from_secs_f32(value.max(0.0));
                    self.position = place;
                    self.resume = Some(place);
                    self.resume_for = self.current_track().map(|track| track.id.clone());
                }
            }
            Message::SeekDone => {
                if let (Some(value), Some(p)) = (self.seeking.take(), self.player.clone()) {
                    self.dj_learning.interrupt();
                    if !value.is_finite() { return Task::none(); }
                    let position = Duration::from_secs_f32(value.max(0.0));
                    self.position = position;
                    // Перемотка к месту прошлого запуска — не перемотка пользователя.
                    if !self.unhold {
                        if let Some(listen) = self.listen.as_mut() {
                            listen.seek = true;
                        }
                    }
                    if self.starting {
                        self.resume_seek = Some(position);
                        self.unhold = !self.starting_paused;
                        p.hold_next(true);
                        return Task::none();
                    }
                    if self.active && !self.seeks.pending() && p.is_empty() {
                        // The track ended while the user was dragging.
                        // Re-open this item instead of seeking an empty sink.
                        if let Some(index) = self.current {
                            self.restart = Some(p.is_paused());
                            self.resume = Some(position);
                            self.resume_for = self.current_track().map(|t| t.id.clone());
                            return self.play(index);
                        }
                    }
                    if self.active && self.seeks.submit(position) {
                        return self.dispatch_seek(p, position);
                    }
                }
            }
            Message::Seeked(generation, result) => {
                if generation != self.play_id || !self.seeks.pending() { return Task::none(); }
                if let Some(next) = self.seeks.complete(result.is_ok()) {
                    if let Some(p) = self.player.clone() { return self.dispatch_seek(p, next); }
                    self.seeks = crossfade::Seeks::default();
                    return Task::none();
                }
                if std::mem::take(&mut self.unhold) {
                    if let Some(p) = self.player.as_ref().filter(|p| p.is_paused()) {
                        p.toggle();
                    }
                }
                if let Err(e) = result {
                    self.error = Some(e);
                } else if self.active && self.dj && !self.studio.pure && self.seeking.is_none()
                    && self.player.as_ref().is_some_and(|p| !p.is_paused()) {
                    // Refresh from the actual decoder now, even when the
                    // hidden window normally ticks just once per second.
                    return self.handle(Message::Tick);
                }
            }
            Message::SeekBy(step) => {
                let Some(end) = self.current_track().map(|track| track.duration.as_secs_f32()).filter(|_| self.active || self.resume.is_some()) else { return Task::none() };
                // До первого запуска после перезапуска перемотка запоминает место: см. SeekDone.
                let from = self.seeking.unwrap_or(self.position.as_secs_f32());
                self.seeking = Some((from + step).clamp(0.0, (end - 1.0).max(0.0)));
                return self.update(Message::SeekDone);
            }
            // Шагов, а не долей: размер шага — в настройках.
            // Громкость встаёт на ровную сетку шага: с 26 % шагом 5 — на 30 %, а не на 31 %.
            Message::VolumeBy(steps) => {
                let now=if self.muted {0.}else{volume_scale::position(self.volume)};
                if self.muted && steps<=0.{return Task::none()}
                let next=volume_scale::step(now,self.volume_step,steps>0.);
                let task=self.handle(Message::Volume(volume_scale::gain(next)));
                return Task::batch([task,self.notify_quick(format!("Громкость {}",volume_scale::label(next)))]);
            }
            Message::VolumeWheel(notches) => {
                if let Some(steps) = self.wheel_steps(notches).filter(|_| self.volume_wheel) {
                    return self.handle(Message::VolumeBy(steps));
                }
            }
            Message::VolumeWheelToggle => {
                self.volume_wheel = !self.volume_wheel;
                self.save_settings();
            }
            Message::TrackStyleSet(style) => {
                self.track_style = style;
                self.save_settings();
            }
            Message::VolumeStepSet(step) => {
                self.volume_step = step;
                self.volume_step_text = step.to_string();
                self.save_settings();
            }
            Message::VolumeStepText(value) => {
                if let Some(step) = value.trim().trim_end_matches('%').trim().parse::<u8>().ok().filter(|step| (1..=settings::VOLUME_STEP_MAX).contains(step)) {
                    self.volume_step = step;
                    self.save_settings();
                }
                self.volume_step_text = value;
            }
            Message::SpeedStepText(value) => {
                if let Some(step) = parse_number(&value).filter(|step| (settings::SPEED_STEP_MIN..=settings::SPEED_STEP_MAX).contains(step)) {
                    self.speed_step = (step * 100.0).round() / 100.0;
                    self.save_settings();
                }
                self.speed_step_text = value;
            }
            Message::SpeedText(value) => {
                if let Some(speed) = parse_number(&value).filter(|speed| (settings::SPEED_MIN..=settings::SPEED_MAX).contains(speed)) {
                    self.speed = (speed * 100.0).round() / 100.0;
                    self.apply_speed();
                    self.save_settings();
                }
                self.speed_text = value;
            }
            Message::LikeCurrent => {
                if let Some(track) = self.current_track().cloned() {
                    return self.handle(Message::Like(track));
                }
            }
            Message::DislikeCurrent => {
                if let Some(track) = self.current_track().cloned() {
                    return self.handle(Message::Dislike(track));
                }
            }
            // Кадры обрабатывает update.
            Message::Frame(_) => {}
            Message::Volume(volume) => {
                self.volume = volume;
                self.muted = false;
                self.apply_volume();
                self.clip_volume();
                self.save_settings();
            }
        }
        Task::none()
    }

    fn skip_feedback(&self) {
        if let (true, Some(track), Some(p)) = (self.active, self.current_track(), &self.player) {
            self.feedback("skip", Some(track), Some(p.position().as_secs_f32()));
        }
    }

    fn subscription(&self) -> Subscription<Message> {
        let visible = caption::visible();
        let ticks = match &self.screen {
            Screen::Main(_) if self.active && self.is_playing() && !self.player.as_ref().is_some_and(Player::reconnecting) => time::every(self.tick_interval()).map(|_| Message::Tick),
            _ => Subscription::none(),
        };
        // Клипу хватает 60 кадров в секунду: окно не перерисовывается на каждый кадр монитора
        // (на 240 Гц это вчетверо больше работы видеокарте, а нового кадра видео нет).
        let frames = if !visible {
            Subscription::none()
        } else if !frame_budget::focused() && self.animating() {
            time::every(frame_budget::delay(16)).map(|_| Message::Frame(Instant::now()))
        } else if self.ui_animating() {
            window::frames().map(Message::Frame)
        } else if self.animating() {
            time::every(CLIP_FRAME).map(|_| Message::Frame(Instant::now()))
        } else {
            Subscription::none()
        };
        let online = if self.offline { time::every(ONLINE_CHECK).map(|_| Message::OnlineCheck) } else { Subscription::none() };
        let sync = match &self.screen {
            Screen::Main(_) if !self.offline && self.uid.is_some() => time::every(if visible && frame_budget::focused() { SYNC_EVERY } else { SYNC_HIDDEN }).map(|_| Message::SyncTick),
            _ => Subscription::none(),
        };
        let look = if self.look == Look::System && visible { time::every(SYSTEM_LOOK_CHECK).map(|_| Message::SystemLookCheck) } else { Subscription::none() };
        let updates = if self.upd.auto && self.preview.is_none() { time::every(UPDATE_EVERY).map(|_| Message::UpdateCheck(false)) } else { Subscription::none() };
        let references = if self.studio.unlocked() && (self.studio.editor.as_ref().is_some_and(library_editor::Editor::posting) || self.player.as_ref().is_some_and(Player::reference_playing)) {
            time::every(Duration::from_millis(if self.player.as_ref().is_some_and(Player::image_check_playing) {80} else {500})).map(|_|Message::Studio(studio::Action::RefreshStatus))
        } else { Subscription::none() };
        let stop_scroll = if self.queue_scroll.is_some() {
            event::listen_with(|event,_,_|match event {
                Event::Mouse(mouse::Event::WheelScrolled{..} | mouse::Event::ButtonPressed(_)) |
                Event::Keyboard(keyboard::Event::KeyPressed{..}) | Event::Touch(_) =>Some(Message::StopScroll),
                _=>None,
            })
        } else { Subscription::none() };
        let output=Subscription::run(player::route_events).map(|()| Message::OutputChanged);
        Subscription::batch([ticks, frames, online, look, sync, updates, references, self.song_drops(),stop_scroll,output]).pipe_media()
    }

    fn view(&self) -> Element<'_, Message> {
        if !caption::visible() {
            return Space::new().into();
        }
        if let Some(page)=self.legal {return self.legal_page(page)}
        if let Some(p)=&self.portrait {
            let action=|s:&'static str,m|button(text(s).size(18)).on_press(m).padding([10,16]).style(ui::secondary);
            let mut side=row![text(p.name.clone()).size(20).width(Length::Fill)].align_y(Alignment::Center).spacing(10);
            if p.urls.len()>1{
                side=side.push(action("‹",Message::PortraitMove(-1))).push(text(format!("{} / {}",p.index+1,p.urls.len()))).push(action("›",Message::PortraitMove(1)));
            }
            side=side.push(action(if p.zoom {"Вписать"}else{"Увеличить"},Message::PortraitZoom)).push(action("Закрыть",Message::PortraitClose));
            let frame:Element<'_,Message>=match &p.image {
                Some(photo)=>button(image(photo.clone()).width(Length::Fill).height(Length::Fill).content_fit(if p.zoom{iced::ContentFit::Cover}else{iced::ContentFit::Contain})).width(Length::Fill).height(Length::Fill).style(ui::ghost).on_press(Message::PortraitZoom).into(),
                None=>container(text("Фото недоступно")).center(Length::Fill).into(),
            };
            return container(column![side,frame].spacing(10)).padding(Padding::new(18.).top(caption::HEIGHT+10.)).center(Length::Fill).into()
        }
        match &self.screen {
            Screen::Login(opened) => self.view_login(*opened),
            // Пока экран загрузки закрывает всё, страницу под ним не собираем.
            Screen::Main(_) => match self.splash_level() {
                Some(level) if level >= 1.0 => self.view_splash(1.0),
                Some(level) if level > 0.0 => stack![self.view_main(), self.view_splash(level)].into(),
                #[cfg(target_os="linux")]
                _ if self.session_health.temporary => {
                    let state = &self.session_health;
                    let save = button(text(if state.saving { "Сохранение…" } else { "Сохранить вход" }).size(14))
                        .style(ui::accent).padding([6,12]).on_press_maybe((!state.saving).then_some(Message::KeepLogin(state.generation)));
                    column![
                        container(row![text("Вход только до закрытия ASIS. Разблокируйте связку ключей Linux.")
                            .size(14).width(Length::Fill),save].spacing(10).align_y(Alignment::Center))
                            .padding([8,14]).style(ui::root),self.view_main()
                    ].into()
                }
                _ => self.view_main(),
            },
        }
    }

    /// Насколько виден экран загрузки: 1 — целиком, `None` — уже ушёл.
    fn splash_level(&self) -> Option<f32> {
        let (_, closing) = self.splash?;
        let Some(at) = closing else { return Some(1.0) };
        let gone = at.elapsed().as_secs_f32() / SPLASH_FADE.as_secs_f32();
        // Время ухода может быть впереди: экран держится не меньше `SPLASH_MIN`.
        if Instant::now() < at { Some(1.0) } else { Some(1.0 - anim::ease_out(gone.min(1.0))) }
    }

    /// Аккаунт пришёл: экран загрузки уходит, но не раньше, чем через `SPLASH_MIN` после запуска.
    fn splash_close(&mut self) {
        if let Some((shown, closing @ None)) = &mut self.splash {
            if !matches!(self.preview, Some(Preview::Splash)) {
                *closing = Some((*shown + SPLASH_MIN).max(Instant::now()));
            }
        }
    }

    /// Экран загрузки, как у Tune Client: значок Tune и название, под ними бегущая полоса.
    fn view_splash(&self, level: f32) -> Element<'_, Message> {
        let logo = ui::logo_handle();
        let since = self.splash.map_or(0.0, |(shown, _)| shown.elapsed().as_secs_f32());
        let rise = anim::ease_out((since / 0.5).min(1.0));
        let alpha = level * rise;
        let mark = image(logo).width(72).height(72).opacity(alpha);
        let name = text("ASIS").size(30).font(ui::font_headline()).color(ui::c().strong.scale_alpha(alpha));
        // Полоса: блик пробегает за 1,1 секунды, с разгоном и торможением.
        let cycle = (since % 1.1) / 1.1;
        let eased = if cycle < 0.5 { 2.0 * cycle * cycle } else { 1.0 - (-2.0 * cycle + 2.0).powi(2) / 2.0 };
        let (width, glint) = (SPLASH_BAR, SPLASH_BAR * 0.4);
        let x = (-0.8 + 2.6 * eased) * width - glint;
        let (start, end) = (x.max(0.0), (x + glint).min(width));
        let accent = ui::c().accent;
        let shine = container(Space::new()).width((end - start).max(0.0)).height(3).style(move |_| {
            let gradient = iced::gradient::Linear::new(iced::Radians(std::f32::consts::FRAC_PI_2)).add_stop(0.0, accent.scale_alpha(0.0)).add_stop(0.5, accent.scale_alpha(alpha)).add_stop(1.0, accent.scale_alpha(0.0));
            container::Style::default().background(iced::Background::Gradient(gradient.into())).border(iced::border::rounded(2))
        });
        let track = ui::c().muted.scale_alpha(0.44 * alpha);
        let bar = container(row![Space::new().width(start), shine]).width(width).height(3).clip(true).style(move |_| container::Style::default().background(track).border(iced::border::rounded(2)));
        let closing=self.splash.and_then(|(shown,closing)|closing.map(|at|at.saturating_duration_since(shown).as_secs_f32()));
        let byline=text(legal::BYLINE).size(13).color(ui::c().muted.scale_alpha(alpha*legal::credit_alpha(since,closing)));
        let content = column![mark, name, container(byline).height(18), bar].spacing(10).align_x(Alignment::Center);
        let content = container(column![content].padding(Padding::ZERO.top(10.0 * (1.0 - rise)))).center(Length::Fill);
        let back = ui::c().base.scale_alpha(level);
        let screen = container(content).width(Length::Fill).height(Length::Fill).style(move |_| container::Style::default().background(back));
        // Пока экран уходит, он не мешает щёлкать по странице под ним.
        let screen = reveal(screen).inert(level < 1.0);
        if level >= 1.0 { stack![screen, self.view_caption()].into() } else { screen.into() }
    }

    /// Фон темы под окном: картинка, поверх живое видео, частицы и эффекты.
    fn view_backdrop(&self) -> Option<Element<'_, Message>> {
        if !self.skin.has_backdrop() {
            return None;
        }
        let poster = skin::poster(self.skin)?;
        let spec = skin::spec(self.skin);
        let prefs = self.themes.get(self.skin);
        let poster = image(poster).content_fit(iced::ContentFit::Cover).width(Length::Fill).height(Length::Fill);
        // Картинку приглушаем так же, как шейдер: переход до его первого кадра незаметен.
        let shade = 0.1 + prefs.dim * 0.85;
        let dim_color = iced::Color { a: shade, ..spec.dim_color };
        let dim = container(Space::new()).width(Length::Fill).height(Length::Fill).style(move |_| container::Style::default().background(dim_color));
        Some(stack![poster, dim, iced::widget::shader(self.backdrop_program()).width(Length::Fill).height(Length::Fill)].into())
    }

    /// Фон темы с настройками: из него же стекло панелей берёт кадр, яркость и размытие.
    fn backdrop_program(&self) -> video::Backdrop {
        let spec = skin::spec(self.skin);
        let prefs = self.themes.get(self.skin);
        let video = (self.skin == Skin::Aquarium).then_some(self.backdrop.as_ref()).flatten();
        let mut backdrop = video::Backdrop::new(video, skin::backdrop_frame(self.skin));
        backdrop.animate_video = video.is_some() && !self.backdrop_hold();
        backdrop.bright = 1.0 - prefs.dim * 0.9;
        backdrop.saturation = spec.saturation;
        backdrop.contrast = spec.contrast;
        backdrop.focus = spec.focus;
        backdrop.vignette_center = spec.vignette_center;
        backdrop.vignette_edge = spec.vignette_edge;
        backdrop.blur = prefs.backdrop_blur * BACKDROP_BLUR_MAX;
        backdrop.particles = if prefs.particles && !self.lite { spec.particles } else { video::Particles::None };
        backdrop.eyes = spec.eyes_reactive && prefs.reactive && !self.lite;
        if backdrop.eyes {
            let active_gain = if self.is_playing() && !self.muted {
                self.player.as_ref().map_or(self.volume, Player::active_volume).max(0.05)
            } else { 0.0 };
            backdrop.audio = self.player.as_ref().map(|p| (p.levels_handle(), active_gain));
        }
        backdrop
    }

    /// Стекло под панелью темы: размытый кусок фона, а с Liquid Glass — и преломление.
    /// `extra` — насколько эта панель плотнее основной (плеер чуть плотнее страницы).
    fn under_glass<'a>(&self, panel: Element<'a, Message>, slot: u32, extra: f32) -> Element<'a, Message> {
        if !self.skin.has_backdrop() {
            return panel;
        }
        let spec = skin::spec(self.skin);
        let prefs = self.themes.get(self.skin);
        let tint = iced::Color { a: (0.1 + prefs.panel_density * 0.8 + extra).min(0.97), ..spec.panel_color };
        let glass = if self.glass.on { 0.2 + self.glass.strength * 0.8 } else { 0.0 };
        let program = video::Backdrop::panel(&self.backdrop_program(), slot, video::Panel { radius: 12.0, tint, blur: prefs.panel_blur * PANEL_BLUR_MAX, glass, glow: spec.glass_glow, edge_glow: spec.edge_glow });
        stack![panel].push_under(iced::widget::shader(program).width(Length::Fill).height(Length::Fill)).into()
    }

    fn view_login(&self, opened: bool) -> Element<'_, Message> {
        let mut content = column![ui::brand(76.0), text("ASIS").size(36).font(ui::font_headline()).color(ui::c().strong)]
            .spacing(14).align_x(Alignment::Center);
        #[cfg(target_os="linux")]
        if self.session_health.reading {
            return container(content.push(text("Восстанавливаем вход…").color(ui::c().muted))).center(Length::Fill).style(ui::root).into();
        }
        #[cfg(target_os="linux")]
        if !opened && api::has_session_file() {
            content = content.push(button(text("Восстановить вход")).padding([10,20]).style(ui::accent).on_press(Message::RestoreLogin))
                .push(text("Для восстановления нужна разблокированная связка ключей Linux и secret-tool.").size(14).color(ui::c().muted));
        }
        if opened {
            content = content.push(text("Войдите в аккаунт Яндекса в открывшемся окне").color(ui::c().muted));
        } else {
            content = content
                .push(text("Для музыки нужен аккаунт Яндекса").color(ui::c().muted))
                .push(shine(button(text("Войти через Яндекс").font(ui::font_headline())).padding([10, 20]).style(ui::accent).on_press(Message::LoginOpen), 24.0));
        }
        if let Some(error) = &self.error {
            content = content.push(text(human_error(error)).color(ui::c().danger));
        }
        content=content.push(button(text(legal::TITLE).size(14)).style(ui::ghost).padding([9,12]).on_press(Message::Legal(Some(0))));
        stack![container(content).center(Length::Fill).style(ui::root), self.view_caption()].into()
    }

    fn view_main(&self) -> Element<'_, Message> {
        let page: Element<'_, Message> = match self.section {
            Section::Home | Section::Books | Section::Kids | Section::Landing => self.view_home(),
            Section::Queue => self.view_queue(),
            Section::Lyrics if self.full_fade.item.is_some() => Space::new().into(),
            Section::Lyrics => self.view_lyrics(),
            Section::Settings => self.view_settings(),
            Section::Customize => self.view_customize(),
            Section::Discography => self.view_discography(),
            Section::Tag => self.view_tag(),
            Section::Block => self.view_block(),
            Section::History => self.view_history(),
            Section::Dislikes => self.view_dislikes(),
            Section::Downloads => self.view_track_page("Скачанное", &self.download_tracks, "Скачайте треки через меню «…» — они будут играть и без интернета", Section::Downloads),
            Section::Wave => self.view_wave(),
            Section::Collection => self.view_collection(),
            Section::Likes => self.view_likes(),
            Section::Playlists => self.view_playlists(),
            Section::Artist => self.view_artist(),
            Section::Albums => self.view_card_page("Альбомы", &self.liked_albums, ALBUM_COVER, false, "Здесь появятся альбомы, которые вам понравились"),
            Section::Artists if !self.top_artists.is_empty() => self.view_artists(),
            Section::Artists => self.view_card_page("Исполнители", &self.liked_artists, ARTIST_COVER, true, "Здесь появятся исполнители, которые вам понравились"),
            Section::Search => self.view_search(),
            Section::Clips => self.view_clips(),
            Section::Concerts => self.view_concerts(),
            Section::Concert => self.view_concert(),
        };
        // Альбома, исполнителя или плейлиста нет у Яндекса: страница, как в оригинале, а не плашка.
        let missing = self.error.as_deref().is_some_and(|error| error.starts_with("Яндекс ответил 404")) && matches!(self.section, Section::Playlists | Section::Artist | Section::Landing | Section::Block);
        let page = if missing { view_missing() } else { page };
        // Вместо затухания самой страницы её на миг закрывает фон и плавно уходит.
        let rest = 1.0 - anim::ease_out(1.0 - self.page_veil);
        // Закрывающийся текст уходит вниз и тает, разгоняясь, как у Tune Client.
        let (rest, shift) = match self.lyrics_closing.filter(|_| is_overlay(self.section)) {
            Some(level) => (level * level, (0.0, LYRICS_RISE)),
            None => (rest, self.page_shift),
        };
        let veil = if self.skin.has_backdrop() { iced::Color::TRANSPARENT } else { ui::c().content.scale_alpha(rest) };
        // Сдвинутая страница обрезается по своему месту: на трекбар и боковую панель не заезжает.
        let page: Element<'_, Message> = reveal(page).shift(shift.0 * rest, shift.1 * rest).veil(veil).clip().into();
        let page: Element<'_, Message> = match &self.red_alert {
            // Как у оригинала: заметная полоса над страницей, кнопка ведёт на сайт Плюса.
            Some(alert) => {
                let white = |_: &iced::Theme, status: button::Status| button::Style {
                    background: Some(iced::Background::Color(if status == button::Status::Hovered { iced::Color::from_rgb(0.9, 0.9, 0.9) } else { iced::Color::WHITE })),
                    text_color: iced::Color::BLACK,
                    border: iced::border::rounded(24),
                    ..button::Style::default()
                };
                let line = row![
                    ui::icon(ui::INFO, 20.0, iced::Color::WHITE),
                    text(alert.text.clone()).color(iced::Color::WHITE).width(Length::Fill),
                    shine(button(text(alert.button.clone()).font(ui::font_medium()).color(iced::Color::BLACK)).padding([6, 14]).style(white).on_press(Message::OpenUrl(alert.href.clone())), 24.0),
                ]
                .spacing(12)
                .align_y(Alignment::Center);
                let red = ui::c().danger;
                let bar = container(line).width(Length::Fill).padding([10, 16]).style(move |_| container::Style::default().background(red).border(iced::border::rounded(12)));
                column![bar, page].spacing(12).height(Length::Fill).into()
            }
            None => page,
        };
        let page = page_with_top_button(
            page,
            self.list_offset,
            self.queue_scroll.is_none() && self.scroll_wait.is_none()
                && !matches!(self.section, Section::Lyrics | Section::Wave),
        );
        let mut page = column![page].spacing(12).height(Length::Fill);
        if self.offline {
            let mut line = row![ui::icon(ui::OFFLINE, 20.0, ui::c().muted), text("Нет подключения к интернету. Скачанное слушать можно, остальное загрузится, когда связь вернётся").color(ui::c().text).width(Length::Fill)].spacing(12).align_y(Alignment::Center);
            if !self.downloads.is_empty() && self.section != Section::Downloads {
                line = line.push(shine(button(text("Скачанное").color(ui::c().text)).padding([6, 14]).style(ui::secondary).on_press(Message::Open(Section::Downloads)), 24.0));
            }
            page = page.push(container(line).width(Length::Fill).padding([10, 16]).style(ui::tile));
        }
        if self.uploading > 0 {
            let line = row![ui::icon(ui::PLUS, 20.0, ui::c().accent), text(format!("Загружаем {}: {}", if self.uploading == 1 { "трек" } else { "треки" }, self.uploading)).color(ui::c().text).width(Length::Fill)].spacing(12).align_y(Alignment::Center);
            page = page.push(container(line).width(Length::Fill).padding([10, 16]).style(ui::tile));
        }
        if let Some(track) = &self.uc_now {
            let at = (self.uc_done + self.uc_failed.len() + 1).min(self.uc_batch.max(1));
            let label = if self.uc_batch > 1 { format!("Загружаем без цензуры {at} из {}: {}", self.uc_batch, track.title) } else { format!("Загружаем без цензуры: {}", track.title) };
            let line = row![ui::icon(ui::UPLOAD, 20.0, ui::c().accent), text(label).color(ui::c().text).width(Length::Fill).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center).clip(true);
            page = page.push(container(line).width(Length::Fill).padding([10, 16]).style(ui::tile));
        }
        if matches!(self.section, Section::Downloads | Section::Likes | Section::Playlists) {
            let busy = self.download_now.is_some() || self.batch.preparing;
            if busy || !self.batch.summary.is_empty() || !self.batch.retry.is_empty() {
                let info = if busy {
                    let status = self.batch.status(self.download_done,self.download_batch,self.download_failed);
                    if self.batch.preparing {format!("{status} · проверяем список")} else {status}
                } else if self.batch.summary.is_empty() {
                    format!("Осталось скачать {}",self.batch.retry.len())
                } else {self.batch.summary.clone()};
                let mut line = row![ui::icon(ui::DOWNLOAD, 20.0, ui::c().accent), text(info).color(ui::c().text).width(Length::Fill)].spacing(12).align_y(Alignment::Center);
                if busy || !self.batch.retry.is_empty() {
                    let (label, action) = if busy { ("Остановить",Some(Message::DownloadStop)) }
                        else if self.offline { ("Нет сети",None) }
                        else { ("Продолжить",Some(Message::DownloadResume)) };
                    line = line.push(shine(button(text(label).color(ui::c().text)).padding([6,14]).style(ui::secondary).on_press_maybe(action),24.0));
                }
                if !busy {
                    line = line.push(button(text(if self.batch.retry.is_empty() {"Закрыть"} else {"Отменить очередь"}).color(ui::c().text)).padding([6,10]).style(ui::secondary).on_press(Message::DismissDownloads));
                }
                page = page.push(container(line).width(Length::Fill).padding([10,16]).style(ui::tile));
            }
        }
        if let Some(error) = self.error.as_ref().filter(|_| !missing) {
            // Плашка с понятным текстом: подробности ошибки нужны только в журнале.
            let mut line = row![ui::icon(ui::INFO, 20.0, ui::c().danger), text(human_error(error)).color(ui::c().text).width(Length::Fill)].spacing(12).align_y(Alignment::Center);
            if self.retry.is_some() {
                line = line.push(shine(button(text("Повторить").color(ui::c().text)).padding([6, 14]).style(ui::secondary).on_press(Message::Retry), 24.0));
            }
            page = page.push(container(line).width(Length::Fill).padding([10, 16]).style(ui::tile));
        }
        let page = container(page).padding(24).width(Length::Fill).height(Length::Fill).style(ui::content).clip(true);
        let mut main = column![self.under_glass(page.into(), video::SLOT_CONTENT, 0.0)].spacing(12);
        if let Some(bar) = self.view_bar() {
            main = main.push(self.under_glass(bar, video::SLOT_PLAYER, 0.12));
        }
        let main: Element<'_, Message> = container(main).padding(Padding::ZERO.right(12).bottom(12)).width(Length::Fill).height(Length::Fill).into();
        let columns = column![Space::new().height(caption::HEIGHT), row![self.view_sidebar(), main]];
        let base = container(columns).width(Length::Fill).height(Length::Fill).style(ui::root);
        // Окно клипа непрозрачно и на всё окно: что под ним, не рисуем.
        let covered = self.clip.is_some();
        let mut layers = stack![];
        if let Some(backdrop) = self.view_backdrop().filter(|_| !covered) {
            layers = layers.push(backdrop);
        }
        // Tiny-skia cannot draw the GPU shader. Do not let the library
        // show through the player gradient in the software renderer.
        let sheet_up = self.full_fade.item.is_some() && self.full_fade.shown() >= 0.999;
        let mut layers = layers.push(anim::covered(base, covered || sheet_up));
        if let Some(full) = self.view_full() {
            layers = layers.push(anim::covered(full, covered));
        }
        if let Some(clip) = self.view_clip() {
            layers = layers.push(clip);
        }
        if !covered {
            if let Some(reason)=self.player.as_ref().and_then(Player::output_problem) {
                let retry=button(text("Повторить подключение").font(ui::font_medium()).size(14))
                    .padding([7,13]).style(ui::accent).on_press(Message::RetryOutput);
                let line=row![ui::icon(ui::INFO,18.,ui::c().danger),
                    text(reason).size(14).color(ui::c().text).width(Length::Fill),retry]
                    .spacing(12).align_y(Alignment::Center);
                let banner=container(line).max_width(530).padding([10,14]).style(ui::popover_faded(1.));
                layers=layers.push(container(banner).width(Length::Fill).height(Length::Fill)
                    .align_x(Alignment::Center).align_y(Alignment::Start)
                    .padding(Padding::from([0,12]).top(caption::HEIGHT+8.)));
            }
        }
        if !caption::hidden() {
            layers = layers.push(self.view_caption());
        }
        if self.menu.is_some() || self.eq_menu.is_some() || self.page_menu.is_some() || self.pin_menu.is_some() {
            layers = layers.push(mouse_area(container(Space::new()).width(Length::Fill).height(Length::Fill)).on_press(Message::MenuClose).on_right_press(Message::MenuClose));
        }
        if let Some((track, x, y, artists, lists)) = &self.menu_fade.item {
            layers = layers.push(self.view_menu(track, *x, *y, *artists, *lists));
        }
        if let Some((index, x, y)) = self.pin_fade.item {
            layers = layers.push(self.view_pin_menu(index, x, y));
        }
        if let Some((x, _)) = self.eq_fade.item {
            layers = layers.push(self.view_eq_popup(x));
        }
        if let Some((x, y)) = self.page_menu_fade.item {
            layers = layers.push(self.view_page_menu(x, y));
        }
        if let Some(dialog) = &self.dialog_fade.item {
            layers = layers.push(self.view_dialog(dialog));
        }
        if let Some((notice, undo)) = &self.notice_fade.item {
            let alpha = self.notice_fade.shown();
            let mut line = row![text(human_error(notice)).color(ui::c().text.scale_alpha(alpha))].spacing(16).align_y(Alignment::Center);
            let action = match (&self.notice_action, *undo) {
                (_, true) => Some(("Отменить".to_string(), Message::Undo)),
                (Some((label, message)), false) => Some((label.clone(), (**message).clone())),
                (None, false) => None,
            };
            let clickable = action.is_some();
            if let Some((label, message)) = action {
                line = line.push(shine(button(text(label).font(ui::font_medium()).color(ui::c().accent.scale_alpha(alpha))).padding([4, 10]).style(ui::button_faded(ui::ghost, alpha)).on_press(message), 16.0));
            }
            let padding = if clickable { Padding::from([8, 18]).right(8) } else { Padding::from([12, 18]) };
            let body = container(line).padding(padding).style(ui::popover_faded(alpha));
            layers = layers.push(
                container(reveal(body).shift(0.0, -16.0 * (1.0 - alpha)).scale(0.97 + 0.03 * alpha, 0.5, 0.0).inert(!(clickable && self.notice_fade.live)))
                    .width(Length::Fill)
                    .height(Length::Fill)
                    .align_x(Alignment::Center)
                    .align_y(Alignment::Start)
                    .padding(Padding::new(0.0).top(16.0 + caption::HEIGHT)),
            );
        }
        smooth(layers)
    }

    /// Контекстное меню трека: те же пункты и названия, что в оригинале.
    fn view_dialog<'a>(&'a self, dialog: &'a Dialog) -> Element<'a, Message> {
        let (title, confirm, danger): (String, &str, bool) = match dialog {
            Dialog::OutputProfiles => return self.view_profiles(),
            Dialog::StreamInfo => return self.stream_dialog(),
            Dialog::Songs => return self.view_songs(),
            Dialog::Library => return self.view_library(),
            Dialog::WaveTune => return self.view_wave_tune(),
            Dialog::Calibration => return self.view_calibration(),
            Dialog::SourceChoice(generation,problem)=>return self.source_dialog(*generation,*problem),
            Dialog::Wizard => return self.view_wizard(),
            Dialog::TrackInfo(track) => return self.view_track_info(track),
            Dialog::Spoof => return self.view_spoof(),
            Dialog::UcPick => return self.view_uc_pick(),
            Dialog::Account => return self.view_account(),
            Dialog::Unsafe(_, go, modal) => return self.view_unsafe(go, modal),
            Dialog::Vibe(kind) => return self.view_vibe(kind),
            Dialog::ConcertCity => return self.view_concert_city(),
            Dialog::News(news) => return self.view_news(news),
            Dialog::TrackReport(r) => ("Сообщить об ошибке".to_string(),
                if self.report_drafts.opened(self.uid.as_deref(),r)==Some(true) {"Снова на GitHub"}else{"На GitHub"}, false),
            Dialog::ShareTitle(_) => ("Скопировать только название?".to_string(), "Скопировать", false),
            Dialog::PersonalUpload(..) => ("Загрузить MP3 в Яндекс Музыку?".to_string(), "Загрузить", false),
            Dialog::Logout => ("Выйти из аккаунта?".to_string(), "Выйти", true),
            Dialog::DownloadLikes => {
                let left = self.liked_ids.iter().filter(|id| !self.download_ids.contains(*id)).count();
                (format!("Скачать «Мне нравится»? Всего {} · уже скачано {} · осталось проверить {left}",self.liked_ids.len(),self.liked_ids.len()-left), "Скачать", false)
            }
            Dialog::ClearDownloads => (format!("Удалить всё скачанное ({})?", offline::size_label(self.downloads.iter().map(|saved| saved.bytes).sum())), "Удалить", true),
            Dialog::Create => ("Новый плейлист".to_string(), "Создать", false),
            Dialog::Rename(_) => ("Название плейлиста".to_string(), "Сохранить", false),
            Dialog::Describe(_) => ("Описание плейлиста".to_string(), "Сохранить", false),
            Dialog::Delete(list) => (format!("Удалить плейлист «{}»?", list.title), "Удалить", true),
            Dialog::RemoveTrack(track) => (format!("Удалить «{}» из плейлиста?", track.title), "Удалить", true),
            Dialog::EditTrack(_) => ("Редактировать трек".to_string(), "Сохранить", false),
            Dialog::Embed(_) => ("Настройте размер и скопируйте код на сайт".to_string(), "Скопировать", false),
        };
        let alpha = self.dialog_fade.shown();
        let mut body = column![text(title).size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha))].spacing(16);
        let mut submit = Some(Message::DialogConfirm);
        if let Dialog::PersonalUpload(_, paths) = dialog {
            let names = paths.iter().filter_map(|path| path.file_name()).map(|name| {
                fit(name.to_string_lossy().into_owned()).size(14).color(ui::c().text.scale_alpha(alpha)).into()
            });
            let info = format!("Яндекс получит выбранные файлы и их названия. ASIS добавит их в ваш приватный плейлист «{}». Если его ещё нет, приложение создаст его.", api::personal::TITLE);
            body = body.push(text(info).size(15).color(ui::c().muted.scale_alpha(alpha)))
                .push(text(format!("Выбрано файлов · {}", paths.len())).size(14).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)))
                .push(ui::scroll(column(names).spacing(4)).height((paths.len() as f32 * 24.0).min(108.0)));
        } else if let Dialog::ShareTitle(caption) = dialog {
            body = body.push(text(caption.as_str()).color(ui::c().text.scale_alpha(alpha)))
                .push(text("У записи нет публичной ссылки. В буфер обмена попадёт только этот текст.").size(14).color(ui::c().muted.scale_alpha(alpha)));
            submit = Some(Message::CopyTitle);
        } else if let Dialog::TrackReport(report) = dialog {
            use sharing::Problem;
            let label = |s: &'static str| text(s).size(13).color(ui::c().muted.scale_alpha(alpha));
            let chip = |reason: Problem| {
                shine(button(text(reason.label()).size(13)).padding([6, 9]).style(ui::chip_faded(reason == report.problem, alpha))
                    .on_press(Message::ReportReason(reason)), 18.0)
            };
            let time = text_input("00:00", &self.dialog_text).id(DIALOG_INPUT).on_input(Message::DialogInput)
                .padding([7, 12]).width(94).style(ui::input_faded(alpha));
            let mut fields = column![
                text(report.heading()).size(15).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)).wrapping(Wrapping::WordOrGlyph),
                text(report.link().unwrap_or("Без публичной ссылки и ID")).size(12).color(ui::c().muted.scale_alpha(alpha)).wrapping(Wrapping::WordOrGlyph),
                row![time, label("Момент в песне, мин:сек")].spacing(10).align_y(iced::Alignment::Center),
            ].spacing(9);
            for (name, types) in [("Цензура", Problem::CENSORSHIP.as_slice()), ("Текст песни", Problem::LYRICS.as_slice())] {
                fields = fields.push(label(name));
                for pair in types.chunks(3) {
                    let mut line = row![].spacing(6);
                    for reason in pair {
                        line = line.push(chip(*reason));
                    }
                    fields = fields.push(line);
                }
            }
            submit = report.url(&self.dialog_text).map(|_| Message::OpenReport);
            if submit.is_none() {
                fields = fields.push(label("Укажите время в пределах песни, например 00:43."));
            }
            fields=fields.push(text_input("Комментарий без личных данных",&report.comment)
                .on_input(Message::ReportComment).padding([7,12]).style(ui::input_faded(alpha)));
            if let Some(opened)=self.report_drafts.opened(self.uid.as_deref(),report) {
                let info=if opened {"Черновик уже открывали на GitHub. Проверьте, отправлен ли он, чтобы не создать дубликат."}
                    else {"Черновик останется в ASIS до выхода из аккаунта или программы."};
                fields=fields.push(row![text(info).size(12).width(Length::Fill).color(ui::c().muted.scale_alpha(alpha)),
                    button(text("Удалить черновик").size(12)).padding([6,9]).style(ui::secondary)
                        .on_press(Message::ForgetReport)].spacing(8).align_y(Alignment::Center));
            }
            if let Some(preview)=report.preview(&self.dialog_text){
                fields=fields.push(text(preview).size(13).color(ui::c().text.scale_alpha(alpha)));
            }
            fields=fields.push(label("Понадобится вход в GitHub. Заявка станет публичной после отправки от вашего имени. Не прикладывайте текст песни и личные данные."));
            let room = (WINDOW.lock().unwrap().1 - 220.0).clamp(240.0, 440.0);
            body = body.push(container(ui::scroll(fields.padding(Padding::ZERO.right(12)))).max_height(room));
        } else if let Dialog::Embed(embed) = dialog {
            let label = |name| text(name).size(13).color(ui::c().muted.scale_alpha(alpha));
            let width = text_input("614", &self.dialog_text).id(DIALOG_INPUT).on_input(Message::DialogInput).on_submit(Message::DialogConfirm).padding([10, 16]).style(ui::input_faded(alpha));
            let height = text_input("556", &self.dialog_artist).on_input(Message::DialogArtist).on_submit(Message::DialogConfirm).padding([10, 16]).style(ui::input_faded(alpha));
            body = body.push(row![column![label("Ширина"), width].spacing(6).width(Length::Fill), column![label("Высота"), height].spacing(6).width(Length::Fill)].spacing(12));
            let code = embed_code(embed, &self.dialog_text, &self.dialog_artist);
            body = body.push(column![text("Код").size(13).color(ui::c().muted.scale_alpha(alpha)), container(text(code).size(12).font(iced::Font::MONOSPACE).color(ui::c().text.scale_alpha(alpha))).padding(12).width(Length::Fill).style(ui::tile)].spacing(6));
        } else if !danger {
            body = body.push(text_input(if matches!(dialog, Dialog::Describe(_)) { "Описание" } else { "Название" }, &self.dialog_text).id(DIALOG_INPUT).on_input(Message::DialogInput).on_submit(Message::DialogConfirm).padding([10, 16]).style(ui::input_faded(alpha)));
        }
        if matches!(dialog, Dialog::EditTrack(_)) {
            body = body.push(text_input("Исполнитель", &self.dialog_artist).on_input(Message::DialogArtist).on_submit(Message::DialogConfirm).padding([10, 16]).style(ui::input_faded(alpha)));
        }
        let buttons = row![
            Space::new().width(Length::Fill),
            shine(button(text("Отмена").color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::MenuClose), 24.0),
            shine(button(text(confirm).font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press_maybe(submit), 24.0),
        ]
        .spacing(8);
        let dialog_width = if matches!(dialog, Dialog::TrackReport(_)) { 554.0 } else { DIALOG_WIDTH };
        let window = reveal(container(body.push(buttons)).width(dialog_width).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        // Затемнение ловит клики, чтобы страница под окном не реагировала.
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// «Что нового»: версии новыми сверху, у каждой — список изменений.
    fn view_news<'a>(&'a self, news: &'a [(String, Vec<String>)]) -> Element<'a, Message> {
        let alpha = self.dialog_fade.shown();
        let mut list = column![].spacing(20).padding(Padding::ZERO.right(12));
        for (version, items) in news {
            let mut block = column![text(format!("Версия {version}")).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha))].spacing(8);
            for item in items {
                block = block.push(row![text("•").color(ui::c().accent.scale_alpha(alpha)), text(item.as_str()).color(ui::c().muted.scale_alpha(alpha)).width(Length::Fill)].spacing(10));
            }
            list = list.push(block);
        }
        if news.is_empty() {
            list = list.push(text("Список изменений этой версии пуст").color(ui::c().muted.scale_alpha(alpha)));
        }
        let buttons = row![
            shine(button(text("Все версии").color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::OpenLink(update::RELEASES_PAGE)), 24.0),
            Space::new().width(Length::Fill),
            shine(button(text("Понятно").font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press(Message::MenuClose), 24.0),
        ]
        .spacing(8);
        let body = column![
            text("Что нового в ASIS").size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)),
            container(ui::scroll(list)).max_height(420),
            buttons,
        ]
        .spacing(16);
        let window = reveal(container(body).width(TUNE_WIDTH).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// При запуске: «Что нового» после обновления и первая проверка новой версии.
    fn updates_start(&mut self) -> Task<Message> {
        if self.preview.is_some() {
            return Task::none();
        }
        update::cleanup();
        let mut tasks = Vec::new();
        // Первый запуск — не обновление: окна нет, версия просто запоминается.
        if let Some(seen) = self.upd.seen.clone().filter(|seen| update::newer(update::VERSION, seen)) {
            let news = update::news_since(&seen);
            if !news.is_empty() {
                tasks.push(self.update(Message::DialogOpen(Dialog::News(news))));
            }
        }
        if self.upd.seen.as_deref() != Some(update::VERSION) {
            self.upd.seen = Some(update::VERSION.to_string());
            update::save(&self.upd);
        }
        // Start independently of login and settings as soon as the window is ready.
        #[cfg(windows)]
        tasks.push(self.update(Message::UpdateCheck(false)));
        #[cfg(target_os="linux")]
        if self.upd.auto {
            tasks.push(Task::perform(
                background(|| std::thread::sleep(Duration::from_secs(10))),
                |_| Message::UpdateCheck(false),
            ));
        }
        Task::batch(tasks)
    }

    #[cfg(windows)]
    fn view_update_offer(version: &str, progress: Option<String>) -> Element<'static, Message> {
        let c = ui::c();
        let content: Element<'_, Message> = if let Some(line) = progress {
            text(line).size(13).color(c.accent).into()
        } else {
            let label = text(format!("Вышло обновление {version}"))
                .size(13).font(ui::font_medium()).color(c.accent).wrapping(Wrapping::None);
            let action = button(text("Обновить").size(13).font(ui::font_medium()))
                .padding([5,12]).style(ui::accent).on_press(Message::UpdateInstall);
            let tip = container(text("Скрыть до следующего запуска").size(13).color(c.text))
                .padding([6,10]).style(ui::tip);
            let later = tooltip(button(ui::icon(ui::CLOSE, 15., c.text))
                .padding(5).style(ui::ghost).on_press(Message::UpdateDismiss),
                tip, tooltip::Position::Bottom).gap(6).delay(HINT_DELAY);
            row![label, action, later].spacing(8).align_y(Alignment::Center).into()
        };
        container(content).center_x(caption::UPDATE_WIDTH).center_y(caption::HEIGHT).into()
    }

    /// Строка о состоянии обновления в настройках; `None` — сказать нечего.
    fn update_line(&self) -> Option<String> {
        Some(match &self.upd_status {
            UpdStatus::Checking => "Проверяем…".to_string(),
            UpdStatus::Latest => "У вас последняя версия".to_string(),
            UpdStatus::Failed(e) => e.clone(),
            UpdStatus::Loading(loaded, total) if *total > 0 => format!("Скачивается обновление: {}%", loaded * 100 / total),
            UpdStatus::Loading(..) => "Скачивается обновление…".to_string(),
            UpdStatus::Installing => "Запускается новая версия ASIS".to_string(),
            UpdStatus::Idle => format!("Доступна версия {}", self.upd_found.as_ref()?.version),
        })
    }

    /// Предупреждение перед страницей, как в оригинале: «Не буду слушать» — главная кнопка.
    fn view_unsafe<'a>(&'a self, go: &'static str, modal: &'a api::Modal) -> Element<'a, Message> {
        let alpha = self.dialog_fade.shown();
        let mut body = column![text(&modal.title).size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha))].spacing(12);
        if !modal.description.is_empty() {
            body = body.push(text(&modal.description).color(ui::c().muted.scale_alpha(alpha)));
        }
        if let Some((label, url)) = &modal.details {
            body = body.push(hover_line(text(label.as_str()), ui::c().accent, ui::c().strong, Message::OpenUrl(url.clone())));
        }
        let buttons = row![
            Space::new().width(Length::Fill),
            shine(button(text(go).color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::UnsafeAnswer(true)), 24.0),
            shine(button(text("Не буду слушать").font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press(Message::UnsafeAnswer(false)), 24.0),
        ]
        .spacing(8);
        let window = reveal(container(body.push(Space::new().height(4)).push(buttons)).width(DIALOG_WIDTH).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        // Клик мимо окна страницу не открывает: ответить нужно кнопкой.
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(window).center(Length::Fill).style(move |_| container::Style::default().background(dim)))).inert(!self.dialog_fade.live).into()
    }

    fn avatar<'a>(&self, side: f32, letter: f32) -> Element<'a, Message> {
        if let Some(handle) = self.covers.get(AVATAR_COVER) {
            return image(handle.clone()).opacity(self.cover_alpha(handle)).width(side).height(side).border_radius(side / 2.0).into();
        }
        let first = self.profile.as_ref().and_then(|p| p.name.chars().next()).map(|c| c.to_uppercase().to_string()).unwrap_or_default();
        container(text(first).size(letter).font(ui::font_medium())).center(side).style(skeleton_round(side / 2.0)).into()
    }

    /// Окно аккаунта. Изменить данные и подписку можно только на сайтах Яндекса.
    fn view_account(&self) -> Element<'_, Message> {
        let alpha = self.dialog_fade.shown();
        let Some(profile) = &self.profile else { return Space::new().into() };
        let tint = |color: iced::Color| color.scale_alpha(alpha);
        let close = glow(button(ui::icon(ui::CLOSE, 20.0, tint(ui::c().muted))).padding(4).style(ui::ghost).on_press(Message::MenuClose), 16.0);
        let head = row![text("Аккаунт").size(20).font(ui::font_medium()).color(tint(ui::c().text)), Space::new().width(Length::Fill), close].align_y(Alignment::Center);
        let mut who = column![fit(&profile.name).size(18).font(ui::font_medium()).color(tint(ui::c().text)).no_tip()].spacing(2).width(Length::Fill).clip(true);
        for line in [profile.login.as_str(), profile.email.as_str()] {
            if !line.is_empty() {
                who = who.push(fit(line).size(14).color(tint(ui::c().muted)).no_tip());
            }
        }
        let plus = match (profile.plus, &profile.plus_until, profile.family) {
            (false, ..) => "Нет подписки Плюс".to_string(),
            (true, Some(until), true) => format!("Плюс по семейной подписке, до {until}"),
            (true, Some(until), false) => format!("Плюс до {until}"),
            (true, None, true) => "Плюс по семейной подписке".to_string(),
            (true, None, false) => "Подписка Плюс активна".to_string(),
        };
        let link = |label, target| shine(button(container(text(label).color(tint(ui::c().text))).center_x(Length::Fill)).width(Length::Fill).padding([9, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::OpenLink(target)), 24.0);
        let exit = shine(button(container(text("Выйти из аккаунта").color(tint(ui::c().text))).center_x(Length::Fill)).width(Length::Fill).padding([9, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::DialogOpen(Dialog::Logout)), 24.0);
        let body = column![
            head,
            row![self.avatar(ACCOUNT_AVATAR, 30.0), who].spacing(16).align_y(Alignment::Center),
            text(plus).color(tint(ui::c().text)),
            column![link("Управление аккаунтом", ACCOUNT_LINK), link(if profile.plus { "Управление подпиской" } else { "Подключить Плюс" }, PLUS_LINK), exit].spacing(8),
        ]
        .spacing(16);
        let window = reveal(container(body).width(DIALOG_WIDTH).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// Явное управление воспроизведением отдельно от перехода на страницу.
    fn view_pin_menu(&self, index: usize, x: f32, y: f32) -> Element<'_, Message> {
        let Some(pin) = self.pins.get(index) else { return Space::new().into() };
        let (alpha, live) = (self.pin_fade.shown(), self.pin_fade.live);
        let item = |icon, label, message| {
            glow(button(row![ui::icon(icon, 20.0, ui::c().muted.scale_alpha(alpha)), text(label).color(ui::c().text.scale_alpha(alpha))].spacing(12).align_y(Alignment::Center)).width(Length::Fill).height(MENU_ITEM).padding([9, 10]).style(ui::menu_item).on_press(message), 6.0)
        };
        let (play_icon, play_label) = if self.pin_active(pin) && self.current.is_some() {
            if self.is_playing() { (ui::PAUSE, "Пауза") } else { (ui::PLAY, "Продолжить") }
        } else { (ui::PLAY, "Слушать") };
        let mut items = column![item(play_icon, play_label, Message::PinPlay(index))];
        let mut count = 1.0;
        if let PinTarget::List(list) = &pin.target {
            let (icon, label) = match list.source {
                Source::Album => (ui::ALBUM, "Перейти к альбому"),
                Source::Artist => (ui::ARTIST, "Перейти к исполнителю"),
                Source::Playlist => (ui::QUEUE, "Перейти к плейлисту"),
            };
            items = items.push(item(icon, label, Message::PinPage(index)));
            count += 1.0;
        }
        if pin.removable() {
            items = items.push(item(ui::PIN, "Открепить", Message::Pin(pin.reference())));
            count += 1.0;
        }
        let height = (WINDOW.lock().unwrap().1 - caption::HEIGHT - 32.0).max(100.0);
        let extent = count * MENU_ITEM;
        let content: Element<'_, Message> = if extent > height {
            ui::scroll(items).height(height).style(ui::scroll_still).into()
        } else { items.into() };
        popup(content, x, y, MENU_WIDTH, extent.min(height), alpha, live)
    }

    /// Окно со сведениями о треке.
    fn view_track_info<'a>(&'a self, track: &'a Track) -> Element<'a, Message> {
        let alpha = self.dialog_fade.shown();
        let close = glow(button(ui::icon(ui::CLOSE, 20.0, ui::c().muted.scale_alpha(alpha))).padding(4).style(ui::ghost).on_press(Message::MenuClose), 16.0);
        let head = row![text("Сведения о треке").size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)), Space::new().width(Length::Fill), close].align_y(Alignment::Center);
        let mut body = column![].spacing(14).width(Length::Fill).padding(Padding::ZERO.right(SCROLLBAR));
        let current = self.current_track().is_some_and(|playing| playing.id == track.id);
        let name = fit(&track.title).size(18).font(ui::font_headline()).lines(2).color(ui::c().text.scale_alpha(alpha));
        let artist = fit(&track.artists).size(14).lines(2).color(ui::c().muted.scale_alpha(alpha));
        let caption = column![name, artist].spacing(3).width(Length::Fill);
        body = body.push(row![self.cover(track, 68.0), caption].spacing(12).align_y(Alignment::Center));
        let mut links = row![].spacing(8);
        if current || Self::is_track_playable(track) {
            links = links.push(shine(button(text(if current { "К плееру" } else { "Слушать" }).size(14).font(ui::font_medium())
                .color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 14]).style(ui::button_faded(ui::accent, alpha))
                .on_press(Message::TrackInfoOpenPlayer), 20.0));
        }
        if track.album.as_ref().is_some_and(|id| !id.is_empty()) {
            links = links.push(shine(button(text("Открыть альбом").size(14).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)))
                .padding([8, 14]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::OpenAlbum(track.clone())), 20.0));
        }
        body = body.push(links.wrap().vertical_spacing(8));
        let mut rows: Vec<(&str, &str)> = Vec::new();
        if !track.album_title.is_empty() {
            rows.push(("Альбом", track.album_title.as_str()));
        }
        let duration = clock(track.duration);
        rows.push(("Длительность", duration.as_str()));
        let details = self.track_info.as_ref().filter(|(id, _)| *id == track.id).map(|(_, details)| details);
        rows.extend(details.into_iter().flat_map(|details| details.facts.iter().map(|(title, value)| (title.as_str(), value.as_str()))));
        for (title, value) in rows {
            body = body.push(column![text(title.to_string()).size(13).color(ui::c().muted.scale_alpha(alpha)), text(value.to_string()).color(ui::c().text.scale_alpha(alpha))].spacing(2));
        }
        match details {
            None => body = body.push(text("Загружаем сведения…").color(ui::c().muted.scale_alpha(alpha))),
            Some(details) if !details.similar.is_empty() => {
                let similar = details.similar.iter().enumerate().fold(column![].spacing(2), |list, (index, similar)| {
                    let line = row![
                        ui::icon(ui::PLAY, 18.0, ui::c().muted.scale_alpha(alpha)),
                        column![
                            fit(&similar.title).color(ui::c().text.scale_alpha(alpha)).no_tip(),
                            fit(&similar.artists).size(13).color(ui::c().muted.scale_alpha(alpha)).no_tip(),
                        ]
                        .width(Length::Fill)
                        .clip(true),
                    ]
                    .spacing(12)
                    .align_y(Alignment::Center);
                    list.push(glow(button(line).width(Length::Fill).padding([6, 8]).style(ui::row).on_press(Message::TrackInfoPlay(index)), 8.0))
                });
                body = body.push(column![text("Похожие треки").size(16).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)), similar].spacing(6));
            }
            Some(_) => {}
        }
        // Голова стоит первой: прокрутка занимает остаток, сколько бы ни было авторов.
        let content = column![head, ui::scroll(body).width(Length::Fill).style(ui::scroll_still)].spacing(14);
        let tall = WINDOW.lock().unwrap().1 - INFO_MARGIN;
        let window = reveal(container(content).width(DIALOG_WIDTH).max_height(tall).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// Настройки волны: каждый выбор сразу запускает волну заново.
    /// Мастер первого запуска, как в оригинале: жанры вкладками, исполнители кружками, выбранные
    /// отмечены; кнопка подсказывает, сколько ещё выбрать, и завершает с трёх.
    fn view_wizard(&self) -> Element<'_, Message> {
        let alpha = self.dialog_fade.shown();
        let wizard = &self.wizard;
        let head = column![
            text("Выберите любимых исполнителей").size(24).font(ui::font_headline()).color(ui::c().text.scale_alpha(alpha)),
            text("Это поможет получить более точные и интересные рекомендации").size(14).color(ui::c().muted.scale_alpha(alpha)),
        ]
        .spacing(6);
        let genres = wizard.genres.iter().enumerate().fold(row![].spacing(8), |chips, (index, (_, title))| {
            chips.push(shine(button(text(title.as_str()).wrapping(Wrapping::None)).padding([7, 14]).style(ui::chip_faded(index == wizard.genre, alpha)).on_press(Message::WizardGenre(index)), 18.0))
        });
        let genres = ui::scroll_x(genres.padding(Padding::ZERO.bottom(10)));
        let artists = wizard.genres.get(wizard.genre).and_then(|(genre, _)| wizard.artists.get(genre));
        let grid: Element<'_, Message> = match artists {
            Some(cards) if !cards.is_empty() => {
                let cells = cards.iter().map(|card| {
                    let chosen = wizard.liked.contains(&card.id);
                    let photo: Element<'_, Message> = match self.covers.get(&format!("{ARTIST_COVER}{}", card.id)) {
                        Some(handle) => image(handle.clone()).opacity(self.cover_alpha(handle) * alpha).width(WIZARD_CARD).height(WIZARD_CARD).border_radius(WIZARD_CARD / 2.0).into(),
                        None => container(Space::new()).width(WIZARD_CARD).height(WIZARD_CARD).style(ui::avatar).into(),
                    };
                    let mut photo = stack![photo];
                    if chosen {
                        photo = photo.push(container(ui::icon(ui::CHECK, 36.0, iced::Color::WHITE)).center(WIZARD_CARD).style(move |_| container::Style::default().background(ui::c().accent.scale_alpha(0.55)).border(iced::border::rounded(WIZARD_CARD / 2.0))));
                    }
                    let name = text(card.title.as_str()).size(13).width(WIZARD_CARD).align_x(Alignment::Center).color(ui::c().text.scale_alpha(alpha));
                    button(column![photo, name].spacing(6).align_x(Alignment::Center)).padding(4).style(ui::ghost).on_press(Message::WizardToggle(card.id.clone())).into()
                });
                ui::scroll(row(cells).spacing(12).width(Length::Fill).wrap().vertical_spacing(12)).width(Length::Fill).height(Length::Fill).into()
            }
            Some(_) => container(text("Здесь пока никого нет").color(ui::c().muted)).center(Length::Fill).into(),
            None => container(text(if wizard.loading { "Загружаем исполнителей…" } else { "" }).color(ui::c().muted)).center(Length::Fill).into(),
        };
        let label = match wizard.liked.len() {
            0 => "Настраиваем под вас",
            1 => "Осталось чуть-чуть",
            2 => "Еще один, и всё",
            _ => "Готово",
        };
        let ready = wizard.liked.len() >= 3 && !wizard.sending;
        // Пока не выбрано трёх, кнопка только подсказывает и не нажимается.
        let (style, ink) = if ready { (ui::accent as fn(&iced::Theme, button::Status) -> button::Style, ui::c().on_accent) } else { (ui::secondary as fn(&iced::Theme, button::Status) -> button::Style, ui::c().muted) };
        let done = shine(button(text(label).font(ui::font_medium()).color(ink.scale_alpha(alpha))).padding([10, 24]).style(ui::button_faded(style, alpha)).on_press_maybe(ready.then_some(Message::WizardFinish)), 24.0);
        let close = shine(button(text("Позже").color(ui::c().text.scale_alpha(alpha))).padding([10, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::MenuClose), 24.0);
        let buttons = row![close, Space::new().width(Length::Fill), done].align_y(Alignment::Center);
        let body = column![head, genres, grid, buttons].spacing(16);
        let window = reveal(container(body).width(WIZARD_WIDTH).height(WIZARD_HEIGHT).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    fn view_wave_tune(&self) -> Element<'_, Message> {
        let alpha = self.dialog_fade.shown();
        let mut body = column![text("Настроить волну").size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha))].spacing(16);
        body = body.push(text("«Применить» сразу включит новую подборку с первого трека. Если точного совпадения нет, подберём близкие треки.")
            .size(14).color(ui::c().muted.scale_alpha(alpha)));
        let shares=self.mood_draft.map(mood::Mix::percentages);
        let label=|s:&'static str,i:usize| {
            let name=shares.map_or_else(||s.to_owned(),|p|format!("{s}  {}%",p[i-1]));
            let point=mood::Mix::from_choice(i);
            button(text(name).size(14)).padding([6,12])
                .style(ui::chip_faded(self.mood_draft==point,alpha)).on_press(Message::WaveMood(point))
        };
        let pad=iced::widget::canvas::Canvas::new(mood::Pad(self.mood_draft)).width(Length::Fill).height(150);
        let option=|s:&'static str,p|button(text(s).size(14)).padding([6,12])
            .style(ui::chip_faded(self.mood_draft==p,alpha)).on_press(Message::WaveMood(p));
        body=body.push(column![
            row![label("Энергично",1),Space::new().width(Length::Fill),label("Весело",2)],
            pad,
            row![label("Грустно",4),Space::new().width(Length::Fill),label("Спокойно",3)],
            row![option("Без фильтра настроения",None), option("Поровну",Some(mood::Mix::CENTER))].spacing(8),
            text("Передвигайте точку ближе к нужному настроению. В центре у всех четырёх одинаковый вес.").size(13).color(ui::c().muted.scale_alpha(alpha)),
        ].spacing(6));
        for group in [1,3] {
            let (_, options) = &settings::WAVE_GROUPS[group];
            let title=if group==1 {"Предпочтения"}else{"Язык"};
            let chips = options.iter().enumerate().fold(row![].spacing(8), |chips, (choice, (name, _))| {
                let active = self.wave_draft[group] == choice;
                let name=if group==1 && choice==3{"Хиты"}else{*name};
                chips.push(shine(button(text(name).size(14)).padding([7,13]).style(ui::chip_faded(active,alpha)).on_press(Message::WaveTune(group,choice)),18.0))
            });
            body=body.push(column![text(title).font(ui::font_medium()),chips.wrap().vertical_spacing(8)].spacing(8));
            if group==1 {
                let genres=stations::filter_genres(&self.station_list,&self.genre_draft,self.more_genres);
                let expandable=self.station_list.iter().filter(|s|s.group==3).nth(stations::GENRE_PREVIEW).is_some();
                let mut tags=row![button(text("Любой").size(14)).padding([7,13]).style(ui::chip_faded(self.genre_draft.is_empty(),alpha)).on_press(Message::WaveGenre(String::new()))].spacing(8);
                for item in &genres{
                    tags=tags.push(button(text(item.name.clone()).size(14)).padding([7,13]).style(ui::chip_faded(item.seed==self.genre_draft,alpha)).on_press(Message::WaveGenre(item.seed.clone())));
                }
                if expandable { tags=tags.push(button(text(if self.more_genres{"Свернуть"}else{"Ещё"}).size(14)).padding([7,13]).style(ui::secondary).on_press(Message::WaveMoreGenres)); }
                body=body.push(column![text("Жанры").font(ui::font_medium()),tags.wrap().vertical_spacing(8)].spacing(8));
                if genres.is_empty(){ body=body.push(text("Жанры появятся после загрузки станций").size(13).color(ui::c().muted)); }
            }
        }
        let buttons = row![
            shine(button(text("Сбросить").color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::WaveTuneReset), 24.0),
            Space::new().width(Length::Fill),
            shine(button(text("Применить").font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press(Message::WaveApply), 24.0),
        ];
        let height=(WINDOW.lock().unwrap().1-140.).clamp(120.,600.);
        let window = reveal(container(column![ui::scroll_y_thin(body.padding(Padding::ZERO.right(12))).height(height),buttons].spacing(16)).width(TUNE_WIDTH).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// Из нижней панели открываем разворот в текущем окне. Обложка ведёт в большой плеер.
    fn view_lyrics(&self) -> Element<'_, Message> {
        let Some(track) = self.current_track() else {
            return column![back_button(), placeholder("Сейчас ничего не играет", None)].spacing(16).height(Length::Fill).into();
        };
        responsive(move |area| {
            let alpha = self.page_lyric_opacity();
            let pane = |layout| {
                let drift = (1. - alpha) * if self.lite { 0. } else { 34. };
                reveal(self.lyric_panel(track, layout)).shift(drift * 0.45, drift).clip()
            };
            let Some(art) = lyric_pane::page_art(area.width, area.height) else {
                return pane(LyricHeader::Track).into();
            };
            let picture=self.sleeve_art(track,art,18.);
            let sleeve = column![
                self.player_hint(button(picture).padding(0).style(ui::ghost).on_press(Message::FullToggle), OPEN_PLAYER_HINT, &["W"]),
                Space::new().height(14),
                fit(&track.title).size(23).font(ui::font_headline()).lines(2).color(ui::c().strong),
                fit(&track.artists).size(16).font(ui::font_medium()).color(ui::c().muted),
            ].width(art).align_x(Alignment::Center);
            let sleeve = reveal(sleeve).scale(if self.lite { 1. } else { 0.95 + 0.05 * alpha }, 0.5, 0.5);
            row![sleeve, pane(LyricHeader::WithCover)].align_y(Alignment::Center)
                .spacing((area.width * 0.045).clamp(24.0, 60.0)).height(Length::Fill).into()
        }).into()
    }

    fn page_lyric_opacity(&self) -> f32 {
        let progress = self.lyrics_closing.map_or(self.page_veil, |v| (v * v).cbrt());
        if self.lite { 1. } else { 1. - progress * progress * (3. - 2. * progress) }
    }

    fn lyric_panel<'a>(&'a self, track: &'a Track, layout: LyricHeader) -> Element<'a, Message> {
        let opacity = if matches!(layout, LyricHeader::FullPlayer) { self.lyric_motion.shown() } else { self.page_lyric_opacity() };
        let close = hint(glow(button(ui::icon(ui::CLOSE, 19.0, ui::c().text.scale_alpha(opacity)))
            .padding(7).style(ui::ghost).on_press(Message::LyricsToggle), 17.0), "Закрыть текст");
        let found = self.lyrics.as_ref().filter(|(id, _)| *id == track.id);
        let menu = (found.is_some_and(|(_, lyrics)| lyrics.is_some()) && !self.manual.editing())
            .then(|| self.manual.menu());
        let header = if matches!(layout, LyricHeader::FullPlayer) {
            row![Space::new().width(Length::Fill), menu, close]
        } else {
            let label: Element<'a, Message> = if matches!(layout, LyricHeader::WithCover) {
                text("Текст песни").size(21).font(ui::font_headline()).color(ui::c().strong).into()
            } else {
                column![fit(&track.title).size(19).font(ui::font_headline()).color(ui::c().strong),
                    fit(&track.artists).size(14).color(ui::c().muted)].align_x(Alignment::Center).into()
            };
            row![container(ui::icon(ui::LYRICS, 20.0, ui::c().accent)).center(33),
                container(label).center_x(Length::Fill).clip(true), menu, close].spacing(8).align_y(Alignment::Center)
        };
        let admin = self.studio.admin_stamp().is_some() && studio_grant::library_api::Edition::new(track).is_some();
        if let Some(editor) = self.manual.editor(admin) {
            return column![header, editor].spacing(12).height(Length::Fill).into();
        }
        let Some(lyrics) = found.and_then(|(_, lyrics)| lyrics.as_ref()) else {
            let lrclib = self.lyrics_sources.enabled && self.lyrics_sources.lrclib;
            let empty = if found.is_some() { self.manual.missing(lrclib, track, self.position) } else { placeholder("Загружаем текст…", None) };
            return column![header, empty].spacing(12).height(Length::Fill).into();
        };
        let guide = self.lyrics_rhythm.as_ref();
        let can_estimate = guide.is_some() || rhythm::available(lyrics, track.duration.as_secs_f32());
        let mut page = column![header].spacing(12);
        let can_publish = admin && (self.manual.saved.is_some() || lyrics.source == "ASIS");
        if self.manual.expanded || self.manual.show_review() {
            page = page.push(self.manual.controls(can_publish, self.speech.busy(),
                lyrics.synced() || guide.is_some_and(rhythm::Guide::aligned), lyrics.shared_version,
                guide.is_some_and(|g|g.checked_for(lyrics))));
        }
        if can_estimate && self.manual.expanded {
            use rhythm::Action;
            let control = |title: &'static str, action: Action, tip: &'static str| {
                let active = matches!(action, Action::Start);
                let press = Message::LyricsRhythm(track.id.clone(), action);
                let button = button(text(title).size(14).font(ui::font_medium())).padding([7, 13]).style(ui::chip(active)).on_press(press);
                hint(shine(button, 17.0), tip)
            };
            let controls = if let Some(guide) = guide {
                row![
                    text(guide.label()).size(14).color(ui::c().text),
                    control("−", Action::Earlier, "Показывать на полсекунды раньше"),
                    control("+", Action::Later, "Показывать на полсекунды позже"),
                    control("Сбросить", Action::Stop, "Вернуться к исходному тексту и времени"),
                ]
            } else {
                row![
                    text("Примерная подсветка").size(14).color(ui::c().muted),
                    control("По ритму", Action::Start, "Оценить время строк на этом компьютере"),
                ]
            };
            let controls = match self.speech.control().filter(|_| !lyrics.synced()) {
                Some(voice) => controls.push(voice),
                None => controls,
            };
            page = page.push(container(controls.spacing(8).align_y(Alignment::Center).wrap()).center_x(Length::Fill));
        }
        let body = if guide.is_some() || lyrics.synced() {
            if self.manual.expanded && !matches!(layout, LyricHeader::FullPlayer) {
                page = page.push(container(hint(
                    text("Правая кнопка по строке ставит метку").size(13).color(ui::c().muted),
                    "Нажмите в начале фразы. Вторая метка уточнит темп. Метки действуют до смены трека.",
                )).center_x(Length::Fill));
            }
            lyric_pane::synced(self, &track.id, lyrics, opacity)
        } else {
            self.plain_lyrics(lyrics, opacity)
        };
        page = page.push(body);
        if matches!(layout, LyricHeader::FullPlayer) && (lyrics.synced() || guide.is_some()) {
            // Balance the caption, player header and close row in the two-column layout.
            let (w,h) = *WINDOW.lock().unwrap();
            if w >= 740.0 && h >= 580.0 {
                let footer = if h < 670.0 || w < 820.0 { 20.0 } else { 40.0 };
                let header = 33.0 + if self.manual.expanded || self.manual.show_review() { 44.0 } else { 0.0 };
                page = page.push(Space::new().height(header + caption::HEIGHT + 8.0 + 44.0 - footer));
            }
        }
        page.height(Length::Fill).width(Length::Fill).into()
    }

    fn plain_lyrics<'a>(&'a self, lyrics: &'a api::Lyrics, opacity: f32) -> Element<'a, Message> {
        let mut lines = column![].spacing(14).width(Length::Fill).align_x(Alignment::Center);
        for (_, words) in &lyrics.lines {
            let line = text(words).size(f32::from(self.lyrics_size)).font(ui::font_lyrics())
                .width(Length::Fill).align_x(Alignment::Center).color(ui::c().text.scale_alpha(opacity));
            lines = lines.push(container(line).padding([0, 24]));
        }
        if !lyrics.authors.is_empty() {
            lines = lines.push(container(text(format!("Авторы: {}", lyrics.authors.join(", "))).size(14).color(ui::c().muted).width(Length::Fill).align_x(Alignment::Center)).padding([0, 24]));
        }
        if !matches!(lyrics.source,"Яндекс Музыка" | "Мой текст" | "ASIS") {
            lines = lines.push(container(text(format!("Текст: {}", lyrics.source)).size(13).color(ui::c().muted.scale_alpha(0.7)).width(Length::Fill).align_x(Alignment::Center)).padding([0, 24]));
        }
        let hidden = scrollable::Direction::Vertical(scrollable::Scrollbar::new().width(0).scroller_width(0));
        ui::scroll(lines).direction(hidden).width(Length::Fill).height(Length::Fill).into()
    }

    /// Для песни можно вставить свой текст даже при отключённых внешних источниках.
    fn has_lyrics(&self, track: &Track) -> bool {
        track.lyrics || !track.remember || self.uid.is_some()
    }

    fn lyrics_visible(&self) -> bool {
        if self.player_full { self.full_lyrics } else { self.section == Section::Lyrics }
    }

    /// Запрашивает текст, когда открыта его страница или включена подсветка по тексту, и сменился трек.
    fn lyrics_sync(&mut self) -> Task<Message> {
        self.sync_lyric_owner();
        let preview_lyrics = self.keyboard_preview_shown()
            && self.keyboard_prefs.mode.uses_lyrics();
        let warming = self.active && self.is_playing() && !self.offline &&
            self.traffic.cap().is_none() && self.current_track().is_some_and(|track|
                !track.ugc && !personal_song::is_local(&track.id)) &&
            self.player.as_ref().is_some_and(|player| player.position() > Duration::from_millis(550));
        let need_lyrics = self.lyrics_visible() || warming
            || (self.keyboard_prefs.enabled && self.keyboard_prefs.mode.uses_lyrics())
            || preview_lyrics;
        if !need_lyrics {
            return Task::none();
        }
        let Some(track) = self.current_track() else { return Task::none() };
        if self.lyrics_loading.as_ref() == Some(&track.id) { return Task::none(); }
        if self.lyrics.as_ref().is_some_and(|(known, _)| *known == track.id) {
            return self.check_shared();
        }
        let track = track.clone();
        self.manual.checked();
        let token = if self.offline { None } else { self.token() };
        let id = track.id.clone();
        self.lyrics_loading = Some(id.clone());
        self.lyrics_rhythm = None;
        self.lyrics_line = None;
        let wanted = id.clone();
        let sources = self.lyrics_sources;
        let uid = self.uid.clone();
        let revision = self.manual.revision();
        Task::perform(background(move || manual_lyrics::find(uid.as_deref(), &track.id, || {
            if personal_song::is_local(&track.id) { return Ok(None); }
            if token.is_none() && sources.enabled {
                if let Some(words)=lyrics::offline_shared(&track) { return Ok(Some(words)); }
            }
            let token = token.as_deref().ok_or("Нет подключения к сервису текстов")?;
            lyrics::find(&track, sources, token)
        })),
            move |result| Message::LyricsLoaded(wanted.clone(), sources, revision, result))
    }

    fn lyrics_follow(&mut self) {
        self.lyrics_due = None;
        if !self.lyrics_visible() || self.manual.editing() {
            return;
        }
        let Some((id, Some(lyrics))) = self.lyrics.as_ref().filter(|(id, _)| self.current_track().is_some_and(|t| t.id == *id)) else { return };
        // Показания трекбара обновляются каждые 500 мс. Читаем часы звука
        // непосредственно и назначаем перерисовку на ближайшую метку.
        let now = Instant::now();
        let audio = self.player.as_ref().filter(|_| self.active)
            .map_or(self.position, Player::position).as_secs_f32();
        let position = if let Some((until, time)) = self.lyrics_jump {
            if now < until && (audio < time || audio > time + 0.8) {
                self.lyrics_due = Some(until);
                time
            } else {
                self.lyrics_jump = None;
                audio
            }
        } else { audio };
        let (line, next) = if let Some(guide) = self.lyrics_rhythm.as_mut() {
            guide.use_profile(id, position);
            let line = guide.line_at(position);
            (line, guide.seek(line.map_or(0, |i| i + 1)))
        } else {
            let line = lyrics.line_at(position);
            let next = lyrics.lines[line.map_or(0, |i| i + 1)..].iter()
                .find_map(|(t, _)| t.filter(|v| v.is_finite() && *v > position));
            (line, next)
        };
        let (line, next) = if self.active && self.is_playing() && self.lyrics_jump.is_none() {
            let time = |i: usize| self.lyrics_rhythm.as_ref().map_or_else(
                || lyrics.lines.get(i).and_then(|row| row.0), |g| g.seek(i));
            rhythm::visual_line(lyrics, line, next, position, self.current_track().map_or(1., |t| self.speed_for(t)), time)
        } else { (line, next) };
        if self.lyrics_due.is_none() && self.active && self.is_playing() {
            let speed = self.current_track().map_or(1.0, |track| self.speed_for(track));
            self.lyrics_due = lyric_pane::wake_up(now, position, next, speed);
        }
        // Отчёт о просмотре, как в оригинале: обычный текст — сразу, синхронный — когда
        // на глазах сменились две строки. Один раз на трек.
        if line != self.lyrics_line && line.is_some() {
            self.lyrics_seen += 1;
        }
        if self.lyrics_rhythm.is_none() && !self.lyrics_told && (!lyrics.synced() || self.lyrics_seen >= 2) {
            self.lyrics_told = true;
            if let (Some(view), Some(track), Some(token)) = (lyrics.view.clone(), self.current_track(), self.token()) {
                let (id, album) = (track.id.clone(), track.album.clone());
                std::thread::spawn(move || {
                    let _ = api::lyric_view(&id, album.as_deref(), &view, &token);
                });
            }
        }
        self.lyrics_line = line;
    }

    fn view_menu<'a>(&'a self, track: &'a Track, x: f32, y: f32, artists: bool, lists: bool) -> Element<'a, Message> {
        let (alpha, live) = (self.menu_fade.shown(), self.menu_fade.live);
        let item = |icon, label: &'a str, message: Message| {
            glow(button(row![ui::icon(icon, 20.0, ui::c().muted.scale_alpha(alpha)), text(label).color(ui::c().text.scale_alpha(alpha))].spacing(12).align_y(Alignment::Center))
                .width(Length::Fill)
                .height(MENU_ITEM)
                .padding([9, 10])
                .style(ui::menu_item)
                .on_press(message), 6.0)
        };
        if artists {
            let items = track.artist_list.iter().fold(column![], |items, (name, id)| {
                let portrait: Element<'_, Message> = match self.covers.get(&format!("{ARTIST_COVER}{id}")) {
                    Some(handle) => image(handle.clone()).width(36).height(36).border_radius(18)
                        .opacity(alpha * self.cover_alpha(handle)).into(),
                    None => {
                        let initials: String = name.split_whitespace().filter_map(|part| part.chars().find(|c| c.is_alphanumeric()))
                            .take(2).flat_map(char::to_uppercase).collect();
                        container(text(initials).size(13).font(ui::font_medium()).color(ui::c().accent.scale_alpha(alpha)))
                            .center(36).style(ui::avatar).into()
                    }
                };
                let label = fit(name).font(ui::font_medium()).size(15.0).marquee().color(ui::c().strong.scale_alpha(alpha));
                let line = row![portrait, container(label).width(Length::Fill)].spacing(12).align_y(Alignment::Center);
                items.push(glow(button(line).width(Length::Fill).height(52).padding([8, 10]).style(ui::menu_item)
                    .on_press(artist_message(name, id)), 8.0))
            });
            let height = track.artist_list.len().min(MENU_LISTS) as f32 * 52.0;
            return popup(ui::scroll(items).height(height).style(ui::scroll_still).into(), x, y, MENU_WIDTH, height, alpha, live);
        }
        if lists {
            let own: Vec<&'a Playlist> = self.playlists.iter().filter(|list| self.is_own(list)).collect();
            if own.is_empty() {
                let label = if self.playlists_loading { "Загружаем…" } else { "Сначала создайте плейлист" };
                return popup(container(text(label).color(ui::c().muted.scale_alpha(alpha))).padding([9, 10]).into(), x, y, MENU_WIDTH, MENU_ITEM, alpha, live);
            }
            let shown = own.len().min(MENU_LISTS) as f32 * MENU_ITEM;
            let items = own.iter().fold(column![], |items, list| items.push(item(ui::QUEUE, list.title.as_str(), Message::TrackAdd(track.clone(), (*list).clone()))));
            return popup(ui::scroll(items).height(shown).style(ui::scroll_still).into(), x, y, MENU_WIDTH, shown, alpha, live);
        }
        use track_menu::Action as A;
        let liked = self.liked_set.contains(&track.id);
        let disliked = self.disliked.contains(&track.id);
        let public = sharing::public_link(track).is_some();
        let mut actions = vec![
            (A::Wave, ui::WAVE, "Моя волна по треку", Message::TrackWave(track.clone())),
            (A::Next, ui::QUEUE_NEXT, "Играть следующим", Message::PlayNext(track.clone())),
            (A::Playlist, ui::PLUS, "Добавить в плейлист", Message::MenuLists),
            (A::Link, ui::LINK, if public { "Скопировать ссылку" } else { "Скопировать название…" }, Message::CopyLink(track.clone())),
            (A::Like, if liked { ui::HEART } else { ui::HEART_OUTLINE }, if liked { "Убрать из «Мне нравится»" } else { "Нравится" }, Message::Like(track.clone())),
            (A::Dislike, ui::DISLIKE, if disliked { "Убрать дизлайк" } else { "Не нравится" }, Message::Dislike(track.clone())),
        ];
        actions.extend(track_menu::destinations(track));
        if self.download_ids.contains(&track.id) {
            actions.push((A::RemoveSaved, ui::DELETE, "Удалить из скачанного", Message::DownloadRemove(vec![track.id.clone()])));
        } else if !track.unavailable {
            actions.push((A::Download, ui::DOWNLOAD, "Скачать для офлайна", Message::Download(vec![track.clone()])));
        }
        if !track.unavailable {
            let quality = self.playback_quality().code();
            let offer = self.menu_offer.as_ref().filter(|o| o.valid(&track.id, quality));
            let file_label = offer.map_or("Скачать файлом", export::Offer::label);
            actions.push((A::File, ui::DOWNLOAD, file_label, Message::SaveToFile(track.clone())));
            if quality != "flac-only" && !offer.is_some_and(export::Offer::is_flac) {
                actions.push((A::Flac, ui::DOWNLOAD, "Скачать файлом .flac", Message::SaveFlac(track.clone())));
            }
        }
        if !track.remember {
            actions.push((A::Report, ui::INFO, "Сообщить об ошибке", Message::StartReport(track.clone())));
        } else {
            let finished = self.listened(track);
            actions.push((A::Finished, ui::CHECK, if finished { "Отметить непрослушанным" } else { "Отметить прослушанным" }, Message::EpisodeFinished(track.clone(), !finished)));
        }
        if self.section == Section::Playlists && self.playlist.as_ref().is_some_and(|list| self.is_own(list)) {
            actions.push((A::RemovePlaylist, ui::DELETE, "Удалить из плейлиста", Message::DialogOpen(Dialog::RemoveTrack(track.clone()))));
        }
        if track.ugc {
            actions.push((A::Edit, ui::EDIT, "Редактировать", Message::DialogOpen(Dialog::EditTrack(track.clone()))));
        } else {
            actions.push((A::Spoof, ui::EDIT, "Подменить только у себя…", Message::SpoofOpen(Box::new(SpoofForm::track(track)))));
        }
        if let Some((name, id)) = track.artist_list.first() {
            actions.push(if track.artist_list.len() > 1 {
                (A::Artist, ui::ARTIST, "Перейти к исполнителям", Message::MenuArtists)
            } else {
                (A::Artist, ui::ARTIST, "Перейти к исполнителю", artist_message(name, id))
            });
        }
        if matches!(self.section, Section::Queue | Section::Wave) {
            if let Some(index) = self.queue_menu_index.filter(|&i| self.current != Some(i)
                && self.queue.get(i).is_some_and(|queued| queued.id == track.id)) {
                actions.push((A::RemoveQueue, ui::CLOSE, "Убрать из очереди", Message::QueueRemove(index)));
            }
        }
        if !self.player_full && self.has_lyrics(track) && !self.lyrics_visible() && self.current_track().is_some_and(|current| current.id == track.id) {
            actions.push((A::Lyrics, ui::LYRICS, "Текст песни", Message::MenuLyrics));
        }
        if everywhere::can(track) {
            let label = match self.uc_state(&track.id) {
                UcState::Done => "Уже загружен без цензуры",
                UcState::Busy => "Загружается без цензуры…",
                UcState::Free => "Загрузить без цензуры",
            };
            let press = if self.uc_state(&track.id) == UcState::Busy { Message::MenuClose } else { Message::UcUpload(vec![track.clone()]) };
            actions.push((A::Upload, ui::UPLOAD, label, press));
        }
        if public && track.album.as_deref().is_none_or(sharing::public_album) {
            actions.push((A::Embed, ui::LINK, "HTML-код", Message::DialogOpen(Dialog::Embed(Embed::track(track)))));
        }
        if public {
            let theme = if ui::is_light() { "white" } else { "black" };
            actions.push((A::Complaint, ui::INFO, "Пожаловаться в Яндекс", Message::OpenUrl(format!("{YANDEX}/complaint?contentId={}&theme={theme}&lang=ru", track.id))));
        }
        if personal_song::is_local(&track.id) {
            actions.retain(|(kind, ..)| matches!(kind, A::Next | A::Last | A::Artist | A::Lyrics | A::RemoveQueue));
            actions.push((A::Edit, ui::EDIT, "Изменить песню", song_editor::edit(&track.id)));
            if !self.offline && self.uploading == 0 && self.songs.mp3(&track.id) {
                actions.push((A::Upload, ui::UPLOAD, "Загрузить MP3 в Яндекс", song_editor::upload(&track.id)));
            }
        }
        if self.studio.admin_stamp().is_some() && studio_grant::library_api::Edition::new(track).is_some(){
            actions.push((A::Library,ui::UPLOAD,"Заменить трек",library_editor::open(Some(track.clone()))));
        }
        actions.sort_unstable_by_key(|(action, ..)| self.menu_usage.key(*action));
        actions.dedup_by_key(|(action, ..)| *action);
        let mut extent = actions.len() as f32 * MENU_ITEM;
        let mut items = column![];
        let mut removal = false;
        for (action, icon, label, command) in actions {
            let heading = match action {
                A::Library => Some("Администратор"),
                A::RemoveSaved | A::RemovePlaylist | A::RemoveQueue if !removal => {
                    removal = true;
                    Some("Удаление")
                }
                _ => None,
            };
            if let Some(title) = heading {
                extent += 28.0;
                items = items.push(container(text(title).size(13).font(ui::font_medium())
                    .color(ui::c().muted.scale_alpha(alpha))).height(28).padding([5, 10]));
            }
            items = items.push(item(icon, label, Message::MenuAction(action, Box::new(command))));
        }
        let height = (WINDOW.lock().unwrap().1 - caption::HEIGHT - 32.0).max(100.0);
        let content: Element<'_, Message> = if extent > height {
            ui::scroll(items).height(height).style(ui::scroll_still).into()
        } else { items.into() };
        popup(content, x, y, MENU_WIDTH, extent.min(height), alpha, live)
    }

    /// Страница очереди: что играет сейчас и что будет дальше.
    fn view_queue(&self) -> Element<'_, Message> {
        let back = back_button();
        let Some((current, track)) = self.current.zip(self.current_track()) else {
            return column![back, placeholder("Очередь пуста", Some("Включите трек, альбом или плейлист"))].spacing(16).height(Length::Fill).into();
        };
        let title = row![back, text("Сейчас играет").size(36).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center);
        let title = column![title, container(self.view_queue_source()).padding(Padding::ZERO.left(QUEUE_SOURCE_INSET)).width(Length::Fill).clip(true)].spacing(4);
        let pending = self.queue_order.pending();
        let remaining = self.queue.len().saturating_sub(current + 1);
        let label = if pending > 0 {
            format!("Далее · {remaining}   /   Вы выбрали · {pending}")
        } else { format!("Далее в очереди · {remaining}") };
        let next = text(label).size(24).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None);
        let header = container(column![title, self.view_queue_row(current, track), next].spacing(12)).height(QUEUE_HEADER);
        let total = self.row_count(Section::Queue);
        let range = self.visible();
        let mut list = column![header, Space::new().height(range.start as f32 * ROW)].padding(Padding::ZERO.right(SCROLLBAR));
        for row_index in range.clone() {
            let index = current + 1 + row_index;
            list = list.push(self.view_queue_row(index, &self.queue[index]));
        }
        list = list.push(Space::new().height((total - range.end) as f32 * ROW));
        ui::scroll(list).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).height(Length::Fill).into()
    }

    /// Включили трек ниже: строки над ним уходят из списка. Оставшиеся сначала стоят на своих
    /// местах, чтобы ничего не прыгнуло, а потом список плавно едет к началу.
    fn queue_scroll_start(&mut self, moved: usize) -> Task<Message> {
        let from = (self.list_offset - moved as f32 * ROW).max(0.0);
        self.list_offset = from;
        self.queue_scroll = Some((from, 0.0));
        operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y: from })
    }

    fn queue_scroll_step(&mut self, elapsed: f32) -> Task<Message> {
        let Some((from, passed)) = self.queue_scroll else { return Task::none() };
        let passed = (passed + elapsed / QUEUE_SCROLL).min(1.0);
        self.queue_scroll = (passed < 1.0).then_some((from, passed));
        let y = from * (1.0 - smooth_step(passed));
        let covers = self.scroll_update(y);
        Task::batch([covers, operation::scroll_to(Id::new(LIST), scrollable::AbsoluteOffset { x: 0.0, y })])
    }

    /// Откуда играет очередь. Название ведёт обратно к источнику.
    fn view_queue_source<'a>(&'a self) -> Element<'a, Message> {
        let name = if self.wave_queue { self.wave_title.as_deref().unwrap_or("Моя волна") } else { self.queue_title.as_deref().unwrap_or_default() };
        let name = clipped(name, QUEUE_SOURCE_LABEL);
        let plain = |label: String| text(label).size(QUEUE_SOURCE_SIZE).color(ui::c().muted).wrapping(Wrapping::None);
        let link = |label: String| hover_line(text(label).size(QUEUE_SOURCE_SIZE).wrapping(Wrapping::None), ui::c().muted, ui::c().strong, Message::QueueSource);
        let prefix = match &self.queue_from {
            _ if self.wave_queue => return plain(name).into(),
            QueueFrom::Unknown => return plain(name).into(),
            QueueFrom::Search => return link("из поиска".to_string()).into(),
            QueueFrom::History => return link("из истории".to_string()).into(),
            QueueFrom::Downloads => return link("из скачанного".to_string()).into(),
            // У выпусков подкаста есть дата выхода, у треков альбома нет.
            QueueFrom::List(list) if list.source == Source::Album && self.current_track().is_some_and(|track| track.published.is_some()) => "из подкаста",
            QueueFrom::List(list) if list.source == Source::Album => "из альбома",
            QueueFrom::List(_) | QueueFrom::Likes | QueueFrom::Dislikes => "из плейлиста",
            QueueFrom::Artist(_) => "из популярных треков исполнителя",
            QueueFrom::Familiar(_) => "из знакомого вам у",
        };
        row![plain(prefix.to_string()), link(name)].spacing(5).into()
    }

    fn view_queue_row<'a>(&'a self, index: usize, track: &'a Track) -> Element<'a, Message> {
        let current = self.current == Some(index);
        let cover: Element<'a, Message> = if current {
            let icon = if self.is_playing() { ui::PAUSE } else { ui::PLAY };
            stack![self.cover(track, COVER), container(ui::icon(icon, 22.0, iced::Color::WHITE)).center(COVER).style(ui::overlay)].into()
        } else {
            self.cover(track, COVER)
        };
        let (title_color, names_color) = match (current, track.unavailable) {
            (true, _) => (ui::c().accent, ui::c().muted),
            (false, true) => (ui::c().muted, ui::c().faint),
            (false, false) => (ui::c().strong, ui::c().muted),
        };
        let names: Element<'a, Message> = if let Some(published) = track.published.as_ref().filter(|_| track.remember) {
            fit(published).color(names_color).into()
        } else if track.artist_list.is_empty() {
            fit(&track.artists).color(names_color).into()
        } else {
            artist_links(&track.artist_list, 16.0, ui::font(), names_color)
        };
        let names = self.download_mark(track, names);
        let line = row![cover, column![track_title(track, self.actual_replacement(track), 16.0, ui::font_medium(), title_color, false), names].width(Length::Fill).clip(true)].spacing(12).align_y(Alignment::Center);
        let mut line = self.ugc_mark(track, line).push(self.like_button(track, 20.0));
        if self.main_width() >= TRACK_TIME_WIDTH {
            let time_color = if track.duration.is_zero() { iced::Color::TRANSPARENT } else { names_color };
            line = line.push(text(clock(track.duration)).color(time_color));
        }
        line = line.push(hint(glow(button(container(ui::icon(ui::MORE, 18.0, ui::c().muted)).center(LIKE))
            .padding(0).style(ui::ghost).on_press(Message::QueueMenu(index)), 20.0), "Ещё"));
        if !current {
            line = line.push(hint(glow(button(ui::icon(ui::CLOSE, 16.0, ui::c().muted)).padding(6).style(ui::ghost).on_press(Message::QueueRemove(index)), 20.0), "Удалить из очереди"));
            line = line.push(Self::grip(DragList::Queue, index));
        }
        let press = match (current, track.unavailable) {
            (true, _) => Message::Toggle,
            (false, true) => Message::Unavailable,
            (false, false) => Message::QueuePlay(index),
        };
        let row = mouse_area(glow(button(line).width(Length::Fill).height(ROW).padding([8, 8]).style(ui::row).on_press(press), 8.0)).on_right_press(Message::QueueMenu(index)).into();
        if current { row } else { self.drag_target(row, DragList::Queue, index) }
    }

    /// «Настройки звука» из трекбара, как в оригинале: качество с описаниями, а под ним
    /// эквалайзер, который раскрывается, когда включён.
    fn view_eq_popup(&self, x: f32) -> Element<'_, Message> {
        let (alpha, live) = (self.eq_fade.shown(), self.eq_fade.live);
        let eq = self.eq;
        let tint = |color: iced::Color| color.scale_alpha(alpha);
        let mut body = column![container(text("Качество звука").size(16).font(ui::font_medium()).color(tint(ui::c().text))).padding([6, 8])].spacing(2);
        if self.studio.unlocked() {
            body = column![container(self.quick_balance()).padding([8,8]),body].spacing(5);
        }
        for quality in Quality::ALL {
            let chosen = quality == self.playback_quality();
            let mark: Element<'_, Message> = if chosen { ui::icon(ui::CHECK, 20.0, tint(ui::c().accent)) } else { Space::new().width(20).into() };
            let words = column![text(quality.label()).font(ui::font_medium()).color(tint(ui::c().text)), text(quality.about()).size(13).color(tint(ui::c().muted))].spacing(2).width(Length::Fill);
            body = body.push(glow(button(row![words, mark].spacing(12).align_y(Alignment::Center)).width(Length::Fill).padding([8, 8]).style(ui::button_faded(ui::row, alpha)).on_press(Message::QualitySet(quality)), 8.0));
        }
        if let Some(sound) = &self.sound {
            let suffix = if sound.below(self.playback_quality().code()) { " · ниже выбранного" } else { "" };
            body = body.push(container(text(format!("Сейчас играет: {}{suffix}", self.traffic.label(&sound.label))).size(13).color(tint(ui::c().muted))).padding([4, 8]));
        }
        let line = tint(ui::c().control);
        body = body.push(container(container(Space::new()).width(Length::Fill).height(1).style(move |_| container::Style::default().background(line))).padding([8, 8]));
        if let Some(player)=&self.player {
            let status=if self.studio.pure {"Pure Audio · эквалайзер отключён".to_owned()}else{player.pan.eq_label()};
            body=body.push(container(text(status).size(12).color(tint(ui::c().muted))).padding([4,8]));
        }
        let head = row![text("Общий эквалайзер").size(16).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)).width(Length::Fill), view_switch(Some(eq.enabled))].align_y(Alignment::Center);
        let head = glow(button(head).width(Length::Fill).padding([6, 8]).style(ui::button_faded(ui::row, alpha)).on_press(Message::EqToggle), 8.0);
        if !eq.enabled {
            return popup_above(ui::scroll(body.push(head)).into(), x, self.bar_top_y() - 12.0, EQ_POPUP_WIDTH, alpha, live);
        }
        let presets: Vec<Preset> = (0..equalizer::PRESETS.len()).map(Preset).collect();
        let select = pick_list(presets, Some(Preset(eq.preset)), |preset: Preset| Message::EqPreset(preset.0))
            .width(Length::Fill)
            .padding([7, 12])
            .text_size(14)
            .style(ui::select_faded(alpha))
            .menu_style(ui::select_menu);
        let eq_part = column![head, container(select).padding([0, 8]), self.eq_bands(EQ_POPUP_SLIDER, alpha)].spacing(12);
        popup_above(ui::scroll(body.push(eq_part)).into(), x, self.bar_top_y() - 12.0, EQ_POPUP_WIDTH, alpha, live)
    }

    /// Верхний край трекбара в окне: под ним отступ окна, в нём строка с названием (в узком
    /// окне), полоса перемотки и кнопки.
    fn bar_top_y(&self) -> f32 {
        let (_, height) = *WINDOW.lock().unwrap();
        height - 12.0 - (BAR_TOP_LINE * self.bar_top + TRACK_SEEK_HEIGHT + BAR_HEIGHT)
    }

    /// Ползунки эквалайзера: уровень и десять полос с подписями.
    fn eq_bands(&self, height: f32, alpha: f32) -> Element<'static, Message> {
        let eq = self.eq;
        let tint = if eq.enabled { ui::c().text } else { ui::c().muted }.scale_alpha(alpha);
        let value_tint = ui::c().muted.scale_alpha(alpha);
        let column_of = |value: String, slider: Element<'static, Message>, label: String| column![text(value).size(12).color(value_tint), slider, text(label).size(12).color(tint)].spacing(6).align_x(Alignment::Center).width(Length::Fill);
        let preamp = vertical_slider(equalizer::PREAMP_MIN..=equalizer::PREAMP_MAX, eq.preamp, Message::EqPreamp).step(0.05).height(height).on_release(Message::EqSave).style(ui::eq_slider(eq.enabled, alpha));
        let mut bands = row![column_of(format!("{:.2}", eq.preamp), preamp.into(), "уровень".to_string())].spacing(4);
        for (band, frequency) in equalizer::BANDS.iter().enumerate() {
            let slider = vertical_slider(-equalizer::GAIN_LIMIT..=equalizer::GAIN_LIMIT, eq.gains[band], move |gain| Message::EqBand(band, gain)).step(0.5).height(height).on_release(Message::EqSave).style(ui::eq_slider(eq.enabled, alpha));
            let label = if *frequency < 1000.0 { format!("{frequency}") } else { format!("{}K", frequency / 1000.0) };
            bands = bands.push(column_of(format!("{:+}", eq.gains[band]), slider.into(), label));
        }
        container(bands).padding([0, 8]).into()
    }

    /// Кнопка скорости: у книг и подкастов всегда, у музыки — с кнопкой скорости в настройках.
    fn speed_tool<'a>(&self, size: f32) -> Option<Element<'a, Message>> {
        if !self.current_track().is_some_and(|track| track.remember || self.speed_control) {
            return None;
        }
        let label = format!("{}×", speed_label(self.speed));
        let face = container(text(label).size(14).font(ui::font_medium()).color(if self.speed == 1.0 { ui::c().muted } else { ui::c().accent }).wrapping(Wrapping::None)).center_y(size).width(SPEED_TOOL - 8.0).align_x(Alignment::Center);
        let button = glow(button(face).padding(4).style(ui::ghost).on_press(Message::SpeedNext), 20.0);
        if !self.speed_control {
            return Some(hint(button, "Скорость"));
        }
        // Как у Tune Client: колесо — по шагу, правый клик — обычная скорость.
        let control = mouse_area(button).on_right_press(Message::SpeedStep(0)).on_scroll(|delta| {
            let y = match delta {
                mouse::ScrollDelta::Lines { y, .. } => y,
                mouse::ScrollDelta::Pixels { y, .. } => y / WHEEL_PIXELS,
            };
            Message::SpeedWheel(y)
        });
        Some(hint(control, "Скорость: клик — быстрее, колесо — по шагу, правый клик — 1×"))
    }

    fn bar_tools<'a>(&self, size: f32, has_lyrics: bool) -> Element<'a, Message> {
        let tool = |icon, on: bool, message, label| hint(glow(button(ui::icon(icon, size, if on { ui::c().accent } else { ui::c().muted })).padding(4).style(ui::ghost).on_press(message), 20.0), label);
        let mut tools = row![].spacing(6).align_y(Alignment::Center);
        tools = tools.push(tool(ui::TUNE, matches!(self.playback_quality(), Quality::Lossless | Quality::PreferFlac | Quality::OnlyFlac) || self.eq.enabled, Message::EqOpen, "Настройки звука"));
        if has_lyrics {
            let open = self.section == Section::Lyrics;
            tools = tools.push(tool(ui::LYRICS, open, Message::LyricsToggle, if open { "Закрыть текст песни" } else { "Показать текст песни" }));
        }
        tools.push(self.player_hint(glow(button(ui::icon(ui::FULLSCREEN,size,ui::c().muted)).padding(4).style(ui::ghost).on_press(Message::FullToggle),20.0), "Показать «Сейчас играет»",&["W"])).into()
    }

    fn more_button<'a>(&self, track: &Track, size: f32) -> Element<'a, Message> {
        hint(glow(button(container(ui::icon(ui::MORE, size, ui::c().muted)).center(LIKE)).padding(0).style(ui::ghost).on_press(Message::MenuOpen(track.clone())), 20.0), "Ещё")
    }

    /// Отправляет трек в Discord, только когда меняется что-то видное там: трек, пауза
    /// или место в треке (перемотка), — а не на каждый кадр.
    fn discord_sync(&mut self, track: Option<&Track>, playing: bool, position: Duration) {
        let track = track.filter(|t| !personal_song::is_local(&t.id));
        let Some(handle) = &self.discord else { return };
        let id = track.map_or_else(String::new, |track| track.id.clone());
        let at = position.as_secs_f64();
        let fresh = match &self.discord_sent {
            Some((sent, was, when, from)) => {
                let expected = if *was { from + when.elapsed().as_secs_f64() } else { *from };
                *sent == id && *was == playing && (!playing || (expected - at).abs() < 3.0)
            }
            None => false,
        };
        if fresh {
            return;
        }
        handle.update(track.map(|track| discord::Track::of(track, playing, position)));
        self.discord_sent = Some((id, playing, Instant::now(), at));
    }

    /// Синхронизирует поток подсветки клавиатуры: состояние плеера, цвет обложки и текст трека.
    fn keyboard_sync(&mut self, track: Option<&Track>, playing: bool, position: Duration) {
        let Some(handle) = &self.keyboard else { return };
        let preview_visible = caption::visible() && self.keyboard_preview_shown();
        handle.set_preview_visible(preview_visible);

        if !self.keyboard_prefs.enabled && !preview_visible {
            return;
        }

        let id = track.map_or_else(String::new, |t| t.id.clone());
        let cover = keylight::effects::Rgb::from_iced(self.full_target());
        let at = position.as_secs_f32();

        // Кэшируем Arc<LyricsSnap>, чтобы не пересобирать вектор строк на каждом кадре.
        if self.keyboard_lyrics.as_ref().is_some_and(|l| l.track_id != id) {
            self.keyboard_lyrics = None;
        }
        if self.keyboard_lyrics.is_none() && !id.is_empty() {
            if let Some((_, Some(lyr))) = self.lyrics.as_ref().filter(|(lid, _)| *lid == id) {
                let synced: Vec<(f32, String)> = lyr
                    .lines
                    .iter()
                    .filter_map(|(t, text)| t.map(|sec| (sec, text.clone())))
                    .collect();
                if !synced.is_empty() {
                    let duration = track.map_or(0.0, |t| t.duration.as_secs_f32());
                    self.keyboard_lyrics = Some(std::sync::Arc::new(keylight::LyricsSnap {
                        track_id: id.clone(),
                        lines: synced,
                        duration,
                    }));
                }
            }
        }

        let gain = if self.muted {
            1.0
        } else {
            self.player.as_ref().map_or(self.volume, Player::active_volume).max(0.05)
        };
        let gain_bucket = (gain * 50.0).round() as u16;

        let fresh = match &self.keyboard_last_sync {
            Some((sent_id, was_playing, when, from_pos, had_lyrics, sent_cover, sent_gain)) => {
                let expected = if *was_playing { from_pos + when.elapsed().as_secs_f32() } else { *from_pos };
                *sent_id == id
                    && *was_playing == playing
                    && *had_lyrics == self.keyboard_lyrics.is_some()
                    && *sent_cover == cover
                    && *sent_gain == gain_bucket
                    && (!playing || ((expected - at).abs() < 0.7 && when.elapsed() < Duration::from_secs(1)))
            }
            None => false,
        };
        if fresh {
            return;
        }

        let accent = keylight::effects::Rgb::from_iced(ui::c().accent);

        handle.update_playback(keylight::PlaybackSnap {
            playing: playing && !self.muted,
            position_secs: at,
            position_at: Instant::now(),
            gain,
            cover,
            accent,
            lyrics: self.keyboard_lyrics.clone(),
        });
        self.keyboard_last_sync = Some((id, playing, Instant::now(), at, self.keyboard_lyrics.is_some(), cover, gain_bucket));
    }

    /// Текст окна — его Windows показывает на панели задач и в Alt+Tab: «Исполнитель — трек»,
    /// если это включено, иначе «Tune». Полоса заголовка своя и подписывается отдельно.
    fn title(&self) -> String {
        self.track_caption(self.window_prefs.track_taskbar)
    }

    fn track_caption(&self, with_track: bool) -> String {
        match self.current_track().filter(|_| with_track) {
            Some(track) if !track.title.is_empty() && track.artists.is_empty() => track.title.clone(),
            Some(track) if !track.title.is_empty() => format!("{} — {}", track.artists, track.title),
            _ => "ASIS".to_string(),
        }
    }

    /// Окно «Подменить…»: те же поля, что у FckCensor.
    fn view_spoof(&self) -> Element<'_, Message> {
        let alpha = self.dialog_fade.shown();
        let Some(form) = &self.spoof else { return Space::new().into() };
        let kind = form.kind;
        let what = match kind {
            uncensor::Kind::Track => "трек",
            uncensor::Kind::Album => "альбом",
            uncensor::Kind::Artist => "исполнителя",
        };
        let label = |name: &str| text(name.to_string()).size(13).color(ui::c().muted.scale_alpha(alpha));
        let small = |name: &str, message: Message| shine(button(text(name.to_string()).color(ui::c().text.scale_alpha(alpha)).wrapping(Wrapping::None)).padding([9, 14]).style(ui::button_faded(ui::secondary, alpha)).on_press(message), 24.0);
        let mut body = column![text(format!("Подменить {what}")).size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha))].spacing(16);
        let title = text_input("Как у Яндекса", &form.title).id(DIALOG_INPUT).on_input(Message::SpoofTitle).on_submit(Message::SpoofSave).padding([10, 16]).style(ui::input_faded(alpha));
        body = body.push(column![label(if kind == uncensor::Kind::Artist { "Имя" } else { "Название" }), title].spacing(6));
        if kind != uncensor::Kind::Artist {
            let artists = text_input("Как у Яндекса", &form.artists).on_input(Message::SpoofArtists).on_submit(Message::SpoofSave).padding([10, 16]).style(ui::input_faded(alpha));
            body = body.push(column![label("Исполнители через запятую"), artists].spacing(6));
        }
        let cover: Element<'_, Message> = match form.cover.strip_prefix(uncensor::LOCAL) {
            Some(_) => row![text("Своя картинка с диска").color(ui::c().text.scale_alpha(alpha)).width(Length::Fill), small("Другая…", Message::SpoofCoverPick), small("Убрать", Message::SpoofCover(String::new()))].spacing(8).align_y(Alignment::Center).into(),
            None => row![
                text_input("Ссылка на картинку", &form.cover).on_input(Message::SpoofCover).on_submit(Message::SpoofSave).padding([10, 16]).style(ui::input_faded(alpha)).width(Length::Fill),
                small("Файл…", Message::SpoofCoverPick),
            ]
            .spacing(8)
            .align_y(Alignment::Center)
            .into(),
        };
        body = body.push(column![label("Обложка"), cover].spacing(6));
        if kind == uncensor::Kind::Track {
            let state = match &form.audio {
                Some(path) => format!("Свой файл: {}", std::path::Path::new(path).extension().and_then(|ext| ext.to_str()).unwrap_or_default().to_uppercase()),
                None if uncensor::has(&form.id) && form.auto => "Есть полная запись в каталоге ASIS".to_string(),
                None => "Источник по умолчанию".to_string(),
            };
            let mut line = row![text(state).color(ui::c().text.scale_alpha(alpha)).width(Length::Fill), small(if form.audio.is_some() { "Другой…" } else { "Выбрать файл…" }, Message::SpoofAudioPick)].spacing(8).align_y(Alignment::Center);
            if form.audio.is_some() {
                line = line.push(small("Убрать", Message::SpoofAudioClear));
            }
            body = body.push(column![label("Аудио: MP3, M4A, AAC или FLAC"), line].spacing(6));
        }
        if kind != uncensor::Kind::Track {
            body = body.push(self.view_spoof_lists(form, alpha));
        }
        if uncensor::listed(kind, &form.id) {
            let switch = shine(button(text(if form.auto { "Автоподмена из списка FckCensor включена" } else { "Автоподмена из списка FckCensor выключена" }).size(14)).padding([7, 16]).style(ui::chip_faded(form.auto, alpha)).on_press(Message::SpoofAutoToggle), 18.0);
            body = body.push(switch);
        }
        let mut buttons = row![].spacing(12).align_y(Alignment::Center);
        if !uncensor::own(kind, &form.id).is_empty() {
            buttons = buttons.push(shine(button(text("Сбросить").color(ui::c().danger.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::SpoofReset), 24.0));
        }
        buttons = buttons.push(Space::new().width(Length::Fill)).push(shine(button(text("Отмена").color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press(Message::MenuClose), 24.0)).push(shine(
            button(text("Сохранить").font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press(Message::SpoofSave),
            24.0,
        ));
        // Справа место под полосу прокрутки: длинный список треков её показывает.
        body = body.push(buttons).padding(iced::Padding::ZERO.right(14));
        let tall = WINDOW.lock().unwrap().1 - INFO_MARGIN;
        let window = reveal(container(ui::scroll(body).style(ui::scroll_still)).width(DIALOG_WIDTH).max_height(tall).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// «Без цензуры на всех устройствах»: какие треки страницы загрузить в «Загруженное».
    fn view_uc_pick(&self) -> Element<'_, Message> {
        let alpha = self.dialog_fade.shown();
        let Some(pick) = &self.uc_pick else { return Space::new().into() };
        let muted = |line: String| text(line).size(13).color(ui::c().muted.scale_alpha(alpha));
        let mut body = column![
            text("Без цензуры на всех устройствах").size(20).font(ui::font_medium()).color(ui::c().text.scale_alpha(alpha)),
            muted("Выбранные треки загрузятся в «Загруженное» как ваши: такие играют на всех устройствах, и в приложении на телефоне тоже. Лайк оригинала переедет на загруженную копию.".to_string()),
        ]
        .spacing(16);
        let mut free = 0;
        match &pick.tracks {
            None => body = body.push(text("Ищем треки без цензуры…").color(ui::c().muted.scale_alpha(alpha))),
            Some(tracks) if tracks.is_empty() => body = body.push(text("Здесь нет треков без цензуры").color(ui::c().muted.scale_alpha(alpha))),
            Some(tracks) => {
                let gone = &pick.gone;
                let mut rows = column![].spacing(2);
                for track in tracks {
                    let state = self.uc_state(&track.id);
                    let on = state == UcState::Free;
                    free += usize::from(on);
                    let checked = pick.picked.contains(&track.id);
                    let tag = match state {
                        UcState::Done => "уже загружен",
                        UcState::Busy => "загружается…",
                        UcState::Free if gone.contains(&track.id) => "удалён из Яндекса",
                        UcState::Free => "с цензурой",
                    };
                    let tint = if on { ui::c().text } else { ui::c().faint };
                    let mark: Element<'_, Message> = if checked { ui::icon(ui::CHECK, 18.0, ui::c().accent.scale_alpha(alpha)) } else { Space::new().width(18).height(18).into() };
                    let box_ = container(mark).center(24).style(move |_| container::Style::default().border(iced::border::rounded(6).width(1.5).color(if checked { ui::c().accent } else { ui::c().muted }.scale_alpha(alpha * if on { 1.0 } else { 0.4 }))));
                    let title = column![text(track.title.clone()).color(tint.scale_alpha(alpha)).wrapping(Wrapping::None), text(track.artists.clone()).size(13).color(ui::c().muted.scale_alpha(alpha)).wrapping(Wrapping::None)].width(Length::Fill).clip(true);
                    let line = row![box_, title, text(tag).size(13).color(ui::c().muted.scale_alpha(alpha)).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center);
                    rows = rows.push(button(line).width(Length::Fill).padding([6, 12]).style(ui::button_faded(ui::row, alpha)).on_press_maybe(on.then(|| Message::UcPickToggle(track.id.clone()))));
                }
                body = body.push(container(rows).padding([6, 0]).style(move |_| container::Style::default().background(ui::c().tile.scale_alpha(alpha)).border(iced::border::rounded(10))));
                if free == 0 {
                    body = body.push(muted("Все треки здесь уже загружены или загружаются.".to_string()));
                }
            }
        }
        let count = pick.picked.len();
        let secondary = |label: &str, message: Option<Message>| shine(button(text(label.to_string()).color(ui::c().text.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::secondary, alpha)).on_press_maybe(message), 24.0);
        let go = if count > 0 { format!("Загрузить ({count})") } else { "Загрузить".to_string() };
        let buttons = row![
            Space::new().width(Length::Fill),
            secondary("Отмена", Some(Message::MenuClose)),
            shine(button(text(go).font(ui::font_medium()).color(ui::c().on_accent.scale_alpha(alpha))).padding([8, 18]).style(ui::button_faded(ui::accent, alpha)).on_press_maybe((count > 0).then_some(Message::UcPickGo)), 24.0),
        ]
        .spacing(12)
        .align_y(Alignment::Center);
        let buttons = if free > 0 { row![secondary("Выбрать все", Some(Message::UcPickAll)), buttons].spacing(12).align_y(Alignment::Center) } else { buttons };
        let body = body.push(buttons).padding(iced::Padding::ZERO.right(14));
        let tall = WINDOW.lock().unwrap().1 - INFO_MARGIN;
        let window = reveal(container(ui::scroll(body).style(ui::scroll_still)).width(TUNE_WIDTH).max_height(tall).padding(24).style(ui::popover_faded(alpha))).scale(0.94 + 0.06 * alpha, 0.5, 0.5).shift(0.0, 10.0 * (1.0 - alpha));
        let dim = iced::Color::BLACK.scale_alpha(0.6 * alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    /// Списки окна подмены: треки альбома или треки и альбомы в профиле исполнителя, с
    /// порядком, удалением и полем добавления.
    fn view_spoof_lists<'a>(&'a self, form: &'a SpoofForm, alpha: f32) -> Element<'a, Message> {
        let label = |name: &str| text(name.to_string()).size(13).color(ui::c().muted.scale_alpha(alpha));
        let Some(lists) = &form.lists else {
            let what = if form.kind == uncensor::Kind::Album { "Треки альбома" } else { "Треки и альбомы в профиле" };
            return column![label(what), text("Загрузка…").color(ui::c().muted.scale_alpha(alpha))].spacing(6).into();
        };
        let tool = |glyph: ui::Glyph, tip: Option<Message>| {
            let on = tip.is_some();
            button(ui::icon(glyph, 16.0, if on { ui::c().text } else { ui::c().faint }.scale_alpha(alpha))).padding(6).style(ui::button_faded(ui::ghost, alpha)).on_press_maybe(tip)
        };
        let list_view = |which: SpoofList, items: &'a [SpoofItem], empty: &'static str| -> Element<'a, Message> {
            if items.is_empty() {
                return container(text(empty).color(ui::c().muted.scale_alpha(alpha))).padding([10, 12]).into();
            }
            let discs = items.iter().any(|item| item.disc != items[0].disc);
            let mut rows = column![].spacing(2);
            let mut disc = None;
            for (at, item) in items.iter().enumerate() {
                if discs && disc != Some(item.disc) {
                    rows = rows.push(container(text(format!("Диск {}", item.disc + 1)).size(13).font(ui::font_medium()).color(ui::c().muted.scale_alpha(alpha))).padding([6, 12]));
                }
                disc = Some(item.disc);
                let name = if item.title.is_empty() { format!("id {}", item.id) } else { item.title.clone() };
                let tint = if item.added { ui::c().accent } else { ui::c().text };
                let title = column![text(name).color(tint.scale_alpha(alpha)).wrapping(Wrapping::None), text(item.sub.clone()).size(13).color(ui::c().muted.scale_alpha(alpha)).wrapping(Wrapping::None)].width(Length::Fill).clip(true);
                rows = rows.push(
                    row![
                        text(format!("{}", at + 1)).size(13).color(ui::c().muted.scale_alpha(alpha)).width(28),
                        title,
                        tool(ui::UP, (at > 0).then_some(Message::SpoofMove(which, at, true))),
                        tool(ui::COLLAPSE, (at + 1 < items.len()).then_some(Message::SpoofMove(which, at, false))),
                        tool(ui::CLOSE, Some(Message::SpoofRemove(which, at))),
                    ]
                    .spacing(4)
                    .padding([2, 8])
                    .align_y(Alignment::Center),
                );
            }
            container(rows).padding([6, 0]).style(move |_| container::Style::default().background(ui::c().tile.scale_alpha(alpha)).border(iced::border::rounded(10))).into()
        };
        let search = |which: SpoofList, hint: &'static str| -> Element<'a, Message> {
            let field = text_input(hint, &form.search[which as usize]).on_input(move |value| Message::SpoofSearch(which, value)).on_submit(Message::SpoofAdd(0)).padding([10, 16]).style(ui::input_faded(alpha));
            let mut out = column![field].spacing(4);
            if let Some((_, found)) = form.found.as_ref().filter(|(at, _)| *at == which) {
                if found.is_empty() {
                    out = out.push(container(text("Ничего не нашлось").color(ui::c().muted.scale_alpha(alpha))).padding([8, 16]));
                }
                for (at, item) in found.iter().enumerate() {
                    let line = row![text(item.title.clone()).color(ui::c().text.scale_alpha(alpha)).wrapping(Wrapping::None), text(item.sub.clone()).size(13).color(ui::c().muted.scale_alpha(alpha)).wrapping(Wrapping::None)].spacing(8).align_y(Alignment::Center).clip(true);
                    out = out.push(button(line).width(Length::Fill).padding([8, 16]).style(ui::button_faded(ui::row, alpha)).on_press(Message::SpoofAdd(at)));
                }
            }
            out.into()
        };
        if form.kind == uncensor::Kind::Album {
            let yandex = button(text("Как в Яндексе").color(ui::c().text.scale_alpha(alpha))).padding([8, 14]).style(ui::button_faded(ui::secondary, alpha)).on_press_maybe((lists.tracks != lists.yandex).then_some(Message::SpoofAsYandex));
            column![label("Треки альбома — новые подсвечены"), list_view(SpoofList::Tracks, &lists.tracks, "В альбоме нет треков"), search(SpoofList::Tracks, "Добавить трек: название или ссылка"), yandex].spacing(8).into()
        } else {
            column![
                label("Треки в профиле — сверху «Популярных треков»"),
                list_view(SpoofList::Tracks, &lists.tracks, "Не добавлено ни одного трека"),
                search(SpoofList::Tracks, "Добавить трек: название или ссылка"),
                Space::new().height(8),
                label("Альбомы в профиле — в начале альбомов"),
                list_view(SpoofList::Albums, &lists.albums, "Не добавлено ни одного альбома"),
                search(SpoofList::Albums, "Добавить альбом: название или ссылка"),
            ]
            .spacing(8)
            .into()
        }
    }

    /// Подмену сохранили: обложка перечитывается, трек — с сервера, открытая страница — заново.
    fn spoof_applied(&mut self, form: &SpoofForm) -> Task<Message> {
        let id = form.id.clone();
        self.covers.retain(|key, _| !key.contains(id.as_str()));
        self.requested.borrow_mut().retain(|key,_| !key.contains(id.as_str()));
        let notice = self.notify_quick("Подмена сохранена".to_string());
        let refresh = match form.kind {
            uncensor::Kind::Track => match self.token() {
                Some(token) => Task::perform(background(move || api::tracks_by_ids(&[id], &token)), Message::SpoofTrack),
                None => Task::none(),
            },
            uncensor::Kind::Album if self.playlist.as_ref().is_some_and(|list| list.kind == id) => self.handle(Message::ListReload),
            uncensor::Kind::Artist if self.artist.as_ref().is_some_and(|artist| artist.id == id) => self.handle(Message::ArtistLoad(id)),
            _ => Task::none(),
        };
        // Трек на открытой странице списка тоже обновится вместе с ней.
        let page = if form.kind == uncensor::Kind::Track && self.section == Section::Playlists { self.handle(Message::ListReload) } else { Task::none() };
        let dl_sync = if form.kind == uncensor::Kind::Track {
            let restart = if self.current_track().is_some_and(|t|t.id==form.id) {self.source_changed()} else {self.invalidate_source();Task::none()};
            Task::batch([self.sync_download_replacements(),restart])
        } else { Task::none() };
        Task::batch([notice, refresh, page, dl_sync])
    }

    /// Своя полоса заголовка: значок, «Tune» или трек и кнопки окна. Перетаскивание,
    /// двойной щелчок, меню окна и раскладки над «развернуть» — от Windows (`caption`).
    fn view_caption(&self) -> Element<'_, Message> {
        let logo = ui::logo_handle();
        let active = caption::active();
        let tint = if active { ui::c().text } else { ui::c().muted };
        let label = self.track_caption(self.window_prefs.track_title);
        let name = row![image(logo).width(16).height(16), text(label).size(12).color(tint).wrapping(Wrapping::None)].spacing(10).align_y(Alignment::Center);
        let name = container(name).padding(Padding::ZERO.left(14)).width(Length::Fill).height(Length::Fill).align_y(Alignment::Center).clip(true);
        let zoomed = self.hwnd.is_some_and(caption::zoomed);
        let (max_hover, max_pressed) = caption::max_state();
        let face = |glyph, color| container(ui::icon(glyph, 20.0, color)).center_x(caption::BUTTON).center_y(caption::HEIGHT);
        let shade = |hover: bool, pressed: bool| match (hover, pressed) {
            (_, true) => Some(iced::Background::Color(ui::c().text.scale_alpha(0.12))),
            (true, _) => Some(iced::Background::Color(ui::c().text.scale_alpha(0.07))),
            _ => None,
        };
        let plain = move |_: &iced::Theme, status: button::Status| button::Style {
            background: shade(status == button::Status::Hovered, status == button::Status::Pressed),
            ..button::Style::default()
        };
        // «Развернуть» нажимает Windows: наведение и нажатие iced тут не видит.
        let maximize = move |_: &iced::Theme, _: button::Status| button::Style { background: shade(max_hover, max_pressed), ..button::Style::default() };
        let close_hover = self.caption_close_hover;
        let close = move |_: &iced::Theme, status: button::Status| button::Style {
            background: match status {
                button::Status::Pressed => Some(iced::Background::Color(iced::Color::from_rgb8(0x94, 0x1e, 0x14))),
                button::Status::Hovered => Some(iced::Background::Color(iced::Color::from_rgb8(0xc4, 0x2b, 0x1c))),
                _ => None,
            },
            ..button::Style::default()
        };
        let close_tint = if close_hover { iced::Color::WHITE } else { tint };
        let title = row![name];
        #[cfg(windows)]
        let title = {
            let offer = self.upd.caption_release(self.upd_found.as_ref(), self.upd_dismissed.as_deref());
            caption::show_update(offer.is_some());
            if let Some(release) = offer {
                let progress = match self.upd_status {
                    UpdStatus::Loading(..) | UpdStatus::Installing => self.update_line(),
                    _ => None,
                };
                title.push(Self::view_update_offer(&release.version, progress))
            } else { title }
        };
        title.push(button(face(ui::WINDOW_MINIMIZE, tint)).padding(0).style(plain).on_press(Message::CaptionMinimize))
        .push(button(face(if zoomed { ui::WINDOW_RESTORE } else { ui::WINDOW_MAXIMIZE }, tint)).padding(0).style(maximize))
        .push(mouse_area(button(face(ui::WINDOW_CLOSE, close_tint)).padding(0).style(close).on_press(Message::CloseWindow)).on_enter(Message::CaptionCloseHover(true)).on_exit(Message::CaptionCloseHover(false)))
        .height(caption::HEIGHT)
        .width(Length::Fill)
        .into()
    }

    fn view_sidebar(&self) -> Element<'_, Message> {
        let opened = if is_tab(self.section) { self.section } else { self.tab };
        let (width, height) = *WINDOW.lock().unwrap();
        let compact = height < 720.0;
        let item = |icon: ui::Glyph, label, section| {
            let (icon, tint) = if opened == section { (icon.selected(), ui::c().accent) } else { (icon, ui::c().muted) };
            glow(
                // Подписи в одну строку: «Книги и подкасты» иначе переносится.
                button(row![ui::icon(icon, 26.0, tint), text(label).size(17).font(ui::font_medium()).color(tint).wrapping(Wrapping::None)].spacing(10).align_y(Alignment::Center))
                    .width(Length::Fill)
                    .padding([if compact { 9 } else { 15 }, 10])
                    .style(ui::nav(opened == section))
                    .on_press(Message::TabOpen(section)),
                24.0,
            )
        };
        let private = PRESENTATION.load(Ordering::Relaxed);
        let account = column![fit(self.profile.as_ref().map_or("", |p| p.name.as_str())).size(14).font(ui::font_medium()).color(ui::c().text)].clip(true).width(Length::Fill);
        let who = glow(button(row![self.avatar(AVATAR_SIZE, 18.0), account].spacing(10).align_y(Alignment::Center)).width(Length::Fill).padding(4).style(ui::row).on_press(Message::DialogOpen(Dialog::Account)), 8.0);
        let gear = if self.section == Section::Settings { ui::c().text } else { ui::c().muted };
        let settings = hint(glow(button(ui::icon(ui::SETTINGS, 18.0, gear)).padding(6).style(ui::ghost).on_press(Message::Open(Section::Settings)), 20.0), "Настройки");
        let logout = hint(glow(button(ui::icon(ui::LOGOUT, 18.0, ui::c().muted)).padding(6).style(ui::ghost).on_press(Message::DialogOpen(Dialog::Logout)), 20.0), "Выйти");
        let profile = if private {
            row![Space::new().width(Length::Fill), settings].align_y(Alignment::Center)
        } else {
            row![who, settings, logout].spacing(4).align_y(Alignment::Center)
        };
        container(
            column![
                hint(button(row![ui::brand(36.0), text("ASIS").size(24).font(ui::font_headline()).color(ui::c().strong)]
                    .spacing(6).align_y(Alignment::Center)).padding(Padding::ZERO.left(6)).style(ui::ghost)
                    .on_press(Message::Legal(Some(0))),legal::TITLE),
                Space::new().height(8),
                ui::scroll_y_thin(column![
                    item(ui::WAVE, "Моя волна", Section::Wave),
                    item(ui::HOME, "Для вас", Section::Home),
                    item(ui::SEARCH, "Поиск", Section::Search),
                    item(ui::COLLECTION, "Коллекция", Section::Collection),
                ]
                .extend(self.books_tab.then(|| item(ui::HEADPHONES, "Книги и подкасты", Section::Books)))
                .extend(self.kids.then(|| item(ui::KIDS, "Детям", Section::Kids)))
                .extend(self.concerts_tab.then(|| item(ui::CONCERTS, "Концерты", Section::Concerts)))
                .push(item(ui::PALETTE, "Оформление", Section::Customize))
                .push(Space::new().height(if compact { 6 } else { 16 }))
                .extend((!private).then(|| self.view_pins()))
                .spacing(4).width(Length::Fill)).height(Length::Fill),
                profile,
            ]
            .spacing(4),
        )
        .width(sidebar_width(width))
        .height(Length::Fill)
        .padding(Padding::new(12.0).top(4))
        .into()
    }

    /// Закреплённое пользователем в аккаунте.
    fn view_pins(&self) -> Element<'_, Message> {
        self.pins
            .iter()
            .enumerate()
            .fold(column![].spacing(4), |list, (index, pin)| {
                let radius = if pin.round { 20.0 } else { 6.0 };
                let cover: Element<'_, Message> = match self.covers.get(&format!("{PIN_COVER_PREFIX}{}", pin.key())) {
                    Some(handle) => {
                        let picture = image(handle.clone()).opacity(self.cover_alpha(handle)).width(40).height(40).border_radius(radius);
                        match pin.color.as_deref().and_then(ui::hex_color) {
                            Some(color) => container(picture).style(move |_| container::Style::default().background(color).border(iced::border::rounded(radius))).into(),
                            None => picture.into(),
                        }
                    }
                    None => container(Space::new()).width(40).height(40).style(if pin.round { ui::avatar } else { ui::tile }).into(),
                };
                let line = row![
                    cover,
                    column![
                        fit(&pin.title).size(13).font(ui::font_medium()).color(if self.pin_active(pin) { ui::c().accent } else { ui::c().text }),
                        fit(&pin.subtitle).size(12).color(ui::c().muted),
                    ]
                    .width(Length::Fill)
                    .clip(true),
                ]
                .spacing(10)
                .align_y(Alignment::Center);
                list.push(Self::pin_row(index, line))
            })
            .into()
    }

    fn pin_row<'a>(index: usize, line: iced::widget::Row<'a, Message>) -> Element<'a, Message> {
        let page = glow(button(line).width(Length::Fill).padding(6).style(ui::row)
            .on_press(Message::PinPage(index)), 8.0);
        let more = hint(glow(button(ui::icon(ui::MORE, 16.0, ui::c().muted))
            .padding(4).style(ui::ghost).on_press(Message::PinMenu(index)), 14.0), "Ещё");
        mouse_area(row![page, more].width(Length::Fill).align_y(Alignment::Center))
            .on_right_press(Message::PinMenu(index)).into()
    }

    /// Обложка и сетка подборок прокручиваются вместе, в том числе при узком окне.
    fn view_wave(&self) -> Element<'_, Message> {
        if self.uid.is_none() {
            // Пока висит ошибка, волна не настраивается: обещать загрузку нечестно.
            let note = if self.error.is_some() { "Не удалось загрузить волну" } else { "Настраиваем волну…" };
            return placeholder(note, None);
        }
        responsive(move |area| self.wave_columns(area)).into()
    }

    fn wave_columns(&self, area: Size) -> Element<'_, Message> {
        let selection = self.wave_request.as_ref().filter(|r| r.id == self.wave_wanted);
        let searching = selection.is_some_and(|r| r.phase == mood::Phase::Searching);
        let failed = selection.is_some_and(|r| r.phase == mood::Phase::Failed);
        let tuned = match selection {
            _ if self.starting && self.wave_queue && self.wave_base == [api::MY_WAVE] && !self.wave_loading =>
                "Загружаем Мою волну…".to_owned(),
            Some(r) => r.description(),
            None if self.wave_queue && self.wave_base == [api::MY_WAVE] => {
                let asked = self.wave_asked(&self.wave_base, self.wave_mix.sessions);
                mood::Request::new(self.wave_wanted, &asked, self.wave_mix.point, &self.station_list).summary
            }
            _ => String::new(),
        };
        let title = match &self.wave_title {
            Some(title) if self.wave_queue => clipped(title, WAVE_LABEL),
            _ => "Моя волна".to_string(),
        };
        let active = self.current_track().filter(|_| !self.wave_loading && !failed);
        let title = if searching || failed { "Моя волна".to_owned() } else if self.wave_queue { title } else {
            self.queue_title.clone().filter(|t| !t.is_empty()).unwrap_or_else(|| "Моя волна".to_string())
        };
        let playing = self.is_playing();
        let next = wave_home::upcoming(self.current, self.queue.len());
        let layout = WaveLayout::new(area, self.wheel_ready());
        let room = layout.stage;
        let height = area.height;
        let word = if active.is_some() { self.view_word(room) } else { None };
        let compact = height < 540.0 || room < 480.0;
        let short = height < 410.0;
        let smart = active.is_some() && self.wave_queue && self.wave_base == [api::MY_WAVE] && smart_wave::enabled();
        let output = self.output_button();
        let side = layout.art(height, compact, short, !tuned.is_empty(), smart, word.is_some(), output.is_some())
            .max(if active.is_some() { 116.0 } else { 152.0 });
        let moving = !self.lite && !self.player_full && self.wheel_reveal < 0.01 && playing;
        let mut tools = row![].spacing(8).align_y(Alignment::Center);
        let has_tools = !searching && !failed && if self.wave_queue { self.wave_base != [api::MY_WAVE] } else { active.is_some() };
        if has_tools {
            if self.wave_queue {
                let target = PinRef::Wave(self.wave_base.clone());
                let pinned = self.pins.iter().any(|pin| target.matches(pin));
                let pin = button(ui::icon(ui::PIN, 18.0, if pinned { ui::c().accent } else { ui::c().muted }))
                    .padding(9).style(ui::secondary).on_press(Message::Pin(target));
                tools = tools.push(hint(pin, if pinned { "Открепить" } else { "Закрепить" }));
            }
            tools = tools.push(hint(button(ui::icon(ui::WINDOW_CLOSE, 18.0, ui::c().accent))
                .padding(9).style(ui::secondary).on_press(Message::WaveReset), "К Моей волне"));
        }
        let tune = hint(glow(button(ui::icon(ui::TUNE, 25.0, ui::c().accent))
            .padding(6).style(ui::ghost).on_press(Message::WaveSettings), 18.0),
            "Все настройки волны");
        let personal = title == "Моя волна" || self.wave_queue;
        let caption = text(title).size(if compact { 25 } else { 30 }).wrapping(Wrapping::WordOrGlyph).align_x(Alignment::Center).font(ui::font_headline()).color(ui::c().strong);
        let caption: Element<'_, Message> = if personal {
            hint(button(caption).style(ui::ghost).padding(0).on_press(Message::DialogOpen(Dialog::WaveTune)), "Настроение, язык и характер")
        } else { caption.into() };
        let queue: Element<'_, Message> = if active.is_some() {
            hint(button(ui::icon(ui::QUEUE, 24.0, ui::c().accent))
                .padding(7).style(ui::ghost).on_press(Message::WaveDrawer(true)),
                self.wave_queue_label())
        } else { Space::new().into() };
        let head = row![
            container(tune).center(44),
            container(row![
                caption,
                tools
            ].spacing(if has_tools { 10 } else { 0 }).align_y(Alignment::Center)).center_x(Length::Fill),
            container(queue).center(44)
        ].align_y(Alignment::Center).width(room);
        let mut body = column![head].spacing(0).align_x(Alignment::Center);
        if !tuned.is_empty() {
            body = body.push(button(text(tuned).size(14).font(ui::font_medium()).align_x(Alignment::Center)
                .wrapping(Wrapping::WordOrGlyph).color(if failed { ui::c().text } else { ui::c().accent }))
                .style(ui::ghost).padding([4,8]).on_press(Message::DialogOpen(Dialog::WaveTune)));
        }
        body = body.extend(output);
        let tint = active.and_then(|t| self.cover_tints.get(&t.id).copied()).unwrap_or(ui::c().accent);
        let stage_width = room.min(side * 1.78);
        let stage_height = side + if short { 16.0 } else if compact { 32.0 } else { 52.0 };
        let glow_art = canvas(ui::CoverLight { moving, tint }).width(stage_width).height(stage_height);
        let mut stage = stack![glow_art].width(stage_width).height(stage_height);
        if let Some(track) = active {
            let art = reveal(self.sleeve_art(track, side, 18.)).clip();
            let cover = self.player_hint(button(art).padding(0).style(ui::bare).on_press(Message::FullToggle), OPEN_PLAYER_HINT, &["W"]);
            stage = stage.push(container(cover).width(stage_width).height(stage_height)
                .align_x(Alignment::Center).align_y(Alignment::Center));
            let size = (room / (track.artists.chars().count().max(1) as f32 * 0.79))
                .clamp(23.0, if compact { 31.0 } else { 40.0 });
            let artists = text(track.artists.as_str()).font(ui::font_headline()).size(size)
                .color(ui::c().strong).align_x(Alignment::Center).wrapping(Wrapping::WordOrGlyph);
            let action = match track.artist_list.as_slice() {
                [] => Message::FullToggle,
                [(name, id)] => artist_message(name, id),
                _ => Message::ArtistPicker(track.clone()),
            };
            let details = column![
                button(artists).padding(0).style(ui::bare).on_press(action),
                button(track_title(track, self.actual_replacement(track), if compact { 17.0 } else { 21.0 }, ui::font_medium(),
                    ui::c().muted, true)).padding(0).style(ui::bare).on_press(Message::FullToggle)
            ].align_x(Alignment::Center).spacing(5);
            body = body.push(stage).push(details);
        } else if failed {
            body = body.push(column![
                text("Проверьте подключение и повторите поиск. Можно также изменить фильтры.").size(15)
                    .align_x(Alignment::Center).color(ui::c().muted),
                button(text("Повторить")).style(ui::accent).padding([8,18]).on_press(Message::WaveRetry(self.wave_wanted)),
                button(text("Изменить фильтры")).style(ui::secondary).padding([8,18]).on_press(Message::DialogOpen(Dialog::WaveTune))
            ].spacing(12).padding(18).align_x(Alignment::Center));
        } else {
            let start = shine(button(container(ui::icon(ui::PLAY, 54.0, ui::transport_colors().on_accent)).center(108))
                .padding(0).style(ui::round).on_press_maybe((!self.wave_loading).then_some(Message::WaveStart)), 54.0);
            let launch = column![start, text(if self.wave_loading { "Загружаем Мою волну…" } else { "Запустить волну" })
                .size(22).font(ui::font_headline()).color(ui::c().strong)].spacing(18).align_x(Alignment::Center);
            body = body.push(stage.push(container(launch).width(stage_width).height(stage_height)
                .align_x(Alignment::Center).align_y(Alignment::Center)));
        }
        if let Some(track)=active.filter(|_| smart) {
            let bt=smart_wave::view(Some(track));
            let mut context=row![].spacing(10).align_y(Alignment::Center);
            let reason=smart_wave::reason(track);
            if let Some(why)=&reason {context=context.push(text(why.clone()).size(13).color(ui::c().muted));}
            if !bt.key.is_empty(){
                let action=if bt.muted{"Вернуть для"}else{"Не предлагать для"};
                let name=if bt.alias.trim().is_empty(){bt.name}else{bt.alias};
                let label=format!("{action} «{}»",clipped(&name,20));
                context=context.push(button(text(label).size(13).color(ui::c().accent)).style(ui::ghost).padding([4,8])
                    .on_press(Message::Bluetooth(smart_wave::Route::Exclude(bt.key.clone(),track.id.clone()))));
            }
            if reason.is_some() || !bt.key.is_empty(){ body=body.push(context.wrap()); }
        }
        if let Some(note) = word {
            body = body.push(Space::new().height(14)).push(note);
        }
        let mut count = 0;
        if let Some((_, hints)) = self.wheel.as_ref().filter(|_| self.wheel_ready()) {
            count = hints.len();
            let card_w = layout.card_width();
            let h = layout.card_height();
            let slim = h < 85.0;
            let header = row![
                text("Подборки").size(21).font(ui::font_headline()).color(ui::c().strong),
                Space::new().width(Length::Fill),
                button(text("Все").size(17).font(ui::font_headline()).color(ui::c().accent))
                    .padding([3,5]).style(ui::ghost).on_press(Message::WheelShow(true))
            ].width(room).align_y(Alignment::Center);
            let mut cards = column![].spacing(WAVE_CARD_GAP).width(room);
            let palette = [0x6046a7u32, 0xab304f, 0x16777b, 0x354c96, 0xb25835];
            let card = |at: usize, item: &api::WheelItem| {
                let active = self.wave_queue && matches!(&item.action, api::WheelAction::Wave(seeds) if *seeds == self.wave_base);
                let base = item.color.as_deref().and_then(ui::hex_color).unwrap_or_else(|| {
                    let v = palette[at % palette.len()];
                    iced::Color::from_rgb8((v>>16) as u8,(v>>8) as u8,v as u8)
                });
                let color = move |_: &iced::Theme, status: button::Status| {
                    let gain = match status {button::Status::Hovered => 0.9,button::Status::Pressed => 0.55,_=>0.72};
                    let mix = |l: f32| iced::Color::from_rgb(0.06 + l*base.r,0.04 + l*base.g,0.08 + l*base.b);
                    let grad = iced::gradient::Linear::new(iced::Radians(1.05))
                        .add_stop(0.0,mix(0.26)).add_stop(0.65,mix(gain * 0.56)).add_stop(1.0,mix(gain));
                    let border = iced::border::rounded(13);
                    button::Style { background: Some(iced::Background::Gradient(grad.into())),
                        border: if active { border.color(ui::c().accent).width(2) } else { border },
                        text_color:iced::Color::WHITE,..button::Style::default() }
                };
                let mut label = column![].spacing(3).width(Length::Fill);
                let kind = match &item.action {
                    api::WheelAction::Wave(seeds) if seeds.iter().any(|key| key.starts_with("artist:")) => "Артист",
                    api::WheelAction::Wave(seeds) if seeds.iter().any(|key| key.starts_with("genre:")) => "Жанр",
                    api::WheelAction::Album(_) => "Альбом",
                    api::WheelAction::WaveForTwo => "Вместе",
                    api::WheelAction::Setting => "Настройки",
                    _ => "Подборка",
                };
                if !slim {
                    label = label.push(text(kind).size(12).font(ui::font_medium()).color(iced::Color::WHITE.scale_alpha(0.82)));
                }
                label = label.push(fit(&item.title).size(if card_w < 280.0 { 14 } else if slim { 15 } else { 17 })
                    .lines(if !slim && h < 96.0 { 2 } else { 3 }).font(ui::font_headline()).color(iced::Color::WHITE));
                let mut line = row![container(label).width(Length::Fill).clip(true)].spacing(6).align_y(Alignment::Center);
                let s = (h-18.0).min(card_w * 0.27);
                if let Some(pic) = self.covers.get(&format!("{WHEEL_COVER}{}", item.id)) {
                    let art = image(pic.clone()).width(s).height(s).content_fit(iced::ContentFit::Cover).border_radius(10);
                    line = line.push(reveal(art).clip());
                } else {
                    line = line.push(wave_placeholder(s, 10.0, 1.0));
                }
                let card = button(container(line).center_y(Length::Fill).width(Length::Fill).clip(true))
                    .width(card_w).height(h).padding(Padding::new(7.0).left(13))
                    .style(color).on_press(Message::WheelPick(at));
                shine(card, 14.0)
            };
            for (i, chunk) in hints.chunks(layout.columns).enumerate() {
                let mut strip = row![].spacing(WAVE_CARD_GAP);
                for (j, item) in chunk.iter().enumerate() {
                    strip = strip.push(card(i * layout.columns + j, item));
                }
                cards = cards.push(strip);
            }
            body = body.push(Space::new().height(if compact { 16 } else { 28 }))
                .push(header).push(Space::new().height(12)).push(cards);
        }
        body = body.push(container(legal::project_footer()).width(room).center_y(wave_home::FOOTER));
        let scroll = ui::scroll_y_thin(body.width(room))
            .id(Id::new(WAVE_SCROLL)).width(Length::Fill).height(Length::Fill)
            .on_scroll(move |view| Message::WaveScrolled(layout.viewport(view, count)));
        let mut stage = stack![scroll];
        if self.wave_viewport.is_some_and(|v| v.offset > 280.) {
            let top = button(text("↑ Наверх").size(14)).style(ui::secondary)
                .padding([8, 14]).on_press(Message::CollectionTop);
            stage = stage.push(container(top).padding([10, 16]).align_right(Length::Fill).align_bottom(Length::Fill));
        }
        // Постоянное дерево страницы сохраняет позицию прокрутки при выходе из «Все».
        let shown = if self.wheel_ready() { smooth_step(self.wheel_reveal) } else { 0.0 };
        let page = reveal(stage).shift(0.0, shown * height).scale(1.0 - 0.1 * shown, 0.5, 1.0)
            .inert(shown > 0.0 || self.wave_drawer.item.is_some());
        let mut layers = stack![page];
        if self.wave_drawer.item.is_some() {
            let open = self.wave_drawer.shown();
            let width = (area.width * 0.32).clamp(320., 396.).min(area.width);
            let scrim = mouse_area(container(Space::new()).width(Length::Fill).height(Length::Fill)
                .style(move |_| container::Style::default().background(iced::Color::BLACK.scale_alpha(0.24 * open))))
                .on_press(Message::WaveDrawer(false));
            let drawer = reveal(anim::block(self.wave_up_next(width, next)))
                .shift((1. - open) * width, 0.).inert(open < 1. || !self.wave_drawer.live);
            layers = layers.push(scrim).push(container(drawer).align_right(Length::Fill));
        }
        if shown > 0.0 {
            let wheel = reveal(self.view_wheel()).shift(0.0, -(1.0 - shown) * height * 0.7)
                .scale(0.9 + 0.1 * shown, 0.5, 0.5).inert(shown < 1.0);
            layers = layers.push(wheel);
        }
        reveal(container(layers).width(Length::Fill).height(Length::Fill)).clip().into()
    }

    /// Большой плеер на всё окно: обложка, название, перемотка и кнопки. Новый трек
    /// проявляется прозрачностью: фон плеера — градиент, сплошная вуаль легла бы на него
    /// тёмным прямоугольником.
    fn player_body<'a>(&'a self, track: &'a Track, art: f32, line: f32, gap: f32, wide: bool, compact: bool, pane_height: f32, original_art:f32) -> Element<'a, Message> {
        let pane_width = art;
        let sleeve = lyric_pane::full_art(line, pane_height);
        let showing = self.lyric_motion.mounted();
        let travel = 1. - self.lyric_motion.shown();
        let art = if showing && wide { sleeve.unwrap_or(72.0) } else { art };
        let alpha = anim::ease_out(1.0 - self.track_veil);
        let shift = 10.0 * (1.0 - alpha);
        let radius = (art * 0.045).clamp(12.0, 28.0);
        let cover=self.sleeve_art(track,art,radius);
        let cover = container(cover).width(art).height(art).style(move |_| {
            container::Style::default().border(iced::border::rounded(radius))
                .background(ui::c().tile.scale_alpha(alpha))
                .shadow(iced::Shadow {
                    color: iced::Color::BLACK.scale_alpha(if ui::is_light() { 0.16 * alpha } else { 0.42 * alpha }),
                    offset: iced::Vector::new(0.0, art * 0.032),
                    blur_radius: (art * 0.09).min(48.0),
                })
        });
        let cover = reveal(cover).shift(0.0, shift).clip();
        let compactness=if compact {1.0}else{self.lyric_motion.shown().max(((420.-line)/40.).clamp(0.,1.))};
        let size=|small:f32,normal:f32|normal+(small-normal)*compactness;
        let name_size = (line * 0.079).clamp(24.0, size(32.0,46.0));
        let artist_size = (line * 0.043).clamp(16.0, 23.0);
        // Пара строк под длинные названия, у артистов сохраняется выбор каждого участника.
        let (explicit, unlocked) = title_badges(track, self.actual_replacement(track));
        let reserve = (u8::from(explicit) + u8::from(unlocked)) as f32 * EXPLICIT_RESERVE;
        let title = fit(&track.title).size(name_size).font(ui::font_headline()).lines(2).reserve(reserve);
        let ink = ui::c().strong.scale_alpha(alpha);
        let title: Element<'a, Message> = if track.album.is_some() {
            hover_line(title, ink, ui::c().accent, Message::OpenAlbum(track.clone())).into()
        } else {
            title.color(ink).into()
        };
        let artist = fit(&track.artists).size(artist_size).font(ui::font_medium()).lines(if compact { 1 } else { 2 });
        let muted = ui::c().text.scale_alpha(0.74 * alpha);
        let names: Element<'a, Message> = match track.artist_list.as_slice() {
            [] => artist.color(muted).into(),
            [(name, id)] => hover_line(artist, muted, ui::c().accent, artist_message(name, id)).into(),
            _ => hover_line(artist, muted, ui::c().accent, Message::ArtistPicker(track.clone())).into(),
        };
        let mut title_line = row![title].spacing(6).align_y(Alignment::Center);
        if explicit {
            title_line = title_line.push(container(text("E").size(11).font(ui::font_medium()).color(ink)).center(16).style(ui::explicit));
        }
        if unlocked {
            title_line = title_line.push(hint(container(ui::icon(ui::UNLOCKED, 12.0, ink)).center(16).style(ui::explicit), "Добавленная запись"));
        }
        let about = column![title_line, names].spacing(size(5.0,8.0)).width(Length::Fill);
        let mode = |icon, on: bool, message, label, slot| {
            let color = if on { ui::c().accent } else { ui::c().text.scale_alpha(0.8) };
            self.player_hint(glow(button(ui::icon(icon, size(21.0,24.0), color)).padding(6).style(ui::ghost).on_press(message), 20.0), label, &[slot])
        };
        let disliked = self.disliked.contains(&track.id);
        let reactions = if personal_song::is_local(&track.id) {
            row![self.like_button(track, 25.0)]
        } else { row![
            mode(ui::DISLIKE, disliked, Message::Dislike(track.clone()), if disliked { "Убрать дизлайк" } else { "Не нравится" },"D"),
            self.like_button(track, size(26.0,29.0)),
        ].spacing(size(7.0,12.0)).align_y(Alignment::Center) };
        let info = row![about, reactions].spacing(12).align_y(Alignment::Center).width(line);

        let side = |icon, message, label, slot| {
            self.player_hint(glow(button(ui::icon(icon, size(29.0,34.0), ui::c().strong)).padding(7).style(ui::ghost).on_press(message), 24.0), label, &[slot])
        };
        let play = if self.is_playing() { ui::PAUSE } else { ui::PLAY };
        let diameter = size(62.0,76.0);
        let toggle = shine(button(container(ui::icon(play, diameter * 0.53, ui::transport_colors().on_accent)).center(diameter))
            .padding(0).style(ui::round).on_press(Message::Toggle), diameter * 0.5);
        let controls_width = diameter + 2.0 * (size(29.0,34.0) + 14.0 + size(21.0,24.0) + 12.0);
        let mut transport = row![].spacing((line * 0.074).clamp(6.0, 40.0).min(((line - controls_width) / 4.0).max(0.0)))
            .align_y(Alignment::Center);
        transport = transport.push(mode(ui::SHUFFLE, self.active_shuffle(), Message::ShuffleToggle, "В случайном порядке","S"));
        transport = transport
            .push(side(ui::PREVIOUS, Message::Previous, "Предыдущая песня","P"))
            .push(self.player_hint(toggle, if self.is_playing() { "Пауза" } else { "Воспроизведение" }, &["Пробел","K"]))
            .push(side(ui::NEXT, Message::Next, "Следующая песня","N"));
        {
            let icon = if self.active_repeat() == Repeat::One { ui::REPEAT_ONE } else { ui::REPEAT };
            transport = transport.push(mode(icon, self.active_repeat() != Repeat::Off, Message::RepeatNext, repeat_hint(self.active_repeat()),"R"));
        }

        // Если раздел уже открыт под плеером, достаточно убрать плеер.
        let lyrics = Message::LyricsToggle;
        let queue = if self.section == Section::Queue { Message::FullToggle } else { Message::QueueToggle };
        let mut tools = row![].align_y(Alignment::Center).spacing(size(6.0,10.0));
        if !track.remember || self.has_lyrics(track) {
            let color = if self.full_lyrics { ui::c().accent } else { ui::c().text };
            let face = row![ui::icon(ui::LYRICS, 19.0, color), text("Текст").size(14).font(ui::font_medium()).color(color)]
                .spacing(7).align_y(Alignment::Center);
            tools = tools.push(shine(button(face).padding([9, 13]).style(ui::secondary).on_press(lyrics), 18.0));
        }
        let tool_size = size(20.0,23.0);
        tools = tools.push(mode(ui::TUNE, matches!(self.playback_quality(), Quality::Lossless | Quality::PreferFlac | Quality::OnlyFlac) || self.eq.enabled, Message::EqOpen, "Настройки звука",""));
        if let Some(speed) = self.speed_tool(tool_size) {
            tools = tools.push(speed);
        }
        tools = tools.push(mode(ui::QUEUE, self.section == Section::Queue, queue, "Открыть очередь",""));
        let volume = self.view_volume(tool_size, (line >= 408.0).then(|| (line - 347.0).clamp(48.0, 138.0)));
        let tools: Element<'a, Message> = if line < 325.0 {
            column![tools.wrap(), volume].spacing(8).align_x(Alignment::Center).width(line).into()
        } else {
            tools.push(Space::new().width(Length::Fill)).push(volume).width(line).into()
        };
        let mut controls=column![].width(line).align_x(Alignment::Center);
        if self.studio.scene_enabled() && self.player.as_ref().is_some_and(|p|p.pan.has_correction()) {
            controls=controls.push(self.sq_tabs()).push(Space::new().height(8.));
        }
        let controls = controls.push(column![
            reveal(info).shift(0.0, shift),
            Space::new().height(size(12.0,20.0)),
            self.seek_line(track, Length::Fixed(line)),
            self.stream_controls(track, false),
            Space::new().height(size(10.0,15.0)),
            transport,
            Space::new().height(size(24.0,38.0)),
            tools,
        ].width(line).align_x(Alignment::Center));
        if showing && wide {
            let mut deck = column![].width(line).align_x(Alignment::Center).spacing(16);
            let edge=sleeve.unwrap_or(72.);
            let original=original_art;
            let dx=-(gap+(line+pane_width)*0.5)*travel;
            let dy=(pane_height-edge)*0.50*travel;
            let flight=reveal(cover).scale(1.+(original/edge-1.)*travel,0.5,0.5)
                .shift(dx,dy).inert(true);
            deck=deck.push(flight);
            let controls = reveal(controls).shift(0., -(edge+16.)*0.50*travel).inert(self.lyric_motion.busy());
            let pane = container(self.lyric_panel(track, LyricHeader::FullPlayer)).width(pane_width).height(pane_height).clip(true);
            let pane = reveal(pane).shift(-pane_width*travel*0.80,0.).clip().inert(self.lyric_motion.busy());
            row![pane, deck.push(controls)].spacing(gap).align_y(Alignment::Center).into()
        } else if showing {
            let height = (pane_height - 350.).max(260.);
            let pane = container(self.lyric_panel(track, LyricHeader::FullPlayer)).width(line).height(height);
            let pane = reveal(pane).shift(0., height * travel).clip();
            let mut layers = stack![].width(line).height(height);
            if self.lyric_motion.busy() {
                layers = layers.push(reveal(container(cover).center_x(line).center_y(height)).shift(0., -height * (1. - travel)).clip().inert(true));
            } else {
                // Keep the lyric pane at the same tree index so finishing
                // the animation won't reset a user's manual scroll.
                layers = layers.push(Space::new().width(line).height(height));
            }
            let pane = layers.push(pane);
            column![pane, controls].spacing(gap).align_x(Alignment::Center).into()
        } else if wide {
            row![cover, controls].spacing(gap).align_y(Alignment::Center).into()
        } else {
            column![cover, controls].spacing(gap).align_x(Alignment::Center).into()
        }
    }

    /// Обложка и управление занимают две колонки. В узком окне обложка поднимается над треком.
    fn output_profiles(&self)->Option<(String,String,String)> {
        let player=self.player.as_ref().filter(|p| !p.reconnecting())?;
        let name=smart_wave::output_name()?;
        let wave=smart_wave::profile_label();
        let sq=if !self.studio.unlocked() {"Нет доступа".to_owned()}
            else if self.studio.pure {"Чистый звук".into()}
            else {
                let (_,bank)=player.pan.snapshot();
                if bank.comparing {"Обход эффектов".into()}
                else if !bank.edit().enabled || !player.pan.has_correction() {"Выключено".into()}
                else if player.pan.bindings().0.is_some() {format!("{} · Привязка",bank.edit().name)}
                else {bank.edit().name.clone()}
            };
        (!player.reconnecting()).then(||(profile_text(&name),profile_text(&wave),profile_text(&sq)))
    }

    fn view_profiles(&self)->Element<'_,Message> {
        let alpha=self.dialog_fade.shown();
        let mut body=column![row![
            text("Bluetooth").size(21).font(ui::font_headline()).width(Length::Fill),
            button(ui::icon(ui::CLOSE,20.,ui::c().text)).padding(6).style(ui::ghost).on_press(Message::MenuClose)
        ].align_y(Alignment::Center)].spacing(12);
        if let Some((name,wave,sq))=self.output_profiles(){
            let entry=|value:String,action:Option<Message>|button(text(value).size(16))
                .width(Length::Fill).style(ui::secondary).padding(10).on_press_maybe(action);
            body=body.push(entry(format!("Звук · {name}"),Some(Message::DialogOpen(Dialog::StreamInfo))))
                .push(entry(format!("Моя волна · {wave}"),Some(Message::ProfileSettings(false))))
                .push(entry(format!("SQ · {sq}"),self.studio.unlocked().then_some(Message::ProfileSettings(true))));
        }else{body=body.push(text("Устройство отключено"));}
        let window=reveal(container(body).width(TUNE_WIDTH).padding(24).style(ui::popover_faded(alpha)))
            .scale(0.94+0.06*alpha,0.5,0.5);
        let dim=iced::Color::BLACK.scale_alpha(0.6*alpha);
        reveal(mouse_area(container(mouse_area(window).on_press(Message::DialogInput(self.dialog_text.clone()))).center(Length::Fill).style(move |_| container::Style::default().background(dim))).on_press(Message::MenuClose)).inert(!self.dialog_fade.live).into()
    }

    fn view_full(&self) -> Option<Element<'_, Message>> {
        self.full_fade.item?;
        let track = self.current_track()?;
        let (width, height) = *WINDOW.lock().unwrap();
        let wide = width >= 740.0;
        let compact = height < 670.0 || width < 820.0;
        let margin = (width * 0.05).clamp(16.0, 84.0);
        let available = (width - 2.0 * margin).max(200.0);
        let gap = if wide { (width * 0.064).clamp(32.0, 104.0) } else { 20.0 };
        let cover_max = FULL_COVER_MAX * (width / 1420.0).clamp(1.0, 1.24);
        let original_art = if wide {
            ((available - gap) * 0.485).min(height - 162.0).clamp(WAVE_COVER_MIN, cover_max)
        } else {
            (height - FULL_CHROME - 64.0).clamp(WAVE_COVER_MIN, FULL_COVER_MAX).min(available)
        };
        let art = if wide {
            original_art+(((available-gap)*0.51).min(740.)-original_art)*self.lyric_motion.shown()
        }else{original_art};
        let line = if wide { (available - art - gap).min(WAVE_COLUMN * 1.14) } else { available.min(WAVE_COLUMN) };
        let source = if self.wave_queue {
            self.wave_title.as_deref().unwrap_or("Моя волна")
        } else {
            self.queue_title.as_deref().filter(|s| !s.is_empty()).unwrap_or("Сейчас играет")
        };
        let collapse = self.player_hint(glow(button(ui::icon(ui::COLLAPSE, 30.0, ui::c().text)).padding(7).style(ui::ghost).on_press(Message::FullToggle), 22.0), "Свернуть плеер",&["W"]);
        let label = fit(source).size(16).font(ui::font_medium()).color(ui::c().text);
        let label: Element<'_, Message> = if self.wave_queue {
            hint(button(label).style(ui::ghost).padding(0).on_press(Message::DialogOpen(Dialog::WaveTune)), "Настроение, язык и характер")
        } else { label.into() };
        let mut context = row![label].spacing(8).align_y(Alignment::Center);
        if let Some(cap)=self.traffic.cap() {
            let current=self.sound.as_ref().map(|s|s.kbps).filter(|n|*n>0);
            let meter=match current {
                Some(n)=>format!("≈ {n} · лимит {cap} кбит/с"),
                None=>format!("Лимит {cap} кбит/с"),
            };
            context=context.push(text(meter).size(12).color(ui::c().accent).wrapping(Wrapping::None));
        }
        if uncensor::is_catalog_track(&track.id) {
            context = context.push(hint(ui::icon(ui::NOTES, 16.0, ui::c().accent), "Дополнительный каталог"));
        }
        if track.plus_only && !ui::HAS_PLUS.load(Ordering::Relaxed) {
            context = context.push(container(text("Плюс").size(11).font(ui::font_medium())).padding([1, 6]).style(ui::plus));
        }
        let header=column![context].extend(self.output_button()).align_x(Alignment::Center);
        let head = row![collapse, container(header).center_x(Length::Fill).clip(true), container(self.more_button(track, 25.0)).center(44)]
            .spacing(12).align_y(Alignment::Center);
        let pane_height = (height - caption::HEIGHT - if compact { 98.0 } else { 118.0 }).max(270.0);
        let body = self.player_body(track, art, line, gap, wide, compact, pane_height,original_art);
        // В коротком окне прокручивается только содержимое, шапка остаётся на месте.
        let body = ui::scroll(container(body).center_x(Length::Fill).padding([12, 0])).height(Length::Shrink);
        let page = column![head, container(body).center(Length::Fill)]
            .padding(Padding::new(margin).top(caption::HEIGHT + 8.0).bottom(if compact { 20.0 } else { 40.0 }))
            .width(Length::Fill).height(Length::Fill);
        let tint = self.full_tint;
        let illustrated = matches!(self.skin, Skin::Akane | Skin::Sakura | Skin::Eclipse | Skin::Winter | Skin::Orbit);
        let art = illustrated && self.full_fade.shown() >= 0.999;
        let light = ui::is_light();
        let lite = self.lite;
        let base = ui::c().content;
        // Свечение ярче у обложки, а под текстом фон близок к базовому цвету темы.
        let shade = move |mix: f32, opacity: f32| {
            let mix = if illustrated { mix * 0.14 } else if light { mix * 0.65 } else { mix };
            iced::Color::from_rgba(
                base.r + (tint.r - base.r) * mix,
                base.g + (tint.g - base.g) * mix,
                base.b + (tint.b - base.b) * mix,
                if art { 0.17 + 0.49 * opacity } else if illustrated || lite { 1.0 } else if light { opacity.max(0.82) } else { opacity },
            )
        };
        let back = move |_: &iced::Theme| container::Style {
            background: Some(iced::Background::Gradient(iced::Gradient::Linear(
                iced::gradient::Linear::new(iced::Radians(if wide { 2.02 } else { std::f32::consts::PI }))
                    .add_stop(0.0, shade(FULL_TINT * 0.72, 0.54))
                    .add_stop(0.30, shade(FULL_TINT * 0.56, 0.48))
                    .add_stop(0.66, shade(FULL_TINT * 0.20, 0.83))
                    .add_stop(1.0, shade(0.03, 0.94))
            ))),
            ..container::Style::default()
        };
        let page = container(page).width(Length::Fill).height(Length::Fill).style(back);
        let page: Element<'_, Message> = if !self.full_shader() {
            page.into()
        } else {
            let vibe = vibe::Vibe { color: tint, time: self.vibe_time, levels: self.vibe_levels };
            stack![iced::widget::shader(vibe).width(Length::Fill).height(Length::Fill), page].into()
        };
        let sheet = anim::block(page);
        Some(reveal(sheet).shift(0.0, height * (1.0 - self.full_fade.shown())).inert(!self.player_full).into())
    }

    fn view_volume<'a>(&self, icon: f32, width: Option<f32>) -> Element<'a, Message> {
        let shown = if self.muted { 0.0 } else { volume_scale::position(self.volume) };
        let mute = glow(button(ui::icon(if self.muted { ui::VOLUME_OFF } else { ui::VOLUME }, icon, ui::c().muted)).padding(4).style(ui::ghost).on_press(Message::ToggleMute), 20.0);
        let mut line = row![self.player_hint(mute, if self.muted { "Включить звук" } else { "Выключить звук" },&["M"])].spacing(6).align_y(Alignment::Center);
        if let Some(width) = width {
            let rail=canvas(seek::Seek { value: shown, total: 1.0, on_change: |p| Message::Volume(volume_scale::gain(p)), on_done: None }).width(width).height(SEEK_HEIGHT);
            let tip=container(text(volume_scale::label(shown)).size(13).color(ui::c().text)).padding([6,10]).style(ui::tip);
            line=line.push(tooltip(rail,tip,tooltip::Position::Top).gap(6));
        }
        line.into()
    }

    /// История по дням, как в оригинале: в каждом дне — откуда слушали и что.
    fn view_history(&self) -> Element<'_, Message> {
        let back = back_button();
        let title = row![back, text("История").size(36).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center);
        if self.history_tracks.is_empty() {
            let center = if self.history_loading { skeleton_list() } else { placeholder("Пока пусто", Some("Тут найдётся всё, что вы слушали в последнее время")) };
            return column![title, self.area(center)].spacing(16).height(Length::Fill).into();
        }
        let (shown, top, bottom) = self.history_window();
        let today = local_today();
        let mut list = column![Space::new().height(top)].padding(Padding::ZERO.right(SCROLLBAR));
        for HistoryLine { row, height, .. } in &self.history_lines[shown] {
            list = list.push(match row {
                HistoryRow::Day(at) => {
                    let day = text(history_day(&self.history_blocks[*at].date, today)).size(24).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None);
                    container(day).height(*height).padding(Padding::new(8.0).bottom(6)).align_y(Alignment::End).into()
                }
                HistoryRow::Head(at) => container(self.history_head(&self.history_blocks[*at])).height(*height).padding([0, 8]).center_y(*height).into(),
                HistoryRow::Track(index) => self.view_track(Section::History, *index, &self.history_tracks[*index]),
            });
        }
        list = list.push(Space::new().height(bottom));
        let scroll = ui::scroll(list).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).height(Length::Fill);
        column![title, self.area(scroll)].spacing(16).height(Length::Fill).into()
    }

    /// Откуда слушали: вид места и его название ссылкой, как в оригинале.
    fn history_head<'a>(&self, block: &'a api::HistoryBlock) -> Element<'a, Message> {
        let label = |words: &'static str| text(words).size(15).color(ui::c().muted).wrapping(Wrapping::None);
        let link = |name: String, message: Message| hover_line(text(name).size(15).font(ui::font_medium()).wrapping(Wrapping::None), ui::c().text, ui::c().strong, message);
        let first = self.history_tracks.get(block.tracks.start);
        let (kind, target): (&'static str, Option<(String, Message)>) = match &block.from {
            api::HistoryFrom::Other => ("Слушали вперемешку", None),
            api::HistoryFrom::Search => ("Результаты поиска", None),
            api::HistoryFrom::Catalog => ("Каталог Tune", None),
            api::HistoryFrom::Wave { title, seeds } => {
                let open = Message::WaveStartSeeds(seeds.clone(), Some(title.clone()));
                if title == "Моя волна" { ("", Some((title.clone(), open))) } else { ("Моя волна", Some((title.clone(), open))) }
            }
            api::HistoryFrom::Playlist(list) => ("Плейлист", Some((list.title.clone(), Message::HomeOpen(HomeItem::Playlist(list.clone()))))),
            api::HistoryFrom::Album(id) => {
                // Название альбома — у его трека: отдельно Яндекс его не присылает.
                let name = first.filter(|track| track.album.as_deref() == Some(id)).map_or_else(String::new, |track| track.album_title.clone());
                let card = Card { id: id.clone(), title: name.clone(), subtitle: String::new(), cover: None };
                ("Альбом", Some((name, open_album(&card))))
            }
            api::HistoryFrom::Artist(id) => {
                let name = first.and_then(|track| track.artist_list.iter().find(|(_, artist)| artist == id)).map_or_else(String::new, |(name, _)| name.clone());
                let card = Card { id: id.clone(), title: name.clone(), subtitle: String::new(), cover: None };
                ("Исполнитель", Some((name, open_artist(&card))))
            }
        };
        let mut line = row![].spacing(8).align_y(Alignment::Center);
        if !kind.is_empty() {
            line = line.push(label(kind));
        }
        if let Some((name, message)) = target.filter(|(name, _)| !name.is_empty()) {
            line = line.push(link(name, message));
        }
        line.into()
    }

    /// Дизлайки: треки и исполнители на двух вкладках.
    fn view_dislikes(&self) -> Element<'_, Message> {
        let back = back_button();
        let title = row![back, text("Дизлайки").size(36).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center);
        let chip = |label, artists: bool| shine(button(text(label)).padding([7, 16]).style(ui::chip(artists == self.dislikes_artists)).on_press(Message::DislikesTab(artists)), 18.0);
        let tabs = row![chip("Треки", false), chip("Исполнители", true)].spacing(8);
        let center: Element<'_, Message> = if self.dislikes_artists {
            if self.disliked_artists.is_empty() {
                placeholder("Пока пусто", Some("Здесь появятся исполнители, которые вам не нравятся"))
            } else {
                let cards = container(self.view_cards(&self.disliked_artists, ARTIST_COVER, true, open_artist)).padding(Padding::ZERO.right(SCROLLBAR));
                ui::scroll(cards).width(Length::Fill).height(Length::Fill).into()
            }
        } else if !self.disliked_list.is_empty() {
            self.view_list(Section::Dislikes, None)
        } else if self.history_loading {
            skeleton_list()
        } else {
            placeholder("Пока пусто", Some("Здесь появятся треки, которые вам не понравились"))
        };
        column![title, tabs, self.area(center)].spacing(16).height(Length::Fill).into()
    }

    fn view_track_page<'a>(&'a self, name: &'a str, tracks: &'a [Track], empty: &'a str, section: Section) -> Element<'a, Message> {
        let back = back_button();
        let title = row![back, text(name).size(36).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center);
        let center: Element<'a, Message> = if !tracks.is_empty() {
            self.view_list(section, None)
        } else if self.history_loading {
            skeleton_list()
        } else {
            placeholder("Пока пусто", Some(empty))
        };
        column![title, center].spacing(16).height(Length::Fill).into()
    }

    fn view_settings(&self) -> Element<'_, Message> {
        let title = |label| text(label).size(20).font(ui::font_medium()).color(ui::c().text);
        let choice = |label, chosen, press| shine(button(text(label)).padding([9, 18]).style(if chosen { ui::accent } else { ui::secondary }).on_press(press), 20.0);
        let link = |label, press| shine(button(text(label)).padding([9, 18]).style(ui::secondary).on_press(press), 20.0);
        let toggle = |label, about, on, press| self.preference(label, about, on, press);
        let group = |name, items: Vec<Element<'static, Message>>| -> Element<'static, Message> { column![title(name)].extend(items).spacing(8).into() };

        let (header, matches) = self.settings_header();
        let content: Element<'_, Message> = if let Some(matches) = matches { matches } else { match self.settings_tab {
            SettingsTab::Main => {
                column![
                    column![
                        title("Оформление"),
                        text("Темы, цвета и шкала трека").color(ui::c().muted),
                        row![link("Открыть оформление", Message::Open(Section::Customize))],
                    ]
                    .spacing(12),
                    column![toggle("Включить lite-версию", "Визуальные эффекты и анимации будут загружаться в облегчённом формате", Some(self.lite), Some(Message::LiteToggle))].spacing(12),
                    self.mark("Пульт телефона по Wi-Fi", self.remote_settings()),
                    self.mark("Личная библиотека по Wi-Fi", self.bridge_settings()),
                    group("Боковая панель", vec![
                        toggle("Книги и подкасты", "Пункт «Книги и подкасты» в боковой панели: аудиокниги, подкасты и выпуски", Some(self.books_tab), Some(Message::BooksToggle)),
                        toggle("Детский раздел", "Пункт «Детям» в боковой панели: сказки, песни и аудиокниги для детей", Some(self.kids), Some(Message::KidsToggle)),
                        toggle("Концерты", "Пункт «Концерты» в боковой панели: афиша концертов в вашем городе", Some(self.concerts_tab), Some(Message::ConcertsToggle)),
                    ]),
                ]
                .spacing(28)
                .into()
            }
            SettingsTab::Window => {
                let prefs = self.window_prefs;
                let set = |change: fn(&mut settings::WindowPrefs)| {
                    let mut next = prefs;
                    change(&mut next);
                    Some(Message::WindowPrefSet(next))
                };
                column![
                    group("Запуск", vec![
                        #[cfg(target_os="linux")]
                        toggle("Запускать при входе", "Открывать ASIS при запуске рабочего стола", Some(prefs.autostart), set(|p| p.autostart = !p.autostart)),
                        #[cfg(windows)]
                        toggle("Запускать вместе с Windows", "ASIS стартует свёрнутым в трей", Some(prefs.autostart), set(|p| p.autostart = !p.autostart)),
                        #[cfg(windows)]
                        toggle("Запускать свёрнутым", "Окно не появится при обычном запуске — откройте его из трея", Some(prefs.start_minimized), set(|p| p.start_minimized = !p.start_minimized)),
                        #[cfg(windows)]
                        toggle("Сворачивать в трей при закрытии", "Музыка продолжит играть. Выйти совсем — из меню значка в трее", Some(prefs.close_to_tray), set(|p| p.close_to_tray = !p.close_to_tray)),
                    ]),
                    group("Ссылки", vec![
                        toggle("Открывать ссылки Яндекс Музыки в ASIS", "Кнопка «Открыть в приложении» на music.yandex.ru и ссылки yandexmusic:// будут открывать ASIS. При отключении вернётся прежнее приложение.", Some(prefs.yandex_links), set(|p| p.yandex_links = !p.yandex_links)),
                    ]),
                    {
                        let choice = |render: settings::Render| {
                            let chosen = prefs.render == render;
                            shine(button(text(render.label())).padding([9, 18]).style(if chosen { ui::accent } else { ui::secondary }).on_press(Message::WindowPrefSet(settings::WindowPrefs { render, ..prefs })), 20.0)
                        };
                        let choices = settings::Render::ALL.into_iter().fold(row![].spacing(8), |line, render| line.push(choice(render)));
                        let about = match prefs.render {
                            settings::Render::Auto => if cfg!(windows) { "Видеокарта через DirectX 12. Если при запуске появляется оверлей NVIDIA, попробуйте Vulkan или режим процессора только для ASIS." } else { "Автоматический выбор графики через Vulkan." },
                            settings::Render::Vulkan => "Видеокарта через Vulkan: помогает, когда у DirectX 12 на этой видеокарте рябь или полосы",
                            settings::Render::Cpu => "Без видеокарты: работает везде, но прокрутка медленнее, а живой фон тем и клипы не показываются",
                        };
                        let active=render_started();
                        let mode=if active==settings::Render::Cpu {active.label().to_owned()}
                            else {std::env::var("WGPU_BACKEND").ok().filter(|s|["dx12","vulkan","gl","metal"].contains(&s.as_str()))
                                .unwrap_or_else(||active.label().to_owned())};
                        let mut block = column![self.explain("Отрисовка", about),
                            text(format!("Режим запуска ASIS · {mode}")).size(13).color(ui::c().muted),
                            choices.wrap().vertical_spacing(8)].spacing(12);
                        if prefs.render != render_started() {
                            block = block.push(row![
                                text("Применится после перезапуска").color(ui::c().text),
                                shine(button(text("Перезапустить")).padding([9, 18]).style(ui::accent).on_press(Message::RenderRestart), 20.0),
                            ].spacing(16).align_y(Alignment::Center));
                        }
                        self.mark("Отрисовка", block)
                    },
                    group("Вид", vec![
                        toggle("Трек в заголовке окна", "Показывать имя исполнителя и название песни в заголовке ASIS", Some(prefs.track_title), set(|p| p.track_title = !p.track_title)),
                        toggle("Трек на панели задач и в Alt+Tab", "Показывать имя и название на панели задач, даже если в заголовке окна осталось «ASIS»", Some(prefs.track_taskbar), set(|p| p.track_taskbar = !p.track_taskbar)),
                    ]),
                ]
                .spacing(28)
                .into()
            }
            SettingsTab::Discord => self.view_discord_settings(),
            SettingsTab::Keyboard => self.view_keyboard_settings(),
            SettingsTab::Player => {
                let steps = settings::VOLUME_STEPS.into_iter().fold(row![].spacing(8), |line, step| {
                    line.push(shine(button(text(format!("{step} %")).size(14)).padding([7, 16]).style(ui::chip(step == self.volume_step)).on_press(Message::VolumeStepSet(step)), 18.0))
                });
                // Свой шаг — числом, от 1 до 25 %.
                let steps = steps.push(number_field("свой, %", &self.volume_step_text, Message::VolumeStepText)).wrap().vertical_spacing(8);
                let sources = self.lyrics_sources;
                let set = |change: fn(&mut lyrics::Sources)| {
                    let mut next = sources;
                    change(&mut next);
                    Some(Message::LyricsSourcesSet(next))
                };
                let mut lyrics = column![
                    title("Текст песен"),
                    toggle("Синхронизация по голосу", "Для текста без меток ASIS загрузит модель языка до 58 МБ и сопоставит слова со звуком на этом компьютере.", Some(sources.voice), set(|s| s.voice = !s.voice)),
                    toggle("Автопоиск текста", "Выбранные сервисы получают название трека и имена исполнителей.", Some(sources.enabled), set(|s| s.enabled = !s.enabled)),
                ]
                .spacing(8);
                if sources.enabled {
                    lyrics = lyrics
                        .push(toggle("LRCLIB", "Открытая база синхронных текстов", Some(sources.lrclib), set(|s| s.lrclib = !s.lrclib)))
                        .push(toggle("NetEase Cloud Music", "Много синхронных текстов, в том числе русских", Some(sources.netease), set(|s| s.netease = !s.netease)))
                        .push(toggle("MogText", "Если других текстов нет, сайт получит имена исполнителей и название песни", Some(sources.mogtext), set(|s| s.mogtext = !s.mogtext)));
                    if sources.lrclib && sources.netease {
                        lyrics = lyrics.push(toggle("Сначала NetEase", "Иначе первым будет LRCLIB.", Some(sources.netease_first), set(|s| s.netease_first = !s.netease_first)));
                    }
                    if sources.lrclib || sources.netease {
                        lyrics = lyrics.push(toggle("Искать и там, где у Яндекса есть свой текст", "Проверять выбранные источники даже при наличии текста у Яндекса.", Some(sources.always), set(|s| s.always = !s.always)));
                    }
                }
                let sizes = settings::LYRICS_SIZES.into_iter().fold(row![].spacing(8), |line, size| {
                    let label = match size {
                        20 => "Мелкий",
                        26 => "Обычный",
                        32 => "Крупный",
                        _ => "Очень крупный",
                    };
                    line.push(shine(button(text(label).size(14)).padding([7, 16]).style(ui::chip(size == self.lyrics_size)).on_press(Message::LyricsSizeSet(size)), 18.0))
                });
                lyrics = lyrics.push(self.mark("Размер текста",container(column![text("Размер текста").color(ui::c().text), sizes.wrap().vertical_spacing(8)].spacing(10)).padding(8)));
                column![
                    row![link("Настроить шкалу трека", Message::Open(Section::Customize))],
                    lyrics,
                    {
                        let steps = settings::SPEED_STEPS.iter().enumerate().fold(row![].spacing(8), |line, (index, step)| {
                            line.push(shine(button(text(format!("{}×", speed_label(*step))).size(14)).padding([7, 16]).style(ui::chip(*step == self.speed_step)).on_press(Message::SpeedStepSet(index as u8)), 18.0))
                        });
                        let steps = steps.push(number_field("свой", &self.speed_step_text, Message::SpeedStepText));
                        let reverbs = [0u8, 15, 30, 50, 75].into_iter().fold(row![].spacing(8), |line, reverb| {
                            let label = if reverb == 0 { "Выключен".to_string() } else { format!("{reverb} %") };
                            line.push(shine(button(text(label).size(14)).padding([7, 16]).style(ui::chip(reverb == self.reverb)).on_press(Message::ReverbSet(reverb)), 18.0))
                        });
                        let reverbs = reverbs.push(number_field("свой, %", &self.reverb_text, Message::ReverbText));
                        let mut effects = column![
                            title("Скорость и эффекты"),
                            toggle("Кнопка скорости для музыки", "У громкости, от 0,5× до 2×: клик — быстрее, колесо над кнопкой — по шагу, правый клик — обычная скорость. У книг и подкастов кнопка есть всегда", Some(self.speed_control), Some(Message::SpeedControlToggle)),
                        ]
                        .spacing(8);
                        if self.speed_control {
                            effects = effects
                                .push(self.mark("Скорость",container(column![column![text("Скорость").color(ui::c().text), text("От 0,5 до 2, например 1,15").size(13).color(ui::c().muted)].spacing(2), number_field("1", &self.speed_text, Message::SpeedText)].spacing(10)).padding(8)))
                                .push(self.mark("Шаг скорости",container(column![column![text("Шаг скорости").color(ui::c().text), text("Свой — от 0,01 до 0,5").size(13).color(ui::c().muted)].spacing(2), steps.wrap().vertical_spacing(8)].spacing(10)).padding(8)))
                                .push(toggle("Тон вместе со скоростью", "Быстрее — выше, как в найткоре; медленнее — ниже, как в слоуде. Иначе голос звучит своим тоном на любой скорости", Some(self.pitch), Some(Message::PitchToggle)));
                        }
                        effects = effects.push(self.mark("Реверб",container(column![self.explain("Реверб", "Добавляет эхо зала. Можно задать значение от 0 до 100 %."), reverbs.wrap().vertical_spacing(8)].spacing(10)).padding(8)));
                        effects = effects.push(toggle("8D звук", "Пространственное вращение звука вокруг головы", Some(self.eight_d.enabled), Some(Message::EightDToggle)));
                        if self.eight_d.enabled {
                            let modes = spatial::EightDMode::ALL.into_iter().fold(row![].spacing(8), |line, mode| {
                                line.push(shine(button(text(mode.label()).size(14)).padding([7, 16]).style(ui::chip(mode == self.eight_d.mode)).on_press(Message::EightDModeSet(mode)), 18.0))
                            });
                            let slider_row = |label: &'static str, value_text: String, bar: iced::widget::Slider<'static, f32, Message>| {
                                row![
                                    text(label).size(14).color(ui::c().text).width(92),
                                    container(bar).width(Length::Fill),
                                    text(value_text).size(13).color(ui::c().muted).width(58).align_x(iced::alignment::Horizontal::Right),
                                ]
                                .spacing(12)
                                .align_y(iced::Alignment::Center)
                            };
                            let period_label = if self.eight_d.mode == spatial::EightDMode::Fixed { "Период" } else { "База" };
                            let period_text = format!("{:.1} с", self.eight_d.period).replace('.', ",");
                            let smooth_pct = (self.eight_d.smoothness * 100.0).round();
                            let depth_pct = (self.eight_d.depth * 100.0).round();
                            let sens_pct = (self.eight_d.sensitivity * 100.0).round();
                            let mut eight_d_box = column![
                                self.explain("Режим 8D", self.eight_d.mode.description()),
                                modes.wrap().vertical_spacing(8),
                                slider_row(period_label, period_text, slider(spatial::PERIOD_MIN..=spatial::PERIOD_MAX, self.eight_d.period, Message::EightDPeriod).step(0.5_f32).on_release(Message::EightDSave).style(ui::eq_slider(true, 1.0))),
                                slider_row("Плавность", format!("{smooth_pct:.0}%"), slider(0.0..=100.0, smooth_pct, Message::EightDSmoothness).step(1.0_f32).on_release(Message::EightDSave).style(ui::eq_slider(true, 1.0))),
                                slider_row("Ширина", format!("{depth_pct:.0}%"), slider(0.0..=100.0, depth_pct, Message::EightDDepth).step(1.0_f32).on_release(Message::EightDSave).style(ui::eq_slider(true, 1.0))),
                            ]
                            .spacing(10);
                            if self.eight_d.mode != spatial::EightDMode::Fixed {
                                eight_d_box = eight_d_box.push(slider_row("Отклик", format!("{sens_pct:.0}%"), slider(10.0..=100.0, sens_pct, Message::EightDSensitivity).step(1.0_f32).on_release(Message::EightDSave).style(ui::eq_slider(true, 1.0))));
                            }
                            effects = effects.push(self.mark("Режим 8D", container(eight_d_box).padding(8)));
                        }
                        effects
                    },
                    column![
                        title("Управление"),
                        toggle("Громкость колесом мыши", "Над панелью плеера", Some(self.volume_wheel), Some(Message::VolumeWheelToggle)),
                        self.mark("Шаг громкости",container(column![column![text("Шаг громкости").color(ui::c().text), text("Для колеса мыши и стрелок ↑ и ↓").size(13).color(ui::c().muted)].spacing(2), steps].spacing(10)).padding(8)),
                    ]
                    .spacing(8),
                    group("Дополнительные источники", vec![
                        text("Музыка и обложки могут загружаться со сторонних серверов.").size(13).color(ui::c().muted).into(),
                        toggle("Играть без цензуры", "Приоритет полной записи над версией Яндекса. Замок появляется после запуска замены. В режиме «Только FLAC» для записи другого формата потребуется ваш выбор.", Some(self.uncensor), Some(Message::UncensorToggle)),
                        toggle("Каталог Tune", "Дополнительные треки, альбомы и плейлисты помечены значком T. Изменения появятся при следующем открытии страницы.", Some(self.catalog), Some(Message::CatalogToggle)),
                    ]),
                    group("Треки", vec![toggle("Помнить последний трек", "Сохраняет очередь. Если на другом устройстве играла более свежая запись, при запуске она откроется на паузе.", Some(self.keep_track), Some(Message::KeepTrackToggle))]),
                ]
                .spacing(28)
                .into()
            }
            SettingsTab::Sound => {
                let quality = Quality::ALL.into_iter().fold(row![].spacing(8), |line, quality| line.push(choice(quality.label(), quality == self.playback_quality(), Message::QualitySet(quality))));
                let mut sound = column![title("Качество звука"), quality.wrap().vertical_spacing(8),
                    text(self.playback_quality().about()).size(13).color(ui::c().muted)].spacing(12);
                if let Some(playing) = &self.sound {
                    sound = sound.push(text(format!("Сейчас играет: {}", self.traffic.label(&playing.label))).size(13).color(ui::c().muted));
                    if playing.below(self.playback_quality().code()) {
                        sound = sound.push(text("Качество текущей записи ниже выбранного.").size(13).color(ui::c().muted));
                    }
                }
                if let Some(monitor) = self.audio_monitor() { sound = sound.push(monitor); }
                column![
                    self.mark("Качество звука",sound),
                    group("Громкость", vec![
                        self.mark("Громкость",container(row![
                            text(if self.muted { "Звук выключен".to_string() } else { format!("Уровень ASIS · {}", volume_scale::label(volume_scale::position(self.volume))) }).color(ui::c().text),
                            self.view_volume(22.0, Some(132.0)),
                            button(text("100 %").size(14)).style(ui::secondary).padding([7, 14])
                                .on_press_maybe((!self.muted && self.volume < 1.0).then_some(Message::Volume(1.0))),
                        ].spacing(14).align_y(Alignment::Center).wrap().vertical_spacing(8)).padding(8)),
                        toggle("Выравнивать громкость",
                            if self.studio.pure { "Pure Audio сохраняет исходный уровень. Выключите Pure Audio, чтобы изменить настройку." }
                            else { "Снижает громкость громких записей по данным Яндекса. Для исходного уровня оставьте выключенным." },
                            Some(self.normalize && !self.studio.pure), (!self.studio.pure).then_some(Message::NormalizeToggle)),
                        toggle("Повышенная громкость · экспериментально",
                            "Сначала уменьшите громкость. Усиливает тихие звуки до +6 дБ и ограничивает пики. Возможны искажения. Сбрасывается при смене выхода и закрытии ASIS.",
                            Some(self.player.as_ref().is_some_and(|p| p.boosted())),
                            (!self.studio.pure && self.player.as_ref().is_some_and(|p| !p.reconnecting() && !p.reference_playing())).then_some(Message::BoostToggle)),
                    ]),
                    self.mark("Pure Audio",self.studio_sound()),
                    self.mark("Эквалайзер",self.view_equalizer()),
                    {
                        let mut controls = vec![toggle("Умный DJ",
                            if self.studio.pure { "Для переходов выключите Pure Audio." }
                            else { "Сведение по ритму и громкости, в том числе внутри альбомов. Отключите DJ для ручного выбора длительности." },
                            Some(self.dj && !self.studio.pure), (!self.studio.pure).then_some(Message::DjToggle))];
                        controls.push(toggle("Плавно при переходе вперёд",
                            "DJ сводит треки по кнопке «Далее». Назад всегда сразу. Автоматический переход в конце песни настраивается отдельно.",
                            Some(self.forward_blend && self.dj && !self.studio.pure),
                            (self.dj && !self.studio.pure).then_some(Message::ForwardBlendToggle)));
                        if !self.dj && !self.studio.pure {
                            controls.push(toggle("Автосведение", "Начало следующего трека плавно накладывается на конец текущего. Выключите для воспроизведения треков целиком.",
                                Some(self.crossfade), Some(Message::CrossfadeToggle)));
                            if self.crossfade {
                                let label = if self.fade_seconds == 0 { "Авто".to_owned() } else { format!("{} с",self.fade_seconds) };
                                controls.push(row![
                                    choice("Авто", self.fade_seconds == 0, Message::FadeSeconds(0)),
                                    slider(1..=30, self.fade_seconds.max(1), Message::FadeSeconds)
                                        .on_release(Message::PersistFade).style(ui::eq_slider(true, 1.0)),
                                    text(label).width(62).color(ui::c().text),
                                ].spacing(14).align_y(Alignment::Center).into());
                            }
                        }
                        group("Воспроизведение", controls)
                    },
                ]
                .spacing(28)
                .into()
            }
            SettingsTab::Recommendations => {
                let mut wave = column![title("Моя волна"), self.wave_preferences(),
                    toggle("Умная волна", "Подбирает музыку по вашим реакциям, времени суток и звучанию. История обучения хранится на этом компьютере.", Some(smart_wave::enabled()), self.uid.is_some().then_some(Message::SmartWave(false)))].spacing(8);
                if smart_wave::enabled() {
                    use smart_wave::Route;
                    let bt=smart_wave::view(self.current_track());
                    wave=wave.push(toggle("Учитывать Bluetooth-устройство",
                        "В машине и в наушниках волна учится отдельно. При отключении вернётся общий подбор.",
                        Some(bt.bluetooth),Some(Message::Bluetooth(Route::Toggle))));
                    if bt.bluetooth {
                        if bt.key.is_empty(){
                            wave=wave.push(text("Выберите Bluetooth-устройство для вывода звука в системе").size(14).color(ui::c().muted));
                        }else{
                            let key=bt.key.clone();
                            let name=text_input("Название профиля",&bt.alias)
                                .on_input(move |name|Message::Bluetooth(Route::Rename(key.clone(),name)))
                                .size(15).padding([9,13]).style(ui::input);
                            wave=wave.push(text(bt.name).size(16).color(ui::c().accent))
                                .push(name)
                                .push(toggle("Для компании","Спокойные треки получат преимущество при следующем подборе. Громкость не меняется.",
                                    Some(bt.company),Some(Message::Bluetooth(Route::Company(bt.key.clone())))))
                                .push(link("Сбросить профиль этого выхода",Message::Bluetooth(Route::Reset(bt.key))));
                        }
                    }
                    wave = wave.push(self.mark("Сбросить обучение волны",link("Сбросить обучение волны",Message::SmartWave(true))));
                }
                wave.extend(vec![
                    toggle("Свои треки в «Моей волне»", "Добавляет в волну загруженные вами треки из «Мне нравится».", Some(self.own_in_wave), Some(Message::OwnInWaveToggle)),
                    toggle("Удалённые треки в «Моей волне»", "ASIS подбирает записи по лайкам, пропускам и похожим артистам. Одна песня на каждые 10-15 треков, без повторов неделю.", Some(self.restored_in_wave), Some(Message::RestoredInWaveToggle)),
                    toggle("Меньше ИИ", "Настройка аккаунта Яндекса. Сокращает долю музыки, созданной с помощью ИИ.", self.ai_less, self.ai_less.map(|enabled| Message::AiLessSet(!enabled))),
                    toggle("Подборки", "Музыка по настроению, жанрам и артистам на экране Моей волны", Some(self.wheel_on), Some(Message::WheelToggle)),
                    toggle("ИИ-подсказки о треках", "Показывать факты о треках под обложкой в «Моей волне»", Some(self.words_on), Some(Message::WordsToggle)),
                ]).into()
            }
            SettingsTab::Downloads => self.mark("Скачанное",self.view_stored()),
            SettingsTab::Hotkeys => view_hotkeys(self),
            SettingsTab::Account => column![
                self.studio_access(),
                column![title("Аккаунт"), row![
                    self.mark("Управление аккаунтом",link("Управление аккаунтом", Message::DialogOpen(Dialog::Account))),
                    self.mark(legal::TITLE,link(legal::TITLE,Message::Legal(Some(0)))),
                    self.mark("Выйти",link("Выйти", Message::DialogOpen(Dialog::Logout)))
                ].spacing(8).wrap().vertical_spacing(8)].spacing(12),
                self.mark("Обновления",self.view_updates()),
            ]
            .extend({
                #[cfg(target_os="linux")]
                { let state = &self.session_health;
                    Some(if state.temporary {
                        link(if state.saving { "Сохранение…" } else { "Сохранить вход" }, Message::KeepLogin(state.generation))
                    } else {
                        text("Вход сохранён в защищённом хранилище Linux").size(14).color(ui::c().muted).into()
                    })
                }
                #[cfg(windows)]
                { None::<Element<'_,Message>> }
            })
            .spacing(28)
            .into(),
        }};
        let tabs = SettingsTab::ALL.into_iter().fold(row![].spacing(8), |tabs, tab| {
            tabs.push(shine(button(text(tab.label()).wrapping(Wrapping::None)).padding([7, 16]).style(ui::chip(tab == self.settings_tab)).on_press(Message::SettingsTabSet(tab)), 18.0))
        });
        let head = column![header, tabs.wrap().vertical_spacing(8)].spacing(14);
        // The last action must be reachable above the floating return button.
        let body = container(content).max_width(700).padding(Padding::ZERO.right(20).bottom(52));
        let scroll = ui::scroll(body).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill);
        // Keep the scrollable at a stable tree depth. Changing wrappers
        // after a transition would discard the jump offset and input focus.
        let veil = if self.skin.has_backdrop() { iced::Color::TRANSPARENT }
            else { ui::c().content.scale_alpha(self.area_veil.powi(3)) };
        let scroll = reveal(scroll).veil(veil).shift(0., 12. * self.area_veil.powi(2)).clip();
        column![head, scroll].spacing(24).height(Length::Fill).into()
    }

    /// Настройки → Аккаунт: проверка, установка и автопроверка обновлений.
    fn view_updates(&self) -> Element<'_, Message> {
        let title = text("Обновления").size(20).font(ui::font_medium()).color(ui::c().text);
        let busy = matches!(self.upd_status, UpdStatus::Checking | UpdStatus::Loading(..) | UpdStatus::Installing);
        let link = |label: String, press: Option<Message>, main: bool| shine(button(text(label)).padding([9, 18]).style(if main { ui::accent } else { ui::secondary }).on_press_maybe(press), 20.0);
        let mut actions = row![].spacing(8);
        match &self.upd_found {
            Some(release) => {
                actions = actions.push(link(format!("Обновить до {}", release.version), (!busy).then_some(Message::UpdateInstall), true));
                actions = actions.push(link("Пропустить эту версию".to_string(), (!busy).then_some(Message::UpdateSkip), false));
            }
            None => actions = actions.push(link("Проверить обновления".to_string(), (!busy).then_some(Message::UpdateCheck(true)), false)),
        }
        let mut version=format!("ASIS, версия {}",update::VERSION);
        #[cfg(target_os="linux")]
        version.push_str(&format!(" · Linux · {}",update::linux_suffix()));
        #[cfg(windows)]
        let exe=std::env::current_exe();
        #[cfg(windows)]
        if let Ok(path)=&exe {version.push_str(&format!(" · {}",path.display()));}
        let mut block = column![title,
            button(text(version).size(13).color(ui::c().muted)).style(ui::row).padding([8,2])
                .on_press(Message::Studio(studio::Action::Tap)),
            link("Что нового".into(),Some(Message::NewsOpen),false)
        ].spacing(12);
        #[cfg(windows)]
        if let Ok(path)=exe {
            block=block
                .push(row![link("Папка программы".into(),Some(Message::RevealFile(path)),false),
                    link("Создать ASIS.exe для закрепления".into(),Some(Message::PinCopy),false)].spacing(8).wrap())
                .push(text("Закрепите ASIS.exe один раз. После обновления запускайте его с панели задач.").size(13).color(ui::c().muted));
        }
        #[cfg(windows)]
        if self.upd_found.is_some() && !update::installed() {
            block = block.push(text("Новая версия сохранится рядом с текущим EXE. ASIS проверит SHA-256 перед запуском.").size(13).color(ui::c().muted));
        }
        if let Some(line) = self.update_line() {
            let color = if matches!(self.upd_status, UpdStatus::Failed(_)) { ui::c().danger } else { ui::c().muted };
            block = block.push(text(line).color(color));
        }
        let auto = self.preference("Проверять автоматически", "Запрос к GitHub при запуске и каждые 6 часов. Установка только по кнопке.", Some(self.upd.auto), Some(Message::UpdateAutoToggle));
        block.push(actions.wrap().vertical_spacing(8)).push(auto).into()
    }

    fn track_style_picker(&self) -> Element<'static, Message> {
        let choices = settings::TrackStyle::ALL.into_iter().fold(row![].spacing(8), |line, style| {
            let selected = style == self.track_style;
            let button = button(text(style.label()).size(14).font(ui::font_medium()))
                .padding([8, 14]).style(if selected { ui::accent } else { ui::secondary })
                .on_press(Message::TrackStyleSet(style));
            line.push(shine(button, 18.0))
        });
        let preview = seek::Preview { style: self.track_style, animate: !self.lite, spectrum: self.seek_spectrum.clone() };
        column![
            text("Шкала трека").size(20).font(ui::font_medium()).color(ui::c().text),
            canvas(preview).width(Length::Fill).height(32.0),
            choices.wrap().vertical_spacing(8),
        ].spacing(10).width(Length::Fill).into()
    }

    /// Темы карточками с превью, настройки выбранной темы и Liquid Glass.
    fn view_customize(&self) -> Element<'_, Message> {
        let title = |label| text(label).size(20).font(ui::font_medium()).color(ui::c().text);
        let toggle = |label, about, on, press| self.preference(label, about, Some(on), press);
        // Ползунок: название, значение и полоса, как громкость в плеере.
        let knob = |label: &'static str, shown: String, value: f32, set: fn(f32) -> Message| -> Element<'_, Message> {
            let line = row![
                column![text(label).color(ui::c().text), text(shown).size(13).color(ui::c().muted)].spacing(2).width(Length::Fill),
                canvas(seek::Seek { value, total: 1.0, on_change: set, on_done: Some(Message::CustomSave) }).width(240).height(SEEK_HEIGHT),
            ]
            .spacing(16)
            .align_y(Alignment::Center);
            self.mark(label,container(line).padding(8))
        };
        let cards = Skin::ALL.into_iter().fold(row![].spacing(16), |cards, skin| cards.push(self.mark(skin.label(), self.skin_card(skin))));
        let mut settings = column![toggle("Подстраивать цвета под обложку",
            "Цвета приложения будут плавно меняться вместе с музыкой",
            self.cover_theme,Some(Message::CoverThemeToggle))].spacing(28);
        if self.skin == Skin::Standard {
            let choice = |label, chosen, press| shine(button(text(label)).padding([9, 18]).style(if chosen { ui::accent } else { ui::secondary }).on_press(press), 20.0);
            let looks = Look::ALL.into_iter().fold(row![].spacing(8), |line, look| line.push(choice(look.label(), look == self.look, Message::LookSet(look))));
            settings = settings.push(self.mark("Цвета",column![title("Цвета"), looks.wrap().vertical_spacing(8)].spacing(12)));
        }
        if self.skin.has_backdrop() {
            let spec = skin::spec(self.skin);
            let prefs = self.themes.get(self.skin);
            let percent = |value: f32| format!("{:.0}%", value * 100.0);
            let points = |value: f32, max: f32| if value * max < 0.5 { "Нет".to_string() } else { format!("{:.0} точек", value * max) };
            let mut section = column![title(self.skin.label())].spacing(8);
            if spec.has_live_video {
                section = section.push(toggle("Живой фон", "Аквариум с обложки sqwore плывёт на фоне. Выключите, если не хватает мощности: останется один кадр", prefs.live, Some(Message::ThemeToggle(ThemeSwitch::Live))));
            }
            if !matches!(spec.particles, video::Particles::None) {
                section = section.push(toggle(spec.particles_label, spec.particles_about, prefs.particles, Some(Message::ThemeToggle(ThemeSwitch::Particles))));
            }
            if spec.eyes_reactive {
                section = section.push(toggle("Глаза под музыку", "Глаза Сакуи и луна вспыхивают и дышат в такт музыке", prefs.reactive, Some(Message::ThemeToggle(ThemeSwitch::Reactive))));
            }
            section = section
                .push(knob("Затемнение фона", percent(prefs.dim), prefs.dim, |v| Message::ThemeSet(ThemeKnob::Dim, v)))
                .push(knob("Размытие фона", points(prefs.backdrop_blur, BACKDROP_BLUR_MAX), prefs.backdrop_blur, |v| Message::ThemeSet(ThemeKnob::BackdropBlur, v)))
                .push(knob("Размытие панелей", points(prefs.panel_blur, PANEL_BLUR_MAX), prefs.panel_blur, |v| Message::ThemeSet(ThemeKnob::PanelBlur, v)))
                .push(knob("Плотность панелей", percent(prefs.panel_density), prefs.panel_density, |v| Message::ThemeSet(ThemeKnob::PanelDensity, v)));
            settings = settings.push(section);

            let mut glass = column![
                toggle("Liquid Glass", "Панели как стекло Apple: края преломляют фон, цвета на кромке расслаиваются, сверху блик", self.glass.on, Some(Message::GlassToggle)),
            ]
            .spacing(8);
            if self.glass.on {
                glass = glass.push(knob("Сила преломления", format!("{:.0}%", self.glass.strength * 100.0), self.glass.strength, |v| Message::ThemeSet(ThemeKnob::GlassStrength, v)));
            }
            settings = settings.push(glass);
        }
        let body = column![
            self.mark("Шкала трека",container(self.track_style_picker()).max_width(760)),
            self.mark("Темы",column![title("Темы"), cards.wrap().vertical_spacing(16)].spacing(12).width(Length::Fill)),
            container(settings).max_width(760),
        ]
        .spacing(28)
        .width(Length::Fill);
        let head = text("Оформление").size(36).font(ui::font_headline()).color(ui::c().text);
        let scroll = ui::scroll(container(body).width(Length::Fill).padding(Padding::ZERO.right(20))).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill);
        column![head, scroll].spacing(24).height(Length::Fill).into()
    }

    /// Карточка темы: уменьшенное окно Tune в её цветах, название и описание.
    fn skin_card(&self, skin: Skin) -> Element<'_, Message> {
        let colors = ui::palette(skin);
        let spec = skin::spec(skin);
        let (width, height) = (300.0, 188.0);
        let back: Element<'_, Message> = match skin::preview(skin) {
            None => container(Space::new()).width(Length::Fill).height(Length::Fill).style(move |_| container::Style::default().background(colors.base).border(iced::border::rounded(10))).into(),
            Some(poster) => {
                let dim = iced::Color { a: 0.35, ..spec.dim_color };
                stack![
                    image(poster).content_fit(iced::ContentFit::Cover).width(Length::Fill).height(Length::Fill).border_radius(10),
                    container(Space::new()).width(Length::Fill).height(Length::Fill).style(move |_| container::Style::default().background(dim).border(iced::border::rounded(10))),
                ]
                .into()
            }
        };
        let panel_fill = if skin.has_backdrop() {
            iced::Color { a: spec.panel_preview_alpha, ..spec.panel_color }
        } else {
            colors.content
        };
        let line = move |w: f32, tint: iced::Color| container(Space::new()).width(w).height(5).style(move |_| container::Style::default().background(tint).border(iced::border::rounded(3)));
        let rows = (0..4).fold(column![].spacing(9), |rows, i| rows.push(row![container(Space::new()).width(16).height(16).style(move |_| container::Style::default().background(colors.tile).border(iced::border::rounded(3))), column![line(90.0 - i as f32 * 12.0, colors.text.scale_alpha(0.8)), line(56.0, colors.muted)].spacing(4)].spacing(8).align_y(Alignment::Center)));
        let edge = ui::rim(skin);
        let panel = move |content: Element<'static, Message>| container(content).padding(10).style(move |_| container::Style::default().background(panel_fill).border(iced::Border { color: edge, width: 1.0, radius: 7.0.into() }));
        let side = column![line(34.0, colors.accent), line(42.0, colors.text.scale_alpha(0.7)), line(36.0, colors.text.scale_alpha(0.7)), line(40.0, colors.text.scale_alpha(0.7))].spacing(10).padding([12, 10]).width(62);
        let play = container(Space::new()).width(14).height(14).style(move |_| container::Style::default().background(colors.accent).border(iced::border::rounded(7)));
        let bar = panel(row![line(60.0, colors.text.scale_alpha(0.8)), Space::new().width(Length::Fill), play, Space::new().width(Length::Fill)].align_y(Alignment::Center).into()).width(Length::Fill).height(30).padding([0, 10]).center_y(30);
        let mock = column![row![side, panel(rows.into()).width(Length::Fill).height(Length::Fill)].height(Length::Fill), bar].spacing(6).padding(Padding::ZERO.right(8).bottom(8).top(8));
        let preview = container(stack![back, mock]).width(width).height(height);
        let chosen = self.skin == skin;
        let mut name = row![text(skin.label()).font(ui::font_medium()).color(ui::c().text)].spacing(8).align_y(Alignment::Center);
        if chosen {
            name = name.push(container(text("Выбрана").size(12).color(ui::c().on_accent)).padding([1, 8]).style(|_| container::Style::default().background(ui::c().accent).border(iced::border::rounded(8))));
        }
        let card = column![
            container(preview).padding(3).style(move |_| container::Style::default().border(iced::Border { color: if chosen { ui::c().accent } else { iced::Color::TRANSPARENT }, width: 2.0, radius: 13.0.into() })),
            name,
            text(spec.about).size(13).color(ui::c().muted).width(width),
        ]
        .spacing(8);
        glow(button(card).padding(6).style(ui::card).on_press(Message::SkinSet(skin)), 14.0)
    }

    /// Вкладка «Discord»: те же пункты, что у Tune Client.
    fn view_discord_settings(&self) -> Element<'_, Message> {
        let prefs = &self.discord_prefs;
        let title = |label| text(label).size(20).font(ui::font_medium()).color(ui::c().text);
        let with = |change: &dyn Fn(&mut discord::Prefs)| {
            let mut next = prefs.clone();
            change(&mut next);
            Message::DiscordSet(next)
        };
        let toggle = |label, about, on, press| self.preference(label, about, Some(on), Some(press));
        let choice = |label: &'static str, chosen: bool, press: Message| shine(button(text(label).size(14)).padding([7, 16]).style(ui::chip(chosen)).on_press(press), 18.0);
        // Строка с подписью сверху и полем или выбором под ней.
        let labeled = |label: &'static str, about: &'static str, control: Element<'static, Message>| -> Element<'static, Message> {
            let mut head = column![text(label).color(ui::c().text)].spacing(2);
            if !about.is_empty() {
                head = head.push(text(about).size(13).color(ui::c().muted));
            }
            self.mark(label,container(column![head, control].spacing(10)).padding(8))
        };
        let field = |value: &str, hint: &str, apply: fn(&mut discord::Prefs, String)| -> Element<'static, Message> {
            let base = prefs.clone();
            text_input(hint, value)
                .on_input(move |value| {
                    let mut next = base.clone();
                    apply(&mut next, value);
                    Message::DiscordSet(next)
                })
                .padding([9, 14])
                .size(14)
                .style(ui::input)
                .into()
        };
        let targets = |current: discord::Target, apply: fn(&mut discord::Prefs, discord::Target)| -> Element<'static, Message> {
            discord::Target::ALL
                .into_iter()
                .fold(row![].spacing(8), |line, target| {
                    let mut next = prefs.clone();
                    apply(&mut next, target);
                    line.push(choice(target.label(), target == current, Message::DiscordSet(next)))
                })
                .wrap()
                .vertical_spacing(8)
                .into()
        };
        let displays = discord::Display::ALL.into_iter().fold(row![].spacing(8), |line, display| line.push(choice(display.label(), display == prefs.display, with(&|p| p.display = display)))).wrap().vertical_spacing(8);
        let status = column![
            title("Статус"),
            toggle("Показывать трек в статусе Discord", "Discord получит данные трека для вашего публичного статуса.", prefs.enabled, with(&|p| p.enabled = !p.enabled)),
        ]
        .spacing(8);
        if !prefs.enabled {
            return status.into();
        }
        let status = status
            .push(labeled("Название активности", "Discord покажет «Слушает …»", field(&prefs.name, "Tune Music", |p, v| p.name = v)))
            .push(labeled("Подпись в списке участников", "Что видно рядом с ником, без открытия профиля", displays.into()))
            .push(toggle("Полоса времени", "Сколько прошло и сколько осталось", prefs.show_progress, with(&|p| p.show_progress = !p.show_progress)))
            .push(toggle("Оставлять статус на паузе", "Иначе статус пропадает, пока музыка на паузе", prefs.show_paused, with(&|p| p.show_paused = !p.show_paused)));
        let page = column![status]
            .spacing(28)
            .push(column![
                title("Картинки"),
                toggle("Обложка трека", "Иначе вместо обложки — значок", prefs.show_cover, with(&|p| p.show_cover = !p.show_cover)),
                toggle("Значок на обложке", "Маленький значок в углу обложки, при наведении — «Играет» или «Пауза»", prefs.small_icon, with(&|p| p.small_icon = !p.small_icon)),
                labeled("Картинка значка", "Ссылка на картинку в интернете (https://…). Пусто — значок Tune", field(&prefs.icon_url, "https://…", |p, v| p.icon_url = v)),
            ].spacing(8))
            .push(column![
                title("Ссылки при клике"),
                labeled("Название трека", "", targets(prefs.title_link, |p, t| p.title_link = t)),
                labeled("Исполнитель", "", targets(prefs.artist_link, |p, t| p.artist_link = t)),
                labeled("Обложка и альбом", "Discord открывает одну ссылку и по обложке, и по строке с альбомом", targets(prefs.cover_link, |p, t| p.cover_link = t)),
            ].extend(prefs.small_icon.then(|| labeled("Ссылка значка", "", targets(prefs.icon_link, |p, t| p.icon_link = t)))).spacing(8))
            .push(column![
                title("Кнопка"),
                toggle("Кнопка «Tune Music»", "Под статусом, ведёт на сайт Tune. Её видят другие в Discord для компьютера, в своём профиле Discord её не показывает", prefs.site_button, with(&|p| p.site_button = !p.site_button)),
            ].spacing(8))
            .push(column![
                title("Дополнительно"),
                labeled("Своё приложение Discord (ID)", "Необязательно: название и так задаётся выше. Пусто — встроенное", field(&prefs.app_id, "1300258490815741952", |p, v| p.app_id = v)),
            ].spacing(8));
        page.into()
    }

    fn view_keyboard_settings(&self) -> Element<'_, Message> {
        let prefs = &self.keyboard_prefs;
        let title = |label| text(label).size(20).font(ui::font_medium()).color(ui::c().text);
        let with = |change: &dyn Fn(&mut keylight::Prefs)| {
            let mut next = prefs.clone();
            change(&mut next);
            Message::KeyboardSet(next)
        };
        let toggle = |label, about, on, press| self.preference(label, about, Some(on), Some(press));
        let choice = |label: &'static str, chosen: bool, press: Message| {
            shine(button(text(label).size(14)).padding([7, 16]).style(ui::chip(chosen)).on_press(press), 18.0)
        };

        let status_line = match self.keyboard.as_ref().map(keylight::Handle::status) {
            Some(keylight::Status::Connected { backend, device, leds }) => {
                format!("Подключено через {backend}: {device} ({leds} светодиодов)")
            }
            Some(keylight::Status::PreviewOnly) => {
                "Активен режим предпросмотра в окне ASIS без вывода на клавиатуру".to_string()
            }
            Some(keylight::Status::Searching { target, detected }) => {
                if detected.is_empty() {
                    format!("Поиск клавиатуры ({target})…")
                } else {
                    let list = detected.join(", ");
                    format!("Поиск ({target})… Найдена клавиатура: {list}. Для управления включите Windows Dynamic Lighting, фирменный софт (Logitech G HUB / Razer / SteelSeries) или SDK-сервер в OpenRGB")
                }
            }
            Some(keylight::Status::Off) | None => {
                "Для вывода на устройство включите подсветку.".to_string()
            }
        };

        let status_block: Element<'_, Message> = if prefs.enabled && prefs.backend != keylight::BackendKind::PreviewOnly {
            row![
                text(status_line).size(13).color(ui::c().muted).width(Length::Fill),
                choice("Найти заново", false, Message::KeyboardReconnect),
            ]
            .spacing(12)
            .align_y(Alignment::Center)
            .into()
        } else {
            text(status_line).size(13).color(ui::c().muted).into()
        };

        let (preview_colors, active_line) = match &self.keyboard {
            Some(handle) => (handle.preview_colors(), handle.active_line()),
            None => (Vec::new(), None),
        };

        let mut page = column![
            column![
                title("Подсветка клавиатуры"),
                toggle("Включить подсветку под музыку", "Передаёт спектр звука или буквы текста трека на клавиши", prefs.enabled, with(&|p| p.enabled = !p.enabled)),
                container(status_block).padding([0, 8]),
            ]
            .spacing(8),
            column![
                self.mark("Предпросмотр",title("Предпросмотр")),
                keylight::preview::view(preview_colors, active_line, prefs.enabled || self.is_playing()),
            ]
            .spacing(10),
        ]
        .spacing(24);

        let modes = keylight::Mode::ALL
            .into_iter()
            .fold(row![].spacing(8), |line, mode| {
                line.push(choice(mode.label(), mode == prefs.mode, with(&|p| p.mode = mode)))
            })
            .wrap()
            .vertical_spacing(8);

        let palettes = keylight::Palette::ALL
            .into_iter()
            .fold(row![].spacing(8), |line, palette| {
                line.push(choice(palette.label(), palette == prefs.palette, with(&|p| p.palette = palette)))
            })
            .wrap()
            .vertical_spacing(8);

        let backdrops = keylight::Backdrop::ALL
            .into_iter()
            .fold(row![].spacing(8), |line, backdrop| {
                line.push(choice(backdrop.label(), backdrop == prefs.backdrop, with(&|p| p.backdrop = backdrop)))
            })
            .wrap()
            .vertical_spacing(8);

        let slider_row = |label: &'static str, value_text: String, bar: iced::widget::Slider<'static, f32, Message>| {
            row![
                text(label).size(14).color(ui::c().text).width(120),
                container(bar).width(Length::Fill),
                text(value_text).size(13).color(ui::c().muted).width(54).align_x(iced::alignment::Horizontal::Right),
            ]
            .spacing(12)
            .align_y(Alignment::Center)
        };

        let bright_pct = (prefs.brightness * 100.0).round();
        let sens_pct = (prefs.sensitivity * 100.0).round();
        let smooth_pct = (prefs.smoothness * 100.0).round();
        let bg_pct = (prefs.background_glow * 100.0).round();

        let p_bright = prefs.clone();
        let p_sens = prefs.clone();
        let p_smooth = prefs.clone();
        let p_bg = prefs.clone();

        page = page
            .push(
                column![
                    self.mark("Режим",self.explain("Режим",prefs.mode.description())),
                    modes,
                ]
                .spacing(10),
            )
            .push(column![self.mark("Палитра",title("Палитра")), palettes].spacing(10))
            .push(column![self.mark("Фон неактивных клавиш",title("Фон неактивных клавиш")), backdrops].spacing(10))
            .push(
                column![
                    self.mark("Настройка эффекта",title("Настройка эффекта")),
                    slider_row(
                        "Яркость",
                        format!("{bright_pct:.0}%"),
                        slider(10.0..=100.0, bright_pct, move |v| {
                            let mut next = p_bright.clone();
                            next.brightness = (v / 100.0).clamp(0.1, 1.0);
                            Message::KeyboardSet(next)
                        })
                        .step(1.0_f32)
                        .style(ui::eq_slider(true, 1.0)),
                    ),
                    slider_row(
                        "Отклик",
                        format!("{sens_pct:.0}%"),
                        slider(20.0..=220.0, sens_pct, move |v| {
                            let mut next = p_sens.clone();
                            next.sensitivity = (v / 100.0).clamp(0.2, 2.2);
                            Message::KeyboardSet(next)
                        })
                        .step(5.0_f32)
                        .style(ui::eq_slider(true, 1.0)),
                    ),
                    slider_row(
                        "Плавность",
                        format!("{smooth_pct:.0}%"),
                        slider(0.0..=100.0, smooth_pct, move |v| {
                            let mut next = p_smooth.clone();
                            next.smoothness = (v / 100.0).clamp(0.0, 1.0);
                            Message::KeyboardSet(next)
                        })
                        .step(1.0_f32)
                        .style(ui::eq_slider(true, 1.0)),
                    ),
                    slider_row(
                        "Яркость фона",
                        format!("{bg_pct:.0}%"),
                        slider(0.0..=65.0, bg_pct, move |v| {
                            let mut next = p_bg.clone();
                            next.background_glow = (v / 100.0).clamp(0.0, 0.65);
                            Message::KeyboardSet(next)
                        })
                        .step(1.0_f32)
                        .style(ui::eq_slider(true, 1.0)),
                    ),
                ]
                .spacing(12),
            );

        if !prefs.enabled { return page.into(); }
        let backends = keylight::BackendKind::ALL
            .into_iter()
            .fold(row![].spacing(8), |line, kind| {
                line.push(choice(kind.label(), kind == prefs.backend, with(&|p| p.backend = kind)))
            })
            .wrap()
            .vertical_spacing(8);

        let mut conn = column![
            self.mark("Подключение",self.explain("Подключение", if cfg!(windows) { "В режиме «Авто» ASIS ищет USB HID, OpenRGB, Logitech G HUB, Razer Synapse, SteelSeries GG и Windows Dynamic Lighting. При работе в трее Windows Dynamic Lighting недоступен." } else { "Включите сервер OpenRGB на компьютере и выберите подключение к нему или режим предпросмотра." })),
            backends,
            toggle("Возвращать подсветку на паузе", "Когда трек на паузе или выключен, клавиатура вернётся к своему обычному свету", prefs.pause_restore, with(&|p| p.pause_restore = !p.pause_restore)),
        ]
        .spacing(10);

        if matches!(prefs.backend, keylight::BackendKind::Auto | keylight::BackendKind::OpenRgb) {
            conn = conn.push(
                container(
                    column![
                        self.mark("Адрес сервера OpenRGB",text("Адрес сервера OpenRGB").color(ui::c().text)),
                        text("В OpenRGB откройте вкладку «SDK Server» и нажмите «Start Server»").size(13).color(ui::c().muted),
                        text_input("127.0.0.1:6742", &prefs.openrgb_addr)
                            .on_input(Message::KeyboardOpenRgbAddr)
                            .padding([9, 14])
                            .size(14)
                            .style(ui::input),
                    ]
                    .spacing(6),
                )
                .padding(8),
            );
        }

        page.push(conn).into()
    }

    /// Сколько скачано и сколько места занимает, с переходом к списку и очисткой.
    fn view_stored(&self) -> Element<'_, Message> {
        let count = self.downloads.len();
        let summary = if count == 0 {
            "Пока ничего не скачано. Скачать трек, альбом или плейлист можно через меню «…»".to_string()
        } else {
            format!("{count} {} · {}", tracks_word(count), offline::size_label(self.downloads.iter().map(|saved| saved.bytes).sum()))
        };
        let mut block = column![text("Скачанное").size(20).font(ui::font_medium()).color(ui::c().text), text(summary).color(ui::c().muted)].spacing(12);
        if count > 0 {
            let link = |label, press| shine(button(text(label)).padding([9, 18]).style(ui::secondary).on_press(press), 20.0);
            block = block.push(row![link("Открыть", Message::Open(Section::Downloads)), link("Удалить всё", Message::DialogOpen(Dialog::ClearDownloads))].spacing(8));
        }
        block.into()
    }

    /// Эквалайзер как в оригинале: уровень слева, десять полос, пресеты под ними.
    fn view_equalizer(&self) -> Element<'_, Message> {
        let eq = self.eq;
        let head = row![
            column![text("Эквалайзер").size(20).font(ui::font_medium()).color(ui::c().text), text(equalizer::PRESETS[eq.preset].0).size(13).color(ui::c().muted)].spacing(2).width(Length::Fill),
            view_switch(Some(eq.enabled)),
        ]
        .spacing(16)
        .align_y(Alignment::Center);
        let head = glow(button(head).width(Length::Fill).padding(8).style(ui::row).on_press(Message::EqToggle), 8.0);
        let presets = equalizer::PRESETS.iter().enumerate().fold(row![].spacing(8), |line, (index, (name, _))| {
            line.push(shine(button(text(*name).size(14)).padding([6, 14]).style(ui::chip(eq.enabled && index == eq.preset)).on_press(Message::EqPreset(index)), 16.0))
        });
        let effective=if self.studio.pure {"Pure Audio · эквалайзер ASIS отключён".to_owned()}
            else {self.player.as_ref().map(|p|p.pan.eq_label()).unwrap_or_default()};
        column![head,text(effective).size(14).color(ui::c().text),
            text("Здесь меняется общий эквалайзер. Профиль SQ со своей копией использует её отдельно. Системные эффекты управляются в настройках устройства.")
                .size(13).color(ui::c().muted),
            self.eq_bands(EQ_HEIGHT, 1.0), presets.wrap().vertical_spacing(8)].spacing(16).into()
    }

    fn playlist_filters(&self) -> Element<'_, Message> {
        let options = [
            ("Все", PlaylistFilter::All),
            ("Мои", PlaylistFilter::Mine),
            ("Понравившиеся", PlaylistFilter::Liked),
        ];
        let upload = button(row![ui::icon(ui::UPLOAD, 17.0, ui::c().accent),
            text(if self.uploading > 0 { "Загрузка…" } else { "Загрузить MP3" }).size(14).font(ui::font_medium())]
            .spacing(7).align_y(Alignment::Center))
            .padding([7, 14]).style(ui::secondary)
            .on_press_maybe((!self.offline && self.uid.is_some() && self.uploading == 0).then_some(Message::PersonalPick));
        row(options.into_iter().map(|(label, filter)| {
            let face = button(text(label).size(14).font(ui::font_medium())).padding([7, 14])
                .style(ui::chip(self.playlist_filter == filter)).on_press(Message::FilterPlaylists(filter));
            shine(face, 20.0)
        })).push(self.add_song_button()).push(self.folder_button()).extend(self.songs_button()).push(shine(upload, 20.0))
            .spacing(8).wrap().vertical_spacing(8).into()
    }

    fn view_collection(&self) -> Element<'_, Message> {
        let count = match self.liked_ids.len() {
            0 => String::new(),
            n => format!("{n} {}", tracks_word(n)),
        };
        let tile = container(ui::icon(ui::HEART, 34.0, ui::c().accent)).center(58).style(ui::tile);
        let likes = button(
            row![
                tile,
                column![
                    row![text("Мне нравится").size(24).font(ui::font_headline()).color(ui::c().text), ui::icon(ui::CHEVRON, 24.0, ui::c().muted)].spacing(6).align_y(Alignment::Center),
                    text(count).color(ui::c().muted),
                ],
            ]
            .spacing(12)
            .align_y(Alignment::Center),
        )
        .padding(8)
        .style(ui::card)
        .on_press(Message::Open(Section::Likes));
        let likes = glow(likes, 12.0);

        // Первые восемь треков в две колонки.
        let column_of = |range: std::ops::Range<usize>| {
            range.fold(column![].spacing(0).width(Length::FillPortion(1)), |list, index| match self.liked.get(index) {
                Some(track) => list.push(self.view_track(Section::Likes, index, track)),
                None => list,
            })
        };
        let title = text("Коллекция").size(36).font(ui::font_headline()).color(ui::c().text);
        // Разделы коллекции — кнопками со значками, как в оригинале, а не строкой надписей.
        let link = |icon, label: &'static str, section| -> Element<'_, Message> {
            let face = row![ui::icon(icon, 20.0, ui::c().text), text(label).size(15).font(ui::font_medium()).color(ui::c().text)].spacing(8).align_y(Alignment::Center);
            shine(button(face).padding([8, 16]).style(ui::secondary).on_press(Message::Open(section)), 24.0)
        };
        let links = [link(ui::CLIP, "Клипы", Section::Clips), link(ui::DOWNLOAD, "Скачанное", Section::Downloads), link(ui::REPLAY, "История", Section::History), link(ui::DISLIKE, "Дизлайки", Section::Dislikes)];
        // В узком окне ссылки уходят под заголовок и переносятся, а не вылезают за край.
        let header: Element<'_, Message> = if self.main_width() >= COLLECTION_HEADER {
            row![title, Space::new().width(Length::Fill), row(links).spacing(8)].align_y(Alignment::Center).into()
        } else {
            column![title, row(links).spacing(8).wrap().vertical_spacing(8)].spacing(12).into()
        };
        let mut page = column![
            header,
            row![self.add_song_button()].extend(self.songs_button()).spacing(8).wrap(),
            likes,
            if self.main_width() >= COLLECTION_COLUMNS { Element::from(row![column_of(0..4), column_of(4..8)].spacing(24)) } else { column_of(0..8).into() },
        ]
        .spacing(16)
        .padding(Padding::ZERO.right(SCROLLBAR));
        // Как у оригинала: свои волны на двоих и карточка, чтобы позвать ещё кого-то.
        let vibes = self.shelf("collection:vibes", "Моя волна на двоих", None, self.vibe_rooms.len() + 1, |shown| self.vibe_cards(shown));
        page = page.push(Space::new().height(8)).push(vibes);
        page = page.push(Space::new().height(8)).push(self.playlist_filters());
        let show_mine = self.playlist_filter != PlaylistFilter::Liked && !self.playlists.is_empty();
        let show_liked = self.playlist_filter != PlaylistFilter::Mine && !self.liked_lists.is_empty();
        if show_mine {
            let lists = self.shelf("collection:lists", "Мои плейлисты", Some(Message::Open(Section::Playlists)), self.playlists.len(), |shown| self.playlist_cards(&self.playlists[shown]));
            page = page.push(Space::new().height(8)).push(lists);
        }
        if show_liked {
            let all = self.more_than_row(self.liked_lists.len(), Message::ShowAll(Shelf::LikedLists));
            let lists = self.shelf("collection:liked", "Понравившиеся плейлисты", all, self.liked_lists.len(), |shown| self.playlist_cards(&self.liked_lists[shown]));
            page = page.push(Space::new().height(8)).push(lists);
        }
        if !show_mine && !show_liked {
            let empty = match self.playlist_filter {
                PlaylistFilter::Liked => "Нажмите на сердце в чужом плейлисте, чтобы сохранить его здесь.",
                PlaylistFilter::Mine => "Здесь появятся созданные вами плейлисты.",
                PlaylistFilter::All => "Создайте плейлист или добавьте чужой в коллекцию.",
            };
            page = page.push(text(empty).size(15).color(ui::c().muted));
        }
        if !self.presaved.is_empty() {
            let soon = self.shelf("collection:presaved", "Предстоящие релизы", None, self.presaved.len(), |shown| self.upcoming_cards(&self.presaved[shown]));
            page = page.push(Space::new().height(8)).push(soon);
        }
        if !self.liked_albums.is_empty() {
            let albums = self.shelf("collection:albums", "Альбомы", Some(Message::Open(Section::Albums)), self.liked_albums.len(), |shown| self.album_cards(&self.liked_albums[shown], ALBUM_COVER, false, open_album));
            page = page.push(Space::new().height(8)).push(albums);
        }
        if !self.liked_artists.is_empty() {
            let artists = self.shelf("collection:artists", "Исполнители", Some(Message::Open(Section::Artists)), self.liked_artists.len(), |shown| self.album_cards(&self.liked_artists[shown], ARTIST_COVER, true, open_artist));
            page = page.push(Space::new().height(8)).push(artists);
        }
        let list = ui::scroll(page).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill);
        list.into()
    }

    fn view_card_page<'a>(&'a self, title: &'a str, cards: &'a [Card], prefix: &str, round: bool, empty: &'a str) -> Element<'a, Message> {
        let back = back_button();
        let head = row![back, text(title).size(36).font(ui::font_headline()).color(ui::c().text)].spacing(12).align_y(Alignment::Center);
        let center: Element<'a, Message> = if cards.is_empty() {
            placeholder("Пока пусто", Some(empty))
        } else {
            let open = if round { open_artist } else { open_album };
            ui::scroll(container(self.view_cards(cards, prefix, round, open)).padding(Padding::ZERO.right(SCROLLBAR))).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill).into()
        };
        column![head, center].spacing(16).height(Length::Fill).into()
    }

    /// Исполнители коллекции: сверху «Ваш топ месяца», как в оригинале, ниже понравившиеся.
    fn view_artists(&self) -> Element<'_, Message> {
        let head = row![back_button(), text("Исполнители").size(36).font(ui::font_headline()).color(ui::c().text)].spacing(12).align_y(Alignment::Center);
        let block = |title| text(title).size(24).font(ui::font_headline()).color(ui::c().text);
        let mut body = column![block("Ваш топ месяца"), self.view_cards(&self.top_artists, ARTIST_COVER, true, open_artist)].spacing(12);
        if !self.liked_artists.is_empty() {
            body = body.push(Space::new().height(8)).push(block("Вам нравятся")).push(self.view_cards(&self.liked_artists, ARTIST_COVER, true, open_artist));
        }
        let center = ui::scroll(container(body).padding(Padding::ZERO.right(SCROLLBAR))).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill);
        column![head, center].spacing(16).height(Length::Fill).into()
    }

    fn playlist_cards<'a>(&self, playlists: &[Playlist]) -> Vec<Element<'a, Message>> {
        playlists.iter().map(|playlist| self.playlist_card(playlist)).collect()
    }

    fn playlist_card<'a>(&self, playlist: &Playlist) -> Element<'a, Message> {
        let count = format!("{} {}", playlist.count, tracks_word(playlist.count as usize));
        self.card(&playlist_cover_key(playlist), false, None, playlist.title.clone(), count, Message::ListOpen(playlist.clone()))
    }

    /// Карточка: обложка и две подписи. Одна и та же на главной, в поиске, коллекции и на страницах.
    fn card<'a>(&self, key: &str, round: bool, tint: Option<iced::Color>, title: String, subtitle: String, press: Message) -> Element<'a, Message> {
        let side = self.card_side();
        let radius = if round { side / 2.0 } else { 8.0 };
        let cover: Element<'a, Message> = match self.covers.get(key) {
            _ if matches!(&press, Message::HomeOpen(HomeItem::Likes { .. })) =>
                container(ui::icon(ui::HEART, side*0.52, ui::c().accent)).center(side).style(ui::tile).into(),
            Some(handle) => {
                let picture = image(handle.clone()).opacity(self.cover_alpha(handle)).width(side).height(side).border_radius(radius);
                match tint {
                    Some(color) => container(picture).style(move |_| container::Style::default().background(color).border(iced::border::rounded(radius))).into(),
                    None => picture.into(),
                }
            }
            // У своего плейлиста без обложки вместо картинки значок.
            None if key.starts_with(PLAYLIST_COVER) => container(ui::icon(ui::PLAY, 48.0, ui::c().muted)).center(side).style(ui::tile).into(),
            None => container(Space::new()).width(side).height(side).style(if round { ui::avatar } else { ui::tile }).into(),
        };
        // Играет то, что на карточке: на обложке кнопка паузы, как в оригинале.
        let cover: Element<'a, Message> = if self.source_key().as_deref() == Some(key) {
            let icon = if self.is_playing() { ui::PAUSE } else { ui::PLAY };
            let toggle = shine(button(container(ui::icon(icon, 22.0, ui::transport_colors().on_accent)).center(22)).padding(9).style(ui::round).on_press(Message::Toggle), 24.0);
            let toggle = self.player_hint(toggle, if self.is_playing() { "Пауза" } else { "Воспроизведение" }, &["Пробел","K"]);
            stack![cover, container(toggle).padding(10).width(side).height(side).align_right(side).align_bottom(side)].into()
        } else {
            cover
        };
        let body = column![cover, fit(title).font(ui::font_medium()).color(ui::c().text).lines(2), fit(subtitle).size(13).color(ui::c().muted)].spacing(6).width(side).clip(true);
        glow(button(body).padding(CARD_PAD).style(ui::card).on_press(press), 12.0)
    }

    /// Ключ обложки того, что сейчас играет: по нему карточка этого альбома или плейлиста
    /// отмечена везде, где встречается.
    fn source_key(&self) -> Option<String> {
        self.current_track()?;
        if self.wave_queue {
            return self.wave_title.as_ref().map(|title| format!("{WAVE_CARD}{title}"));
        }
        match &self.queue_from {
            QueueFrom::List(list) if list.source == Source::Album => Some(format!("{ALBUM_COVER}{}", list.kind)),
            QueueFrom::List(list) => Some(playlist_cover_key(list)),
            QueueFrom::Artist(id) => Some(format!("{ARTIST_COVER}{id}")),
            QueueFrom::Likes => Some(format!("{WAVE_CARD}:likes")),
            _ => None,
        }
    }

    /// Заголовок карусели: ведёт на всё сразу, если есть куда, и стрелки, если карточки не влезают в ряд.
    fn shelf_head<'a>(&self, key: &str, title: &'a str, all: Option<Message>, total: usize) -> Element<'a, Message> {
        let name: Element<'a, Message> = match all {
            Some(press) => more_title(title, press),
            None => container(text(title).size(24).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)).padding([4, 0]).into(),
        };
        let mut head = row![name, Space::new().width(Length::Fill)].spacing(4).align_y(Alignment::Center);
        if total > self.cards_in_row() {
            let shown = self.shelf_shown(key, total);
            let arrow = |icon, active: bool, forward| {
                let press = active.then(|| Message::ShelfPage(key.to_string(), forward, total));
                let arrow = glow(button(ui::icon(icon, 22.0, if active { ui::c().text } else { ui::c().control_hover })).padding(5).style(ui::ghost).on_press_maybe(press), 20.0);
                hint(arrow, if forward { "Вперёд" } else { "Назад" })
            };
            head = head.push(arrow(ui::LEFT, shown.start > 0, false)).push(arrow(ui::RIGHT, shown.end < total, true));
        }
        head.into()
    }

    /// Карусель: один ряд карточек, стрелки листают его по ряду.
    fn shelf<'a>(&self, key: &str, title: &'a str, all: Option<Message>, total: usize, cards: impl FnOnce(Range<usize>) -> Vec<Element<'a, Message>>) -> Element<'a, Message> {
        let line = cards(self.shelf_shown(key, total)).into_iter().fold(row![].spacing(CARD_GAP), |line, card| line.push(card));
        column![self.shelf_head(key, title, all, total), line].spacing(8).into()
    }

    /// «Показать все» только там, где карточки не влезли в ряд.
    fn more_than_row(&self, total: usize, press: Message) -> Option<Message> {
        (total > self.cards_in_row()).then_some(press)
    }

    /// Крестик лежит внутри поля, чтобы при вводе оно не сдвигалось.
    fn view_likes_pin<'a>(&self) -> Element<'a, Message> {
        let Some(uid) = self.uid.clone() else { return Space::new().into() };
        let target = PinRef::Playlist(uid, FAVORITES_KIND.to_string());
        let pinned = self.pins.iter().any(|pin| target.matches(pin));
        hint(shine(button(container(ui::icon(ui::PIN, 20.0, if pinned { ui::c().accent } else { ui::c().text })).center(20)).padding(7).style(ui::secondary).on_press(Message::Pin(target)), 20.0), if pinned { "Открепить" } else { "Закрепить" })
    }

    /// Скачать «Мне нравится» целиком. Всё уже скачано — значок отмечен и не нажимается.
    fn view_likes_download<'a>(&self) -> Element<'a, Message> {
        let all = !self.liked_ids.is_empty() && self.liked_ids.iter().all(|id| self.download_ids.contains(id));
        let busy = self.download_now.is_some() || self.batch.preparing;
        let (icon, tint) = if all { (ui::DOWNLOAD_DONE, ui::c().accent) } else { (ui::DOWNLOAD, ui::c().text) };
        let press = (!all && !busy && !self.offline && !self.liked_ids.is_empty()).then_some(Message::DialogOpen(Dialog::DownloadLikes));
        hint(shine(button(container(ui::icon(icon, 20.0, tint)).center(20)).padding(7).style(ui::secondary).on_press_maybe(press), 20.0), if all { "Скачано" } else { "Скачать" })
    }

    /// «Мне нравится» без цензуры на всех устройствах. Удалённые треки Яндекс из списка лайков
    /// прячет, поэтому номера — из всех лайков.
    fn view_likes_uncensored<'a>(&self) -> Element<'a, Message> {
        let ids: Vec<String> = self.liked_ids.iter().filter(|id| id.bytes().all(|b| b.is_ascii_digit()) && uncensor::file(id).is_some()).cloned().collect();
        if ids.is_empty() || self.offline {
            return Space::new().into();
        }
        hint(shine(button(container(ui::icon(ui::UPLOAD, 20.0, ui::c().text)).center(20)).padding(7).style(ui::secondary).on_press(Message::UcPickOpen(ids)), 20.0), "Загрузить без цензуры")
    }

    fn view_filter<'a>(&self) -> Element<'a, Message> {
        let width = if self.main_width() < FILTER_WIDE { FILTER_WIDTH_SMALL } else { FILTER_WIDTH };
        let input = text_input("Поиск по трекам", &self.filter).id(FILTER_INPUT).on_input(Message::Filter).padding(Padding { top: 8.0, right: 34.0, bottom: 8.0, left: 16.0 }).size(14).width(width).style(ui::input);
        // Поле всегда внутри одной и той же стопки: если бы с первой буквой вокруг него
        // появлялась обёртка, iced пересоздал бы поле и фокус пропал бы.
        let mut field = stack![input].width(width);
        if !self.filter.is_empty() {
            let clear = hint(glow(button(ui::icon(ui::CLOSE, 16.0, ui::c().muted)).padding(4).style(ui::ghost).on_press(Message::Filter(String::new())), 14.0), "Очистить поиск");
            field = field.push(container(clear).padding(Padding::ZERO.right(8)).align_right(width).height(Length::Fill).align_y(Alignment::Center));
        }
        field.into()
    }

    /// Фильтры над списком: «Всё» и до семи жанров и настроений.
    fn view_chips<'a>(&self) -> Option<Element<'a, Message>> {
        if self.chips.is_empty() {
            return None;
        }
        let chip = |label: String, chosen: bool, press: Message| shine(button(text(label).size(14)).padding([7, 16]).style(if chosen { ui::accent } else { ui::secondary }).on_press(press), 20.0);
        let chips = self.chips.iter().fold(row![chip("Всё".to_string(), self.chip.is_none(), Message::Chip(None))].spacing(8), |chips, (id, name, _)| {
            chips.push(chip(name.clone(), self.chip.as_deref() == Some(id.as_str()), Message::Chip(Some(id.clone()))))
        });
        let level = anim::ease_out(self.chips_shown);
        Some(anim::grow(reveal(chips.wrap().vertical_spacing(8)).shift(0.0, -10.0 * (1.0 - level)), level))
    }

    fn view_filter_list<'a>(&'a self, section: Section) -> Element<'a, Message> {
        if !self.filter_tracks.is_empty() {
            self.view_list(section, None)
        } else if self.filter_loading {
            skeleton_list()
        } else {
            placeholder("Ничего не нашлось", Some("Попробуйте другое название или исполнителя"))
        }
    }

    fn view_likes(&self) -> Element<'_, Message> {
        let count = match self.liked_ids.len() {
            0 => String::new(),
            n => format!("{n} {}", tracks_word(n)),
        };
        let name = row![fit("Мне нравится").size(36).font(ui::font_headline()).color(ui::c().text).reserve(PLAYLIST_COUNT_RESERVE).no_tip(), text(count).color(ui::c().muted).wrapping(Wrapping::None)].spacing(12).align_y(Alignment::Center);
        let title = row![
            back_button(),
            container(name).width(Length::Fill).clip(true),
            self.view_likes_pin(),
            self.view_likes_download(),
            self.likes_archive_button(),
            self.view_likes_uncensored(),
            self.view_filter(),
        ]
        .spacing(12)
        .align_y(Alignment::Center);
        let center: Element<'_, Message> = if self.filtering() {
            self.view_filter_list(Section::Likes)
        } else if !self.liked.is_empty() {
            self.view_list(Section::Likes, None)
        } else if self.likes_loading || self.uid.is_none() {
            skeleton_list()
        } else {
            placeholder("Пока пусто", Some("Нажмите на сердце у трека, и он появится здесь"))
        };
        column![title].push(self.view_chips()).push(center).spacing(16).height(Length::Fill).into()
    }

    fn view_playlist<'a>(&'a self, playlist: &'a Playlist) -> Element<'a, Message> {
        let mut about = Vec::new();
        if !self.playlist_tracks.is_empty() {
            about.push(format!("{} {}", playlist.count, tracks_word(playlist.count as usize)));
        }
        if let Some(description) = self.list_meta.as_ref().map(|m| m.1.as_str()).filter(|d| !d.is_empty()) {
            about.push(description.replace('\n', " "));
        }
        let mut tools = self.page_actions(Section::Playlists, format!("playlist:{}_{}", playlist.owner, playlist.kind), &playlist.title);
        if !self.is_own(playlist) && playlist.kind != FAVORITES_KIND {
            let liked = self.liked_lists.iter().any(|l| l.kind == playlist.kind && l.owner == playlist.owner);
            tools = tools.push(self.page_like(liked, Message::ListLike(playlist.clone())));
        }
        tools = tools.push(self.page_more());
        if !self.playlist_tracks.is_empty() {
            tools = tools.push(self.view_filter());
        }
        let updated = self.list_updated.as_ref().filter(|_| self.list_meta.as_ref().is_some_and(|meta| meta.0 == playlist.kind)).map(|line| text(line.clone()).size(16).color(ui::c().muted).into());
        let header = self.page_header("Плейлист", playlist.title.clone(), playlist_cover_key(playlist), false, updated, about.join(" · "), tools);
        let center: Element<'_, Message> = if self.filtering() {
            self.view_filter_list(Section::Playlists)
        } else if !self.playlist_tracks.is_empty() {
            self.view_list(Section::Playlists, None)
        } else if playlist.count == 0 {
            placeholder("В этом плейлисте пока нет треков", None)
        } else {
            skeleton_list()
        };
        column![header].push(self.view_chips()).push(center).spacing(16).height(Length::Fill).into()
    }

    fn view_playlists(&self) -> Element<'_, Message> {
        let back = back_button();
        if let Some(playlist) = &self.playlist {
            if playlist.source == Source::Album {
                return self.view_album(playlist);
            }
            if playlist.source == Source::Playlist {
                return self.view_playlist(playlist);
            }
            let name = row![
                fit(&playlist.title).size(36).font(ui::font_headline()).color(ui::c().text).reserve(PLAYLIST_COUNT_RESERVE),
                text(if self.playlist_tracks.is_empty() { String::new() } else { format!("{} {}", playlist.count, tracks_word(playlist.count as usize)) }).color(ui::c().muted).wrapping(Wrapping::None),
            ]
            .spacing(12)
            .align_y(Alignment::Center);
            let title = row![back, container(name).width(Length::Fill).clip(true)].spacing(12).align_y(Alignment::Center);
            let center: Element<'_, Message> = if !self.playlist_tracks.is_empty() {
                self.view_list(Section::Playlists, None)
            } else if playlist.count == 0 {
                placeholder("В этом плейлисте пока нет треков", None)
            } else {
                skeleton_list()
            };
            return column![title, center].spacing(16).height(Length::Fill).into();
        }
        let create = shine(button(row![ui::icon(ui::PLUS, 20.0, ui::c().text), text("Новый плейлист").color(ui::c().text)].spacing(6).align_y(Alignment::Center)).padding([6, 14]).style(ui::secondary).on_press(Message::DialogOpen(Dialog::Create)), 24.0);
        let title = row![back, text("Плейлисты").size(36).font(ui::font_headline()).color(ui::c().text), Space::new().width(Length::Fill), create].spacing(12).align_y(Alignment::Center);
        let mut cards = Vec::new();
        if self.playlist_filter != PlaylistFilter::Liked {
            cards.extend(self.playlists.iter().enumerate().map(|(index, list)| self.drag_card(self.playlist_card(list), index)));
        }
        if self.playlist_filter != PlaylistFilter::Mine {
            cards.extend(self.liked_lists.iter().map(|list| self.playlist_card(list)));
        }
        let center: Element<'_, Message> = if !cards.is_empty() {
            ui::scroll(container(grid(cards)).padding(Padding::ZERO.right(SCROLLBAR))).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill).into()
        } else if self.playlists_loading || self.uid.is_none() {
            skeleton_cards(self.card_side())
        } else {
            placeholder("Плейлистов пока нет", Some(match self.playlist_filter {
                PlaylistFilter::Liked => "Сохраните чужой плейлист с помощью сердца",
                PlaylistFilter::Mine => "Созданные вами плейлисты появятся здесь",
                PlaylistFilter::All => "Создайте плейлист или добавьте чужой в коллекцию",
            }))
        };
        column![title, self.playlist_filters(), center].spacing(16).height(Length::Fill).into()
    }

    fn view_search(&self) -> Element<'_, Message> {
        let input = text_input("Трек, исполнитель или ссылка", &self.query)
            .id(SEARCH_INPUT)
            .on_input(Message::Query)
            .on_submit(Message::Search)
            .padding([11, 20])
            .size(15)
            .style(ui::input);
        let mut page = column![input].spacing(16).height(Length::Fill);
        if !self.searched && !self.searching {
            if self.searches.is_empty() {
                return page.push(placeholder("Что послушаем?", Some("Начните вводить название трека, альбома или исполнителя"))).into();
            }
            let clear = shine(button(text("Очистить историю").size(14)).padding([6, 14]).style(ui::secondary).on_press(Message::SearchHistoryClear), 18.0);
            let head = row![text("Недавние запросы").size(24).font(ui::font_headline()).color(ui::c().text), Space::new().width(Length::Fill), clear].align_y(Alignment::Center);
            let rows = self.searches.iter().fold(column![].spacing(2), |rows, query| {
                let line = row![ui::icon(ui::SEARCH, 20.0, ui::c().muted), fit(query).color(ui::c().text)].spacing(12).align_y(Alignment::Center);
                rows.push(glow(button(line).width(Length::Fill).padding([10, 12]).style(ui::row).on_press(Message::SearchAgain(query.clone())), 8.0))
            });
            let history = column![container(head).padding(Padding::ZERO.right(SCROLLBAR)), ui::scroll(container(rows).padding(Padding::ZERO.right(SCROLLBAR))).width(Length::Fill).height(Length::Fill)].spacing(12);
            return page.push(history).into();
        }
        let tabs = SearchTab::ALL.into_iter().fold(row![].spacing(8), |tabs, tab| {
            tabs.push(shine(button(text(tab.label())).padding([7, 16]).style(ui::chip(tab == self.search_tab)).on_press(Message::SearchTabSet(tab)), 18.0))
        });
        page = page.push(tabs.wrap().vertical_spacing(8));
        if let Some(corrected) = &self.found.corrected {
            page = page.push(text(format!("Показаны результаты по запросу «{corrected}»")).color(ui::c().muted));
        }
        if matches!(self.search_tab, SearchTab::All | SearchTab::Tracks) {
            if let Some(url) = lyrics::soundcloud(&self.query) {
                let mut links = row![button(text("Искать в SoundCloud ↗").size(14))
                    .padding([7,13]).style(ui::secondary).on_press(Message::OpenUrl(url))].spacing(10);
                let key = lyrics::norm(&self.query).replace(' ', "");
                if matches!(key.as_str(),"сейчас"|"newlightchild"|"newlightchildсейчас"|"сейчасnewlightchild")
                    && !self.found.tracks.iter().any(|t| lyrics::norm(&t.title)=="сейчас"
                    && lyrics::norm(&t.artists).replace(' ', "").contains("newlightchild")
                    && t.duration.as_secs().abs_diff(99)<=2) {
                    links=links.push(button(text("NEWLIGHTCHILD · СЕЙЧАС · YouTube ↗").size(14))
                        .padding([7,13]).style(ui::secondary)
                        .on_press(Message::OpenUrl("https://www.youtube.com/watch?v=2J1ZVI2vwi0".into())));
                }
                page=page.push(links.wrap().vertical_spacing(6));
            }
        }
        let found = &self.found;
        let nothing = found.tracks.is_empty() && found.albums.is_empty() && found.artists.is_empty() && found.playlists.is_empty() && found.waves.is_empty() && found.clips.is_empty();
        // В подкастах и книгах альбомы — это сами подкасты и книги, а треки — их выпуски.
        let (albums_title, tracks_title) = match self.search_tab {
            SearchTab::Podcasts => ("Подкасты", "Выпуски"),
            // Среди глав Яндекс подмешивает и песни: подпись общая.
            SearchTab::Books => ("Аудиокниги", "Треки"),
            _ => ("Альбомы", "Треки"),
        };
        let center: Element<'_, Message> = if self.searching && (nothing || !matches!(self.search_tab,SearchTab::All | SearchTab::Tracks)) {
            skeleton_list()
        } else if nothing {
            placeholder("Ничего не нашлось", Some("Попробуйте написать иначе"))
        } else if self.search_tab == SearchTab::Tracks {
            self.view_list(Section::Search, None)
        } else {
            let block = |title| text(title).size(24).font(ui::font_headline()).color(ui::c().text);
            let mut blocks = column![].spacing(12).padding(Padding::ZERO.right(SCROLLBAR));
            if !found.waves.is_empty() {
                blocks = blocks.push(self.search_cards("search:waves", "Волны", SearchTab::Waves, found.waves.len(), |shown| self.home_cards(&found.waves[shown]))).push(Space::new().height(8));
            }
            if !found.artists.is_empty() {
                blocks = blocks.push(self.search_cards("search:artists", "Исполнители", SearchTab::Artists, found.artists.len(), |shown| self.album_cards(&found.artists[shown], ARTIST_COVER, true, open_artist))).push(Space::new().height(8));
            }
            let albums = || self.search_cards("search:albums", albums_title, SearchTab::Albums, found.albums.len(), |shown| self.album_cards(&found.albums[shown], ALBUM_COVER, false, open_album));
            // Во вкладках подкастов и книг сначала они сами, выпуски потом.
            let spoken_first = matches!(self.search_tab, SearchTab::Podcasts | SearchTab::Books);
            if spoken_first && !found.albums.is_empty() {
                blocks = blocks.push(albums()).push(Space::new().height(8));
            }
            if !found.tracks.is_empty() {
                let shown = found.tracks.iter().take(SEARCH_ALL_TRACKS).enumerate();
                blocks = blocks.push(block(tracks_title)).push(shown.fold(column![], |list, (index, track)| list.push(self.view_track(Section::Search, index, track)))).push(Space::new().height(8));
            }
            if !spoken_first && !found.albums.is_empty() {
                blocks = blocks.push(albums()).push(Space::new().height(8));
            }
            if !found.playlists.is_empty() {
                blocks = blocks.push(self.search_cards("search:lists", "Плейлисты", SearchTab::Playlists, found.playlists.len(), |shown| self.playlist_cards(&found.playlists[shown]))).push(Space::new().height(8));
            }
            if !found.clips.is_empty() {
                blocks = blocks.push(self.search_clips(&found.clips));
            }
            ui::scroll(blocks).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill).into()
        };
        page.push(self.area(center)).into()
    }

    /// Во вкладке «Всё» карусель, ведущая на свою вкладку, в остальных — сетка целиком.
    fn search_cards<'a>(&self, key: &str, title: &'a str, tab: SearchTab, total: usize, cards: impl FnOnce(Range<usize>) -> Vec<Element<'a, Message>>) -> Element<'a, Message> {
        if self.search_tab == SearchTab::All {
            return self.shelf(key, title, self.more_than_row(total, Message::SearchTabSet(tab)), total, cards);
        }
        column![text(title).size(24).font(ui::font_headline()).color(ui::c().text), grid(cards(0..total))].spacing(12).into()
    }

    fn view_home(&self) -> Element<'_, Message> {
        let mut tabs = self.home.tabs.iter().enumerate().fold(row![].spacing(8), |tabs, (index, title)| {
            tabs.push(shine(button(text(title)).padding([7, 16]).style(ui::chip(index == self.home_tab)).on_press(Message::HomeTab(index)), 18.0))
        });
        // Заглушки вкладок — только у главной: у других страниц вкладок может и не быть.
        if self.home_loading && self.home.tabs.is_empty() && self.section == Section::Home {
            tabs = SKELETON_TABS.iter().fold(tabs, |tabs, &width| tabs.push(container(Space::new()).width(width).height(SKELETON_TAB).style(skeleton_round(SKELETON_TAB / 2.0))));
        }
        let title = match (&self.landing, self.section) {
            (Some((_, title)), Section::Landing) => title.as_str(),
            _ => landing_title(self.section),
        };
        let mut page = column![text(title).size(36).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)].spacing(16).height(Length::Fill);
        // Одна вкладка («Детям») только повторила бы заголовок.
        if self.home.tabs.len() != 1 {
            page = page.push(tabs);
        }
        if self.home_loading || self.home.blocks.is_empty() {
            return page.push(self.area(if self.home_loading { skeleton_home(self.cards_in_row(), self.card_side()) } else { placeholder("Пока здесь пусто", None) })).into();
        }
        let blocks = self.home.blocks.iter().enumerate().fold(column![].spacing(12).padding(Padding::ZERO.right(SCROLLBAR)), |blocks, (index, block)| {
            if let Some(positions) = &block.chart {
                let open = Message::HomeMore(index);
                let action = if positions.is_empty() { "Открыть чарт" } else { "Все" };
                let head = row![more_title(api::CHART_TITLE, open.clone()), Space::new().width(Length::Fill),
                    shine(button(text(action).size(15).font(ui::font_medium()).color(ui::c().accent))
                        .padding([6,14]).style(ui::secondary).on_press(open), 18.)].align_y(Alignment::Center);
                let chart = block.tracks.iter().zip(positions).take(HOME_TRACKS).enumerate()
                    .fold(column![head].spacing(4), |list,(at,(track,rank))|
                        list.push(self.chart_row(Message::HomePlay(index, at), track, *rank)));
                return blocks.push(chart).push(Space::new().height(16));
            }
            // Список страниц без обложек, как «Все жанры», — кнопками в несколько строк.
            if !block.items.is_empty() && block.items.iter().all(|item| matches!(item, HomeItem::Landing { cover: None, .. })) {
                let chips = block.items.iter().fold(row![].spacing(8), |chips, item| {
                    let HomeItem::Landing { title, .. } = item else { return chips };
                    chips.push(shine(button(text(title.as_str())).padding([9, 18]).style(ui::secondary).on_press(Message::HomeOpen(item.clone())), 20.0))
                });
                return blocks.push(chips.wrap().vertical_spacing(8)).push(Space::new().height(8));
            }
            let shown = self.home_shown(index, block);
            // Блок, который ведёт дальше, показывает «Все» всегда: там больше, чем в карусели.
            let all = if block.more.is_some() { Some(Message::HomeMore(index)) } else { self.more_than_row(block.items.len(), Message::ShowAll(Shelf::Home(index))) };
            let head = self.shelf_head(&format!("{HOME_SHELF}{index}"), &block.title, all, block.items.len());
            let mut body = if block.title.is_empty() { column![] } else { column![head] }.spacing(8);
            if !block.tabs.is_empty() {
                let chosen = self.home_block_tabs.get(&index).copied().unwrap_or(0);
                let chips = block.tabs.iter().enumerate().fold(row![].spacing(8), |chips, (at, (title, _))| {
                    chips.push(shine(button(text(title).size(14)).padding([5, 14]).style(ui::chip(at == chosen)).on_press(Message::HomeBlockTab(index, at)), 16.0))
                });
                body = body.push(chips.wrap());
            }
            if !shown.is_empty() {
                body = body.push(block.items[shown].iter().fold(row![].spacing(CARD_GAP), |line, item| line.push(self.view_home_item(item))));
            }
            if !block.tracks.is_empty() {
                let rows = block.tracks.iter().take(HOME_TRACKS).enumerate();
                body = body.push(rows.fold(column![], |list, (at, track)| list.push(self.view_track_row(Message::HomePlay(index, at), track))));
            }
            blocks.push(body).push(Space::new().height(8))
        });
        page.push(self.area(ui::scroll(blocks).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill))).into()
    }

    fn view_home_item<'a>(&self, item: &'a HomeItem) -> Element<'a, Message> {
        let (title, subtitle, round): (&str, String, bool) = match item {
            HomeItem::Album(card) => (&card.title, card.subtitle.clone(), false),
            HomeItem::Artist(card) => (&card.title, card.subtitle.clone(), true),
            HomeItem::Playlist(list) => (&list.title, if list.count > 0 { format!("{} {}", list.count, tracks_word(list.count as usize)) } else { "Плейлист".to_string() }, false),
            HomeItem::Wave { title, .. } => (title, "Волна".to_string(), true),
            HomeItem::Mix { title, tag, .. } => (title, if tag.starts_with(api::CATEGORY) { "Категория" } else { "Микс" }.to_string(), false),
            HomeItem::Likes { count, .. } => ("Мне нравится", format!("{count} {}", tracks_word(*count as usize)), false),
            HomeItem::History { subtitle, .. } => ("История", if subtitle.is_empty() { "Недавно прослушанное".to_string() } else { subtitle.clone() }, false),
            HomeItem::Landing { title, .. } => (title, "Подборка".to_string(), false),
            HomeItem::Post { title, .. } => (title, "Подборка редакции".to_string(), false),
        };
        let color = match item {
            HomeItem::Wave { color, .. } => color.as_deref().and_then(ui::hex_color),
            _ => None,
        };
        self.card(&home_item_key(item), round, color, title.to_string(), subtitle, Message::HomeOpen(item.clone()))
    }

    /// Загружается альбом или исполнитель: шапка стоит там же, где будет настоящая.
    fn skeleton_page<'a>(&self, round: bool) -> Element<'a, Message> {
        let side = if self.main_width() < PAGE_COVER_WIDTH { PAGE_COVER_SMALL } else { PAGE_COVER };
        let cover = container(Space::new()).width(side).height(side).style(skeleton_round(if round { side / 2.0 } else { 8.0 }));
        let back = back_button();
        let info = column![skeleton_bar(70.0, 12.0), skeleton_bar(280.0, 34.0), skeleton_bar(160.0, 12.0)].spacing(14);
        let head = container(row![container(back).height(PAGE_COVER), cover, container(info).center_y(PAGE_COVER)].spacing(16)).padding(PAGE_HEADER_PAD).height(PAGE_HEADER).width(Length::Fill);
        column![head, skeleton_list()].spacing(16).height(Length::Fill).into()
    }

    /// Шапка альбома и исполнителя: обложка, название, подписи и кнопки.
    fn page_header<'a>(&self, kicker: &'a str, title: String, cover_key: String, round: bool, links: Option<Element<'a, Message>>, about: String, actions: iced::widget::Row<'a, Message>) -> Element<'a, Message> {
        let side = if self.main_width() < PAGE_COVER_WIDTH { PAGE_COVER_SMALL } else { PAGE_COVER };
        let radius = if round { side / 2.0 } else { 8.0 };
        let cover: Element<'a, Message> = match self.covers.get(&cover_key) {
            Some(handle) => image(handle.clone()).opacity(self.cover_alpha(handle)).width(side).height(side).border_radius(radius).into(),
            None if cover_key.starts_with(PLAYLIST_COVER) => container(ui::icon(ui::PLAY, side / 4.0, ui::c().muted)).center(side).style(ui::tile).into(),
            None => container(Space::new()).width(side).height(side).style(if round { ui::avatar } else { ui::tile }).into(),
        };
        let cover:Element<'a,Message>=if round && cover_key.starts_with(ARTIST_COVER) && kicker=="Исполнитель" {
            button(cover).padding(0).style(ui::ghost).on_press(Message::PortraitOpen).into()
        }else{cover};
        let back = back_button();
        let mut info = column![text(kicker).size(14).color(ui::c().muted), fit(title).size(40).font(ui::font_headline()).color(ui::c().strong)].spacing(6).width(Length::Fill).clip(true);
        if let Some(links) = links {
            info = info.push(links);
        }
        let info = info.push(fit(about).color(ui::c().muted)).push(Space::new().height(8)).push(actions.wrap().vertical_spacing(8));
        // Фон шапки в цвет обложки, к низу он сходит на нет.
        let tint = self.covers.get(&cover_key).and_then(average_color).map(|color| color.scale_alpha(if ui::is_light() { 0.35 } else { 0.5 }));
        // Высота — не меньше обычной; если кнопки перенеслись на новые строки, шапка растёт.
        let body = row![container(back).height(PAGE_COVER), cover, info].spacing(16).align_y(Alignment::Center);
        container(body)
            .padding(PAGE_HEADER_PAD)
            .width(Length::Fill)
            .style(move |_| match tint {
                Some(color) => {
                    let fade = iced::gradient::Linear::new(iced::Degrees(180.0)).add_stop(0.0, color).add_stop(1.0, color.scale_alpha(0.0));
                    container::Style::default().background(iced::Background::Gradient(fade.into())).border(iced::border::rounded(12))
                }
                None => container::Style::default(),
            })
            .into()
    }

    /// Кнопки шапки: запуск списка и волна по нему.
    fn page_actions<'a>(&self, section: Section, seed: String, name: &str) -> iced::widget::Row<'a, Message> {
        let title = wave_label(&seed, name);
        let play = shine(button(row![ui::icon(ui::PLAY, 22.0, ui::c().on_accent), text("Слушать").font(ui::font_medium()).color(ui::c().on_accent)].spacing(6).align_y(Alignment::Center))
            .padding([8, 18])
            .style(ui::accent)
            .on_press_maybe((!self.list(section).is_empty()).then_some(Message::Play(section, 0))), 24.0);
        let wave = shine(button(row![ui::icon(ui::WAVE, 20.0, ui::c().text), text("Моя волна").color(ui::c().text)].spacing(6).align_y(Alignment::Center))
            .padding([8, 18])
            .style(ui::secondary)
            .on_press(Message::WaveStartSeeds(vec![seed], Some(title))), 24.0);
        let mut actions = row![play, wave].spacing(8).align_y(Alignment::Center);
        // Трейлер — несколько коротких отрывков, как в оригинале.
        if self.trailer.as_ref().is_some_and(|(path, _, _)| Some(path) == self.trailer_place().as_ref()) {
            let trailer = shine(button(row![ui::icon(ui::PLAY, 20.0, ui::c().text), text("Трейлер").color(ui::c().text)].spacing(6).align_y(Alignment::Center))
                .padding([8, 18])
                .style(ui::secondary)
                .on_press(Message::TrailerPlay), 24.0);
            actions = actions.push(trailer);
        }
        actions
    }

    fn page_like<'a>(&self, liked: bool, message: Message) -> Element<'a, Message> {
        let icon = if liked { ui::HEART } else { ui::HEART_OUTLINE };
        hint(shine(button(container(ui::icon(icon, 22.0, ui::c().text)).center(22)).padding(9).style(ui::secondary).on_press(message), 24.0), "Нравится")
    }

    fn view_album<'a>(&'a self, playlist: &'a Playlist) -> Element<'a, Message> {
        let Some(album) = &self.album else {
            return self.skeleton_page(false);
        };
        if album.kind != AlbumKind::Music {
            return self.view_book(playlist, album);
        }
        let count = self.playlist_tracks.len();
        let mut about: Vec<String> = album.released.clone().or_else(||album.year.map(|year| year.to_string())).into_iter().collect();
        about.push(format!("{count} {}", tracks_word(count)));
        if album.volumes.len() > 1 {
            about.push(format!("{} {}", album.volumes.len(), disks_word(album.volumes.len())));
        }
        if !album.version.is_empty() {
            about.push(album.version.clone());
        }
        let actions = self.page_actions(Section::Playlists, format!("album:{}", album.id), &album.title);
        let liked = self.liked_albums.iter().any(|c| c.id == album.id);
        let actions = actions.push(self.page_like(liked, Message::AlbumLike)).push(self.page_more());
        let links = artist_links(&album.artists, 16.0, ui::font(), ui::c().muted);
        let header = self.page_header("Альбом", playlist.title.clone(), format!("{ALBUM_COVER}{}", album.id), false, Some(links), about.join(" · "), actions);
        self.view_list(Section::Playlists, Some(with_disclaimer(header, &album.disclaimer)))
    }

    /// Подкаст или аудиокнига: «Продолжить» с начатого выпуска, сезоны и порядок выпусков.
    fn view_book<'a>(&'a self, playlist: &'a Playlist, album: &'a Album) -> Element<'a, Message> {
        let podcast = album.kind == AlbumKind::Podcast;
        let count = if podcast { self.episodes.len() } else { self.playlist_tracks.len() };
        let mut about: Vec<String> = album.released.clone().or_else(||album.year.map(|year| year.to_string())).into_iter().collect();
        about.push(format!("{count} {}", if podcast { plural(count, ["выпуск", "выпуска", "выпусков"]) } else { plural(count, ["глава", "главы", "глав"]) }));
        if podcast && album.volumes.len() > 1 {
            about.push(format!("{} {}", album.volumes.len(), plural(album.volumes.len(), ["сезон", "сезона", "сезонов"])));
        }
        if album.explicit {
            about.push("18+".to_string());
        }
        if album.finished {
            about.push("прослушано".to_string());
        }
        let (label, start) = match self.resume_index() {
            Some(index) => ("Продолжить", index),
            None => ("Слушать", 0),
        };
        let play = shine(button(row![ui::icon(ui::PLAY, 22.0, ui::c().on_accent), text(label).font(ui::font_medium()).color(ui::c().on_accent)].spacing(6).align_y(Alignment::Center))
            .padding([8, 18])
            .style(ui::accent)
            .on_press_maybe((!self.playlist_tracks.is_empty()).then_some(Message::Play(Section::Playlists, start))), 24.0);
        let mut actions = row![play].spacing(8).align_y(Alignment::Center);
        if let Some((label, url)) = &album.action {
            actions = actions.push(shine(button(text(label).color(ui::c().text)).padding([8, 18]).style(ui::secondary).on_press(Message::OpenUrl(url.clone())), 24.0));
        }
        // Подписка на подкаст и полка для книги — это тот же лайк альбома, но с подписью, как в оригинале.
        let liked = self.liked_albums.iter().any(|c| c.id == album.id);
        let label = match (podcast, liked) {
            (true, false) => "Подписаться на подкаст",
            (true, true) => "Вы подписаны",
            (false, false) => "Добавить на полку",
            (false, true) => "Убрать с полки",
        };
        let icon = if liked { ui::CHECK } else { ui::PLUS };
        let follow = shine(button(row![ui::icon(icon, 18.0, ui::c().text), text(label).color(ui::c().text)].spacing(6).align_y(Alignment::Center)).padding([8, 16]).style(ui::secondary).on_press(Message::AlbumLike), 24.0);
        let actions = actions.push(follow).push(self.page_more());
        let links = artist_links(&album.artists, 16.0, ui::font(), ui::c().muted);
        let kicker = if podcast { "Подкаст" } else { "Аудиокнига" };
        let header = self.page_header(kicker, playlist.title.clone(), format!("{ALBUM_COVER}{}", album.id), false, Some(links), about.join(" · "), actions);
        if !podcast || self.episodes.len() < 2 || self.filtering() {
            return self.view_list(Section::Playlists, Some(header));
        }
        let chip = |label, old_first: bool| {
            let chosen = old_first == self.episodes_old_first;
            shine(button(text(label)).padding([7, 16]).style(if chosen { ui::accent } else { ui::secondary }).on_press(Message::EpisodesOrder(old_first)), 20.0)
        };
        let mut tools = row![chip("Сначала новые", false), chip("Сначала старые", true)].spacing(8).align_y(Alignment::Center);
        if album.volumes.len() > 1 {
            let seasons: Vec<Season> = std::iter::once(Season(None)).chain((0..album.volumes.len()).map(|season| Season(Some(season)))).collect();
            let select = pick_list(seasons, Some(Season(self.season)), |season: Season| Message::SeasonPick(season.0)).padding([7, 14]).text_size(14).style(ui::select_faded(1.0)).menu_style(ui::select_menu);
            tools = tools.push(select);
        }
        let header = column![header, container(tools).padding(Padding::new(8.0).top(4).bottom(12))].into();
        self.view_list(Section::Playlists, Some(header))
    }

    fn view_cards<'a>(&self, cards: &'a [Card], prefix: &str, round: bool, open: fn(&Card) -> Message) -> Element<'a, Message> {
        grid(self.album_cards(cards, prefix, round, open))
    }

    fn album_cards<'a>(&self, cards: &[Card], prefix: &str, round: bool, open: fn(&Card) -> Message) -> Vec<Element<'a, Message>> {
        cards.iter().map(|card| self.card(&format!("{prefix}{}", card.id), round, None, card.title.clone(), card.subtitle.clone(), open(card))).collect()
    }

    /// Карточки ещё не вышедших альбомов с кнопкой предсохранения под каждой.
    fn upcoming_cards<'a>(&self, cards: &[Card]) -> Vec<Element<'a, Message>> {
        cards.iter().map(|card| {
            let saved = self.presaved.iter().any(|c| c.id == card.id);
            let label = if saved { "Предсохранено" } else { "Предсохранить" };
            let toggle = shine(button(text(label).size(13)).padding([6, 14]).style(if saved { ui::secondary } else { ui::accent }).on_press(Message::Presave(card.clone())), 16.0);
            column![self.card(&format!("{ALBUM_COVER}{}", card.id), false, None, card.title.clone(), card.subtitle.clone(), open_album(card)), toggle].spacing(6).into()
        }).collect()
    }

    fn home_cards<'a>(&self, items: &'a [HomeItem]) -> Vec<Element<'a, Message>> {
        items.iter().map(|item| self.view_home_item(item)).collect()
    }

    /// Все карточки блока, открытые из «Показать все».
    fn view_block(&self) -> Element<'_, Message> {
        let back = back_button();
        let Some(block) = &self.block else { return column![back].into() };
        let head = row![back, fit(&block.title).size(36).font(ui::font_headline()).color(ui::c().text)].spacing(12).align_y(Alignment::Center);
        if block.chart.is_none() && block.items.is_empty() && !block.tracks.is_empty() {
            return column![head, self.view_list(Section::Block, None)].spacing(16).height(Length::Fill).into();
        }
        if block.chart.is_some() {
            let mut page = column![head].spacing(16).height(Length::Fill);
            if self.chart_loading && block.tracks.is_empty() {
                return page.push(skeleton_list()).into();
            }
            if block.more.is_none() && !self.chart_loading {
                let refresh = shine(button(text("Обновить").size(14)).style(ui::secondary)
                    .padding([6,14]).on_press(Message::ChartRetry),18.);
                let label = if block.tracks.is_empty() { "Чарт пока не загружен" } else { "Показаны треки с главной" };
                page = page.push(row![text(label).color(ui::c().muted),refresh].spacing(10).align_y(Alignment::Center));
            }
            if !block.tracks.is_empty() { page = page.push(self.view_list(Section::Block,None)); }
            return page.into();
        }
        let cards = container(grid(self.home_cards(&block.items))).padding(Padding::ZERO.right(SCROLLBAR));
        let center = ui::scroll(cards).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill);
        column![head, center].spacing(16).height(Length::Fill).into()
    }

    fn view_artist(&self) -> Element<'_, Message> {
        let Some(artist) = &self.artist else {
            return self.skeleton_page(true);
        };
        let about = if artist.listeners > 0 { format!("Слушателей в месяц: {}", grouped(artist.listeners)) } else { String::new() };
        let actions = self.page_actions(Section::Artist, format!("artist:{}", artist.id), &artist.name).push(shine(button(text("Все треки").color(ui::c().text)).padding([8, 18]).style(ui::secondary).on_press(Message::ArtistTracks), 24.0));
        let liked = self.liked_artists.iter().any(|c| c.id == artist.id);
        let actions = actions.push(self.page_like(liked, Message::ArtistLike)).push(self.page_more());
        let block = |title| text(title).size(24).font(ui::font_headline()).color(ui::c().text);
        let header = self.page_header("Исполнитель", artist.name.clone(), format!("{ARTIST_COVER}{}", artist.id), true, None, about, actions);
        let mut page = column![with_disclaimer(header, &artist.disclaimer)].spacing(12).padding(Padding::ZERO.right(SCROLLBAR));
        // Порядок блоков как в оригинале: новый релиз, популярное, знакомое, альбомы, плейлисты…
        if let Some(upcoming) = &artist.upcoming {
            let soon = self.shelf("artist:upcoming", "Скоро выйдет", None, 1, |_| self.upcoming_cards(std::slice::from_ref(upcoming)));
            page = page.push(soon);
        }
        if let Some(release) = &artist.release {
            let release = self.shelf("artist:release", "Новый релиз", None, 1, |_| self.album_cards(std::slice::from_ref(release), ALBUM_COVER, false, open_album));
            page = page.push(release);
        }
        if !artist.popular.is_empty() {
            page = page.push(row![container(block("Популярные треки")).width(Length::Fill),
                button(text("Все").size(17).color(ui::c().accent)).style(ui::ghost).padding([6,14]).on_press(Message::ArtistTracks)].align_y(Alignment::Center));
            page = page.push(artist.popular.iter().enumerate().fold(column![], |list, (index, track)| list.push(self.view_track(Section::Artist, index, track))));
        }
        if !artist.familiar_collection.is_empty() || !artist.familiar_wave.is_empty() {
            // Как в оригинале: две части — что есть в коллекции и что звучало в Моей волне.
            let chip = |label: String, wave: bool| shine(button(text(label).size(14)).padding([5, 14]).style(ui::chip(wave == self.familiar_wave)).on_press(Message::FamiliarTab(wave)), 16.0);
            let mut chips = row![].spacing(8);
            if !artist.familiar_collection.is_empty() {
                chips = chips.push(chip(format!("У вас в Коллекции · {}", artist.familiar_collection.len()), false));
            }
            if !artist.familiar_wave.is_empty() {
                chips = chips.push(chip(format!("Слушали в Моей волне · {}", artist.familiar_wave.len()), true));
            }
            let tracks = self.familiar_tracks(artist);
            let shown = if self.familiar_all { tracks.len() } else { FAMILIAR_SHOWN };
            page = page.push(Space::new().height(8)).push(block("Знакомо вам")).push(chips.wrap());
            page = page.push(tracks.iter().take(shown).enumerate().fold(column![], |list, (index, track)| list.push(self.view_track_row(Message::FamiliarPlay(index), track))));
            // Остальные треки вкладки раскрываются здесь же, как «Популярные треки» в оригинале.
            if tracks.len() > FAMILIAR_SHOWN {
                let label = if self.familiar_all { "Свернуть".to_string() } else { format!("Показать все {}", tracks.len()) };
                page = page.push(shine(button(text(label).color(ui::c().text)).padding([7, 16]).style(ui::secondary).on_press(Message::FamiliarAll(!self.familiar_all)), 18.0));
            }
        }
        if !artist.concerts.is_empty() {
            let concerts = self.shelf("artist:concerts", "Концерты", None, artist.concerts.len(), |shown| artist.concerts[shown].iter().map(|concert| self.concert_card(concert)).collect());
            page = page.push(Space::new().height(8)).push(concerts);
        }
        for kind in ReleaseKind::ALL {
            let cards=artist.records.cards(kind);
            if cards.is_empty() {continue;}
            let releases=self.shelf(kind.key(),kind.title(),Some(Message::DiscographyOpen(kind)),cards.len(),
                |shown| self.album_cards(&cards[shown],ALBUM_COVER,false,open_album));
            page=page.push(Space::new().height(8)).push(releases);
        }
        if artist.records.failed {
            page=page.push(button(text("Загрузить остальные релизы")).padding([8,14]).style(ui::secondary).on_press(Message::RetryDiscography));
        } else if !artist.records.complete {
            page=page.push(text("Загружаем дискографию…").size(14).color(ui::c().muted));
        }
        if !artist.extra_tracks.is_empty() {
            let shown = if self.extra_tracks_all { artist.extra_tracks.len() } else { FAMILIAR_SHOWN };
            page = page.push(Space::new().height(8)).push(block("Добавленные треки"));
            page = page.push(artist.extra_tracks.iter().take(shown).enumerate().fold(column![], |list, (index, track)| list.push(self.view_track_row(Message::ExtraTrackPlay(index), track))));
            if artist.extra_tracks.len() > FAMILIAR_SHOWN {
                let label = if self.extra_tracks_all { "Свернуть".to_string() } else { format!("Показать все {}", artist.extra_tracks.len()) };
                page = page.push(shine(button(text(label).color(ui::c().text)).padding([7, 16]).style(ui::secondary).on_press(Message::ExtraTracksAll(!self.extra_tracks_all)), 18.0));
            }
        }
        if !artist.playlists.is_empty() {
            let lists = self.shelf("artist:playlists", "Плейлисты", None, artist.playlists.len(), |shown| self.home_cards(&artist.playlists[shown]));
            page = page.push(Space::new().height(8)).push(lists);
        }
        if let Some(link) = &artist.bandlink {
            let label = column![text(&link.title).color(ui::c().text), text(&link.subtitle).size(12).color(ui::c().muted)];
            page = page.push(shine(button(label).padding([8, 16]).style(ui::secondary).on_press(Message::OpenUrl(link.url.clone())), 20.0));
        }
        if !artist.similar.is_empty() {
            let all = self.more_than_row(artist.similar.len(), Message::ShowAll(Shelf::Similar));
            let similar = self.shelf("artist:similar", "Похожие исполнители", all, artist.similar.len(), |shown| self.album_cards(&artist.similar[shown], ARTIST_COVER, true, open_artist));
            page = page.push(Space::new().height(8)).push(similar);
        }
        // Клипы открываются в браузере: видео плеер приложения не показывает.
        // Клипы играют в Tune; старый список без номеров открывается в браузере, если видеоплеера нет.
        let clips = if artist.clips.is_empty() { clips::artist_video_clips(artist) } else { artist.clips.clone() };
        if !clips.is_empty() && video::available() {
            page = page.push(Space::new().height(8)).push(self.clip_shelf("artist:clips", "Клипы", None, &clips));
        } else if !artist.videos.is_empty() {
            let videos = self.shelf("artist:videos", "Клипы", None, artist.videos.len(), |shown| {
                artist.videos[shown].iter().map(|video| self.card(&format!("{VIDEO_COVER}{}", video.id), false, None, video.title.clone(), "Клип".to_string(), Message::OpenUrl(video.url.clone()))).collect()
            });
            page = page.push(Space::new().height(8)).push(videos);
        }
        if !artist.photos.is_empty() {
            let photos = self.shelf("artist:photos", "Фото", None, artist.photos.len(), |shown| {
                shown.map(|at| {
                    let full = format!("https://{}", artist.photos[at].replace("%%", "orig"));
                    self.card(&format!("{PHOTO_COVER}{}:{at}", artist.id), false, None, String::new(), String::new(), Message::OpenUrl(full))
                }).collect()
            });
            page = page.push(Space::new().height(8)).push(photos);
        }
        if !artist.about.is_empty() || !artist.links.is_empty() {
            page = page.push(Space::new().height(8)).push(block("Об исполнителе"));
            if !artist.about.is_empty() {
                page = page.push(container(text(&artist.about).size(15).line_height(1.5).color(ui::c().text)).max_width(760));
            }
            let links = artist.links.iter().fold(row![].spacing(8), |line, link| {
                let mut label = column![text(&link.title).color(ui::c().text)];
                if !link.subtitle.is_empty() {
                    label = label.push(text(&link.subtitle).size(12).color(ui::c().muted));
                }
                line.push(shine(button(label).padding([8, 16]).style(ui::secondary).on_press(Message::OpenUrl(link.url.clone())), 20.0))
            });
            page = page.push(links.wrap());
        }
        ui::scroll(page).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill).into()
    }

    fn view_tag(&self) -> Element<'_, Message> {
        let back = back_button();
        let title = self.tag.as_ref().map_or(String::new(), |(_, title)| title.clone());
        let head = row![back, text(title).size(36).font(ui::font_headline()).color(ui::c().text)].spacing(12).align_y(Alignment::Center);
        let center: Element<'_, Message> = if self.tag_loading {
            skeleton_home(self.cards_in_row(), self.card_side())
        } else if self.tag_lists.is_empty() {
            placeholder("Пока пусто", Some("В этом миксе нет плейлистов"))
        } else {
            ui::scroll(container(grid(self.home_cards(&self.tag_lists))).padding(Padding::ZERO.right(SCROLLBAR))).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill).into()
        };
        column![head, center].spacing(16).height(Length::Fill).into()
    }

    fn view_discography(&self) -> Element<'_, Message> {
        let back = back_button();
        let title = self.discography_kind.title();
        let name = self.artist.as_ref().map_or(String::new(), |artist| artist.name.clone());
        let head = row![back, column![text(title).size(36).font(ui::font_headline()).color(ui::c().text), text(name).color(ui::c().muted)]].spacing(12).align_y(Alignment::Center);
        let chip = |label, by_year: bool| {
            let chosen = by_year == self.discography_by_year;
            shine(button(text(label)).padding([7, 16]).style(if chosen { ui::accent } else { ui::secondary }).on_press(Message::DiscographySort(by_year)), 20.0)
        };
        let sort = row![chip("По популярности", false), chip("По дате выхода", true)].spacing(8);
        let mut list = column![self.view_cards(&self.discography, ALBUM_COVER, false, open_album)].spacing(16);
        if self.discography_partial && self.discography_key.is_none() {
            list = list.push(container(shine(button(text("Загрузить остальные релизы")).padding([9, 18]).style(ui::secondary).on_press(Message::RetryDiscography), 20.0)).center_x(Length::Fill));
        }
        let center: Element<'_, Message> = if self.discography.is_empty() && self.discography_key.is_none() && !self.discography_partial {
            placeholder("Пока пусто", Some("У исполнителя нет таких релизов"))
        } else {
            ui::scroll(container(list).padding(Padding::ZERO.right(SCROLLBAR))).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).width(Length::Fill).height(Length::Fill).into()
        };
        column![head, sort, center].spacing(16).height(Length::Fill).into()
    }

    /// Строятся только видимые строки: остальные заменяет пустое место той же высоты.
    fn view_list<'a>(&'a self, section: Section, header: Option<Element<'a, Message>>) -> Element<'a, Message> {
        let total = self.row_count(section);
        let range = self.visible();
        let tracks = self.list(section);
        let mut list = column![].padding(Padding::ZERO.right(SCROLLBAR));
        if let Some(header) = header {
            list = list.push(header);
        }
        let disks = self.album.as_ref().map_or(0, |album| album.volumes.len());
        if disks > 1 && self.album_place(section, 0).is_some() && tracks.len() == total {
            // Альбом с дисками короткий: строки идут целиком, с заголовком перед каждым диском.
            for (index, track) in tracks.iter().enumerate() {
                if let Some((disk, 1)) = self.album_place(section, index) {
                    let part = if self.album.as_ref().is_some_and(|album| album.kind == AlbumKind::Audiobook) { "Часть" } else { "Диск" };
                    list = list.push(container(text(format!("{part} {disk}")).size(18).font(ui::font_medium()).color(ui::c().text)).height(disc_header_height(disk)).padding(Padding::new(8.0).top(if disk > 1 { 20.0 } else { 8.0 })));
                }
                list = list.push(self.view_track(section, index, track));
            }
        } else {
            list = list.push(Space::new().height(range.start as f32 * ROW));
            for index in range.clone() {
                list = list.push(match tracks.get(index) {
                    Some(track) => self.view_track(section, index, track),
                    None => skeleton_row(),
                });
            }
            list = list.push(Space::new().height((total - range.end) as f32 * ROW));
        }
        if let Some(album) = self.album.as_ref().filter(|_| section == Section::Playlists && !self.filtering()) {
            let mut facts = column![].spacing(2);
            let music = album.kind == AlbumKind::Music;
            if !album.labels.is_empty() {
                // Лейбл с номером ведёт на свою страницу: его альбомы и исполнители.
                let head = text(format!("{}:", if music { "Лейбл" } else { "Издатель" })).size(13).color(ui::c().muted);
                let names = album.labels.iter().enumerate().fold(row![head].spacing(4), |line, (at, (id, name))| {
                    let name = format!("{name}{}", if at + 1 < album.labels.len() { "," } else { "" });
                    match id {
                        Some(id) => {
                            let page = HomeItem::Landing { page: format!("{}{id}", api::LABEL), title: name.trim_end_matches(',').to_string(), cover: None };
                            line.push(hover_line(text(name).size(13), ui::c().muted, ui::c().strong, Message::HomeOpen(page)))
                        }
                        None => line.push(text(name).size(13).color(ui::c().muted)),
                    }
                });
                facts = facts.push(names);
            }
            if !music && !album.description.is_empty() {
                let title = if album.kind == AlbumKind::Podcast { "О подкасте" } else { "О книге" };
                list = list.push(Space::new().height(24)).push(text(title).size(24).font(ui::font_headline()).color(ui::c().text).wrapping(Wrapping::None)).push(Space::new().height(8));
                list = list.push(container(text(&album.description).size(15).line_height(1.5).color(ui::c().text)).max_width(760).padding([0, 8]));
            }
            list = list.push(container(facts).padding(Padding::new(8.0).top(16)));
            let others = if music { "Другие альбомы исполнителя" } else { "Ещё у автора" };
            // Порядок как в оригинале: версии, новое в жанре, другие альбомы исполнителя.
            for (key, title, cards) in [("album:versions", "Другие версии", &album.versions), ("album:genre", "Новые альбомы в жанре", &self.album_genre), ("album:others", others, &self.album_others)] {
                if !cards.is_empty() {
                    list = list.push(Space::new().height(24)).push(self.shelf(key, title, None, cards.len(), |shown| self.album_cards(&cards[shown], ALBUM_COVER, false, open_album)));
                }
            }
        }
        if section == Section::Playlists && !self.filtering() && !self.similar.is_empty() {
            let similar = self.shelf("list:similar", "Похожее", None, self.similar.len(), |shown| self.home_cards(&self.similar[shown]));
            list = list.push(Space::new().height(24)).push(similar).push(Space::new().height(16));
        }
        ui::scroll(list).id(LIST).on_scroll(|viewport| Message::Scrolled(viewport.absolute_offset().y)).height(Length::Fill).into()
    }

    fn view_track<'a>(&'a self, section: Section, index: usize, track: &'a Track) -> Element<'a, Message> {
        if section == Section::Block {
            if let Some(&rank) = self.block.as_ref().and_then(|b| b.chart.as_ref()).and_then(|ranks| ranks.get(index)) {
                return self.chart_row(Message::Play(section,index), track, rank);
            }
        }
        let number = self.album_place(section, index).map(|(_, number)| number);
        // Свой плейлист без поиска внутри можно переставлять.
        if section == Section::Playlists && !self.filtering() && self.playlist.as_ref().is_some_and(|list| self.is_own(list)) {
            let row = self.view_numbered_row(Message::Play(section, index), track, number, Some(Self::grip(DragList::Playlist, index)));
            return self.drag_target(row, DragList::Playlist, index);
        }
        self.view_numbered_row(Message::Play(section, index), track, number, None)
    }

    fn view_track_row<'a>(&'a self, play: Message, track: &'a Track) -> Element<'a, Message> {
        self.view_numbered_row(play, track, None, None)
    }

    fn chart_row<'a>(&'a self, play: Message, track: &'a Track, rank: usize) -> Element<'a, Message> {
        let tint = if rank <= 3 { ui::c().accent } else { ui::c().muted };
        let number = text(rank.to_string()).font(ui::font_medium()).size(17).color(tint);
        row![container(number).width(40).align_x(Alignment::Center), self.view_track_row(play,track)]
            .align_y(Alignment::Center).height(ROW).into()
    }

    /// Открыт альбом без поиска внутри: у трека есть диск и номер на диске, с единицы.
    fn album_place(&self, section: Section, index: usize) -> Option<(usize, usize)> {
        let album = self.album.as_ref().filter(|album| section == Section::Playlists && !self.filtering() && album.kind != AlbumKind::Podcast)?;
        let mut left = index;
        for (disk, &size) in album.volumes.iter().enumerate() {
            if left < size {
                return Some((disk + 1, left + 1));
            }
            left -= size;
        }
        None
    }

    /// Строка трека. В альбоме вместо одинаковых обложек стоят номера, как в оригинале.
    fn view_numbered_row<'a>(&'a self, play: Message, track: &'a Track, number: Option<usize>, grip: Option<Element<'a, Message>>) -> Element<'a, Message> {
        let linked = matches!(&play, Message::Play(Section::Playlists | Section::Block, _))
            && self.linked_track.as_ref().is_some_and(|t| t.id == track.id && !track.ugc);
        let current = self.current_track().is_some_and(|t| t.id == track.id && (number.is_none() || t.album == track.album));
        let current_album = current && number.is_some() && (self.active || self.starting);
        let cover: Element<'_, Message> = if let Some(number) = number {
            let mark: Element<'_, Message> = if current {
                ui::icon(if self.is_playing() { ui::PAUSE } else { ui::PLAY }, 22.0, ui::c().accent)
            } else {
                text(number.to_string()).color(if track.unavailable { ui::c().faint } else { ui::c().muted }).into()
            };
            if current_album {
                button(container(mark).center(COVER)).style(ui::ghost).padding(0).on_press(Message::Toggle).into()
            } else { container(mark).center(COVER).into() }
        } else if current {
            let icon = if self.is_playing() { ui::PAUSE } else { ui::PLAY };
            stack![self.cover(track, COVER), container(ui::icon(icon, 22.0, iced::Color::WHITE)).center(COVER).style(ui::overlay)].into()
        } else {
            self.cover(track, COVER)
        };
        let (title_color, names_color) = if track.unavailable { (ui::c().muted, ui::c().faint) } else { (ui::c().strong, ui::c().muted) };
        let names: Element<'a, Message> = if let Some(published) = track.published.as_ref().filter(|_| track.remember) {
            fit(published).color(names_color).into()
        } else if track.artist_list.is_empty() {
            fit(&track.artists).color(names_color).into()
        } else {
            artist_links(&track.artist_list, 16.0, ui::font(), names_color)
        };
        let names = self.download_mark(track, names);
        let play = if current_album { Message::FullToggle } else if track.unavailable { Message::Unavailable } else { play };
        let line = row![cover, column![track_title(track, self.actual_replacement(track), 16.0, ui::font_medium(), title_color, false), names].width(Length::Fill).clip(true)].spacing(12).align_y(Alignment::Center);
        let mut line = self.ugc_mark(track, line).push(self.like_button(track, 20.0));
        // У недоступных треков Яндекс длительности не присылает: вместо «00:00» пустое место той же ширины.
        if self.main_width() >= TRACK_TIME_WIDTH {
            let time_color = if track.duration.is_zero() { iced::Color::TRANSPARENT } else { names_color };
            // Колонка одной ширины: сердечки в строках стоят ровно.
            let width = if track.remember && self.wide_times() { TIME_WIDTH_EPISODE } else { TIME_WIDTH };
            line = line.push(container(text(self.track_time(track)).color(time_color)).width(width).align_x(Alignment::End));
        }
        let mut line = line.push(self.more_button(track, 18.0));
        if let Some(grip) = grip {
            line = line.push(grip);
        }
        let style = if linked { ui::row_linked } else if current { ui::row_current } else { ui::row };
        mouse_area(glow(button(line).width(Length::Fill).height(ROW).padding([8, 8]).style(style).on_press(play), 8.0)).on_right_press(Message::MenuOpen(track.clone())).into()
    }

    /// Длительность трека, а у начатого выпуска или главы — сколько осталось.
    fn track_time(&self, track: &Track) -> String {
        let end = track.duration.as_secs_f32();
        match self.place(track) {
            _ if self.listened(track) => "прослушано".to_string(),
            Some(place) if place > PROGRESS_MIN => format!("осталось {}", clock(Duration::from_secs_f32(end - place))),
            _ => clock(track.duration),
        }
    }

    /// В списке есть «осталось …» или «прослушано»: колонке времени нужна большая ширина.
    fn wide_times(&self) -> bool {
        self.list(self.section).iter().any(|track| self.listened(track) || self.place(track).is_some_and(|place| place > PROGRESS_MIN))
    }

    /// Где остановились в выпуске или главе: свежее место этого запуска или ответ сервера.
    fn place(&self, track: &Track) -> Option<f32> {
        if track.remember { self.progress.get(&track.id).copied().or(track.progress) } else { None }
    }

    /// Дослушан ли выпуск. Свежая отметка этого запуска главнее ответа сервера; там дослушанный
    /// помечен `everFinished`, пока его не начали заново.
    fn listened(&self, track: &Track) -> bool {
        let end = track.duration.as_secs_f32();
        let near_end = |place: f32| end > 0.0 && place >= end - PROGRESS_TAIL;
        match self.progress.get(&track.id) {
            Some(&place) => track.remember && near_end(place),
            None => track.remember && (near_end(track.progress.unwrap_or(0.0)) || (track.finished && track.progress.unwrap_or(0.0) <= PROGRESS_MIN)),
        }
    }

    /// Начатый и не дослушанный выпуск или глава на странице: с него «Продолжить».
    fn resume_index(&self) -> Option<usize> {
        self.playlist_tracks.iter().position(|track| !self.listened(track) && self.place(track).is_some_and(|place| place > PROGRESS_MIN))
    }

    /// Выпуски подкаста для страницы: выбранный сезон, сначала новые или старые.
    fn episodes_arranged(&self) -> Vec<Track> {
        let sizes = self.album.as_ref().map_or(&[][..], |album| album.volumes.as_slice());
        let mut start = 0;
        let mut chosen: Vec<Track> = Vec::new();
        for (season, &size) in sizes.iter().enumerate() {
            let end = (start + size).min(self.episodes.len());
            if self.season.is_none_or(|wanted| wanted == season) {
                chosen.extend_from_slice(&self.episodes[start.min(end)..end]);
            }
            start = end;
        }
        if sizes.is_empty() {
            chosen = self.episodes.clone();
        }
        if !self.episodes_old_first {
            chosen.reverse();
        }
        chosen
    }

    fn like_button<'a>(&self, track: &Track, size: f32) -> Element<'a, Message> {
        if personal_song::is_local(&track.id) {
            return hint(glow(button(container(ui::icon(ui::EDIT, size, ui::c().text)).center(LIKE)).padding(0)
                .style(ui::ghost).on_press(song_editor::edit(&track.id)), 20.0), "Изменить песню");
        }
        let liked = self.liked_set.contains(&track.id);
        let icon = if liked { ui::icon(ui::HEART, size, ui::c().accent) } else { ui::icon(ui::HEART_OUTLINE, size, ui::c().muted) };
        let heart=glow(button(container(icon).center(LIKE)).padding(0).style(ui::ghost).on_press(Message::Like(track.clone())), 20.0);
        let label=if liked {"Убрать лайк"} else {"Нравится"};
        if self.current_track().is_some_and(|t|t.id==track.id) { self.player_hint(heart,label,&["F"]) } else {hint(heart,label)}
    }

    fn cached_track_art(&self,track:&Track)->Option<&image::Handle>{
        self.covers.get(&track.id).or_else(||
            track.album.as_ref().filter(|id|!id.is_empty())
                .and_then(|id|self.covers.get(&format!("{ALBUM_COVER}{id}"))))
    }

    fn sleeve_art(&self,track:&Track,size:f32,radius:f32)->Element<'static,Message>{
        let small=self.cached_track_art(track);
        let big=self.covers.get(&format!("{WAVE_BIG}{}",track.id));
        let draw=|handle:&image::Handle,alpha:f32|image(handle.clone()).width(size).height(size)
            .content_fit(iced::ContentFit::Cover).border_radius(radius).opacity(alpha);
        match (small,big){
            (Some(lo),Some(hi)) if self.cover_alpha(hi)<1. =>
                stack![draw(lo,1.),draw(hi,self.cover_alpha(hi))].into(),
            (_,Some(hi))=>draw(hi,self.cover_alpha(hi)).into(),
            (Some(lo),_)=>draw(lo,self.cover_alpha(lo)).into(),
            _=>container(ui::brand(size*0.32)).center(size).style(ui::tile).into()
        }
    }

    fn cover_alpha(&self, handle: &image::Handle) -> f32 {
        self.cover_fades.get(&handle.id()).map_or(1.0, |level| anim::ease_out(*level))
    }

    /// Ширина обеих подписей задаётся длительностью, включая часы у подкастов.
    fn seek_line<'a>(&self, track: &Track, width: Length) -> Element<'a, Message> {
        let total = track.duration.as_secs_f32().max(1.0);
        let shown = self.seeking.unwrap_or(self.position.as_secs_f32()).clamp(0.0, total);
        let expanded = matches!(width, Length::Fixed(_));
        let visible = self.clip.is_none() && (expanded || self.full_fade.item.is_none());
        let playing = visible && !self.lite && !self.starting && self.is_playing();
        let bar = seek::TrackSeek {
            slider: seek::Seek { value: shown, total, on_change: Message::Seek, on_done: Some(Message::SeekDone) },
            style: self.track_style,
            spectrum: self.seek_spectrum.clone(),
            id: track.id.clone(),
            expanded,
            speed: if playing { self.speed_for(track) } else { 0.0 },
            seeking: self.seeking.is_some(),
        };
        let time_width = if track.duration.as_secs() >= 3600 { 62.0 } else { 40.0 };
        let time = |value: Duration| text(clock(value)).size(if expanded { 13 } else { 12 })
            .font(ui::font_medium()).color(ui::c().muted).wrapping(Wrapping::None);
        row![
            container(time(Duration::from_secs_f32(shown))).width(time_width),
            canvas(bar).width(Length::Fill).height(if expanded { 28.0 } else { TRACK_SEEK_HEIGHT }),
            container(time(track.duration)).align_right(time_width),
        ]
        .spacing(4)
        .align_y(Alignment::Center)
        .width(width)
        .into()
    }

    fn cover<'a>(&'a self, track: &Track, size: f32) -> Element<'a, Message> {
        let dim = if track.unavailable { UNAVAILABLE_COVER } else { 1.0 };
        match self.cached_track_art(track).or_else(|| self.covers.get(&format!("{WAVE_BIG}{}", track.id))) {
            Some(handle) => image(handle.clone()).opacity(self.cover_alpha(handle) * dim).width(size).height(size).border_radius(6).into(),
            None => container(Space::new()).width(size).height(size).style(ui::tile).into(),
        }
    }

    fn is_playing(&self) -> bool {
        self.starting || (self.active && !self.player.as_ref().is_none_or(Player::is_paused))
    }

    /// Ширина боковых частей трекбара и нужна ли строка с названием сверху.
    /// Кнопки стоят посередине, края занимают равные части.
    fn bar_layout(&self) -> (f32, bool) {
        let inner = self.main_width() - 16.0;
        let core = 2.0 * BAR_SIDE + BAR_TOGGLE + 2.0 * BAR_GAP;
        let transport = core + 2.0 * (BAR_MODE + BAR_GAP);
        let zone = ((inner - transport) / 2.0 - 16.0).max(0.0);
        let room = zone - BAR_COVER - 12.0 - 2.0 * (LIKE + 12.0);
        (zone, room < BAR_TITLE_ROOM)
    }

    fn bar_top_target(&self) -> f32 {
        if self.bar_layout().1 {
            1.0
        } else {
            0.0
        }
    }

    /// Все кнопки есть всегда. Когда окно сужается, сжимается громкость, а потом название
    /// и громкость плавно переезжают в тонкую строку сверху; не поместится и там — многоточие.
    fn view_bar(&self) -> Option<Element<'_, Message>> {
        let track = self.current_track()?;
        let side = |icon, message, label, slot| self.player_hint(glow(button(ui::icon(icon, 26.0, ui::c().strong)).padding(6).style(ui::ghost).on_press(message), 20.0), label, &[slot]);
        let toggle = shine(button(container(ui::icon(if self.is_playing() { ui::PAUSE } else { ui::PLAY }, 26.0, ui::transport_colors().on_accent)).center(26)).padding(7).style(ui::round).on_press(Message::Toggle), 40.0);
        let toggle = self.player_hint(toggle, if self.is_playing() { "Пауза" } else { "Воспроизведение" }, &["Пробел","K"]);
        let mode = |icon, on: bool, message, label, slot| self.player_hint(glow(button(ui::icon(icon, 22.0, if on { ui::c().accent } else { ui::c().muted })).padding(8).style(ui::ghost).on_press(message), 20.0), label, &[slot]);
        let (zone, _) = self.bar_layout();

        let names = |size: f32, alpha: f32| -> Element<'_, Message> {
            if self.starting {
                text("Загрузка…").size(size).color(ui::c().muted.scale_alpha(alpha)).wrapping(Wrapping::None).into()
            } else if track.artist_list.len() > 1 {
                let label = fit(&track.artists).size(size).color(ui::c().muted.scale_alpha(alpha)).marquee();
                hint(button(label).padding(0).style(ui::bare).on_press(Message::ArtistPicker(track.clone())), "Исполнители")
            } else if track.artist_list.is_empty() {
                fit(&track.artists).size(size).color(ui::c().muted.scale_alpha(alpha)).marquee().into()
            } else {
                artist_links(&track.artist_list, size, ui::font(), ui::c().muted.scale_alpha(alpha)).into()
            }
        };
        // Насколько название и громкость уже переехали в верхнюю строку: всё движется вместе с ней.
        let shown = anim::ease_out(self.bar_top);
        let cover = self.player_hint(button(self.cover(track, BAR_COVER)).padding(0).style(ui::ghost).on_press(Message::FullToggle), OPEN_PLAYER_HINT, &["W"]);
        let mut about = row![cover].spacing(12).align_y(Alignment::Center);
        if shown < 1.0 {
            // Пока строка сверху выезжает, название внизу сужается и гаснет, а не исчезает разом.
            let stay = 1.0 - shown;
            let room = (zone - BAR_COVER - 12.0 - 2.0 * (LIKE + 12.0)).max(0.0);
            let width = if shown > 0.0 { Length::Fixed(room * stay) } else { Length::Fill };
            about = about.push(column![track_title(track, self.actual_replacement(track), 16.0, ui::font_medium(), ui::c().strong.scale_alpha(stay), true), names(14.0, stay)].spacing(3).width(width).clip(true));
        }
        about = about.push(self.like_button(track, 22.0)).push(self.more_button(track, 20.0));
        let about = mouse_area(container(about).width(zone).clip(true)).on_right_press(Message::MenuOpen(track.clone()));

        let mut buttons = row![].spacing(BAR_GAP).align_y(Alignment::Center);
        // У выпусков и книг вместо перемешивания и повтора — шаг на 15 секунд, как в оригинале.
        let jump = |icon, step: f32| {
            let face = stack![ui::icon(icon, 26.0, ui::c().muted), container(text("15").size(8).font(ui::font_medium()).color(ui::c().muted)).center(26.0).padding(Padding::ZERO.top(3))];
            hint(glow(button(face).padding(6).style(ui::ghost).on_press(Message::SeekBy(step)), 20.0), if step < 0.0 { "Назад на 15 секунд" } else { "Вперед на 15 секунд" })
        };
        if track.remember {
            buttons = buttons.push(jump(ui::REPLAY, -PODCAST_STEP));
        } else {
            buttons = buttons.push(mode(ui::SHUFFLE, self.active_shuffle(), Message::ShuffleToggle, "В случайном порядке","S"));
        }
        buttons = buttons.push(side(ui::PREVIOUS, Message::Previous, "Предыдущая песня","P")).push(toggle).push(side(ui::NEXT, Message::Next, "Следующая песня","N"));
        if track.remember {
            buttons = buttons.push(jump(ui::FORWARD, PODCAST_STEP));
        } else {
            let icon = if self.active_repeat() == Repeat::One { ui::REPEAT_ONE } else { ui::REPEAT };
            buttons = buttons.push(mode(icon, self.active_repeat() != Repeat::Off, Message::RepeatNext, repeat_hint(self.active_repeat()),"R"));
        }

        let has_lyrics = self.has_lyrics(track);
        let lyrics = if has_lyrics { BAR_TOOL + 6.0 } else { 0.0 };
        let speed = if track.remember || self.speed_control { SPEED_TOOL + 8.0 } else { 0.0 };
        let tools = lyrics + speed + 2.0 * BAR_TOOL + 6.0;
        let slider_room = (zone - tools - BAR_VOLUME_ICON - 14.0).clamp(BAR_SLIDER_MIN, BAR_SLIDER_MAX);
        let mut right = row![self.bar_tools(22.0, has_lyrics)].spacing(8).align_y(Alignment::Center);
        // В узком окне скорость и громкость уезжают наверх вместе с названием: внизу им не
        // хватает места.
        if shown < 1.0 {
            if let Some(speed) = self.speed_tool(22.0) {
                right = right.push(container(speed).width(SPEED_TOOL * (1.0 - shown)).clip(true));
            }
            let volume = container(self.view_volume(24.0, Some(slider_room))).width((BAR_VOLUME_ICON + 6.0 + slider_room) * (1.0 - shown)).clip(true);
            right = right.push(volume);
        }

        let controls = row![about, container(buttons).center_x(Length::Fill), container(right).align_right(zone)].spacing(16).align_y(Alignment::Center);

        // Строка сверху выезжает плавно и обрезается по краю окна: название слева, громкость справа.
        let top: Element<'_, Message> = if self.bar_top > 0.0 {
            let about = row![
                track_title(track, self.actual_replacement(track), BAR_TOP_SIZE, ui::font_medium(), ui::c().strong.scale_alpha(shown), true),
                text("·").size(BAR_TOP_SIZE).color(ui::c().muted.scale_alpha(shown)),
                names(BAR_TOP_SIZE, shown),
            ]
            .spacing(6)
            .align_y(Alignment::Center);
            let volume = container(self.view_volume(BAR_TOP_VOLUME_ICON, Some(BAR_TOP_SLIDER))).width((BAR_TOP_VOLUME_ICON + 14.0 + BAR_TOP_SLIDER) * shown).clip(true);
            let mut line = row![container(about).width(Length::Fill).clip(true)].spacing(12).align_y(Alignment::Center);
            if let Some(speed) = self.speed_tool(20.0) {
                line = line.push(container(speed).width(SPEED_TOOL * shown).clip(true));
            }
            let line = line.push(volume);
            mouse_area(container(line).width(Length::Fill).height(BAR_TOP_LINE * shown).padding([0, 8]).clip(true).align_y(Alignment::Center)).on_right_press(Message::MenuOpen(track.clone())).into()
        } else {
            Space::new().height(0).into()
        };
        let bar = container(column![
            top,
            container(row![
                self.seek_line(track, Length::Fill), self.stream_controls(track, true),
            ].spacing(10).align_y(Alignment::Center)).padding([0, 10]).height(TRACK_SEEK_HEIGHT),
            container(controls).padding([0, 8]).center_y(BAR_HEIGHT - 4.0).width(Length::Fill),
        ])
        .padding(Padding::ZERO.top(4))
        .width(Length::Fill)
        .style(ui::player);
        if !self.volume_wheel {
            return Some(bar.into());
        }
        // Как у Tune Client: колесо над плеером меняет громкость.
        Some(
            mouse_area(bar)
                .on_scroll(|delta| {
                    let y = match delta {
                        mouse::ScrollDelta::Lines { y, .. } => y,
                        mouse::ScrollDelta::Pixels { y, .. } => y / WHEEL_PIXELS,
                    };
                    Message::VolumeWheel(y)
                })
                .into(),
        )
    }
}

/// Всплывающая панель у курсора. Не выходит за край окна.
fn popup<'a>(content: Element<'a, Message>, x: f32, y: f32, width: f32, height: f32, alpha: f32, live: bool) -> Element<'a, Message> {
    let (window_width, window_height) = *WINDOW.lock().unwrap();
    let placed_x = x.min(window_width - width - 8.0).max(8.0);
    let placed_y = y.min(window_height - height - 24.0).max(8.0);
    // Меню раскрывается от точки клика: снизу вверх, если не поместилось вниз.
    let origin_x = if placed_x < x { 1.0 } else { 0.0 };
    let origin_y = if placed_y < y { 1.0 } else { 0.0 };
    let body = container(content).width(width).padding(8).style(ui::popover_faded(alpha));
    container(reveal(anim::block(body)).scale(0.92 + 0.08 * alpha, origin_x, origin_y).inert(!live))
        .width(Length::Fill)
        .height(Length::Fill)
        .padding(Padding::new(0.0).left(placed_x).top(placed_y))
        .into()
}

/// Окно, которое стоит нижним краем на `bottom` и раскрывается снизу вверх.
fn popup_above<'a>(content: Element<'a, Message>, x: f32, bottom: f32, width: f32, alpha: f32, live: bool) -> Element<'a, Message> {
    let (window_width, window_height) = *WINDOW.lock().unwrap();
    let placed_x = x.min(window_width - width - 8.0).max(8.0);
    let origin_x = if placed_x < x { 1.0 } else { 0.0 };
    let body = container(content).width(width).padding(8).style(ui::popover_faded(alpha));
    container(reveal(anim::block(body)).scale(0.92 + 0.08 * alpha, origin_x, 1.0).inert(!live))
        .width(Length::Fill)
        .height(Length::Fill)
        .align_y(Alignment::End)
        .padding(Padding::new(0.0).left(placed_x).bottom((window_height - bottom).max(8.0)).top(8.0))
        .into()
}

/// Куда встанет трек, взятый с места `from`, если отпустить его над строкой `at` (выше или
/// ниже её середины). `None` — трек остаётся на месте.
fn drop_index(from: usize, at: usize, below: bool) -> Option<usize> {
    let slot = at + usize::from(below);
    let to = if slot > from { slot - 1 } else { slot };
    (to != from).then_some(to)
}

/// Страница из блоков: главная и книги с подкастами устроены одинаково.
fn is_landing(section: Section) -> bool {
    matches!(section, Section::Home | Section::Books | Section::Kids | Section::Landing)
}

/// Номер страницы из блоков для запоминания её вкладки.
fn landing_index(section: Section) -> usize {
    match section {
        Section::Books => 1,
        Section::Kids => 2,
        Section::Landing => 3,
        _ => 0,
    }
}

/// A paused player stays active. Opening the existing deck must not rebuild its queue.
fn opens_current(active: bool, current: Option<&Track>, selected: Option<&Track>) -> bool {
    active && current.zip(selected).is_some_and(|(a,b)| !a.id.is_empty() && a.id == b.id)
}

/// Скелет страницы из блоков у Яндекса.
fn landing_skeleton(section: Section) -> &'static str {
    match section {
        Section::Books => "non_music",
        Section::Kids => "kids",
        _ => "main",
    }
}

/// Заголовок страницы из блоков.
fn landing_title(section: Section) -> &'static str {
    match section {
        Section::Home => "Для вас",
        Section::Books => "Книги и подкасты",
        Section::Kids => "Детям",
        _ => "Главная",
    }
}

/// Ошибка словами для человека. Внутренний текст с кодами и сообщениями системы
/// остаётся в журнале, а на экране — что случилось и что делать.
fn human_error(error: &str) -> String {
    if error.as_bytes().windows(b"asis-library".len()).any(|s| s.eq_ignore_ascii_case(b"asis-library")) {
        return "Не удалось загрузить запись. Проверьте подключение и попробуйте ещё раз.".to_owned();
    }
    const OFFLINE: &str = "Нет связи с Яндексом. Проверьте подключение к интернету";
    if api::network_error(error) {
        return OFFLINE.to_string();
    }
    match error.strip_prefix("Яндекс ответил ") {
        Some(code) if code.starts_with('5') => "Яндекс сейчас не отвечает. Попробуйте чуть позже".to_string(),
        Some(_) => "Яндекс не смог выполнить запрос. Попробуйте ещё раз".to_string(),
        None => error.to_string(),
    }
}

/// Подпись волны, запущенной от трека, альбома, исполнителя или плейлиста.
fn wave_label(seed: &str, name: &str) -> String {
    let kind = match seed.split(':').next() {
        Some("track") => "Моя волна по треку",
        Some("album") => "Моя волна по альбому",
        Some("artist") => "Моя волна по артисту",
        Some("playlist") => "Моя волна по плейлисту",
        _ => "Моя волна",
    };
    format!("{kind} · {name}")
}

/// Длинное название обрезается, чтобы не вылезать за край.
fn clipped(text: &str, limit: usize) -> String {
    if text.chars().count() <= limit {
        return text.to_string();
    }
    format!("{}…", text.chars().take(limit - 1).collect::<String>().trim_end())
}

/// Отпечаток очереди: менялась ли она с прошлой записи.
fn queue_key(tracks: &[Track], title: &str, ranks: Option<&[usize]>) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    title.hash(&mut hasher);
    ranks.hash(&mut hasher);
    tracks.iter().for_each(|track| track.id.hash(&mut hasher));
    hasher.finish()
}

// Title badges describe the edition in ASIS. Never send these display flags
// back as catalogue metadata, or use them to change a recommendation filter.
fn title_badges(track: &Track, active_replacement: bool) -> (bool, bool) {
    let custom = track.ugc || personal_song::is_local(&track.id) || uncensor::attached_audio(&track.id)
        || library::matches_edition(&track.id, track.album.as_deref());
    edition_badges(track.explicit, custom, active_replacement)
}

fn edition_badges(explicit: bool, custom: bool, active_replacement: bool) -> (bool, bool) {
    let unlocked = custom || active_replacement;
    (explicit || unlocked, unlocked)
}

#[test]
fn title_edition_flags_do_not_change_catalogue_metadata() {
    assert_eq!(edition_badges(false, false, false), (false, false));
    assert_eq!(edition_badges(true, false, false), (true, false));
    assert_eq!(edition_badges(false, true, false), (true, true));
    assert_eq!(edition_badges(false, false, true), (true, true));
    assert_eq!(edition_badges(true, true, true), (true, true));
}

/// Название трека. Есть альбом — ведёт к нему.
/// Название трека: не влезет — многоточие и полный текст в подсказке, а у играющего
/// (`marquee`) бегущая строка при наведении.
fn track_title<'a>(track: &'a Track, open:bool, size: f32, font: iced::Font, color: iced::Color, marquee: bool) -> Element<'a, Message> {
    let (explicit, open) = title_badges(track, open);
    let plus = if track.plus_only && !ui::HAS_PLUS.load(Ordering::Relaxed) { PLUS_RESERVE } else { 0.0 };

    let tune_cat = uncensor::is_catalog_track(&track.id);
    let label = fit(&track.title).size(size).font(font).reserve(if explicit { EXPLICIT_RESERVE } else { 0.0 } + if open { EXPLICIT_RESERVE } else { 0.0 } + if tune_cat { EXPLICIT_RESERVE } else { 0.0 } + plus);
    let label = if marquee { label.marquee() } else { label };
    let title: Element<'a, Message> = if track.album.is_some() {
        hover_line(label, color, if color == ui::c().accent { ui::c().strong } else { ui::c().accent }, Message::OpenAlbum(track.clone())).into()
    } else {
        label.color(color).into()
    };
    let plus = track.plus_only && !ui::HAS_PLUS.load(Ordering::Relaxed);
    if !explicit && !plus && !open && !tune_cat {
        return title;
    }
    let mut line = row![title].spacing(6).align_y(Alignment::Center);
    if explicit {
        line = line.push(container(text("E").size(11).font(ui::font_medium()).color(ui::c().strong)).center(16).style(ui::explicit));
    }
    if open {
        line = line.push(hint(container(ui::icon(ui::UNLOCKED, 12.0, ui::c().strong)).center(16).style(ui::explicit), "Добавленная запись"));
    }
    if tune_cat {
        line = line.push(hint(container(text("T").size(11).font(ui::font_medium()).color(ui::c().strong)).center(16).style(ui::explicit), "Каталог Tune"));
    }
    if plus {
        line = line.push(hint(container(text("Плюс").size(11).font(ui::font_medium())).padding([1, 6]).style(ui::plus), "Целиком — с Плюсом"));
    }
    line.into()
}

/// Страницы, которые возвращаются на прежнее место. У текста песни, очереди и волны своя прокрутка.
/// Раздел по пути из адреса страницы оригинала.
fn page_section(page: &str) -> Section {
    match page {
        "search" => Section::Search,
        "non-music" => Section::Books,
        "kids" => Section::Kids,
        "collection" => Section::Collection,
        "collection/albums" => Section::Albums,
        "collection/artists" => Section::Artists,
        "collection/playlists" => Section::Playlists,
        "collection/dislikes" => Section::Dislikes,
        "collection/clips" | "video" => Section::Clips,
        // Остальных разделов коллекции здесь пока нет: открывается она сама.
        page if page.starts_with("collection") => Section::Collection,
        _ => Section::Home,
    }
}

#[cfg(windows)]
fn trim_working_set() {
    use windows_sys::Win32::System::Threading::GetCurrentProcess;
    extern "system" {
        fn SetProcessWorkingSetSize(hProcess: *mut std::ffi::c_void, dwMinimumWorkingSetSize: usize, dwMaximumWorkingSetSize: usize) -> i32;
    }
    // SAFETY: текущий процесс, `usize::MAX` просит Windows выгрузить неактивные страницы в файл подкачки.
    unsafe { SetProcessWorkingSetSize(GetCurrentProcess(), usize::MAX, usize::MAX) };
}

#[cfg(windows)]
fn hide_window(hwnd: isize) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{ShowWindow, SW_HIDE};
    // SAFETY: своё окно; вернёт его клик по значку в трее.
    unsafe { ShowWindow(hwnd as windows_sys::Win32::Foundation::HWND, SW_HIDE) };
    caption::set_visible(false);
    #[cfg(windows)]
    trim_working_set();
}

/// Флаг автозапуска: Tune стартует спрятанным в трей.
const MINIMIZED_FLAG: &str = "--minimized";
/// Перезапуск: новая копия ждёт, пока старая с этим номером процесса закроется.
const RESTART_FLAG: &str = "--asis-restart=";
const AUTOSTART_NAME: &str = "ASIS";

/// Автозапуск с Windows, как у Tune Client: значение в HKCU\…\Run.
#[cfg(windows)]
fn set_autostart(on: bool) -> Result<(), String> {
    use windows_sys::Win32::System::Registry::{RegDeleteKeyValueW, RegSetKeyValueW, HKEY_CURRENT_USER, REG_SZ};
    let wide = |text: &str| text.encode_utf16().chain([0]).collect::<Vec<u16>>();
    let key = wide("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
    let name = wide(AUTOSTART_NAME);
    if !on {
        // SAFETY: строки оканчиваются нулём. Значения могло и не быть — это не ошибка.
        unsafe { RegDeleteKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr()) };
        return Ok(());
    }
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let value = wide(&format!("\"{}\" {MINIMIZED_FLAG}", exe.display()));
    // SAFETY: строки оканчиваются нулём, длина значения — в байтах вместе с нулём.
    let status = unsafe { RegSetKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr(), REG_SZ, value.as_ptr().cast(), (value.len() * 2) as u32) };
    if status == 0 { Ok(()) } else { Err("Не удалось включить автозапуск".to_string()) }
}

/// Зовёт деинсталлятор перед удалением файлов: `yandexmusic://` возвращается прежнему
/// обработчику, свой протокол и автозапуск убираются. Настройки и скачанное остаются.
fn uninstall() {
    if let Err(e) = protocol::set_yandex(false) {
        api::log(&e);
    }
    protocol::remove_own();
    let _ = set_autostart(false);
}

/// Новая копия Tune с теми же ключами; эта после вызова закрывается.
/// Чем рисуется окно в этом запуске: настройка меняется сразу, а отрисовка — после перезапуска.
static RENDER_STARTED: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(0);

fn render_started() -> settings::Render {
    settings::Render::ALL[RENDER_STARTED.load(Ordering::Relaxed) as usize % settings::Render::ALL.len()]
}

fn restart() {
    let Ok(exe) = std::env::current_exe() else { return };
    let mut args: Vec<String> = std::env::args().skip(1).filter(|arg| !arg.starts_with(RESTART_FLAG) && arg != MINIMIZED_FLAG).collect();
    args.push(format!("{RESTART_FLAG}{}", std::process::id()));
    if let Err(e) = std::process::Command::new(exe).args(args).spawn() {
        api::log(&format!("перезапуск: {e}"));
    }
}

/// Ждёт, пока закроется прежняя копия, — иначе новая отдала бы запуск ей.
#[cfg(windows)]
fn wait_for_exit(pid: u32) {
    use windows_sys::Win32::Foundation::CloseHandle;
    use windows_sys::Win32::System::Threading::{OpenProcess, WaitForSingleObject, PROCESS_SYNCHRONIZE};
    // SAFETY: только ожидание чужого процесса, дескриптор закрывается здесь же.
    unsafe {
        let process = OpenProcess(PROCESS_SYNCHRONIZE, 0, pid);
        if !process.is_null() {
            WaitForSingleObject(process, 10_000);
            CloseHandle(process);
        }
    }
}

/// Окно выходит вперёд, даже если было свёрнуто или спрятано в трей.
#[cfg(windows)]
fn show_window(hwnd: isize) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{IsIconic, IsWindowVisible, SetForegroundWindow, ShowWindow, SW_RESTORE};
    let hwnd = hwnd as windows_sys::Win32::Foundation::HWND;
    unsafe {
        if IsWindowVisible(hwnd) == 0 {
            // Развёрнутое до трея окно и возвращается развёрнутым.
            crate::placement::show(hwnd as isize);
        }
        if IsIconic(hwnd) != 0 {
            ShowWindow(hwnd, SW_RESTORE);
        }
        SetForegroundWindow(hwnd);
    }
    caption::set_visible(true);
}

/// Множитель громкости, который приводит трек к `LOUDNESS_TARGET` по его R128.
/// Как на телефоне, тихие мастера не усиливаем, громкие ослабляем максимум на 12 дБ.
fn loudness_gain((integrated, peak): (f32, f32)) -> f32 {
    if !integrated.is_finite() { return 1.0; }
    let headroom = if peak.is_finite() { LOUDNESS_PEAK - peak } else { 0.0 };
    let db = (LOUDNESS_TARGET - integrated).min(headroom).clamp(-12.0, 0.0);
    10f32.powf(db / 20.0)
}

/// Сбой трека, после которого музыка идёт дальше, как в оригинале: Яндекс ответил 4xx на
/// сам трек (кроме входа и «слишком часто»), файла нет или его не прочитать. Сеть и 5xx — нет.
fn skippable(error: &str) -> bool {
    let status = ["ответил ", "http status: "].iter().find_map(|mark| {
        let at = error.find(mark)? + mark.len();
        error.get(at..at + 3)?.parse::<u16>().ok()
    });
    match status {
        Some(code) => (400..500).contains(&code) && code != 401 && code != 429,
        None => error.starts_with("Не удалось прочитать файл трека") || error == "Яндекс не дал файл трека",
    }
}

/// Волна-сет из блока «Свели в AI-сет»: её зёрна `mix-by-mood:…`, `mix-by-genre:…`. В оригинале
/// это волна типа `MIX`: треки сводятся по точкам `mixFade` и начинаются с их начала.
fn is_mix(seeds: &[String]) -> bool {
    seeds.iter().any(|seed| seed.starts_with("mix-"))
}

fn remembers_scroll(section: Section) -> bool {
    !matches!(section, Section::Lyrics | Section::Queue | Section::Wave)
}

/// Строка истории.
enum HistoryRow {
    /// Заголовок дня и заголовок «откуда слушали» — номер блока.
    Day(usize),
    Head(usize),
    /// Трек — номер в общем списке истории.
    Track(usize),
}

struct HistoryLine {
    row: HistoryRow,
    height: f32,
    bottom: f32,
}

fn history_index(blocks: &[api::HistoryBlock]) -> Vec<HistoryLine> {
    let mut rows = Vec::new();
    let mut bottom = 0.0;
    let mut push = |row, height| {
        bottom += height;
        rows.push(HistoryLine { row, height, bottom });
    };
    for (at, block) in blocks.iter().enumerate() {
        if at == 0 || blocks[at - 1].date != block.date {
            push(HistoryRow::Day(at), HISTORY_DAY);
        }
        push(HistoryRow::Head(at), HISTORY_HEAD);
        for index in block.tracks.clone() {
            push(HistoryRow::Track(index), ROW);
        }
    }
    rows
}

fn history_range(rows: &[HistoryLine], offset: f32, height: f32) -> (Range<usize>, f32, f32) {
    let margin = ROW_MARGIN as f32 * ROW;
    let first = rows.partition_point(|line| line.bottom <= offset - margin);
    let end = rows.partition_point(|line| line.bottom - line.height < offset + height + margin);
    let boundary = |n: usize| if n == 0 { 0.0 } else { rows[n - 1].bottom };
    (first..end, boundary(first), boundary(rows.len()) - boundary(end))
}

/// Сегодняшняя дата на компьютере: год, месяц, день.
#[cfg(windows)]
fn local_today() -> (i32, u32, u32) {
    use windows_sys::Win32::System::SystemInformation::GetLocalTime;
    // SAFETY: функция только заполняет переданную структуру.
    let now = unsafe {
        let mut now = std::mem::zeroed();
        GetLocalTime(&mut now);
        now
    };
    (now.wYear as i32, now.wMonth as u32, now.wDay as u32)
}

/// Номер дня от начала эпохи: так считается разница в днях между датами.
fn day_number(year: i32, month: u32, day: u32) -> i64 {
    let year = if month <= 2 { year - 1 } else { year } as i64;
    let era = year.div_euclid(400);
    let in_era = year - era * 400;
    let month = month as i64;
    let in_year = (153 * (if month > 2 { month - 3 } else { month + 9 }) + 2) / 5 + day as i64 - 1;
    era * 146097 + in_era * 365 + in_era / 4 - in_era / 100 + in_year
}

/// «Сегодня», «Вчера», «1 ноября», а для прошлых лет — «1 ноября 2025».
/// Строка под названием плейлиста, как в оригинале.
fn updated_text(updated: &api::Updated, today: (i32, u32, u32)) -> String {
    let when = match history_day(&updated.date, today).as_str() {
        "Сегодня" => "сегодня".to_string(),
        "Вчера" => "вчера".to_string(),
        day => day.to_string(),
    };
    match &updated.by {
        api::UpdatedBy::MadeFor(whom) if whom.is_empty() => format!("Собран {when}"),
        api::UpdatedBy::MadeFor(whom) => format!("Собран для {whom} {when}"),
        api::UpdatedBy::Owner { name, .. } if name.is_empty() => format!("Плейлист обновлён {when}"),
        api::UpdatedBy::Owner { name, female } => format!("{name} {} плейлист {when}", if *female { "обновила" } else { "обновил" }),
    }
}

fn history_day(date: &str, today: (i32, u32, u32)) -> String {
    const MONTHS: [&str; 12] = ["января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря"];
    let mut parts = date.split('-').map(|part| part.parse::<u32>().ok());
    let (Some(Some(year)), Some(Some(month)), Some(Some(day))) = (parts.next(), parts.next(), parts.next()) else { return date.to_string() };
    let Some(name) = month.checked_sub(1).and_then(|at| MONTHS.get(at as usize)) else { return date.to_string() };
    match day_number(today.0, today.1, today.2) - day_number(year as i32, month, day) {
        0 => "Сегодня".to_string(),
        1 => "Вчера".to_string(),
        _ if year as i32 == today.0 => format!("{day} {name}"),
        _ => format!("{day} {name} {year}"),
    }
}

/// «1», «1,25», «1,5»: как пишет оригинал, с запятой.
fn speed_label(speed: f32) -> String {
    format!("{speed}").replace('.', ",")
}

fn home_item_key(item: &HomeItem) -> String {
    match item {
        HomeItem::Album(card) => format!("{ALBUM_COVER}{}", card.id),
        HomeItem::Artist(card) => format!("{ARTIST_COVER}{}", card.id),
        HomeItem::Playlist(list) => playlist_cover_key(list),
        HomeItem::Wave { title, .. } => format!("{WAVE_CARD}{title}"),
        HomeItem::Likes { .. } => format!("{WAVE_CARD}:likes"),
        HomeItem::Mix { tag, .. } => format!("{WAVE_CARD}:mix:{tag}"),
        HomeItem::History { .. } => format!("{WAVE_CARD}:history"),
        HomeItem::Landing { page, .. } => format!("{WAVE_CARD}:landing:{page}"),
        HomeItem::Post { id, .. } => format!("{WAVE_CARD}:post:{id}"),
    }
}

fn home_item_cover(item: &HomeItem) -> Option<String> {
    match item {
        HomeItem::Album(card) | HomeItem::Artist(card) => card.cover.clone(),
        HomeItem::Playlist(list) => list.cover.clone(),
        HomeItem::Wave { cover, .. } | HomeItem::Likes { cover, .. } | HomeItem::History { cover, .. } | HomeItem::Mix { cover, .. } | HomeItem::Landing { cover, .. } | HomeItem::Post { cover, .. } => cover.clone(),
    }
}

fn open_album(card: &Card) -> Message {
    Message::AlbumOpen(card.id.clone(), card.title.clone())
}

/// Заголовок блока со стрелкой, ведущий на полный список.
/// Сетка карточек: ширина карточки подобрана так, что ряд заполнен до края.
fn grid<'a>(cards: Vec<Element<'a, Message>>) -> Element<'a, Message> {
    iced::widget::Row::with_children(cards).spacing(CARD_GAP).wrap().into()
}

/// Подсказка у кнопки со значком: те же слова, что в оригинале, появляется над кнопкой не сразу.
fn hint<'a>(content: impl Into<Element<'a, Message>>, label: &'static str) -> Element<'a, Message> {
    let tip = container(text(label).size(13).color(ui::c().text)).padding([6, 10]).style(ui::tip);
    tooltip(content, tip, tooltip::Position::Top).gap(6).delay(HINT_DELAY).into()
}

fn back_button<'a>() -> Element<'a, Message> {
    hint(glow(button(ui::icon(ui::BACK, 24.0, ui::c().text)).padding(6).style(ui::ghost).on_press(Message::Back), 20.0), "Вернуться назад")
}

fn repeat_hint(repeat: Repeat) -> &'static str {
    match repeat {
        Repeat::Off => "Повтор",
        Repeat::One => "Повтор трека",
        _ => "Повтор списка воспроизведения",
    }
}

fn more_title<'a>(title: &'a str, press: Message) -> Element<'a, Message> {
    glow(button(row![text(title).size(24).font(ui::font_headline()).color(ui::c().text), ui::icon(ui::CHEVRON, 24.0, ui::c().muted)].spacing(6).align_y(Alignment::Center))
        .padding([4, 8])
        .style(ui::ghost)
        .on_press(press), 20.0)
        .into()
}

fn disks_word(n: usize) -> &'static str {
    match (n % 10, n % 100) {
        (1, rest) if rest != 11 => "диск",
        (2..=4, rest) if !(12..=14).contains(&rest) => "диска",
        _ => "дисков",
    }
}

fn open_artist(card: &Card) -> Message {
    Message::ArtistOpen(card.id.clone())
}

/// У разных владельцев номера плейлистов совпадают, поэтому в ключе есть и владелец.
fn playlist_cover_key(playlist: &Playlist) -> String {
    format!("{PLAYLIST_COVER}{}:{}", playlist.owner, playlist.kind)
}

// A resume seek holds the output temporarily. Only preserve a deliberate pause.
fn quality_restart(starting_paused: Option<bool>, active: bool, output_paused: bool, unhold: bool) -> Option<bool> {
    starting_paused.or_else(|| active.then_some(output_paused && !unhold))
}



/// 4733421 → «4 733 421».
fn grouped(n: u64) -> String {
    let digits = n.to_string();
    let mut out = String::new();
    for (i, digit) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(' ');
        }
        out.push(digit);
    }
    out
}

/// Слова для поиска без регистра, «ё» и знаков: «Гидропон!» и «гидропон» — одно.
fn search_words(text: &str) -> Vec<String> {
    let clean: String = text.to_lowercase().replace('ё', "е").chars().map(|c| if c.is_alphanumeric() { c } else { ' ' }).collect();
    clean.split_whitespace().map(str::to_string).collect()
}

/// Удалённые из списка FckCensor, если запомнены меньше суток назад для того же списка.
fn restored_cached(listed: &[String]) -> Option<Vec<String>> {
    let v: serde_json::Value = serde_json::from_slice(&std::fs::read(api::data_dir().join("restored.json")).ok()?).ok()?;
    let at = v["at"].as_u64()?;
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).ok()?.as_secs();
    if now.saturating_sub(at) >= RESTORED_TTL.as_secs() || v["listed"].as_u64()? != listed.len() as u64 {
        return None;
    }
    let gone: Vec<String> = v["ids"].as_array()?.iter().filter_map(|id| id.as_str().map(str::to_string)).collect();
    Some(gone.into_iter().filter(|id| listed.contains(id)).collect())
}

fn restored_store(listed: &[String], gone: &[String]) {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
    let gone: Vec<&String> = gone.iter().filter(|id| listed.contains(id)).collect();
    let value = serde_json::json!({ "at": now, "listed": listed.len(), "ids": gone });
    let _ = std::fs::write(api::data_dir().join("restored.json"), value.to_string());
}

/// Через сколько треков волны может встать следующий удалённый: от 10 до 15.
fn restored_gap() -> usize {
    10 + (random_seed() % 6) as usize
}

fn fade_marks(fade: api::Fade) -> crossfade::FadeMarks {
    crossfade::FadeMarks {
        in_start: fade.in_start,
        in_stop: fade.in_stop,
        out_start: fade.out_start,
        out_stop: fade.out_stop,
    }
}

/// Без номера страницу исполнителя придётся искать по имени.
fn artist_message(name: &str, id: &str) -> Message {
    if id.is_empty() {
        Message::ArtistByName(name.to_string())
    } else {
        Message::ArtistOpen(id.to_string())
    }
}

/// Если ID отсутствовал, нельзя вести слушателя к тёзке или первому похожему артисту.
fn pick_artist(artists: &[Card], name: &str) -> Option<String> {
    let name = name.trim().to_lowercase();
    if name.is_empty() { return None }
    let mut ids = artists.iter()
        .filter(|a| a.title.trim().to_lowercase() == name && !a.id.is_empty())
        .map(|a| &a.id);
    let first = ids.next()?;
    ids.all(|id| id == first).then(|| first.clone())
}

/// Все исполнители через запятую, каждый ведёт на свою страницу.
/// Исполнители ссылками через запятую. Кто не влез, не показывается: в конце многоточие.
fn artist_links<'a>(artists: &[(String, String)], size: f32, font: iced::Font, comma: iced::Color) -> Element<'a, Message> {
    let items = artists
        .iter()
        .enumerate()
        .map(|(index, (name, id))| {
            // Пробел после запятой — часть ссылки: так ряд режется только целыми именами.
            let label = if index + 1 < artists.len() { format!("{name}, ") } else { name.clone() };
            hover_line(text(label).size(size).font(font).wrapping(Wrapping::None), comma, ui::c().strong, artist_message(name, id)).into()
        })
        .collect();
    fit_row(items, size, font, comma).into()
}

/// Заглушка строки, пока трек не загружен.
/// Движение с плавным началом и концом: t от 0 до 1.
fn smooth_step(t: f32) -> f32 {
    t * t * (3.0 - 2.0 * t)
}

/// Подходит ли трек под поиск: по названию, исполнителям или альбому, без учёта регистра.
fn track_matches(track: &Track, filter: &str) -> bool {
    let filter = filter.trim().to_lowercase();
    [&track.title, &track.artists, &track.album_title].iter().any(|field| field.to_lowercase().contains(&filter))
}

fn skeleton_bar<'a>(width: f32, height: f32) -> iced::widget::Container<'a, Message> {
    container(Space::new()).width(width).height(height).style(ui::tile)
}

fn skeleton_round(radius: f32) -> impl Fn(&iced::Theme) -> container::Style {
    move |theme| container::Style { border: iced::border::rounded(radius), ..ui::tile(theme) }
}

fn skeleton_row<'a>() -> Element<'a, Message> {
    container(row![skeleton_bar(COVER, COVER), column![skeleton_bar(180.0, 12.0), skeleton_bar(110.0, 10.0)].spacing(8)].spacing(12).align_y(Alignment::Center))
        .width(Length::Fill)
        .height(ROW)
        .padding([8, 8])
        .into()
}

/// Рамка скелетона: обрезает лишнее по краю панели. Обычный контейнер сжал бы последние
/// строки под оставшуюся высоту, а прокручиваемая область без полосы отдаёт им полный размер.
fn skeleton_frame<'a>(content: impl Into<Element<'a, Message>>) -> Element<'a, Message> {
    let bar = iced::widget::scrollable::Scrollbar::new().width(0).scroller_width(0).margin(0);
    iced::widget::Scrollable::new(container(content).padding(Padding::ZERO.right(SCROLLBAR)).width(Length::Fill))
        .direction(iced::widget::scrollable::Direction::Vertical(bar))
        .height(Length::Fill)
        .into()
}

fn skeleton_list<'a>() -> Element<'a, Message> {
    skeleton_frame((0..SKELETON_ROWS).fold(column![], |list, _| list.push(skeleton_row())))
}

/// Те же отступы и размеры, что у настоящей карточки: обложка и две строки текста.
fn skeleton_card<'a>(side: f32) -> Element<'a, Message> {
    let line = |width, height, room| container(skeleton_bar(width, height)).center_y(room);
    container(column![skeleton_bar(side, side).style(skeleton_round(8.0)), line(130.0, 13.0, SKELETON_TITLE), line(90.0, 10.0, SKELETON_SUBTITLE)].spacing(6).width(side)).padding(CARD_PAD).into()
}

fn skeleton_cards<'a>(side: f32) -> Element<'a, Message> {
    skeleton_frame((0..SKELETON_ROWS).fold(row![].spacing(CARD_GAP), |cards, _| cards.push(skeleton_card(side))).wrap())
}

fn skeleton_home<'a>(in_row: usize, side: f32) -> Element<'a, Message> {
    skeleton_frame((0..SKELETON_BLOCKS).fold(column![].spacing(12), |blocks, _| {
        let head = container(skeleton_bar(220.0, 20.0)).center_y(SKELETON_HEAD);
        let cards = (0..in_row).fold(row![].spacing(CARD_GAP), |cards, _| cards.push(skeleton_card(side)));
        blocks.push(column![head, cards].spacing(8)).push(Space::new().height(8))
    }))
}

fn placeholder<'a>(title: &'a str, hint: Option<&'a str>) -> Element<'a, Message> {
    let mut content = column![].spacing(6).align_x(Alignment::Center);
    match hint {
        Some(hint) => content = content.push(text(title).size(24).font(ui::font_headline()).color(ui::c().text)).push(text(hint).color(ui::c().muted)),
        None => content = content.push(text(title).color(ui::c().muted)),
    }
    container(content).center(Length::Fill).into()
}

/// Окно нужно медиапанели. Обработчик идёт в потоке окна.
fn window_handle() -> Task<Message> {
    window::latest()
        .then(|id| match id {
            Some(id) => window::run(id, |w| match w.window_handle().ok()?.as_raw() {
                RawWindowHandle::Win32(handle) => Some(handle.hwnd.get()),
                _ => None,
            }),
            None => Task::done(None),
        })
        .map(Message::WindowReady)
}

/// Секунды по часам с первого вызова: для анимаций, которым нужно ровное время.
fn clock_seconds() -> f32 {
    static START: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_secs_f32()
}

/// Узкое поле для числа в настройках.
fn number_field<'a>(hint: &str, value: &str, on_input: fn(String) -> Message) -> Element<'a, Message> {
    text_input(hint, value).on_input(on_input).width(110).padding([7, 14]).size(14).style(ui::input).into()
}

/// Число из поля ввода: с запятой или точкой, можно со знаком «×».
fn parse_number(value: &str) -> Option<f32> {
    value.trim().trim_end_matches(['×', 'x', 'х']).trim().replace(',', ".").parse().ok()
}

/// Тёмная или светлая системная рамка и меню окна под тему Tune. Сам заголовок свой (`caption`).
#[cfg(windows)]
fn paint_caption(hwnd: isize) {
    use windows_sys::Win32::Graphics::Dwm::{DwmSetWindowAttribute, DWMWA_CAPTION_COLOR, DWMWA_TEXT_COLOR, DWMWA_USE_IMMERSIVE_DARK_MODE};
    // Цвет для Windows: 0x00BBGGRR.
    let colorref = |color: iced::Color| {
        let [r, g, b, _] = color.into_rgba8();
        u32::from(r) | u32::from(g) << 8 | u32::from(b) << 16
    };
    let (caption, title, dark) = (colorref(ui::c().base), colorref(ui::c().text), i32::from(!ui::is_light()));
    // SAFETY: окно наше и живо, значения передаются по ссылке на время вызова.
    unsafe {
        DwmSetWindowAttribute(hwnd as _, DWMWA_USE_IMMERSIVE_DARK_MODE as u32, std::ptr::from_ref(&dark).cast(), 4);
        DwmSetWindowAttribute(hwnd as _, DWMWA_CAPTION_COLOR as u32, std::ptr::from_ref(&caption).cast(), 4);
        DwmSetWindowAttribute(hwnd as _, DWMWA_TEXT_COLOR as u32, std::ptr::from_ref(&title).cast(), 4);
    }
}

/// Светлая ли тема Windows для приложений. Не прочиталась — тёмная.
#[cfg(windows)]
fn system_light() -> bool {
    use windows_sys::Win32::System::Registry::{RegGetValueW, HKEY_CURRENT_USER, RRF_RT_REG_DWORD};
    let wide = |text: &str| text.encode_utf16().chain([0]).collect::<Vec<u16>>();
    let (key, name) = (wide("Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"), wide("AppsUseLightTheme"));
    let (mut value, mut size) = (0u32, 4u32);
    // SAFETY: строки оканчиваются нулём, буфер под число нужного размера.
    let status = unsafe { RegGetValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr(), RRF_RT_REG_DWORD, std::ptr::null_mut(), std::ptr::from_mut(&mut value).cast(), &mut size) };
    status == 0 && value == 1
}

fn look_light(look: Look) -> bool {
    match look {
        Look::Dark => false,
        Look::Light => true,
        Look::System => system_light(),
    }
}

fn motion_allowed()->bool{
    #[cfg(windows)]
    {
        use windows_sys::Win32::UI::WindowsAndMessaging::{SystemParametersInfoW,SPI_GETCLIENTAREAANIMATION};
        let mut enabled=1i32;
        // Query the accessibility preference. This operation never changes system settings.
        unsafe {SystemParametersInfoW(SPI_GETCLIENTAREAANIMATION,0,(&mut enabled as *mut i32).cast(),0);}
        enabled!=0
    }
    #[cfg(not(windows))]
    { std::env::var("GTK_ENABLE_ANIMATIONS").as_deref()!=Ok("0") }
}

trait PipeMedia {
    fn pipe_media(self) -> Self;
}

impl PipeMedia for Subscription<Message> {
    fn pipe_media(self) -> Self {
        let back = event::listen_with(|event, status, _| match event {
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Back)) => Some(Message::Back),
            Event::Mouse(mouse::Event::ButtonReleased(mouse::Button::Left)) if DRAGGING.load(Ordering::Acquire) => Some(Message::DragEnd),
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Forward)) => Some(Message::Forward),
            Event::Mouse(mouse::Event::CursorMoved { position }) => {
                *CURSOR.lock().unwrap() = (position.x, position.y);
                None
            }
            Event::Window(window::Event::Focused) => Some(Message::WindowFocus(true)),
            Event::Window(window::Event::Unfocused) => Some(Message::WindowFocus(false)),
            Event::Window(window::Event::Resized(size)) => Some(Message::WindowSize(size)),
            Event::Window(window::Event::CloseRequested) => Some(Message::CloseWindow),
            Event::Keyboard(keyboard::Event::KeyPressed { key: keyboard::Key::Named(keyboard::key::Named::Escape), .. }) => Some(Message::MenuClose),
            // Tab переходит между полями ввода: поиском, фильтром и полем окна.
            Event::Keyboard(keyboard::Event::KeyPressed { key: keyboard::Key::Named(keyboard::key::Named::Tab), modifiers, .. }) => Some(Message::FocusMove(!modifiers.shift())),
            // Enter вне поля подтверждает открытое окно.
            Event::Keyboard(keyboard::Event::KeyPressed { key: keyboard::Key::Named(keyboard::key::Named::Enter), .. }) if status == event::Status::Ignored => Some(Message::Enter),
            // Text fields and editors capture their own keystrokes first.
            Event::Keyboard(keyboard::Event::KeyPressed { key, physical_key, modifiers, repeat, .. }) if status == event::Status::Ignored =>
                shortcuts::chord(&key,physical_key,modifiers).map(|name| Message::KeyChord(name,repeat)),
            _ => None,
        });
        Subscription::batch([self, back, Subscription::run(media::events).map(Message::Media), Subscription::run(pipe::links).map(Message::LinkFromOutside), Subscription::run(tray::events).map(Message::Tray), Subscription::run(caption::events).map(|()| Message::CaptionRefresh), Subscription::run(ynison::events).map(|()| Message::YnisonTick)])
    }
}

#[test]
fn profiles_never_expose_endpoint_ids() {
    assert_eq!(profile_text("Galaxy Buds"),"Galaxy Buds");
    for name in ["","Sound 11:22:33:44:55:66","pulse:bluez_output.AA_BB_CC_DD_EE_FF","{0.0.0.001}"]{
        assert_eq!(profile_text(name),"Bluetooth");
    }
}
#[test]
fn transparent_pixels_do_not_tint_the_theme(){
    let clear=image::Handle::from_rgba(1,1,vec![255u8,0,0,0]);
    assert!(average_color(&clear).is_none());
    let icon=image::Handle::from_rgba(2,1,vec![255u8,0,0,0,0,255,0,255]);
    assert_eq!(average_color(&icon),Some(iced::Color::from_rgb(0.,1.,0.)));
}

fn profile_text(name:&str)->String{
    let clean:String=name.chars().filter(|c|!c.is_control()).take(256).collect();
    if clean.trim().is_empty() || clean.contains("bluez_") || clean.contains("{0.0.")
        || clean.as_bytes().windows(17).any(|b|b.iter().enumerate().all(|(i,c)|
            if i%3==2 {matches!(c,b':'|b'-'|b'_')}else{c.is_ascii_hexdigit()})) {
        "Bluetooth".to_string()
    }else{clean.chars().take(64).collect()}
}

/// Цвета неотличимы на глаз: переход можно закончить.
fn same_color(a: iced::Color, b: iced::Color) -> bool {
    (a.r - b.r).abs().max((a.g - b.g).abs()).max((a.b - b.b).abs()) < 0.004
}

/// Основной цвет обложки по каждой десятой точке. Яркие точки весят больше серых:
/// простое среднее смешало бы цвета в бурый, а серая обложка и так останется серой.
fn average_color(handle: &image::Handle) -> Option<iced::Color> {
    let image::Handle::Rgba { pixels, .. } = handle else { return None };
    let (mut sum, mut weights) = ([0f32; 3], 0f32);
    for pixel in pixels.chunks_exact(4).step_by((pixels.len()/16384).max(1)) {
        if pixel[3]==0 {continue}
        let (high, low) = (pixel[..3].iter().max()?, pixel[..3].iter().min()?);
        let weight = ((high - low) as f32 / 255.0 + 0.08) * (pixel[3] as f32 / 255.);
        for (total, value) in sum.iter_mut().zip(pixel) {
            *total += *value as f32 * weight;
        }
        weights += weight;
    }
    let part = |total: f32| (total / weights / 255.0).clamp(0.0,1.0);
    (weights > 0.0).then(|| iced::Color::from_rgb(part(sum[0]), part(sum[1]), part(sum[2])))
}

/// Размытая обложка для краёв колеса волны.
fn decoded_blurred(bytes: &[u8]) -> Option<image::Handle> {
    let picture = ::image::load_from_memory(bytes).ok()?.thumbnail(120, 120).into_rgba8();
    let picture = ::image::imageops::blur(&picture, WHEEL_BLUR_SIGMA);
    let (width, height) = picture.dimensions();
    Some(image::Handle::from_rgba(width, height, picture.into_raw()))
}

/// Готовые пиксели обложки. Сжатую картинку iced распаковал бы прямо во время кадра,
/// и при смене страницы с десятком новых обложек анимация спотыкалась бы.
fn decoded(bytes: &[u8],size:&str) -> Option<image::Handle> {
    let picture=::image::load_from_memory(bytes).ok()?;
    // Local MP3 images and library artwork can ignore CDN dimensions.
    let max=match size {"100x100"=>100,"200x200"=>200,"300x300"=>300,"600x600"=>600,_=>u32::MAX};
    let picture=if picture.width().max(picture.height())>max{
        picture.thumbnail(max,max)
    }else{picture}.into_rgba8();
    let (width, height) = picture.dimensions();
    Some(image::Handle::from_rgba(width, height, picture.into_raw()))
}

/// Клавиши как в официальном клиенте. Буквы берутся по месту на клавиатуре,
/// поэтому работают и в русской раскладке.
#[cfg(test)]
fn hotkey(key: &keyboard::Key, physical: keyboard::key::Physical, modifiers: keyboard::Modifiers, repeat: bool) -> Option<Message> {
    let chord=shortcuts::chord(key,physical,modifiers)?;
    shortcuts::Keys::default().resolve(&chord,repeat)
}

/// Список для настроек: группа, действие и клавиши.
const HOTKEYS: [(&str, &[(&str, &[&str])]); 4] = [
    ("Воспроизведение", &[
        ("Пауза и продолжение", &["Пробел", "K"]),
        ("Следующий трек", &["N"]),
        ("Предыдущий трек", &["P"]),
        ("Перемотать вперёд на 5 секунд", &["→", "L"]),
        ("Перемотать назад на 5 секунд", &["←", "J"]),
        ("Режим повтора", &["R"]),
        ("Случайный порядок", &["S"]),
    ]),
    ("Громкость", &[("Громче", &["↑"]), ("Тише", &["↓"]), ("Выключить или включить звук", &["M"])]),
    ("Оценки", &[("Лайк играющему треку", &["F"]), ("Дизлайк играющему треку", &["D"])]),
    ("Окна и страницы", &[
        ("Поиск по настройкам", &["Ctrl+F"]),
        ("Развернуть или свернуть плеер", &["W"]),
        ("Предыдущая страница", &["Мышь: боковая «назад»"]),
        ("Следующая страница", &["Мышь: боковая «вперёд»"]),
        ("Закрыть меню, окно, текст песни или очередь", &["Esc"]),
        ("Подтвердить в окне", &["Enter"]),
        ("Следующее и предыдущее поле ввода", &["Tab", "Shift+Tab"]),
    ]),
];

fn keycap<'a>(label: &'a str) -> Element<'a, Message> {
    container(text(label).size(13).font(ui::font_medium()).color(ui::c().text))
        .padding([3, 9])
        .style(|_| container::Style::default().background(ui::c().text.scale_alpha(0.08)).border(iced::border::rounded(6.0).width(1.0).color(ui::c().text.scale_alpha(0.14))))
        .into()
}

fn view_hotkeys<'a>(app: &App) -> Element<'a, Message> {
    let line = || container(Space::new()).width(Length::Fill).height(1).style(|_| container::Style::default().background(ui::c().text.scale_alpha(0.06)));
    HOTKEYS
        .iter()
        .fold(column![
            row![text("Горячие клавиши").size(20).font(ui::font_medium()).color(ui::c().text).width(Length::Fill),
                 button(text("Сбросить клавиши").size(14)).style(ui::secondary).padding([7,12]).on_press(Message::ResetKeys)].align_y(Alignment::Center),
            text(if app.keys.editing.is_some() {"Нажмите букву, цифру, стрелку, пробел или F1-F24. Можно с Ctrl, Alt или Shift. Esc отменяет ввод."}
                 else {"Нажмите на клавишу, чтобы заменить её. Раскладка не влияет на управление."}).size(14).color(ui::c().muted)
        ].spacing(12), |page, (group, items)| {
            let rows = items.iter().enumerate().fold(column![], |rows, (index, (action, keys))| {
                let caps = keys.iter().enumerate().fold(row![].spacing(6).align_y(Alignment::Center), |caps, (at, key)| {
                    let caps = if at > 0 { caps.push(text("или").size(12).color(ui::c().muted)) } else { caps };
                    if shortcuts::command(key,false).is_some() {
                        let editing=app.keys.editing==Some(*key);
                        let name=if editing { "Нажмите…" } else { app.keys.label(key) };
                        caps.push(button(text(name.to_owned()).size(14)).style(ui::chip(editing))
                            .padding([6,12]).on_press(Message::EditKey(key)))
                    } else { caps.push(keycap(key)) }
                });
                let rows = if index > 0 { rows.push(line()) } else { rows };
                rows.push(app.mark(action,container(row![text(*action).color(ui::c().text).width(Length::Fill), caps].spacing(16).align_y(Alignment::Center)).padding([9, 16])))
            });
            let card = container(rows).width(Length::Fill).style(|_| container::Style::default().background(ui::c().text.scale_alpha(0.035)).border(iced::border::rounded(12.0)));
            page.push(column![text(*group).size(13).font(ui::font_medium()).color(ui::c().muted), card].spacing(6))
        })
        .into()
}

/// Переключатель. Пока значение неизвестно, он блёклый и стоит в положении «выключено».
/// Эквалайзер встаёт над трекбаром: низ окна над кнопкой, а не поверх неё.
/// Эквалайзер открывается от кнопки в трекбаре: по высоте он встаёт над трекбаром.
fn eq_place((x, y): (f32, f32)) -> (f32, f32) {
    (x, y)
}

/// Вкладка настроек: по смыслу, чтобы не листать всё одним списком.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SettingsTab {
    Main,
    Player,
    Window,
    Discord,
    Keyboard,
    Sound,
    Recommendations,
    Downloads,
    Hotkeys,
    Account,
}

impl SettingsTab {
    const ALL: [SettingsTab; 10] = [SettingsTab::Main, SettingsTab::Player, SettingsTab::Sound, SettingsTab::Window, SettingsTab::Discord, SettingsTab::Keyboard, SettingsTab::Recommendations, SettingsTab::Downloads, SettingsTab::Hotkeys, SettingsTab::Account];

    fn label(self) -> &'static str {
        match self {
            SettingsTab::Main => "Основные",
            SettingsTab::Player => "Плеер",
            SettingsTab::Window => "Окно",
            SettingsTab::Discord => "Discord",
            SettingsTab::Keyboard => "Подсветка",
            SettingsTab::Sound => "Звук",
            SettingsTab::Recommendations => "Рекомендации",
            SettingsTab::Downloads => "Скачанное",
            SettingsTab::Hotkeys => "Горячие клавиши",
            SettingsTab::Account => "Аккаунт",
        }
    }
}

/// Пресет эквалайзера в выпадающем списке.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Preset(usize);

/// Сезон подкаста в списке выбора; `None` — все сезоны.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Season(Option<usize>);

impl std::fmt::Display for Season {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self.0 {
            Some(season) => write!(f, "Сезон {}", season + 1),
            None => f.write_str("Все сезоны"),
        }
    }
}

impl std::fmt::Display for Preset {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(equalizer::PRESETS[self.0].0)
    }
}

fn view_switch<'a>(state: Option<bool>) -> Element<'a, Message> {
    let on = state == Some(true);
    let (back, front) = if on { (ui::c().accent, ui::c().on_accent) } else { (ui::c().control, ui::c().muted) };
    let alpha = if state.is_some() { 1.0 } else { 0.4 };
    let knob = container(Space::new()).width(18).height(18).style(move |_| container::Style::default().background(front.scale_alpha(alpha)).border(iced::border::rounded(9.0)));
    container(knob)
        .width(40)
        .height(22)
        .padding(2)
        .align_x(if on { Alignment::End } else { Alignment::Start })
        .style(move |_| container::Style::default().background(back.scale_alpha(alpha)).border(iced::border::rounded(11.0)))
        .into()
}

/// Запускает окно входа отдельным процессом и ждёт, пока его закроют.
#[cfg(target_os="linux")]
fn login_window()->bool { login::child() }
#[cfg(windows)]
fn login_window() -> bool {
    std::env::current_exe()
        .and_then(|exe| std::process::Command::new(exe).arg("--login").status())
        .is_ok_and(|status| status.success())
}

/// Страницы, которым нужен аккаунт: открытые до его прихода, они пустые.
fn account_page(section: Section) -> bool {
    matches!(section, Section::Collection | Section::Likes | Section::Playlists | Section::Albums | Section::Artists | Section::Dislikes | Section::History | Section::Clips)
}

fn load_account(token: String) -> Task<Message> {
    Task::perform(
        background(move || {
            // Для проверки: аккаунт приходит позже, чем открывается страница.
            if let Some(ms) = std::env::var("TUNE_SLOW_ACCOUNT").ok().and_then(|ms| ms.parse().ok()) {
                std::thread::sleep(Duration::from_millis(ms));
            }
            let profile = api::profile(&token)?;
            if let Err(e) = api::sync_pull(&profile.uid, &token) {
                api::log(&format!("Tune Sync запуск: {e}"));
            }
            let ids = api::liked_ids(&profile.uid, &token)?;
            let disliked = api::disliked_ids(&profile.uid, &token)?;
            Ok((profile, ids, disliked))
        }),
        Message::Account,
    )
}

/// «03:25», а у выпусков и глав длиннее часа — «1:47:20».
fn clock(d: Duration) -> String {
    let s = d.as_secs();
    if s >= 3600 {
        return format!("{}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60);
    }
    format!("{:02}:{:02}", s / 60, s % 60)
}

/// Слово в нужном числе: один выпуск, два выпуска, пять выпусков.
fn plural(n: usize, forms: [&'static str; 3]) -> &'static str {
    match (n % 10, n % 100) {
        (_, 11..=14) => forms[2],
        (1, _) => forms[0],
        (2..=4, _) => forms[1],
        _ => forms[2],
    }
}

fn tracks_word(n: usize) -> &'static str {
    match (n % 10, n % 100) {
        (_, 11..=14) => "треков",
        (1, _) => "трек",
        (2..=4, _) => "трека",
        _ => "треков",
    }
}

const WAVE_CARD_GAP: f32 = 11.0;

fn wave_placeholder(side: f32, radius: f32, alpha: f32) -> Element<'static, Message> {
    let accent = ui::c().accent;
    let dark = iced::Color::from_rgb(0.04 + accent.r * 0.22, 0.03 + accent.g * 0.22, 0.07 + accent.b * 0.22);
    let gradient = iced::gradient::Linear::new(iced::Radians(2.4))
        .add_stop(0.0, accent.scale_alpha(alpha)).add_stop(1.0, dark.scale_alpha(alpha));
    container(ui::icon(ui::WAVE, side * 0.50, iced::Color::WHITE.scale_alpha(alpha * 0.94)))
        .center(side).style(move |_| container::Style::default()
            .background(iced::Background::Gradient(gradient.into())).border(iced::border::rounded(radius))).into()
}

fn home_wheel_size(height: f32) -> (f32, f32) {
    // Уведомления и офлайн-плашка уменьшают доступную высоту даже при том же размере окна.
    let spare = if height < 254.0 { 166.0 } else if height < 280.0 { 194.0 } else { 216.0 };
    let diameter = (height - spare).clamp(36.0, wheel::FRONT);
    let center = 63.0 + diameter / 2.0 + (height - spare - diameter).max(0.0) / 2.0;
    (center, diameter)
}

#[test]
fn wheel_reserves_header_caption_and_action_on_short_desktops() {
    for height in [232.0, 254.0, 280.0, 302.0, 400.0, 620.0, 1024.0] {
        let (center, diameter) = home_wheel_size(height);
        assert!(center - diameter / 2.0 >= 60.0);
        let caption = if height < 254.0 { 25.0 } else if height < 280.0 { 50.0 } else if height < 440.0 { 71.0 } else { 79.0 };
        assert!(center + diameter / 2.0 + 14.0 + caption + 15.0 + 40.0 <= height);
    }
}

static PRESENTATION: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

fn main() -> iced::Result {
    #[cfg(target_os="linux")]
    if linux::startup() { return Ok(()); }
    let mut args: Vec<String> = std::env::args().collect();
    PRESENTATION.store(args.get(1).is_some_and(|s| s == "--presentation"), Ordering::Relaxed);
    if args.iter().skip(1).any(|s| s.starts_with("--smoke") || s == "--api") { return Ok(()); }
    if let [_, flag, pid_str] = args.as_slice() {
        if flag == "--keyboard-watchdog" {
            if let Ok(pid) = pid_str.parse::<u32>() {
                #[cfg(windows)]
                keylight::run_watchdog(pid);
            }
            return Ok(());
        }
    }
    // Перезапуск из трея: прежняя копия ещё закрывается.
    if let Some(pid) = args.iter().find_map(|arg| arg.strip_prefix(RESTART_FLAG)?.parse().ok()) {
        wait_for_exit(pid);
        if update::stable_enabled(){let _=update::stable_copy();}
    }
    let minimized = args.iter().any(|arg| arg == MINIMIZED_FLAG);
    args.retain(|arg| !arg.starts_with(RESTART_FLAG) && arg != MINIMIZED_FLAG);
    if args.get(1).is_some_and(|flag| flag == "--login") {
        login::run();
    }
    if args.get(1).is_some_and(|flag| flag == "--uninstall") {
        uninstall();
        return Ok(());
    }
    // Список «Без цензуры» с диска — до первого ответа Яндекса, в том числе для проверок.
    uncensor::start();
    library::start();
    // Программа уже открыта: ссылка или ярлык уходят ей, второе окно не нужно.
    let forwarded = match args.as_slice() {
        [_] => pipe::forward(""),
        [_, link] if api::parse_link(link).is_some() => pipe::forward(link),
        _ => false,
    };
    if forwarded {
        return Ok(());
    }
    let prev_hook = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        keylight::restore_from_backup();
        prev_hook(info);
    }));
    let start_link = match args.as_slice() {
        [_, link] => api::parse_link(link),
        _ => None,
    };
    // DirectX 12 занимает меньше всего памяти из графических API. Нет видеокарты — iced сам
    // перейдёт на отрисовку процессором. На некоторых видеокартах DirectX 12 рябит или
    // рисует полосы — тогда в настройках выбирают Vulkan или процессор.
    let render = settings::load().window.render;
    #[cfg(windows)]
    let render = match args.get(1).map(String::as_str) {
        Some("--render=cpu") => settings::Render::Cpu,
        Some("--render=vulkan") => settings::Render::Vulkan,
        Some("--render=dx12") => settings::Render::Auto,
        _ => render,
    };
    RENDER_STARTED.store(render as u8, Ordering::Relaxed);
    match render {
        settings::Render::Auto => {
            if std::env::var_os("WGPU_BACKEND").is_none() {
                std::env::set_var("WGPU_BACKEND", if cfg!(windows) { "dx12" } else { "vulkan" });
            }
        }
        settings::Render::Vulkan => {
            std::env::set_var("WGPU_BACKEND", "vulkan");
            std::env::remove_var("ICED_BACKEND");
        }
        settings::Render::Cpu => std::env::set_var("ICED_BACKEND", "tiny-skia"),
    }
    let preview = match args.as_slice() {
        [_, flag, what] if flag == "--preview" => Some(match what.as_str() {
            "wave" => Preview::Wave,
            "wave-words" => Preview::WaveWords,
            "clips" => Preview::Clips,
            "concerts" => Preview::Concerts(false),
            "concerts-city" => Preview::Concerts(true),
            what if what.starts_with("concert:") => Preview::Concert(what["concert:".len()..].to_string()),
            what if what.starts_with("clip:") => Preview::Clip(what["clip:".len()..].to_string()),
            "wave-wheel" => Preview::WaveWheel,
            "vibe-promo" => Preview::VibePromo,
            "wave-wheel-half" => Preview::WaveWheelHalf,
            "home" => Preview::Home,
            "home-trends" => Preview::HomeTrends,
            "history" => Preview::History,
            "dislikes" => Preview::Dislikes,
            "dialog" => Preview::Dialog,
            "wave-seek" => Preview::WaveSeek,
            "wave-seeded" => Preview::WaveSeeded,
            "wave-tune" => Preview::WaveTune,
            "lyrics" => Preview::Lyrics,
            "lyrics-full" => Preview::LyricsFull,
            "lyrics-ext" => Preview::LyricsOf(true, 60),
            "lyrics-start" => Preview::LyricsOf(false, 1),
            "likes" => Preview::Likes,
            "likes-end" => Preview::LikesEnd,
            what if what.starts_with("likes-at:") => Preview::LikesAt(what["likes-at:".len()..].parse().unwrap_or(0.0)),
            "history-mid" => Preview::HistoryAt(0.5),
            "history-end" => Preview::HistoryAt(1.0),
            "panels" => Preview::Panels,
            "queue-jump" => Preview::QueueJump,
            "menu" => Preview::Menu,
            "track-info" => Preview::TrackInfo,
            "spoof" => Preview::Spoof,
            "uc-pick" => Preview::UcPick(Vec::new()),
            "splash" => Preview::Splash,
            "news" => Preview::News,
            "customize" => Preview::Customize,
            what if what.starts_with("uc-pick:") => Preview::UcPick(what["uc-pick:".len()..].split(',').map(str::to_string).collect()),
            what if what.starts_with("spoof-album:") => Preview::SpoofOf(uncensor::Kind::Album, what["spoof-album:".len()..].to_string()),
            what if what.starts_with("spoof-artist:") => Preview::SpoofOf(uncensor::Kind::Artist, what["spoof-artist:".len()..].to_string()),
            "account" => Preview::Account,
            "settings" => Preview::Settings(0),
            what if what.starts_with("settings:") => Preview::Settings(what["settings:".len()..].parse().unwrap_or(0)),
            "restored" => Preview::Restored,
            "logout-ask" => Preview::LogoutAsk,
            "pin-menu" => Preview::PinMenu,
            "pin-play-0" => Preview::PinPlay(0),
            "pin-play-1" => Preview::PinPlay(1),
            "pin-play-2" => Preview::PinPlay(2),
            "collection" => Preview::Collection,
            "collection-early" => Preview::CollectionEarly,
            "collection-artists" => Preview::CollectionArtists,
            "likes-chip" => Preview::LikesChip,
            "playlists" => Preview::Playlists,
            "playlist" => Preview::Playlist,
            "page-menu" => Preview::PageMenu,
            "playlist-home" => Preview::PlaylistHome,
            what if what.starts_with("filter:") => Preview::Filter(what[7..].to_string()),
            what if what.starts_with("similar-album:") => Preview::SimilarOf(Playlist::album(&what[14..], "")),
            what if what.starts_with("similar-list:") => {
                let (owner, kind) = what[13..].split_once('_').unwrap_or_default();
                Preview::SimilarOf(Playlist { source: Source::Playlist, owner: owner.to_string(), kind: kind.to_string(), title: "Плейлист".to_string(), count: 1, cover: None })
            }
            what if what.starts_with("album:") => Preview::Album(what[6..].to_string()),
            what if what.starts_with("artist:") => Preview::Artist(what[7..].to_string()),
            what if what.starts_with("landing:") => Preview::Landing(what[8..].to_string()),
            "wizard" => Preview::Wizard,
            what if what.starts_with("artist-familiar:") => Preview::ArtistFamiliar(what[16..].to_string()),
            what if what.starts_with("artist-menu:") => Preview::ArtistMenu(what[12..].to_string()),
            "disliked-artists" => Preview::DislikedArtists,
            what if what.starts_with("artist-about:") => Preview::ArtistAbout(what[13..].to_string()),
            what if what.starts_with("discography:") => Preview::Discography(what[12..].to_string()),
            what if what.starts_with("tag:") => Preview::Tag(what[4..].to_string()),
            "search-history" => Preview::SearchHistory,
            "search-tabs" => Preview::SearchTabs(1),
            "search-podcasts" => Preview::SearchIn(SearchTab::Podcasts, "история"),
            "search-books" => Preview::SearchIn(SearchTab::Books, "гарри поттер"),
            "search-waves" => Preview::SearchIn(SearchTab::Waves, "рок"),
            "speed" => Preview::Speed,
            "search-focus" => Preview::SearchFocus,
            "scroll-return" => Preview::ScrollReturn,
            "full" => Preview::Full,
            "eq-bar" => Preview::EqBar,
            "books" => Preview::Books,
            "downloads" => Preview::Downloads,
            "kids" => Preview::Kids,
            "wave-restored" => Preview::WaveRestored,
            "filter-focus" => Preview::FilterFocus,
            query => Preview::Search(query.to_string()),
        }),
        _ => None,
    };
    // Своё имя и значок в медиапанели и на панели задач — до первого окна.
    #[cfg(windows)]
    shell::identify();
    if preview.is_none() {
        #[cfg(windows)]
        shell::register();
    }
    // Bundled open fonts and local vector paths work without a second desktop client.
    ui::set_icons(std::collections::HashMap::new());
    // Для проверки вёрстки: снимки предпросмотра в узком окне.
    let width = preview.as_ref().and(std::env::var("TUNE_PREVIEW_WIDTH").ok()).and_then(|w| w.parse().ok()).unwrap_or(1280.0_f32);
    let height = preview.as_ref().and(std::env::var("TUNE_PREVIEW_HEIGHT").ok()).and_then(|h| h.parse().ok()).unwrap_or(820.0_f32);
    let prefs = settings::load().window;
    // Установщик или перенос папки меняют путь к программе: запись автозапуска обновляется.
    if prefs.autostart && preview.is_none() {
        std::thread::spawn(|| {
            if let Err(e) = set_autostart(true) {
                api::log(&format!("автозапуск: {e}"));
            }
        });
    }
    let visible = start_link.is_some() || preview.is_some() || !(minimized || prefs.start_minimized);
    // С сохранённым местом окно создаётся скрытым и показывается уже на нём, без прыжка.
    #[cfg(target_os="linux")]
    let (placed,visible) = (false,true);
    START_VISIBLE.store(visible, Ordering::Relaxed);
    #[cfg(windows)]
    let placed = preview.is_none() && placement::load().is_some();
    if preview.is_none() {
        protocol::register_own();
    }
    let mut app = iced::application(
        move || {
            let (mut app, task) = App::new(preview.clone());
            // Обрабатываем ссылку один раз, когда аккаунт готов, включая первый вход.
            app.pending_link = start_link.clone();
            (app, task)
        },
        App::update,
        App::view,
    );
    for font in [
        include_bytes!(concat!(env!("OUT_DIR"), "/text.ttf")).as_slice(),
        include_bytes!(concat!(env!("OUT_DIR"), "/strong.ttf")).as_slice(),
        include_bytes!(concat!(env!("OUT_DIR"), "/display.ttf")).as_slice(),
        include_bytes!(concat!(env!("OUT_DIR"), "/lyrics.ttf")).as_slice(),
    ] {
        app = app.font(font);
    }
    app.title(App::title)
        .theme(|_: &App| ui::theme())
        .default_font(ui::font())
        .subscription(App::subscription)
        .window(window::Settings {
            size: Size::new(width, height),
            min_size: Some(Size::new(900.0, MIN_HEIGHT)),
            visible: visible && !placed,
            icon: window::icon::from_file_data(&tray::ICON[..], None).ok(),
            exit_on_close_request: false,
            ..window::Settings::default()
        })
        .run()
}

#[cfg(test)]
mod lyrics_tests {
    use super::*;

    #[test]
    fn recent_uses_the_active_id_even_when_paused_and_ignores_titles() {
        let track = Track { id:"19".into(), title:"Track".into(), ..Track::default() };
        let same = Track { id:"19".into(), title:"Updated".into(), ..Track::default() };
        let different = Track { id:"20".into(), ..track.clone() };
        assert!(opens_current(true,Some(&track),Some(&same)));
        assert!(!opens_current(true,Some(&track),Some(&different)));
        assert!(!opens_current(false,Some(&track),Some(&track)));
        assert!(!opens_current(true,None,Some(&track)));
        assert!(!opens_current(true,Some(&Track::default()),Some(&Track::default())));
    }

    #[test]
    fn counts_disks() {
        assert_eq!(disks_word(1), "диск");
        assert_eq!(disks_word(3), "диска");
        assert_eq!(disks_word(5), "дисков");
        assert_eq!(disks_word(11), "дисков");
        assert_eq!(disks_word(22), "диска");
    }

    #[test]
    fn return_starts_and_ends_softly() {
        assert_eq!(smooth_step(0.0), 0.0);
        assert_eq!(smooth_step(1.0), 1.0);
        assert_eq!(smooth_step(0.5), 0.5);
        assert!(smooth_step(0.05) < 0.05);
    }
}

#[cfg(test)]
mod tests {
    #[cfg(windows)]
    #[test]
    fn caption_offer_has_separate_update_and_later_targets_then_locks_during_download() {
        use super::{caption, App, Message};
        use iced::advanced::{clipboard, layout, renderer::Headless, widget::Tree, Layout, Shell};
        use iced::futures::FutureExt;
        use iced::{mouse, Event, Pixels, Point, Rectangle, Size};
        let renderer = <iced::Renderer as Headless>::new(
            iced::Font::default(), Pixels(16.0), Some("tiny-skia"),
        ).now_or_never().flatten().expect("tiny-skia is synchronous");
        let size = Size::new(caption::UPDATE_WIDTH, caption::HEIGHT);
        for busy in [false, true] {
            let mut view = App::view_update_offer("2.3.1", busy.then(|| "Скачивается обновление: 20%".into()));
            let mut tree = Tree::new(&view);
            let node = view.as_widget_mut().layout(&mut tree, &renderer, &layout::Limits::new(Size::ZERO, size));
            assert_eq!(node.size(), size);
            let mut targets = [0, 0];
            for x in 0..size.width as usize {
                let cursor = mouse::Cursor::Available(Point::new(x as f32, size.height / 2.));
                let mut messages = Vec::new();
                for event in [mouse::Event::ButtonPressed(mouse::Button::Left),
                              mouse::Event::ButtonReleased(mouse::Button::Left)] {
                    view.as_widget_mut().update(&mut tree, &Event::Mouse(event), Layout::new(&node),
                        cursor, &renderer, &mut clipboard::Null, &mut Shell::new(&mut messages),
                        &Rectangle::with_size(size));
                }
                match messages.as_slice() {
                    [Message::UpdateInstall] => targets[0] += 1,
                    [Message::UpdateDismiss] => targets[1] += 1,
                    [] => {}
                    _ => panic!("a click must trigger at most one update action"),
                }
            }
            if busy { assert_eq!(targets, [0, 0]); }
            else { assert!(targets[0] >= 40 && targets[1] >= 20, "{targets:?}"); }
        }
    }

    #[test]
    fn sidebar_pin_click_opens_page_and_menu_never_starts_playback() {
        use super::{App, Message, Space};
        use iced::advanced::{clipboard, layout, renderer::Headless, widget::Tree, Layout, Shell};
        use iced::futures::FutureExt;
        use iced::{mouse, Event, Length, Pixels, Point, Rectangle, Size};
        let renderer = <iced::Renderer as Headless>::new(
            iced::Font::default(), Pixels(16.0), Some("tiny-skia"),
        ).now_or_never().flatten().expect("tiny-skia is synchronous");
        let line = iced::widget::row![Space::new().width(40).height(40), Space::new().width(Length::Fill)];
        let mut view = App::pin_row(3, line);
        let mut tree = Tree::new(&view);
        let size = Size::new(200.0, 52.0);
        let node = view.as_widget_mut().layout(&mut tree, &renderer, &layout::Limits::new(Size::ZERO, size));
        for (x, button, menu) in [
            (25.0, mouse::Button::Left, false),  // обложка
            (95.0, mouse::Button::Left, false),  // название
            (188.0, mouse::Button::Left, true),  // многоточие
            (95.0, mouse::Button::Right, true),
        ] {
            let cursor = mouse::Cursor::Available(Point::new(x, node.size().height / 2.0));
            let mut messages = Vec::new();
            for event in [mouse::Event::ButtonPressed(button), mouse::Event::ButtonReleased(button)] {
                view.as_widget_mut().update(&mut tree, &Event::Mouse(event), Layout::new(&node),
                    cursor, &renderer, &mut clipboard::Null, &mut Shell::new(&mut messages),
                    &Rectangle::with_size(size));
            }
            assert!(matches!((menu, messages.as_slice()),
                (true, [Message::PinMenu(3)]) | (false, [Message::PinPage(3)])), "x={x}, {button:?}");
        }
    }

    #[test]
    fn likes_scrollbar_stays_grabbed_over_4120_tracks() {
        use super::{page_with_top_button, ui, Message, Space};
        use iced::advanced::{clipboard, layout, renderer::Headless, widget::Tree, Layout, Shell};
        use iced::futures::FutureExt;
        use iced::{mouse, Event, Length, Pixels, Point, Rectangle, Size};
        let renderer = <iced::Renderer as Headless>::new(
            iced::Font::default(), Pixels(16.0), Some("tiny-skia"),
        ).now_or_never().flatten().expect("tiny-skia is synchronous");
        let render = |y| {
            let body = ui::scroll(Space::new().width(Length::Fill).height(4120.0 * 56.0))
                .height(Length::Fill)
                .on_scroll(|v| Message::Scrolled(v.absolute_offset().y));
            page_with_top_button(body.into(), y, true)
        };
        let size = Size::new(700.0, 400.0);
        let limits = layout::Limits::new(Size::ZERO, size);
        let mut tree = Tree::new(&render(0.0));
        let mut y = 0.0;
        // Start dragging the thumb, cross the top-button threshold, drag all
        // the way down and back up without pressing the pointer a second time.
        for cy in [2.0, 60.0, 210.0, 399.0, 160.0, 0.0] {
            let mut page = render(y);
            tree.diff(&page);
            let node = page.as_widget_mut().layout(&mut tree, &renderer, &limits);
            let mut events=Vec::new();
            let pos=Point::new(693.0, cy);
            let event=if cy==2.0 { mouse::Event::ButtonPressed(mouse::Button::Left) }
                else { mouse::Event::CursorMoved{position:pos} };
            page.as_widget_mut().update(&mut tree, &Event::Mouse(event), Layout::new(&node),
                mouse::Cursor::Available(pos), &renderer,&mut clipboard::Null,&mut Shell::new(&mut events),
                &Rectangle::with_size(size));
            if cy==2.0 { continue; }
            let next = events.iter().find_map(|msg| match msg {
                Message::Scrolled(new_y) => Some(*new_y),
                _ => None,
            }).expect("drag must survive the view rebuild");
            if cy>0.0 && cy!=160.0 {assert!(next>y)} else {assert!(next<y)}
            if cy==399.0 {assert!(next>229000.)}
            y=next;
        }
        assert_eq!(y,0.);
    }

    #[test]
    fn account_mouse_wheel_reaches_and_leaves_bottom() {
        use super::{page_with_top_button, ui, Message, Space};
        use iced::advanced::{clipboard, layout, renderer::Headless, widget::Tree, Layout, Shell};
        use iced::futures::FutureExt;
        use iced::{mouse, Event, Length, Pixels, Point, Rectangle, Size};
        let renderer = <iced::Renderer as Headless>::new(
            iced::Font::default(), Pixels(16.0), Some("tiny-skia"),
        ).now_or_never().flatten().expect("tiny-skia is synchronous");
        let render = |y| {
            let body = ui::scroll(Space::new().width(Length::Fill).height(1600))
                .height(Length::Fill)
                .on_scroll(|v| Message::Scrolled(v.absolute_offset().y));
            page_with_top_button(body.into(), y, true)
        };
        let size = Size::new(700.0, 400.0);
        let limits = layout::Limits::new(Size::ZERO, size);
        let mut tree = Tree::new(&render(0.0));
        let mut y = 0.0;
        for dy in [-100.0, 100.0] {
            for _ in 0..12 {
                let mut page = render(y);
                tree.diff(&page);
                let node = page.as_widget_mut().layout(&mut tree, &renderer, &limits);
                let mut events = Vec::new();
                page.as_widget_mut().update(
                    &mut tree,
                    &Event::Mouse(mouse::Event::WheelScrolled {
                        delta: mouse::ScrollDelta::Pixels { x: 0.0, y: dy },
                    }),
                    Layout::new(&node),
                    mouse::Cursor::Available(Point::new(250.0, 170.0)),
                    &renderer, &mut clipboard::Null, &mut Shell::new(&mut events),
                    &Rectangle::with_size(size),
                );
                let next = events.iter().find_map(|msg| match msg {
                    Message::Scrolled(new_y) => Some(*new_y),
                    _ => None,
                }).expect("mouse wheel should move the list");
                assert_eq!(next, y - dy);
                y = next;
            }
        }
        assert_eq!(y, 0.0);
    }

    #[test]
    fn account_scroll_survives_showing_and_hiding_the_top_button() {
        use super::{page_with_top_button, ui, Message, Space};
        use iced::advanced::widget::{tree::State, Tree};
        let render = |offset, allowed| {
            let body = ui::scroll::<Message>(Space::new().height(1700));
            page_with_top_button(body.into(), offset, allowed)
        };
        let mut tree = Tree::new(&render(0.0, true));
        // The private Scrollable state can be marked for this reconciliation
        // test: rebuilding the widget would replace this marker.
        tree.children[0].state = State::new(221u32);
        for (offset, allowed, layers) in [
            (299.0, true, 1), (300.0, true, 2), (960.0, true, 2),
            (960.0, false, 1), (321.0, true, 2), (250.0, true, 1), (0.0, true, 1),
        ] {
            tree.diff(&render(offset, allowed));
            assert_eq!(tree.children.len(), layers);
            assert_eq!(*tree.children[0].state.downcast_ref::<u32>(), 221);
        }
    }

    #[test]
    fn scroll_requests_only_rows_entering_the_view_and_keeps_likes_placeholders() {
        use super::{entered_rows, near_page_end, visible_rows, ROW, ROW_MARGIN};
        assert!(entered_rows(10..30, 10..30).is_empty());
        assert!(entered_rows(10..30, 11..30).is_empty());
        assert_eq!(entered_rows(10..30, 12..32), 30..32);
        assert_eq!(entered_rows(10..30, 8..28), 8..10);
        assert_eq!(entered_rows(10..30, 70..90), 70..90);
        assert_eq!(entered_rows(70..90, 0..15), 0..15);
        let jumped = visible_rows(800.0 * ROW, 600.0, 1000);
        assert!(near_page_end(jumped.end, 200));
        assert!(near_page_end(200 - ROW_MARGIN, 200));
        assert!(!near_page_end(199 - ROW_MARGIN, 200));
        assert_eq!(jumped.start, 800 - ROW_MARGIN);
    }

    #[test]
    fn history_binary_search_preserves_headers_and_virtual_height() {
        use super::{api, history_index, history_range, HISTORY_DAY, HISTORY_HEAD, ROW, ROW_MARGIN};
        let block = |date: &str, tracks| api::HistoryBlock { date: date.into(), from: api::HistoryFrom::Other, tracks };
        let rows = history_index(&[block("a", 0..40), block("a", 40..56), block("b", 56..95)]);
        let total = 2.0 * HISTORY_DAY + 3.0 * HISTORY_HEAD + 95.0 * ROW;
        let margin = ROW * ROW_MARGIN as f32;
        for offset in [0.0, margin + HISTORY_DAY, 2200.5, 3350.0, total - 600.0, total + margin] {
            let (shown, top, bottom) = history_range(&rows, offset, 600.0);
            let reference = rows.iter().enumerate().filter(|(_, line)| line.bottom > offset - margin
                && line.bottom - line.height < offset + 600.0 + margin).map(|(i, _)| i);
            assert!(shown.clone().eq(reference));
            assert_eq!(top + bottom + rows[shown].iter().map(|line| line.height).sum::<f32>(), total);
        }
    }

    #[test]
    fn player_toggle_follows_physical_w_and_ignores_repeat_and_modifiers() {
        use super::{Message, hotkey};
        use iced::keyboard::{Key, Modifiers, key::{Code, Physical}};
        let w = Physical::Code(Code::KeyW);
        for letter in ["w", "ц", "Ц"] {
            let key = Key::Character(letter.into());
            assert!(matches!(hotkey(&key, w, Modifiers::NONE, false), Some(Message::FullToggle)));
            assert!(hotkey(&key, w, Modifiers::NONE, true).is_none());
            for modifier in [Modifiers::CTRL, Modifiers::ALT, Modifiers::LOGO] {
                assert!(hotkey(&key, w, modifier, false).is_none());
            }
        }
    }

    #[test]
    fn quality_changes_follow_pending_start_and_intended_pause() {
        use super::quality_restart;
        assert_eq!(quality_restart(None, false, true, false), None);
        assert_eq!(quality_restart(Some(false), false, true, false), Some(false));
        assert_eq!(quality_restart(Some(true), false, false, false), Some(true));
        assert_eq!(quality_restart(None, true, true, true), Some(false));
        assert_eq!(quality_restart(None, true, true, false), Some(true));
        assert_eq!(quality_restart(None, true, false, false), Some(false));
    }

    #[test]
    fn spoof_lists_keep_discs_and_read_links() {
        let item = |id: &str, disc| super::SpoofItem { id: id.to_string(), title: String::new(), sub: String::new(), added: false, disc };
        assert_eq!(super::spoof_volumes(&[item("1", 0), item("2", 1), item("3", 0)]), [vec!["1", "3"], vec!["2"]]);
        assert_eq!(super::spoof_volumes(&[item("2", 1)]), [vec!["2"]]);
        assert_eq!(super::spoof_link_id("https://music.yandex.ru/album/1/track/22?x=1", "track").as_deref(), Some("22"));
        assert_eq!(super::spoof_link_id("https://music.yandex.ru/album/1/track/22", "album").as_deref(), Some("1"));
        assert_eq!(super::spoof_link_id("142512511", "track").as_deref(), Some("142512511"));
        assert_eq!(super::spoof_link_id("1984", "track"), None);
    }

    #[test]
    fn search_words_ignore_case_and_marks() {
        assert_eq!(super::search_words("Гидропон, CUPSIZE!"), ["гидропон", "cupsize"]);
        assert_eq!(super::search_words("Ёлки"), ["елки"]);
    }

    #[test]
    fn any_long_track_gets_a_plain_fade() {
        let song = Track { duration: Duration::from_secs(180), ..Track::default() };
        let plan = super::crossfade::plan(
            song.duration.as_secs_f32(),
            song.fade.map(super::fade_marks),
            song.mix_fade.map(super::fade_marks),
            song.remember || song.smart_preview,
            song.duration.as_secs_f32(),
            song.fade.map(super::fade_marks),
            song.mix_fade.map(super::fade_marks),
            song.remember || song.smart_preview,
            false,
        )
        .unwrap();
        assert_eq!(plan.out, (176.0, 180.0));
        assert_eq!(plan.fade_in, (0.0, 4.0));
        assert!(super::crossfade::plan(180.0, None, None, true, 180.0, None, None, false, false).is_none());
        assert!(super::crossfade::plan(20.0, None, None, false, 180.0, None, None, false, false).is_none());
    }

    #[test]
    fn spoof_form_keeps_only_changes() {
        use serde_json::json;
        let artists = vec![("А".to_string(), "1".to_string()), ("Б".to_string(), "2".to_string())];
        let mut form = super::SpoofForm::new(crate::uncensor::Kind::Track, "999000999", "Трек", &artists, "А, Б");
        assert!(form.fields().is_empty());
        form.title = "Без цензуры".to_string();
        form.artists = "Б, В".to_string();
        form.cover = "https://example.org/c.jpg".to_string();
        form.auto = false;
        form.audio = Some("C:\\spoof\\track.m4a".to_string());
        let fields = form.fields();
        assert_eq!(fields["title"], "Без цензуры");
        assert_eq!(fields["artists"], json!([{ "id": "2", "name": "Б" }, { "name": "В" }]));
        assert_eq!(fields["coverUri"], "https://example.org/c.jpg");
        assert_eq!(fields["noAuto"], true);
        assert_eq!(fields["audio"]["codec"], "aac-mp4");
        assert_eq!(super::audio_codec("x.ogg"), None);
    }

    use super::*;

    #[test]
    fn linked_track_scrolls_to_the_exact_public_row_including_disc_headers() {
        let mut tracks: Vec<_> = (1..=64).map(|id| Track { id: id.to_string(), ..Track::default() }).collect();
        let top = PAGE_HEADER - ROW;
        assert_eq!(linked_track_offset("1", &tracks, &[64]), Some(top));
        assert_eq!(linked_track_offset("48", &tracks, &[64]), Some(top + ROW * 47.));
        let base = top + disc_header_height(1);
        assert_eq!(linked_track_offset("32", &tracks, &[32, 32]), Some(base + ROW * 31.));
        assert_eq!(linked_track_offset("33", &tracks, &[32, 32]), Some(base + ROW * 32. + disc_header_height(2)));
        tracks[32].ugc = true;
        assert_eq!(linked_track_offset("33", &tracks, &[64]), None);
        assert_eq!(linked_track_offset("500", &tracks, &[64]), None);
    }

    #[test]
    fn skips_only_track_errors() {
        assert!(skippable("Яндекс ответил 404: not-found"));
        assert!(skippable("Не удалось получить файл трека: http status: 410"));
        assert!(skippable("Не удалось прочитать файл трека: unsupported"));
        assert!(skippable("Яндекс не дал файл трека"));
        assert!(!skippable("Яндекс ответил 503: ошибка"));
        assert!(!skippable("Не удалось получить файл трека: http status: 429"));
        assert!(!skippable("Не удалось связаться с Яндексом: timeout"));
    }

    #[test]
    fn history_days_read_like_original() {
        let today = (2026, 3, 1);
        assert_eq!(history_day("2026-03-01", today), "Сегодня");
        assert_eq!(history_day("2026-02-28", today), "Вчера");
        let embed = Embed::album("1", "A & B", &[("Группа".to_string(), "7".to_string())]);
        assert_eq!(
            embed_code(&embed, "100%", "556"),
            "<iframe frameborder=\"0\" allow=\"clipboard-write\" style=\"border:none;width:100%;height:556px;\" width=\"100%\" height=\"556\" src=\"https://music.yandex.ru/iframe/album/1\">Слушайте <a href=\"https://music.yandex.ru/album/1\">A &amp; B</a> — <a href=\"https://music.yandex.ru/artist/7\">Группа</a> на Яндекс Музыке</iframe>"
        );
        let by = api::UpdatedBy::Owner { name: "Аня".to_string(), female: true };
        assert_eq!(updated_text(&api::Updated { date: "2026-02-28".to_string(), by }, today), "Аня обновила плейлист вчера");
        let made = api::UpdatedBy::MadeFor("Егора".to_string());
        assert_eq!(updated_text(&api::Updated { date: "2025-12-31".to_string(), by: made }, today), "Собран для Егора 31 декабря 2025");
        assert_eq!(history_day("2026-02-27", today), "27 февраля");
        assert_eq!(history_day("2025-12-31", today), "31 декабря 2025");
        assert_eq!(history_day("2025-12-31", (2026, 1, 1)), "Вчера");
        assert_eq!(history_day("что-то", today), "что-то");
    }

    #[test]
    fn long_times_show_hours() {
        assert_eq!(clock(Duration::from_secs(205)), "03:25");
        assert_eq!(clock(Duration::from_secs(6440)), "1:47:20");
    }

    #[test]
    fn words_agree_with_numbers() {
        let forms = ["выпуск", "выпуска", "выпусков"];
        assert_eq!([1, 2, 5, 11, 21, 22, 112].map(|n| plural(n, forms)), ["выпуск", "выпуска", "выпусков", "выпусков", "выпуск", "выпуска", "выпусков"]);
    }

    #[test]
    fn drop_lands_where_the_line_is() {
        // Вниз: над нижней половиной третьей строки — встаёт третьей.
        assert_eq!(drop_index(0, 2, true), Some(2));
        assert_eq!(drop_index(0, 2, false), Some(1));
        // Вверх: над верхней половиной первой строки — встаёт первой.
        assert_eq!(drop_index(3, 0, false), Some(0));
        assert_eq!(drop_index(3, 0, true), Some(1));
        // Рядом с собой — без перестановки.
        assert_eq!(drop_index(2, 2, true), None);
        assert_eq!(drop_index(2, 1, true), None);
        assert_eq!(drop_index(2, 3, false), None);
    }

    #[test]
    fn errors_read_like_words() {
        let offline = "Не удалось связаться с Яндексом: io: Подключение не установлено (os error 10061)";
        for url in [crate::library::PREFIX, "https://raw.githubusercontent.com/texnic-customs/asis-library/main/index.json"] {
            assert!(human_error(&format!("HTTP 404 {url}")).starts_with("Не удалось загрузить запись"));
        }
        assert_eq!(human_error(offline), "Нет связи с Яндексом. Проверьте подключение к интернету");
        assert_eq!(human_error("Яндекс ответил 503: ошибка"), "Яндекс сейчас не отвечает. Попробуйте чуть позже");
        assert_eq!(human_error("Яндекс ответил 400: validate"), "Яндекс не смог выполнить запрос. Попробуйте ещё раз");
        assert_eq!(human_error("Здесь пока нет треков"), "Здесь пока нет треков");
    }

    #[test]
    fn picks_artist_by_name() {
        let card = |id: &str, title: &str| Card { id: id.to_string(), title: title.to_string(), subtitle: String::new(), cover: None };
        let found = [card("1", "Lida Band"), card("2", "LIDA")];
        assert_eq!(pick_artist(&found, "lida").as_deref(), Some("2"));
        assert_eq!(pick_artist(&found, "другой"), None);
        assert_eq!(pick_artist(&[card("2", "LIDA"), card("3", "Lida")], " lida "), None);
        assert_eq!(pick_artist(&[card("2", "LIDA"), card("2", "Lida")], " lida ").as_deref(), Some("2"));
        assert!(matches!(artist_message("Гость", "33"), Message::ArtistOpen(id) if id == "33"));
        assert!(matches!(artist_message("Гость", ""), Message::ArtistByName(name) if name == "Гость"));
        assert_eq!(pick_artist(&[], "lida"), None);
    }

    #[test]
    fn labels_wave_by_source() {
        assert_eq!(wave_label("track:5", "Песня"), "Моя волна по треку · Песня");
        assert_eq!(wave_label("playlist:1_2", "Лист"), "Моя волна по плейлисту · Лист");
        assert_eq!(clipped("короткое", 56), "короткое");
        assert_eq!(clipped("один два три", 6), "один…");
    }

    #[test]
    fn evens_out_loudness_within_peak() {
        let db = |gain: f32| (20.0 * gain.log10() * 10.0).round() / 10.0;
        // Громкий мастер: тише на разницу с целью.
        assert_eq!(db(loudness_gain((-9.2, 1.31))), -4.8);
        // Тихая запись не усиливается. Пиковое ограничение остаётся активным.
        assert_eq!(db(loudness_gain((-20.0, -3.0))), 0.0);
        assert_eq!(db(loudness_gain((-40.0, -30.0))), 0.0);
        assert_eq!(db(loudness_gain((-17.0, 1.0))), -2.0);
        assert_eq!(db(loudness_gain((f32::NAN, 1.0))), 0.0);
        assert_eq!(db(loudness_gain((-8.0, f32::NAN))), -6.0);
        assert_eq!(db(loudness_gain((10.0, 0.0))), -12.0);
    }

    #[test]
    fn groups_digits() {
        assert_eq!(grouped(4733421), "4 733 421");
        assert_eq!(grouped(999), "999");
        assert_eq!(grouped(1000), "1 000");
    }

    #[test]
    fn names_codecs() {
        assert_eq!(api::codec_name("flac-mp4"), "FLAC");
        assert_eq!(api::codec_name("he-aac-mp4"), "HE-AAC");
    }

    #[test]
    fn builds_only_rows_near_the_screen() {
        assert_eq!(visible_rows(0.0, 580.0, 1000), 0..16);
        assert_eq!(visible_rows(5800.0, 580.0, 1000), 94..116);
        assert_eq!(visible_rows(58000.0, 580.0, 1000), 994..1000);
        assert_eq!(visible_rows(0.0, 580.0, 3), 0..3);
        // Список стал короче, чем текущая прокрутка.
        assert_eq!(visible_rows(58000.0, 580.0, 3), 3..3);
    }

    #[test]
    fn shuffle_keeps_tracks_and_puts_chosen_first() {
        let mut items: Vec<u32> = (0..50).collect();
        shuffled(&mut items, 17, 12345);
        assert_eq!(items[0], 17);
        assert_ne!(items[1..10], [0, 1, 2, 3, 4, 5, 6, 7, 8]);
        let mut sorted = items.clone();
        sorted.sort_unstable();
        assert_eq!(sorted, (0..50).collect::<Vec<u32>>());
        let mut one = [5];
        shuffled(&mut one, 0, 1);
        assert_eq!(one, [5]);
        shuffled::<u32>(&mut [], 0, 1);
    }
}

/// Предупреждения Яндекса под шапкой страницы, по строке на каждое.
fn with_disclaimer<'a>(header: Element<'a, Message>, notices: &[String]) -> Element<'a, Message> {
    if notices.is_empty() {
        return header;
    }
    let lines = notices.iter().fold(column![].spacing(4).padding(Padding::ZERO.left(PAGE_HEADER_PAD)), |lines, notice| {
        lines.push(row![ui::icon(ui::INFO, 14.0, ui::c().muted), text(notice.clone()).size(13).color(ui::c().muted)].spacing(6).align_y(iced::Alignment::Center))
    });
    column![header, lines].spacing(4).into()
}

/// «Ничего не нашлось»: страницы нет у Яндекса — удалили или ссылка неверна.
fn view_missing<'a>() -> Element<'a, Message> {
    let note = column![
        text("Ничего не нашлось").size(28).font(ui::font_headline()).color(ui::c().strong),
        text("Попробуйте поискать в этом разделе").color(ui::c().muted),
        Space::new().height(8),
        shine(button(text("Поиск").color(ui::c().text)).padding([8, 18]).style(ui::secondary).on_press(Message::Open(Section::Search)), 24.0),
    ]
    .spacing(8)
    .align_x(Alignment::Center);
    column![container(back_button()).padding(PAGE_HEADER_PAD), container(note).center(Length::Fill)].into()
}

/// Сколько раз и как часто спрашивать, обработал ли Яндекс загруженные треки, как в оригинале.
const UPLOAD_CHECKS: usize = 25;
const UPLOAD_CHECK_EVERY: Duration = Duration::from_secs(3);

/// Загружает файлы по одному и ждёт, пока Яндекс их обработает.
/// Вернёт, сколько загружено, сколько ещё обрабатывается, и первую ошибку.
fn upload_all(uid: &str, kind: &str, paths: &[std::path::PathBuf], token: &str, private: bool) -> (usize, usize, Option<String>) {
    let mut sent = Vec::new();
    let mut error = None;
    for path in paths {
        let upload = if private { api::upload_personal_mp3 } else { api::upload_track };
        match upload(uid, kind, path, token) {
            Ok(id) => sent.push(id),
            Err(e) => {
                if !private { eprintln!("не загрузился {}: {e}", path.display()); }
                let stop = private || e == api::TOO_MANY_FILES;
                error.get_or_insert(e);
                // Сверх лимита пробовать остальные незачем.
                if stop {
                    break;
                }
            }
        }
    }
    let mut waiting = sent.clone();
    for _ in 0..UPLOAD_CHECKS {
        if waiting.is_empty() {
            break;
        }
        std::thread::sleep(UPLOAD_CHECK_EVERY);
        if let Ok(ready) = api::uploaded_ready(&waiting, token) {
            waiting.retain(|id| !ready.contains(id));
        }
    }
    (sent.len(), waiting.len(), error)
}

/// Открывает ссылку в браузере по умолчанию. Через explorer.exe ссылка с `?` и `&`
/// открывала Проводник вместо браузера.
#[cfg(windows)]
fn open_in_browser(url: &str) -> Result<(), String> {
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    let wide = |text: &str| text.encode_utf16().chain(std::iter::once(0)).collect::<Vec<u16>>();
    let (verb, target) = (wide("open"), wide(url));
    // SAFETY: строки с нулём на конце живут до конца вызова, остальное — «не задано».
    let code = unsafe { ShellExecuteW(std::ptr::null_mut(), verb.as_ptr(), target.as_ptr(), std::ptr::null(), std::ptr::null(), SW_SHOWNORMAL) } as isize;
    // Меньше 33 — ошибка, по документации ShellExecute.
    if code <= 32 {
        return Err(format!("Не удалось открыть браузер (код {code})"));
    }
    Ok(())
}
