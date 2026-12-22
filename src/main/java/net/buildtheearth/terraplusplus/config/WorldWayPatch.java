package net.buildtheearth.terraplusplus.config;

import com.google.gson.*;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import java.util.*;
import java.nio.charset.StandardCharsets;

/** World generator codec payload. No client dependencies or mutable global draft. */
public final class WorldWayPatch {
    private static final int MAX=4_000_000, CHUNK=16000;
    public static final WorldWayPatch EMPTY=new WorldWayPatch(new WayEdits(),"");
    public static final Codec<WorldWayPatch> CODEC=Codec.STRING.listOf().comapFlatMap(WorldWayPatch::decode,WorldWayPatch::parts);
    private final WayEdits edits;
    private final String json;
    private final Map<Long,BuildingReserve> reserves;
    public boolean near(double south,double north,double west,double east){
        for(var r:reserves.values())if(r.nearby(south,north,west,east))return true;
        return false;
    }
    public boolean replaces(double[][] ring){for(var r:reserves.values())if(r.replaces(ring))return true;return false;}
    public boolean hasReserve(long id){return reserves.containsKey(id);}
    public boolean hasTagOverride(long id,String key){return edits.hasTagOverride(id,key);}
    public String tagOverrideValue(long id,String key){return edits.tagOverrideValue(id,key);}
    private WorldWayPatch(WayEdits edits,String json){this.edits=edits;this.json=json;this.reserves=edits.footprints();}
    public boolean empty(){return json.isEmpty();}
    public String json(){return json;}
    public static WorldWayPatch parse(String data){
        if(data.getBytes(StandardCharsets.UTF_8).length>MAX)throw new IllegalArgumentException();
        var edits=new WayEdits();edits.importJson(data);
        String normalized=edits.exportJson();
        if(normalized.getBytes(StandardCharsets.UTF_8).length>MAX)throw new IllegalArgumentException();
        return new WorldWayPatch(edits,normalized);
    }
    // Keep each NBT string well below the 65535-byte modified UTF limit.
    private List<String> parts(){
        List<String> out=new ArrayList<>();
        for(int start=0;start<json.length();){
            int end=Math.min(start+CHUNK,json.length());
            if(end<json.length()&&Character.isHighSurrogate(json.charAt(end-1)))end--;
            out.add(json.substring(start,end));start=end;
        }
        return out;
    }
    private static DataResult<WorldWayPatch> decode(List<String> parts){
        if(parts.isEmpty())return DataResult.success(EMPTY);
        try{
            if(parts.size()>MAX/(CHUNK-1)+1)throw new IllegalArgumentException();
            for(String part:parts)if(part.isEmpty()||part.length()>CHUNK)throw new IllegalArgumentException();
            return DataResult.success(parse(String.join("",parts)));
        }catch(RuntimeException bad){return DataResult.error(()->"Invalid Studio way changes");}
    }
    /** Returns original, a detached modified element, or null for an excluded way. */
    public JsonObject apply(JsonObject obj){
        if(empty()||!obj.has("type")||!"way".equals(obj.get("type").getAsString())||!obj.has("id"))return obj;
        long id=obj.get("id").getAsLong();if(!edits.modified(id))return obj;
        var base=new TreeMap<String,String>();
        if(obj.has("tags"))for(var e:obj.getAsJsonObject("tags").entrySet())
            if(e.getValue().isJsonPrimitive())base.put(e.getKey(),e.getValue().getAsString());
        if(edits.excluded(id))return null;
        if(!edits.hasMatchingTagOverride(id,base))return obj;
        var tags=new JsonObject();edits.resolve(id,base).forEach(tags::addProperty);
        var copy=obj.deepCopy();copy.add("tags",tags);return copy;
    }
}
