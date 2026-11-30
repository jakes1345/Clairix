// Receive-only radio takeover for the Clairix LoRa tracker sweep: the RadioLibInterface members that
// firmware/patches/0001-clairix-sweep-hooks.patch declares.
//
// Part of Clairix's build of the Meshtastic firmware (firmware/README.md in the Clairix repository).
// Copyright (C) the Clairix contributors.
// SPDX-License-Identifier: GPL-3.0-only
//
// While a RadioTakeoverListener holds the radio:
//  - nothing is transmitted. RadioLibInterface::send() still queues mesh packets, but onNotify()
//    ignores TRANSMIT_DELAY_COMPLETED and startSend() refuses (the patch), so the queue waits;
//  - every received frame goes to the listener (its first 16 bytes at most), not to the router;
//  - the periodic AGC reset in main.cpp is skipped (it would restart Meshtastic's receive mode).
// endTakeover() puts the radio back through Meshtastic's own reconfigure(), which re-applies the
// frequency, spreading factor, bandwidth, coding rate, sync word, preamble and power from the
// node's config and restarts receiving; then the queued mesh packets are sent.
//
// Everything here runs on Meshtastic's cooperative main loop (the radio thread is a
// NotifiedWorkerThread), so it never races the module that called it.
#include "RadioLibInterface.h"
#include "configuration.h"

#if !MESHTASTIC_EXCLUDE_CLAIRIX_SWEEP

namespace
{
const size_t kTakeoverHeaderBytes = 16; // never read more of a frame than the listener may report
}

bool RadioLibInterface::beginTakeover(RadioTakeoverListener *listener, uint32_t maxDurationMs)
{
    if (!listener || !iface)
        return false;
    if (takeover == listener) { // the same sweep asked again (a new START): only the deadline moves
        takeoverDeadlineMs = millis() + maxDurationMs;
        return true;
    }
    if (takeover)
        return false;
    // Let Meshtastic handle what is already pending (a received frame, a transmission due), then
    // let a mesh transmission or a frame already arriving finish first; the caller retries.
    checkNotification();
    if (sendingPacket != NULL || (isReceiving && isActivelyReceiving()))
        return false;

    // From here on nothing pending can start a transmission: onNotify() sees the takeover.
    takeover = listener;
    setStandby(); // Meshtastic's own way out of receive: radio to standby, ISR detached
    takeoverDeadlineMs = millis() + maxDurationMs;
    LOG_INFO("Clairix sweep: radio taken over for at most %u ms, mesh TX paused", maxDurationMs);
    return true;
}

bool RadioLibInterface::takeoverListen(float freqMhz, uint8_t spreadingFactor, float bandwidthKhz, uint8_t syncWordValue,
                                       uint16_t preamble, bool invertIq)
{
    if (!takeover)
        return false;

    disableInterrupt();
    int16_t err = iface->standby();
    if (err == RADIOLIB_ERR_NONE)
        err = iface->setFrequency(freqMhz);
    if (err == RADIOLIB_ERR_NONE) {
        DataRate_t dr;
        dr.lora.spreadingFactor = spreadingFactor;
        dr.lora.bandwidth = bandwidthKhz;
        dr.lora.codingRate = 5; // 4/5 as LoRaWAN; in explicit-header mode the receiver takes CR from each header
        err = iface->setDataRate(dr, RADIOLIB_MODEM_LORA);
    }
    if (err == RADIOLIB_ERR_NONE) {
        uint8_t sw = syncWordValue; // SX126x: written as 0x3444 (LoRaWAN public) for 0x34; SX127x: 0x34
        err = iface->setSyncWord(&sw, 1);
    }
    if (err == RADIOLIB_ERR_NONE)
        err = iface->setPreambleLength(preamble);
    if (err == RADIOLIB_ERR_NONE)
        err = iface->invertIQ(invertIq);
    // Explicit header and CRC on are Meshtastic's own settings (it never changes them), so they are
    // already in force; continuous receive takes the CRC flag from each frame's header.
    if (err == RADIOLIB_ERR_NONE)
        err = iface->startReceive();
    if (err != RADIOLIB_ERR_NONE) {
        LOG_ERROR("Clairix sweep: cannot listen on %.3f MHz SF%u BW%.0f, %s%d", freqMhz, spreadingFactor, bandwidthKhz,
                  radioLibErr, err);
        return false;
    }
    enableInterrupt(isrRxLevel0);
    return true;
}

bool RadioLibInterface::takeoverFrameInProgress()
{
    if (!takeover)
        return false;
    // A valid LoRa header has arrived and the frame is still coming in: do not hop away from it.
    return iface->checkIrq(RADIOLIB_IRQ_HEADER_VALID) > 0 && iface->checkIrq(RADIOLIB_IRQ_RX_DONE) <= 0;
}

void RadioLibInterface::takeoverRestartRx()
{
    int16_t err = iface->startReceive();
    if (err != RADIOLIB_ERR_NONE)
        LOG_ERROR("Clairix sweep: restart receive %s%d", radioLibErr, err);
    enableInterrupt(isrRxLevel0);
}

void RadioLibInterface::takeoverHandleRx()
{
    if (iface->checkIrq(RADIOLIB_IRQ_RX_DONE) <= 0) { // a spurious or already-handled interrupt
        takeoverRestartRx();
        return;
    }

    size_t frameLen = iface->getPacketLength();
    uint8_t header[kTakeoverHeaderBytes];
    size_t headerLen = frameLen < kTakeoverHeaderBytes ? frameLen : kTakeoverHeaderBytes;
    int16_t state = RADIOLIB_ERR_NONE;
    if (headerLen > 0)
        state = iface->readData(header, headerLen); // only the first 16 bytes leave the radio's buffer
    float rssi = iface->getRSSI();
    float snr = iface->getSNR();

    bool crcOk = state == RADIOLIB_ERR_NONE;
    bool usable = crcOk || state == RADIOLIB_ERR_CRC_MISMATCH || state == RADIOLIB_ERR_LORA_HEADER_DAMAGED;
    takeoverRestartRx();

    if (usable && frameLen > 0 && takeover)
        takeover->onTakeoverFrame(header, headerLen, frameLen, rssi, snr, crcOk);
    else if (!usable)
        LOG_DEBUG("Clairix sweep: frame dropped, %s%d", radioLibErr, state);
}

void RadioLibInterface::endTakeover()
{
    if (!takeover)
        return;
    takeover = nullptr;
    takeoverDeadlineMs = 0;

    disableInterrupt();
    iface->standby();
    // Meshtastic never inverts IQ, and reconfigure() does not set it, so it goes back first.
    iface->invertIQ(false);
    // Meshtastic's own path: frequency, SF, BW, CR, sync word, preamble and power from the node's
    // config, then receive as before.
    reconfigure();
    // Send whatever the mesh queued during the sweep.
    setTransmitDelay();
    LOG_INFO("Clairix sweep: radio returned to the mesh");
}

void RadioLibInterface::takeoverCheckWatchdog()
{
    if (takeover && (int32_t)(millis() - takeoverDeadlineMs) >= 0) {
        RadioTakeoverListener *listener = takeover;
        LOG_WARN("Clairix sweep: deadline passed, restoring the mesh");
        endTakeover();
        listener->onTakeoverAborted();
    }
}

#endif
