package net.buildtheearth.terraplusplus.generator.osm;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import net.buildtheearth.terraplusplus.config.*;
/** Fixture emitted by the HTML 4.7 changes() function. No game classes required. */
public class StudioIntegrationCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    /** Depth number the tunnel rules give a way with these tags. */
    static int depth(JsonObject obj){var t=obj.getAsJsonObject("tags");return OsmLayerRules.effectiveTunnelLevel(OsmLayerRules.parseLayer(t.get("layer").getAsString()),t.get("level").getAsString());}
    public static void main(String[] args)throws Exception{
        var draft=new WayEdits();draft.read(Path.of("tools/studio_html_v4_fixture.json"));check(draft.ids().size()==2);
        var codec=WorldWayPatch.CODEC;var ops=JsonOps.INSTANCE;
        var patch=codec.parse(ops,codec.encodeStart(ops,WorldWayPatch.parse(draft.exportJson())).result().orElseThrow()).result().orElseThrow();
        String raw="{\"type\":\"way\",\"id\":660097256,\"tags\":{\"layer\":\"-4\",\"level\":\"-1\",\"highway\":\"footway\"}}";
        for(int i=0;i<2;i++){
            var source=JsonParser.parseString(raw).getAsJsonObject();var changed=patch.apply(source);
            check(changed!=source);check(depth(changed)==2);
            check(WorldWayPatch.EMPTY.apply(source)==source);check(depth(source)==4);check(source.toString().equals(raw));
            source.getAsJsonObject("tags").addProperty("layer","-3");
            var partial=patch.apply(source);
            check(partial!=source);
            check("-3".equals(partial.getAsJsonObject("tags").get("layer").getAsString()));
            check("-2".equals(partial.getAsJsonObject("tags").get("level").getAsString()));
            source.addProperty("id",42);check(patch.apply(source)==null);check(WorldWayPatch.EMPTY.apply(source)!=null);
        }
        var buildingBase=Map.of("building","yes","height","8 m","building:levels","2");
        var buildingEdit=new WayEdits();buildingEdit.edit(77001,buildingBase,"height","12.5 m");
        var heightPatch=WorldWayPatch.parse(buildingEdit.exportJson());
        check(buildingEdit.hasTagOverride(77001,"height"));
        check(heightPatch.hasTagOverride(77001,"height"));
        var layerEdit=new WayEdits();layerEdit.edit(77002,Map.of("layer","0"),"layer","1");
        var layerPatch=WorldWayPatch.parse(layerEdit.exportJson());
        check(layerPatch.hasTagOverride(77002,"layer"));
        // Regression: the actual station has neither layer nor building:levels in OSM.
        // Studio adds only those two tags; the original building tag must remain intact.
        var stationEdits=new WayEdits();
        var stationBase=Map.of("building","train_station");
        stationEdits.edit(500394344L,stationBase,"layer","1");
        stationEdits.edit(500394344L,stationBase,"building:levels","3");
        var stationPatch=WorldWayPatch.parse(stationEdits.exportJson());
        var stationCodec=codec.parse(ops,codec.encodeStart(ops,stationPatch).result().orElseThrow()).result().orElseThrow();
        check(stationCodec.hasTagOverride(500394344L,"layer"));
        check("1".equals(stationCodec.tagOverrideValue(500394344L,"layer")));
        var station=JsonParser.parseString("{\"type\":\"way\",\"id\":500394344,\"tags\":{\"building\":\"train_station\"}}").getAsJsonObject();
        var editedStation=stationCodec.apply(station);
        check(editedStation!=station);
        check("train_station".equals(editedStation.getAsJsonObject("tags").get("building").getAsString()));
        check("1".equals(editedStation.getAsJsonObject("tags").get("layer").getAsString()));
        check("3".equals(editedStation.getAsJsonObject("tags").get("building:levels").getAsString()));
        check(editedStation.getAsJsonObject("tags").size()==3);
        var stationWithStaleLevels=JsonParser.parseString("{\"type\":\"way\",\"id\":500394344,\"tags\":{\"building\":\"train_station\",\"building:levels\":\"4\"}}").getAsJsonObject();
        var partialStation=stationCodec.apply(stationWithStaleLevels);
        check(partialStation!=stationWithStaleLevels);
        check("1".equals(partialStation.getAsJsonObject("tags").get("layer").getAsString()));
        check("4".equals(partialStation.getAsJsonObject("tags").get("building:levels").getAsString()));
        check("train_station".equals(partialStation.getAsJsonObject("tags").get("building").getAsString()));
        var building=JsonParser.parseString("{\"type\":\"way\",\"id\":77001,\"tags\":{\"building\":\"yes\",\"height\":\"8 m\",\"building:levels\":\"2\"}}").getAsJsonObject();
        var changedBuilding=heightPatch.apply(building);
        check(changedBuilding!=building);check("12.5 m".equals(changedBuilding.getAsJsonObject("tags").get("height").getAsString()));
        var heightCodec=codec.parse(ops,codec.encodeStart(ops,heightPatch).result().orElseThrow()).result().orElseThrow();
        check("12.5 m".equals(heightCodec.apply(building).getAsJsonObject("tags").get("height").getAsString()));
        String before=draft.exportJson();
        try{draft.importJson(before.replace("\"before\":", "\"extra\":1,\"before\":"));throw new AssertionError();}catch(IllegalArgumentException ok){check(before.equals(draft.exportJson()));}
        System.out.println(n+" HTML/world codec and building-height override checks passed");
    }
}
