"""Lưu tóm tắt cuộc trò chuyện ra .txt/.docx/.doc bằng thư viện chuẩn.

GUI không cần python-docx: .docx là zip chứa word/document.xml tối thiểu,
.doc là RTF đặt đuôi .doc (Word/LibreOffice mở bình thường — OLE nhị phân
thật không sinh được bằng tay). Hàm thuần (không Qt) để test trực tiếp.
"""
from __future__ import annotations

import re
import zipfile
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

# --------------------------------------------------------------------------
# .docx (zip + word/document.xml tối thiểu)
# --------------------------------------------------------------------------

_CONTENT_TYPES = (
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
    '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
    '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
    '<Default Extension="xml" ContentType="application/xml"/>'
    '<Override PartName="/word/document.xml" '
    'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
    "</Types>"
)

_RELS = (
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
    '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
    '<Relationship Id="rId1" '
    'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
    'Target="word/document.xml"/>'
    "</Relationships>"
)

_DOC_RELS = (
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
    '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
    "</Relationships>"
)


def _docx_paragraph(text: str, style: str | None = None) -> str:
    ppr = ""
    if style:
        ppr = f'<w:pPr><w:pStyle w:val="{style}"/></w:pPr>'
    return (
        f"<w:p>{ppr}"
        f'<w:r><w:t xml:space="preserve">{xml_escape(text)}</w:t></w:r>'
        "</w:p>"
    )


def build_docx_xml(lines: list[str]) -> str:
    """word/document.xml từ các dòng văn bản (dòng đầu = tiêu đề)."""
    if not lines:
        lines = ["Tóm tắt cuộc trò chuyện — LiveVoice V3"]
    body = []
    for i, line in enumerate(lines):
        if i == 0:
            body.append(_docx_paragraph(line, "Heading1"))
        elif line == "":
            body.append("<w:p/>")
        else:
            body.append(_docx_paragraph(line))
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
        "<w:body>" + "".join(body) +
        '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/>'
        '<w:pgMar w:top="1134" w:right="1134" w:bottom="1134" w:left="1134"/></w:sectPr>'
        "</w:body></w:document>"
    )


def write_docx(path: str | Path, lines: list[str]) -> Path:
    """Ghi .docx tối thiểu (zipfile) từ các dòng văn bản; trả đường dẫn đã ghi."""
    p = Path(path)
    document = build_docx_xml(lines)
    with zipfile.ZipFile(p, "w", compression=zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", _CONTENT_TYPES)
        z.writestr("_rels/.rels", _RELS)
        z.writestr("word/document.xml", document)
        z.writestr("word/_rels/document.xml.rels", _DOC_RELS)
    return p


# --------------------------------------------------------------------------
# .doc (RTF đặt đuôi .doc)
# --------------------------------------------------------------------------

def _rtf_escape(text: str) -> str:
    """Escape RTF: ký tự đặc biệt {} \\ và ký tự >127 theo dạng \\uN?"""
    out = []
    for ch in text:
        if ch == "\\":
            out.append("\\\\")
        elif ch == "{":
            out.append("\\{")
        elif ch == "}":
            out.append("\\}")
        elif ch == "\n":
            out.append("\\par ")
        elif ch == "\r":
            continue
        elif ord(ch) > 127:
            # RTF \\uN là số thứ tự Unicode có dấu; giá trị >32767 phải trừ 65536.
            code = ord(ch)
            if code > 32767:
                code -= 65536
            out.append(f"\\u{code}?")
        else:
            out.append(ch)
    return "".join(out)


def build_rtf(lines: list[str]) -> str:
    """RTF tối thiểu từ các dòng văn bản (dòng đầu = tiêu đề đậm cỡ lớn)."""
    if not lines:
        lines = ["Tóm tắt cuộc trò chuyện — LiveVoice V3"]
    parts = [r"{\rtf1\ansi\ansicpg1258\deff0{\fonttbl{\f0 Arial;}}"]
    parts.append(
        r"{\f0\fs32\b " + _rtf_escape(lines[0]) + r"\b0\fs24\par}"
    )
    for line in lines[1:]:
        if line == "":
            parts.append(r"\par ")
        else:
            parts.append(_rtf_escape(line) + r"\par ")
    parts.append("}")
    return "".join(parts)


def write_doc_rtf(path: str | Path, lines: list[str]) -> Path:
    """Ghi file RTF (đuôi .doc) từ các dòng văn bản; trả đường dẫn đã ghi."""
    p = Path(path)
    p.write_text(build_rtf(lines), encoding="utf-8")
    return p


# --------------------------------------------------------------------------
# Lưu theo đuôi file
# --------------------------------------------------------------------------

def save_summary(lines: list[str], path: str | Path) -> Path:
    """Lưu tóm tắt theo đuôi .txt/.docx/.doc; đuôi khác coi như .txt."""
    p = Path(path)
    suffix = p.suffix.casefold()
    if suffix == ".docx":
        return write_docx(p, lines)
    if suffix == ".doc":
        return write_doc_rtf(p, lines)
    p.write_text("\n".join(lines), encoding="utf-8")
    return p


SUMMARY_FILTER = "Text (*.txt);;Word (*.docx);;Word (*.doc)"


def format_for_suffix(suffix: str) -> str:
    """Đuôi file được chọn trong hộp thoại lưu → nhãn định dạng tiếng Việt."""
    s = (suffix or "").casefold()
    if s == ".docx":
        return "Word (.docx)"
    if s == ".doc":
        return "Word (.doc)"
    return "Text (.txt)"


def ensure_suffix(path: str | Path, fmt_filter: str) -> Path:
    """Bảo đảm đường dẫn có đuôi đúng định dạng người dùng đã chọn trong dialog.

    Người dùng có thể gõ tên không đuôi; dựa vào filter đã chọn để thêm đuôi.
    """
    p = Path(path)
    if p.suffix.casefold() in (".txt", ".docx", ".doc"):
        return p
    f = fmt_filter or ""
    if "*.docx" in f:
        return p.with_suffix(".docx")
    if "*.doc" in f:
        return p.with_suffix(".doc")
    return p.with_suffix(".txt")


def split_lines(text: str) -> list[str]:
    return re.split(r"\r\n|\r|\n", text)
