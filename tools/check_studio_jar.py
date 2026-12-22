"""Run with Python 3 on the distributable Forge JAR, not the slim JAR."""
import io,json,sys,zipfile
from pathlib import Path
required='''com.google.flatbuffers.Table com.google.flatbuffers.Utf8 org.wololo.flatgeobuf.generated.Feature org.wololo.flatgeobuf.generated.Header com.twelvemonkeys.imageio.AbstractMetadata com.twelvemonkeys.imageio.StandardImageMetadataSupport com.twelvemonkeys.imageio.plugins.webp.RIFFChunk com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi com.fasterxml.jackson.core.JsonParser com.fasterxml.jackson.annotation.ObjectIdGenerator'''.split()
found={name:[] for name in required}
def inspect(z,path):
    files=set(z.namelist())
    for name in required:
        if name.replace('.','/')+'.class' in files:found[name].append(path)
if len(sys.argv)!=2:sys.exit('Usage: python tools/check_studio_jar.py path/to/distributable.jar')
with zipfile.ZipFile(sys.argv[1]) as z:
    inspect(z,Path(sys.argv[1]).name)
    meta='META-INF/jarjar/metadata.json'
    if meta not in z.namelist():sys.exit('Missing JarJar metadata. Check that this is not the slim JAR.')
    for entry in json.loads(z.read(meta))['jars']:
        path=entry['path']
        with zipfile.ZipFile(io.BytesIO(z.read(path))) as lib:inspect(lib,path)
for name,paths in found.items():print('MISSING' if not paths else 'DUPLICATE' if len(paths)>1 else 'OK',name,*paths)
sys.exit(int(any(len(paths)!=1 for paths in found.values())))
