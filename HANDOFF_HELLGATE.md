# Dmc.Hellgate: handoff for the next chat

Owner: tara44x-code (talks in Iraqi Arabic, plays on a REDMAGIC Astra tablet: Snapdragon 8 Elite /
Adreno 830, Android 16, model NP05J, landscape). The owner cannot build locally: every change goes
through GitHub Actions, and the APK is downloaded from the release.

**What the owner expects:** check and test everything before delivering ("ادقق في كل برنامج قبل ما
اتسلمه"). Be honest about what was only tested on the host and not on the device. Reply in Iraqi
Arabic, short and clear.

## Project
- Repo: `tara44x-code/Dmc.Hellgate`, a fork of the MIT project `sindufha/DMC-Android` (static
  recompilation of DmC: Devil May Cry PC to Android). Never distribute game files. The owner uses
  their own legally owned copy of the game.
- Engine: the prebuilt `libDmCRecomp.so` from the upstream release APK v0.7.11 (BuildId
  `21433a7f1cddfb66782f8ce786d24975b2041942`). It is NOT rebuilt from source.
- CI: `.github/workflows/build-apk.yml` downloads the upstream APK, checks its SHA-256, takes the
  engine libs, builds with `-PhellgatePrebuilt`, and republishes the release tag `latest`:
  - https://github.com/tara44x-code/Dmc.Hellgate/releases/download/latest/Dmc.Hellgate.apk
  - plus `version.json` (read by the in-app update check) and `.sha256`
- To publish a version: bump `versionCode` / `versionName` (`0.7.11-hellgate.N`) in
  `android/app/build.gradle`, push to main, wait for CI, download the APK, verify it, then send it.
- Signing: `android/hellgate.keystore` (password `hellgate`), committed on purpose.
- Current version: **0.7.11-hellgate.28** (versionCode 73).

## Launcher (Java, `android/app/src/main/java/org/dmcrecomp/port/`)
- `LauncherActivity`: landscape tablet launcher, pages in Arabic and English, looping theme video
  (`res/raw/hellgate_theme.mp4`), button sounds, neon UI, a round icon without background.
- In game:
  - FPS / temperature pill and auto thermal step-down.
  - ⚡ trainer button, 📷 screenshot button, 🐢 slow-motion button (optional).
  - With a controller connected, all on-screen overlays hide; L3+R3 opens the trainer.
- Exit: Back asks for confirmation; exiting kills the process cleanly (avoids teardown crashes).
- Start-up video: `res/raw/hellgate_splash.mp4` (the owner's own video). It plays from the Start
  press over a black cover (`splashCover`) until the game is playable, replacing the Unreal splash
  picture. Option: `chkSplashVideo`.
- Graphics:
  - FPS caps 30 / 60 / 90 / 120 / uncapped; high refresh rate; ADPF hints (`PerfHints.java`).
  - Advanced graphics: render resolution 540–1080, shadows, textures, anisotropic filtering, post
    effects, cloth. Implemented through `ConfigGenerator.sExtraSystem` / `sExtraEngine`.
  - Screen mode: full screen, 16:9, or 4:3 (`applyScreenMode`).
- Touch HUD (`TouchGamepadOverlayView`):
  - Size, opacity and haptics; styles original / neon / hex / minimal.
  - Per-button layout editor (drag + bigger / smaller / reset / save; prefs key `hud_custom_layout`).
  - Gyroscope camera: sensitivity 0.2–3.0x, invert X / Y; a finger on the camera area has priority.
- Z order: in-game buttons and the trainer are pinned above the HUD with `setTranslationZ`. Never use
  `bringToFront()`: it reorders children for good and made the HUD swallow the ⚡ / 📷 taps.
- Diagnostics:
  - `CrashReport` (tombstone decoding plus the engine log tail).
  - `SaveBackup`, `UpdateChecker`.

## Native trainer (`android/app/src/main/cpp/trainer/` → `libhellgate_trainer.so`)
- `trainer.c`:
  - Finds the 3 GB guest arena from the PE header at guest 0x400000.
  - Reads and writes through `/proc/self/mem`, then `process_vm_readv` / `writev` (the owner's device
    blocks `/proc/self/mem`), then guarded direct access.
  - The whole exe image is excluded from manual searches and writes. Writing exe globals once caused
    a `DMC_EDITOR_TRAP` crash.
- `stack_hook.c`:
  - Patches the GOT entry of `pthread_attr_setstacksize` so engine threads get 1 GB stacks (fixes the
    stack-overflow crashes).
  - Captures the engine's `__android_log_print` into `filesDir/hellgate_engine.log`.
- `ue3.c`: reads Unreal Engine 3 objects by name.
  - Table addresses: GNames 0x02B0DC18 / 0x02B0DC1C, GObjObjects 0x02B0DC48 / 0x02B0DC4C.
  - Header layout (calibrated at run time): name@0x28, outer@0x24, class@0x30, super@0x44,
    `UProperty.Offset`@0x64 (taken from the Outer / Name / Class properties of class Object).
  - Rules re-applied every 100 ms. Targets: PAWN, CONTROLLER, PRI, WORLD, ENEMIES (only Pawns whose
    outer is a Level), SEARCH (`@ClassPattern@PropPattern`), RAW. Modes: SET, KEEP_MAX, CLAMP_MAX.
  - Name patterns: `A|B|!C` with `*` wildcards.
  - "فحص المحرك" report: player objects, matching properties of all objects, plus the movie log lines.
- `engine_patch.c`: after the skipped intro logos, clears the engine's skip-from-memory-Bink flag at
  `libDmCRecomp` + 0x11da9be8, only if the BuildId matches. It did not fix the orange box (see open
  issues).

## Smart cheats (`TrainerPanel.java`): engine names found in reports
| Cheat | Status | Engine target |
|---|---|---|
| ❤️ Infinite health | ✅ confirmed working by the owner | Dante = `DVPawn_Dante`: `NTPawn.m_Health` / `m_MaxHealth` (floats); enemies use `m_fCurrentHealth` / `m_TotalHealth` |
| 😈 Devil Trigger never runs out | — | `DVTriggerComponent.m_CurrentTriggerPoints` ← `m_MaxTriggerPoints` (1800) |
| 💥 High damage ×10 | ✅ the owner prefers it | `DVCombat_BehaviourDante.m_StyleDamageDealtMultiplier` = 10 |
| ⭐ 99 skill points | — | `DVGamerProfile.m_iUnspentUpgradePoints` |
| ⚡ Dante 1.5× faster | — | Pawn `CustomTimeDilation` |
| 🏆 SSS style always | guessed, may not be found | `DVStyleSystem` `*StylePoints*`; maximum is 3280 (`DVStyleSystemParam.m_fMaximumNumberOfStylePoints`) |
| 🐢 Slow motion | — | `WorldInfo.TimeDilation` = 0.5 |

- Removed at the owner's request: Red Orbs 999,999 and one-hit kill. Do not bring them back unless
  asked.
- Vergil (Vergil's Downfall): the player is found through `Controller.Pawn`, then a Pawn whose
  `Controller` points back, then `DVPawn_Dante` / `DVPawn_Vergil`. Not yet tested on Vergil.
- Manual value search stays hidden behind "🔧 البحث اليدوي (للمتقدمين)".

## Open issues
- Orange box in the Upgrades screen where the move-preview video should play.
  - Log: `DevilShopMovies_SF` loads. Re-allowing in-memory Bink movies did not help.
  - Likely Scaleform video, which the upstream engine does not support. Not fixable from the app.
- The owner declined to run or merge third-party Windows trainers (FLiNG and others): closed source,
  cannot be verified, cannot be redistributed. Everything is done through the engine's own names.

## How errors reach you (the owner sends them)
1. **Crash report**: after a crash, the launcher shows the report (signal, threads, engine log). The
   owner copies it and sends it.
2. **"🧪 فحص المحرك"**: in the trainer, run in the middle of a level. Shows calibration, player
   objects, all matching properties, and the movie log lines. Use it to find engine names for a new
   cheat.
3. **Screenshots**: the in-game 📷 button, or the device's own screenshot.

## Workflow that worked
Change the code, then test on the host with synthetic tests (the trainer's fake arena; the fake UE3
engine with DmC names), then type-check Java (`javac`, ignore missing Android classes), then bump the
version, push, wait for CI, download and verify the APK (version, SHA-256, classes / strings / libs
present), then send it to the owner with a short Arabic note of what was tested and what was not.
