#!/usr/bin/env bash
# Downloads proot (+ its loader and libtalloc) built for Android/aarch64 from the Termux package repository
# and drops them into jniLibs, where Android extracts them as executable "native libraries":
#   libproot.so          the proot binary
#   libproot-loader.so   proot's loader (PROOT_LOADER)
#   libtalloc.so         proot's only non-system dependency
# Requires: curl, dpkg-deb, patchelf, binutils (readelf).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
android="$(cd "$here/.." && pwd)"
dest="$android/app/src/main/jniLibs/arm64-v8a"
repo="${TERMUX_REPO:-https://packages.termux.dev/apt/termux-main}"
arch=aarch64

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$dest"

curl -fsSL --retry 3 "$repo/dists/stable/main/binary-$arch/Packages" -o "$tmp/Packages"

filename_of() {
  awk -v pkg="$1" '
    BEGIN { RS = ""; FS = "\n" }
    {
      name = ""; file = ""
      for (i = 1; i <= NF; i++) {
        if ($i ~ /^Package: /)  name = substr($i, 10)
        if ($i ~ /^Filename: /) file = substr($i, 11)
      }
      if (name == pkg) { print file; exit }
    }' "$tmp/Packages"
}

fetch_pkg() { # <package> -> extracted into $tmp/<package>
  local f
  f="$(filename_of "$1")"
  [ -n "$f" ] || { echo "package '$1' not found in $repo"; exit 1; }
  echo "fetching $1 ($f)"
  curl -fsSL --retry 3 "$repo/$f" -o "$tmp/$1.deb"
  mkdir -p "$tmp/$1"
  dpkg-deb -x "$tmp/$1.deb" "$tmp/$1"
}

fetch_pkg proot
fetch_pkg libtalloc

proot_bin="$(find "$tmp/proot" -type f -name proot -path '*/bin/*' | head -n1)"
loader_bin="$(find "$tmp/proot" -type f -name loader -path '*/libexec/proot/*' | head -n1)"
talloc_lib="$(find "$tmp/libtalloc" \( -type f -o -type l \) -name 'libtalloc.so*' | sort | head -n1)"
[ -n "$proot_bin" ] && [ -n "$loader_bin" ] && [ -n "$talloc_lib" ] || {
  echo "could not locate proot / loader / libtalloc in the extracted packages"
  find "$tmp/proot" "$tmp/libtalloc" -type f -o -type l | head -50
  exit 1
}

cp "$proot_bin"  "$dest/libproot.so"
cp "$loader_bin" "$dest/libproot-loader.so"
cp -L "$talloc_lib" "$dest/libtalloc.so"
chmod 755 "$dest"/libproot.so "$dest"/libproot-loader.so "$dest"/libtalloc.so

# Android only extracts files named lib*.so, so point proot at the renamed talloc.
needed="$(readelf -d "$dest/libproot.so" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p')"
echo "libproot.so needs:"; echo "$needed" | sed 's/^/  /'
for n in $needed; do
  case "$n" in
    libtalloc.so*) patchelf --replace-needed "$n" libtalloc.so "$dest/libproot.so" ;;
    libc.so|libm.so|libdl.so|liblog.so) ;;
    *) echo "ERROR: libproot.so needs an unexpected library: $n"; exit 1 ;;
  esac
done

# Drop Termux-specific search paths so only LD_LIBRARY_PATH (set by the app) is used.
patchelf --remove-rpath "$dest/libproot.so" || true

ls -l "$dest"
