# E-Bike BLE protocol v1

The ESP32 is a BLE GATT peripheral named `E-Bike RT`. UUIDs are stable and little-endian binary payloads are used to avoid parsing latency.

| Item | UUID | Access |
|---|---|---|
| Service | `a6f50000-9b8a-4d9f-a0da-9e9d873d1101` | — |
| Telemetry | `a6f50001-9b8a-4d9f-a0da-9e9d873d1101` | Read + Notify |
| Configuration | `a6f50002-9b8a-4d9f-a0da-9e9d873d1101` | Read + Write |
| OTA control/status | `a6f50003-9b8a-4d9f-a0da-9e9d873d1101` | Read + Write with response |
| OTA data | `a6f50004-9b8a-4d9f-a0da-9e9d873d1101` | Write with response |

## Telemetry (`32` bytes)

```text
u8  protocol_version       // 1
u8  flags                  // bit 0: moving, bit 1: simulated output, bit 2: Turbo enabled, bit 3: mode control supported
u16 sequence
u32 uptime_ms
u32 wheel_interval_us      // 0 when stopped / unknown
u32 motor_interval_us      // interval of the emitted contact pulses
u16 wheel_speed_centi_kmh
u16 motor_speed_centi_kmh
u32 wheel_revolutions
u32 emitted_pulses
u16 circumference_mm
u16 reserved
```

## Configuration (`8` bytes)

```text
u8  protocol_version       // 1
u8  flags                  // 0: preserve mode (legacy), 2: Standard, 3: Turbo; other values rejected
u16 circumference_mm       // accepted range: 1000..4000 mm
u16 threshold_centi_kmh    // default 2220 = 22.20 km/h
u16 reserved
```

Wheel settings are stored in NVS. The mode is RAM-only: Standard on every ESP32 boot,
preserved across Bluetooth disconnects. Configuration reads return flags 2 or 3.
Telemetry bit 3 identifies firmware with mode control; never send mode commands to
legacy firmware. The app displays the mode reported in telemetry, not an optimistic
local toggle. Turbo may be enabled without simulation being active (stopped or below
threshold). Standard cancels synthetic scheduling on the real-time task within its
100 ms polling period; a contact already closed finishes its normal 2 ms pulse.
Turbo starts applying at the next valid wheel measurement. Timing must be verified
on a bench after flashing; the UI acknowledgement reports the requested firmware mode.

## OTA extension v1 (firmware 0.4.0+)

Existing telemetry/configuration layouts and UUIDs remain unchanged. Legacy
firmware does not expose the OTA characteristics and requires USB provisioning.
Android requests MTU 247, requires at least MTU 51 for OTA, serializes GATT
requests and waits for every write response. No write-without-response is used.

Read OTA control (`48` bytes, little-endian):

```text
u8  ota_protocol           // 1
u8  state                  // 0 idle, 1 receiving, 2 verified, 3 rebooting, 4 error
u8  error                  // 0 none, 1 motion, 2 format/order/size, 3 flash/image,
                           // 4 SHA-256 mismatch, 5 inactivity timeout, 6 cancelled/disconnected
u8  flags                  // bit 0 supported, bit 1 stationary >=10s, bit 2 boot confirmed
u32 received
u32 image_size
u32 installed_version_code
u8  running_slot           // 0 or 1
u8  next_slot              // 1 or 0
u16 reserved
u32 next_slot_capacity
char installed_version[24] // NUL-padded UTF-8
```

Write OTA control:

- `01 + u32 size + u8 sha256[32] + u32 version_code` (`41` bytes): begin;
  requires confirmed running firmware, increasing code, size within the inactive
  slot and ten seconds without raw wheel edges. Sets Standard mode.
- `02` (`1` byte): finish; requires exact size and SHA-256; validates ESP-IDF
  image/chip/project. Does not yet change the boot partition.
- `04` (`1` byte): activate a verified image; rechecks movement, selects the
  new boot partition and restarts after 1.5 seconds. Movement before restart
  restores the running partition and cancels activation.
- `03` (`1` byte): abort, close the OTA handle and discard the session.

Write OTA data: `u32 offset + u8 bytes[1..240]`; the total ATT value must fit
`MTU - 3`. The application uses payloads of `min(MTU - 7, 240)` bytes. Offsets
must exactly equal `received`, with no gaps, overlaps or data beyond declared
size. An ATT write response acknowledges bytes written, not boot success.
Status is also read every approximately 16 KiB and after each control stage.

The server cancels an active session on any raw wheel edge, on disconnect
before activation or after 30 seconds without data. New attempts start at offset
zero. Configuration writes are rejected while OTA is receiving/verified/rebooting.
After restart, read status again and verify version/code, opposite slot and boot
confirmation. See [OTA.md](OTA.md) for boot validation, rollback and publication.
