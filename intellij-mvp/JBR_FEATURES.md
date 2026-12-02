# Feature set JetBrains Runtime и его перенос в Native Image

Анализ собран отдельным агентом 29 ноября 2026 года по исходникам JetBrains Runtime и дистрибутиву IntelliJ IDEA OSS 2026.2.5.1.
Выборочно перепроверены: комплект шрифтов JBR и его отсутствие в labsjdk, `NoSuchMethodError` в логе IDE, шейдер `frag_gmc_text`, размер плагина JCEF и несколько хэшей коммитов.
Остальное не перепроверялось.

## Состояние переноса

Первый шаг пути B сделан для macOS arm64: дельта JBR по `java.desktop` и JBR API лежит в сабмодуле _labs-openjdk/_, IDE проходит на этом JDK сценарий правки, а native image со Swing открывает окно и рисует через Metal.
Из `java.base` взяты пакет `com.jetbrains`, описание модуля, два метода `lookupIn` и часть libjava; изменения `RandomAccessFile.c` и `System.c` не взяты: первое переименовывает нативный метод и без Java-стороны ломает `RandomAccessFile.getFilePointer`, второе добавляет методы `System`, Java-сторона которых не перенесена.
Не взяты HotSpot, файловые изменения `java.base` (`IoOverNio` в `java.io`, `MacOSXWatchService`, `ZipFile`) и встроенные шрифты рядом с исполняемым файлом.
Из 20 сервисов JBR API на этом JDK под JVM доступны 14; у JBR, встроенного в IDE, — 16, разница в `Jstack` и `SystemUtils`.
В обычном native image JBR API не работает.
В нём `com.jetbrains.JBR` не инициализируется: в образе нет ресурсов `META-INF/jbrapi.public` и `META-INF/jbrapi.private` из `java.base`.
С `-H:IncludeResources=META-INF/jbrapi[.].*` инициализация доходит до поиска классов по имени и падает на `ClassNotFoundException: com.jetbrains.JBR.ServiceApi`: `isAvailable()` даёт `false`, из 20 сервисов «поддержан» один `FontMetricsAccessor`.
Классы из реестра нужно регистрировать для рефлексии, а прокси JBR API определяет во время выполнения (`defineHiddenClass`), для чего нужен Crema или генерация прокси при сборке.
В образе с `-H:+RuntimeClassLoading` и `-H:Preserve=module=java.base,module=java.desktop` JBR API работает: на Linux это показывают случаи `Jbr*` в _rcl-repro/_, где JBR API добавлен в `java.base` stock labsjdk через `--patch-module`, с прокси `WindowDecorations` и внутренним сервисом `Window.CustomTitleBarPeer`.
На macOS в образе IDE с 12 плагинами (`native-crema13-jbr`) JBR API включён (`launch.py` его больше не отключает), и тулбар встроен в заголовок окна: это видели вживую. Остальные сервисы JBR API в IDE поштучно не проверялись, см. [WINDOW_DECORATIONS.md](WINDOW_DECORATIONS.md).
Сборка IDE переходит с сохранения `java.desktop` и `java.datatransfer` целиком на `-H:+JDKBodiesFromClassFile`; работает ли JBR API в таком образе, ещё не проверено.
Классов-маркеров для `JNU_Fatal` в этом JDK нет, поэтому сбой отрисовки Metal кончится `NoClassDefFoundError`, а не отчётом о падении.
Регистрации JNI для native image добавлялись по найденным вызовам и падениям smoke-теста, полнота не доказана.
Сборка описана в [README](README.md#build-the-patched-jdk).
Остальная часть документа — анализ, сделанный до переноса.

## Главные выводы

1. Почти все desktop-фичи JBR живут в `java.desktop` (Java и нативные библиотеки), а не в HotSpot. Реалистичный путь на macOS: перенести дельту JBR по `java.desktop` и нужные части `java.base` (без HotSpot) в labs-openjdk 25.0.5.1, собрать статические библиотеки и строить образ из этого JDK. Подстановками шрифтовую дельту целиком не перенести: изменились сигнатуры между Java и нативом (`CStrike.createNativeStrikePtr` и другие).
2. Использовать сам JBR как JDK сборки не стоит: в списке модулей его `release` нет `jdk.graal.compiler`, у labsjdk он есть, и `jdk.internal.vm.ci` различается [П].
3. Нативные AWT-библиотеки JBR на macOS не требуют новых функций `JVM_*` [П: `nm -u`; те же `JVM_IsStaticallyLinked` и `jio_snprintf`, что в labsjdk]. Из libjava им дополнительно нужны `JNU_Fatal` и `JNU_LogEvent`, которые делают `ThrowNew` на классы-маркеры `java.lang.Exception$JB$$*`, не являющиеся Throwable [П]. Вероятно, для SVM понадобится шим [В].
4. Вероятная поломка на stock JDK: системное меню macOS. В `intellij-mvp-build/run/single/log/idea.log` есть `NoSuchMethodError` на `LWCToolkit.invokeAndWait(Runnable, Component, boolean, int)`, добавленный JBR, и предупреждение IDE «screen menu won't be filled» [П]. Что меню действительно остаётся пустым, это вывод из лога: само меню никто не видел [В]. В stock есть вариант `(Runnable, Component)`, так что обход дешёвый.
5. Без JBR отключаются и собственные ветки IDE: поле `SystemInfo.isJetBrainsJvm` (подстрока `JetBrains` в `java.vendor`) управляет шрифтом Inter, JetBrains Mono по умолчанию, нативным выбором файлов, получением NSWindow и другим. Подделывать `java.vendor` до переноса фич нельзя.
6. JCEF в этой сборке не часть JBR, а плагин со своим нативным бандлом, по умолчанию в отдельном процессе. Это сильно упрощает перенос.

## Базис и обозначения

Встроенный runtime: JBR 25.0.4.1+1-b508.41, коммит `74edaa21451b`, тег `jbr-release-25.0.4.1b508.41`. JDK сборки: labsjdk 25.0.5.1+2-jvmci-25.7-b28. В репозитории JBR есть теги 25.0.5.1 (например `jbr-release-25.0.5.1b508.47`), дельту лучше переносить с них; указатели ниже сделаны по 25.0.4.1.

Дельта к `jdk-25.0.4.1-ga`: `java.desktop` — 804 файла (+92k/-11k, включая шрифты), HotSpot — 147 файлов (+6.5k). Тег не является предком ветки (merge-base `jdk-25-ga`), поэтому в diff есть шум от upstream-бэкпортов (CA-сертификаты и подобное); это не фичи JBR. Поверх `jdk-25-ga` после грубого вычитания upstream по заголовкам остаётся около 1900 коммитов, включая тесты.

Достоверность: [П] проверено по коду, байткоду, символам, логам или эксперименту; [З] только по заголовкам коммитов; [В] вывод, в native image не проверен. Все трудоёмкости и приоритеты — экспертные оценки.

Путь: B — перенос дельты JBR в labs-openjdk (патченый JDK); Sub — подстановка или своя реализация в образе; SVM — доработка Substrate VM; IDE — правка IntelliJ. Трудоёмкость: S (дни), M (1–3 недели), L (больше 3 недель). «в B» значит: приезжает с базовым переносом, отдельно только проверка. Приоритет: P0 нужен для MVP, P1 сразу после, P2 позже, P3 по желанию.

`jd/` = `src/java.desktop/`.

### Базовая задача пути B

M для macOS arm64 [В]. Состав:

- наложить `java.desktop` и `java.base/com/jetbrains` (аннотации `JBRApi` импортируются из `java.desktop`) вместе с изменениями libjava;
- перенести изменения сборки в `make/modules`, `make/autoconf`, `make/jdk`;
- учесть, что LWAWT переехал в `jd/unix/classes/sun/lwawt` (JBR-9901), то есть macOS-сборка берёт код и из `unix/`;
- расширить JNI-регистрацию форка (`JNIRegistrationAwt.java`) под новые callbacks и экспорты (около 50 новых в `libawt_lwawt`, в основном `Java_*`, и по 7 в `libawt` и `libfontmanager`) [П: `nm`];
- сверить подстановки NIK (`JavaAWTSubstitutions`) с изменёнными классами;
- проверить `FontManagerNativeLibrary.checkLibraries`, который ищет загруженные dylib и читает `sun.boot.library.path`; вероятно, нужна подстановка.

Риски: конфликты при rebase, пропущенные JNI-метаданные (падения только в рантайме). Лицензия GPLv2+CE, как у NIK; нужно дополнить `NIK_PORT_LICENSING.md`.

## 1. Рендеринг шрифтов и текст (критично)

### Что наблюдается без JBR [П]

- Скан jar-ов IDE нашёл только `Roboto-Light.ttf`. Inter, JetBrains Mono, Fira Code, Source Code Pro, Droid, Inconsolata лежат в `jbr/Contents/Home/lib/fonts` (9.2 МБ). В labsjdk этого каталога нет.
- На labsjdk `new Font("Inter")` даёт Dialog. JetBrains Mono в тесте нашёлся, вероятно, только потому, что на машине анализа он установлен в системе; на чистой его не будет [В].
- При `isJetBrainsJvm == false` шрифт редактора по умолчанию Menlo (`FontPreferences`), UI не использует Inter (`LafManagerImplKt.useInterFont`), `JBUIScale` идёт по ветке «Not-JB JRE».
- `-Dsun.java2d.fontpath=append:<dir>` в stock регистрирует Inter как `TrueTypeFont` (растеризация FreeType), а JBR грузит свои шрифты как `CFont` (CoreText).
- Тест растеризации в `BufferedImage` (Menlo и Helvetica Neue, 13 pt, масштаб 1 и 2, grayscale AA): без fractional metrics stock и JBR совпали пиксель в пиксель; с ним различаются 1055–2830 пикселей при тех же ширинах строк и той же «массе чернил». Экранный Metal-путь тест не покрывает.

### macOS: отличия JBR от stock

| Фича и эффект | Где | IDE вызывает / без неё | Путь, трудоёмкость, риск | Приор. |
|---|---|---|---|---|
| Бандл шрифтов | `jd/share/fonts`, `SunFontManager.initJREFontMap`, 9cdcfd5839, 98c0bafbf4 [П] | Да, по именам. Подмена на Menlo/Dialog | Sub: положить рядом с образом и зарегистрировать; S. Приложить лицензии шрифтов; поведение при `java.home == null` не проверено | P0 |
| Свои шрифты через CoreText, а не FreeType | `CFontManager.loadJREFonts` → `loadNativeDirFonts`, de5ff8f48a [П] | Неявно. Другая растеризация редактора | Sub: вызывать только `loadNativeDirFonts`, он есть в stock (приём не проверен); S. Либо в B | P0 |
| Гамма-коррекция grayscale-текста в Metal | `shaders.metal` (`frag_gmc_text`), `MTLPaints.m`, dc3c36dd30, 2142fb6120. В `shaders.metallib` labsjdk шейдера нет [П] | Работает на каждом экранном тексте. Без неё иные толщина и контраст [В] | в B. Вероятно, главный видимый разрыв [В] | P0 |
| Субпиксельное позиционирование глифов, по умолчанию 4x1 (`java2d.font.subpixelResolution`) | `FontUtilities`, `CStrike`, `CGGlyphImages.m`, `StrikeCache`, `MTLTextRenderer.m` [П] | Да: `FontSubpixelResolution` читает поле рефлексией. Неравномерные интервалы при fractional metrics, заметнее на 1x [В] | в B; отдельно M–L (Java, JNI и кэш Metal) | P1 |
| CoreText: шрифт реального размера и `CTFontDrawGlyphs` на новых macOS, правки San Francisco | `CGGlyphImages.m`, `AWTStrike.m` [П]; 6e7c4b4582, JBR-1929, JBR-4363 | Неявно | в B | P1 |
| Расширенный glyph cache (крупные глифы, широкие лигатуры) | `MTLGlyphCache.m`; JBR-6208, 2910, 2593 [З] | Неявно. Медленнее или артефакты на крупных лигатурах [В] | в B | P1 |
| Fallback, эмодзи, ZWJ, variation selectors | `CCompositeFont`, `CCompositeGlyphMapper`, `CoreTextSupport.m`, `FontUtilities.isNonSimpleChar` [П]; 9ea39c8939, 9492c4f34d | Неявно. Разорванные эмодзи, неверный fallback [В] | в B; отдельно M | P1 |
| Перечень семейств и начертаний, typographic family/subfamily, выбор более новой версии шрифта | `AWTFont.m` (+2900 строк, в основном таблицы имён), `Font2D.getTypographicFamilyName`, `SunFontManager.isFontNewer` [П]; JBR-1775, 2135 | Да: `FontFamilyServiceImpl` пишет «Couldn't access required runtime API» (есть в логах) и переходит на упрощённый выбор | в B | P1 |
| OpenType features и stylistic sets (`FontExtensions`) | `Font.deriveFont(features)`, `HBShaper.c`, `SunLayoutEngine.getFeatures` [П]; 6a772968ff, 1268a7240e | Да: `FontInfo`, `AppFontOptionsPanel`, `EditorColorSchemeDelegate`. Настройки ss01/cv не действуют [В] | B и адаптер JBR API; S поверх B | P2 |
| `FontMetricsAccessor`, переписанный `FontDesignMetrics` (дробные ширины, kerning, override, быстрый `stringWidth`) | `FontDesignMetrics.java` [П]; 43a9ebd745, df35f310f1 | Да: `FontInfo`, `DefaultFontLayoutService`. Есть фолбэк; возможны расхождения ширин и каретки [В] | B и адаптер; S–M | P1 |
| Быстрые границы контуров, `GlyphRenderData` (bitmap и цветные слои для крупного и повёрнутого текста) | `CStrike`, `AWTStrike.m`, `OutlineTextRenderer` [П] | Неявно | в B | P2 |
| Правки текста в Swing/HTML (переносы, CSS, hint fractional metrics в `SwingUtilities2`) | `javax/swing/text/**`, `GlyphViewAccessor`, `javax.swing.rebaseCssSizeMap` (задан в `idea.properties`) [П] | Да: `GlyphViewFix` под `JBR.isAvailable`. Иные переносы в tooltip и Quick Doc [В] | в B | P2 |

### Linux

| Фича | Где | Эффект | Путь, трудоёмкость | Приор. (Linux) |
|---|---|---|---|---|
| Настройки fontconfig на шрифт (hinting, autohint, LCD filter, rgba), кэш поиска | `freetypeScaler.c` (+1130/-245), `fontconfigmanager.c` [П] | Вероятно, главная причина разницы вида [В] | B; M–L (у форка fontconfig уже ограничен в статических сборках) | P1 |
| Цветные эмодзи (bitmap, COLR), субпиксельные позиции, расширенный кэш | `freetypeScaler.c`, `OGLTextRenderer.c`, `XRGlyphCache.java` [П]; 99d040ff25 | Эмодзи и интервалы | в B | P1 |
| Гамма grayscale в OpenGL (`awt.font.*gamma`), принудительный hinting без AA, правки веса и HiDPI | `OGLTextRenderer.c`, `OGLContext.c` [П]; JBR-4815, JRE-15 [З] | Толщина текста | в B | P2 |

### Windows

| Фича | Где | Эффект | Путь | Приор. (Windows) |
|---|---|---|---|---|
| DirectWrite (`directwrite.font.rendering`, по умолчанию выключен) | `lcdglyphDW.cpp`, `FileFontStrike` [П]; ffda448a7d | Альтернативный ClearType | B; M | P2 |
| Цветные эмодзи, повёрнутый текст через GDI, `freetype.font.rendering` | `EmojiFont.java`, `FileFontStrike` [П]; 2b1d5d3edb, 2a5b697cd5 | Эмодзи, качество | в B | P1 |
| Fallback, box drawing, italic, Consolas | `Win32FontManager`, `fontpath.c`, `fontconfig.properties`; JRE-847, JBR-3843 [З] | Выравнивание в редакторе | в B | P2 |

## 2. JCEF (критично)

Состояние на 2026-11-30: плагин входит в минимальный набор, и нативный образ отрисовывает превью Markdown через отдельный процесс `cef_server`. `isJcefFromJbr` подменён. `ALT_CEF_SERVER_PATH` не понадобился: путь к бандлу даёт сам плагин. Остальные web-функции не проверены. Разбор ниже сделан до этого.

### Устройство [П]

- Плагин `plugins/jcef-plugin` (`com.intellij.modules.jcef`, 262.12573.58-mac-arm64), 302 МБ; JCEF 144.0.15, Chromium 144.0.7559.172. В модулях встроенного JBR JCEF нет (сборка `nomod`). Исходники JCEF вне дерева `src/` JBR не смотрелись.
- Java: `intellij.libraries.jcef.jar` (`org.cef`, `com.jetbrains.cef.remote`, сгенерированный Thrift) и обёртка IDE `intellij.platform.ui.jcef.jar` (`JBCef*`).
- Натив: `cef_server.app` с Chromium Embedded Framework и helper-приложениями; ещё четыре `jcef Helper*.app`; `libjcef.dylib` (363 `Java_*`, для in-process режима); `libshared_mem_helper.dylib` (16 `Java_*`: `SharedMemory` и `PlatformUtils` с IOSurface, Metal-текстурами и атрибутами клавиш). У `libjcef` нет ссылок на JAWT.
- По умолчанию `ide.browser.jcef.out-of-process.enabled=true`, `JBCefApp` ставит `jcef.remote.enabled=true`, включён off-screen rendering. Транспорт Thrift — TCP; Unix socket только при `CEF_SERVER_USE_PIPE`.
- Кадры идут через shared memory в `JBCefNativeOsrHandler`: с JBR через `NativeRasterLoader` прямо в `VolatileImage`, без него копированием в `BufferedImage`.
- В `jvm`-прогоне MVP на labsjdk IDE дошла до выбора пути бандла (`PluggableCefNativeBundleProvider`). Запускался ли `cef_server`, по логу не видно.
- Прямых ссылок на JBR-only члены JDK из `org.cef` скан не показал; `CefBrowserWindowMac` (windowed-режим) ходит в `LWComponentPeer`/`CPlatformWindow`, `JdkEx.isJetBrainsJDK` проверяет `java.vendor`.

### Что сделать в native image (рекомендуется только out-of-process)

| Задача | Почему | Статус |
|---|---|---|
| Задать `ALT_CEF_SERVER_PATH` (свойство или env) до инициализации `CefApp` | Статический инициализатор определяет доступность remote через `NativeServerManager.getServerExe`: путь процесса, оканчивающийся на `java`, затем `java.home` и `jbr/…`. В образе это, вероятно, не сработает и будет откат в in-process. Альтернатива: `jcef.remote.force_enabled=true` | байткод [П], эффект [В] |
| Закрыть `JBCefApp.isJcefFromJbr` (ресурс или подстановка) | `getResource("JCefAppConfig.class")` в образе, вероятно, вернёт null и вызовет `LOG.error` | байткод [П], эффект [В] |
| Включить ресурс `com/jetbrains/cef/version.info` | Нужен для проверки версии | [В] |
| JNI-метаданные для `libshared_mem_helper` (`System.load`) | Callbacks: конструктор `CefKeyEventAttributes (IIIISSZ)V`, геттеры `KeyEvent` | строки dylib [П], сборка [В] |
| Метаданные Thrift и `org.cef`; инициализация `org.cef` и `com.jetbrains.cef` в runtime | Закрытый мир; статическое состояние (PID, tmpdir, флаги) | [В] |
| Подпись и entitlements `cef_server.app` и helper-ов | Chromium требует JIT (1a7c15abc2, 9973b96e8b) | [З] |
| Позже: `NativeRasterLoader`, `SharedTextures` (`jcef.remote.enable_hardware_rendering`) | Производительность на Retina | [В] |

Потоки и процессы [В]: в remote-режиме браузерные процессы запускает `cef_server`, callbacks приходят в обычные Java-потоки Thrift-сервера; прикреплять CEF-потоки к VM и крутить CEF в AppKit run loop не нужно. In-process потребовал бы 363 JNI-функции с вызовами из потоков CEF (`AttachCurrentThread`), интеграции с главным потоком AppKit (сравнить с `DarwinMainRunLoop`), путей к helper-ам и `CPlatformWindow`: это L, не рекомендуется.

Оценка: out-of-process M (1–2 недели), риск в метаданных и старте сервера. P1 (P0, если Markdown preview входит в MVP).
### Что зависит от JCEF [П: ссылки на классы по всем jar]

| Функция IDE | Модуль | Без JCEF |
|---|---|---|
| Markdown preview, экспорт PDF/HTML | `intellij.markdown.jcef` | Модуль optional; есть экспериментальный Compose preview (требует Compose/Skiko, раздел 8) |
| Mermaid в Markdown, экспорт диаграмм | `intellij.mermaid.markdown` | Недоступно [В] |
| SVG viewer на браузере | `intellij.platform.images.jcef` | Остаётся обычный просмотр изображений [В] |
| HTML editor, What's New, Web Preview, HTML во встроенном браузере | `intellij.platform.ide.impl.jcef` | Внешний браузер или нет функции [В] |
| Страницы new UI onboarding | `intellij.platform.ide.newUiOnboarding.jcef` | Нет страницы [В] |
| Cookie dialog, внутренние и тестовые инструменты | `intellij.jcef.frontend`, `intellij.internal.jcef`, `…remoteDriver.jcef` | Для MVP не важно |

## 3. HiDPI

| Фича | Где | IDE / без неё | Путь, трудоёмкость | Приор. |
|---|---|---|---|---|
| Базовый Retina-масштаб на macOS | stock | `JreHiDpiUtil` на macOS сразу возвращает true [П] | Должно работать через порт NIK [В] | — |
| Переживание смены мониторов, сна, масштаба | `CGraphicsDevice`, `CGraphicsEnvironment`, `AWTWindow.m`; JBR-4389, 4619, 5274, 8183, 5497 [З] | Неявно. Пустые окна, огромный шрифт, зависания, падения | в B | P1 |
| `HiDPIInfo` API (Linux) | `HiDPIInfoProvider` [П] | Только диагностика (`internal/HidpiInfo`) | Sub; S | P3 |
| Fractional scaling и IDE-managed HiDPI на Linux; DPI-awareness и перенос между мониторами на Windows | JBR-1365, 5316, 6814; JRE-119, JBR-3545, 5259 [З] | `sun.java2d.uiScale.enabled` задан в `idea.properties` | в B для платформы | P2 |

## 4. Окна и декорации (macOS)

| Фича и эффект | Где | IDE / без неё | Путь, трудоёмкость, риск | Приор. |
|---|---|---|---|---|
| Custom title bar (тулбар в заголовке) | `Window.WindowDecorations`, `CPlatformWindow`, `AWTWindow.m` (+1659/-325), aca58d8c3a [П] | Да: `IdeFrameDecorator.isCustomDecorationAvailable` требует его на macOS и Windows; `MacToolbarFrameHeader` проверяет null | Сделано на macOS: B и JBR API в образе с Crema; тулбар в заголовке видели вживую | P1 |
| Скруглённые углы и рамка popup | `RoundedCornersManager`, `apple.awt.windowCornerRadius`; 76ed4c42d4, 1fcc736f8a | Да: `WindowRoundedCornersManager`. Прямые углы | B; S | P2 |
| Нативные вкладки проектов | `Window.setTabbingMode`, `setMoveTabToNewWindowCallback`; 3d732c62d3, 3785372034 | Да, рефлексией (`JdkEx`). «TabbingMode: not available» | B и метаданные рефлексии; S | P3 |
| Мышь сквозь окно | `Window.setIgnoreMouseEvents` [П] | Да (`JdkEx`), фолбэк `setEnabled(false)` | B; S | P2 |
| Кнопки в fullscreen, distraction-free, appearance окна | `apple.awt.newFullScreenControls*`, `apple.awt.windowAppearance` [П] | Да: `MacFullScreenControlsManager`, `ComponentUtil`. Косметика | в B | P3 |
| Доступ IDE к NSWindow (гейт IDE, не код JBR) | `MacUtil.getWindowFromJavaWindow` [П] | Без JBR-vendor возвращает `ID.NIL`: нативные macOS-ветки IDE молча выключены | Sub или IDE плюс рефлексия `ptr`; S | P2 |
| Фокус, z-order, popup под диалогом, Cmd+backtick, double-click по заголовку, меню у края экрана | JBR-2533, 3353, 4988, 5546, 3677, 10294 [З] | Неявно | в B | P2 |

## 5. Интеграция с macOS и потоки AWT

| Фича | Где | IDE / без неё | Путь, трудоёмкость | Приор. |
|---|---|---|---|---|
| Системное меню | `LWCToolkit.invokeAndWait(Runnable, Component, boolean, int)` [П] | Да: `com.intellij.ui.mac.screenmenu.Menu` вместе с `libmacscreenmenu64.dylib` (натив IDE). В логе `NoSuchMethodError` [П]; что меню не заполняется — вывод из лога, меню не видели [В] | Sub, S: подменить `Menu.invokeWithLWCToolkit` на stock `invokeAndWait(Runnable, Component)` (или в `getToolkitInvokeMethod` обернуть handle через `MethodHandles.dropArguments`, так как вызов передаёт 4 аргумента). `findStatic` потребует метаданные рефлексии; dylib — JNI-метаданные. Риск дедлока без флага `processEvents` (JBR-3575) [В]. В B решается само | P0 |
| Антидедлоки и тайм-ауты AppKit/EDT, libdispatch | `AWTThreading`, `CThreading`, `ThreadUtilities.m`, `concurrent/*`, `…invokeAndWait.disposeOnEDTFree` [П] | Да: `EventStealer` ищет `AWTThreading$TrackedInvocationEvent`. Зависания, особенно с a11y и сменой дисплеев [В] | в B; отдельно L | P1 |
| Крэши после сна и реконфигурации дисплеев, логирование необработанных исключений | JBR-8651, 9859, 10386, 6696 [З] | Неявно | в B | P1 |
| Нативные file dialogs: файлы и каталоги вместе, фильтры, локализация | `JBRFileDialog`, `CFileDialog.m`; d43e693435, 5f2f90f6b1 | Да: `NativeFileChooserDialogImpl`; без JBR-vendor `canUseNativeDialog` = false и используется диалог IDE | B и адаптер; S | P2 |
| Force Touch | `com.apple.eawt.event.PressureEvent` [П] | Да: `MacGestureSupport*` под гейтом JBR | в B | P3 |
| Встроенный дисплей, default display mode | `GraphicsUtils.isBuiltinDisplay`, `DisplayMode.isDefault` [П] | Да: `MoveWindowBuiltinDisplayAction`, `JBDisplayModeEx` | в B | P3 |
| macOS Services, drag images, курсор | JBR-6124, 9480, 7484 [З] | Неявно | в B | P3 |

Touch Bar — натив самой IDE (`libnst64.dylib`), не фича JBR; Java-часть читает `CPlatformWindow` рефлексией, нужны метаданные [В].

## 6. Ввод и клавиатура

| Фича | Где | IDE / без неё | Путь, трудоёмкость | Приор. |
|---|---|---|---|---|
| Переписанная клавиатура macOS: национальные раскладки, dead keys, keycodes | `AWTEvent.m`, `CPlatformResponder`, `KeyEventProcessing`, `com.sun.awt.use.national.layouts`; 516cfdd1c7, 51e30e62dd | Неявно. Возможны неработающие шорткаты на нелатинских раскладках [В] | B; отдельно M–L | P0, если ручная проверка M0 на русской раскладке провалится, иначе P1 |
| IME: replacement range, press-and-hold, японский и китайский ввод | `CInputMethod`, `AWTView.m`; 89f92798d6, JBR-7426, 6764, 5254, 3697 [З] | В IDE есть `ide.mac.pressAndHold.workaround` | в B | P1 |
| `TextInput` API (выбор диапазона от IME) | `JBRTextInputMacOS`; b4715a6653 | Да: `IdeEventQueue`, с проверкой null | B и адаптер; S | P2 |
| Чтение системных шорткатов | `SystemHotkey.m`, `JBRSystemShortcutsMacOS`; ba2e677ce6 | Да: `SystemShortcuts`. Нет предупреждений о конфликтах | B и адаптер; S–M | P3 |
| `apple.awt.captureNextAppWinKey`, клавиша контекстного меню | `AWTView.m`; JBR-8004 | Свойство упоминает IDE | в B | P3 |
| Отключение отрисовки composed text, отключение IM | `jb.swing.avoid.text.layout`, `Component.disableInputMethodSupport` | Да: `IdeToolkit` (remote dev), `InputMethodDisabler` (Linux) | в B | P3 |
| `Keyboard` API (свойства KeyEvent) | `JBRKeyboard` | Прямых вызовов не найдено | не нужен | P3 |

## 7. Accessibility

| Фича | Где | IDE / без неё | Путь | Приор. |
|---|---|---|---|---|
| Announcements для screen reader (Linux — через speech-dispatcher) | `sun/swing/AccessibleAnnouncer`; 6c4d19eb67 | Да: `AccessibleAnnouncerUtil` с проверкой поддержки | B и адаптер; S | P2 |
| Фокус и каретка для macOS Zoom | `CAccessible`; a576efd233, 1b1869fe56 | Неявно | в B | P3 |
| VoiceOver, производительность деревьев, `excludeAccessibleChildrenFromClosedNodes`, отключение a11y (`sun.awt.mac.a11y.enabled`) | `awt/a11y/*.m`, `CAccessibility`, `JTree`; JBR-10147, 4119 [З] | Свойство JTree задано в `idea.properties` | в B | P2 |
| Windows: caret events, фризы с JAWS | 987f5f9561, JBR-6593 [З] | Windows | B | P2 |

## 8. Пайплайны рендеринга

| Фича | Где | IDE / без неё | Путь, трудоёмкость | Приор. |
|---|---|---|---|---|
| Metal: пул текстур, один context на GPU, жизненный цикл drawable и CVDisplayLink | `MTLTexturePool.m`, `MTLContext.m`, `MTLLayer.m`; ab2cd70b11, 474c70d23f | Metal есть и в stock. Без правок — память и лаги на внешних мониторах [В] | в B | P1 |
| `displaySync`, `sun.java2d.metal.colorMatching`, FPS counters | `MacOSFlags`, `AWTWindow.m`; JBR-4530, 7170 | Неявно | в B | P3 |
| `NativeRasterLoader` | 25f4f3d580 | Да: JCEF OSR | B и адаптер; S | P2 |
| `SharedTextures` (Metal-текстура как Image) | `SharedTexturesService`; 7d0177d513 | Да: `SharedTexturesAdapter` из Skiko; без него копирование [В] | B и адаптер; S поверх B | P2 |
| Отдельный риск, не фича JBR: Skiko и JAWT | `libskiko` ищет `%s/lib/libjawt` и `JAWT_GetAWT`, обращается к `CAccessible` [П: строки dylib] | Compose/Jewel UI. Каталог, вероятно, `java.home`; при статическом jawt в образе загрузка, вероятно, провалится [В] | SVM или Skiko; M, риск высокий | P1, если нужен Compose UI |
| Vulkan и его API (в основном Linux) | `java2d/vulkan`, `glsl/vulkan`; e65cb43ba1 | Да: About и статистика | на macOS не нужен; Linux L | P3 |
| XRender и OpenGL (Linux), D3D (Windows), правки Marlin | `XRGlyphCache`, 8d2b0a987e, `marlin/*` [З] | Неявно | B по платформе | P3 |
| Swing: RepaintManager, позиционирование popup, счётчики окон, фокус | `awt.window.counters`, `jb.focus.requests`, `javax.swing.adjustPopupLocationToFit` [П] | `jb.focus.requests` использует IDE | в B | P3 |

## 9. Сервисы JBR API

Мост (`java.base/com/jetbrains/internal/jbrapi`, клиент `intellij.libraries.jbr.jar`) генерирует прокси в рантайме через `defineHiddenClass` [П]. В образе с Crema так и работает: прокси определяются и вызываются, писать адаптеры вручную или генерировать прокси при сборке не понадобилось [П: _rcl-repro/_, заголовок окна в IDE на macOS]. В образе без Crema JBR API по-прежнему недоступен, а проверенные места IDE защищены проверкой на null или `isXxxSupported`.

| Сервис | IDE вызывает [П: ссылки на классы] | Раздел / приоритет |
|---|---|---|
| `WindowDecorations` | да, заголовок окна | 4 / P1 |
| `FontMetricsAccessor`, `FontExtensions` | да, редактор и настройки шрифтов | 1 / P1 и P2 |
| `TextInput`, `SystemShortcuts` | да | 6 / P2 и P3 |
| `JBRFileDialog` | да, file chooser | 5 / P2 |
| `RoundedCornersManager`, `AccessibleAnnouncer` | да | 4 и 7 / P2 |
| `NativeRasterLoader`, `SharedTextures` | да: JCEF, Skiko | 8 / P2 |
| `SystemUtils` (full и shrinking GC), `Jstack` | да | 10 / P2 и P3 |
| `GraphicsUtils` | да; обязателен для remote-dev сервера | 5 / P3 |
| `ProjectorUtils` | да, `idea/Main` | remote dev / P3 |
| `Vulkan`, `HiDPIInfo` | да, диагностика | P3 |
| `WindowMove`, `RelativePointerMovement` | да: перетаскивание окон, Compose, Wayland | 13 |
| `DesktopActions`, `Keyboard`, `Screenshoter`, `Hotswap` | прямых вызовов не найдено; рефлексия и сторонние плагины неизвестны | не нужны |

## 10. HotSpot и GC

| Фича | Где | IDE / без неё | Путь, трудоёмкость | Приор. |
|---|---|---|---|---|
| DCEVM и HotswapAgent (`AllowEnhancedClassRedefinition`), связанные правки GC, JNI, JDWP | `jvmtiEnhancedRedefineClasses.cpp`, `dcevmSharedGC.cpp` | Вызовов API не найдено | неосуществимо | нет |
| Shrinking GC и Full GC (`JbrShrinkingGcMaxHeapFreeRatio=40` в vmoptions) | `g1HeapSizingPolicy.cpp`, `jni.cpp`; 11bdaa0590, 153622512d | Да: `AppIdleMemoryCleaner`, `GCWatcher`, `PerformGCAction`, `MemoryUsagePanel`. Вероятно, память отдаётся реже [В] | Sub: адаптер поверх GC SVM; S (своя политика сжатия heap — M) | P2 |
| Дополнительные данные в thread dump | `Throwable`; d4e7fc9625 | Да: `ApplicationLoader.enableJstack` | Sub/SVM; S | P3 |
| Перехват SIGABRT (`jbr.catch.SIGABRT=true`) | `signals_posix.cpp` | Нативные abort (AppKit) без отчёта VM | crash handler SVM; S–M | P2 |
| Маркеры `Exception$JB$$*` из натива | `jni.cpp`, `jni_util.c` | Нужны только нативу JBR | SVM или правка `jni_util.c`; S | P0 внутри B |
| Расширенный hs_err: стеки OOME, JNI refs, память, class loaders; сообщения из натива | `vmError.cpp` (+288); 1327a3e9f1 | Хуже разбор падений | SVM; M | P3 |
| Windows: UTF-16 загрузка DLL, `UseModernSynchAPI` | `os_windows.cpp`, `park_windows.hpp` | Windows | поведение SVM не проверено | P2 (Windows) |
| Linux: сброс `LD_PRELOAD`, musl в launcher | `jni.cpp`, `java_md.c` | Linux | launcher отсутствует; при необходимости S | P3 |
| Attach только в tmp, выключенный streaming output | `HotSpotVirtualMachine`; dca326f640, 49e4db69aa | — | для образа неактуально [В] | нет |
| CDS-архив под IntelliJ | 12ffe89266 [З] | Ускорение старта | заменяется image heap [В] | нет |

`UseCompactObjectHeaders`, `TieredOldPercentage`, `CICompilerCount` из vmoptions — не фичи JBR или не имеют смысла в AOT [В].

## 11. Диагностика

| Фича | Где | IDE | Путь и приор. |
|---|---|---|---|
| `sun.awt.mac.mainThreadLatency`, `sun.awt.mac.exception.log` | `ThreadUtilities.m`, `JNIUtilities.m` | прямого чтения не найдено | в B, P3 |
| `sun.java2d.logDisplays`, `awt.window.counters`, `jb.focus.requests`, `OPENJDK_LOG_FFS` | `SunGraphicsEnvironment`, `Window`, `freetypeScaler.c` | `jb.focus.requests` | в B, P3 |

## 12. Файлы, сеть, прочее

| Фича | Где | IDE / без неё | Путь, трудоёмкость | Приор. |
|---|---|---|---|---|
| `java.io` и `ZipFile` поверх NIO provider | `IoOverNio`, `IoOverNioFileSystem`; b728e1c1de, 2b8088157f | Vmoptions задают `MultiRoutingFileSystemProvider`; harness в режиме `single` его убирает, лог: «Eel MultiRoutingFileSystem can't be initialized». Без него нет прозрачного `java.io` для WSL, Docker, remote; локальной работе, вероятно, не мешает [В] | B для `java.base` и свой default FS в SVM (не проверено); L | P3 |
| Unix domain sockets с подменённым default FS | `UnixDomainSocketAddress`; a91b4af2bd | [П] С provider-ом IDE на labsjdk `of(String)` бросает IAE, на JBR работает. `DirectoryLock` проверяет модуль FS и имеет TCP-ветку. Без provider-а проблемы нет | S, только если вернуть provider | P3 |
| Нативный `WatchService` на FSEvents | `MacOSXWatchService`; 6c671e6f52 | [П] stock даёт `PollingWatchService`. Задержки и CPU там, где он используется (кем в IDE — неизвестно; есть отдельный `fsnotifier`) | B или Sub с нативным файлом; S–M | P2 |
| Windows NIO: быстрый листинг, виртуальные диски, буфер `WatchService`, share-опции | `Windows*`, `JbExtendedOpenOptions` [З] | Windows | B | P2 (Windows) |

## 13. Linux, включая Wayland [З, кроме ссылок IDE]

| Фича | IDE | Путь, трудоёмкость | Приор. (Linux) |
|---|---|---|---|
| `WLToolkit`: отдельный Wayland toolkit (`libawt_wlawt`, около 300 коммитов): окна, popup, декорации, тени, fractional scale | Да: `awt.toolkit.name`, `sun.awt.wl.WLToolkit`, `wayland.*` | B; L (ещё одна статическая библиотека, JNI, протоколы) | P2; сначала X11/XWayland |
| Wayland: IME `text-input-v3`, клавиатура, clipboard, DnD, курсоры, Robot и screencast через portals, splash, GTK LAF и file dialog, KWin | частично | вместе с WLToolkit | P2 |
| X11: `WindowMove` | да | B и адаптер; S | P1 |
| X11: новый XIM-клиент (`jb.awt.newXimClient.*`), iBus и fcitx, позиционирование под разные WM, мультимонитор | неявно | в B | P1 |
| Тёмная тема системы, D-Bus (`jbr.dbus.enabled`), дополнительные кнопки мыши, тач | неявно | в B | P2 |
| `RelativePointerMovement` | да (`WaylandWindowMouseListenerSupport`) | вместе с WLToolkit | P2 |

ATK wrapper для Linux IDE поставляет отдельным jar, это не часть JBR.

## 14. Windows [З]

| Фича | IDE | Путь | Приор. (Windows) |
|---|---|---|---|
| Custom title bar (включая RTL), скруглённые углы | да | B и адаптер; M | P1 |
| Common item dialog и `JBRFileDialog` | да (`sun.awt.windows.useCommonItemDialog`) | B; S поверх B | P2 |
| AltGr, неалфавитные keycodes, IME, раскладки | неявно | в B | P1 |
| Clipboard, autohide taskbar, активация по hover, `WM_ENDSESSION`, тёмная тема и цвета DWM | неявно | в B | P2 |
| Touch и Surface Pen | неизвестно | в B | P3 |
| `getWindowHandle` | да (`JdkEx`) | B; S | P2 |

Шрифты, accessibility, NIO и HotSpot для Windows — в разделах выше.

## Рекомендуемый порядок

1. Дешёвое на stock: проверить в M0 русскую раскладку (Cmd+C, Cmd+V, Cmd+Shift+A); починить системное меню подстановкой (S); поставить рядом с образом шрифты JBR и зарегистрировать через CoreText (S). Inter и JetBrains Mono включить точечно (`FontPreferences`, `useInterFont`), без глобального `java.vendor=JetBrains`.
2. Прототип пути B на тегах 25.0.5.1: статические библиотеки и Swing-окно, затем образ. Критерий: экранное сравнение Metal-текста с JBR на 1x и 2x.
3. Довести B: шрифты и Metal, потоки AWT и смену дисплеев, клавиатуру и IME.
4. Адаптер JBR API: сначала `FontMetricsAccessor` и `WindowDecorations`, затем остальное. Только после этого пересматривать гейт `isJetBrainsJvm`: Compose (`JetBrainsRuntimeFontFamilies`) и IDE тогда пойдут в рефлексию по JBR-only полям, ей нужны метаданные.
5. Сначала проверить JCEF (Markdown preview) на labsjdk в режиме `jvm`: это почти бесплатно отделяет проблемы «без JBR» от проблем образа.
6. JCEF out-of-process в образе.
7. Skiko/JAWT и `SharedTextures`; `SystemUtils`, `Jstack`, SIGABRT, `WatchService`.
8. Linux (X11, шрифты), Windows, затем Wayland.

При сборке образа возможны сообщения о членах, которых нет в stock (`com.jetbrains.*`, `PressureEvent`, `GlyphViewAccessor`, `CompositeFont.getSlotFont` с другим типом результата). Часть под гейтами, но при `--link-at-build-time` они всплывут [В].

## Что не проверено

- В native image для этого анализа ничего не запускалось, `mx` и `native-image` не вызывались.
- Экранный вид (Metal, заголовки окон, меню) визуально не сравнивался.
- Строки [З] основаны на заголовках коммитов; Linux и Windows разобраны заметно поверхностнее macOS.
- «IDE вызывает» получено сканом constant pool jar-ов дистрибутива без `jbr/`; рефлексия с вычисляемыми именами могла ускользнуть, сторонние плагины не смотрелись.
- Инвентарь сгруппирован по фичам; отдельные багфиксы из ~1900 коммитов не перечислены.
- JBR wiki не читалась; README ветки — это README OpenJDK и фичи не описывает.

## Открытые вопросы

1. Принимать ли патченый labs-openjdk как зависимость форка (с rebase на каждый update)?
2. Можно ли править саму IntelliJ (меню и гейты `isJetBrainsJvm` решались бы точечно) или дистрибутив остаётся неизменным?
3. ~~Нужны ли в MVP Markdown preview (JCEF) и Compose UI (Skiko)?~~ Markdown preview нужен и работает через `cef_server`; Compose UI в MVP не входит.
4. Входят ли CJK IME и accessibility в критерии MVP?
5. ~~Может ли Crema в этом форке исполнять `defineHiddenClass`?~~ Да: прокси JBR API определяются и вызываются, мост переписывать не нужно (проверено на Linux, см. _rcl-repro/_).
6. Как подписывать и поставлять 300 МБ бандл `cef_server` рядом с образом?
