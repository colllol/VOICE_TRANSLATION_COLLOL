package com.livevoice.app

/** Gói bị mất: không nối đuôi vào câu trước. Mỗi chiều có dãy số riêng. */
internal class PcmOrder {
    private val expected = LinkedHashMap<String, Int>()

    fun clear() = expected.clear()
    fun drop(id: String) { if (id in expected) expected[id] = -1 }

    fun accept(id: String, seq: Int, last: Boolean): Boolean {
        if (id.isBlank()) return seq == 0 && last
        val next = expected[id] ?: 0
        if (next == -1 || seq < 0 || seq < next || seq == Int.MAX_VALUE) return false
        if (seq > next) {
            expected[id] = -1
        } else {
            expected[id] = if (last) -1 else seq + 1
        }
        if (expected.size > 64) expected.remove(expected.keys.first())
        return seq == next
    }
}
