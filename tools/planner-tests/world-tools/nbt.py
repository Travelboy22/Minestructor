import struct, zlib, gzip, io, os
def rd(f, n):
    b = f.read(n)
    if len(b) < n: raise EOFError
    return b
def tag(f, t):
    if t == 1: return struct.unpack('>b', rd(f,1))[0]
    if t == 2: return struct.unpack('>h', rd(f,2))[0]
    if t == 3: return struct.unpack('>i', rd(f,4))[0]
    if t == 4: return struct.unpack('>q', rd(f,8))[0]
    if t == 5: return struct.unpack('>f', rd(f,4))[0]
    if t == 6: return struct.unpack('>d', rd(f,8))[0]
    if t == 7: n = struct.unpack('>i', rd(f,4))[0]; return rd(f,n)
    if t == 8: n = struct.unpack('>H', rd(f,2))[0]; return rd(f,n).decode('utf-8','replace')
    if t == 9:
        et = rd(f,1)[0]; n = struct.unpack('>i', rd(f,4))[0]
        return [tag(f, et) for _ in range(n)]
    if t == 10:
        d = {}
        while True:
            tt = rd(f,1)[0]
            if tt == 0: return d
            n = struct.unpack('>H', rd(f,2))[0]; name = rd(f,n).decode('utf-8','replace')
            d[name] = tag(f, tt)
    if t == 11: n = struct.unpack('>i', rd(f,4))[0]; return list(struct.unpack('>%di'%n, rd(f,4*n)))
    if t == 12: n = struct.unpack('>i', rd(f,4))[0]; return list(struct.unpack('>%dq'%n, rd(f,8*n)))
    raise ValueError(t)
def root(data):
    f = io.BytesIO(data); t = rd(f,1)[0]
    n = struct.unpack('>H', rd(f,2))[0]; rd(f,n)
    return tag(f, t)
def chunk(path, cx, cz):
    with open(path,'rb') as f: hdr = f.read(4096)
    i = 4*((cx & 31) + (cz & 31)*32)
    off = int.from_bytes(hdr[i:i+3],'big'); cnt = hdr[i+3]
    if off == 0: return None
    with open(path,'rb') as f:
        f.seek(off*4096); ln = struct.unpack('>i', f.read(4))[0]; comp = f.read(1)[0]; data = f.read(ln-1)
    if comp == 2: data = zlib.decompress(data)
    elif comp == 1: data = gzip.decompress(data)
    elif comp == 3: pass
    else: raise ValueError('comp %d'%comp)
    return root(data)
