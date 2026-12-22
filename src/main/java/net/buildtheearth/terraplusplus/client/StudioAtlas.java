package net.buildtheearth.terraplusplus.client;
import java.io.*;
import java.util.*;
import java.util.function.ToIntFunction;
/** Natural Earth public-domain country and populated-place labels. */
final class StudioAtlas {
    record Place(int tier,double lon,double lat,String name){}
    record Label(String name,int x,int y,int width,boolean country){}
    private static final List<Place> PLACES=load();
    private static List<Place> load(){
        var data=StudioAtlas.class.getResourceAsStream("/assets/terraplusplus/studio_places.tsv");
        if(data==null)return List.of();
        var rows=new ArrayList<Place>();
        try(var reader=new BufferedReader(new InputStreamReader(data,java.nio.charset.StandardCharsets.UTF_8))){
            for(String line;(line=reader.readLine())!=null;){
                var t=line.split("\t",4);rows.add(new Place(Integer.parseInt(t[0]),Double.parseDouble(t[1]),Double.parseDouble(t[2]),t[3]));
            }
        }catch(IOException e){return List.of();}
        return List.copyOf(rows);
    }
    private record Key(int w,int h,double scale,StudioMap.Point center){}
    private Key last;
    private List<Label> labels=List.of();
    List<Label> layout(StudioMap m,ToIntFunction<String> measure){
        var key=new Key(m.width,m.height,m.scale(),m.at(m.width*.5,m.height*.5));
        if(key.equals(last))return labels;
        var result=new ArrayList<Label>();
        int tier=m.zoom()<2?0:m.zoom()<5?1:m.zoom()<12?2:3;
        outer:for(var p:PLACES){
            if(p.tier>tier)break;
            if(p.tier==0&&tier>=2)continue;
            int x=(int)Math.round(m.x(p.lon)),y=(int)Math.round(m.y(p.lat));
            if(x<0||x>=m.width||y<17||y>m.height-22)continue;
            int w=measure.applyAsInt(p.name)+8;
            if(x-w/2<1||x+(w+1)/2>=m.width)continue;
            for(var q:result)if(Math.abs(q.y-y)<15&&2*Math.abs(q.x-x)<q.width+w+6)continue outer;
            result.add(new Label(p.name,x,y,w,p.tier==0));
            if(result.size()>=120)break;
        }
        last=key;return labels=List.copyOf(result);
    }
}
