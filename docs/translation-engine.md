# On-device translation engine (Phase 16 feasibility)

Owner decision (2026-12-13): Mozilla's Firefox translation models with the Bergamot engine are the primary
on-device engine; Google ML Kit is the fallback. Russian and Ukrainian to and from English are required.

This document records the feasibility work of 2026-12-13 (branch `dev/batch4-translation`). Everything below was
measured on a development PC (WSL2, Intel i5-10300H). **Nothing here has run on a phone or glasses.**

## Pieces

| Piece | Where | What it does |
|---|---|---|
| Build script | `scripts/build_translation_native.sh` | Fetches `mozilla/translations` at a pinned commit, only the submodules Bergamot needs (by the SHAs in that commit), PCRE2 with a pinned SHA-256, then builds `libvc_bergamot.so` (Android arm64-v8a, or host for the JVM checks) and `vc-bergamot-smoke` |
| Native code | `translation-native/` | `CMakeLists.txt`, the JNI bridge `bergamot_jni.cpp`, and `smoke_test.cpp` (same Bergamot calls, prints latency and peak RSS) |
| Kotlin core | `android-overlay/TranslationCore.kt` | Pinned model registry entries, routing (pivot through English for ru<->uk), Marian config, input cap (2,000 characters), verified gzip install, `RoutedTranslationEngine` |
| JNI binding | `android-overlay/BergamotNative.kt` | Loads `libvc_bergamot.so` if present; otherwise reports *unavailable* (feature flag, see below). `BergamotBackend` owns the native handles |
| Model store | `android-overlay/TranslationModelStore.kt` | Downloads models on explicit user action, same rules as `WakeModelStore` |
| JVM checks | `android-overlay/jvm-checks/TranslationChecks.kt` | Pure-JVM checks of the above, optionally with real model downloads and the real host JNI library |

Nothing is wired into the UI yet, and no APK contains the native library yet (see "CI and feature flag").

## Sources, versions and licences

| Component | Version / pin | Licence |
|---|---|---|
| mozilla/translations (`inference/` = bergamot-translator) | commit `69c16b73f5e907466799d79e14b8df2241479c41` (main on 2026-12-13), `BERGAMOT_VERSION` v0.6.0 | MPL-2.0 |
| marian-fork (in-tree) | same commit | MIT |
| ssplit-cpp | submodule `a311f986` | Apache-2.0 (its `nonbreaking_prefixes` data files are LGPL-2.1; we do not ship or load them) |
| PCRE2 (ssplit dependency) | 10.39 tarball, SHA-256 `0781bd25…a1a9bd4` | BSD-3-Clause |
| sentencepiece (browsermt fork) | submodule `ae41b774` | Apache-2.0 |
| intgemm | submodule `f7401513` (x86 only) | MIT |
| ruy + cpuinfo | submodule `2d950b3b` | Apache-2.0 / BSD-2-Clause |
| simd_utils | submodule `d0793d86` | BSD-2-Clause |
| Firefox translation models | see below | MPL-2.0 (stated in mozilla/translations `docs/README.md`) |

All of these are permissive or weak copyleft. MPL-2.0 is file-level copyleft: if we modify Bergamot/model files we
must publish those files; linking them into our app is fine. Before release, the APK needs an open-source notices
screen listing these licences (not done yet).

Not fetched any more: marian-dev, fbgemm, emsdk, kenlm, onnxjs, nccl and the other training submodules. Marian's
CMake runs `git submodule update --init --recursive` at configure time; the build script marks every unused
submodule `update=none`, which cut the source checkout from 594 MB to 148 MB and keeps the tree to the pinned set.

## Models (Mozilla model registry)

Registry: `https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/db/models.json`
(generated 2026-12-13T00:45:43Z). Files are under the same bucket at the paths below. Each pair has three gzip files
(model, vocabulary, lexical shortlist). We pin size and SHA-256 of every `.gz` and of its decompressed content
(the registry itself only publishes the model's `uncompressedHash`; all four matched it). All twelve `.gz` files
also matched the bucket's own MD5 (`x-goog-hash`) on 2026-12-13.

| Pair | Registry entry | Architecture | Download | Installed | Path prefix |
|---|---|---|---|---|---|
| ru->en | Release | base-memory | 25.4 MB | 36.9 MB | `models/ru-en/next26_RSpwfHrcSUC_rKTnhOEXzw/exported/` |
| en->ru | Release Android | base-memory | 23.8 MB | 35.2 MB | `models/en-ru/retrain_base-memory_KJ23-iDVTcymG1ZldWY17w/exported/` |
| uk->en | Release | tiny | 14.9 MB | 21.9 MB | `models/uk-en/spring-2024_WEPBsc-zQWSDn34b5KFscw/exported/` |
| en->uk | Release | base-memory | 24.9 MB | 35.5 MB | `models/en-uk/docmt-vocab_a2OVwdI-Sg-SBZ_0Joqb0w/exported/` |

Exact hashes are in `TranslationModels` (`TranslationCore.kt`). For en->ru the registry also lists a larger
"Release Desktop" `base` model (43 MB uncompressed); we chose Mozilla's "Release Android" entry. There is no direct
ru<->uk model: those directions pivot through English (two models, two translations, lower quality).

Downloading all four: about 89 MB; installed about 130 MB.

### Model download safety (`TranslationModelStore`)
Same rules as the Vosk wake-model store: explicit user action only; pinned HTTPS URLs, no redirects, no automatic
retry; exact `Content-Length`; `Accept-Encoding: identity` (so OkHttp never transparently inflates); size cap while
streaming; SHA-256 of each `.gz`; decompression capped at the pinned size, then SHA-256 of the result
(`GzipModelInstaller`, so a gzip bomb stops at the cap); staging directory renamed into place and an install marker
written last; app-private `noBackupFilesDir`; one download at a time. A model directory counts as installed only
with the marker and exact file sizes. **Translation never uses the network**: `BergamotBackend` only reads the
installed files.

Verified on the PC with a stub `Context` (not committed): `TranslationModelStore.download(UK_EN)` fetched the three
files from Mozilla's bucket, verified and installed them in 2.5 s (14,883,286 bytes downloaded, 21,941,581
installed); appending a byte to the vocabulary made the pair report "not installed"; `delete` removed it.

## Host results (PC only, not a device benchmark)

`vc-bergamot-smoke-host` (x86-64, Release, single thread, ruy SGEMM + intgemm int8), 2026-12-13. The first sentence
of each run includes one-time warm-up. Peak RSS is the whole process.

**ru-en** (load 191 ms, peak RSS 182 MB)

| ms | Source | Output |
|---|---|---|
| 271 | Проверьте давление в шинах перед поездкой. | Check the tire pressure before traveling. |
| 35 | Двигатель не заводится, и на панели горит лампа проверки двигателя. | The engine does not start, and the engine check lamp is burning on the panel. |
| 16 | Где ближайшая заправка? | Where's the nearest gas station? |
| 30 | Мне нужно заменить тормозные колодки на передней оси. | I need to replace the brake pads on the front art. |

**en-ru** (load 115 ms, peak RSS 180 MB)

| ms | Source | Output |
|---|---|---|
| 151 | Check the tire pressure before the trip. | Проверьте давление в шинах перед поездкой. |
| 22 | The engine won't start and the check engine light is on. | Двигатель не задумытся, и контрольный свет двигателя включен. |
| 18 | Where is the nearest gas station? | Где находится ближайшая заправочное отделение? |
| 23 | I need to replace the brake pads on the front axle. | Мне нужно заменить тормозные колодки на передней оси. |

**uk-en** (load 91 ms, peak RSS 117 MB)

| ms | Source | Output |
|---|---|---|
| 74 | Перевірте тиск у шинах перед поїздкою. | Check the tire pressure before the trip. |
| 10 | Двигун не заводиться, і на панелі горить лампа перевірки двигуна. | The engine does not start, and the engine check lamp burns on the panel. |
| 5 | Де найближча заправка? | Where is the nearest gas mess? |
| 8 | Мені потрібно замінити гальмівні колодки на передній осі. | I need to replace the brake pads on the front axle. |

**en-uk** (load 88 ms, peak RSS 181 MB)

| ms | Source | Output |
|---|---|---|
| 215 | Check the tire pressure before the trip. | Перевірте тиск у шинах перед поїздкою. |
| 52 | The engine won't start and the check engine light is on. | Двигун не запускається, а індикатор перевірки двигуна увімкнено. |
| 39 | Where is the nearest gas station? | Де знаходиться найближча заправна станція? |
| 42 | I need to replace the brake pads on the front axle. | Потрібно замінити гальмівні колодки на передній осі. |

**ru-uk pivot** (load 160 ms, peak RSS 272 MB)

| ms | Source | Output |
|---|---|---|
| 274 | Проверьте давление в шинах перед поездкой. | Перевірте тиск у шинах перед поїздкою. |
| 62 | Двигатель не заводится, и на панели горит лампа проверки двигателя. | Двигун не запускається, а на панелі горить лампа перевірки двигуна. |
| 27 | Где ближайшая заправка? | Де найближча заправна станція? |
| 58 | Мне нужно заменить тормозные колодки на передней оси. | Мені потрібно замінити гальмівні колодки на передньому мистецтві. |

**uk-ru pivot** (load 197 ms, peak RSS 241 MB)

| ms | Source | Output |
|---|---|---|
| 475 | Перевірте тиск у шинах перед поїздкою. | Проверьте давление в шинах перед поездкой. |
| 93 | Двигун не заводиться, і на панелі горить лампа перевірки двигуна. | Двигатель не запускается, и на панели сгореет лампа проверки двигателя. |
| 92 | Де найближча заправка? | Где ближайший газовый беспорядок? |
| 116 | Мені потрібно замінити гальмівні колодки на передній осі. | Мне нужно заменить тормозные колодки на передней оси. |

Pivots (ru->uk, uk->ru) load two models and translate twice: roughly double latency and about 250-280 MB peak RSS
for the process on the PC. After warm-up, single sentences took 5-120 ms on this PC; a phone will be slower
(not measured).

Quality notes from these samples (not a quality evaluation): most sentences are correct and natural; errors
seen: ru->en "front art" for "передней оси" (axle), en->ru invented word "задумытся" and an odd
"заправочное отделение", uk->en "gas mess" (заправка), and the pivots inherit errors from both legs
("передньому мистецтві", "газовый беспорядок"). Technical vocabulary is the weak spot; Claude can be asked to
re-translate when accuracy matters. Mozilla's registry gives flores200 COMET22 of 0.85 (ru->en), 0.87 (en->ru),
0.85 (uk->en, tiny) and 0.88 (en->uk).

## Android build

**Builds.** `scripts/build_translation_native.sh android` with the official NDK r27c (27.2.12479018, from
`dl.google.com`, already in the local tool cache), `android-31` (A11yGlass minSdk), `c++_static`, from a fresh
source checkout, on 2026-12-13:

| Output | Size | Notes |
|---|---|---|
| `libvc_bergamot.so` (arm64-v8a) | 8,366,808 bytes (8.4 MB; 3.3 MB gzip -9) | stripped; needs only `liblog`, `libandroid`, `libdl`, `libm`, `libc`; libc++ linked statically; LOAD segments aligned to 16 KB (Android 15+ 16 KB page devices); exports the 5 JNI functions (+2 spdlog guard variables) |
| `vc-bergamot-smoke-arm64-v8a` | 34.8 MB (not stripped) | static test binary, never shipped |

Two fixes were needed and are in `translation-native/CMakeLists.txt`: Bergamot's translator sources include
Marian's `simd_utils` SSE-to-NEON shims but upstream only defines `ARM FMA SSE` / `-flax-vector-conversions` for
Marian's own directory (upstream builds those sources only for WASM), so we define them for the whole Android build;
and Android has no static `liblog`/`libandroid`, so the *static test binary only* links small logging stubs
(`android_static_stubs.c`).

**Functional check of the arm64 code (emulated, not a device).** The static arm64 smoke binary, run under
`qemu-aarch64` 10.2.1 user mode on the PC, produced correct translations with the real models through the
ARM-specific code (ruy int8 GEMM, NEON shims), for example:

| Direction | Source | arm64 output |
|---|---|---|
| ru->en | Проверьте давление в шинах перед поездкой. | Check the tire pressure before your trip. |
| en->uk | Check the tire pressure before the trip. | Перевірте тиск у шинах перед поїздкою. |
| uk->en | Мені потрібно замінити гальмівні колодки на передній осі. | I need to replace the brake pads on the front axle. |
| uk->ru (pivot) | Мені потрібно замінити гальмівні колодки на передній осі. | Мне нужно заменить тормозные колодки на передней оси. |

Outputs differ slightly from x86 in places (different int8 kernels), with the same quality. Timings under qemu
(0.3-3 s per sentence) are emulation overhead and say **nothing** about phone speed. Peak RSS under qemu:
136 MB (uk->en tiny), 200 MB (base-memory), 270 MB (pivot).

**Not done:** the `.so` has not been loaded on an Android device or emulator, and not packaged by Gradle.

## JNI bridge

`TranslationChecks.kt` with `-Djava.library.path` pointing at the host build of the same `bergamot_jni.cpp`
(`VC_HOST_JNI=ON`, x86-64) and the real models installed through `GzipModelInstaller`: **111 checks, 0 failures**.
JNI translations on the PC (first call per model includes loading):

| Direction | Source | Output | ms |
|---|---|---|---|
| ru->en | Проверьте давление в шинах перед поездкой. | Check the tire pressure before traveling. | 168 |
| en->ru | Check the tire pressure before the trip. | Проверьте давление в шинах перед поездкой. | 157 |
| uk->en | Перевірте тиск у шинах перед поїздкою. | Check the tire pressure before the trip. | 100 |
| en->uk | Check the tire pressure before the trip. | Перевірте тиск у шинах перед поїздкою. | 159 |
| ru->uk (pivot, models loaded) | Проверьте давление в шинах перед поездкой. | Перевірте тиск у шинах перед поїздкою. | 23 |
| en->ru | Emoji 🚗 and "quotes" survive the UTF-8 bridge. | Эмодзи и «цитаты» выживают на мосту UTF-8. | 22 |

The model drops the emoji (not in its vocabulary) but the non-BMP character crosses the bridge without corruption
or crash. A missing model file raises `IllegalStateException` ("Errno 2: No such file or directory") instead of
aborting the process. Without the library, 100 checks pass and the *unavailable* path is exercised.

Safety properties of `bergamot_jni.cpp`:
- Marian aborts become `IllegalStateException` (`setThrowExceptionOnAbort`); every entry point catches C++
  exceptions.
- Strings cross as real UTF-8 via `String.getBytes("UTF-8")` / `new String(bytes, "UTF-8")` (JNI's modified UTF-8
  would corrupt emoji); null and oversized input (over 16 KiB of UTF-8) are rejected natively as well as in Kotlin
  (2,000 characters).
- Handles are only created and freed by `BergamotBackend`, whose methods are all `synchronized`, so a model cannot
  be freed during a translation; `close()` is idempotent and later calls fail with an exception.
- Bergamot's translation cache is off (`cacheSize = 0`): no translated text is retained in memory between calls.

## CI and feature flag

Android CI (`.github/workflows/android.yml`) only runs `assemble_android.py` and Gradle; it has no NDK step and
a full Bergamot build took roughly 10-25 minutes with 4 jobs here. So for now:
- The Kotlin files are copied into the app by `assemble_android.py` like every other overlay file and compile in CI,
  but no `.so` is packaged.
- `BergamotNative.availability` then reports *Unavailable: "On-device translation is not included in this build"*
  and `BergamotBackend` throws that message instead of crashing. This is the feature flag: shipping the library is
  what turns translation on.

To enable it later: add a CI job (Ubuntu, `android-actions/setup-android` or the NDK preinstalled on GitHub runners,
NDK r27c) that runs `scripts/build_translation_native.sh android out/`, caches the source and build trees, and
copies `libvc_bergamot.so` into `app/src/main/jniLibs/arm64-v8a/` from `assemble_android.py`.

## Running the checks

```
cd android-overlay
J=~/.cache/vc-android-tools/jvm   # JDK 17, kotlinc 2.1.20, kotlinx-coroutines-core-jvm 1.7.3
kotlinc -jvm-target 17 -cp $J/kotlinx-coroutines-core-jvm-1.7.3.jar \
  TranslationCore.kt BergamotNative.kt jvm-checks/TranslationChecks.kt -d /tmp/translation-checks
java -Djava.library.path=<host build out-dir> \
  -cp /tmp/translation-checks:$J/kotlinx-coroutines-core-jvm-1.7.3.jar:$KOTLIN_HOME/lib/kotlin-stdlib.jar \
  com.meta.wearable.dat.externalsampleapps.cameraaccess.translation.TranslationChecksKt [<downloads dir>]
```

`<downloads dir>` holds the registry files as `<pair>/<name>.gz`. Without it, the pins and installer are still
checked with synthetic data; without `-Djava.library.path`, the native-unavailable path is checked instead.

Build: `PATH=<cmake+ninja>:$PATH JAVA_HOME=<jdk> scripts/build_translation_native.sh host <out>` and
`ANDROID_NDK_HOME=<ndk r27c> scripts/build_translation_native.sh android <out>`.

## Recommendation

**Go (conditional) for Bergamot as the primary engine; keep ML Kit as the fallback.**

Evidence for go: all four required directions exist as Mozilla release models under MPL-2.0; pinned downloads and
installs work; the engine builds for arm64-v8a with the official NDK from a pinned source tree with two small CMake
fixes and no source patches; the arm64 build translates correctly (emulated); the JNI bridge works end to end on a
JVM; the library is 8.4 MB and each model 22-37 MB installed (downloaded on demand, not bundled).

Conditions before it is switched on for users (next Phase 16 steps):
1. Device test on the owner's phone: load time, per-sentence latency, peak memory with one and two models, and
   thermal/battery over a few minutes. Go if a typical sentence is well under 1 s after warm-up and memory fits;
   otherwise fall back to ML Kit.
2. CI job that builds `libvc_bergamot.so` (pinned NDK r27c, cached) and packages it in `jniLibs/arm64-v8a`, plus an
   open-source notices screen.
3. UI: model download/delete in the Voice/settings area with sizes, and a text translation dialog; live speech
   translation builds on it later.
4. Tell users that ru<->uk goes through English and that technical terms can be wrong.

### ML Kit fallback notes
ML Kit on-device translation lists Russian and Ukrainian, downloads models through Google Play services
(about 30 MB per language), needs no NDK work, and is closed-source under Google's ML Kit terms. Its models pivot
through English as well. Use it if Bergamot fails on real devices (crashes, unusable latency or memory), or if
maintaining the NDK build in CI turns out to be too costly. Keep the `TranslationEngine` interface so either
backend can sit behind it.

## Not verified
- Anything on a real phone: latency, memory, battery, thermal behaviour, 16 KB page devices, app size impact.
- Gradle packaging of the `.so` (not attempted, see feature flag), Android lint.
- Translation quality beyond the handful of sentences above; long inputs; streaming speech (live translation is
  later Phase 16 work).
