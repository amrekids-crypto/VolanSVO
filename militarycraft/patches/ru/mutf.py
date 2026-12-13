import struct
def mdecode(b):
    out=[];i=0
    while i<len(b):
        c=b[i]
        if c<0x80: out.append(c); i+=1
        elif c>>5==6: out.append(((c&0x1f)<<6)|(b[i+1]&0x3f)); i+=2
        else: out.append(((c&0x0f)<<12)|((b[i+1]&0x3f)<<6)|(b[i+2]&0x3f)); i+=3
    # utf16 units -> str
    return struct.pack('<%dH'%len(out),*out).decode('utf-16-le','surrogatepass')
def mencode(s):
    u=s.encode('utf-16-le','surrogatepass'); units=struct.unpack('<%dH'%(len(u)//2),u); r=bytearray()
    for c in units:
        if 0<c<0x80: r.append(c)
        elif c<0x800: r+=bytes([0xc0|(c>>6),0x80|(c&0x3f)])
        else: r+=bytes([0xe0|(c>>12),0x80|((c>>6)&0x3f),0x80|(c&0x3f)])
    return bytes(r)
def parse(data):
    """returns list of entries: (tag, start, end, payload) and string-ref utf indices, other-ref utf indices"""
    n=struct.unpack('>H',data[8:10])[0]; i=10; k=1; ent={}; sref=set(); other=set()
    while k<n:
        t=data[i]; st=i
        if t==1:
            l=struct.unpack('>H',data[i+1:i+3])[0]; i+=3+l
        elif t in (3,4): i+=5
        elif t in (5,6): i+=9
        elif t in (7,16,19,20): other.add(struct.unpack('>H',data[i+1:i+3])[0]); i+=3
        elif t==8: sref.add(struct.unpack('>H',data[i+1:i+3])[0]); i+=3
        elif t==12: other.add(struct.unpack('>H',data[i+1:i+3])[0]); other.add(struct.unpack('>H',data[i+3:i+5])[0]); i+=5
        elif t in (9,10,11,17,18): i+=5
        elif t==15: i+=4
        else: raise Exception('tag %d'%t)
        ent[k]=(t,st,i)
        k+= 2 if t in (5,6) else 1
    return n,ent,sref,other,i
