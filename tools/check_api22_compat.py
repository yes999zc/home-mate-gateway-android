#!/usr/bin/env python3
"""Static bytecode verifier for Android 5.1 (API 22) compatibility.

Inspects compiled .class files with `javap -c -p` to ensure javac targeting
modern JDKs/Android SDKs never silently emits Java 8+ / API 24+ bytecode calls
that crash Android 5.x/6.x (API 21-23) with NoSuchMethodError or NoClassDefFoundError
(e.g., ConcurrentHashMap.keySet():KeySetView, java.util.Base64, java.time.*, etc.).
"""
import glob
import os
import re
import subprocess
import sys

HAZARDS = [
    ("ConcurrentHashMap$KeySetView", re.compile(r"ConcurrentHashMap\$KeySetView")),
    ("java.util.Base64", re.compile(r"java/util/Base64")),
    ("java.time", re.compile(r"java/time/")),
    ("java.util.Optional", re.compile(r"java/util/Optional")),
    ("java.util.stream", re.compile(r"java/util/stream/")),
    ("Map.getOrDefault", re.compile(r"Map\.getOrDefault:")),
    ("Map.computeIfAbsent", re.compile(r"Map\.computeIfAbsent:")),
    ("Collection.removeIf", re.compile(r"Collection\.removeIf:")),
    ("Iterable.forEach", re.compile(r"Iterable\.forEach:")),
    ("String.isBlank", re.compile(r"java/lang/String\.isBlank")),
    ("String.strip", re.compile(r"java/lang/String\.strip")),
    ("java.nio.file", re.compile(r"java/nio/file/")),
    ("Process.isAlive", re.compile(r"java/lang/Process\.isAlive")),
    ("Process.waitFor(long,TimeUnit)", re.compile(r"java/lang/Process\.waitFor:\(J")),
    ("Process.destroyForcibly", re.compile(r"java/lang/Process\.destroyForcibly")),
    ("Objects.requireNonNullElse", re.compile(r"java/util/Objects\.requireNonNullElse")),
    ("Buffer covariant return (API 29+)", re.compile(r"java/nio/(?:Byte|Char|Short|Int|Long|Float|Double)Buffer\.(?:flip|position|limit|clear|rewind|mark|reset):\(.*\)Ljava/nio/(?:Byte|Char|Short|Int|Long|Float|Double)Buffer;")),
    ("List.of / List.copyOf", re.compile(r"java/util/List\.(?:of|copyOf):")),
    ("Map.of / Map.ofEntries / Map.copyOf", re.compile(r"java/util/Map\.(?:of|ofEntries|copyOf):")),
    ("Set.of / Set.copyOf", re.compile(r"java/util/Set\.(?:of|copyOf):")),
    ("String.join", re.compile(r"java/lang/String\.join:")),
    ("Map.putIfAbsent", re.compile(r"java/util/Map\.putIfAbsent:")),
    ("File.toPath", re.compile(r"java/io/File\.toPath:")),
]


def main() -> int:
    classes_dir = sys.argv[1] if len(sys.argv) > 1 else os.path.join("build", "intermediates", "classes")
    if not os.path.isdir(classes_dir):
        print(f"ERROR: classes directory not found: {classes_dir}", file=sys.stderr)
        return 2
    classes = sorted(glob.glob(os.path.join(classes_dir, "**", "*.class"), recursive=True))
    if not classes:
        print(f"ERROR: no .class files found under {classes_dir}", file=sys.stderr)
        return 2

    hits = []
    for i in range(0, len(classes), 40):
        batch = classes[i:i + 40]
        out = subprocess.check_output(["javap", "-c", "-p"] + batch, text=True, stderr=subprocess.DEVNULL)
        cur_cls = ""
        for line in out.splitlines():
            if line.startswith(("public ", "final ", "class ", "abstract ")):
                cur_cls = line.strip()
            for name, pat in HAZARDS:
                if pat.search(line):
                    hits.append((name, cur_cls, line.strip()))

    if hits:
        print(f"FAIL: Found {len(hits)} Android 5.1 (API 22) bytecode hazard(s):", file=sys.stderr)
        for name, cls, line in hits:
            print(f"  [{name}] {cls} -> {line}", file=sys.stderr)
        return 1

    print(f"PASS: API 22 bytecode audit clean across {len(classes)} compiled classes.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
