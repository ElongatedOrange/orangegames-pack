#!/usr/bin/env python3
"""Check the shader overlays: ranges in pack.mcmeta, and that every shader compiles.

    python tools/check_shaders.py              ranges, then compile for 26.3 and 26.4.1
    python tools/check_shaders.py --ranges     ranges only (needs nothing installed)

A shader written for one Minecraft version does not compile on the next, and one
failing shader makes the client drop the whole pack. So only the overlay of the newest
version may be open-ended, and from format 89 on (26.3, where shaders started to change
with nearly every version) each overridden shader has exactly one overlay per format.
Older formats are settled: those overlays are stacked, the last one wins, and what they
give each format is listed in SETTLED. Change that list only on purpose.

The compile step runs the client's own pipeline list (every define set it uses) through
the client's own compiler library. It finds both in the Gradle cache of a Fabric project
for that version, works offline, and skips a version that is not there.
"""
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SPLIT = 89
OPEN = 999
CLIENTS = {"26.3": 97, "26.4.1": 104}      # Minecraft version -> its pack format
LAST = 200                                 # far enough above any real format
SETTLED = {
    "entity": [(55, 62, "modelengine_1_21_5"), (63, 83, "modelengine_1_21_6"),
               (84, 87, "modelengine_26_1"), (88, 88, "modelengine_26_2")],
    "item": [(84, 87, "ogfx_26_1"), (88, 88, "ogfx_26_2")],
    "rendertype_entity_translucent": [(36, 88, "modelengine_1_21_2")],
    "rendertype_item_entity_translucent_cull": [(64, 64, "ogfx_1_21_8"), (75, 83, "ogfx_1_21_11")],
    "rendertype_text": [(9, 45, "betterhud_1_21_2"), (46, 55, "betterhud_1_21_4"), (56, 74, "betterhud_1_21_6"),
                        (75, 83, "betterhud_1_21_11"), (84, 87, "betterhud_26_1")],
    "text": [(88, 88, "betterhud_26_2")],
}


def core(directory):
    return directory / "assets/minecraft/shaders/core"


def overlays():
    return json.loads((REPO / "pack.mcmeta").read_text(encoding="utf-8"))["overlays"]["entries"]


def spans(entries, shader):
    """[(first, last, overlay)] as the client sees it: the last matching entry wins."""
    found = []
    for fmt in range(1, LAST + 1):
        names = [e["directory"] for e in entries if e["min_format"] <= fmt <= e["max_format"]
                 and (core(REPO / e["directory"]) / f"{shader}.vsh").is_file()]
        if not names:
            continue
        if found and found[-1][1] == fmt - 1 and found[-1][2] == names[-1]:
            found[-1] = (found[-1][0], fmt, names[-1])
        else:
            found.append((fmt, fmt, names[-1]))
    return found


def range_problems(entries):
    problems = []
    shaders = {}
    for e in entries:
        first, last, name = e["min_format"], e["max_format"], e["directory"]
        old = e["formats"]
        old = (old["min_inclusive"], old["max_inclusive"]) if isinstance(old, dict) else tuple(old)
        if old != (first, last):
            problems.append(f"{name}: formats {old} but min_format/max_format {(first, last)}")
        if not (REPO / name).is_dir():
            problems.append(f"{name}: no such directory")
            continue
        files = list(core(REPO / name).glob("*.*sh"))
        for f in files:
            if first >= SPLIT and not (f.with_suffix(".vsh").is_file() and f.with_suffix(".fsh").is_file()):
                problems.append(f"{name}: {f.stem} needs both stages, or a mod's other half may not link")
        for shader in {f.stem for f in files}:
            shaders.setdefault(shader, []).append((first, last, name))
        if files and last >= SPLIT and first < SPLIT:
            problems.append(f"{name}: starts at {first} but reaches past 26.2 (format 88)")
    for d in REPO.iterdir():
        if d.is_dir() and core(d).is_dir() and d.name not in {e["directory"] for e in entries}:
            problems.append(f"{d.name}: has shaders but is not in pack.mcmeta")
    for shader, where in sorted(shaders.items()):
        settled = [s for s in spans(entries, shader) if s[0] < SPLIT]
        if settled != SETTLED.get(shader, []):
            problems.append(f"{shader}: formats up to 88 changed: {settled}")
        newer = sorted(w for w in where if w[1] >= SPLIT)
        if not newer:
            continue        # not used by the game any more
        expected = SPLIT
        for first, last, name in newer:
            if first != expected:
                problems.append(f"{shader}: {name} starts at {first}, expected {expected} ({'overlap' if first < expected else 'gap'})")
            if last >= OPEN and name != newer[-1][2]:
                problems.append(f"{shader}: {name} is open-ended but is not the newest")
            expected = last + 1
        if newer[-1][1] != OPEN:
            problems.append(f"{shader}: the newest overlay must reach {OPEN}")
    return problems


def libraries(version, cache):
    info = json.loads((cache / "fabric-loom" / version / "mojang_minecraft_info.json").read_text(encoding="utf-8"))
    for library in info["libraries"]:
        parts = library["name"].split(":")
        if len(parts) > 3 and not (parts[3] == "natives-windows" and os.name == "nt"
                                   or parts[3] == "natives-linux" and sys.platform == "linux"
                                   or parts[3] == "natives-macos-arm64" and sys.platform == "darwin"):
            continue
        folder = cache / "modules-2/files-2.1" / parts[0] / parts[1] / parts[2]
        yield from folder.glob("*/" + "-".join(parts[1:]) + ".jar")


def compile_all(version, entries, roots=()):
    """True or False, None when this version's client is not in the Gradle cache."""
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"
    client = cache / "fabric-loom" / version / "minecraft-client.jar"
    if not client.is_file():
        return None
    fmt = CLIENTS[version]
    used = [str(core(REPO / e["directory"])) for e in entries
            if e["min_format"] <= fmt <= e["max_format"] and core(REPO / e["directory"]).is_dir()]
    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else "java"
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        prefix = "assets/minecraft/shaders/"
        with zipfile.ZipFile(client) as z:
            for name in z.namelist():
                if name.startswith(prefix) and not name.endswith("/"):
                    target = Path(tmp) / name[len(prefix):]
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(z.read(name))
        path = os.pathsep.join(map(str, [client, *libraries(version, cache)]))
        return subprocess.run([str(java), "--enable-native-access=ALL-UNNAMED",
                               f"-Dorg.lwjgl.system.SharedLibraryExtractPath={tmp}/natives", "-cp", path,
                               str(REPO / "tools/ShaderCompileCheck.java"), tmp, *(roots or used)], cwd=tmp).returncode == 0


def main():
    entries = overlays()
    problems = range_problems(entries)
    for p in problems:
        print("FAIL", p)
    print(f"ranges: {len(entries)} overlays, {len(problems)} problems")
    good = not problems
    if "--ranges" not in sys.argv:
        for version in CLIENTS:
            print(f"-- compile for {version} (format {CLIENTS[version]})", flush=True)
            result = compile_all(version, entries)
            if result is None:
                print("   skipped: no such client in the Gradle cache")
            good = good and result is not False
    sys.exit(0 if good else 1)


if __name__ == "__main__":
    main()
