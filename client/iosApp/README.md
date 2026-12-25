# Trireme on Apple platforms

Start here if you have a Mac and want to help. There are two separate clients:

| | Code | State |
|---|---|---|
| **iPhone / iPad** | this directory (SwiftUI) + the shared Rust core via UniFFI | Add, edit, and pair hosts. **No video, audio, or input yet.** |
| **Mac** | [`crates/trireme`](../../crates/trireme) (the Rust desktop client) | Compiled by CI. Metal rendering and VideoToolbox decode are selected, but **never run on a real Mac**. No audio. |

CI (`.github/workflows/apple.yml`) builds both, launches the iOS app in a
simulator, and keeps the results as downloadable artifacts.

## Build the iOS app

You need Xcode 26 or later, [rustup](https://rustup.rs), and
[XcodeGen](https://github.com/yonaskolb/XcodeGen) (`brew install xcodegen`).
From the repo root:

```sh
rustup target add aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios
client/iosApp/build-rust-ios.sh
cd client/iosApp
xcodegen generate
open Trireme.xcodeproj
```

Pick a simulator and press Run. For a real device, choose your own team under
*Signing & Capabilities*; if Apple says the bundle ID is taken, change it
locally to one of your own. A free Apple account is enough for this.

- `project.yml` is the project. `Trireme.xcodeproj` and `Info.plist` are
  generated and git-ignored, so make settings changes in `project.yml`.
- Rerun `build-rust-ios.sh` after any change to `crates/`. A new library with
  old bindings crashes with a "checksum mismatch".
- Rerun `xcodegen generate` after adding or removing a Swift file.

## Build the Mac client

```sh
brew install libusb ffmpeg
cargo run --release -p trireme
```

`ffmpeg` is needed at runtime because it does the decoding. macOS may ask for
local network access for the terminal you launch from. To force a path while
debugging: `TRIREME_DECODER=software` or `TRIREME_DECODER=videotoolbox`.

You need a [Pharos host](../../README.md#install) (Linux or Windows) to pair
with. Run `pharos-compositor pair` on a Linux host to get a PIN.

## What to build next

Roughly in order. The Android client is the reference for all of it:
`client/androidApp/src/main/java/io/github/cursednumber/trireme/`.

1. **Run the Mac client against a host** and report what breaks.
2. **iOS video.** Call `startVideoStream`, implement `FrameSink`. Each
   `onFrame` is one Annex-B access unit (HEVC by default). Convert it to
   length-prefixed samples, build a `CMVideoFormatDescription` from VPS/SPS/PPS,
   and start with `AVSampleBufferDisplayLayer`. `onFrame` must never block; it
   runs on the network loop. Hook it up in `ServerSelectorModel.connect`.
3. **iOS audio.** Implement `AudioSink`: raw Opus packets, 48 kHz stereo, 20 ms.
4. **iOS input.** `GCController` and touch into the returned `GamepadInput`.
5. **Host discovery** with `NWBrowser` for `_pharos._udp` (the permission
   entries are already in `project.yml`).
6. **Mac audio.** `make_audio_player` in `crates/trireme/src/play.rs` and the
   Opus codec in `crates/media-audio` are not enabled for macOS.

## TestFlight setup (maintainer)

Needed once, with a paid Apple Developer membership:

1. Register the bundle ID `io.github.cursednumber.trireme` and create the app in
   App Store Connect.
2. In App Store Connect, under *Users and Access > Integrations*, create a team
   API key with the **Admin** role (cloud signing needs it).
3. In the GitHub repo, create an environment named `apple-staging`. Add yourself
   as a required reviewer, limit it to the `main` branch, and add these secrets:

   | Secret | Value |
   |---|---|
   | `APPLE_TEAM_ID` | the 10-character team ID |
   | `ASC_KEY_ID` | the API key's ID |
   | `ASC_ISSUER_ID` | the issuer ID shown above the key list |
   | `ASC_KEY_P8` | the full text of the downloaded `.p8` file |

Then run *Actions > Apple > Run workflow* with **testflight** ticked. Uploads
are marked for internal testers only. App Store Connect asks about encryption
for each build; that is a legal declaration, so it is deliberately not
pre-answered in `project.yml`.

**Licence:** GPLv3 alone conflicts with Apple's distribution terms, so the project
grants an [Apple platforms exception](../../LICENSE-APPLE-EXCEPTION.md).
Contributions must come with the same permission
([CONTRIBUTING.md](../../CONTRIBUTING.md)). The licence files ship inside the app;
an in-app screen showing them, the source link, and third-party notices is still
to be built and is needed before a public release.
