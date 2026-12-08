"""Minimal EDIABAS .prg (BEST/2 object) reader: jobs, tables, immediate strings in job code.
Layout per EdiabasLib: XOR 0xF7 encryption; 0x84 table list offset, 0x88 job list offset."""
import struct, sys

def u32(b, o): return struct.unpack_from('<I', b, o)[0]

class Prg:
    def __init__(self, path):
        self.raw = open(path, 'rb').read()
        self.d = bytes(x ^ 0xF7 for x in self.raw)

    def cstr(self, o, n):
        s = self.d[o:o + n]
        return s.split(b'\0')[0].decode('latin1')

    def jobs(self):
        o = u32(self.raw, 0x88)
        n = u32(self.raw, o)
        out = []
        for i in range(n):
            e = o + 4 + i * 0x44
            out.append((self.cstr(e, 0x40), u32(self.d, e + 0x40)))
        return out

    def tables(self):
        o = u32(self.raw, 0x84)
        n = u32(self.d, o)
        res = {}
        for i in range(n):
            e = o + 4 + i * 0x50
            name = self.cstr(e, 0x40)
            toff, cols, rows = u32(self.d, e + 0x40), u32(self.d, e + 0x48), u32(self.d, e + 0x4C)
            p = toff
            data = []
            for r in range(rows + 1):
                row = []
                for c in range(cols):
                    end = self.d.index(b'\0', p)
                    row.append(self.d[p:end].decode('latin1'))
                    p = end + 1
                data.append(row)
            res[name] = data
        return res

    # operand byte sizes by addressing mode (EdiabasLib OpAddrMode)
    SZ = {0: 0, 1: 1, 2: 1, 3: 1, 4: 1, 5: 1, 6: 2, 7: 4, 9: 3, 10: 2, 11: 4, 12: 5, 13: 4, 14: 4, 15: 3}

    def code(self, off, maxlen=20000):
        """yield (pos, opcode, [(mode, bytes)]) until eoj (0x1D)."""
        d, p = self.d, off
        while p < off + maxlen:
            op, modes = d[p], d[p + 1]
            q = p + 2
            args = []
            for m in (modes >> 4, modes & 0xF):
                if m == 8:
                    ln = struct.unpack_from('<H', d, q)[0]
                    args.append((8, d[q + 2:q + 2 + ln])); q += 2 + ln
                else:
                    args.append((m, d[q:q + self.SZ.get(m, 0)])); q += self.SZ.get(m, 0)
            yield p, op, args
            p = q
            if op == 0x1D:
                return

    def job_strings(self, name):
        for jn, off in self.jobs():
            if jn.upper() == name.upper():
                return [(op, a[1]) for _, op, args in self.code(off) for a in args if a[0] == 8]
        return None

if __name__ == '__main__':
    p = Prg(sys.argv[1])
    js = p.jobs()
    print(len(js), 'jobs:', ' '.join(j for j, _ in js)[:1500])
    for j in sys.argv[2:]:
        print('==', j)
        for op, s in p.job_strings(j) or []:
            print(f'  op{op:02x}', s.hex(' '), repr(s[:40]) if all(32 <= c < 127 for c in s) else '')
