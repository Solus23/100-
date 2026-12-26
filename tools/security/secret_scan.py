#!/usr/bin/env python3
"""TELEVAULT secret gate.

Scans source trees and compiled APKs for accidentally committed privileged
credentials. Reports only pattern category + location — never matched text.

Usage:
  secret_scan.py source [ROOT]   # scan a source tree (default: repo root)
  secret_scan.py apk <apk-path>  # scan every entry of an APK zip

Exit 1 on any hit. Public client configuration is deliberately NOT flagged:
the Firebase web/API client id (AIza...) in google-services.json is a
restricted public identifier required by the Firebase client SDK, and the
Android *debug* keystore passwords in build.gradle.kts are the standard
public Android debug passwords for the committed debug.keystore (debug
signing only — see the warning comment there). Test fixtures/directories
are excluded from source scans (CI uses throwaway TEST_SECRET values).
"""
import os
import re
import sys
import zipfile

PATTERNS = {
    "PRIVATE_KEY_BLOCK": re.compile(r"BEGIN [A-Z ]*PRIVATE KEY"),
    "CONN_STRING_WITH_PASSWORD": re.compile(
        r"(?:postgres(?:ql)?|mysql|mongodb(?:\+srv)?)://[^/\s'\"]+:[^/\s'\"]+@[^/\s'\"]*"
    ),
    "HARDCODED_SECRET_ASSIGN": re.compile(
        r"(VAULT_API_SECRET|TG_API_HASH|TG_SESSION_STRING|SUPABASE_SERVICE_ROLE_KEY|"
        r"service[_-]?role[_-]?key|api[_-]?hash)\s*[:=]\s*[\"'][^\"']{8,}[\"']",
        re.I,
    ),
    "JWT_LITERAL": re.compile(r"eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"),
    "GENERIC_PASSWORD_ASSIGN": re.compile(
        r"(?:storePassword|keyPassword|password)\s*[:=]\s*[\"']([^\"']+)[\"']", re.I
    ),
    "TELEGRAM_SESSION_LITERAL": re.compile(
        r"(?:session|string)\w*\s*[:=]\s*[\"']1[A-Za-z0-9_\-]{100,}[\"']", re.I
    ),
}

# Matched strings that are placeholders / throwaway CI infrastructure.
ALLOW_SUBSTRINGS = ("<", "127.0.0.1", "localhost", "example.com", "your-", "placeholder")
# The one documented public value: Android debug keystore password.
ALLOW_PASSWORD_VALUES = {"android"}

SOURCE_EXTS = {
    ".kt", ".java", ".js", ".mjs", ".ts", ".json", ".yml", ".yaml", ".xml",
    ".kts", ".gradle", ".properties", ".sql", ".toml", ".sh", ".py", ".env.example",
}
SKIP_DIRS = {".git", "node_modules", "build", ".gradle", ".next", "dist"}
SKIP_FILES = {"google-services.json", "debug.keystore"}


def is_allowed(name, match_text, groups=()):
    if name == "GENERIC_PASSWORD_ASSIGN":
        return bool(groups) and groups[0] in ALLOW_PASSWORD_VALUES
    return any(s in match_text for s in ALLOW_SUBSTRINGS)


def scan_text(text, where, hits):
    for name, rx in PATTERNS.items():
        for m in rx.finditer(text):
            if is_allowed(name, m.group(0), m.groups()):
                continue
            line = text.count("\n", 0, m.start()) + 1
            hits.append(f"{where}:{line} {name}")


def scan_source(root):
    hits = []
    for dirpath, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        # Test fixtures use throwaway secrets by design; never scan them.
        if "src/test" in dirpath or "/tests" in dirpath or dirpath.endswith("tests"):
            dirs[:] = []
            continue
        for fn in files:
            if fn in SKIP_FILES:
                continue
            if fn == ".env":
                hits.append(f"{os.path.join(dirpath, fn)}:1 COMMITTED_ENV_FILE")
                continue
            ext = os.path.splitext(fn)[1]
            if ext not in SOURCE_EXTS and fn != ".env.example":
                continue
            path = os.path.join(dirpath, fn)
            try:
                with open(path, errors="ignore") as fh:
                    scan_text(fh.read(), path, hits)
            except OSError:
                continue
    return hits


def scan_apk(path):
    hits = []
    with zipfile.ZipFile(path) as zf:
        dex = bytearray()
        for name in zf.namelist():
            try:
                data = zf.read(name)
            except (KeyError, OSError):
                continue
            if name.endswith(".dex"):
                dex.extend(data)
                continue
            scan_text(data.decode("utf-8", "ignore"), f"apk:{name}", hits)
    scan_bytes = bytes(dex).decode("utf-8", "ignore")
    scan_text(scan_bytes, "apk:classes.dex", hits)
    return hits


def main(argv):
    if len(argv) < 2 or argv[1] not in ("source", "apk"):
        print(__doc__)
        return 2
    if argv[1] == "source":
        root = argv[2] if len(argv) > 2 else "."
        hits = scan_source(root)
    else:
        if len(argv) < 3:
            print("apk path required", file=sys.stderr)
            return 2
        hits = scan_apk(argv[2])
    for h in hits:
        print("SECRET-SCAN HIT", h)
    print(f"secret-scan: {len(hits)} hit(s)")
    return 1 if hits else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
