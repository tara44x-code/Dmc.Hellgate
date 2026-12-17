# Dmc.Hellgate

A fork of [DMC-Android](https://github.com/sindufha/DMC-Android) (MIT) by Sinn, tuned for landscape gaming tablets such as the REDMAGIC Astra (Snapdragon 8 Elite / Adreno 830). The recompiled game code and all engine work are upstream's; this fork changes the launcher and adds a trainer. You still need your own legally purchased PC copy of the game.

## Download

**https://github.com/tara44x-code/Dmc.Hellgate/releases/download/latest/Dmc.Hellgate.apk**

Every push to `main` rebuilds it on GitHub (`.github/workflows/build-apk.yml`): the engine libraries come from the upstream v0.7.11 release APK (SHA-256 checked, packaged bit-exact) and this repo adds the launcher, theme, sounds and the trainer library. The link above always points at the newest build. Builds are signed with `android/hellgate.keystore`, so a new build installs over an older one. Keep this repository private.

## What changed

| Area | Change | Files |
|---|---|---|
| Launcher | Landscape layout: neon menu on the left, settings pages in a glass panel | `res/layout/activity_launcher.xml`, `LauncherActivity.java`, `res/drawable/bg_neon_*.xml` |
| Theme | Animated background that loops forever, silent, center-cropped for 16:10 | `LoopingVideoView.java`, `res/raw/hellgate_theme.mp4` |
| Sounds | Click / focus / back sounds on every control, can be turned off in Controls | `UiSfx.java`, `res/raw/ui_*.wav` |
| Tablet tuning | One tap picks the preset by chip: 8 Elite / 8 Gen 3 → High 1080p 60 FPS, 8 Gen 2 → Balanced 900p, others → 720p + Performance Boost | `LauncherActivity.applyTabletTuning()` |
| Trainer | In-game ⚡ button opens a panel: value search (exact, unknown, increased, decreased, changed, unchanged), set once, or lock a value | `TrainerPanel.java`, `cpp/trainer/` (own library, finds the game memory at runtime) |
| App id | `org.dmcrecomp.hellgate`, version `0.7.11-hellgate.1`, so it installs next to the original | `app/build.gradle` |

## Trainer: how it works

The game keeps its data in one 32-bit memory arena. The trainer does not ship any game addresses. You find a value the way a memory editor does:

1. Note a number you can see, for example 1,250 Red Orbs. Pick **Integer**, type `1250`, press **New scan**.
2. Pick up more orbs, type the new number, press **= value**. Repeat until one result is left.
3. Press **Link** on the result and choose **Red Orbs**, then switch it on.

For health or Devil Trigger (no number on screen): pick **Decimal**, press **Unknown value**, take a hit, press **Decreased**, repeat a few times, then link and switch on while full.

Addresses change every time the game starts, so links are cleared when you return to the launcher.

Safety: only memory that `/proc/self/maps` reports as readable and writable inside the guest arena is touched, and reads/writes go through `/proc/self/mem`, so a stale address fails instead of crashing.

## Build

Same as upstream (see `README.md`): generate the recompiled C from your own game folder with `tools/regen_recomp.py`, then `gradle -p android assembleDebug`. The new native files are already in `android/app/src/main/cpp/CMakeLists.txt`.

## Checked before delivery / not yet checked

Checked:
- `trainer.c` builds with `-Wall -Wextra -Werror` under GCC and Clang, and passes a host test: exact and unknown scans, narrowing, writes, refusing writes outside rw memory, value locks.
- New Java classes type-check against Android API stubs; every Java file in the package parses.
- All layout ids and strings used in code exist; all XML parses.

- The GitHub build compiles everything with the real Android SDK/NDK, and checks that the engine, DXVK and Turnip libraries are identical to upstream and that the trainer library is packaged.

Not checked yet:
- Running the APK on a device (needs the tablet and the game files).
