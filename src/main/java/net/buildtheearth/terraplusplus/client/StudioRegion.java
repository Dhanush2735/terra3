package net.buildtheearth.terraplusplus.client;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
/** Natural Earth generalized roads and rivers, not generation inputs. */
final class StudioRegion {
    record Cell(int x,int y,byte[] bytes){}
    static final CompletableFuture<List<Cell>> DATA=CompletableFuture.supplyAsync(StudioRegion::load);
    static List<Cell> load(){
        var data=StudioRegion.class.getResourceAsStream("/assets/terraplusplus/studio_lines.gz");
        if(data==null)return List.of();
        var result=new ArrayList<Cell>();
        try(var in=new DataInputStream(new BufferedInputStream(new GZIPInputStream(data)))){
            for(int hi;(hi=in.read())!=-1;){
                int x=(short)(hi*256+in.readUnsignedByte()),y=in.readShort(),n=in.readInt();
                if(n<0||n>8000000||n%9!=0)return List.of();
                byte[] b=new byte[n];in.readFully(b);result.add(new Cell(x,y,b));
            }
        }catch(IOException bad){return List.of();}
        return List.copyOf(result);
    }
    interface Sink{void segment(int kind,double x,double y,double u,double v);}
    static void visit(StudioMap m,Sink sink){
        if(m.zoom()<12)return;
        double sx=m.horizontal(),sy=m.scale();
        for(var cell:DATA.getNow(List.of())){
            double mid=m.x(cell.x+1),top=m.y(cell.y);
            if(mid+1.26*sx<0||mid-1.26*sx>m.width||top+.26*sy<0||top-2.26*sy>m.height)continue;
            var b=ByteBuffer.wrap(cell.bytes);
            while(b.hasRemaining()){
                int kind=b.get();double x=mid+(b.getShort()*.0001-1)*sx,y=top-b.getShort()*.0001*sy;
                double u=mid+(b.getShort()*.0001-1)*sx,v=top-b.getShort()*.0001*sy;
                if(Math.max(x,u)<0||Math.min(x,u)>m.width||Math.max(y,v)<0||Math.min(y,v)>m.height)continue;
                sink.segment(kind,x,y,u,v);
            }
        }
    }
}
