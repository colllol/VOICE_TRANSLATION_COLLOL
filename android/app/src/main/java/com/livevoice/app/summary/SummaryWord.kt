package com.livevoice.app.summary

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object SummaryWord {
    const val MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    fun create(text: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun part(name: String, xml: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(xml.toByteArray())
                zip.closeEntry()
            }
            part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Override PartName="/word/document.xml" ContentType="$MIME.main+xml"/></Types>""")
            part("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""")
            val body = text.lineSequence().joinToString("") { line ->
                val safe = line.filter { it == '\t' || it in ' '..'\uFFFD' }
                    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                """<w:p><w:r><w:t xml:space="preserve">$safe</w:t></w:r></w:p>"""
            }
            part("word/document.xml", """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                <w:p><w:r><w:rPr><w:b/><w:color w:val="115E59"/><w:sz w:val="32"/></w:rPr><w:t>LiveVoice · Tóm tắt hội thoại</w:t></w:r></w:p>$body</w:body></w:document>""")
        }
        return output.toByteArray()
    }
}
