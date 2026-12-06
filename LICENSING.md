# Licensing & Dual-Licensing Notice

Home Mate Android Universal Client & Voice Gateway (`yes999zc/home-mate-gateway-android`)  
Copyright (C) 2026 Bakey Zhang (@yes999zc)  
Official Website: https://harness.fan

## 1. Open-Source License (`AGPL-3.0-only`)

This repository is free and open-source software licensed under the **GNU Affero General Public License, Version 3.0 (`AGPL-3.0-only`)**. See [`LICENSE`](LICENSE) for the complete verbatim license text.

## 2. Northbound v2 Gateway Protocol Specification Exception (`Apache-2.0`)

The Home Mate Northbound v2 Device Gateway pure wire-frame definitions in `app/src/main/java/homes/mymate/gateway/protocol/NorthboundFrames.java` and protocol specification documents (such as [`docs/pet-pack-spec-v1.md`](docs/pet-pack-spec-v1.md)) are additionally licensed under the **Apache License, Version 2.0** (see [`LICENSE-PROTOCOL-APACHE-2.0`](LICENSE-PROTOCOL-APACHE-2.0)), enabling independent clients and gateways to interoperate over the protocol without AGPL-3.0 copyleft obligations. All core runtime implementations — including `NorthboundSession`, `LocalKwsEngine`, `LocalVadEngine`, `OtaUpgradeManager`, `OtaDownloader`, `LoopbackAdbShell`, `PlaybackStreamDriver`, `SoftwareAecFilter`, and all remaining application/gateway source files — remain licensed strictly under **`AGPL-3.0-only`**.

## 3. Commercial OEM & Closed-Source Licensing

For commercial hardware pre-installation, OEM distribution, or proprietary closed-source derivatives without AGPL-3.0 source-disclosure obligations, please contact the copyright holder:

- Email: `zhangcong1985@gmail.com` / `yes999zc@163.com`
- Website: https://harness.fan

## 4. Third-Party Components

See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for full attributions, licenses, and source availability notices for bundled native libraries and offline KWS models.
