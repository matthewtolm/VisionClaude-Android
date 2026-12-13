# Wake-word engine evaluation (Phase 9, owner decided 2026-12-13)

Researched 2026-12-13 from the projects' official pages. "Not confirmed" means the pages read did not state it. Licensing must be re-checked before shipping a model.

| Engine | Code licence | Model licence | Android | New phrase "Hey Claude" | Languages | Key / account |
|---|---|---|---|---|---|---|
| sherpa-onnx KWS | Apache-2.0 | Not confirmed (models trained on GigaSpeech / WenetSpeech) | Supported platform; Android KWS demo APK | Open vocabulary, no training (keywords file; phrase must be in the model's lexicon) | Pretrained: English, Chinese, Chinese+English | None; fully offline |
| Picovoice Porcupine | Apache-2.0 (SDK) | Not confirmed | Official AAR | Vendor console trains a `.ppn` file | 9 languages (EN, ZH, FR, DE, IT, JA, KO, PT, ES) | AccessKey required; custom/commercial pricing not confirmed |
| openWakeWord | Apache-2.0 | Bundled models CC BY-NC-SA 4.0 | Not confirmed (Linux/Windows documented) | Requires training (thousands of synthetic clips) | English only | None |
| Vosk | Apache-2.0 | Varies per model (Apache-2.0, AGPL, GPLv3, CC BY-NC-SA) | Supported | Speech recognizer, not a dedicated wake-word engine | 20+ languages | None |
| microWakeWord | Apache-2.0 | Not confirmed | Not stated (targets microcontrollers) | Training; "intended for advanced users" | Not confirmed | None |

## Lead recommendation
Prototype **sherpa-onnx** first: open source, offline, no account or key, and custom phrases without training. Open items to verify in the prototype: model licence, whether "Hey Claude" tokenizes with the English lexicon, false-activation rate, battery drain, and coexistence with "Hey Meta" on real hardware. Its pretrained models cover English and Chinese only, so other wake languages will need additional models later (multilingual speech *recognition* after activation is separate and already language-configurable).

Keep **Porcupine** as the fallback if sherpa-onnx accuracy or battery use is unacceptable. It is probably the most polished, but it needs a vendor account/AccessKey and its pricing could not be confirmed, so using it needs the owner's explicit approval (no paid services without authorization).

Not recommended as primary: openWakeWord (bundled models non-commercial, English only, no documented Android path), Vosk (not a wake-word engine; battery cost of continuous recognition), microWakeWord (microcontroller-oriented, hard to train).

## Owner decision (2026-12-13)
Russian and Ukrainian wake phrases are required. Build and test English "Hey Claude" with sherpa-onnx and Russian/Ukrainian with Vosk; a custom-trained ru/uk wake model is the fallback if Vosk is too heavy (needs GPU time: owner decision).

## Desktop smoke test results (2026-12-13, synthetic Piper speech; see voice-lab/)
Licences checked: sherpa-onnx gigaspeech KWS model README states Apache License 2.0; Vosk ru 0.22 and uk v3 nano are Apache 2.0 on the models page.

| Language | Engine and method | Result |
|---|---|---|
| English "Hey Claude" | sherpa-onnx KWS, tokens `▁HE Y ▁C LA U DE`, threshold 0.25 | 8/8: detected 3/3 phrases; rejected "Hey cloud", "clock", "Hey Siri" and ordinary speech |
| Russian "Эй, Клод" | Vosk small ru, phrase grammar + `[unk]` + similar-sounding distractor words, confidence ≥ 0.9 | 8/8 after adding distractors. Without distractors 3/6 ("Эй, народ" and "Эй, кот" were forced onto the phrase) |
| Ukrainian "Гей, Клод" | Vosk uk nano, unrestricted recognition; wake when "клод" is one of the first two words with confidence ≥ 0.8 | 12/13: no false triggers (код, холод, клуб, кіт, "Клодом" mid-sentence rejected); "Агов, Клод!" heard correctly but below the confidence cutoff |

Findings that shape the Android design:
- Both "клод" (ru) and "клод" (uk) are in the model vocabularies; the Ukrainian vocative "клоде" is not, so the Ukrainian phrase is "Гей, Клод".
- The Ukrainian nano model has no `[unk]` and its grammar mode produced garbage, so Ukrainian uses unrestricted recognition (higher CPU/battery than grammar mode; to be measured).
- Grammar strings must be passed as UTF-8 JSON (`ensure_ascii=False`); escaped `\u` sequences are treated as unknown words.
- Vosk small models need roughly 300 MB RAM each at runtime; enabling both ru and uk at once may be too heavy for always-on use. Measure on the owner's phone.

## Android implementation (batch 3, implemented, NOT hardware-validated)
Implemented exactly with the lab settings above; see docs/voice-foundation.md "Wake phrases" for the design.
- English: sherpa-onnx 2.0.4 static-link AAR (GitHub release, SHA-256 `0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087`), int8 KWS model bundled in the APK from `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2` (SHA-256 `f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a`), both fetched and verified by the assembly script.
- Russian / Ukrainian: `com.alphacephei:vosk-android:0.3.75` + `net.java.dev.jna:jna:5.18.1` (Maven Central). Models downloaded in-app on explicit request and verified: `vosk-model-small-ru-0.22.zip` SHA-256 `961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4` (46,236,750 bytes), `vosk-model-small-uk-v3-nano.zip` SHA-256 `d6b50be0a2d20f891720f3a83c98290bb2d396fd666142dbf716e8ad302f8233` (77,622,640 bytes).
- arm64-v8a only; estimated APK growth ≈ +43 MB.
- Thresholds are constants (`WakeDefaults`) and editable in the Voice dialog's developer tuning for hardware tests; local detection / false-trigger counters support the owner's test.
- Still open: real voices and accents, false-trigger rate, battery/CPU/memory (Ukrainian unrestricted recognition; ru+uk together), glasses microphone, screen-off behaviour, Hey Meta coexistence. If Vosk proves too heavy, the custom-trained ru/uk model fallback remains an owner decision.
