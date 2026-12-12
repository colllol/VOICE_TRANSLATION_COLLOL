package com.livevoice.app.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [SignalingCodec] — kênh trao đổi SDP thủ công (copy qua Zalo/SMS hoặc QR).
 *
 * Vì sao test trên JVM là đủ: codec chỉ là biến đổi chuỗi/byte, không chạm Android. Ba thứ
 * phải giữ bằng test: (1) roundtrip không làm sai SDP, (2) chuỗi rác/cắt cụt trả `null` chứ
 * không ném, (3) chuỗi sau mã hoá vẫn vừa một tin nhắn chat.
 */
class SignalingCodecTest {

    /** Ghép các dòng SDP bằng CRLF — đúng như `localDescription.sdp` của libwebrtc. */
    private fun crlf(text: String): String = text.trimIndent().replace("\n", "\r\n") + "\r\n"

    /**
     * Offer thật của Chrome cho audio một chiều, đã gathering xong (có `a=candidate:` và
     * `a=end-of-candidates`). Đây là kích thước thực tế phải nén, không phải SDP tí hon.
     */
    private val offerSdp = crlf(
        """
        v=0
        o=- 4611731400430051336 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        a=group:BUNDLE 0
        a=extmap-allow-mixed
        a=msid-semantic: WMS 7f3c1a2e-9b44-4c1d-8f2a-11c2d3e4f501
        m=audio 9 UDP/TLS/RTP/SAVPF 111 63 9 0 8 13 110 126
        c=IN IP4 0.0.0.0
        a=rtcp:9 IN IP4 0.0.0.0
        a=ice-ufrag:4ZcD
        a=ice-pwd:2/1muCWoOi3uLifh0NuRHlZw
        a=ice-options:trickle
        a=fingerprint:sha-256 3A:5B:7C:9D:1E:2F:40:51:62:73:84:95:A6:B7:C8:D9:EA:FB:0C:1D:2E:3F:40:51:62:73:84:95:A6:B7:C8
        a=setup:actpass
        a=mid:0
        a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level
        a=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time
        a=extmap:3 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01
        a=sendrecv
        a=msid:7f3c1a2e-9b44-4c1d-8f2a-11c2d3e4f501 8a9b0c1d-2e3f-4a5b-6c7d-8e9f0a1b2c3d
        a=rtcp-mux
        a=rtcp-rsize
        a=rtpmap:111 opus/48000/2
        a=rtcp-fb:111 transport-cc
        a=fmtp:111 minptime=10;useinbandfec=1
        a=rtpmap:63 red/48000/2
        a=fmtp:63 111/111
        a=rtpmap:9 G722/8000
        a=rtpmap:0 PCMU/8000
        a=rtpmap:8 PCMA/8000
        a=rtpmap:13 CN/8000
        a=rtpmap:110 telephone-event/48000
        a=rtpmap:126 telephone-event/8000
        a=ssrc:1364879823 cname:hK3vN2pQ8xY1zW4t
        a=ssrc:1364879823 msid:7f3c1a2e-9b44-4c1d-8f2a-11c2d3e4f501 8a9b0c1d-2e3f-4a5b-6c7d-8e9f0a1b2c3d
        a=ssrc:1364879823 mslabel:7f3c1a2e-9b44-4c1d-8f2a-11c2d3e4f501
        a=ssrc:1364879823 label:8a9b0c1d-2e3f-4a5b-6c7d-8e9f0a1b2c3d
        a=candidate:842163049 1 udp 1677729535 203.0.113.42 51234 typ srflx raddr 192.168.1.10 rport 51234 generation 0 network-cost 999
        a=candidate:1510613869 1 udp 2122260223 192.168.1.10 51234 typ host generation 0 network-cost 999
        a=end-of-candidates
        """
    )

    /** Answer của bên nhận: cùng khung, `a=setup:active`, ufrag/pwd/fingerprint khác. */
    private val answerSdp = crlf(
        """
        v=0
        o=- 7794183022110932441 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        a=group:BUNDLE 0
        a=extmap-allow-mixed
        a=msid-semantic: WMS 1c2d3e4f-5a6b-4c7d-8e9f-0a1b2c3d4e5f
        m=audio 9 UDP/TLS/RTP/SAVPF 111 63 9 0 8 13 110 126
        c=IN IP4 0.0.0.0
        a=rtcp:9 IN IP4 0.0.0.0
        a=ice-ufrag:Qm7P
        a=ice-pwd:9xT2bLcVdE4fGhIjK1mNoPqR
        a=ice-options:trickle
        a=fingerprint:sha-256 11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00
        a=setup:active
        a=mid:0
        a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level
        a=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time
        a=extmap:3 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01
        a=sendrecv
        a=msid:1c2d3e4f-5a6b-4c7d-8e9f-0a1b2c3d4e5f 2b3c4d5e-6f70-4819-a2b3-c4d5e6f70819
        a=rtcp-mux
        a=rtcp-rsize
        a=rtpmap:111 opus/48000/2
        a=rtcp-fb:111 transport-cc
        a=fmtp:111 minptime=10;useinbandfec=1
        a=rtpmap:63 red/48000/2
        a=fmtp:63 111/111
        a=rtpmap:9 G722/8000
        a=rtpmap:0 PCMU/8000
        a=rtpmap:8 PCMA/8000
        a=rtpmap:13 CN/8000
        a=rtpmap:110 telephone-event/48000
        a=rtpmap:126 telephone-event/8000
        a=ssrc:2088513125 cname:aB4cD5eF6gH7iJ8k
        a=ssrc:2088513125 msid:1c2d3e4f-5a6b-4c7d-8e9f-0a1b2c3d4e5f 2b3c4d5e-6f70-4819-a2b3-c4d5e6f70819
        a=candidate:1908192364 1 udp 2122260223 10.0.0.7 60112 typ host generation 0 network-cost 999
        a=end-of-candidates
        """
    )

    /** Cùng offer nhưng chưa có candidate — trạng thái trickle trước khi gathering xong. */
    private val trickleOfferSdp = offerSdp
        .lines()
        .filterNot { it.startsWith("a=candidate:") || it == "a=end-of-candidates" || it.isEmpty() }
        .joinToString("\r\n") + "\r\n"

    private val hostCandidate =
        "candidate:1510613869 1 udp 2122260223 192.168.1.10 51234 typ host generation 0 network-cost 999"
    private val srflxCandidate =
        "a=candidate:842163049 1 udp 1677729535 203.0.113.42 51234 typ srflx raddr 192.168.1.10 rport 51234 generation 0 network-cost 999"

    // ------------------------------------------------ candidate "như máy thật"
    //
    // org.webrtc không sinh dòng candidate ngắn như fixture ở trên: nó thêm `ufrag`,
    // `network-id`, `network-cost`, đôi khi cả `tcptype` và tên mDNS `.local` cho host
    // candidate. Đo bằng dòng ngắn sẽ ra số nhỏ hơn thực tế, nên các case đo dưới đây dùng
    // đúng hình dạng đó.

    /** Một dòng `a=candidate:` đúng như libwebrtc in ra trong `localDescription.sdp`. */
    private fun candidate(
        id: Long,
        proto: String,
        priority: Long,
        ip: String,
        port: Int,
        type: String,
        raddr: String? = null,
        rport: Int? = null,
        tcptype: String? = null,
        networkId: Int = 1,
    ): String = buildString {
        append("a=candidate:$id 1 $proto $priority $ip $port typ $type")
        if (raddr != null && rport != null) append(" raddr $raddr rport $rport")
        if (tcptype != null) append(" tcptype $tcptype")
        append(" generation 0 ufrag 4ZcD network-id $networkId network-cost 10")
    }

    private val candHost = candidate(1510613869, "udp", 2122260223, "192.168.1.10", 51234, "host")
    private val candHostMdns = candidate(
        1467250027, "udp", 2122260223,
        "8f2a3b1c-4d5e-4f6a-9b8c-1d2e3f4a5b6c.local", 51234, "host",
    )
    private val candHostTcp = candidate(
        3255617281, "tcp", 1518280447, "192.168.1.10", 9, "host", tcptype = "active",
    )
    private val candSrflx =
        candidate(842163049, "udp", 1677729535, "203.0.113.42", 51234, "srflx", "192.168.1.10", 51234)
    private val candRelay =
        candidate(2543431378, "udp", 41885439, "198.51.100.7", 49152, "relay", "203.0.113.42", 51234)
    private val candHostV6 =
        candidate(3085643721, "udp", 2122194687, "2001:db8:85a3::8a2e:370:7334", 51235, "host", networkId = 2)
    private val candSrflxV6 =
        candidate(1293820114, "udp", 1677729535, "2001:db8:85a3::8a2e:370:7335", 51235, "srflx", "2001:db8:85a3::8a2e:370:7334", 51235, networkId = 2)
    private val candRelayV6 =
        candidate(3762018555, "udp", 41885439, "2001:db8:85a3::8a2e:370:7336", 49153, "relay", "2001:db8:85a3::8a2e:370:7335", 51235, networkId = 2)

    /** SDP + danh sách candidate, đúng đường đi `encodeOffer(sdp, candidates)`. */
    private fun withCandidates(vararg candidates: String): String =
        SignalingCodec.mergeCandidates(trickleOfferSdp, candidates.toList())

    /**
     * Cấu hình bất thường: nhiều TURN relay (Wi-Fi + 4G + VPN + TURN nhiều region). Dùng để
     * kiểm tra hành vi **khi vượt ngưỡng**, không phải cấu hình phổ biến.
     */
    private fun manyRelayCandidates(count: Int): List<String> = (0 until count).map { i ->
        candidate(
            2_000_000_000L + i, "udp", 41885439, "198.51.100.${i + 1}", 49152 + i,
            "relay", "203.0.113.${i + 1}", 51234 + i,
        )
    }

    private fun countOf(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    // ------------------------------------------------------------- roundtrip

    @Test
    fun offer_roundtrip_giu_nguyen_sdp() {
        val encoded = SignalingCodec.encodeOffer(offerSdp)
        val decoded = SignalingCodec.decodeOffer(encoded)

        assertNotNull("decodeOffer phải đọc lại được chuỗi do encodeOffer tạo ra", decoded)
        assertEquals("SDP phải quay về nguyên văn (đã chuẩn hoá CRLF)", offerSdp, decoded)
        assertEquals(offerSdp.length, decoded!!.length)
    }

    @Test
    fun answer_roundtrip_giu_nguyen_sdp() {
        val encoded = SignalingCodec.encodeAnswer(answerSdp)
        val decoded = SignalingCodec.decodeAnswer(encoded)

        assertNotNull("decodeAnswer phải đọc lại được chuỗi do encodeAnswer tạo ra", decoded)
        assertEquals(answerSdp, decoded)
    }

    @Test
    fun decode_offer_tu_choi_answer_va_nguoc_lai() {
        // Dán nhầm loại phải trả null: đưa answer vào setRemoteDescription như offer sẽ hỏng
        // ở tầng webrtc với lỗi khó đọc, nên chặn ngay ở codec.
        assertNull(SignalingCodec.decodeOffer(SignalingCodec.encodeAnswer(answerSdp)))
        assertNull(SignalingCodec.decodeAnswer(SignalingCodec.encodeOffer(offerSdp)))

        // Nhưng decode() tổng quát vẫn đọc được và nói đúng loại.
        assertEquals(SignalingCodec.Kind.ANSWER, SignalingCodec.decode(SignalingCodec.encodeAnswer(answerSdp))?.kind)
        assertEquals(SignalingCodec.Kind.OFFER, SignalingCodec.decode(SignalingCodec.encodeOffer(offerSdp))?.kind)
    }

    // -------------------------------------------------------------- dữ liệu rác

    @Test
    fun chuoi_rac_tra_ve_null() {
        val garbage = listOf(
            "",
            "   ",
            "\n\t \r\n",
            "hello",
            "LV1.",
            "LV1.!!!!",
            "LV1.abc", // base64url hợp lệ nhưng không phải gzip
            "AAAA", // 3 byte 0x00 — không có header gzip
            "aGVsbG8gdGhlIGdpb2k=", // "hello the gioi" base64 thường, không phải payload của codec
            "x".repeat(SignalingCodec.MAX_ENCODED_CHARS + 1), // vượt trần ký tự
        )
        for (text in garbage) {
            assertNull("Phải trả null cho chuỗi rác: '${text.take(24)}'", SignalingCodec.decode(text))
            assertNull(SignalingCodec.decodeOffer(text))
            assertNull(SignalingCodec.decodeAnswer(text))
        }
        assertNull("null đầu vào cũng phải trả null, không ném", SignalingCodec.decode(null))
    }

    @Test
    fun chuoi_bi_cat_tra_ve_null() {
        val encoded = SignalingCodec.encodeOffer(offerSdp)
        val cuts = listOf(
            0, 1, 2, 3, 4, 5, 8, 16, 32, 64,
            encoded.length / 4,
            encoded.length / 2,
            encoded.length - 12,
            encoded.length - 8,
            encoded.length - 4,
            encoded.length - 1,
        ).filter { it in 0 until encoded.length }

        for (cut in cuts) {
            val truncated = encoded.substring(0, cut)
            assertNull(
                "Chuỗi cắt còn $cut/${encoded.length} ký tự phải trả null",
                SignalingCodec.decode(truncated)
            )
        }
    }

    // ---------------------------------------------------------------- độ dài

    @Test
    fun do_dai_sau_ma_hoa_nam_trong_gioi_han() {
        val encoded = SignalingCodec.encodeOffer(offerSdp)

        assertTrue("Phải có tiền tố nhận dạng", encoded.startsWith(SignalingCodec.PREFIX))
        // In ra để log của CI giữ lại bằng chứng về độ dài thật, không chỉ "test xanh".
        println(
            "SignalingCodec: offer ${offerSdp.length} ký tự -> ${encoded.length} ký tự; " +
                "answer ${answerSdp.length} -> ${SignalingCodec.encodeAnswer(answerSdp).length}"
        )
        assertTrue(
            "Offer thật (${offerSdp.length} ký tự) nén còn ${encoded.length} ký tự — " +
                "phải <= ${SignalingCodec.MAX_RECOMMENDED_CHARS} để còn dễ gửi; " +
                "ca nhiều candidate nhất được đo riêng ở do_dai_theo_cau_hinh_candidate",
            encoded.length <= SignalingCodec.MAX_RECOMMENDED_CHARS
        )
        // Nén thật sự có tác dụng: chuỗi cuối phải ngắn hơn SDP gốc, không phải chỉ đổi định dạng.
        assertTrue(
            "Mã hoá phải ngắn hơn SDP gốc (${encoded.length} so ${offerSdp.length} ký tự)",
            encoded.length < offerSdp.length
        )
        assertTrue(SignalingCodec.fitsChatMessage(encoded))

        // Answer cũng phải nằm trong cùng ngưỡng.
        val encodedAnswer = SignalingCodec.encodeAnswer(answerSdp)
        assertTrue(
            "Answer nén còn ${encodedAnswer.length} ký tự",
            encodedAnswer.length <= SignalingCodec.MAX_RECOMMENDED_CHARS
        )

        // Không có ký tự nào ngoài bảng base64url + dấu chấm tiền tố: an toàn khi dán vào
        // chat, QR hay URL.
        val body = encoded.removePrefix(SignalingCodec.PREFIX)
        assertTrue(
            "Chuỗi mã hoá chỉ được chứa [A-Za-z0-9_-]: $body",
            body.all { (it.isLetterOrDigit() && it.code < 128) || it == '-' || it == '_' }
        )
    }

    @Test
    fun do_dai_theo_cau_hinh_candidate() {
        // Bảng số trong KDoc của SignalingCodec được sinh từ đây — không chép tay, để lần sau
        // ai đổi fixture thì con số trong tài liệu cũng đổi theo.
        val cases = listOf(
            "không candidate (trickle)" to withCandidates(),
            "chỉ host IPv4" to withCandidates(candHost),
            "host+srflx (STUN)" to withCandidates(candHost, candSrflx),
            "host+srflx+relay (STUN+TURN)" to withCandidates(candHost, candSrflx, candRelay),
            "host+srflx+relay+IPv6" to withCandidates(
                candHost, candSrflx, candRelay, candHostV6, candSrflxV6, candRelayV6,
            ),
            "thực tế: +TCP+mDNS (8)" to withCandidates(
                candHost, candHostMdns, candHostTcp, candSrflx, candRelay,
                candHostV6, candSrflxV6, candRelayV6,
            ),
        )

        println("=== SignalingCodec: độ dài theo cấu hình candidate ===")
        for ((label, sdp) in cases) {
            val encoded = SignalingCodec.encodeOffer(sdp)
            val size = SignalingCodec.measure(encoded)
            println(String.format("%-32s sdp=%4d enc=%4d", label, sdp.length, encoded.length))
            assertEquals("Round-trip phải giữ nguyên SDP: $label", sdp, SignalingCodec.decodeOffer(encoded))
            // Mọi cấu hình candidate thực tế đều phải vừa ngưỡng — nếu không thì ngưỡng lại sai
            // và cảnh báo lại thành vô dụng.
            assertTrue(
                "Cấu hình '$label' cho ${size.chars} ký tự, phải <= ${size.limit}",
                size.fitsChatMessage,
            )
            assertEquals("Số đo phải khớp độ dài chuỗi: $label", encoded.length, size.chars)
        }

        // Ca vượt ngưỡng: mạng nhiều interface + TURN nhiều relay. Không phải chuyện hiếm trên
        // máy có Wi-Fi + 4G + VPN, nên ngưỡng phải có hành vi rõ ràng ở đây.
        val hugeSdp = withCandidates(*manyRelayCandidates(40).toTypedArray())
        val huge = SignalingCodec.encodeOffer(hugeSdp)
        println(String.format("%-32s sdp=%4d enc=%4d", "40 relay (vượt ngưỡng)", hugeSdp.length, huge.length))
        assertEquals("Round-trip phải giữ nguyên cả SDP rất dài", hugeSdp, SignalingCodec.decodeOffer(huge))
        assertFalse(
            "40 relay phải vượt ngưỡng, nếu không thì ngưỡng cao tới mức không bao giờ cảnh báo",
            SignalingCodec.measure(huge).fitsChatMessage,
        )
    }

    @Test
    fun canh_bao_vuot_nguong_co_tac_dung() {
        // Ngưỡng phải có tác dụng thật: vừa thì không ồn, vượt thì trả cờ + câu cảnh báo, chứ
        // không im lặng như bản chỉ trả String.
        val realisticSdp = withCandidates(
            candHost, candHostMdns, candHostTcp, candSrflx, candRelay,
            candHostV6, candSrflxV6, candRelayV6,
        )
        val realistic = SignalingCodec.encodeOfferChecked(realisticSdp)

        assertTrue(
            "Offer thực tế (${realistic.size.chars} ký tự) phải vừa ngưỡng ${realistic.size.limit}",
            realistic.fitsChatMessage,
        )
        assertNull("Vừa ngưỡng thì không được cảnh báo", realistic.warning)
        assertEquals("Vừa ngưỡng thì overflow = 0", 0, realistic.size.overflow)
        assertEquals(SignalingCodec.Kind.OFFER, realistic.kind)
        // Bản trả Encoded và bản trả String phải cho ra đúng một chuỗi: định dạng dây không đổi.
        assertEquals(
            "encodeOfferChecked không được đổi định dạng dây so với encodeOffer",
            SignalingCodec.encodeOffer(realisticSdp),
            realistic.text,
        )

        // Vượt ngưỡng: cờ bật, overflow nói rõ dài hơn bao nhiêu, cảnh báo có số thật.
        val oversizedSdp = withCandidates(*manyRelayCandidates(40).toTypedArray())
        val oversized = SignalingCodec.encodeOfferChecked(oversizedSdp)

        assertFalse("40 relay phải bị coi là vượt ngưỡng", oversized.fitsChatMessage)
        assertTrue("overflow phải > 0 khi vượt ngưỡng", oversized.size.overflow > 0)
        assertEquals(
            "overflow phải bằng chars - limit",
            oversized.size.chars - SignalingCodec.MAX_RECOMMENDED_CHARS,
            oversized.size.overflow,
        )

        val warning = oversized.warning
        assertNotNull("Vượt ngưỡng phải có câu cảnh báo cho UI", warning)
        assertTrue(
            "Cảnh báo phải nêu độ dài thật (${oversized.size.chars}) để người dùng hiểu: $warning",
            warning!!.contains(oversized.size.chars.toString()),
        )
        assertTrue("Cảnh báo phải khuyên gửi bằng QR: $warning", warning.contains("QR"))

        // Quan trọng: vượt ngưỡng KHÔNG phải lỗi — không cắt, không ném, vẫn round-trip đúng.
        assertEquals(
            "Chuỗi vượt ngưỡng vẫn phải giải mã đúng nguyên văn (không cắt bớt)",
            oversizedSdp,
            SignalingCodec.decodeOffer(oversized.text),
        )

        // measure() và fitsChatMessage() phải cùng một nguồn sự thật với Encoded.
        assertEquals(oversized.size, SignalingCodec.measure(oversized.text))
        assertEquals(oversized.fitsChatMessage, SignalingCodec.fitsChatMessage(oversized.text))
    }

    @Test
    fun chen_khoang_trang_khi_dan_van_doc_duoc() {
        // Chat app hay tự xuống dòng hoặc chèn zero-width space khi copy; người dùng cũng có
        // thể dán kèm dấu cách. Tất cả phải được bỏ qua.
        val encoded = SignalingCodec.encodeOffer(offerSdp)
        val mangled = buildString {
            encoded.chunked(40).forEachIndexed { index, part ->
                if (index > 0) append("\r\n\u200B ")
                append(part)
            }
        }
        assertEquals(offerSdp, SignalingCodec.decodeOffer(mangled))
    }

    // ------------------------------------------------------------ ICE candidate

    @Test
    fun candidate_duoc_gop_vao_sdp_va_khong_trung_lap() {
        // Trickle: SDP chưa có candidate, candidate về riêng qua onIceCandidate.
        val encoded = SignalingCodec.encodeOffer(
            trickleOfferSdp,
            listOf(hostCandidate, srflxCandidate, hostCandidate) // host lặp lại có chủ đích
        )
        val decoded = SignalingCodec.decodeOffer(encoded)

        assertNotNull(decoded)
        assertEquals(
            "Candidate dạng 'candidate:...' phải được thêm đúng một lần",
            1,
            countOf(decoded!!, "a=candidate:1510613869")
        )
        assertEquals(
            "Candidate dạng 'a=candidate:...' phải được giữ nguyên",
            1,
            countOf(decoded, "a=candidate:842163049")
        )
        assertTrue("SDP trả về phải tự chứa candidate", decoded.contains("typ srflx"))

        // Candidate đã có sẵn trong SDP thì không được thêm lần nữa.
        val alreadyThere = SignalingCodec.decodeOffer(
            SignalingCodec.encodeOffer(offerSdp, listOf(hostCandidate))
        )
        assertEquals(1, countOf(alreadyThere!!, "a=candidate:1510613869"))

        // Chèn trước a=end-of-candidates để SDP vẫn đúng thứ tự.
        assertTrue(
            "Candidate phải nằm trước a=end-of-candidates",
            alreadyThere.indexOf("a=candidate:1510613869") < alreadyThere.indexOf("a=end-of-candidates")
        )
    }

    @Test
    fun candidate_khong_hop_le_nem_loi() {
        // Bỏ im lặng một candidate sẽ làm cuộc gọi không kết nối được mà không có dấu vết,
        // nên đầu vào sai phải ồn ào ngay tại chỗ tạo chuỗi.
        assertThrows(IllegalArgumentException::class.java) {
            SignalingCodec.encodeOffer(trickleOfferSdp, listOf("khong-phai-candidate"))
        }
    }

    // ------------------------------------------------------------ chuẩn hoá SDP

    @Test
    fun sdp_xuong_dong_lf_duoc_chuan_hoa_thanh_crlf() {
        // libwebrtc từ chối SDP dùng '\n' trần, nên codec phải sửa trước khi gửi đi.
        val lf = offerSdp.replace("\r\n", "\n")
        val decoded = SignalingCodec.decodeOffer(SignalingCodec.encodeOffer(lf))

        assertEquals(offerSdp, decoded)
        assertTrue("Phải dùng CRLF", decoded!!.contains("\r\n"))
        assertFalse("Không được còn LF trần", Regex("(?<!\r)\n").containsMatchIn(decoded))
        assertTrue("Kết thúc bằng CRLF", decoded.endsWith("\r\n"))
        assertFalse("Không được có dòng trống ở cuối", decoded.endsWith("\r\n\r\n"))
    }

    @Test
    fun encode_sdp_rong_nem_loi() {
        assertThrows(IllegalArgumentException::class.java) { SignalingCodec.encodeOffer("") }
        assertThrows(IllegalArgumentException::class.java) { SignalingCodec.encodeAnswer("   \n ") }
        assertThrows(IllegalArgumentException::class.java) { SignalingCodec.encodeOffer("khong phai sdp") }
    }
}
