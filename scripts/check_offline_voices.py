"""Smoke-test packaged voices on desktop with sherpa-onnx==1.13.8. No audio saved."""
from pathlib import Path
from math import isfinite
import sherpa_onnx as s

root = Path(__file__).resolve().parents[1] / "models/offline-dev7/assets/offline"
examples = {'en': 'Where is the train station?', 'vi': 'Nhà ga ở đâu?', 'zh': '火车站在哪里？', 'de': 'Wo ist der Bahnhof?', 'ko': '기차역은 어디에 있나요?', 'ja': '駅はどこですか？'}


def test_voice(zh):
    folder = root / ("zh" if zh else "super")

    def path(name):
        return str(folder / name)

    model = s.OfflineTtsModelConfig(num_threads=3)
    if zh:
        model.vits = s.OfflineTtsVitsModelConfig(model=path("model.int8.onnx"),
            lexicon=path("lexicon.txt"), tokens=path("tokens.txt"))
    else:
        model.supertonic = s.OfflineTtsSupertonicModelConfig(
            duration_predictor=path("duration_predictor.int8.onnx"), text_encoder=path("text_encoder.int8.onnx"),
            vector_estimator=path("vector_estimator.int8.onnx"), vocoder=path("vocoder.int8.onnx"),
            tts_json=path("tts.json"), unicode_indexer=path("unicode_indexer.bin"), voice_style=path("voice.bin"))
    config = s.OfflineTtsConfig(model=model)
    if zh:
        config.rule_fsts = ",".join(path(n + ".fst") for n in ("number", "date", "phone"))
    if not config.validate():
        raise ValueError(folder)
    engine = s.OfflineTts(config)
    for lang, text in examples.items():
        if (lang == "zh") != zh:
            continue
        cfg = s.GenerationConfig()
        cfg.speed = 0.95
        cfg.extra = {"lang": lang}
        audio = engine.generate(text, cfg)
        samples = audio.samples
        rms = (sum(x*x for x in samples) / len(samples)) ** .5
        duration = len(samples)/audio.sample_rate
        if not (isfinite(rms) and rms > .002 and .25 < duration < 15):
            raise ValueError(lang)
        print(lang, audio.sample_rate, round(duration, 2), round(rms, 4), flush=True)


if __name__ == "__main__":
    test_voice(False)
    test_voice(True)
