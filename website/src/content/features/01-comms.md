---
id: comms
order: 1
title: "Talk privately"
kicker: "Private comms"
icon: comms
variant: cipher
visualLabel: "Sealed envelope"
visualCaption: "The relay cannot open it"
---

<div class="f-does">

### What it does {#comms-does}

End-to-end encrypted messages, voice notes, photos, videos and voice calls between Clairix apps, addressed by a Clairix number instead of a phone number. Groups for a family, a team or a community. SOS alerts to everyone in your group. Relays anyone can run, a way to move to another one when yours is blocked, Tor built in, and an offline mesh that carries texts and SOS phone to phone over Bluetooth, or over LoRa through a paired Meshtastic radio, when there is no network. Blocking, message requests from people you do not know, and reports to your relay's operator.

A Clairix number, and with it messaging, calls, SOS and the duress phrase, comes from a relay that gives numbers without an invite, an invite from someone already on Clairix, or a relay of your own. The rest of the app works without one.

</div>

### How it works {#comms-how}

<div class="methods">

**Clairix numbers.** At registration the relay gives your phone a random nine-digit Clairix number. It is not a phone number: it cannot call or text a phone, and a phone cannot reach it. What it buys you is a handle you can give someone without giving them your real number or your identity. You can choose whether your number can be looked up. Unlisted numbers are reached only by scanning your QR code in person. Someone already on a relay can invite you: they tap Invite in Comms. A relay's operator can also open registration to anyone, for a set number of new people a day, and ours gives up to 50 a day that way; a number made that way cannot invite anyone, starts with no ClairixCoin and draws fewer delivery tokens until it is two weeks old. Without either, you can run a relay of your own.

**Pairing and invites.** Two people pair by scanning each other's QR code in person, or by entering a listed number and then comparing safety numbers. From then on each phone has the other's identity key pinned. Someone not yet on Clairix can be sent an invite: a link to clairix.app that Android opens in Clairix alone, because the site names the app and its signing key, so no other app can take it. Before you register from an invite, the app names the relay it would put you on and says whether that relay is on the signed relay list.

**Relays.** Anyone can run a Clairix relay, with one script on a server of their own, behind HTTPS and an onion address. Setup offers a signed list of relays and checks a listed relay still has the key the list gives it. A contact on another relay is added by scanning their QR code, which names their relay. Everything for them goes to your relay, which forwards it to theirs signed with its own key. Their relay sees your relay's address, never your phone's, and nothing in the request names you as the sender. Your relay sees which relay and which number you write to.

**Moving to another relay.** If your relay is blocked where you are, shut down, or no longer one you trust, Comms settings → Move to another relay takes you elsewhere. You keep your keys, contacts, conversations and verified contacts and get a new number there. Every contact is told over the encrypted session you already share, and their phones switch over by themselves. What they send to your old number before then is collected from the old relay whenever it can be reached, for 30 days.

**Recovery file.** There is no cloud backup. If this phone is lost, this number and these contacts are lost unless you save a recovery file. Comms settings → Save a recovery file shows a recovery code once, for you to write on paper, then writes an encrypted file wherever you choose: a USB stick, a computer, a cloud folder you trust. It holds your identity keys, your relay and number, your contacts with their keys and whether you verified them, the blocked list, and your groups with their members. It never holds your messages, and no conversation's encryption session. On a new phone, Restore from file at Comms setup brings it back: the same number while your relay still has your mailbox, or, if the mailbox is gone, the same keys registered again under a new number that your contacts' phones are told. Contacts see the same safety number and do not have to verify you again; every conversation starts a fresh session.

**Tor.** One switch sends everything Clairix says to relays through Tor, built into the app: no relay learns your network address, and your network does not learn which relay you use. A relay with an onion address is reached there, so the connection never leaves Tor. With the background connection off, Tor sleeps when nothing has needed it for five minutes and starts again with the next request, which then waits a few seconds; nothing goes out directly meanwhile.

**Encryption.** Every message is encrypted on your phone for one contact with the Olm double ratchet, using vodozemac, the audited Rust implementation used by Matrix. Each message uses a fresh key, so a key stolen later cannot decrypt earlier messages, and a session recovers on its own after a compromise. The encrypted message is then sealed in an anonymous envelope to the recipient's sealing key, so the relay cannot tell who sent it. [The security page has the details.](/security#encryption)

**Mixing.** The relay holds each message for a random few seconds, about four on average and never more than twenty, and releases everything that is due together in shuffled order. Someone watching traffic go into the relay and come out to phones cannot pair a message in with a delivery out by its timing alone. Calls being set up, SOS alerts and group membership changes are never held.

**Your mailbox.** Your phone gives each contact a pass inside your encrypted messages, and gives your relay the key it is checked with. Messages from people you have never written to share a small part of your mailbox, so a stranger with any number of accounts cannot fill it and have it refuse your contacts. Deleting a contact replaces the pass. The relay learns whether a message came from someone you wrote to, never who.

**Delivery.** A live connection delivers messages the moment the relay releases them while Clairix is open or kept online in the background. Kept online, the connection is quiet: the relay sends a small heartbeat every two to five minutes, every two while messages are moving, and your phone sends no keep-alive of its own unless one is overdue. If Android stops the connection and will not let Clairix start it again, Clairix posts one notification that opens the setting to let it run. Otherwise your phone can be woken through UnifiedPush, an open push standard served by a distributor you choose. The push carries only the word "wake"; the push server your distributor uses learns when a wake was sent, which is when something arrived for you, not what or from whom. There is no Google service in the path.

**Calls.** Voice calls use WebRTC between the two phones. The keys that protect the audio travel inside the encrypted envelopes, so neither the relay nor a TURN server can read or replace them. When your relay offers a TURN server, which forwards packets it cannot decrypt, calls go through it by default, so the other phone never learns your network address. Switch Relay-only calls off in Comms settings to let calls connect directly when both networks allow it. On a relay with no TURN server, until you choose, the app asks "Call directly?" before each call you place, because the other phone would learn your address, and a call you answer connects directly. A call is never moved to a direct path because a relay that offers TURN failed to hand it out, and while Tor is on calls go only through the TURN server, or are refused when there is none. While Clairix is connected, open or kept online in the background, an incoming call rings over the lock screen like a phone call once full-screen calls are allowed for Clairix; without that it shows as a notification. When Android has stopped Clairix in the background, a call may not ring until Clairix runs again (see the limits below).

**Blocking, requests and reports.** A first message from someone who is not in your contacts arrives as a request. You can read it, but they are not told you have, a call from them is noted as missed instead of ringing, and the notification names nobody until you accept: "Someone new wrote to you", or only "New message" while previews are hidden or Clairix is locked. Accepting tells them their messages arrived, not which ones you read. Declining blocks them. Two kinds of newcomer still arrive as contacts: someone who joined with an invite you made, and a member of one of your groups writing to the group, even after a first private message made them a request; a group member whose key the group's roster records also gets the group's messages and your SOS while still a request. Block, on a contact's page, stops everything they send from reaching your phone: messages, calls and group messages, and they are not told; while your phone is locked a "New Clairix message" notice can still appear (see the limits below). Keep the conversation as a record or delete it with them; unblock any time in Comms settings. Report tells your relay's operator the number, the reason and a fingerprint of the last envelope it sent you, never what it said and not who you are.

**Voice notes, photos and video.** Voice notes of up to thirty seconds are compressed to fit inside a single encrypted envelope and the recording is deleted from the phone as soon as it is sent. Photos and videos are split into encrypted chunks and reassembled on the recipient's phone.

**Groups.** A group is a list of members held on the phones, not on the relay. Messages fan out from your phone to each member, each one separately encrypted. The relay sees no group. A member the relay cannot take right away is tried again, a text for a week and an SOS for about thirty minutes, and your message says how many members it reached. Admins number every change to the member list and keep sending it, for up to thirty days, until each member has it. A phone that missed one finds out from the next group message, which carries the newer number, asks an admin for the current list and meanwhile holds back what it would send to anyone it cannot confirm, so someone removed stops receiving the group's messages. Members are recognised by their keys, not their numbers, so someone who takes the same number on another relay is not taken for a member.

**Offline mesh.** Off by default. With it on, texts, group texts and SOS that cannot reach the relay are sealed into the same envelopes the relay carries and passed phone to phone over Bluetooth, hop by hop, until one reaches the person they are for. Each is addressed by a tag that changes every day instead of a number, kept for at most two days and eight hops. Every phone on the way needs the mesh on too. It uses Bluetooth all day while it is on: with nothing to carry, no conversation open and no phone met in the last ten minutes it listens and advertises at low power, and otherwise at full pace; on a phone with Bluetooth's long-range mode, the long-range advertisement pauses while the phone is still. With **Low power** on (Settings > Battery), only something to carry brings the full pace. (Not in Clairix Comms.)

**LoRa radio.** On the Offline mesh page, pair a Meshtastic LoRa radio over Bluetooth and the mesh also carries texts, group texts and SOS over LoRa, kilometres instead of tens of metres, with the radio's stock firmware. The radio sends the sealed envelopes this phone carries on its primary channel, and passes on Clairix messages it hears. Airtime is shared, and limited by law in some places, so the phone sends at most ten packets every ten minutes and each message at most twice. Photos, voice notes and calls go only through the relay. (Not in Clairix Comms.)

**Cover traffic.** Off by default. With it on, your phone sends envelopes nobody reads to random contacts at random intervals, so your real messages are not the only traffic it sends. It pauses while **Low power** is on.

**Your keyboard.** Clairix asks the keyboard not to learn from anything typed in it, and Gboard and Samsung's keyboard honour that.

**Disappearing messages.** Set a timer on any conversation or group, from 5 minutes to 4 weeks. Each message is deleted from your phone that long after you read it, and your own messages that long after they are sent, photos and voice notes with them. The other side is told and their Clairix does the same, and every message carries the timer so a phone that missed the change still deletes it. Deleted messages are overwritten in the database, not just unlinked.

**On your phone.** Your identity keys are stored under a key held in Android's hardware keystore, and the message database is encrypted. What reads your conversations needs the phone unlocked: while it is locked, messages are collected but stay sealed until you unlock, a call rings as "Clairix call" naming no one, and notifications show no names or text. A copy of the app's files taken off the phone is unreadable.

</div>

<div class="limits cham">

### What it cannot do {#comms-limits}

- It cannot reach people who do not use Clairix. A Clairix number talks only to other Clairix numbers, on your relay or on another relay yours can reach.
- It cannot hide that you use Clairix from your network operator or Wi-Fi provider. They can see that your phone connects to the relay, not what it carries.
- The relay knows the recipient of each envelope, its size and the time, and whether it came from someone the recipient has written to. A send names no account: it spends a single-use blind token, so not even a relay operator who captured every request can tell which account a send came from. Without Tor, such an operator could still see the network address each request came from. The relay never sees content.
- Both relays involved in a move see the same keys registered on each, which ties your old number to your new one for whoever can read both.
- A stranger can still use up the share of your mailbox kept for people you have never written to, holding up first messages from other new contacts for up to an hour. Your contacts are not affected.
- Calls do not go through Tor.
- While your phone is locked nothing can be opened, so an envelope from a blocked number or a request still shows as "New Clairix message" until you unlock. Then it is dropped, or kept as a request. It cannot ring or sound an SOS: your relay passes those alerts on only with envelopes from your contacts. A contact's call can also arrive without its ring in the moments after you block or delete someone, while your contacts receive your new pass.
- Blocking works on this phone. Someone you block can still get a new number, and a report is your word to your relay's operator, who cannot see the messages it is about.
- Mixing is one relay holding messages for a few seconds, not a network of independent mixes. The relay's own operator still sees every envelope arrive and leave. On a quiet relay there is little to mix with, and someone watching both ends for weeks can still match people by how much they send.
- A contact on another relay needs a version of Clairix that knows about other relays. Two relays can give out the same number, and the app will not keep two contacts with one number.
- While the offline mesh is on, anyone scanning Bluetooth nearby can see that a Clairix phone is there, never whose. Only a bundle's sender and recipient can tell who it is for. Bundles between the same two people on one day carry the same tag. Photos, videos, voice notes and calls do not go over the mesh, and it can reach a contact only after one message between you has gone through a relay. Over LoRa, anyone on the radio's channel can see that packets go by and the radio's Meshtastic node number, never what is in them or whose they are, and the airtime limit means a busy phone may wait minutes to send. The LoRa link has not yet been tried on real radios.
- Calls need both phones online at the same time. If the other phone is asleep and Android has restricted Clairix in the background, the call may not ring. Clairix asks you to exempt it from battery optimisation for this reason, and tells you when Android has refused twice in a row to restart its connection; some phone makers add a battery manager of their own, and the Comms screen says where its switches are.
- Clairix does not back up messages anywhere. If you wipe or lose the phone, the history is gone. That is deliberate. A recovery file brings back your number, contacts and groups, never what was said.
- A recovery file is only as safe as where you keep it and its code. Anyone with both can take over your number. It is your own file, outside Clairix: Wipe Clairix and the duress code cannot reach it. If the old phone is in someone else's hands and they can unlock it, restoring does not take your keys back from it; register a new number instead and tell your contacts in person.
- A recovery file holds your contacts and groups as they were when you saved it. Save a new one when they change. If your relay is gone too, restoring needs another relay that will take you.
- Disappearing messages delete Clairix's copies. They cannot stop the other person taking a screenshot, photographing the screen or copying the text into another app.

</div>
