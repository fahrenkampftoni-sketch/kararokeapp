// Host-Test des USB-Deskriptor-Parsers und der Sample-Umwandlung:
// g++ -O2 -std=c++17 -Iapp/src/main/cpp hosttest/usb_test.cpp -o usb_test -lpthread && ./usb_test
#include "usb_uac.h"
#include <cmath>
using namespace uac;
static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL: "); } else printf("ok:   "); printf(__VA_ARGS__); printf("\n"); } while (0)

int main() {
    // Nachgebautes UAC2-Interface (ähnlich MOTU M4): 4 Kanäle 24 Bit Aufnahme,
    // Uhr über Selektor, dazu ein Wiedergabe-Interface mit Feedback-Endpunkt.
    std::vector<uint8_t> d = {
        18, 1, 0x00, 0x02, 0xEF, 0x02, 0x01, 64, 0x34, 0x12, 0x78, 0x56, 0, 1, 1, 2, 3, 1,  // Gerät
        9, 2, 0, 0, 4, 1, 0, 0x80, 250,                                                    // Konfiguration
        8, 11, 0, 3, 1, 0, 0x20, 0,                                                        // IAD
        9, 4, 0, 0, 0, 1, 1, 0x20, 0,                                                      // AudioControl, UAC2
        9, 0x24, 0x01, 0x00, 0x02, 0x08, 0x40, 0x00, 0x00,                                 // AC-Header
        8, 0x24, 0x0A, 0x29, 0x03, 0x07, 0x00, 0x00,                                       // Clock Source 0x29
        8, 0x24, 0x0B, 0x28, 0x01, 0x29, 0x03, 0x00,                                       // Clock Selector 0x28 -> 0x29
        17, 0x24, 0x02, 0x02, 0x01, 0x02, 0x00, 0x28, 4, 0, 0, 0, 0, 0, 0, 0, 0,           // Input Terminal (Mic)
        12, 0x24, 0x03, 0x13, 0x01, 0x01, 0x00, 0x02, 0x28, 0x00, 0x00, 0x00,              // Output Terminal USB, Uhr 0x28
        // Wiedergabe-Stream (OUT) mit Feedback – muss ignoriert werden
        9, 4, 1, 0, 0, 1, 2, 0x20, 0,
        9, 4, 1, 1, 2, 1, 2, 0x20, 0,
        16, 0x24, 0x01, 0x11, 0x00, 0x01, 0x01, 0, 0, 0, 4, 0, 0, 0, 0, 0,
        6, 0x24, 0x02, 0x01, 0x04, 24,
        7, 5, 0x02, 0x05, 0x60, 0x00, 1,
        7, 5, 0x83, 0x11, 0x04, 0x00, 4,                                                   // Feedback IN (nicht nehmen!)
        // Aufnahme-Stream: Alt 0 leer, Alt 1 = 2 Kanäle 16 Bit, Alt 2 = 4 Kanäle 24 Bit
        9, 4, 2, 0, 0, 1, 2, 0x20, 0,
        9, 4, 2, 1, 1, 1, 2, 0x20, 0,
        16, 0x24, 0x01, 0x13, 0x00, 0x01, 0x01, 0, 0, 0, 2, 0, 0, 0, 0, 0,
        6, 0x24, 0x02, 0x01, 0x02, 16,
        7, 5, 0x81, 0x05, 0x20, 0x00, 1,
        8, 0x25, 0x01, 0, 0, 0, 0, 0,
        9, 4, 2, 2, 1, 1, 2, 0x20, 0,
        16, 0x24, 0x01, 0x13, 0x00, 0x01, 0x01, 0, 0, 0, 4, 0, 0, 0, 0, 0,
        6, 0x24, 0x02, 0x01, 0x03, 24,
        7, 5, 0x81, 0x05, 0x54, 0x00, 1,
        8, 0x25, 0x01, 0, 0, 0, 0, 0,
        // MIDI-Interface (ignorieren)
        9, 4, 3, 0, 2, 1, 3, 0, 0,
    };
    DeviceInfo info = parseDescriptors(d.data(), (int)d.size());
    CHECK(info.uac2 && info.acIf == 0, "UAC2 erkannt, AC-Interface %d", info.acIf);
    CHECK(info.inAlts.size() == 2, "Aufnahme-Alts gefunden: %zu (Feedback ignoriert)", info.inAlts.size());
    int ai = pickAlt(info);
    CHECK(ai >= 0 && info.inAlts[ai].alt == 2 && info.inAlts[ai].channels == 4 && info.inAlts[ai].subslot == 3,
          "Gewählt: Alt %d, %d Kanäle, %d Byte", ai >= 0 ? info.inAlts[ai].alt : -1,
          ai >= 0 ? info.inAlts[ai].channels : 0, ai >= 0 ? info.inAlts[ai].subslot : 0);
    CHECK(info.inAlts[ai].ep == 0x81 && info.inAlts[ai].maxPacket == 84 && info.inAlts[ai].ifNum == 2,
          "Endpunkt 0x%02x, %d Byte, Interface %d", info.inAlts[ai].ep, info.inAlts[ai].maxPacket, info.inAlts[ai].ifNum);
    CHECK(clockFor(info, info.inAlts[ai]) == 0x29, "Uhr über Selektor: 0x%02x", clockFor(info, info.inAlts[ai]));

    // High-Bandwidth-Paketgröße (2 Transaktionen à 512)
    std::vector<uint8_t> hb = d;
    for (size_t i = 0; i + 6 < hb.size(); i++)
        if (hb[i] == 7 && hb[i + 1] == 5 && hb[i + 2] == 0x81 && hb[i + 4] == 0x54) { hb[i + 4] = 0x00; hb[i + 5] = 0x0A; }
    DeviceInfo i2 = parseDescriptors(hb.data(), (int)hb.size());
    CHECK(i2.inAlts[pickAlt(i2)].maxPacket == 1024, "High-Bandwidth wMaxPacketSize -> %d", i2.inAlts[pickAlt(i2)].maxPacket);

    // UAC1-Gerät (einfaches Stereo-Mikrofon)
    std::vector<uint8_t> u1 = {
        18, 1, 0x00, 0x01, 0, 0, 0, 8, 1, 0, 2, 0, 0, 1, 0, 0, 0, 1,
        9, 2, 0, 0, 2, 1, 0, 0x80, 50,
        9, 4, 0, 0, 0, 1, 1, 0, 0,
        9, 4, 1, 0, 0, 1, 2, 0, 0,
        9, 4, 1, 1, 1, 1, 2, 0, 0,
        7, 0x24, 0x01, 0x02, 0x01, 0x01, 0x00,
        14, 0x24, 0x02, 0x01, 0x02, 0x02, 16, 2, 0x44, 0xAC, 0x00, 0x80, 0xBB, 0x00,
        9, 5, 0x82, 0x05, 0xC4, 0x00, 1, 0, 0,
    };
    DeviceInfo i3 = parseDescriptors(u1.data(), (int)u1.size());
    int a3 = pickAlt(i3);
    CHECK(!i3.uac2 && a3 >= 0 && i3.inAlts[a3].channels == 2 && i3.inAlts[a3].rates.size() == 2 && i3.inAlts[a3].rates[1] == 48000,
          "UAC1: %d Kanäle, Raten %d/%d", a3 >= 0 ? i3.inAlts[a3].channels : 0,
          a3 >= 0 && i3.inAlts[a3].rates.size() > 0 ? i3.inAlts[a3].rates[0] : 0,
          a3 >= 0 && i3.inAlts[a3].rates.size() > 1 ? i3.inAlts[a3].rates[1] : 0);

    // Umwandlung 24 Bit packed, 4 Kanäle -> nur die ersten 2 übernehmen
    uint8_t raw[2 * 4 * 3];
    int32_t vals[8] = {0x400000, -0x400000, 0x7FFFFF, -0x800000, 1, 0, -1, 0x123456};
    for (int i = 0; i < 8; i++) { raw[i*3] = vals[i] & 0xFF; raw[i*3+1] = (vals[i] >> 8) & 0xFF; raw[i*3+2] = (vals[i] >> 16) & 0xFF; }
    float out[4];
    convert(raw, 2, 4, 3, out, 2);
    CHECK(std::fabs(out[0] - 0.5f) < 1e-6 && std::fabs(out[1] + 0.5f) < 1e-6 && std::fabs(out[2] - 1.19e-7f) < 1e-7 && out[3] == 0,
          "24 Bit: %.6f %.6f %.9f %.6f", out[0], out[1], out[2], out[3]);
    uint8_t r16[4] = {0x00, 0x40, 0x00, 0xC0};
    convert(r16, 1, 2, 2, out, 2);
    CHECK(std::fabs(out[0] - 0.5f) < 1e-6 && std::fabs(out[1] + 0.5f) < 1e-6, "16 Bit: %.4f %.4f", out[0], out[1]);
    uint8_t r32[4] = {0x00, 0x00, 0x00, 0x40};
    convert(r32, 1, 1, 4, out, 1);
    CHECK(std::fabs(out[0] - 0.5f) < 1e-6, "32 Bit: %.4f", out[0]);

    printf(fails ? "\n%d FEHLER\n" : "\nALLE USB-TESTS OK\n", fails);
    return fails;
}
