# OpenRocket Web: техническое исследование репозитория

Документ-основание для веб-версии OpenRocket: сохранение оригинального Java `core` как вычислительного ядра, новый браузерный интерфейс, постепенный переход к офлайну. Путь к коду относительный от корня репозитория; все ссылки вида `файл:строка` проверены на ветке `unstable`, коммит `e91a3a29f`.

## 1. Как читать этот документ

Каждое утверждение снабжено ссылкой на код. Раздел 10 отдельно перечисляет то, что **не** проверено эмпирически, — это в основном оценки и аудит TeaVM, где вывод сделан по составу зависимостей, а не по запуску.

Три термина фиксированы, дальше используются без оговорок: **ядро** = модуль `core`, **настолка** = модуль `swing`, **адаптер** = новый слой, который фронтенд не пускает внутрь `core` напрямую.

## 2. Пять находок, которые меняют план

### 2.1 Ядро больше настолки и официально публикуется

`core` содержит 795 `.java`-файлов против 575 в `swing`, то есть 58% кодовой базы — это расчётная часть. Модуль публикуется в Maven Central как `info.openrocket:core` (`core/build.gradle:85-117`), а headless-инициализация уже оформлена как API: `OpenRocketCore.initialize()` собирает Guice-инъектор `CoreModule` и запускает загрузчики баз (`core/src/main/java/info/openrocket/core/startup/OpenRocketCore.java:33`, `:46-66`). `module-info.java` объявлен как `open module` и экспортирует все пакеты с признанием в TODO, что никто не проверял, какие из них действительно нужны (`core/src/main/java/module-info.java:1`, `:33`).

Практический смысл: «обернуть ядро адаптером» — поддерживаемый сценарий, а не наша догадка. Обходить что-то ради этого плана не придётся.

### 2.2 Готовой «общей спецификации компонентов» для 3D не существует

В плане (раздел 3) предполагалось строить 3D «по общей спецификации компонентов OpenRocket», а не по упрощённым JS-моделям. В коде сейчас так не устроено: абстракций `ComponentGeometry`, `RenderingFace`, `PolygonTransformer` не осталось вовсе — 0 совпадений по всему репозиторию. Вместо них работают **две независимые генерации треугольников с разными правилами тесселяции**:

- просмотрщик 3D в `swing`: `RocketMeshBuilder` берёт активные экземпляры лётной конфигурации (`swing/src/main/java/info/openrocket/swing/gui/figure3d/geometry/RocketMeshBuilder.java:117`) и для компонента создаёт меш по типу (`createComponentMesh`, `:478`); меш — это `List<Vertex>` плюс индексы треугольников, причём сам класс заявлен как не зависящий от API отрисовки и пригодный для экспорта (`swing/.../figure3d/geometry/Mesh.java:13`);
- экспортер OBJ в `core`: свой набор генераторов форм (`core/.../file/wavefrontobj/export/OBJExporterFactory.java:69`, построители в `export/shapes/`, триангуляция в `core/.../file/wavefrontobj/TriangulationHelper.java`).

При этом расчётное ядро вообще не строит мешей: оно работает с аналитическими профилями (`Transition.getRadius(x)`, которым пользуется и генератор тел — `swing/.../geometry/components/TransitionGenerator.java:54`). Ни один потребитель в Java не гарантирует совпадения мешей, потому что их сравнивать некому.

Это самая дорогая находка. Она превращает вопрос «Three.js или LWJGL» в вопрос «где живёт генератор геометрии», и отвечать на него надо до этапа 3, а не во время него.

### 2.3 API статики пережил рефакторинг, которого план не учитывает

Класса `StaticAnalysis` на ветке `unstable` нет — 0 совпадений по репозиторию. Центр тяжести, центр давления и запас устойчивости не берутся одним вызовом «сохранённой» функции: адаптер должен собрать их сам, как это делают панели настолки:

- масса и CG: `MassCalculator.calculateLaunch(config)` → `RigidBody.getCM()` (`core/.../masscalc/MassCalculator.java:45`; так же делает `swing/.../RocketInfoContextHelper.java:56`);
- CP: интерфейс `AerodynamicCalculator` (`core/.../aerodynamics/AerodynamicCalculator.java:16`), реализация Барроумена `BarrowmanCalculator extends AbstractAerodynamicCalculator` (`core/.../aerodynamics/BarrowmanCalculator.java:19`) → `BarrowmanStabilityCalculator.getCP()` (`:64`);
- запас устойчивости: разность `cpx - cgx`, как в `core/.../optimization/rocketoptimization/parameters/StabilityParameter.java:64-73`.

Также на этой ветке нет классов `Component`, `Stage`, `ComponentGroup`: есть `RocketComponent` (`core/.../rocketcomponent/RocketComponent.java`), `ComponentAssembly` (`:25` у `ComponentAssembly.java`) и `AxialStage` (`AxialStage.java:10`). Раздел 5 плана, который предупреждает «фронтенд не должен знать, как OpenRocket хранит AxialStage/BodyTube/FinSet», попадает в цель, но имена доменной модели адаптера придётся брать из текущего кода, а не из старой документации.

### 2.4 Слой запуска расчётов тоньше, чем заложено, но не настолько, чтобы быть бесплатным

Симуляция блокирует в потоке вызывающего и про Swing ничего не знает: `Simulation.simulate(SimulationListener...)` (`core/.../document/Simulation.java:516`) создаёт `BasicEventSimulationEngine` (`:529`) и ждёт `simulate(simulationConditions)` (`:553`), результат — `getSimulatedData()` → `FlightData` (`:621`). Прогресс приходит через `SimulationListener.postStep` (`core/.../simulation/listeners/SimulationListener.java`). `SwingWorker` — обёртка настолки (`swing/.../gui/simulation/SimulationWorker.java:24`), а не свойство ядра.

Плохую новость это не отменяет: объектов ракетной конфигурации на один запрос должно быть ровно столько, сколько запросов. Документация ядра прямо говорит, что компоненты не потокобезопасны (`docs/source/dev_guide/using_openrocket_core.rst`, раздел Thread Safety), а загрузка баз идёт асинхронно и ждёт через `blockUntilLoaded()` (`core/.../database/AsynchronousDatabaseLoader.java:89`). Раздел плана про изоляцию проектов («нельзя допустить, чтобы изменения одного пользователя влияли на состояние другого») — не гипотеза, а требование.

### 2.5 Офлайн через TeaVM тормозит не физика, а сервисная обвязка ядра

В зависимостях `core` нет ни LWJGL, ни Swing (`core/build.gradle:56-83`), что подтверждает headless-нарратив плана. Но там есть всё остальное, что TeaVM переносит хуже всего: Guice 7 (reflection-ди), GraalJS/Truffle, ClassGraph (сканирование classpath), ASM, JTS, icu4j, sqlite-jdbc (нативный SQLite поверх JDBC), плюс `requires java.prefs` и `requires java.sql` в `core/src/main/java/module-info.java:9-31`.

Отдельно: сам TeaVM в этом исследовании не запускался (раздел 10). Вывод «дорого» опирается на состав зависимостей и на собственное предупреждение TeaVM, что он не предназначен для автоматического переноса больших приложений.

## 3. Инвентарь функциональности настолки

Меню собираются в `swing/src/main/java/info/openrocket/swing/gui/main/BasicFrame.java:507`. Menu «View» нет как класса — настройки вида живут в ленте фигур и `DisplaySettingsDialog.java`; компоненты добавляются не из меню, а из панели `ComponentAddButtons` (`swing/.../gui/main/DesignPanel.java:215`).

| Меню | Команды | Источник |
|---|---|---|
| File | New, Open, Open Recent, Open Example, Import RASAero/RockSim, Save, Save As, Export (RASAero, RockSim, Wavefront OBJ, SVG profiles), Export decal, Print design, Export sim table CSV, Properties, Close, Quit | `BasicFrame.java:513-699` |
| Edit | Undo/Redo, Edit, Cut/Copy/Paste/Duplicate/Delete, Select (same color, deselect all), Scale, Visibility (toggle, show all), Preferences, Edit Component Preset File | `BasicFrame.java:714-802` |
| Tools | Component Analysis, Optimization, Custom Expressions, Photo Studio, пасхалка «Banana for scale» | `BasicFrame.java:818-941` |
| Debug | показывается условно | `BasicFrame.java:1192` |
| Help | guided tours, онлайн-документация, about/update | `BasicFrame.java:1002` |

Регионы главного окна и их классы:

| Регион | Класс | Цитата |
|---|---|---|
| Фрейм и вкладки Design / Flight config / Flight sim | `BasicFrame` | `BasicFrame.java:256-261` |
| Дерево компонентов | `gui/main/componenttree/ComponentTree` | `BasicFrame.java:250` |
| Панель параметров | `ComponentConfigDialog` — плавающее немодальное окно, не панель | `BasicFrame.java:674` |
| 2D-схема (Java2D) | `RocketFigure` в `RocketPanel` | `swing/.../gui/scalefigure/RocketPanel.java:242` |
| 3D-вид (LWJGL) | `RocketFigure3d` / `GLScenePanel` | `RocketPanel.java:243`, `:338` |
| Таблица симуляций | `SimulationPanel` | `BasicFrame.java:235`, `SimulationPanel.java:254-267` |
| Графики | `SimulationPlotDialog` — диалог, а не встроенная область | `SimulationPanel.java:205` |
| Предупреждения | `SimulationWarningsPanel`, оверлей на фигуре, `DebugLogDialog` | `SimulationConfigDialog.java:134`, `RocketPanel.java:1010` |

Форм параметров: в `gui/configdialog` 35 файлов, из них ~23 конкретные панели под компоненты (NoseCone, BodyTube, Sleeve, Transition, InnerTube, CenteringRing, Bulkhead, RingComponent, ThicknessRingComponent, варианты FinSet, TubeFinSet, TrapezoidFinSet, LaunchLug, RailButton, MassComponent, Motor, Parachute, Streamer, ShockCord, AxialStage, Rocket, ComponentAssembly), выбираемые рефлексией (`ComponentConfigDialog.java:211-230`), плюс ~6 общих секций (Appearance, Material, Placement, Instances, SaveDesignInfo, TextureCreation).

Позиции, которые план не упоминает ни в этапах, ни в MVP, но которые видны в коде: печать (`swing/.../gui/print`, 39 файлов — многостраничный `Printable`-движок с покомпонентными посетителями, `PrintController.java:33`), декали, редактор пресетов (`PresetEditorDialog.java`, 96 КБ), guided tours (`swing/.../gui/help/tours`, 8 файлов), проверка обновлений базы двигателей (`swing/.../startup/MotorDatabaseUpdateChecker.java:37-110`), анализ рассеивания приземления и Монте-Карло (`LandingDispersionResultsDialog.java`, 43 КБ), таблица многоуровневого ветра, тёмная/светлая тема (`UITheme.java`, 83 КБ), сохранение размеров и позиций окон (`GUIUtil.java:557-625`).

## 4. Карта Java-ядра

Пакеты `core/src/main/java/info/openrocket/core` по назначению (число файлов — из каталога):

| Назначение | Пакеты |
|---|---|
| Модель ракеты | `rocketcomponent` (65), `rocketcomponent.position`, `rocketvisitors`, `masscalc` (4), `material` |
| Аэродинамика | `aerodynamics` (12), `aerodynamics.barrowman` (9), `aerodynamics.lookup` |
| Симуляция | `simulation` (29), `simulation.montecarlo` (20), `simulation.listeners` (5), `simulation.extension*`, `simulation.customexpression` |
| Двигатели | `motor` (10), `thrustcurve` (11+1), `database` (13), `database.motor` (4) |
| Внешние модели среды | `models.atmosphere`, `models.gravity`, `models.wind` (по 4) |
| Оптимизация | `optimization.*` (~35), `optimization.services` |
| Файлы | `file.openrocket.importt` (50), `file.openrocket.savers` (34), `file.rocksim.*` (53), `file.rasaero.*` (22), `file.wavefrontobj*` (28), `file.svg.export` (7), `file.simplesax` (6) |
| Пресеты | `preset.loader` (29), `preset.xml` (19), `preset` |
| Документ и события | `document` (10), `document.events`, `document.attachments` |
| Платформенное | `startup` (4) + `startup.providers` (5) + `startup.jij` (6), `preferences` (3), `logging` (9), `l10n` (7), `arch` |
| Утилиты | `util` (65), `unit`, `formatting`, `gui.util` (1) |

Что адаптер вызывает непосредственно:

- **Загрузка/сохранение.** `GeneralRocketLoader(File).load()` → `OpenRocketDocument` (`core/.../file/GeneralRocketLoader.java:59`, `:74`), внутри определяет gzip/zip по магическим байтам (`:40-44`) и требует `DocumentLoadingContext` (`core/.../file/openrocket/importt/OpenRocketLoader.java:38`). Запись — `GeneralRocketSaver.save(File, OpenRocketDocument)` (`core/.../file/GeneralRocketSaver.java:74`) и `OpenRocketSaver.save(OutputStream, OpenRocketDocument, StorageOptions, WarningSet, ErrorSet)` (`core/.../file/openrocket/OpenRocketSaver.java:82`).
- **Изменение дерева.** `RocketComponent.addChild(component, index[, trackStage])` (`RocketComponent.java:1931`, `:2006`) с `fireAddRemoveEvent`; уведомления идут через общий `ComponentChangeListener`, зарегистрированный в `RocketComponent.java:2620` и рассылаемый в `fireComponentChangeEvent` (`:2679`). Инвалидация кэшей — по `ModID` (`core/.../util/Monitorable.java:53`, `Rocket.getModID()` в `Rocket.java:237`), то есть пересчёты ленивые (`FlightConfiguration.updateActiveInstances()`, `FlightConfiguration.java:437`). Undo уже в ядре и без Swing: `undoHistory` в `document/OpenRocketDocument.java:96`, методы `startUndo`/`stopUndo`/`undo`/`redo` (`:683`, `:699`, `:846`, `:889`).
- **Симуляция.** `Rocket.getFlightConfiguration(fcid)` (`Rocket.java:990`) → `new FlightConditions(config)` (`FlightConditions.java:94`) → `Simulation.simulate()` (`document/Simulation.java:516`) → `getSimulatedData()` (`:621`).
- **База двигателей.** SQLite читается по JDBC (`core/.../database/motor/ThrustCurveMotorSQLiteDatabase.java:126`), загрузчик стартует из `CoreModule.startLoader()` (`core/.../startup/CoreModule.java:64`), синглтон доступен как `Application.getThrustCurveMotorSetDatabase()` (`startup/Application.java:97`).

Где ядро перестаёт быть «чистым»: 18 мест с AWT/Swing. Инцидентные — `java.awt.geom` (`util/BoundingBox.java:3`, `rocketcomponent/FinSet.java:3`, `rocketcomponent/FreeformFinSet.java:3-4`) и значения цвета (`preferences/ApplicationPreferences.java:3`, `file/svg/export/SVGBuilder.java:17`, `preset/xml/BaseComponentDTO.java:3`). Настоящий GUI внутри ядра — в загрузчиках баз: `database/MotorDatabaseLoader.java:33-35` и `database/ComponentPresetDatabaseLoader.java:11-13` (`JDialog`/`JOptionPane`/`SwingUtilities`), плюс `gui/util/SimpleFileFilter.java:6`, наследующий `javax.swing.filechooser.FileFilter`, и `simulation/extension/example/CSVSave.java:9`. Ни рендеринга, ни канвы там нет, поэтому headless-работоспособность это не ломает, но зависимости `java.desktop` и одного swing-класса влечёт за собой.

Требования к запуску сервиса: инъектор Guice обязателен (`startup/Application.java:52-108`), записываемый домашний каталог — `MotorDatabaseInitializer.initialize()` копирует `initial_motors.db` → `motors.db` на диске (`core/.../database/MotorDatabaseInitializer.java:62`), SQLite нужен реальный файл (`MotorDatabaseLoader.java:203`), загрузчики порождают собственные потоки (`AsynchronousDatabaseLoader.java:40-44`), а `initialize()` — глобальный `synchronized` синглтон с `static boolean initialized` и без обратного `shutdown` (`OpenRocketCore.java:27-28`, `:83`).

## 5. Формат файлов

Образец `lvl 2 rocket design.ork` — архив с одной записью `rocket.ork` и корневым элементом `<openrocket version="1.4" creator="OpenRocket 15.03">` (проверено распаковкой). Внутри `rocket`, `motorconfiguration` с `configid`, `referencetype` и вложенные `subcomponents` с позиционированием `<position type="bottom">` и материалами как атрибутами.

Читается версий **1.0–1.11** (`core/.../file/openrocket/importt/DocumentConfig.java:60-61`), пишется всегда 1.11 как «минимальная версия, поддерживающая все возможности» (`core/.../file/openrocket/OpenRocketSaver.java:235-239`, атрибут ставится в `:99`). Неизвестная версия не фатальна: добавляется предупреждение и разбор продолжается (`importt/OpenRocketHandler.java:62-96`). **Неизвестный компонент не фатален, но теряется**: предупреждение и элемент игнорируется (`importt/ComponentHandler.java:38`, `importt/OpenRocketContentHandler.java:75`) — то есть round-trip веб → настолка будущим тегом молча теряет данные, и это надо закладывать в тесты совместимости.

В архив кроме XML кладутся `preview.png`, `thumbnail.png`, изображения декалей в корне zip и встроенные двигатели `thrustcurves/<digest>.rse` (`core/.../file/GeneralRocketSaver.java:235`, `:243`, `:252`, `:266`, `:283`). Ссылка на вложение — по имени через `<attachment>` (`importt/AppearanceHandler.java:33-36`) и `ZipFileAttachmentFactory` (`GeneralRocketLoader.java:234-255`).

## 6. 3D-архитектура и её перенос

3D и Photo Studio целиком живут в `swing` (129 файлов в `gui/figure3d`), Java3D в исходниках не осталось — только LWJGL 3 и lwjgl3-awt (`swing/build.gradle:238-252`, версии заданы единообразно в `build.gradle` ext-блоке). «Двойственность» не Java3D/LWJGL, а 2D `RocketFigure` против 3D `RocketFigure3d`, переключаемых в `RocketPanel.java:179-181`.

Что физически нужно перенести в браузер:

1. **Оси и масштаб.** Матрицы конвертируют OpenRocket LHS (+X вдоль оси) в праворукую систему движка с переворотом Z и мировым масштабом, и это описание — авторитетный источник (`swing/.../figure3d/geometry/RocketMeshBuilder.java:441-476`), со спецслучаями: перекос стабилизатора считается вокруг передней точки комлевой хорды (`:463-467`), касательное смещение для TubeFinSet (`:471-475`).
2. **Триангуляция стабилизатора.** JTS constrained Delaunay с контурными рёбрами (`swing/.../geometry/components/FinSetGenerator.java:19-20`), кривая комлевая кромка, облегающая произвольное родительское тело, плюс таб и галтель; файл — 1093 строки. Это самая сложная часть для JS-реализации: у Three.js нет эквивалента constrained Delaunay с контурными рёбрами из коробки.
3. **Экземпляры, а не компоненты.** Рендерится не дерево, а `FlightConfiguration` активные экземпляры (`RocketMeshBuilder.java:117`, плюс `getExtraRenderInstances()` `:121-124`, пропуск невидимых `:300`), то есть кластеры, PodSet, параллельные ступени и выбранный двигатель влияют на геометрию.
4. **Неразрывные тела.** `Coaxial` даёт кольцевые тела с плечами (`TransitionGenerator.java:61-70`), внутренние компоненты тоже мешатся, парашюты/стримеры/шпагаты рисуются как капсулы `MassObject` (`RocketMeshBuilder.java:490-492`), двигатель — по данных тяговой кривой (`MotorGenerator`, `:292-295`).

Отсюда следует главный архитектурный выбор этапа 3, и он же — главная рекомендация этого документа: **меши на старте должен выдавать Java, а не JavaScript.** Причина в том, что двух согласованных генераторов нет (раздел 2.2), а расчётное ядро мешей не строит вовсе. Дешевле один раз вынести `RocketMeshBuilder` и генераторы из `swing` в общий модуль и отдать фронтенду треугольники, чем заново реализовывать 129 файлов на TS и потом искать расхождения с расчётом. Вариант «переписать на JS» остаётся правильным для более поздней офлайн-версии, когда стоимость уже окуплена.

Усиливает эту рекомендацию то, что точка входа уже имеет нужную форму. `RocketMeshBuilder.buildSnapshot(rocket, renderingConfiguration)` — чистая функция без обращения к OpenGL: существующий тест `swing/src/test/java/info/openrocket/swing/gui/figure3d/geometry/RocketMeshBuilderTest.java:51` вызывает её из обычного `BaseTestCase` без тега `requires-live-opengl` (такие теги стоят только на пяти golden-тестах рендеринга и Photo Studio). Возвращаемый `RocketSceneSnapshot` уже разложен на записи `ComponentInstance`, `MotorInstance` и `ParticleEmitterPlan` с доступом по `getComponentInstances()`, `getMotorInstances()` и `getFlightConfigurationId()` (`swing/.../figure3d/geometry/RocketSceneSnapshot.java:24`, `:31`, `:48`, `:79-87`), а сам `Mesh` заявлен как не зависящий от API отрисовки и пригодный для экспорта (`Mesh.java:13`). То есть веб-адаптеру нужен не перенос рендерера, а JSON-сериализация уже готового снимка и переезд пакета `geometry` в модуль, доступный серверу.

## 7. Офлайн-режим: аудит

Что подтверждает идею gradual offline: ядро не требует дисплея, а настолка, наоборот, на headless-JVM отказывается стартовать (`swing/.../startup/SwingStartup.java:313-318`). В репозитории нет ни batch-режима, ни headless `main()` в продуктовом коде — существующие `main()` это утилиты (`utils/TestFunctionOptimizer.java:74`, `file/svg/export/SVGBuilder.java:402`, `database/UpdateBundledMotorDatabase.java:21`).

Что тормозит перенос ядра в браузер:

| Фактор | Почему мешает |
|---|---|
| Guice 7 | активное использование reflection при сборке инъектора |
| ClassGraph + ASM | сканирование classpath для `@Plugin`-поиска (`core/.../plugin/PluginModule.java:18-52`) |
| GraalJS/Truffle | интерпретатор JS внутри JVM; в браузере его смысл обнуляется |
| sqlite-jdbc | нативный SQLite поверх JDBC (`ThrustCurveMotorSQLiteDatabase.java:126`) |
| `java.prefs`, `java.desktop` | платформенные модули (`module-info.java:10`, `:18`) |
| Дисковые записи | `motors.db` копируется в домашний каталог при старте (`MotorDatabaseInitializer.java:62`) |
| Глобальный синглтон | один процесс = одна инициализация, без shutdown |

Плагинная система устроена так, что офлайн её почти не касается: JAR-плаганы ищутся на classpath плюс свойство `openrocket.plugins` (`core/.../startup/jij/PluginClasspathProvider.java:19`, `:119-136`), легаси-`net.sf` переименовываются ASM'ом на старте (`core/.../plugin/JarMigrationHelper.java:24-40`), а вкладываются плагины как simulation extensions (`core/.../simulation/extension/SimulationExtensionProvider.java:7`). Связь со Swing ограничена семью файлами конфигураторов (`SwingSimulationExtensionConfigurator.java:10`, используется в `SimulationOptionsPanel.java:588`), поэтому веб-версии нужен не плагинный механизм, а JSON-схема параметров расширения. Подтверждает плановое «систему плагинов спроектировать отдельно»: перенести их автоматически нельзя.

## 8. Спецификация API адаптера

Контракт доменный, а не отражение классов ядра — ровно так, как требует план (раздел 5), и с учётом того, что имена `Component`/`Stage`/`ComponentGroup` в коде отсутствуют.

| Операция | Что происходит в ядре | Примечание |
|---|---|---|
| `POST /projects` (загрузить `.ork`) | `GeneralRocketLoader.load()` | возвращает документ + предупреждения разбора |
| `GET /projects/{id}/tree` | обход `Rocket`/`ComponentAssembly` | форма зависит от лётной конфигурации |
| `PATCH /components/{id}` | сеттеры `RocketComponent` | ответ должен нести новые CG/CP/массу, а не только `ok` |
| `POST /components` | `addChild` (`RocketComponent.java:1931`) | тип → класс берётся из карты `DocumentConfig.java:69-108` |
| `GET /rocket/statics` | `MassCalculator` + `BarrowmanCalculator` | см. раздел 2.3; один вызов ради экономии пересчётов |
| `POST /simulations` | `Simulation.simulate()` | асинхронная HTTP-обёртка, ядро блокирующее |
| `GET /simulations/{id}/curve` | `FlightData` | пробы по времени, сжатие на сервере |
| `GET /rocket/mesh?config=` | `RocketMeshBuilder` (рекомендация раздела 6) | треугольники + normal + UV + `surfaceID` |
| `POST /projects/{id}/save` | `GeneralRocketSaver.save()` | всегда отдаёт версию 1.11 |

Данные об ошибках: ядро уже оперирует `WarningSet`/`ErrorSet` (`OpenRocketSaver.java:82`), поэтому адаптеру не нужен собственный формат диагностики — предупреждения ядра и есть пользовательские предупреждения.

Тестовая база для сверки «веб считает как настолка» почти бесплатна: Guice-бутстрап `BaseTestCase` (`core/src/test/java/info/openrocket/core/util/BaseTestCase.java:19-26`), готовые ракеты в `TestRockets` (`core/src/main/java/info/openrocket/core/util/TestRockets.java:72` — фабрика лежит в main-исходниках), пример полной симуляции в `core/src/test/java/info/openrocket/core/simulation/BansheeMk2SimulationTest.java:26-57`, аэродинамика — `BarrowmanCalculatorTest.java:48-53`, разбор `.ork` — `ExampleFilesTest.java`. Ни окна, ни OpenGL для этого не нужно.

## 9. Структура и оценка

### 9.1 Размещение

Веб-часть живёт в этом же репозитории (решение принято), поэтому предлагаемая структура: `web/app` (TypeScript + Three.js), `web/api` (новый Java-модуль адаптера поверх `core`), `web/docs` (этот документ), плюс Gradle-модуль `:web-api` в `settings.gradle` рядом с `:core` и `:swing`. Копию сборки ядра избегаем: `core` уже публикуется, и его версия вычитывается из `core/src/main/resources/build.properties` (`build.gradle` в корне, `version = buildProperties['build.version']`).

Минус общего репозитория, который надо принять осознанно: релизный цикл фронтенда связывается с циклом ядра, а сборка тянет git-подмодуль `openrocket-database` (`core/resources-src/datafiles/openrocket-database`, `.gitmodules`), который копируется в ресурсы зада `externalComponentsCopy`.

### 9.2 Оценка против плана

Оценки плана в человеко-месяцах и моя правка после чтения кода:

| Этап плана | План | Поправка | Причина поправки |
|---|---|---|---|
| Аудит и концепция | 1–2 | подтверждается | это и есть данный документ |
| Backend и интеграция ядра | 2–3 | **3–5** | адаптер сам собирает статику (2.3), нет headless `main`, асинхронные загрузчики баз, записываемый том под `motors.db`, изоляция графа объектов на запрос, сериализация ~23 типов компонентов |
| Интерфейс и редактор | 4–6 | подтверждается | ~23 формы параметров + ~6 общих секций, но зато undo/redo уже в ядре (`OpenRocketDocument.java:683-889`) |
| 3D и 2D | 3–5 | **5–8** при меши из Java / **8–12** при переписывании на TS | раздел 2.2 и 6: общей геометрийной спецификации нет |
| Симуляции | 2–4 | подтверждается | блокирующий API + `SimulationListener` |
| Файлы и библиотеки | 1,5–3 | подтверждается | формат зрелый; закладывать тесты на потерю неизвестных тегов (раздел 5) |
| Офлайн | 3–6 | **4–8** или отложить | раздел 7: сервисная обвязка ядра |
| Тестирование | 3–5 | подтверждается | харнес уже существует (раздел 8) |
| **Итого** | 19,5–34 | **24,5–40** | planning-бюджет 30–45 |

Честный процент готовности самого плана: архитектурные решения подтверждаются кодом примерно на 75% (ядро действительно изолируется и публикуется, физику переписывать не нужно), оценки этапа 3 и состава MVP — примерно на 40% (не учтены две генерации геометрии, печать, декали, редактор пресетов и немодальная панель параметров), а раздел «офлайн через TeaVM» — на 20%, поскольку не проверен запуском.

### 9.3 Что делать первым

Приоритет — снять риск, а не построить экраны. Состояние на 18.12.2026 (проверки — раздел 11):

1. **Прототип меши из Java — сделан в форме прогона, раздел 12.** Гипотеза подтверждена на реальном файле пользователя; из механики осталось превратить снимок в HTTP-ответ (JSON или бинарные буферы) и решить, живёт ли сериализация в `:web-api` или в перенесённом пакете.
2. **Headless-прогон расчёта — сделано.** `OpenRocketCoreTest` (32 теста) стартует ядро, грузит базы, читает примеры `.ork` и считает симуляции без окна; численные ожидания для конкретного файла пользователя остаются незафиксированными.
3. **Ява на машине — сделано.** Temurin JDK 17.0.21.1+2, portable-раскладка в `C:\Users\user\.jdks\jdk-17`, та же минорная линейка, что в CI (`.github/workflows/build.yml`, `Setup JDK 17`).
4. **Решение по плагинам и печати** — отложить до MVP, но зафиксировать как отдельные проектные задачи, а не как «перенесётся само».

## 10. Что осталось непроверенным

- **TeaVM не запускался.** Вывод о стоимости офлайна построен на составе зависимостей и на предупреждении самого TeaVM; эмпирический прогон одного расчётного сценария — открытая работа (пункт 8 раздела 9 плана).
- **Полный прогон тестов — частично.** Зелёные: `:core:test --tests OpenRocketCoreTest` (32 теста), `:swing:test --tests RocketMeshBuilderTest` (8) и полный `:swing:test` (522 теста за 3 м 3 с, live-OpenGL исключён флагом CI). Не гонялись: полный `:core:test`, checkstyle, SpotBugs и JaCoCo-порог 0.6.
- **Числа пакетов** получены подсчётом файлов и сверены выборочно (795/575/35/129/39 перепроверены отдельно); они описывают порядок величины, а не гарантию на следующий коммит.
- **Производительность на Android-планшетах** не измерялась; нагрузочные испытания этапа 7 остаются открытым вопросом плана.
- **В браузере проверено только изображение.** Рендер подтверждён headless Chrome на двух файлах и одном разрешении; движение мышью, зум и загрузка локального `.ork` остались непроверенными (раздел 13).

Список написан в начале пути, и к теперешнему дню три первых пункта из него закрыты: полный `:core:test`
(1772 теста), checkstyle, SpotBugs и порог JaCoCo зелёные (§30), прогон TeaVM сделан — ядро он не перенёс,
и это отдельный результат (§34), а браузер проверяется щупами не только на картинку: дерево, панель,
жест пальцем, список истории, все девятнадцать образцов и круг сохранения (§13, §17, §24, §36, §37 и
`web/tools/README.md`). Открытым остаётся ровно одно — железо: ни один Android-планшет не измерен, и
живой палец на нём тоже.

## 11. Проверено прогонном на этой машине

Окружение: Temurin JDK 17.0.21.1+2 (portable, `C:\Users\user\.jdks\jdk-17`), Gradle 9.8.2 из обёртки, Windows, без прав администратора. Команда — `gradlew --no-daemon --console=plain :core:test --tests "info.openrocket.core.startup.OpenRocketCoreTest"`, результат `BUILD SUCCESSFUL`, 32 теста за 17,3 с; полная сборка 13 мин 8 с, из которых почти всё — загрузка дистрибутива Gradle и зависимостей (кэша `~\.gradle` до этого не было).

Что этим закрывается:

- **Ядро работает headless.** Guice-инъектор, `Translator`, `ApplicationPreferences`, DAO пресетов и база двигателей собираются и работают без окна и без дисплея; повторный вызов `initialize()` идемпотентен (`testDoubleInitializeIsIdempotent`).
- **База ThrustCurve читается из SQLite**: 1528 двигателей, 1942 тяговых кривых, 44429 точек данных — при том, что `datafiles/thrustcurves/thrustcurves.db` в ресурсах отсутствует. Значит, достаточно поставляемого `initial_motors.db` (2,5 МБ), а задача `serializeEngines` нужна только для пересоздания полной базы. Для веб-бэкенда это различие важно: записываемый том нужен под `motors.db` в домашнем каталоге, а не под пересборку ресурсов.
- **Загрузка и симуляция примеров без GUI.** `testSimulateAllExampleFiles` (7,9 с), плюс двухступенчатая, трёхступенчатая и кластерная ракеты читаются и считаются; компонентные пресеты наполнены (`testComponentPresetDatabaseHasBodyTubes`).

**Меши строятся без OpenGL — проверено отдельным прогоном.** `:swing:test --tests RocketMeshBuilderTest` → `BUILD SUCCESSFUL`, 8 тестов за 6,4 с (сборка 1 мин 52 с). Тест собирает `TestRockets.makeClusterPods()` и сравнивает меш-снимки, канат стабилизатора, касательную установку TubeFin и разбиение поверхностей по appearance — всё в обычном JVM без дисплея. Это самое дешёвое подтверждение рекомендации раздела 6: генератор геометрии пригоден как серверный поставщик треугольников, а `:swing:extractLwjglNatives` при этом отрабатывает, но канвы не создаёт.

Замечание наблюдателя: компиляция `swing` выдаёт `warning: using incubating module(s): jdk.incubator.vector`, которого нет в исходниках и в `.gradle`-файлах (0 совпадений по репозиторию) — он приходит с module path вместе с зависимостями `swing`. Практического запрета для адаптера это не создаёт, но при переносе пакета `geometry` в общий модуль стоит убедиться, что он не наследует эту инкубаторную зависимость.

Побочные наблюдения прогона, полезные для адаптера:

- Поток `DatabaseLoadingThread` дописал лог уже после того, как тесты завершились — загрузчики баз переживают конец вызова, что подтверждает асинхронность `CoreModule.startLoader()` и обязательность `blockUntilLoaded()` на старте сервиса, иначе первый запрос к базе двигателей уйдёт в пустой набор.
- Задача `:core:externalComponentsCopy` копирует 16 `.orc`-файлов базы компонентов из git-подмодуля в ресурсы, поэтому клон без `git submodule init` не собирается (`externalComponentsValidate` в `core/build.gradle`) — это надо помнить при сборке веб-бэкенда в контейнере.
- Компиляция ядра даёт предупреждения о deprecated и unchecked API, но checkstyle/SpotBugs при `:core:test` не выполняются; полный `check` оставлен на CI.

## 12. Прототип «меши из Java» на месте

Решение зафиксировано: пакет `figure3d/geometry` остаётся в `swing`, а новый Gradle-модуль `:web-api` (`web/api`, подключён в `settings.gradle`) зависит от `:core` и `:swing` целиком. Проверка — `MeshReport.summarize(Rocket)` (`web/api/src/main/java/info/openrocket/webapi/MeshReport.java`), который вызывает `RocketMeshBuilder.buildSnapshot` и считает результат; OpenGL-канва не создаётся. Прогон на `lvl 2 rocket design.ork` (формат 1.4): `BUILD SUCCESSFUL`, `MeshReportTest` зелёный, 11 с.

Результат для этого файла: **7 экземпляров компонентов, 1 экземпляр двигателя, 5 уникальных мешей, 5823 вершины, 8448 треугольников**, границы `0..35.176` по оси и `±3.324` поперёк в единицах сцены (`RenderingConstants.WORLD_SCALE = 20.0`, `swing/.../constants/RenderingConstants.java:45`, то есть ≈1,76 м по оси и ≈0,33 м поперёк). Поперечное число — размах стабилизаторов, а не корпус: в XML этого файла `<radius>0.0562</radius>`, то есть корпус 112 мм, а длины компонентов (0.45 + 1.2192 + …) и дают ≈1,76 м по оси. Число уникальных мешей меньше числа экземпляров — переиспользование меша между экземплярами работает и извне модуля. Это годится как оценка полезной нагрузки: при упакованном layout'е `Vertex.FLOATS_PER_VERTEX = 9` (`swing/.../geometry/Vertex.java:28`) это ≈210 КБ вершин и ≈100 КБ индексов на конфигурацию в бинарном виде, поэтому JSON из чисел с плавающей точкой стоит заменять типизированными буферами, иначе ответ раздуется в разы.

Цену решения «на месте» пришлось платить в трёх местах, и это стоит зафиксировать, потому что каждая новая потребующая сторона наступит на то же:

1. **`swing` не экспортировал ни одного пакета.** `swing/src/main/java/module-info.java` объявлен как `open module` с `requires`/`uses`/`provides`, но без единого `exports`, поэтому `figure3d.geometry` из другого модуля просто не виден. Пришлось добавить `exports info.openrocket.swing.gui.figure3d.geometry;` и `exports ...figure3d.scene.properties;` — единственная правка в upstream-исходники в этом прототипе. Побочный плюс: остальная настолка осталась инкапсулирована, что и требовалось принципом «не пускать фронтенд внутрь ядра».
2. **Новый subproject обязан быть JPMS-модулем.** Корневой `build.gradle:164` вызывает `modularity { }` для всех `subprojects` безусловно, а расширение плагин создаёт только когда у проекта есть `module-info.java`; без него конфигурация падает с `Could not find method modularity()`.
3. **Замыкание модулей рантайма требует повторяемой настройки.** Загрузочный слой разрешает весь граф `requires` ядра, поэтому `:web-api` пришлось заново объявить маппинг имени из `core/build.gradle` (`org.gradlex.extra-java-module-info`, `obj-0.4.0.jar` → `de.javagl.obj`) и отдельно указать `org.joml:joml:1.10.9`, который `swing` держит как `implementation` и не отдаёт потребителям.

Отсюда практический вывод: если модулей вокруг ядра станет больше одного, маппинг `extra-java-module-info` и объявление `joml` надо поднять в корневой `subprojects`, иначе они будут дублироваться в каждом новом модуле. Отдельно отмечу, что предупреждение `jdk.incubator.vector` дошло до компиляции `:web-api`, так что инкубаторная зависимость всё-таки передаётся потребителям `swing` — вопрос из раздела 11 на этом закрывается в пользу «наследуется».

### 12.1 OBJ как доказательство геометрии

Задача `:web-api:meshReport` (`main` без аргументов, пути по умолчанию разрешаются от каталога модуля) пишет `web/api/build/web-api/mesh.obj`: **8448 треугольников, 640 КБ текста**, групп 8 — `TrapezoidFinSet` ×4, `NoseCone`, `BodyTube`, `InnerTube`, `Motor`. Счётчики сходятся с отчётом снимка до единицы: `v=5823`, `vn=5823`, `f=8448` против `vertices=5823`, `triangles=8448`. Четыре группы стабилизаторов при пяти уникальных мешах на семь экземпляров компонентов — это работающее раскрытие экземпляров лётной конфигурации вместе с переиспользованием меша.

Текстовый OBJ при этом весит вдвое больше оценённого бинарного транспорта (640 КБ против ≈310 КБ), что и раньше указывало на типизированные буферы как на формат отдачи.

### 12.2 Порядок экземпляров в снимке неустойчив

Два прогона одного и того же кода на одном и том же файле дали разные байтовые последовательности (640054 и 637026 байта) при одинаковых счётчиках: различился **порядок групп**. Причина в коде ядра: `InstanceMap` — это `ConcurrentHashMap<RocketComponent, ArrayList<InstanceContext>>` (`core/.../rocketcomponent/InstanceMap.java:15`), а `RocketComponent.hashCode()` возвращает `id.hashCode()` (`RocketComponent.java:2874`), то есть порядок обхода зависит от GUID, назначаемого при загрузке, а не от позиции компонента.

Практическое следствие для адаптера: порядок экземпляров в `RocketSceneSnapshot` нельзя ни кэшировать, ни сравнивать между запросами, пока он не отсортирован по устойчивому ключу (имя и путь компонента, либо сам `id`). Тест «снимок побайтово равен эталону» на этом фронте был бы дрейфующим, а клиент, полагавшийся на порядок групп, получал бы перестановку материалов без всякого изменения конструкции.

### 12.3 Локаль вывода

Вывод `main` подхватывает локаль хоста: в CLI это оказался `ru_RU`, из-за чего границы печатались как `[0,000,-3,324,...]`, тогда как тесты всегда видели точки — корневой `build.gradle` принудительно ставит тестовому JVM `user.language=en`. Отчёт теперь форматируется через `Locale.US`. Это же замечание относится к будущему сервису: локаль надо фиксировать явно, иначе форматирование чисел и дат в ответах будет зависеть от того, под какой учётной записью поднялся процесс.

## 13. Браузер: .ork открывается и виден глазами

Запускается `:web-api:runServer` и открывается `http://127.0.0.1:8081/`. Сервер — `MeshServer` на встроенном `jdk.httpserver` (контексты `/` для страницы, `/api/mesh` для геометрии, `/api/health` для диагностики, исполнитель из двух потоков); страница — `web/api/web/index.html` и `app.js` на Three.js 0.169.0 через importmap с unpkg, orbit-управление рукописное (pointer + wheel), чтобы не тащить `OrbitControls` вторым модулем.

Тело ответа `/api/mesh` — big-endian `ORM1`: магия, int32 `vertexCount`, int32 `indexCount`, float32 `boundsMin[3]`, float32 `boundsMax[3]`, float32 позиции, float32 нормали, uint32 индексы. Девять float на вершину, как в `Vertex.FLOATS_PER_VERTEX`, то есть ровно те ≈310 КБ, что предсказывал раздел 12.

Проверка сделана браузером, а не curl'ом: headless Chrome (`--headless=new --virtual-time-budget=20000`) снял скриншот и `--dump-dom`. В дампе виден `<canvas data-engine="three.js r169" width="1258" height="621">` и строка статуса `5823 вершин / 8448 треугольников`, на скриншоте — ракета целиком (обтекатель, корпус, стабилизаторы). Значит, модуль загрузился из CDN, парсер отработал и WebGL действительно что-то нарисовал.

Числа, сошедшиеся до байта: `lvl 2 rocket design.ork` → 5823 вершины, 8448 треугольников, 241164 байта ответа (4+4+4+6·4+5823·9·4+25344·4), границы `0…35.1758` по оси и `±3.324` поперёк в единицах сцены. Второй файл — `core/src/main/resources/datafiles/examples/Three stage low power rocket.ork` → 22590 вершин, 26664 треугольника, 862164 байта, и он же отрендерился по `?file=`.

Оба найденных на этом этапе бага видны были только глазами, curl их не показал:

1. границы не накапливались, и заголовок отвечал `X-Mesh-Bounds: Infinity,…,-Infinity,…`; теперь `min.min(position)`/`max.max(position)` считаются в том же проходе `MeshBuffers.append`.
2. сервер писал в поле `indexCount` число треугольников (`indices.length / 3`), а клиент читал это поле как число индексов и рисовал треть геометрии — 2816 вместо 8448, ракета выглядела обрубком. Сейчас поле означает именно число индексов, а парсер после чтения проверяет `view.byteLength === offset`, чтобы расхождение раскладки падало явной ошибкой, а не молча рисовало огрызок.

Отдельно про URL: `jdk.httpserver` отвергает обратную косую черту в URI ещё до обработчика (`400 Bad request URI`), поэтому путь в `?file=` обязан быть percent-encoded. Страница кодирует сама через `encodeURIComponent`, но написанный от руки `?file=D:\…` даст 400. Страница читает `?file=` из собственного адреса, так что ссылка на конкретную модель получается разделимой.

Что этот этап ещё не доказывает: orbit и зум колесом проверены только кодом (headless не двигает мышью), ничего не проверялось под параллельными запросами и с кэшированием статики (`no-store` сейчас запрещает кэш совсем). Регрессия на этой контрольной точке: `:web-api:test` → `BUILD SUCCESSFUL`, 12 с.

### 13.1 Файл можно принести с собой

Читать путь с диска сервера удобно для отладки, но браузер своего пути не знает, поэтому `/api/mesh` принимает ещё и `POST` с телом из байтов `.ork` (не multipart — `fetch` отдаёт `File` как тело как есть): сервер пишет во временный файл с суффиксом `.ork`, грузит его тем же `GeneralRocketLoader` и удаляет в `finally`. Проверено curl'ом: тот же `lvl 2 rocket design.ork`, переданный телом, отвечает байт в байт как и GET по пути — `241164` байта, `X-Mesh-Vertices: 5823`, `X-Mesh-Triangles: 8448`; тело, которое не `.ork`, получает `400` с текстом ошибки вместо стека. После этой правки `:web-api:test` прогнан заново — `BUILD SUCCESSFUL`.

Страница при выборе файла в `<input type="file">` шлёт именно `POST`, а текстовое поле остаётся для пути на сервере; сам диалог выбора ещё не нажимали живьём, так что эта ветка проверена только curl'ом и дампом DOM.

## 14. Живая модель: параметр меняется на сервере, числа приходят в браузер

Цех уже не «один запрос — один файл». `DesignSession` (`web/api/src/main/java/info/openrocket/webapi/DesignSession.java`) держит открытую модель между запросами, `/api/stats` отдаёт `{"dimensions":[…],"stats":{…}}`, а `/api/param?name=&value=` меняет одну размерность и отвечает тем же телом; страница рисует слайдеры из списка сервера, а не из своих догадок. Это первая проверка залога «состояние живёт в Java, браузер тонкий» — того, на чём висит весь план редактора.

Статику ядро отдаёт тремя разными вызовами, и общего класса у него нет (раздел 2.3 подтвердился на коде): `MassCalculator.calculateLaunch(config).getCM()` для центра масс, `new BarrowmanCalculator().getCP(config, new FlightConditions(config), new WarningSet())` для центра давления и `CaliberUnit.calculateCaliber(rocket)` (`core/…/unit/CaliberUnit.java:120`) для калибра как базы запаса; сама конфигурация берётся так же, как в 3D-виде, — `rocket.getSelectedConfiguration()` (`swing/…/geometry/RocketMeshBuilder.java:114`). Запас — `cpX − cgX`, в метрах и в калибрах.

Замерено на этой машине, localhost, на файле пользователя:

- **числа возвращаются за 8–15 мс** (`/api/param` без перечитывания файла) — то есть модель в памяти действительно не перезагружается на каждое движение слайдера;
- **меш пересобирается за 112–252 мс** после того, как тело ответа обернуто в `BufferedOutputStream`; до этого было ~550 мс, потому что `DataOutputStream` отправлял в сокет каждое число по четыре байта. Физика дешевле геометрии примерно на порядок — это и есть аргумент в сторону кэша мешей и инкрементальной пересборки из этапа 3 плана;
- **геометрия следует за параметром ровно**: корпус 0,4 → 2,2 м двигает границу по оси с 22,79 до 54,79 единицы сцены, то есть с 1,14 до 2,74 м при `WORLD_SCALE = 20`; разность совпала с разностью значений до сантиметра;
- **числа ведут себя физически**: у файла запас отрицательный (−0,28 калибра), при укорочении корпуса до нижней границы становится положительным (+0,29), масса падает с 7,94 до 7,51 кг — хвостовой двигатель едет вперёд вместе с корпусом. Заодно видно, что знак запаса в этом дизайне отрицательный ещё до всяких правок.

Порядок экземпляров из раздела 12.2 исправлен: `MeshBuffers` сортирует экземпляры компонентов и двигателей по пути дочерних индексов от корня (`RocketComponent.getChildPosition`), а не по GUID, и `DesignSessionTest.twoLoadsOfOneFileProduceTheSameBytes` следит, чтобы два открытия одного файла давали одинаковые байты.

Что этот шаг доказывает и чего нет. Доказано, что round-trip «изменили параметр на сервере → браузер показал новые числа и новую геометрию» стоит дешевле, чем отдача треугольников, значит тонкому клиенту можно переспрашивать ядро на каждое редактирование. Не проверено: параллельные правки (сессия одна, под одним замком), отмена, сохранение изменённой модели обратно в `.ork` — то, что модель после загрузки мутируема, видно, а путь сохранения нет, — и совпадение чисел с панелью настолки: формула запаса и база калибра взяты из ядра, но рядом с окном Statistics никто эти цифры не ставил.

Ограничения подотладочной части стоит называть прямо: редактируются ровно две размерности (самая длинная труба корпуса и первый трапецеидальный или эллиптический набор стабилизаторов), потому что только у них значение — одно хранящееся число; у `FreeformFinSet` слайдер просто не появится. Подписи слайдеров — русские строки на сервере, то есть интернационализация ещё не тронута.

Регрессия на этой контрольной точке: `:web-api:test` → `BUILD SUCCESSFUL`, 4 теста за 33 с.

## 15. Обратный путь: изменённая модель сохраняется в .ork

`POST /api/save` отдаёт архив браузеру (`Content-Disposition` с суффиксом `-web`, число предупреждений ядра — в `X-Ork-Warnings`). Первая же попытка показала место, где assumption «ядро отдаёт байты в поток» не сработало: `GeneralRocketSaver` **не** является `RocketSaver` — публичных потоковых вариантов у него нет, публичный путь это `save(File, document)` (`core/…/file/GeneralRocketSaver.java:74`), а `saveAllPartsZipFile(OutputStream, …)` служит отдельному сценарию «zip со всеми деталями». Поэтому сессия пишет во временный файл и возвращает байты; для HTTP-адаптера это значит «одна лишняя запись на диск на каждое сохранение».

Проверено по HTTP, а не только глазами: корпус 2,0 м → масса 8,3065 кг, CG 2,0831 м, CP 2,0296 м, граница по оси 50,7918 единицы сцены (2,54 м); сохранение — 3318 байт, ноль предупреждений; те же байты, загруженные обратно через путь загрузки, дают **те же** границы и **те же** числа; в XML архива действительно лежит `<length>2.0</length>`, версия записи 1.11 — как и обещал раздел 5.

Что внутри архива после сохранения: `rocket.ork` и `2cd3f0ece24dbc2e1f2a527bb50318cd.rse` — тяговая кривая L400W. В исходном файле пользователя был только `rocket.ork` (1518 байт), то есть терять нечего, а сохранённый файл дополнительно несёт кривую двигателя. Что произойдёт с превью, миниатюрой и сохранёнными симуляциями у дизайна, где они есть, — не проверено: в этом файле их нет, а опции берутся из `document.getDefaultStorageOptions()`, как у настолки.

Не проверено: сам клик по кнопке в браузере — эндпоинт и наличие кнопки доказаны, загрузка файла кликом нет. Регрессия держит главное: `savedDesignLoadsBackWithTheSameNumbers` открывает сохранённый архив и сверяет треугольники, границы и массу (`:web-api:test` → `BUILD SUCCESSFUL`, 5 тестов за 13 с).

## 16. Сверка с настолкой и почему окно браузера было огромным

Проверка «глазами» нашла два настоящих бага и одно расхождение чисел, которого ждали.

**Сохранённый файл открывается настолкой с предупреждением — и это про версии, не про сохранение.** На машине стоит OpenRocket 24.12; он пишет формат 1.10 (`git show release-24.12:core/…/openrocket/OpenRocketSaver.java` → `FILE_VERSION_DIVISOR + 10`), а наше дерево пишет 1.11 (`core/…/openrocket/OpenRocketSaver.java:239`), отсюда «Unsupported document version 1.11 … attempting to read file anyway». Второе предупреждение — «Motor … L400W … has differing thrust curve than the original» — про встроенную в архив тяговую кривую: наш сохранитель кладёт `thrustcurves/<digest>.rse` из базы этого дерева, а приложение сравнивает её со своей копией базы и находит различие. Оба текста косметические: файл открылся, дерево компонентов и числа на месте. Для пользователя это значит, что веб-адаптер записывает файл **новее**, чем умеет читать его релизное приложение, — и если обратная совместность с релизом важна, версию записи надо делать предметом решения, а не следствием того, что ядро пишет 1.11 всегда.

**Огромное окно было багом вёрстки, не монитором.** `renderer.setSize(width, height, false)` запрещает three.js трогать CSS-размер холста, а своего размера холсту никто не выставлял — значит он показывался в размере буфера, то есть в `devicePixelRatio` раз больше контейнера. На экране с масштабом 2 это удвоение и уводило страницу в полосы прокрутки, а ракета выглядела обрезанной. Исправлено в `web/api/web/app.js`: `setSize` с обновлением стиля, `setPixelRatio` с потолком 2, `#scene { overflow: hidden }`, и вместо `window.addEventListener('resize')` — `ResizeObserver` на контейнере сцены, потому что строки слайдеров и цифр появляются после первой загрузки и отъедают высоту молча. Замерено headless Chrome: `<canvas … style="width: 1578px; height: 664px">` и `data-layout="1578x664@1.00 page 802/802"` — высота прокрутки равна высоте окна, полос нет. На масштабе 2 буфер станет вдвое больше, а CSS-размер останется размером контейнера, то есть тот же путь кода; собственные глаза пользователя на 4K остаются последним словом.

**Числа: веб воспроизводит своё ядро, а не релиз.** Тот же сохранённый файл прогнан ядром установленной 24.12 (`java -cp OpenRocket-24.12.jar` с маленьким зондом) и ядром этого дерева, при одном и том же Mach 0,3: масса 8,306495 против 8,3065 кг, центр масс 2,08267 против 2,0831 м — то есть совпадают, — а центр давления **1,9506 м против 2,0296 м**, 79 мм. Панель 2D-вида при этом показывает именно своё значение, и это не «веб считает иначе», а аэродинамика ядра, сдвинутая после релиза: `git log release-24.12..HEAD -- core/…/aerodynamics` содержит `Regularize low-aspect-ratio fin CP`, `Implement complete NACA 1307 fin-body interference`, `Fix tube-fin CP interpolation initialization` и `Fix transonic fin CNa endpoint derivative`. Практический вывод для плана: у веб-адаптера один источник истины — ядро этого дерева, и цифры релизной настолки с ним обязаны совпадать только на той же версии; владельцу браузера стоит показывать версию ядра, когда цифры начинают спорить.

Заодно проверена форма запроса, а не только значение: 2D-панель считает центр давления как **худший по углу крена** (`swing/…/scalefigure/RocketPanel.java:1500` вызывает `computePhysics(…, useWorstCP = Double.isNaN(cpTheta), …)`), поэтому `ModelStats` теперь просит `getWorstCP`, а не `getCP`. На этом дизайне значения совпали (тест печатает 2,0296 и 2,0296 — набор стабилизаторов симметричный), а стоит это 20 мс: `/api/stats` с 8–15 мс вырос до 35 мс, что всё ещё дешевле меша (261 мс). Mach тут ни при: `FlightConditions` по умолчанию уже 0,3 (`core/…/aerodynamics/FlightConditions.java:64`), и панель по умолчанию берёт те же 0,3 — `ApplicationPreferences.getChoice(key, max, def)` (`core/…/preferences/ApplicationPreferences.java:1171`, вызов на 551 строке) читается как «максимум 0,9, по умолчанию 0,3».

Мелочь транспорта, найденная по пути: `MeshServer` раскодирует запрос дважды — `getRequestURI().getQuery()` уже снимает процентное кодирование, а `URLDecoder.decode` (`web/…/MeshServer.java:311`) снимает его ещё раз. Для обычного адреса безобидно, но `+` в пути превратится в пробел, а литеральный `%` сломается; при настоящем контракте API (раздел 8) это стоит учесть.

Регрессия на этой контрольной точке: `:web-api:test` → `BUILD SUCCESSFUL`, 7 тестов за 7 с; новый `CoreNumbersTest` держит массу, CG, CP и запас на значениях этого ядра для сохранённого веб-адаптером файла и печатает сравнение «угол ноль» / «худший угол».

## 17. Дерево компонентов и выбор одного компонента в сцене

`GET /api/tree` отдаёт обход дерева ядра (`RocketComponent.iterator()` включает сам корень, поэтому порядок совпадает с деревом настолки) с идентификатором, именем, типом, глубиной и **списком срезов** буфера, которые компонент занимает. Идентификатор — позиции детей от корня через слэш (`0/1/0`), а не GUID: файл их может не нести, а дерево в настолке упорядочено именно по ним. Двигатель компонентом не является, поэтому висит под своим креплением с суффиксом `/motor` — так же, как 3D-вид группирует его для выделения (`RocketSceneSnapshot.MotorInstance.mountForSelectionGrouping`).

Главная находка шага: **компонент ≠ один меш**. `RocketMeshBuilder` выдаёт отдельный экземпляр на каждое перо стабилизатора, поэтому трапецеидальный набор пришёл четырьмя частями с одним идентификатором, и первая версия дерева схлопнула их в одну строку — 522 вершины из 5823 остались ни с чем. Тест поймал это по сумме срезов, а не по картинке; теперь строка дерева несёт массив `[[vertexStart, vertexCount, indexStart, indexCount], …]`, и клиент строит по мешу на срез, помечая их одним идентификатором, то есть выделяется весь набор перьев сразу.

Формат `ORM1` менять не пришлось: клиент сам режет уже полученные буферы по этим диапазонам, а `/api/tree` отвечает по **последнему построенному** мешу, а не пересобирая его, — иначе он описывал бы геометрию, которой у клиента нет. Обход дерева и слайдеры теперь ссылаются на компонент одинаково, и «самая длинная труба» из подборки перестаёт быть единственными адресом в модели.

Проверено без глаз: 9 тестов зелёные, причём `treeRowsAddUpToTheMesh` сверяет число срезов и суммы вершин и индексов с буфером; дамп DOM показывает семь строк с отступами 8/20/32/32/44/56/44 пиксела и числом треугольников на компонент (обтекатель 5856, корпус 384, внутренняя труба 384, двигатель 1152, набор перьев 672 = 4 × 168); `?select=0/1/1` подсвечивает все четыре пера на скриншоте, а после изменения параметра в DOM ровно один элемент с `class="selected"` — подсветка переживает перерисовку списка.

Не проверено: живой клик мышью (headless Chrome умеет только открывать ссылку), поведение выделения у компонента без геометрии — строка у него есть, а подсвечивать нечего, — и что делать с параллельными правками, когда дерево станет частью настоящего редактора.

## 18. Прозрачность материалов и первая симуляция под моделью

Пользователь смотрел сцену и попросил два: чтобы внутренние детали было видно сквозь корпус, и чтобы под моделью появились апогей, максимум скорости и время.

Прозрачность оказалась делом материала, а не геометрии: у общего материала сцена теперь `transparent` с `opacity` 0,42 и с выключенным `depthWrite`, потому что полупрозрачная поверхность, пишущая в буфер глубины, ровно так же прячет всё за собой, как и непрозрачная. Выбранный компонент остаётся плотным — иначе выделение растворяется вместе с корпусом. Переключатель «сквозь корпус» в шапке возвращает `opacity` 1 и `depthWrite` обратно, то есть прежний вид никуда не делся. Смена `transparent` требует `needsUpdate`, так как меняет собранный шейдер, а не только состояние смешивания.

Симуляция в ядре оказалась дешевле, чем можно ожидать от «настоящей симуляции»: `new Simulation(rocket)` и `simulate()` (`core/…/document/Simulation.java:516`) живут вне GUI, а все нужные числа движок уже считает сам в `FlightData.calculateInterestingValues()` (`core/…/simulation/FlightData.java:199`), который вызывает `BasicEventSimulationEngine` (`core/…/simulation/BasicEventSimulationEngine.java:192`). Условия — те же, что у новой симуляции настолки (`DefaultSimulationOptionFactory`: рельс 1 м, стандартная атмосфера, розовый шум ветра), и только зерно случайности закреплено (`20241201`), потому что `SimulationOptions` создаёт ветровую модель на `new Random().nextInt()`, а `toSimulationConditions()` клонирует её и засеивает значением зерна (`core/…/simulation/SimulationOptions.java:925`); без этого два запроса к одной и той же модели отвечали бы по-разному.

Здесь же первая цифра, которую нельзя показывать без пояснения. Для `lvl 2 rocket design.ork` расчёт даёт апогей 36,875 м, максимум скорости 66,88 м/с, время 1,0705 с, перегрузку 13,5 g — но траектория обрывается на 136-м шаге, когда ракета всё ещё летит вверх на 64 м/с. Причина не в веб-адаптере, а в самом дизайне: спасательного устройства в нём нет, а запас устойчивости отрицательный, отсюда два предупреждения ядра — «No recovery device defined in the simulation» и «Large angle of attack encountered (100,1°)». Для такого дизайна «апогей» — это конец посчитанной траектории, а не вершина подъёма по инерции, и страница говорит об этом текстом самого ядра: `SimulationReport` носит предупреждения с собой, а `GET /api/simulate` отдаёт их списком. Заодно это согласуется с красным «запас −0,28 калибра» в строке статики: число и предупреждение рассказывают одну историю.

Стоимость расчёта измерена, а не угадана: первый запуск после загрузки 219–255 мс (прогрев аэродинамики), повторный 47–69 мс, а серверный ответ со своей меткой `millis` показывал 120 мс холодным и 24 мс прогретым. Поэтому браузер зовёт `/api/simulate` после каждого изменения слайдера, но последним — модель на экране уже перерисована, и апогей приходит следом. Текст предупреждений переводит ядро: в серверном процессе на русской системе они пришли по-русски, в тестовой JVM (`user.language=en`) — по-английски, и тест проверяет английскую форму.

Глаза пользователя тут же принесли случай, которого в проверках не было: `TwoStageBasicImproved_EngineHolder.ork` с парашютом и двумя ступенями. Он же проверил главное предположение отчёта. `FlightData.calculateInterestingValues()` берёт **нулевую ветвь**, и было непонятно, чей полёт в ней лежит при разделении; зонд по двум ветвям показал, что нулевая — `Sustainer` (апогей 305,03 м, время 65,88 с, отстрел парашюта, ноль предупреждений), а отделившийся ускоритель живёт в ветви 1 и долетает только до 144,18 м за 11,75 с. Значит числа не смешаны и показывают именно полёт самой ракеты, но читаться должны с именем ветви: в ответ добавлены `branches` и `branchName`, а страница дописывает «ветвей: 2, считаю по «Sustainer»», когда их больше одной. Агрегировать по всем ветвям (максимум из обеих) не стали: у отделившегося ускорителя апогей ниже — 144 м против 305 м, — а «наивысшее из обеих» отвечало бы на вопрос «кто из них летел выше», а не «как высоко летела ракета».

Проверено числами и DOM, а не только глазами: 9 тестов зелёные, `simulationFliesTheDesignAndRepeatsItself` пиннит апогей и пик скорости, требует, чтобы предупреждение доехало до ответа, и сверяет, что закрепленное зерно повторяет полёт, а `twoStageFlightDescribesTheSustainer` держит две ветви, имя `Sustainer`, раскрытие парашюта, апогей 305 ± 1 м и время 65,9 ± 1 с; дамп DOM показывает строку «апогей 36.9 м · макс. скорость 66.9 м/с · время 1.07 с · перегрузка 13.5 g» с двумя предупреждениями; после `?bodyTubeLength=2.2` те же поля дают 47,4 м, 73,7 м/с и 1,25 с, а статус — «полёт 24 мс», то есть пересчёт действительно происходит на изменении параметра, а не только при загрузке. Скриншот подтверждает, что корпус полупрозрачный и внутренняя труба видна.

Не проверено: собственный клик по переключателю (headless Chrome только открывает ссылку) и условия симуляции, которые пользователь пока не видит и не может менять, — расчёт идёт с дефолтом ядра (рельс 1 м, стандартная атмосфера, ветер по умолчанию). Числа предупреждений при этом настоящие: они из того же `FlightData`, который читает таблица настолки.

## 19. Условия симуляции в интерфейсе и кривая полёта под моделью

Шаг начался с двух чисел, которые движок уже считал, но молча: `groundHitVelocity` и `optimumDelay`. Теперь они в строке под моделью — «у земли 5,8 м/с» и «оптимум задержки 4,80 с», — и у этой пары смысл появляется только вместе: мягкая посадка под парашютом и задержка, при которой апогей был бы наивысшим.

Главное в этом шаге — не числа, а то, что их нельзя показывать без условий, в которых они получены. `SimulationReport` носит с собой `conditions`, `configuration` и `configurations`, `motors`, а `GET /api/simulate` принимает условия параметрами запроса и летит уже с ними: одно сообщение и меняет ветер, и отвечает теми значениями, при которых считает, поэтому строка чисел не может оказаться от другого ветра, чем поля над ней. `DesignSession` хранит `SimulationOptions` между запросами, и третий запрос без параметров повторил второй — сохранение проверено, а не предполагается.

Ловушка, на которой этот шаг пошатнулся: `new Simulation(rocket)` сам тянет условия из `DefaultSimulationOptionFactory.getDefault()` (`core/…/document/Simulation.java:190`), то есть из настроек запуска настолки. Подмена их на `new SimulationOptions()` — казалось бы эквивалентную — молча обнулила ветер: на этой машине настройки несут средний ветер 2,0 м/с, отклонение 0,2 и турбулентность 0,1, и тестовая ракета вместо 36,875 м полетела на 182,20 м, а двухступенчатая — на 321,19 вместо 305,03. Разобрано замером, а не догадкой: зонд в одной JVM прогнал обе версии четыре раза подряд и получил 36.875162 / 182.200412 / 36.875162 / 182.200412 при полностью совпадающем `toString()` опций — ветровая модель в нём печатается как объект, а её содержимое `toString()` не показывает. Лечится тем, что сессия берёт условия у того же источника, откуда их берёт настолка: `new Simulation(rocket).getOptions()`. Попутно видно, что `PinkNoiseWindModel.loadFrom` (`core/…/models/wind/PinkNoiseWindModel.java:249`) переносит среднее, направление и отклонение, но не зерно — зерно надевается на клон в `toSimulationConditions()` (`core/…/simulation/SimulationOptions.java:925`).

Список конфигураций страница получает тот же, что и селектор настолки: `Rocket.getFlightConfigurations()` отдаёт `FlightConfigurableParameterSet`, обход которого включает и запись по умолчанию, поэтому в ответе две строки — `[Без двигателей]` и `[L400W-P]`. Имена им даёт `FlightConfiguration.getName()` (`core/…/rocketcomponent/FlightConfiguration.java:612`), то есть это описание моторов, а не имя, которое дал человек. Ключ — полный UUID, и `withConfiguration` отказывает ключу, которого в конструкции нет, чтобы опечатка не улетела незаметно «в другую конфигурацию». Моторы в ответе перечислены через `FlightConfiguration.getAllMotors()`; тут всплыло, что `MotorMount` — интерфейс без `getName()`, так что крепление придётся приводить к `RocketComponent` (на этом compile error и поймался).

Кривая полёта читается теми же доступами, что и график настолки: `DataBranch.getView(FlightDataType…)` (`core/…/simulation/DataBranch.java:136`). Ответ несёт `series` — время, высота и полная скорость, прореженные до 200 шагов, причём последний шаг сохраняется всегда, потому что на дизайне без спасателя именно он и есть вся история полёта, — `otherBranches` с отдельной кривой для отделившейся ступени и `moments` с событиями. Для двухступенчатого дизайна весь ответ весит 6084 байта на 180 точек, а события приходят в том порядке, в котором их записал движок: `LAUNCH@0`, `IGNITION@0`, `LIFTOFF@0.102`, `LAUNCHROD@0.264`, `BURNOUT@1.86`, `EJECTION_CHARGE@1.86`, `STAGE_SEPARATION@1.86`, `IGNITION@1.86`, `BURNOUT@3.72`, `APOGEE@8.517`, `EJECTION_CHARGE@8.72`, `RECOVERY_DEVICE_DEPLOYMENT@8.721`, `GROUND_HIT@65.879`, `SIMULATION_END@65.879`. Названия — из перечисления самого ядра, и подпись на графике обязана ключеваться именно ими: первая догадка `LAUNCH_ROD_CLEAR` не рисовала ничего молча, настоящее имя — `LAUNCHROD`.

Числа сошлись с настолкой до цифры: для `TwoStageBasicImproved_EngineHolder.ork` веб-адаптер даёт апогей 305,033 м, максимум 77,301 м/с, время 65,879 с, перегрузку 10,93 g, у земли 5,811 м/с, оптимум задержки 4,797 с — скриншот настолки показывал 305,0 / 77,3 / 65,88 / 10,9. Условия при этом действительно действуют: ветер 8 м/с и высота старта 1500 м превращают 36,875 м тестовой ракеты в 14,03 м, и ответ честно доносит до страницы и 8, и 1500.

Проверено числами, DOM и скриншотом: 13 тестов зелёные; тест двухступенчатого полёта держит теперь и кривую (начинается с нуля, кончается на последнем посчитанном шаге, верхушкой совпадает с апогеем, не длиннее 201 точки), и событие раскрытия спасателя, и вторую ветвь с именем `Booster`; HTTP-ответ принес 180 точек и 6084 байта; скриншот показывает график с обеими кривыми, штрихами событий и подписью, а под ним — поля условий со значениями, которые сервер назвал сам (ветер 2.0, порывы 0.2, турбулентность 0.10, высота 0, направляющая 1.00, конфигурация `[C6-5; C6-0]`). Подписи событий расставлены по четырём строкам с проверкой наложений, потому что конструктор упаковывает четыре события в одну десятую секунды, а на шкале в минуту это несколько пикселей.

Не проверено и остаётся названо вслух: живой клик мышью (headless Chrome только открывает ссылку) и то, что стартовые условия приходят из настроек запуска этой машины, — сравнимость с настолкой держится ровно пока настройки те же, и именно поэтому ответ повторяет их каждый раз. Из настолки не перенесено пока: выбор величин и единиц на графике, таблица полётных данных, список симуляций у одного дизайна и правка параметров любого компонента — страница по-прежнему двигает два размера.

## 20. Условия в адресной строке и первый замер на телефоне

Условия полёта переехали в URL короткими именами — `?wind=8&gust=0.8&turb=0.10&alt=1500&rod=1.00&conf=1`. Короткими, потому что на телефоне поле адреса вмещает шесть таких чисел, но не UUID конфигурации, а ссылка на прогон должна читаться и пересылаться. Таблица соответствия одна (`urlConditions` в `web/api/web/app.js`), сама страница по-прежнему оперирует серверными именами: расхождение имён URL и API в одном месте дешевле, чем в десяти. Конфигурация в адресе — номер в списке (или начало ключа): список становится известен только после первого ответа, поэтому `conf` стоит один дополнительный расчёт, 20 мс прогретым сервером.

Адресная строка стала источником истины при загрузке, и вот почему: открытие дизайна сбрасывает условия сессии на дефолт ядра, так что без восстановления из URL перезагрузка страницы молча возвращала 305 м вместо тех 226 м, которые человек видел до перезагрузки. Пересчёт пишет URL через `replaceState`, а не `pushState`: пересчёт — не навигация, и листать назад по каждой цифре, введённой в поле, никто не хочет.

То, что параметры доходят до расчёта, видно по числам: `?wind=8&alt=1500` на двухступенчатом дизайне даёт апогей 225,9 м вместо 305,0, время 46,95 с вместо 65,88, у земли 9,9 м/с вместо 5,8 и оптимум задержки 3,80 с — и ядро само добавило предупреждение, которого при ветре 2 м/с не было: «Раскрытие устройства спасения на высокой скорости (22,7 m/s)». Заодно видно, что «порывы» подскочили до 0,8 сами: ядро при смене среднего ветра пересчитывает отклонение из турбулентности (`PinkNoiseWindModel`), то есть поле «порывы» не независимо от «ветра» — настолка делает ровно так же.

Мобильный экран до этого измеряли вслепую, поэтому добавлен `web/tools/mobile-probe.mjs` (узел + CDP `Emulation.setDeviceMetricsOverride`): `--window-size` в headless Chrome сам по себе не меняет `clientWidth`, и «мобильный» прогон может молча мерить десктоп. Замер при 430×940 и 834×1112 даёт `scrollWidth` равным ширине вьюпорта, и ни одна строка не вылезает за правый край. Из замера выросли три правки: дерево компонентов под 900 px становится полосой над сценой (иначе оно съедало треть экрана), длинные пути и имена получают `overflow-wrap: anywhere`, и предупреждение `ResizeObserver loop` больше не красит строку статуса — на планшете оно срабатывало и перекрывало настоящий статус.

Размеры из ползунков поехали в адрес той же дорогой, но именуются полным серверным именем — `?bodyTubeLength=0.2&finSpan=0.03&wind=8.0&alt=1500&file=…&gust=0.8&turb=0.10&rod=1.00&conf=1`. Не сокращены, как условия, потому что взяты ровно теми, их отдаёт `/api/stats` и принимает `/api/param`: вторая таблица соответствия под два коротких имени стоила бы дороже, чем длиннее адрес. Значение в метрах, как у API, хотя на экране подписано в миллиметрах. Пишется в URL **подтверждённое** сервером значение, а не то, что человек набрал: ядро вправе не принять число вне диапазона ползунка, и тогда ссылка должна вести к настоящему дизайну, а к тому, который не применился. Второй момент: путь к файлу тоже попадает в адрес до чтения query, иначе ссылка, открытая без выбранного файла, применяла бы размеры к модели по умолчанию и молча выдавала чужие цифры. Прогон `?bodyTubeLength=0.2&finSpan=0.03&wind=8&alt=1500` даёт в `controls` «Длина корпуса (Segment 2): 200 мм» и «Размах стабилизатора (Trapezoidal Fin Set): 30 мм», а адрес сохраняет все девять параметров; апогей при этом 313,7 м вместо 225,9 м у 150/40 мм при том же ветре — то есть размеры из ссылки доходят до расчёта, а не только до ползунков.

Не проверено: настоящий палец. Правила `@media (pointer: coarse)` — цели 44 px и шрифт 16 px в полях, чтобы Safari не приближал страницу при фокусе, — в headless не применились, потому что headless сообщает указатель `fine`; на живом устройстве их ещё предстоит увидеть. И по-прежнему не перенесено из настолки: панель параметров компонента, палитра «добавить компонент», список симуляций у дизайна и правка произвольного параметра.

## 21. Панель параметров выбранного компонента

Клик по дереву подсвечивал деталь и больше ничего. Теперь под моделью появляется ряд её параметров: имя, смещение вдоль оси и масса — у всех, а дальше то, что компонент действительно хранит. У корпуса это длина и два радиуса, у обтекателя форма и радиус основания, у стабилизаторов хорды, стреловидность, размах, количество, угол наклона и толщина, у парашюта диаметр и сопротивление, у детали массы — тип и вес.

Список полей решает сервер (`ComponentPanel`), а не страница, и вот почему: только ядро знает, какие числа у компонента есть, и только оно способно сказать, что осталось после правки — значение, которое ядро не приняло, на экране должно выглядеть непринятым, а не набранным. Подписи значений в списках выбора — строки самого ядра (`Transition.Shape.toString()` даёт «Конический», «Оживальный», «Серия Хаака»), поэтому формулировки панели не могут разойтись с формулировками настолки, которую она копирует.

Числа ходят между сервером и страницей в тех единицах, что напечатаны рядом с полем — миллиметрах и градусах, — тогда как ядро хранит метры и радианы. Пересчёт живёт в одном классе и в одном направлении: это тот же ряд ошибок, что «0,15 вместо 150», и он был бы молчаливым, потому что обе величины — законные числа.

Правка доходит до ядра, и это видно по физике, а не по коду. Внутренний радиус корпуса 16,5 → 10 мм поднимает массу детали с 15,05 г до 35,34 г, а стартовую массу с 0,134135 кг до 0,154427 кг; обратное значение возвращает ровно 0,134135 кг. При 19 мм деталь весит 4,6 г — стенка в полмиллиметра. Статистику сервер считает раньше панели намеренно: строка «Масса» показывает то, что оставил последний расчёт масс, поэтому порядок вызовов в обработчике — часть точности, а не деталь стиля.

Проверяется правка через страницу, а не только запросом: щуп `web/tools/mobile-probe.mjs` научился шестому аргументу вида `Подпись поля=значение` — он даёт полю значение и посыпает его `change`, как это делает палец, а потом печатает, что осталось в полях панели. После «Внутренний радиус=19» поле показывает 19, а масса детали — 4.6 г, то есть перерисованы модель, дерево и панель, и числа в них с сервера. Выбор компонента поселился в адресной строке (`?sel=0%2F1`), поэтому ссылка возвращает не только те же размеры и условия, но и открытую панель той же детали; перезагрузка страницы после правки остаётся на ней. Замер при 430×940: `scrollWidth` равен ширине вьюпорта, строка панели за правый край не лезет, поля панели получили 16 px шрифта вместе с остальными полями под палец.

Не перенесено: мотор в дереве (он выбирается из базы тяговых кривых, и панель для него — отдельная работа), способ задавать позицию («от носа», «вдоль корпуса», «от двигателя» — смещение есть, а переключатель способа пока нет), материал, «плечо» обтекателя и свободная форма стабилизатора. И правки панели пока не едут в адресную строку: в URL есть только выбранный компонент, сами значения живут в сессии сервера.

## 22. Палитра «добавить компонент»

Панель одного компонента уперлась в потолок: дизайны можно править, но нельзя собрать. В неё встали две кнопки — «Добавить» с выбором детали и «Удалить», — и обе работают так же, как кнопки настолки: деталь появляется последним ребёнком выбранного компонента, а удаление снимает её вместе со всем поддеревом.

Ни список деталей, ни их группы, ни слова на кнопках не выдуманы на странице. Группы и порядок взяты из `ComponentAddButtons` — это четыре ряда настолки: сборка (осевая ступень, боковый блок, подвесы), корпусы и стабилизаторы, внутренние детали, массы и спасатели. Подписи приходят из тех же ключей `compaddbuttons.*`, что и кнопки настолки, через `Application.getTranslator()`, поэтому на русском «Разгонные блоки», «Центрирующее кольцо» и «Внутренняя труба» — те же строки, что в программе; в кнопках настолки они перенесены по `\n`, на странице перенос становится пробелом.

Что из этого списка предлагается, решает не страница и не сервер, а ядро: `RocketComponent.isCompatible(Class)` — ровно тот же метод, который зажигает и гасит кнопки настолки. Он абстрактный в `RocketComponent`, так что правило принадлежит каждому компоненту, и потому ответы разные: ступень готова принять почти всё, парашют не принимает ничего, и его панель приходит с `addable: []` — выбора на экране просто нет. Список можно было бы показывать целиком и отказывать после клика, но `parent.addChild()` бросает `IllegalStateException` на незаконной комбинации, а «кликнул и получил отказ» хуже, чем «не увидел лишнего», — поэтому список фильтруется до отправки.

Добавление и удаление — отдельные контексты `/api/add` и `/api/remove`, и оба отдают тело того же отчёта, что и `/api/component`: новая деталь сразу получает свою панель, а удаление возвращает панель родителя, у которого могли измениться размеры. Удалить саму ракету нельзя — ответ 404, а не испорченный дизайн.

Проверено числами в обе стороны. Добавление бокового блока к ступени даёт строку `0/1/3` и 16 строк дерева вместо 15, добавление центрирующего кольца — `0/1/4`; удаление возвращает выделение на родителя `0/1` и снова 15 строк. Отказ тоже проверен: корпус внутрь парашюта — `IllegalStateException`, несуществующий ключ типа — `IllegalArgumentException`. Через страницу, щупом: на `?sel=0%2F1` панель показывает «Добавить=ParallelStage», «нажать Добавить» превращает её в панель «Разгонные блоки» со своим выбором дальнейших деталей за 18 мс, а «Удалить» на внутренней трубе «Segement 1» снимает её вместе с её ребёнком — 15 строк дерева становятся 13, — оставляет массу ступени 11,8 г и сетку в 12432 вершины. Тест `paletteAddsAndRemovesOnePart` держит оба пути и оба отказа, всего 15 тестов зелёные.

Попутно выяснилось поведение, которое стоит знать любой правке сессии: загрузка страницы с `?file=` в адресе открывает файл с диска заново, то есть сбрасывает сессию сервера. Размеры возвращаются из адресной строки, выбор компонента — тоже, а вот добавленные и удалённые детали — нет, и `?sel=` при исчезнувшем id тихо падает на саму ракету. Отсюда и незакрытая часть работы: палитра и панель правят дизайн в памяти сервера, а адресной строки для состава дизайна ещё нет.

Не перенесено: копирование и вставка, перенос детали между узлами (порядок детей пока только «в конец»), дублирование стабилизатора и мотора, импорт детали из файла и все диалоги, где настолка спрашивает базу (материал, тяговая кривая, тип спасателя).

## 23. Список симуляций у дизайна

У дизайна их несколько — в этом смысл списка. Настолка показывает их таблицей внизу (`SimulationPanel.SimulationTableModel`: строка = симуляция, столбцы = её полётные числа), и веб-адаптер повторяет ровно её: `simpanel.col.*` дают подписи («Название», «Состояние», «Предупреждения», «Конфигурация», «Метод шага», «Скорость схода с направляющей», «Апогей», «Скорость раскрытия», «Оптимальная задержка», «Макс. скорость», «Макс. ускорение», «Время до апогея», «Время полёта», «Скорость приземления»), `Simulation.getStatus()` — состояние теми же словами («Актуален», «Загружен из файла», «Устарел», «Ещё не рассчитан»), а число обязано принадлежать строке, а не последнему запросу страницы.

Последнее — не слова, а причина, по которой условия переехали с сессии на симуляцию. Раньше сервер держал один набор условий на все пролёты и летел каждый раз новый, выбрасываемый `Simulation`; теперь у каждой строки свои `SimulationOptions`, как в настолке, и `SimulationReport.of(simulation)` летит выбранную. Список без этого был бы декорацией: правка «ветер 12» меняла бы обе строки сразу, сравнивать было бы нечего.

Числа в таблице обязаны своим строкам, и файл это показывает: `Simulation 1` в `TwoStageBasicImproved_EngineHolder.ork` приходит со статусом «Загружен из файла» и апогеем 314,924 м — это память той машины, которая файл сохранила. Прогнанный здесь тем же ядром, тот же пролёт даёт 305,033 м, и строка становится «Актуален». Разница в 9,8 м — не ошибка адаптера, а ровно то, зачем строка хранит своё: до пересчёта человек видит чужое число и видит, что оно из файла.

Дублирование — `POST /api/simulations`, копия выбранной строки с её условиями, именем из `OpenRocketDocument.getNextSimulationName()` и без данных; летит сразу, чтобы новая строка не была рядом пустых прочерков. Стоимость прогона прогретым сервером 172–176 мс (первый запрос после старта 407–412 мс), сам список стоит только чтение полей. Дизайну, который пришёл без единой симуляции, сессия даёт первую при открытии — пустой список лететь нечем.

Проверено на странице, не только запросом, и проверено сравнением: «Ещё одна симуляция» даёт вторую строку, ветер 12 м/с на выбранной строке превращает её апогей из 305,0 м в 252,1 м, время полёта из 65,88 с в 55,52 с, скорость у земли из 5,8 в 12,4 м/с, скорость раскрытия в 12,9 м/с, оптимум задержки в 4,10 с и добавляет предупреждение «Раскрытие устройства спасения на высокой скорости (30,1 m/s)», — при этом первая строка остаётся 305,0 м. Клик по строке перечитывает именно её (182 мс) и пишет `?sim=N` в адрес, так что ссылка возвращает тот же пролёт, а не первый попавшийся. Замер при 430×940: `#sims` равен ширине вьюпорта, `scrollWidth` страницы тоже 430 — девять числовых столбцов скручиваются внутри таблицы, а не растягивают страницу; под палец строки таблицы получили отступы 8 px.

Попутно выяснилась судьба ссылки на потерянную строку: адрес с `?sim=1` перечитывает файл заново, а в файле одна симуляция, так что номер обязан быть желанием, а не фактом. Такой номер зажимается к последней строке (400 на него больше не роняет строку статуса), а ответ называет строку настоящую — страница возвращает её в адрес. `selectSimulation` остаётся строгим: вне списка — отказ, не число — `IllegalArgumentException`.

Не перенесено: удалить симуляцию, импорт полёта из CSV (статус `EXTERNAL`, который ядро лететь отказывается), редактор условий конкретной симуляции — направление ветра, широта с долготой, шаг интегрирования, — «выполнить расчёты» сразу для всех строк, Монте-Карло и рассеивание приземления, выбор метода интегрирования из колонки «Метод шага» и раскрытие предупреждений строки по нажатию.

## 24. Палец в 3D-виде: почему мышь была плавнее

Пользователь проверил вращение модели в эмуляции планшета и описал ровно то, что предсказывает код: двигается, но «как будто прилипает к экрану», отклик на каждое движение небольшой, указателем мыши — заметно плавнее. Причины две, и обе видны только на настоящем тач-жесте.

Первая — `touch-action` у канваса стоял по умолчанию. Браузер при этом не отдаёт движение сразу, а сперва ждёт, не прокрутка ли это страницы (отсюда «прилипание» в начале жеста), а решив, что прокрутка, — прокручивает: страница у нас выше вьюпорта, так что палец вращал модель и одновременно катил страницу, канвас уезжал из-под пальца, и `clientY` следующих точек считался уже от другого места. Теперь `#scene canvas { touch-action: none; }` — жест принадлежит модели, а страница остаётся
прокрутимой по дереву, панели, таблице и условиям. Правило именно для сцены: график под моделью —
тоже `canvas`, и у него пальцем как раз листают страницу.

Вторая — обработчик `pointermove` брал только `event.clientX/clientY`, то есть последнюю точку пакета. Касание прилетает пачками между кадрами, и промежуточные точки лежат в `getCoalescedEvents()`; без них теряется путь жеста, и вращение идёт ступенями. Мышь так не работает — она отдаёт по одному событию на кадр, поэтому ею всё выглядит плавно: дело было не в чувствительности (`0.01` рад на пиксель, то есть около 0,57° на пиксель), а в том, сколько пути страница вообще видела.

Третья мелочь: жест снимался без `pointercancel`, поэтому `dragging` оставался истинным со старыми координатами, и следующий тащился рывком; второй палец теперь не перехватывает вращение (`isPrimary`).

Проверялось живым пальцем в эмуляции планшета: `web/tools/pointer-probe.mjs` (CDP `Input.dispatchTouchEvent`,
счётчик событий указателя и сожжённых точек, поза модели в `document.documentElement.dataset.pose`) был
написан, но headless Chrome в нём порт не поднимал, и замер отложился. Оказалось — щуп и не запускался: он
читал `/json/list` как объект, а не как JSON (у `Response` нет метода `find`, а ошибка молча глоталась
ретраями) и звал несуществующий метод `Input.enable`. Починенный, он прогоняет жест сам, и вот числа на
430×940 с двухступенчатым дизайном: `touch-action=none`, за 200 px пути до страницы дошло 20 событий
указателя, поворот **114,6°** — ровно те 0,573°/px, что дают `0.01` рад на пиксель; мышь тем же путём даёт
**114,6°**, расхождение **0,0°**; страница под пальцем не сдвинулась ни на пиксель; второй палец, положенный
в середине жеста, даёт 57,3° на 100 px — тот же темп, значит своего вращения он не приносит и модель не
утащил. Чего этот замер не показывает: сожжённых точек между кадрами он насчитал столько же, сколько
событий, потому что CDP доставляет их по одному, — пачку касаний headless не имитирует, и плавно ли жест
выглядит на живом телефоне по-прежнему решает глаз, а не щуп.

## 25. Мотор из базы тяговых кривых в панели

Симуляция на предзаданном моторе — игрушка: на единственный вопрос, который задают ракету, а именно «что
будет, если поставить другой двигатель», человек ответить не может. Поэтому у узла «двигатель» в дереве
появился ряд мотора: что стоит сейчас, что влезает и поиск по базе. Отвечает за это `MotorPanel` и эндпоинт
`/api/motor` (`GET` — список для поиска, `POST` — поставить), а блок мотора едет и в отчёте о компоненте,
но там он без списка: список нужен одному ряду панели, а не каждому изменению в любом поле.

База читается та же, что у настолки — `Application.getThrustCurveMotorSetDatabase()`, а не копия, — чтобы
список отвечал ровно теми моторами, которые увидят числа файла. Строка списка — это мотор **с задержкой**:
в базе «Estes C6» лежит несколькими вариантами, различающимися только задержкой, и по одному обозначению они
неразличимы (поиск слова `C6` в монт ⌀18 мм даёт 32 строки: `C6-4`, `C6-7`, `C6-10`, `C6-0`, `C6-3`, `C6-5`,
`C6-P`…). Поэтому назначение называет мотор его `digest'ом`, а задержка идёт отдельным параметром;
обозначение с производителем остались запасным путём для запроса, набранного руками.

Мотор читается и пишется **для лётной конфигурации**, под которой летит выбранная симуляция. Это не лишняя
точность: `getDefaultMotorConfig()` у файла возвращал пустой монт, потому что ядро хранит моторы файла
отдельными конфигурационными записями (`FlightConfigurableParameterSet`), и до этой правки панель утверждала,
что монт пуст, хотя дизайн на этом монтe и летел. Править же конфигурацию по умолчанию на месте было нельзя:
без своей записи монт отдаёт именно её, и одна правка сдвинула бы все конфигурации сразу.

Отдельная ловушка, найденная проверкой числами: `setMotorConfig` в ядре ничего не рассылает — запись
обновляется молча, и событие `MOTOR_CHANGE` по ракете досылает сама панель настолки
(`FlightConfigurablePanel.fireTableDataChanged`). Без него первая же проверка дала расхождение: полёт
пересчитался на новый мотор, а отчёт о полёте назвал прежний C6. Числа проверки — бустер с C6 на
Ellis Mountain E12: масса 0,134135 → 0,164235 кг, центровка 188,8 → 204,2 мм, апогей 305,033 → 718,442 м,
максимальная скорость 77,3013 → 145,883 м/с, время 65,879 → 143,222 с. После правки отчёт назвал E12.

Диаметр монтa — не предел: ядро позволяет мотору быть шире (переходник, направляющая), и настолка показывает
это предупреждением, а не отказом. Поэтому без поиска список режется диаметром монтa (для 18 мм — 227 строк,
для 36 мм — 2048), а по слову не режется ничто, и каждая строка несёт `fits`, а сколько влезает — говорит
`fitting`. Отказ по диаметру, который был в первой версии, пришлось убрать: он отказывал в том, что дизайн
считает обычным делом.

Страница проверена CDP-щупом на вьюпорте 430×940: `?sel=0/2/1/motor` даёт ряд «Сейчас=C6-5 Estes ⌀18 мм
9 Н·с», нажатие «Поставить» — «Сейчас=Dart-0 NoThrust ⌀1 мм 0 Н·с», а строка списка симуляций после этого
`[Dart-0; C6-0]`, апогей 56,1 м, время 13,58 с. Ничего не вылезло за край: `scrollWidth` страницы остался 430.
Тест `motorListAndAssignmentFollowTheMount` проверяет главное — что полёт летит на поставленном моторе, а не
на том, что был в файле; всего `:web-api:test` — 17 тестов (2 + 14 + 1), 0 падений, 0 пропущено.

Не перенесено: событие и задержка зажигания, выходной диаметр сопла, количество моторов в пакете монтa и
предупреждение дизайна о моторе, который шире монтa. Задержка ставится только та, что стоит в выбранной
строке списка; своего поля для неё ряд пока не имеет.

## 26. Отмена возврата: ядро умело, не хватало выхода наружу

История в ядре была готова — `OpenRocketDocument.addUndoPosition(description)` снимает состояние в момент
вызова, `undo()` и `redo()` восстанавливают и дерево компонентов, и симуляции, а повторные вызовы без
изменений схлопываются. Не хватало двух сторон: сервер должен ставить позицию **до** правки (иначе отменять
будет нечего) и отвечать после шага тем же отчётом, что и после правки, а страница — показывать, куда шагать
можно. Кнопки «Отменить» и «Вернуть» встали в шапку, эндпоинты `/api/undo` и `/api/redo` отвечают `409`,
когда шагать некуда, и это на странице не ошибка, а просто состояние.

Позиция ставится перед каждым изменением: полем панели, размером, мотором, добавлением и удалением детали,
условием симуляции, её дублированием. Подпись позиции человек видит в подсказке кнопки, поэтому она называет
дело, а не тип события: «размер «Длина корпуса»», «мотор «Dart» в «Inner Tube»».

Два места оказались неочевидными. Первое — id виртуального узла «двигатель» (`0/2/1/motor`) не является
компонентом, и первый же страничный щуп показал дефект: после отмены панель прыгала на ракету, потому что
выбранный id не нашёлся. Теперь перед отчётом суффикс снимается (`reportOfTouched`), и панель остаётся на
монтe. Второе — ядро после `undo()` считает документ «грязным» (`loadFrom` поднимает новый `modID`), поэтому
`isUndoAvailable()` остаётся истинным при `undoPosition = 0`, а `getUndoDescription()` в этом состоянии
возвращает `null`: второй клик ничего не меняет, а подсказка была пустой. На странице пустая подпись теперь
читается как «прежнее состояние», а не как сломанная кнопка; само поведение ядра не менялось.

Проверено числами, а не только «нажатие прошло успешно»: база — масса 0,134135 кг, апогей 305,033 м, время
65,8794 с; ползунок длины корпуса сдвигает их до 0,127111 кг, 324,134 м, 71,7258 с; **отмена возвращает ровно
базу** (разница 0,000 по всем трём числам), **возврат — ровно изменение** (снова 0,000). На странице щуп
(`?sel=0/1`, правка «Длина=100») показал то же самое со стороны DOM: масса 15,1 → 10,0 г и апогей 305,0 →
318,5 м, после клика «Отменить» панель осталась на «Segment 2» с `Длина=150`, апогей снова 305,0 м, а
`scrollWidth` страницы — 430, то есть шапка с двумя новыми кнопками ничего не вытолкнула за край вьюпорта.
Через узел «двигатель» цикл тоже замкнулся: C6-5 → Dart → отмена → C6-5 → вернуть → Dart.

Тест `undoReturnsTheNumbersAndRedoTakesThemAgain()` держит главное — что отмена возвращает прежние числа, а
возврат прежние изменённые, и что на свежем документе отменять нечего. Всего `:web-api:test` — 18 тестов
(2 + 15 + 1), 0 падений, 0 пропущено.

Оставалось: клавиатурные `Ctrl+Z`/`Ctrl+Y` и список шагов истории с выбором, куда шагнуть, — оба сделаны
позже, и переход по списку стоит один запрос (§35). История при этом живёт в сессии сервера, поэтому
изоляция сессий (§27) распространяется и на неё.

## 27. Окно браузера получает свой дизайн

До этого шага сервер держал **один** открытый документ на процесс: `DesignSession` была полем `MeshServer`, и
второе окно браузера — как и второй щуп в это же время — работало с числами первого. План требует обратного
(«нельзя допустить, чтобы изменения одного пользователя влияли на состояние другого»), а ядро этот выбор
 диктует само: компоненты не потокобезопасны, поэтому второму клиенту дешевле дать своё дерево, чем
мириться с чужим.

Идентификатор окна лежит в `sessionStorage`: он переживает перезагрузку страницы и не перетекает в другую
вкладку, а на сервере по нему заведён реестр `Sessions` с вытеснением по числу (не больше восьми, вытесняется
та, что молчала дольше всех; следующий запрос такого окна открывает файл заново, как если бы человек открыл
его второй раз). Id приписывается к каждому запросу одной обёрткой над `fetch` — мест вызова семнадцать, и
следующий не должен оказаться тем, который про сессию забыли.

Замок договорились не блокирующий: запись побеждает последней, а человек видит, что он не один. При
сохранении сервер отвечает заголовком `X-Ork-Viewers`, и страница дописывает в статус «файл открыт ещё в
N окнах».

Проверка числами, два id на одном файле: окно A правит длину корпуса и получает массу 0,134135 → 0,129118 кг;
окно B после этой правки читает свои 0,134135 кг, разница с его базой 0,000000 — чужая правка до него не
дошла, и свои числа A держит. Сохранение из A отвечает `X-Ork-Viewers: 1` (второе окно), а `/api/health`
показывает `sessions=2 [B, A]` — ровно столько окон, сколько их было.

Ошибка, которую принёс пользователь с другой моделью ракеты: `no condition named: session` и три `400` в
консоли. Причина — моя же правка: `/api/simulate` читает **каждый** параметр запроса как условие пролёта, и
идентификатор окна попал в этот список. Лечится пропуском `session` в цикле условий; после правки
`/api/simulate?windAverageMs=5&session=A` летает (апогей 260,691 м при ветре 5 м/с), а страница грузится без
ошибок и без горизонтального скролла на вьюпорте 430×940.

Что осталось незакрытым честно: восемь сессий — число на глаз, таймера простоя нет (решение было «вытеснять
по числу», а не по времени); дизайн, загруженный из файла браузером, открывается во временном файле, у
каждой загрузки он свой, поэтому «ещё N окон» для такого дизайна не считает; замок не запрещает второму окну
перезаписать первого — узнать об этом можно при сохранении; и история отмены теперь живёт в своём окне, что и
требовалось, но перенести её между окнами нельзя. И вытеснение тихое не только на слово: окно, у которого
выбрали сессию, теряет **несохранённые** правки — следующий запрос снова читает файл с диска.

Round-trip сохранения после правки мотора проверен отдельно, потому что мотор — единственная правка, которая
меняет всё дерево чисел: поставленный E12-0 сохранён в `.ork`, байты загружены в чистое окно, и там тот же
мотор, та же масса 0,164235 кг и тот же апогей 418,945 м (разница 0,000000 кг и 0,000 м). Первая же попытка
показала не дефект, а ловушку щупа: запрос правки был послан без `session=`, поэтому запись уходила в анонимное
окно, а чтение — из своего, и сервер честно отвечал «там прежний мотор». Два теста
(`assignedMotorIsStillThereWhenReadAgain`, `…OnTheTwoStageDesign`) держат теперь и это: присвоенный мотор
обязан читаться из того же окна после отчёта о компоненте, на одноступенчатом и двухступенчатом дизайне.

## 28. 2D-схема: боковой вид из той же сетки, что и 3D-вид

Настолка рисует схему на Java2D (`RocketFigure` в `RocketPanel`), по своему посетителю фигур на компонент.
Веб-страница делает иначе: отдельной модели у схемы нет, она проецирует **те же треугольники**, что уже
приехали на 3D-вид, поэтому разойтись с моделью по габаритам схема не может по построению — и ровно это
проверяется числами, а не «на глаз по картинке».

Ось схемы берётся по самому длинному габариту, вертикаль — по следующему: ракета — стержень, и при таком
выборе стабилизаторы попадают на вид целиком. В ответе `/api/mesh` продольная ось оказалась первой координатой
(нос на 0, хвост на 6,7036 сценарных единицы), а не второй, как утверждает комментарий в
`RocketMeshBuilder.java:445-446`; проверено по `X-Mesh-Bounds`, а не по комментарию. Чтобы поставить на схему
CG и CP — они приходят из статистики в метрах от носа, — нужен масштаб: сервер отдаёт его заголовком
`X-Mesh-Scale`, значение берётся из `RenderingConstants.WORLD_SCALE`, и ради этого в `module-info.java` модуля
swing добавлена одна строка `exports` (пакет `figure3d.constants` не был виден наружу).

Рисуются: силуэт, ось штрихом (она база для меток, а не украшение), метки CG и CP, размерная линия общей
длины, поперечник у левого края и размеры выбранной детали — последняя подсвечивается янтарём поверх силуэта,
как она подсвечена в 3D-виде и в дереве.

Два дефекта нашлись именно сверкой, а не взглядом. Первый: вертикальное центрирование считало половину размаха
вместо середины габаритного бокса, и нижняя половина корпуса уезжала за нижний край canvas (числа при этом
оставались правильными — картинка врала молча). Второй: заливать спроецированные треугольники было нельзя —
замкнутая поверхность проецируется обеими своими сторонами, передняя и задняя половины дают противоположную
обводку, и по правилу nonzero они гасят друг друга, поэтому внутри силуэта оставалась дыра. Заливается контур
по крайним колонкам, а не сетка.

Проверка числами, `TwoStageBasicImproved_EngineHolder.ork`, вьюпорт 1280×900 и 430×940. База: подпись схемы —
«длина 335.2 мм · поперечник 105.4 мм · CG 189 мм · CP 225 мм · Segment 2: 150.0 × 40.0 мм». Длина совпала с
габаритом сетки (6,7036 / 20 · 1000 = 335,18 мм), поперечник — с его третьей координатой (2,1084 → 105,42 мм),
CG и CP — с числами строки статистики, а 150 × 40 мм — с полями панели выбранной детали (Длина=150, внешний
радиус=20). Правка `?bodyTubeLength=0.1&finSpan=0.02`: длина 285,2 мм (ровно −50,0), поперечник 70,8 мм
(−34,6 = 2 · 20 · sin 120° — стабилизаторов три, и в выбранном направлении на вид попадает проекция конца,
а не диаметр от конца до конца), CG 159 / CP 149 мм — запас стал отрицательным, что видно и по меткам, и по числу.
Горизонтального скролла нет ни на 1280, ни на 430 (`scrollWidth` равен вьюпорту), canvas 2058×400 пикселей
при 1029×200 CSS на DPR 2. Набор `:web-api:test` — 21 тест, 0 падений.

Что осталось незакрытым честно: по схеме нельзя кликнуть и выбрать деталь (выбор только из дерева); силуэт
скрывает внутренности, янтарём показывается одна выбранная деталь, а не все; поперечник многоплощадочного
стабилизатора — проекция, а не настоящей диаметр, и подпись это говорит как «поперечник», не как «калибр»;
время перерисовки схемы не измерялось — она идёт полным проходом по сетке на каждую правку, и если это
начнёт тормозить на большой модели, мерить придётся здесь, а не в 3D-виде.

## 29. Версия `.ork`: её считает не содержание, и это не ломает совместимость

Вопрос был «1.11 против релизного 1.10»: веб-редактор пишет файл из рабочего дерева, а настолка, которую
установил человек, релизная, старше. Оказалось, что угроза меньше, чем выглядела, и меньше в одном месте, чем
казалось:

Версию выбирает **ядро**, и не по содержанию. `OpenRocketSaver.calculateNecessaryFileVersion`
(`core/.../file/openrocket/OpenRocketSaver.java:235-241`) возвращает `FILE_VERSION_DIVISOR + 11` — константу,
хотя имя обещает подсчёт. То есть «минимально достаточная версия» в ядре сейчас и нет: любой файл, сохранённый
этим деревом, помечается `1.11`, хоть в нём одна трубка. Проверено на настоящем ответе сервера: архив из
`/api/save` содержит `rocket.ork` с заголовком `<openrocket version="1.11" creator="OpenRocket
26.11-SNAPSHOT-2de5e8d24">`.

Читатель незнакомую версию **не отвергает**: `OpenRocketHandler.java:64-80` ищет строку версии в списке
`DocumentConfig.SUPPORTED_VERSIONS`, а не найдя — добавляет предупреждение «Unsupported document version 1.11
(written using 'OpenRocket …'), attempting to read file anyway» и читает дальше. Значит релизная настолка 1.10
файл откроет, только предупредит.

И содержимое нашего файла версии 1.11 не требует: единственный содержательный порог, который ядро проверяет при
чтении, — `MOTOR_DIGEST_VERSION = 104` (`MotorHandler.java:27`), то есть цифры мотора читаются с 1.04, а
остальное, что мы пишем, старше и 1.10.

Решение принято во вторую из двух обсуждавшихся сторон: ядро не трогаем (его версия движется вместе с релизами,
и подменять её в веб-адаптере означало бы через полгода врать уже в другую сторону), а **показываем человеку, в
каком формате получился файл**. Сервер достаёт версию из самих байтов, которые отдаёт (`DesignSession.save()` →
`formatVersion`), и отвечает ей в заголовке `X-Ork-Version`; страница дописывает это в статус: «сохранено
… · формат 1.11». Тест `savedFileSaysWhichFormatItWasWrittenIn` привязан к строке `1.11` и упадёт в тот день,
когда ядро перейдёт на новую версию, — тогда предупреждение в браузере надо пересмотреть.

Что осталось незакрытым честно: проверка сделана чтущим кодом этого же дерева, а не настоящим релизным
приложением 1.10 — его на этой машине нет, и «откроет с предупреждением» опирается на код читателя, а не на
запуск; архив несёт ещё и встроенную тяговую кривую (`thrustcurves/<digest>.rse`), и как именно поведёт себя
с ней 1.10, если она её не понимает, не проверялось; предупреждение ядра при чтении незнакомой версии на
странице пока не показано — оно есть в предупреждениях загрузки, но в статус сохранения не выведено.

## 30. CI: зелёный прогон врал, что тесты есть

`:web-api` попал в CI бесплатно и сразу: `settings.gradle:10` подключает модуль, корневой `test` его
запускает, а `build.gradle:237` тянет корневой `check` через `dependsOn(subprojects …)`, то есть и
`jacocoTestCoverageVerification`, и `spotbugsMain` этого модуля. Матрица `.github/workflows/build.yml`
платформенная — Linux считает `check build dist`, Windows и macOS считают `test -x jacocoTestReport`, — и
ни одного шага специально для веб-модуля добавлять не пришлось.

Врал не workflow, а предположение в тестах. Все тесты `:web-api` открывали три дизайна по системным
свойствам и гейбились `Assumptions.assumeTrue(… Files.isReadable …)`, а файлы лежали в **корне репозитория
неотслеживаемыми** — на чистом раннере GitHub их бы не было. Значит прогон на CI не упал бы, а **Skipнул все
22 теста и показал бы зелёный**: ровно та ложь, из-за которой цифра «тесты есть» зависела от конкретной машины.

Лечится не шагом в workflow, а местом хранения: фикстуры переехали в `web/api/src/test/resources/` — так же,
как в этом же репозитории лежит `swing/src/test/resources/simplerocket.ork`. Свойства в
`web/api/build.gradle` теперь указывают туда же, и за ними переехали дефолты отладочного сервера и отчёта
(`MeshServer.DEFAULT_INPUT`, `MeshReport.DEFAULT_INPUT` = `src/test/resources/lvl 2 rocket design.ork`;
рабочий каталог `JavaExec` — каталог модуля). В корне остались только чужие для тестов файлы
(`ArtDecoRocketV1.ork`, `SBR Fusion.ork`, `Propainfully Unstable.ork`).

Пропуск сам по себе коварен: он не отличим от успеха. Поэтому у `Test`-задачи появился `doFirst`
(`web/api/build.gradle:41-46`), который падает, если фикстуры нет, — `Missing :web-api test fixtures in …:
lvl 2 rocket design.ork`. Проверено снятием одного файла: `> Task :web-api:test FAILED` с именем файла; без
стража тот же прогон остался бы зелёным.

Числа контрольного прогона. `:core:test` целиком — **1772 теста, 0 падений**, `BUILD SUCCESSFUL` за 7м48с
(задача тестов 6м29с), Java 17, тесты, требующие живого OpenGL, на этой машине считаются: их тег исключается
только на оконных раннерах GitHub (`build.gradle` блок `excludeLiveOpenGlTests`). `:web-api:check` — **22
теста, 0 пропущено, 0 падений** за 36 с, вместе с `jacocoTestCoverageVerification` и `spotbugsMain`.

Отдельно стоило проверить обратную зависимость — не «файлов нет», а «файлы с моей машины»: тесты считают
полёт с мотором AeroTech L400W, и он мог бы браться из скачанной на этой машине базы. Не берётся: генерируемого
`thrustcurves.db` здесь нет ни в `core/src/main/resources`, ни в `build/resources/main`, а мотор находится из
отслеживаемого git'ом `core/src/main/resources/datafiles/thrustcurves/initial_motors.db` (2 535 424 байта).
Раннер увидит те же моторы.

Что осталось незакрытым честно: сам GitHub Actions не наблюдался — вывод построен на тексте workflow и локальном
прогоне, пуша не было; `jacocoTestCoverageVerification` в корневом скрипте не задаёт ни одного правила
покрытости, так что «проверка покрытостью» зелёная всегда и падать на просевшем покрытии не будет; на Windows и
macOS веб-модуль проверяется только `test` (без `jacocoTestReport`), то есть страж фикстур там работает, а
статический анализ — только на Linux.

## 31. Пролёт: линейка времени, трёхмерный просмотр и выгрузка чисел

График пролёта был мёртвой картинкой: он показывал весь полёт целиком, но не давал посмотреть, что
происходило в конкретный момент. Теперь под графиком линейка времени — ползунок, которым можно вести
по пролёту, кнопка прокрутки и ускорение 1×/5×/20×. Все три зрителя — янтарная метка на графике,
строка чисел под ней и трёхмерная сцена — читают одно и то же число секунд, поэтому разойтись между
собой не могут. На `TwoStageBasicImproved_EngineHolder.ork` линейка доезжает до 65,8794 с, что
совпадает с длительностью полёта в таблице симуляций (65,88 с), а апогей — 305,0 м.

Числа для просмотра берутся из того же ряда, что рисует график, и в нём прибавилась четвёртая
координата — снос по горизонтали (`TYPE_POSITION_X`); без неё траектория в трёхмерном просмотре
ложится в одну вертикальную прямую. Ряд отдаётся сервером в `curveJson`, и пролёт в браузере — это
ровно те же отсчёты, что посчитало ядро, а не догадка страницы.

Высота в трёхмерном просмотре сжата до восьми длин ракеты: при настоящем масштабе модель к апогею
сжалась бы примерно в один пиксель, и смотреть было бы не на что. Снос и земля остаются в одном
метрическом масштабе с высотой, поэтому наклон пути честный: под куполом линейка показывает наклон
−158,5°, то есть ракета летит носом вниз, а не «почти вертикально», как было бы при неправильном
знаке. Сама модель приближена втрое, и оба упрощения подписаны прямо под графиком, чтобы человек не
принял сжатие за форму полёта. Камера при этом стоит в 73 единицах от сцены, весь пролёт в неё
вписан (58 единиц), плотность пересчёта — 0,190 единицы на метр.

Метки центра тяжести и центра давления теперь видны на самой модели, а не только в числах:
`CG 189 мм · CP 225 мм` — запас устойчивости 36 мм, и его можно увидеть, не открывая панель. Пролёт
выгружается CSV-файлом: 180 строк, 5756 байт, разделитель точка с запятой и запятая в десятичных
дробях, чтобы файл открывался в русской локали Excel без танцев.

Список симуляций стал таблицей с выделенной строкой: клик по строке переключает пролёт, «Ещё одна
симуляция» дублирует выбранную, а «Убрать симуляцию» удаляет её через `DELETE /api/simulations` —
то же тело ответа, что и после расчёта, поэтому таблица, график и адрес обновляются из одного
ответа. Удаление последней симуляции не оставляет страницу пустой: вместо этого создаётся новая с
именем по шаблону ядра, так же как при открытии дизайна. Правка проверялась так: одна строка →
дублирование → две строки → удаление → снова одна строка с апогеем 305,0 м.

Сохранение пишет обратно в исходный файл, если страница открыла его с диска сервера, и отвечает
именем файла в заголовке `X-Ork-Written`; загруженный браузером файл по-прежнему уходит в выгрузку,
потому что сервер его пути не знает.

Отдельно прогнали все 19 дизайнов, которые видит сервер (три из корня репозитория и шестнадцать
примеров): каждый открылся, сетка построилась, расчёт сошёлся. Разброс показателен — от 12,5 тыс.
вершин у «A simple model rocket» до 89,6 тыс. у «SBR Fusion», от 29,8 м апогея у
«Pods--airframes and winglets» до 2409 м у «Simulation extensions». Ни одной ошибки на этом прогоне
не было, то есть новые пути кода не сломали ни один из штатных примеров.

## 32. Куда смотрит нос, и что с этим делать в пролёте

Пролёт в 3D строился так, как удобно было писать: «ось ракеты» и «верх пролёта» считались одним и тем
же направлением. Сомнение возникло из-за отделившейся ступени — она уезжала не назад, а вперёд, — и
проверять пришлось числом, а не картинкой. Щуп `web/tools/axis-probe.mjs` читает двоичный ответ
`/api/mesh` и считает среднюю координату по оси для каждой детали: носовой обтекатель — 1.0, труба
второй секции — 5.5, труба бустера — 6.0 при границах оси 0…6.7. То есть нос лежит у нулевой границы,
а хвост — у максимальной, и направление «вверх» для земли, рельса и пути есть **минус** ось. До правки
ракета летела хвостом вперёд, и сделать вывод из одного только скриншота было нельзя: модель в кадре
занимает несколько десятков пикселей.

Число ступеней теперь приходит с сервера. `DesignSession.treeJson()` ставит каждой строке дерева номер
ступеньки верхнего уровня — по порядку в дереве, где держатель идёт первым и получает 1, а отцепляемые
ступени 2, 3 и дальше. На «Three stage low power rocket» это ровно `1 / 2 / 3` и проверено по
`/api/tree`. Номер сопоставляется с событиями разделения того же расчёта: ступень с номером N отстаёт с
момента N-го события `STAGE_SEPARATION`. Отставание ограничено восьмой частью кадра: за двадцать секунд
корпус отстаёт на сотни метров и улетел бы за край, где его не видно, поэтому в строке состояния
пишется и то, и другое — «отстала на 38 м (7.3 ед кадра) с 1.9 с».

Купол парашюта в сетке нет: до раскрытия это не геометрия, а событие. Поэтому в пролёте над носом
появляется конус поперечником в полтора поперечника ракеты, раскрываться он начинает с секунды события
`RECOVERY_DEVICE_DEPLOYMENT` — на `TwoStageBasicImproved_EngineHolder` с 8,7 с, на «Parallel booster
staging» с 13,5 с. И купол,
и отставание ступени — показатель по секундам расчёта, и подпись под графиком говорит об этом прямым
текстом, а не молча рисует красивость.

Ограничение честно показанное: параллельная ступень сидит внутри другой, и номер у неё совпадает с
номером хозяйки, поэтому на «Parallel booster staging» разделение есть, а какая именно часть отцепилась
из дерева не видно. Строка состояния так и пишет — «разделение было, а какая ступень — из дерева не
видно» — вместо оптимистичного «разделений ждём», которое врал бы.

Жалобы ядра на прочитанный файл до этого до страницы не доходили: у настолки для них отдельное окно, а
веб-модуль их просто терял. Теперь `open()` сохраняет набор предупреждений загрузчика, `report()`
отдаёт их полем `warnings`, а страница ставит их в строку статики «при открытии». Проверено на
файле, записанном более свежей настолкой: `web/api/src/test/resources/future-version.ork` с
`version="99.99"` даёт «Unsupported document version 99.99 … attempting to read file anyway» — и это же
читается на странице. Остальные 19 дизайнов открываются с пустым списком, так что полосу «при открытии»
человек видит только когда на неё есть причина. Тест `loadComplaintsAreKeptForThePage` держит обе
половины: чистый дизайн — пустой массив, будущая версия — текст.

Мобильная раскладка после всего этого проверена заново на 430 px: ни одна строка не вылезает за правый
край (у всех строк `over` = 0, ширина прокрутки страницы 430), новые элементы пролёта в строке
состояния щупом читаются.

Там же обнаружилось другое: за день под моделью накопились панель, линейка пролёта, подпись, таблица
симуляций и условия, и на окне высотой 1000 px самой 3D-сцене оставалось 134 px — модель в такую
полоску влезает с трудом. У `#main` появилась нижняя граница высоты `max(200px, 45vh)`, а 2D-схема на невысоком
окне (`max-height: 1100px`) уступает полсотни пикселей модели. После правки щуп измеряет сцену в 278 px
на окне 1440×1000, 300 px на телефоне 430×940 и 534 px на высоком окне 1440×1400 — то есть вид растёт
вместе с окном, а не давится чужими строками. Полотно при этом ровно в контейнере: «полотно ниже сцены
на 0» — ни на пиксель не вылезает за свою область, и модель не рисуется поверх панели параметров.

## 33. Что именно пришлось бы переносить в браузер: первый замер вместо оценки на глаз

Сам TeaVM по-прежнему не запускался, но «дорого» из раздела 2.5 впервые подкреплено числом, а не
составом зависимостей в общем. Замер делает одноразовый скрипт `web/tools/cp-init.gradle`:

```
gradlew -I web/tools/cp-init.gradle :core:printRuntimeJars -q
```

Ответ ядра на вопрос «сколько тащить»: **47 jar-файлов, 85,7 МБ** рантайм-класспaths модуля `:core`.
Из них на долю всего, что TeaVM переносит хуже всего, приходится девять файлов — `guice-7.0.0`,
`truffle-api-23.0.3`, `graal-sdk-23.0.3`, `icu4j-78.1`, `classgraph-4.8.184`, `asm`, `asm-tree`,
`asm-commons`, `sqlite-jdbc-3.51.1.0`.

Второе число важнее первого: где именно это лежит в собственных исходниках ядра. Из **795** файлов
`core/src/main/java` хоть на что-то из этого опираются **22** — и они распределены крайне неровно:
Guice (аннотации `@Inject`, `Provider`, `Module`) — 17 файлов, `java.sql` — ровно 2
(`MotorDatabaseRemoteUpdater` и `ThrustCurveMotorSQLiteDatabase`, то есть только удалённая база моторов),
GraalVM polyglot — 1 файл (`GraalJSScriptEngineFactory`), ClassGraph — 1 (`AnnotationFinderImpl`),
ASM — 1 (`JarMigrationHelper`). В `com.ibm.icu` ядро напрямую не ходит ни одним файлом.

Практический вывод из этого такой: физика пролёта (`simulation/*`) из тяжёлого видит только аннотации
DI, а всё остальное — скрипты, плагины и удалённую базу моторов — сидит в пяти файлах, которые
браузерной сборной версии можно либо подменить заглушкой, либо не собирать вовсе. То есть оценка
стоимости офлайна смещается с «перенести 85,7 МБ ядра» на «перенести ядро и вырезать пять точек
касания», и это уже не выглядит на непроходимую работу. Сам прогон TeaVM по-прежнему не сделан:
замерен вес преград, а не факт переноса, и утверждать обратное документ не будет.

## 34. Прогон TeaVM: CLI ядро не переносит, и вот где именно он спотыкается

Сценарий замера — `web/api/src/main/java/info/openrocket/webapi/TeaVMFlight.java`: ракета из
шести компонентов, собранная руками (без файла, без базы пресетов материалов), мотор с кривой
тяги из четырёх точек и один полный расчёт. Запускать так:

```
gradlew -I web/tools/teavm-init.gradle :teavmJvm      # тот же сценарий на обычной JVM
gradlew -I web/tools/teavm-init.gradle :teavmFlight   # попытка перенести его TeaVM
```

На обычной JVM сценарий летает, и это эталон, с которым будет сверять себя JS: подъём DI и баз
занимает **1,2 с**, дальше полный пролёт — **апогей 457,58 м**, **7,90 с** до него, **45,24 с**
полёта, **168,38 м/с** максимум, **59,6 g**, стартовая масса **100,9 г**. Полётный движок отработал
весь набор событий от зажигания до касания земли, то есть сценарий честный: он считает, а не
пересказывает сохранённые числа.

Прогон TeaVM 0.14.1 (`org.teavm.cli.TeaVMRunner`) до переноса не дожил, и причины измерены, а не
угаданы. Во-первых, CLI не читает модульный образ JDK — в 22 jar-файлах TeaVM нет ни строки `jrt`,
поэтому на `java.lang.System was not found` он отвечал, пока классы рантайма не были распакованы
вручную (`jimage extract`, 71 каталог модулей). Во-вторых, после этого дошёл до `Analyzing classes...`
на 121 записи класспата (49 — ядро с зависимостями и классы сценария, 71 — распакованный образ)
и упал с `NullPointerException` в `org.teavm.classlib.impl.string.JSStringTransformer.transformClass`
(`MethodHolder.setProgram(...) because "method" is null`) — то есть собственная эмуляция строк TeaVM
не нашла ожидаемый метод в классе `String`, когда тот пришёл не из штатного источника классов.

Вывод, который документ готов утверждать: стоимость офлайна через TeaVM начинается не с одной
команды, а с интеграции плагина сборки, который умеет подавать TeaVM классы рантайма правильно.
Размера полученного JS и время компиляции этот прогон ещё не дал — их честно нет, и приписывать
их себе документ не будет.

## 35. Забытое окно отдаёт дизайн, а список истории шагает одним запросом

Два последних штриха к тому, что уже было, — про забытое окно и про лишний трафик вокруг истории.

**Таймер простаивания.** Закрытая вкладка не обязана сообщать серверу, что её закрыли, поэтому реестр
`Sessions` (§27) до сих пор отдавал дизайны только по числу — восемь окон, и вытесняется самое тихое.
Теперь у каждого окна отметка последнего запроса, `MAX_IDLE_MINUTES = 30`, а в `main()` поднят демон
`web-api-sessions`, который раз в минуту вызывает `expireIdle()` и печатает, сколько окон отпущено.
Конструктор `Sessions(long idleMillis, LongSupplier clock)` принимает часы извне именно ради теста:
в `aWindowThatStaysQuietLosesItsDesignToTheTimer()` лимит 60 с, окно «B» спрашивает на 45-й секунде и
живёт до 105-й, окно «A» молчит с нулевой — таймер забирает ровно его, а повторный `get("A")`
открывает файл заново, как второй заход в дверь.

**Переход по строке истории.** Список шагов страница рисовала по `steps` из ответа, но попасть на
выбранную строку умела только по-старинки: цикл в `jumpToStep` жал `/api/undo` или `/api/redo` по
числу шагов, и каждый шаг приносил полный отчёт с панелью, статикой и перерисовкой. Ядро ходит ровно
по одному сохранённому состоянию (`undo()`/`redo()`), так что шагоманием занялся сервер: у `/api/undo`
появился параметр `to`, `DesignSession.jumpToHistory` идёт шагами, пока число применённых строк не
совпадёт с выбранной (страховка — 200 шагов), и отвечает один раз. Обратный путь тем же адресом:
направление число определяет само. Считать приходится по подписанным строкам, а не по сырому курсору
ядра: список показывает только их, поэтому безымянное состояние ядро может пройти молча.

`node web/tools/history-probe.mjs 8081` против сервера с двухступенчатым дизайном: три правки длины
корпуса поднимают массу 134,13 → 149,19 → 144,17 → 139,15 г; переход к строке 0 стоит **один запрос за
13 мс** и даёт ровно исходные **134,13 г**, переход к строке 3 — **9 мс** и ровно **139,15 г**; те же
три шага по одному — **3 запроса, 18 мс**. Ошибка возврата к строке — **0,0000 г** в обе стороны, то
есть переход ставит дизайн на строку, а не рядом с ней. `to=abc` отвечает `400`, а не молча ноль.

В браузере картина честнее, и её измерял второй щуп — `node web/tools/history-page-probe.mjs` (headless
Chrome, страница меняет ползунок сама и выбирает строку в списке): список показывает **3 строки**
(«размер «Длина корпуса»» дважды и «исходный дизайн»), переход к исходному и обратно к верхней
**попал в массу** 0,134 кг и 0,143 кг, ошибок окна **0**, по **251 мс** на переход. Запросов на переход
не один, а **пять**: сам шаг истории — один, и ещё четыре несёт перерисовка (меш, дерево, панель
детали и полёт). Смысл правки от этого не меняется — до перехода строк на два назад стоил десять таких
запросов, теперь пять, — но врать про «один запрос» документ не будет: один запрос это шаг истории,
а не вся перерисовка страницы.

Держат это `:web-api:test` — **30 тестов, 0 падений, 0 пропущено** (новый
`jumpingTheHistoryListLandsOnTheDesignOfThatRow()` сверяет массу на строке 0, на средней и на верхней),
и `:web-api:check` зелёный. Чего здесь по-прежнему нет: сервер всё равно шагает ядром по одному
состоянию, просто делает это внутри одного запроса — настоящий переход одним восстановлением возможен
только если ядро начнёт отдавать сохранённое состояние по номеру, а не только «на шаг назад».

## 36. Все образцы из корня через сервер: 19 из 19, и вот что это стоит

Раньше браузерный путь проверялся на двух-трёх дизайнах. `node web/tools/samples-probe.mjs 8081`
прогоняет через тот же сервер **все 19 `.ork` из корня**: открывает, считает меш, читает статику и
полёт. Результат — **открылось 19, посчиталось 19**, отказов нет ни на одном, в том числе на трёхступенчатом
`Three stage low power rocket.ork` (ответ честно несёт 3 ветви), на кластере моторов, на «крылатых»
`Pods--airframes and winglets.ork` и на самом тяжёлом `SBR Fusion.ork`. Стартовая масса ряда от
**0,071** до **12,746 кг**, апогей от **29,8** до **2409,0 м**.

Цены тоже измерены, и главная из них — не время, а **размер меша**: от **486 КБ** на самой простой модели
до **3,1 МБ** на `SBR Fusion.ork` (у него же и самый долгий ответ — **298 мс**, из них 218 мс на меш).
Время отклика на локальной машине при этом 26–298 мс на дизайн, то есть узкое место не движок, а
сколько байт уезжает в браузер. `com.sun.net.httpserver` у сервера не сжимает ответ и заголовка
`Content-Encoding` не ставит — на проводе у телефона это будут те самые мегабайты целиком, и это
открытый вопрос, а не готовая цифра: сжимать ли меш gzip-ом или паковать координаты, пока не меряно.

Шесть дизайнов из девятнадцати приходят с предупреждениями самого ядра — и это не поломка веб-адаптера,
а содержание самих моделей: «Раскрытие устройства спасения на высокой скорости (27,2 m/s)» у
`Airstart timing.ork`, «Скачок диаметра корпуса ракеты» у `Base drag hack (short-wide).ork`, «Передняя
часть корпуса открыта (диаметр > 0)» у `Two stage high power rocket.ork`. Страница показывает их тем же
текстом, что и настолка, — сверять с ней человеку проще, чем разбирать молчание графика.

Открытый вопрос про мегабайты закрыт в тот же вечер: `/api/mesh` сжимает ответ gzip-ом, если клиент о нём
попросил. По всем 19 ответам **20 557 КБ превращаются в 4 745 КБ — в 4,3 раза меньше**, у самого тяжёлого
дизайна 3 097 КБ → 580 КБ. Плата — процессор: на том же `SBR Fusion.ork` ответ подорожал с **298 мс до
427 мс** на прогретом сервере (сжатие трёх мегабайт стоит в них двадцать, остальное — лишние копии тела
ответа). На локальной машине это почти поровну, потому что передавать там нечего, а телефону в реальной
сети эти 2,5 МБ обошлись бы секундой, — поэтому сжатие оставлено и названо здесь разменом, а не победой.
Клиент, который gzip не просил (щуп, читающий сокет сырыми байтами), получает тело как раньше. Тем же
путём отправлено теперь и всё текстовое: `app.js` **140 509 → 41 324 байта**, `index.html` → 4 860,
ответ `/api/simulate` **13 831 → 6 257** — страница при этом грузится без единой ошибки окна, и браузер
разбирает упакованный ответ сам, без единой правки в коде страницы. Что страница упакованный ответ
действительно разобрала, а не проглотила молча, видно по числам: на экране
**13 749 вершин** — ровно столько, сколько объявил `X-Mesh-Vertices`, ошибок окна ноль; обратимость
упаковки держит тест `aPackedMeshOpensBackIntoTheBodyItWas()`, а право на неё — `onlyAClientThatAskedForGzipIsAnsweredWithIt()`.

## 37. Круг сохранения: что вошло в архив, то из него и вышло, на всех девятнадцати

Хвост «round-trip сохранения» значился незакрытым, хотя сам путь (`/api/save`) был готов давно. Замеряет
его `node web/tools/roundtrip-probe.mjs 8081`: каждый образец открывается в одной сессии, считается,
сохраняется (ответ — сам архив, на диск в это время не пишется ничего), архив загружается обратно второй
сессией и считается заново; сравниваются масса, центровка, апогей, время полёта и число деталей.

Итог — **19 архивов из 19 проходят круг, расхождений сверх допуска ноль**. Массы совпадают до четвёртого
знака (самое большое отклонение — 0,09 мг на `Base drag hack (short-wide).ork`, то есть на уровне
последнего разряда в XML), апогеи и время полёта — цифра в цифру, деталей столько же: у `SBR Fusion.ork`
133 до и 133 после, у `Two stage high power rocket.ork` 52 и 52. Весит возвращённый архив от 4 КБ на
самой простой модели до 770 КБ на самой сложной — это ровно столько же, сколько весят сами образцы в
корне: в них уже нет кэша полёта и картинок, которые настолка дописывает к своим файлам в
`core/src/main/resources/datafiles/examples` (те в разы больше именно из-за них). Формат ответа —
`X-Ork-Version: 1.11`, как и всегда пишет это ядро (§29).





