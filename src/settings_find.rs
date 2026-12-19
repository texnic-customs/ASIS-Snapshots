//! Локальный поиск. Запрос не попадает в поиск музыки, историю или сеть.
use super::*;
use iced::widget::column;
use iced::advanced::widget::{self, Operation};
use iced::advanced::widget::operation::{Outcome, Scrollable};
use SettingsTab::*;

pub const FIELD: &str = "preferences-search";
const TARGET: &str = "preferences-match";

#[derive(Default)]
pub struct Find {
    pub query: String,
    pub selected: Option<Hit>,
    pub help: Option<&'static str>,
    hits: Vec<Hit>,
}

impl Find {
    pub fn new(query: String, unlocked: bool) -> Self {
        let hits = find(&query,unlocked);
        Self { query, hits, ..Default::default() }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Hit {
    tab: SettingsTab,
    name: &'static str,
    customize: bool,
}

impl Hit {
    fn section(self) -> &'static str {
        if self.customize { "Оформление" } else { self.tab.label() }
    }
}

// Each item points at the control label, not a pixel position. A result
// can lead to a prerequisite, but can never toggle it on the user's behalf.
const SETTINGS: &[(SettingsTab, &str, &str)] = &[
    (Main, "Включить lite-версию", "лайт экономия производительность облегченная анимации эффекты слабый пк"),
    (Main, "Личная библиотека по Wi-Fi", "wifi вайфай обмен телефон приоритет пк синхронизация файлы перенос музыка android андроид код локальная сеть"),
    (Main, "Пульт телефона по Wi-Fi", "управление компьютером с телефона android андроид пк дистанционное воспроизведение qr код камера вайфай 46271"),
    (Main, "Книги и подкасты", "боковая панель аудиокниги разделы"),
    (Main, "Детский раздел", "боковая панель детям сказки"),
    (Main, "Концерты", "боковая панель афиша"),
    (Window, "Запускать вместе с Windows", "запуск автозапуск автозагрузка система виндовс"),
    (Window, "Запускать свёрнутым", "запуск скрытый старт свернуть"),
    (Window, "Сворачивать в трей при закрытии", "закрыть крестик фоновый режим выход"),
    (Window, "Открывать ссылки Яндекс Музыки в ASIS", "yandexmusic адрес браузер по умолчанию протокол"),
    (Window, "Отрисовка", "видеокарта рендер directx 12 dx12 vulkan cpu процессор ускорение мерцание"),
    (Window, "Трек в заголовке окна", "название заголовок исполнитель"),
    (Window, "Трек на панели задач и в Alt+Tab", "название исполнитель панель задач"),
    (Player, "Автопоиск текста", "текст текстов песен песни поиск слова синхронизация лирика субтитры lyrics источники"),
    (Player, "LRCLIB", "источник текст песни лрклиб лрслиб лирика lyrics lrc lib"),
    (Player, "NetEase Cloud Music", "источник текст песни нетиз нетис нетеасе lyrics net ease"),
    (Player, "MogText", "источник текст песни могтекст могтэкст lyrics mog text"),
    (Player, "Сначала NetEase", "приоритет порядок источников текста lrclib нетиз"),
    (Player, "Искать и там, где у Яндекса есть свой текст", "автопоиск всегда замена текста песен источники"),
    (Player, "Размер текста", "шрифт шрифта слова песни текст песен крупный мелкий субтитры lyrics"),
    (Player, "Кнопка скорости для музыки", "показать темп ускорить замедлить"),
    (Player, "Скорость", "скорости темп ускорить замедлить speed"),
    (Player, "Шаг скорости", "колесо мыши темп"),
    (Player, "Тон вместе со скоростью", "высота голоса питч pitch nightcore slowed"),
    (Player, "Реверб", "эхо зал пространство реверберация reverb"),
    (Player, "8D звук", "пространственный звук вращение 8д 8 d"),
    (Player, "Режим 8D", "период база плавность отклик чувствительность ширина вращение пространство 8д"),
    (Player, "Громкость колесом мыши", "управление колесико прокрутка"),
    (Player, "Шаг громкости", "громкость колесо мыши клавиши стрелки"),
    (Player, "Играть без цензуры", "дополнительные источники блокировки замены оригиналы маты fckcensor uncensor"),
    (Player, "Каталог Tune", "источники дополнительные треки тюн удаленные"),
    (Player, "Помнить последний трек", "восстановить очередь продолжить при запуске ynison"),
    (Sound, "Качество звука", "lossless losless лосслесс лослес флак flac максимум сначала только экономичное оптимальное битрейт кодек спектр формат"),
    (Sound, "Громкость", "уровень усиление volume громче тише"),
    (Sound, "Выравнивать громкость", "нормализация выравнивание уровень громкости тихо loudness normalize"),
    (Sound, "Pure Audio", "чистый звук исходное качество без эффектов flac флак"),
    (Sound, "Эквалайзер", "эквалайзер эквалайзера eq экью полосы бас пресеты частоты"),
    (Sound, "Умный DJ", "диджей ди джей микс сведение автомикс переходы dj"),
    (Sound, "Автосведение", "плавные переходы секунды переход кроссфейд crossfade затухание наложение"),
    (Recommendations, "Калибровка", "моя волна калибровать ориентиры выбор десять 10 песен треков примеры"),
    (Recommendations, "Занятие", "моя волна активность в дороге просыпаюсь работаю тренируюсь спорт засыпаю"),
    (Recommendations, "Быстрый выбор", "моя волна настроение язык характер бодрое любимое незнакомое русский иностранный без слов"),
    (Recommendations, "Учитывать Bluetooth-устройство", "bluetooth блютуз блютус наушники машина колонка акустика для компании профиль"),
    (Recommendations, "Умная волна · эксперимент", "моя волна обучение модель реакции умные рекомендации"),
    (Recommendations, "Сбросить обучение эксперимента", "сброс истории умная волна"),
    (Recommendations, "Свои треки в «Моей волне»", "моя волна личные загруженные музыка песни локальные"),
    (Recommendations, "Удалённые треки в «Моей волне»", "моя волна заблокированные восстановленные оригиналы"),
    (Recommendations, "Меньше ИИ", "ai нейросеть искусственный интеллект ии треки"),
    (Recommendations, "Подборки", "моя волна жанры настроения"),
    (Recommendations, "ИИ-подсказки о треках", "факты ии ai моя волна слова в волне заметка заметки о песне подсказки"),
    (Downloads, "Скачанное", "загрузки память кэш кеш диск файлы офлайн offline удалить всё очистить хранение"),
    (Account, "Управление аккаунтом", "ящик профиль яндекс учетная запись"),
    (Account, "Выйти", "выход сменить аккаунт logout"),
    (Account, crate::legal::TITLE, "о приложении информация asis лицензии лицензия право поддержка помощь условия использования правообладателям конфиденциальность"),
    #[cfg(windows)]
    (Account, "Обновления", "проверить релиз версия asis что нового история изменений github апдейт установка создать asis exe закрепление закрепить панель задач папка программы"),
    #[cfg(not(windows))]
    (Account, "Обновления", "проверить релиз версия asis что нового история изменений github апдейт установка"),
    (Account, "Проверять автоматически", "автопроверка автообновления обновление github"),
    (Discord, "Показывать трек в статусе Discord", "статус присутствие дискорд rich presence rpc"),
    (Discord, "Название активности", "статус слушает"),
    (Discord, "Подпись в списке участников", "профиль ник"),
    (Discord, "Полоса времени", "прогресс шкала"),
    (Discord, "Оставлять статус на паузе", "пауза"),
    (Discord, "Обложка трека", "показывать картинки"),
    (Discord, "Значок на обложке", "иконка"),
    (Discord, "Картинка значка", "иконка адрес url"),
    (Discord, "Название трека", "ссылка при клике"),
    (Discord, "Исполнитель", "ссылка при клике артист"),
    (Discord, "Обложка и альбом", "ссылка при клике"),
    (Discord, "Ссылка значка", "клик иконка"),
    (Discord, "Кнопка «Tune Music»", "сайт tune статус"),
    (Discord, "Своё приложение Discord (ID)", "идентификатор клиент"),
    (Keyboard, "Включить подсветку под музыку", "клавиатура клавиатуры led rgb клавиши"),
    (Keyboard, "Предпросмотр", "клавиатура клавиши"),
    (Keyboard, "Режим", "клавиатура слова буквы режимы волна спектр эквалайзер"),
    (Keyboard, "Палитра", "клавиатура цвет"),
    (Keyboard, "Фон неактивных клавиш", "клавиатура подсветка"),
    (Keyboard, "Настройка эффекта", "клавиатура яркость фона отклик плавность"),
    (Keyboard, "Подключение", "клавиатура usb hid windows dynamic lighting подключить поиск устройство logitech razer"),
    (Keyboard, "Возвращать подсветку на паузе", "клавиатура пауза"),
    (Keyboard, "Адрес сервера OpenRGB", "клавиатура open rgb sdk порт ip"),
];

const CUSTOM: &[(&str, &str)] = &[
    ("Шкала трека", "плеер полоса прогресс прогрессбар progress bar стиль анимация комета лента эквалайзер слева орбиты метроном классика"),
    ("Темы", "тема цвет скин внешний вид фон обои стиль дизайн"),
    ("Цвета", "тема светлая темная стандартная палитра цвет"),
    ("Живой фон", "видео аквариум aquarium"),
    ("Частицы", "эффекты снегопад лепестки анимация звезды пузыри"),
    ("Глаза под музыку", "реакция луна ритм"),
    ("Затемнение фона", "яркость обои"),
    ("Размытие фона", "обои blur"),
    ("Размытие панелей", "панели blur"),
    ("Плотность панелей", "прозрачность"),
    ("Liquid Glass", "стекло жидкое стеклянные панели гласс"),
    ("Сила преломления", "liquid glass стекло эффект"),
];

fn normalize(s: &str) -> String {
    s.to_lowercase().chars().map(|c| match c {
        'ё' => 'е', c if c.is_alphanumeric() => c, _ => ' ',
    }).collect::<String>().split_whitespace().collect::<Vec<_>>().join(" ")
}

fn find(query: &str, unlocked: bool) -> Vec<Hit> {
    let query = normalize(query);
    if query.is_empty() { return Vec::new(); }
    let terms: Vec<_> = query.split_whitespace().collect();
    let mut hits = Vec::new();
    let mut add = |tab, name, aliases: &str, customize| {
        let hit = Hit { tab, name, customize };
        let label = normalize(name);
        let category = normalize(hit.section());
        let mut keywords = normalize(aliases);
        macro_rules! options {
            ($list:expr) => {
                for item in $list {
                    keywords.push(' ');
                    keywords.push_str(&normalize(item.label()));
                }
            }
        }
        match (tab,name) {
            (Keyboard, "Режим") => options!(keylight::Mode::ALL),
            (Keyboard, "Палитра") => options!(keylight::Palette::ALL),
            (Keyboard, "Фон неактивных клавиш") => options!(keylight::Backdrop::ALL),
            (Keyboard, "Подключение") => options!(keylight::BackendKind::ALL),
            (Player, "Режим 8D") => options!(spatial::EightDMode::ALL),
            (Window, "Отрисовка") => options!(settings::Render::ALL),
            (Sound, "Качество звука") => options!(Quality::ALL),
            (Main, "Цвета") => options!(Look::ALL),
            (Main, "Шкала трека") => options!(settings::TrackStyle::ALL),
            _ => {}
        }
        let extra = match tab { Discord => "дискорд", Keyboard => "клавиатура клавиатуры", _ => "" };
        let words = format!("{label} {category} {keywords} {extra}");
        if terms.iter().all(|t| words.contains(t)) {
            let score = if label == query { 0 } else if label.starts_with(&query) { 1 }
                else if label.contains(&query) { 2 } else if keywords.split_whitespace().any(|w| w == query) { 3 }
                else { 4 };
            hits.push((score, hit));
        }
    };
    for &(tab, name, aliases) in SETTINGS { add(tab, name, aliases, false); }
    for &(name, aliases) in CUSTOM { add(Main, name, aliases, true); }
    for skin in Skin::ALL {
        let key = match skin { Skin::Winter => "новогодняя зима снег", Skin::Akane => "аниме акане", Skin::Sakura => "сакура аниме", Skin::Aquarium => "аквариум", _ => "" };
        add(Main, skin.label(), &format!("темы тема {} {key}", skin.code()), true);
    }
    for (_, items) in HOTKEYS {
        for &(action, keys) in items {
            add(Hotkeys, action, &format!("сочетания клавиш хоткеи hotkeys {}", keys.join(" ")), false);
        }
    }
    if unlocked { add(Sound, "HQ Audio", "автозвук сцена sq эталоны", false); }
    hits.sort_by_key(|(score,_)| *score);
    hits.into_iter().map(|(_,hit)| hit).collect()
}

// Measure the actual widget tree after navigation. Wrapped controls,
// locale, display scaling and dynamic sections change the scroll offset.
#[derive(Default)]
struct Locate { top: Option<f32>, target: Option<f32> }

impl Operation<f32> for Locate {
    fn traverse(&mut self, visit: &mut dyn FnMut(&mut dyn Operation<f32>)) { visit(self); }
    fn scrollable(&mut self, id: Option<&Id>, _: iced::Rectangle, content: iced::Rectangle,
        _: iced::Vector, _: &mut dyn Scrollable) {
        if id == Some(&Id::new(LIST)) { self.top = Some(content.y); }
    }
    fn container(&mut self, id: Option<&Id>, rect: iced::Rectangle) {
        if id == Some(&Id::new(TARGET)) { self.target = Some(rect.y); }
    }
    fn finish(&self) -> Outcome<f32> {
        Outcome::Some(self.top.zip(self.target).map_or(0.,|(top,y)| (y-top-12.).max(0.)))
    }
}

fn lyrics_gate(name: &str, source: lyrics::Sources) -> Option<(&'static str, &'static str)> {
    match name {
        "LRCLIB" | "NetEase Cloud Music" | "MogText" | "Сначала NetEase" | "Искать и там, где у Яндекса есть свой текст" if !source.enabled =>
            Some(("Автопоиск текста", "Сначала включите автопоиск текста.")),
        "Сначала NetEase" if !source.netease || !source.lrclib =>
            Some((if !source.lrclib { "LRCLIB" } else { "NetEase Cloud Music" }, "Для выбора порядка нужны оба источника.")),
        "Искать и там, где у Яндекса есть свой текст" if !source.netease && !source.lrclib =>
            Some(("LRCLIB", "Включите хотя бы один источник.")),
        _ => None
    }
}

impl App {
    pub fn settings_jump(&mut self, hit: Hit) -> Task<Message> {
        if self.section != Section::Settings { return Task::none(); }
        if !self.lite { self.area_veil = 1.; }
        self.settings_find = Find { selected: Some(hit), ..Default::default() };
        self.list_offset = 0.;
        self.scroll_wait = None;
        let nav = if hit.customize {
            self.handle(Message::Open(Section::Customize))
        } else {
            self.settings_tab = hit.tab;
            Task::none()
        };
        Task::batch([nav, Self::reveal_setting(hit)])
    }

    pub fn reveal_setting(hit: Hit) -> Task<Message> {
        widget::operate(Locate::default()).map(move |y| Message::SettingOffset(hit, y))
    }

    pub fn settings_target(&self) -> Option<(Hit,&'static str)> {
        let hit = self.settings_find.selected?;
        Some((hit,self.settings_destination(hit).0))
    }

    pub fn keyboard_preview_shown(&self) -> bool {
        self.section == Section::Settings && self.settings_tab == Keyboard && self.settings_find.query.trim().is_empty()
    }

    fn settings_destination(&self, hit: Hit) -> (&'static str, Option<&'static str>) {
        let name = hit.name;
        if let Some((key, reason)) = lyrics_gate(name, self.lyrics_sources) { return (key, Some(reason)); }
        match name {
            "Шаг скорости" | "Скорость" | "Тон вместе со скоростью" if !self.speed_control =>
                ("Кнопка скорости для музыки", Some("Включите управление скоростью музыки.")),
            "Режим 8D" if !self.eight_d.enabled => ("8D звук", Some("Включите 8D, чтобы изменить режим.")),
            "Сбросить обучение эксперимента" | "Учитывать Bluetooth-устройство" if !smart_wave::enabled() =>
                ("Умная волна · эксперимент", Some("Сначала включите умную волну.")),
            _ if hit.tab == Discord && !self.discord_prefs.enabled && name != "Показывать трек в статусе Discord" =>
                ("Показывать трек в статусе Discord", Some("Для этого параметра нужен статус Discord.")),
            "Ссылка значка" if !self.discord_prefs.small_icon => ("Значок на обложке", Some("Сначала включите значок.")),
            "Подключение" | "Адрес сервера OpenRGB" | "Возвращать подсветку на паузе" if !self.keyboard_prefs.enabled =>
                ("Включить подсветку под музыку", Some("Подключение к устройству доступно при включённой подсветке.")),
            "Адрес сервера OpenRGB" if !matches!(self.keyboard_prefs.backend, keylight::BackendKind::OpenRgb | keylight::BackendKind::Auto) =>
                ("Подключение", Some("Выберите OpenRGB или «Авто».")),
            "Цвета" if self.skin != Skin::Standard => ("Стандартная", Some("Выбор цветовой схемы доступен в стандартной теме.")),
            "Живой фон" if !skin::spec(self.skin).has_live_video => ("Aquarium", Some("Живой фон доступен в теме Aquarium.")),
            "Глаза под музыку" if !skin::spec(self.skin).eyes_reactive => ("Night of Knights", Some("Выберите тему с реакцией глаз.")),
            "Частицы" if matches!(skin::spec(self.skin).particles, video::Particles::None) =>
                ("Новый год", Some("Выберите тему с частицами, например «Новый год».")),
            "Затемнение фона" | "Размытие фона" | "Размытие панелей" | "Плотность панелей" | "Liquid Glass" | "Сила преломления"
                if !self.skin.has_backdrop() => ("Темы", Some("Выберите тему с фоном.")),
            "Сила преломления" if !self.glass.on => ("Liquid Glass", Some("Сначала включите Liquid Glass.")),
            _ => (name, None),
        }
    }

    pub fn mark<'a>(&self, name: &'static str, body: impl Into<Element<'a, Message>>) -> Element<'a, Message> {
        let body = body.into();
        let Some(hit) = self.settings_find.selected else { return body };
        let (target, note) = self.settings_destination(hit);
        if target != name { return body; }
        let mut content = column![body].spacing(6);
        if let Some(note) = note { content = content.push(text(note).size(13).color(ui::c().accent)); }
        container(content).id(TARGET).padding(6).style(|_| container::Style::default()
            .background(ui::c().accent.scale_alpha(0.065))
            .border(iced::border::rounded(12).width(1.).color(ui::c().accent.scale_alpha(0.68)))).into()
    }

    fn info(&self, key: &'static str) -> Element<'static, Message> {
        let active = self.settings_find.help == Some(key);
        let icon = ui::icon(ui::INFO, 19., if active { ui::c().accent } else { ui::c().muted });
        hint(glow(button(icon).padding(8).style(ui::ghost).on_press(Message::SettingInfo(key)), 18.),
            if active { "Скрыть пояснение" } else { "Показать пояснение" })
    }

    pub fn preference(&self, label: &'static str, about: &'static str, on: Option<bool>, press: Option<Message>) -> Element<'static, Message> {
        let key = if label == skin::spec(self.skin).particles_label { "Частицы" } else { label };
        let visible = press.is_none() || matches!(label, "Автопоиск текста" | "Показывать трек в статусе Discord"
            | "Включить подсветку под музыку" | "Проверять автоматически" | "Меньше ИИ");
        let mut caption = column![text(label).color(ui::c().text)].spacing(3).width(Length::Fill);
        if visible { caption = caption.push(text(about).size(13).color(ui::c().muted)); }
        let line = row![caption, view_switch(on)].spacing(12).align_y(Alignment::Center);
        let switch = glow(button(line).width(Length::Fill).padding(8).style(ui::row).on_press_maybe(press), 8.);
        let mut controls = row![].spacing(4).align_y(Alignment::Center);
        if !visible { controls = controls.push(self.info(key)); }
        let mut content = column![controls.push(switch)].spacing(3);
        if !visible && self.settings_find.help == Some(key) {
            content = content.push(container(text(about).size(13).color(ui::c().muted)).padding([2,8]));
        }
        self.mark(key,content)
    }

    pub fn explain(&self, title: &'static str, about: &'static str) -> Element<'static, Message> {
        let mut block = column![row![text(title).font(ui::font_medium()).size(18).color(ui::c().text),
            self.info(title)].spacing(6).align_y(Alignment::Center)].spacing(4);
        if self.settings_find.help == Some(title) { block = block.push(text(about).size(13).color(ui::c().muted)); }
        block.into()
    }

    pub fn settings_header(&self) -> (Element<'static,Message>, Option<Element<'static,Message>>) {
        let q = &self.settings_find.query;
        let active = !q.trim().is_empty();
        let hits = &self.settings_find.hits;
        let mut search = text_input("Поиск по настройкам",q).id(FIELD).on_input(Message::SettingsQuery)
            .size(15).padding([10,14]).style(ui::input);
        if let Some(&first) = hits.first() { search = search.on_submit(Message::SettingJump(first)); }
        let mut field = row![ui::icon(ui::SEARCH,20.,ui::c().muted),search].spacing(8).align_y(Alignment::Center);
        if !q.is_empty() || self.settings_find.selected.is_some() {
            field = field.push(hint(glow(button(ui::icon(ui::CLOSE,18.,ui::c().muted)).padding(7)
                .style(ui::ghost).on_press(Message::SettingsQuery(String::new())),18.),"Очистить поиск"));
        }
        let header = row![text("Настройки").size(34).font(ui::font_headline()).color(ui::c().text),
            container(field).max_width(410).width(Length::Fill)].align_y(Alignment::Center).spacing(22);
        if !active { return (header.into(),None); }
        let mut results = column![].spacing(5).width(Length::Fill);
        if hits.is_empty() {
            results = results.push(text("Ничего не найдено").font(ui::font_medium()).size(20))
                .push(text("Попробуйте «громкость», «текст» или «FLAC».").size(15).color(ui::c().muted));
        }
        for &hit in hits {
            let line = row![column![text(hit.name).font(ui::font_medium()).size(16).color(ui::c().text),
                text(hit.section()).color(ui::c().muted).size(13)].spacing(3).width(Length::Fill),
                ui::icon(ui::CHEVRON,18.,ui::c().accent)].spacing(10).align_y(Alignment::Center);
            results = results.push(glow(button(line).padding([9,12]).style(ui::row)
                .width(Length::Fill).on_press(Message::SettingJump(hit)),10.));
        }
        (header.into(),Some(results.into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_section_and_control_is_discoverable_without_duplicate_results() {
        for tab in SettingsTab::ALL {
            assert!(find(tab.label(), false).iter().any(|h| h.tab == tab), "{tab:?}");
        }
        for &(tab, label, _) in SETTINGS {
            let rows = find(label, false);
            assert_eq!(rows.first(),Some(&Hit { tab, name:label, customize:false }),"{label}");
            assert_eq!(rows.iter().filter(|h| h.name == label).count(),1,"{label}");
        }
        for &(name, _) in CUSTOM {
            let rows = find(name,false);
            assert_eq!(rows.first(), Some(&Hit {tab: Main,name,customize:true}),"{name}");
        }
        for style in settings::TrackStyle::ALL {
            assert!(find(style.label(), false).iter().any(|h| h.name == "Шкала трека"));
        }
        for skin in Skin::ALL {
            assert_eq!(find(skin.label(),false)[0].name, skin.label());
        }
        assert!(find("HQ Audio",false).is_empty());
        assert_eq!(find("HQ Audio",true)[0].tab, Sound);
    }

    #[test]
    fn aliases_and_words_in_any_order_target_the_right_option() {
        for (query, target) in [
            #[cfg(windows)]
            ("создать asis.exe", "Обновления"),
            #[cfg(windows)]
            ("закрепить", "Обновления"),
            ("ДИДЖЕЙ","Умный DJ"), ("crossfade","Автосведение"),
            ("FLAC", "Качество звука"), ("лЕнТа", "Шкала трека"),
            ("  источников   приоритет  ", "Сначала NetEase"),
            ("пульт qr","Пульт телефона по Wi-Fi"), ("свернутым","Запускать свёрнутым"), ("WI-FI","Личная библиотека по Wi-Fi"),
            ("дискорд подпись","Подпись в списке участников"), ("искры ритма","Режим"),
            ("ИИ заметка", "ИИ-подсказки о треках"), ("Слова в волне", "ИИ-подсказки о треках"),
            ("CTRL F","Поиск по настройкам"), ("нормализация", "Выравнивать громкость"),
            ("умная волна", "Умная волна · эксперимент"), ("громкость","Громкость"),
            ("ориентиры", "Калибровка"), ("тренируюсь", "Занятие"), ("язык волна","Быстрый выбор"),
        ] {
            assert_eq!(find(query,false).first().map(|h|h.name),Some(target),"{query}");
        }
        assert!(find(" / ",false).is_empty());
        assert!(find("абвгд1234",false).is_empty());
    }

    #[test]
    fn about_and_license_queries_reach_one_legal_link_and_news_stays_with_updates() {
        for query in ["О приложении","Правовая информация","лицензии","Помощь","Условия использования"] {
            let hits=find(query,false);
            assert_eq!(hits.first().map(|h|(h.tab,h.name)),Some((Account,crate::legal::TITLE)),"{query}");
            assert_eq!(hits.iter().filter(|h|h.name==crate::legal::TITLE).count(),1);
            assert!(!hits.iter().any(|h|h.name=="О приложении"));
        }
        for query in ["Что нового","История изменений","версия asis"] {
            assert_eq!(find(query,false).first().map(|h|h.name),Some("Обновления"),"{query}");
        }
    }

    #[test]
    fn priorities_reveal_the_correct_prerequisite_without_switching_preferences() {
        for enabled in [true,false] {
            for lrclib in [true,false] {
                for netease in [true,false] {
                    let source = lyrics::Sources { enabled, voice:true, lrclib, netease, mogtext:false, netease_first:true, always:true };
                    assert_eq!(lyrics_gate("MogText", source).is_none(), enabled);
                    let blocked = lyrics_gate("Сначала NetEase",source).map(|p|p.0);
                    assert_eq!(blocked, if !enabled {Some("Автопоиск текста")} else if !lrclib {
                        Some("LRCLIB")
                    } else if !netease {Some("NetEase Cloud Music")} else {None});
                    assert_eq!(lyrics_gate("Искать и там, где у Яндекса есть свой текст",source).is_none(),
                        enabled && (lrclib || netease));
                    assert!(source.netease_first && source.always);
                }
            }
        }
    }

    #[test]
    fn measured_offset_is_relative_to_content_in_the_current_window() {
        for (top, y, expected) in [(180.,180.,0.),(90.,463.,361.),(280.,653.,361.)] {
            let mut op = Locate {top:Some(top),target:None};
            op.container(Some(&Id::new(TARGET)),iced::Rectangle::new(iced::Point::new(100.,y), Size::ZERO));
            op.container(Some(&Id::new("other")),iced::Rectangle::default());
            assert!(matches!(op.finish(),Outcome::Some(value) if value == expected));
        }
    }
}
