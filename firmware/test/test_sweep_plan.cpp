// Host-side test of the Clairix sweep's channel plans and message codec (no radio, no Meshtastic).
//
// Part of Clairix's build of the Meshtastic firmware (firmware/README.md in the Clairix repository).
// Copyright (C) the Clairix contributors.
// SPDX-License-Identifier: GPL-3.0-only
//
// firmware/build.sh compiles this with g++ (-Wall -Wextra -Werror) together with
// firmware/clairix/ClairixSweepPlan.cpp and runs it before every firmware build
// (firmware/build.sh test runs only this).
#include "ClairixSweepPlan.h"

#include <cstdio>
#include <cstring>
#include <set>
#include <tuple>

using namespace clairix;

static int failures = 0;

#define CHECK(cond)                                                                                                              \
    do {                                                                                                                         \
        if (!(cond)) {                                                                                                           \
            std::fprintf(stderr, "%s:%d: CHECK failed: %s\n", __FILE__, __LINE__, #cond);                                        \
            failures++;                                                                                                          \
        }                                                                                                                        \
    } while (0)

static size_t plan(LorawanPlan p, bool down, SweepSlot *out)
{
    return buildPlan(p, down, out, kMaxSlots);
}

static bool has(const SweepSlot *s, size_t n, uint32_t f, uint8_t sf, uint16_t bw, bool inv)
{
    for (size_t i = 0; i < n; i++)
        if (s[i].freqHz == f && s[i].sf == sf && s[i].bwKhz == bw && s[i].invertIq == inv)
            return true;
    return false;
}

static void noDuplicates(const SweepSlot *s, size_t n)
{
    std::set<std::tuple<uint32_t, uint8_t, uint16_t, bool>> seen;
    for (size_t i = 0; i < n; i++)
        CHECK(seen.insert(std::make_tuple(s[i].freqHz, s[i].sf, s[i].bwKhz, s[i].invertIq)).second);
}

static void testRegions()
{
    // Meshtastic Config.LoRaConfig.RegionCode values (build.sh also checks these against the pinned tree).
    CHECK(planForRegion(0) == LorawanPlan::NONE);  // UNSET
    CHECK(planForRegion(1) == LorawanPlan::US915_SB2);
    CHECK(planForRegion(2) == LorawanPlan::NONE);  // EU_433
    CHECK(planForRegion(3) == LorawanPlan::EU868);
    CHECK(planForRegion(4) == LorawanPlan::NONE);  // CN
    CHECK(planForRegion(5) == LorawanPlan::AS923_1); // JP
    CHECK(planForRegion(6) == LorawanPlan::AU915_SB2); // ANZ
    CHECK(planForRegion(7) == LorawanPlan::KR920);
    CHECK(planForRegion(8) == LorawanPlan::AS923_1); // TW
    CHECK(planForRegion(9) == LorawanPlan::NONE);    // RU
    CHECK(planForRegion(10) == LorawanPlan::IN865);
    CHECK(planForRegion(12) == LorawanPlan::AS923_1); // TH
    CHECK(planForRegion(13) == LorawanPlan::NONE);    // LORA_24
    CHECK(planForRegion(17) == LorawanPlan::AS923_1); // MY_919
    CHECK(planForRegion(18) == LorawanPlan::AS923_1); // SG_923
    CHECK(planForRegion(255) == LorawanPlan::NONE);
}

static void testPlans()
{
    SweepSlot s[kMaxSlots];

    // US915 sub-band 2: 8 channels x SF7-10 at 125 kHz, plus channel 65 at 500 kHz SF8.
    size_t n = plan(LorawanPlan::US915_SB2, false, s);
    CHECK(n == 33);
    CHECK(has(s, n, 903900000, 7, 125, false));
    CHECK(has(s, n, 905300000, 10, 125, false));
    CHECK(has(s, n, 904600000, 8, 500, false));
    CHECK(!has(s, n, 903700000, 7, 125, false)); // channel 7 is sub-band 1
    CHECK(!has(s, n, 903900000, 11, 125, false));
    for (size_t i = 0; i < n; i++) {
        CHECK(!s[i].invertIq);
        CHECK(s[i].freqHz >= 903900000 && s[i].freqHz <= 905300000);
    }
    noDuplicates(s, n);

    n = plan(LorawanPlan::US915_SB2, true, s);
    CHECK(n == 33 + 32 + 1);
    CHECK(has(s, n, 923300000, 12, 500, true));
    CHECK(has(s, n, 927500000, 7, 500, true));
    noDuplicates(s, n);

    // AU915 sub-band 2: the US915 layout moved to 916.8-918.2 MHz; channel 65 at 917.5 MHz.
    n = plan(LorawanPlan::AU915_SB2, false, s);
    CHECK(n == 33);
    CHECK(has(s, n, 916800000, 7, 125, false));
    CHECK(has(s, n, 918200000, 10, 125, false));
    CHECK(has(s, n, 917500000, 8, 500, false));
    for (size_t i = 0; i < n; i++)
        CHECK(s[i].freqHz >= 916800000 && s[i].freqHz <= 918200000);
    noDuplicates(s, n);

    // EU868: 8 channels x SF7-12 at 125 kHz.
    n = plan(LorawanPlan::EU868, false, s);
    CHECK(n == 48);
    const uint32_t eu[] = {868100000, 868300000, 868500000, 867100000, 867300000, 867500000, 867700000, 867900000};
    for (uint32_t f : eu)
        for (uint8_t sf = 7; sf <= 12; sf++)
            CHECK(has(s, n, f, sf, 125, false));
    noDuplicates(s, n);
    n = plan(LorawanPlan::EU868, true, s);
    CHECK(n == 98);
    CHECK(has(s, n, 869525000, 9, 125, true));
    CHECK(has(s, n, 869525000, 12, 125, true));
    CHECK(has(s, n, 868100000, 12, 125, true));
    noDuplicates(s, n);

    n = plan(LorawanPlan::AS923_1, false, s);
    CHECK(n == 56);
    CHECK(has(s, n, 923200000, 10, 125, false));
    CHECK(has(s, n, 923400000, 7, 125, false));
    noDuplicates(s, n);
    n = plan(LorawanPlan::AS923_1, true, s);
    CHECK(n == 112);
    CHECK(n <= kMaxSlots);
    noDuplicates(s, n);

    n = plan(LorawanPlan::IN865, false, s);
    CHECK(n == 18);
    CHECK(has(s, n, 865062500, 12, 125, false));
    CHECK(plan(LorawanPlan::IN865, true, s) == 37);

    n = plan(LorawanPlan::KR920, false, s);
    CHECK(n == 18);
    CHECK(has(s, n, 922500000, 7, 125, false));
    CHECK(plan(LorawanPlan::KR920, true, s) == 37);

    CHECK(plan(LorawanPlan::NONE, true, s) == 0);

    // Every plan fits the slot array and a u8 plan_count, and uses only LoRaWAN SF/BW values.
    const LorawanPlan all[] = {LorawanPlan::US915_SB2, LorawanPlan::EU868, LorawanPlan::AU915_SB2,
                               LorawanPlan::AS923_1,   LorawanPlan::IN865, LorawanPlan::KR920};
    for (LorawanPlan p : all)
        for (int d = 0; d < 2; d++) {
            n = plan(p, d != 0, s);
            CHECK(n > 0 && n <= kMaxSlots && n <= 255);
            for (size_t i = 0; i < n; i++) {
                CHECK(s[i].sf >= 7 && s[i].sf <= 12);
                CHECK(s[i].bwKhz == 125 || s[i].bwKhz == 250 || s[i].bwKhz == 500);
                CHECK(s[i].freqHz > 860000000 && s[i].freqHz < 930000000);
                if (d == 0)
                    CHECK(!s[i].invertIq);
            }
        }

    // A short output array is never overrun and the count is clamped.
    SweepSlot few[4];
    std::memset(few, 0, sizeof(few));
    CHECK(buildPlan(LorawanPlan::EU868, false, few, 4) == 4);
    CHECK(buildPlan(LorawanPlan::EU868, false, nullptr, 0) == 0);
}

static void testRequests()
{
    Request r;
    const uint8_t start[] = {1, 1, 0x2c, 0x01, 0x00}; // 300 s
    CHECK(parseRequest(start, sizeof(start), &r));
    CHECK(r.type == MSG_START && r.seconds == 300 && r.flags == 0);

    const uint8_t startDown[] = {1, 1, 0x08, 0x07, 0x01}; // 1800 s, downlinks
    CHECK(parseRequest(startDown, sizeof(startDown), &r));
    CHECK(r.seconds == 1800 && r.flags == 1);

    const uint8_t min[] = {1, 1, 30, 0, 0};
    CHECK(parseRequest(min, sizeof(min), &r) && r.seconds == 30);
    const uint8_t tooShort[] = {1, 1, 29, 0, 0};
    CHECK(!parseRequest(tooShort, sizeof(tooShort), &r));
    const uint8_t tooLong[] = {1, 1, 0x09, 0x07, 0}; // 1801
    CHECK(!parseRequest(tooLong, sizeof(tooLong), &r));
    const uint8_t badFlags[] = {1, 1, 60, 0, 2};
    CHECK(!parseRequest(badFlags, sizeof(badFlags), &r));
    const uint8_t badVersion[] = {2, 1, 60, 0, 0};
    CHECK(!parseRequest(badVersion, sizeof(badVersion), &r));
    const uint8_t truncated[] = {1, 1, 60, 0};
    CHECK(!parseRequest(truncated, sizeof(truncated), &r));
    const uint8_t trailing[] = {1, 1, 60, 0, 0, 0};
    CHECK(!parseRequest(trailing, sizeof(trailing), &r));

    const uint8_t stop[] = {1, 2};
    CHECK(parseRequest(stop, sizeof(stop), &r) && r.type == MSG_STOP);
    const uint8_t stopLong[] = {1, 2, 0};
    CHECK(!parseRequest(stopLong, sizeof(stopLong), &r));
    const uint8_t status[] = {1, 16, 0, 0, 0, 0, 0, 0};
    CHECK(!parseRequest(status, sizeof(status), &r)); // radio -> phone types are not requests
    const uint8_t one[] = {1};
    CHECK(!parseRequest(one, sizeof(one), &r));
    CHECK(!parseRequest(nullptr, 0, &r));
}

static void testStatus()
{
    uint8_t b[16];
    CHECK(encodeStatus(b, sizeof(b), STATE_SWEEPING, REASON_OK, 1, 0x0102, 33) == 8);
    const uint8_t want[] = {1, 16, 1, 0, 1, 0x02, 0x01, 33};
    CHECK(std::memcmp(b, want, sizeof(want)) == 0);
    CHECK(encodeStatus(b, 7, 0, 0, 0, 0, 0) == 0);
}

static void testFrame()
{
    uint8_t b[64];
    uint8_t phy[40];
    for (size_t i = 0; i < sizeof(phy); i++)
        phy[i] = (uint8_t)(0xa0 + i);

    // A 40-byte PHYPayload: only the first 16 bytes may leave the radio.
    size_t n = encodeFrame(b, sizeof(b), 903900000, 10, 125, -117, snrToQ4(-7.25f), true, phy, sizeof(phy));
    CHECK(n == 14 + 16);
    CHECK(b[0] == 1 && b[1] == 17);
    CHECK(b[2] == 0x60 && b[3] == 0x6b && b[4] == 0xe0 && b[5] == 0x35); // 903900000 = 0x35E06B60, little-endian
    CHECK(b[6] == 10);
    CHECK(b[7] == 125 && b[8] == 0);
    CHECK((int16_t)(b[9] | (b[10] << 8)) == -117);
    CHECK((int8_t)b[11] == -29);
    CHECK(b[12] == 1);
    CHECK(b[13] == 16);
    CHECK(std::memcmp(b + 14, phy, 16) == 0);

    // A short frame is copied whole.
    n = encodeFrame(b, sizeof(b), 868100000, 12, 125, -90, 40, false, phy, 5);
    CHECK(n == 19 && b[13] == 5 && b[12] == 0 && (int8_t)b[11] == 40);
    CHECK(b[7] == 125);

    n = encodeFrame(b, sizeof(b), 904600000, 8, 500, -100, 0, true, phy, 0);
    CHECK(n == 14 && b[13] == 0 && b[7] == 0xf4 && b[8] == 0x01);

    // Too small an output buffer: nothing written.
    CHECK(encodeFrame(b, 20, 1, 7, 125, 0, 0, true, phy, 16) == 0);
}

static void testConversions()
{
    CHECK(rssiToDbm(-117.4f) == -117);
    CHECK(rssiToDbm(-117.6f) == -118);
    CHECK(rssiToDbm(5.0f) == 5);
    CHECK(snrToQ4(-7.25f) == -29);
    CHECK(snrToQ4(10.0f) == 40);
    CHECK(snrToQ4(100.0f) == 127);
    CHECK(snrToQ4(-100.0f) == -128);
}

int main()
{
    testRegions();
    testPlans();
    testRequests();
    testStatus();
    testFrame();
    testConversions();
    if (failures) {
        std::fprintf(stderr, "%d check(s) failed\n", failures);
        return 1;
    }
    std::printf("sweep plan and codec: all checks passed\n");
    return 0;
}
