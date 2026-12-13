import sys,os,struct
sys.path.insert(0,os.path.dirname(__file__))
from mutf import *
from tr1 import TR as A
from tr2 import TR as B
TR=dict(A); TR.update(B)
for k,v in TR.items():
    assert k.count('\x01')==v.count('\x01'), ('placeholder mismatch',k,v)
    assert '—' not in v, v
root=sys.argv[1]; used=set(); changed=[]
for d,_,fs in os.walk(root):
    for f in fs:
        if not f.endswith('.class'): continue
        p=os.path.join(d,f); data=open(p,'rb').read()
        n,ent,sref,other,end=parse(data)
        repl={}
        for r in sref:
            if r in other: continue
            t,st,en=ent[r]; s=mdecode(data[st+3:en])
            if s in TR and TR[s]!=s: repl[r]=TR[s]; used.add(s)
        if not repl: continue
        out=bytearray(data[:10])
        for k in sorted(ent):
            t,st,en=ent[k]
            if k in repl:
                b=mencode(repl[k]); assert len(b)<65535
                out+=bytes([1])+struct.pack('>H',len(b))+b
            else: out+=data[st:en]
        out+=data[end:]
        open(p,'wb').write(bytes(out)); changed.append(os.path.relpath(p,root).replace(os.sep,'/'))
open(os.path.join(root,'..','changed.txt'),'w').write('\n'.join(changed))
miss=[k for k in TR if k not in used]
print('translated strings',len(used),'classes',len(changed),'missing',len(miss))
for m in miss: print('MISS',repr(m))
