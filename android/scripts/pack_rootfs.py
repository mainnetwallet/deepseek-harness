#!/usr/bin/env python3
"""Pack an extracted root filesystem into the two assets the Android app understands.

  rootfs.zip             regular files, deflated
  rootfs.manifest.jsonl  {"t":"f|d|l","p":relative path,"m":mode,"l":symlink target}

usage: pack_rootfs.py <rootfs dir> <output dir>
"""
import json
import os
import stat
import sys
import zipfile


def main() -> None:
    root, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    counts = {"f": 0, "d": 0, "l": 0, "skipped": 0}

    with open(os.path.join(out, "rootfs.manifest.jsonl"), "w", encoding="utf-8") as manifest, \
            zipfile.ZipFile(os.path.join(out, "rootfs.zip"), "w", zipfile.ZIP_DEFLATED, compresslevel=9) as zf:

        def emit(entry: dict) -> None:
            manifest.write(json.dumps(entry, ensure_ascii=False) + "\n")

        for dirpath, dirnames, filenames in os.walk(root, topdown=True, followlinks=False):
            rel_dir = os.path.relpath(dirpath, root)
            rel_dir = "" if rel_dir == "." else rel_dir

            kept = []
            for d in sorted(dirnames):
                path = os.path.join(dirpath, d)
                rel = os.path.join(rel_dir, d)
                st = os.lstat(path)
                if stat.S_ISLNK(st.st_mode):
                    emit({"t": "l", "p": rel, "l": os.readlink(path)})
                    counts["l"] += 1
                else:
                    emit({"t": "d", "p": rel, "m": stat.S_IMODE(st.st_mode)})
                    counts["d"] += 1
                    kept.append(d)
            dirnames[:] = kept  # never descend into symlinked directories

            for f in sorted(filenames):
                path = os.path.join(dirpath, f)
                rel = os.path.join(rel_dir, f)
                st = os.lstat(path)
                if stat.S_ISLNK(st.st_mode):
                    emit({"t": "l", "p": rel, "l": os.readlink(path)})
                    counts["l"] += 1
                elif stat.S_ISREG(st.st_mode):
                    zf.write(path, arcname=rel)
                    emit({"t": "f", "p": rel, "m": stat.S_IMODE(st.st_mode)})
                    counts["f"] += 1
                else:
                    counts["skipped"] += 1  # sockets, fifos, device nodes

    print("packed: %(f)d files, %(d)d dirs, %(l)d symlinks, %(skipped)d skipped" % counts)


if __name__ == "__main__":
    main()
