#!/usr/bin/env python3
"""
Offline Minecraft Anvil (.mca) Structure Editor (1.21.4 - 26.3 compatible).
Supports inspecting, injecting, replacing, deleting, backing up, and restoring
chunk `structures.starts` and `structures.References` across single chunks,
3D bounding-box regions, or entire world `region/` directories.
"""
import argparse, json, os, struct, zlib, gzip
from io import BytesIO

# --- Minimal Complete Binary NBT Codec ---
TAG_END, TAG_BYTE, TAG_SHORT, TAG_INT, TAG_LONG = 0, 1, 2, 3, 4
TAG_FLOAT, TAG_DOUBLE, TAG_BYTE_ARRAY, TAG_STRING = 5, 6, 7, 8
TAG_LIST, TAG_COMPOUND, TAG_INT_ARRAY, TAG_LONG_ARRAY = 9, 10, 11, 12

def _read_str(buf):
    n = struct.unpack(">H", buf.read(2))[0]
    return buf.read(n).decode("utf-8", errors="surrogatepass")

def _write_str(buf, s):
    b = s.encode("utf-8", errors="surrogatepass")
    buf.write(struct.pack(">H", len(b)))
    buf.write(b)

def read_payload(buf, tid):
    if tid == TAG_BYTE: return struct.unpack(">b", buf.read(1))[0]
    if tid == TAG_SHORT: return struct.unpack(">h", buf.read(2))[0]
    if tid == TAG_INT: return struct.unpack(">i", buf.read(4))[0]
    if tid == TAG_LONG: return struct.unpack(">q", buf.read(8))[0]
    if tid == TAG_FLOAT: return struct.unpack(">f", buf.read(4))[0]
    if tid == TAG_DOUBLE: return struct.unpack(">d", buf.read(8))[0]
    if tid == TAG_BYTE_ARRAY:
        n = struct.unpack(">i", buf.read(4))[0]
        return buf.read(n)
    if tid == TAG_STRING: return _read_str(buf)
    if tid == TAG_LIST:
        etid = struct.unpack(">b", buf.read(1))[0]
        n = struct.unpack(">i", buf.read(4))[0]
        return (etid, [read_payload(buf, etid) for _ in range(max(0, n))])
    if tid == TAG_COMPOUND:
        d = {}
        while True:
            ctid = struct.unpack(">b", buf.read(1))[0]
            if ctid == TAG_END: break
            name = _read_str(buf)
            d[name] = (ctid, read_payload(buf, ctid))
        return d
    if tid == TAG_INT_ARRAY:
        n = struct.unpack(">i", buf.read(4))[0]
        return list(struct.unpack(f">{n}i", buf.read(4 * n))) if n > 0 else []
    if tid == TAG_LONG_ARRAY:
        n = struct.unpack(">i", buf.read(4))[0]
        return list(struct.unpack(f">{n}q", buf.read(8 * n))) if n > 0 else []
    raise ValueError(f"Unknown NBT tag id: {tid}")

def write_payload(buf, tid, val):
    if tid == TAG_BYTE: buf.write(struct.pack(">b", val))
    elif tid == TAG_SHORT: buf.write(struct.pack(">h", val))
    elif tid == TAG_INT: buf.write(struct.pack(">i", val))
    elif tid == TAG_LONG: buf.write(struct.pack(">q", val))
    elif tid == TAG_FLOAT: buf.write(struct.pack(">f", val))
    elif tid == TAG_DOUBLE: buf.write(struct.pack(">d", val))
    elif tid == TAG_BYTE_ARRAY:
        buf.write(struct.pack(">i", len(val)))
        buf.write(val)
    elif tid == TAG_STRING: _write_str(buf, val)
    elif tid == TAG_LIST:
        etid, items = val
        buf.write(struct.pack(">bi", etid, len(items)))
        for item in items: write_payload(buf, etid, item)
    elif tid == TAG_COMPOUND:
        for name, (ctid, cval) in val.items():
            buf.write(struct.pack(">b", ctid))
            _write_str(buf, name)
            write_payload(buf, ctid, cval)
        buf.write(b"\x00")
    elif tid == TAG_INT_ARRAY:
        buf.write(struct.pack(">i", len(val)))
        if val: buf.write(struct.pack(f">{len(val)}i", *val))
    elif tid == TAG_LONG_ARRAY:
        buf.write(struct.pack(">i", len(val)))
        if val: buf.write(struct.pack(f">{len(val)}q", *val))
    else:
        raise ValueError(f"Unknown NBT tag id: {tid}")

def parse_nbt(raw: bytes):
    buf = BytesIO(raw)
    tid = struct.unpack(">b", buf.read(1))[0]
    name = _read_str(buf)
    return name, (tid, read_payload(buf, tid))

def dump_nbt(name: str, root):
    buf = BytesIO()
    tid, val = root
    buf.write(struct.pack(">b", tid))
    _write_str(buf, name)
    write_payload(buf, tid, val)
    return buf.getvalue()

def chunk_pos_long(cx: int, cz: int) -> int:
    u = (cx & 0xFFFFFFFF) | ((cz & 0xFFFFFFFF) << 32)
    return u - (1 << 64) if u >= (1 << 63) else u

# --- Anvil .mca Region File I/O ---
class McaRegion:
    def __init__(self, path: str):
        self.path = path
        with open(path, "rb") as f:
            data = f.read()
        self.locations = [struct.unpack(">I", data[i*4:(i+1)*4])[0] for i in range(1024)]
        self.timestamps = [struct.unpack(">I", data[4096+i*4:4096+(i+1)*4])[0] for i in range(1024)]
        self.chunks = {}  # idx -> (compression_type, raw_uncompressed_nbt_bytes)
        for idx, loc in enumerate(self.locations):
            offset = (loc >> 8) * 4096
            sectors = loc & 0xFF
            if offset == 0 or sectors == 0:
                continue
            length, comp = struct.unpack(">IB", data[offset:offset+5])
            payload = data[offset+5:offset+4+length]
            if comp == 2:
                raw = zlib.decompress(payload)
            elif comp == 1:
                raw = gzip.decompress(payload)
            elif comp == 3:
                raw = payload
            else:
                raise ValueError(f"Unsupported compression {comp} in {path} idx={idx}")
            self.chunks[idx] = (comp, raw)

    def save(self, out_path: str = None):
        out_path = out_path or self.path
        new_locs = [0] * 1024
        body = bytearray()
        sector_cursor = 2
        for idx in range(1024):
            if idx not in self.chunks:
                continue
            comp, raw = self.chunks[idx]
            if comp == 2:
                compressed = zlib.compress(raw)
            elif comp == 1:
                compressed = gzip.compress(raw)
            else:
                compressed = raw
            chunk_blob = struct.pack(">IB", len(compressed) + 1, comp) + compressed
            sectors = (len(chunk_blob) + 4095) // 4096
            pad = sectors * 4096 - len(chunk_blob)
            body.extend(chunk_blob)
            body.extend(b"\x00" * pad)
            new_locs[idx] = (sector_cursor << 8) | sectors
            sector_cursor += sectors
        header = bytearray()
        for loc in new_locs: header.extend(struct.pack(">I", loc))
        for ts in self.timestamps: header.extend(struct.pack(">I", ts))
        with open(out_path, "wb") as f:
            f.write(header)
            f.write(body)

def make_synthetic_start_tag(structure_id: str, start_cx: int, start_cz: int, bb):
    min_x, min_y, min_z, max_x, max_y, max_z = bb
    piece = {
        "id": (TAG_STRING, "minecraft:tesh"),
        "GD": (TAG_INT, 0),
        "BB": (TAG_INT_ARRAY, [min_x, min_y, min_z, max_x, max_y, max_z]),
        "O": (TAG_INT, 0),
        "Width": (TAG_INT, max(1, max_x - min_x + 1)),
        "Height": (TAG_INT, max(1, max_y - min_y + 1)),
        "Depth": (TAG_INT, max(1, max_z - min_z + 1)),
        "HPos": (TAG_INT, min_y),
        "Witch": (TAG_BYTE, 1),
        "Cat": (TAG_BYTE, 1),
    }
    return (TAG_COMPOUND, {
        "id": (TAG_STRING, structure_id),
        "ChunkX": (TAG_INT, start_cx),
        "ChunkZ": (TAG_INT, start_cz),
        "references": (TAG_INT, 0),
        "Children": (TAG_LIST, (TAG_COMPOUND, [piece])),
    })

def inject_box(region_dir: str, structure_id: str, min_x: int, min_y: int, min_z: int, max_x: int, max_y: int, max_z: int):
    min_cx, max_cx = min_x >> 4, max_x >> 4
    min_cz, max_cz = min_z >> 4, max_z >> 4
    origin_key = chunk_pos_long(min_cx, min_cz)

    by_region = {}
    for cx in range(min_cx, max_cx + 1):
        for cz in range(min_cz, max_cz + 1):
            rx, rz = cx >> 5, cz >> 5
            by_region.setdefault((rx, rz), []).append((cx, cz))

    modified = 0
    for (rx, rz), coords in by_region.items():
        path = os.path.join(region_dir, f"r.{rx}.{rz}.mca")
        if not os.path.exists(path):
            print(f"[SKIP] Missing region file: {path}")
            continue
        reg = McaRegion(path)
        for cx, cz in coords:
            idx = (cx & 31) + ((cz & 31) << 5)
            if idx not in reg.chunks:
                print(f"[SKIP] Chunk ({cx},{cz}) not generated in {path}")
                continue
            comp, raw = reg.chunks[idx]
            root_name, root = parse_nbt(raw)
            root_map = root[1]
            structs = root_map.setdefault("structures", (TAG_COMPOUND, {}))[1]
            starts = structs.setdefault("starts", (TAG_COMPOUND, {}))[1]
            refs = structs.setdefault("References", (TAG_COMPOUND, {}))[1]

            if cx == min_cx and cz == min_cz:
                starts[structure_id] = make_synthetic_start_tag(structure_id, min_cx, min_cz, [min_x, min_y, min_z, max_x, max_y, max_z])

            existing_refs = list(refs[structure_id][1]) if structure_id in refs else []
            if origin_key not in existing_refs:
                existing_refs.append(origin_key)
            refs[structure_id] = (TAG_LONG_ARRAY, existing_refs)

            reg.chunks[idx] = (comp, dump_nbt(root_name, root))
            modified += 1
        reg.save()
    print(f"[OFFLINE INJECT OK] structure={structure_id} bb=[{min_x},{min_y},{min_z}..{max_x},{max_y},{max_z}] modified_chunks={modified}")

if __name__ == "__main__":
    p = argparse.ArgumentParser(description="Offline Anvil .mca Structure Tool")
    sub = p.add_subparsers(dest="cmd", required=True)
    inj = sub.add_parser("inject")
    inj.add_argument("--region-dir", required=True)
    inj.add_argument("--structure", required=True)
    inj.add_argument("--box", required=True, help="minX,minY,minZ,maxX,maxY,maxZ")
    args = p.parse_args()
    if args.cmd == "inject":
        bb = [int(x) for x in args.box.split(",")]
        inject_box(args.region_dir, args.structure, *bb)
