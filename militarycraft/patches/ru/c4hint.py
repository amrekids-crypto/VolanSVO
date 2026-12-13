"""Подсказки C4 под подрыв на F (патч C4Key). python c4hint.py <распакованный jar или папка с классами>"""
import sys, os, struct
sys.path.insert(0, os.path.dirname(__file__))
from mutf import *
TR = {
    'Заряд C4 установлен - зажмите Shift и прыгните дважды, чтобы подорвать': 'Заряд C4 установлен - нажмите F, чтобы подорвать',
    'Подрыв: зажмите Shift и прыгните дважды.': 'Подрыв: нажмите F.',
}
root = sys.argv[1]; used = set()
for d, _, fs in os.walk(root):
    for f in fs:
        if not f.endswith('.class'): continue
        p = os.path.join(d, f); data = open(p, 'rb').read()
        n, ent, sref, other, end = parse(data)
        repl = {}
        for r in sref:
            if r in other: continue
            t, st, en = ent[r]; s = mdecode(data[st + 3:en])
            if s in TR: repl[r] = TR[s]; used.add(s)
        if not repl: continue
        out = bytearray(data[:10])
        for k in sorted(ent):
            t, st, en = ent[k]
            if k in repl:
                b = mencode(repl[k]); out += bytes([1]) + struct.pack('>H', len(b)) + b
            else: out += data[st:en]
        out += data[end:]
        open(p, 'wb').write(bytes(out)); print('patched', os.path.relpath(p, root))
print('used', len(used), 'of', len(TR))
