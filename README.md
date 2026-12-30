# Ombre Android Wallet

A wallet for **Ombre (OMB)** on Android phones. The keys to your coins are made on your phone and stay there.

- **No account and no sign-up.** You do not register anywhere.
- **Nobody else holds your coins.** The project cannot see them, freeze them or get them back for you.
- **It works without Google.** No Google Play Services, no ads, no trackers, and every part of it is open source.

> **It cannot hold real coins yet.** The wallet is in development, and Ombre's mainnet has not launched. Until then,
> the app will work with Ombre's test networks only.

> **Unaudited.** Nobody outside the project has reviewed this software yet.

## Status

In development. **There is no wallet in the app yet.** This is what it can do so far:

- It checks Ombre nodes: whether a node is on the right network, has the right chain, and has all of its blocks. The
  node can be in your own network, on the internet, or behind Tor.
- It tries out whether your phone can protect a wallet: it makes a password, encrypts it with a key that never leaves
  the phone, and opens it again after you have unlocked the key.

What a wallet needs besides is ready, too, but not in the app yet: the part that decides whether an address, a key, a
seed, an amount or a payment link is right, and the bridge to Ombre's own wallet library. On a Linux computer, that
bridge makes and restores wallets, receives, pays and makes proofs on a private test chain. For phones, it follows.
[docs/architecture.md](docs/architecture.md) says what comes when.

## How it will work

1. The app makes a new wallet and shows its 25 words. You write them on paper.
2. It connects to an Ombre node: one of the project's, or your own. It downloads the blocks and looks for your coins
   itself, on the phone. The node never gets your keys, and the app does not tell it which coins are yours.
3. To receive, you show an address or its QR code. To pay, you scan one, check what the app shows, and confirm.

You can also restore a wallet from its 25 words or its keys, or watch one without being able to spend from it.

## What it cannot protect you from

- **Losing the 25 words.** If the phone is lost, broken or reset, only they or a backup bring the coins back. The
  project cannot help.
- **Somebody else seeing the 25 words.** Whoever has them has the coins. Do not photograph them, and do not type them
  into anything but a wallet.
- **A phone that somebody else controls.** Malicious software with full access to the phone, a keyboard app that sends
  away what you type, or a person who knows how to unlock the phone can get your coins.
- **A wrong or dishonest receiver.** Payments cannot be undone. The app notices a mistyped address, but not one that
  belongs to somebody else.
- **What a node sees.** It learns your internet address, when you use the wallet, and that a payment comes from you,
  but not how much it is or who gets it. Your own node or Tor helps against that.

## Build and test

You need Linux on an x86-64 computer, [Git](https://git-scm.com) and [Python 3.15](https://www.python.org).

```sh
git clone https://git.code.sf.net/p/ombre/android-wallet ombre-android-wallet
cd ombre-android-wallet
python3.15 tools/get_tools.py
python3.15 tests/run-tests.py --no-wallet
```

`get_tools.py` downloads the Java development kit and the Kotlin compiler once, about 235 MB. It checks them against
the checksums in `tools/toolchain.toml` and puts them into `~/.cache/ombre-android-wallet`, and nowhere else. After
that, nothing needs the network. These tests cover everything that does without Android. They take about a minute and
400 MB of memory.

If you have built [Ombre](https://sourceforge.net/p/ombre/code/), the tests can also ask its own wallet and its own
node whether they agree, and use its wallet library on a private test chain. That takes three to five minutes more and
650 MB of memory. Ombre's usual build leaves that library out, so build it first:

```sh
cmake --build ~/ombre/build/release --target wallet_api
python3.15 tests/run-tests.py --ombre ~/ombre
```

The app itself needs more: another 1 GB of downloads the first time, and 4 GB of memory.

```sh
python3.15 tools/get_tools.py --app
python3.15 tools/build_app.py
python3.15 tests/apk_check.py
```

With `--app`, `get_tools.py` also gets Gradle and Google's Android SDK. By using that, you accept
[its license](https://developer.android.com/studio/terms). `build_app.py` runs the app's tests and puts the finished
app into `app/build/outputs/apk`. The one in `debug` can be installed on a phone with Android 9 or later. It is called
Ombre Wallet (debug), and it is for trying out only.

## Files

| Path | Content |
| :--- | :--- |
| `docs/architecture.md` | How the wallet is built, what it protects against, and what comes when |
| `core/` | The rules of Ombre in Kotlin: networks, keys, addresses, seeds, amounts, payment links, node check |
| `logic/` | What else does without Android: connections to nodes, Tor, settings, and the vault for the password |
| `bridge/` | The way to Ombre's wallet library: one C++ file, and the Kotlin classes that the app will use |
| `app/` | The app: screens, the key in the phone's secure hardware, permissions |
| `tests/run-tests.py` | Builds `core/`, `logic/` and `bridge/` and runs every test that needs no Android |
| `tests/vectors.txt` | Test vectors that the core, the second implementation and Ombre's wallet all check |
| `tests/reference.py` | The second implementation, in plain Python |
| `tests/wallet_check.py` | The check with Ombre's own source and wallet |
| `tests/node_check.py` | The check with Ombre's own node |
| `tests/bridge_check.py` | The check with Ombre's wallet library and a private chain |
| `tests/build_files.py` | Compares versions and checksums, and checks what the app promises on privacy |
| `tests/apk_check.py` | Looks into the finished app |
| `tools/toolchain.toml` | The tools, each at one exact version, with checksums |
| `tools/get_tools.py` | Downloads them |
| `tools/build_bridge.py` | Builds the bridge for this computer, for the tests |
| `tools/build_app.py` | Builds and tests the app |
| `gradle/` | The versions and the checksums of all libraries |
| `.github/workflows/` | Runs all this for every push |

## License

[3-Clause BSD](LICENSE), like Ombre. The words of the seeds come from Monero, also under the 3-Clause BSD license;
`SeedWords.kt` has the notice. The curve arithmetic follows [TweetNaCl](https://tweetnacl.cr.yp.to), which is in the
public domain.
