This policy explains what information the Clairix app handles, where that information goes, and how long it is kept. It is issued by the operator of Clairix ("Clairix", "we", "us"). Clairix is built to keep your data on your device. Most of what the app does never leaves your phone.

Contact: support@clairix.app
Website: https://clairix.app

This policy covers the Clairix app as distributed from our website and GitHub (Clairix Full, its foss build without Google Play services, and Clairix Comms; the foss build is Clairix Full wherever this policy names Clairix Full). It will cover the Google Play edition when that is published. Where a section applies only to Clairix Full, it says so.

## 1. Information that stays on your device

The following is created and stored only on your phone. We never upload it and cannot access it:

- Bluetooth, Wi-Fi, NFC and cellular scan results, including nearby device identifiers and your cell-tower history.
- Tire-pressure sensor IDs and readings, devices heard in a LoRaWAN tracker sweep, attack tools heard nearby, and the LoRa radio you paired.
- The event timeline, the location history used for pattern-of-life and following detection, and vehicle trip records.
- The results of the spyware and phone-health checks, including the list of apps installed on your phone, the headsets you mark as yours, and when each paired Bluetooth accessory was first seen connected, kept while it stays paired.
- The unlock ledger, which records lock-screen unlock successes and failures.
- Your Comms encryption keys, contacts and message history, in a database that is encrypted as a whole.
- Who you have blocked, and the message requests waiting for you, in the same database (see section 2.9).
- Your duress phrase and app-lock settings.
- Hidden-camera sweep findings, checklist progress and any photo you keep. The camera feed is analysed live and is not saved unless you press Keep a photo on a finding: that one picture, with the time and your position written on it, is kept encrypted on your phone with the finding's timeline entry, until you clear all data or wipe Clairix.
- Radio scanner recordings, only if you turn "Record transmissions" on in Drive (it is off by default, and off again whenever drive mode ends). Each transmission is encrypted with a key held in your phone's secure hardware, stops after 10 minutes, and is deleted with your history (see below) or once all recordings pass 256 MB, oldest first. You can play and delete them on the Scanner card. Recordings made by earlier versions were not encrypted; the Scanner card offers to encrypt or delete any that are left, and does neither until you choose.
- What the Ultrasound tool hears. The microphone is used while the Ultrasound tool is open, when it listens for 17.5-21.5 kHz beacons. Only spectrum numbers are kept, and a timeline entry, with your position, when it hears a beacon; no audio is stored or sent.
- A record of the last crash, if Clairix has crashed: the error's stack trace (code locations, never the error text), the app version, the phone model and the Android version, encrypted with a key held in your phone's secure hardware. Settings → About shows it with Copy, Share and Delete. It is never sent by the app; it leaves your phone only if you share or send it yourself, and the next crash replaces it.
- **Clairix Full only:** cards you save in the Card Vault. These are encrypted with a key held in your phone's secure hardware.

You can delete all of this at any time with Wipe Clairix (Comms → menu → Wipe Clairix, or Settings → Wipe Clairix; type WIPE), or by uninstalling Clairix. History (the location log, the timeline, vehicle trip records, the unlock ledger, the hidden-camera sweep's findings, and the map's tile and traffic caches) older than the retention you choose is deleted on its own: 30 days by default, or 7, 90 or forever in Settings; evidence you saved about an app and photos you kept in the hidden-camera sweep stay until you clear all data or wipe Clairix. The cell-tower baseline keeps which towers and areas are usual where you go and the last day each was seen (the exact time for two days), and forgets one not seen for three times the retention (never, with forever). An evidence report you export, and any photo shared with it, is deleted from the phone a day later. Android backups are turned off for Clairix, so this data is not copied to cloud backups. If you save a recovery file (Comms settings → Save a recovery file), it holds your Comms identity keys, relay and number, contacts and groups, never your messages, encrypted under a recovery code only you have, and goes where you choose. We never receive it, and Wipe Clairix cannot delete it.

## 2. Information that leaves your device

### 2.1 Encrypted messages and calls (Comms)

If you choose to use Comms, your phone registers with the Clairix relay server. The relay stores:

- **Your Clairix number and public keys.** These let other people send you encrypted messages. The Clairix number is a random nine-digit identifier assigned by the relay. It is not your phone number and is not linked to your name, email or any other identity.
- **Encrypted message envelopes waiting to be delivered.** These are deleted when your phone collects them, or after 30 days if they are never collected.
- **Your push endpoint, if you set one up.** This is the UnifiedPush address your phone can be woken through. The push itself carries only the word "wake". The push service behind it, the one your distributor app uses, learns when each wake was sent, which is when something arrived for you, not what or from whom.
- **Invite codes you created**, used or not. Each is deleted 7 days after you made it; until then a used one is marked used and still names your number.
- **A note that someone took one of your one-time keys** to start a conversation with you, never who: the exact time for up to 15 minutes, until their message follows, or, if none does, the day, for 30 days.
- **Hashes of the single-use tokens your phone fetched ahead of time** to send messages and traffic reports with. They are kept until spent, or 14 days, and do not record which account they were issued to. From Beta 6 the tokens are blind: the relay keeps nothing when it issues them and, once one is spent, a hash of it until the key it was made with is retired (14 to 28 days), so it cannot be spent twice. Neither says which account it was issued to.
- **A note that your keys belong to your number**, so that nobody else can register them.
- **The key your contacts' passes are checked with.** Your phone gives your contacts passes inside your end-to-end encrypted messages; envelopes that arrive without one share a small part of your mailbox, so a stranger cannot fill it. The relay keeps the key until your phone replaces it (it does when you delete or block a contact) or you delete your account, and notes on each waiting envelope whether it came without a pass. It never learns who a pass belonged to.
- **Reports about your number**, if someone sends one: your number, the reason they chose, a fingerprint of an envelope you sent them (which you cannot tie to them) and the day, for at most 90 days (see section 2.9).
- **Whether your number is suspended**, if the relay's operator suspended it under the terms: that it is, and the day the suspension began, until it is lifted or the account is deleted (see section 2.9).

Messages, voice notes, photos, videos, emergency (SOS) alerts and calls are end-to-end encrypted. The relay cannot read their content and does not learn who sent a message. Call audio travels directly between the two phones, or through a relay server that cannot decrypt it.

Before delivery the relay holds each envelope a random few seconds and releases it together with others, so that timing does not pair a sender with a recipient. The relay can observe the recipient of each envelope, its size and the time it was queued. A send is not signed and names no account: it spends one of the single-use tokens above, and the token's hash does not say which account it was issued to. Like any server, the relay handles the network address a request comes from while answering it. We do not keep request logs, and the relay stores nothing that says when you were last online, beyond the hour of a ClairixCoin transfer you make (section 2.4) and the hour of a rate-limit allowance that has not yet refilled. It also keeps the day your number was made, whether it can be looked up, and, for a number made without an invite, the day it stops counting as new: until then it cannot make invites, starts with no ClairixCoin and gets fewer delivery tokens.

### 2.2 Contacts on other relays

Anyone can run a Clairix relay. If you add a contact who uses another one, our relay forwards your sealed envelopes and lookups for that contact to their relay, signed with our relay's own key. Their relay is run by someone else under their own terms. It receives the recipient's number and the sealed envelope; it sees our relay's address, never yours, and nothing in what it receives names you. Our relay keeps, for each other relay, its public key, short-lived limits on what it may send (one of them shared by every relay under the same registrable domain), and the last day a phone on our relay wrote to it, for 90 days, never which phone.

### 2.3 Offline mesh

If you turn on the offline mesh (off by default), texts, group texts and SOS alerts that cannot reach the relay are passed over Bluetooth to nearby phones running Clairix with the mesh on, which pass them on until they reach the person they are for. They are the same sealed envelopes the relay carries, addressed by a tag that changes every day rather than by a number. While the mesh is on, your phone tells nearby Bluetooth scanners that a Clairix phone is present, but not whose.

If you also pair a Meshtastic LoRa radio, the same sealed envelopes go out over LoRa on the radio's primary channel, and other radios pass them on up to three times: at most ten packets every ten minutes, each message at most twice. Anyone listening on that channel can see that packets went by and your radio's Meshtastic node number, never what is in them or whose they are. Photos and voice notes do not go over LoRa. The offline mesh and the LoRa link are in Clairix Full only.

### 2.4 ClairixCoin (Clairix Full only)

ClairixCoin is in Clairix Full, on any relay whose operator has not switched it off. If you use it, the relay keeps your balance and, for each transfer you make or receive, its id, the amount, the hour it was made and whether it came in or went out. It does not record who paid whom: your phone tells the person you pay inside an end-to-end encrypted notice, together with any note you add, and the relay sees who pays whom only while it moves the coins. Your record and theirs of the same transfer carry different ids, so they cannot be matched by id; the same amount in the same hour on two accounts can still hint at a pair. It keeps the 100 most recent transfers per account, none for longer than 30 days, and the balance until you delete your account. ClairixCoin is an in-app token with no monetary value.

### 2.5 Emergency alerts

When you send an SOS or type your duress phrase, Clairix takes your last known position, or reads a fresh one when the phone can get a fix within a few seconds, and sends it, end-to-end encrypted, to the contacts in your groups (over the offline mesh too, if it is on and the relay cannot be reached). Location is not read for this purpose at any other time. An SOS the relay cannot take right away waits on your phone, with that position, in Clairix's encrypted database and is tried again for about thirty minutes, then deleted; the duress phrase's SOS waits in memory only. Members of your groups you have blocked are sent nothing. Where that position comes from is in section 2.11.

If you turn on "Also text this number" (Settings, SOS; off by default), sending an SOS also texts the one phone number you entered there: a short message asking for help with your position as an OpenStreetMap link (a web address containing your latitude and longitude), or a line saying no position was found. This text is an ordinary SMS and is not end-to-end encrypted. It goes through your mobile carrier and the recipient's, who can read it and keep records of it under their own policies, and a copy stays in your messaging app's sent texts until you delete it there. If the recipient opens the link, their browser fetches the map from OpenStreetMap, which then sees their IP address and the position. In Clairix Full and Clairix Comms, Clairix sends the text itself; in the Google Play edition it opens your messaging app with the text written, and nothing is sent unless you press send. The number you enter is stored on your phone only, with Clairix's other settings, and is deleted by Wipe Clairix. The duress phrase never sends a text. The "Emergency call button" (Settings, SOS; off by default) opens your phone app with the local emergency number entered; Clairix places no call and sends nothing, and the call is made by your phone app only if you press call. To pick the number, Clairix reads the country code of the mobile network and of the SIM card, which stays on your phone.

### 2.6 Traffic and navigation

Traffic needs Comms: with no Comms registration, Drive sends nothing for traffic. With it, this is what goes to the relay, each request spending a single-use token and carrying no Clairix number:

- **Speed samples, while you navigate**, with "Share traffic data" on in Drive's route options (on by default). Each sample contains a road segment, the segment's map position, a speed and a time. Your GPS track is never sent. Nothing is sent for roughly the first kilometre of a trip or roughly the last kilometre before your destination; each stretch is between 500 metres and 1.5 kilometres long and is drawn at random for every trip, so the samples do not start at your door or end at your destination, and the first and last samples of a repeated trip are not a fixed distance from either. Samples from one drive share a temporary pseudonym your phone creates and replaces every ten minutes. The relay reads the samples: it learns which roads were driven and when, and on an empty road it could join one pseudonym to the next by where and when they meet. What it never receives is an account, your number or your GPS track, and samples are deleted after two hours. Learned road-segment positions, and the 0.1-degree areas where Clairix was used, are kept for 30 days after they were last seen.
- **The box around a route, for incidents from HERE and TomTom**, with "Share traffic data" on: about every two minutes while you navigate, and every five while you look at routes with Drive in front of you. The box covers the route ahead or the route you are looking at, at most half a degree (about 55 km) on a side. The relay asks HERE Technologies and TomTom, with the relay's own keys, for the incidents in the map tiles that cover it; they see the relay's address and those tiles, never your phone or anything about you.
- **Requests for live and typical speeds.** While Drive is open in front of you, and while you navigate, the app asks for the live speeds of the map region every minute, which names only the region. When you look at routes or drive one, it asks for the usual speeds of their roads, at most once a week for each road: the road segments go in the body of the request, never in a web address that a log could keep, but the relay sees which roads they are, and so roughly where the routes go.
- **Traffic incidents you choose to report**, with their position and the drive's pseudonym. They are shared with other users until they expire.

With "Share traffic data" off, no speed samples and no route box are sent; live and typical speeds and your own reports still are.

Spoken directions are made by your phone's text-to-speech engine, not by us. Clairix picks a voice that works without a connection when one is installed for your phone's language, and asks the engine not to use the network. If there is no such voice, the route options say so: the engine you chose in Android's settings may then send what it reads out, street names and "plate reader ahead" included, to its maker under that maker's own policy. Muting directions sends nothing to it.

### 2.7 Maps and search

- **Map tiles.** When you view the map and no offline map is installed, tiles are downloaded from OpenStreetMap's tile server. That server sees your IP address and the area being viewed. Once you install a state's offline map (an optional download from GitHub, beside the state's road map), every map in the app is drawn from your phone and no tile server is asked for anything. The project can move the map to another tile server without an app update, through a setting it publishes signed on GitHub; the app checks for it about once a day while a map is open, uses it only if the signature verifies, and names the server it uses in Settings, About.
- **Address search.** A search runs on your phone over the road names of the offline map you downloaded, and a dropped pin is named after the nearest road on that map; nothing is sent. Only when you choose "Search online instead" is the search text sent to OpenStreetMap's Nominatim service.
- **OpenStreetMap's terms.** These services are run by the OpenStreetMap Foundation under its own privacy policy: https://osmfoundation.org/wiki/Privacy_Policy
- **Offline maps, offline road maps, work-zone lists and plate-reader lists.** Maps cover the United States only for now (the 50 states, DC and Puerto Rico). These are downloaded from GitHub, which sees your IP address and the region you downloaded. Before a map downloads, the app reads its first few kilobytes and last four bytes from GitHub to show its size and build date; once a week at most, when you open Drive on Wi-Fi or another unmetered connection, it reads the signed checksum of each map on your phone to see whether a newer one was published, and only when it differs reads those few bytes too, to show the newer map's build date and size. GitHub sees your IP address and those regions. The files are signed, and the app refuses one it cannot verify. The plate-reader list is the licence-plate cameras mapped in OpenStreetMap for that region; the app shows them, warns you before one and routes around them, all on the phone.

### 2.8 Things you choose to share

When you export a report, share an invite link or share the record of the last crash, Clairix hands it to the app you pick through Android's share menu. Report a problem (Settings → About) opens your own mail app on a message to support@clairix.app with the app version, phone model and Android version filled in; it is sent only if you send it. What happens next is up to that app. An evidence report holds what Clairix has kept for the period you pick: your own location history, the identifiers of devices it heard, the apps it flagged on your phone and the phone's model and Android version, with any photo you kept in the hidden-camera sweep in that period as a separate picture. Clairix says so before it shares. To share them, the report is written and the photos are decrypted into a folder that only Clairix and the app you pick can read, and both are deleted from the phone a day later. The report is signed with a key Clairix makes in your phone's Android Keystore; its public key is printed in the report so the recipient can check it, and the key is deleted when you wipe Clairix.

### 2.9 Blocking, message requests and reports

Blocking and message requests happen on your phone. When you block someone, Clairix keeps their public keys, their Clairix number, the relay they are on and the name you had for them, so that whatever they send is dropped unread: no message, call or group message from them is kept or shown. Nothing about the block is sent to anyone, and they are not told. A first message from someone who is not in your contacts waits on your phone as a request, and no delivery or read receipt goes back to them unless you accept it; someone who joined with your invite, or a member of one of your groups writing to the group, comes in as a contact instead. If you decline, the request is deleted and the number is blocked.

When you report someone, Clairix sends the relay you are registered with their Clairix number, the relay they are on when it is another one, the reason you chose, and a fingerprint of the last encrypted envelope they sent you, when one has arrived since this version. The fingerprint is an HMAC of the envelope's SHA-256 under a key made on your phone, never the hash itself: the person you report knows every envelope they sent, and from the plain hash they could tell who reported them. Nothing you or they wrote is sent. The report spends one of the single-use tokens described in section 2.1, so it does not say who sent it. The relay keeps reports, dated to the day, for at most 90 days, or until its operator closes them, even if the reported account is deleted sooner. The relay's operator reads them; what they do about an account is up to them and their terms. On our relay we may suspend a reported number, as our [abuse policy](https://github.com/jakes1345/Clairix/blob/main/docs/ABUSE.md) describes: the relay then keeps that the number is suspended and the day it began, nothing about why; the number cannot sign in, and to everyone else the relay answers as if it did not exist. Notes on a report sent to us by email, and on the decision, stay in our support mailbox.

### 2.10 Checking for a newer version

About once a day while you use Clairix, the app asks GitHub for three small signed files published with our relay list: the relays offered in Comms setup, the keys our published files are signed with, and a note of the newest Clairix version and the oldest one still safe to use. The request is the same for everyone and carries nothing about you or your phone; GitHub sees your IP address and that the files were asked for. With Tor on in Clairix, it goes through Tor. The comparison with the version on your phone happens on the phone.

### 2.11 Your position, and Google Play services

Clairix asks your phone for its position for the tracker scanner, navigation, an SOS and the duress phrase. On a phone with Google Play services installed, that request goes to Google's fused location provider, which works the position out from the satellites and from the Wi-Fi networks and cell towers around you. To use Wi-Fi and cell towers it sends Google their identifiers, under Google's privacy policy (https://policies.google.com/privacy), unless Google Location Accuracy is off in Android's location settings. Clairix itself sends Google nothing. On a phone without Google Play services, Clairix asks Android's own location service instead, and a position from Wi-Fi and cell towers goes to whatever location provider that phone has, if any. The foss build always works this way and never asks Google Play services, even where it is installed.

The GPS check also asks Android for a position from Wi-Fi and cell towers, to compare with the satellites; turn "Cross-check GPS against Wi-Fi/cell position" off in Settings and it is not asked for. With "Satellite-only positioning" on in Settings, Clairix asks only the satellite receiver, asks for no Wi-Fi or cell position at all, and the cross-check is off with it.

### 2.12 Clairix Supporter

Clairix Supporter is optional (terms, section 4). When you redeem a code, your phone sends the relay the code and a batch of blinded values, on a request that carries no account and no number. The relay keeps a hash (SHA-256) of each code it made and whether it has been used, and nothing else about it: not who it was made for, not when it was used, not by whom. It answers with credentials it signs without seeing them, so when your phone later spends one, the relay cannot tell which code, purchase or phone it came from. The relay still sees the internet address each request comes from (with Tor on in Clairix, Tor's), and does not keep it.

In the Google Play edition you can buy Supporter through Google Play. Google handles the payment under its own privacy policy and knows which Google account bought it; the Google Play Billing library in that edition also sends Google its own diagnostics. Your phone then sends the relay the purchase token Google Play gave it, again on a request that names no account; the relay asks Google whether the purchase is real, keeps a hash of the token so that it is used only once, and does not keep what Google answers. The other editions contain no billing code.

## 3. What we do not do

- We do not sell your data.
- We do not use advertising or analytics services. There is no analytics SDK, advertising SDK or crash reporter in the app. The record of the last crash stays on your phone (section 1).
- We do not track you across apps or websites.
- We do not use your data to build advertising profiles.
- We do not collect your name, email address, phone number or contact list.

## 4. Service providers

The Clairix relay and call-relay servers run on Cloudflare, which processes this data on our behalf. Like any web host, Cloudflare's network handles your IP address when your phone connects. We use connection addresses only to limit abuse of account registration, Supporter code redemption and operator requests, and we do not keep them in our records. So that one person cannot take all the numbers given without an invite in a day, the relay keeps a short code made from the address of each connection that got one. About one address in 4,096 shares each code, so it does not say whose it was, and it is deleted when the UTC day ends.

HERE Technologies and TomTom supply the traffic incidents described in section 2.6. The relay asks them, with its own keys, for the incidents in the map tiles around a route; they receive those tiles and the relay's address, never your address, your number or anything else about you.

If you set up push wake-ups, the push server your UnifiedPush distributor uses (ntfy.sh, up.conversations.im, or one you or your distributor chose) is run by whoever runs it, under their own terms. The relay sends it a message saying only "wake" when something arrives for you while your phone is not connected to the relay, or has not confirmed a delivery within a few seconds, one wake covering what arrives until your phone next fetches or for 30 seconds, so it learns when, not what or from whom. When you set up a push server other than ntfy.sh or up.conversations.im, the relay first sends it a one-time code, which your phone sends back to prove the address is yours.

GitHub hosts the signed files the app downloads (sections 2.7 and 2.10) under GitHub's own privacy policy. With "Connect through Tor" on in Comms, what Clairix says to relays, and the daily signed files, go through the Tor network, run by volunteers; its entry relay sees your IP address and that you use Tor, not where the traffic goes.

Google Play services, where it is installed on your phone, is not a provider of ours: it is Google's own service, run under Google's privacy policy (https://policies.google.com/privacy). It handles the Wi-Fi and cell identifiers described in section 2.11 when it works out your position, and we receive nothing from it. Satellite-only positioning keeps Clairix's requests away from it.

## 5. Permissions

Clairix asks for each permission when you use the feature that needs it. Location, Bluetooth, camera, microphone, NFC, Wi-Fi state, phone state, notifications, the installed-app list, usage access and device-admin access are used only for the features described inside the app, and the results stay on your device except as described in section 2. The full list, with what each one is for, is at https://clairix.app/security#permissions.

In particular:

- **Background location** is asked for only when you turn on Resume after reboot, so the tracker scanner can start again after the phone restarts, and is used only by that scanner, to tell whether a device is moving with you. Location history stays on the device.
- **Camera** is used for the hidden-camera sweep and to scan a contact's pairing code. The sweep records nothing unless you press Keep a photo on a finding (see section 1).
- **Microphone** is used during a call you place or answer, while you hold the record button for a voice note, and while the Ultrasound tool is open, when it listens for 17.5-21.5 kHz beacons. Only spectrum numbers are kept; no audio is stored or sent.
- **Send SMS** (Clairix Full, its foss build and Clairix Comms only; the Google Play edition does not ask for it) is asked for when you turn on "Also text this number", and used only to send the SOS text described in section 2.5, to the number you entered. Clairix cannot read or receive your texts.
- **Access to the installed-app list** is used only by the spyware check, on the device. Nothing about your apps leaves the phone: the check matches them against a stalkerware list built into the app, and about once a day while you use Clairix it asks GitHub for a newer, signed copy of that list, which tells GitHub your IP address and that the list was asked for.

## 6. Deleting your data

- **On your device.** Use Wipe Clairix (Comms → menu → Wipe Clairix, or Settings → Wipe Clairix; type WIPE), or uninstall the app.
- **On the relay.** Wipe Clairix and Delete identity and number (Settings → Wipe and delete, or Comms → Settings) both ask the relay to delete your account: your keys, queued envelopes, push endpoint and, in Clairix Full, your coin balance and transfer history. If the relay cannot be reached, the request waits on your phone and is tried again for up to a day. A few things are not removed straight away:
  - Anonymous traffic samples expire within two hours.
  - People you have messaged keep their own copies of your messages, and in Clairix Full, people you sent coins to keep their own record of the transfer.
- **By email.** You can also write to support@clairix.app and ask us to delete your relay account. Tell us your Clairix number. We have no other way to identify your account. Requests are handled within 30 days.
- **Automatic expiry.** Relay data expires on its own as described above.

Full instructions: https://clairix.app/delete-account

## 7. Children

Clairix is for adults; you must be 18 or older (Terms, section 2). It is not directed to children, and we do not knowingly collect information from anyone under 18.

## 8. Security

Data in transit is protected with TLS, using only the certificate authorities built into Android, and Comms content is also end-to-end encrypted with the Olm double ratchet and sealed envelopes. Your keys, contacts, messages, groups, Comms settings, saved cards, location history, timeline, cell-tower baseline, trip records, unlock ledger and radio scanner recordings on your device are encrypted with keys held in the Android Keystore, in the phone's secure hardware where it has it, (except recordings left by earlier versions, until you encrypt or delete them; see section 1). No system is perfectly secure, and you are responsible for keeping your device and passcode safe. Details are at https://clairix.app/security.

## 9. Legal basis and your rights

Where data protection law applies to you, our basis for handling the data in section 2 is the performance of the service you asked for: delivering your encrypted messages, your emergency alerts and your navigation. You have the right to access, correct and delete your data, and to object to its processing. Because the relay holds only pseudonymous keys and sealed envelopes, the practical way to exercise these rights is to delete your account as described in section 6. For anything else, write to support@clairix.app. We answer within 30 days. If you live somewhere with a data protection authority, you also have the right to complain to it.

## 10. Changes

If we change this policy, we will update the effective date above and post the new version at https://clairix.app/privacy. For significant changes we will also give notice in the app.

## 11. Contact

Questions or requests: support@clairix.app
Security reports: security@clairix.app
