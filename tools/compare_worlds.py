"""Compare the blocks of two worlds chunk by chunk (spec §10.3: "照合不一致 0件", "境界の欠け").

usage: python tools/compare_worlds.py <worldA> <worldB> --from X Z --to X Z [--dim overworld]

Reads region files directly (no Minecraft needed), expands block palettes and compares every block of
every section for chunks that are fully generated ("minecraft:full") in both worlds. Prints a summary and
the differing chunks with the number of differing blocks.
"""
import argparse
import gzip
import io
import os
import struct
import sys
import zlib

# ---------------------------------------------------------------- minimal NBT reader


def _read_tag(buf: io.BytesIO, tag: int):
    if tag == 1:
        return struct.unpack(">b", buf.read(1))[0]
    if tag == 2:
        return struct.unpack(">h", buf.read(2))[0]
    if tag == 3:
        return struct.unpack(">i", buf.read(4))[0]
    if tag == 4:
        return struct.unpack(">q", buf.read(8))[0]
    if tag == 5:
        return struct.unpack(">f", buf.read(4))[0]
    if tag == 6:
        return struct.unpack(">d", buf.read(8))[0]
    if tag == 7:
        (n,) = struct.unpack(">i", buf.read(4))
        return buf.read(n)
    if tag == 8:
        (n,) = struct.unpack(">H", buf.read(2))
        return buf.read(n).decode("utf-8", "replace")
    if tag == 9:
        (inner,) = struct.unpack(">b", buf.read(1))
        (n,) = struct.unpack(">i", buf.read(4))
        return [_read_tag(buf, inner) for _ in range(n)]
    if tag == 10:
        out = {}
        while True:
            (t,) = struct.unpack(">b", buf.read(1))
            if t == 0:
                return out
            (n,) = struct.unpack(">H", buf.read(2))
            name = buf.read(n).decode("utf-8", "replace")
            out[name] = _read_tag(buf, t)
    if tag == 11:
        (n,) = struct.unpack(">i", buf.read(4))
        return list(struct.unpack(">%di" % n, buf.read(4 * n)))
    if tag == 12:
        (n,) = struct.unpack(">i", buf.read(4))
        return list(struct.unpack(">%dq" % n, buf.read(8 * n)))
    raise ValueError("bad NBT tag %d" % tag)


def read_nbt(data: bytes):
    buf = io.BytesIO(data)
    (t,) = struct.unpack(">b", buf.read(1))
    (n,) = struct.unpack(">H", buf.read(2))
    buf.read(n)
    return _read_tag(buf, t)


# ---------------------------------------------------------------- region files


def read_chunk(region_dir: str, cx: int, cz: int):
    path = os.path.join(region_dir, "r.%d.%d.mca" % (cx >> 5, cz >> 5))
    if not os.path.exists(path):
        return None
    with open(path, "rb") as f:
        header = f.read(4096)
        if len(header) < 4096:
            return None
        idx = ((cx & 31) + (cz & 31) * 32) * 4
        loc = struct.unpack(">I", header[idx:idx + 4])[0]
        if loc == 0:
            return None
        offset = (loc >> 8) * 4096
        f.seek(offset)
        (length,) = struct.unpack(">I", f.read(4))
        (kind,) = struct.unpack(">B", f.read(1))
        body = f.read(length - 1)
    if kind & 0x80:
        ext = os.path.join(region_dir, "c.%d.%d.mcc" % (cx, cz))
        with open(ext, "rb") as e:
            body = e.read()
        kind &= 0x7F
    if kind == 1:
        raw = gzip.decompress(body)
    elif kind == 2:
        raw = zlib.decompress(body)
    elif kind == 3:
        raw = body
    else:
        raise ValueError("unsupported compression %d" % kind)
    return read_nbt(raw)


def state_key(entry: dict) -> str:
    props = entry.get("Properties") or {}
    return entry["Name"] + ("[" + ",".join("%s=%s" % kv for kv in sorted(props.items())) + "]" if props else "")


def expand_section(section: dict):
    bs = section.get("block_states")
    if not bs:
        return None
    palette = [state_key(p) for p in bs["palette"]]
    if len(palette) == 1:
        return [palette[0]] * 4096
    n = len(palette)
    bits = max(4, (n - 1).bit_length())
    per = 64 // bits
    mask = (1 << bits) - 1
    data = bs["data"]
    out = []
    for i in range(4096):
        word = data[i // per] & 0xFFFFFFFFFFFFFFFF
        out.append(palette[(word >> ((i % per) * bits)) & mask])
    return out


def blocks(chunk: dict):
    result = {}
    for s in chunk.get("sections", []):
        b = expand_section(s)
        if b is not None:
            result[s["Y"]] = b
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("world_a")
    ap.add_argument("world_b")
    ap.add_argument("--from", dest="frm", nargs=2, type=int, required=True)
    ap.add_argument("--to", nargs=2, type=int, required=True)
    ap.add_argument("--dim", default="overworld", help="overworld | the_nether | the_end")
    args = ap.parse_args()

    sub = {"overworld": "", "the_nether": "DIM-1", "the_end": "DIM1"}[args.dim]
    ra = os.path.join(args.world_a, sub, "region")
    rb = os.path.join(args.world_b, sub, "region")

    compared = identical = 0
    skipped = 0
    diffs = []
    for cx in range(min(args.frm[0], args.to[0]), max(args.frm[0], args.to[0]) + 1):
        for cz in range(min(args.frm[1], args.to[1]), max(args.frm[1], args.to[1]) + 1):
            a = read_chunk(ra, cx, cz)
            b = read_chunk(rb, cx, cz)
            if a is None or b is None or a.get("Status") != "minecraft:full" or b.get("Status") != "minecraft:full":
                skipped += 1
                continue
            ba, bb = blocks(a), blocks(b)
            n = 0
            for y in set(ba) | set(bb):
                sa, sb = ba.get(y), bb.get(y)
                if sa is None or sb is None:
                    n += 4096
                    continue
                n += sum(1 for i in range(4096) if sa[i] != sb[i])
            compared += 1
            if n == 0:
                identical += 1
            else:
                diffs.append((cx, cz, n))

    print("compared %d full chunks: %d identical, %d different, %d skipped (missing or not full)"
          % (compared, identical, len(diffs), skipped))
    for cx, cz, n in sorted(diffs, key=lambda d: -d[2])[:50]:
        print("  chunk %d,%d: %d blocks differ" % (cx, cz, n))
    sys.exit(0 if not diffs else 1)


if __name__ == "__main__":
    main()
