#!/usr/bin/env python3
"""Merge the per-ABI sing-ffi Android AARs into Satelite's single libbox.aar.

Satelite ships two APK splits (arm64-v8a and x86_64), and its provenance/ABI gates
require app/libs/libbox.aar to carry `jni/<abi>/libbox.so` for BOTH ABIs. sing-ffi
builds one target at a time: `cmd/internal/build_libbox -target android -platform
android/arm64 -android-variant main` and `-platform android/amd64 ...` both write
`_libbox_build/libbox.aar`, so the second build overwrites the first arm64 artifact.
This script is the fail-closed join:

  * the arm64 AAR contributes its complete entry set (AndroidManifest.xml,
    classes.jar, proguard.txt, res/ and jni/arm64-v8a/libbox.so);
  * the x86_64 AAR contributes ONLY `jni/x86_64/libbox.so` - never a second
    classes.jar or any other entry;
  * both provenance records must agree on commit, version AND every tags.* line,
    otherwise the merge refuses instead of producing a mixed-core artifact;
  * both engine entries must exist, be complete ZIP entries with a valid ELF
    header and the ELF machine matching their ABI, so an empty or foreign payload
    cannot pass as a merged AAR.

Usage:
    merge_libbox_aar.py --arm64-aar PATH --arm64-provenance PATH \
                        --x86_64-aar PATH --x86_64-provenance PATH \
                        --output-aar PATH --output-provenance PATH

Exit status is 0 only when both inputs validate, the provenance records agree,
the merged AAR contains both engines and the output was written atomically.
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys
import tempfile
import zipfile

ARM64_ABI = "arm64-v8a"
X86_64_ABI = "x86_64"
TARGET_ABIS = (ARM64_ABI, X86_64_ABI)
ENGINE_NAME = "libbox.so"
REQUIRED_TEMPLATE_ENTRIES = ("AndroidManifest.xml", "classes.jar")

# ELF e_machine values for the two Android targets we package.
ELF_MACHINE = {
    ARM64_ABI: 183,  # EM_AARCH64
    X86_64_ABI: 62,  # EM_X86_64
}


class MergeError(Exception):
    """A fail-closed refusal; the CLI reports it as `::error::` and exits non-zero."""


def fail(message: str) -> "None":
    print(f"::error::{message}", file=sys.stderr)
    sys.exit(1)


def engine_entry(abi: str) -> str:
    return f"jni/{abi}/{ENGINE_NAME}"


def engine_abis(names) -> list[str]:
    found = set()
    for name in names:
        parts = name.split("/")
        if len(parts) == 3 and parts[0] == "jni" and parts[2] == ENGINE_NAME and parts[1]:
            found.add(parts[1])
    return sorted(found)


def read_provenance(path: str, label: str) -> dict[str, str]:
    if not os.path.isfile(path):
        raise MergeError(f"{label} provenance not found: {path}")
    fields: dict[str, str] = {}
    try:
        with open(path, "r", encoding="utf-8-sig") as handle:
            for line in handle:
                line = line.strip()
                if not line or "=" not in line:
                    continue
                key, value = line.split("=", 1)
                fields[key.strip()] = value.strip()
    except OSError as error:
        raise MergeError(f"cannot read {label} provenance {path}: {error}") from error
    return fields


def validate_provenance(arm64: dict[str, str], x86_64: dict[str, str]) -> None:
    for key in ("commit", "version"):
        arm_value = arm64.get(key, "")
        x86_value = x86_64.get(key, "")
        if not arm_value or not x86_value:
            raise MergeError(
                f"provenance is missing {key}= (arm64={arm_value!r}, x86_64={x86_value!r}); "
                "both builds must record their identity before they are merged"
            )
        if arm_value != x86_value:
            raise MergeError(
                f"provenance {key} differs between the two ABI builds: "
                f"arm64={arm_value!r}, x86_64={x86_value!r}; refusing to merge a mixed-core AAR"
            )

    arm_tags = {key: value for key, value in arm64.items() if key.startswith("tags.")}
    x86_tags = {key: value for key, value in x86_64.items() if key.startswith("tags.")}
    if not arm_tags or not x86_tags:
        raise MergeError(
            "provenance is missing tags.* entries; refusing to merge builds whose variant tags "
            "were not recorded"
        )
    if arm_tags != x86_tags:
        differing = sorted(set(arm_tags) ^ set(x86_tags))
        differing += sorted(
            key for key in set(arm_tags) & set(x86_tags) if arm_tags[key] != x86_tags[key]
        )
        raise MergeError(
            "provenance tags.* differ between the two ABI builds "
            f"({', '.join(differing)}); refusing to merge a mixed-core AAR"
        )


def validate_engine_entry(archive: zipfile.ZipFile, abi: str, label: str) -> int:
    entry = engine_entry(abi)
    try:
        info = archive.getinfo(entry)
    except KeyError as error:
        raise MergeError(f"{label} AAR has no {entry}") from error

    try:
        with archive.open(info) as handle:
            header = handle.read(64)
            if len(header) < 64 or header[:4] != b"\x7fELF":
                raise MergeError(f"{label} {entry} is not an ELF file (bad magic/header)")
            if header[4] != 2:
                raise MergeError(f"{label} {entry} is not a 64-bit ELF object")
            if header[5] != 1:
                raise MergeError(f"{label} {entry} is not a little-endian ELF object")
            machine = int.from_bytes(header[18:20], "little")
            expected = ELF_MACHINE[abi]
            if machine != expected:
                raise MergeError(
                    f"{label} {entry} is for ELF machine {machine}, expected {expected} ({abi})"
                )
            size = len(header)
            while True:
                chunk = handle.read(1 << 20)
                if not chunk:
                    break
                size += len(chunk)
    except zipfile.BadZipFile as error:
        raise MergeError(f"{label} {entry} is corrupt: {error}") from error

    if size < 64:
        raise MergeError(f"{label} {entry} is unexpectedly small ({size} bytes)")
    return size


def validate_input_aar(path: str, abi: str, label: str, require_template: bool) -> int:
    if not os.path.isfile(path):
        raise MergeError(f"{label} AAR not found: {path}")
    try:
        with zipfile.ZipFile(path) as archive:
            names = archive.namelist()
            if len(names) != len(set(names)):
                raise MergeError(f"{label} AAR contains duplicate zip entries: {path}")
            packaged_abis = engine_abis(names)
            if packaged_abis != [abi]:
                raise MergeError(
                    f"{label} AAR must package exactly one ABI engine ({abi}); "
                    f"found {packaged_abis or 'none'}"
                )
            if require_template:
                missing = [name for name in REQUIRED_TEMPLATE_ENTRIES if name not in names]
                if missing:
                    raise MergeError(f"{label} AAR is missing template entries {missing}")
            return validate_engine_entry(archive, abi, label)
    except zipfile.BadZipFile as error:
        raise MergeError(f"{label} AAR is not a readable zip archive: {error}") from error


def copy_entry(source: zipfile.ZipFile, info: zipfile.ZipInfo, target: zipfile.ZipFile) -> None:
    """Stream one entry into the output zip, preserving its metadata."""
    new_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
    new_info.compress_type = info.compress_type
    new_info.comment = info.comment
    new_info.extra = info.extra
    new_info.internal_attr = info.internal_attr
    new_info.external_attr = info.external_attr
    new_info.create_system = info.create_system
    with source.open(info, "r") as src, target.open(new_info, "w") as dst:
        shutil.copyfileobj(src, dst, 1 << 20)


def write_merged_aar(
    arm64_path: str,
    x86_64_path: str,
    output_path: str,
) -> tuple[int, int]:
    output_abs = os.path.abspath(output_path)
    os.makedirs(os.path.dirname(output_abs) or ".", exist_ok=True)
    fd, temporary_path = tempfile.mkstemp(
        prefix=".libbox-merge-", suffix=".aar", dir=os.path.dirname(output_abs) or "."
    )
    os.close(fd)
    try:
        with zipfile.ZipFile(arm64_path) as arm64, zipfile.ZipFile(x86_64_path) as x86_64:
            x86_info = x86_64.getinfo(engine_entry(X86_64_ABI))
            with zipfile.ZipFile(temporary_path, "w") as output:
                for info in arm64.infolist():
                    copy_entry(arm64, info, output)
                engine_info = zipfile.ZipInfo(
                    engine_entry(X86_64_ABI), date_time=x86_info.date_time
                )
                engine_info.compress_type = x86_info.compress_type
                with x86_64.open(x86_info) as src, output.open(engine_info, "w") as dst:
                    shutil.copyfileobj(src, dst, 1 << 20)

        with zipfile.ZipFile(temporary_path) as merged:
            names = merged.namelist()
            if len(names) != len(set(names)):
                raise MergeError("merged AAR contains duplicate zip entries")
            packaged_abis = engine_abis(names)
            if packaged_abis != sorted(TARGET_ABIS):
                raise MergeError(
                    "merged AAR must package both target ABI engines "
                    f"{sorted(TARGET_ABIS)}, found {packaged_abis or 'none'}"
                )
            missing = [name for name in REQUIRED_TEMPLATE_ENTRIES if name not in names]
            if missing:
                raise MergeError(f"merged AAR is missing template entries {missing}")
            sizes = {
                abi: validate_engine_entry(merged, abi, "merged output")
                for abi in TARGET_ABIS
            }
        os.replace(temporary_path, output_abs)
        return sizes[ARM64_ABI], sizes[X86_64_ABI]
    except Exception:
        try:
            os.unlink(temporary_path)
        except FileNotFoundError:
            pass
        raise


def write_atomic(path: str, data: bytes) -> None:
    path_abs = os.path.abspath(path)
    directory = os.path.dirname(path_abs) or "."
    os.makedirs(directory, exist_ok=True)
    fd, temporary_path = tempfile.mkstemp(prefix=".provenance-", dir=directory)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
        os.replace(temporary_path, path_abs)
    except Exception:
        try:
            os.unlink(temporary_path)
        except FileNotFoundError:
            pass
        raise


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Merge arm64-v8a and x86_64 sing-ffi AARs into one two-ABI libbox.aar.",
    )
    parser.add_argument("--arm64-aar", required=True)
    parser.add_argument("--arm64-provenance", required=True)
    parser.add_argument("--x86_64-aar", required=True)
    parser.add_argument("--x86_64-provenance", required=True)
    parser.add_argument("--output-aar", required=True)
    parser.add_argument("--output-provenance", required=True)
    args = parser.parse_args()

    try:
        arm_provenance = read_provenance(args.arm64_provenance, "arm64")
        x86_provenance = read_provenance(args.x86_64_provenance, "x86_64")
        validate_provenance(arm_provenance, x86_provenance)

        validate_input_aar(args.arm64_aar, ARM64_ABI, "arm64", require_template=True)
        validate_input_aar(args.x86_64_aar, X86_64_ABI, "x86_64", require_template=False)

        with open(args.arm64_provenance, "rb") as handle:
            provenance_bytes = handle.read()
        arm_size, x86_size = write_merged_aar(
            args.arm64_aar, args.x86_64_aar, args.output_aar
        )
        write_atomic(args.output_provenance, provenance_bytes)
    except MergeError as error:
        fail(str(error))
    except OSError as error:
        fail(f"cannot merge libbox AARs: {error}")

    print(
        f"merged {args.output_aar}: jni/{ARM64_ABI}/{ENGINE_NAME} ({arm_size} bytes) + "
        f"jni/{X86_64_ABI}/{ENGINE_NAME} ({x86_size} bytes); "
        f"provenance commit={arm_provenance['commit']} version={arm_provenance['version']} "
        f"-> {args.output_provenance}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
