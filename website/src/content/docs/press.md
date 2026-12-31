## Boilerplate

### 50 words

Clairix is a personal security app for Android. It finds hidden cameras, Bluetooth trackers and spyware using the phone's own camera and radios, and offers end-to-end encrypted messaging and calls. Detection runs on the device, with no ads, analytics or tracking. Clairix is free.

### 100 words

Clairix is a personal security app for Android built for everyday situations: a rental that might have a camera, a bag that might have an AirTag in it, a phone that an ex might have put spyware on. It sweeps a room for lens reflections and infrared, confirms a tracker as following only when it has moved with you, scores apps for stalkerware behaviour, and watches Wi-Fi and cell towers for the signs of interception. End-to-end encrypted messages use the Olm double ratchet with sealed envelopes; calls are WebRTC with DTLS-SRTP. Detection data never leaves the phone. Every safety feature is free, and an optional Clairix Supporter tier covers what the relay costs to run.

### 250 words

Clairix is a personal security app for Android that puts counter-surveillance tools in the hands of people who have never needed them before: someone checking a holiday rental for a hidden camera, someone who suspects a tracker was slipped into their bag, someone whose former partner had access to their phone.

The hidden-camera sweep uses the phone's torch and camera to find the one thing a lens cannot hide, its reflection, and the front camera to spot the infrared lights night-vision cameras use. It then checks the venue's Wi-Fi for devices that stream video, listens for cameras still in setup mode, and offers a magnetic gauge for finding hidden mounts. A guided eleven-step checklist ties it together.

Tracker detection recognises AirTags, Tile, Samsung SmartTag, Chipolo and other Bluetooth trackers, follows them through their address rotations, and raises an alert only when the same device has been heard with the user across real distance over real time. A locator, a trip memory for cars and the DULT unwanted-tracking standard, which lets a tracker be identified and made to play a sound, help the user find and name the device.

The spyware check scores every installed app on the behaviours stalkerware depends on, audits trusted certificates, records unlock attempts, and warns when the screen is recorded or a microphone attaches itself. Wi-Fi and cell-tower monitoring look for the behaviour of interception equipment (a decoy network only an answer-everything box replies to, towers that break the learned baseline) as well as the default names of interception kit.

Encrypted messaging and calls use the Olm double ratchet (vodozemac) with sealed envelopes, so the relay sees neither content nor sender. There are no ads, no analytics and no trackers in the app, and detection data never leaves the phone.

Clairix is free to use and requires Android 12 or newer.

## Fact sheet

| | |
|---|---|
| **Name** | Clairix |
| **Website** | https://clairix.app |
| **Platform** | Android 12 and newer |
| **Distribution** | Direct APK from clairix.app and GitHub Releases (public beta), package `app.clairix`, including a build without Google Play services made for F-Droid (not listed there yet); a Google Play edition is in preparation |
| **Current version** | 3.0.0 Beta 10 |
| **Price** | Free. Every safety feature, always. Optional Clairix Supporter covers relay costs (larger photos and videos, more messages an hour). |
| **Developer** | Clairix, an independent project |
| **Category** | Tools / personal security |
| **Languages** | English |

### What it detects

- **Hidden cameras:** lens glint (torch and rear camera), infrared illuminators (front camera, dark room), cameras streaming on the local Wi-Fi (RTSP, ONVIF, mDNS), cameras in setup mode (Wi-Fi hotspots and Bluetooth beacons), magnetic mounts (magnetometer). Guided eleven-step room sweep.
- **Bluetooth trackers:** AirTag and Find My accessories, Tile, Samsung SmartTag (all generations), Chipolo, Pebblebee, Google Find Hub tags, any tracker announcing itself under the DULT unwanted-tracking standard, Orbit, Nut, Invoxia, Eddystone beacons, iBeacon-format tags, and generic Bluetooth modules used in hardwired GPS trackers. Following confirmed by displacement over time (default about 10 minutes and 300 metres). Address-rotation tracking by payload fingerprint and radio cadence. Compass locator with distance estimate. DULT identification and sound. Vehicle trip memory. Self-test. Pattern-of-life report.
- **Spyware and phone integrity:** score-based stalkerware scan (sideload, hidden icon, keyboard, accessibility, notification listener, VPN, device admin, hidden background service), run at boot, after updates, daily while in use or scanning, and after installs while the scanner runs; every app that is not part of the phone's own system matched against the Echap stalkerware indicators by package name and signing certificate; device-owner and profile-owner check; user-installed certificate audit; TLS interception canary; unlock ledger with "used while you slept"; biometric enrolment tripwire; screen-recording alert (Android 15+); microphone and camera use; wireless microphone attachment; root, bootloader, verified boot, SELinux, debugging and patch-age checks.

- **Attack tools and car sensors:** Flipper Zero over Bluetooth (also posing as a keyboard), floods of fake pairing pop-ups (Apple, Fast Pair, Swift Pair, Samsung), the default Wi-Fi of an O.MG cable; Bluetooth valve-cap tire sensors with ID, wheel, pressure and temperature, flagged when the same ID keeps turning up. Experimental LoRaWAN tracker sweep with the Clairix radio firmware (Heltec V3 and V4, RAK4631, T-Beam).
- **Networks and towers:** Karma-style rogue access point canary (a made-up network name, replaced every six hours and withdrawn when scanning stops, that only an answer-everything box responds to); evil-twin networks and the default names of Wi-Fi interception kit; open carrier hotspots noted as captive portals rather than flagged; cell-tower baseline with scored indicators (technology downgrade and rapid switching outside voice calls, wrong-area cell with carrier re-plans relearned, area change while stationary, signal outlier, unknown cell at a familiar place, ephemeral cell, no neighbours, zero timing advance with per-cell memory).

### Private communication

- Random nine-digit Clairix numbers, not phone numbers; listed or unlisted.
- Pairing by QR code in person or by number plus safety-number comparison.
- Olm double ratchet (vodozemac, version-2 sessions) with forward secrecy and post-compromise security.
- Sealed envelopes (X25519, HKDF-SHA256, ChaCha20-Poly1305): the relay cannot read content or see the sender.
- Ed25519 request signing; no passwords.
- WebRTC voice calls with DTLS-SRTP; STUN or TURN that cannot decrypt.
- Voice notes, photos, video, groups, SOS.
- UnifiedPush wake-ups; no Google push service in the path.
- Tor built in; blind single-use send tokens (RFC 9497); relays anyone can run, which reach each other, and a move to another relay that contacts follow.
- Offline mesh: sealed texts and SOS passed phone to phone over Bluetooth, or over LoRa through a paired Meshtastic radio on stock firmware, with airtime rationed (Full edition).

### Emergency tools

SOS to groups with end-to-end encrypted location; duress phrase; scheduled fake call; app lock with a passcode verifier keyed by the Android Keystore, an optional wipe after wrong codes and a duress passcode that wipes and leaves an empty decoy behind the lock screen; Wipe Clairix, in the Comms menu and in Settings. All of them in both Clairix Full and Clairix Comms.

### Privacy

- No ads, analytics SDK, advertising SDK or crash reporter.
- Scan results, timeline, location history, app list and unlock ledger stay on the device. Android backup disabled.
- Relay holds the Clairix number, public keys, queued envelopes (30 days), push endpoint, pass key, hashes of single-use tokens, invites (7 days), and reports against a number (90 days at most, never who reported). Full table at https://clairix.app/security#relay.
- Clairix Full, on a relay that offers ClairixCoin: the balance, and for each transfer made or received the amount and the hour, the 100 most recent and none older than 30 days, deleted with the account. Never who paid whom.
- Full list of network destinations published at https://clairix.app/security.

### Technology

Kotlin and Jetpack Compose. Encryption in Rust (vodozemac) exposed through UniFFI. Relay as a Cloudflare Worker with Durable Objects, or self-hosted. Tor built in (Arti). Maps drawn with MapLibre from OpenStreetMap data, with downloadable offline vector maps for every US state.

## Boundaries for coverage

We ask reporters to keep two things in mind:

- **Clairix does not claim to find everything.** Camera and tracker detection has not yet been measured against real cameras and real tags, so there is no success rate to quote. The app states its limits in each feature, and we would rather be quoted on the limits than on a promise we did not make. Analogue wireless cameras, memory-card-only cameras, trackers without Bluetooth and root-level spyware are examples of what it cannot detect.
- **Most of the code was written with AI.** One maintainer builds Clairix with Anthropic's Claude, and the public commit history names it on the commits it worked on. Clairix has had no independent audit.
- **We publish no user numbers, testimonials or awards** unless they are real and verifiable. We have no analytics in the app, so we do not know how many people use it, and we will say so if asked.

Clairix is published without a named spokesperson. Written answers to questions are available by email and may be attributed to "the Clairix team".
