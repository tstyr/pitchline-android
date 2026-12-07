#!/usr/bin/env bash
# Prepare the optional offline APK assets from the pinned model export.
set -euo pipefail
destination="${1:?Usage: scripts/fetch-rmvpe.sh ASSET_DIR [LOCAL_ONNX]}"
source_model="${2:-}"
base="https://huggingface.co/Scicom-intl/rmvpe-onnx/resolve/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54"
sha256="648e1a7bf3795f39498841d35c2a100ab4997c045e7d5ed555b02aef0f3dfa32"
model="$destination/optional-models/rmvpe-scicom-v1.onnx"
mkdir -p "$destination/optional-models" "$destination/licenses"
partial="$(mktemp)"
trap 'rm -f "$partial"' EXIT
if [[ -n "$source_model" ]]; then
  cp "$source_model" "$partial"
elif [[ -f "$model" ]]; then
  cp "$model" "$partial"
else
  curl --fail --location --silent --show-error --retry 3 --max-time 180 "$base/rmvpe.onnx?download=true" -o "$partial"
fi
printf '%s  %s\n' "$sha256" "$partial" | sha256sum --check
mv "$partial" "$model"
curl --fail --location --silent --show-error --retry 3 "$base/LICENSE" -o "$destination/licenses/RMVPE-ONNX.txt"
curl --fail --location --silent --show-error --retry 3 "$base/LICENSE-RMVPE-original" -o "$destination/licenses/RMVPE-original.txt"
