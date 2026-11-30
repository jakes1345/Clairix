# Clairix radio firmware: Meshtastic plus a LoRaWAN tracker sweep

Clairix already carries its own bundles over LoRa through a paired Meshtastic radio
(`android/app/src/main/java/app/clairix/comms/lora/`). Stock Meshtastic firmware hands the phone
Meshtastic packets only, so a LoRa GPS tracker that reports over LoRaWAN (The Things Network,
Helium, a private network) is invisible to it, even when it sits in the bag next to the radio.

This directory builds Meshtastic with one extra module, `ClairixSweepModule`. When the phone asks,
the module pauses the mesh, listens on the region's LoRaWAN channels for a few minutes, tells the
phone what it heard (the first 16 bytes of each frame: who sent it and how often, never what it
says), and then gives the radio back to the mesh exactly as it was configured.

Everything else is unchanged Meshtastic: the radio still joins your mesh, still relays Clairix
bundles, and still works with the Meshtastic apps.

## Boards

Built and published as CI artifacts (`.github/workflows/firmware.yml`) for:

| Board | PlatformIO env | Radio | Files |
|---|---|---|---|
| Heltec WiFi LoRa 32 V3 | `heltec-v3` | SX1262 | `.bin` (update), `.factory.bin` (full image) |
| Heltec WiFi LoRa 32 V4 | `heltec-v4` | SX1262, with a GC1109 or KCT8103L front end | `.bin`, `.factory.bin` |
| RAK WisBlock 4631 | `rak4631` | SX1262 | `.uf2` (drag and drop), `.zip` (Bluetooth DFU), `.hex` |
| LILYGO T-Beam | `tbeam` | SX1262, or SX1276 on older boards | `.bin`, `.factory.bin` |

The sweep is written against RadioLib's generic radio interface, so any Meshtastic board with an
SX126x, SX127x or LR11x0 radio should work: `firmware/build.sh <env>` builds any Meshtastic env.
Only the four above are built in CI. SX127x support is compiled into `tbeam` but has not been
tried on a radio, and neither has the Heltec V4. The sweep only receives, and the V4's front end
stays in receive mode while it does: Meshtastic leaves it there before the sweep takes the radio
(`setStandby()` does not touch it), and the sweep never transmits.

## Build

```sh
python3 -m pip install --require-hashes -r firmware/requirements.txt   # PlatformIO, adafruit-nrfutil
firmware/build.sh heltec-v3 heltec-v4 rak4631 tbeam
ls firmware/out/*/
```

`build.sh`:

1. compiles and runs `test/test_sweep_plan.cpp` with g++ (channel plans and message encoding;
   `firmware/build.sh test` runs only this);
2. clones the Meshtastic release pinned in `meshtastic.ref` (currently **v2.7.26.54e0d8d**, the
   latest stable 2.x) into `firmware/.build/` and refuses to go on unless the tag is the pinned
   commit;
3. checks that the Meshtastic region codes the channel plans use are numbered as expected;
4. copies `clairix/` to `src/modules/clairix/` and applies `patches/*.patch` with `git apply`;
5. runs `pio run -e <env>` and copies the firmware files to `firmware/out/<env>/` as
   `clairix-firmware-<env>-<version>.*`.

The first build downloads a few GB (toolchains, frameworks, about 60 libraries) from
registry.platformio.org and github.com. If your network lets git reach GitHub but refuses archive
downloads, `CLAIRIX_PIO_GIT_DEPS=1 firmware/build.sh ...` fetches the same library revisions with
git. Meshtastic's build also installs nanopb's Python dependencies (protobuf, grpcio-tools) from
PyPI by itself; that is upstream's build, not something this directory adds.

The version string is Meshtastic's own (`2.7.26.54e0d8d`): the Meshtastic apps show the same
version as stock firmware. The file names start with `clairix-` so the two are not mixed up.

### What the patch touches

`patches/0001-clairix-sweep-hooks.patch` is the whole change to Meshtastic's own files, about 80
lines, every one inside `#if !MESHTASTIC_EXCLUDE_CLAIRIX_SWEEP`:

- `src/mesh/RadioLibInterface.h`: a `RadioTakeoverListener` interface and five methods
  (`beginTakeover`, `takeoverListen`, `takeoverFrameInProgress`, `endTakeover`, `isTakenOver`),
  implemented in `clairix/RadioLibTakeover.cpp`.
- `src/mesh/RadioLibInterface.cpp`: while a sweep holds the radio, `onNotify` sends received frames
  to the sweep and drops the "time to transmit" event; `startSend` puts any packet back in the queue
  instead of transmitting; `canSleep` says no; the once-a-second missed-IRQ poll also enforces the
  sweep's deadline.
- `src/main.cpp`: the periodic AGC reset is skipped during a sweep (it restarts Meshtastic's receive
  mode).
- `src/modules/Modules.cpp`: creates the module (before the routing module, which must stay last).

Build with `-DMESHTASTIC_EXCLUDE_CLAIRIX_SWEEP=1` and the result is stock Meshtastic.

## Flash

The radio must already have its Meshtastic region set (US, EU_868, ANZ, ...); the sweep uses it to
choose a channel plan.

- **Heltec V3, Heltec V4, T-Beam** (already running Meshtastic 2.7): keep the settings and write the app image
  at the update offset:
  `esptool --chip esp32s3 --baud 921600 write-flash 0x10000 clairix-firmware-heltec-v3-<version>.bin`
  (`--chip esp32` for the T-Beam). For a blank board, run Meshtastic's `bin/device-install.sh` from
  the same release with the `.factory.bin`.
- **RAK4631**: double-press reset, and copy the `.uf2` to the `RAK4631` drive that appears. Or send
  the `.zip` over Bluetooth with nRF Connect / `adafruit-nrfutil dfu ble`.

To go back, flash stock Meshtastic of the same version (flasher.meshtastic.org); the configuration
is kept.

## What it does

The full wire format, and what the app does with each frame, is in [docs/LORA-SWEEP.md](../docs/LORA-SWEEP.md).

The phone talks to the module with Meshtastic data packets on **portnum 401** (Clairix bundles use
400), sent to the radio's own node number. Every message starts with `version = 1` and a type;
integers are little-endian.

| Direction | Type | Fields after version, type |
|---|---|---|
| phone -> radio | 1 START | `seconds` u16 (30..1800), `flags` u8 (bit 0: downlink channels too) |
| phone -> radio | 2 STOP | none |
| radio -> phone | 16 STATUS | `state` u8 (0 mesh, 1 sweeping, 2 refused), `reason` u8 (0 ok, 1 region not supported, 2 radio busy, 3 bad request, 4 finished, 5 stopped by phone), `region` u8 (Meshtastic region code), `seconds_left` u16, `plan_count` u8 |
| radio -> phone | 17 FRAME | `freq_hz` u32, `sf` u8, `bw_khz` u16, `rssi_dbm` i16, `snr_q4` i8 (SNR x 4), `crc_ok` u8, `len` u8 (<= 16), then the first `len` bytes of the LoRaWAN PHYPayload |

On START the module checks the region, waits up to 5 s for a mesh frame in flight to finish, stops
the mesh from transmitting (its packets stay in Meshtastic's transmit queue; past 16 queued packets
Meshtastic drops the lowest-priority ones, as it always does), and sets the radio to LoRaWAN's
public sync word (0x34), an 8-symbol preamble, explicit header, CRC, normal IQ. It then steps
through the plan's (frequency, spreading factor, bandwidth) slots, 2 s on each, reporting every
frame it hears as a FRAME. A slot whose frame is still arriving is held until the frame ends
(at most 3 s more). STATUS goes to the phone at the start, every 30 s and at the end.

It ends when the time is up (reason 4), on STOP (5), or when the phone disconnects (5, queued for
when it reconnects); the radio's Meshtastic settings are then re-applied through Meshtastic's own
`reconfigure()` and the queued mesh packets go out. Independently of the module, the radio layer
ends any sweep `seconds + 10 s` after it began, even if the module or the phone stops responding.

Only the phone connected to this radio can start a sweep: portnum 401 packets from the mesh are
dropped, so no other node can start one or feed the phone a fake FRAME.

### Channel plans

The radio's Meshtastic region picks the plan (`clairix/ClairixSweepPlan.cpp`):

| Meshtastic region | Plan | Uplink slots | With downlinks |
|---|---|---|---|
| US | US915 sub-band 2: 903.9-905.3 MHz (ch 8-15) at 125 kHz SF7-10, plus ch 65 904.6 MHz at 500 kHz SF8 | 33 | 66: 923.3-927.5 MHz at 500 kHz SF7-10, and RX2 923.3 MHz SF12 |
| EU_868 | EU868: 868.1/868.3/868.5/867.1/867.3/867.5/867.7/867.9 MHz at 125 kHz SF7-12 | 48 | 98: the same channels, and RX2 869.525 MHz SF9 and SF12 |
| ANZ | AU915 sub-band 2: 916.8-918.2 MHz at 125 kHz SF7-10, plus ch 65 917.5 MHz at 500 kHz SF8 | 33 | 66: as US |
| JP, TW, TH, SG_923, MY_919 | AS923-1: 923.2/923.4 MHz, plus 922.0-923.0 (The Things Network) and 923.6-924.6 (Helium), at 125 kHz SF7-10 | 56 | 112: the same channels |
| IN | IN865: 865.0625/865.4025/865.985 MHz at 125 kHz SF7-12 | 18 | 37: and RX2 866.55 MHz SF10 |
| KR | KR920: 922.1/922.3/922.5 MHz at 125 kHz SF7-12 | 18 | 37: and RX2 921.9 MHz SF12 |

Any other region is refused (reason 1). Downlink slots use inverted IQ, because LoRaWAN gateways
transmit with inverted IQ and nothing would be heard on them otherwise; uplink slots use normal IQ.
At 2 s a slot, one pass of the US plan takes 66 s and of the EU plan 96 s: a tracker that reports
every few minutes at one data rate is caught within a pass or two of being on air, not instantly.

## What it does not do

- **It never transmits during a sweep.** Not a LoRaWAN join, not an ACK, not a mesh packet. Mesh
  traffic waits until the sweep ends.
- **It never decrypts anything.** LoRaWAN payloads are encrypted with keys only the tracker and its
  network have. The radio reads at most the first 16 bytes of a frame from its own buffer (MHDR,
  DevAddr, FCtrl, FCnt, FOpts) and never reads the rest. Those headers are plaintext in every
  LoRaWAN frame.
- **No network calls.** The firmware sends nothing anywhere but to the phone it is paired with.
- It does not hear trackers that use other radios: Apple AirTag, Tile and Samsung tags are
  Bluetooth (the phone scans for those), and Sigfox, NB-IoT, LTE-M and GSM trackers use other bands
  and modulations a LoRa chip cannot receive.
- It listens on one (frequency, SF) at a time; a frame sent on another slot while the radio is
  elsewhere is missed.
- Meshtastic's mesh is down while it sweeps: messages to you queue on the senders' radios as usual
  and arrive after.

## Legal note

The sweep only receives, on frequencies where the radio already operates, and keeps nothing but
frame headers that every LoRaWAN frame sends in the clear; it decrypts nothing and transmits
nothing. Receiving licence-exempt ISM-band transmissions is lawful in most countries, but some
restrict intercepting or using other people's communications even when unencrypted. The purpose
here is to let a person find a tracker hidden on them or their belongings. Check your local law,
and do not use this to monitor anyone else.

## License

GPL-3.0, like Meshtastic and Clairix. The Meshtastic firmware is the work of its contributors; the
code in this directory is © the Clairix contributors.

## Checked only on a real radio

The host test covers the channel plans and the message encoding, and CI checks that the four
boards build. These need a radio, and most of them a LoRaWAN tracker, to check:

1. START and STOP from the Clairix app reach the module, and STATUS comes back with the right region
   and plan size.
2. A tracker on the region's plan (US915 sub-band 2 or EU868 first) shows up as FRAMEs: the
   DevAddr in bytes 1-4 (little-endian) is the tracker's, FCnt counts up, RSSI and SNR look sane.
3. The SX1262 boards hear LoRaWAN public frames with sync word 0x34 (RadioLib writes 0x3444), and
   no Meshtastic frames.
4. The older T-Beam's SX1276: the same, plus the partial (16-byte) read and the "frame still
   arriving" check that holds a slot.
5. Downlink slots (START flag 1) hear a gateway's downlinks with inverted IQ.
6. Nothing is transmitted while sweeping (a second radio or an SDR on the mesh frequency; the
   node's TX counters do not move).
7. After each way a sweep ends (time up, STOP, Bluetooth disconnect, and the radio's own deadline)
   the node is back on its mesh frequency and preset, with normal IQ, hears and is heard by another
   node, and sends what it queued.
8. A 30-minute sweep on a board with a TCXO and DIO2 RF switching (Heltec V3, RAK4631) keeps
   receiving without the periodic AGC reset.
9. A long SF12 frame (EU868) is not cut off by a slot change.
10. Battery draw while sweeping (the receiver is on continuously, not duty-cycled as Meshtastic
    does).
11. The Heltec V4 hears tracker frames through its front end's LNA (Meshtastic's `fem_lna_mode`
    left at its default) as well as a V3 next to it does.
