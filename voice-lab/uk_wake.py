import json, sys
import numpy as np
from piper import PiperVoice
from vosk import Model, KaldiRecognizer, SetLogLevel
SetLogLevel(-1)
voice = PiperVoice.load(sys.argv[2])
model = Model(sys.argv[1])
NAME = "клод"

def detect(text, min_conf=0.8):
    chunks = list(voice.synthesize(text.lower()))
    src = chunks[0].sample_rate
    audio = np.concatenate([np.frombuffer(c.audio_int16_bytes, dtype=np.int16) for c in chunks]).astype(np.float32)
    t = np.arange(0, len(audio) / src, 1 / 16000)
    pcm = np.interp(t, np.arange(len(audio)) / src, audio).astype(np.int16).tobytes()
    pcm = bytes(16000) + pcm + bytes(32000)
    rec = KaldiRecognizer(model, 16000)
    rec.SetWords(True)
    results = []
    for i in range(0, len(pcm), 3200):
        if rec.AcceptWaveform(pcm[i:i + 3200]):
            results.append(json.loads(rec.Result()))
    results.append(json.loads(rec.FinalResult()))
    for r in results:
        words = r.get("result", [])
        # Wake when the name is one of the first two words of an utterance and confidently recognised.
        for w in words[:2]:
            if w["word"] == NAME and w["conf"] >= min_conf:
                return True, " ".join(x["word"] for x in words), round(w["conf"], 3)
    return False, " | ".join(r.get("text", "") for r in results if r.get("text")), None

cases = [("Гей, Клод.", True), ("Гей, Клод, що це за деталь?", True), ("Клод, котра година?", True), ("Агов, Клод!", True),
         ("Добрий день, як справи?", False), ("Котра година?", False), ("Гей, народ.", False),
         ("Мені потрібно замінити деталь.", False), ("Це код помилки.", False), ("Гей, кіт.", False),
         ("Сьогодні холодно.", False), ("Ми йдемо в клуб.", False), ("Я розмовляв з Клодом учора.", False)]
ok = 0
for text, expected in cases:
    got, heard, conf = detect(text)
    ok += got == expected
    print(f"  {'PASS' if got == expected else 'FAIL'}  expect={'wake' if expected else 'none':4} got={'wake' if got else 'none':4} {text!r} heard={heard!r} conf={conf}")
print(f"  {ok}/{len(cases)} as expected")
