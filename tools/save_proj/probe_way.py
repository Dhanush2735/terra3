"""Probe the built world along an OSM way, straight from the save."""
import json,sys,math
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import save_dump as D

wb=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
wid=sys.argv[1]
step=float(sys.argv[2]) if len(sys.argv)>2 else 8
w=wb[wid]; pts=w['blocks']; name=w['tags'].get('name',wid)
# densify
dense=[]
for (x0,z0),(x1,z1) in zip(pts,pts[1:]):
    n=max(1,int(math.hypot(x1-x0,z1-z0)/step))
    for i in range(n):
        t=i/n
        dense.append((x0+(x1-x0)*t, z0+(z1-z0)*t))
dense.append(tuple(pts[-1]))
print(f"# way {wid} {name}  {len(dense)} samples every {step} m")
tot=0; built=0; runs=[]; cur=None
DEcK={'black_concrete','yellow_concrete','gray_concrete','orange_concrete','smooth_stone',
      'light_gray_concrete','white_concrete','stone_bricks','bricks','asphalt','stone'}
rows=[]
for i,(x,z) in enumerate(dense):
    x,z=int(round(x)),int(round(z))
    b,y=D.top_block(x,z)
    rows.append((x,z,b,y))
    deck = b in DEcK
    tot+=1; built+= 1 if deck else 0
    if cur is None or cur[0]!=deck:
        if cur: runs.append((cur[0],cur[1],i-1,i-cur[1]))
        cur=(deck,i)
runs.append((cur[0],cur[1],len(dense)-1,len(dense)-cur[1]))
print(f"# deck columns {built}/{tot} = {100*built/tot:.0f}%")
for ok,a,b,n in runs:
    print(f"  {'DECK ' if ok else 'MISS '} samples {a}-{b} ({n}) from {rows[a][0]},{rows[a][1]} {rows[a][2]}@{rows[a][3]}")
if '-v' in sys.argv:
    for r in rows: print(r)
