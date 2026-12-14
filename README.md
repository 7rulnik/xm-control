# XM Control

Unofficial Android and macOS apps for Sony's 1000XM earbuds and headphones. It talks Sony's Bluetooth control
protocol directly, so it opens instantly, needs no account, and does a few things Sony's
Sound Connect app doesn't allow, like freeing both earbuds for your own gestures.

> Not affiliated with or endorsed by Sony. It writes settings to your headphones; use at your own risk.

## Tested devices

| Device | Firmware | Protocol | Support |
|---|---|---|---|
| WF-1000XM5 (earbuds) | 6.1.0 | v2 | Full |
| WH-1000XM6 (over-ear) | 3.1.5 | v2 | Full; only touch-and-hold is remappable |
| WH-1000XM3 (over-ear) | 4.5.2 | v1 (old) | Battery, noise control, touch lock |

Other v2 models (WF-1000XM4, WH-1000XM5, LinkBuds) will likely work in part: the app asks the device
which variants it supports where it can.

## Features

- **Battery** (each earbud and the case, or one battery on over-ear models).
- **Noise control**: noise cancelling, ambient, off; ambient level and focus on voice.
- **Equalizer**: presets and bands as the device reports them (10 bands on the WH-1000XM6).
- **Touch functions per earbud**, including **None on both**. Sony requires Playback on one earbud
  only because touch-and-hold for the voice assistant lives there; the app switches the assistant
  off when needed.
- **Custom gestures** on an earbud set to None: tap, double tap, triple tap and touch-and-hold run
  your own actions (volume, play/pause and answer/end call, next/previous, noise-control toggles,
  voice assistant), with a spoken confirmation for noise-control changes. On over-ear models,
  touch-and-hold is free for an action.
- **Touch lock** for rain or a hood, from a Quick Settings tile, the notification or the app.
  On over-ear models it switches the touch panel off in the firmware.
- **Tap and notification tone volume** (the earbuds' tap sound can be made quieter, not silent) and
  voice guidance on/off.
- **Background mode**: a small foreground service keeps the connection, reconnects when the device
  comes back, and starts after a reboot. Off by default; without it the app only connects while open.
- **Several devices**, with a picker listing the ones connected now.

## Install on Android

The app is in [`android/`](android). Requires Android 12 or later. Build and install with adb:

```sh
cd android
./gradlew testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

The release build is signed with the debug key; it is meant for sideloading.

Only one app at a time can hold a device's control channel, across all the phones and computers the
headphones are connected to: the newest connection wins. Close Sony Sound Connect (or disable it)
and remove the device from Gadgetbridge, or XM Control won't be able to connect. Between the phone
and Mac apps, the one that lost the channel says so and leaves it alone until you press Use here,
or the headphones reconnect.

## Install on macOS

A menu bar app in [`macos/`](macos). Requires macOS 15 or later and Xcode (Swift 6) to build:

```sh
cd macos
swift test             # protocol tests, the same captures as the Android ones
./build.sh --install   # builds "XM Control.app" (ad-hoc signed) and copies it to /Applications
```

On first launch macOS asks for Bluetooth access. Custom gestures that press media keys (volume,
play/pause, next/previous) also need Accessibility permission; Settings has a button for it.

The menu bar shows the battery; the panel has noise control, the equalizer, touch functions
and the touch lock; Settings has the gesture mapping, headphone sounds and Open at login.
It only talks to headphones that are already connected to the Mac, so it never pulls them away
from your phone. Differences from Android:

- Always in the background (it is a menu bar app); reconnects when the headphones come back
  or the Mac wakes. The menu bar icon is shown only while headphones are connected to the Mac.
- The voice assistant action opens Siri; play/pause doesn't answer calls.
- Touch lock lives in the menu bar panel (no Quick Settings tile).

## Debugging on Android

```sh
adb logcat -s XmControl   # every frame in and out, decoded
```

A debug probe sends raw commands. Only adb can trigger it (it needs the DUMP permission), and it
refuses factory reset (`f8 09`) and power (`24`) commands:

```sh
adb shell am broadcast -a app.xmcontrol.RAW -n app.xmcontrol/.service.DebugReceiver --es hex f604
# optional: --es device XM6   (switch to a paired device by name or address first)
# COMMAND_2 messages: --es hex 2:4601
```

## Debugging on macOS

```sh
log stream --predicate 'subsystem == "app.xmcontrol"' --level debug   # every frame, decoded
"/Applications/XM Control.app/Contents/MacOS/XMControl" --dump XM6     # connect once, print all settings
```

`--dump` only reads. Raw commands go through the running app, and only after you enable them
(it refuses factory reset and power, as on Android):

```sh
defaults write app.xmcontrol debug -bool true   # then restart the app
"/Applications/XM Control.app/Contents/MacOS/XMControl" --raw f604
# --device XM6 switches device first; COMMAND_2 messages: --raw 2:4601
```

## Protocol notes (WF-1000XM5, fw 6.1.0)

- Frame `3e | type seq len[4] payload checksum | 3c`, bytes 3c/3d/3e escaped as `3d, b & ef`.
- Stop-and-wait in both directions: ACK every COMMAND_1/COMMAND_2 with `seq = 1 - seq`. Right after
  connecting the earbuds send an unsolicited COMMAND_2 `39…` (connected devices); until it is ACKed
  they send nothing else (this is what stalls Gadgetbridge).
- Init `00 00` → reply `01 00 03 00 30 18 00 00`.
- Battery `22 09` (buds) / `22 0a` (case) → `23 09 L chg R chg …` / `23 0a lvl chg`.
- Noise control: this firmware answers only `66 17` (not `66 15`); reply/set layout
  `6x 17 01 on ambient focus level`, 7 bytes, no wind byte.
- Touch functions: get `f6 03`, set `f8 03 02 L R`, notify `f9 03 02 L R`.
  Codes: noise control `35`, playback `20`, volume `10`, none `ff`. Rejected sets are answered with
  the unchanged values. Rule seen on fw 6.1.0: while touch-and-hold voice assistant is on
  (`f6 04` → `f7 04 30`), Playback (`20`) must be on at least one side. Turn the assistant off with
  `f8 04 ff` and any combination of `35`/`20`/`ff` is accepted, including `ff ff` (both None).
  Volume (`10`) is never accepted. The app turns the assistant off itself when needed.
- Touch events: `c9 01` + length-prefixed strings `[key, op, …]`, e.g. `keyRTap`, `keyRDoubleTap`,
  `keyRTripleTap`, `keyRHold` (also on a sensor set to None; `Hold` only once the voice assistant
  is off, one report per hold, no duration). 4+ taps on a None sensor are neither reported nor
  acted on by the firmware (built-in volume taps stop working there). Firmware
  actions come as separate `c9` messages with an op (`opPlay`, `opPause`, `opNC`, `opASM`).
- Prompts (COMMAND_2): voice guidance get `46 01` → `47 01 00|01 ..` (00 = on), set `48 01 00|01`;
  prompt volume get `46 20` → `47 20 vv` (signed −2..+2), set `48 20 vv 00`. The prompt volume also
  sets the per-touch tone; −3 is refused, so taps can be made quieter but not silent. Voice guidance
  off does not remove the touch tone.
- Other unsolicited: `a5 01 00 01|02 00` playback playing/paused, `a9 20 vv` volume.

## Protocol notes (WH-1000XM6, fw 3.1.5)

Same RFCOMM service and framing. Init reply `01 00 03 00 30 32 00 00`. Learned partly from an HCI snoop of
Sony Sound Connect ([`tools/sony_snoop.py`](tools/sony_snoop.py) extracts Sony frames from `btsnoop_hci.log`).

- Battery: `22 00` → `23 00 lvl chg` (also answers `22 09`/`22 0a` with junk).
- Noise control kind **0x19**: get `66 19` → `67 19 01 on ambient 00 level 00 00`; notify `69 19 …`;
  during Quick Attention byte 2 is `00`; set `68 19 01 on ambient focus level 00 00` (confirmed).
  (`66 17` answers all zeros.) `66 30` → `67 30 02` (unknown).
- **Touch panel on/off is `d8 d3 00 00|01`** (read `d6 d3` → `d7 d3 00 xx`), not Gadgetbridge's `d8 d2`
  (refused). With the panel off the firmware ignores every touch **and reports none** (no `keyR…`), so it
  is a real lock but not remappable.
- Gestures with the panel on: `keyRDoubleTap`, `keyR{Up,Down,Right,Left}Flick`, `keyRHold` (no firmware
  action while assistant `f7 04 ff` is off), `keyCustomBtn` (NC/AMB button). Palm cover: only
  `opQAStart`/`opQAEnd`.
- Equalizer: caps `50 04 01` → `51 04 0a(bands) 0d(steps) 09(presets) [code 00]…`; get `56 04` →
  `57 04 preset 0a b1..b10` (6 = flat); preset `58 04 preset 00`; manual curve `58 04 a0 0a b1..b10`
  (confirmed); notify `59 04 …`; frequencies `5a 04` → 31 Hz … 16 kHz. Presets by curve: 30 bass boost,
  31 treble boost, 32 bass + treble, 33 vocal, 20 speech, a0 manual, a1/a2 custom.
- `f6 03` → `f7 03 02 04 xx`: a value that changes by itself; writes are ignored. Not a touch layout.

## Credits

Protocol knowledge started from reading [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)'s
Sony implementation (AGPL) as a reference; no code was copied. The rest was learned on the devices.

## License

[MIT](LICENSE)
