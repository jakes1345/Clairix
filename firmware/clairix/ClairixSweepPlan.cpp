// Clairix LoRa tracker sweep: the channel plans and the phone <-> radio message format.
//
// Part of Clairix's build of the Meshtastic firmware (firmware/README.md in the Clairix repository).
// Copyright (C) the Clairix contributors.
// SPDX-License-Identifier: GPL-3.0-only
#include "ClairixSweepPlan.h"

#include <string.h>

namespace clairix
{

namespace
{

// Meshtastic Config.LoRaConfig.RegionCode values (meshtastic/config.proto). Spelled out here so this
// file stays free of the generated protobuf headers; the host test checks the mapping.
enum : uint8_t {
    MT_US = 1,
    MT_EU_868 = 3,
    MT_JP = 5,
    MT_ANZ = 6,
    MT_KR = 7,
    MT_TW = 8,
    MT_IN = 10,
    MT_TH = 12,
    MT_MY_919 = 17,
    MT_SG_923 = 18,
};

class SlotWriter
{
  public:
    SlotWriter(SweepSlot *out, size_t max) : out(out), max(max) {}

    void add(uint32_t freqHz, uint8_t sf, uint16_t bwKhz, bool invertIq)
    {
        if (n < max && out) {
            out[n].freqHz = freqHz;
            out[n].sf = sf;
            out[n].bwKhz = bwKhz;
            out[n].invertIq = invertIq;
        }
        n++;
    }

    /// Every SF in [sfLo, sfHi] on every frequency, SF-major (all channels at SF7, then SF8, ...).
    void grid(const uint32_t *freqs, size_t nFreqs, uint8_t sfLo, uint8_t sfHi, uint16_t bwKhz, bool invertIq)
    {
        for (uint8_t sf = sfLo; sf <= sfHi; sf++)
            for (size_t i = 0; i < nFreqs; i++)
                add(freqs[i], sf, bwKhz, invertIq);
    }

    size_t count() const { return n < max ? n : max; }

  private:
    SweepSlot *out;
    size_t max;
    size_t n = 0;
};

// US915 sub-band 2: uplink channels 8-15 (903.9-905.3 MHz, 125 kHz, DR0-3 = SF10..SF7) and
// channel 65 (904.6 MHz, 500 kHz, DR4 = SF8). The sub-band The Things Network and Helium use.
const uint32_t kUs915Sb2[] = {903900000, 904100000, 904300000, 904500000, 904700000, 904900000, 905100000, 905300000};
const uint32_t kUs915Ch65 = 904600000;

// AU915 sub-band 2: channels 8-15 (916.8-918.2 MHz) and channel 65 (917.5 MHz, 500 kHz).
const uint32_t kAu915Sb2[] = {916800000, 917000000, 917200000, 917400000, 917600000, 917800000, 918000000, 918200000};
const uint32_t kAu915Ch65 = 917500000;

// US915 and AU915 share the downlink channels: 923.3 + 0.6*k MHz, 500 kHz. RX1 answers uplinks at
// DR8-13 (SF12..SF7); for the SF7-10 uplinks swept here that is SF7-10. RX2 is 923.3 MHz DR8 (SF12).
const uint32_t kUsAuDownlink[] = {923300000, 923900000, 924500000, 925100000, 925700000, 926300000, 926900000, 927500000};

// EU868: the three default channels plus the five every public network adds (868.1-868.5, 867.1-867.9).
const uint32_t kEu868[] = {868100000, 868300000, 868500000, 867100000, 867300000, 867500000, 867700000, 867900000};
const uint32_t kEu868Rx2 = 869525000; // SF12 by the Regional Parameters, SF9 on The Things Network

// AS923-1: 923.2 and 923.4 MHz are the defaults; networks add the rest with a CFList. The Things
// Network adds 922.0-923.0, Helium 923.6-924.6, so both are swept. Most AS923 countries apply the
// 400 ms uplink dwell limit, which rules out DR0-1 (SF12, SF11): uplinks are SF7-10. RX1 answers on
// the uplink frequency; RX2 (923.2 MHz, DR2 = SF10) is already one of those slots.
const uint32_t kAs923_1[] = {923200000, 923400000, 922000000, 922200000, 922400000, 922600000, 922800000,
                             923000000, 923600000, 923800000, 924000000, 924200000, 924400000, 924600000};

// IN865: the three default channels; RX2 866.55 MHz DR2 (SF10).
const uint32_t kIn865[] = {865062500, 865402500, 865985000};
const uint32_t kIn865Rx2 = 866550000;

// KR920: the three default channels; RX2 921.9 MHz DR0 (SF12).
const uint32_t kKr920[] = {922100000, 922300000, 922500000};
const uint32_t kKr920Rx2 = 921900000;

#define COUNT(a) (sizeof(a) / sizeof((a)[0]))

void putU16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)(v & 0xff);
    p[1] = (uint8_t)(v >> 8);
}

void putU32(uint8_t *p, uint32_t v)
{
    for (int i = 0; i < 4; i++)
        p[i] = (uint8_t)(v >> (8 * i));
}

} // namespace

LorawanPlan planForRegion(uint8_t region)
{
    switch (region) {
    case MT_US:
        return LorawanPlan::US915_SB2;
    case MT_EU_868:
        return LorawanPlan::EU868;
    case MT_ANZ:
        return LorawanPlan::AU915_SB2;
    case MT_JP:
    case MT_TW:
    case MT_TH:
    case MT_MY_919:
    case MT_SG_923:
        return LorawanPlan::AS923_1;
    case MT_IN:
        return LorawanPlan::IN865;
    case MT_KR:
        return LorawanPlan::KR920;
    default:
        return LorawanPlan::NONE;
    }
}

const char *planName(LorawanPlan plan)
{
    switch (plan) {
    case LorawanPlan::US915_SB2:
        return "US915 sub-band 2";
    case LorawanPlan::EU868:
        return "EU868";
    case LorawanPlan::AU915_SB2:
        return "AU915 sub-band 2";
    case LorawanPlan::AS923_1:
        return "AS923-1";
    case LorawanPlan::IN865:
        return "IN865";
    case LorawanPlan::KR920:
        return "KR920";
    default:
        return "none";
    }
}

size_t buildPlan(LorawanPlan plan, bool down, SweepSlot *out, size_t maxSlots)
{
    SlotWriter w(out, maxSlots);
    switch (plan) {
    case LorawanPlan::US915_SB2:
    case LorawanPlan::AU915_SB2: {
        const bool us = plan == LorawanPlan::US915_SB2;
        w.grid(us ? kUs915Sb2 : kAu915Sb2, 8, 7, 10, 125, false);
        w.add(us ? kUs915Ch65 : kAu915Ch65, 8, 500, false);
        if (down) {
            w.grid(kUsAuDownlink, COUNT(kUsAuDownlink), 7, 10, 500, true);
            w.add(kUsAuDownlink[0], 12, 500, true);
        }
        break;
    }
    case LorawanPlan::EU868:
        w.grid(kEu868, COUNT(kEu868), 7, 12, 125, false);
        if (down) {
            w.grid(kEu868, COUNT(kEu868), 7, 12, 125, true);
            w.add(kEu868Rx2, 9, 125, true);
            w.add(kEu868Rx2, 12, 125, true);
        }
        break;
    case LorawanPlan::AS923_1:
        w.grid(kAs923_1, COUNT(kAs923_1), 7, 10, 125, false);
        if (down)
            w.grid(kAs923_1, COUNT(kAs923_1), 7, 10, 125, true);
        break;
    case LorawanPlan::IN865:
        w.grid(kIn865, COUNT(kIn865), 7, 12, 125, false);
        if (down) {
            w.grid(kIn865, COUNT(kIn865), 7, 12, 125, true);
            w.add(kIn865Rx2, 10, 125, true);
        }
        break;
    case LorawanPlan::KR920:
        w.grid(kKr920, COUNT(kKr920), 7, 12, 125, false);
        if (down) {
            w.grid(kKr920, COUNT(kKr920), 7, 12, 125, true);
            w.add(kKr920Rx2, 12, 125, true);
        }
        break;
    default:
        break;
    }
    return w.count();
}

bool parseRequest(const uint8_t *buf, size_t len, Request *out)
{
    if (!buf || !out || len < 2 || buf[0] != kProtocolVersion)
        return false;
    switch (buf[1]) {
    case MSG_START: {
        if (len != 5)
            return false;
        uint16_t seconds = (uint16_t)(buf[2] | (buf[3] << 8));
        uint8_t flags = buf[4];
        if (seconds < kMinSeconds || seconds > kMaxSeconds || (flags & ~kFlagIncludeDownlink) != 0)
            return false;
        out->type = MSG_START;
        out->seconds = seconds;
        out->flags = flags;
        return true;
    }
    case MSG_STOP:
        if (len != 2)
            return false;
        out->type = MSG_STOP;
        out->seconds = 0;
        out->flags = 0;
        return true;
    default:
        return false;
    }
}

size_t encodeStatus(uint8_t *out, size_t cap, uint8_t state, uint8_t reason, uint8_t region, uint16_t secondsLeft,
                    uint8_t planCount)
{
    if (!out || cap < kStatusLen)
        return 0;
    out[0] = kProtocolVersion;
    out[1] = MSG_STATUS;
    out[2] = state;
    out[3] = reason;
    out[4] = region;
    putU16(out + 5, secondsLeft);
    out[7] = planCount;
    return kStatusLen;
}

size_t encodeFrame(uint8_t *out, size_t cap, uint32_t freqHz, uint8_t sf, uint16_t bwKhz, int16_t rssiDbm, int8_t snrQ4,
                   bool crcOk, const uint8_t *phy, size_t phyLen)
{
    size_t n = phyLen < kMaxHeaderBytes ? phyLen : kMaxHeaderBytes;
    if (!phy)
        n = 0;
    if (!out || cap < kFrameFixedLen + n)
        return 0;
    out[0] = kProtocolVersion;
    out[1] = MSG_FRAME;
    putU32(out + 2, freqHz);
    out[6] = sf;
    putU16(out + 7, bwKhz);
    putU16(out + 9, (uint16_t)rssiDbm);
    out[11] = (uint8_t)snrQ4;
    out[12] = crcOk ? 1 : 0;
    out[13] = (uint8_t)n;
    if (n)
        memcpy(out + kFrameFixedLen, phy, n);
    return kFrameFixedLen + n;
}

int16_t rssiToDbm(float rssi)
{
    if (rssi != rssi) // NaN
        return -128;
    if (rssi < -32768.0f)
        return -32768;
    if (rssi > 32767.0f)
        return 32767;
    return (int16_t)(rssi < 0 ? rssi - 0.5f : rssi + 0.5f);
}

int8_t snrToQ4(float snr)
{
    if (snr != snr)
        return 0;
    float q = snr * 4.0f;
    if (q < -128.0f)
        return -128;
    if (q > 127.0f)
        return 127;
    return (int8_t)(q < 0 ? q - 0.5f : q + 0.5f);
}

} // namespace clairix
