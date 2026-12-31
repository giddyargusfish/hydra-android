"""Rebuild a signed APK from the unsigned CI build plus the public APK signing block.

The signing key never leaves its owner: only the signature block (certificate and signature) is here.
usage: attach_signature.py aligned-unsigned.apk block.bin out.apk
"""
import struct
import sys


def parts(data):
    eocd = data.rfind(b"PK\x05\x06")
    cd = struct.unpack_from("<I", data, eocd + 16)[0]
    return eocd, cd


def attach(data, block):
    eocd, cd = parts(data)
    end = bytearray(data[eocd:])
    struct.pack_into("<I", end, 16, cd + len(block))
    return data[:cd] + block + data[cd:eocd] + bytes(end)


if __name__ == "__main__":
    src, sig, out = sys.argv[1:]
    with open(src, "rb") as f:
        data = f.read()
    with open(sig, "rb") as f:
        block = f.read()
    with open(out, "wb") as f:
        f.write(attach(data, block))
