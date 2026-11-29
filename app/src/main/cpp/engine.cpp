// Goldkehle – Audio-Engine (AAudio, Full-Duplex) + JNI
// Ausgang läuft per Callback, der Eingang wird darin nicht-blockierend gelesen.
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "dsp.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "Goldkehle", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "Goldkehle", __VA_ARGS__)

namespace {

const int kChunk = 1024;   // max. Frames pro Verarbeitungsblock

struct Engine {
    std::mutex lock;
    AAudioStream* in = nullptr;
    AAudioStream* out = nullptr;
    kdsp::Processor proc;
    std::vector<float> buf;
    int inCh = 1, outCh = 2;
    int drain = 0;
    int64_t maxBacklog = 2048;
    std::atomic<bool> disconnected{false};
    std::atomic<bool> running{false};
    std::atomic<bool> inputError{false};       // Fehler-Callback des Eingangs
    std::atomic<int64_t> stallFrames{0};       // Frames ohne echtes Eingangssignal am Stück
    int sampleRate = 48000;
    std::string info = "gestoppt";
};

Engine gEngine;

aaudio_data_callback_result_t onAudio(AAudioStream*, void* user, void* audioData, int32_t numFrames) {
    auto* e = static_cast<Engine*>(user);
    auto* out = static_cast<float*>(audioData);
    float* buf = e->buf.data();
    const int inCh = e->inCh, outCh = e->outCh;

    // Direkt nach dem Start: aufgelaufene Eingangsdaten verwerfen -> minimale Latenz
    if (e->drain > 0) {
        e->drain--;
        while (AAudioStream_read(e->in, buf, kChunk, 0) > 0) {}
        memset(out, 0, sizeof(float) * (size_t)numFrames * (size_t)outCh);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    int done = 0;
    while (done < numFrames) {
        int n = std::min(numFrames - done, kChunk);
        int got = AAudioStream_read(e->in, buf, n, 0);
        if (got < 0) got = 0;
        // Ein echtes Interface rauscht immer minimal: exakt 0.0 über längere Zeit heißt,
        // dass der Eingang hängt oder vom System stummgeschaltet wurde.
        bool live = false;
        for (int i = 0, m = got * inCh; i < m; i++) if (buf[i] != 0.0f) { live = true; break; }
        if (live) e->stallFrames.store(0, std::memory_order_relaxed);
        else e->stallFrames.fetch_add(n, std::memory_order_relaxed);
        if (got < n) memset(buf + got * inCh, 0, sizeof(float) * (size_t)(n - got) * (size_t)inCh);
        e->proc.process(buf, inCh, out + done * outCh, outCh, n);
        done += n;
    }

    // Ein- und Ausgabegerät haben getrennte Taktgeber: läuft der Eingang voraus,
    // überschüssige Frames verwerfen, damit die Latenz nicht anwächst.
    int64_t backlog = AAudioStream_getFramesWritten(e->in) - AAudioStream_getFramesRead(e->in);
    if (backlog > e->maxBacklog) {
        int64_t drop = backlog - numFrames;
        while (drop > 0) {
            int n = (int)std::min<int64_t>(drop, kChunk);
            int got = AAudioStream_read(e->in, buf, n, 0);
            if (got <= 0) break;
            drop -= got;
        }
    }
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

void stopLocked(Engine& e) {
    e.running.store(false);
    closeStream(e.out);   // zuerst den Ausgang: danach läuft kein Callback mehr
    closeStream(e.in);
}

int fail(Engine& e, const char* what, aaudio_result_t r) {
    e.info = std::string(what) + ": " + AAudio_convertResultToText(r);
    LOGE("%s", e.info.c_str());
    stopLocked(e);
    return -1;
}

int startLocked(Engine& e, int inDevice, int outDevice, int inChannels, int sdk) {
    stopLocked(e);
    e.disconnected.store(false);
    e.inputError.store(false);
    e.stallFrames.store(0);
    aaudio_result_t r;

    // ---- Ausgang ----
    AAudioStreamBuilder* b = nullptr;
    r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK) return fail(e, "Builder", r);
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
    if (outDevice > 0) AAudioStreamBuilder_setDeviceId(b, outDevice);
    AAudioStreamBuilder_setDataCallback(b, onAudio, &e);
    AAudioStreamBuilder_setErrorCallback(b, onError, &e);
    r = AAudioStreamBuilder_openStream(b, &e.out);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) return fail(e, "Ausgang", r);

    const int sr = AAudioStream_getSampleRate(e.out);
    const int outBurst = AAudioStream_getFramesPerBurst(e.out);
    e.outCh = AAudioStream_getChannelCount(e.out);
    AAudioStream_setBufferSizeInFrames(e.out, outBurst * 2);

    // ---- Eingang (gleiche Abtastrate wie der Ausgang) ----
    // Android 10+: VOICE_PERFORMANCE (ohne Echo-Unterdrückung/AGC, geringe Latenz).
    // Android 9: VOICE_RECOGNITION (ebenfalls ohne AGC). Klappt das nicht: ohne Preset.
    const int presets[2] = {sdk >= 29 ? AAUDIO_INPUT_PRESET_VOICE_PERFORMANCE
                                      : AAUDIO_INPUT_PRESET_VOICE_RECOGNITION, 0};
    // Möglichst alle Kanäle des Interface öffnen (max. 8); klappt das nicht: 2, dann 1.
    int chTry[3] = {std::min(std::max(inChannels, 1), 8), 2, 1};
    r = AAUDIO_ERROR_INTERNAL;
    for (int ci = 0; ci < 3 && r != AAUDIO_OK; ci++) {
        if (ci > 0 && chTry[ci] >= chTry[0]) continue;          // nur kleinere Kanalzahlen nachprobieren
        if (ci == 2 && chTry[1] >= chTry[0]) { if (chTry[0] <= 1) continue; }
        for (int attempt = 0; attempt < 2 && r != AAUDIO_OK; attempt++) {
            b = nullptr;
            r = AAudio_createStreamBuilder(&b);
            if (r != AAUDIO_OK) return fail(e, "Builder", r);
            AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_INPUT);
            AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
            AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
            AAudioStreamBuilder_setSampleRate(b, sr);
            AAudioStreamBuilder_setChannelCount(b, chTry[ci]);
            if (presets[attempt] != 0) AAudioStreamBuilder_setInputPreset(b, presets[attempt]);
            if (inDevice > 0) AAudioStreamBuilder_setDeviceId(b, inDevice);
            AAudioStreamBuilder_setErrorCallback(b, onError, &e);
            r = AAudioStreamBuilder_openStream(b, &e.in);
            AAudioStreamBuilder_delete(b);
            if (r != AAUDIO_OK) {
                LOGE("Eingang %d Kanäle, Versuch %d: %s", chTry[ci], attempt + 1, AAudio_convertResultToText(r));
                e.in = nullptr;
            }
        }
    }
    if (r != AAUDIO_OK) return fail(e, "Eingang", r);
    if (AAudioStream_getFormat(e.in) != AAUDIO_FORMAT_PCM_FLOAT ||
        AAudioStream_getFormat(e.out) != AAUDIO_FORMAT_PCM_FLOAT)
        return fail(e, "Format", AAUDIO_ERROR_INVALID_FORMAT);

    e.inCh = AAudioStream_getChannelCount(e.in);
    const int inBurst = AAudioStream_getFramesPerBurst(e.in);
    e.buf.assign((size_t)kChunk * (size_t)std::max(e.inCh, 1), 0.0f);
    e.maxBacklog = std::max<int64_t>(sr / 50, 4LL * std::max(inBurst, outBurst));
    e.drain = 20;
    e.sampleRate = sr;
    e.proc.prepare((float)sr);

    r = AAudioStream_requestStart(e.in);
    if (r != AAUDIO_OK) return fail(e, "Start Eingang", r);
    r = AAudioStream_requestStart(e.out);
    if (r != AAUDIO_OK) return fail(e, "Start Ausgang", r);

    char txt[160];
    snprintf(txt, sizeof(txt), "%d Hz · Eingang: %d Kanäle · Puffer %d/%d Frames",
             sr, e.inCh, inBurst, outBurst);
    e.info = txt;
    e.running.store(true);
    LOGI("%s", txt);
    return 0;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_start(JNIEnv*, jobject, jint inDev, jint outDev, jint inCh, jint sdk) {
    std::lock_guard<std::mutex> g(gEngine.lock);
    return startLocked(gEngine, inDev, outDev, inCh, sdk);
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

// 0 = Eingang ok, 1 = seit über 2 s kein Signal (hängt/stummgeschaltet), 2 = Eingang-Fehler
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_inputState(JNIEnv*, jobject) {
    if (!gEngine.running.load()) return 0;
    if (gEngine.inputError.load()) return 2;
    if (gEngine.stallFrames.load() > 2LL * gEngine.sampleRate) return 1;
    return 0;
}

// Anzahl der tatsächlich geöffneten Eingangskanäle (0 = gestoppt)
JNIEXPORT jint JNICALL
Java_de_essound_goldkehle_NativeEngine_inputChannels(JNIEnv*, jobject) {
    return gEngine.running.load() ? gEngine.inCh : 0;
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
