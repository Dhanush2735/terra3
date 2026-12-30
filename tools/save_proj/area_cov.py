"""What is on the ground inside a closed OSM area, read from the save."""
import json,sys,collections
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import save_dump as D
wb=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
wid=sys.argv[1]; step=int(sys.argv[2]) if len(sys.argv)>2 else 3
w=wb[wid]; P=w['blocks']
xs=[p[0] for p in P]; zs=[p[1] for p in P]
print(f"# {wid} {w['tags'].get('name','')} polygon x {min(xs):.0f}..{max(xs):.0f} z {min(zs):.0f}..{max(zs):.0f}")

def inside(px,pz):
    c=False
    for i in range(len(P)):
        x1,z1=P[i-1]; x2,z2=P[i]
        if (z1>pz)!=(z2>pz):
            xin=x1+(pz-z1)*(x2-x1)/(z2-z1)
            if px<xin: c=not c
    return c
tops=collections.Counter(); ys=collections.Counter(); n=0
for x in range(int(min(xs)),int(max(xs))+1,step):
    for z in range(int(min(zs)),int(max(zs))+1,step):
        if not inside(x,z): continue
        b,y=D.top_block(x,z)
        if y is None: continue
        n+=1; tops[b]+=1; ys[y]+=1
print(f"# {n} interior columns sampled (every {step} blocks)")
for k,v in tops.most_common(12): print(f"   {v:5d} {k}")
print("   heights:", ', '.join(f"y{y}:{c}" for y,c in ys.most_common(6)))
