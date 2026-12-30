# OBD Android Scanner

Canonical project for app 5 in the eight-app portfolio. The historical repository name uses `ODB`; the product scope is OBD-II Android diagnostics.

## Target

- Android phone/tablet connection to a compatible USB OBD-II adapter through Android USB Host.
- Adapter discovery, permission handling, connection state, and safe disconnect.
- ELM327-style command transport with protocol negotiation.
- Live vehicle parameters (PIDs), diagnostic trouble codes, freeze-frame data, and readiness status where supported by the vehicle and adapter.
- A versioned vehicle-parameter/code catalogue that can be updated without replacing the entire application.

## Compatibility boundary

Vehicle coverage depends on model year, market, ECU, adapter chipset, supported OBD-II protocols, and manufacturer-specific extensions. Do not claim that every parameter is available on every vehicle.

## Current repository state

This repository currently contains only this README. No Android manifest, Gradle project, USB transport, scanner implementation, vehicle database, or APK is present yet.

## Safety and data handling

Read-only diagnostics should be the default. Do not transmit ECU coding, actuator, immobilizer, or write commands unless a separate, vehicle-specific safety design and explicit authorization are implemented.

## Adapter capability and connection reporting
The app checks optional Bluetooth and USB-host hardware support. It distinguishes unsupported Bluetooth, disabled Bluetooth, missing USB-host/OTG capability, and no attached USB device. An attached USB device is not assumed to be an OBD adapter: live vehicle readings remain unavailable until a compatible ELM327 adapter is identified, connected, and protocol negotiation succeeds.


## Read-only ELM327 diagnostic engine

The Android foundation now includes a Classic Bluetooth RFCOMM/SPP ELM327 session layer:

- Uses only already-paired Bluetooth devices; discovery is deliberately not started automatically.
- Requires Android 12+ `BLUETOOTH_CONNECT` at runtime and checks bonded-device state before opening the RFCOMM SPP service.
- Performs adapter setup (reset, echo/line-feed/space/header configuration and automatic protocol selection), then verifies the ECU's supported Mode 01 PID bitmap.
- Reads supported engine RPM, road speed, coolant temperature and throttle position, plus adapter supply voltage and Mode 03 diagnostic trouble codes.
- Decodes standard PID scaling and DTC nibbles in a pure Kotlin protocol component with unit tests.
- Runs connection and command I/O off the main thread, serializes commands, applies response-size and timeout limits, and closes streams/socket on initialization failure.
- Includes explicitly confirmed SAE J1979 Mode 04 stored-DTC clearing, guarded by a live engine-RPM check (engine stopped), a pre-clear DTC read, positive ECU acknowledgement, and a post-clear DTC verification. Clearing can erase freeze-frame evidence and reset emissions-readiness monitors.
- Provides an enum-based allowlist of read-only ECU diagnostic requests (readiness, fuel status, load, coolant, RPM, speed, throttle, module voltage, supported PIDs, and stored DTCs). There is no arbitrary raw command entry, ECU coding, actuator test, immobilizer operation, or vehicle-control command.

Transport scope is explicit: this implementation supports paired **Classic Bluetooth SPP** ELM327 adapters. BLE-only ELM327 adapters and USB serial adapters are not yet connected to this diagnostic session; an attached USB device is not treated as a working adapter. Vehicle/ECU support varies by make, model, year, and protocol, and unsupported PIDs are reported rather than fabricated.


## Clearing codes and ECU diagnostic commands

Mode 04 is implemented as a separate, explicit operation. The caller must obtain a clear confirmation from the user and the session independently verifies a valid RPM response at or below 50 RPM before transmitting the clear request. It reads stored DTCs first, requires a positive Mode 04 ECU response, and reads Mode 03 again to report remaining codes. If RPM cannot be verified or the engine is running, the clear request is refused. Clearing can erase freeze-frame evidence and reset emissions readiness monitors; it does not repair the underlying fault.

The diagnostic command API is an enum allowlist of standard read-only SAE J1979 requests. No caller-supplied raw command string is accepted. Active tests, actuator control, ECU coding, immobilizer operations and safety-critical vehicle controls are intentionally not included.
