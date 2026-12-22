#!/usr/bin/env bash
# Builds the Linux runtime bundled into the APK:
#   1. installs @deepseek-ai/dsh for linux/arm64 on the (x64) CI host - no emulation needed for npm
#   2. builds a Debian image for linux/arm64 with node, git, bash, ... and copies dsh into it
#   3. exports the image and packs it into assets/rootfs.zip + assets/rootfs.manifest.jsonl
# Requires: docker with buildx + QEMU (arm64), node/npm, python3, sudo.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
android="$(cd "$here/.." && pwd)"
work="${WORK_DIR:-$android/build/rootfs-work}"
assets="$android/app/src/main/assets"
: "${DSH_VERSION:?set DSH_VERSION to the @deepseek-ai/dsh version to bundle}"

rm -rf "$work"
mkdir -p "$work/stage" "$assets"

echo "::group::npm install @deepseek-ai/dsh@$DSH_VERSION (linux/arm64)"
(
  cd "$work/stage"
  npm init -y >/dev/null
  npm install --no-audit --no-fund --ignore-scripts \
    --os=linux --cpu=arm64 --libc=glibc "@deepseek-ai/dsh@${DSH_VERSION}"
  test -f node_modules/@deepseek-ai/dsh/lib/bin.js

  # Android web UI additions (New chat button, Photo upload).
  node "$android/rootfs/patch-web-ui.mjs" "$PWD/node_modules"

  # Keep the APK smaller. The bundled LibreOffice (Office document conversion, ~230 MB) is optional;
  # set KEEP_LIBREOFFICE=1 to ship it anyway.
  if [ "${KEEP_LIBREOFFICE:-0}" != "1" ]; then
    rm -rf node_modules/@deepseek-ai/libreoffice-kit-linux-arm64-glibc
  fi
  find node_modules -name '*.map' -type f -delete
  du -sh node_modules
)
echo "::endgroup::"

echo "::group::docker build (linux/arm64)"
docker buildx build --platform linux/arm64 --load -t dsh-rootfs:ci -f "$android/rootfs/Dockerfile" "$work"
echo "::endgroup::"

echo "::group::export + pack"
cid="$(docker create --platform linux/arm64 dsh-rootfs:ci /bin/true)"
mkdir -p "$work/rootfs"
docker export "$cid" | sudo tar -x -p --numeric-owner -C "$work/rootfs"
docker rm "$cid" >/dev/null
sudo chown -R "$(id -u):$(id -g)" "$work/rootfs"
sudo chmod -R u+rwX "$work/rootfs"

test -x "$work/rootfs/usr/local/bin/node" || { echo "node is missing from the rootfs"; exit 1; }
test -x "$work/rootfs/usr/local/bin/dsh" || { echo "dsh wrapper is missing from the rootfs"; exit 1; }

rm -f "$assets/rootfs.zip" "$assets/rootfs.manifest.jsonl"
python3 "$here/pack_rootfs.py" "$work/rootfs" "$assets"
printf '%s+%s' "$DSH_VERSION" "${GITHUB_RUN_ID:-local}" > "$assets/rootfs.version"
ls -lh "$assets"
echo "::endgroup::"

rm -rf "$work/rootfs"
