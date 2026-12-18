"""Chạy thử V3 trên máy đã có model. Không tải model khi nhận cuộc gọi."""
import argparse
import os
import sys
from pathlib import Path


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--models', type=Path, default=Path('D:/Android/models/livevoice-v3'))
    ap.add_argument('--host', default='127.0.0.1', help='Để mặc định khi chỉ dùng PC')
    ap.add_argument('--port', type=int, default=8767)
    ap.add_argument('--moon-vi', type=Path, help='Thư mục model tiếng Việt streaming đã tải')
    ap.add_argument('--moon-en', type=Path, help='Thư mục model tiếng Anh streaming đã tải')
    ap.add_argument('--glossary', type=Path)
    ap.add_argument('--opus-ct2', type=Path, help='Thư mục cục bộ có hai model int8 vi-en và en-vi')
    args = ap.parse_args()
    # Hai model MT có thể đồng thời chạy trên CPU; không chiếm hết lõi cho mỗi chiều.
    for key in ('OMP_NUM_THREADS', 'MKL_NUM_THREADS'):
        os.environ.setdefault(key, '2')
    for d in ('tts-deps', 'moon-deps'):
        folder = args.models / d
        if folder.is_dir():
            sys.path.append(str(folder.resolve()))
    for lang, voice in [('EN', 'en_US-ljspeech-medium'), ('VI', 'vi_VN-vais1000-medium')]:
        path = args.models / 'piper' / (voice + '.onnx')
        if not path.is_file() or not path.with_suffix('.onnx.json').is_file():
            ap.error(f'Thiếu giọng Piper: {path}')
        os.environ['LV_PIPER_' + lang] = str(path.resolve())
    for lang, directory in [('VI', args.moon_vi), ('EN', args.moon_en)]:
        if directory and not directory.is_dir():
            ap.error(f'Không tìm thấy model {lang}: {directory}')
        os.environ['LV_MOONSHINE_' + lang] = str(directory.resolve()) if directory else ''
    if args.glossary and not args.glossary.is_file():
        ap.error('Không có tập tin từ điển')
    if args.opus_ct2 and not args.opus_ct2.is_dir():
        ap.error('Không tìm thấy thư mục OPUS CT2')
    os.environ.update(LV_STREAMING='1', LV_TTS='piper', LV_VAD='silero',
                      LV_MT='opus-ct2' if args.opus_ct2 else 'opus',
                      LV_OPUS_CT2_DIR=str(args.opus_ct2.resolve()) if args.opus_ct2 else '',
                      LV_ASR='faster-whisper', LV_MT_VI_EN='', LV_WARMUP='1', LV_PARTIAL='0',
                      LV_SPEED_PROFILE='fast', LV_ALLOW_HEAVY='1', LV_GUARD_VOICE='1',
                      LV_GLOSSARY=str(args.glossary.resolve()) if args.glossary else '',
                      HF_HUB_OFFLINE='1', TRANSFORMERS_OFFLINE='1')
    from livevoice_engine.__main__ import main as serve
    return serve(['--host', args.host, '--port', str(args.port)])


if __name__ == '__main__':
    raise SystemExit(main())
