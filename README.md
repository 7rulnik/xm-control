# Buds

Small Android app to control Sony WF-1000XM5 earbuds (Sony's serial protocol over Bluetooth RFCOMM,
service UUID `956c7b26-d49a-4ba8-b03f-b17d393cb6e2`). Connects only while the app is on screen.

Features: battery (L/R/case), noise cancelling / ambient / off (+ ambient level, focus on voice),
touch sensor function per earbud, and **custom gestures**: an earbud set to None still reports
tap / double tap / triple tap, and the app maps those to its own actions (volume, media keys,
noise-control toggles). With "Work in background" on, a connectedDevice foreground service keeps
the link and reconnects when the earbuds come back (also after reboot / app update).

## Build & install

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
adb logcat -s SonyBuds   # every frame in/out
```

Debug probe (adb only, guarded by the DUMP permission; refuses `f8 09` factory reset and `24` power):

```sh
adb shell am broadcast -a app.sonybuds.RAW -n app.sonybuds/.service.DebugReceiver --es hex f604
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

Protocol knowledge comes from reading Gadgetbridge (AGPL) as reference; no code is copied.
