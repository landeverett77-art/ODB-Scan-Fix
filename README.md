# OBD Android Scanner

Canonical project for app 5 in the eight-app portfolio. The historical repository name uses `ODB`; the product scope is Android OBD-II diagnostics.

## Current implementation

The Android app foundation now contains a shared ELM327 protocol/session engine and three transport paths:

- **Classic Bluetooth SPP:** paired RFCOMM adapter connection, secure then insecure SPP fallback.
- **Bluetooth LE:** Nordic UART Service (NUS), HM-10 UART and common FFF0/FFF1/FFF2 UART GATT profiles. The app discovers nearby BLE devices, then verifies writable TX, notification RX, and the CCCD subscription before treating the link as ready.
- **USB serial / OTG:** Android USB Host permission and serial-port support through [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android), currently pinned to 3.12.0. The default driver probes CDC-ACM, FTDI, CP210x, Prolific, CH34x and other supported serial bridge families. The app attempts common ELM327 baud rates (38400, 9600, 115200, 19200, 57600 and 10400).

A detected Bluetooth/USB device is not considered a working OBD adapter. The app reports a successful connection only after the transport is open, ELM327 initialization succeeds, automatic vehicle protocol selection is accepted, and the ECU returns a valid supported-PID bitmap.

## ECU parameters and diagnostics

- Discovers supported Mode 01 PID ranges from 0x00 through 0xE0, following continuation bits rather than assuming every PID exists.
- Runs a full sweep of every PID advertised by the ECU. Results distinguish valid decoded data, valid raw data without a decoder, negative ECU responses, and missing/invalid responses.
- Decodes common parameters including engine load, coolant/intake/ambient/oil temperature, fuel trims, fuel pressure, manifold pressure, RPM, road speed, timing advance, MAF, runtime, distance, throttle, fuel level/rate, module voltage, and equivalence ratio where those PIDs are supported.
- Probes readiness (Mode 01 PID 01), stored DTCs (Mode 03), pending DTCs (Mode 07), permanent DTCs (Mode 0A), VIN/calibration information (Mode 09), freeze-frame samples (Mode 02, frame zero), on-board monitor test support (Mode 06), and adapter identification/protocol/voltage.
- Reports unsupported or unanswered parameters explicitly. It never substitutes a fabricated zero reading.
- Displays raw ECU response bytes when a standard PID is supported but does not yet have a verified decoder.

Vehicle coverage depends on model year, market, ECU, adapter chipset, supported OBD-II protocols and manufacturer-specific extensions. Mode 06 test results and manufacturer-specific data can require vehicle-specific decoding; raw bytes are retained for those cases.

## Clearing diagnostic codes

Mode 04 stored/emissions-related DTC clearing is implemented as a separate, explicitly confirmed operation. Before sending the request, the session verifies:

1. The ECU advertises engine RPM and returns a valid reading at or below 50 RPM.
2. The ECU advertises vehicle speed and returns a valid reading at or below 0.5 km/h.
3. A valid pre-clear stored-DTC response is received.

The app then requires a positive Mode 04 ECU response and reads stored (Mode 03), pending (Mode 07), and permanent (Mode 0A) DTC classes again to report remaining codes. If engine state, stationary state, pre-clear response or ECU acknowledgement cannot be verified, the operation is refused or reported as unconfirmed. Clearing codes can erase freeze-frame evidence and reset emissions-readiness monitors; it does not repair the underlying fault. Permanent DTCs may remain until the ECU independently verifies the repair.

## Command and safety boundary

The app provides an enum allowlist of read-only diagnostic requests and ELM327 adapter configuration/identification commands. It does not expose arbitrary raw command injection, ECU coding, immobilizer operations, actuator tests, transmission/ABS/airbag routines, or safety-critical vehicle controls. Those functions require separate vehicle-specific safety engineering and authorization and are not part of this implementation.

All transport and ECU I/O runs off the Android main thread. Connections use bounded response buffers, timeouts, serialized commands, explicit disconnect cleanup, and transport-specific permission checks. USB serial input is collected through a bounded queue; BLE writes are serialized and bounded to the negotiated/default ATT payload.

## Compatibility and remaining validation

- Android USB host/OTG hardware and a supported USB-to-serial bridge are required for USB adapters.
- BLE support is for NUS and HM-10 UART profiles; proprietary BLE profiles are not assumed compatible.
- Classic Bluetooth adapters must be paired in Android Settings first.
- ELM327 clones vary in command support, protocol timing, and firmware quality. A connected adapter may still fail ECU negotiation.
- USB driver availability does not prove the attached device is an ELM327.
- Physical vehicle/adapter testing is still required. GitHub Actions compilation and unit-test results must pass before this work is described as build-verified; CI is currently running for this branch.

## Build

The Android app uses Gradle and the Android SDK. GitHub Actions runs `assembleDebug` and publishes a debug APK artifact when the workflow succeeds.
