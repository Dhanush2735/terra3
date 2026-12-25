package net.buildtheearth.terraplusplus.generator.osm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.config.WayEdits;
import net.buildtheearth.terraplusplus.config.WorldWayPatch;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import java.util.*;

/** World Studio's underground preview. The generator's own parser and tunnel rules give every depth. */
public final class StudioDepth {
    private StudioDepth(){}
    /** Height above ground (so negative) of the floor at both ends. {@code built} is false for mapped rooms and platforms, which stay unbuilt. */
    public record Run(double start,double end,boolean built){}
    public static int floor(int layer){return layer>0?-4-8*layer:0;}

    /** Everything below ground among {@code rows}, as the world will have it with these edits. */
    public static Map<OsmStructure,Run> below(List<OsmStructure> rows,WayEdits edits){
        Map<Long,OsmStructure> edited=edits.isEmpty()?Map.of():reread(rows,edits);
        var out=new IdentityHashMap<OsmStructure,Run>();
        var source=new HashMap<Long,OsmStructure>();
        List<OsmStructure> roads=new ArrayList<>(),surface=new ArrayList<>(),buried=new ArrayList<>();
        for(var row:rows){
            var s="way".equals(row.osmElementType)?edited.getOrDefault(row.osmId,row):row;
            if(s.indoorUpperLevel)continue;
            if(OsmStructureGenerator.isTunnelWay(s)){buried.add(s);source.put(s.osmId,row);continue;}
            if(s.underground){
                double y=floor(OsmLayerRules.effectiveTunnelLevel(s.layer,s.levelTag));
                out.put(row,new Run(y,y,false));continue;
            }
            switch(s.type){
                case ROAD,FOOTWAY,CYCLEWAY -> {roads.add(s);surface.add(s);source.put(s.osmId,row);}
                case RAILWAY,BRIDGE -> surface.add(s);
                default -> {}
            }
        }
        // No index: the planner then works from these lists alone and never waits for the network.
        var generator=new OsmStructureGenerator(null,null,TerraWorldConfig.DEFAULT);
        generator.promoteUntaggedTunnelEntranceStairs(roads,surface,null,null,buried);
        for(var s:buried){
            int start=OsmStructureGenerator.tunnelFloorOffsetFor(s),end=start;
            if(s.tunnelShape==OsmStructureIndex.TunnelShape.SUBWAY_STAIRS){
                var plan=generator.resolveSubwayStairPlan(s,buried,surface);
                start=plan.startIsBot()?plan.lowOff():plan.highOff();
                end=plan.startIsBot()?plan.highOff():plan.lowOff();
            }
            out.put(source.get(s.osmId),new Run(-start,-end,true));
        }
        return out;
    }

    /** Edited ways, and the paths they may join, read again exactly as world generation reads them. */
    private static Map<Long,OsmStructure> reread(List<OsmStructure> rows,WayEdits edits){
        var ways=new JsonArray();var floors=new HashSet<Long>();
        for(var s:rows){
            if(!"way".equals(s.osmElementType)||s.rawTags==null)continue;
            boolean changed=edits.modified(s.osmId);
            if(!changed&&s.layer>=0&&!s.rawTags.containsKey("highway"))continue;
            var way=new JsonObject();var tags=new JsonObject();var ids=new JsonArray();var points=new JsonArray();
            s.rawTags.forEach(tags::addProperty);
            // Tagged nodes (a lift, say) are not among the rows, but untagged paths take their floor.
            s.nodeFloors.forEach((id,floor)->{
                if(!floors.add(id))return;
                var node=new JsonObject();var level=new JsonObject();level.addProperty("level",Integer.toString(floor));
                node.addProperty("type","node");node.addProperty("id",id);node.add("tags",level);ways.add(node);
            });
            for(var n:s.nodes){
                var p=new JsonObject();p.addProperty("lat",n.lat);p.addProperty("lon",n.lon);points.add(p);ids.add(n.nodeId);
            }
            way.addProperty("type","way");way.addProperty("id",s.osmId);
            way.add("tags",tags);way.add("nodes",ids);way.add("geometry",points);ways.add(way);
        }
        var root=new JsonObject();root.add("elements",ways);
        var index=new OsmStructureIndex(WorldWayPatch.parse(edits.exportJson()));
        try{
            var out=new HashMap<Long,OsmStructure>();
            for(var s:index.parseOsmJson(root.toString()).structures)out.put(s.osmId,s);
            return out;
        }finally{index.shutdown();}
    }
}
