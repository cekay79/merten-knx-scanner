#!/usr/bin/env python3
"""Publish a signed Android update: publish-ota.py [notes [apk_path]]."""

import datetime
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
BUILD_GRADLE = REPO_ROOT / "app" / "build.gradle.kts"
DEFAULT_APK = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
APP_ID = "de.cekay.mertenknx"


def run(cmd, *, input_text=None, env=None) -> str:
    return subprocess.check_output(
        cmd, cwd=REPO_ROOT, input=input_text, env=env, encoding="utf-8"
    ).strip()


def extract_build_info() -> tuple[int, str, str]:
    text = BUILD_GRADLE.read_text(encoding="utf-8")
    vc = int(re.search(r"versionCode\s*=\s*(\d+)", text).group(1))
    vn = re.search(r'versionName\s*=\s*"([^"]+)"', text).group(1)
    repo = re.search(r'GITHUB_REPO",\s*"\\"([^"]+)\\""', text).group(1)
    return vc, vn, repo


def verify_apk(path: Path, code: int, name: str) -> set[str]:
    certs = run(["apksigner", "verify", "--print-certs", path])
    signers = set(re.findall(
        r"^signer #\d+ certificate sha-256 digest: ([0-9a-f]{64})$", certs.lower(), re.M
    ))
    if not signers:
        raise SystemExit(f"{path.name}: missing signing certificate")
    badging = run(["aapt", "dump", "badging", path])
    package = re.search(
        r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", badging, re.M
    )
    if not package or package.groups() != (APP_ID, str(code), name):
        raise SystemExit(f"{path.name}: expected {APP_ID} version {name} ({code})")
    if re.search(r"^application-debuggable\b", badging, re.M):
        raise SystemExit(f"{path.name}: debuggable APK")
    return signers


def check_main():
    sha = os.environ.get("GITHUB_SHA")
    if sha or os.environ.get("GITHUB_ACTIONS"):
        main = run(["git", "ls-remote", "--exit-code", "origin", "refs/heads/main"]).split()[0]
        if sha != main or sha != run(["git", "rev-parse", "HEAD"]):
            raise SystemExit("Release must be built from the current origin/main commit")


def main():
    notes = sys.argv[1] if len(sys.argv) > 1 else "Signed Antigravity OTA Build"
    apk_path = Path(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_APK
    code, name, repo = extract_build_info()
    apk_name = f"{repo.split('/')[-1]}.apk"
    title = f"Build #{code} (v{name})"
    url = f"https://github.com/{repo}/raw/ota/{apk_name}?v={code}"

    run(["git", "fetch", "--no-tags", "origin", "refs/heads/ota"])
    parent = run(["git", "rev-parse", "FETCH_HEAD"])
    old = json.loads(run(["git", "show", f"{parent}:ota-manifest.json"]))
    if old["apkFileName"] != apk_name or code <= old["versionCode"]:
        raise SystemExit("Expected the existing OTA filename and a higher versionCode")

    with tempfile.TemporaryDirectory() as tmp:
        previous, candidate = Path(tmp) / "previous.apk", Path(tmp) / "candidate.apk"
        with previous.open("wb") as out:
            subprocess.run(["git", "cat-file", "blob", f"{parent}:{apk_name}"],
                           cwd=REPO_ROOT, stdout=out, check=True)
        shutil.copyfile(apk_path, candidate)
        signers = verify_apk(previous, old["versionCode"], old["versionName"])
        if verify_apk(candidate, code, name) != signers:
            raise SystemExit("Signing certificate differs from the published APK")

        manifest = {
            "versionCode": code,
            "versionName": name,
            "title": title,
            "notes": notes,
            "apkFileName": apk_name,
            "apkSizeBytes": candidate.stat().st_size,
            "apkDownloadUrl": url,
            "publishedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        }
        apk_blob = run(["git", "hash-object", "-w", candidate])
        manifest_blob = run(["git", "hash-object", "-w", "--stdin"],
                            input_text=json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")

        # Keep every other OTA file and leave the caller's checkout and index untouched.
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(tmp) / "index"))
        run(["git", "read-tree", parent], env=env)
        for filename, blob in [(apk_name, apk_blob), ("ota-manifest.json", manifest_blob)]:
            run(["git", "update-index", "--cacheinfo", f"100644,{blob},{filename}"], env=env)
        tree = run(["git", "write-tree"], env=env)

    commit = run(["git", "commit-tree", tree, "-p", parent, "-m", f"OTA {title}: {notes}"])
    check_main()
    run(["git", "push", "origin", f"{commit}:refs/heads/ota"])
    print(f"Published {title} ({manifest['apkSizeBytes'] // 1024} KB) -> {url}")


if __name__ == "__main__":
    main()
