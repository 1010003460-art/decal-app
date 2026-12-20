#!/usr/bin/env bash
# 下载 Android 端深度模型：Depth Anything V2 Small（wi8_afp32，Apache-2.0，27.7MB）。
# 模型体积大、不该入库：本地构建前跑一次；CI 里由 android-build.yml 调同一脚本并缓存。
#   bash test/fetch_android_model.sh [目标路径]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="${1:-$ROOT/androidApp/src/main/assets/depth_anything_v2_small_wi8_afp32.tflite}"
SHA="f74509422e4a9270a354b249a9193abdd4903354be63701262238a7f4b869611"
NAME="tflite/depth_anything_v2_small_wi8_afp32.tflite"

# 官方不通时走镜像（国内网络）
for HOST in https://huggingface.co https://hf-mirror.com; do
  echo "downloading from $HOST ..."
  if curl -fL --retry 3 --connect-timeout 20 --max-time 300 \
      "$HOST/litert-community/depth-anything-v2-small/resolve/main/$NAME" -o "$DEST.part"; then
    break
  fi
done

if [ ! -s "$DEST.part" ]; then
  echo "download failed" >&2; exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
  GOT="$(sha256sum "$DEST.part" | awk '{print $1}')"
else
  GOT="$(shasum -a 256 "$DEST.part" | awk '{print $1}')"
fi
if [ "$GOT" != "$SHA" ]; then
  echo "sha256 mismatch: got $GOT want $SHA" >&2; rm -f "$DEST.part"; exit 1
fi

mv "$DEST.part" "$DEST"
echo "ok: $DEST ($(wc -c < "$DEST") bytes)"
