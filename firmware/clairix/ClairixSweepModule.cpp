// Clairix LoRa tracker sweep module (portnum 401).
//
// Part of Clairix's build of the Meshtastic firmware (firmware/README.md in the Clairix repository).
// Copyright (C) the Clairix contributors.
// SPDX-License-Identifier: GPL-3.0-only
#include "ClairixSweepModule.h"

#if !MESHTASTIC_EXCLUDE_CLAIRIX_SWEEP

#include "MeshService.h"
#include "NodeDB.h"
#include "Router.h"

#include <string.h>

using namespace clairix;

ClairixSweepModule *clairixSweepModule;

namespace
{
const uint32_t kTickMs = 50;            // while sweeping
const uint32_t kStartWaitMs = 5000;     // how long START waits for a mesh frame in flight before "radio busy"
const uint32_t kStartRetryMs = 100;
const uint32_t kMaxHopDeferMs = 3000;   // a frame being received holds the slot at most this long past its dwell
const uint32_t kHopDeferRetryMs = 20;

bool reached(uint32_t now, uint32_t at)
{
    return (int32_t)(now - at) >= 0;
}
} // namespace

ClairixSweepModule::ClairixSweepModule()
    : SinglePortModule("clairix-sweep", (meshtastic_PortNum)kSweepPortNum), concurrency::OSThread("ClairixSweep")
{
    // Nothing to do until the phone asks: the thread sleeps until handleReceived() wakes it.
    disable();
}

ProcessMessage ClairixSweepModule::handleReceived(const meshtastic_MeshPacket &mp)
{
    // Only a client on this node's own API (the paired phone) may start or stop a sweep. Packets from
    // the API reach modules with from == 0 (MeshService::handleToRadio), the same check AdminModule
    // uses for local requests. Anything on portnum 401 from the mesh is dropped here, which also keeps
    // a forged STATUS or FRAME from another node from reaching the phone.
    if (mp.from != 0) {
        LOG_WARN("Clairix sweep: ignore portnum %u packet from node 0x%x", kSweepPortNum, mp.from);
        return ProcessMessage::STOP;
    }
    if (mp.which_payload_variant != meshtastic_MeshPacket_decoded_tag)
        return ProcessMessage::STOP;

    Request req;
    if (!parseRequest(mp.decoded.payload.bytes, mp.decoded.payload.size, &req)) {
        LOG_WARN("Clairix sweep: bad request (%u bytes)", mp.decoded.payload.size);
        sendStatus(STATE_REFUSED, REASON_BAD_REQUEST, phase == Phase::SWEEPING ? secondsLeft(millis()) : 0,
                   phase == Phase::SWEEPING ? (uint8_t)slotCount : 0);
        return ProcessMessage::STOP;
    }
    if (req.type == MSG_START)
        handleStart(req);
    else
        handleStop();
    return ProcessMessage::STOP;
}

void ClairixSweepModule::handleStart(const Request &req)
{
    uint8_t region = (uint8_t)config.lora.region;
    LorawanPlan plan = planForRegion(region);
    bool down = (req.flags & kFlagIncludeDownlink) != 0;
    if (plan == LorawanPlan::NONE) {
        LOG_WARN("Clairix sweep: region %u has no LoRaWAN plan", region);
        sendStatus(STATE_REFUSED, REASON_REGION_UNSUPPORTED, 0, 0);
        return;
    }
    if (!RadioLibInterface::instance) {
        LOG_WARN("Clairix sweep: no RadioLib radio");
        sendStatus(STATE_REFUSED, REASON_RADIO_BUSY, 0, 0);
        return;
    }

    if (phase == Phase::SWEEPING && region == sweepRegion) {
        // A new START while sweeping replaces the time left (and the plan, if the flags changed).
        uint32_t now = millis();
        if (!RadioLibInterface::instance->beginTakeover(this, (uint32_t)req.seconds * 1000 + kWatchdogGraceMs)) {
            sendStatus(STATE_REFUSED, REASON_RADIO_BUSY, secondsLeft(now), (uint8_t)slotCount);
            return;
        }
        if (req.flags != requestedFlags) {
            slotCount = buildPlan(plan, down, slots, kMaxSlots);
            slotIndex = slotCount - 1; // hop() moves to slot 0
            nextHopAt = now;
        }
        requestedSeconds = req.seconds;
        requestedFlags = req.flags;
        sweepEndsAt = now + (uint32_t)req.seconds * 1000;
        nextStatusAt = now + kStatusIntervalMs;
        sendStatus(STATE_SWEEPING, REASON_OK, secondsLeft(now), (uint8_t)slotCount);
        wake();
        return;
    }
    if (phase == Phase::SWEEPING) // the region changed under a running sweep: end it, start afresh
        finish(REASON_FINISHED);

    requestedSeconds = req.seconds;
    requestedFlags = req.flags;
    sweepRegion = region;
    slotCount = buildPlan(plan, down, slots, kMaxSlots);
    if (phase != Phase::STARTING)
        startRequestedAt = millis();
    phase = Phase::STARTING;
    LOG_INFO("Clairix sweep: START %u s, %s, %u slots%s", req.seconds, planName(plan), (unsigned)slotCount,
             down ? " (with downlinks)" : "");
    wake();
}

void ClairixSweepModule::handleStop()
{
    if (phase == Phase::SWEEPING) {
        finish(REASON_STOPPED);
        return;
    }
    phase = Phase::IDLE;
    sendStatus(STATE_IDLE, REASON_STOPPED, 0, 0);
}

int32_t ClairixSweepModule::runOnce()
{
    uint32_t now = millis();
    RadioLibInterface *radio = RadioLibInterface::instance;

    switch (phase) {
    case Phase::IDLE:
        return disable();

    case Phase::STARTING:
        if (radio && radio->beginTakeover(this, (uint32_t)requestedSeconds * 1000 + kWatchdogGraceMs)) {
            beginSweep(now);
            return kTickMs;
        }
        if (!radio || reached(now, startRequestedAt + kStartWaitMs)) {
            LOG_WARN("Clairix sweep: radio stayed busy, refused");
            phase = Phase::IDLE;
            sendStatus(STATE_REFUSED, REASON_RADIO_BUSY, 0, (uint8_t)slotCount);
            return disable();
        }
        return kStartRetryMs;

    case Phase::SWEEPING:
        break;
    }

    flushFrames();

    if (aborted) { // the radio's own deadline ended the takeover (this thread was starved past it)
        aborted = false;
        phase = Phase::IDLE;
        sendStatus(STATE_IDLE, REASON_FINISHED, 0, (uint8_t)slotCount);
        return disable();
    }
    if (!radio || !radio->isTakenOver()) {
        finish(REASON_FINISHED);
        return disable();
    }
    if (reached(now, sweepEndsAt)) {
        finish(REASON_FINISHED);
        return disable();
    }
    // The phone went away (BLE disconnect, or whichever API it used): give the radio back now rather
    // than at the deadline. Only when a client was connected at the start, so there is one to lose.
    if (apiStateAtStart != MeshService::STATE_DISCONNECTED && service->api_state == MeshService::STATE_DISCONNECTED) {
        LOG_INFO("Clairix sweep: phone disconnected");
        finish(REASON_STOPPED);
        return disable();
    }
    if ((uint8_t)config.lora.region != sweepRegion) { // the plan no longer matches the radio's region
        finish(REASON_FINISHED);
        return disable();
    }

    if (reached(now, nextStatusAt)) {
        nextStatusAt = now + kStatusIntervalMs;
        sendStatus(STATE_SWEEPING, REASON_OK, secondsLeft(now), (uint8_t)slotCount);
    }

    if (reached(now, nextHopAt)) {
        if (radio->takeoverFrameInProgress() && !reached(now, nextHopAt + kMaxHopDeferMs))
            return kHopDeferRetryMs; // let the frame on this slot finish
        hop(now);
        if (phase != Phase::SWEEPING)
            return disable();
    }
    return kTickMs;
}

void ClairixSweepModule::beginSweep(uint32_t now)
{
    phase = Phase::SWEEPING;
    aborted = false;
    pendingHead = pendingCount = 0;
    framesSeen = framesDropped = 0;
    apiStateAtStart = service->api_state;
    sweepEndsAt = now + (uint32_t)requestedSeconds * 1000;
    nextStatusAt = now + kStatusIntervalMs;
    slotIndex = slotCount - 1; // hop() moves to slot 0
    hop(now);
    if (phase == Phase::SWEEPING)
        sendStatus(STATE_SWEEPING, REASON_OK, secondsLeft(now), (uint8_t)slotCount);
}

void ClairixSweepModule::hop(uint32_t now)
{
    slotIndex = (slotIndex + 1) % slotCount;
    const SweepSlot &s = slots[slotIndex];
    if (!RadioLibInterface::instance->takeoverListen(s.freqHz / 1000000.0f, s.sf, (float)s.bwKhz, kLorawanSyncWord,
                                                     kLorawanPreamble, s.invertIq)) {
        finish(REASON_RADIO_BUSY);
        return;
    }
    nextHopAt = now + kDwellMs;
}

void ClairixSweepModule::finish(uint8_t reason)
{
    flushFrames();
    RadioLibInterface *radio = RadioLibInterface::instance;
    if (radio && radio->isTakenOver())
        radio->endTakeover();
    phase = Phase::IDLE;
    LOG_INFO("Clairix sweep: ended (reason %u), %u frames heard, %u not reported", reason, framesSeen, framesDropped);
    sendStatus(STATE_IDLE, reason, 0, (uint8_t)slotCount);
}

void ClairixSweepModule::onTakeoverFrame(const uint8_t *header, size_t headerLen, size_t frameLen, float rssi, float snr,
                                         bool crcOk)
{
    (void)frameLen;
    framesSeen++;
    if (phase != Phase::SWEEPING || slotCount == 0)
        return;
    if (pendingCount == kPendingFrames) {
        framesDropped++;
        return;
    }
    PendingFrame &f = pending[(pendingHead + pendingCount) % kPendingFrames];
    f.slot = slots[slotIndex];
    f.rssiDbm = rssiToDbm(rssi);
    f.snrQ4 = snrToQ4(snr);
    f.crcOk = crcOk;
    f.len = (uint8_t)(headerLen < kMaxHeaderBytes ? headerLen : kMaxHeaderBytes);
    memcpy(f.header, header, f.len);
    pendingCount++;
    wake();
}

void ClairixSweepModule::onTakeoverAborted()
{
    aborted = true;
    wake();
}

void ClairixSweepModule::flushFrames()
{
    uint8_t buf[kFrameMaxLen];
    while (pendingCount) {
        const PendingFrame &f = pending[pendingHead];
        size_t n = encodeFrame(buf, sizeof(buf), f.slot.freqHz, f.slot.sf, f.slot.bwKhz, f.rssiDbm, f.snrQ4, f.crcOk, f.header,
                               f.len);
        pendingHead = (pendingHead + 1) % kPendingFrames;
        pendingCount--;
        if (n)
            sendToPhone(buf, n);
    }
}

void ClairixSweepModule::wake()
{
    OSThread::enabled = true;
    setIntervalFromNow(0);
}

uint16_t ClairixSweepModule::secondsLeft(uint32_t now) const
{
    if (phase != Phase::SWEEPING || reached(now, sweepEndsAt))
        return 0;
    uint32_t left = (sweepEndsAt - now + 999) / 1000;
    return left > 0xffff ? 0xffff : (uint16_t)left;
}

void ClairixSweepModule::sendStatus(uint8_t state, uint8_t reason, uint16_t left, uint8_t planCount)
{
    uint8_t buf[kStatusLen];
    size_t n = encodeStatus(buf, sizeof(buf), state, reason, (uint8_t)config.lora.region, left, planCount);
    if (n)
        sendToPhone(buf, n);
}

void ClairixSweepModule::sendToPhone(const uint8_t *payload, size_t len)
{
    // To the phone only: FromRadio, decoded, portnum 401, from and to this node, channel 0. Never
    // handed to the router, so it can never be transmitted.
    meshtastic_MeshPacket *p = router->allocForSending();
    if (!p)
        return;
    p->to = nodeDB->getNodeNum();
    p->channel = 0;
    p->want_ack = false;
    p->decoded.portnum = (meshtastic_PortNum)kSweepPortNum;
    if (len > sizeof(p->decoded.payload.bytes))
        len = sizeof(p->decoded.payload.bytes);
    memcpy(p->decoded.payload.bytes, payload, len);
    p->decoded.payload.size = len;
    service->sendToPhone(p);
}

#endif
