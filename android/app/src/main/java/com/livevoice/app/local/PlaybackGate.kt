package com.livevoice.app.local

/** QUEUE_ADD: a failed or late callback must not reopen the mic over another voice. */
internal class PlaybackGate {
    private val pending = mutableMapOf<String, Long>()
    @Volatile private var until = 0L

    @Synchronized fun begin(id: String, now: Long): Boolean {
        if (now >= until) pending.clear()
        if (pending.size >= 4) return false // Do not accumulate minutes of stale translations.
        pending[id] = now
        until = now + 45_000
        return true
    }

    @Synchronized fun started(id: String?, now: Long): Long? {
        val queued = pending[id] ?: return null
        until = now + 45_000
        return now - queued
    }

    @Synchronized fun finish(id: String?, now: Long) {
        if (pending.remove(id) != null && pending.isEmpty()) until = now + 240
    }

    @Synchronized fun reset() {
        pending.clear()
        until = 0L
    }

    @Synchronized fun queued(now: Long) = now < until && pending.isNotEmpty()
    fun blocked(now: Long) = now < until
}
