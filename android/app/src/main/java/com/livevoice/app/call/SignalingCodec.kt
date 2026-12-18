package com.livevoice.app.call

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Mã hoá / giải mã SDP để **trao đổi thủ công** — không cần server signaling.
 *
 * Luồng dùng: người gọi bấm "Tạo lời mời" → app lấy `localDescription.sdp`, gọi
 * [encodeOfferChecked] (có số đo + cảnh báo — xem mục "Ngưỡng phải có tác dụng") và hiện chuỗi
 * (kèm QR) để gửi qua Zalo/SMS. Người nhận dán chuỗi vào app,
 * gọi [decodeOffer] rồi đưa kết quả cho `setRemoteDescription`; sau đó tạo answer và gửi
 * ngược lại bằng [encodeAnswerChecked]/[decodeAnswer].
 *
 * Vì sao nén: SDP audio một chiều của libwebrtc dài 1,2–2,6 KB, dán vào chat thì bị xuống
 * dòng, bị cắt, hoặc người nhận copy thiếu. Gzip + base64url đưa một offer thật (có cả ICE
 * candidate) xuống **~1,0–1,4 nghìn ký tự** (bảng đo bên dưới) — vừa một tin nhắn, vừa đủ nhỏ
 * để in QR.
 *
 * Vì sao base64**url** và bỏ `=`: chuỗi chỉ còn `A-Z a-z 0-9 - _` nên không bị chat app nào
 * đổi ký tự, không bị coi là link, và dán vào QR/URL đều an toàn.
 *
 * ## Ngưỡng độ dài: số đo, không phải ước lượng
 *
 * Ngưỡng cũ (1.200) là con số **ước lượng** và sai: offer thật trên Redmi K70 (self-test
 * `LV-SELFTEST`, task t8) mã hoá còn 1.236 ký tự, nên mọi offer thật đều bị báo "vượt
 * ngưỡng". Một cảnh báo luôn bật thì người dùng sẽ học cách bỏ qua nó.
 *
 * Bảng dưới đây do [SignalingCodecTest.do_dai_theo_cau_hinh_candidate] in ra (nằm trong
 * `system-out` của báo cáo test, không chép tay), trên SDP audio đầy đủ với candidate đúng
 * hình dạng `org.webrtc` sinh ra (có `ufrag`, `network-id`, `network-cost`, `tcptype`, tên
 * mDNS `.local`):
 *
 * | Cấu hình candidate        | SDP thô | Sau mã hoá |
 * |---------------------------|--------:|-----------:|
 * | không candidate (trickle) |   1.370 |        923 |
 * | chỉ host IPv4             |   1.492 |      1.031 |
 * | host + srflx (STUN)       |   1.645 |      1.087 |
 * | host + srflx + relay      |   1.797 |      1.140 |
 * | thêm IPv6 (6 candidate)   |   2.305 |      1.259 |
 * | thực tế: +TCP +mDNS (8)   |   2.590 |      1.356 |
 * | 40 relay (bất thường)     |   7.472 |      1.790 |
 *
 * Máy thật (Redmi K70, t8): offer 1.191 ký tự, sau khi ghép candidate 1.980 ký tự → **1.236**
 * ký tự; answer 1.627 → 1.086. Hai phép đo khớp nhau: cấu hình candidate thực tế rơi vào
 * 1,24–1,36 nghìn ký tự, chứ không phải 1,07 nghìn như fixture 2 candidate của test cũ.
 *
 * **Quyết định: chọn cách (a)** — nâng [MAX_RECOMMENDED_CHARS] lên 1.600 và **giữ nguyên định
 * dạng dây**. Lý do:
 * - Trần thực tế đo được (1.356) vẫn dưới 1.600, và 1.600 vẫn dưới trần byte của QR phiên bản
 *   40 mức sửa lỗi Q (1.663 byte; mỗi ký tự base64url là 1 byte ASCII) nên QR vẫn in và quét
 *   được trên điện thoại.
 * - Cách (b) tách candidate ra khỏi SDP cần giao thức hai bước, và bản build đã phát cho người
 *   dùng sẽ không đọc được chuỗi mới — đổi định dạng dây là cái giá không đáng cho vài trăm
 *   byte.
 * - Cách (c) giới hạn số candidate có thể bỏ mất đúng cái relay duy nhất đi qua được NAT chặn,
 *   tức là đánh đổi khả năng kết nối lấy vài trăm byte.
 * - Đánh đổi của (a): chuỗi dài hơn ~30% so với ngưỡng 1.200 cũ nên QR dày hơn một chút; đổi
 *   lại không phải sửa giao thức và không mất candidate nào.
 *
 * ## Ngưỡng phải có tác dụng, không được im lặng
 *
 * UI **phải** dùng [encodeOfferChecked] / [encodeAnswerChecked] (trả [Encoded]) thay vì bản
 * trả `String`: [Encoded.size] cho độ dài, [Size.fitsChatMessage] và [Size.overflow] cho biết
 * có vượt ngưỡng hay không, và [Encoded.warning] là câu cảnh báo sẵn để hiện cho người dùng
 * ("gửi bằng QR thay vì dán vào chat"). Bản trả `String` ([encodeOffer]) chỉ còn là đường
 * tương thích — nó **không** báo gì khi chuỗi vượt ngưỡng.
 *
 * Quyết định về ICE candidate (ghi theo yêu cầu của task):
 * - Định dạng trên dây **chỉ có một chuỗi SDP**, không có mảng candidate riêng.
 * - Trên Android, `localDescription.sdp` sau khi `onIceGatheringChange(COMPLETE)` **đã chứa**
 *   các dòng `a=candidate:`; nên đường đi thường chỉ cần `encodeOfferChecked(sdp)`.
 * - Tham số `iceCandidates` tồn tại cho trường hợp trickle: candidate về qua `onIceCandidate`
 *   trước khi gathering xong. Chúng được **ghép thẳng vào SDP** ([mergeCandidates]) trước khi
 *   nén, nên bên nhận luôn chỉ phải xử lý một SDP tự chứa — không cần API ghép riêng, không
 *   có nguy cơ mất candidate do quên gọi.
 * - TODO(khi làm UI): chỉ hiện nút "Tạo lời mời" sau khi gathering COMPLETE để không phải
 *   chờ thêm một vòng gửi candidate.
 *
 * Lớp này **không import gì của Android** (chỉ `java.*`) để chạy được unit test trên JVM.
 * `java.util.Base64` cần API 26 — đúng bằng `minSdk` của app.
 */
object SignalingCodec {

    /** Tiền tố để người dùng nhận ra chuỗi của LiveVoice và để từ chối sớm chuỗi lạ. */
    const val PREFIX = "LV1."

    /**
     * Trần ký tự chấp nhận khi giải mã. Rộng hơn [MAX_RECOMMENDED_CHARS] để vẫn đọc được SDP
     * dài bất thường, nhưng đủ nhỏ để một chuỗi rác khổng lồ không tốn công xử lý.
     */
    const val MAX_ENCODED_CHARS = 8_192

    /**
     * Ngưỡng "một tin nhắn / một QR còn dễ gửi". Đo được (xem bảng ở đầu file): offer thực tế
     * nhất là 1.356 ký tự, máy thật 1.236; ngưỡng đặt trên trần đó ~18% để không cảnh báo oan,
     * nhưng vẫn dưới trần byte của QR v40 mức sửa lỗi Q (1.663) để QR còn quét được.
     *
     * Vượt ngưỡng **không** phải lỗi: chuỗi vẫn hợp lệ và vẫn giải mã được. Nó chỉ là tín hiệu
     * để UI khuyên người dùng gửi bằng QR ([Encoded.warning]).
     */
    const val MAX_RECOMMENDED_CHARS = 1_600

    /** SDP sau khi giải nén không được vượt quá ngưỡng này (chặn bom nén). */
    private const val MAX_SDP_BYTES = 64 * 1024

    private const val MAGIC_0 = 0x4C // 'L'
    private const val MAGIC_1 = 0x56 // 'V'
    private const val FORMAT_VERSION = 1

    /** Loại thông điệp. Mã nằm trong payload đã nén, không nằm trong tiền tố. */
    enum class Kind(internal val tag: Int) {
        OFFER(0x4F), // 'O'
        ANSWER(0x41), // 'A'
    }

    /** Kết quả giải mã: loại + SDP đã chuẩn hoá (CRLF, tự chứa candidate). */
    data class Message(val kind: Kind, val sdp: String)

    /**
     * Số đo độ dài của một chuỗi đã mã hoá, để UI quyết định cách gửi.
     *
     * [chars] là độ dài đúng của chuỗi người dùng sẽ dán/in — không cắt khoảng trắng, vì đây là
     * chuỗi do codec tạo ra.
     */
    data class Size(val chars: Int, val limit: Int) {

        /** `true` nếu chuỗi nằm trong ngưỡng [limit]. */
        val fitsChatMessage: Boolean get() = chars <= limit

        /** Số ký tự vượt ngưỡng; `0` khi vừa. Dùng để nói rõ "dài hơn bao nhiêu". */
        val overflow: Int get() = (chars - limit).coerceAtLeast(0)
    }

    /**
     * Kết quả mã hoá kèm số đo — thứ UI phải dùng thay cho [encodeOffer] (xem ghi chú đầu file).
     *
     * Có [warning] để không thể "quên" cảnh báo: UI chỉ cần hiện nó khi khác `null`.
     */
    data class Encoded(val kind: Kind, val text: String, val size: Size) {

        val fitsChatMessage: Boolean get() = size.fitsChatMessage

        /** Câu cảnh báo sẵn cho UI, `null` khi chuỗi vừa ngưỡng. */
        val warning: String?
            get() = if (fitsChatMessage) {
                null
            } else {
                "Chuỗi dài ${size.chars} ký tự, vượt ngưỡng ${size.limit} " +
                    "(${size.overflow} ký tự). Hãy gửi bằng QR thay vì dán vào chat."
            }
    }

    // ---------------------------------------------------------------- encode

    /**
     * Mã hoá offer và trả kèm số đo. **Đây là API UI nên dùng.**
     *
     * [iceCandidates] xem ghi chú đầu file; để trống nếu SDP đã có candidate.
     */
    fun encodeOfferChecked(sdp: String, iceCandidates: List<String> = emptyList()): Encoded =
        encodeChecked(Kind.OFFER, sdp, iceCandidates)

    /** Mã hoá answer và trả kèm số đo. */
    fun encodeAnswerChecked(sdp: String, iceCandidates: List<String> = emptyList()): Encoded =
        encodeChecked(Kind.ANSWER, sdp, iceCandidates)

    /** Mã hoá một thông điệp bất kỳ và trả kèm số đo. */
    fun encodeChecked(
        kind: Kind,
        sdp: String,
        iceCandidates: List<String> = emptyList(),
    ): Encoded {
        val text = encode(kind, sdp, iceCandidates)
        return Encoded(kind, text, measure(text))
    }

    /** Đo một chuỗi đã mã hoá (kể cả chuỗi cũ người dùng dán lại). Không ném. */
    fun measure(text: String): Size = Size(chars = text.length, limit = MAX_RECOMMENDED_CHARS)

    /**
     * Mã hoá offer, chỉ trả chuỗi — đường **tương thích**, không cảnh báo khi vượt ngưỡng.
     * Code mới dùng [encodeOfferChecked].
     */
    fun encodeOffer(sdp: String, iceCandidates: List<String> = emptyList()): String =
        encode(Kind.OFFER, sdp, iceCandidates)

    /** Mã hoá answer, chỉ trả chuỗi — xem [encodeOffer]. */
    fun encodeAnswer(sdp: String, iceCandidates: List<String> = emptyList()): String =
        encode(Kind.ANSWER, sdp, iceCandidates)

    /**
     * Mã hoá một SDP thành chuỗi ngắn.
     *
     * Ném [IllegalArgumentException] khi đầu vào rỗng hoặc không phải SDP — đây là lỗi lập
     * trình (lấy nhầm `localDescription` null), không phải dữ liệu người dùng, nên phải ồn ào
     * thay vì trả về chuỗi rỗng rồi để bên nhận thất bại khó hiểu.
     */
    fun encode(kind: Kind, sdp: String, iceCandidates: List<String> = emptyList()): String {
        require(sdp.isNotBlank()) { "SDP rỗng: chưa có localDescription để gửi" }
        val merged = mergeCandidates(sdp, iceCandidates)
        require(looksLikeSdp(merged)) { "Chuỗi không phải SDP (thiếu 'v=0' hoặc 'm=')" }

        val body = merged.toByteArray(Charsets.UTF_8)
        require(body.size <= MAX_SDP_BYTES) { "SDP quá lớn: ${body.size} byte" }

        val payload = ByteArray(4 + body.size)
        payload[0] = MAGIC_0.toByte()
        payload[1] = MAGIC_1.toByte()
        payload[2] = FORMAT_VERSION.toByte()
        payload[3] = kind.tag.toByte()
        body.copyInto(payload, destinationOffset = 4)

        val packed = gzip(payload)
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(packed)
    }

    // ---------------------------------------------------------------- decode

    /**
     * Giải mã **chỉ** offer. Trả `null` nếu chuỗi hỏng **hoặc** là answer: dán nhầm loại thì
     * báo sai định dạng còn hơn đưa một answer vào `setRemoteDescription` như offer.
     */
    fun decodeOffer(text: String?): String? =
        decode(text)?.takeIf { it.kind == Kind.OFFER }?.sdp

    /** Giải mã **chỉ** answer. */
    fun decodeAnswer(text: String?): String? =
        decode(text)?.takeIf { it.kind == Kind.ANSWER }?.sdp

    /**
     * Giải mã chuỗi người dùng dán vào.
     *
     * Không bao giờ ném: mọi lỗi (rỗng, rác, base64 hỏng, gzip hỏng, cắt cụt, sai phiên bản)
     * đều trả `null` để UI hiện "chuỗi không hợp lệ" thay vì crash.
     *
     * Khoảng trắng và ký tự vô hình được bỏ trước khi giải mã vì chat app hay tự xuống dòng
     * hoặc chèn zero-width space khi copy.
     */
    fun decode(text: String?): Message? {
        if (text == null) return null

        val compact = text.filterNot { it.isWhitespace() || it == '\u200B' || it == '\uFEFF' }
        if (compact.isEmpty() || compact.length > MAX_ENCODED_CHARS) return null

        // Tiền tố là tuỳ chọn khi đọc: người dùng có thể copy thiếu, và chuỗi không tiền tố
        // vẫn được kiểm bằng magic + CRC32 của gzip.
        val body = if (compact.startsWith(PREFIX, ignoreCase = true)) {
            compact.substring(PREFIX.length)
        } else {
            compact
        }
        if (body.isEmpty()) return null

        val packed = base64UrlDecode(body) ?: return null
        val payload = gunzip(packed, MAX_SDP_BYTES + 4) ?: return null

        if (payload.size < 4) return null
        if (payload[0] != MAGIC_0.toByte() || payload[1] != MAGIC_1.toByte()) return null
        if (payload[2] != FORMAT_VERSION.toByte()) return null
        val kind = Kind.values().firstOrNull { it.tag == (payload[3].toInt() and 0xFF) } ?: return null

        val sdp = decodeUtf8(payload, 4, payload.size - 4) ?: return null
        if (!looksLikeSdp(sdp)) return null

        return Message(kind, sdp)
    }

    /**
     * `true` nếu chuỗi vừa ngưỡng (xem [MAX_RECOMMENDED_CHARS]).
     *
     * Giữ lại cho code đang dùng (self-test log `fits1200`), nhưng chỉ trả một boolean nên dễ bị
     * bỏ qua; UI nên dùng [encodeOfferChecked] để có số đo và câu cảnh báo.
     */
    fun fitsChatMessage(encoded: String): Boolean = measure(encoded).fitsChatMessage

    // ------------------------------------------------------- ICE candidates

    /**
     * Ghép các dòng ICE candidate vào SDP, bỏ dòng trùng, chèn trước `a=end-of-candidates`
     * (nếu có) để giữ đúng thứ tự SDP.
     *
     * Nhận cả dạng `candidate:...` (đúng như `IceCandidate.sdp` của Android trả về) lẫn
     * `a=candidate:...`. Dòng không phải candidate thì ném [IllegalArgumentException]: bỏ im
     * lặng một candidate sẽ làm cuộc gọi không kết nối được mà không có dấu vết nào để tìm.
     *
     * Kết quả luôn ở dạng CRLF (xem [normalizeSdp]); gọi nhiều lần là idempotent.
     */
    fun mergeCandidates(sdp: String, iceCandidates: List<String>): String {
        val normalized = normalizeSdp(sdp)
        if (iceCandidates.isEmpty()) return normalized

        val lines = normalized.removeSuffix("\r\n").split("\r\n").toMutableList()
        val present = lines.filter { it.startsWith("a=candidate:") }.toHashSet()
        val extra = ArrayList<String>(iceCandidates.size)

        for (raw in iceCandidates) {
            if (raw.isBlank()) continue
            val line = candidateLine(raw)
                ?: throw IllegalArgumentException("Không phải dòng ICE candidate: $raw")
            // `present.add` trả false khi đã có -> vừa khử trùng trong SDP, vừa khử trùng
            // giữa các phần tử của danh sách truyền vào.
            if (present.add(line)) extra += line
        }
        if (extra.isEmpty()) return normalized

        val endOfCandidates = lines.indexOfLast { it == "a=end-of-candidates" }
        val insertAt = if (endOfCandidates >= 0) endOfCandidates else lines.size
        lines.addAll(insertAt, extra)
        return lines.joinToString("\r\n") + "\r\n"
    }

    // ------------------------------------------------------------- nội bộ

    /**
     * Chuẩn hoá SDP: CRLF, bỏ BOM và dòng trống ở hai đầu.
     *
     * libwebrtc (`SdpParser`) **bắt buộc** kết thúc dòng bằng `\r\n`; SDP có `\n` trần sẽ bị
     * từ chối với lỗi khó hiểu ở `setRemoteDescription`. Vì vậy chuẩn hoá ngay ở đây thay vì
     * tin vào nguồn tạo SDP.
     */
    internal fun normalizeSdp(sdp: String): String {
        var s = sdp.replace("\r\n", "\n").replace('\r', '\n')
        s = s.removePrefix("\uFEFF")
        s = s.trim('\n')
        return s.replace("\n", "\r\n") + "\r\n"
    }

    private fun candidateLine(raw: String): String? {
        val t = raw.trim()
        return when {
            t.startsWith("a=candidate:") -> t
            t.startsWith("candidate:") -> "a=$t"
            else -> null
        }
    }

    private fun looksLikeSdp(sdp: String): Boolean {
        val t = sdp.trimStart('\uFEFF', '\r', '\n', ' ', '\t')
        return t.startsWith("v=0") && (t.contains("\r\nm=") || t.contains("\nm="))
    }

    /**
     * Gzip mức mặc định (6). Đã đo trên offer tham chiếu: mức 9 cho 799 byte, mức 6 cho 794
     * byte — nén tối đa không giúp gì ở kích thước này mà còn chậm hơn.
     */
    private fun gzip(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size / 2 + 64)
        GZIPOutputStream(out).use { it.write(payload) }
        return out.toByteArray()
    }

    /** Giải nén có trần kích thước; trả `null` khi hỏng, cắt cụt, hay vượt [limit]. */
    private fun gunzip(data: ByteArray, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(limit, data.size * 6 + 64))
        return try {
            GZIPInputStream(ByteArrayInputStream(data)).use { input ->
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > limit) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (e: IOException) {
            // Gồm: header hỏng (ZipException), thiếu trailer vì chuỗi bị cắt (EOFException),
            // và CRC32/ISIZE không khớp vì chuỗi bị sửa (ZipException).
            null
        }
    }

    private fun base64UrlDecode(body: String): ByteArray? {
        val trimmed = body.trimEnd('=')
        if (trimmed.length % 4 == 1) return null // không thể là base64 hợp lệ
        val padded = trimmed + "=".repeat((4 - trimmed.length % 4) % 4)
        return try {
            Base64.getUrlDecoder().decode(padded)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun decodeUtf8(bytes: ByteArray, offset: Int, length: Int): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()
    } catch (e: CharacterCodingException) {
        null
    }
}
