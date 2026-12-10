// Goldkehle – eigener USB-Audio-Aufnahmetreiber (USB Audio Class 1 und 2)
//
// Spricht ein USB-Audiointerface direkt über usbfs an (Dateideskriptor von Androids
// UsbDeviceConnection). Android selbst nutzt das Interface dann nicht mehr als Audiogerät,
// sodass andere Apps (YouTube) wieder über die normalen Ausgänge des Geräts spielen.
//
// Nur Aufnahme: Isochrone IN-Endpunkte werden mit mehreren URBs gleichzeitig gelesen,
// die Samples in float umgewandelt und in einen lock-freien Ringpuffer geschrieben,
// aus dem der Audio-Callback liest.
#pragma once

#include <linux/usbdevice_fs.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#ifndef UAC_LOGI
#define UAC_LOGI(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#define UAC_LOGE(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#endif

namespace uac {

// ---------------------------------------------------------------- Deskriptoren

struct AltInfo {
    int ifNum = -1, alt = 0;
    int ep = 0, maxPacket = 0, interval = 1;
    int channels = 0, subslot = 0, bits = 0;
    int terminalLink = -1;
    std::vector<int> rates;    // nur UAC1 (UAC2 fragt die Uhr)
};

struct DeviceInfo {
    bool uac2 = false;
    int acIf = -1;
    std::vector<AltInfo> inAlts;
    std::vector<int> clockSources;
    struct Terminal { int id, clock; };
    std::vector<Terminal> outTerminals;          // UAC2: Output Terminals mit Uhr
    struct Selector { int id; std::vector<int> ins; };
    std::vector<Selector> selectors;
    struct Mult { int id, src; };
    std::vector<Mult> multipliers;
};

inline int rd16(const uint8_t* p) { return p[0] | (p[1] << 8); }

// Parst Geräte- + Konfigurationsdeskriptoren (wie UsbDeviceConnection.getRawDescriptors()).
// Gibt alle Alt-Settings mit isochronem Aufnahme-Endpunkt zurück.
inline DeviceInfo parseDescriptors(const uint8_t* d, int len) {
    DeviceInfo info;
    int curClass = -1, curSub = -1, curIf = -1, configs = 0;
    AltInfo pending;
    bool havePending = false;
    auto flush = [&]() {
        if (havePending && pending.ep && pending.channels > 0 && pending.subslot > 0)
            info.inAlts.push_back(pending);
        havePending = false;
    };
    for (int i = 0; i + 2 <= len;) {
        int bl = d[i], type = d[i + 1];
        if (bl < 2 || i + bl > len) break;
        const uint8_t* p = d + i;
        if (type == 2) {                                  // Konfiguration: nur die erste
            if (++configs > 1) break;
        } else if (type == 4 && bl >= 9) {                // Interface
            flush();
            curIf = p[2];
            curClass = p[5];
            curSub = p[6];
            if (curClass == 1 && curSub == 1) {           // AudioControl
                info.acIf = curIf;
                info.uac2 = p[7] == 0x20;
            } else if (curClass == 1 && curSub == 2 && p[4] > 0) {  // AudioStreaming mit Endpunkt
                pending = AltInfo();
                pending.ifNum = curIf;
                pending.alt = p[3];
                havePending = true;
            }
        } else if (type == 0x24 && bl >= 3 && curClass == 1) {      // klassenspezifisch
            int sub = p[2];
            if (curSub == 1 && info.uac2) {
                if (sub == 0x03 && bl >= 9) info.outTerminals.push_back({p[3], p[8]});
                else if (sub == 0x0A && bl >= 4) info.clockSources.push_back(p[3]);
                else if (sub == 0x0B && bl >= 5) {
                    DeviceInfo::Selector s;
                    s.id = p[3];
                    for (int k = 0; k < p[4] && 5 + k < bl; k++) s.ins.push_back(p[5 + k]);
                    info.selectors.push_back(s);
                } else if (sub == 0x0C && bl >= 5) info.multipliers.push_back({p[3], p[4]});
            } else if (curSub == 2 && havePending) {
                if (info.uac2) {
                    if (sub == 0x01 && bl >= 11) { pending.terminalLink = p[3]; pending.channels = p[10]; }
                    else if (sub == 0x02 && bl >= 6 && p[3] == 1) { pending.subslot = p[4]; pending.bits = p[5]; }
                } else {
                    if (sub == 0x01 && bl >= 4) pending.terminalLink = p[3];
                    else if (sub == 0x02 && bl >= 8 && p[3] == 1) {
                        pending.channels = p[4];
                        pending.subslot = p[5];
                        pending.bits = p[6];
                        int nf = p[7];
                        for (int k = 0; k < nf && 8 + 3 * k + 2 < bl; k++) {
                            const uint8_t* f = p + 8 + 3 * k;
                            pending.rates.push_back(f[0] | (f[1] << 8) | (f[2] << 16));
                        }
                    }
                }
            }
        } else if (type == 5 && bl >= 7 && havePending) {           // Endpunkt
            int addr = p[2], attr = p[3];
            bool iso = (attr & 3) == 1;
            bool feedback = ((attr >> 4) & 3) == 1;
            if (iso && (addr & 0x80) && !feedback && !pending.ep) {
                int w = rd16(p + 4);
                pending.ep = addr;
                pending.maxPacket = (w & 0x7FF) * (((w >> 11) & 3) + 1);
                pending.interval = std::max(1, (int)p[6]);
            }
        }
        i += bl;
    }
    flush();
    return info;
}

// Bevorzugt: meiste Kanäle (bis 8), dann 24 Bit, dann größere Wortbreite
inline int pickAlt(const DeviceInfo& info) {
    int best = -1;
    auto score = [](const AltInfo& a) {
        int ch = std::min(a.channels, 8);
        int depth = a.bits == 24 ? 3 : (a.bits >= 24 ? 2 : (a.bits == 16 ? 1 : 0));
        return ch * 100 + depth * 10 + std::min(a.subslot, 4);
    };
    for (int i = 0; i < (int)info.inAlts.size(); i++) {
        const AltInfo& a = info.inAlts[i];
        if (a.subslot < 2 || a.subslot > 4) continue;
        if (best < 0 || score(a) > score(info.inAlts[best])) best = i;
    }
    return best;
}

// UAC2: Uhr finden, die zu diesem Stream gehört (Output Terminal -> Selektor/Multiplikator -> Quelle)
inline int clockFor(const DeviceInfo& info, const AltInfo& a) {
    int id = -1;
    for (auto& t : info.outTerminals) if (t.id == a.terminalLink) id = t.clock;
    for (int depth = 0; depth < 8 && id >= 0; depth++) {
        if (std::find(info.clockSources.begin(), info.clockSources.end(), id) != info.clockSources.end())
            return id;
        int next = -1;
        for (auto& s : info.selectors) if (s.id == id && !s.ins.empty()) next = s.ins[0];
        for (auto& m : info.multipliers) if (m.id == id) next = m.src;
        id = next;
    }
    return info.clockSources.empty() ? -1 : info.clockSources[0];
}

// Rohdaten (little endian, 2/3/4 Byte) -> float, interleaved mit outCh Kanälen
inline void convert(const uint8_t* src, int frames, int devCh, int subslot, float* dst, int outCh) {
    const float scale = 1.0f / 2147483648.0f;
    for (int f = 0; f < frames; f++) {
        for (int c = 0; c < outCh; c++) {
            const uint8_t* s = src + ((size_t)f * devCh + c) * subslot;
            int32_t v;
            if (subslot == 2) v = (int32_t)(uint32_t)((s[0] | (s[1] << 8)) << 16);
            else if (subslot == 3) v = (int32_t)((uint32_t)s[0] << 8 | (uint32_t)s[1] << 16 | (uint32_t)s[2] << 24);
            else v = (int32_t)((uint32_t)s[0] | (uint32_t)s[1] << 8 | (uint32_t)s[2] << 16 | (uint32_t)s[3] << 24);
            dst[(size_t)f * outCh + c] = (float)v * scale;
        }
    }
}

// ---------------------------------------------------------------- Aufnahme

class Capture {
public:
    static const int kMaxCh = 8;
    static const int kRingFrames = 16384;    // Zweierpotenz
    static const int kUrbs = 8;

    std::atomic<bool> error{false};

    ~Capture() { detach(); }

    bool attached() const { return fd_ >= 0; }
    int channels() const { return useCh_; }
    int deviceChannels() const { return alt_.channels; }
    int framesPerUrb() const { return framesPerUrb_; }
    const std::string& describe() const { return desc_; }

    // Deskriptoren parsen, passendes Alt-Setting wählen. Das Interface muss bereits
    // (mit Gewalt, d. h. Kernel-Treiber getrennt) beansprucht sein.
    bool attach(int fd, const uint8_t* d, int len, std::string& err) {
        detach();
        info_ = parseDescriptors(d, len);
        int ai = pickAlt(info_);
        if (info_.acIf < 0) { err = "kein USB-Audio-Steuerinterface gefunden"; return false; }
        if (ai < 0) { err = "kein passender USB-Aufnahme-Stream gefunden"; return false; }
        alt_ = info_.inAlts[ai];
        useCh_ = std::min(alt_.channels, kMaxCh);
        fd_ = fd;
        speedHigh_ = true;
        int sp = ioctl(fd_, USBDEVFS_GET_SPEED, 0);
        if (sp >= 0) speedHigh_ = sp >= 3;                      // USB_SPEED_HIGH = 3
        char t[200];
        snprintf(t, sizeof(t), "USB %s, %s: %d Kanäle, %d Bit, Interface %d/Alt %d, EP 0x%02x, %d Byte",
                 info_.uac2 ? "Audio 2.0" : "Audio 1.0", speedHigh_ ? "High-Speed" : "Full-Speed",
                 alt_.channels, alt_.bits, alt_.ifNum, alt_.alt, alt_.ep, alt_.maxPacket);
        desc_ = t;
        UAC_LOGI("%s", t);
        return true;
    }

    void detach() {
        stop();
        fd_ = -1;
    }

    // blockMs: Dauer einer USB-Übertragung (1..8 ms)
    bool start(int rate, int blockMs, std::string& err) {
        stop();
        if (fd_ < 0) { err = "USB-Gerät nicht verbunden"; return false; }
        error.store(false);
        w_.store(0);
        r_.store(0);
        ring_.assign((size_t)kRingFrames * useCh_, 0.0f);
        rate_ = rate;

        if (!setInterface(0)) UAC_LOGE("Alt 0 setzen fehlgeschlagen: %s", strerror(errno));
        if (info_.uac2) {
            int clk = clockFor(info_, alt_);
            if (clk < 0) { err = "keine USB-Uhr gefunden"; return false; }
            if (!setRateUac2(clk, rate)) {
                err = "Abtastrate " + std::to_string(rate) + " Hz am Interface nicht einstellbar";
                return false;
            }
        }
        if (!setInterface(alt_.alt)) {
            err = std::string("Aufnahme-Stream nicht aktivierbar: ") + strerror(errno);
            return false;
        }
        if (!info_.uac2) setRateUac1(rate);

        // Pakete je URB: blockMs Millisekunden
        blockMs = std::min(std::max(blockMs, 1), 8);
        int pktPerMs = speedHigh_ ? std::max(1, 8 >> std::min(alt_.interval - 1, 3)) : 1;
        packets_ = pktPerMs * blockMs;
        framesPerUrb_ = rate / 1000 * blockMs;
        const size_t bufLen = (size_t)alt_.maxPacket * packets_;
        tmp_.assign((size_t)alt_.maxPacket / std::max(1, alt_.subslot * alt_.channels) * useCh_ + 64, 0.0f);

        stopping_.store(false);
        inflight_.store(0);
        for (int u = 0; u < kUrbs; u++) {
            size_t sz = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * packets_;
            urbs_[u] = static_cast<usbdevfs_urb*>(calloc(1, sz));
            bufs_[u] = static_cast<uint8_t*>(calloc(1, bufLen));
        }
        for (int u = 0; u < kUrbs; u++) {
            if (!submit(urbs_[u], bufs_[u])) {
                err = std::string("USB-Übertragung nicht startbar: ") + strerror(errno);
                UAC_LOGE("%s", err.c_str());
                running_ = true;            // damit stop() aufräumt
                stopping_.store(true);
                stop();
                return false;
            }
        }
        running_ = true;
        if (pthread_create(&thread_, nullptr, &Capture::threadMain, this) != 0) {
            err = "Thread nicht startbar";
            stopping_.store(true);
            discardAll();
            reapRemaining();
            freeUrbs();
            running_ = false;
            return false;
        }
        threadStarted_ = true;
        UAC_LOGI("USB-Aufnahme läuft: %d Hz, %d ms je Übertragung (%d Pakete)", rate, blockMs, packets_);
        return true;
    }

    void stop() {
        if (!running_) return;
        stopping_.store(true);
        discardAll();
        if (threadStarted_) { pthread_join(thread_, nullptr); threadStarted_ = false; }
        else reapRemaining();
        freeUrbs();
        if (fd_ >= 0) setInterface(0);
        running_ = false;
    }

    // ---- Verbraucher (Audio-Callback)
    int64_t available() const { return (int64_t)(w_.load(std::memory_order_acquire) - r_.load(std::memory_order_relaxed)); }

    void read(float* dst, int frames) {
        uint64_t r = r_.load(std::memory_order_relaxed);
        for (int f = 0; f < frames; f++) {
            const float* s = &ring_[(size_t)((r + f) & (kRingFrames - 1)) * useCh_];
            for (int c = 0; c < useCh_; c++) dst[(size_t)f * useCh_ + c] = s[c];
        }
        r_.store(r + frames, std::memory_order_release);
    }

    void skip(int64_t frames) { r_.store(r_.load(std::memory_order_relaxed) + frames, std::memory_order_release); }

private:
    int fd_ = -1;
    DeviceInfo info_;
    AltInfo alt_;
    int useCh_ = 0, rate_ = 48000, packets_ = 16, framesPerUrb_ = 96;
    bool speedHigh_ = true;
    std::string desc_;
    usbdevfs_urb* urbs_[kUrbs] = {};
    uint8_t* bufs_[kUrbs] = {};
    std::vector<float> ring_, tmp_;
    std::atomic<uint64_t> w_{0}, r_{0};
    std::atomic<bool> stopping_{false};
    std::atomic<int> inflight_{0};
    bool running_ = false, threadStarted_ = false;
    pthread_t thread_{};

    bool setInterface(int alt) {
        usbdevfs_setinterface si;
        si.interface = (unsigned)alt_.ifNum;
        si.altsetting = (unsigned)alt;
        return ioctl(fd_, USBDEVFS_SETINTERFACE, &si) == 0;
    }

    int control(uint8_t type, uint8_t req, uint16_t value, uint16_t index, void* data, uint16_t len) {
        usbdevfs_ctrltransfer c;
        c.bRequestType = type;
        c.bRequest = req;
        c.wValue = value;
        c.wIndex = index;
        c.wLength = len;
        c.timeout = 1000;
        c.data = data;
        return ioctl(fd_, USBDEVFS_CONTROL, &c);
    }

    bool setRateUac2(int clock, int rate) {
        const uint16_t idx = (uint16_t)((clock << 8) | info_.acIf);
        uint8_t b[4] = {(uint8_t)rate, (uint8_t)(rate >> 8), (uint8_t)(rate >> 16), (uint8_t)(rate >> 24)};
        if (control(0x21, 0x01, 0x0100, idx, b, 4) < 0)
            UAC_LOGE("Abtastrate setzen (Uhr %d): %s", clock, strerror(errno));
        uint8_t g[4] = {0, 0, 0, 0};
        if (control(0xA1, 0x01, 0x0100, idx, g, 4) < 4) {
            UAC_LOGE("Abtastrate lesen fehlgeschlagen: %s – nehme %d Hz an", strerror(errno), rate);
            return true;                    // manche Geräte erlauben kein GET_CUR
        }
        int cur = g[0] | (g[1] << 8) | (g[2] << 16) | (g[3] << 24);
        UAC_LOGI("USB-Uhr %d: %d Hz (gewünscht %d)", clock, cur, rate);
        return cur == rate;
    }

    void setRateUac1(int rate) {
        uint8_t b[3] = {(uint8_t)rate, (uint8_t)(rate >> 8), (uint8_t)(rate >> 16)};
        if (control(0x22, 0x01, 0x0100, (uint16_t)alt_.ep, b, 3) < 0)
            UAC_LOGE("UAC1-Abtastrate setzen: %s", strerror(errno));
    }

    bool submit(usbdevfs_urb* u, uint8_t* buf) {
        memset(u, 0, sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * packets_);
        u->type = USBDEVFS_URB_TYPE_ISO;
        u->endpoint = (unsigned char)alt_.ep;
        u->flags = USBDEVFS_URB_ISO_ASAP;
        u->buffer = buf;
        u->buffer_length = alt_.maxPacket * packets_;
        u->number_of_packets = packets_;
        u->usercontext = buf;
        for (int k = 0; k < packets_; k++) u->iso_frame_desc[k].length = (unsigned)alt_.maxPacket;
        if (ioctl(fd_, USBDEVFS_SUBMITURB, u) < 0) return false;
        inflight_.fetch_add(1);
        return true;
    }

    void discardAll() {
        for (int u = 0; u < kUrbs; u++)
            if (urbs_[u]) ioctl(fd_, USBDEVFS_DISCARDURB, urbs_[u]);
    }

    void reapRemaining() {
        for (int tries = 0; inflight_.load() > 0 && tries < 200; tries++) {
            usbdevfs_urb* u = nullptr;
            if (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &u) == 0) inflight_.fetch_sub(1);
            else usleep(1000);
        }
    }

    void freeUrbs() {
        for (int u = 0; u < kUrbs; u++) {
            free(urbs_[u]); urbs_[u] = nullptr;
            free(bufs_[u]); bufs_[u] = nullptr;
        }
    }

    void push(const uint8_t* data, int bytes) {
        const int frameBytes = alt_.subslot * alt_.channels;
        int frames = bytes / frameBytes;
        if (frames <= 0) return;
        uint64_t w = w_.load(std::memory_order_relaxed);
        uint64_t r = r_.load(std::memory_order_acquire);
        if ((int64_t)(w - r) + frames > kRingFrames) return;            // voll: verwerfen
        while (frames > 0) {
            int n = std::min(frames, (int)(tmp_.size() / std::max(1, useCh_)));
            convert(data, n, alt_.channels, alt_.subslot, tmp_.data(), useCh_);
            for (int f = 0; f < n; f++) {
                float* dst = &ring_[(size_t)((w + f) & (kRingFrames - 1)) * useCh_];
                for (int c = 0; c < useCh_; c++) dst[c] = tmp_[(size_t)f * useCh_ + c];
            }
            w += n;
            data += (size_t)n * frameBytes;
            frames -= n;
        }
        w_.store(w, std::memory_order_release);
    }

    static void* threadMain(void* self) {
        static_cast<Capture*>(self)->loop();
        return nullptr;
    }

    void loop() {
        setpriority(PRIO_PROCESS, (id_t)syscall(SYS_gettid), -16);   // Audio-Priorität, falls erlaubt
        while (inflight_.load() > 0) {
            usbdevfs_urb* u = nullptr;
            if (ioctl(fd_, USBDEVFS_REAPURB, &u) < 0) {
                if (errno == EINTR || errno == EAGAIN) continue;
                UAC_LOGE("USB-Lesefehler: %s", strerror(errno));
                error.store(true);
                break;
            }
            inflight_.fetch_sub(1);
            if (stopping_.load()) continue;
            if (u->status == -ENODEV || u->status == -ESHUTDOWN || u->status == -EPROTO) {
                UAC_LOGE("USB-Übertragung abgebrochen: %d", u->status);
                error.store(true);
                continue;
            }
            auto* buf = static_cast<uint8_t*>(u->usercontext);
            size_t off = 0;
            for (int k = 0; k < u->number_of_packets; k++) {
                const auto& pd = u->iso_frame_desc[k];
                if (pd.status == 0 && pd.actual_length > 0) push(buf + off, (int)pd.actual_length);
                off += pd.length;
            }
            if (!submit(u, buf)) {
                UAC_LOGE("USB-Übertragung nicht erneut startbar: %s", strerror(errno));
                error.store(true);
            }
        }
    }
};

}  // namespace uac
