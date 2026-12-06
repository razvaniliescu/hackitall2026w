"""ECDSA P-256 signature verification in pure Python (standard library only).

Only verifies public signatures, so constant-time behaviour doesn't matter here.
Good enough for the hackathon stub; a real backend would use a vetted crypto library.
"""
import base64
import hashlib

P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
A = P - 3
B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
     0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)

# DER prefix of an X.509 SubjectPublicKeyInfo for an uncompressed P-256 key (what Java's getEncoded() gives).
SPKI_PREFIX = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d030107034200")


def _on_curve(pt):
    x, y = pt
    return (y * y - (x * x * x + A * x + B)) % P == 0


def _add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if p1 == p2:
        lam = (3 * x1 * x1 + A) * pow(2 * y1, -1, P) % P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (lam * lam - x1 - x2) % P
    return x3, (lam * (x1 - x3) - y1) % P


def _mul(k, pt):
    result = None
    while k:
        if k & 1:
            result = _add(result, pt)
        pt = _add(pt, pt)
        k >>= 1
    return result


def parse_public_key(spki_b64):
    """Base64 SubjectPublicKeyInfo -> (x, y). Raises ValueError if it isn't a valid P-256 key."""
    der = base64.b64decode(spki_b64)
    if len(der) != 91 or not der.startswith(SPKI_PREFIX) or der[26] != 4:
        raise ValueError("not an uncompressed P-256 public key")
    pt = (int.from_bytes(der[27:59], "big"), int.from_bytes(der[59:91], "big"))
    if not _on_curve(pt):
        raise ValueError("public key is not on the P-256 curve")
    return pt


def _der_int(buf, i):
    if buf[i] != 0x02:
        raise ValueError("bad DER integer")
    length = buf[i + 1]
    return int.from_bytes(buf[i + 2:i + 2 + length], "big"), i + 2 + length


def parse_signature(sig_b64):
    """Base64 DER ECDSA signature -> (r, s)."""
    der = base64.b64decode(sig_b64)
    if len(der) < 8 or der[0] != 0x30 or der[1] != len(der) - 2:
        raise ValueError("bad DER signature")
    r, i = _der_int(der, 2)
    s, i = _der_int(der, i)
    if i != len(der):
        raise ValueError("trailing bytes in signature")
    return r, s


def verify(public_key, message: bytes, sig_b64: str) -> bool:
    """SHA256withECDSA verification, as produced by Java's Signature("SHA256withECDSA")."""
    try:
        r, s = parse_signature(sig_b64)
    except (ValueError, IndexError):
        return False
    if not (1 <= r < N and 1 <= s < N):
        return False
    e = int.from_bytes(hashlib.sha256(message).digest(), "big")
    w = pow(s, -1, N)
    pt = _add(_mul(e * w % N, G), _mul(r * w % N, public_key))
    return pt is not None and pt[0] % N == r
