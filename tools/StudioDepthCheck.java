package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.generator.osm.*;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import java.util.*;
public class StudioDepthCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    static void close(double a,double b){check(Math.abs(a-b)<1e-5);}
    static StudioDepth.Run at(List<OsmStructure> rows,StudioEdits edits,long id){
        for(var e:StudioDepth.below(rows,edits).entrySet())if(e.getKey().osmId==id)return e.getValue();
        return null;
    }
    static void floor(List<OsmStructure> rows,StudioEdits edits,long id,double start,double end){
        var run=at(rows,edits,id);check(run!=null&&run.built());close(run.start(),start);close(run.end(),end);
    }
    static String way(int id,String tags,double... p){
        var nodes=new StringJoiner(",","[","]");var line=new StringJoiner(",","[","]");
        for(int i=0;i<p.length;i+=2){
            nodes.add(Long.toString(9000000+Math.round(p[i]*1e6)*1000+Math.round(p[i+1]*1e6)));
            line.add("{\"lat\":"+(28.63+p[i])+",\"lon\":"+(77.21+p[i+1])+"}");
        }
        return "{\"type\":\"way\",\"id\":"+id+",\"tags\":{"+tags.replace('\'','"')+"},\"nodes\":"+nodes+",\"geometry\":"+line+"}";
    }
    static final String MAP="{\"elements\":["+String.join(",",
        way(1,"'highway':'footway','tunnel':'yes','layer':'-4','level':'-1'",0,0,0,.0004),
        way(2,"'highway':'footway','tunnel':'yes','layer':'-4','level':'-1'",0,.0004,.0004,.0004),
        way(3,"'highway':'steps','tunnel':'yes','incline':'up','layer':'-4','level':'0;-1'",.0004,.0004,.0006,.0004),
        way(4,"'railway':'subway','tunnel':'yes','layer':'-2'",-.0005,0,-.0005,.001),
        way(5,"'highway':'footway','layer':'-1'",-.001,0,-.001,.001),
        way(6,"'railway':'platform','layer':'-2','level':'-1'",-.0008,0,-.0008,.0005))+"]}";
    public static void main(String[] args)throws Exception{
        var c=new StudioCamera(new StudioMap.Point(28,77));
        c.terrain=new StudioTerrain(48,0,0,1200,1200,(x,y)->200+x*.1+y*.05);
        var pts=new StudioCamera.XY[]{new StudioCamera.XY(-100,0),new StudioCamera.XY(100,100),new StudioCamera.XY(0,0)};
        close(c.foundation(pts,false),15);close(c.foundation(pts,true),-10);
        for(int a=0;a<=89;a++){
            c.cx=c.cy=0;c.yaw=.12;c.scale=.7;c.setTilt(a);
            var pivot=c.ground(10,1);var z=c.relief(pivot);c.orbit(10,1,15,-4,1.12);
            var q=c.project(pivot,z);close(q.x(),10);close(q.y(),1);
            for(var p:pts){var v=c.project(p,22);var hit=c.atHeight(v.x(),v.y(),22);close(hit.x(),p.x());close(hit.y(),p.y());}
        }
        // Depths of the preview come from the generator, so its block tables must exist.
        SharedConstants.tryDetectVersion();Bootstrap.bootStrap();
        var index=new OsmStructureIndex();
        try{
            var rows=Arrays.asList(index.parseOsmJson(MAP).structures);
            var none=new StudioEdits();
            // Joined paths each keep the depth of their own tags: layer=-4 comes before level=-1.
            floor(rows,none,1,-36,-36);floor(rows,none,2,-36,-36);
            // Steps from that path up to the street.
            var steps=at(rows,none,3);check(steps.built()&&steps.start()==-36&&steps.end()>=-1);
            // Subway without a level: layer gives the depth, and its bore is one block taller. Bare layer=-1: stays on the street.
            floor(rows,none,4,-21,-21);check(at(rows,none,5)==null);
            // Platforms below ground are not built.
            check(!at(rows,none,6).built());
            // An edited layer moves this path and leaves the joined one where it was.
            var edits=new StudioEdits();edits.edit(1,Map.of("layer","-4","level","-1"),"layer","-3");
            floor(rows,edits,1,-28,-28);floor(rows,edits,2,-36,-36);
            var level=new StudioEdits();level.edit(1,Map.of("layer","-4","level","-1"),"level","-2");
            // An edited level changes nothing while there is a layer; without the layer it decides.
            floor(rows,level,1,-36,-36);floor(rows,level,2,-36,-36);
            level.edit(1,Map.of("layer","-4","level","-1"),"layer",null);floor(rows,level,1,-20,-20);
            // The bare layer=-1 path goes below ground once it gets a tunnel tag.
            var tunnel=new StudioEdits();tunnel.edit(5,Map.of(),"tunnel","yes");floor(rows,tunnel,5,-12,-12);
            // What the preview shows is what world generation reads with the same edits.
            var world=new OsmStructureIndex(net.buildtheearth.terraplusplus.config.WorldWayPatch.parse(edits.exportJson()));
            try{for(var s:world.parseOsmJson(MAP).structures)if(s.osmId==1)check(s.layer==-3);else if(s.osmId==2)check(s.layer==-4);}finally{world.shutdown();}
        }finally{index.shutdown();}
        System.out.println(n+" foundation, projection and preview depth checks passed");
    }
}
