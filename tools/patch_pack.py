#!/usr/bin/env python3
"""Build OrangeGamesPack.zip as an earlier zip plus the given top-level paths.

    git show <commit>:OrangeGamesPack.zip > live.zip
    python tools/patch_pack.py live.zip pack.mcmeta modelengine_26_4 ...

build.py packs the whole checkout, so its result also depends on the checkout's line
endings and on every commit since the last release. This keeps each entry of the
earlier zip byte for byte and only replaces or adds the paths named here. Text goes in
with LF, and the zip is written like build.py's, so the same input gives the same SHA-1.
"""
import hashlib
import io
import sys
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TEXT = {".json", ".mcmeta", ".vsh", ".fsh", ".glsl"}


def main(base, paths):
    with zipfile.ZipFile(base) as z:
        entries = {i.filename: z.read(i) for i in z.infolist()}
    before = dict(entries)
    for path in paths:
        source = REPO / path
        if not source.exists():
            sys.exit(f"no such path: {path}")
        entries = {n: d for n, d in entries.items() if n != path and not n.startswith(path + "/")}
        for f in sorted(source.rglob("*")) if source.is_dir() else [source]:
            if f.is_file():
                data = f.read_bytes()
                entries[f.relative_to(REPO).as_posix()] = data.replace(b"\r\n", b"\n") if f.suffix in TEXT else data
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as z:
        for name in sorted(entries):
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.external_attr = 0o644 << 16
            z.writestr(info, entries[name], zipfile.ZIP_DEFLATED)
    (REPO / "OrangeGamesPack.zip").write_bytes(buffer.getvalue())
    for label, names in (("added", entries.keys() - before.keys()), ("removed", before.keys() - entries.keys()),
                         ("changed", {n for n in entries.keys() & before.keys() if entries[n] != before[n]})):
        print(f"{label}: {len(names)}", *sorted(names), sep="\n  ")
    print(f"{len(entries)} files, {buffer.getbuffer().nbytes} bytes\nsha1: {hashlib.sha1(buffer.getvalue()).hexdigest()}")


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2:])
