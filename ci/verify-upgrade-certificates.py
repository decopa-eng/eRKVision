"""Validate apksigner --verbose --print-certs reports for a disposable APK upgrade pair."""
import argparse
from pathlib import Path
import re


def certificate_digest(path: Path) -> str:
    report = path.read_text(encoding="utf-8")
    if not re.search(r"(?m)^Verifies\s*$", report):
        raise ValueError("APK verification missing")
    if not re.search(r"(?m)^Verified using v3 scheme \(APK Signature Scheme v3\): true\s*$", report):
        raise ValueError("APK v3 verification missing")
    if re.findall(r"(?m)^Number of signers: (\d+)\s*$", report) != ["1"]:
        raise ValueError("Expected exactly one signer")
    digests = re.findall(r"(?m)^(?:Signer #1 certificate|V3\.0 Signer: certificate) SHA-256 digest: ([0-9a-fA-F]{64})[ \t\r]*$", report)
    if len(digests) != 1:
        raise ValueError("Expected one unambiguous certificate SHA-256 digest")
    return digests[0].lower()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("successor", type=Path)
    args = parser.parse_args()
    baseline = certificate_digest(args.baseline)
    successor = certificate_digest(args.successor)
    if baseline != successor:
        raise ValueError("APK signer certificate mismatch")
    print(baseline)


if __name__ == "__main__":
    main()
