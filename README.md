<h1><img src="docs/images/jukebox-icon.png" width="42" height="42" alt=""> jukebox-smk37</h1>

> [!IMPORTANT]
> **This is an independently maintained fork of [jukebox](https://github.com/dreaminganimal/jukebox) with M-VAVE SMK-37 support.**
> It is not the official jukebox and isn't maintained or supported by its author, [dreaminganimal](https://github.com/dreaminganimal).
> For the FM-1, the newest features and the official releases, use the original: **https://github.com/dreaminganimal/jukebox**.
> Please report problems with this fork [here](../../issues), not upstream.
>
> This fork is based on jukebox 1.9. The rest of this README is the original's, plus an [SMK-37](#smk-37) section.

![A blue-label record spinning in the jukebox cabinet](docs/images/jukebox-cabinet.gif)

jukebox is an Android app for quickly and easily switching between firmware on the **M-VAVE FM-1** over USB. It creates "records" of your most recent firmware state that are always saved before flashing another firmware. When you switch back, your previous record automatically reloads all your presets, songs, and projects from earlier.

## Safety First

- **Double-Check Everything.** Every step of the firmware process is verified twice.
- **Protect Against Bricking.** jukebox optionally installs m-bootloader, providing effortless recovery.
- **Own Your Backups.** Easily access, copy, and restore your backups on your own terms.
- **Preserve Your Changes.** Every record retains its complete backup history.

## Record Keeping

- **What’s in a record?** A record keeps the backup history for one firmware setup, including its presets, songs, and projects. You can keep separate records for different setups that use the same firmware.
- **How do I create a record?** Tap "+ new record" to choose firmware from the catalog or import an installer or a full FM-1 backup.
- **How do I back up or restore a record?** Tap the record marked "on device" to back it up without switching. To restore, tap another record for its latest backup or open its three-dot menu to choose an earlier one.
- **Where are my files?** Navigate to your library folder (default `Downloads/jukebox`). `records/` holds your device profiles and backups. `firmware/` holds installers you’ve downloaded or added yourself. Copy the whole library folder to take it with you.

<!-- An unmatched fragment keeps GitHub from opening these screenshots at full size. -->
<p align="center">
  <a href="#jukebox-screenshot-preview"><img src="docs/images/jukebox-records.png" width="220" alt="Records screen showing the active PERF-1 firmware and four saved records"></a>
  <a href="#jukebox-screenshot-preview"><img src="docs/images/jukebox-firmware-library.png" width="220" alt="Firmware library with search, filters, offline installers, and a favorite"></a>
  <a href="#jukebox-screenshot-preview"><img src="docs/images/jukebox-switching-records.png" width="220" alt="Switching records checklist showing the saved backup and live flashing progress"></a>
</p>

## Get Started

1. Get the APK from [Releases](../../releases).
2. On an Android 13 or newer phone with USB host and MIDI support, connect one FM-1 with a data-capable USB cable.
3. On first launch, approve access to `Downloads/jukebox` in Android’s folder picker.
4. Create a device profile, select its flash chip generation, and tap "+ new record" to browse the catalog or import a file.

On your first switch, jukebox saves the existing setup under the detected firmware name when available.

See the [jukebox manual](docs/manual.md) for backups, firmware browsing, and troubleshooting.

## SMK-37

jukebox also works with the **M-VAVE SMK-37** (Pro, Elite and MKE-P37), which has the FM-1's chip, and it works the same way: connect the keyboard, pick or create its profile, and switch between records. jukebox puts it in download mode itself; if its firmware doesn't respond, it asks you to switch it on while holding **SEQ REC** (needs m-bootloader). An SMK-37 already in download mode opens its profile too.

- **New records** come from the SMK-37 firmware lists (mutant.cloud and genkigenki), for the keyboard's own model. Packages are checked against the lists' SHA-256 and kept in `smk37/firmware/` for offline use.
- **Never touched.** The boot area (m-bootloader, so SEQ REC always works), the key calibration, pairings, factory sounds, m-bootloader's calibration copy and the Bluetooth address. Every write is read back and compared byte for byte.
- **Only its own records.** A record is restored only onto the SMK-37 it was saved from, so SMK-37 records can't be copied to another device.
- **The right board.** SMK-37 firmware only goes on an SMK-37, FM-1 firmware only on an FM-1. jukebox recognizes SMK-37 hardware even when it runs FM-1 firmware or carries the FM-1's flash part.

## Build from Source

Use JDK 17, Android SDK Platform 35, and Android SDK Build Tools 35.0.0.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

For the optional firmware fixture tests, run `python3 tools/test-fixtures.py fixtures` and set `JUKEBOX_FIXTURES` to that directory. The script fetches the published fixtures and checks their SHA-256 digests.

The SMK-37 tests use flash images and packages from outside the repository, and are skipped without them: `JUKEBOX_SMK37_DUMPS` (SMK-37 flash images, such as fm1-emu's after installing an Elite package, with `fm1/h1-fm1.bin` and `.fwsc` for the FM-1 side), `JUKEBOX_SMK37_PACKAGES` (SMK-37 `.fwsc` packages), `JUKEBOX_SMK37_ELITE` (the Elite packages the lists name) and `JUKEBOX_SMK37_CATALOG` (saved copies of the two lists).

## Credits

jukebox is by [dreaminganimal](https://github.com/dreaminganimal) ([original repository](https://github.com/dreaminganimal/jukebox)); this fork adds SMK-37 support. jukebox draws on Chris Johnson's FM-1 Backup & Restore, ekim-pl's Android FM-1 Flasher, Julius Vitkauskas's M-Flasher and m-bootloader, and The Firmware Hub's catalog. The [third-party notices](notices/) identify the upstream revisions and license texts.
