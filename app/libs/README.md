# app/libs — local AAR dependencies

This folder holds Android libraries that are **not** on Maven Central or JitPack at a stable
coordinate, so Gradle pulls them from here instead of a remote repository. The folder itself is
committed (it is tracked by git); only the `.aar` binaries are git-ignored.

## Required file

| File | Source |
| --- | --- |
| `sherpa-onnx.aar` | [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) release `v2.0.3` — Android AAR. Download from the release assets, or build from source with `./build-android-arm64-v8a.sh` (see the sherpa-onnx docs). |

`vosk-android` and `jna` come from Maven Central, so no local AAR is needed for them.

## How to place it

1. Download `sherpa-onnx-2.0.3.aar` (or the version matching `libs.versions.toml`).
2. Rename / copy it to `app/libs/sherpa-onnx.aar`.
3. Build: `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build-apk.ps1`

Without this file the build fails at dependency resolution with `Could not find :sherpa-onnx:`.
