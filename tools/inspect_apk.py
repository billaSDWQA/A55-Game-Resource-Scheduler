#!/usr/bin/env python3
"""Metadata-only APK inspection. Never modifies or installs the input APK."""
from __future__ import annotations
import argparse, hashlib, json, shutil, subprocess, sys, zipfile
from pathlib import Path

EXPECTED_PACKAGE = "com.samsung.android.game.gametools"
REPORT_SCHEMA = 1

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
        names = zf.namelist()
        if "AndroidManifest.xml" not in names:
            raise RuntimeError("APK has no AndroidManifest.xml")
        dex_files = sorted(n for n in names if n == "classes.dex" or
                           (n.startswith("classes") and n.endswith(".dex") and n[7:-4].isdigit()))
        if not dex_files or "classes.dex" not in dex_files:
            raise RuntimeError("No primary classes.dex found")
        if len(dex_files) != len(set(dex_files)):
            raise RuntimeError("Duplicate DEX entries")

    badging = run(["aapt", "dump", "badging", str(apk)])
    package_line = next((x for x in badging.splitlines() if x.startswith("package:")), "")
    if not package_line or f"name='{args.expected_package}'" not in package_line:
        raise RuntimeError(f"Unexpected package; expected {args.expected_package}. Found: {package_line}")
    certs = run(["apksigner", "verify", "--print-certs", str(apk)])
    # Decode only to a temporary directory; do not emit source or APK contents in the report.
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
        "sha256": digest, "package": args.expected_package, "dex_entries": dex_files,
        "dex_count": len(dex_files), "min_sdk": min_sdk, "target_sdk": target_sdk,
        "aapt_package_line": package_line, "signing_certificate_report": certs.strip(),
        "inspection_only": True, "modified": False, "installable": False
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    return 0

if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (RuntimeError, zipfile.BadZipFile, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(2)
