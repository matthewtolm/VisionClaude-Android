# Wake-phrase lab (desktop, synthetic speech)

Smoke tests for the wake engines chosen by the owner on 2026-12-13: sherpa-onnx KWS for English "Hey Claude", Vosk small models for Russian "Эй, Клод" and Ukrainian "Гей, Клод". Speech is synthesized with Piper TTS, so these results only show the detection logic works; real voices, accents, noise, the glasses/phone microphones and battery must be tested on hardware.

Setup (Python 3.12+; models are downloaded, never committed):
```sh
python -m venv venv && venv/bin/pip install vosk sherpa-onnx numpy sentencepiece piper-tts
# models: https://alphacephei.com/vosk/models (vosk-model-small-ru-0.22, vosk-model-small-uk-v3-nano)
#         https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models (sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01)
# voices: https://huggingface.co/rhasspy/piper-voices (en_US-lessac-medium, ru_RU-irina-medium, uk_UA-ukrainian_tts-medium)
venv/bin/python -I wake_smoke.py MODELS_DIR VOICES_DIR SCRATCH_DIR
venv/bin/python -I uk_wake.py MODELS_DIR/vosk-model-small-uk-v3-nano VOICES_DIR/uk_UA-ukrainian_tts-medium.onnx
```
