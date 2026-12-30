"""What is actually built along an OSM way?  Columns of deck material are
collected straight from the save and binned by distance along the way."""
import json,sys,math,os,collections
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import terra_world_reader as R

WB=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
REG='/home/user/save/New World/region'
DECK={'black_concrete','gray_concrete','orange_concrete','yellow_concrete',
      'light_gray_concrete','smooth_stone','white_concrete','stone_bricks',
      'polished_andesite','blackstone_slab','deepslate_tile_slab'}

wid=sys.argv[1]; half=float(sys.argv[2]) if len(sys.argv)>2 else 18
binm=float(sys.argv[3]) if len(sys.argv)>3 else 50
w=WB[wid]; P=w['blocks']; name=w['tags'].get('name',wid)
# segment list
segs=[]
acc=0
for (x0,z0),(x1,z1) in zip(P,P[1:]):
    L=math.hypot(x1-x0,z1-z0); segs.append((x0,z0,x1,z1,acc,L)); acc+=L
TOT=acc
xs=[p[0] for p in P]; zs=[p[1] for p in P]
x0,x1=min(xs)-half-1,max(xs)+half+1
z0,z1=min(zs)-half-1,max(zs)+half+1
print(f"# way {wid} '{name}'  length {TOT:.0f} m, corridor ±{half:.0f} m, bin {binm:.0f} m")
print(f"# scanning x {x0:.0f}..{x1:.0f}  z {z0:.0f}..{z1:.0f}")

def nearest(px,pz):
    best=(1e18,0)
    for (ax,az,bx,bz,off,L) in segs:
        dx,dz=bx-ax,bz-az
        t=0 if L==0 else max(0,min(1,((px-ax)*dx+(pz-az)*dz)/(L*L)))
        qx,qz=ax+dx*t,az+dz*t
        d=math.hypot(px-qx,pz-qz)
        if d<best[0]: best=(d,off+t*L)
    return best

bins=collections.defaultdict(lambda: [0,None,None,collections.Counter()])
seen=set()
for rz in range(int(z0)//512, int(z1)//512+1):
    for rx in range(int(x0)//512, int(x1)//512+1):
        path=os.path.join(REG,f"r.{rx}.{rz}.mca")
        if not os.path.exists(path) or os.path.getsize(path)<8192: continue
        for ccx,ccz,nbt in R.read_region_silent(path):
            cx,cz=rx*32+ccx,rz*32+ccz
            if cx*16+15<x0 or cx*16>x1 or cz*16+15<z0 or cz*16>z1: continue
            top_id,top_y=R.chunk_surface(nbt)
            if top_id is None: continue
            for lz in range(16):
                for lx in range(16):
                    n=top_id[lz][lx].replace('minecraft:','')
                    y=top_y[lz][lx]
                    if n not in DECK or y is None: continue
                    wx,wz=cx*16+lx,cz*16+lz
                    d,along=nearest(wx,wz)
                    if d>half: continue
                    b=round(along/binm)
                    e=bins[b]
                    e[0]+=1
                    e[1]=y if e[1] is None else min(e[1],y)
                    e[2]=y if e[2] is None else max(e[2],y)
                    e[3][n]+=1
nb=int(TOT/binm)+1
print(f"{'from(m)':>8} {'cols':>5} {'ymin':>5} {'ymax':>5}  blocks")
for b in range(nb):
    e=bins.get(b)
    if e:
        print(f"{b*binm:8.0f} {e[0]:5d} {e[1]:5.0f} {e[2]:5.0f}  {', '.join(f'{k}:{v}' for k,v in e[3].most_common(4))}")
    else:
        print(f"{b*binm:8.0f}     0     -     -  (nothing built)")
