#!/usr/bin/env python3
"""Metadata-only APK inspection. Never modifies or installs the input APK."""
from __future__ import annotations
import argparse, hashlib, json, re, shutil, subprocess, sys, zipfile, zlib
from pathlib import Path

EXPECTED_PACKAGE = "com.samsung.android.game.gametools"
REPORT_SCHEMA = 2

def run(args: list[str]) -> str:
    p = subprocess.run(args, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if p.returncode:
        raise RuntimeError(f"Command failed ({p.returncode}): {' '.join(args)}\n{p.stdout}")
    return p.stdout

def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()

def inspect_dex(data: bytes, name: str) -> dict:
    if len(data) < 112 or data[:4] != b"dex\n" or data[7:8] != b"\0":
        raise RuntimeError(f"{name}: invalid DEX magic/header")
    version = data[4:7].decode("ascii", errors="strict")
    if not version.isdigit() or not (35 <= int(version) <= 41):
        raise RuntimeError(f"{name}: unsupported DEX version {version!r}")
    file_size = int.from_bytes(data[32:36], "little")
    header_size = int.from_bytes(data[36:40], "little")
    endian_tag = int.from_bytes(data[40:44], "little")
    if file_size != len(data) or header_size != 112 or endian_tag != 0x12345678:
        raise RuntimeError(f"{name}: inconsistent DEX header fields")
    expected_sig = hashlib.sha1(data[32:]).digest()
    expected_checksum = zlib.adler32(data[12:]) & 0xffffffff
    if data[12:32] != expected_sig:
        raise RuntimeError(f"{name}: DEX SHA-1 signature mismatch")
    if int.from_bytes(data[8:12], "little") != expected_checksum:
        raise RuntimeError(f"{name}: DEX Adler-32 checksum mismatch")
    return {"name": name, "version": version, "size_bytes": len(data),
            "header_size": header_size, "integrity": "valid"}

def parse_package_metadata(badging: str, expected_package: str) -> dict:
    line = next((x for x in badging.splitlines() if x.startswith("package:")), "")
    match = re.search(r"name='([^']+)'", line)
    if not match or match.group(1) != expected_package:
        raise RuntimeError(f"Unexpected package; expected {expected_package}. Found: {line}")
    code = re.search(r"versionCode='([^']*)'", line)
    name = re.search(r"versionName='([^']*)'", line)
    return {
        "package": match.group(1),
        "version_code": code.group(1) if code else None,
        "version_name": name.group(1) if name else None,
        "aapt_package_line": line,
    }

def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("apk", type=Path)
    ap.add_argument("--report", type=Path, default=Path("build/apk-inspection.json"))
    ap.add_argument("--expected-sha256")
    ap.add_argument("--expected-package", default=EXPECTED_PACKAGE)
    args = ap.parse_args()
    apk = args.apk.resolve()
    if not apk.is_file() or apk.suffix.lower() != ".apk":
        ap.error("Input must be an existing .apk file")
    for tool in ("aapt", "apktool", "apksigner"):
        if not shutil.which(tool):
            raise RuntimeError(f"Required tool not found on PATH: {tool}")

    digest = sha256(apk)
    if args.expected_sha256 and digest.lower() != args.expected_sha256.lower():
        raise RuntimeError("SHA-256 mismatch: refusing to inspect an unapproved APK")

    with zipfile.ZipFile(apk) as zf:
        entries = zf.infolist()
        names = [entry.filename for entry in entries]
        if len(names) != len(set(names)):
            raise RuntimeError("APK contains duplicate ZIP entries")
        bad_entry = zf.testzip()
        if bad_entry:
            raise RuntimeError(f"Corrupt ZIP entry: {bad_entry}")
        if "AndroidManifest.xml" not in names:
            raise RuntimeError("APK has no AndroidManifest.xml")
        dex_names = sorted(n for n in names if n == "classes.dex" or
                           (n.startswith("classes") and n.endswith(".dex") and n[7:-4].isdigit()))
        if not dex_names or "classes.dex" not in dex_names:
            raise RuntimeError("No primary classes.dex found")
        dex_reports = [inspect_dex(zf.read(name), name) for name in dex_names]

    badging = run(["aapt", "dump", "badging", str(apk)])
    package_metadata = parse_package_metadata(badging, args.expected_package)
    certs = run(["apksigner", "verify", "--print-certs", str(apk)])
    decode_dir = apk.parent / (apk.stem + ".inspection")
    if decode_dir.exists():
        shutil.rmtree(decode_dir)
    run(["apktool", "d", "-f", "-s", "-o", str(decode_dir), str(apk)])
    yaml_path = decode_dir / "apktool.yml"
    if not yaml_path.is_file():
        raise RuntimeError("Apktool did not produce apktool.yml")
    yaml_text = yaml_path.read_text(encoding="utf-8", errors="replace")
    min_sdk = next((line.split(":",1)[1].strip() for line in yaml_text.splitlines()
                    if line.strip().startswith("minSdkVersion:")), None)
    target_sdk = next((line.split(":",1)[1].strip() for line in yaml_text.splitlines()
                       if line.strip().startswith("targetSdkVersion:")), None)
    report = {
        "schema": REPORT_SCHEMA, "input_file": apk.name, "size_bytes": apk.stat().st_size,
        "sha256": digest, **package_metadata, "dex_entries": dex_reports,
        "dex_count": len(dex_reports), "min_sdk": min_sdk, "target_sdk": target_sdk,
        "signing_certificate_report": certs.strip(),
        "inspection_only": True, "modified": False, "installable": False
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    return 0

if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (RuntimeError, zipfile.BadZipFile, OSError, UnicodeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(2)
