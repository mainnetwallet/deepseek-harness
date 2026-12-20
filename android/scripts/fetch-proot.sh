#!/usr/bin/env bash
# Downloads proot (+ its loader and shared-library dependencies) built for Android/aarch64 from the Termux
# package repository and drops them into jniLibs, where Android extracts them as executable "native libraries":
#   libproot.so          the proot binary
#   libproot-loader.so   proot's loader (PROOT_LOADER)
#   lib<dep>.so ...      every non-system library proot needs, resolved recursively (libtalloc, libandroid-shmem, ...)
# Requires: curl, dpkg-deb, patchelf, binutils (readelf).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
android="$(cd "$here/.." && pwd)"
dest="$android/app/src/main/jniLibs/arm64-v8a"
repo="${TERMUX_REPO:-https://packages.termux.dev/apt/termux-main}"
arch=aarch64

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
rm -rf "$dest"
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

fetch_pkg() { # <package> -> extracted into $tmp/pkg-<package> (once)
  local pkg="$1" f
  [ -d "$tmp/pkg-$pkg" ] && return 0
  f="$(filename_of "$pkg")"
  [ -n "$f" ] || { echo "package '$pkg' not found in $repo"; return 1; }
  echo "fetching $pkg ($f)"
  curl -fsSL --retry 3 "$repo/$f" -o "$tmp/$pkg.deb"
  mkdir -p "$tmp/pkg-$pkg"
  dpkg-deb -x "$tmp/$pkg.deb" "$tmp/pkg-$pkg"
}

# ---- proot + loader ----
fetch_pkg proot
proot_bin="$(find "$tmp/pkg-proot" -type f -name proot -path '*/bin/*' -print -quit)"
loader_bin="$(find "$tmp/pkg-proot" -type f -name loader -path '*/libexec/proot/*' -print -quit)"
[ -n "$proot_bin" ] && [ -n "$loader_bin" ] || {
  echo "could not locate proot / loader in the extracted package"
  find "$tmp/pkg-proot" -type f -o -type l | head -50
  exit 1
}
cp "$proot_bin"  "$dest/libproot.so"
cp "$loader_bin" "$dest/libproot-loader.so"
chmod 755 "$dest/libproot.so" "$dest/libproot-loader.so"

# ---- dependencies, resolved recursively ----
# Libraries Android itself provides to every app.
is_system_lib() {
  case "$1" in
    libc.so|libm.so|libdl.so|liblog.so|libz.so|libandroid.so|libstdc++.so) return 0 ;;
    *) return 1 ;;
  esac
}

queue=("libproot.so")
while [ "${#queue[@]}" -gt 0 ]; do
  cur="${queue[0]}"
  queue=("${queue[@]:1}")

  needed="$(readelf -d "$dest/$cur" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p')"
  echo "$cur needs: $(echo "$needed" | tr '\n' ' ')"

  for n in $needed; do
    is_system_lib "$n" && continue

    base="${n%%.so*}.so"          # Android only extracts lib*.so, so drop version suffixes: libtalloc.so.2 -> libtalloc.so
    pkg="${n%%.so*}"              # Termux package name matches the library name: libtalloc, libandroid-shmem, ...

    if [ ! -e "$dest/$base" ]; then
      fetch_pkg "$pkg" || { echo "ERROR: $cur needs $n but no Termux package '$pkg' provides it"; exit 1; }
      src="$(find "$tmp/pkg-$pkg" \( -type f -o -type l \) -name "$n" -print -quit)"
      [ -n "$src" ] || src="$(find "$tmp/pkg-$pkg" \( -type f -o -type l \) -name "${n%%.so*}.so*" | sort | sed -n 1p)"
      [ -n "$src" ] || { echo "ERROR: $n not found inside Termux package $pkg"; find "$tmp/pkg-$pkg" -type f -o -type l | head -30; exit 1; }
      cp -L "$src" "$dest/$base"
      chmod 755 "$dest/$base"
      queue+=("$base")
    fi

    if [ "$n" != "$base" ]; then
      patchelf --replace-needed "$n" "$base" "$dest/$cur"
    fi
  done
done

# Drop Termux-specific search paths so only LD_LIBRARY_PATH (set by the app) is used.
for f in "$dest"/*.so; do patchelf --remove-rpath "$f" || true; done

echo "final dependencies:"
for f in "$dest"/*.so; do echo "  $(basename "$f"): $(readelf -d "$f" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' | tr '\n' ' ')"; done
ls -l "$dest"
