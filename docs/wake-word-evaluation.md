# Wake-word engine evaluation (Phase 9, owner decision pending)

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
