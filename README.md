# ASIS 1.1.11 для Windows x64

ASIS использует аккаунт Яндекс Музыки для поиска, «Моей волны», коллекции и воспроизведения. Это независимый клиент для Windows на Rust с интерфейсом iced. Доступность музыки зависит от аккаунта и условий сервиса.

[Выпуски ASIS](https://github.com/texnic-customs/ASIS/releases) · [Что нового](CHANGES.md) · [Лицензия](LICENSE)

## Очередь и личная музыка

Команда «Играть следующим» сохраняет порядок нажатий. Часто используемые команды поднимаются внутри своей группы. В меню плейлистов можно загрузить свой MP3 в закрытый плейлист «Моя музыка вне каталога». Перед отправкой ASIS запросит подтверждение. Загрузка экспериментальная.

Для публичных треков ссылка с сайта asis-music.pages.dev может содержать название, исполнителя и идентификатор обложки. Плеер открывает трек по ID из ссылки.

## Управление плеером

Нажмите W или обложку внизу, чтобы развернуть плеер. В тексте песни левая кнопка мыши переходит к строке, правая отмечает её время на текущей позиции. В «Оформлении» доступно шесть стилей шкалы.

После первого запуска ASIS регистрирует ссылки `asis://` для текущего пользователя Windows, если схема свободна или уже связана с ASIS. При открытии ссылки на трек в браузере нажмите «Открыть в ASIS».

## Запуск

В выпуске с Windows-клиентом выберите `ASIS-1.1.11-Windows-x64.exe`. Сохраните его в отдельной папке, куда у вашего пользователя есть право записи. Запустите файл и войдите в свой аккаунт. Для окна входа нужен [Microsoft Edge WebView2 Runtime](https://developer.microsoft.com/en-us/microsoft-edge/webview2/).

Если у текста песни есть таймкоды, подсветка следует им. Для обычного текста нажмите **По ритму**. ASIS оценивает начало строк по длительности трека, слогам, пунктуации и доступным данным о темпе. Кнопки **−** и **+** сдвигают подсветку на полсекунды. **Отключить** возвращает обычный текст. Это приблизительная разметка, она может расходиться с вокалом.

### Данные и обновления

- Для входа ASIS открывает страницу Яндекса. Настройки и данные клиента хранятся в `%LOCALAPPDATA%\ASIS`. Токен в `session.dpapi` защищён [Windows DPAPI](https://learn.microsoft.com/en-us/windows/win32/api/dpapi/nf-dpapi-cryptprotectdata) для текущего пользователя. Код доступа к аккаунту находится в [account.rs](src/account.rs) и [login.rs](src/login.rs). Не передавайте содержимое профиля другим людям.
- За поиск и рекомендации в основном каталоге отвечает Яндекс. При включённых дополнительных каталогах [модуль подмены](src/uncensor.rs) получает списки FckCensorData и Tune через GitHub или jsDelivr. Запрос файла может попасть на сервер, указанный в соответствующем каталоге.
- По умолчанию поиск текста в сторонних сервисах выключен. Чтобы его разрешить, откройте **Настройки → Плеер → Текст песен** и включите **Синхронный текст из LRCLIB и NetEase**. Выберите нужные источники. Для поиска [модуль текстов](src/lyrics.rs) отправляет им название и исполнителя. Режим «По ритму» рассчитывает подсветку на компьютере и работает без этого разрешения, если обычный текст уже получен.
- [Проверка обновлений](src/update.rs) запрашивает последний выпуск `texnic-customs/ASIS` на GitHub. Для Windows нужен отдельный файл с совпадающими версией и именем. Клиент сверяет размер и SHA-256 с данными выпуска. Обновлённый EXE сохраняется рядом со старым. Проверка целостности опирается на данные того же репозитория.

## Сборка из исходников

Подготовьте Windows x64, стабильный Rust для `x86_64-pc-windows-msvc`, Visual Studio Build Tools с компонентами C++ x64 и Windows SDK. [Руководство Rust по MSVC](https://rust-lang.github.io/rustup/installation/windows-msvc.html) перечисляет нужные инструменты.

Откройте PowerShell в каталоге с [Cargo.toml](Cargo.toml). При первом запуске Cargo загрузит зависимости из реестра crates.io. Флаг `--locked` фиксирует версии из [Cargo.lock](Cargo.lock).

```powershell
cargo build --release --locked
```

При стандартном каталоге сборки бинарный файл появится в `target\release\asis-windows.exe`. Для публикации под именем выпуска его можно скопировать в ту же папку под именем `ASIS-1.1.11-Windows-x64.exe`. Установщик NSIS для этого не требуется.

Для сборки 1.1.11 использовано окружение Rust 1.100.1, MSVC 14.51 и Windows SDK 10.0.26100.0. Чтобы повторить параметры оптимизации этой сборки, перед командой [cargo build](https://doc.rust-lang.org/cargo/commands/cargo-build.html) задайте в открытой сессии PowerShell следующие переменные.

```powershell
$env:CARGO_PROFILE_RELEASE_LTO = "false"
$env:CARGO_PROFILE_RELEASE_CODEGEN_UNITS = "16"
$env:CARGO_PROFILE_RELEASE_OPT_LEVEL = "2"
```

[build.rs](build.rs) встраивает значок и сведения о версии. Библиотека `libmpv-2.dll` для встроенного просмотра клипов в дерево не входит. При наличии `vendor\mpv\libmpv-2.dll` сценарий сборки копирует её к исполняемому файлу. Сборка музыки и плеера работает без этой библиотеки.

## Тесты

В том же каталоге выполните [cargo test](https://doc.rust-lang.org/cargo/commands/cargo-test.html). Вторая команда оставляет только проверки примерной разметки текста.

```powershell
cargo test --release --locked
cargo test --release --locked rhythm::tests
```

Модульные тесты проверяют в том числе разбор ответа входа, защиту локальной сессии, выбор источника волны, чтение метаданных выпуска и расчёт времени строк. Для сквозной проверки отдельно нужны вход, воспроизведение и доступ к сети. В исходники не включены готовые сессии, пользовательские записи и аудиофайлы.

## Происхождение и лицензии

В основе Windows-клиента лежит [Tune Native](https://github.com/tune-music/tune-native/tree/d6fa142094bd2d2427c54517028ec6fead46ceda) от участников Tune. Базовая ревизия `d6fa142094bd2d2427c54517028ec6fead46ceda`. Участники ASIS адаптировали клиент 16 декабря 2026 года. Изменения включают собственное оформление, профиль Windows, проверку возврата после входа, выбор волн, текст «По ритму», редактор слов, выбор и экспорт FLAC и обновления с GitHub. Исходный проект и ASIS независимы от Яндекса.

- Код распространяется по [GNU GPL версии 3](LICENSE) с идентификатором `GPL-3.0-only`.
- В [assets/fonts](assets/fonts) находятся производные шрифты Resonant. Действуют лицензии SIL Open Font License 1.1 для [Onest](assets/fonts/Onest-OFL.txt) и [Unbounded](assets/fonts/Unbounded-OFL.txt).
- К исходным темам и маскам меню Tune Native добавлены четыре иллюстрации ASIS для тем «Красная луна», «Новый год», «Вечерняя сакура» и «Аканэ Курокава». Знак ASIS находится в [tune.png](assets/tune.png) и [tune.ico](assets/tune.ico). Имена файлов сохранены для совместимости со сборкой.

<details>
<summary>Прямые зависимости и их лицензии</summary>

Версии всех пакетов и контрольные суммы из реестра перечислены в [Cargo.lock](Cargo.lock). Исходные коды зависимостей загружает Cargo. Ссылки ниже ведут на страницы использованных версий.

| Пакет | Версия | Лицензия |
| --- | --- | --- |
| [aes](https://crates.io/crates/aes/0.9.3) | 0.9.3 | MIT OR Apache-2.0 |
| [base64](https://crates.io/crates/base64/0.23.1) | 0.23.1 | MIT OR Apache-2.0 |
| [ctr](https://crates.io/crates/ctr/0.10.1) | 0.10.1 | MIT OR Apache-2.0 |
| [hmac](https://crates.io/crates/hmac/0.13.0) | 0.13.0 | MIT OR Apache-2.0 |
| [iced](https://crates.io/crates/iced/0.14.0) | 0.14.0 | MIT |
| [image](https://crates.io/crates/image/0.25.10) | 0.25.10 | MIT OR Apache-2.0 |
| [raw-window-handle](https://crates.io/crates/raw-window-handle/0.6.2) | 0.6.2 | MIT OR Apache-2.0 OR Zlib |
| [ring](https://crates.io/crates/ring/0.17.14) | 0.17.14 | Apache-2.0 AND ISC |
| [rodio](https://crates.io/crates/rodio/0.23.0) | 0.23.0 | MIT OR Apache-2.0 |
| [serde_json](https://crates.io/crates/serde_json/1.0.154) | 1.0.154 | MIT OR Apache-2.0 |
| [sha2](https://crates.io/crates/sha2/0.11.1) | 0.11.1 | MIT OR Apache-2.0 |
| [souvlaki](https://crates.io/crates/souvlaki/0.8.3) | 0.8.3 | MIT |
| [symphonia](https://crates.io/crates/symphonia/0.5.5) | 0.5.5 | MPL-2.0 |
| [tao](https://crates.io/crates/tao/0.37.2) | 0.37.2 | Apache-2.0 |
| [tungstenite](https://crates.io/crates/tungstenite/0.28.0) | 0.28.0 | MIT OR Apache-2.0 |
| [ureq](https://crates.io/crates/ureq/3.5.0) | 3.5.0 | MIT OR Apache-2.0 |
| [windows](https://crates.io/crates/windows/0.62.2) | 0.62.2 | MIT OR Apache-2.0 |
| [windows-sys](https://crates.io/crates/windows-sys/0.60.2) | 0.60.2 | MIT OR Apache-2.0 |
| [wry](https://crates.io/crates/wry/0.57.1) | 0.57.1 | Apache-2.0 OR MIT |

</details>
