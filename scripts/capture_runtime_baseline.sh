#!/usr/bin/env bash
set -Eeuo pipefail

IMAGE="${APKSIM_IMAGE:-ghcr.io/aglose/apksim:0.102.0}"
APK_INPUT="${1:-}"
if [[ -z "$APK_INPUT" || ! -f "$APK_INPUT" ]]; then
  echo "Usage: $0 /absolute/or/relative/path/to/kugou.apk" >&2
  exit 64
fi
command -v docker >/dev/null 2>&1 || { echo "docker is required" >&2; exit 69; }
command -v sha256sum >/dev/null 2>&1 || command -v shasum >/dev/null 2>&1 || {
  echo "sha256sum or shasum is required" >&2; exit 69;
}

APK_PATH="$(cd "$(dirname "$APK_INPUT")" && pwd)/$(basename "$APK_INPUT")"
APK_DIR="$(dirname "$APK_PATH")"
APK_NAME="$(basename "$APK_PATH")"
IMAGE_ID="$(docker image inspect --format '{{.Id}}' "$IMAGE" 2>/dev/null || true)"
if [[ -z "$IMAGE_ID" ]]; then
  echo "Image not present locally: $IMAGE" >&2
  echo "Pull it first: docker pull $IMAGE" >&2
  exit 2
fi
REPO_DIGESTS="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$IMAGE" | sed '/^$/d')"
if [[ -z "$REPO_DIGESTS" ]]; then
  echo "The local image has no RepoDigest; pull the published image before capturing a pinned baseline." >&2
  exit 2
fi

if command -v sha256sum >/dev/null 2>&1; then
  APK_SHA="$(sha256sum "$APK_PATH" | awk '{print $1}')"
else
  APK_SHA="$(shasum -a 256 "$APK_PATH" | awk '{print $1}')"
fi

echo "===== APKSIMX RUNTIME BASELINE ====="
echo "captured_at_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "apk_filename=$APK_NAME"
echo "apk_sha256=$APK_SHA"
echo "image_requested=$IMAGE"
echo "image_id=$IMAGE_ID"
echo "image_repo_digests<<EOF"
printf '%s\n' "$REPO_DIGESTS"
echo "EOF"
echo "host_uname=$(uname -a)"
echo "host_arch=$(uname -m)"
echo "docker_client=$(docker version --format '{{.Client.Version}}' 2>/dev/null || echo unavailable)"
echo "docker_server=$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unavailable)"
echo "container_platform=$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$IMAGE")"

echo
echo "===== APKSIM VERSION (best-effort) ====="
docker run --rm "$IMAGE_ID" --version 2>&1 || true

echo
echo "===== STATIC COMPAT REPORT ====="
docker run --rm -v "$APK_DIR:/apks:ro" "$IMAGE_ID" compat --json "/apks/$APK_NAME"
