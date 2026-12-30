"""Look for stairs / floor blocks inside a box, by scanning section palettes."""
import json,sys,collections,os
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import terra_world_reader as R, save_dump as D
wb=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
wid=sys.argv[1]
P=wb[wid]['blocks']; xs=[p[0] for p in P]; zs=[p[1] for p in P]
x0,x1=int(min(xs))-2,int(max(xs))+2; z0,z1=int(min(zs))-2,int(max(zs))+2
seen=collections.Counter(); pos=collections.defaultdict(list)
for cx in range(x0>>4,(x1>>4)+1):
    for cz in range(z0>>4,(z1>>4)+1):
        layers=D.load_chunk(cx,cz)
        if not layers: continue
        for sy,(names,data) in layers.items():
            for nm in names:
                if 'stairs' in nm or 'slab' in nm or nm.endswith('_door'):
                    seen[(nm,sy)]+=1
print(f"# {wid}: section palettes in x {x0}..{x1} z {z0}..{z1}")
for (nm,sy),c in sorted(seen.items(), key=lambda kv:-kv[1])[:25]:
    print(f"   {c:5d} sections  y{sy}..{sy+15}  {nm.replace('minecraft:','')}")
if not seen: print("   (no stairs / slabs / doors in any palette)")
