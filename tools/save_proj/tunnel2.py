"""Every road level (black/yellow concrete) in a vertical window, along a way."""
import json,sys,math
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import save_dump as D
wb=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
wid=sys.argv[1]; step=float(sys.argv[2]); ylo,yhi=int(sys.argv[3]),int(sys.argv[4])
w=wb[wid]; P=w['blocks']
print(f"# {wid} {w['tags'].get('name')}  window y{ylo}..{yhi}")
for (x0,z0),(x1,z1) in zip(P,P[1:]):
    n=max(1,int(math.hypot(x1-x0,z1-z0)/step))
    for i in range(n):
        t=i/n
        x=int(round(x0+(x1-x0)*t)); z=int(round(z0+(z1-z0)*t))
        lev=[]
        for y in range(yhi,ylo-1,-1):
            b=(D.get_block(x,y,z) or '').replace('minecraft:','')
            if b in ('black_concrete','yellow_concrete'):
                lev.append(y)
        print(f"{x} {z}  road levels {lev}")
