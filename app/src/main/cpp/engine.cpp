// Goldkehle – Audio-Engine (AAudio, Full-Duplex) + JNI
// Ausgang läuft per Callback, der Eingang wird darin nicht-blockierend gelesen.
// Der Eingang kann im laufenden Betrieb allein neu geöffnet werden (restartInput),
// ohne den Ausgang anzuhalten – nötig auf Geräten, deren Audiosystem den
// Aufnahmekanal zwischendurch verwirft.
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "Goldkehle", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "Goldkehle", __VA_ARGS__)
#define UAC_LOGI LOGI
#define UAC_LOGE LOGE

#include "dsp.h"
#include "usb_uac.h"

namespace {

const int kChunk = 1024;   // max. Frames pro Verarbeitungsblock
const int kMaxIn = 8;      // max. Eingangskanäle

const int kUsbDirect = -1;  // inDevice-Wert für den eigenen USB-Treiber

struct OpenCfg {
    int inDevice = 0, outDevice = 0, inChannels = 2, sdk = 28;
    int preset = -1;        // -1 = automatisch, 0 = ohne Vorgabe, sonst AAudio-Preset
    bool lowLatency = true;
    int sampleRate = 0;     // 0 = automatisch (wie das Ausgabegerät), sonst fest
    int usbBufferMs = 0;    // 0 = automatisch, sonst Ziel-Puffer des USB-Treibers in ms
    int usbBlockMs = 2;     // Dauer einer USB-Übertragung in ms
};

struct Engine {
    std::mutex lock;
    AAudioStream* in = nullptr;                 // gehört dem Steuer-Thread
    AAudioStream* out = nullptr;
    std::atomic<AAudioStream*> inLive{nullptr}; // was der Audio-Callback benutzen darf
    std::atomic<int> cbBusy{0};
    kdsp::Processor proc;
    std::vector<float> buf;
    std::atomic<int> inCh{1};
    int outCh = 2;
    std::atomic<int> drain{0};
    int64_t maxBacklog = 2048;
    // FIFO für den Android-Eingang (nur Audio-Thread, außer wenn der Eingang abgekoppelt ist)
    std::vector<float> fifo;
    int fifoFill = 0;
    bool inPrimed = false;
    int64_t inTarget = 2048;                   // Ziel-Füllstand in Frames
    std::atomic<int> underruns{0};             // Puffer-Unterläufe (hörbare Lücken)
    std::atomic<bool> disconnected{false};
    std::atomic<bool> running{false};
    std::atomic<bool> inputError{false};       // Fehler-Callback des Eingangs
    std::atomic<int64_t> stallFrames{0};       // Frames ohne echtes Eingangssignal am Stück
    int sampleRate = 48000;
    int outBurst = 192, inBurst = 192;
    OpenCfg cfg;
    std::string info = "gestoppt";

    // Eigener USB-Treiber
    uac::Capture usb;
    std::atomic<bool> usbLive{false};          // Callback darf aus dem USB-Ring lesen
    bool usbPrimed = false;                    // nur Audio-Thread
    int64_t usbTarget = 960;                   // Ziel-Füllstand des Rings in Frames
};

Engine gEngine;

aaudio_data_callback_result_t onAudio(AAudioStream*, void* user, void* audioData, int32_t numFrames) {
    auto* e = static_cast<Engine*>(user);
    auto* out = static_cast<float*>(audioData);
    float* buf = e->buf.data();
    const int outCh = e->outCh;

    e->cbBusy.store(1);
    const bool usb = e->usbLive.load();
    AAudioStream* in = usb ? nullptr : e->inLive.load();
    const int inCh = e->inCh.load();

    if (usb) {
        // Eigener USB-Treiber: aus dem Ringpuffer lesen. Der Füllstand wird auf usbTarget
        // gehalten (Interface und Ausgang haben getrennte Uhren).
        int done = 0;
        while (done < numFrames) {
            const int n = std::min(numFrames - done, kChunk);
            int got = 0;
            int64_t avail = e->usb.available();
            if (!e->usbPrimed && avail >= e->usbTarget) e->usbPrimed = true;
            if (e->usbPrimed) {
                if (avail > e->usbTarget + 2 * n + 1024) {
                    e->usb.skip(avail - e->usbTarget);          // Interface läuft voraus
                    avail = e->usbTarget;
                }
                if (avail >= n) { e->usb.read(buf, n); got = n; }
                else { e->usbPrimed = false; e->underruns.fetch_add(1, std::memory_order_relaxed); }  // neu füllen
            }
            bool live = false;
            for (int i = 0, m = got * inCh; i < m; i++) if (buf[i] != 0.0f) { live = true; break; }
            if (live) e->stallFrames.store(0, std::memory_order_relaxed);
            else e->stallFrames.fetch_add(n, std::memory_order_relaxed);
            if (got < n) memset(buf + got * inCh, 0, sizeof(float) * (size_t)(n - got) * (size_t)inCh);
            e->proc.process(buf, inCh, out + done * outCh, outCh, n);
            done += n;
        }
        e->cbBusy.store(0);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    if (in && e->drain.load(std::memory_order_relaxed) > 0) {
        // Direkt nach dem (Neu-)Start: aufgelaufene Eingangsdaten verwerfen -> minimale Latenz
        e->drain.fetch_sub(1, std::memory_order_relaxed);
        while (AAudioStream_read(in, buf, kChunk, 0) > 0) {}
        in = nullptr;                           // diesen Block ohne Eingang verarbeiten
    }

    // Android-Eingang: alles Verfügbare in einen Zwischenpuffer (FIFO) holen und daraus mit
    // festem Ziel-Füllstand lesen. Ein- und Ausgang arbeiten oft mit unterschiedlichen
    // Blockgrößen (z. B. 1024 vs. 960) – ohne Puffer entstehen dabei Lücken (Knackser).
    if (in) {
        const int fifoCap = (int)(e->fifo.size() / (size_t)std::max(inCh, 1));
        for (int guard = 0; guard < 32; guard++) {
            int space = fifoCap - e->fifoFill;
            if (space < kChunk) break;
            int got = AAudioStream_read(in, buf, kChunk, 0);
            if (got <= 0) break;
            memcpy(&e->fifo[(size_t)e->fifoFill * inCh], buf, sizeof(float) * (size_t)got * inCh);
            e->fifoFill += got;
            if (got < kChunk) break;
        }
        // Eingang läuft voraus (getrennte Uhren): auf Ziel-Füllstand kürzen
        if (e->fifoFill > e->inTarget + 2LL * numFrames + e->inBurst) {
            const int drop = e->fifoFill - (int)e->inTarget;
            memmove(e->fifo.data(), &e->fifo[(size_t)drop * inCh], sizeof(float) * (size_t)(e->fifoFill - drop) * inCh);
            e->fifoFill -= drop;
        }
        if (!e->inPrimed && e->fifoFill >= e->inTarget) e->inPrimed = true;
    }

    int done = 0;
    int fifoPos = 0;
    while (done < numFrames) {
        int n = std::min(numFrames - done, kChunk);
        int got = 0;
        if (in) {
            if (e->inPrimed) {
                if (e->fifoFill - fifoPos >= n) {
                    memcpy(buf, &e->fifo[(size_t)fifoPos * inCh], sizeof(float) * (size_t)n * inCh);
                    fifoPos += n;
                    got = n;
                } else {
                    e->inPrimed = false;                        // Unterlauf: neu füllen
                    e->underruns.fetch_add(1, std::memory_order_relaxed);
                }
            }
            // Ein echtes Interface rauscht immer minimal: exakt 0.0 heißt, dass der
            // Eingang hängt oder vom System stummgeschaltet wurde.
            bool live = false;
            for (int i = 0, m = got * inCh; i < m; i++) if (buf[i] != 0.0f) { live = true; break; }
            if (live) e->stallFrames.store(0, std::memory_order_relaxed);
            else e->stallFrames.fetch_add(n, std::memory_order_relaxed);
        }
        if (got < n) memset(buf + got * inCh, 0, sizeof(float) * (size_t)(n - got) * (size_t)inCh);
        e->proc.process(buf, inCh, out + done * outCh, outCh, n);   // Hall/Echo klingen weiter aus
        done += n;
    }
    if (fifoPos > 0) {
        memmove(e->fifo.data(), &e->fifo[(size_t)fifoPos * inCh], sizeof(float) * (size_t)(e->fifoFill - fifoPos) * inCh);
        e->fifoFill -= fifoPos;
    }
    e->cbBusy.store(0);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void onError(AAudioStream* stream, void* user, aaudio_result_t error) {
    auto* e = static_cast<Engine*>(user);
    if (stream == e->out) {
        LOGE("Ausgang-Fehler: %s", AAudio_convertResultToText(error));
        e->disconnected.store(true);
    } else {
        LOGE("Eingang-Fehler: %s", AAudio_convertResultToText(error));
        e->inputError.store(true);
    }
}

void closeStream(AAudioStream*& s) {
    if (!s) return;
    AAudioStream_requestStop(s);
    aaudio_stream_state_t next = AAUDIO_STREAM_STATE_UNINITIALIZED;
    AAudioStream_waitForStateChange(s, AAUDIO_STREAM_STATE_STOPPING, &next, 300 * 1000000LL);
    AAudioStream_close(s);
    s = nullptr;
}

// Eingang für den Callback sperren und warten, bis kein Callback ihn mehr benutzt
void detachInput(Engine& e) {
    e.inLive.store(nullptr);
    e.usbLive.store(false);
    for (int i = 0; i < 400 && e.cbBusy.load(); i++) usleep(500);
}

void stopLocked(Engine& e) {
    e.running.store(false);
    detachInput(e);
    closeStream(e.out);   // danach läuft kein Callback mehr
    closeStream(e.in);
    e.usb.stop();
}

int fail(Engine& e, const char* what, aaudio_result_t r) {
    e.info = std::string(what) + ": " + AAudio_convertResultToText(r);
    LOGE("%s", e.info.c_str());
    stopLocked(e);
    return -1;
}

// Öffnet den Eingang mit der Abtastrate des Ausgangs. Probiert die gewünschte Kanalzahl,
// dann 2, dann 1 – jeweils mit dem gewählten Aufnahme-Modus und notfalls ohne.
aaudio_result_t openInput(Engine& e, AAudioStream** stream) {
    const OpenCfg& c = e.cfg;
    int preset = c.preset;
    // Android 9: GENERIC statt VOICE_RECOGNITION – auf TV-Boxen leitet VOICE_RECOGNITION
    // den Eingang sonst auf das Mikrofon der Fernbedienung um.
    if (preset < 0) preset = c.sdk >= 29 ? AAUDIO_INPUT_PRESET_VOICE_PERFORMANCE
                                         : AAUDIO_INPUT_PRESET_GENERIC;
    const int presets[2] = {preset, 0};
    const int want = std::min(std::max(c.inChannels, 1), kMaxIn);
    const int chTry[3] = {want, 2, 1};

    aaudio_result_t r = AAUDIO_ERROR_INTERNAL;
    *stream = nullptr;
    for (int ci = 0; ci < 3 && r != AAUDIO_OK; ci++) {
        if (ci > 0 && chTry[ci] >= want) continue;      // nur kleinere Kanalzahlen nachprobieren
        for (int attempt = 0; attempt < 2 && r != AAUDIO_OK; attempt++) {
            if (attempt == 1 && presets[0] == 0) break;
            AAudioStreamBuilder* b = nullptr;
            r = AAudio_createStreamBuilder(&b);
            if (r != AAUDIO_OK) return r;
            AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_INPUT);
            AAudioStreamBuilder_setPerformanceMode(
                b, c.lowLatency ? AAUDIO_PERFORMANCE_MODE_LOW_LATENCY : AAUDIO_PERFORMANCE_MODE_NONE);
            AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
            AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
            AAudioStreamBuilder_setSampleRate(b, e.sampleRate);
            AAudioStreamBuilder_setChannelCount(b, chTry[ci]);
            if (presets[attempt] != 0) AAudioStreamBuilder_setInputPreset(b, presets[attempt]);
            if (c.inDevice > 0) AAudioStreamBuilder_setDeviceId(b, c.inDevice);
            AAudioStreamBuilder_setErrorCallback(b, onError, &e);
            r = AAudioStreamBuilder_openStream(b, stream);
            AAudioStreamBuilder_delete(b);
            if (r != AAUDIO_OK) {
                LOGE("Eingang %d Kanäle, Modus %d: %s", chTry[ci], presets[attempt], AAudio_convertResultToText(r));
                *stream = nullptr;
            } else if (AAudioStream_getFormat(*stream) != AAUDIO_FORMAT_PCM_FLOAT) {
                AAudioStream_close(*stream);
                *stream = nullptr;
                r = AAUDIO_ERROR_INVALID_FORMAT;
            } else {
                LOGI("Eingang geöffnet: %d Kanäle, Modus %d, Leistungsmodus %d",
                     AAudioStream_getChannelCount(*stream), presets[attempt],
                     AAudioStream_getPerformanceMode(*stream));
            }
        }
    }
    return r;
}

void updateInfo(Engine& e) {
    char txt[240];
    const double ms = 1000.0 / std::max(e.sampleRate, 1);
    if (e.cfg.inDevice == kUsbDirect) {
        snprintf(txt, sizeof(txt), "%d Hz · USB direkt: %d Kanäle · USB-Puffer %.1f ms (Block %d ms) · Ausgang %.1f ms%s",
                 e.sampleRate, e.inCh.load(), e.usbTarget * ms, e.cfg.usbBlockMs, e.outBurst * ms,
                 e.cfg.lowLatency ? "" : " · normale Latenz");
    } else {
        snprintf(txt, sizeof(txt), "%d Hz · Eingang: %d Kanäle · Eingangspuffer %.1f ms · Blöcke %d/%d%s",
                 e.sampleRate, e.inCh.load(), e.inTarget * ms, e.inBurst, e.outBurst,
                 e.cfg.lowLatency ? "" : " · normale Latenz");
    }
    e.info = txt;
}

// FIFO des Android-Eingangs zurücksetzen (nur bei abgekoppeltem Eingang aufrufen)
void resetFifo(Engine& e) {
    e.fifo.assign((size_t)16384 * kMaxIn, 0.0f);
    e.fifoFill = 0;
    e.inPrimed = false;
    const int64_t autoTarget = (int64_t)e.inBurst + e.outBurst;
    e.inTarget = e.cfg.usbBufferMs > 0
        ? std::max<int64_t>((int64_t)e.cfg.usbBufferMs * e.sampleRate / 1000, e.inBurst)
        : autoTarget;
    e.inTarget = std::min<int64_t>(e.inTarget, 12000);
}

// USB-Aufnahme mit der Abtastrate des Ausgangs starten und für den Callback freigeben
int startUsbLocked(Engine& e) {
    std::string err;
    e.inputError.store(false);
    e.stallFrames.store(0);
    if (!e.usb.start(e.sampleRate, e.cfg.usbBlockMs, err)) {
        e.info = "USB-Treiber: " + err;
        LOGE("%s", e.info.c_str());
        return -1;
    }
    e.usb.error.store(false);
    e.inCh.store(e.usb.channels());
    e.inBurst = e.usb.framesPerUrb();
    const int64_t minTarget = (int64_t)e.usb.framesPerUrb() + 32;
    if (e.cfg.usbBufferMs > 0)
        e.usbTarget = std::max<int64_t>((int64_t)e.cfg.usbBufferMs * e.sampleRate / 1000, minTarget);
    else
        e.usbTarget = (int64_t)e.outBurst + 4LL * e.usb.framesPerUrb();   // USB liefert gleichmäßig in kleinen Blöcken
    e.usbPrimed = false;
    e.usbLive.store(true);
    return 0;
}

// Eingang neu starten, Ausgang läuft weiter
int restartInputLocked(Engine& e) {
    if (!e.out) return -1;
    if (e.cfg.inDevice == kUsbDirect) {
        detachInput(e);
        e.usb.stop();
        return startUsbLocked(e);
    }
    detachInput(e);
    closeStream(e.in);
    e.inputError.store(false);
    e.stallFrames.store(0);
    AAudioStream* s = nullptr;
    aaudio_result_t r = openInput(e, &s);
    if (r != AAUDIO_OK) { LOGE("Eingang-Neustart fehlgeschlagen: %s", AAudio_convertResultToText(r)); return -1; }
    r = AAudioStream_requestStart(s);
    if (r != AAUDIO_OK) { AAudioStream_close(s); return -1; }
    e.in = s;
    e.inBurst = AAudioStream_getFramesPerBurst(s);
    e.inCh.store(std::min(AAudioStream_getChannelCount(s), kMaxIn));
    e.drain.store(4);
    resetFifo(e);
    e.inLive.store(s);
    LOGI("Eingang neu gestartet");
    return 0;
}

int startLocked(Engine& e, const OpenCfg& cfg) {
    stopLocked(e);
    e.cfg = cfg;
    e.disconnected.store(false);
    e.inputError.store(false);
    e.stallFrames.store(0);
    e.underruns.store(0);
    aaudio_result_t r;

    // ---- Ausgang ----
    AAudioStreamBuilder* b = nullptr;
    r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK) return fail(e, "Builder", r);
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(
        b, cfg.lowLatency ? AAUDIO_PERFORMANCE_MODE_LOW_LATENCY : AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(b, 2);
    if (cfg.sampleRate > 0) AAudioStreamBuilder_setSampleRate(b, cfg.sampleRate);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
    if (cfg.outDevice > 0) AAudioStreamBuilder_setDeviceId(b, cfg.outDevice);
    AAudioStreamBuilder_setDataCallback(b, onAudio, &e);
    AAudioStreamBuilder_setErrorCallback(b, onError, &e);
    r = AAudioStreamBuilder_openStream(b, &e.out);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) return fail(e, "Ausgang", r);
    if (AAudioStream_getFormat(e.out) != AAUDIO_FORMAT_PCM_FLOAT)
        return fail(e, "Format", AAUDIO_ERROR_INVALID_FORMAT);

    e.sampleRate = AAudioStream_getSampleRate(e.out);
    e.outBurst = AAudioStream_getFramesPerBurst(e.out);
    e.outCh = AAudioStream_getChannelCount(e.out);
    // Nur im schnellen Pfad verkleinern; im normalen Pfad (z. B. vom Gerät verweigert)
    // bleibt die Standardgröße, sonst gibt es Aussetzer am Ausgang.
    if (AAudioStream_getPerformanceMode(e.out) == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY)
        AAudioStream_setBufferSizeInFrames(e.out, e.outBurst * (cfg.lowLatency ? 2 : 4));
    LOGI("Ausgang geöffnet: Gerät %d, %d Hz, %d Kanäle", AAudioStream_getDeviceId(e.out),
         e.sampleRate, e.outCh);

    e.buf.assign((size_t)kChunk * kMaxIn, 0.0f);       // fest für max. Kanalzahl: nie neu anlegen
    e.proc.prepare((float)e.sampleRate);

    // ---- Eingang ----
    if (cfg.inDevice == kUsbDirect) {
        if (!e.usb.attached()) {
            e.info = "USB-Treiber: kein Interface verbunden";
            stopLocked(e);
            return -1;
        }
        if (startUsbLocked(e) != 0) {
            std::string keep = e.info;
            stopLocked(e);
            e.info = keep;
            return -1;
        }
    } else {
        r = openInput(e, &e.in);
        if (r != AAUDIO_OK) return fail(e, "Eingang", r);
        e.inCh.store(std::min(AAudioStream_getChannelCount(e.in), kMaxIn));
        e.inBurst = AAudioStream_getFramesPerBurst(e.in);
        e.maxBacklog = std::max<int64_t>(e.sampleRate / 50, 4LL * std::max(e.inBurst, e.outBurst));
        e.drain.store(20);
        resetFifo(e);
        r = AAudioStream_requestStart(e.in);
        if (r != AAUDIO_OK) return fail(e, "Start Eingang", r);
        e.inLive.store(e.in);
    }
    r = AAudioStream_requestStart(e.out);
    if (r != AAUDIO_OK) return fail(e, "Start Ausgang", r);

    updateInfo(e);
    e.running.store(true);
    LOGI("%s", e.info.c_str());
    return 0;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_start(JNIEnv*, jobject, jint inDev, jint outDev, jint inCh,
                                             jint sdk, jint preset, jboolean lowLatency,
                                             jint sampleRate, jint usbBufferMs, jint usbBlockMs) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    OpenCfg c;
    c.inDevice = inDev; c.outDevice = outDev; c.inChannels = inCh; c.sdk = sdk;
    c.preset = preset; c.lowLatency = lowLatency == JNI_TRUE;
    c.sampleRate = sampleRate; c.usbBufferMs = usbBufferMs; c.usbBlockMs = usbBlockMs;
    return startLocked(gEngine, c);
}

// Eigenen USB-Treiber an ein bereits geöffnetes, beanspruchtes Gerät binden.
// Rückgabe: Kanalzahl (> 0) oder -1 (Grund über info()).
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_usbAttach(JNIEnv* env, jobject, jint fd, jbyteArray descriptors) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    stopLocked(gEngine);
    if (!descriptors) return -1;
    const int len = env->GetArrayLength(descriptors);
    std::vector<uint8_t> d((size_t)len);
    env->GetByteArrayRegion(descriptors, 0, len, reinterpret_cast<jbyte*>(d.data()));
    std::string err;
    if (!gEngine.usb.attach(fd, d.data(), len, err)) {
        gEngine.info = "USB-Treiber: " + err;
        LOGE("%s", gEngine.info.c_str());
        return -1;
    }
    gEngine.info = gEngine.usb.describe();
    return gEngine.usb.channels();
}

// USB-Treiber lösen (stoppt vorher die Engine)
JNIEXPORT void JNICALL
Java_de_essound_goldkehle_NativeEngine_usbDetach(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    stopLocked(gEngine);
    gEngine.usb.detach();
}

// Aussetzer-Zähler: Puffer-Unterläufe (App) und XRuns von Ein-/Ausgang (Android)
JNIEXPORT jstring JNICALL
Java_de_essound_goldkehle_NativeEngine_stats(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    char t[120];
    int xo = gEngine.out ? AAudioStream_getXRunCount(gEngine.out) : 0;
    int xi = gEngine.in ? AAudioStream_getXRunCount(gEngine.in) : 0;
    snprintf(t, sizeof(t), "Aussetzer: Puffer %d · Ausgang %d · Eingang %d",
             gEngine.underruns.load(), std::max(xo, 0), std::max(xi, 0));
    return env->NewStringUTF(t);
}

JNIEXPORT jstring JNICALL
Java_de_essound_goldkehle_NativeEngine_usbDescribe(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    return env->NewStringUTF(gEngine.usb.attached() ? gEngine.usb.describe().c_str() : "");
}

// Nur den Eingang neu öffnen (Ausgang läuft weiter). 0 = ok
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_restartInput(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    if (!gEngine.running.load()) return -1;
    int r = restartInputLocked(gEngine);
    if (r == 0) updateInfo(gEngine);
    return r;
}

JNIEXPORT void JNICALL
Java_de_essound_goldkehle_NativeEngine_stop(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    stopLocked(gEngine);
}

JNIEXPORT void JNICALL
Java_de_essound_goldkehle_NativeEngine_setParam(JNIEnv*, jobject, jint id, jfloat value) {
    gEngine.proc.setParam(id, value);
}

// out[0] = Eingangspegel (Peak, linear), out[1] = Ausgangspegel, out[2] = Gain-Reduction in dB
JNIEXPORT void JNICALL
Java_de_essound_goldkehle_NativeEngine_readMeters(JNIEnv* env, jobject, jfloatArray arr) {
    if (!arr || env->GetArrayLength(arr) < 3) return;
    jfloat v[3];
    v[0] = gEngine.proc.meterIn.exchange(0.0f);
    v[1] = gEngine.proc.meterOut.exchange(0.0f);
    v[2] = gEngine.proc.meterGr.exchange(0.0f);
    env->SetFloatArrayRegion(arr, 0, 3, v);
}

// Tonhöhe der Stimme in Hz, 0 = kein Ton / Engine gestoppt
JNIEXPORT jfloat JNICALL
Java_de_essound_goldkehle_NativeEngine_readPitch(JNIEnv*, jobject) {
    if (!gEngine.running.load()) return 0.0f;
    return gEngine.proc.readPitch();
}

// 0 = Eingang ok, 1 = seit über 1 s exakt kein Signal (hängt/stummgeschaltet), 2 = Eingang-Fehler
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_inputState(JNIEnv*, jobject) {
    if (!gEngine.running.load()) return 0;
    if (gEngine.inputError.load() || gEngine.usb.error.load()) return 2;
    if (gEngine.stallFrames.load() > (int64_t)gEngine.sampleRate) return 1;
    return 0;
}

// Anzahl der tatsächlich geöffneten Eingangskanäle (0 = gestoppt)
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_inputChannels(JNIEnv*, jobject) {
    return gEngine.running.load() ? gEngine.inCh.load() : 0;
}

// Pegel je Eingangskanal (Peak seit dem letzten Aufruf), bis zu 8 Kanäle
JNIEXPORT void JNICALL
Java_de_essound_goldkehle_NativeEngine_readChannelMeters(JNIEnv* env, jobject, jfloatArray arr) {
    if (!arr) return;
    const int n = std::min((int)env->GetArrayLength(arr), (int)kdsp::Processor::kMaxCh);
    jfloat v[kdsp::Processor::kMaxCh];
    for (int c = 0; c < n; c++) v[c] = gEngine.proc.chMeter[c].exchange(0.0f);
    env->SetFloatArrayRegion(arr, 0, n, v);
}

// ID des Geräts, auf dem der Ausgang tatsächlich läuft (0 = gestoppt/unbekannt)
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_outputDeviceId(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    return gEngine.out ? AAudioStream_getDeviceId(gEngine.out) : 0;
}

// ID des Geräts, auf dem der Eingang tatsächlich läuft (0 = gestoppt/unbekannt)
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_inputDeviceId(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    if (gEngine.cfg.inDevice == kUsbDirect && gEngine.running.load()) return kUsbDirect;
    return gEngine.in ? AAudioStream_getDeviceId(gEngine.in) : 0;
}

JNIEXPORT jboolean JNICALL
Java_de_essound_goldkehle_NativeEngine_isDisconnected(JNIEnv*, jobject) {
    return gEngine.disconnected.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_de_essound_goldkehle_NativeEngine_info(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    return env->NewStringUTF(gEngine.info.c_str());
}

}  // extern "C"
