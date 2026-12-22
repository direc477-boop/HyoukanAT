# HyoukanAT – AI Agent Guide

**HyoukanAT** (`applicationId app.houri`) is an Android manga reader (min SDK 26, target 36, compile 37, JVM 17 / Kotlin) combining **Houri** (Komikku + Mihon + TachiyomiSY) with the **TachiyomiATVibe** on-device translation/OCR/inpainting/upscaling pipeline (`eu.kanade.translation`).

Stack: Jetpack Compose + Material 3, Jetpack Navigation 3 (`androidx.navigation3`), SQLDelight, Metro DI (+ legacy Injekt bridge for extension ABI), Coil 3, WebGPU viewer (`external/webgpuviewer-houri`), ONNX Runtime & LiteRT (NPU/GPU/CPU).

---

## Guides in this repo (read the child guide before touching its area)

| Guide | Covers |
|-------|--------|
| `app/src/main/java/eu/kanade/translation/README.md` | **Translation subsystem map:** `TranslationManager`, coordinators, `TranslationProcessor`, vision/OCR/translator/inpainting/rendering/runtime engines, `ChapterTranslationStore`, concurrency & native quarantine |
| `app/AGENTS.md` | `app` module: package roots, Metro DI, screens, backup/restore, theme |
| `app/src/main/java/eu/kanade/tachiyomi/ui/reader/AGENTS.md` | `ReaderActivity`, viewers (pager/webtoon), loaders, translation hookup |
| `app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/webgpu/AGENTS.md` | WebGPU reader pipeline: threads, page state machine, stuck-page ladder, device recovery |
| `app/src/main/java/eu/kanade/tachiyomi/data/track/AGENTS.md` | Tracker services + framework |
| `app/src/main/java/exh/AGENTS.md` | E-Hentai/MangaDex/delegated sources, metadata, recommendations |
| `app/src/main/java/eu/kanade/presentation/more/settings/framework/AGENTS.md` | Modular settings framework (keys → hosts → screens) |
| `domain/AGENTS.md` | Interactors (`Get*`/`Set*`/`Update*`), models, repository interfaces |
| `data/AGENTS.md` | SQLDelight schema, migrations, `*RepositoryImpl`, mappers |
| `source-api/AGENTS.md` | Extension `Source` API + ABI stability rules |
| `core/common/AGENTS.md` | Network, prefs framework, storage, utils, logging |
| `core/archive/AGENTS.md` | CBZ/archive reading + encryption |
| `presentation-core/AGENTS.md` | Shared Compose components |
| `presentation-widget/AGENTS.md` | Glance home-screen widget |
| `external/webgpuviewer-houri/AGENTS.md` | WebGPU viewer composite build |

---

## Engineering & Collaboration Standards

### 1. Clarify Before Coding
- **Interface First:** For non-trivial features or refactors, outline proposed public interfaces, data shapes, and seams before writing large implementations.
- **Break Through the Fog:** Tackle broad or ambiguous tasks in phases rather than one-shotting massive changes.
- **Surface Trade-offs:** Proactively flag 1–2 key edge cases (concurrency, lifecycle, native memory, state mutations) before committing to a pattern.

### 2. Deep Modules & Smart Reuse
- **Deep over Shallow:** Prefer cohesive modules with simple public interfaces over thin forwarding wrappers.
- **High Locality:** Keep code that changes together close together; do not scatter a single domain rule across unrelated layers.
- **Essential vs. Accidental Duplication:** Consolidate pure algorithms, formatters, and sanitizers; keep distinct user flows independent even if they look similar today.
- **The "No-Flag" Rule:** If merging two implementations requires boolean mode flags (`isPageA`) or caller-specific branching, keep them separate.
- **Extract Down, Not Across:** Move shared logic downward into a dedicated interactor, repository, or engine component rather than coupling peer coordinators/stores.

### 3. Maintenance, Hygiene & Comments
- **Leave It Cleaner:** Remove unused imports, dead functions, and obsolete comments in files you touch. Confirm zero references across the project before deleting deprecated code.
- **Prefer Explicit over Clever:** Choose readable control flow over dense abstractions.
- **Purposeful Comments:** Comment non-obvious intent, invariants, tensor/model shapes, or concurrency contracts rather than narrating obvious code. Keep comments concise.
- **No Unsolicited Docs:** Do not create extra markdown docs or design notes unless asked.

### 4. Root-Cause Fixes & Quality Gates
- **Fix the Cause:** Trace lint, compiler, test, and runtime failures to their root cause. Do not suppress, disable, or weaken checks to force a green result unless explicitly approved.
- **Verify the Repair:** Re-run the relevant check (compile, lint, unit test, or `androidTest`) after fixing. Never touch `local.properties` or `external/*/local.properties`.

---

## Git & Repo Hygiene

- Do **not** commit or push unless the user asks.
- Work on the current branch unless the user requests a new branch.
- Preserve fork-origin markers when editing existing blocks:
  ```kotlin
  // KMK --> … // KMK <--   Komikku / Houri
  // SY -->  … // SY <--    TachiyomiSY
  // EXH --> … // EXH <--   E-Hentai / exh
  ```
- When changing user-facing behavior and the user asks to document it, update `CHANGELOG.md` (do not invent upstream `RELEASE_NOTES.md` automation steps).

---

## Module Layout

| Module | Purpose |
|--------|---------|
| `app/` | UI (`eu.kanade.*`, `exh/`, `mihon/`), translation pipeline (`eu.kanade.translation.*`), DI, workers, build variants |
| `domain/` | Interactors (`Get*`/`Set*`/`Insert*`/`Delete*`/`Update*`), models, repository interfaces |
| `data/` | SQLDelight DB (`data/src/main/sqldelight/tachiyomi/`), `*RepositoryImpl`, mappers |
| `core:common/` | Network (OkHttp), security, storage, prefs, shared utils |
| `core:metro/` | Metro DI bridge (`GraphProvider`, `metroGraph()`) |
| `core:navigation/` | Navigation 3 routes and event bus |
| `core:viewmodel/` | `StateViewModel` and coroutine scope helpers |
| `core:concurrency/` | Coroutine dispatch helpers |
| `core:archive/` | CBZ/archive reading + encryption |
| `core-metadata/` | Comic-info metadata parsing |
| `source-api/` / `source-local/` | Extension `Source` API (keep ABI stable) + local source |
| `presentation-core/` / `presentation-widget/` | Shared Compose components & Glance widget |
| `i18n-at/` | HyoukanAT / translation strings → **`ATMR`** (`tachiyomi.i18n.at.ATMR`) |
| `i18n-kmk/` | Komikku / Houri strings → **`KMR`** (`tachiyomi.i18n.kmk.KMR`) |
| `i18n/` | Shared Mihon strings → **`MR`** (`tachiyomi.i18n.MR`) |
| `i18n-sy/` | TachiyomiSY strings → **`SYMR`** (`tachiyomi.i18n.sy.SYMR`) |
| `flagkit/` | Country-flag drawables |
| `telemetry/` | Firebase/Crashlytics (noop unless `-Pinclude-telemetry`) |
| `macrobenchmark/` | Macrobenchmark tests |
| `external/webgpuviewer-houri` | Composite build: WebGPU reader viewer |

Dependency flow: `app` → `domain` → `source-api`; `data` implements `domain` repos.
Version catalogs: `gradle/libs.versions.toml`, `kotlinx.versions.toml`, `androidx.versions.toml`, `compose.versions.toml`, `sy.versions.toml`.

---

## Architecture Quick Reference

### App Package Roots (`app/src/main/java`)
- `eu.kanade.translation.*` – **HyoukanAT / TachiyomiATVibe translation pipeline** (read `eu/kanade/translation/README.md` before modifying). Keep dependencies pointing downward: `presentation` → `TranslationManager` → `coordinator` → `processing` → `engines` → `persistence` / `model`. Preserve `NativeRunQuarantine` and `EngineLane` rules for native OCR/inpainting/ONNX/LiteRT calls.
- `eu.kanade.tachiyomi.*` – Activities, Nav3 screen routes, widgets, backup/download/sync/track, reader.
- `eu.kanade.domain.*` – App-level domain interactors and legacy Injekt modules.
- `eu.kanade.presentation.*` – Compose screens, components, theme, modular settings framework.
- `exh.*` – E-Hentai/MangaDex/delegated sources, metadata, recommendations.
- `mihon.*` – Metro DI (`app/di/AppGraph.kt`), migrations, upcoming, Shizuku.

### Core Patterns
- **DI:** Use **Metro** (`dev.zacsweers.metro`) via `AppGraph` (`@Inject`, `@AssistedInject` + `@AssistedFactory`). Do **not** add new `uy.kohesive.injekt` usage (kept only for extension-ABI compatibility).
- **Navigation & State:** Navigation 3 (`androidx.navigation3`) hosted in `MainActivity` (`NavDisplay`); screens are `@Serializable` routes. State via Metro ViewModels (`metroViewModel<VM>()`, `assistedMetroViewModel<VM, VM.Factory> { ... }`). Use `viewModelScope`, `ioCoroutineScope`, `launchIO` / `withIOContext`.
- **Images:** Coil 3 (`coil3.*`) and `ca.mpreg:imagedecoder` (do not re-add `com.github.tachiyomiorg:image-decoder`, which conflicts on `libimagedecoder.so`).
- **Logging:** Prefer `xLogE()` / `xLog()` (`exh.log`) or `logcat { }` (`tachiyomi.core.common.util.system`) over raw `android.util.Log`.
- **SQLDelight:** Schema changes require a new `.sqm` migration and running `./gradlew :data:generateSqlDelightInterface`.

### Internationalization (Strings)
- **Translation / AT features:** `i18n-at/src/commonMain/moko-resources/base/` → `ATMR`.
- **Komikku / Houri features:** `i18n-kmk/src/commonMain/moko-resources/base/` → `KMR`.
- **Shared Mihon / SY:** `i18n/.../base/` (`MR`) or `i18n-sy/.../base/` (`SYMR`).
- **Hard rule:** Only edit `base/` `strings.xml` / `plurals.xml` files; never edit non-`base` locale files directly.

---

## Build, Formatting & Tests

### Build Types & Flags
- Build types: `debug` (`.dev`), `release`, `releaseTest` (`.rt`), `foss` (`.foss`), `preview` (`.beta`), `benchmark`.
- Useful Gradle properties:
  - `-Pmodels.exclude=true` (or `-Pmodels.skip=true`): skip bundling assets under `models/` for faster local builds when testing without embedded models.
  - `-PtestBuildType=preview`: run instrumented tests against `preview` build type.
  - `-Pinclude-telemetry`, `-Penable-updater`, `-Pdisable-code-shrink`.

### Common Commands
```bash
./gradlew spotlessApply                 # format Kotlin/XML (Spotless + ktlint)
./gradlew spotlessCheck                 # verify formatting (CI gate)
./gradlew :app:compileDebugKotlin       # fast compile check
./gradlew assembleDebug                 # build debug APK
./gradlew testDebugUnitTest             # JVM unit tests (JUnit 6 + Kotest + MockK)
./gradlew connectedDebugAndroidTest     # on-device instrumented tests (e.g. eu.kanade.translation audits)
./gradlew :data:generateSqlDelightInterface
```

- **Instrumented tests (`app/src/androidTest/java/eu/kanade/translation/`):** Used actively for OCR/LiteRT/ONNX/Perfetto device audits and regression benchmarks. Run targeted classes via `-Pandroid.testInstrumentationRunnerArguments.class=<fqcn>` when verifying specific pipeline changes.
- **Formatting:** Spotless + ktlint (`spotlessCheck`) must pass on touched Kotlin/XML files before considering changes ready.
