// Clairix LoRa tracker sweep: the channel plans and the phone <-> radio message format.
//
// Part of Clairix's build of the Meshtastic firmware (firmware/README.md in the Clairix repository).
// Copyright (C) the Clairix contributors.
// SPDX-License-Identifier: GPL-3.0-only
//
// This file is pure C++ with no Meshtastic, Arduino or RadioLib dependency, so the host-side test
// (firmware/test/test_sweep_plan.cpp) compiles it with plain g++. The message layouts follow
// CONTRACT v1 exactly: every message starts with version (u8) = 1 and type (u8), and every
// multi-byte integer is little-endian.
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace clairix
{

/// The sweep's Meshtastic portnum, inside the 256-511 private-app range (bundles use 400).
static const uint16_t kSweepPortNum = 401;
static const uint8_t kProtocolVersion = 1;

enum MessageType : uint8_t {
    MSG_START = 1,
    MSG_STOP = 2,
    MSG_STATUS = 16,
    MSG_FRAME = 17,
};

enum SweepState : uint8_t {
    STATE_IDLE = 0, // the mesh has the radio
    STATE_SWEEPING = 1,
    STATE_REFUSED = 2,
};

enum SweepReason : uint8_t {
    REASON_OK = 0,
    REASON_REGION_UNSUPPORTED = 1,
    REASON_RADIO_BUSY = 2,
    REASON_BAD_REQUEST = 3,
    REASON_FINISHED = 4,
    REASON_STOPPED = 5,
};

static const uint16_t kMinSeconds = 30;
static const uint16_t kMaxSeconds = 1800;
/// START flags bit 0: also listen on the channels the region uses for downlinks.
static const uint8_t kFlagIncludeDownlink = 0x01;
/// FRAME never carries more than this many bytes of a PHYPayload (MHDR, DevAddr, FCtrl, FCnt, FOpts).
static const size_t kMaxHeaderBytes = 16;

static const uint32_t kDwellMs = 2000;          // time on each (frequency, SF, BW) slot
static const uint32_t kStatusIntervalMs = 30000; // STATUS while sweeping
static const uint32_t kWatchdogGraceMs = 10000;  // the radio layer ends a sweep at seconds + this, whatever happens

/// LoRaWAN Regional Parameters (RP002-1.0.x) public sync word.
static const uint8_t kLorawanSyncWord = 0x34;
static const uint16_t kLorawanPreamble = 8;

static const size_t kStatusLen = 8;
static const size_t kFrameFixedLen = 14; // FRAME without its header bytes
static const size_t kFrameMaxLen = kFrameFixedLen + kMaxHeaderBytes;

enum class LorawanPlan : uint8_t {
    NONE = 0,
    US915_SB2,
    EU868,
    AU915_SB2,
    AS923_1,
    IN865,
    KR920,
};

/// One listening slot. Uplinks use normal IQ; downlinks (START flag bit 0) are sent with inverted IQ
/// by every LoRaWAN gateway, so those slots invert IQ or nothing would ever be heard on them.
struct SweepSlot {
    uint32_t freqHz;
    uint16_t bwKhz;
    uint8_t sf;
    bool invertIq;
};

/// Large enough for the largest plan (AS923-1 with downlinks: 112 slots). STATUS.plan_count is a u8.
static const size_t kMaxSlots = 128;

/// Which LoRaWAN plan a Meshtastic Config.LoRaConfig.RegionCode maps to (NONE when there is none).
LorawanPlan planForRegion(uint8_t meshtasticRegion);

const char *planName(LorawanPlan plan);

/// Writes the plan's slots to out (at most maxSlots) and returns how many it wrote.
size_t buildPlan(LorawanPlan plan, bool includeDownlink, SweepSlot *out, size_t maxSlots);

struct Request {
    uint8_t type;     // MSG_START or MSG_STOP
    uint16_t seconds; // START only
    uint8_t flags;    // START only
};

/// Parses a phone -> radio payload. False for anything the contract does not allow: another
/// version, an unknown type, a wrong length, seconds outside 30..1800, or a reserved flag bit set.
bool parseRequest(const uint8_t *buf, size_t len, Request *out);

/// STATUS: version, type=16, state u8, reason u8, region u8, seconds_left u16, plan_count u8.
size_t encodeStatus(uint8_t *out, size_t cap, uint8_t state, uint8_t reason, uint8_t region, uint16_t secondsLeft,
                    uint8_t planCount);

/// FRAME: version, type=17, freq_hz u32, sf u8, bw_khz u16, rssi_dbm i16, snr_q4 i8, crc_ok u8, len u8,
/// header[len] with len = min(16, phyLen). Bytes of phy past the 16th are never copied.
size_t encodeFrame(uint8_t *out, size_t cap, uint32_t freqHz, uint8_t sf, uint16_t bwKhz, int16_t rssiDbm, int8_t snrQ4,
                   bool crcOk, const uint8_t *phy, size_t phyLen);

int16_t rssiToDbm(float rssi);
int8_t snrToQ4(float snr);

} // namespace clairix
