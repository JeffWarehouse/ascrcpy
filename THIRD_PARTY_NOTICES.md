# Third-party notices

## Tailcat 0.7.0

AScrcpy bundles the official Tailcat v0.7.0 Linux ARM64, ARMv7 and x86_64 static executables for
Android controller devices. They are stored under `app/src/main/jniLibs` with a `.so` name so
Android extracts them to an executable native library directory; they are run as separate processes.

- Project and corresponding source: <https://github.com/tailscale/tailcat/tree/v0.7.0>
- License: BSD 3-Clause, reproduced in [`licenses/tailcat-LICENSE`](licenses/tailcat-LICENSE)
- Release: <https://github.com/tailscale/tailcat/releases/tag/v0.7.0>
- ARM64 archive SHA-256: `bbb1ab50f24f00effe1e1fd86d0501803fb80793a90785a2a16ff3428f03d8ef`
- ARMv7 archive SHA-256: `cad3994b1f336b67e8a3a5273a9cecb44331d14d57eb32bfe7d0919adeab22b7`
- x86_64 archive SHA-256: `23c0b1887a5ec422f0d18a9c52b4f5357815febdaae738a1eb54036d10bd9ee6`
- x86_64 bundled binary SHA-256: `75da81231e01f2a52005f26f4eca6df4bce71cb694a42fa467a30e93c3d7a5b9`
- ARM64 bundled binary SHA-256: `1f8e877f9080ab0436eaf2bb0d0712f190f56d30d3e78ece8d0680b280f1f955`
- ARMv7 bundled binary SHA-256: `930870d0ae44f766f70bcb74aa3f4e3b394dbe50350ddebbcc3fa45bf523258e`

Tailcat's upstream repository documents its other dependencies and their licenses. AScrcpy uses
Tailcat only as a loopback TCP forwarder; the ADB and scrcpy implementations remain separate.

## scrcpy-server 4.0 (patched)

AScrcpy redistributes a minimally patched `scrcpy-server` version 4.0 binary from the application
assets. It is built from official `Genymobile/scrcpy` tag `v4.0` with a single control-message patch
adding dynamic video bitrate updates (`TYPE_SET_VIDEO_BITRATE = 22` via
`MediaCodec.setParameters(PARAMETER_KEY_VIDEO_BITRATE)`).

- Project: <https://github.com/Genymobile/scrcpy>
- Base tag: `v4.0` (tag object `9c0c299ea2628d858012f66371eb2fc70988ba07`, commit `2322868e9e256eb5fce0b3d659ab2a409f29bae1`)
- Local patch: [`patches/scrcpy-v4.0-dynamic-bitrate.patch`](patches/scrcpy-v4.0-dynamic-bitrate.patch)
- Build method: upstream `server/build_without_gradle.sh` (`ANDROID_PLATFORM=36`, `ANDROID_BUILD_TOOLS=36.0.0`, `SCRCPY_DEBUG=false`, `SCRCPY_VERSION_NAME=4.0`)
- Copyright: Copyright (C) 2018 Genymobile, Copyright (C) 2018-2026 Romain Vimont, and scrcpy contributors
- License: Apache License, Version 2.0
- License text: <https://github.com/Genymobile/scrcpy/blob/v4.0/LICENSE>
- Corresponding source: <https://github.com/Genymobile/scrcpy/tree/v4.0> + [`patches/scrcpy-v4.0-dynamic-bitrate.patch`](patches/scrcpy-v4.0-dynamic-bitrate.patch)
- Patched binary SHA-256: `8f689b006d14f158bbc711fa151a314203fd03f3a5a2eac1879dbe1dde501628`
- Upstream official `v4.0` reference binary SHA-256: `84924bd564a1eb6089c872c7521f968058977f91f5ff02514a8c74aff3210f3a`

The whole scrcpy repository, client and server alike, is licensed under the Apache License 2.0.
Redistributing this modified binary therefore requires keeping the copyright and license notices
above, stating prominently that the server was modified, and offering the corresponding source and
patch, which this file and the project repository do.

### Scope of reuse

Only the server binary is reused, and only to run on the target device. The controller side of
AScrcpy - the ADB host implementation, the stream protocol handling, the `MediaCodec` decoder, the
control-message encoder and the entire user interface - is an independent implementation written for
this project. It contains no scrcpy client source code.

AScrcpy speaks the scrcpy wire protocol, which is an internal protocol of the scrcpy project and is
versioned together with it. The bundled server and the client must therefore always be the same
scrcpy version; see `ScrcpyClient.SERVER_VERSION`.

## Design reference

The visual language of the floating remote follows the Tencent WeUI design language. WeUI is an open
source project maintained by the WeChat design team and is distributed under its own license; no
WeUI source code, trademark, or product asset is copied into this repository.

## Reed–Solomon erasure coding

The Android receiver includes the decoding subset of [Backblaze JavaReedSolomon](https://github.com/Backblaze/JavaReedSolomon/tree/d3c481dc69471e0c47ff6f67f33d53bde941675e)
under `scrcpy/src/main/java/com/backblaze/erasure`. The benchmark registry in CodingLoop is omitted.
Copyright (c) 2015 Backblaze. [MIT license](licenses/JavaReedSolomon-LICENSE).

The optional Node gateway uses [@subspace/reed-solomon-erasure.wasm 0.2.5](https://www.npmjs.com/package/@subspace/reed-solomon-erasure.wasm)
(MIT, Copyright (c) 2019 Subspace Labs, license.txt in the npm package).
