# Ombre Android Wallet

A wallet for **Ombre (OMB)** on Android phones. The keys to your coins are made on your phone and stay there.

- **No account and no sign-up.** You do not register anywhere.
- **Nobody else holds your coins.** The project cannot see them, freeze them or get them back for you.
- **It works without Google.** No Google Play Services, no ads, no trackers, and every part of it is open source.

> **It cannot hold real coins yet.** The wallet is in development, and Ombre's mainnet has not launched. Until then,
> the app will work with Ombre's test networks only.

> **Unaudited.** Nobody outside the project has reviewed this software yet.

## Status

In development. **There is no app to install yet.** This version contains the part that decides whether an address, a
key, a seed, an amount or a payment link is right. The app and the wallet library follow.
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
that, nothing needs the network. The tests take less than a minute and about 350 MB of memory.

If you have built [Ombre](https://sourceforge.net/p/ombre/code/), the tests can also ask its own wallet whether it
agrees. That takes a minute or two more:

```sh
python3.15 tests/run-tests.py --ombre ~/ombre
```

## Files

| Path | Content |
| :--- | :--- |
| `docs/architecture.md` | How the wallet is built, what it protects against, and what comes when |
| `core/src/main` | The core in Kotlin: networks, keys, addresses, seeds, amounts, payment links, node check |
| `core/src/test` | Its tests |
| `tests/vectors.txt` | Test vectors that the core, the second implementation and Ombre's wallet all check |
| `tests/reference.py` | The second implementation, in plain Python |
| `tests/wallet_check.py` | The check with Ombre's own source and wallet |
| `tests/run-tests.py` | Builds the core and runs everything |
| `tools/toolchain.toml` | The tools, each at one exact version, with checksums |
| `tools/get_tools.py` | Downloads them |

## License

[3-Clause BSD](LICENSE), like Ombre. The words of the seeds come from Monero, also under the 3-Clause BSD license;
`SeedWords.kt` has the notice. The curve arithmetic follows [TweetNaCl](https://tweetnacl.cr.yp.to), which is in the
public domain.
