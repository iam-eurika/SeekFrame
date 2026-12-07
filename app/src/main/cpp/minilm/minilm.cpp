// Lite search's text encoder without ONNX Runtime.
//
// seekframe-minilm-int8.onnx is a 12-layer BERT encoder that ONNX Runtime's transformer optimiser
// fused and `quantize_dynamic` turned into int8 (per-channel weights, per-tensor dynamic
// activations). The graph holds only a handful of op types (Gather, DequantizeLinear,
// LayerNormalization, DynamicQuantizeLinear, QAttention, MatMulInteger, FastGelu,
// SkipLayerNormalization and shape glue), so instead of a 36 MB general runtime this file reads the
// ONNX protobuf itself, checks the graph has exactly that shape, and runs the same arithmetic:
//
//   x = LayerNorm(word[id] + type[0] + position[i])
//   per layer:
//     q = DynamicQuantizeLinear(x)                (uint8, whole-tensor scale and zero point)
//     qkv = (q - zp) · Wqkv * (scale · wscale) + b  (int32 accumulate, as MatMulInteger)
//     ctx = softmax(Q Kᵀ / √d) V                  (12 heads of 32)
//     x = SkipLayerNorm(dense(ctx) + x)
//     x = SkipLayerNorm(dense(FastGelu(dense(x))) + x)
//
// The int8 matrix products are the only heavy part. Weights are repacked once at load for the
// ARMv8.2 dot-product instructions (SDOT); phones without them (Cortex-A53/A73) take a widening
// multiply path, and other builds (x86_64, where lite search doesn't run) a plain C++ one.
#include "minilm.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <stdexcept>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <type_traits>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#if defined(__linux__) || defined(__ANDROID__)
#include <sys/auxv.h>
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1 << 20)
#endif
#endif
#endif

namespace minilm {
namespace {

[[noreturn]] void fail(const std::string& what) { throw std::runtime_error(what); }

// ---------------------------------------------------------------------------------------------
// Just enough of the protobuf wire format to read an ONNX ModelProto.

struct Bytes {
    const uint8_t* p = nullptr;
    size_t n = 0;
    std::string str() const { return std::string(reinterpret_cast<const char*>(p), n); }
};

class Proto {
public:
    explicit Proto(Bytes b) : p_(b.p), end_(b.p + b.n) {}

    /** Next field: false at the end. */
    bool next() {
        if (p_ >= end_) return false;
        uint64_t key = varint();
        field_ = static_cast<int>(key >> 3);
        wire_ = static_cast<int>(key & 7);
        return true;
    }
    int field() const { return field_; }
    int wire() const { return wire_; }

    uint64_t varint() {
        uint64_t v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (p_ >= end_) fail("truncated varint");
            uint8_t b = *p_++;
            v |= uint64_t(b & 0x7f) << shift;
            if (!(b & 0x80)) return v;
        }
        fail("bad varint");
    }
    Bytes bytes() {
        uint64_t n = varint();
        if (n > uint64_t(end_ - p_)) fail("truncated field");
        Bytes b{p_, size_t(n)};
        p_ += n;
        return b;
    }
    float fixed32f() {
        if (end_ - p_ < 4) fail("truncated float");
        float f;
        std::memcpy(&f, p_, 4);
        p_ += 4;
        return f;
    }
    void skip() {
        switch (wire_) {
            case 0: varint(); break;
            case 1: advance(8); break;
            case 2: bytes(); break;
            case 5: advance(4); break;
            default: fail("unsupported wire type");
        }
    }
    /** A repeated integer field, packed or not. */
    void ints(std::vector<int64_t>& out) {
        if (wire_ == 2) {
            Proto packed(bytes());
            while (packed.p_ < packed.end_) out.push_back(int64_t(packed.varint()));
        } else {
            out.push_back(int64_t(varint()));
        }
    }

private:
    void advance(size_t n) {
        if (size_t(end_ - p_) < n) fail("truncated field");
        p_ += n;
    }
    const uint8_t* p_;
    const uint8_t* end_;
    int field_ = 0, wire_ = 0;
};

enum DataType { FLOAT = 1, UINT8 = 2, INT8 = 3, INT32 = 6, INT64 = 7 };

struct Tensor {
    std::string name;
    int type = 0;
    std::vector<int64_t> dims;
    Bytes raw;                    // points into the mapped file
    std::vector<float> floats;    // float_data, when not raw
    std::vector<int64_t> ints;    // int32_data / int64_data, when not raw

    int64_t count() const {
        int64_t c = 1;
        for (int64_t d : dims) c *= d;
        return c;
    }
    std::vector<float> toFloats() const {
        if (type != FLOAT) fail(name + ": not float");
        std::vector<float> out(static_cast<size_t>(count()));
        if (raw.p) {
            if (raw.n != out.size() * 4) fail(name + ": bad size");
            std::memcpy(out.data(), raw.p, raw.n);
        } else {
            if (floats.size() != out.size()) fail(name + ": bad size");
            out = floats;
        }
        return out;
    }
    std::vector<int64_t> toInts() const {
        std::vector<int64_t> out(static_cast<size_t>(count()));
        if (raw.p) {
            size_t width = type == INT64 ? 8 : type == INT32 ? 4 : 1;
            if (raw.n != out.size() * width) fail(name + ": bad size");
            for (size_t i = 0; i < out.size(); i++) {
                const uint8_t* q = raw.p + i * width;
                if (type == INT64) { int64_t v; std::memcpy(&v, q, 8); out[i] = v; }
                else if (type == INT32) { int32_t v; std::memcpy(&v, q, 4); out[i] = v; }
                else if (type == INT8) out[i] = int8_t(*q);
                else out[i] = *q;
            }
        } else {
            if (ints.size() != out.size()) fail(name + ": bad size");
            out = ints;
            if (type == INT8) for (auto& v : out) v = int8_t(v);
        }
        return out;
    }
    /** int8/uint8 data in place (raw) or copied out. */
    const uint8_t* bytes8(std::vector<uint8_t>& scratch) const {
        if (type != INT8 && type != UINT8) fail(name + ": not 8-bit");
        if (raw.p) {
            if (int64_t(raw.n) != count()) fail(name + ": bad size");
            return raw.p;
        }
        auto v = toInts();
        scratch.resize(v.size());
        for (size_t i = 0; i < v.size(); i++) scratch[i] = uint8_t(v[i]);
        return scratch.data();
    }
};

Tensor parseTensor(Bytes b) {
    Tensor t;
    Proto r(b);
    while (r.next()) {
        switch (r.field()) {
            case 1: r.ints(t.dims); break;
            case 2: t.type = int(r.varint()); break;
            case 4: r.skip(); break;  // float_data: see readFloatData
            case 5: case 7: r.ints(t.ints); break;
            case 8: t.name = r.bytes().str(); break;
            case 9: t.raw = r.bytes(); break;
            default: r.skip();
        }
    }
    return t;
}

// float_data needs its own pass: the generic reader above can't hand packed fixed32 back.
void readFloatData(Bytes b, Tensor& t) {
    Proto r(b);
    while (r.next()) {
        if (r.field() == 4 && r.wire() == 2) {
            Bytes f = r.bytes();
            t.floats.resize(f.n / 4);
            std::memcpy(t.floats.data(), f.p, t.floats.size() * 4);
        } else if (r.field() == 4 && r.wire() == 5) {
            t.floats.push_back(r.fixed32f());
        } else {
            r.skip();
        }
    }
}

Tensor tensorFrom(Bytes b) {
    Tensor t = parseTensor(b);
    if (t.type == FLOAT && !t.raw.p) readFloatData(b, t);
    return t;
}

struct Node {
    std::string op, domain;
    std::vector<std::string> in, out;
    std::unordered_map<std::string, int64_t> ints;
    std::unordered_map<std::string, float> floats;
    std::unordered_map<std::string, Tensor> tensors;

    const std::string& input(size_t i) const {
        static const std::string none;
        return i < in.size() ? in[i] : none;
    }
};

Node parseNode(Bytes b) {
    Node n;
    Proto r(b);
    while (r.next()) {
        switch (r.field()) {
            case 1: n.in.push_back(r.bytes().str()); break;
            case 2: n.out.push_back(r.bytes().str()); break;
            case 4: n.op = r.bytes().str(); break;
            case 7: n.domain = r.bytes().str(); break;
            case 5: {
                Proto a(r.bytes());
                std::string name;
                float f = 0;
                int64_t i = 0;
                bool hasF = false, hasI = false;
                Tensor t;
                bool hasT = false;
                while (a.next()) {
                    switch (a.field()) {
                        case 1: name = a.bytes().str(); break;
                        case 2: f = a.fixed32f(); hasF = true; break;
                        case 3: i = int64_t(a.varint()); hasI = true; break;
                        case 5: t = tensorFrom(a.bytes()); hasT = true; break;
                        default: a.skip();
                    }
                }
                if (hasF) n.floats[name] = f;
                if (hasI) n.ints[name] = i;
                if (hasT) n.tensors[name] = std::move(t);
                break;
            }
            default: r.skip();
        }
    }
    return n;
}

// ---------------------------------------------------------------------------------------------
// The int8 matrix product: C[m][n] = (A[m][·] - zp) · B[·][n] * scale[n] + bias[n].
//
// A arrives as int8 (value - 128) so that SDOT, which multiplies signed bytes, can take it; the
// 128 comes back through B's column sums. B is packed in panels of 16 columns: for every group of
// 4 rows of K, 64 bytes holding 4 consecutive K values of each of the 16 columns.

enum class Kernel { Scalar, Neon, DotProd };

constexpr int kPanel = 16;
constexpr int kRows = 4;

struct Linear {
    int K = 0, N = 0;
    std::vector<int8_t> packed;       // N/16 panels × K/4 groups × 64 bytes
    std::vector<int32_t> colsum;      // Σ_k B[k][n]
    std::vector<float> scale;         // per output column
    std::vector<float> bias;
};

Linear makeLinear(const Tensor& w, const Tensor& wscale, const Tensor& wzero, const Tensor& bias) {
    if (w.type != INT8 || w.dims.size() != 2) fail(w.name + ": expected an int8 matrix");
    Linear l;
    l.K = int(w.dims[0]);
    l.N = int(w.dims[1]);
    if (l.K % 16 || l.N % kPanel) fail(w.name + ": unsupported shape");
    l.scale = wscale.toFloats();
    l.bias = bias.toFloats();
    if (int(l.scale.size()) != l.N || int(l.bias.size()) != l.N) fail(w.name + ": scale/bias size");
    for (int64_t z : wzero.toInts())
        if (z != 0) fail(w.name + ": asymmetric weights aren't supported");
    std::vector<uint8_t> scratch;
    const int8_t* b = reinterpret_cast<const int8_t*>(w.bytes8(scratch));
    for (int64_t i = 0; i < w.count(); i++)
        // Keeps two products summed in int16 safe on the non-SDOT path.
        if (b[i] == -128) fail(w.name + ": weight -128 isn't supported");
    l.packed.resize(size_t(l.K) * l.N);
    l.colsum.assign(size_t(l.N), 0);
    int8_t* dst = l.packed.data();
    for (int p = 0; p < l.N; p += kPanel)
        for (int k = 0; k < l.K; k += 4)
            for (int c = 0; c < kPanel; c++)
                for (int t = 0; t < 4; t++) *dst++ = b[size_t(k + t) * l.N + p + c];
    for (int k = 0; k < l.K; k++)
        for (int n = 0; n < l.N; n++) l.colsum[size_t(n)] += b[size_t(k) * l.N + n];
    return l;
}

/** One 4-row by 16-column block of int32 sums, any kernel. */
void blockScalar(const int8_t* a, int lda, const int8_t* panel, int K, int32_t acc[kRows][kPanel]) {
    for (int r = 0; r < kRows; r++)
        for (int c = 0; c < kPanel; c++) acc[r][c] = 0;
    for (int k = 0; k < K; k += 4) {
        const int8_t* g = panel + size_t(k / 4) * 64;
        for (int r = 0; r < kRows; r++) {
            const int8_t* ar = a + size_t(r) * lda + k;
            for (int c = 0; c < kPanel; c++) {
                int32_t s = 0;
                for (int t = 0; t < 4; t++) s += int32_t(ar[t]) * g[c * 4 + t];
                acc[r][c] += s;
            }
        }
    }
}

#if defined(__aarch64__)
__attribute__((target("dotprod")))
void blockDot(const int8_t* a, int lda, const int8_t* panel, int K, int32_t acc[kRows][kPanel]) {
    int32x4_t c00 = vdupq_n_s32(0), c01 = c00, c02 = c00, c03 = c00;
    int32x4_t c10 = c00, c11 = c00, c12 = c00, c13 = c00;
    int32x4_t c20 = c00, c21 = c00, c22 = c00, c23 = c00;
    int32x4_t c30 = c00, c31 = c00, c32 = c00, c33 = c00;
    const int8_t* a0 = a;
    const int8_t* a1 = a + lda;
    const int8_t* a2 = a + 2 * lda;
    const int8_t* a3 = a + 3 * lda;
    const int8_t* g = panel;
    for (int k = 0; k < K; k += 16) {
        int8x16_t x0 = vld1q_s8(a0 + k), x1 = vld1q_s8(a1 + k);
        int8x16_t x2 = vld1q_s8(a2 + k), x3 = vld1q_s8(a3 + k);
#define SEEKFRAME_DOT_STEP(L)                                                              \
        {                                                                                  \
            int8x16_t b0 = vld1q_s8(g), b1 = vld1q_s8(g + 16);                             \
            int8x16_t b2 = vld1q_s8(g + 32), b3 = vld1q_s8(g + 48);                        \
            g += 64;                                                                       \
            c00 = vdotq_laneq_s32(c00, b0, x0, L); c01 = vdotq_laneq_s32(c01, b1, x0, L);  \
            c02 = vdotq_laneq_s32(c02, b2, x0, L); c03 = vdotq_laneq_s32(c03, b3, x0, L);  \
            c10 = vdotq_laneq_s32(c10, b0, x1, L); c11 = vdotq_laneq_s32(c11, b1, x1, L);  \
            c12 = vdotq_laneq_s32(c12, b2, x1, L); c13 = vdotq_laneq_s32(c13, b3, x1, L);  \
            c20 = vdotq_laneq_s32(c20, b0, x2, L); c21 = vdotq_laneq_s32(c21, b1, x2, L);  \
            c22 = vdotq_laneq_s32(c22, b2, x2, L); c23 = vdotq_laneq_s32(c23, b3, x2, L);  \
            c30 = vdotq_laneq_s32(c30, b0, x3, L); c31 = vdotq_laneq_s32(c31, b1, x3, L);  \
            c32 = vdotq_laneq_s32(c32, b2, x3, L); c33 = vdotq_laneq_s32(c33, b3, x3, L);  \
        }
        SEEKFRAME_DOT_STEP(0)
        SEEKFRAME_DOT_STEP(1)
        SEEKFRAME_DOT_STEP(2)
        SEEKFRAME_DOT_STEP(3)
#undef SEEKFRAME_DOT_STEP
    }
    vst1q_s32(acc[0], c00); vst1q_s32(acc[0] + 4, c01); vst1q_s32(acc[0] + 8, c02); vst1q_s32(acc[0] + 12, c03);
    vst1q_s32(acc[1], c10); vst1q_s32(acc[1] + 4, c11); vst1q_s32(acc[1] + 8, c12); vst1q_s32(acc[1] + 12, c13);
    vst1q_s32(acc[2], c20); vst1q_s32(acc[2] + 4, c21); vst1q_s32(acc[2] + 8, c22); vst1q_s32(acc[2] + 12, c23);
    vst1q_s32(acc[3], c30); vst1q_s32(acc[3] + 4, c31); vst1q_s32(acc[3] + 8, c32); vst1q_s32(acc[3] + 12, c33);
}

/**
 * Without SDOT: widening multiplies, two products summed in int16 (B never holds -128, so
 * |a·b| ≤ 128·127 and two of them fit), then pairwise into int32. Done as two 8-column halves to
 * stay within the 32 vector registers.
 */
void blockNeon(const int8_t* a, int lda, const int8_t* panel, int K, int32_t acc[kRows][kPanel]) {
    for (int half = 0; half < 2; half++) {
        // acc[r][h]: lanes {col 2h: k-pairs 0-1, 2-3; col 2h+1: k-pairs 0-1, 2-3} of this half.
        int32x4_t s[kRows][4];
        for (auto& row : s)
            for (auto& v : row) v = vdupq_n_s32(0);
        const int8_t* g = panel + half * 32;
        for (int k = 0; k < K; k += 8) {
            // Two K groups: bytes for 8 columns × 4 k each.
            int8x16_t g0a = vld1q_s8(g), g0b = vld1q_s8(g + 16);
            int8x16_t g1a = vld1q_s8(g + 64), g1b = vld1q_s8(g + 80);
            g += 128;
            int8x8_t b0[4] = {vget_low_s8(g0a), vget_high_s8(g0a), vget_low_s8(g0b), vget_high_s8(g0b)};
            int8x8_t b1[4] = {vget_low_s8(g1a), vget_high_s8(g1a), vget_low_s8(g1b), vget_high_s8(g1b)};
            for (int r = 0; r < kRows; r++) {
                int8x8_t ar = vld1_s8(a + size_t(r) * lda + k);
                int8x8_t x0 = vreinterpret_s8_s32(vdup_lane_s32(vreinterpret_s32_s8(ar), 0));
                int8x8_t x1 = vreinterpret_s8_s32(vdup_lane_s32(vreinterpret_s32_s8(ar), 1));
                for (int h = 0; h < 4; h++) {
                    int16x8_t prod = vmull_s8(b0[h], x0);
                    prod = vmlal_s8(prod, b1[h], x1);
                    s[r][h] = vpadalq_s16(s[r][h], prod);
                }
            }
        }
        for (int r = 0; r < kRows; r++) {
            // {c0a, c0b, c1a, c1b} + {c2a, c2b, c3a, c3b} pairwise → {c0, c1, c2, c3}
            int32x4_t lo = vpaddq_s32(s[r][0], s[r][1]);
            int32x4_t hi = vpaddq_s32(s[r][2], s[r][3]);
            vst1q_s32(acc[r] + half * 8, lo);
            vst1q_s32(acc[r] + half * 8 + 4, hi);
        }
    }
}
#endif

Kernel detectKernel() {
#if defined(__aarch64__)
#if defined(__linux__) || defined(__ANDROID__)
    if (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) return Kernel::DotProd;
#elif defined(__APPLE__)
    return Kernel::DotProd;  // every Apple arm64 chip has it (host tests)
#endif
    return Kernel::Neon;
#else
    return Kernel::Scalar;
#endif
}

}  // namespace

/**
 * Runs a job's tasks on the caller plus (threads - 1) workers, which spin briefly between jobs
 * (an encode is ~70 back-to-back jobs) and then sleep.
 */
class ThreadPool {
public:
    explicit ThreadPool(int threads) {
        for (int i = 1; i < threads; i++) workers_.emplace_back([this] { loop(); });
    }
    ~ThreadPool() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            stop_ = true;
            gen_.fetch_add(1);
        }
        cv_.notify_all();
        for (auto& t : workers_) t.join();
    }

    template <class F>
    void run(int tasks, F&& f) {
        if (workers_.empty() || tasks <= 1) {
            for (int i = 0; i < tasks; i++) f(i);
            return;
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            // A worker still finishing the previous job could otherwise take a task of this one.
            while (active_.load(std::memory_order_acquire) > 0) std::this_thread::yield();
            fn_ = [](void* ctx, int i) { (*static_cast<std::remove_reference_t<F>*>(ctx))(i); };
            ctx_ = &f;
            tasks_ = tasks;
            next_.store(0);
            done_.store(0);
            gen_.fetch_add(1, std::memory_order_release);
        }
        cv_.notify_all();
        work(fn_, ctx_, tasks);
        while (done_.load(std::memory_order_acquire) < tasks || active_.load(std::memory_order_acquire) > 0)
            std::this_thread::yield();
    }

private:
    void work(void (*fn)(void*, int), void* ctx, int tasks) {
        for (int i; (i = next_.fetch_add(1)) < tasks;) {
            fn(ctx, i);
            done_.fetch_add(1, std::memory_order_release);
        }
    }

    void loop() {
        uint32_t seen = 0;
        while (true) {
            for (int spin = 0; spin < 4000 && gen_.load(std::memory_order_acquire) == seen; spin++)
                std::this_thread::yield();
            void (*fn)(void*, int);
            void* ctx;
            int tasks;
            {
                std::unique_lock<std::mutex> lock(mu_);
                cv_.wait(lock, [&] { return gen_.load() != seen; });
                if (stop_) return;
                seen = gen_.load();
                fn = fn_;
                ctx = ctx_;
                tasks = tasks_;
                active_.fetch_add(1);
            }
            work(fn, ctx, tasks);
            active_.fetch_sub(1, std::memory_order_release);
        }
    }

    std::vector<std::thread> workers_;
    std::mutex mu_;
    std::condition_variable cv_;
    std::atomic<uint32_t> gen_{0};
    std::atomic<int> next_{0}, done_{0}, active_{0};
    void (*fn_)(void*, int) = nullptr;
    void* ctx_ = nullptr;
    int tasks_ = 0;
    bool stop_ = false;
};

namespace {

// ---------------------------------------------------------------------------------------------
// Elementwise maths.

// e^x for x ≤ 0 as MLAS's softmax computes it: x = m·ln2 + r, e^r by polynomial, 2^m by exponent.
constexpr float kExpLower = -88.3762626647949f, kExpBias = 12582912.0f, kLog2e = 1.44269504088896341f,
    kLn2Hi = -0x1.62e400p-1f, kLn2Lo = -0x1.7f7d1cp-20f, kExpP0 = 0x1.694000p-10f, kExpP1 = 0x1.125edcp-7f,
    kExpP2 = 0x1.555b5ap-5f, kExpP3 = 0x1.555450p-3f, kExpP4 = 0x1.fffff6p-2f, kExpP5 = 1.0f;

inline float expScalar(float v) {
    v = std::max(v, kExpLower);
    float biased = std::fma(v, kLog2e, kExpBias);
    float m = biased - kExpBias;
    v = std::fma(m, kLn2Hi, v);
    v = std::fma(m, kLn2Lo, v);
    uint32_t bits;
    std::memcpy(&bits, &biased, 4);
    bits = (bits << 23) + (127u << 23);
    float scale;
    std::memcpy(&scale, &bits, 4);
    float p = kExpP0;
    p = std::fma(p, v, kExpP1);
    p = std::fma(p, v, kExpP2);
    p = std::fma(p, v, kExpP3);
    p = std::fma(p, v, kExpP4);
    p = std::fma(p, v, kExpP5);
    p = std::fma(p, v, kExpP5);
    return p * scale;
}

#if defined(__aarch64__)
inline float32x4_t vexp(float32x4_t v) {
    v = vmaxq_f32(v, vdupq_n_f32(kExpLower));
    float32x4_t biased = vfmaq_f32(vdupq_n_f32(kExpBias), v, vdupq_n_f32(kLog2e));
    float32x4_t m = vsubq_f32(biased, vdupq_n_f32(kExpBias));
    v = vfmaq_f32(v, m, vdupq_n_f32(kLn2Hi));
    v = vfmaq_f32(v, m, vdupq_n_f32(kLn2Lo));
    uint32x4_t bits = vaddq_u32(vshlq_n_u32(vreinterpretq_u32_f32(biased), 23), vdupq_n_u32(127u << 23));
    float32x4_t p = vdupq_n_f32(kExpP0);
    p = vfmaq_f32(vdupq_n_f32(kExpP1), p, v);
    p = vfmaq_f32(vdupq_n_f32(kExpP2), p, v);
    p = vfmaq_f32(vdupq_n_f32(kExpP3), p, v);
    p = vfmaq_f32(vdupq_n_f32(kExpP4), p, v);
    p = vfmaq_f32(vdupq_n_f32(kExpP5), p, v);
    p = vfmaq_f32(vdupq_n_f32(kExpP5), p, v);
    return vmulq_f32(p, vreinterpretq_f32_u32(bits));
}
#endif

// tanh as ONNX Runtime computes it (MLAS's rational approximation, fused multiply-adds). An int8
// model rounds every activation, and a value that lands on a rounding tie flips with a 1-ulp
// change, so the arithmetic follows the reference instead of std::tanh.
constexpr float kTanhA13 = -2.76076847742355e-16f, kTanhA11 = 2.00018790482477e-13f,
    kTanhA9 = -8.60467152213735e-11f, kTanhA7 = 5.12229709037114e-08f, kTanhA5 = 1.48572235717979e-05f,
    kTanhA3 = 6.37261928875436e-04f, kTanhA1 = 4.89352455891786e-03f, kTanhB6 = 1.19825839466702e-06f,
    kTanhB4 = 1.18534705686654e-04f, kTanhB2 = 2.26843463243900e-03f, kTanhB0 = 4.89352518554385e-03f;

inline float tanhScalar(float x) {
    x = std::min(9.0f, std::max(-9.0f, x));
    float x2 = x * x;
    float p = std::fma(x2, kTanhA13, kTanhA11);
    p = std::fma(p, x2, kTanhA9);
    p = std::fma(p, x2, kTanhA7);
    p = std::fma(p, x2, kTanhA5);
    p = std::fma(p, x2, kTanhA3);
    p = std::fma(p, x2, kTanhA1);
    p = p * x;
    float q = std::fma(x2, kTanhB6, kTanhB4);
    q = std::fma(q, x2, kTanhB2);
    q = std::fma(q, x2, kTanhB0);
    return p / q;
}

#if defined(__aarch64__)
inline float32x4_t vtanh(float32x4_t x) {
    x = vminq_f32(vmaxq_f32(x, vdupq_n_f32(-9.0f)), vdupq_n_f32(9.0f));
    float32x4_t x2 = vmulq_f32(x, x);
    float32x4_t p = vfmaq_f32(vdupq_n_f32(kTanhA11), x2, vdupq_n_f32(kTanhA13));
    p = vfmaq_f32(vdupq_n_f32(kTanhA9), p, x2);
    p = vfmaq_f32(vdupq_n_f32(kTanhA7), p, x2);
    p = vfmaq_f32(vdupq_n_f32(kTanhA5), p, x2);
    p = vfmaq_f32(vdupq_n_f32(kTanhA3), p, x2);
    p = vfmaq_f32(vdupq_n_f32(kTanhA1), p, x2);
    p = vmulq_f32(p, x);
    float32x4_t q = vfmaq_f32(vdupq_n_f32(kTanhB4), x2, vdupq_n_f32(kTanhB6));
    q = vfmaq_f32(vdupq_n_f32(kTanhB2), q, x2);
    q = vfmaq_f32(vdupq_n_f32(kTanhB0), q, x2);
    return vdivq_f32(p, q);
}
#endif

/** ONNX Runtime's FastGelu: ½ x (1 + tanh(x (0.7978845608 + 0.0356774081 x²))), in place. */
void fastGelu(float* x, int n) {
    const float B = 0.7978845608028654f, C = 0.035677408136300125f;
    int i = 0;
#if defined(__aarch64__)
    const float32x4_t vb = vdupq_n_f32(B), vc = vdupq_n_f32(C), half = vdupq_n_f32(0.5f), one = vdupq_n_f32(1.0f);
    for (; i + 4 <= n; i += 4) {
        float32x4_t v = vld1q_f32(x + i);
        float32x4_t t = vtanh(vmulq_f32(v, vaddq_f32(vmulq_f32(vmulq_f32(vc, v), v), vb)));
        vst1q_f32(x + i, vmulq_f32(vmulq_f32(half, v), vaddq_f32(t, one)));
    }
#endif
    for (; i < n; i++) {
        volatile float v = x[i];  // no contraction into fma: match the vector lanes
        float inner = C * v;
        inner = inner * v;
        inner = inner + B;
        float t = tanhScalar(v * inner);
        float h = 0.5f * v;
        x[i] = h * (t + 1.0f);
    }
}

/** softmax in place over n values. */
void softmax(float* s, int n) {
    float mx = s[0];
    for (int j = 1; j < n; j++) mx = std::max(mx, s[j]);
    float sum = 0;
    int j = 0;
#if defined(__aarch64__)
    float32x4_t vsum = vdupq_n_f32(0), vmx = vdupq_n_f32(mx);
    for (; j + 4 <= n; j += 4) {
        float32x4_t e = vexp(vsubq_f32(vld1q_f32(s + j), vmx));
        vst1q_f32(s + j, e);
        vsum = vaddq_f32(vsum, e);
    }
    sum = vaddvq_f32(vsum);
#endif
    for (; j < n; j++) { s[j] = expScalar(s[j] - mx); sum += s[j]; }
    float inv = 1.0f / sum;
    for (j = 0; j < n; j++) s[j] *= inv;
}

/**
 * out[4][16] = alpha · a[4][K] · b[K][16]: rows of [a] [lda] apart, rows of [b] [ldb] apart. The
 * attention products (Q·Kᵀ with Kᵀ packed, and P·V); K is a multiple of 4.
 */
void tile4x16(const float* a, size_t lda, const float* b, size_t ldb, int K, float* out, size_t ldo, float alpha) {
#if defined(__aarch64__)
    float32x4_t c[4][4];
    for (auto& row : c)
        for (auto& v : row) v = vdupq_n_f32(0);
    for (int k = 0; k < K; k += 4) {
        float32x4_t x[4];
        for (int r = 0; r < 4; r++) x[r] = vld1q_f32(a + r * lda + k);
#define SEEKFRAME_F32_STEP(L)                                                     \
        {                                                                         \
            const float* br = b + size_t(k + L) * ldb;                            \
            float32x4_t y0 = vld1q_f32(br), y1 = vld1q_f32(br + 4);               \
            float32x4_t y2 = vld1q_f32(br + 8), y3 = vld1q_f32(br + 12);          \
            for (int r = 0; r < 4; r++) {                                         \
                c[r][0] = vfmaq_laneq_f32(c[r][0], y0, x[r], L);                  \
                c[r][1] = vfmaq_laneq_f32(c[r][1], y1, x[r], L);                  \
                c[r][2] = vfmaq_laneq_f32(c[r][2], y2, x[r], L);                  \
                c[r][3] = vfmaq_laneq_f32(c[r][3], y3, x[r], L);                  \
            }                                                                     \
        }
        SEEKFRAME_F32_STEP(0)
        SEEKFRAME_F32_STEP(1)
        SEEKFRAME_F32_STEP(2)
        SEEKFRAME_F32_STEP(3)
#undef SEEKFRAME_F32_STEP
    }
    float32x4_t va = vdupq_n_f32(alpha);
    for (int r = 0; r < 4; r++)
        for (int v = 0; v < 4; v++) vst1q_f32(out + r * ldo + v * 4, vmulq_f32(c[r][v], va));
#else
    for (int r = 0; r < 4; r++)
        for (int n = 0; n < 16; n++) {
            float acc = 0;
            for (int k = 0; k < K; k++) acc = std::fma(a[r * lda + k], b[size_t(k) * ldb + n], acc);
            out[r * ldo + n] = acc * alpha;
        }
#endif
}

/** LayerNorm of each of [rows] rows of [x] (+ [skip], when given), in place into [x]. */
void layerNorm(float* x, const float* skip, int rows, int H, const float* gamma, const float* beta, float eps) {
    for (int r = 0; r < rows; r++) {
        float* v = x + size_t(r) * H;
        if (skip) {
            const float* s = skip + size_t(r) * H;
            for (int i = 0; i < H; i++) v[i] += s[i];
        }
        double sum = 0, sq = 0;
        for (int i = 0; i < H; i++) { sum += v[i]; sq += double(v[i]) * v[i]; }
        double mean = sum / H;
        double var = std::max(0.0, sq / H - mean * mean);
        float m = float(mean), inv = float(1.0 / std::sqrt(var + eps));
        for (int i = 0; i < H; i++) v[i] = (v[i] - m) * inv * gamma[i] + beta[i];
    }
}

}  // namespace

// ---------------------------------------------------------------------------------------------

struct Model {
    // The file stays mapped: the 42 MB word table is read in place, a row per token.
    void* map = MAP_FAILED;
    size_t mapSize = 0;

    int H = 0, I = 0, heads = 0, vocab = 0, maxPos = 0;
    Kernel kernel = Kernel::Scalar;

    struct Dequant { const uint8_t* q = nullptr; float scale = 0; int zero = 0; };
    Dequant word, type, pos;
    std::vector<uint8_t> typeCopy, posCopy;
    std::vector<int64_t> positionIds;
    std::vector<float> embGamma, embBeta;
    float embEps = 1e-12f;

    struct Layer {
        Linear qkv, attnOut, ffnIn, ffnOut;
        std::vector<float> ln1Gamma, ln1Beta, ln2Gamma, ln2Beta;
        float ln1Eps = 1e-12f, ln2Eps = 1e-12f;
    };
    std::vector<Layer> layers;

    // Scratch, grown to the longest text seen.
    std::vector<float> x, qkv, ctx, tmp, ffn, attnK, attnP;
    std::vector<int8_t> a8;

    ~Model() {
        if (map != MAP_FAILED) munmap(map, mapSize);
    }

    void reserve(int rows) {
        size_t r = size_t(rows);
        if (x.size() >= r * H) return;
        x.resize(r * H);
        qkv.resize(r * 3 * H);
        ctx.resize(r * H);
        tmp.resize(r * H);
        ffn.resize(r * I);
        a8.resize(r * std::max(H, I));
    }

    /**
     * DynamicQuantizeLinear of [rows]×[K] floats into a8 as (q - 128): the scale and zero point
     * cover 0 and the tensor's range, values round half to even. Rows past [rows] up to the next
     * multiple of 4 are zeroed (their products are computed and dropped).
     */
    void quantize(const float* in, int rows, int K, float* scale, int* zero) {
        size_t n = size_t(rows) * K;
        float lo = 0, hi = 0;
        size_t i = 0;
#if defined(__aarch64__)
        float32x4_t vlo = vdupq_n_f32(0), vhi = vdupq_n_f32(0);
        for (; i + 4 <= n; i += 4) {
            float32x4_t v = vld1q_f32(in + i);
            vlo = vminq_f32(vlo, v);
            vhi = vmaxq_f32(vhi, v);
        }
        lo = vminvq_f32(vlo);
        hi = vmaxvq_f32(vhi);
#endif
        for (; i < n; i++) { lo = std::min(lo, in[i]); hi = std::max(hi, in[i]); }
        float s = (hi - lo) / 255.0f;
        if (s == 0) s = 1;
        int zp = int(std::nearbyint(std::min(255.0f, std::max(0.0f, -lo / s))));
        i = 0;
        int8_t* out = a8.data();
#if defined(__aarch64__)
        float32x4_t vs = vdupq_n_f32(s);
        int32x4_t vz = vdupq_n_s32(zp - 128);
        for (; i + 8 <= n; i += 8) {
            int32x4_t q0 = vaddq_s32(vcvtnq_s32_f32(vdivq_f32(vld1q_f32(in + i), vs)), vz);
            int32x4_t q1 = vaddq_s32(vcvtnq_s32_f32(vdivq_f32(vld1q_f32(in + i + 4), vs)), vz);
            int16x8_t q = vcombine_s16(vqmovn_s32(q0), vqmovn_s32(q1));
            vst1_s8(out + i, vqmovn_s16(q));
        }
#endif
        for (; i < n; i++) {
            int q = int(std::nearbyint(in[i] / s)) + zp;
            out[i] = int8_t(std::min(255, std::max(0, q)) - 128);
        }
        int padded = (rows + kRows - 1) / kRows * kRows;
        std::memset(out + n, 0, size_t(padded - rows) * K);
        *scale = s;
        *zero = zp;
    }

    /** out[rows][N] = dequantised a8 · W + bias. */
    void linear(const Linear& w, int rows, float aScale, int aZero, float* out, ThreadPool& pool) {
        const int K = w.K, N = w.N;
        const int blocks = (rows + kRows - 1) / kRows;
        const int panels = N / kPanel;
        const int32_t fix = 128 - aZero;
        const Kernel kern = kernel;
        const int8_t* a = a8.data();
        pool.run(panels, [&](int p) {
            const int8_t* panel = w.packed.data() + size_t(p) * K * kPanel;
            float sc[kPanel], bias[kPanel];
            int32_t corr[kPanel];
            for (int c = 0; c < kPanel; c++) {
                int n = p * kPanel + c;
                sc[c] = aScale * w.scale[n];
                bias[c] = w.bias[n];
                corr[c] = fix * w.colsum[n];
            }
            int32_t acc[kRows][kPanel];
            for (int b = 0; b < blocks; b++) {
                const int8_t* ab = a + size_t(b) * kRows * K;
#if defined(__aarch64__)
                if (kern == Kernel::DotProd) blockDot(ab, K, panel, K, acc);
                else if (kern == Kernel::Neon) blockNeon(ab, K, panel, K, acc);
                else blockScalar(ab, K, panel, K, acc);
#else
                (void)kern;
                blockScalar(ab, K, panel, K, acc);
#endif
                int last = std::min(kRows, rows - b * kRows);
                for (int r = 0; r < last; r++) {
                    float* o = out + size_t(b * kRows + r) * N + p * kPanel;
                    for (int c = 0; c < kPanel; c++) o[c] = float(acc[r][c] + corr[c]) * sc[c] + bias[c];
                }
            }
        });
    }

    /**
     * Multi-head self-attention over qkv ([rows][3H]) into ctx ([rows][H]); every token visible.
     * Per head: Kᵀ packed, scores = Q·Kᵀ/√d in 4×16 tiles, softmax by row, ctx = P·V in 4×16 tiles.
     */
    void attention(int rows, ThreadPool& pool) {
        const int d = H / heads;
        const float alpha = 1.0f / std::sqrt(float(d));
        const size_t stride = size_t(3) * H;
        const int rp = (rows + 3) / 4 * 4;      // rows of Q and P (qkv and ctx hold this many)
        const int cp = (rows + 15) / 16 * 16;   // columns of Kᵀ and P
        const size_t ktSize = size_t(d) * cp, pSize = size_t(rp) * cp;
        if (attnK.size() < heads * ktSize) attnK.resize(heads * ktSize);
        if (attnP.size() < heads * pSize) attnP.resize(heads * pSize);
        pool.run(heads, [&](int h) {
            float* kt = attnK.data() + h * ktSize;
            float* P = attnP.data() + h * pSize;
            const float* Q = qkv.data() + h * d;
            const float* K = qkv.data() + H + h * d;
            const float* V = qkv.data() + 2 * H + h * d;
            for (int t = 0; t < d; t++)
                for (int j = 0; j < cp; j++) kt[size_t(t) * cp + j] = j < rows ? K[j * stride + t] : 0.0f;
            for (int i = 0; i < rp; i += 4)
                for (int j = 0; j < cp; j += 16)
                    tile4x16(Q + i * stride, stride, kt + j, size_t(cp), d, P + size_t(i) * cp + j, size_t(cp), alpha);
            for (int i = 0; i < rp; i++) {
                float* row = P + size_t(i) * cp;
                if (i < rows) softmax(row, rows);
                // Padding: no weight on missing keys, and finite rows for missing queries.
                for (int j = i < rows ? rows : 0; j < cp; j++) row[j] = 0.0f;
            }
            for (int i = 0; i < rp; i += 4)
                for (int c = 0; c < d; c += 16)
                    tile4x16(P + size_t(i) * cp, size_t(cp), V + c, stride, rp, ctx.data() + size_t(i) * H + h * d + c, size_t(H), 1.0f);
        });
    }

    void embed(const int32_t* ids, int rows, float* out, ThreadPool& pool) {
        reserve((rows + kRows - 1) / kRows * kRows);
        for (int r = 0; r < rows; r++) {
            int id = ids[r];
            if (id < 0 || id >= vocab) id = 3;  // <unk>
            int64_t position = positionIds[size_t(r)];
            const uint8_t* w = word.q + size_t(id) * H;
            const uint8_t* t = type.q;  // token type 0
            const uint8_t* p = pos.q + size_t(position) * H;
            float* v = x.data() + size_t(r) * H;
            for (int i = 0; i < H; i++) {
                float wv = float(int(w[i]) - word.zero) * word.scale;
                float tv = float(int(t[i]) - type.zero) * type.scale;
                float pv = float(int(p[i]) - pos.zero) * pos.scale;
                v[i] = (wv + tv) + pv;
            }
        }
        layerNorm(x.data(), nullptr, rows, H, embGamma.data(), embBeta.data(), embEps);

        float s;
        int z;
        for (const Layer& l : layers) {
            quantize(x.data(), rows, H, &s, &z);
            linear(l.qkv, rows, s, z, qkv.data(), pool);
            attention(rows, pool);
            quantize(ctx.data(), rows, H, &s, &z);
            linear(l.attnOut, rows, s, z, tmp.data(), pool);
            layerNorm(x.data(), tmp.data(), rows, H, l.ln1Gamma.data(), l.ln1Beta.data(), l.ln1Eps);
            quantize(x.data(), rows, H, &s, &z);
            linear(l.ffnIn, rows, s, z, ffn.data(), pool);
            const int chunk = 8;
            pool.run((rows + chunk - 1) / chunk, [&](int c) {
                int r0 = c * chunk, r1 = std::min(rows, r0 + chunk);
                fastGelu(ffn.data() + size_t(r0) * I, (r1 - r0) * I);
            });
            quantize(ffn.data(), rows, I, &s, &z);
            linear(l.ffnOut, rows, s, z, tmp.data(), pool);
            layerNorm(x.data(), tmp.data(), rows, H, l.ln2Gamma.data(), l.ln2Beta.data(), l.ln2Eps);
        }

        // Mean over tokens, then unit length.
        std::vector<double> mean(size_t(H), 0.0);
        for (int r = 0; r < rows; r++)
            for (int i = 0; i < H; i++) mean[size_t(i)] += x[size_t(r) * H + i];
        double norm = 0;
        for (int i = 0; i < H; i++) { mean[size_t(i)] /= rows; norm += mean[size_t(i)] * mean[size_t(i)]; }
        norm = std::sqrt(norm);
        for (int i = 0; i < H; i++) out[i] = float(norm > 0 ? mean[size_t(i)] / norm : 0.0);
    }

    /** Reads the graph and checks it is the encoder this file knows how to run. */
    void build(Bytes file);
};

void Model::build(Bytes file) {
    Bytes graph;
    {
        Proto r(file);
        while (r.next()) {
            if (r.field() == 7 && r.wire() == 2) graph = r.bytes();
            else r.skip();
        }
    }
    if (!graph.p) fail("no graph");
    std::unordered_map<std::string, Tensor> init;
    std::vector<Node> nodes;
    {
        Proto r(graph);
        while (r.next()) {
            if (r.field() == 1 && r.wire() == 2) nodes.push_back(parseNode(r.bytes()));
            else if (r.field() == 5 && r.wire() == 2) {
                Tensor t = tensorFrom(r.bytes());
                std::string name = t.name;
                init.emplace(std::move(name), std::move(t));
            } else r.skip();
        }
    }
    std::unordered_map<std::string, const Node*> producer;
    for (const Node& n : nodes)
        for (const std::string& o : n.out) producer[o] = &n;
    auto tensor = [&](const std::string& name) -> const Tensor& {
        auto it = init.find(name);
        if (it == init.end()) fail("missing initializer " + name);
        return it->second;
    };
    auto constant = [&](const std::string& name) -> std::vector<int64_t> {
        auto it = init.find(name);
        if (it != init.end()) return it->second.toInts();
        auto p = producer.find(name);
        if (p == producer.end() || p->second->op != "Constant" || !p->second->tensors.count("value"))
            fail("missing constant " + name);
        return p->second->tensors.at("value").toInts();
    };
    auto only = [&](const char* op, size_t expect) {
        std::vector<const Node*> found;
        for (const Node& n : nodes)
            if (n.op == op) found.push_back(&n);
        if (expect && found.size() != expect) fail(std::string("unexpected number of ") + op);
        return found;
    };

    // Only these ops, so nothing in the graph is silently skipped.
    static const char* known[] = {"Constant", "Cast", "Shape", "Gather", "ReduceSum", "Unsqueeze",
        "Slice", "DequantizeLinear", "Add", "LayerNormalization", "DynamicQuantizeLinear",
        "QAttention", "MatMulInteger", "Mul", "SkipLayerNormalization", "FastGelu"};
    for (const Node& n : nodes)
        if (std::find_if(std::begin(known), std::end(known), [&](const char* k) { return n.op == k; }) == std::end(known))
            fail("unsupported op " + n.op);

    // Embeddings: three quantized tables, each Gather → DequantizeLinear.
    auto table = [&](const Node* gather, Dequant& out, std::vector<uint8_t>& copy) {
        const Tensor& q = tensor(gather->input(0));
        if (q.type != UINT8 || q.dims.size() != 2) fail(q.name + ": expected a uint8 table");
        const Node* dq = nullptr;
        for (const Node& n : nodes)
            if (n.op == "DequantizeLinear" && n.input(0) == gather->out[0]) dq = &n;
        if (!dq) fail(q.name + ": no DequantizeLinear");
        auto sc = tensor(dq->input(1)).toFloats();
        auto zp = tensor(dq->input(2)).toInts();
        if (sc.size() != 1 || zp.size() != 1) fail(q.name + ": expected one scale");
        out.q = q.bytes8(copy);
        out.scale = sc[0];
        out.zero = int(zp[0]);
        return q.dims;
    };
    const Node *wordG = nullptr, *typeG = nullptr, *posG = nullptr;
    for (const Node* g : only("Gather", 0)) {
        if (!init.count(g->input(0))) continue;  // the shape Gather
        if (g->input(1) == "input_ids") wordG = g;
        else if (g->input(1) == "token_type_ids") typeG = g;
        else posG = g;
    }
    if (!wordG || !typeG || !posG) fail("embedding tables not found");
    std::vector<uint8_t> wordCopy;
    auto wd = table(wordG, word, wordCopy);
    if (!wordCopy.empty()) fail("word table must be raw data");
    auto td = table(typeG, type, typeCopy);
    if (!typeCopy.empty()) type.q = typeCopy.data();
    auto pd = table(posG, pos, posCopy);
    if (!posCopy.empty()) pos.q = posCopy.data();
    H = int(wd[1]);
    vocab = int(wd[0]);
    if (td[1] != H || pd[1] != H) fail("embedding widths differ");

    // Position ids: Slice(constant ids, starts) up to the text's length.
    {
        auto sl = producer.find(posG->input(1));
        if (sl == producer.end() || sl->second->op != "Slice") fail("position ids: expected Slice");
        auto ids = constant(sl->second->input(0));
        auto starts = constant(sl->second->input(1));
        if (starts.size() != 1) fail("position ids: one start");
        positionIds.assign(ids.begin() + std::min<int64_t>(int64_t(ids.size()), starts[0]), ids.end());
        maxPos = int(std::min<int64_t>(int64_t(positionIds.size()), pd[0]));
        for (int64_t p : positionIds)
            if (p < 0 || p >= pd[0]) fail("position id out of range");
    }

    auto ln = only("LayerNormalization", 1)[0];
    embGamma = tensor(ln->input(1)).toFloats();
    embBeta = tensor(ln->input(2)).toFloats();
    if (ln->floats.count("epsilon")) embEps = ln->floats.at("epsilon");
    if (int(embGamma.size()) != H) fail("embedding LayerNorm width");

    // Encoder layers, in graph order.
    auto qatt = only("QAttention", 0);
    auto mmi = only("MatMulInteger", qatt.size() * 3);
    auto sln = only("SkipLayerNormalization", qatt.size() * 2);
    auto gelu = only("FastGelu", qatt.size());
    if (qatt.empty()) fail("no layers");
    // The per-channel weight scale of a MatMulInteger is the initializer in the Mul that also
    // takes its input's dynamic scale.
    auto weightScale = [&](const Node* mm) -> const Tensor& {
        auto dq = producer.find(mm->input(0));
        if (dq == producer.end() || dq->second->op != "DynamicQuantizeLinear") fail("MatMulInteger input");
        const std::string& aScale = dq->second->out.at(1);
        for (const Node& n : nodes)
            if (n.op == "Mul" && n.in.size() == 2) {
                if (n.input(0) == aScale && init.count(n.input(1))) return tensor(n.input(1));
                if (n.input(1) == aScale && init.count(n.input(0))) return tensor(n.input(0));
            }
        fail("no weight scale for " + mm->input(1));
    };
    for (size_t li = 0; li < qatt.size(); li++) {
        const Node* qa = qatt[li];
        Layer l;
        int nh = int(qa->ints.count("num_heads") ? qa->ints.at("num_heads") : 0);
        if (nh <= 0 || (li > 0 && nh != heads)) fail("num_heads");
        heads = nh;
        if (qa->input(5).empty() || producer.find(qa->input(5)) == producer.end()
            || producer.at(qa->input(5))->op != "ReduceSum") fail("QAttention mask");
        if (qa->in.size() > 8 && !qa->input(8).empty()) fail("QAttention past state");
        l.qkv = makeLinear(tensor(qa->input(1)), tensor(qa->input(4)), tensor(qa->input(7)), tensor(qa->input(2)));
        const Node* m0 = mmi[li * 3];
        const Node* m1 = mmi[li * 3 + 1];
        const Node* m2 = mmi[li * 3 + 2];
        const Node* s0 = sln[li * 2];
        const Node* s1 = sln[li * 2 + 1];
        const Node* g = gelu[li];
        l.attnOut = makeLinear(tensor(m0->input(1)), weightScale(m0), tensor(m0->input(3)), tensor(s0->input(4)));
        l.ffnIn = makeLinear(tensor(m1->input(1)), weightScale(m1), tensor(m1->input(3)), tensor(g->input(1)));
        l.ffnOut = makeLinear(tensor(m2->input(1)), weightScale(m2), tensor(m2->input(3)), tensor(s1->input(4)));
        l.ln1Gamma = tensor(s0->input(2)).toFloats();
        l.ln1Beta = tensor(s0->input(3)).toFloats();
        l.ln2Gamma = tensor(s1->input(2)).toFloats();
        l.ln2Beta = tensor(s1->input(3)).toFloats();
        if (s0->floats.count("epsilon")) l.ln1Eps = s0->floats.at("epsilon");
        if (s1->floats.count("epsilon")) l.ln2Eps = s1->floats.at("epsilon");
        if (l.qkv.K != H || l.qkv.N != 3 * H || l.attnOut.K != H || l.attnOut.N != H
            || l.ffnIn.K != H || l.ffnOut.N != H || l.ffnOut.K != l.ffnIn.N) fail("layer shapes");
        I = l.ffnIn.N;
        layers.push_back(std::move(l));
    }
    if (H % heads || (H / heads) % 16) fail("heads");
}

std::unique_ptr<Encoder> Encoder::load(const char* path, int threads, std::string* error) {
    try {
        auto m = std::make_unique<Model>();
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) fail(std::string("can't open ") + path);
        struct stat st {};
        if (fstat(fd, &st) != 0 || st.st_size <= 0) { close(fd); fail("can't read model size"); }
        m->mapSize = size_t(st.st_size);
        m->map = mmap(nullptr, m->mapSize, PROT_READ, MAP_PRIVATE, fd, 0);
        close(fd);
        if (m->map == MAP_FAILED) fail("can't map model");
        m->kernel = detectKernel();
        if (const char* force = getenv("SEEKFRAME_MINILM_KERNEL")) {  // host tests
            if (!strcmp(force, "scalar")) m->kernel = Kernel::Scalar;
#if defined(__aarch64__)
            if (!strcmp(force, "neon")) m->kernel = Kernel::Neon;
#endif
        }
        m->build(Bytes{static_cast<const uint8_t*>(m->map), m->mapSize});
        // The weights now live repacked in memory; only the embedding tables are still read from
        // the mapping, so let the kernel drop the pages the load touched.
        madvise(m->map, m->mapSize, MADV_DONTNEED);
        auto e = std::unique_ptr<Encoder>(new Encoder());
        e->model_ = std::move(m);
        e->pool_ = std::make_unique<ThreadPool>(std::max(1, threads));
        return e;
    } catch (const std::exception& ex) {
        if (error) *error = ex.what();
        return nullptr;
    }
}

Encoder::~Encoder() = default;

int Encoder::dim() const { return model_->H; }

const char* Encoder::kernel() const {
    switch (model_->kernel) {
        case Kernel::DotProd: return "dotprod";
        case Kernel::Neon: return "neon";
        default: return "scalar";
    }
}

void Encoder::embed(const int32_t* ids, int n, float* out) {
    n = std::max(0, std::min(n, model_->maxPos));
    if (n == 0) {
        std::fill(out, out + model_->H, 0.0f);
        return;
    }
    model_->embed(ids, n, out, *pool_);
}

}  // namespace minilm
