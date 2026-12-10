// Goldkehle – DSP-Kette (plattformunabhängig, header-only)
// Signalweg: Mic 1/2 Gain -> Low-Cut -> 3-Band-EQ -> Kompressor -> Delay -> Reverb -> Master -> Limiter
#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace kdsp {

// ACHTUNG: Reihenfolge muss mit enum class P in Params.kt übereinstimmen!
enum Param : int {
    P_GAIN1_DB = 0,
    P_GAIN2_DB,
    P_SRC1,              // Eingangskanal des Interface für Mikrofon 1 (1..8, 0 = aus)
    P_SRC2,              // Eingangskanal des Interface für Mikrofon 2 (1..8, 0 = aus)
    P_LOWCUT_HZ,         // < 20 = aus
    P_EQ_ON,
    P_EQ_LOW_DB,
    P_EQ_MID_DB,
    P_EQ_MID_HZ,
    P_EQ_HIGH_DB,
    P_COMP_ON,
    P_COMP_THRESH_DB,
    P_COMP_RATIO,
    P_COMP_ATTACK_MS,
    P_COMP_RELEASE_MS,
    P_COMP_MAKEUP_DB,
    P_DELAY_ON,
    P_DELAY_TIME_MS,
    P_DELAY_FEEDBACK,    // 0..0.9
    P_DELAY_MIX,         // 0..1
    P_REVERB_ON,
    P_REVERB_SIZE,       // 0..1
    P_REVERB_DAMP,       // 0..1
    P_REVERB_MIX,        // 0..1
    P_MASTER_DB,
    P_MUTE,
    P_TEST_TONE,         // 1 = Testton (440 Hz, -20 dBFS) auf den Ausgang, unabhängig von Stumm/Master
    P_COUNT
};

static const float kDefaults[P_COUNT] = {
    0, 0, 1, 2, 80,
    1, 0, 0, 1000, 0,
    1, -18, 3, 10, 150, 0,
    0, 300, 0.3f, 0.25f,
    1, 0.6f, 0.5f, 0.25f,
    0, 0, 0};

inline float dbToLin(float db) { return std::pow(10.0f, db * 0.05f); }

// Schnelle Näherungen für den Kompressor (Fehler < 0,01 dB), spart viel Rechenzeit
inline float fastLog2(float x) {
    uint32_t i; std::memcpy(&i, &x, 4);
    uint32_t m = (i & 0x007FFFFFu) | 0x3f000000u;
    float mf; std::memcpy(&mf, &m, 4);
    float y = (float)i * 1.1920928955078125e-7f;
    return y - 124.22551499f - 1.498030302f * mf - 1.72587999f / (0.3520887068f + mf);
}
inline float fastPow2(float p) {
    float offset = p < 0 ? 1.0f : 0.0f;
    float clipp = p < -126.0f ? -126.0f : p;
    int w = (int)clipp;
    float z = clipp - (float)w + offset;
    uint32_t i = (uint32_t)((float)(1 << 23) * (clipp + 121.2740575f + 27.7280233f / (4.84252568f - z) - 1.49012907f * z));
    float f; std::memcpy(&f, &i, 4);
    return f;
}
inline float fastLinToDb(float x) { return 6.0205999f * fastLog2(x); }
inline float fastDbToLin(float db) { return fastPow2(db * 0.16609640f); }

struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;

    inline float process(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
    void reset() { z1 = z2 = 0; }
    void set(double B0, double B1, double B2, double A0, double A1, double A2) {
        b0 = (float)(B0 / A0); b1 = (float)(B1 / A0); b2 = (float)(B2 / A0);
        a1 = (float)(A1 / A0); a2 = (float)(A2 / A0);
    }
    void highpass(double sr, double f, double q) {
        double w = 2.0 * M_PI * f / sr, c = std::cos(w), al = std::sin(w) / (2.0 * q);
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void peak(double sr, double f, double q, double db) {
        double A = std::pow(10.0, db / 40.0);
        double w = 2.0 * M_PI * f / sr, c = std::cos(w), al = std::sin(w) / (2.0 * q);
        set(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
    }
    void lowShelf(double sr, double f, double db) {
        double A = std::pow(10.0, db / 40.0);
        double w = 2.0 * M_PI * f / sr, c = std::cos(w), al = std::sin(w) / 2.0 * std::sqrt(2.0);
        double sq = 2.0 * std::sqrt(A) * al;
        set(A * ((A + 1) - (A - 1) * c + sq), 2 * A * ((A - 1) - (A + 1) * c),
            A * ((A + 1) - (A - 1) * c - sq),
            (A + 1) + (A - 1) * c + sq, -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - sq);
    }
    void highShelf(double sr, double f, double db) {
        double A = std::pow(10.0, db / 40.0);
        double w = 2.0 * M_PI * f / sr, c = std::cos(w), al = std::sin(w) / 2.0 * std::sqrt(2.0);
        double sq = 2.0 * std::sqrt(A) * al;
        set(A * ((A + 1) + (A - 1) * c + sq), -2 * A * ((A - 1) + (A + 1) * c),
            A * ((A + 1) + (A - 1) * c - sq),
            (A + 1) - (A - 1) * c + sq, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sq);
    }
};

// Feed-forward-Kompressor mit Soft-Knee (6 dB)
struct Compressor {
    float thresh = -18, ratio = 3, makeup = 0;
    float attCoef = 0, relCoef = 0;
    float env = 0;          // aktuelle Gain-Reduction in dB (<= 0)

    void setTimes(float sr, float attackMs, float releaseMs) {
        attCoef = std::exp(-1.0f / (0.001f * std::max(0.1f, attackMs) * sr));
        relCoef = std::exp(-1.0f / (0.001f * std::max(1.0f, releaseMs) * sr));
    }
    inline float process(float x) {
        const float W = 6.0f;
        float xdb = fastLinToDb(std::max(std::fabs(x), 1e-6f));
        float over = xdb - thresh;
        float slope = 1.0f / std::max(1.0f, ratio) - 1.0f;
        float gr;
        if (2.0f * over < -W) gr = 0.0f;
        else if (2.0f * std::fabs(over) <= W) { float t = over + W * 0.5f; gr = slope * t * t / (2.0f * W); }
        else gr = slope * over;
        float c = gr < env ? attCoef : relCoef;
        env = c * env + (1.0f - c) * gr;
        return x * fastDbToLin(env + makeup);
    }
};

// Mono-Delay mit geglätteter Zeit und gedämpftem Feedback
struct Delay {
    std::vector<float> buf;
    int w = 0;
    double cur = 0, smooth = 0.001;   // double: float würde bei langen Zeiten vor dem Ziel hängen bleiben
    float lp = 0, lpCoef = 0.5f;

    void prepare(float sr) {
        buf.assign((size_t)(sr * 2.1f) + 8, 0.0f);
        w = 0; lp = 0; cur = 0.3 * sr;
        lpCoef = 1.0f - std::exp(-2.0f * (float)M_PI * 4500.0f / sr);
        smooth = 1.0 - std::exp(-1.0 / (0.08 * sr));
    }
    inline float process(float x, float targetSamples, float feedback) {
        const int n = (int)buf.size();
        cur += smooth * ((double)targetSamples - cur);
        double rp = (double)w - cur;
        while (rp < 0) rp += (double)n;
        int i0 = (int)rp;
        float fr = (float)(rp - (double)i0);
        if (i0 >= n) i0 -= n;
        int i1 = i0 + 1; if (i1 >= n) i1 = 0;
        float d = buf[i0] + fr * (buf[i1] - buf[i0]);
        lp += lpCoef * (d - lp);
        buf[w] = x + lp * feedback + 1e-20f;
        if (++w >= n) w = 0;
        return d;
    }
};

// Freeverb (Jezar, Public Domain) – Mono rein, Stereo raus
struct Reverb {
    struct Comb {
        std::vector<float> b; int i = 0; float store = 0;
        inline float process(float x, float fb, float d1, float d2) {
            float y = b[i];
            store = y * d2 + store * d1 + 1e-20f;
            b[i] = x + store * fb;
            if (++i >= (int)b.size()) i = 0;
            return y;
        }
    };
    struct Allpass {
        std::vector<float> b; int i = 0;
        inline float process(float x) {
            float bo = b[i];
            float y = bo - x;
            b[i] = x + bo * 0.5f + 1e-20f;
            if (++i >= (int)b.size()) i = 0;
            return y;
        }
    };
    Comb combL[8], combR[8];
    Allpass apL[4], apR[4];

    void prepare(float sr) {
        static const int ct[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int at[4] = {556, 441, 341, 225};
        const float s = sr / 44100.0f;
        for (int k = 0; k < 8; k++) {
            combL[k].b.assign((size_t)std::max(1.0f, ct[k] * s), 0.0f);
            combR[k].b.assign((size_t)std::max(1.0f, (ct[k] + 23) * s), 0.0f);
            combL[k].i = combR[k].i = 0; combL[k].store = combR[k].store = 0;
        }
        for (int k = 0; k < 4; k++) {
            apL[k].b.assign((size_t)std::max(1.0f, at[k] * s), 0.0f);
            apR[k].b.assign((size_t)std::max(1.0f, (at[k] + 23) * s), 0.0f);
            apL[k].i = apR[k].i = 0;
        }
    }
    inline void process(float x, float size, float damp, float& l, float& r) {
        const float fb = size * 0.28f + 0.7f;
        const float d1 = damp * 0.4f, d2 = 1.0f - d1;
        const float in = x * 0.015f;
        float L = 0, R = 0;
        for (int k = 0; k < 8; k++) {
            L += combL[k].process(in, fb, d1, d2);
            R += combR[k].process(in, fb, d1, d2);
        }
        for (int k = 0; k < 4; k++) { L = apL[k].process(L); R = apR[k].process(R); }
        l = L * 3.0f; r = R * 3.0f;
    }
};

// ---------------------------------------------------------------- Tonhöhenerkennung

// Ringpuffer: der Audio-Thread schreibt, die Anzeige liest (lock-frei, ein Schreiber)
struct PitchTap {
    static const uint32_t N = 16384;   // Zweierpotenz
    float buf[N];
    std::atomic<uint32_t> w{0};
    PitchTap() { clear(); }
    void clear() { for (uint32_t i = 0; i < N; i++) buf[i] = 0; }
    inline void push(float x) {
        uint32_t i = w.load(std::memory_order_relaxed);
        buf[i & (N - 1)] = x;
        w.store(i + 1, std::memory_order_relaxed);
    }
};

// YIN-Algorithmus. x: n Samples bei Abtastrate sr. Rückgabe: Grundfrequenz in Hz, 0 = kein Ton.
inline float detectPitch(const float* x, int n, float sr, float fmin = 65.0f, float fmax = 1200.0f) {
    const int kMaxTau = 512;
    int tauMax = std::min(std::min((int)(sr / fmin), n / 2), kMaxTau - 2);
    int tauMin = std::max(2, (int)(sr / fmax));
    if (tauMax <= tauMin + 2) return 0;
    const int W = n - tauMax;

    double mean = 0;
    for (int i = 0; i < n; i++) mean += x[i];
    mean /= n;
    double energy = 0;
    for (int i = 0; i < n; i++) { double v = x[i] - mean; energy += v * v; }
    if (std::sqrt(energy / n) < 0.003) return 0;          // unter ca. -50 dBFS: Stille

    float d[kMaxTau];
    d[0] = 1;
    double run = 0;
    for (int tau = 1; tau <= tauMax; tau++) {
        double sum = 0;
        for (int j = 0; j < W; j++) { double df = (double)x[j] - (double)x[j + tau]; sum += df * df; }
        run += sum;
        d[tau] = run > 0 ? (float)(sum * tau / run) : 1.0f;
    }
    int best = -1;
    for (int tau = tauMin; tau < tauMax; tau++) {
        if (d[tau] < 0.15f) {
            while (tau + 1 < tauMax && d[tau + 1] < d[tau]) tau++;
            best = tau;
            break;
        }
    }
    if (best < 0) {                                       // kein klarer Treffer: globales Minimum
        int g = tauMin;
        for (int tau = tauMin; tau < tauMax; tau++) if (d[tau] < d[g]) g = tau;
        if (d[g] > 0.3f) return 0;
        best = g;
    }
    float t = (float)best;
    if (best > 1 && best < tauMax) {                      // parabolische Interpolation
        float a = d[best - 1], b = d[best], c = d[best + 1];
        float den = a - 2 * b + c;
        if (std::fabs(den) > 1e-9f) t += 0.5f * (a - c) / den;
    }
    float f = sr / t;
    return (f >= fmin * 0.9f && f <= fmax * 1.1f) ? f : 0.0f;
}

// Letzte Sicherung gegen digitales Clipping (greift dank Limiter praktisch nie)
inline float softClip(float x) {
    float a = std::fabs(x);
    if (a <= 0.95f) return x;
    float y = 0.95f + 0.05f * std::tanh((a - 0.95f) / 0.05f);
    return x < 0 ? -y : y;
}

class Processor {
public:
    std::atomic<float> params[P_COUNT];
    std::atomic<float> meterIn{0}, meterOut{0}, meterGr{0};
    static const int kMaxCh = 8;
    std::atomic<float> chMeter[kMaxCh];                 // Pegel je Eingangskanal (roh)
    PitchTap tap;

    Processor() {
        for (int i = 0; i < P_COUNT; i++) params[i].store(kDefaults[i]);
        for (int c = 0; c < kMaxCh; c++) chMeter[c].store(0);
    }

    void setParam(int id, float v) { if (id >= 0 && id < P_COUNT) params[id].store(v); }

    // Vor dem Start des Audiostreams aufrufen (nicht im Audio-Thread)
    void prepare(float sampleRate) {
        sr = sampleRate;
        hp.reset(); lo.reset(); mid.reset(); hi.reset();
        comp.env = 0;
        delay.prepare(sr);
        reverb.prepare(sr);
        tap.clear();
        k = 1.0f - std::exp(-1.0f / (0.01f * sr));
        for (int i = 0; i < P_COUNT; i++) cache[i] = NAN;   // erzwingt Neuberechnung
        g1 = g2 = master = dSend = dMix = rSend = rMix = 0;
        limGain = 1.0f;
        limRel = 1.0f - std::exp(-1.0f / (0.08f * sr));
    }

    // in: interleaved (inCh Kanäle), out: interleaved (outCh Kanäle)
    void process(const float* in, int inCh, float* out, int outCh, int frames) {
        float p[P_COUNT];
        for (int i = 0; i < P_COUNT; i++) p[i] = params[i].load(std::memory_order_relaxed);
        updateCoefs(p);

        int src1 = (int)(p[P_SRC1] + 0.5f), src2 = (int)(p[P_SRC2] + 0.5f);
        if (src1 < 0 || src1 > inCh) src1 = 0;
        if (src2 < 0 || src2 > inCh) src2 = 0;
        const int idx1 = src1 > 0 ? src1 - 1 : 0, idx2 = src2 > 0 ? src2 - 1 : 0;
        const float tg1 = src1 ? dbToLin(p[P_GAIN1_DB]) : 0.0f;
        const float tg2 = src2 ? dbToLin(p[P_GAIN2_DB]) : 0.0f;

        // Rohpegel je Eingangskanal (zum Zuordnen der Eingänge)
        const int nm = std::min(inCh, (int)kMaxCh);
        for (int c = 0; c < nm; c++) {
            float pk = 0;
            for (int i = 0; i < frames; i++) pk = std::max(pk, std::fabs(in[i * inCh + c]));
            if (pk > chMeter[c].load(std::memory_order_relaxed)) chMeter[c].store(pk, std::memory_order_relaxed);
        }
        const float tMaster = p[P_MUTE] > 0.5f ? 0.0f : dbToLin(p[P_MASTER_DB]);
        const float tTone = p[P_TEST_TONE] > 0.5f ? 0.1f : 0.0f;
        const double toneInc = 2.0 * M_PI * 440.0 / sr;
        const bool dOn = p[P_DELAY_ON] > 0.5f, rOn = p[P_REVERB_ON] > 0.5f;
        const float tdSend = dOn ? 1.0f : 0.0f, tdMix = dOn ? p[P_DELAY_MIX] : 0.0f;
        const float trSend = rOn ? 1.0f : 0.0f, trMix = rOn ? p[P_REVERB_MIX] : 0.0f;
        const bool lowcut = p[P_LOWCUT_HZ] >= 20.0f;
        const bool eqOn = p[P_EQ_ON] > 0.5f, compOn = p[P_COMP_ON] > 0.5f;
        const float dSamples = std::min(std::max(p[P_DELAY_TIME_MS], 1.0f), 2000.0f) * 0.001f * sr;
        const float dFb = std::min(std::max(p[P_DELAY_FEEDBACK], 0.0f), 0.95f);
        const float rSize = p[P_REVERB_SIZE], rDamp = p[P_REVERB_DAMP];

        float pkIn = 0, pkOut = 0, minGr = 0;
        for (int i = 0; i < frames; i++) {
            g1 += k * (tg1 - g1); g2 += k * (tg2 - g2); master += k * (tMaster - master);
            dSend += k * (tdSend - dSend); dMix += k * (tdMix - dMix);
            rSend += k * (trSend - rSend); rMix += k * (trMix - rMix);

            float x = in[i * inCh + idx1] * g1 + in[i * inCh + idx2] * g2;
            if (!(x == x)) x = 0;                       // NaN-Schutz
            pkIn = std::max(pkIn, std::fabs(x));

            if (lowcut) x = hp.process(x);
            tap.push(x);
            if (eqOn) x = hi.process(mid.process(lo.process(x)));
            if (compOn) { x = comp.process(x); minGr = std::min(minGr, comp.env); }
            else comp.env = 0;

            float d = delay.process(x * dSend, dSamples, dFb) * dMix;
            float wl, wr;
            reverb.process((x + d) * rSend, rSize, rDamp, wl, wr);

            tone += k * (tTone - tone);
            float t = 0;
            if (tone > 1e-5f) {
                t = tone * (float)std::sin(tonePhase);
                tonePhase += toneInc;
                if (tonePhase > 2.0 * M_PI) tonePhase -= 2.0 * M_PI;
            }
            float l = (x + d + wl * rMix) * master + t;
            float r = (x + d + wr * rMix) * master + t;
            // Limiter (−1 dBFS, Stereo gekoppelt): sofortiger Einsatz, weiches Loslassen
            const float pk = std::max(std::fabs(l), std::fabs(r));
            const float want = pk > kLimCeil ? kLimCeil / pk : 1.0f;
            if (want < limGain) limGain = want;
            else limGain += limRel * (want - limGain);
            l = softClip(l * limGain);
            r = softClip(r * limGain);
            pkOut = std::max(pkOut, std::max(std::fabs(l), std::fabs(r)));

            float* o = out + i * outCh;
            if (outCh >= 2) { o[0] = l; o[1] = r; for (int c = 2; c < outCh; c++) o[c] = 0; }
            else o[0] = 0.5f * (l + r);
        }
        if (pkIn > meterIn.load(std::memory_order_relaxed)) meterIn.store(pkIn, std::memory_order_relaxed);
        if (pkOut > meterOut.load(std::memory_order_relaxed)) meterOut.store(pkOut, std::memory_order_relaxed);
        if (minGr < meterGr.load(std::memory_order_relaxed)) meterGr.store(minGr, std::memory_order_relaxed);
    }

    // Aktuelle Tonhöhe der Stimme in Hz (0 = kein Ton). Nicht im Audio-Thread aufrufen.
    float readPitch() {
        const int n = 1536;
        const int dec = std::max(1, (int)(sr / 22050.0f + 0.01f));   // auf ca. 22-24 kHz reduzieren
        if ((uint32_t)(n * dec) >= PitchTap::N) return 0;
        float x[n];
        uint32_t pos = tap.w.load(std::memory_order_relaxed) - (uint32_t)(n * dec);
        for (int i = 0; i < n; i++) {
            float a = 0;
            for (int k = 0; k < dec; k++) a += tap.buf[(pos++) & (PitchTap::N - 1)];
            x[i] = a / (float)dec;
        }
        return detectPitch(x, n, sr / (float)dec);
    }

private:
    float sr = 48000, k = 0.002f;
    float cache[P_COUNT];
    Biquad hp, lo, mid, hi;
    Compressor comp;
    Delay delay;
    Reverb reverb;
    float g1 = 0, g2 = 0, master = 0, dSend = 0, dMix = 0, rSend = 0, rMix = 0, tone = 0;
    static constexpr float kLimCeil = 0.891f;   // −1 dBFS
    float limGain = 1.0f, limRel = 0.0003f;
    double tonePhase = 0;

    static bool changed(float a, float b) { return !(a == b); }   // true auch bei NaN

    void updateCoefs(const float* p) {
        if (changed(p[P_LOWCUT_HZ], cache[P_LOWCUT_HZ])) {
            if (p[P_LOWCUT_HZ] >= 20.0f) hp.highpass(sr, p[P_LOWCUT_HZ], 0.707);
        }
        if (changed(p[P_EQ_LOW_DB], cache[P_EQ_LOW_DB])) lo.lowShelf(sr, 120.0, p[P_EQ_LOW_DB]);
        if (changed(p[P_EQ_MID_DB], cache[P_EQ_MID_DB]) || changed(p[P_EQ_MID_HZ], cache[P_EQ_MID_HZ]))
            mid.peak(sr, std::min(std::max(p[P_EQ_MID_HZ], 100.0f), 0.4f * sr), 1.0, p[P_EQ_MID_DB]);
        if (changed(p[P_EQ_HIGH_DB], cache[P_EQ_HIGH_DB])) hi.highShelf(sr, 8000.0, p[P_EQ_HIGH_DB]);
        if (changed(p[P_COMP_ATTACK_MS], cache[P_COMP_ATTACK_MS]) ||
            changed(p[P_COMP_RELEASE_MS], cache[P_COMP_RELEASE_MS]))
            comp.setTimes(sr, p[P_COMP_ATTACK_MS], p[P_COMP_RELEASE_MS]);
        comp.thresh = p[P_COMP_THRESH_DB];
        comp.ratio = p[P_COMP_RATIO];
        comp.makeup = p[P_COMP_MAKEUP_DB];
        for (int i = 0; i < P_COUNT; i++) cache[i] = p[i];
    }
};

}  // namespace kdsp
