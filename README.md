# Live LP Flasher

Modern ColorOS-styled Android root utility for **live flashing** and **backing up** dynamic logical partitions inside `super` while booted in the OS.

## Features
- **Live Logical Partition Flashing (`A/B` & `A-Only`):**
  - Pick any raw `.img` via Android's native File Manager (`ACTION_OPEN_DOCUMENT`), with automatic filename-to-partition matching.
  - Queries both LP metadata (`super`) and active kernel `dmctl` linear tables so it **never** overwrites any currently mounted or allocated sector.
  - Rejects sparse images (`0xED26FF3A`), unaligned sizes, or oversized images before touching `super`.
  - Automatically saves a 1 MiB LP header backup before writing, verifies byte-for-byte SHA-256 readback on `/dev/block/by-name/super` before updating metadata, updates all primary/backup LP slots, and verifies with `lpdump`.
- **Partition & Full `super.img` Backup:**
  - Dump any individual logical partition (`.img`) directly from `super` (supports multi-extent partitions) with free-space check and SHA-256 verification.
  - Dump full `super.img` to `/storage/emulated/0/LiveFlasher_Backups/`.
- **Adaptive ColorOS UI:**
  - Light & AMOLED Dark themes, adaptive launcher icon, mobile portrait layout, and two-column tablet/landscape layout (`w700dp`).

## Requirements
- Android 10+ (`minSdk 29`) with Dynamic Partitions (`super`)
- Root access (KernelSU / Magisk / APatch)
- Raw (unsparsed) `.img` files for flashing

## Build
```bash
bash build.sh
```
Outputs `LiveLPFlasher.apk`.
