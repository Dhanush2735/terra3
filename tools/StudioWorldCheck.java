package net.buildtheearth.terraplusplus.client;
import java.util.*;
import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import net.buildtheearth.terraplusplus.config.WorldWayPatch;
public class StudioWorldCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        var raw=JsonParser.parseString("{\"type\":\"way\",\"id\":42,\"tags\":{\"layer\":\"-4\",\"building\":\"yes\",\"name\":\"hall\"},\"geometry\":[1,2]}").getAsJsonObject();
        String before=raw.toString();var a=new StudioEdits();var base=Map.of("layer","-4","building","yes");
        a.edit(42,base,"layer","-2");a.edit(42,base,"level","-1");a.edit(42,base,"building",null);a.exclude(77,true);
        for(int i=100;i<900;i++)a.edit(i,Map.of(),"name","हैदराबाद 🏙 "+i);
        var first=WorldWayPatch.parse(a.exportJson());a.reset(42);
        var encoded=WorldWayPatch.CODEC.encodeStart(JsonOps.INSTANCE,first).result().orElseThrow();
        check(encoded.getAsJsonArray().size()>1);
        var second=WorldWayPatch.CODEC.parse(JsonOps.INSTANCE,encoded).result().orElseThrow();
        check(first.json().equals(second.json()));var result=second.apply(raw);var tags=result.getAsJsonObject("tags");
        check(tags.get("layer").getAsString().equals("-2"));check(tags.get("level").getAsString().equals("-1"));check(!tags.has("building"));check(tags.get("name").getAsString().equals("hall"));
        check(raw.toString().equals(before));check(WorldWayPatch.EMPTY.apply(raw)==raw);
        var b=new StudioEdits();b.exclude(42,true);var other=WorldWayPatch.parse(b.exportJson());check(other.apply(raw)==null);check(second.apply(raw)!=null);
        var changed=raw.deepCopy();changed.getAsJsonObject("tags").addProperty("layer","0");
        var partial=second.apply(changed);check(partial!=changed);
        check("0".equals(partial.getAsJsonObject("tags").get("layer").getAsString()));
        check("-1".equals(partial.getAsJsonObject("tags").get("level").getAsString()));
        check(!partial.getAsJsonObject("tags").has("building"));
        var rel=raw.deepCopy();rel.addProperty("type","relation");check(other.apply(rel)==rel);rel.addProperty("type","node");check(other.apply(rel)==rel);
        check(WorldWayPatch.CODEC.parse(JsonOps.INSTANCE,JsonParser.parseString("[\"bad\"]")).error().isPresent());
        check(WorldWayPatch.CODEC.parse(JsonOps.INSTANCE,new JsonArray()).result().orElseThrow().empty());
        for(int i=100;i<900;i++){var obj=raw.deepCopy();obj.addProperty("id",i);obj.getAsJsonObject("tags").remove("name");check(second.apply(obj).getAsJsonObject("tags").get("name").getAsString().endsWith(" "+i));}
        System.out.println(n+" world patch checks passed");
    }
}
