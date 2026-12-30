package net.buildtheearth.terraplusplus.client;

import com.google.gson.JsonParser;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.renderer.GameRenderer;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;

/** Projected vector background. Only visible tiles are requested, with bounded worker admission. */
final class StudioBasemap {
    private static final String ROOT="https://tiles.openfreemap.org/planet";
    private static volatile String template;
    private final LinkedHashMap<String,byte[]> recent=new LinkedHashMap<>(32,.75f,true);
    private int used;
    private final StudioVectorStore disk=new StudioVectorStore(Minecraft.getInstance().gameDirectory.toPath()
            .resolve("terra3").resolve("studio-vector-cache"));
    private record Failure(int attempts,long retryAt){}
    private final Map<Key,Failure> failed=new HashMap<>();
    private byte[] tileBytes(String url)throws IOException{
        synchronized(recent){var hit=recent.get(url);if(hit!=null)return hit;}
        var bytes=disk.get(url);
        if(bytes!=null){synchronized(recent){recent.put(url,bytes);used+=bytes.length;trimMemory();}return bytes;}
        bytes=read(url);
        disk.put(url,bytes);
        synchronized(recent){
            var old=recent.put(url,bytes);used+=bytes.length-(old==null?0:old.length);
            trimMemory();
        }
        return bytes;
    }
    private void trimMemory(){while(used>8388608||recent.size()>48)used-=recent.remove(recent.keySet().iterator().next()).length;}
    private static byte[] read(String url)throws IOException{
        var c=(HttpURLConnection)new URL(url).openConnection();c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(5000);c.setReadTimeout(9000);c.setRequestProperty("User-Agent","Terra3-WorldStudio/4.30");
        try(var raw=new BufferedInputStream(c.getInputStream())){
            raw.mark(4);boolean gzip=raw.read()==31&&raw.read()==139;raw.reset();
            try(InputStream in=gzip?new GZIPInputStream(raw):raw){
                byte[] bytes=in.readNBytes(4000001);if(bytes.length>4000000)throw new IOException("Vector size limit");return bytes;
            }
        }finally{c.disconnect();}
    }
    private static synchronized String source()throws IOException{
        if(template==null){
            String s=JsonParser.parseString(new String(read(ROOT),java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("tiles").get(0).getAsString();
            if(!s.startsWith(ROOT+"/")||!s.endsWith("/{z}/{x}/{y}.pbf"))throw new IOException("Unexpected tile service");
            template=s;
        }
        return template;
    }
    private record Key(int z,int x,int y,boolean areas,boolean roads){
        String url()throws IOException{return source().replace("{z}",""+z).replace("{x}",""+x).replace("{y}",""+y);}
    }
    private record Tile(ResourceLocation texture,List<StudioVector.Label> labels){}
    private record Box(int x,int y,Key key){}
    private record Patch(double x,double y,double width,Tile tile,int tx,int ty,int span){}
    private final List<Patch> patches=new ArrayList<>();
    private StudioProjection projection;
    private record Text(int x,int y,int width,String name,int rank){}
    private final LinkedHashMap<Key,Tile> cache=new LinkedHashMap<>(32,.75f,true);
    private final Set<Key> pending=new HashSet<>();
    private final List<Box> visible=new ArrayList<>();
    private final List<Text> placed=new ArrayList<>();
    private int epoch;private long pause,next;
    private void load(Key key){
        long now=System.currentTimeMillis();
        var failure=failed.get(key);
        if(failure!=null&&now<failure.retryAt)return;
        if(pending.size()>=2||now<pause||now<next||!pending.add(key))return;
        next=now+120;int ticket=epoch;var client=Minecraft.getInstance();
        CompletableFuture.supplyAsync(()->{
            try{return StudioVector.decode(tileBytes(key.url())).render(key.areas,key.roads);}
            catch(IOException ex){throw new java.util.concurrent.CompletionException(ex);}
        }).whenComplete((data,error)->client.execute(()->{
            if(epoch!=ticket)return;pending.remove(key);
            if(error!=null){
                int attempts=failure==null?1:Math.min(5,failure.attempts+1);
                failed.put(key,new Failure(attempts,System.currentTimeMillis()+Math.min(300000,15000L<<(attempts-1))));
                if(template==null)pause=System.currentTimeMillis()+5000;
                return;
            }
            failed.remove(key);
            var tm=client.getTextureManager();var img=new NativeImage(256,256,false);
            for(int i=0;i<65536;i++){int p=data.pixels()[i];img.setPixelRGBA(i%256,i/256,(p&0xff00ff00)|((p>>16)&255)|((p&255)<<16));}
            var id=tm.register("terra3_vector",new DynamicTexture(img));
            cache.put(key,new Tile(id,data.names()));
            if(cache.size()>32)tm.release(cache.remove(cache.keySet().iterator().next()).texture);
        }));
    }
    void close(){epoch++;pending.clear();failed.clear();clear();for(var tile:cache.values())Minecraft.getInstance().getTextureManager().release(tile.texture);cache.clear();}
    void clear(){visible.clear();patches.clear();}
    void paint(GuiGraphics g,StudioMap m,int ox,int oy,boolean areas,boolean roads,StudioCamera camera){
        clear();if(camera==null&&m.scale()<40)return;
        var pr=projection=new StudioProjection(m,camera);
        if(!Double.isFinite(pr.v)||pr.v<0||pr.v>=pr.n)return;
        int mx=(int)pr.u,my=(int)pr.v;
        for(int y=Math.max(0,my-7);y<=Math.min(pr.n-1,my+7);y++)for(int x=mx-7;x<=mx+7;x++){
            if(pr.visible(x,y))visible.add(new Box(x,y,new Key(pr.z,Math.floorMod(x,pr.n),y,areas,roads)));
        }
        visible.sort(Comparator.comparingDouble(b->Math.hypot(b.x+.5-pr.u,b.y+.5-pr.v)));
        if(visible.size()>24)visible.subList(24,visible.size()).clear();
        for(var b:visible){
            var k=b.key;var tile=cache.get(k);
            if(tile!=null){patches.add(new Patch(b.x,b.y,1,tile,0,0,256));continue;}
            load(k);
            if(!roads){
                var prior=cache.get(new Key(k.z,k.x,k.y,areas,true));
                if(prior!=null){patches.add(new Patch(b.x,b.y,1,prior,0,0,256));continue;}
            }
            int level=0;
            for(int i=1;i<=2&&tile==null;i++){
                tile=cache.get(new Key(k.z-i,k.x>>i,k.y>>i,areas,roads));level=i;
            }
            // During zoom-out preserve cached children. Fill missing quadrants
            // with a matching crop of a parent, never stretch a sibling tile.
            for(int j=0;j<4;j++){
                int dx=j&1,dy=j>>1;
                var child=cache.get(new Key(k.z+1,k.x*2+dx,k.y*2+dy,areas,roads));
                double x=b.x+.5*dx,y=b.y+.5*dy;
                if(child!=null)patches.add(new Patch(x,y,.5,child,0,0,256));
                else if(tile!=null){int span=128>>level;
                    patches.add(new Patch(x,y,.5,tile,StudioProjection.parentOffset(k.x,level)+dx*span,
                            StudioProjection.parentOffset(k.y,level)+dy*span,span));}
            }
        }
        if(patches.isEmpty())return;
        g.flush();RenderSystem.enableBlend();RenderSystem.defaultBlendFunc();RenderSystem.disableCull();
        try{
            RenderSystem.setShader(GameRenderer::getPositionTexShader);
            var buffer=Tesselator.getInstance().getBuilder();var pose=g.pose().last().pose();
            for(var patch:patches){
                RenderSystem.setShaderTexture(0,patch.tile.texture);
                buffer.begin(VertexFormat.Mode.QUADS,DefaultVertexFormat.POSITION_TEX);
                int steps=(int)(pr.subdivisions()*patch.width);
                for(int y=0;y<steps;y++)for(int x=0;x<steps;x++)for(int i=0;i<4;i++){
                    double u=(x+(i==1||i==2?1:0))/(double)steps,v=(y+(i>=2?1:0))/(double)steps;
                    var pt=pr.point(patch.x+patch.width*u,patch.y+patch.width*v);
                    buffer.vertex(pose,ox+(float)pt.x(),oy+(float)pt.y(),0)
                        .uv((float)((patch.tx+patch.span*u)/256),(float)((patch.ty+patch.span*v)/256)).endVertex();
                }
                BufferUploader.drawWithShader(buffer.end());
            }
        }finally{RenderSystem.enableCull();RenderSystem.disableBlend();}
    }
    boolean labels(GuiGraphics g,StudioMap m,int ox,int oy){
        var font=Minecraft.getInstance().font;placed.clear();var seen=new HashSet<String>();
        for(int rank=0;rank<=3;rank++)for(var patch:patches){
            var tile=patch.tile;
            for(var n:tile.labels){
                if(n.rank()!=rank||rank==3&&projection.z<13||rank==2&&projection.z<11||seen.contains(n.text()))continue;
                double u=(n.u()*256-patch.tx)/patch.span,v=(n.v()*256-patch.ty)/patch.span;
                if(u<0||u>=1||v<0||v>=1)continue;
                var pt=projection.point(patch.x+patch.width*u,patch.y+patch.width*v);
                int x=ox+(int)Math.round(pt.x()),y=oy+(int)Math.round(pt.y());
                if(y<oy+58||y>oy+m.height-22||x<ox||x>ox+m.width||x>ox+m.width-44&&y<oy+82)continue;
                int w=font.width(n.text())+6;if(x-w/2<ox||x+w/2>ox+m.width)continue;
                boolean free=true;for(var q:placed)if(Math.abs(q.y-y)<15&&2*Math.abs(q.x-x)<w+q.width+8){free=false;break;}
                if(!free)continue;seen.add(n.text());placed.add(new Text(x,y,w,n.text(),rank));
                g.fill(x-w/2,y-6,x+w/2+1,y+6,0xB512232C);
                g.drawCenteredString(font,n.text(),x,y-4,rank==0?0xFFFFE7AF:rank==1?0xFF96E9FF:0xFFE4EEF1);
                if(placed.size()>=64)return true;
            }
        }
        return !placed.isEmpty();
    }
}
