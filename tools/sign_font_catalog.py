#!/usr/bin/env python3
"""Sign raw font catalog bytes with the existing private RSA key; never generate/replace it."""
import argparse
import base64
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", required=True, type=Path)
    parser.add_argument("--key", required=True, type=Path)
    args = parser.parse_args()
    raw = args.catalog.read_bytes()
    key = serialization.load_pem_private_key(args.key.read_bytes(), password=None)
    if not isinstance(key, rsa.RSAPrivateKey):
        parser.error("The existing catalog key must be RSA")
    public_path = args.catalog.with_suffix(".pub")
    expected = base64.b64decode(public_path.read_bytes(), validate=False)
    actual = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    if actual != expected:
        parser.error("Private key does not match the APK catalog trust root")
    signature = key.sign(raw, padding.PKCS1v15(), hashes.SHA256())
    args.catalog.with_suffix(".sig").write_bytes(base64.b64encode(signature) + b"\n")
    print("Signed", args.catalog)


if __name__ == "__main__":
    main()
