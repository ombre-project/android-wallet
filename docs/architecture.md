# Architecture of Ombre Android Wallet

This document says how the wallet is built and why, what it protects against, and what comes when. The core in `core/`
exists. Everything marked *(planned)* does not exist yet: it is what the next commits have to do.

1. [Parts](#1-parts)
2. [Networks, and the wait for mainnet](#2-networks-and-the-wait-for-mainnet)
3. [What the core decides](#3-what-the-core-decides)
4. [What the wallet protects against](#4-what-the-wallet-protects-against)
5. [The life of a key](#5-the-life-of-a-key-planned)
6. [The bridge to the wallet library](#6-the-bridge-to-the-wallet-library-planned)
7. [Nodes](#7-nodes)
8. [Backups](#8-backups-planned)
9. [Building](#9-building)
10. [Tests](#10-tests)
11. [What comes when](#11-what-comes-when)

## 1. Parts

```
  app        Kotlin, Jetpack Compose: screens, Keystore, network                (planned)
   |  \
   |   bridge    C++ and JNI: hands calls on, decides nothing                   (planned)
   |    |
   |   wallet library    Ombre's wallet2_api in C++: scans, signs, sends        (planned)
   |    |
   |   an Ombre node, through the network
   |
  core       Kotlin, without Android: addresses, keys, seeds, amounts, links, node check
```

The wallet library of Ombre does the work of a wallet: it finds the coins and makes the transactions. The app does not
have a second version of that.

The core checks what can be checked without it. It calculates the address of a seed itself, for example, and the app
compares it with the address that the library gives. For a mistake to reach the user, both would have to make it. The
core uses nothing but Kotlin's standard library and the Java class library of Android 9. It has no network, no files
and no logs, so it can be tested on any computer.

The app's name for Android, its application ID, is `cash.ombre.wallet`. It can never change after the first release:
Android would treat the app as another one. The core's package is `cash.ombre.wallet.core`.

## 2. Networks, and the wait for mainnet

| Network | `nettype` | First byte: standard, integrated, subaddress | P2P, RPC port | Block 0 |
| :--- | :--- | :--- | :--- | :--- |
| mainnet | `mainnet` | 7, 8, 13 | 19743, 19744 | `2332d5cb...8832a26` |
| testnet | `testnet` | 85, 86, 91 | 29743, 29744 | `d482cf7f...87f0a1b` |
| stagenet | `stagenet` | 109, 110, 115 | 39743, 39744 | `2c6413ed...1973044` |
| regtest | `fakechain` | 7, 8, 13 | 19743, 19744 | `2332d5cb...8832a26` |

Ombre's mainnet has not launched. Until it has, no build of the app opens it. That is a constant in `Network.kt`, not
a setting.

Regtest is a private chain for developers. Its addresses and its block 0 are those of mainnet. Only the word
`fakechain` tells the two apart, and that is nothing but what a node says. So regtest is for debug builds only: a
release build refuses that block 0 altogether until mainnet has launched, whatever name comes with it.

## 3. What the core decides

Ombre's source is the authority for these rules. `tests/wallet_check.py` compares them with it.

**Keys.** A private key is a number from 1 to L - 1, written as 32 little-endian bytes; L is the order of the main
group of the curve Ed25519. In a wallet with a seed, the view key is the Keccak-256 hash of the spend key, modulo L.
The calculations with private keys take the same steps for every key.

**Addresses.** An address is one byte for the network and the kind, the public spend key, the public view key, for an
integrated address 8 bytes of payment ID, and the first 4 bytes of the Keccak-256 hash of all that. Each 8 bytes
become 11 characters of Base58. Both keys have to be points of the main group and not its neutral point.

**Subaddresses.** Address `i` of account `a` has the spend key D = B + m G and the view key v D. B is the public spend
key, v the private view key, and m the hash of `SubAddr`, a zero byte, v, `a` and `i`, modulo L.

**Seeds.** 24 English words hold the spend key, 3 words for every 4 bytes. The 25th repeats one of them; the CRC-32 of
the first 3 letters of all 24 picks which. About one mistake in 24 passes this check, so the app has to show the
address before it restores a wallet from a seed.

**Amounts.** 1 OMB has 9 decimals. Amounts are whole numbers of the smallest unit everywhere, never floating-point
numbers. The decimal sign is a point. A comma is an error, not a guess.

**Payment links.** `ombre:<address>?tx_amount=<OMB>&recipient_name=<text>&tx_description=<text>`. Every part after the
address can be left out.

### Where it is stricter than Ombre's wallet

`tests/vectors.txt` has an example of each, and `tests/wallet_check.py` checks that the wallet still accepts it.

| Input | Ombre's wallet | The core |
| :--- | :--- | :--- |
| A seed of 24 words, without the check word | accepts | refuses: a typing mistake would go unnoticed |
| A word with the right first 3 letters and a mistake after them | accepts | refuses, and says which word |
| A seed that stands for the key 0 | accepts | refuses: its address cannot receive |
| The address form from before Base58, 132 hex digits | accepts | refuses: no wallet shows it any more |
| An amount above all coins that will ever exist | accepts up to 2^64 - 1 units | refuses |
| A link with a payment ID of 64 digits next to the address | accepts | refuses: the wallets no longer send such payments |

In one case the core writes something else. Ombre's wallet does not escape `=` in the name and the description of a
link, and then cannot read its own link. The core writes `%3D`, which every wallet reads.

Seeds of the old Ombre chain have other words and other rules. `utils/ombre/legacy.py` in Ombre's source makes keys of
them, and a wallet can be restored from those.

## 4. What the wallet protects against

What is worth protecting: the seed and the spend key, because they are the coins; the view key and the history,
because they tell who has what; and every payment, because it cannot be undone.

| Threat | Answer |
| :--- | :--- |
| A node that lies or spies | It never gets a key. The library checks what it sends. It can still hold back blocks, and see the internet address and the payments that are sent: section 7 |
| Somebody on the network between phone and node | HTTPS, or Tor *(planned)* |
| Another app on the phone | Android keeps the app's files apart. Screens with secrets cannot be recorded, seeds cannot be copied to the clipboard, and nothing goes into Android's own backups *(planned)* |
| A thief with the locked phone | The wallet's files are encrypted, and Android lets the app decrypt them only while the phone is unlocked: section 5 *(planned)* |
| A thief with the unlocked phone | The app asks for a fingerprint, face or PIN before it shows a secret or sends a payment *(planned)* |
| A manipulated link or QR code | Strict rules (section 3). A link never sends anything: it fills in a form that the user confirms *(planned)* |
| Keys that do not belong to the address, from a mistake or a fraud | The core calculates the address and compares: section 6 |
| A manipulated tool or library | One exact version of everything, with checksums, few of them, and builds that others can repeat: section 9 |

What it does not protect against: an Android system that is under somebody else's control, a keyboard app that sends
away what is typed, a person who forces the owner, and mistakes in Ombre's wallet library that the core cannot see.
Nobody has audited any of this.

## 5. The life of a key *(planned)*

1. **Made.** The wallet library makes the keys on the phone. The app shows the 25 words, and asks for some of them
   back before it shows the first address.
2. **Stored.** The library writes its own encrypted files. Their password is not one that the user thinks of, but 32
   random bytes that the app makes. The app encrypts those bytes with AES-256-GCM, under a key of the Android
   Keystore. On nearly all phones, that key never leaves the secure hardware. If the phone has the separate StrongBox
   chip, the app uses it. Android lets the app use the key only after the owner has unlocked it with a fingerprint,
   face or PIN.
3. **Used.** Secrets are byte or character arrays for as short a time as possible, and are overwritten after use, as
   `SecretKey.close()` does. That has limits: Android's text fields and the garbage collector make copies that an app
   cannot reach.
4. **Shown.** The 25 words and the keys appear only after unlocking, on screens with `FLAG_SECURE`: no screenshots, no
   screen recording, no picture in the list of recent apps. They are never copied to the clipboard.
5. **Lost.** Android destroys the Keystore key when the owner removes the screen lock or resets the phone. Then the
   files cannot be opened any more, and the 25 words or a backup (section 8) are the only way back. The app says so.

No secret goes into a log, a crash report or a command line. Release builds contain no logging calls, and the
library's own log is off (`LogLevel_Silent`). `android:allowBackup` is off, for the cloud and for moving to a new
phone.

## 6. The bridge to the wallet library *(planned)*

`wallet2_api.h` in Ombre's source is the interface: `createWallet`, `recoveryWallet`, `createWalletFromKeys`,
`openWallet`, `init`, `startRefresh`, `createTransaction`, `getTxProof` and so on. The bridge makes these calls
available to Kotlin, and follows these rules:

- **It decides nothing.** One function of the bridge is one call to the library. Every rule is in Kotlin, where it can
  be tested.
- **One owner.** One Kotlin class owns each wallet and makes all calls on one thread. What the library reports from
  its own threads (`WalletListener`) only puts a message into a queue.
- **Errors come back as values.** No C++ exception crosses into Java. Every call is followed by a look at the wallet's
  status.
- **Secrets are byte arrays.** Never Java strings, which cannot be overwritten. The bridge overwrites its own copies.
  All other text crosses as UTF-8 bytes too, because the strings of JNI use an encoding of their own.
- **Nothing is taken on trust.** After making, restoring or opening a wallet, the app compares the address and the
  keys that the library gives with those that the core calculates. If they differ, it does not go on.

The last rule has a reason. `wallet2_api` compares keys with the address itself, but `generate_from_keys` of
`ombre-wallet-rpc` does not: it opens a wallet with an address that belongs to other keys. Coins sent there would be
lost to the user.

The bridge is first built for desktop Linux, where the tests can drive it against a private Ombre chain without a
phone. Regtest is mainnet for the library: it has no network type of its own for it.

## 7. Nodes

Before the app uses a node, `NodeCheck` looks at what the node says: the answer to `get_info` and the hash of block 0.

- Another network, another chain or a network that this build may not use: refused, with the reason.
- The right chain, but not all of it yet: the app says how far the node is.

This finds nodes that were chosen by mistake. It does not find a node that lies, because all of it is the node's own
word. Against that, the wallet library checks the blocks.

*(Planned)* Users can choose their own nodes. The connection is HTTPS, or Tor through Orbot or another SOCKS proxy;
plain HTTP is for addresses in the user's own network only. A node is never marked as trusted unless the user says
that it is theirs.

## 8. Backups *(planned)*

The backup is the file of Ombre's web wallet, `<name>.ombre`: JSON around the wallet library's own two files, which
are encrypted already. `site/src/backup.ts` in the web wallet describes it. The app adds no encryption of its own, so
Ombre's other wallets can open what is in it.

The files on the phone have a password that only the phone knows (section 5). For a backup, the app writes them again
with a password that the user chooses. The tests have to open files from the web wallet, and the other way round.

## 9. Building

### Versions

Everything is the newest stable version at the time of the commit that brings it, and is pinned to exactly that
version. `tools/toolchain.toml` has the tools of the core. From commit 2 on, Gradle has the rest, with build files in
Kotlin (`build.gradle.kts`), a version catalog (`gradle/libs.versions.toml`) and checksums for every download
(`gradle/verification-metadata.xml`). A test makes sure that both name the same Kotlin.

| Part | Newest stable on 24 December 2026 | Comes with |
| :--- | :--- | :--- |
| Kotlin | 2.5.0 | commit 1 |
| JDK, long-term support | 25 (Temurin 25.0.5.1+2) | commit 1 |
| Gradle | 9.9.4 | commit 2 |
| Android Gradle plugin | 9.5.3; 9.6.0 is a release candidate | commit 2 |
| Android SDK | compile with 37.1, target 37 (Android 17) | commit 2 |
| Jetpack Compose with Material 3 | BOM 2026.12.00 | commit 2 |
| Android NDK, long-term support | r30 | commit 4 |

The app runs on Android 9 (API level 28) and later: the first version with StrongBox. Its screens are Jetpack Compose
with Material 3, from edge to edge, without XML layouts. What changes over time comes through coroutines and flows.

The core is compiled against the class library of Java 8. Android 9 has little more than that, so the compiler finds a
call that would be missing on an old phone. The tools themselves run on the newest JDK.

### The native library *(planned)*

The recipe for Android in Monero's source still uses NDK r17b from 2018, so this project has its own. It consists of
scripts that GitHub Actions, F-Droid and a developer's computer run in the same way. Nothing of it is only in the
settings of one of them.

New phones can use memory pages of 16 KB. Every `.so` file is aligned to that (`-Wl,-z,max-page-size=16384`), and a
test reads it from the finished file. The first processor type is `arm64-v8a`.

### Builds that others can repeat *(planned)*

Anybody can build a release again and get the same bytes, apart from the signature. That is how people can know that
an app contains this source and nothing else.

- All versions are pinned, and every download has a checksum.
- The result does not depend on the time, the user or the folder: no build dates, and `-ffile-prefix-map` for C++.
- The APK leaves out the encrypted list of dependencies that only Google can read (`dependenciesInfo`).
- Two builds in different folders have to be equal, byte for byte, before there is a release.

F-Droid builds the app from source with the same scripts, the native library included. If the result is the same, it
publishes the APK with the project's own signature. The key for that signature never touches a build server.

There are no binary files in the repository, and no library that depends on Google Play Services. QR codes are read
with CameraX and ZXing.

## 10. Tests

Three implementations have to agree on `tests/vectors.txt`: the Kotlin core, `tests/reference.py`, which was written
separately and calculates its own constants, and Ombre's own wallet, which `tests/wallet_check.py` asks. The last one
also reads the numbers and the words of the seeds from Ombre's source, and calculates the hash of every block 0 from
the transaction there. If Ombre changes one of them, a test fails here.

`tests/reference.py` checks itself with values that everybody can look up, such as those of RFC 8032 and of Monero's
tests.

## 11. What comes when

| Commit | Content | Runs on a developer's computer | Runs on GitHub Actions |
| :--- | :--- | :--- | :--- |
| 1 | The core, its tests, this document | everything | |
| 2 | The app without a wallet: Compose, Keystore, choice of nodes | tests of the Kotlin code | Gradle build, lint, debug APK |
| 3 | The bridge, on desktop Linux | tests with a private Ombre chain | |
| 4 | The native library for `arm64-v8a` | checks of the finished file | the whole native build |
| 5 | Make, restore and watch wallets; balance, history, receiving | tests with a private Ombre chain | APK |
| 6 | Sending, QR codes, proofs, backups, Tor | tests with a private Ombre chain | APK |
| 7 | The first release: repeatable APK, recipe for F-Droid | comparison of the APKs | two builds in different folders |
