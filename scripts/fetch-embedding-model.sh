#!/usr/bin/env sh
# Downloads the multilingual sentence-embedding model used for semantic matching of organisation
# names (sanctions.matching.semantic.embedding.*). The model runs locally through ONNX Runtime;
# screened names are never sent anywhere.
#
# Usage (inside the devcontainer, from the repository root):
#   sh scripts/fetch-embedding-model.sh [destination-dir]
#
# Environment:
#   EMBEDDING_MODEL_VARIANT   auto (default) | avx2 | avx512 | arm64 | full
#
# The ETL job and the API must use the SAME model file: vectors from different variants are close
# but not identical, and index-side and query-side vectors have to come from one model.
set -eu

MODEL_NAME="sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"
# Pinned revision and SHA-256 checksums: a changed upstream file fails the download instead of
# silently changing every similarity score.
REVISION="e8f8c211226b894fcb81acc59f3b34ba3efd5f42"
BASE_URL="https://huggingface.co/${MODEL_NAME}/resolve/${REVISION}"
TOKENIZER_SHA256="2c3387be76557bd40970cec13153b3bbf80407865484b209e655e5e4729076b8"

DEST="${1:-models/paraphrase-multilingual-MiniLM-L12-v2}"
VARIANT="${EMBEDDING_MODEL_VARIANT:-auto}"

if [ "$VARIANT" = "auto" ]; then
  case "$(uname -m)" in
    aarch64|arm64) VARIANT="arm64" ;;
    *)
      if grep -q -m1 avx512 /proc/cpuinfo 2>/dev/null; then
        VARIANT="avx512"
      else
        VARIANT="avx2"
      fi
      ;;
  esac
fi

case "$VARIANT" in
  avx2)
    MODEL_FILE="onnx/model_quint8_avx2.onnx"
    MODEL_SHA256="98a01d88b7de996cdea58c32ca71208c09968d143798814b2ea09d3439dc334f"
    ;;
  avx512)
    MODEL_FILE="onnx/model_qint8_avx512.onnx"
    MODEL_SHA256="783fea82d71a58179b830a4dbd2d58447e640609e98eedf9ffa12622d375a672"
    ;;
  arm64)
    MODEL_FILE="onnx/model_qint8_arm64.onnx"
    MODEL_SHA256="783fea82d71a58179b830a4dbd2d58447e640609e98eedf9ffa12622d375a672"
    ;;
  full)
    MODEL_FILE="onnx/model.onnx"
    MODEL_SHA256="10f7a088420252b26caf819236ca2c9d2987afd0fc06fec7553b542a5655a05a"
    ;;
  *)
    echo "Unknown EMBEDDING_MODEL_VARIANT '$VARIANT' (expected auto, avx2, avx512, arm64 or full)" >&2
    exit 2
    ;;
esac

fetch() {
  url="$1"
  target="$2"
  expected="$3"
  if [ -f "$target" ] && [ "$(sha256sum "$target" | cut -d' ' -f1)" = "$expected" ]; then
    echo "Already present and verified: $target"
    return 0
  fi
  echo "Downloading $url"
  curl -fL --retry 3 --retry-delay 2 -o "$target.part" "$url"
  actual="$(sha256sum "$target.part" | cut -d' ' -f1)"
  if [ "$actual" != "$expected" ]; then
    rm -f "$target.part"
    echo "Checksum mismatch for $target: expected $expected but got $actual" >&2
    exit 1
  fi
  mv "$target.part" "$target"
  echo "Verified: $target"
}

mkdir -p "$DEST"
fetch "${BASE_URL}/${MODEL_FILE}" "$DEST/model.onnx" "$MODEL_SHA256"
fetch "${BASE_URL}/tokenizer.json" "$DEST/tokenizer.json" "$TOKENIZER_SHA256"

MODEL_ID="paraphrase-multilingual-MiniLM-L12-v2@${REVISION}/${VARIANT}"
printf '%s\n' "$MODEL_ID" > "$DEST/MODEL_ID"

cat <<EOF

Model ready in $DEST
Enable it for both the ETL job and the API with:

  SANCTIONS_MATCHING_SEMANTIC_EMBEDDING_MODEL_PATH=$DEST/model.onnx
  SANCTIONS_MATCHING_SEMANTIC_EMBEDDING_MODEL_ID=$MODEL_ID

then re-run the ETL job so organisation-name vectors are written to the index.
EOF
