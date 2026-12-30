# Architecture of Ombre Android Wallet

This document says how the wallet is built and why, what it protects against, and what comes when. Everything marked
*(planned)* does not exist yet: it is what the next commits have to do.

1. [Parts](#1-parts)
2. [Networks, and the wait for mainnet](#2-networks-and-the-wait-for-mainnet)
3. [What the core decides](#3-what-the-core-decides)
4. [What the wallet protects against](#4-what-the-wallet-protects-against)
5. [The life of a key](#5-the-life-of-a-key)
6. [The bridge to the wallet library](#6-the-bridge-to-the-wallet-library)
7. [Nodes](#7-nodes)
8. [Backups](#8-backups-planned)
9. [Building](#9-building)
10. [Tests](#10-tests)
11. [What comes when](#11-what-comes-when)

## 1. Parts

```
  app        Kotlin, Jetpack Compose: screens, the key in the Android Keystore, permissions
   |
  bridge     Kotlin and one C++ file: makes, opens and uses wallets
   |  \
   |   wallet library    Ombre's wallet2_api in C++: scans, signs, sends
   |  /
  logic      Kotlin, without Android: connections to nodes, Tor, settings, the vault for the password
   |  \
   |   an Ombre node, through the network
   |
  core       Kotlin, without Android, network or files: addresses, keys, seeds, amounts, links, node check
```

The app does not use the bridge yet *(planned)*: that runs on desktop Linux only, until there is a wallet library for
phones.

The wallet library of Ombre does the work of a wallet: it finds the coins and makes the transactions. The app does not
have a second version of that.

The core checks what can be checked without it. It calculates the address of a seed itself, for example, and the app
compares it with the address that the library gives. For a mistake to reach the user, both would have to make it. The
core uses nothing but Kotlin's standard library and the Java class library of Android 9. It has no network, no files
and no logs.

`logic/` has everything else that does without Android, with one library more, Kotlin's own for JSON. `bridge/` is the
way to the wallet library, and section 6 is about it. All three can be tested on any Linux computer, against a real Ombre
wallet, node and wallet library. What is left for `app/` is what only a phone has.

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

In one case the core writes something else than older versions of Ombre's wallet. Up to Ombre's commit 3.18, that does
not escape `=` in the name and the description of a link, and then cannot read its own link. The core writes `%3D`, which
every wallet reads.

Seeds of the old Ombre chain have other words and other rules. `utils/ombre/legacy.py` in Ombre's source makes keys of
them, and a wallet can be restored from those.

## 4. What the wallet protects against

What is worth protecting: the seed and the spend key, because they are the coins; the view key and the history,
because they tell who has what; and every payment, because it cannot be undone.

| Threat | Answer |
| :--- | :--- |
| A node that lies or spies | It never gets a key. The library checks what it sends. It can still hold back blocks, and see the internet address and the payments that are sent: section 7 |
| Somebody on the network between phone and node | HTTPS or Tor for everything that leaves the own network: section 7 |
| Another app on the phone | Android keeps the app's files apart. Screens with secrets cannot be recorded, the app has no way to the clipboard, and nothing goes into Android's own backups: section 5 |
| A thief with the locked phone | The wallet's files are encrypted, and the phone lets the app decrypt them only after its owner has unlocked the key: section 5 |
| A thief with the unlocked phone | The app asks for a fingerprint, face or PIN before it opens a wallet. It asks again before it shows a secret or sends a payment *(planned)* |
| A manipulated link or QR code | Strict rules (section 3). A link never sends anything: it fills in a form that the user confirms *(planned)* |
| Keys that do not belong to the address, or a wrong address to receive at, from a mistake or a fraud | The core calculates every address and compares: section 6 |
| A manipulated tool or library | One exact version of everything, with checksums, few of them, and builds that others can repeat: section 9 |

What it does not protect against: an Android system that is under somebody else's control, a keyboard app that sends
away what is typed, a person who forces the owner, and mistakes in Ombre's wallet library that the core cannot see.
Nobody has audited any of this.

## 5. The life of a key

1. **Made.** The wallet library makes the keys on the phone. The app shows the 25 words, and asks for some of them back
   before it shows the first address *(planned)*.
2. **Stored.** The library writes its own encrypted files. Their password is not one that the user thinks of, but 32
   random bytes that the app makes: the vault, described below.
3. **Used.** Secrets are byte or character arrays for as short a time as possible, and are overwritten after use, as
   `SecretKey.close()` and `Vault.open()` do. The bridge overwrites its copies, too: `tests/bridge_check.py` searches the
   memory for them after a wallet has been closed. That has limits: Android's text fields and the garbage collector make
   copies that an app cannot reach.
4. **Shown** *(planned)*. The 25 words and the keys appear only after unlocking, on secret screens. The app never copies
   them to the clipboard.
5. **Lost.** The phone destroys the vault's key when the owner removes the screen lock or resets the phone. Then the
   files cannot be opened any more, and the 25 words or a backup (section 8) are the only way back. The app says so.

No secret goes into a log, a crash report or a command line. The app contains no logging calls, and
`tests/build_files.py` makes sure of it. The library's own log is off (`LogLevel_Silent`), and
`tests/bridge_check.py` fails if it writes anything.

### The vault

`Vault` in `logic/` keeps the password in a file of 61 bytes: a version, the nonce, and the password, encrypted with
AES-256-GCM. The key is in the Android Keystore (`AndroidKey` in `app/`):

- **Where.** In the StrongBox, a chip of its own, if the phone has one. If not, or if it fails
  (`StrongBoxUnavailableException`), in the secure hardware that nearly all phones have. The app says which one it is,
  and warns on a phone that has neither.
- **When.** The key works for 15 seconds after the owner has unlocked it with a strong biometric, which is a fingerprint
  on most phones, or with the PIN, pattern or password of the screen. It is the phone that enforces this, not the app.
  A key for one single use would be a little stricter, but on Android 9 and 10 such a key takes no PIN.
- **How long.** New fingerprints do no harm to it, because the owner's PIN is needed to add them. Without a screen lock,
  it is gone. Android says so with `KeyPermanentlyInvalidatedException`, or by having deleted the key.

A new vault is opened once before it counts, because one that does not open again would lock the user out. `Vault` never
replaces a password: a new key would destroy the old one, so the old one has to be deleted first. The screen *This phone*
does all this with a password that protects nothing, so that everybody can try it on their own phone.

### Screens, backups, emoji

Every screen says whether it is secret (`Screen.isSecret`), and the compiler insists on an answer. Secret ones have
`FLAG_SECURE`: they are not in screenshots, screen recordings and the list of recent apps, and since Android 17, this is
also the only way to keep Android's content capture out.

Nothing goes into Android's backups or to a new phone: `android:allowBackup` is off, the rules for both leave out
everything, and the files are in the folder that Android never backs up. All three are there because on some phones, the
first one does not stop the transfer to a new phone.

On phones with Google Play Services, a library of Jetpack would load newer emoji through them. The app leaves that part
out.

## 6. The bridge to the wallet library

`wallet2_api.h` in Ombre's source is the interface of its wallet library. The bridge makes it available to the app, and
has two sides:

- **`bridge.cpp`** has a table of functions. Each stands for one call to the library.
- **`WalletLibrary` and `Wallet`** in Kotlin are what the app gets to see. They have all the rules.

The two follow these principles:

- **C++ decides nothing.** Every rule is in Kotlin, where it can be tested without the library.
- **One owner.** Every open wallet has one thread, which makes all calls (`Owner`): the library is not made for more. To
  read many blocks can take minutes. If somebody wants something else of the wallet in the meantime, it stops reading,
  and goes on afterwards.
- **Errors come back as values.** No C++ exception crosses into Java. An error that the app can do something about has a
  name (`WalletProblem`). The others come in the library's own words.
- **Secrets are byte arrays.** Never Java strings, which cannot be overwritten. Both sides overwrite their copies.
- **Nothing is taken on trust.** After making, restoring or opening a wallet, the core calculates the address that
  belongs to its keys, and compares. If it differs, the wallet is closed again. The core calculates every other address
  that the app shows, too. The amount of a payment is compared before anybody can send it.

The last one has a reason. `wallet2_api` compares keys with the address itself, but `generate_from_keys` of
`ombre-wallet-rpc` does not: it opens a wallet with an address that belongs to other keys. Coins sent there would be
lost to the user.

### What crosses the border

Kotlin sees three functions. `call` calls one from the table, `stop` tells a wallet to stop reading blocks, and `height`
says how far it is. The last two are for other threads. The library never calls Kotlin.

Requests and answers are bytes. Numbers have 8 of them, the highest first. A text is UTF-8, with its length before it.
JNI has strings of its own, but in an encoding of its own, too: a signature under a message with an emoji would be
wrong.

Both sides have the list of the functions. They are compared when the library is loaded, and by `tests/build_files.py`.

### What the library does by itself

The library was made for a program on a desktop computer. Some of what it does would be wrong here:

| The library | The bridge |
| :--- | :--- |
| starts a refresh in a thread of its own when it makes or sends a payment | waits until that has ended |
| takes a restored wallet for a new one when it gets a node, and leaves out all blocks up to today's | says that it is a restored one |
| trusts every node on the same computer | says what the user says |
| does nothing without a connection, and calls that a success | asks for the connection first |
| says no when a payment is sent at the second try, because of the first | looks at what is left to send |
| does not wait until its files are really written | waits (`fsync`) |
| keeps only other programs from opening the same wallet | knows which ones are open |
| refuses a wallet if the file with its history is damaged, even though the keys are in another one | puts the damaged file aside, and lets it look for the coins again (`rebuild`) |
| writes the address into a file that is not encrypted, except on mainnet | deletes that file |
| connects to nodes with any certificate, or without encryption | does not let it into the network: section 7 |

Notes, labels, accounts, and where payments went are not in the chain. The wallet saves them at once, and everything
else when the app wants it to, and when it is closed.

A wallet without the spend key sees what comes in, but not what goes out. So its balance is too high after a payment, and
the change of that payment looks like one that comes in. The app has to say so *(planned)*.

Regtest is mainnet for the library: it has no network type of its own for it.

## 7. Nodes

Users add their own nodes, for each network. Before the app uses one, `NodeClient` asks it for `get_info` and for the
hash of block 0, and `NodeCheck` in the core judges the answer:

- Another network, another chain or a network that this build may not use: refused, with the reason.
- The right chain, but not all of it yet: the app says how far the node is.

This finds nodes that were chosen by mistake. It does not find a node that lies, because all of it is the node's own
word. Against that, the wallet library checks the blocks.

A node counts as the user's own only if the user says so. That matters because the wallet library tells such a node
more. Even a node on the phone itself is not trusted without that.

### What the app connects to

| Where the node is | Plain HTTP | HTTPS |
| :--- | :--- | :--- |
| On the phone: `localhost`, `127.0.0.1` | yes | yes |
| In the own network: `10.x`, `172.16.x` to `172.31.x`, `192.168.x`, `169.254.x`, `fc00::/7`, `fe80::/10`, and names like `nas`, `nas.local`, `nas.lan`, `nas.internal`, `nas.home.arpa` | yes | yes |
| Behind an onion address | yes: Tor encrypts the whole way, and the address proves who it is | yes |
| Anywhere else | no, through the proxy neither: the last relay of Tor could read and change it | yes |

`NodeAddress` reads the address by these rules, so an address that breaks them does not exist in the app, not even in a
changed settings file. A name says nothing for sure, so `Connector` looks at the IP addresses behind it, too: a name of
the own network that leads into the internet is refused.

`network_security_config.xml` forbids plain HTTP altogether. It cannot do better, because it takes single hosts and no
ranges such as `192.168.x`. It binds every library in the app. `Connector` is the only code that speaks plain HTTP, and
it uses sockets, for which Android leaves the decision to the app.

HTTPS needs a certificate that Android trusts, for exactly this address. A certificate that a node makes itself, as
`ombred` does, is refused: nobody could tell it from one that somebody in between has made.

With a SOCKS5 proxy, such as Tor in the app Orbot, all nodes outside the own network are asked through it, and get to
the proxy as names. So no name server learns them. Nodes in the own network are asked directly. Android 17 has a
permission for connections from one app on the phone to another one, such as Orbot, but does not insist on it yet. So
the app does not ask for it.

Since Android 17, an app needs the permission `ACCESS_LOCAL_NETWORK` to reach other devices in the own network. Without
it, a connection fails with nothing but a timeout. So the app looks at the permission first, says what is missing, and
asks for it when somebody wants to use such a node.

One check has a limit for the whole of it: 20 seconds, or 60 through a proxy. `NodeClient` reads no more than 256 KB of
an answer, follows no redirection, and does not say what program it is.

As long as people can see the app, it asks again every 5 seconds wherever the answer can change by itself: the node still
loads blocks, nothing answers, Orbot does not run yet, or the permission is missing. This has another reason, too. When
an app comes back from the background, Android closes its connections, and that can still hit its first new one.

### How the wallet library connects

The wallet library can connect to a node by itself, but not by these rules. It takes any certificate. If HTTPS does not
work, it goes on with plain HTTP, even if the address says `https`. So it does not get the address of the node, but that
of a `Relay` in `logic/`, which waits for it on the phone itself. The library speaks plain HTTP with the relay. The relay
connects to the node like the rest of the app, with `Connector`, and everything above counts for it as well.

When there is no connection, the relay knows why: a wrong certificate, a missing permission, a proxy that does not run.
The library could only say that there is none.

Any app on the phone could use the relay, if it found it. It has one of 16 million addresses, `127.x.x.x`, and since
Android 10, no app can see which ones others use. And it leads to nothing secret: what a node says, it says to
everybody.

## 8. Backups *(planned)*

The backup is the file of Ombre's web wallet, `<name>.ombre`: JSON around the wallet library's own two files, which
are encrypted already. `site/src/backup.ts` in the web wallet describes it. The app adds no encryption of its own, so
Ombre's other wallets can open what is in it.

The files on the phone have a password that only the phone knows (section 5). For a backup, the app writes them again
with a password that the user chooses. The tests have to open files from the web wallet, and the other way round.

## 9. Building

### Versions

Everything is the newest stable version at the time of the commit that brings it, and is pinned to exactly that
version. `tools/toolchain.toml` has the tools: JDK, Kotlin, Gradle and two packages of the Android SDK. Gradle has the
libraries, with build files in Kotlin (`build.gradle.kts`), a version catalog (`gradle/libs.versions.toml`) and a
checksum for every file that it downloads (`gradle/verification-metadata.xml`). It refuses any other.
`tests/build_files.py` makes sure that both name the same versions.

| Part | Newest stable on 24 December 2026 | Comes with |
| :--- | :--- | :--- |
| Kotlin | 2.5.0 | commit 1 |
| JDK, long-term support | 25 (Temurin 25.0.5.1+2) | commit 1 |
| Gradle | 9.9.4 | commit 2 |
| Android Gradle plugin | 9.5.3; 9.6.0 is a release candidate | commit 2 |
| Android SDK | compile with 37.1, target 37 (Android 17); 37.2 is out, too, but nothing here needs it yet | commit 2 |
| Jetpack Compose with Material 3 | BOM 2026.12.00 | commit 2 |
| Navigation 3, Lifecycle, Activity | 1.2.2, 2.11.1, 1.13.1 | commit 2 |
| Coroutines, serialization | 1.11.0, 1.13.0 | commit 2 |
| Android NDK, long-term support | r30 | commit 4 |

The app runs on Android 9 (API level 28) and later: the first version with StrongBox. Its screens are Jetpack Compose
with Material 3, from edge to edge, without XML layouts. What changes over time comes through coroutines and flows.

`core/`, `logic/` and `bridge/` are compiled against the class library of Java 8. Android 9 has little more than that, so
the compiler finds a call that would be missing on an old phone. For `app/`, Android lint does the same. The tools
themselves run on the newest JDK.

To add a library or change a version, change the catalog, and let Gradle write the new checksums. It has to begin with an
empty cache, because it leaves out some of what it has there already, and then refuses it on every other computer. After
that, look at what has changed in the file:

```sh
rm -rf ~/.cache/ombre-android-wallet/gradle-home
python3.15 tools/build_app.py --write-verification-metadata sha256 :core:test :logic:test :bridge:test \
    :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
```

The app asks for as few libraries as it can. There is none for HTTP, because one question to a node takes little code
of our own, and the libraries would take their rules for plain HTTP from a file that cannot say what is right here
(section 7). There is none for fingerprints, because Jetpack's brings a whole toolkit of old screens along.

### The native library

For the tests on desktop Linux, `tools/build_bridge.py` links `bridge.cpp` with the libraries of an Ombre build on the
same computer. That takes a few seconds.

For phones, everything has to be built with the NDK *(planned)*. The recipe for Android in Monero's source still uses NDK
r17b from 2018, so this project has its own. It consists of scripts that GitHub Actions, F-Droid and a developer's
computer run in the same way. Nothing of it is only in the settings of one of them.

New phones can use memory pages of 16 KB. Every `.so` file is aligned to that (`-Wl,-z,max-page-size=16384`), and a
test reads it from the finished file. The first processor type is `arm64-v8a`.

### Builds that others can repeat

Anybody can build a release again and get the same bytes, apart from the signature. That is how people can know that
an app contains this source and nothing else.

- All versions are pinned, and every download has a checksum.
- The result does not depend on the time, the user or the folder: there are no build dates and no notes about the state
  of the repository in it, and native code that libraries bring ready-made stays as it is. Later,
  `-ffile-prefix-map` does the same for C++ *(planned)*.
- The APK leaves out the encrypted list of dependencies that only Google can read (`dependenciesInfo`).
- Two builds in different folders have to be equal, byte for byte, before there is a release *(planned: commit 7 makes
  this a test)*.

F-Droid builds the app from source with `gradle :app:assembleRelease`. It takes the version of Gradle from
`gradle/wrapper/gradle-wrapper.properties`. If the result is the same, it publishes the APK with the project's own
signature. The key for that signature never touches a build server.

There are no binary files in the repository, the usual `gradle-wrapper.jar` included, and no library that depends on
Google Play Services. QR codes will be read with CameraX and ZXing *(planned)*.

## 10. Tests

Three implementations have to agree on `tests/vectors.txt`: the Kotlin core, `tests/reference.py`, which was written
separately and calculates its own constants, and Ombre's own wallet, which `tests/wallet_check.py` asks. The last one
also reads the numbers and the words of the seeds from Ombre's source, and calculates the hash of every block 0 from
the transaction there. If Ombre changes one of them, a test fails here.

`tests/reference.py` checks itself with values that everybody can look up, such as those of RFC 8032 and of Monero's
tests.

The connections are tested twice: with small servers in the tests of `logic/` that are slow, endless, broken or not who
they say they are, and with Ombre's own node, `ombred`, on every network (`tests/node_check.py`).

The bridge is tested twice, too. For the tests in `bridge/`, a stand-in plays the library, and lies, refuses, hangs or
fails at the wrong moment. `tests/bridge_check.py` has the real library and a private chain with its own node. It makes
blocks, receives, pays, cuts the connection, damages files, and compares everything with `ombre-wallet-rpc`, which has
the same wallets at the same time. Each proof is made by one of the two and checked by the other.

The tests of the app run on a computer, too, with Robolectric: they touch what people touch on the screens. They stand
in for the Keystore, which only a phone has. `tests/apk_check.py` looks into the finished APK, because libraries can
bring permissions and services that nobody asked for.

## 11. What comes when

| Commit | Content | Runs on a developer's computer | Runs on GitHub Actions |
| :--- | :--- | :--- | :--- |
| 1 | The core, its tests, this document | everything | |
| 2 | The app without a wallet: Compose, Keystore, choice of nodes, Tor | everything but the app | the app: its tests, lint, both APKs |
| 3 | The bridge, on desktop Linux | tests with a private Ombre chain | the tests without the library |
| 4 | The native library for `arm64-v8a` | checks of the finished file | the whole native build |
| 5 | Make, restore and watch wallets; balance, history, receiving | tests with a private Ombre chain | APK |
| 6 | Sending, QR codes, proofs, backups | tests with a private Ombre chain | APK |
| 7 | The first release: repeatable APK, recipe for F-Droid | comparison of the APKs | two builds in different folders |
