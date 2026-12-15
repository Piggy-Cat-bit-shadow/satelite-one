#!/usr/bin/env python3
"""Exercise merge_libbox_aar.py - including the cases that must FAIL.

Satelite ships arm64-v8a and x86_64 APK splits, while new sing-ffi kernel artifacts
are one ABI per AAR. The merge step must produce a single two-ABI AAR with the
arm64 template entries plus the x86_64 engine, and it must refuse any mixed or
incomplete identity instead of accidentally shipping a broken engine.

Covered:
  MERGE       honest arm64 + x86_64 AARs merge into one two-ABI AAR
  ENTRIES     arm64 manifest/classes/resources preserved; no duplicate classes
  ENGINES     both engines byte-identical to their source AARs
  PROV COMMIT provenance commit differs between builds                -> FAIL
  PROV VERSION provenance version differs between builds              -> FAIL
  PROV TAGS   provenance tags.* differ between builds                 -> FAIL
  PROV MISSING provenance lacks commit/version/tags                   -> FAIL
  MISSING ABI arm64 AAR without its engine / x86_64 AAR without one   -> FAIL
  EXTRA ABI   arm64 AAR already carrying x86_64 engine                -> FAIL
  GARBAGE     non-ELF, wrong-machine or empty engine payload          -> FAIL
  TEMPLATE    arm64 AAR missing AndroidManifest.xml or classes.jar    -> FAIL
  DUP ENTRY   source AAR with duplicate zip entries                   -> FAIL

Run: python3 .github/scripts/test_merge_libbox_aar.py
"""
import os
import subprocess
import sys
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
MERGE = os.path.join(HERE, "merge_libbox_aar.py")

COMMIT = "4ac66ccfd33115df7fa1bd3e53c14347ded83a71"
OTHER_COMMIT = "a" * 40
VERSION = "0.1.63"
OTHER_VERSION = "0.1.62"

failures = []


def check(ok, message):
    print(("  OK   " if ok else "  FAIL ") + message)
    if not ok:
        failures.append(message)
    return ok


def make_elf(abi, payload=b"engine-payload"):
    machine = {"arm64-v8a": 183, "x86_64": 62}[abi]
    header = bytearray(64)
    header[:4] = b"\x7fELF"
    header[4] = 2  # ELFCLASS64
    header[5] = 1  # ELFDATA2LSB
    header[18:20] = machine.to_bytes(2, "little")
    return bytes(header) + payload


def make_arm_aar(path, *, abis=("arm64-v8a",), include_template=True, payload=None):
    data = payload if payload is not None else make_elf("arm64-v8a")
    with zipfile.ZipFile(path, "w") as archive:
        if include_template:
            archive.writestr("AndroidManifest.xml", b"<manifest package='com.interstellar.proxy'/>")
            archive.writestr("classes.jar", b"ARM-CLASSES-JAR")
            archive.writestr("proguard.txt", b"# keep")
            archive.writestr("res/values/values.xml", b"<resources/>")
        for abi in abis:
            archive.writestr(f"jni/{abi}/libbox.so", data if abi == "arm64-v8a" else make_elf(abi))


def make_x86_aar(path, *, abi="x86_64", payload=None, include_template=True):
    data = payload if payload is not None else make_elf(abi)
    with zipfile.ZipFile(path, "w") as archive:
        if include_template:
            archive.writestr("AndroidManifest.xml", b"<manifest package='com.interstellar.proxy'/>")
            archive.writestr("classes.jar", b"X86-CLASSES-JAR-MUST-NOT-BE-COPIED")
        archive.writestr(f"jni/{abi}/libbox.so", data)


def write_provenance(path, *, commit=COMMIT, version=VERSION, tags=None):
    if tags is None:
        tags = {
            "tags.android-main": "with_quic,with_utls",
            "tags.android-legacy": "with_quic",
            "tags.apple": "with_quic",
        }
    with open(path, "w", encoding="utf-8") as handle:
        if commit is not None:
            handle.write(f"commit={commit}\n")
        if version is not None:
            handle.write(f"version={version}\n")
        for key, value in tags.items():
            handle.write(f"{key}={value}\n")
        handle.write("toolchain.go=go1.27.4\n")


def run_merge(arm_aar, arm_prov, x86_aar, x86_prov, out_aar, out_prov):
    proc = subprocess.run(
        [
            sys.executable,
            MERGE,
            "--arm64-aar",
            arm_aar,
            "--arm64-provenance",
            arm_prov,
            "--x86_64-aar",
            x86_aar,
            "--x86_64-provenance",
            x86_prov,
            "--output-aar",
            out_aar,
            "--output-provenance",
            out_prov,
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return proc.returncode, (proc.stdout or "") + (proc.stderr or "")


def expect_reject(label, *, arm_kwargs=None, x86_kwargs=None, arm_prov_kwargs=None,
                  x86_prov_kwargs=None):
    with tempfile.TemporaryDirectory() as tmp:
        arm = os.path.join(tmp, "arm.aar")
        x86 = os.path.join(tmp, "x86.aar")
        arm_prov = os.path.join(tmp, "arm.provenance")
        x86_prov = os.path.join(tmp, "x86.provenance")
        out_aar = os.path.join(tmp, "out", "libbox.aar")
        out_prov = os.path.join(tmp, "out", "libbox.provenance")
        make_arm_aar(arm, **(arm_kwargs or {}))
        make_x86_aar(x86, **(x86_kwargs or {}))
        write_provenance(arm_prov, **(arm_prov_kwargs or {}))
        write_provenance(x86_prov, **(x86_prov_kwargs or {}))
        code, output = run_merge(arm, arm_prov, x86, x86_prov, out_aar, out_prov)
        check(code != 0, f"REJECT: {label}")
        check(not os.path.exists(out_aar), f"REJECT: {label} leaves no merged AAR")
        check(not os.path.exists(out_prov), f"REJECT: {label} leaves no provenance")
        if code == 0:
            print(output)


def expect_accept(label, *, arm_kwargs=None, x86_kwargs=None):
    with tempfile.TemporaryDirectory() as tmp:
        arm = os.path.join(tmp, "arm.aar")
        x86 = os.path.join(tmp, "x86.aar")
        arm_prov = os.path.join(tmp, "arm.provenance")
        x86_prov = os.path.join(tmp, "x86.provenance")
        out_aar = os.path.join(tmp, "out", "libbox.aar")
        out_prov = os.path.join(tmp, "out", "libbox.provenance")
        make_arm_aar(arm, **(arm_kwargs or {}))
        make_x86_aar(x86, **(x86_kwargs or {}))
        write_provenance(arm_prov)
        write_provenance(x86_prov)
        code, output = run_merge(arm, arm_prov, x86, x86_prov, out_aar, out_prov)
        if not check(code == 0, f"ACCEPT: {label}"):
            print(output)
            return
        check(os.path.isfile(out_aar), "ACCEPT: merged AAR exists")
        check(os.path.isfile(out_prov), "ACCEPT: merged provenance exists")
        with open(arm_prov, "rb") as handle:
            arm_prov_bytes = handle.read()
        with open(out_prov, "rb") as handle:
            out_prov_bytes = handle.read()
        check(out_prov_bytes == arm_prov_bytes, "ACCEPT: provenance is the validated arm64 record")
        with zipfile.ZipFile(arm) as src_arm, zipfile.ZipFile(x86) as src_x86, zipfile.ZipFile(out_aar) as out:
            names = out.namelist()
            check(len(names) == len(set(names)), "ACCEPT: output has no duplicate entries")
            check(
                set(names) == set(src_arm.namelist()) | {"jni/x86_64/libbox.so"},
                "ACCEPT: output entries are exactly arm64 entries plus x86_64 engine",
            )
            check("AndroidManifest.xml" in names, "ACCEPT: manifest preserved")
            check("classes.jar" in names, "ACCEPT: classes.jar preserved")
            check(out.read("classes.jar") == b"ARM-CLASSES-JAR", "ACCEPT: arm64 classes.jar kept (not x86's)")
            check(out.read("AndroidManifest.xml") == src_arm.read("AndroidManifest.xml"),
                  "ACCEPT: manifest bytes preserved")
            check(out.read("proguard.txt") == src_arm.read("proguard.txt"),
                  "ACCEPT: other arm64 template entries preserved")
            check(out.read("jni/arm64-v8a/libbox.so") == src_arm.read("jni/arm64-v8a/libbox.so"),
                  "ACCEPT: arm64 engine bytes preserved")
            check(out.read("jni/x86_64/libbox.so") == src_x86.read("jni/x86_64/libbox.so"),
                  "ACCEPT: x86_64 engine bytes copied")
            check("jni/arm64-v8a/libbox.so" in names and "jni/x86_64/libbox.so" in names,
                  "ACCEPT: both ABI engines present")


def main():
    if not os.path.isfile(MERGE):
        print(f"::error::missing {MERGE}", file=sys.stderr)
        return 1
    print(f"merge : {MERGE}")
    print()
    expect_accept("honest arm64 + x86_64 AARs")
    expect_reject(
        "provenance commit differs between builds",
        x86_prov_kwargs={"commit": OTHER_COMMIT},
    )
    expect_reject(
        "provenance version differs between builds",
        x86_prov_kwargs={"version": OTHER_VERSION},
    )
    expect_reject(
        "provenance tags differ between builds",
        x86_prov_kwargs={"tags": {"tags.android-main": "with_quic", "tags.android-legacy": "with_quic", "tags.apple": "with_quic"}},
    )
    expect_reject(
        "provenance missing commit",
        arm_prov_kwargs={"commit": None},
    )
    expect_reject(
        "provenance missing version",
        x86_prov_kwargs={"version": None},
    )
    expect_reject(
        "provenance missing tags",
        arm_prov_kwargs={"tags": {}},
    )
    expect_reject(
        "arm64 AAR has no arm64 engine",
        arm_kwargs={"abis": ()},
    )
    expect_reject(
        "x86_64 AAR has no x86_64 engine",
        x86_kwargs={"abi": "arm64-v8a"},
    )
    expect_reject(
        "arm64 AAR already carries an x86_64 engine",
        arm_kwargs={"abis": ("arm64-v8a", "x86_64")},
    )
    expect_reject(
        "arm64 engine is not ELF",
        arm_kwargs={"payload": b"not an elf" * 20},
    )
    expect_reject(
        "x86_64 engine has the wrong ELF machine",
        x86_kwargs={"payload": make_elf("arm64-v8a")},
    )
    expect_reject(
        "x86_64 engine is empty",
        x86_kwargs={"payload": b""},
    )
    expect_reject(
        "arm64 AAR missing AndroidManifest.xml/classes.jar",
        arm_kwargs={"include_template": False},
    )
    # Duplicate zip entries: build a zip with two classes.jar records.
    with tempfile.TemporaryDirectory() as tmp:
        arm = os.path.join(tmp, "arm.aar")
        x86 = os.path.join(tmp, "x86.aar")
        arm_prov = os.path.join(tmp, "arm.provenance")
        x86_prov = os.path.join(tmp, "x86.provenance")
        out_aar = os.path.join(tmp, "out.aar")
        out_prov = os.path.join(tmp, "out.provenance")
        with zipfile.ZipFile(arm, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"<manifest/>")
            archive.writestr("classes.jar", b"one")
            archive.writestr("classes.jar", b"two")
            archive.writestr("jni/arm64-v8a/libbox.so", make_elf("arm64-v8a"))
        make_x86_aar(x86)
        write_provenance(arm_prov)
        write_provenance(x86_prov)
        code, output = run_merge(arm, arm_prov, x86, x86_prov, out_aar, out_prov)
        check(code != 0, "REJECT: arm64 AAR with duplicate zip entries")
        check(not os.path.exists(out_aar), "REJECT: duplicate entries leave no merged AAR")
        if code == 0:
            print(output)

    print()
    if failures:
        for message in failures:
            print(f"::error::{message}", file=sys.stderr)
        print(f"{len(failures)} check(s) FAILED", file=sys.stderr)
        return 1
    print("OK: merge_libbox_aar.py accepts honest merges and refuses mixed/garbage inputs")
    return 0


if __name__ == "__main__":
    sys.exit(main())
