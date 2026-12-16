# jukebox manual

jukebox switches firmware on the M-VAVE FM-1 over USB. A **record** is a saved firmware setup with its own backup history, including presets, songs, and projects stored on the FM-1.

## Connect your FM-1

- Install the APK from [Releases](https://github.com/dreaminganimal/jukebox/releases). Use Android 13 or newer and a data-capable USB cable. Your phone or tablet needs USB host and MIDI support.
- On first launch, tap **proceed**, then **Use this folder → Allow**. If Android opens somewhere else, select **Downloads → jukebox**.
- Connect one FM-1. Select its profile or tap **+ new device** and choose its name, chip generation, and icon.
- On the first transfer, jukebox checks the flash chip and pairs the profile with the physical unit. If you selected the wrong profile, choose the correct one before continuing.

## Create, back up, or switch records

- **Create a record.** Tap **+ new record**, pick a firmware, and tap **create record**. For an older installer, choose it under **previous versions**. Name the record and tap **create and load**. The first switch also saves the setup already on your FM-1.
- **Back up the current record.** Tap the record marked “on device”, then **proceed**. Jukebox saves a verified backup and restarts into the same firmware.
- **Switch to another record.** Tap it, then **proceed** to load its latest backup. To restore an earlier state, use **⋯ → backup history**, pick a dated backup, and tap **proceed**.
- **Choose where a backup goes.** If jukebox finds one matching record, it uses it. If several match, pick one or tap **+ new record**. If none match, name a new record for the backup. The original operation continues after the backup is saved.
- **Duplicate a record.** Tap **⋯ → duplicate** and name the copy. This copies its saved backups and artwork. The firmware on your FM-1 stays as it is.
- **Copy a record to another device.** Tap **⋯ → copy to device**, then select the destination profile by name and icon. Jukebox copies the artwork and full backup history. It adds a number if the name is already taken. To use the copy, connect the destination FM-1, select its profile, and load the record.
- **Update the current firmware.** On the active record, tap **⋯ → update firmware**. Tap **update** for the newest version, or select an older version under **previous versions** to start. Jukebox requires a compatible storage layout and preserves the saved data area. The firmware determines how it reads that data. Your outgoing backup is still available if you want to go back.
- **Import a file.** Tap **+ new record → from file**. Choose a `.fwsc` installer or a full 1 MiB `.bin` backup. You can import a backup from another FM-1 without its JSON sidecar. The selected device still gets backed up and checked before writing.

## Browse the firmware library

- With the FM-1 unplugged, tap **firmware library** to browse. To install a version, connect your FM-1, select its profile, and open **+ new record**.
- Use **search firmware** or **filter**. Pick one category and optionally turn on **offline** or **favorites**. Tap the star on a firmware page to favorite the whole project.
- Tap **refresh list** to check for Hub updates and scan your firmware folder for installers you added yourself. Firmware descriptions and categories are available from the saved catalog offline.
- **Download for offline use.** With the FM-1 unplugged, open **firmware library** and choose a firmware. Tap **download** for the version shown, or open **previous versions** and tap a button like **download 1.2.1**. Jukebox saves the installer and any required companion files in the firmware folder. The saved version is marked “offline”.
- A library row marked “offline” has at least one version ready to install offline. Check the label beside the version or open **previous versions** to see which one.
- To remove an installer, tap **delete offline**, choose the version, and tap **proceed**. This removes its local installer files and leaves records and backups intact.

## Follow a transfer

- A checkmark means a step is complete. The arrow and bright text show what’s happening now.
- Jukebox reads and verifies the outgoing flash backup before it writes new firmware. Some installers then use USB MIDI to load extra components before final verification.
- Keep the FM-1 powered and connected through verification and reconnect. Android may ask for USB access again when the FM-1 changes USB modes.
- The checklist stays visible while jukebox waits for the FM-1 to reconnect. If the wait times out, reconnect the FM-1 and choose its profile.

<p align="center">
  <a href="#jukebox-progress-preview"><img src="images/jukebox-switching-records.png" width="220" alt="Switching records with the outgoing backup saved and loading and verification in progress"></a>
</p>

## Troubleshoot a connection or transfer

- **Manual download mode.** If prompted, turn off the FM-1. With m-bootloader installed, hold **REC** while powering it back on, then tap **proceed**. Tap **cancel** if you can’t enter download mode. You can also connect an FM-1 that’s already in download mode and choose its profile.
- **Install m-bootloader.** Connect the FM-1 and select its profile, then choose **settings → install m-bootloader → proceed**. Jukebox saves a verified backup, installs m-bootloader 2.4 on eligible stock units, and restarts into the current firmware. If offered during a switch, **ignore** skips it once and **ignore always** suppresses future offers for that unit.
- **After a failure.** Open **settings → error log → copy** to get the latest error for a [GitHub issue](https://github.com/dreaminganimal/jukebox/issues). If the FM-1 can start, reconnect and select its profile. If it can’t, use its supported recovery route with your verified backup. Jukebox keeps any outgoing backup it verified before the failure.

## Move or recover your library

- Copy the entire library folder, normally `Downloads/jukebox`. On another phone or after reinstalling, grant access to that folder or select it in **settings → choose folder**. Choosing a different folder leaves your old library where it is.
- `firmware/` holds installers and any companion files. `records/` holds a folder for each device, then a folder for each record. Keep the profile and record JSON files so jukebox can recover the device binding, record identity, and artwork.
- Each timestamped `.bin` holds the full flash image. Keep it with its matching `.json`, which includes the checksum and device information used to verify the backup. Byte-identical consecutive backups in the same record keep the newest timestamp.
- To move a record between libraries, copy its whole folder, including `record.json`. Within one library, use **copy to device** to transfer a record between profiles. If you only have a BIN file, import it through **+ new record → from file**.

## SMK-37

- An SMK-37 (Pro, Elite or MKE-P37) works like an FM-1: connect it, select its profile or tap **+ new profile**, and use its records. There's no chip to choose: jukebox checks it on the first transfer and pairs the profile with the keyboard.
- **+ new record** lists SMK-37 firmware for the keyboard's model from mutant.cloud and genkigenki. Pick one, tap **create record**, and name it. The current setup is saved first, then the firmware is installed. Settings and presets carry over.
- If the SMK-37 doesn't enter download mode by itself, switch it off, then on while holding **SEQ REC** (needs m-bootloader), and tap **proceed**.
- jukebox knows an SMK-37 by its calibration record at `0xC1224`, m-bootloader's calibration copy at `0xFF000`, an SMK-37 m-bootloader, its own flash part `EB 60 14`, or SMK-37 firmware. The flash part alone never decides: SMK-37s also use the FM-1's parts.
- A write never changes the boot head (`0x0000-0x4000`), BTIF and USRTRIM (`0xC0000-0xC2000`), USR (`0xF4000-0xFE000`) or the last sectors (`0xFE000-0x100000`). An install writes the app area (`0x4000-0x9D000`) from a package for the keyboard's model. A restore writes everything else from that same unit's own save, so SMK-37 records can't be copied to another device. Before writing, jukebox checks that the flash still matches what it read, then reads back every sector and the whole chip.

## Technical notes

- Jukebox checks the physical UID and flash layout before a write. It compares two flash reads, verifies the saved backup, and reads the written image back. Firmware switches and restores preserve the bootloader and factory sector. A standalone m-bootloader install is a separate confirmed operation.
- Full flash BINs and JSON sidecars are designed for M-Flasher interoperability. Use the supported recovery procedure for the tool and FM-1 you’re working with.
- For build instructions and upstream credits, see the [README](../README.md#build-from-source) and [third-party notices](../notices/).
