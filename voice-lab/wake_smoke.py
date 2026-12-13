"""Synthetic smoke test for wake-phrase detection (NOT a substitute for real-voice/hardware tests)."""
import json, sys
import numpy as np
import sherpa_onnx
import sentencepiece as spm
from piper import PiperVoice
from vosk import Model, KaldiRecognizer, SetLogLevel

SetLogLevel(-1)
MODELS = sys.argv[1]
VOICES = sys.argv[2]
SCRATCH = sys.argv[3]
RATE = 16000


def synth(voice, text):
    chunks = list(voice.synthesize(text))
    audio = np.concatenate([np.frombuffer(c.audio_int16_bytes, dtype=np.int16) for c in chunks]).astype(np.float32) / 32768
    src = chunks[0].sample_rate
    t = np.arange(0, len(audio) / src, 1 / RATE)
    audio = np.interp(t, np.arange(len(audio)) / src, audio).astype(np.float32)
    pad = np.zeros(RATE // 2, dtype=np.float32)
    return np.concatenate([pad, audio, pad, pad])


def sherpa_spotter():
    d = f"{MODELS}/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
    toks = [spm.SentencePieceProcessor(model_file=f"{d}/bpe.model").encode("HEY CLAUDE", out_type=str)]
    vocab = {line.split()[0] for line in open(f"{d}/tokens.txt", encoding="utf-8")}
    assert all(t in vocab for t in toks[0]), toks
    path = f"{SCRATCH}/keywords.txt"
    with open(path, "w") as f:
        f.write(" ".join(toks[0]) + " @HEY_CLAUDE\n")
    print("sherpa keyword tokens:", " ".join(toks[0]))
    return sherpa_onnx.KeywordSpotter(
        tokens=f"{d}/tokens.txt",
        encoder=f"{d}/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
        decoder=f"{d}/decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
        joiner=f"{d}/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
        num_threads=1, keywords_file=path, keywords_score=1.0, keywords_threshold=0.25, provider="cpu")


def sherpa_detect(spotter, audio):
    stream = spotter.create_stream()
    hits = []
    for start in range(0, len(audio), 1600):
        stream.accept_waveform(RATE, audio[start:start + 1600])
        while spotter.is_ready(stream):
            spotter.decode_stream(stream)
            result = spotter.get_result(stream)
            if result:
                hits.append(result)
                spotter.reset_stream(stream)
    return hits


def vosk_detect(model, grammar, target, audio, min_conf):
    rec = KaldiRecognizer(model, RATE, json.dumps(grammar, ensure_ascii=False))
    rec.SetWords(True)
    pcm = (np.clip(audio, -1, 1) * 32767).astype(np.int16).tobytes()
    results = []
    for start in range(0, len(pcm), 3200):
        if rec.AcceptWaveform(pcm[start:start + 3200]):
            results.append(json.loads(rec.Result()))
    results.append(json.loads(rec.FinalResult()))
    target_words = target.split()
    heard = []
    for r in results:
        words = r.get("result", [])
        heard.append(" ".join(w["word"] for w in words))
        for i in range(len(words) - len(target_words) + 1):
            window = words[i:i + len(target_words)]
            if [w["word"] for w in window] == target_words:
                conf = min(w["conf"] for w in window)
                if conf >= min_conf:
                    return True, " ".join(heard), conf
    return False, " | ".join(h for h in heard if h), None


def run(name, cases, detect):
    print(f"\n== {name}")
    ok = 0
    for text, expected in cases:
        detected, detail = detect(text)
        good = detected == expected
        ok += good
        print(f"  {'PASS' if good else 'FAIL'}  expect={'wake' if expected else 'none':4}  got={'wake' if detected else 'none':4}  {text!r}  {detail}")
    print(f"  {ok}/{len(cases)} as expected")


en = PiperVoice.load(f"{VOICES}/en_US-lessac-medium.onnx")
ru = PiperVoice.load(f"{VOICES}/ru_RU-irina-medium.onnx")
uk = PiperVoice.load(f"{VOICES}/uk_UA-ukrainian_tts-medium.onnx")

spotter = sherpa_spotter()
run("English 'Hey Claude' (sherpa-onnx KWS)", [
    ("Hey Claude.", True), ("Hey Claude, what am I looking at?", True), ("Okay. Hey Claude.", True),
    ("Hey cloud.", False), ("What time is it?", False), ("He played with the clock.", False),
    ("Hey Siri.", False), ("I need to replace the alternator belt.", False),
], lambda t: (lambda h: (bool(h), h))(sherpa_detect(spotter, synth(en, t))))

ru_model = Model(f"{MODELS}/vosk-model-small-ru-0.22")
ru_grammar = ["эй клод", "[unk]", "эй", "кот", "код", "клуб", "год", "народ", "холод", "завод", "вход", "плод",
              "привет", "который", "час", "что", "это", "деталь"]
run("Russian 'Эй, Клод' (Vosk small ru, grammar + [unk], conf>=0.9)", [
    ("Эй, Клод.", True), ("Эй, Клод, что это за деталь?", True),
    ("Эй, народ.", False), ("Который сейчас час?", False), ("Мне нужно заменить ремень генератора.", False),
    ("Эй, кот.", False), ("Эй, Клод, сколько сейчас времени?", True), ("Это код ошибки.", False),
], lambda t: (lambda r: (r[0], r[1:]))(vosk_detect(ru_model, ru_grammar, "эй клод", synth(ru, t), 0.9)))

uk_model = Model(f"{MODELS}/vosk-model-small-uk-v3-nano")
# The nano model has no [unk]; common words act as distractors so other speech is not forced onto the phrase.
uk_grammar = ["гей клод", "добрий день", "як справи", "котра година", "мені потрібно", "замінити", "деталь",
              "гей", "так", "ні", "дякую", "будь ласка", "що це", "де", "коли", "кіт", "народ", "код", "рік", "клуб", "холод"]
run("Ukrainian 'Гей, Клод' (Vosk uk nano, grammar + distractors, conf>=0.9)", [
    ("Гей, Клод.", True), ("Гей, Клод, що це за деталь?", True),
    ("Добрий день, як справи?", False), ("Котра година?", False), ("Гей, народ.", False), ("Мені потрібно замінити деталь.", False),
], lambda t: (lambda r: (r[0], r[1:]))(vosk_detect(uk_model, uk_grammar, "гей клод", synth(uk, t.lower()), 0.9)))
