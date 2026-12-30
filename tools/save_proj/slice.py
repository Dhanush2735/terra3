"""Vertical slice through the save: prints a block map for a plane."""
import sys
sys.path.insert(0,'/home/user/ws_extract/src/terra3/tools')
import save_dump as D
x0,x1=int(sys.argv[1]),int(sys.argv[2])
z0,z1=int(sys.argv[3]),int(sys.argv[4])
y0,y1=int(sys.argv[5]),int(sys.argv[6])
axis=sys.argv[7] if len(sys.argv)>7 else 'x'   # 'x' = vary x, fixed z; 'z' = vary z
fixed=int(sys.argv[8]) if len(sys.argv)>8 else (z0 if axis=='x' else x0)
step=int(sys.argv[9]) if len(sys.argv)>9 else 1
CODE={'air':' ','cave_air':' ','water':'~','rail':'=','gravel':'g','stone_bricks':'#',
      'tuff':'t','dirt':'d','stone':'s','grass_block':',','black_concrete':'B',
      'yellow_concrete':'Y','gray_concrete':'G','smooth_stone':'_','oak_planks':'p',
      'cobblestone':'c','polished_andesite':'a','white_concrete':'W','dirt_path':'-',
      'andesite':'n','deepslate':'D','sand':'o','cobblestone_wall':'w','iron_block':'I'}
hdr=[]
rows=[]
for y in range(y1,y0-1,-1):
    line=[]
    for v in range(x0,x1+1,step):
        x,z=(v,fixed) if axis=='x' else (fixed,v)
        b=(D.get_block(x,y,z) or 'x').replace('minecraft:','')
        line.append(CODE.get(b,'?'))
    rows.append((y,''.join(line)))
if axis=='x':
    print('     '+''.join(str((x0+i*step)//10%10) for i in range((x1-x0)//step+1)))
else:
    print('     '+''.join(str((z0+i*step)//10%10) for i in range((z1-z0)//step+1)))
for y,l in rows: print(f"y{y:4d} {l}")
print('legend: B black_concrete Y yellow G gray _ smooth_stone # stone_bricks = rail g gravel t tuff d dirt s stone , grass ? other x missing')
