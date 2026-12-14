<div align="center">

<img src="docs/icon.png" width="112" alt="Koma">

# Koma

**Читалка манги для Android с локальным ИИ-переводом прямо на телефоне.**

Онлайн-источники и локальные CBZ/PDF, персональные подборки, режим «Фокус» и перевод баблов без серверов —<br>в Material 3 Expressive с палитрой из обложки и бережным отношением к памяти и батарее.

<br>

[![Релиз](https://img.shields.io/github/v/release/GXUser7/Koma?include_prereleases&style=flat-square&label=release&labelColor=252F55&color=AABFFF)](https://github.com/GXUser7/Koma/releases/latest)
[![Загрузки](https://img.shields.io/github/downloads/GXUser7/Koma/total?style=flat-square&label=downloads&labelColor=252F55&color=AABFFF)](https://github.com/GXUser7/Koma/releases)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B%20%C2%B7%20arm64--v8a-AABFFF?style=flat-square&labelColor=252F55)](#сборка-из-исходников)
[![Kotlin 2.2](https://img.shields.io/badge/Kotlin-2.2-AABFFF?style=flat-square&labelColor=252F55)](#как-устроено)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203%20Expressive-AABFFF?style=flat-square&labelColor=252F55)](#как-устроено)
[![On-device AI](https://img.shields.io/badge/AI-LiteRT--LM%20%C2%B7%20llama.cpp%20%C2%B7%20ONNX-AABFFF?style=flat-square&labelColor=252F55)](#локальный-перевод-на-телефоне)

<br>

[Возможности](#возможности) &nbsp;·&nbsp; [Локальный перевод](#локальный-перевод-на-телефоне) &nbsp;·&nbsp; [Источники и трекеры](#источники-трекеры-и-хранение) &nbsp;·&nbsp; [Экраны](#экраны) &nbsp;·&nbsp; [Как устроено](#как-устроено) &nbsp;·&nbsp; [Сборка](#сборка-из-исходников)

<br>

<!-- Баннер (4–5 экранов в ряд, как в YouCloud и Yumi): положи изображение в docs/banner.png и раскомментируй -->
<!-- <img src="docs/banner.png" width="100%" alt="Обзор, Полка, Карточка манги, Читалка с переводом и Офлайн и ИИ"> -->
<sub><i>[ Место для баннера: <code>docs/banner.png</code> ]</i></sub>

</div>

<br>

## Почему Koma

<table>
  <tr>
    <td width="33%" valign="top">
      <h3>Перевод прямо на телефоне</h3>
      Поиск баблов, чтение японского, английского, корейского и китайского текста и перевод на русский работают локально — через LiteRT-LM, llama.cpp, ONNX и ML Kit, без подписок и отправки страниц на чужие серверы.
    </td>
    <td width="33%" valign="top">
      <h3>20 источников и свои книги</h3>
      MangaDex, ReManga и ещё 18 встроенных парсеров для RU, EN, JA, KO и ZH, подборки AniList с рекомендациями по вашей полке, плюс импорт локальных CBZ, ZIP, PDF и папок с изображениями.
    </td>
    <td width="33%" valign="top">
      <h3>Material 3 Expressive без шума</h3>
      Динамическая палитра Material You и цвета из обложки в карточке тайтла, парящий док, сегментированные списки, шрифты Unbounded и Onest и чистый арт без нагромождения плашек.
    </td>
  </tr>
</table>

<br>

## Возможности

<table>
  <tr>
    <td width="62%" valign="middle">

### Обзор, рекомендации и поиск

- **«На пике сегодня»:** центрированная карусель обложек с мягким фоновым свечением без затемнения поверх арта — открыть или убрать на полку можно в одно касание.
- **Локальный профиль вкуса:** Koma анализирует жанры и историю чтения прямо в Room и собирает полки «Для тебя по полке» (или «Выбор редакции · 8.5+» на пустой полке), «Похоже на …», «Скрытые жемчужины» и «Свежие релизы».
- **Быстрый поиск под большим пальцем:** плавающая нижняя строка поиска мягко скрывается при прокрутке и ищет сразу по выбранным источникам и AniList с дозагрузкой страниц.
- **Фильтры каталога:** сортировка (популярные, рейтинг, новые, обновлённые), тип (`Манга JP`, `Манхва KR`, `Маньхуа CN`, `Ваншот`), статус выхода, 16 жанров и фильтр по конкретному источнику.

</td>
    <td width="38%" align="center">
      <!-- Положи скриншот в docs/screenshots/discover.png и раскомментируй: -->
      <!-- <img src="docs/screenshots/discover.png" width="260" alt="Обзор: карусель «На пике сегодня» и персональные полки"> -->
      <sub><i>[ Скриншот: Обзор<br><code>docs/screenshots/discover.png</code> ]</i></sub>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td width="38%" align="center">
      <!-- Положи скриншот в docs/screenshots/details.png и раскомментируй: -->
      <!-- <img src="docs/screenshots/details.png" width="260" alt="Карточка манги с динамической палитрой из обложки"> -->
      <sub><i>[ Скриншот: Карточка манги<br><code>docs/screenshots/details.png</code> ]</i></sub>
    </td>
    <td width="62%" valign="middle">

### Полка, карточка манги и «Новое»

- **Карточка в цветах обложки:** размытый фон и собственная акцентная палитра, извлечённая прямо из обложки тайтла (`Palette`).
- **Главное действие в одно касание:** `SplitButton` продолжает чтение с нужной главы, а выпадающее меню ставит в очередь пакетную загрузку или скачивание с предпереводом до 5 глав (или открывает главу в оригинале).
- **Быстрые переключатели:** `В полке`, `Следить`, `Авто RU` (автоматически скрывается для русской манги), сохраняемая сортировка глав «Сначала новые / Сначала старые», автоскачивание новых глав, переключение языка перевода глав, **Глоссарий** тайтла и привязка **AniList / Shikimori**.
- **Библиотека («Полка»):** карточка быстрого продолжения чтения, фильтры `Все / Читаю / Скачано / Новые`, поиск по полке, переключение сетки `3 / 2` колонки, бейдж новых глав и полоска прогресса.
- **Лента «Новое»:** группировка свежих глав по дням, фоновая проверка через `WorkManager` каждые `6 / 12 / 24 ч` (с опцией «Только по Wi-Fi»), кнопка ручной проверки и уведомления о выходах.

</td>
  </tr>
</table>

<table>
  <tr>
    <td width="62%" valign="middle">

### Читалка и перевод поверх баблов

- **Неразрушающий векторный оверлей:** исходные сканы на диске не изменяются. Цвет заливки каждого бабла вычисляется по медиане пикселей его границы, а русский текст сам подбирает кегль и переносы без разрыва слов — узкие вертикальные японские реплики аккуратно расширяются, не перекрывая соседей.
- **Подсмотреть оригинал:** удерживайте палец на любом бабле — перевод временно исчезнет и покажет оригинальный скан под ним.
- **Три классических режима чтения:** `Манга ←` (справа налево), `Вебтун ↓` (непрерывная вертикальная лента без разрывов) и `Полотно` (слева направо), с плавным зумом и сабсэмплингом (`Coil 3` + `Telephoto`).
- **Полный контроль из HUD:** тап по центру убирает панели; сверху — переключатель `Перевод`, повторный перевод страницы и шторка с выбором языка (`JA / EN / KO / ZH / RU`), модели, глоссария и предперевода всей главы; снизу — слайдер Material 3 Expressive с номером страницы и статусом фонового перевода.

</td>
    <td width="38%" align="center">
      <!-- Положи скриншот в docs/screenshots/reader-translated.png и раскомментируй: -->
      <!-- <img src="docs/screenshots/reader-translated.png" width="260" alt="Читалка с векторным переводом на русский"> -->
      <sub><i>[ Скриншот: Читалка с переводом<br><code>docs/screenshots/reader-translated.png</code> ]</i></sub>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td width="38%" align="center">
      <!-- Положи скриншот в docs/screenshots/reader-focus.png и раскомментируй: -->
      <!-- <img src="docs/screenshots/reader-focus.png" width="260" alt="Режим «Фокус»: умная камера и карточка реплики"> -->
      <sub><i>[ Скриншот: Режим «Фокус»<br><code>docs/screenshots/reader-focus.png</code> ]</i></sub>
    </td>
    <td width="62%" valign="middle">

### Режим «Фокус»

- **Оригинальный арт остаётся чистым:** четвёртый режим чтения не рисует текст поверх иллюстрации. Умная камера с пружинной анимацией плавно наводится на каждый бабл по очереди и подсвечивает его мягким спотлайтом.
- **Карточка реплики сама уходит с пути:** русский текст выезжает на противоположную сторону экрана (`Сбоку` или `Снизу` под большой палец), а для широких центральных баблов автоматически уклоняется по вертикали.
- **Чтение в одно касание:** тапы по краям листают реплики по порядку чтения и сами переходят на следующую или предыдущую страницу; двойной тап открывает страницу целиком, а оригинал реплики включается прямо в карточке.

</td>
  </tr>
</table>

<table>
  <tr>
    <td width="62%" valign="middle">

### Офлайн и ИИ на устройстве

- **Выбор модели в одно касание:** переключение между установленными моделями с отображением активного ускорителя (`LiteRT GPU / NPU / CPU`, `Vulkan GPU`, `OpenCL GPU`, `ARM CPU`) и живой шкалой бюджета ОЗУ.
- **Честный загрузчик весов:** модели не вшиты в APK, скачиваются с Hugging Face с докачкой (`HTTP Range`), паузой, удалением и проверкой контрольной суммы **SHA-256**.
- **Очередь предперевода:** ставьте на скачивание и перевод целые главы с живым отображением этапа, страниц и баблов прямо на экране и в уведомлении, ставьте на паузу, запускайте задачу кнопкой «Сейчас» или оставьте автоматические загрузки ждать зарядку.
- **Контроль места и локальный импорт:** наглядная шкала занятого хранилища (модели, CBZ и книги, кэш), очистка кэша одной кнопкой и импорт `.cbz`, `.zip`, `.pdf` и папок прямо из шапки экрана.

</td>
    <td width="38%" align="center">
      <!-- Положи скриншот в docs/screenshots/offline-ai.png и раскомментируй: -->
      <!-- <img src="docs/screenshots/offline-ai.png" width="260" alt="Офлайн и ИИ: выбор модели, бюджет ОЗУ и очередь"> -->
      <sub><i>[ Скриншот: Офлайн и ИИ<br><code>docs/screenshots/offline-ai.png</code> ]</i></sub>
    </td>
  </tr>
</table>

<br>

## Экраны

<!--
Чеклист скриншотов для README (положи файлы в docs/ и раскомментируй <img>):
- docs/banner.png                         — общий баннер (4–5 экранов в ряд)
- docs/screenshots/discover.png           — Обзор (карусель и подборки)
- docs/screenshots/details.png            — Карточка манги (палитра из обложки)
- docs/screenshots/reader-translated.png  — Читалка с русским переводом
- docs/screenshots/reader-focus.png       — Режим «Фокус»
- docs/screenshots/offline-ai.png         — Офлайн и ИИ (модели, ОЗУ, очередь)
- docs/screenshots/shelf.png              — Полка (Библиотека)
- docs/screenshots/updates.png            — Новое (лента глав)
- docs/screenshots/reader-original.png    — Оригинал / сравнение до перевода
- docs/screenshots/settings.png           — Настройки, источники и трекеры
-->

<table>
  <tr>
    <td align="center" width="25%">
      <!-- <img src="docs/screenshots/shelf.png" width="190" alt="Полка (Библиотека)"> -->
      <sub><i>[ <code>shelf.png</code> ]</i></sub><br>
      <sub><b>Полка</b></sub>
    </td>
    <td align="center" width="25%">
      <!-- <img src="docs/screenshots/updates.png" width="190" alt="Новое — свежие главы"> -->
      <sub><i>[ <code>updates.png</code> ]</i></sub><br>
      <sub><b>Новое</b></sub>
    </td>
    <td align="center" width="25%">
      <!-- <img src="docs/screenshots/reader-original.png" width="190" alt="Читалка — оригинал страницы"> -->
      <sub><i>[ <code>reader-original.png</code> ]</i></sub><br>
      <sub><b>Оригинал</b></sub>
    </td>
    <td align="center" width="25%">
      <!-- <img src="docs/screenshots/settings.png" width="190" alt="Настройки, источники и трекеры"> -->
      <sub><i>[ <code>settings.png</code> ]</i></sub><br>
      <sub><b>Настройки</b></sub>
    </td>
  </tr>
</table>

<br>

## Локальный перевод на телефоне

Перевод разбит на два независимых этапа с кэшированием в Room:

1. **Детекция баблов и OCR:** для японского (`JA`) `Comic Text Detector` (ONNX, ~90 МБ) находит баблы, а `Manga OCR int8` (ONNX, ~127 МБ) читает вертикальный текст и фуригану; для `EN`, `KO` и `ZH` используется быстрый прямой `Google ML Kit Text Recognition v2` с фильтрацией SFX и склейкой строк. Координаты, цвет фона и распознанный текст сохраняются отдельно: при смене переводчика OCR повторно не запускается.
2. **Контекстный перевод страницы:** модель переводит баблы с учётом жанров, предыдущих реплик и **глоссария тайтла** (имена персонажей, термины и пояснения), а пустые знаки/SFX пропускаются мгновенно без вызова LLM. Для батч-моделей строгая грамматика / JSON-схема фиксирует соответствие ID реплик, а для `TranslateGemma4 Sub` и `PLaMo-3` используется нативный контекстный формат с переиспользованием KV-кэша. Готовая страница рендерится из Room вообще без загрузки моделей.

### Доступные профили перевода

| Профиль | Движок и формат | Размер | Рекомендуемое ОЗУ | Особенности |
| --- | --- | --- | --- | --- |
| **TranslateGemma4 Sub · E4B** | llama.cpp GGUF `Q4_K_XL` · Vulkan GPU / CPU | 4.77 ГБ | 12–16 ГБ | Живой диалог SubWave (`EN` и `JA`) · плавный Vulkan без лагов |
| **PLaMo-3 · 2B (JA/EN)** | llama.cpp GGUF `Q4_K_M` · Vulkan GPU / CPU | 1.68 ГБ | 6–8+ ГБ | Живой художественный перевод манги, особенно сильна в японском |
| **Hy-MT3 · 7B** | llama.cpp GGUF `Q4_K_M` · Vulkan / OpenCL GPU / CPU | 4.79 ГБ | 12–16 ГБ | Студийное качество на оба языка · GPU / ночной предперевод |
| **Hy-MT3 · 1.8B GPU** *(по умолчанию)* | LiteRT-LM `int8` · GPU / CPU | 1.70 ГБ | 6–8+ ГБ | Быстрый GPU без лишнего нагрева |
| **Hy-MT3 · 1.8B CPU** | llama.cpp GGUF `Q4_K_M` · Vulkan GPU / CPU | 1.26 ГБ | 6+ ГБ | Универсальный компактный профиль для любых телефонов |
| **Google ML Kit** | On-device Translate | ~30 МБ / язык | < 1 ГБ | Мгновенный перевод без скачивания LLM |

### Фон, нагрев и работа с памятью

- **Упреждающий перевод без перезагрузок:** пока вы читаете страницу `N`, Koma заранее готовит `N+1` и `N+2`. При достаточном запасе ОЗУ OCR и LLM не вытесняют друг друга, а при нехватке памяти OCR заранее прогоняет окно страниц пачкой перед разовой загрузкой переводчика.
- **Авто-OCR сразу после скачивания:** после загрузки любой нерусской главы (если OCR-модели уже скачаны) Koma автоматически находит и распознаёт баблы в кэш Room — при открытии главы перевод стартует мгновенно, без паузы на OCR.
- **Надёжный фон при сворачивании:** если свернуть Koma во время перевода в читалке, активная страница и буфер наперёд (`N..N+2`) передаются в `ForegroundService` (`dataSync`), гарантированно допереводятся в фоне и сразу освобождают память.
- **Эко-режим в фоне:** в фоновом режиме автоматически снижается число потоков CPU в `llama.cpp` и ONNX, выставляется фоновый приоритет потоков и включаются адаптивные паузы между страницами по датчику нагрева Android — телефон остаётся отзывчивым и не перегревается, пока вы пользуетесь другими приложениями.
- **Ленивая загрузка и чистая выгрузка из ОЗУ:** при запуске приложения, просмотре полок, чтении русской манги, уже переведённых страниц или страниц без текстовых баблов LLM в память не загружается. При закрытии читалки, переключении на RU или выходе из приложения (если нет фоновой задачи) модель освобождается из RAM мгновенно; одновременно в памяти находится не более одной LLM.
- **Очередь предперевода:** единый воркер `WorkManager` последовательно обрабатывает выбранные главы, умеет переводить уже скачанные CBZ полностью без сети и поддерживает настройку «Предпереводить только на зарядке» для автозагрузок.

Подробности ML-конвейера и воспроизведения проверок на ПК — в [docs/ml.md](docs/ml.md).

<br>

## Источники, трекеры и хранение

- **Онлайн-источники:** отдельный клиент **MangaDex API v5** и 19 встроенных парсеров из [`kotatsu-parsers-redo`](https://github.com/Kotatsu-Redo/kotatsu-parsers-redo) для пяти языков — включая **ReManga**, ReadManga, Desu.me, MangaBuff, Webtoons, GuyaCubari, Danke, Rawkuma, NicoVideo Seiga, Naver Webtoon, Komiic, Baozimh, Manhuagui и WeebDex. Подборки и рекомендации строятся через **AniList GraphQL** с автоматическим резервом на MangaDex и ReManga.
- **Зеркала и ручная проверка:** для каждого источника задаётся приоритет и свой домен/зеркало. Встроенный `WebView` с общим `CookieManager` позволяет войти в свой аккаунт на площадке (например, для личных глав на ReManga) и вручную пройти проверку при HTTP 403/503 — фоновые веб-сценарии отключены.
- **Локальные книги:** импорт `.cbz`, `.zip`, `.pdf` (рендеринг через системный `PdfRenderer`) и папок с картинками через Android SAF. Локальные книги попадают на общую полку и переводятся так же, как онлайн-главы.
- **Трекеры AniList и Shikimori:** вход через OAuth2 в Chrome Custom Tabs (`koma://oauth/anilist`, `koma://oauth/shikimori`, с PKCE для Shikimori), хранение токенов в `EncryptedSharedPreferences` (Android Keystore AES-256-GCM), автоматическая синхронизация прочитанных глав, статуса и оценки с офлайн-очередью в Room.
- **Офлайн-хранилище и бэкап:** скачанные главы сохраняются как одиночные архивы `.cbz` (`ZipEntry.STORED` без повторного сжатия) со случайным доступом к страницам без распаковки. В настройках есть экспорт и импорт JSON-бэкапа полки, статусов и позиций чтения.

Подробности по источникам и хранилищу — в [docs/sources.md](docs/sources.md) и [docs/storage.md](docs/storage.md).

<br>

## Приватность

**Телеметрии, рекламы и аналитики нет.** Облачный бэкап Android выключен (`allowBackup="false"`), открытый HTTP-трафик запрещён, токены трекеров зашифрованы через Android Keystore. Страницы манги, распознанный текст и переводы никогда не отправляются на внешние серверы — сеть используется только для обращения к выбранным вами каталогам, синхронизации подключённого трекера и разового скачивания весов моделей с Hugging Face (и языковых модулей ML Kit).

<br>

## Как устроено

| | |
| --- | --- |
| **Язык и интерфейс** | Kotlin 2.2, Jetpack Compose, Material 3 Expressive (`1.5`), Dynamic Color + `Palette`, `Unbounded` и `Onest` |
| **Читалка** | Coil 3 + Telephoto (`ZoomableAsyncImage`), векторный оверлей на `Canvas` + `TextMeasurer`, режим «Фокус» с пружинной камерой |
| **Локальные LLM** | `LiteRT-LM` (GPU / NPU / CPU) и `llama.cpp` через NDK/JNI (`arm64-v8a`, Vulkan GPU с низкоприоритетным пейсингом, Arm KleidiAI, динамический Adreno OpenCL GPU) |
| **Детекция и OCR** | ONNX Runtime Mobile (`Comic Text Detector`, `Manga OCR int8`) и Google ML Kit Text Recognition v2 / Translate |
| **Источники и сеть** | OkHttp 5, MangaDex API v5, `kotatsu-parsers-redo`, AniList GraphQL, общий `CookieManager` с встроенным `WebView` |
| **Хранилище и фон** | Room (KSP), DataStore, WorkManager (`ChapterUpdateWorker`, `DownloadAndTranslateWorker`, `SyncWorker`), `ReaderBackgroundService` (`dataSync`), `ZipFile` CBZ, `PdfRenderer` |
| **Трекеры и DI** | Koin 4, OAuth2 через Chrome Custom Tabs, Android Keystore (`EncryptedSharedPreferences`) |

```mermaid
graph TD
    UI["Compose UI (M3 Expressive)"] --> VM["KomaModel и ReaderSessionController"]
    VM --> SRC["Sources (MangaDex · Kotatsu · AniList)"]
    VM --> REC["RecommendationEngine"]
    VM --> STORE["Storage и Room DB"]
    VM --> TRK["Trackers (AniList · Shikimori)"]
    STORE --> CBZ["CBZ / PDF и LocalSource"]
    STORE --> WRK["WorkManager и ReaderBackgroundService"]
    STORE --> ML["MangaTranslator"]
    WRK --> ML
    ML --> OCR["ONNX Runtime (Detector · Manga OCR) и ML Kit"]
    ML --> LLM["LiteRT-LM и llama.cpp JNI (Vulkan · KleidiAI · OpenCL)"]
    ML --> MM["ModelManager (Hugging Face · SHA-256)"]
```

- **`ui/` (`Discover`, `Shelf`, `Details`, `Reader`, `FocusReader`, `Offline`, `Settings`)** — экраны приложения, палитра из обложки, векторный оверлей и камера режима «Фокус».
- **`sources/`** — `MangaDex`, обёртка `kotatsu-parsers-redo`, `RecommendationEngine`, доменные зеркала и лимитер потоков по хосту.
- **`storage/`** — Room DAO, CBZ-архиватор, локальный SAF-импорт, JSON-бэкап, единая очередь `WorkManager` и `ReaderBackgroundService`.
- **`ml/` и `cpp/`** — менеджер моделей, последовательный конвейер OCR → LLM, управление памятью/нагревом (`PowerMode`) и нативный мост `llama.cpp` (`bridge.cpp`).
- **`trackers/`** — OAuth2-авторизация, шифрованное хранилище токенов и отложенная синхронизация прогресса.

<br>

## Сборка из исходников

Понадобятся **JDK 21**, **Android SDK 37**, **Android NDK `28.2.13676358`** и **CMake `3.31.6`** (плюс Python 3 для сборки опционального динамического модуля Adreno OpenCL; чтобы собрать без OpenCL, передайте `-DKOMA_OPENCL=OFF`).

```bash
git clone https://github.com/GXUser7/Koma.git
cd Koma
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Для релизной сборки с минификацией (`R8`):

```bash
./gradlew :app:assembleRelease
```

При первой сборке CMake сам скачивает и проверяет по хешам закреплённые архивы `llama.cpp`, `Arm KleidiAI` и заголовки/загрузчик OpenCL в кэш `.gradle/koma/`. Веса ML-моделей в APK не попадают — они загружаются уже в приложении.

Чтобы заранее прописать OAuth-ключи **AniList** и **Shikimori** в `BuildConfig`, добавьте их в `local.properties` (или введите позже прямо в настройках трекеров внутри приложения; redirect URI — `koma://oauth/anilist` и `koma://oauth/shikimori`):

```properties
anilist.client_id=...
anilist.client_secret=...
shikimori.client_id=...
shikimori.client_secret=...
```

<br>

---

<sub>В проекте используются <a href="https://github.com/Kotatsu-Redo/kotatsu-parsers-redo">kotatsu-parsers-redo</a> (GNU GPL v3.0), <a href="app/src/main/cpp/LICENSE.llama.cpp">llama.cpp</a> (MIT), <a href="licenses/material-symbols.txt">Material Symbols</a> (Apache-2.0) и шрифты Unbounded и Onest. Веса локальных моделей загружаются отдельно с Hugging Face и Google Play Services и подчиняются лицензиям их авторов (включая условия Gemma для моделей Gemma 4). Koma — независимый клиент и не связан с MangaDex, ReManga, AniList, Shikimori или другими площадками.</sub>
