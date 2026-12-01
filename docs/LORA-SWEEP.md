# LoRa tracker sweep

Some trackers report over LoRaWAN, the long-range network that meters and sensors
use, instead of Bluetooth. A Bluetooth scan cannot hear them and a phone has no LoRa
radio. Clairix already talks to a paired Meshtastic radio over Bluetooth to carry the
offline mesh (android/app/src/main/java/app/clairix/comms/lora/); the tracker sweep
asks that radio, running the Clairix build of the firmware (firmware/README.md), to
stop carrying the mesh for a while, listen on the LoRaWAN uplink channels of its
region, and tell the phone the clear header of each packet it hears.

The first half of this page is the contract between the phone and the radio. It is
fixed: both sides implement it to the byte, and a change needs a new version number.
The second half is what the app does with it.

## Clairix LoRa tracker sweep: phone <-> radio contract (v1)

The radio runs Meshtastic firmware plus a Clairix module (ClairixSweepModule). The phone already
speaks the Meshtastic client API over BLE (android/app/src/main/java/app/clairix/comms/lora/
LoraLink.kt, MeshtasticProto.kt). Clairix bundles use portnum 400 (CLAIRIX_PORT). The sweep uses
**portnum 401 (CLAIRIX_SWEEP_PORT)**, inside the 256-511 private-app range.

All multi-byte integers are little-endian. Every message starts with `version = 1` (u8) and `type` (u8).

### Phone -> radio (ToRadio MeshPacket, decoded Data, portnum 401, to = the radio's own node number, want_ack false, channel 0)

type 1 START: version u8=1, type u8=1, seconds u16 (30..1800), flags u8 (bit0: include channels the
       region uses for downlink too; other bits 0).
type 2 STOP:  version u8=1, type u8=2.

### Radio -> phone (FromRadio packet, decoded Data, portnum 401, from = the radio's own node number)

type 16 STATUS: version, type=16, state u8 (0 idle/mesh, 1 sweeping, 2 refused), reason u8
        (0 ok, 1 region not supported, 2 radio busy, 3 bad request, 4 finished, 5 stopped by phone),
        region u8 (Meshtastic Config.LoRaConfig.RegionCode value), seconds_left u16, plan_count u8
        (how many (frequency, SF) slots the sweep cycles through).
type 17 FRAME: version, type=17, freq_hz u32, sf u8 (7..12), bw_khz u16 (125/250/500), rssi_dbm i16,
        snr_q4 i8 (SNR*4), crc_ok u8 (0/1), len u8 (bytes that follow, <= 16), header[len]:
        the first min(16, packet length) bytes of the received PHYPayload (MHDR, DevAddr,
        FCtrl, FCnt, FOpts...). Nothing past 16 bytes is ever sent: the FRMPayload is encrypted
        and is not needed.

### Radio behaviour

- On START: if the region has a LoRaWAN plan (US915 -> US915 sub-band 2 uplinks 903.9-905.3 MHz
  ch 8-15 @125 kHz SF7-10 plus ch 65 904.6 MHz @500 kHz SF8; EU868 -> 868.1/868.3/868.5/867.1/867.3/
  867.5/867.7/867.9 MHz @125 kHz SF7-12; AU915 -> sub-band 2 like US915 frequencies shifted to
  916.8-918.2; AS923, IN865, KR920 as LoRaWAN Regional Parameters define), stop Meshtastic radio
  traffic (queue mesh packets, do not transmit), reconfigure the SX126x/SX127x: sync word 0x34
  (LoRaWAN public), preamble 8, explicit header, CRC on, normal IQ (uplinks), and cycle through the
  (frequency, SF) slots with a fixed dwell (default 2 s per slot, or CAD per slot where supported).
  Report each received packet as FRAME. Send STATUS on start, every 30 s, and at the end.
- When the time runs out, STOP arrives, or the phone disconnects: restore the radio's Meshtastic
  configuration exactly and resume the mesh. Send STATUS(state 0, reason 4 or 5).
- Never transmits during a sweep. Never decrypts anything.

## What stock Meshtastic cannot do

Stock Meshtastic firmware listens only on its own mesh channel, with Meshtastic's
sync word, preamble and modem preset, and has no module on portnum 401. It never
hears LoRaWAN traffic (sync word 0x34, the LoRaWAN channel plan), and nothing on the
radio would report it to the phone if it did. Sent a START, it simply does not
answer; the app waits 15 seconds and then says the radio is most likely running
stock firmware.

## The app side

### Where it is

| Piece | File |
| --- | --- |
| Messages (START, STOP, STATUS, FRAME), strict | `comms/lora/LoraSweepProto.kt` |
| ToRadio packet to the radio's own node | `MeshtasticProto.toNode` |
| Routing FromRadio packets on 401 | `LoraLink.heard` |
| LoRaWAN header fields, NetID | `comms/lora/LoraWanHeader.kt` |
| The sweep's states and the device list | `comms/lora/LoraSweep.kt` |
| Whether a device travels with you | `analysis/LoraWanFollow.kt` |
| The card on the Offline mesh page | `LoraSweepTools.kt` |
| Tests | `test/.../comms/lora/LoraSweepTest.kt`, `test/.../analysis/LoraWanFollowTest.kt` |

### Sending and receiving

START and STOP go in a ToRadio MeshPacket whose `to` is the radio's own node number
(read from MyNodeInfo during the config download), on channel 0, with want_ack false
and no hop limit, so nothing of it is sent over the air. The app sends only once the
radio is connected and has said its node number.

A FromRadio packet on portnum 401 is taken only when its `from` is the radio's own
node number. Its payload is parsed strictly: a version other than 1, a type the radio
does not send (including the phone's own START and STOP echoed back), a STATUS that
is not exactly 8 bytes, a FRAME whose length disagrees with its `len` or carries more
than 16 header bytes, an SF outside 7-12, a bandwidth other than 125/250/500 kHz, a
`crc_ok` other than 0/1, a state above 2 or a reason above 5: each is dropped.

While a sweep is running the phone stops handing the radio mesh bundles (the radio
would only queue them). The sweep's state follows STATUS: sweeping, then finished
(reason 4), stopped (5) or refused (1-3). No STATUS within 15 seconds of START means
the radio lacks the sweep; no STATUS for 75 seconds mid-sweep (the radio sends one
every 30 s), or the Bluetooth link dropping, means the sweep was lost. Either way the
radio restores its mesh configuration itself, per the contract.

### What a header says

From the up to 16 bytes the radio reports, for LoRaWAN R1 (Major 0):

- **MHDR**: the message type. Join requests, unconfirmed and confirmed uplinks and
  rejoin requests are uplinks a device sends from where it is. Downlinks are sent by
  gateways and say nothing about where the device is; they are listed but never
  scored. A CRC failure or a Major other than 0 is counted and otherwise ignored.
- **DevAddr** (data frames): little-endian on air, shown big-endian as usual
  (`26011ABC`). Then FCtrl (ADR, ACK, FOptsLen) and the low 16 bits of FCnt.
- **Join request**: JoinEUI and DevEUI in the clear, which name a device better than a
  DevAddr does. A join request is 23 bytes and the radio sends 16, so the DevEUI's
  most significant byte (the last on air) is missing; the app shows it as `??`. A
  rejoin request of type 0 or 2 carries the DevEUI whole within 16 bytes.
- **NetID**: from the DevAddr prefix, per the LoRaWAN Backend Interfaces
  specification (1.0.1 onwards): type 0-7 is the number of leading one bits, followed
  by an NwkID of 6, 6, 9, 11, 12, 13, 15 or 17 bits. For types 0-2 that gives the
  whole NetID (`NetID 0x000013`); for types 3-7 only the NetID's low bits are in the
  DevAddr, so the app shows the type and NwkID (`NetID type 3, NwkID 0x02D`). The
  specification reserves NetIDs 0x000000 and 0x000001 for experimental and private
  networks, which anyone can set up, and the app says so. Which company holds which
  NetID is in the LoRa Alliance's allocation list, not the specification; the sources
  that could be checked while writing this disagreed with each other on the Helium
  and The Things Network prefixes, so the app names no operator.

### When a device counts as a possible tracker

`LoraWanFollow` follows the Bluetooth tracker's approach (`analysis/Persistence.kt`):
presence over time, places the phone itself travelled between
(`ObservationArea`, with the same fix-accuracy, fix-age and odometer checks), and
nothing on one sighting. LoRa changes the numbers:

- **Range.** Bluetooth is heard over tens of metres, LoRa over kilometres. Only a
  sighting at -90 dBm or stronger places a device, and places must be at least
  1 km apart (300 m for Bluetooth).
- **Rate.** A LoRaWAN device sends once in minutes, and the radio listens on one
  (frequency, SF) slot at a time, so most packets are missed. One strong sighting
  marks a place (Bluetooth needs two), but the device must be heard at least three
  times, in at least two separate sweeps, over at least the Bluetooth persistence
  time (10 minutes).
- **Identity.** A DevAddr is handed out at each join, is unique only within one
  network, and private networks share the experimental NetIDs. The frame counter
  must step forward between sightings, by no more than the elapsed seconds plus 10
  (the duty cycle keeps a device far below one uplink a second). A counter that goes
  back or leaps starts that DevAddr's evidence over, because it is a rejoin or
  another device. A repeat of the same counter within 5 minutes is the same frame
  heard again and counts once. A device that rejoins gets a new DevAddr which cannot
  be tied to its old one or to its join request (the join accept is encrypted), so a
  tracker can reappear under a new address.

Each device gets a verdict: heard once; watching; fixed nearby (heard over time but
only ever within 1 km of one spot: a meter, a sensor, a neighbour's device); or
possible tracker. A possible tracker is raised once, as a HIGH `FOLLOWING` alert,
the severity of an unidentified Bluetooth follower: it goes onto the timeline,
which the evidence report exports, and into the notification shade. The sweep's own
device list is kept in memory only and is cleared by "Clear all data".

Positions come from the scanner (the Trackers tab's service). Without it running
and a position fix, sweeps count sightings but cannot tell whether anything moved
with you, and the card says so.

### Tier

Tracker features are in the suite build only: the card is shown when
`BuildConfig.FULL_ACCESS` is set and a radio is paired. The comms build has
neither: it declares no Bluetooth permissions and has no offline mesh page, so
no LoRa mesh either.

### What only a real radio can show

The unit tests cover the bytes, the parsing and the scoring. What they cannot cover:
that the Clairix firmware answers as the contract says over a real BLE link; how
many frames a sweep actually catches given the slot dwell; real RSSI values of a
tracker in a bag or under a car against the -90 dBm threshold; and whether real
LoRaWAN trackers (which often send only when moving, at SF7-SF10) are heard often
enough across sweeps to reach a verdict.
