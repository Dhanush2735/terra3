"""Golden Gate deck vs ground, with TRUE along-distance and chunk presence."""
import json,sys,math
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import save_dump as D
wb=json.load(open('/var/tmp/osm2/ways_blocks.json'))['ways']
w=wb['537838948']; P=w['blocks']
segs=[]; acc=0
for (x0,z0),(x1,z1) in zip(P,P[1:]):
    L=math.hypot(x1-x0,z1-z0); segs.append((x0,z0,x1,z1,acc,L)); acc+=L
print(f"# way 537838948 total {acc:.0f} m; first node {P[0]}  last node {P[-1]}")
DECK={'black_concrete','yellow_concrete'}
step=25.0
print(f"{'m':>6}  {'x':>10} {'z':>10}  {'deck':>5} {'water':>5} {'land':>5}  note")
built=gap=missing_chunk=0
for (ax,az,bx,bz,off,L) in segs:
    n=max(1,int(L/step))
    for i in range(n):
        t=i/n
        x=int(round(ax+(bx-ax)*t)); z=int(round(az+(bz-az)*t))
        top,ty=D.top_block(x,z)
        m=off+t*L
        if ty is None:
            missing_chunk+=1
            print(f"{m:6.0f}  {x:10d} {z:10d}   ---   ---   ---  NOT IN SAVE (chunk not generated)")
            continue
        deck=None; water=None; land=None
        for y in range(ty,-64,-1):
            b=(D.get_block(x,y,z) or '').replace('minecraft:','')
            if b=='water' and water is None: water=y
            if b in DECK and deck is None: deck=y
        base=water
        note=''
        if deck: built+=1
        else:
            gap+=1
        print(f"{m:6.0f}  {x:10d} {z:10d}  {str(deck):>5} {str(water):>5} {str(land):>5}  {note}")
print(f"# deck {built} samples, no deck {gap}, not in save {missing_chunk}")
