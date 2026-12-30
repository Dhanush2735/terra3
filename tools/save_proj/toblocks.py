import json,glob,subprocess,sys,re
ways={}
pts=[];keys=[]
for f in sorted(glob.glob('*.json')):
    if f in ('a.json','ways_blocks.json'): continue
    d=json.load(open(f)); els=d['elements']
    way=[e for e in els if e['type']=='way'][0]
    nodes={e['id']:e for e in els if e['type']=='node'}
    seq=[(nodes[n]['lat'],nodes[n]['lon']) for n in way['nodes'] if n in nodes]
    ways[f[:-5]]={'tags':way.get('tags',{}),'nodes':seq}
    for i,(la,lo) in enumerate(seq):
        pts.append((la,lo)); keys.append((f[:-5],i))
args=[]
for la,lo in pts: args += [repr(la),repr(lo)]
out=subprocess.run(['java','-cp','/var/tmp/proj/classes:/home/user/ws_extract/src/terra3/build/resources/main','Main']+args,
                   capture_output=True,text=True,cwd='/var/tmp/proj').stdout.strip().split('\n')
res={}
for (w,i),line in zip(keys,out):
    # lat .. lon .. -> block X,Z
    m=re.search(r'block ([-0-9]+),([-0-9]+)', line)
    bx,bz=m.group(1),m.group(2)
    res.setdefault(w,[]).append([float(bx),float(bz)])
json.dump({'ways':{w:{'tags':v['tags'],'geo':v['nodes'],'blocks':res[w]} for w,v in ways.items()}},open('ways_blocks.json','w'),indent=1)
for w in res:
    b=res[w]
    print(w, len(b), 'blocks x %.0f..%.0f z %.0f..%.0f'%(min(p[0] for p in b),max(p[0] for p in b),min(p[1] for p in b),max(p[1] for p in b)))
