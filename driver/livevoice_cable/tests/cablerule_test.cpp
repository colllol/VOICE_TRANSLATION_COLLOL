// Unit tests for the driver's pure rules (Source/Utilities/cablerule.h):
// the reader cursor and the sample format conversions. Builds with any
// C++ compiler on any computer:
//
//   c++ -std=c++17 -O2 -Wall -o cablerule_test tests/cablerule_test.cpp && ./cablerule_test
//
// Copyright (c) the BananaSplit authors. MIT licence (see LICENSE).

#include <cstdint>
#include <cstring>
#include <cstdio>
#include <cmath>
#include <limits>
#include <vector>
#include <algorithm>

typedef uint32_t ULONG;
typedef uint64_t ULONGLONG;
typedef unsigned char UCHAR;
typedef unsigned char BOOLEAN;
typedef float FLOAT;
#define TRUE 1
#define FALSE 0
#define __inline inline

#include "../driver/Source/Utilities/cablerule.h"

static int failures = 0;
#define CHECK(cond)                                                                 \
    do {                                                                            \
        if (!(cond)) {                                                              \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);             \
            failures++;                                                             \
        }                                                                           \
    } while (0)

// A ring like the driver's, built on the same cursor, for end-to-end checks.
struct Ring {
    CABLE_CURSOR c;
    std::vector<float> buf = std::vector<float>(CABLE_RING_FRAMES * 2, 0.0f);
    Ring() { CableCursorInit(&c); }
    void push(const float* s, ULONG frames) {
        ULONG skip = frames > CABLE_RING_FRAMES ? frames - CABLE_RING_FRAMES : 0;
        ULONGLONG pos = c.Write + skip;
        for (ULONG f = skip; f < frames; f++, pos++) {
            ULONG i = (ULONG)(pos & CABLE_RING_MASK) * 2;
            buf[i] = s[2 * f];
            buf[i + 1] = s[2 * f + 1];
        }
        c.Write += frames;
    }
    void pull(float* s, ULONG frames, ULONG rest = 0) {
        std::memset(s, 0, sizeof(float) * frames * 2);
        ULONGLONG from;
        ULONG n = CableCursorTake(&c, frames, rest, &from);
        for (ULONG f = 0; f < n; f++) {
            ULONG i = (ULONG)((from + f) & CABLE_RING_MASK) * 2;
            s[2 * f] = buf[i];
            s[2 * f + 1] = buf[i + 1];
        }
    }
};

// Frame k carries the value k+1 on L and -(k+1) on R, so every frame can be
// traced through the ring.
static void ramp(std::vector<float>& v, ULONGLONG first, ULONG frames) {
    v.resize(frames * 2);
    for (ULONG f = 0; f < frames; f++) {
        v[2 * f] = (float)(first + f + 1);
        v[2 * f + 1] = -(float)(first + f + 1);
    }
}

static void test_waits_for_margin_then_plays_in_order() {
    Ring r;
    std::vector<float> w, out(480 * 2);
    ULONGLONG written = 0;
    // silence until a read can be served with the margin left behind it
    int silent = 0;
    for (;;) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
        r.pull(out.data(), 480);
        if (out[0] != 0.0f) break;
        for (float x : out) CHECK(x == 0.0f);
        silent++;
        CHECK(silent < 10);
        if (silent >= 10) return;
    }
    CHECK(written == CABLE_RING_MARGIN_FRAMES + 480);
    // it starts at the first frame ever written: nothing is skipped
    CHECK(out[0] == 1.0f && out[1] == -1.0f);
    CHECK(out[2 * 479] == 480.0f);
    // steady state: writer and reader in step, every frame once, in order,
    // and the margin is always what is left after a read
    float expect = 481.0f;
    for (int k = 0; k < 1000; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
        r.pull(out.data(), 480);
        for (ULONG f = 0; f < 480; f++) {
            CHECK(out[2 * f] == expect);
            CHECK(out[2 * f + 1] == -expect);
            expect += 1.0f;
        }
        CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
    }
}

static void jitter_run(ULONG period_ms, ULONG jitter_ms, int ticks) {
    // Both halves move with the same clock (48 frames per ms, from the
    // performance counter) but their timers fire at different moments:
    // each 10 ms tick runs up to 4 ms late, independently for writer and
    // reader, in either order. Like UpdatePosition, each moves by whole
    // elapsed milliseconds. No frame may be lost, repeated or replaced by
    // silence once playing.
    Ring r;
    std::vector<float> w, out;
    ULONGLONG written = 0, read = 0;
    ULONG tw = 0, tr = 0;
    float expect = 1.0f;
    bool started = false;
    unsigned seed = 12345;
    auto rnd = [&]() { seed = seed * 1103515245u + 12345u; return (seed >> 16) % (jitter_ms + 1); };
    for (int k = 1; k < ticks; k++) {
        // ms at which writer and reader run (late, never going back)
        tw = std::max(tw, (ULONG)(period_ms * k + rnd()));
        tr = std::max(tr, (ULONG)(period_ms * k + rnd()));
        auto doWrite = [&]() {
            ULONG n = (ULONG)(48ull * tw - written);
            ramp(w, written, n); r.push(w.data(), n); written += n;
        };
        auto doRead = [&]() {
            ULONG n = (ULONG)(48ull * tr - read);
            read += n;
            out.assign(n * 2, 0.0f);
            r.pull(out.data(), n);
            for (ULONG f = 0; f < n; f++) {
                if (!started) {
                    if (out[2 * f] == 0.0f) continue;
                    started = true;
                    CHECK(out[2 * f] == 1.0f);
                }
                if (out[2 * f] != expect) { std::printf("tick %d frame %u got %.0f want %.0f\n", k, (unsigned)f, out[2 * f], expect); CHECK(out[2 * f] == expect); return; }
                expect += 1.0f;
            }
        };
        if (tr <= tw) { doRead(); doWrite(); } else { doWrite(); doRead(); }
        if (failures) return;
    }
    CHECK(started);
    CHECK(expect > 48.0f * period_ms * ticks / 2);
}

static void test_jitter_within_margin_never_drops_or_repeats() {
    // 10 ms packets whose timers run up to 4 ms late
    jitter_run(10, 4, 20000);
    // the driver's 1 ms timer (it moves the cable on every tick, whatever
    // the clients' packet size), up to 5 ms late
    jitter_run(1, 5, 200000);
}

static void test_writer_stops_reader_runs_dry_then_rewaits() {
    Ring r;
    std::vector<float> w, out(480 * 2);
    ULONGLONG written = 0;
    for (int k = 0; k < 10; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
        r.pull(out.data(), 480);
    }
    CHECK(r.c.Primed);
    // writer stops: the margin (two packets) plays out, then silence
    r.pull(out.data(), 480);
    CHECK(out[0] != 0.0f && out[2 * 479] != 0.0f);
    r.pull(out.data(), 480);
    CHECK(out[0] != 0.0f && out[2 * 479] == (float)written);
    r.pull(out.data(), 480);
    for (float x : out) CHECK(x == 0.0f);
    CHECK(!r.c.Primed);
    // writer resumes: silence until the margin is back, then the new audio
    // from its first frame, nothing stale
    float first = (float)(written + 1);
    for (int k = 0; k < 2; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
        r.pull(out.data(), 480);
        for (float x : out) CHECK(x == 0.0f);
    }
    ramp(w, written, 480); r.push(w.data(), 480); written += 480;
    r.pull(out.data(), 480);
    CHECK(out[0] == first);
}

static void test_late_reader_skips_ahead() {
    Ring r;
    std::vector<float> w, out(480 * 2);
    ULONGLONG written = 0;
    // the capture half isn't running: the writer goes on for 2 s
    for (int k = 0; k < 200; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
    }
    // a reader that starts now plays recent audio, not 2 s old audio
    r.pull(out.data(), 480);
    CHECK(out[0] == (float)(written - CABLE_RING_MARGIN_FRAMES - 480 + 1));
    CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
    // a reset reader waits for fresh audio
    CableCursorResetReader(&r.c);
    r.pull(out.data(), 480);
    for (float x : out) CHECK(x == 0.0f);
    // a reader held up mid-stream catches up the same way
    for (int k = 0; k < 20; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
    }
    r.pull(out.data(), 480);
    CHECK(out[0] == (float)(written - CABLE_RING_MARGIN_FRAMES - 480 + 1));
}

// Like CableTransfer: one transfer of n frames, taken in pieces of 128.
static void pull_in_pieces(Ring& r, ULONG n, std::vector<float>& out) {
    out.assign((size_t)n * 2, 0.0f);
    for (ULONG done = 0; done < n;) {
        ULONG run = std::min<ULONG>(128, n - done);
        r.pull(out.data() + (size_t)done * 2, run, n - done - run);
        done += run;
    }
}

static void test_pieces_keep_the_margin() {
    // priming on a transfer of 480 frames taken in pieces
    {
        Ring r;
        std::vector<float> w, out;
        ULONGLONG written = 0;
        ramp(w, written, 1440); r.push(w.data(), 1440); written += 1440;
        pull_in_pieces(r, 480, out);
        CHECK(out[0] == (float)(written - CABLE_RING_MARGIN_FRAMES - 480 + 1));
        CHECK(out[2 * 479] == (float)(written - CABLE_RING_MARGIN_FRAMES));
        CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
    }
    // a catch-up transfer of 960 frames after the reader was held up 100 ms
    {
        Ring r;
        std::vector<float> w, out;
        ULONGLONG written = 0;
        for (int k = 0; k < 10; k++) {
            ramp(w, written, 480); r.push(w.data(), 480); written += 480;
            pull_in_pieces(r, 480, out);
        }
        for (int k = 0; k < 10; k++) {
            ramp(w, written, 480); r.push(w.data(), 480); written += 480;
        }
        pull_in_pieces(r, 960, out);
        CHECK(r.c.Primed);
        CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
        CHECK(out[2 * 959] == (float)(written - CABLE_RING_MARGIN_FRAMES));
    }
}

static void test_skipped_frames_dont_add_latency() {
    Ring r;
    std::vector<float> w, out;
    ULONGLONG written = 0;
    for (int k = 0; k < 10; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
        pull_in_pieces(r, 480, out);
    }
    CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
    // the capture half stalls 50 ms; the writer goes on
    for (int k = 0; k < 5; k++) {
        ramp(w, written, 480); r.push(w.data(), 480); written += 480;
    }
    // the stream keeps only its newest buffer (960 frames) and drops the rest
    ULONG moved = 2400, buffer = 960;
    CableCursorSkip(&r.c, moved - buffer);
    pull_in_pieces(r, buffer, out);
    CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
    CHECK(out[2 * (buffer - 1)] == (float)(written - CABLE_RING_MARGIN_FRAMES));
    // skipping past what was written leaves the reader dry, waiting again
    CableCursorSkip(&r.c, 100000);
    CHECK(r.c.Read == r.c.Write);
    CHECK(!r.c.Primed);
}

static void test_skip_on_an_unprimed_reader_changes_nothing() {
    Ring r;
    std::vector<float> w, out;
    ramp(w, 0, 1500); r.push(w.data(), 1500);
    // not primed yet (it waits for the margin plus a read)
    CHECK(!r.c.Primed);
    ULONGLONG before = r.c.Read;
    CableCursorSkip(&r.c, 480);
    CHECK(r.c.Read == before);
    CHECK(!r.c.Primed);
    // and it starts as soon as it would have without the skip
    pull_in_pieces(r, 480, out);
    CHECK(r.c.Primed);
    CHECK(r.c.Write - r.c.Read == CABLE_RING_MARGIN_FRAMES);
}

// Cases that mutations of cablerule.h survived (found by changing the rules
// and seeing which tests still passed).
static void test_encoding_rounds_and_sanitizes() {
    // rounding, not truncation: 0.6 of a 16-bit step is code 1, -0.6 is -1
    float in[2] = {0.6f / 32768.0f, -0.6f / 32768.0f};
    UCHAR b[4];
    CableEncode(in, CABLE_FMT_PCM16, b, 1);
    CHECK((short)(b[0] | (b[1] << 8)) == 1);
    CHECK((short)(b[2] | (b[3] << 8)) == -1);
    // NaN and infinity are written as silence, in every format
    float bad[2] = {std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity()};
    UCHAR f[8];
    std::memset(f, 0xAA, sizeof f);
    CableEncode(bad, CABLE_FMT_FLOAT32, f, 1);
    for (UCHAR x : f) CHECK(x == 0);
    UCHAR p16[4] = {0x55, 0x55, 0x55, 0x55};
    CableEncode(bad, CABLE_FMT_PCM16, p16, 1);
    for (UCHAR x : p16) CHECK(x == 0);
}

static void test_reset_reader_forgets_what_was_written() {
    Ring r;
    std::vector<float> w, out(480 * 2);
    ramp(w, 0, 5000); r.push(w.data(), 5000);
    CableCursorResetReader(&r.c);
    r.pull(out.data(), 480);
    for (float x : out) CHECK(x == 0.0f);
    CHECK(!r.c.Primed);
}

static void test_priming_waits_for_the_whole_transfer() {
    Ring r;
    std::vector<float> w, out(128 * 2);
    // margin + this read is there (960 + 128), margin + the whole transfer
    // (128 + 400 more) is not: the reader keeps waiting
    ramp(w, 0, 1100); r.push(w.data(), 1100);
    r.pull(out.data(), 128, 400);
    for (float x : out) CHECK(x == 0.0f);
    CHECK(!r.c.Primed);
}

static void test_oversized_transfer_is_clamped() {
    Ring r;
    std::vector<float> w, out(128 * 2);
    ramp(w, 0, 12000); r.push(w.data(), 12000);
    // a transfer far larger than CABLE_RING_MAX_TAKE leaves room for
    // MAX_TAKE frames, not for all of it
    r.pull(out.data(), 128, 100000);
    CHECK(r.c.Primed);
    CHECK(r.c.Write - r.c.Read == (ULONGLONG)CABLE_RING_MARGIN_FRAMES + CABLE_RING_MAX_TAKE - 128);
}

static void test_skip_ahead_threshold_counts_the_transfer() {
    Ring r;
    std::vector<float> w, out(480 * 2);
    ramp(w, 0, 3000); r.push(w.data(), 3000);
    r.pull(out.data(), 480);             // primed, margin behind the writer
    CHECK(r.c.Primed);
    ramp(w, 3000, 3000); r.push(w.data(), 3000);
    // 960 + 3000 = 3960 frames behind: later than LATE (3840) but within
    // LATE + the 480 asked for, so the reader plays on, no skip
    ULONGLONG before = r.c.Read;
    r.pull(out.data(), 480);
    CHECK(r.c.Read == before + 480);
}

static void test_ring_constants() {
    // README.md says 0.68 s and 256 KiB per cable and a 20 ms margin
    CHECK(CABLE_RING_COUNT == 2);
    CHECK(CABLE_RING_FRAMES == 32768);
    CHECK(CABLE_RING_MARGIN_FRAMES == 960);
    CHECK(CABLE_RING_LATE_FRAMES == 3840);
    CHECK(CABLE_RING_MAX_TAKE == 8192);
}

static void test_huge_write_keeps_newest() {
    Ring r;
    std::vector<float> w;
    ULONG n = CABLE_RING_FRAMES + 1000;
    ramp(w, 0, n);
    r.push(w.data(), n);
    CHECK(r.c.Write == n);
    std::vector<float> out(480 * 2);
    r.pull(out.data(), 480);
    CHECK(out[0] == (float)(n - CABLE_RING_MARGIN_FRAMES - 480 + 1));
}

static void test_formats_round_trip() {
    const ULONG fmts[] = {CABLE_FMT_PCM16, CABLE_FMT_PCM24, CABLE_FMT_FLOAT32};
    const float tol[] = {2.0f / 32767.0f, 2.0f / 8388607.0f, 0.0f};
    CHECK(CableFormatFrameBytes(CABLE_FMT_PCM16) == 4);
    CHECK(CableFormatFrameBytes(CABLE_FMT_PCM24) == 6);
    CHECK(CableFormatFrameBytes(CABLE_FMT_FLOAT32) == 8);
    const ULONG frames = 1000;
    std::vector<float> src(frames * 2), back(frames * 2);
    for (ULONG i = 0; i < frames * 2; i++) src[i] = std::sin(i * 0.0123f) * 0.999f;
    for (int k = 0; k < 3; k++) {
        std::vector<UCHAR> bytes(frames * CableFormatFrameBytes(fmts[k]));
        CableEncode(src.data(), fmts[k], bytes.data(), frames);
        CableDecode(bytes.data(), fmts[k], back.data(), frames);
        for (ULONG i = 0; i < frames * 2; i++) CHECK(std::fabs(back[i] - src[i]) <= tol[k]);
    }
    // integer formats: full-scale codes, clipping, little-endian
    float edge[4] = {1.0f, -1.0f, 2.0f, -3.0f};
    UCHAR b16[8], b24[12];
    CableEncode(edge, CABLE_FMT_PCM16, b16, 2);
    CHECK(b16[0] == 0xFF && b16[1] == 0x7F);    // +1.0 clips to +32767
    CHECK(b16[2] == 0x00 && b16[3] == 0x80);    // -1.0 is -32768
    CHECK(b16[4] == 0xFF && b16[5] == 0x7F);    // clipped
    CHECK(b16[6] == 0x00 && b16[7] == 0x80);
    CableEncode(edge, CABLE_FMT_PCM24, b24, 2);
    CHECK(b24[0] == 0xFF && b24[1] == 0xFF && b24[2] == 0x7F);
    CHECK(b24[3] == 0x00 && b24[4] == 0x00 && b24[5] == 0x80);
    // decoding the most negative codes
    UCHAR m16[4] = {0x00, 0x80, 0x00, 0x00};
    UCHAR m24[6] = {0x00, 0x00, 0x80, 0x00, 0x00, 0x00};
    float d[2];
    CableDecode(m16, CABLE_FMT_PCM16, d, 1);
    CHECK(d[0] == -1.0f && d[1] == 0.0f);
    CableDecode(m24, CABLE_FMT_PCM24, d, 1);
    CHECK(d[0] == -1.0f && d[1] == 0.0f);
    // NaN and infinity from an app become silence in every format
    float bad[2] = {std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity()};
    UCHAR bf[8];
    CableEncode(bad, CABLE_FMT_FLOAT32, bf, 1);
    CableDecode(bf, CABLE_FMT_FLOAT32, d, 1);
    CHECK(d[0] == 0.0f && d[1] == 0.0f);
    std::memcpy(bf, bad, sizeof(bad));
    CableDecode(bf, CABLE_FMT_FLOAT32, d, 1);
    CHECK(d[0] == 0.0f && d[1] == 0.0f);
    CableEncode(bad, CABLE_FMT_PCM16, b16, 1);
    CHECK(b16[0] == 0 && b16[1] == 0 && b16[2] == 0 && b16[3] == 0);
}

static void test_integer_audio_passes_unchanged() {
    // What one half reads in an integer format, the other half writes back
    // exactly: every 16-bit code, every 24-bit code, and 16-bit audio read
    // out by a 24-bit half (the same values, 8 bits up).
    const ULONG frames = 4096;
    std::vector<float> f(frames * 2);
    std::vector<UCHAR> in(frames * 2 * 3), out(frames * 2 * 3);
    for (long first = -32768; first < 32768; first += (long)(frames * 2)) {
        for (ULONG i = 0; i < frames * 2; i++) {
            long v = first + (long)i;
            in[2 * i] = (UCHAR)(v & 0xFF);
            in[2 * i + 1] = (UCHAR)((v >> 8) & 0xFF);
        }
        CableDecode(in.data(), CABLE_FMT_PCM16, f.data(), frames);
        CableEncode(f.data(), CABLE_FMT_PCM16, out.data(), frames);
        CHECK(std::memcmp(in.data(), out.data(), frames * 4) == 0);
        CableEncode(f.data(), CABLE_FMT_PCM24, out.data(), frames);
        bool shifted = true;
        for (ULONG i = 0; i < frames * 2; i++) {
            long w = (long)(out[3 * i] | (out[3 * i + 1] << 8) | ((ULONG)out[3 * i + 2] << 16));
            if (w & 0x800000) w -= 0x1000000;
            if (w != (first + (long)i) * 256) shifted = false;
        }
        CHECK(shifted);
    }
    for (long first = -8388608; first < 8388608; first += (long)(frames * 2)) {
        for (ULONG i = 0; i < frames * 2; i++) {
            long v = first + (long)i;
            in[3 * i] = (UCHAR)(v & 0xFF);
            in[3 * i + 1] = (UCHAR)((v >> 8) & 0xFF);
            in[3 * i + 2] = (UCHAR)((v >> 16) & 0xFF);
        }
        CableDecode(in.data(), CABLE_FMT_PCM24, f.data(), frames);
        CableEncode(f.data(), CABLE_FMT_PCM24, out.data(), frames);
        CHECK(std::memcmp(in.data(), out.data(), frames * 6) == 0);
    }
}

// Hns * Frequency / 10^7 exactly, in 128 bits of 32-bit limbs: a reference
// that shares no arithmetic with CableHnsToQpc. Sets *fits to whether the
// result fits 64 bits.
static ULONGLONG ref_hns_to_qpc(ULONGLONG hns, ULONGLONG freq, bool* fits) {
    const uint64_t a[2] = {hns & 0xFFFFFFFFu, hns >> 32}, b[2] = {freq & 0xFFFFFFFFu, freq >> 32};
    uint64_t p[4] = {0, 0, 0, 0};
    for (int i = 0; i < 2; i++) {
        uint64_t carry = 0;
        for (int j = 0; j < 2; j++) {
            uint64_t t = a[i] * b[j] + p[i + j] + carry;
            p[i + j] = t & 0xFFFFFFFFu;
            carry = t >> 32;
        }
        p[i + 2] += carry;
    }
    uint64_t q[4], rem = 0;
    for (int k = 3; k >= 0; k--) {
        uint64_t cur = (rem << 32) | p[k];
        q[k] = cur / 10000000;
        rem = cur % 10000000;
    }
    *fits = q[2] == 0 && q[3] == 0;
    return (q[1] << 32) | q[0];
}

static void test_packet_times_to_performance_counter() {
    // Capture packet times are kept in 100 ns units since boot and handed to
    // Windows in performance counter ticks. The usual frequency is 10 MHz
    // (then the conversion changes nothing), older PCs use 3.58 or 14.3 MHz.
    const ULONGLONG hour = 36000000000ull;
    const ULONGLONG freqs[] = {10000000ull, 3579545ull, 14318180ull, 24000000ull, 0xFFFFFFFFull};
    std::vector<ULONGLONG> times = {0, 1, 9999999, 10000000, 51 * hour, 52 * hour,
                                    1844674407370ull, 1844674407371ull, 24 * 365 * hour, 30 * 24 * 365 * hour};
    unsigned seed = 4321;
    for (int k = 0; k < 2000; k++) {
        seed = seed * 1103515245u + 12345u;
        ULONGLONG hi = seed;
        seed = seed * 1103515245u + 12345u;
        times.push_back(((hi << 32) | seed) >> (k % 40));
    }
    for (ULONGLONG f : freqs) {
        for (ULONGLONG t : times) {
            bool fits;
            ULONGLONG want = ref_hns_to_qpc(t, f, &fits);
            if (fits) CHECK(CableHnsToQpc(t, f) == want);
        }
    }
    // at 10 MHz it is the identity, also long after the 51 hours where the
    // sample's hns * frequency / 10^7 wrapped
    for (ULONGLONG t : times) {
        if (t <= (1ull << 62)) CHECK(CableHnsToQpc(t, 10000000ull) == t);
    }
    ULONGLONG t52 = 52 * hour;
    CHECK(t52 * 10000000ull / 10000000ull != t52);
}

int main() {
    test_waits_for_margin_then_plays_in_order();
    test_jitter_within_margin_never_drops_or_repeats();
    test_writer_stops_reader_runs_dry_then_rewaits();
    test_late_reader_skips_ahead();
    test_pieces_keep_the_margin();
    test_skipped_frames_dont_add_latency();
    test_skip_on_an_unprimed_reader_changes_nothing();
    test_encoding_rounds_and_sanitizes();
    test_reset_reader_forgets_what_was_written();
    test_priming_waits_for_the_whole_transfer();
    test_oversized_transfer_is_clamped();
    test_skip_ahead_threshold_counts_the_transfer();
    test_ring_constants();
    test_huge_write_keeps_newest();
    test_formats_round_trip();
    test_integer_audio_passes_unchanged();
    test_packet_times_to_performance_counter();
    if (failures) {
        std::printf("%d check(s) failed\n", failures);
        return 1;
    }
    std::printf("cablerule: all checks passed\n");
    return 0;
}
