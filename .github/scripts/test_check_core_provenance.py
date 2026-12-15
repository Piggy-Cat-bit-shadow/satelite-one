#!/usr/bin/env python3
"""Negative tests for the core-provenance gate.

The gate is what stops a released APK from advertising a core revision or version it
does not contain. A gate nobody ever sees fail is not evidence, so this exercises the
cases that must be REJECTED, including the one a cache is most likely to produce: an
AAR built from a different revision than the build intends to ship.

Since the sing-ffi migration the provenance carries two different identities: the
pinned commit SHA (checked against the expected revision argument) and the kernel
product version from release/JIEJIE_VERSION (checked against version.properties
versionName). Both must also be present in the packaged libbox.so.

Pure stdlib, no network, no Android; runs in about a second.

Usage:  test_check_core_provenance.py
Exit 0 when every case behaves as required.
"""
import os
import subprocess
import sys
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
GATE = os.path.join(HERE, "check_core_provenance.py")

SHA_A = "a" * 40
SHA_B = "b" * 40
VERSION_GOOD = "0.1.63"
VERSION_OTHER = "0.1.62"

failures: list[str] = []


def make_aar(
    path: str,
    embedded: bytes,
    abis=("arm64-v8a", "x86_64"),
    version: str = VERSION_GOOD,
    include_version: bool = True,
) -> None:
    """A minimal AAR-shaped zip holding one libbox.so per ABI.

    Two ABIs by default because that is what the gate requires: an AAR that packages
    only one of them cannot produce the other split with an engine, which is the defect
    this fixture must be able to express (see the single-ABI case below).
    """
    with zipfile.ZipFile(path, "w") as archive:
        for abi in abis:
            payload = b"\x7fELF" + embedded
            if include_version:
                payload += b"\x00version=" + version.encode("utf-8")
            payload += b"\x00" * 64
            archive.writestr(f"jni/{abi}/libbox.so", payload)


def make_provenance(path: str, commit: str, version: str = VERSION_GOOD) -> None:
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(f"commit={commit}\nversion={version}\n")


def write_version_properties(path: str, version: str = VERSION_GOOD) -> None:
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(f"# test fixture\nversionCode=75\nversionName={version}\n")


def run(
    aar: str,
    provenance: str,
    expected: str,
    *,
    cwd: str,
    abis: str = None,
    version_properties: str = None,
    expected_version: str = None,
) -> int:
    cmd = [sys.executable, GATE, aar, provenance, expected]
    if abis is not None:
        cmd += ["--abis", abis]
    if version_properties is not None:
        cmd += ["--version-properties", version_properties]
    if expected_version is not None:
        cmd += ["--expected-version", expected_version]
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        cwd=cwd,
    ).returncode


def expect_reject(
    label: str,
    aar: str,
    provenance: str,
    expected: str,
    *,
    cwd: str,
    **kwargs,
) -> None:
    rc = run(aar, provenance, expected, cwd=cwd, **kwargs)
    if rc == 0:
        failures.append(f"{label}: gate ACCEPTED what it must reject")
    else:
        print(f"  rejected as required: {label}")


def expect_accept(
    label: str,
    aar: str,
    provenance: str,
    expected: str,
    *,
    cwd: str,
    **kwargs,
) -> None:
    rc = run(aar, provenance, expected, cwd=cwd, **kwargs)
    if rc != 0:
        failures.append(f"{label}: gate REJECTED a valid pair")
    else:
        print(f"  accepted as required: {label}")


def main() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        version_properties = os.path.join(tmp, "version.properties")
        write_version_properties(version_properties, VERSION_GOOD)
        other_version_properties = os.path.join(tmp, "other-version.properties")
        write_version_properties(other_version_properties, VERSION_OTHER)

        good_aar = os.path.join(tmp, "good.aar")
        good_prov = os.path.join(tmp, "good.provenance")
        make_aar(good_aar, SHA_A.encode())
        make_provenance(good_prov, SHA_A, VERSION_GOOD)

        # The control: the matching pair must still pass, or the rejects below prove
        # nothing about the gate. The expected version comes from version.properties.
        expect_accept(
            "matching AAR + provenance + expected",
            good_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
        )

        # 1. Stale cache / AAR from another revision: this is the case a cache key
        #    collision or a mis-pinned rebuild produces.
        expect_reject(
            "AAR built from A checked against expected B",
            good_aar,
            good_prov,
            SHA_B,
            cwd=tmp,
        )

        # 2. Provenance says one thing, the packaged binary another.
        swapped_prov = os.path.join(tmp, "swapped.provenance")
        make_provenance(swapped_prov, SHA_B, VERSION_GOOD)
        expect_reject(
            "provenance relabelled to B over an A binary",
            good_aar,
            swapped_prov,
            SHA_B,
            cwd=tmp,
        )

        # 3. Provenance version disagrees with version.properties (the product version
        #    from the kernel's release/JIEJIE_VERSION).
        version_only_prov = os.path.join(tmp, "version.provenance")
        make_provenance(version_only_prov, SHA_A, VERSION_OTHER)
        expect_reject(
            "commit matches but provenance version disagrees",
            good_aar,
            version_only_prov,
            SHA_A,
            cwd=tmp,
        )

        # 4. version.properties itself names another version than the provenance.
        expect_reject(
            "provenance version disagrees with version.properties versionName",
            good_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
            version_properties=other_version_properties,
        )

        # 5. The advertised revision is not actually inside the binary.
        empty_aar = os.path.join(tmp, "empty.aar")
        make_aar(empty_aar, b"")
        expect_reject(
            "binary does not contain the advertised revision",
            empty_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
        )

        # 6. The advertised product version is not actually inside the binary.
        no_version_aar = os.path.join(tmp, "no-version.aar")
        make_aar(no_version_aar, SHA_A.encode(), include_version=False)
        expect_reject(
            "binary does not contain the advertised version",
            no_version_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
        )

        # 7. Missing provenance / missing AAR / missing version.properties must fail,
        #    not default to "unknown".
        expect_reject(
            "missing provenance file",
            good_aar,
            os.path.join(tmp, "nope"),
            SHA_A,
            cwd=tmp,
        )
        expect_reject(
            "missing AAR",
            os.path.join(tmp, "nope.aar"),
            good_prov,
            SHA_A,
            cwd=tmp,
        )
        expect_reject(
            "missing version.properties",
            good_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
            version_properties=os.path.join(tmp, "no-such.properties"),
        )

        # 8. No expected revision at all is a configuration error, never a pass.
        expect_reject("empty expected revision", good_aar, good_prov, "", cwd=tmp)

        # 9. An AAR with no libbox.so at all.
        bare_aar = os.path.join(tmp, "bare.aar")
        with zipfile.ZipFile(bare_aar, "w") as archive:
            archive.writestr("classes.jar", b"")
        expect_reject("AAR without libbox.so", bare_aar, good_prov, SHA_A, cwd=tmp)

        # 10. The gate used to pass an AAR that packaged only ONE of the two shipping
        #     ABIs: it asked "does any libbox.so contain the pin?", and x86_64 alone
        #     answered yes. The arm64-v8a split then assembled, installed and shipped
        #     with no engine, while this gate reported success. The shape below is that
        #     accident, reduced to its essentials.
        single_abi_aar = os.path.join(tmp, "x86_64-only.aar")
        make_aar(single_abi_aar, SHA_A.encode(), abis=("x86_64",))
        expect_reject(
            "AAR packaging only x86_64 (arm64 split would ship no engine)",
            single_abi_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
        )

        # 11. ...and the same AAR asked only for the ABI it does have is a legitimate
        #     build for some other product, so the rule has to be "every ABI we were told
        #     to ship", not "every ABI imaginable". This keeps the check above honest: it
        #     fails because arm64-v8a is REQUIRED, not because the AAR has one ABI.
        expect_accept(
            "single-ABI AAR when only that ABI is required",
            single_abi_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
            abis="x86_64",
        )

        # 12. An ABI list that is empty checks nothing, so it must be a configuration
        #     error rather than a vacuous pass.
        expect_reject("empty ABI list", good_aar, good_prov, SHA_A, cwd=tmp, abis=",")

        # 13. An explicit --expected-version overrides version.properties, but only
        #     when it matches the provenance AND the binary.
        expect_accept(
            "explicit expected version override",
            good_aar,
            good_prov,
            SHA_A,
            cwd=tmp,
            version_properties=other_version_properties,
            expected_version=VERSION_GOOD,
        )

    if failures:
        print("\nFAILED:", file=sys.stderr)
        for line in failures:
            print(f"  - {line}", file=sys.stderr)
        return 1
    print("\nOK: the provenance gate rejects every mismatch case")
    return 0


if __name__ == "__main__":
    sys.exit(main())
