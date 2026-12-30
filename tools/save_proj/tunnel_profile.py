"""Longitudinal profile of a tunnel/underpass road, read from the save."""
import json,sys,math
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import save_dump as D
wb=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
wid=sys.argv[1]; step=float(sys.argv[2]) if len(sys.argv)>2 else 3
depth=int(sys.argv[3]) if len(sys.argv)>3 else 30
w=wb[wid]; P=w['blocks']
print(f"# way {wid} {w['tags'].get('name')} {w['tags'].get('tunnel','')}")
prev=None
for (x0,z0),(x1,z1) in zip(P,P[1:]):
    n=max(1,int(math.hypot(x1-x0,z1-z0)/step))
    for i in range(n):
        t=i/n
        x=int(round(x0+(x1-x0)*t)); z=int(round(z0+(z1-z0)*t))
        top,ty=D.top_block(x,z)
        # find the road surface below the terrain top
        floor=None
        if ty is not None:
            for y in range(ty-1, ty-depth, -1):
                b=D.get_block(x,y,z)
                b=(b or '').replace('minecraft:','')
                if b in ('black_concrete','yellow_concrete','asphalt'):
                    floor=(y,b); break
        jump='' if (floor and prev and abs(floor[0]-prev)<=1) else ('  <== JUMP' if (floor and prev) else '')
        print(f"{x} {z}  surface {top}@{ty}   road {floor[1] if floor else '-':<16} y={floor[0] if floor else '-':>4}{jump}")
        prev=floor[0] if floor else None
