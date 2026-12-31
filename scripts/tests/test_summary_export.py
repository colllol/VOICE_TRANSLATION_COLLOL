"""Test lưu tóm tắt (.txt/.docx/.doc) + tóm tắt AI OpenRouter (HTTP giả lập).

Chạy: .venv-windows/Scripts/python.exe -B -m unittest scripts.tests.test_summary_export scripts.tests.test_summary_ai -v
Không gọi mạng thật: opener của summary_ai được thay bằng hàm giả.
"""
import json
import tempfile
import unittest
import urllib.error
import zipfile
from pathlib import Path

import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "packaging" / "windows-inno"))

try:
    import summary_ai
    import summary_export

    HAVE = True
except Exception:  # pragma: no cover
    HAVE = False


@unittest.skipUnless(HAVE, "thiếu module summary_*")
class SummaryExportTest(unittest.TestCase):
    def setUp(self):
        self.lines = [
            "Tóm tắt cuộc trò chuyện — LiveVoice V3",
            "Số lượt nói đã dịch: 2",
            "",
            "- 10:00:00 · Hello → Xin chào",
        ]

    def test_docx_is_valid_zip_with_document_xml(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = summary_export.write_docx(Path(tmp) / "tom-tat.docx", self.lines)
            self.assertTrue(zipfile.is_zipfile(target))
            with zipfile.ZipFile(target) as z:
                names = z.namelist()
                self.assertIn("word/document.xml", names)
                xml = z.read("word/document.xml").decode("utf-8")
            self.assertIn("Tóm tắt cuộc trò chuyện", xml)
            self.assertIn("Số lượt nói đã dịch: 2", xml)
            self.assertIn("Xin chào", xml)

    def test_docx_escapes_xml(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = summary_export.write_docx(Path(tmp) / "x.docx", ["a <b> & c"])
            with zipfile.ZipFile(target) as z:
                xml = z.read("word/document.xml").decode("utf-8")
            self.assertIn("a &lt;b&gt; &amp; c", xml)
            self.assertNotIn("<b>", xml)

    def test_doc_rtf_has_header_and_unicode_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = summary_export.write_doc_rtf(Path(tmp) / "tom-tat.doc", self.lines)
            raw = target.read_text(encoding="utf-8")
            self.assertTrue(raw.startswith("{\\rtf1"))
            self.assertIn("\\u", raw)  # ký tự tiếng Việt >127 được escape
            self.assertIn("chuy", raw)  # phần ASCII không bị hỏng

    def test_rtf_escapes_braces_and_backslash(self):
        esc = summary_export._rtf_escape("a{b}c\\d")
        self.assertEqual(esc, "a\\{b\\}c\\\\d")

    def test_save_summary_routes_by_suffix(self):
        with tempfile.TemporaryDirectory() as tmp:
            txt = summary_export.save_summary(self.lines, Path(tmp) / "a.txt")
            self.assertIn("Số lượt", txt.read_text(encoding="utf-8"))
            docx = summary_export.save_summary(self.lines, Path(tmp) / "a.docx")
            self.assertTrue(zipfile.is_zipfile(docx))
            doc = summary_export.save_summary(self.lines, Path(tmp) / "a.doc")
            self.assertTrue(doc.read_text(encoding="utf-8").startswith("{\\rtf1"))

    def test_ensure_suffix_and_format_label(self):
        self.assertEqual(
            summary_export.ensure_suffix("tom-tat", "Word (*.docx)").suffix, ".docx"
        )
        self.assertEqual(
            summary_export.ensure_suffix("tom-tat", "Word (*.doc)").suffix, ".doc"
        )
        self.assertEqual(
            summary_export.ensure_suffix("tom-tat.docx", "Text (*.txt)").suffix, ".docx"
        )
        self.assertEqual(summary_export.format_for_suffix(".docx"), "Word (.docx)")
        self.assertEqual(summary_export.format_for_suffix(".txt"), "Text (.txt)")


def fake_opener_ok(url, data, headers, timeout):
    if url.endswith("/auth/key"):
        return json.dumps({"data": {"label": "test", "usage": 0}}).encode()
    payload = json.loads(data.decode("utf-8"))
    return json.dumps(
        {
            "choices": [
                {"message": {"content": "Chủ đề: chào hỏi. Nhiệm vụ: không có."}}
            ],
            "_seen_model": payload.get("model"),
        }
    ).encode()


@unittest.skipUnless(HAVE, "thiếu module summary_*")
class SummaryAiTest(unittest.TestCase):
    TURNS = [
        {"time": "10:00:00", "asr": "Hello, can you hear me?", "mt": "Xin chào, anh nghe rõ không?"}
    ]

    def test_check_key_ok(self):
        msg = summary_ai.check_openrouter_key("sk-or-v1-x", opener=fake_opener_ok)
        self.assertIn("hợp lệ", msg)
        self.assertNotIn("sk-or-v1-x", msg)

    def test_check_key_empty(self):
        with self.assertRaises(summary_ai.SummaryAiError):
            summary_ai.check_openrouter_key("  ", opener=fake_opener_ok)

    def test_check_key_http_error_hides_key(self):
        def denied(url, data, headers, timeout):
            raise urllib.error.HTTPError(url, 401, "Unauthorized", {}, None)  # type: ignore[arg-type]

        with self.assertRaises(summary_ai.SummaryAiError) as ctx:
            summary_ai.check_openrouter_key("sk-or-v1-secret", opener=denied)
        self.assertIn("401", str(ctx.exception))
        self.assertNotIn("sk-or-v1-secret", str(ctx.exception))

    def test_summarize_ok_and_prompt_contains_turns(self):
        seen = {}

        def opener(url, data, headers, timeout):
            seen["url"] = url
            seen["headers"] = headers
            seen["body"] = json.loads(data.decode("utf-8"))
            return fake_opener_ok(url, data, headers, timeout)

        text = summary_ai.summarize_with_openrouter(
            self.TURNS,
            mode_label="Dịch từ Micro",
            started_at="10:00:00",
            ended_at="10:01:00",
            api_key="sk-or-v1-x",
            opener=opener,
        )
        self.assertIn("Chủ đề", text)
        self.assertTrue(seen["url"].endswith("/chat/completions"))
        self.assertEqual(seen["headers"]["Authorization"], "Bearer sk-or-v1-x")
        user = seen["body"]["messages"][1]["content"]
        self.assertIn("Hello, can you hear me?", user)
        self.assertIn("Xin chào, anh nghe rõ không?", user)
        self.assertEqual(seen["body"]["temperature"], 0.3)

    def test_summarize_no_key(self):
        with self.assertRaises(summary_ai.SummaryAiError):
            summary_ai.summarize_with_openrouter(
                self.TURNS,
                mode_label="Dịch từ Micro",
                started_at="10:00:00",
                ended_at="10:01:00",
                api_key="",
            )

    def test_summarize_network_error(self):
        def down(url, data, headers, timeout):
            raise urllib.error.URLError("offline")

        with self.assertRaises(summary_ai.SummaryAiError) as ctx:
            summary_ai.summarize_with_openrouter(
                self.TURNS,
                mode_label="Dịch từ Micro",
                started_at="10:00:00",
                ended_at="10:01:00",
                api_key="sk-or-v1-x",
                opener=down,
            )
        self.assertIn("Không gọi được OpenRouter", str(ctx.exception))

    def test_summarize_empty_choices(self):
        def empty(url, data, headers, timeout):
            return json.dumps({"choices": []}).encode()

        with self.assertRaises(summary_ai.SummaryAiError) as ctx:
            summary_ai.summarize_with_openrouter(
                self.TURNS,
                mode_label="Dịch từ Micro",
                started_at="10:00:00",
                ended_at="10:01:00",
                api_key="sk-or-v1-x",
                opener=empty,
            )
        self.assertIn("rỗng", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
