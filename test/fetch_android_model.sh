#!/usr/bin/env bash
# 下载 Android 端模型（都不入库；本地构建前跑一次，CI 由 android-build.yml 调同一脚本并缓存）：
#   1) depth_anything_v2_small_wi8_afp32.tflite  深度 27.7MB  litert-community/depth-anything-v2-small  Apache-2.0
#   2) deeplab_v3.tflite                         前景分割 2.78MB  MediaPipe image_segmenter (VOC 20 类)      Apache-2.0
#   3) face_landmarker.task                     人脸网格 3.6MB   MediaPipe face_landmarker (478 点 3D)     Apache-2.0
#   4) selfie_multiclass_256x256.tflite         人像皮肤分割 16.4MB MediaPipe selfie_multiclass (6 类)   Apache-2.0
#   bash test/fetch_android_model.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/androidApp/src/main/assets"

sha_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}

# 已有且校验通过返回 1（不用下），缺/不对返回 0
missing() { [ ! -s "$2" ] || [ "$(sha_of "$2")" != "$3" ]; }

# ------------------------------------------------------------------ 深度
D_NAME="depth_anything_v2_small_wi8_afp32.tflite"
D_DEST="$ASSETS/$D_NAME"
D_SHA="f74509422e4a9270a354b249a9193abdd4903354be63701262238a7f4b869611"
if missing depth "$D_DEST" "$D_SHA"; then
  rm -f "$D_DEST.part"
  ok=0
  # 官方不通时走镜像（国内网络）
  for HOST in https://huggingface.co https://hf-mirror.com; do
    echo "downloading depth from $HOST ..."
    if curl -fL --retry 3 --connect-timeout 20 --max-time 300 \
        "$HOST/litert-community/depth-anything-v2-small/resolve/main/tflite/$D_NAME" -o "$D_DEST.part"; then
      ok=1; break
    fi
  done
  [ "$ok" = 1 ] && [ -s "$D_DEST.part" ] || { echo "depth download failed" >&2; exit 1; }
  GOT="$(sha_of "$D_DEST.part")"
  if [ "$GOT" != "$D_SHA" ]; then
    echo "depth sha256 mismatch: got $GOT want $D_SHA" >&2; rm -f "$D_DEST.part"; exit 1
  fi
  mv "$D_DEST.part" "$D_DEST"
fi
echo "ok: $D_DEST ($(wc -c < "$D_DEST") bytes)"

# ------------------------------------------------------------------ 前景分割
O_NAME="deeplab_v3.tflite"
O_DEST="$ASSETS/$O_NAME"
O_SHA="ff36e24d40547fe9e645e2f4e8745d1876d6e38b332d39a82f0bf0f5d1d561b3"
if missing occl "$O_DEST" "$O_SHA"; then
  rm -f "$O_DEST.part"
  echo "downloading deeplab_v3 ..."
  curl -fL --retry 3 --connect-timeout 20 --max-time 300 \
    "https://storage.googleapis.com/mediapipe-models/image_segmenter/deeplab_v3/float32/latest/$O_NAME" \
    -o "$O_DEST.part"
  GOT="$(sha_of "$O_DEST.part")"
  if [ "$GOT" != "$O_SHA" ]; then
    echo "deeplab_v3 sha256 mismatch: got $GOT want $O_SHA" >&2; rm -f "$O_DEST.part"; exit 1
  fi
  mv "$O_DEST.part" "$O_DEST"
fi
echo "ok: $O_DEST ($(wc -c < "$O_DEST") bytes)"

# ------------------------------------------------------------------ 人脸网格
F_NAME="face_landmarker.task"
F_DEST="$ASSETS/$F_NAME"
F_SHA="64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"
if missing face "$F_DEST" "$F_SHA"; then
  rm -f "$F_DEST.part"
  echo "downloading face_landmarker ..."
  curl -fL --retry 3 --connect-timeout 20 --max-time 300 \
    "https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/latest/$F_NAME" \
    -o "$F_DEST.part"
  GOT="$(sha_of "$F_DEST.part")"
  if [ "$GOT" != "$F_SHA" ]; then
    echo "face_landmarker sha256 mismatch: got $GOT want $F_SHA" >&2; rm -f "$F_DEST.part"; exit 1
  fi
  mv "$F_DEST.part" "$F_DEST"
fi
echo "ok: $F_DEST ($(wc -c < "$F_DEST") bytes)"

# ------------------------------------------------------------------ 皮肤分割（美颜用）
S_NAME="selfie_multiclass_256x256.tflite"
S_DEST="$ASSETS/$S_NAME"
S_SHA="c6748b1253a99067ef71f7e26ca71096cd449baefa8f101900ea23016507e0e0"
if missing skin "$S_DEST" "$S_SHA"; then
  rm -f "$S_DEST.part"
  echo "downloading selfie_multiclass_256x256 ..."
  curl -fL --retry 3 --connect-timeout 20 --max-time 300 \
    "https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_multiclass_256x256/float32/latest/$S_NAME" \
    -o "$S_DEST.part"
  GOT="$(sha_of "$S_DEST.part")"
  if [ "$GOT" != "$S_SHA" ]; then
    echo "selfie_multiclass sha256 mismatch: got $GOT want $S_SHA" >&2; rm -f "$S_DEST.part"; exit 1
  fi
  mv "$S_DEST.part" "$S_DEST"
fi
echo "ok: $S_DEST ($(wc -c < "$S_DEST") bytes)"
