import math
def bez(p0,p1,p2,p3,t):
    u=1-t;return tuple(u**3*a+3*u*u*t*b+3*u*t*t*c+t**3*d for a,b,c,d in zip(p0,p1,p2,p3))
def cut(p0,p1,p2,p3,w,n=14,taper=(0.15,1.0)):
    pts=[bez(p0,p1,p2,p3,i/n) for i in range(n+1)]
    L=[];R=[]
    for i,p in enumerate(pts):
        a=pts[max(i-1,0)];b=pts[min(i+1,n)]
        dx,dy=b[0]-a[0],b[1]-a[1];l=math.hypot(dx,dy);nx,ny=-dy/l,dx/l
        t=i/n; k=min(1,t/taper[0]) if t<taper[0] else (1 if t<=taper[1] else max(0,(1-t)/(1-taper[1])))
        h=w/2*max(k,0.25)
        L.append((p[0]+nx*h,p[1]+ny*h));R.append((p[0]-nx*h,p[1]-ny*h))
    poly=L+R[::-1]
    return "M "+" L ".join(f"{x:.1f},{y:.1f}" for x,y in poly)+" Z"
def C(*a,**k): return cut(*a,**k)
outline="""M 368,88 C 360,82 352,78 344,76
C 343,67 336,62 329,64
C 320,40 292,32 272,46 C 256,58 252,76 256,94
C 258,110 248,124 230,136 C 190,162 140,198 100,234
C 80,252 60,266 40,280
L 6,298 L 36,301 L 12,317 L 44,315 L 24,335 L 58,323
C 100,308 150,298 200,298
L 234,301 L 240,333 L 220,341 L 220,348 L 240,345 L 252,349 L 254,343 L 248,337 L 247,302
L 270,304 L 277,336 L 260,344 L 262,350 L 280,347 L 300,353 L 318,351 L 318,345 L 300,342 L 290,338 L 284,302
C 322,294 352,256 357,212 C 361,176 348,150 336,128
C 330,116 334,104 346,97 C 354,95 362,93 368,88 Z"""
holes=[
 "M 306,62 C 306,54 318,54 318,62 C 318,70 306,70 306,62 Z",  # eye
 C((302,148),(312,196),(298,232),(240,248),7,taper=(0.2,0.8)),   # wing front edge
 C((240,248),(190,258),(140,266),(96,272),7,taper=(0.0,0.7)),
]
# covert tier scallops
def scallops(start,end,n,bulge,w):
    out=[];sx,sy=start;ex,ey=end
    for i in range(n):
        a=(sx+(ex-sx)*i/n, sy+(ey-sy)*i/n); b=(sx+(ex-sx)*(i+1)/n, sy+(ey-sy)*(i+1)/n)
        dx,dy=b[0]-a[0],b[1]-a[1];l=math.hypot(dx,dy);nx,ny=dy/l*bulge,-dx/l*bulge
        nx,ny=(-nx,-ny) if ny<0 else (nx,ny)
        out.append(C(a,(a[0]+dx*.2+nx,a[1]+dy*.2+ny),(a[0]+dx*.8+nx,a[1]+dy*.8+ny),b,w,taper=(0.3,0.7)))
    return out
holes+=scallops((288,170),(196,196),3,14,6)
holes+=scallops((292,206),(160,232),4,14,6)
# primaries / secondaries
holes+=[C((238,236),(200,246),(160,252),(110,262),6,taper=(0.2,0.6)),
        C((200,236),(160,244),(130,250),(84,262),6,taper=(0.2,0.6)),
        C((166,236),(140,240),(110,248),(70,262),5.5,taper=(0.2,0.6)),
        # tail feather separations
        C((108,280),(80,288),(60,296),(30,308),5.5,taper=(0.2,0.6)),
        C((130,288),(100,296),(80,306),(48,318),5.5,taper=(0.2,0.6)),
        # neck/chest shading line
        C((262,108),(276,128),(296,140),(320,140),6,taper=(0.3,0.7)),
]
d=outline+"\n"+"\n".join(holes)
print('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 360">\n<!-- Original drawing for Pigeon, built from our own coordinates (no traced artwork): standing pigeon in profile facing right. Absolute M/L/C/Z only, y down. Holes = eye, wing tiers, tail lines (even-odd). -->\n<path fill-rule="evenodd" d="\n'+d+'"/>\n</svg>')
