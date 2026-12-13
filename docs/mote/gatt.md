# Mote Memo Sync — GATT service spec (DRAFT v0.7, 2026-12-13)

Status: **draft**; v0.2 folds in the firmware session's review and the owner's decisions; v0.3 adds the boot
counter (Q6); v0.4 matches the first firmware implementation (Mote `xiao/bring-up`, board 1); v0.5 adds the implemented sync window; v0.6 shortens a motion wake with no memos waiting to about 7 s (firmware 51ac154). All 2026-12-12. v0.7 (2026-12-13): two centrals at once and who owns sync (§3.2). Lives in the app
fork at `docs/mote/gatt.md`.
Firmware side: nRF52840 (XIAO bring-up, NCS v3.4.3 / Zephyr 4.4) now, the custom board later.
App side: fork of `coredevices/mobileapp` (Kotlin Multiplatform, BLE through Kable).

Goal: the phone lists the memos on the device, copies each one byte-for-byte, checks it, then tells the device to
delete it. The transfer does not know or care about the codec: it moves the `.mt` file as it is on flash.

## 1. Memo file (what is transferred)

One LittleFS file per memo, `/lfs/mNNNNN.mt`. **Memo id** = `NNNNN` (u32, 1..99999, increasing).

Header, little-endian (matches `struct memo_hdr` in `firmware/xiao_bringup/src/main.c`, firmware commit 788be2d).
Version 2 is 40 bytes; version 1 files (32 bytes, no `start_unix_s` or `boot_count`) can still be on a device and must
be read too.

| Off | Type | Field | Notes |
|---|---|---|---|
| 0 | u32 | magic | `0x45544F4D` ("MOTE" in file order) |
| 4 | u8 | version | 2 (1 = older 32-byte header) |
| 5 | u8 | codec | 0 = PCM16 LE mono; 1 = Opus (16 kHz mono, 20 ms frames) |
| 6 | u16 | hdr_size | 40. Readers skip `hdr_size` bytes, so the header can grow |
| 8 | u32 | rate | 16000 |
| 12 | u32 | samples | 0 = cut short by power loss: derive from file size (PCM) or from the packet count (Opus, §1.1) |
| 16 | u32 | dropped | samples lost to a full RAM ring |
| 20 | u32 | start_uptime_ms | uptime at record start (resets on every wake from System OFF, which is a reset) |
| 24 | u32 | pre_skip | Opus: encoder lookahead, in samples at `rate`, to drop from the start of the decoder output. 0 for PCM |
| 28 | u32 | bitrate | Opus: target bitrate in bit/s (16000). 0 for PCM |
| 32 | u32 | start_unix_s | wall time at record start, UTC seconds; 0 = time unknown (§4, SET_TIME). Version 2 only |
| 36 | u32 | boot_count | device boot number when recording started; counted up once per boot (kept in a small LittleFS file). Version 2 only |

### 1.1 Audio data

Audio starts at offset `hdr_size`.

- **PCM16 (codec 0)**: raw 16-bit little-endian mono samples.
- **Opus (codec 1)**: a sequence of `[u16 LE length][packet]`, one packet per 20 ms frame (320 samples at 16 kHz).
  Encoder: SILK only (`OPUS_APPLICATION_RESTRICTED_SILK`), complexity 0, VBR, target 16 kbps. Measured speech runs
  about 12.6–13.7 kbps, so a 5-minute memo is about 470–510 KB.
- When `samples = 0`: PCM → `(file_size − hdr_size) / 2`; Opus → `packets × 320 − pre_skip`. A last packet cut short
  by power loss (fewer bytes left than its length) is dropped.

The phone decodes Opus to 16 kHz PCM16 mono, drops `pre_skip` samples at the start, and hands the result to the
app's existing recording pipeline.

## 2. Advertising

- Name `Mote-XXXX` (last 2 bytes of the BT address), currently `Mote-XIAO`.
- The 128-bit **service UUID is in the advertising data** and the **name in the scan response**, so the app can scan
  with a service filter (iOS background scanning only matches on service UUIDs),
  the same way the app finds Index 01 rings today (`RealScanning.kt` filters on a service UUID).
- Optional manufacturer data later (pending-memo count, so the phone only connects when there is something to sync).

### 2.1 Sync window (when the device can be reached)

The device sleeps in System OFF with BLE off and wakes on motion or the button (a wake is a reset), so it can only
sync while awake:

As implemented (firmware, board 1; Mote `xiao/bring-up` 51ac154):

| Event | Device stays awake for |
|---|---|
| Boot (every wake) with memos waiting | sync window, **120 s** |
| Boot by a motion wake with no memos waiting | **about 7 s** (covers the wrist-raise detector's 5 s) |
| Any other boot (power-on, reset, flash) with no memos | idle, **30 s** |
| A recording ends | the sync window again (120 s from then) |
| Phone disconnects and no memos are left | **5 s**, then sleeps |

- Recording, a running FETCH, or any connected phone holds the device awake past the deadline. If a wrist raise
  starts a memo during a 7 s motion wake, the recording holds the board awake and the 120 s window follows it.
- Why the 7 s row: the wake threshold is 250 mg so a normal wrist raise wakes the board (owner, 2026-12-12; no
  button). That also wakes it on everyday movement, about 3 times in 20 s, so a false wake must be short.
- Effect on the phone: false wakes rarely lead to a sync (an empty one at most), so there are fewer chances to
  SET_TIME. A memo recorded in a wake that no phone has reached yet carries no `start_unix_s` and is dated
  approximately unless the phone reaches the board later in that same wake (boot_count and uptime still match).
- At the deadline it enters System OFF (BLE off; the next wake is a reset, `boot_count` goes up). If it is moving at
  that moment it retries 10 s later.
- Advertising interval 100–150 ms.
- Bring-up only: in the default `auto` mode the device never sleeps while USB power is present.
- Battery cost for R7: advertising at 100–150 ms intervals costs tens of µA while the window is open. Count it in the
  daily budget (15 min recording + ~5 min sync).
- The phone must therefore scan continuously in the background (as the app already does for Index 01) and connect as
  soon as it sees the device.
- The phone keeps the link only while it has work: once LIST comes back empty (after the last DELETE) it disconnects
  promptly so the device can sleep 5 s later. It must expect the device to disappear when the window ends, mid-scan
  or between commands, and treat that as normal (resume next time; a half-fetched memo is still on the device).

## 3. Service and characteristics

Base UUID: `5524xxxx-7E06-4F22-AFA2-15F596B12BBB` (random, generated 2026-12-12).

| Name | UUID | Properties | Max size |
|---|---|---|---|
| Mote Memo Service | `55240001-7E06-4F22-AFA2-15F596B12BBB` | primary service | |
| Control Point | `55240002-7E06-4F22-AFA2-15F596B12BBB` | Write, Write Without Response, Indicate | MTU − 3 |
| Data | `55240003-7E06-4F22-AFA2-15F596B12BBB` | Notify | MTU − 3 |
| Status | `55240004-7E06-4F22-AFA2-15F596B12BBB` | Read, Notify | 20 |

Also expose the standard **Battery Service (0x180F)** and **Device Information Service (0x180A)** (Zephyr has both
ready-made; phones show BAS natively). Status repeats the battery so the app needs one read.

All multi-byte fields little-endian. The phone must enable Control Point indications and Data notifications before
the first command.

### 3.1 Link setup (device side)

- Request ATT MTU 247 and data length 251 (one notification = one LL packet), 2M PHY, connection interval
  15–30 ms during sync; fall back to a slow interval (e.g. 100–200 ms) when idle.
- **The primary phone is an iPhone.** iOS chooses the MTU itself (the app cannot request one; commonly 185, more on
  some models and iOS versions, unverified per model), so the device must size everything from the *negotiated* MTU
  and report it in GET_INFO `max_data_payload`, never assume 247. **No indication or notification is ever longer
  than negotiated MTU − 3.** Apple's accessory guidelines want connection intervals of at least 15 ms, and the iPhone
  may refuse a parameter request, so the firmware must work with whatever interval it gets.
- Security (decided, Q3): during bring-up the characteristics are open. From the first release they require an
  encrypted link: bonding with LE Secure Connections, Just Works (no display, no keyboard).

### 3.2 Two centrals at once

The device accepts two connections at once (the phone plus a PC debug console) and keeps advertising while a slot
is free.

- **Sync belongs to the first central that writes the Control Point**, until that central disconnects. Status
  notifications go to every subscribed central.
- A Control Point write from a central that does not own sync fails with **ATT error 0xFE** (procedure already in
  progress), and no indication is sent. In practice this only happens while the PC dashboard's sync panel is syncing.
  The phone treats it as "busy, retry later": the app ends the pass as failed, disconnects, and auto-sync tries
  again on its next pass.
- The device also exposes the Nordic UART Service (`6E400001-B5A3-F393-E0A9-E50E24DCCA9E`) for a debug shell. The
  app ignores it.

Tested on board 1 (firmware `xiao/bring-up`): an iPhone running build 2 connected as the second central and synced
a memo while the PC console stayed connected.

## 4. Control Point

Phone writes a **command**; the device answers with exactly one **response indication** (indications are acked by
the phone's stack, so responses cannot be lost). Commands are queued on the device (6 deep) and run one at a time
in order; a command written during a FETCH runs after the FETCH ends. If the queue is full the write fails with ATT
error 0x09 (Prepare Queue Full). Two commands bypass the queue: CREDIT (Write Without Response, never answered) and
ABORT during a FETCH (answered at once, below).

Command: `u8 opcode, params…`
Response: `u8 0x80, u8 opcode (echoed), u8 status, payload…`

Status codes: `0x00 OK`, `0x01 UNKNOWN_OP`, `0x02 BAD_PARAM`, `0x03 NOT_FOUND`, `0x04 BUSY` (a command is running,
or FETCH/DELETE while recording), `0x05 FS_ERROR`, `0x06 NO_TRANSFER`, `0x07 ABORTED_BY_RECORDING`.

While recording, GET_INFO, LIST, SET_TIME and Status reads work; FETCH and DELETE return `BUSY`.

| Op | Name | Params | Response payload |
|---|---|---|---|
| 0x01 | GET_INFO | — | `u8 proto_ver (1), u16 max_data_payload, u16 memo_count, u32 flash_used_bytes, u32 flash_free_bytes, u32 fw_version` |
| 0x02 | LIST | `u32 after_id` (0 = from the start) | `u8 n, u8 more, n × entry` |
| 0x03 | FETCH | `u32 id, u32 offset, u16 credits` | `u32 file_size, u32 crc32` — then data flows (§5) |
| 0x04 | CREDIT | `u16 credits` | **no response** (Write Without Response) |
| 0x05 | ABORT | — | — (stops the running FETCH: `0x80 0x05 OK`, and no FETCH done indication; with no FETCH running: `NO_TRANSFER`. Every ABORT gets exactly one answer: one that arrives as the FETCH completes gets the FETCH done indication first, then `NO_TRANSFER`) |
| 0x06 | DELETE | `u32 id` | — |
| 0x07 | SET_TIME | `u64 unix_ms` | — |

**LIST entry** (48 bytes): `u32 id, u32 file_size, 40 header bytes` (the file's header as on flash; a version 1
file's 32-byte header is followed by 8 zero bytes). The device puts as many entries in one response as fit in
`MTU − 3 − 5` bytes: 3 at MTU 185 (177 B), 4 at MTU 247 (236 B). The phone repeats `LIST(after_id = last id seen)` while `more = 1`.
A memo being recorded is **not** listed.

**FETCH**: `crc32` is CRC-32/ISO-HDLC (zlib `crc32`, poly 0x04C11DB7 reflected, init/xorout 0xFFFFFFFF) over the
whole file, header included. Computing it costs one extra read of the file before streaming (a ~500 KB memo from
QSPI flash is well under a second). `offset > 0` resumes an interrupted transfer; the CRC still covers the whole file.

**Recording wins** (decided, Q4): if recording starts during a FETCH, the device stops the transfer at once and sends
`0x80, 0x03, ABORTED_BY_RECORDING`. The phone resumes with `FETCH(id, last good offset)` once recording ends
(Status notification).

**DELETE** (decided, Q5) only after the phone has verified the CRC **and** saved the file. Deleting an id that is not
there returns `NOT_FOUND` (phone treats it as already deleted).

**SET_TIME** (decided, Q1): the phone sends it on every connection. Until its next reset the device knows wall time
and writes `start_unix_s` into each new memo's header; otherwise it writes 0. Because a wake from System OFF is a
reset, a memo recorded right after a wake usually has `start_unix_s = 0`; see §7 for how the phone dates those.

## 5. Data notifications and flow control

Each notification: `u32 offset, bytes…` (offset of the first byte in the file). Payload per packet =
`max_data_payload` = MTU − 3 − 4 (178 at MTU 185, 240 at MTU 247).

Credit-based flow control: one credit = one notification. The device sends only while it holds credits; it stops at
0 and waits for `CREDIT`. FETCH carries the first grant (suggested 32); the phone tops up with `CREDIT` as it consumes
packets (e.g. grant 16 each time 16 have arrived). Why credits and not only the BLE link layer: the LL never loses a
notification, but the phone's stack/app can drop or queue them unbounded under load (Android especially); credits
keep the phone in control and make the device's buffer needs fixed.

End of file: after the last byte the device sends a Control Point indication
`0x80, 0x03, status=OK, 0xFF (= done marker), u32 bytes_sent`. A device-side error mid-file sends
`0x80, 0x03, FS_ERROR`.

A FETCH stopped by ABORT gets no further FETCH indication; the ABORT response is the only one. If the phone grants
no credits for 30 s, or the link drops, the device ends the FETCH silently; the phone resumes with
`FETCH(id, last good offset)`.

Phone checks: offsets are contiguous (gap → `ABORT`, then `FETCH` again from the last good offset), total length,
CRC. Then save, then `DELETE`.

Throughput guide: 178–240 B per packet, a few packets per connection event at 15 ms → tens of KB/s. A 5-min Opus memo
(~470–510 KB) takes well under a minute; PCM test memos are 32 KB/s of audio and slower to sync.

## 6. Status characteristic (read / notify)

| Off | Type | Field |
|---|---|---|
| 0 | u8 | proto_ver (1) |
| 1 | u8 | flags: bit0 recording, bit1 USB/charging, bit2 battery low (< 3.1 V, recording refused), bit3 flash full |
| 2 | u16 | battery_mv |
| 4 | u8 | battery_pct (0–100, 0xFF unknown; always 0xFF on the XIAO, which has no fuel gauge) |
| 5 | u16 | memo_count (complete memos, not counting one being recorded) |
| 7 | u32 | flash_free_bytes |
| 11 | u32 | uptime_ms |
| 15 | u32 | boot_count (current boot) |
| 19 | u8 | reserved |

Notified when a memo finishes (so a connected phone syncs it at once), on recording start/stop, and on charger change.

## 7. Phone sync loop (sketch)

1. Scan in the background with the service UUID filter → connect → enable indications/notifications (iOS picks the
   MTU).
2. `SET_TIME`, `GET_INFO`, read Status.
3. `LIST` until `more = 0`. For each id not already synced: `FETCH(id, 0, 32)` → collect → verify CRC → save →
   decode → hand to the recording pipeline → `DELETE(id)`.
4. Dating a memo: use `start_unix_s` when it is not 0. Otherwise, if the memo's `boot_count` equals Status
   `boot_count` (same boot), the start is `now − (uptime_ms − start_uptime_ms)` from the Status read, exact to the
   BLE latency. If the boot differs (or the file is version 1), fall back to the sync time and mark the date
   approximate.
5. When LIST is empty, disconnect at once (§2.1). Don't hold the link open waiting for new memos: the device
   advertises again after the next recording.

## 8. Firmware notes (Zephyr)

- One GATT service with `BT_GATT_SERVICE_DEFINE`; a work-queue item does FETCH so the BT RX thread never reads flash.
- Send with `bt_gatt_notify_cb` and count credits. FETCH/DELETE return `BUSY` while recording; a recording that starts
  during a FETCH aborts it (§4).
- Read the file in 4 KB blocks (one flash sector) into a buffer and cut it into `max_data_payload` packets.
- Wake the flash from deep power-down for the transfer, put it back after.

## Decisions (owner, resolved 2026-12-12)

- **Q1 Time** — resolved 2026-12-12: the phone sends SET_TIME; memos get `start_unix_s` (new header field, version 2)
  when the device knows the time, else 0.
- **Q2 Opus framing** — resolved 2026-12-12: `[u16 LE length][packet]` per 20 ms frame; `pre_skip` and `bitrate` in
  the header (§1).
- **Q3 Security** — resolved 2026-12-12: open characteristics during bring-up; encrypted link (bonded, LESC)
  required from the first release.
- **Q4 Record vs sync** — resolved 2026-12-12: recording wins and aborts a running FETCH.
- **Q5 Auto-delete** — resolved 2026-12-12: DELETE only after the CRC check and the phone has saved the file.
- **Q6 Dating memos recorded right after a wake** — resolved 2026-12-12: a boot counter, `boot_count`, in the header
  (offset 36, header 40 bytes) and in Status (offset 15); LIST entries are 48 bytes. Also accepted: status code
  `0x07 ABORTED_BY_RECORDING`.

## Implementation status (2026-12-12)

Firmware: running on XIAO board 1 (Mote repo, branch `xiao/bring-up`, not yet committed). Tested from Chrome Web
Bluetooth on Windows at MTU 247, 2M PHY, 15 ms interval: 320 KB in 6.5 s (~49 KB/s) with the CRC checked;
`NOT_FOUND`, `UNKNOWN_OP` and `ABORTED_BY_RECORDING` behave as specified. A working JS reference client (CRC table,
credits every 16 packets, dating by boot and uptime) is in the Mote repo,
`firmware/xiao_bringup/dashboard/index.html`, section "BLE memo sync client".

Sync window and auto-sleep (§2.1): implemented. Tested: stays awake while connected past the window, sleeps a few
seconds after disconnect, wakes on motion with `boot_count` up by one. Not yet tested: the 5 s rule, the window after
a recording, anything on battery.

Not yet tested: an iPhone (MTU 185), FETCH resume, ABORT.
