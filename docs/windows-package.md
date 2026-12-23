# Сборки Windows x64

`ArchiveCompress.exe` для пользователей собирается из образа приложения `jpackage` и самораспаковывающегося модуля LZMA SDK по схеме PCinventory. EXE содержит Java 25 и нативные утилиты. Он извлекает файлы во временный каталог, открывает Swing и удаляет извлечённые файлы после выхода. Требуется доступ на запись во временную папку пользователя. [LZMA SDK](https://www.7-zip.org/sdk.html)

Локальная сборка включает Java 25.0.5.1 и два запускателя. После извлечения всего ZIP графическое окно открывается через `ArchiveCompress.exe`. Для консоли используется `archive-compress.exe`. В приложении нужна отдельная папка назначения на локальном NTFS.

## Сборка

Для локальной сборки запустите `build-exe.cmd`. Для сборки без запуска тестов используйте `build-exe-notests.cmd`. Готовый `ArchiveCompress.exe` и его SHA-256 сохраняются рядом с командными файлами. Если Windows запрещает заменить существующий EXE, новый файл получает имя `ArchiveCompress-build-*.exe` в той же папке. Для сборки нужны PowerShell 7, Maven, GitHub CLI и 7-Zip. Зависимости скачиваются и проверяются по SHA-256, загрузки повторно используются между сборками.

```powershell
mvn verify
./scripts/package-windows.ps1 -Destination 'C:/Builds/ArchiveCompress' -ToolsDirectory 'C:/Builds/ArchiveTools'
```

Скрипт использует `JAVA_HOME` и `jpackage` из указанной версии JDK. Для другого проверенного JDK передайте его точную версию через `-ExpectedJavaVersion`. Скрипт создаёт `ArchiveCompress-windows-x64.zip` в папке назначения. [Документация jpackage для Java 25](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jpackage.html)

Для однофайловой сборки передайте дополнительно `-SfxStub` с путём к `bin/7zSD.sfx` из LZMA SDK 26.06 и `-SevenZip` с путём к 7-Zip сборочной машины. Скрипт создаёт `ArchiveCompress.exe` и `ArchiveCompress.exe.sha256`. Локально проверены запуск окна из одного файла, ZIP с кириллическим именем и удаление извлечённого образа после завершения приложения.

## Автоматические релизы

Workflow `Release Windows EXE` запускается после изменений кода или сборки в `master`. Доступен и ручной запуск. Сборка Windows сверяет SHA-256 дистрибутивов, выполняет `mvn verify`, извлекает образ из EXE и проверяет сжатие и распаковку документа. После повторной сверки SHA-256 отдельное задание публикует `ArchiveCompress.exe` и `ArchiveCompress.exe.sha256` как предварительный релиз `windows-build-<номер>.<попытка>`. [GitHub Releases](https://github.com/ViachaslauStrelnikau/ArchiveComressor/releases)

Для сборки со сжатием документов и изображений в `-ToolsDirectory` передайте `7z.exe`, `7z.dll`, `jpegtran.exe`, DLL из той же сборки libjpeg-turbo и `oxipng.exe`. Папка `licenses` из того же каталога помещается рядом с утилитами. Запускатели ищут встроенные утилиты независимо от текущей папки. `ARCHIVE_COMPRESS_TOOLS` задаёт явный путь для локального прогона.

## Локальный EXE с видео

Оба командных файла требуют статический комплект FFmpeg для Windows x64. Распакуйте его в `tools/ffmpeg` рядом со скриптами сборки или укажите другой путь через `ARCHIVE_COMPRESS_VIDEO_KIT`. В корне комплекта нужен `LICENSE.txt`, в каталоге `bin` — `ffmpeg.exe` и `ffprobe.exe` одной версии. Сборка FFmpeg должна включать `libx265` и `libvmaf`.

```powershell
$env:ARCHIVE_COMPRESS_VIDEO_KIT = 'C:/Builds/ffmpeg-win64-gpl'
.\build-exe.cmd
```

Переменная поддерживается и в `build-exe-notests.cmd`. При прямом запуске `scripts/package-windows.ps1` передайте путь параметром `-VideoKit`. Две утилиты и текст лицензии попадут внутрь EXE. В отсутствие утилит движок копирует видео и фиксирует причину в отчёте.

Для сборки GitHub Actions задайте две переменные репозитория `ARCHIVE_COMPRESS_FFMPEG_KIT_URL` и `ARCHIVE_COMPRESS_FFMPEG_KIT_SHA256`. Укажите HTTPS-адрес утверждённого ZIP-комплекта и его SHA-256. В корне ZIP должны находиться `LICENSE.txt`, `ffmpeg-source.zip` и каталог `bin` с файлами `ffmpeg.exe` и `ffprobe.exe`. В архив исходников включите соответствующие исходники FFmpeg и встроенных библиотек, уведомления и сценарии сборки. Перед настройкой переменных проверьте условия распространения выбранного комплекта и применимость лицензирования HEVC.

Если заданы обе переменные, workflow проверяет SHA-256 комплекта, создаёт контрольный ролик через `libx264`, проверяет сжатие в HEVC из упакованного EXE и публикует `ffmpeg-source.zip` рядом с EXE. Если задана одна переменная, сборка завершается ошибкой. Если обе пусты, workflow выпускает сборку с копированием видео.

Комплект для Windows x64 содержит статическую сборку BtbN `n8.1.4-43-gfc652537fd-20261222`. Архив исходников содержит коммит FFmpeg `fc652537fd46691a7f29c9dcd2de4aaca45cec6f`, сценарии BtbN и 97 архивов зависимостей из того же прогона. Для двух архивов удалены служебные данные Git. Проверка подтвердила совпадение исходных файлов, прав доступа и целей ссылок. SHA-256 комплекта — `8fbe4d9dbb0788b18f1a13da02ace892c111f67ab798412542cc3c76bd2f400c`. [Комплект FFmpeg](https://github.com/ViachaslauStrelnikau/ArchiveComressor/releases/tag/ffmpeg-kit-n8.1.4-43-gfc652537fd) · [Прогон BtbN](https://github.com/FFmpeg-Builds/FFmpeg-Builds/actions/runs/51053458427)

Проверены скачанный публичный EXE, его SHA-256, встроенные `ffmpeg.exe` и `ffprobe.exe` и SHA-256 опубликованного архива исходников. На контрольном ролике сборка `windows-build-48.1` преобразовала H.264 в HEVC и уменьшила размер с 212 771 до 69 610 байт. Длительность и количество кадров совпали, 1 с и 25 кадров. [Публичная сборка](https://github.com/ViachaslauStrelnikau/ArchiveComressor/releases/tag/windows-build-48.1) · [Прогон GitHub Actions](https://github.com/ViachaslauStrelnikau/ArchiveComressor/actions/runs/51277355578)

## Локальная приёмка

- Из распакованного ZIP открыто графическое окно. Консоль проверена с пустым `JAVA_HOME`, без Java в `PATH` и из другой рабочей папки.
- В распакованной сборке проверены 7-Zip 25.01, libjpeg-turbo 3.2.1 и Oxipng 10.2.1. ZIP документа с кириллицей в имени извлечён штатным `Expand-Archive`. SHA-256 исходника и извлечённого файла совпали.
- Запускатели используют UTF-8 для путей, включая папку извлечения. Релизная проверка запускает приложение из Unicode-пути и передаёт пути с кириллицей и японскими символами на англоязычном Windows-раннере. [Кодовые страницы Windows](https://learn.microsoft.com/en-us/windows/apps/design/globalizing/use-utf8-code-page)
- Проверены длинный служебный путь SQLite, пауза из второго процесса, код 10 при подтверждении паузы и код 130 при Ctrl+C из отдельной консоли Windows. После двух возобновлений SHA-256 всех файлов совпали.

## Перед поставкой

Автоматическая сборка включает уведомления поставщиков, ссылки на точные выпуски и архив исходников 7-Zip. Для режима JPEG 80 в EXE входят Jpegli из libjxl 0.11.2 и SSIMULACRA2 из libjxl 0.13.0. [7-Zip](https://www.7-zip.org/license.txt) · [libjpeg-turbo 3.2.1](https://github.com/libjpeg-turbo/libjpeg-turbo/blob/3.2.1/LICENSE.md) · [Oxipng 10.2.1](https://github.com/oxipng/oxipng/blob/v10.2.1/LICENSE) · [libjxl 0.11.2](https://github.com/libjxl/libjxl/releases/tag/v0.11.2) · [libjxl 0.13.0](https://github.com/libjxl/libjxl/releases/tag/v0.13.0)

Приёмка на целевых Windows 10/11 включает Проводник и установленный Total Commander, открытие отдельного документа из ZIP, выборочное и полное извлечение и прогон смешанного архива объёмом 50–100 ГБ. Для HEVC требуется проверка воспроизведения. [План приёмки](implementation-plan.md)
