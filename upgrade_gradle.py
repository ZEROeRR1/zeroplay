#!/usr/bin/env python3
"""
upgrade_gradle.py - Automatically upgrade the Gradle Wrapper in an Android/Gradle project.

Uses only the Python standard library (works on Linux, macOS, Windows, and Termux).

Examples:
    python upgrade_gradle.py                    # Upgrade to latest stable in current major line (e.g. 8.x)
    python upgrade_gradle.py --version 8.14.4   # Upgrade to a specific Gradle version
    python upgrade_gradle.py --latest           # Upgrade to the newest stable Gradle release overall
    python upgrade_gradle.py --dry-run          # Preview changes without modifying files
    python upgrade_gradle.py --properties-only  # Only update gradle-wrapper.properties (ideal for CI/GitHub Actions)
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import re
import shutil
import stat
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path
from typing import Optional, Tuple

SERVICES_CURRENT_URL = "https://services.gradle.org/versions/current"
SERVICES_ALL_URL = "https://services.gradle.org/versions/all"
DIST_BASE_URL = "https://services.gradle.org/distributions"
FALLBACK_GRADLE_8_VERSION = "8.14.4"

DIST_URL_RE = re.compile(
    r"^(distributionUrl\s*=\s*)(.+?gradle-)(\d+\.\d+(?:\.\d+)?)(-(?:bin|all)\.zip)\s*$"
)
SHA256_RE = re.compile(r"^(distributionSha256Sum\s*=\s*)(.+?)\s*$")
SEMVER_RE = re.compile(r"^(\d+)\.(\d+)(?:\.(\d+))?$")


def parse_semver(version: str) -> Tuple[int, int, int]:
    match = SEMVER_RE.match(version.strip())
    if not match:
        raise ValueError(f"Invalid Gradle version format: {version!r} (expected e.g. 8.14.4)")
    major = int(match.group(1))
    minor = int(match.group(2))
    patch = int(match.group(3) or 0)
    return (major, minor, patch)


def http_get_text(url: str, timeout: int = 15) -> str:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "upgrade-gradle-py/1.0"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8").strip()


def fetch_latest_overall() -> str:
    data = json.loads(http_get_text(SERVICES_CURRENT_URL))
    version = data.get("version")
    if not version:
        raise RuntimeError("Could not read 'version' from Gradle versions API.")
    return str(version)


def fetch_latest_in_major(major: int) -> str:
    entries = json.loads(http_get_text(SERVICES_ALL_URL))
    candidates = []
    for item in entries:
        ver = str(item.get("version", ""))
        # Skip snapshots, release candidates, milestones, and broken builds
        if item.get("snapshot") or item.get("rcFor") or item.get("milestoneFor") or item.get("broken"):
            continue
        if not SEMVER_RE.match(ver):
            continue
        parsed = parse_semver(ver)
        if parsed[0] == major:
            candidates.append((parsed, ver))
    if not candidates:
        raise RuntimeError(f"No stable Gradle {major}.x release found from Gradle API.")
    candidates.sort(key=lambda x: x[0])
    return candidates[-1][1]


def fetch_distribution_sha256(version: str, dist_type: str) -> Optional[str]:
    url = f"{DIST_BASE_URL}/gradle-{version}-{dist_type}.zip.sha256"
    try:
        sha = http_get_text(url, timeout=15).split()[0]
        if re.fullmatch(r"[0-9a-fA-F]{64}", sha):
            return sha.lower()
    except (urllib.error.URLError, TimeoutError, IndexError, ValueError):
        return None
    return None


def find_wrapper_properties(start_dir: Path) -> Path:
    current = start_dir.resolve()
    for candidate_root in [current, *current.parents]:
        props = candidate_root / "gradle" / "wrapper" / "gradle-wrapper.properties"
        if props.is_file():
            return props
    raise FileNotFoundError(
        f"Could not find gradle/wrapper/gradle-wrapper.properties starting from {current}"
    )


def read_current_wrapper_info(props_path: Path) -> Tuple[str, str, bool]:
    text = props_path.read_text(encoding="utf-8")
    current_version = None
    dist_type = "bin"
    has_sha256 = False

    for line in text.splitlines():
        m = DIST_URL_RE.match(line.strip())
        if m:
            current_version = m.group(3)
            dist_type = "all" if m.group(4).startswith("-all") else "bin"
        if SHA256_RE.match(line.strip()):
            has_sha256 = True

    if not current_version:
        raise RuntimeError(f"Could not parse distributionUrl in {props_path}")
    return current_version, dist_type, has_sha256


def update_wrapper_properties(
    props_path: Path,
    target_version: str,
    dist_type: str,
    sha256: Optional[str],
    dry_run: bool = False,
) -> Tuple[str, str]:
    original = props_path.read_text(encoding="utf-8")
    newline = "\r\n" if "\r\n" in original else "\n"
    lines = original.splitlines()

    new_lines = []
    updated_url = False
    updated_sha = False

    for line in lines:
        stripped = line.strip()
        m_url = DIST_URL_RE.match(stripped)
        if m_url:
            prefix = m_url.group(1)
            new_url = f"https\\://services.gradle.org/distributions/gradle-{target_version}-{dist_type}.zip"
            new_lines.append(f"{prefix}{new_url}")
            updated_url = True
            continue

        m_sha = SHA256_RE.match(stripped)
        if m_sha:
            if sha256:
                new_lines.append(f"{m_sha.group(1)}{sha256}")
            else:
                # Remove stale checksum so Gradle doesn't fail verifying the new zip against the old hash
                print("Note: Could not fetch new SHA-256; removing stale distributionSha256Sum.")
            updated_sha = True
            continue

        new_lines.append(line)

    if not updated_url:
        raise RuntimeError(f"Failed to locate distributionUrl line in {props_path}")

    updated = newline.join(new_lines) + (newline if original.endswith(("\n", "\r")) else "")

    if not dry_run:
        props_path.write_text(updated, encoding="utf-8")

    return original, updated


def run_gradle_wrapper(project_root: Path, target_version: str, dist_type: str, verify: bool) -> bool:
    is_windows = platform.system().lower().startswith("win")
    gradlew = project_root / ("gradlew.bat" if is_windows else "gradlew")

    if not gradlew.is_file():
        print(f"Skipping wrapper regeneration: {gradlew.name} not found in {project_root}.")
        return False

    if shutil.which("java") is None and not os.environ.get("JAVA_HOME"):
        print("Skipping local ./gradlew run: Java (JDK) is not installed on this machine.")
        print("gradle-wrapper.properties is already updated and ready to push to GitHub Actions.")
        return False

    if not is_windows:
        # Ensure gradlew is executable
        mode = gradlew.stat().st_mode
        if not (mode & stat.S_IXUSR):
            gradlew.chmod(mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    base_cmd = [str(gradlew)] if is_windows else [str(gradlew)]
    wrapper_cmd = [
        *base_cmd,
        "wrapper",
        f"--gradle-version={target_version}",
        f"--distribution-type={dist_type}",
    ]

    print(f"Running: {' '.join(wrapper_cmd)}")
    res = subprocess.run(wrapper_cmd, cwd=project_root)
    if res.returncode != 0:
        print(f"Warning: '{gradlew.name} wrapper' exited with code {res.returncode}.", file=sys.stderr)
        return False

    if verify:
        print(f"Verifying with: {gradlew.name} --version")
        subprocess.run([*base_cmd, "--version"], cwd=project_root, check=False)

    return True


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Automatically upgrade Gradle Wrapper in your project."
    )
    parser.add_argument(
        "--project-dir",
        type=Path,
        default=Path.cwd(),
        help="Path to the Gradle project root (defaults to current directory).",
    )
    parser.add_argument(
        "--version",
        dest="target_version",
        default=None,
        help="Exact Gradle version to upgrade to (e.g., 8.14.4).",
    )
    parser.add_argument(
        "--latest",
        action="store_true",
        help="Upgrade to the newest stable Gradle release overall (may cross major versions, e.g. 8.x -> 9.x).",
    )
    parser.add_argument(
        "--dist",
        choices=["bin", "all"],
        default=None,
        help="Gradle distribution type (defaults to keeping your current setting).",
    )
    parser.add_argument(
        "--properties-only",
        action="store_true",
        help="Only update gradle-wrapper.properties without running ./gradlew wrapper.",
    )
    parser.add_argument(
        "--no-verify",
        action="store_true",
        help="Skip running './gradlew --version' after upgrading.",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Show what would change without writing any files or running Gradle.",
    )
    args = parser.parse_args()

    try:
        props_path = find_wrapper_properties(args.project_dir)
        project_root = props_path.parents[2]
        current_version, current_dist, has_sha256 = read_current_wrapper_info(props_path)
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    dist_type = args.dist or current_dist
    current_major = parse_semver(current_version)[0]

    # Resolve target version
    if args.target_version:
        try:
            parse_semver(args.target_version)
        except ValueError as exc:
            print(f"Error: {exc}", file=sys.stderr)
            return 1
        target_version = args.target_version.strip()
    elif args.latest:
        try:
            print("Checking latest stable Gradle version online...")
            target_version = fetch_latest_overall()
        except Exception as exc:
            print(f"Error fetching latest Gradle version: {exc}", file=sys.stderr)
            return 1
    else:
        try:
            print(f"Checking latest stable Gradle {current_major}.x release online...")
            target_version = fetch_latest_in_major(current_major)
        except Exception as exc:
            if current_major == 8:
                print(
                    f"Warning: Could not reach services.gradle.org ({exc}). "
                    f"Falling back to {FALLBACK_GRADLE_8_VERSION}."
                )
                target_version = FALLBACK_GRADLE_8_VERSION
            else:
                print(f"Error fetching Gradle {current_major}.x version: {exc}", file=sys.stderr)
                return 1

    print(f"Project root:    {project_root}")
    print(f"Wrapper file:    {props_path.relative_to(project_root)}")
    print(f"Current Gradle:  {current_version} ({current_dist})")
    print(f"Target Gradle:   {target_version} ({dist_type})")

    if current_version == target_version and current_dist == dist_type:
        print("Gradle is already at the target version and distribution type. Nothing to do.")
        return 0

    sha256 = None
    if has_sha256:
        print(f"Fetching official SHA-256 checksum for gradle-{target_version}-{dist_type}.zip...")
        sha256 = fetch_distribution_sha256(target_version, dist_type)

    if args.dry_run:
        _, preview = update_wrapper_properties(props_path, target_version, dist_type, sha256, dry_run=True)
        print("\n--- Dry Run: updated gradle-wrapper.properties ---")
        print(preview)
        return 0

    backup_path = props_path.with_suffix(".properties.bak")
    shutil.copy2(props_path, backup_path)

    try:
        update_wrapper_properties(props_path, target_version, dist_type, sha256, dry_run=False)
        print(f"Updated {props_path.relative_to(project_root)} to Gradle {target_version}.")

        if not args.properties_only:
            run_gradle_wrapper(
                project_root=project_root,
                target_version=target_version,
                dist_type=dist_type,
                verify=not args.no_verify,
            )
    except Exception as exc:
        print(f"Upgrade failed ({exc}); restoring original gradle-wrapper.properties.", file=sys.stderr)
        shutil.copy2(backup_path, props_path)
        return 1
    finally:
        if backup_path.exists():
            backup_path.unlink()

    print("\nDone! Review 'git diff' and commit the updated Gradle wrapper files.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
