"""Kiểm thử V3 không dùng mạng hay thiết bị âm thanh."""
import asyncio
from types import SimpleNamespace

import pytest
from livevoice_engine.config import Settings
from livevoice_engine.pipeline.orchestrator import LaneWorker
from livevoice_engine.pipeline.segmenter import Utterance
from livevoice_engine.protocol import AudioFrame, SessionStart, encode_pcm
from livevoice_engine.providers.base import AsrResult, MtResult, ProviderSet, TtsResult
from livevoice_engine.providers.fake import FakeAsr, FakeMt, FakeTts, FakeVad
from livevoice_engine.session import Session

SOUND = b'\x00\x05' * 320
ZERO = bytes(640)


def worker(events, tts=None, mt=None):
    return LaneWorker('in', 's', 'vi', 'en', ProviderSet(FakeVad(), FakeAsr(), mt or FakeMt(), tts or FakeTts()),
                      Settings(streaming=True, vad_hangover_ms=100, vad_min_speech_ms=100), asyncio.Queue(),
                      events.append, lambda _: None, lambda: None)


def test_first_packet_sent_before_next_inference():
    events = []
    class Voice:
        def stream(self, text, lang):
            yield TtsResult(SOUND * 5, 16000, voice_id='one')
            assert any(e['type'] == 'tts.chunk' for e in events)
            yield TtsResult(SOUND, 16000, voice_id='one')
    worker(events, Voice()).process(Utterance(SOUND * 10, 0, 200, 10))
    chunks = [x for x in events if x['type'] == 'tts.chunk']
    assert [x['seq'] for x in chunks] == list(range(len(chunks)))
    assert [x['isLast'] for x in chunks] == [False] * (len(chunks) - 1) + [True]
    import base64
    assert b''.join(base64.b64decode(x['pcm']) for x in chunks) == SOUND * 6
    assert events[-1]['type'] == 'metrics' and 'firstPcmMs' in events[-1]


def test_guard_ignores_case_not_changed_digits_or_denial():
    from livevoice_engine.pipeline.incremental import risk
    assert risk('Tôi không mua 12 vé', 'I will buy 12 tickets', 'vi', 'en')
    assert risk('meet at 12:30', 'hẹn lúc 13:30', 'en', 'vi')
    assert risk('thinh chào', 'Shut up!', 'vi', 'en')
    assert not risk('đừng mua 12 vé', 'Do not buy 12 tickets', 'vi', 'en')
    assert not risk('Bạn nghe tôi không?', 'Can you hear me?', 'vi', 'en')
    assert not risk('xin chào bạn có nghe rõ tôi nói không', 'Hello, do you hear me?', 'vi', 'en')
    assert not risk('bạn có đến không', 'Are you coming?', 'vi', 'en')
    assert risk('tôi trả lời không', 'I said yes.', 'vi', 'en')
    assert risk('tôi không có nghe', 'I hear you.', 'vi', 'en')
    assert risk('bạn có nghe không', 'You cannot hear', 'vi', 'en')
    assert not risk('Hello, can you hear me clearly now?', 'Xin chào, anh nghe rõ chưa?', 'en', 'vi')
    assert risk('Chưa.', 'Yes.', 'vi', 'en')
    assert risk('Không.', 'Yes.', 'vi', 'en')
    assert risk('tomorrow afternoon', 'trưa mai', 'en', 'vi')
    assert not risk('three o’clock tomorrow afternoon', '3 giờ chiều mai', 'en', 'vi')
    assert risk('I did not agree.', 'Tôi đồng ý.', 'en', 'vi')


def test_sample_glossary_keeps_articles():
    from pathlib import Path

    from livevoice_engine.pipeline.incremental import Glossary
    glossary = Glossary(str(Path(__file__).parents[1] / 'glossary.example.tsv'))
    assert glossary.apply('hoá đơn', 'send me a bill', 'vi', 'en') == 'send me an invoice'


def test_tomorrow_survives_asr_hyphenation_and_mt():
    from livevoice_engine.pipeline.incremental import risk
    seen = []

    class Translator:
        def translate(self, text, src, tgt):
            seen.append(text)
            return MtResult('chiều mai', src, tgt, 10)

    lane = worker([], mt=Translator())
    lane._translate_locked('to-morrow afternoon', 'en', 'vi')
    assert seen == ['tomorrow afternoon']
    assert risk('to-morrow afternoon', 'buổi chiều', 'en', 'vi')
    assert risk('chiều mai', 'this afternoon', 'vi', 'en')
    assert not risk('to-morrow afternoon', 'chiều ngày mai', 'en', 'vi')
    assert not risk('Mai là bạn tôi', 'Mai is my friend', 'vi', 'en')


@pytest.mark.parametrize(('src', 'mt', 'expected'), [
    ("at three o'clock to-morrow afternoon.", 'lúc 3 giờ trưa.', 'lúc 3 giờ chiều mai.'),
    ("at four o’clock tomorrow afternoon", 'lúc bốn giờ chiều', 'lúc bốn giờ chiều mai'),
    ("at six o'clock tomorrow morning", 'lúc 6 giờ', 'lúc 6 giờ sáng mai'),
    ("at four o'clock tomorrow afternoon", 'lúc 5 giờ chiều', 'lúc 5 giờ chiều'),
    ("at four o'clock tomorrow afternoon", '4 giờ chiều hôm nay', '4 giờ chiều hôm nay'),
    ("one o'clock or two o'clock tomorrow afternoon", '2 giờ chiều', '2 giờ chiều'),
])
def test_only_restore_unambiguous_time_suffix(src, mt, expected):
    class Translator:
        def translate(self, text, source, target):
            return MtResult(mt, source, target, 1)

    assert worker([], mt=Translator())._translate_locked(src, 'en', 'vi').text == expected


@pytest.mark.asyncio
@pytest.mark.parametrize(('source', 'target', 'direction'), [
    ('zh', 'vi', 'in'), ('auto', 'vi', 'out'), ('en', 'ja', 'both'), ('vi', 'vi', 'in'),
])
async def test_ct2_rejects_unsupported_pair_before_ready(source, target, direction):
    start = SessionStart(type='session.start', sessionId='v3', sourceLang=source,
                         targetLang=target, direction=direction)
    class PairMt(FakeMt):
        def supports(self, src_lang: str, tgt_lang: str) -> bool:
            return {src_lang, tgt_lang} == {'en', 'vi'}

    session = Session(start, ProviderSet(FakeVad(), FakeAsr(), PairMt(), FakeTts()),
                      Settings(streaming=True, mt_provider='opus-ct2'), None)
    try:
        await session.start()
        assert not session.ready and not session.workers
        assert session.out_queue().get_nowait()['code'] == 'UNSUPPORTED_LANG'
    finally:
        await session.stop()


def test_streaming_auto_voice_is_local_only():
    from livevoice_engine.providers.registry import ProviderRegistry
    reg = ProviderRegistry(Settings(streaming=True, tts_provider='auto'))
    assert reg._tts().name == 'piper-local'


def test_glossary_is_phrase_scoped(tmp_path):
    from livevoice_engine.pipeline.incremental import Glossary
    p = tmp_path / 'g.tsv'
    p.write_text('vi\ten\thoá đơn\tbill\tinvoice\n', encoding='utf-8')
    correct = Glossary(str(p)).apply
    assert correct('xin HOÁ ĐƠN', 'the bill and billboard', 'vi', 'en') == 'the invoice and billboard'
    assert correct('anh Bill', 'Bill', 'vi', 'en') == 'Bill'


@pytest.mark.asyncio
async def test_native_stream_keeps_preroll_and_reuses_exact_translation():
    events, frames, calls = [], [], []
    text = 'tôi đang làm việc.'
    class Stream:
        def feed(self, pcm):
            frames.append(pcm)
            return text
        def finish(self): return AsrResult(text, 'vi')
        def close(self): events.append({'type': 'closed'})
    class Mt(FakeMt):
        def translate(self, text, src_lang, tgt_lang):
            calls.append(text)
            return MtResult('I am working.', src_lang, tgt_lang)
    lane = worker(events, mt=Mt())
    lane.native = SimpleNamespace(open_stream=lambda lang: Stream())
    task = asyncio.create_task(lane.run())
    for i, pcm in enumerate([ZERO] * 3 + [SOUND] * 35 + [ZERO] * 5):
        await lane.queue.put(AudioFrame(type='audio.frame', sessionId='s', lane='in', seq=i, pcm=encode_pcm(pcm)))
        if i == 32:
            for _ in range(100):
                if any(e['type'] == 'mt.partial' for e in events): break
                await asyncio.sleep(.005)
            assert calls == [text]
            assert not any(x['type'] == 'tts.chunk' for x in events)
    await lane.queue.put(None)
    await asyncio.wait_for(task, 3)
    assert b''.join(frames) == ZERO * 3 + SOUND * 35 + ZERO * 5
    assert calls == [text]
    assert sum(e['type'] == 'closed' for e in events) == 1
    assert events[-1]['type'] == 'metrics' and events[-1]['mtReused']


@pytest.mark.asyncio
async def test_lane_vad_isolation_and_full_queue_stop():
    cfg = Settings()
    sess = Session(SessionStart(type='session.start', sessionId='s', direction='both', sourceLang='vi', targetLang='en'),
                   ProviderSet(FakeVad(), FakeAsr(), FakeMt(), FakeTts()), cfg, None)
    await sess.start()
    assert sess.workers['in'].segmenter.vad is not sess.workers['out'].segmenter.vad
    for q in sess.queues.values():
        for i in range(q.maxsize):
            q.put_nowait(AudioFrame(type='audio.frame', sessionId='s', lane='in', seq=i, pcm=encode_pcm(ZERO)))
    await asyncio.wait_for(sess.stop(), 3)


def test_voice_missing_cannot_become_online(tmp_path):
    from livevoice_engine.providers.base import ProviderUnavailable
    from livevoice_engine.providers.piper_local import PiperLocal
    with pytest.raises(ProviderUnavailable):
        list(PiperLocal(str(tmp_path / 'missing.onnx'), '').stream('test', 'en'))


def test_opus_different_pairs_do_not_wait_for_each_other(monkeypatch):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier

    from livevoice_engine.providers.opus_mt import OpusMt

    gate = Barrier(2, timeout=3)
    mt = OpusMt()

    def fake_pair(text, src, tgt):
        gate.wait()
        return f'{src}-{tgt}'

    monkeypatch.setattr(mt, '_translate_pair', fake_pair)
    with ThreadPoolExecutor(max_workers=2) as pool:
        jobs = [pool.submit(mt.translate, 'test', src, tgt) for src, tgt in [('en', 'vi'), ('vi', 'en')]]
        assert [job.result().text for job in jobs] == ['en-vi', 'vi-en']


def test_opus_ct2_only_serves_installed_directions(tmp_path):
    from livevoice_engine.providers.base import ProviderUnavailable
    from livevoice_engine.providers.opus_ct2 import OpusCt2

    with pytest.raises(ProviderUnavailable):
        OpusCt2(tmp_path)
    for pair in ('en-vi', 'vi-en'):
        folder = tmp_path / pair
        folder.mkdir()
        for name in ('source.spm', 'target.spm', 'config.json', 'model.bin', 'shared_vocabulary.json'):
            (folder / name).write_bytes(b'test')
    mt = OpusCt2(tmp_path)
    assert mt.supports('vi-VN', 'en-US') and mt.supports('en', 'vi')
    assert not mt.supports('zh', 'vi')
    with pytest.raises(ProviderUnavailable):
        mt.translate('hello', 'en', 'zh')
    assert mt.translate('  ', 'en', 'vi').text == ''


def test_opus_ct2_decodes_only_the_target_tokenizer(tmp_path, monkeypatch):
    from livevoice_engine.providers.opus_ct2 import OpusCt2

    def translate(batch, **kwargs):
        assert batch == [['▁Hello', '</s>']]
        assert kwargs['beam_size'] == 1 and kwargs['max_decoding_length'] == 64
        return [SimpleNamespace(hypotheses=[['▁Xin', '▁chào']])]

    for pair in ('en-vi', 'vi-en'):
        folder = tmp_path / pair
        folder.mkdir()
        for name in ('source.spm', 'target.spm', 'config.json', 'model.bin', 'shared_vocabulary.json'):
            (folder / name).write_bytes(b'test')
    mt = OpusCt2(tmp_path, max_new_tokens=64)
    source = SimpleNamespace(encode=lambda s, out_type: ['▁' + s])
    target = SimpleNamespace(decode=lambda pieces: ''.join(pieces).replace('▁', ' '))
    monkeypatch.setattr(mt, '_load', lambda pair: (source, target, SimpleNamespace(translate_batch=translate)))
    result = mt.translate('Hello', 'en-US', 'vi')
    assert (result.text, result.src_lang, result.tgt_lang) == ('Xin chào', 'en-US', 'vi')
