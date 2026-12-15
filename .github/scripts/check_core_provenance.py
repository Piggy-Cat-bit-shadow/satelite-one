#!/usr/bin/env python3
"""Assert that app/libs/libbox.aar really was built from the advertised core revision/version.

This is the CI twin of the Gradle `verifyCoreProvenance` task. It exists because
the app once advertised a core commit it did not contain: CORE_COMMIT was derived
from the sing-box checkout at APK-build time while constant.Version was baked in
at libbox-build time, so advancing the checkout in between silently mislabelled
the APK.

Two independent facts are checked:

  1. app/libs/libbox.provenance (written by build_libbox) records the revision and
     product version the core build used.
  2. The packaged libbox.so actually contains that revision and version as strings.

Both the revision and the product version must equal what this build intends to
ship. Since the sing-ffi migration the wrapper takes the version from the kernel's
`release/JIEJIE_VERSION` and the revision from the checked-out commit; the expected product version is the app's
`versionName` in version.properties, while the expected revision remains the full
40-char coreCommit passed on the command line.

A third fact was added after this gate was found to be satisfiable by an AAR that could
not build the APKs it was supposed to: EVERY ABI this app ships must have its own
`jni/<abi>/libbox.so`. The original rule asked "does any packaged libbox.so contain the
pin?", which answers YES for an x86_64-only AAR - and the arm64-v8a split still
assembles, installs and ships with no engine at all. Revision identity was never the
same question as per-ABI engine presence, and conflating them is how an engine-less
APK passed every gate.

Usage:
    check_core_provenance.py <libbox.aar> <libbox.provenance> <expected-sha>
                             [--expected-version VERSION]
                             [--version-properties version.properties]
                             [--abis arm64-v8a,x86_64]

`--expected-version` defaults to the `versionName=` entry in
`--version-properties` (default: ./version.properties).

Exit status is 0 only when every check passes.
"""
import argparse
import os
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from _zipcontent import aar_engine_abis, aar_engine_digest  # noqa: E402

# The ABIs this app produces APK splits for, from app/build.gradle.kts
# (`splits { abi { include("arm64-v8a", "x86_64") } }`). Overridable for a test or a
# future ABI list; the release workflow passes nothing and gets exactly these.
DEFAULT_ABIS = ("arm64-v8a", "x86_64")


def fail(message: str) -> "None":
    print(f"::error::{message}", file=sys.stderr)
    sys.exit(1)


def read_provenance(path: str) -> dict:
    if not os.path.isfile(path):
        fail(f"missing core provenance file: {path}")
    fields = {}
    with open(path, "r", encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or "=" not in line:
                continue
            key, value = line.split("=", 1)
            fields[key.strip()] = value.strip()
    return fields


def read_version_name(path: str) -> str:
    if not os.path.isfile(path):
        fail(f"missing version.properties: {path} (needed for the expected core version)")
    with open(path, "r", encoding="utf-8-sig") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            if key.strip() == "versionName":
                version = value.strip()
                if version:
                    return version
                fail(f"version.properties has an empty versionName: {path}")
    fail(f"version.properties has no versionName= entry: {path}")


def aar_contains(aar_path: str, needle: bytes) -> bool:
    """True when any packaged libbox.so contains `needle`."""
    if not os.path.isfile(aar_path):
        fail(f"missing AAR: {aar_path}")
    with zipfile.ZipFile(aar_path) as archive:
        targets = [n for n in archive.namelist() if n.endswith("libbox.so")]
        if not targets:
            fail(f"{aar_path} contains no libbox.so")
        for name in targets:
            with archive.open(name) as handle:
                overlap = b""
                while True:
                    chunk = handle.read(1 << 20)
                    if not chunk:
                        break
                    window = overlap + chunk
                    if needle in window:
                        return True
                    overlap = window[-(len(needle) - 1):] if len(needle) > 1 else b""
    return False


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Prove the AAR carries the advertised core revision and version, for every shipping ABI.",
    )
    parser.add_argument("aar")
    parser.add_argument("provenance")
    parser.add_argument("expected", help="the full 40-char core commit this build ships")
    parser.add_argument(
        "--expected-version",
        default=None,
        help="the core product version this build ships "
        "(default: versionName from --version-properties)",
    )
    parser.add_argument(
        "--version-properties",
        default="version.properties",
        help="version.properties whose versionName is the expected core version "
        "(default: ./version.properties)",
    )
    parser.add_argument(
        "--abis",
        default=",".join(DEFAULT_ABIS),
        help="comma-separated ABIs that must each carry their own engine "
        f"(default: {','.join(DEFAULT_ABIS)})",
    )
    args = parser.parse_args()

    aar_path, provenance_path, expected = args.aar, args.provenance, args.expected.strip()
    abis = tuple(a.strip() for a in args.abis.split(",") if a.strip())
    if args.expected_version is not None:
        expected_version = args.expected_version.strip()
    else:
        version_properties = args.version_properties
        if version_properties == "version.properties" and not os.path.isfile(version_properties):
            # Also work when invoked from another working directory with the default
            # relative path: resolve next to the repository this script belongs to.
            repository_default = os.path.join(
                os.path.dirname(os.path.dirname(HERE)), "version.properties"
            )
            if os.path.isfile(repository_default):
                version_properties = repository_default
        expected_version = read_version_name(version_properties)

    if not expected:
        fail("expected core revision is empty")
    if not expected_version:
        fail("expected core version is empty")
    if not abis:
        fail("no ABIs to check; a gate that checks nothing must not report success")

    fields = read_provenance(provenance_path)
    recorded_commit = fields.get("commit", "")
    recorded_version = fields.get("version", "")

    print(f"expected core revision : {expected}")
    print(f"expected core version  : {expected_version}")
    print(f"provenance commit      : {recorded_commit}")
    print(f"provenance version     : {recorded_version}")
    print(f"shipping ABIs          : {', '.join(abis)}")

    if recorded_commit != expected:
        fail(
            "core provenance mismatch: provenance records commit "
            f"'{recorded_commit}' but this build ships '{expected}'"
        )

    # The version string is the kernel's product version (release/JIEJIE_VERSION),
    # which the app's versionName must match. Since sing-ffi both commit and version
    # are embedded in the shared library, so provenance and binary must agree.
    if recorded_version != expected_version:
        fail(
            "core provenance version mismatch: provenance records version "
            f"'{recorded_version}' but this build expects '{expected_version}' "
            f"(from version.properties versionName). The kernel build embeds "
            "release/JIEJIE_VERSION; keep version.properties versionName aligned "
            "with the pinned core's release/JIEJIE_VERSION."
        )

    # Every shipping ABI must have its own engine. This is checked before the pin search
    # so a single-ABI AAR is reported as "the arm64 engine is missing" rather than as an
    # unexplained pin failure - the failure mode this rule exists for.
    packaged = aar_engine_abis(aar_path)
    missing_abis = [abi for abi in abis if abi not in packaged]
    if missing_abis:
        fail(
            f"{aar_path} packages no engine for {missing_abis}; it has {packaged}. "
            "Every ABI this app ships must have its own jni/<abi>/libbox.so - a split APK "
            "whose engine the AAR never provided still assembles and installs with no core."
        )
    for abi in abis:
        digest = aar_engine_digest(aar_path, abi)
        print(f"  jni/{abi}/libbox.so : sha256 {digest}")

    if not aar_contains(aar_path, expected.encode("utf-8")):
        fail(
            f"{aar_path} does not contain the advertised core revision '{expected}'. "
            "The packaged binary was not built from the pinned revision."
        )
    if not aar_contains(aar_path, expected_version.encode("utf-8")):
        fail(
            f"{aar_path} does not contain the advertised core version '{expected_version}'. "
            "The packaged binary was not built with the version string this build ships."
        )

    size = os.path.getsize(aar_path)
    print(
        f"OK: libbox.aar ({size} bytes) carries core commit {expected} and version "
        f"{expected_version} for {', '.join(abis)}"
    )


if __name__ == "__main__":
    main()
