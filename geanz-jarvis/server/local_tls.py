from __future__ import annotations

import datetime as dt
import hashlib
import ipaddress
import os
import tempfile
from pathlib import Path
from typing import Iterable, Tuple


def normalize_sha256_pin(raw: str) -> str:
    s = (raw or "").strip().lower()
    for pfx in ("sha256/", "sha256:"):
        if s.startswith(pfx):
            s = s[len(pfx) :]
            break
    cleaned = "".join(ch for ch in s if ch in "0123456789abcdef")
    return cleaned if len(cleaned) == 64 else ""


def _extract_san_hosts_and_expiry(cert_pem: bytes) -> tuple[set[str], dt.datetime | None]:
    from cryptography import x509

    cert = x509.load_pem_x509_certificate(cert_pem)
    hosts: set[str] = set()
    try:
        san = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        for dns in san.get_values_for_type(x509.DNSName):
            hosts.add(dns.lower())
        for ip in san.get_values_for_type(x509.IPAddress):
            hosts.add(str(ip))
    except Exception:
        pass
    exp = getattr(cert, "not_valid_after_utc", None)
    if exp is None:
        naive = cert.not_valid_after
        exp = naive.replace(tzinfo=dt.timezone.utc)
    return hosts, exp


def get_cert_sha256_fingerprint(cert_path: Path) -> str:
    if not cert_path.exists():
        return ""
    try:
        from cryptography import x509

        cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
        return cert.fingerprint(hash_algo_sha256()).hex()
    except Exception:
        return ""


def hash_algo_sha256():
    from cryptography.hazmat.primitives import hashes

    return hashes.SHA256()


def _write_atomic_bytes(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".tls_", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
        os.replace(tmp_name, path)
    finally:
        if os.path.exists(tmp_name):
            try:
                os.unlink(tmp_name)
            except OSError:
                pass


def ensure_local_tls_cert(data_dir: Path, lan_ips: Iterable[str] = ()) -> Tuple[Path, Path, str]:
    """
    Ensures an ECDSA P-256 self-signed certificate covering localhost, 127.0.0.1, ::1,
    geanz.local, and all active LAN IPv4 addresses for pinned LAN HTTPS.
    Returns `(cert_path, key_path, sha256_fingerprint_hex)`.
    """
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

    cert_path = data_dir / "tls_cert.pem"
    key_path = data_dir / "tls_key.pem"
    pin_path = data_dir / ".tls_fingerprint"

    desired_ips: set[str] = {"127.0.0.1", "::1"}
    for raw_ip in lan_ips:
        s = (raw_ip or "").strip()
        if not s:
            continue
        try:
            ip_obj = ipaddress.ip_address(s)
            if not ip_obj.is_unspecified:
                desired_ips.add(str(ip_obj))
        except ValueError:
            continue

    now = dt.datetime.now(dt.timezone.utc)
    spki_pin_path = cert_path.parent / ".tls_spki_fingerprint"
    if cert_path.exists() and key_path.exists():
        try:
            cert_bytes = cert_path.read_bytes()
            existing_hosts, exp = _extract_san_hosts_and_expiry(cert_bytes)
            if (
                desired_ips.issubset(existing_hosts)
                and "localhost" in existing_hosts
                and exp is not None
                and (exp - now).days >= 30
            ):
                fp = get_cert_sha256_fingerprint(cert_path)
                spki_fp = get_cert_spki_sha256_pin(cert_path)
                if fp:
                    pin_path.write_text(fp, encoding="utf-8")
                    if spki_fp:
                        _write_atomic_bytes(spki_pin_path, spki_fp.encode("utf-8"))
                    return cert_path, key_path, fp
        except Exception:
            pass

    priv_key = None
    if key_path.exists():
        try:
            loaded_key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
            if isinstance(loaded_key, ec.EllipticCurvePrivateKey):
                priv_key = loaded_key
        except Exception:
            priv_key = None
    if priv_key is None:
        priv_key = ec.generate_private_key(ec.SECP256R1())
    subject = issuer = x509.Name(
        [
            x509.NameAttribute(NameOID.COMMON_NAME, "GEANZ Local LAN Bridge"),
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "GEANZ Assistant"),
        ]
    )

    san_entries: list[x509.GeneralName] = [
        x509.DNSName("localhost"),
        x509.DNSName("geanz.local"),
    ]
    for ip_str in sorted(desired_ips):
        san_entries.append(x509.IPAddress(ipaddress.ip_address(ip_str)))

    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(priv_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(minutes=5))
        .not_valid_after(now + dt.timedelta(days=825))
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                key_encipherment=True,
                content_commitment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(
            x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
            critical=False,
        )
        .sign(priv_key, hash_algo_sha256())
    )

    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = priv_key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    fp = hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()
    spki_fp = hashlib.sha256(
        cert.public_key().public_bytes(
            encoding=serialization.Encoding.DER,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        )
    ).hexdigest()

    _write_atomic_bytes(cert_path, cert_pem)
    _write_atomic_bytes(key_path, key_pem)
    _write_atomic_bytes(pin_path, fp.encode("utf-8"))
    _write_atomic_bytes(spki_pin_path, spki_fp.encode("utf-8"))
    return cert_path, key_path, fp


def get_cert_spki_sha256_pin(cert_path: Path) -> str:
    """Returns lowercase hex SHA-256 of the X.509 SubjectPublicKeyInfo (survives SAN cert rotation)."""
    if not cert_path.exists():
        return ""
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization

        cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
        spki_der = cert.public_key().public_bytes(
            encoding=serialization.Encoding.DER,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        return hashlib.sha256(spki_der).hexdigest()
    except Exception:
        return ""
