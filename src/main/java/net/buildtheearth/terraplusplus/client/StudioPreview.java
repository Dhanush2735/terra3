package net.buildtheearth.terraplusplus.client;

import java.util.*;
import java.util.function.BooleanSupplier;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.osm.MicrosoftIndex;
import net.buildtheearth.terraplusplus.generator.osm.SourceCooperativeIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;

/** Independent preview reads. Do not merge, deduplicate, or change generation flags. */
final class StudioPreview {
    record Batch(List<OsmStructure> rows,int missing,int readyMask){}
    // Multipolygon parts can share a way ID. Compare all vertices, not just IDs.
    private record Id(String kind,long id,String type,int n,long hash){}
    private static Id identity(OsmStructure s){
        long hash=1;
        for(var p:s.nodes){hash=31*hash+Double.doubleToLongBits(p.lat);hash=31*hash+Double.doubleToLongBits(p.lon);}
        return new Id(s.osmElementType,s.osmId,s.type.name(),s.nodes.length,hash);
    }
    static Batch batch(int source,List<StudioTiles.Tile> tiles,StudioTiles.Cache<OsmStructure> cache,BooleanSupplier current,int previous,java.util.function.Consumer<List<OsmStructure>> first){
        var out=new LinkedHashMap<Id,OsmStructure>();int missing=0,mask=0,bit=0;
        boolean fresh=false;
        var deferred=new ArrayList<List<OsmStructure>>();
        int published=0;long last=0;
        OsmStructureIndex index=null;
        try{
            for(var tile:tiles){
                bit=bit==0?1:bit<<1;
                if(!current.getAsBoolean())return null;
                var key=new StudioTiles.Key(source,tile);var rows=cache.get(key);
                if(rows==null){
                    if(source==0&&index==null)index=new OsmStructureIndex();
                    try{rows=read(source,tile.bounds(),index);}catch(RuntimeException failed){missing++;continue;}
                    if(!current.getAsBoolean())return null;
                    if(rows==null){missing++;continue;}
                    cache.put(key,rows);fresh=true;
                }
                mask|=bit;
                if(first==null){deferred.add(rows);continue;}
                for(var row:rows)out.putIfAbsent(identity(row),row);
                int ready=Integer.bitCount(mask);
                if(first!=null&&out.size()>published&&ready<tiles.size()&&(published==0||
                        StudioProjection.publish(ready,tiles.size())&&System.nanoTime()-last>150000000L)){
                    first.accept(List.copyOf(out.values()));published=out.size();last=System.nanoTime();
                }
            }
            if(source!=0&&!fresh&&mask==previous)return new Batch(null,missing,mask);

            for(var rows:deferred)for(var row:rows)out.putIfAbsent(identity(row),row);
            return new Batch(List.copyOf(out.values()),missing,mask);
        }finally{if(index!=null)index.shutdown();}
    }
    private static List<OsmStructure> read(int source,StudioViewport v,OsmStructureIndex osm){
        if(source==1){
            var ms=MicrosoftIndex.getInstance();
            if(!ms.isEnabled())throw new IllegalStateException("Index disabled");
            var complete=ms.previewRegion(v.south(),v.north(),v.west(),v.east());
            return complete==null?null:complete.stream()
                .map(b->{var s=b.toOsmStructure();s.osmElementType="microsoft";return s;}).toList();
        }
        if(source==2){
            var buildings=SourceCooperativeIndex.getInstance().previewRegion(
                v.south(),v.north(),v.west(),v.east());
            // Null means pending, deferred or cooling down.
            return buildings==null?null:buildings.stream().map(b->b.toOsmStructure()).toList();
        }

            // The generation API expands every query by .001 degrees. An aligned
            // Studio tile would otherwise load its eight neighbours as well.
            double inset=.00100000001;
            double south=v.south()+inset,north=v.north()-inset,west=v.west()+inset,east=v.east()-inset;
            var rows=osm.getStructuresForChunkBlocking(south,north,west,east,TerraWorldConfig.DEFAULT,15000);
            if(!osm.areTilesLoaded(south,north,west,east))return null;
            return rows==null?null:List.copyOf(rows);

    }
}
