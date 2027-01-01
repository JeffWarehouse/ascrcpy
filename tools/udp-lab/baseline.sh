#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export LAB_FIXTURE="$(mktemp -t ascrcpy-pattern)"
trap 'rm -f "$LAB_FIXTURE"' EXIT
node fixture.js > "$LAB_FIXTURE"
./matrix.sh "${1:-42}"
