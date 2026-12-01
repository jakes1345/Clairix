// Clairix LoRa tracker sweep module (portnum 401).
//
// Part of Clairix's build of the Meshtastic firmware (firmware/README.md in the Clairix repository).
// Copyright (C) the Clairix contributors.
// SPDX-License-Identifier: GPL-3.0-only
//
// On START from the phone, pauses the mesh, listens on the region's LoRaWAN channels for the
// requested time and reports each frame's first 16 bytes to the phone, then gives the radio back
// to the mesh. Receive only: it never transmits and never decrypts. Protocol: CONTRACT v1, in
// clairix/ClairixSweepPlan.h.
#pragma once

#include "configuration.h"

#if !MESHTASTIC_EXCLUDE_CLAIRIX_SWEEP

#include "ClairixSweepPlan.h"
#include "RadioLibInterface.h"
#include "SinglePortModule.h"
#include "concurrency/OSThread.h"

class ClairixSweepModule : public SinglePortModule, public RadioTakeoverListener, private concurrency::OSThread
{
  public:
    ClairixSweepModule();

    // RadioTakeoverListener, called on the radio thread (Meshtastic's cooperative main loop).
    void onTakeoverFrame(const uint8_t *header, size_t headerLen, size_t frameLen, float rssi, float snr, bool crcOk) override;
    void onTakeoverAborted() override;

  protected:
    ProcessMessage handleReceived(const meshtastic_MeshPacket &mp) override;
    int32_t runOnce() override;

  private:
    enum class Phase : uint8_t { IDLE, STARTING, SWEEPING };

    struct PendingFrame {
        clairix::SweepSlot slot;
        int16_t rssiDbm;
        int8_t snrQ4;
        bool crcOk;
        uint8_t len;
        uint8_t header[clairix::kMaxHeaderBytes];
    };
    static const uint8_t kPendingFrames = 16;

    Phase phase = Phase::IDLE;
    clairix::SweepSlot slots[clairix::kMaxSlots];
    size_t slotCount = 0;
    size_t slotIndex = 0;
    uint8_t sweepRegion = 0;
    uint16_t requestedSeconds = 0;
    uint8_t requestedFlags = 0;
    int apiStateAtStart = 0;
    bool aborted = false;
    uint32_t startRequestedAt = 0;
    uint32_t sweepEndsAt = 0;
    uint32_t nextHopAt = 0;
    uint32_t nextStatusAt = 0;
    uint32_t framesSeen = 0;
    uint32_t framesDropped = 0;

    PendingFrame pending[kPendingFrames];
    uint8_t pendingHead = 0;
    uint8_t pendingCount = 0;

    void handleStart(const clairix::Request &req);
    void handleStop();
    void beginSweep(uint32_t now);
    void hop(uint32_t now);
    void finish(uint8_t reason);
    void flushFrames();
    void wake();
    uint16_t secondsLeft(uint32_t now) const;
    void sendStatus(uint8_t state, uint8_t reason, uint16_t secondsLeft, uint8_t planCount);
    void sendToPhone(const uint8_t *payload, size_t len);
};

extern ClairixSweepModule *clairixSweepModule;

#endif
