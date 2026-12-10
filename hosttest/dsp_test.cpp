// Host-Test der DSP-Kette:  g++ -O2 -std=c++17 -I../app/src/main/cpp dsp_test.cpp -o dsp_test && ./dsp_test
#include "dsp.h"
#include <cstdio>
#include <cstdlib>
#include <chrono>
using namespace kdsp;
static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL: "); printf(__VA_ARGS__); printf("\n"); } else { printf("ok:   "); printf(__VA_ARGS__); printf("\n"); } } while (0)

static void allOff(Processor& p) {
    p.setParam(P_LOWCUT_HZ, 0); p.setParam(P_EQ_ON, 0); p.setParam(P_COMP_ON, 0);
    p.setParam(P_DELAY_ON, 0); p.setParam(P_REVERB_ON, 0);
}
static float rmsSine(Processor& p, float f, float amp, float sr, int ch = 0) {
    int N = (int)sr; std::vector<float> in(N * 2), out(N * 2);
    for (int i = 0; i < N; i++) { in[2*i] = amp * std::sin(2 * M_PI * f * i / sr); in[2*i+1] = 0; }
    for (int o = 0; o < N; o += 256) p.process(&in[2*o], 2, &out[2*o], 2, std::min(256, N - o));
    double s = 0; int n = 0;
    for (int i = N / 2; i < N; i++) { s += out[2*i+ch] * out[2*i+ch]; n++; }
    return std::sqrt(s / n);
}
int main() {
    for (float sr : {44100.f, 48000.f, 96000.f}) {
        printf("--- %g Hz ---\n", sr);
        { Processor p; allOff(p); p.prepare(sr);
          float r = rmsSine(p, 1000, 0.25f, sr);
          CHECK(std::fabs(r - 0.25f / std::sqrt(2.f)) < 0.002f, "Bypass unity (rms %.4f)", r); }
        { Processor p; allOff(p); p.setParam(P_EQ_ON, 1); p.setParam(P_EQ_LOW_DB, 6); p.prepare(sr);
          float g = 20 * std::log10(rmsSine(p, 40, 0.1f, sr) / (0.1f / std::sqrt(2.f)));
          CHECK(std::fabs(g - 6) < 0.7f, "Low-Shelf +6 dB bei 40 Hz -> %.2f dB", g);
          g = 20 * std::log10(rmsSine(p, 4000, 0.1f, sr) / (0.1f / std::sqrt(2.f)));
          CHECK(std::fabs(g) < 0.3f, "Low-Shelf neutral bei 4 kHz -> %.2f dB", g); }
        { Processor p; allOff(p); p.setParam(P_EQ_ON, 1); p.setParam(P_EQ_MID_DB, -9); p.setParam(P_EQ_MID_HZ, 2000); p.prepare(sr);
          float g = 20 * std::log10(rmsSine(p, 2000, 0.1f, sr) / (0.1f / std::sqrt(2.f)));
          CHECK(std::fabs(g + 9) < 0.3f, "Mid-Peak -9 dB bei 2 kHz -> %.2f dB", g); }
        { Processor p; allOff(p); p.setParam(P_EQ_ON, 1); p.setParam(P_EQ_HIGH_DB, 8); p.prepare(sr);
          float g = 20 * std::log10(rmsSine(p, 16000, 0.05f, sr) / (0.05f / std::sqrt(2.f)));
          CHECK(std::fabs(g - 8) < 1.0f, "High-Shelf +8 dB bei 16 kHz -> %.2f dB", g); }
        { Processor p; allOff(p); p.setParam(P_LOWCUT_HZ, 120); p.prepare(sr);
          float g = 20 * std::log10(rmsSine(p, 30, 0.1f, sr) / (0.1f / std::sqrt(2.f)));
          CHECK(g < -20, "Low-Cut 120 Hz daempft 30 Hz -> %.1f dB", g); }
        { Processor p; allOff(p); p.setParam(P_COMP_ON, 1); p.setParam(P_COMP_THRESH_DB, -20); p.setParam(P_COMP_RATIO, 4); p.prepare(sr);
          // Sinus mit 0 dBFS Peak*0.5 = -6 dBFS: 14 dB ueber Threshold -> GR = 14*(1-1/4) = 10.5 dB
          float g = 20 * std::log10(rmsSine(p, 1000, 0.5f, sr) / (0.5f / std::sqrt(2.f)));
          CHECK(g < -7 && g > -11, "Kompressor 4:1 -> %.1f dB (GR-Meter %.1f)", g, p.meterGr.load()); }
        { Processor p; allOff(p); p.setParam(P_DELAY_ON, 1); p.setParam(P_DELAY_TIME_MS, 250); p.setParam(P_DELAY_MIX, 1); p.setParam(P_DELAY_FEEDBACK, 0); p.prepare(sr);
          int N = (int)sr; std::vector<float> in(N, 0), out(N * 2);
          // erst einschwingen lassen (Zeit-Glaettung), dann Impuls
          for (int o = 0; o < N; o += 128) p.process(&in[o], 1, &out[2*o], 2, std::min(128, N - o));
          in[0] = 0.5f;
          for (int o = 0; o < N; o += 128) p.process(&in[o], 1, &out[2*o], 2, std::min(128, N - o));
          int best = 1; for (int i = 2; i < N; i++) if (std::fabs(out[2*i]) > std::fabs(out[2*best])) best = i;
          CHECK(std::abs(best - (int)(0.25f * sr)) <= 2 && std::fabs(out[2*best]) > 0.4f, "Delay-Echo bei %.1f ms (Pegel %.2f)", 1000.f * best / sr, out[2*best]); }
        { Processor p; allOff(p); p.setParam(P_REVERB_ON, 1); p.setParam(P_REVERB_MIX, 1); p.setParam(P_REVERB_SIZE, 0.7f); p.prepare(sr);
          int N = (int)sr * 3; std::vector<float> in(N, 0), out(N * 2);
          for (int i = 0; i < (int)(0.05f * sr); i++) in[i] = 0.5f * ((rand() / (float)RAND_MAX) * 2 - 1);
          for (int o = 0; o < N; o += 192) p.process(&in[o], 1, &out[2*o], 2, std::min(192, N - o));
          auto e = [&](float t0, float t1) { double s = 0; for (int i = t0 * sr; i < (int)(t1 * sr); i++) s += out[2*i] * out[2*i] + out[2*i+1] * out[2*i+1]; return s; };
          double early = e(0.1f, 0.4f), late = e(2.5f, 2.9f); bool nan = false, diff = false;
          for (int i = 0; i < N; i++) { if (!(out[2*i] == out[2*i])) nan = true; if (out[2*i] != out[2*i+1]) diff = true; }
          CHECK(early > 1e-3 && late < early * 0.05 && !nan && diff, "Reverb: Fahne klingt ab, Stereo (frueh %.4f, spaet %.6f)", early, late); }
        { Processor p; p.setParam(P_GAIN1_DB, 30); p.setParam(P_DELAY_ON, 1); p.setParam(P_DELAY_FEEDBACK, 0.9f); p.setParam(P_REVERB_SIZE, 1); p.setParam(P_REVERB_MIX, 1); p.setParam(P_MASTER_DB, 12); p.prepare(sr);
          float mx = 0; bool nan = false; int N = (int)sr * 5; std::vector<float> in(512), out(512);
          for (int o = 0; o < N; o += 256) { for (int i = 0; i < 512; i++) in[i] = (rand() / (float)RAND_MAX) * 2 - 1;
            p.process(in.data(), 2, out.data(), 2, 256); for (float v : out) { if (!(v == v)) nan = true; mx = std::max(mx, std::fabs(v)); } }
          CHECK(!nan && mx <= 1.0f, "Worst-Case stabil, Limiter haelt (max %.3f)", mx); }
        { // Tonhöhenerkennung: obertonreicher Ton (Stimme-ähnlich) bei verschiedenen Frequenzen
          double worst = 0; bool all = true;
          for (float f : {82.41f, 110.f, 146.83f, 220.f, 329.63f, 440.f, 587.33f, 880.f, 1046.5f}) {
            Processor p; allOff(p); p.prepare(sr);
            int N = (int)(sr * 0.4f); std::vector<float> in(N), out(N * 2);
            for (int i = 0; i < N; i++) { double ph = 2 * M_PI * f * i / sr;
              in[i] = 0.2f * (std::sin(ph) + 0.6 * std::sin(2 * ph + 0.5) + 0.4 * std::sin(3 * ph + 1.1) + 0.2 * std::sin(4 * ph)); }
            for (int o = 0; o < N; o += 256) p.process(&in[o], 1, &out[2*o], 2, std::min(256, N - o));
            float hz = p.readPitch();
            double cents = hz > 0 ? 1200 * std::log2(hz / f) : 9999;
            if (std::fabs(cents) > 5) { all = false; printf("      %.2f Hz -> %.2f Hz (%.1f ct)\n", f, hz, cents); }
            worst = std::max(worst, std::fabs(cents));
          }
          CHECK(all, "Tonhoehe 82-1047 Hz erkannt (max. Abweichung %.2f Cent)", worst); }
        { Processor p; allOff(p); p.prepare(sr);
          int N = (int)(sr * 0.4f); std::vector<float> in(N, 0.f), out(N * 2);
          for (int o = 0; o < N; o += 256) p.process(&in[o], 1, &out[2*o], 2, std::min(256, N - o));
          float silent = p.readPitch();
          for (int i = 0; i < N; i++) in[i] = 0.3f * ((rand() / (float)RAND_MAX) * 2 - 1);
          for (int o = 0; o < N; o += 256) p.process(&in[o], 1, &out[2*o], 2, std::min(256, N - o));
          float noise = p.readPitch();
          CHECK(silent == 0 && noise == 0, "Stille und Rauschen -> kein Ton (%.1f / %.1f)", silent, noise); }
        { // Kanalzuordnung: 4-Kanal-Eingang, Signal nur auf Kanal 3
          Processor p; allOff(p); p.setParam(P_SRC1, 3); p.setParam(P_SRC2, 0); p.prepare(sr);
          int N = (int)(sr * 0.5f); std::vector<float> in(N * 4, 0.f), out(N * 2);
          for (int i = 0; i < N; i++) in[i * 4 + 2] = 0.25f * std::sin(2 * M_PI * 1000 * i / sr);
          for (int o = 0; o < N; o += 256) p.process(&in[o * 4], 4, &out[2*o], 2, std::min(256, N - o));
          double a = 0; for (int i = N / 2; i < N; i++) a += out[2*i] * out[2*i]; a = std::sqrt(a / (N / 2));
          float m3 = p.chMeter[2].load(), m1 = p.chMeter[0].load();
          Processor q; allOff(q); q.setParam(P_SRC1, 1); q.setParam(P_SRC2, 2); q.prepare(sr);
          for (int o = 0; o < N; o += 256) q.process(&in[o * 4], 4, &out[2*o], 2, std::min(256, N - o));
          double b = 0; for (int i = N / 2; i < N; i++) b += out[2*i] * out[2*i]; b = std::sqrt(b / (N / 2));
          Processor r; allOff(r); r.setParam(P_SRC1, 5); r.prepare(sr);   // Kanal existiert nicht
          for (int o = 0; o < N; o += 256) r.process(&in[o * 4], 4, &out[2*o], 2, std::min(256, N - o));
          CHECK(std::fabs(a - 0.1768) < 0.003 && b < 1e-6 && out[2*(N-1)] == 0 && m3 > 0.24f && m1 == 0,
                "Kanalzuordnung: Eingang 3 -> %.4f, Eingang 1+2 -> %.6f, Kanalpegel 3 = %.2f", a, b, m3); }
        { // Kein Verbiegen unterhalb −1 dBFS (früher Soft-Clip ab −3 dBFS)
          Processor p; allOff(p); p.prepare(sr);
          int N = (int)(sr * 0.5f); std::vector<float> in(N * 2, 0.f), out(N * 2);
          for (int i = 0; i < N; i++) in[2*i] = 0.85f * std::sin(2 * M_PI * 440 * i / sr);
          for (int o = 0; o < N; o += 256) p.process(&in[2*o], 2, &out[2*o], 2, std::min(256, N - o));
          float err = 0; for (int i = N / 2; i < N; i++) err = std::max(err, std::fabs(out[2*i] - in[2*i]));
          CHECK(err < 0.002f, "Sinus 0,85 unverzerrt (max. Abweichung %.4f)", err);
          for (int i = 0; i < N; i++) in[2*i] = 2.0f * std::sin(2 * M_PI * 440 * i / sr);
          Processor q; allOff(q); q.prepare(sr);
          for (int o = 0; o < N; o += 256) q.process(&in[2*o], 2, &out[2*o], 2, std::min(256, N - o));
          float mx = 0; for (int i = N / 2; i < N; i++) mx = std::max(mx, std::fabs(out[2*i]));
          CHECK(mx <= 0.9f && mx > 0.85f, "Limiter: +6 dBFS Eingang -> Spitze %.3f", mx); }
        { Processor p; p.setParam(P_MUTE, 1); p.prepare(sr);
          float r = rmsSine(p, 500, 0.5f, sr); CHECK(r < 1e-4f, "Mute -> Stille (rms %.6f)", r); }
        { Processor p; p.setParam(P_DELAY_ON, 1); p.prepare(sr);
          int N = (int)sr * 10; std::vector<float> in(960, 0.1f), out(960);
          auto t = std::chrono::steady_clock::now();
          for (int o = 0; o < N; o += 480) p.process(in.data(), 2, out.data(), 2, 480);
          double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count();
          printf("info: 10 s Audio in %.0f ms (%.1f %% Echtzeit auf diesem Rechner)\n", ms, ms / 100.0); }
    }
    printf(fails ? "\n%d FEHLER\n" : "\nALLE TESTS OK\n", fails);
    return fails;
}
