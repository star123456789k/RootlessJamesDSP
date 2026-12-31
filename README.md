# RootlessJamesDSP (Anti-Stutter & PAE Fork)

**English** | [한국어](README.ko.md)

[![GitHub release](https://img.shields.io/github/v/release/star123456789k/RootlessJamesDSP?include_prereleases&label=latest%20release)](https://github.com/star123456789k/RootlessJamesDSP/releases)
[![Build](https://img.shields.io/github/actions/workflow/status/star123456789k/RootlessJamesDSP/build.yml?branch=master)](https://github.com/star123456789k/RootlessJamesDSP/actions/workflows/build.yml)
[![License](https://img.shields.io/github/license/star123456789k/RootlessJamesDSP)](LICENSE)

A personal fork of [evoeram/Loundess-PEQ-RootlessJamesDSP](https://github.com/evoeram/Loundess-PEQ-RootlessJamesDSP) (based on [timschneeb/RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP)), focused on **anti-stutter Rootless playback**, **Unified Auto-Preamp**, **Dual-Bus 8ch PAE (LiveProg → Convolver)**, and **Korean UX polish**.

---

## Fork Changes

### 1. Anti-Stutter Rootless Audio Pipeline
- 2-thread direct ring buffer (`DirectAudioRingBuffer`) with zero-copy JNI DSP (`processFloatDirect`)
- Forced `THREAD_PRIORITY_URGENT_AUDIO`, ADPF hint sessions, AudioTrack pre-fill, and 4× AudioRecord buffer headroom
- CMake `-O3 -ftree-vectorize` and ARM NEON optimization (removed `-Ofast` so `isfinite` guards remain active)
- Bluetooth sample-rate lock, silence-gated `WAKE_LOCK`, TPDF-dithered PCM16 output
- Android 14+ default-display capture lock (`createConfigForDefaultDisplay()`) to avoid muting other apps
- Device profile allowlist standby (does not hold `MediaProjection` when no selected profile is active)

### 2. Limiter Removal & Unified Auto-Preamp
- Removed core limiter (`JLimiter`) and replaced the top output card with a unified preamp slider
- Audible-band (`20 Hz – 16 kHz`) combined BRIR + PEQ/Squig FFT headroom calculation with safe baseline & red clipping warning (tap to restore)
- Preserves manually lowered preamp when switching or disabling convolver IRs (only lowers automatically when a new margin is stricter)
- Added **IR loudness attenuation analysis** (IEC 61672 A-weighted pink-noise integration) with persistent per-file cache and tap-to-reanalyze in the Convolver card

### 3. Convolver & LiveProg (`Dual-Bus 8ch PAE`)
- Added **`LiveProg → Convolver`** ordering toggle (Level 1) and **4-bus EEL2 (`spl0..spl3`) + 8ch Dual True-Stereo Convolver** (Level 2)
- Verified `usesAuxBus` symbol-table detection, pre-Primary fallback copy for 8ch dual-bus, and bundled `pae_dual_bus_starter.eel` preset
- Per-sample-rate IR assignment up to **384 kHz**, PAE pairing status indicator, and hardened C/JNI initialization (`next_pow_2`, `pthread_once` global tables, stack OOB/leak fixes, `LoadedLiveprogKey` cache, mutex-protected stdout)
- Optimized Convolver, LiveProg (EEL2/STFT), and audio pipeline performance & thread safety
- Vendored `app/src/main/cpp/libjamesdsp` directly into this repository (removed external submodule dependency)

### 4. UI, App Filtering & Docs
- Pinned 4 primary DSP cards (`Output Control`, `PEQ`, `Convolver`, `LiveProg`) with collapsible `More effects`
- Fully separated **`Skip these apps`** and **`Only these apps`** lists (Room DB v2 migration `allowed_apps`, independent observers, separate backup/restore)
- Multi-select app picker, offset-aware slider steps (`BigDecimal`), and LiveProg compile error snackbars
- Android 12+ splash theme, Android 15 onboarding edge-to-edge insets, built-in Quick Guide (`?`), updated About/Releases links, and Korean translations

---

## Download

- **[Latest Releases (`arm64-v8a` APK)](https://github.com/star123456789k/RootlessJamesDSP/releases)**

> Uses a different signing key from Google Play / F-Droid builds. Uninstall the original app before installing if there is a signature conflict.

---

## Credits & License

- **Upstream:** [timschneeb/RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP) · [evoeram/Loundess-PEQ-RootlessJamesDSP](https://github.com/evoeram/Loundess-PEQ-RootlessJamesDSP) · [james34602/JamesDSPManager](https://github.com/james34602/JamesDSPManager)
- **License:** [GNU General Public License v3](LICENSE)
