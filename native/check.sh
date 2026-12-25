#!/usr/bin/env bash
# Module host checks on comrade (x86 build of the host + every module, then the host's tests against the demo module).
# A module agent runs this after changing its crate; add your own `cargo test -p module_<name>` tests in the crate.
# Heavy: runs niced inside a memory-capped scope.
set -euo pipefail
cd "$(dirname "$0")"
exec systemd-run --user --scope -q -p MemoryMax=12G nice -n 10 bash -c '
  cargo build --offline --workspace --exclude module_npu_smoke &&
  cargo test --offline -p shader-module-host -- --test-threads=1 "$@"
' bash "$@"
