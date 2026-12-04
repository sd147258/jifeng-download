import struct
d=open('big.mp4','rb').read()
ftyp=d[0:36]
moov=d[674085:681836]
mo=bytearray(moov)
delta=len(moov)
CONT=[b'moov',b'trak',b'mdia',b'minf',b'stbl',b'edts',b'dinf',b'udta',b'mvex',b'moof',b'traf']
def walk(buf,off,ln):
    p=off
    end=off+ln
    while p+8<=end:
        sz=struct.unpack('>I',buf[p:p+4])[0]; ty=bytes(buf[p+4:p+8])
        hdr=8
        if sz==1:
            sz=struct.unpack('>Q',buf[p+8:p+16])[0]; hdr=16
        elif sz==0: sz=end-p
        if sz<hdr or p+sz>end: return
        if ty==b'stco':
            n=struct.unpack('>I',buf[p+hdr+4:p+hdr+8])[0]
            q=p+hdr+8
            for i in range(n):
                v=struct.unpack('>I',buf[q:q+4])[0]+delta
                buf[q:q+4]=struct.pack('>I',v); q+=4
        elif ty==b'co64':
            n=struct.unpack('>I',buf[p+hdr+4:p+hdr+8])[0]
            q=p+hdr+8
            for i in range(n):
                v=struct.unpack('>Q',buf[q:q+8])[0]+delta
                buf[q:q+8]=struct.pack('>Q',v); q+=8
        elif ty in CONT:
            walk(buf,p+hdr,sz-hdr)
        p+=sz
walk(mo,0,len(mo))
out=ftyp+bytes(mo)+d[36:674085]
open('virtual_test.mp4','wb').write(out)
print(len(out), len(ftyp), len(mo))
