# 0100. End-to-end encrypted chat

**Status:** Proposed, after launch · **Date:** 2026-12-30 · **Builds on:** [0025](0025-encrypted-columns-and-masked-values.md), [0033](0033-typescript-client.md), [0063](0063-firebase.md), [0099](0099-chat-battery.md)

## Context
The chat battery (ADR 0099) stores messages on the server. They can be encrypted at rest
(ADR 0025), but the server holds the key, so the app's operators, a leaked database dump with
the key, or a court order can read them. End-to-end encryption (E2E) keeps the keys on the
members' devices: the server stores and forwards ciphertext it can't read.

Apps in health, legal, finance and messaging get asked for it. It's also easy to do badly:
home-made schemes, keys the server can swap, and "encrypted" claims that don't hold. ADR 0099
left it out because it changes what the server can do: search, filters and moderation all need
the text.

Two protocols are serious choices:
- **Signal's** (X3DH, now PQXDH, and the double ratchet), proven in Signal and WhatsApp. Its
  library, libsignal, is AGPL-3.0. Marlin is Apache 2.0, and an AGPL dependency in the chat
  battery would put its terms on every app that uses it.
- **MLS** (Messaging Layer Security, RFC 9420), the IETF standard. Its group operations cost
  grows with the logarithm of the group's size, not with the size, and it expects a server that
  orders messages, which the chat battery's `seq` already does. OpenMLS is a Rust implementation
  under MIT, which builds to WebAssembly for browsers.

## Decision

### E2E1. MLS, through OpenMLS
- Conversations created with `encrypted: true` use MLS, for direct and group chats alike. A
  conversation can't change between the two modes, so nobody wonders which messages were
  readable.
- `marlin.chat.encryption: optional | required | off` sets whether apps may create encrypted
  conversations, or must.
- The cryptography runs only on clients: the TypeScript client (ADR 0033) through OpenMLS built
  to WebAssembly. Marlin writes none of its own cryptography.

### E2E2. The server's part
In MLS terms, the chat battery is the delivery service. It:
- stores each device's key packages (published ahead of time, so a member can be added while
  offline) and hands out each one once;
- orders handshake messages (adds, removes, key updates) and application messages by the
  conversation's `seq`, and rejects a commit based on an old epoch, so members agree on the
  group's state;
- stores and forwards ciphertext, with the sender, `seq`, size and time it needs for sync,
  receipts and unread counts (ADR 0099 CH4 and CH5), which keep working.

It never has a key that decrypts a message.

### E2E3. Devices and identity
- Each device has its own identity key, made on the device. An account lists its devices, and
  adding one needs a signed-in session and a second factor, so a stolen password alone can't
  add a listening device.
- Members see when someone's devices change ("Ada added a device"), as Signal shows a changed
  safety number.
- Members can verify each other with a safety number or QR code, so a server that slipped in a
  device of its own would be caught. Unverified is allowed, and shown.

### E2E4. History and backups
- A new device sees messages from when it joined, not before. That's the protocol's promise
  (forward secrecy), not a gap.
- An optional backup keeps a device's keys encrypted with a recovery phrase only the user
  knows. Losing the phrase loses the history; the docs say this plainly.

### E2E5. What the server gives up, and what replaces it
| Feature (ADR 0099) | In an encrypted conversation |
| --- | --- |
| Search | On the device, over what it has |
| `MessageFilter` | On the device, or not at all |
| Reports | The reporter's client sends the reported messages. A cryptographic commitment (message franking) proves they're what was sent, so a report can't be invented |
| Push notifications | Say "New message" without the text, or the app's own client decrypts them on the phone |
| Attachments | Encrypted on the device with a key per file, which travels inside the message |
| Link previews | Made on the sender's device |
| Edits, deletes, reactions | Encrypted messages like any other |

### E2E6. What's still visible, and the web
- **Metadata isn't hidden**: who talks to whom, when, how often and how much. The docs say so.
- **Web clients are weaker than apps.** The server sends the JavaScript, so a compromised server
  could send code that leaks keys. Browser keys are kept non-extractable in WebCrypto where
  possible, and the docs state the limit. Native and desktop apps don't have it.

### E2E7. Testing
- The server's side is tested with ciphertext it treats as opaque: ordering, epochs, key
  packages handed out once, devices and receipts.
- A test asserts that no plaintext reaches storage or logs.
- The TypeScript client tests the cryptography end to end against a running app.

## Alternatives considered
- **The Signal protocol through libsignal:** the strongest track record, ruled out by AGPL.
- **Our own scheme over WebCrypto:** a small amount of code that would be very hard to get
  right, and impossible to trust without audits.
- **Encryption at rest only** (ADR 0025): already possible, but it isn't E2E, and it isn't
  sold as E2E.

## Not doing
- Hiding metadata, as sealed sender or mixnets do.
- Encrypted voice and video calls (a WebRTC ADR would add them).
- Cryptography in Java on the server. Java clients, such as bots, can join later through
  OpenMLS's bindings.

## Phases
1. E2E1 to E2E3 for direct conversations in the TypeScript client: key packages, MLS groups of
   two, devices and device changes, with receipts and sync working.
2. Groups, with adds, removes and key updates ordered by the server, safety numbers and
   verification.
3. E2E4 backups, E2E5's encrypted attachments and reports with franking, and an outside
   security audit before the docs call it ready.

## Consequences
- Apps that need it get E2E from a standard protocol, without writing cryptography.
- Encrypted conversations lose server-side search, filtering and moderation, and the
  documentation says so where those features are described.
- Marlin takes on keeping OpenMLS and its WebAssembly build current, and a security audit.
- Support gets harder: a user who loses every device and has no backup loses their history,
  and nobody can recover it.
