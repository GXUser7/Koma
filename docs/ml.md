# Локальный перевод Koma

## Проверка 13 декабря 2026 г.

На ПК обработана японская страница 1125 × 1600 из главы 128, стр. 4, полученная через встроенный источник Rawkuma. Хеш входного JPEG по SHA-256 — `38e35e64ff501ea7130c8c36f3382ac5e7832aaa9ea8e058c3393b3112d5055c`. Оригинал и веса находятся вне исходников.

| Проверка | Результат |
|---|---|
| Comic Text Detector и Manga OCR int8 | 4 текстовых блока, прочитаны все 4, справа налево по рядам |
| NLLB-200 int8 | Получено 4 русских реплики. «取引成立後» → «После сделки.» |
| Qwen3-1.7B Q4_K_M | Один запрос на страницу, 4 из 4 ID сохранены. «取引成立後» → «После заключения сделки» |
| Загрузчик ModelManager | Докачал последние 65 536 байт реального детектора, получил HTTP 206, проверил SHA-256 и удалил файл по запросу |
| Gradle, PipelineTest | 7 тестов, 0 ошибок, 0 пропущено |
| Android arm64-v8a | В библиотеке `libkoma_llama.so` проверен экспорт JNI-функций `open`, `generate` и `release` |
| Содержимое APK | В `lib/arm64-v8a/` найдены `libkoma_llama.so`, `libonnxruntime.so`, `libonnxruntime4j_jni.so`. Веса с расширениями `.onnx`, `.gguf`, `.tflite` отсутствуют |

**Ограничение качества.** При сравнении со сканом видно, что обе модели искажают смысл последней реплики с именем Шеридан. Грамматика фиксирует форму ответа и соответствие ID. Точность перевода зависит от модели и контекста.

На этой машине доступны [результат NLLB](../.work/live/nllb-ja.json), [результат Qwen](../.work/live/qwen-ja.json) и [грамматика страницы](../.work/live/batch.gbnf). Эти файлы исключены из Git. В JSON сохранены размеры изображения, координаты, цвет, исходные реплики и полученный перевод.

Вывод проверки докачки в отдельной пустой папке с сохранённым началом файла детектора

```text
ModelState(downloaded=94604220, installed=false, running=false, error=null)
GET huggingface.co bytes=94604220- -> 302 null
GET us.aws.cdn.hf.co bytes=94604220- -> 206 bytes 94604220-94669755/94669756
ModelState(downloaded=94669756, installed=true, running=false, error=null)
Deleted
```

Проверка на ПК выполнялась с JDK 21, ONNX Runtime 1.22.0 для JVM, heap 256 МиБ и официальным [llama.cpp b8999 для Windows x64](https://github.com/ggml-org/llama.cpp/releases/tag/b8999). Нативные выделения памяти находятся за пределами Java heap. Измерять потребление памяти Android по этой величине нельзя. В рамках этого прогона не тестировались Android UI, Room, JNI на телефоне, ML Kit и TranslateGemma.

## Воспроизведение на ПК

1. Запустить `gradlew.bat :app:testDebugUnitTest`. Результат тестов модуля хранится в `app/build/test-results/testDebugUnitTest/TEST-app.koma.reader.ml.PipelineTest.xml`.
2. В отдельной папке собрать проверенные по [манифесту](../app/src/main/java/app/koma/reader/ml/Models.kt) файлы из `detector`, `mangaocr` и `nllb` на одном уровне. Для проверки нужны реальный скан JA и все семь файлов, включая `vocab.txt` и `tokenizer.json`.
3. Запустить точку входа [LiveModels](../app/src/test/java/app/koma/reader/ml/LiveModels.kt) на JVM. В classpath включить скомпилированные основные и тестовые классы, Kotlin stdlib, coroutines, serialization JSON, Gson, а перед Android-артефактом ORT поставить `com.microsoft.onnxruntime:onnxruntime:1.22.0`. Параметры программы — папка моделей, путь к скану, путь к выходному JSON. ImageIO и Java2D заменяют загрузку и ресайз Android Bitmap. Детектор, декодеры, сортировка, BPE и этапы обработки взяты из приложения.
4. Для ветки Qwen использовать созданные рядом с результатом `prompt.txt` и `batch.gbnf`. Запустить `llama-completion -m Qwen3-1.7B-Q4_K_M.gguf -f prompt.txt --grammar-file batch.gbnf --no-conversation --no-display-prompt --no-warmup -t 4 -c 4096 -b 256 -ub 128 --temp 0 -n 400`. Ответ до служебного маркера CLI `[end of text]` обрабатывает `Batch.parse`.

## Исполнение в приложении

Модели устанавливаются при первом использовании или через раздел «Офлайн и ИИ». Для их получения нужна сеть. Приготовленные изображения и реплики остаются на устройстве. Скан обрабатывается перекрывающимися фрагментами до 2048 px. Детектор отдаёт прямоугольники текста. Их положение хранится в долях ширины и высоты страницы, цвет вычисляется по медиане 128 образцов с границы каждого прямоугольника.

Общий для воркеров и читалки `Mutex` сериализует обработку. До загрузки переводчика закрываются сессии детектора и распознавания и освобождаются битмапы. Этап OCR сохраняется в Room отдельно. При сбое перевода его можно использовать повторно. При готовом кэше не требуется запускать модели. NLLB последовательно загружает энкодер и декодер. Для BPE используется словарь закреплённой ревизии и нормализация NFKC. Длинные реплики разбиваются на фрагменты до 36 токенов. GGUF выгружается после страницы, включая отмену или ошибку.

| Компонент | Артефакт и условия |
|---|---|
| Детектор и японский OCR | [Comic Text Detector и Manga OCR](https://huggingface.co/kuanhusn/mangayaku-onnx-int8), GPL-3.0 для детектора и Apache-2.0 для OCR |
| EN, KO, ZH | [Google ML Kit Text Recognition v2](https://developers.google.com/ml-kit/vision/text-recognition/v2/android), языковые модули устанавливают сервисы Google Play |
| Быстрый перевод | [ML Kit Translate](https://developers.google.com/ml-kit/language/translation/android) скачивает свои языковые пакеты при первом запросе |
| Дополнительный прямой перевод | [NLLB-200 distilled 600M](https://huggingface.co/Xenova/nllb-200-distilled-600M), CC BY-NC 4.0 |
| Умный перевод | [Qwen3-1.7B](https://huggingface.co/unsloth/Qwen3-1.7B-GGUF) или [TranslateGemma 4B](https://huggingface.co/Menterium/translategemma-4b-it-GGUF), для второй модели действуют [условия Gemma](https://ai.google.dev/gemma/terms) |

Для пяти загружаемых приложением комплектов закреплены ревизии, длины файлов и SHA-256. Файлы под `filesDir/models/<id>` переименовываются из `.part` после проверки. При восстановлении используется HTTP Range. Если сервер возвращает полный файл, запись начинается с нуля. Пакетами Google управляет SDK Google.

CMake получает [исходники llama.cpp](https://github.com/ggml-org/llama.cpp/tree/b97ebdc98f6053604a19d861c08d8087601b96e0) и проверяет SHA-256 архива. Для сборки без сети предварительно нужен этот архив в `.gradle/koma/llama-b97ebdc98f6053604a19d861c08d8087601b96e0.tar.gz`. В сборке arm64 по умолчанию используется NEON dotprod. На старом CPU без dotprod доступен быстрый профиль. Для сборки с базовым NEON можно передать CMake `-DKOMA_DOTPROD=OFF`.

