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