package com.livevoice.app.local

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenTimeTest {
    private val source = "The meeting has been moved to three o'clock tomorrow afternoon."
    private val wrong = "Cuộc họp đã được chuyển đến 3 giờ trưa."

    @Test fun keepTomorrowAfternoonBeforeSpeech() {
        assertEquals("Cuộc họp đã được chuyển đến 3 giờ chiều mai.",
            SpokenTime.restore(source, wrong, "en", "vi"))
    }

    @Test fun otherHoursAndPunctuation() {
        assertEquals("Hẹn lúc tám giờ sáng mai!", SpokenTime.restore(
            "See you at 8 o’clock tomorrow morning!", "Hẹn lúc tám giờ!", "en", "vi"))
        assertEquals("Lúc 7 giờ tối mai?", SpokenTime.restore(
            "Seven o'clock to-morrow evening?", "Lúc 7 giờ chiều?", "en", "vi"))
    }

    @Test fun doNotRewriteConflictingOrAmbiguousValues() {
        for (text in listOf("Lúc 4 giờ trưa.", "Lúc 3 giờ hôm nay.", "Lúc 3 giờ 15.",
            "Hẹn lúc hai mươi ba giờ.", "Cuộc họp vào hai mươi ba giờ ngày mai.",
            "Hẹn lúc hai MƯƠI   BA giờ.", "Hẹn lúc ba mươi ba giờ.", "Hẹn lúc xba giờ.",
            "Từ 2 giờ đến 3 giờ.", "Trong 23 giờ.", "Lúc 3 giờ chiều mai.",
            "Hẹn thứ ba, 3 giờ.", "Từ mười ba giờ.", "Lúc 3 giờ, ở đây.")) {
            assertEquals(text, SpokenTime.restore(source, text, "en", "vi"))
        }
        for (input in listOf("Tomorrow afternoon.", "Three o'clock today.",
            "At four o'clock tomorrow morning.", "Two o'clock or three o'clock tomorrow afternoon.",
            "Half past three o'clock tomorrow afternoon.", "At 2:03 o'clock tomorrow afternoon.",
            "At 3 o'clock tomorrow afternoon, if possible.")) {
            assertEquals(wrong, SpokenTime.restore(input, wrong, "en", "vi"))
        }
        assertEquals(wrong, SpokenTime.restore(source, wrong, "vi", "en"))
        assertEquals(wrong, SpokenTime.restore(source, wrong, "en", "zh"))
    }
}
