package net.buildtheearth.terraplusplus.generator.osm;
import java.util.Map;
public class UndergroundEvidenceCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        var a=Map.of("level","-1.5","indoor","yes");
        var b=Map.of("level","-2","highway","corridor");
        var f=Map.of("highway","steps","level","-1.5;-2","incline","down");
        var e=new UndergroundLinks.FloorEvidence(1.5);
        e.observe(0,0,a,true,false);check(!e.supports());
        e.observe(1,2,a,true,false);check(!e.supports());
        e.observe(1,1,Map.of("level","-1.5"),true,false);check(!e.supports());
        e.observe(1,1,f,false,false);check(!e.supports());
        e.observe(1,1,f,true,false);check(e.supports());
        e.observe(1,1,a,true,false);check(e.supports());
        e.observe(2,2,b,true,false);check(!e.supports());
        var r=new UndergroundLinks.FloorEvidence(1.5);
        r.observe(2,2,b,true,false);r.observe(1,1,a,true,false);check(!r.supports());
        var t=new UndergroundLinks.FloorEvidence(2);
        t.observe(3,3,f,false,true);check(t.supports());
        var x=new UndergroundLinks.FloorEvidence(1.5);
        x.observe(1,1,a,false,false);check(x.supports());
        var delhi=new UndergroundLinks.FloorEvidence(1);
        var taggedFootway=Map.of("highway","footway","tunnel","yes","level","-1","layer","-2");
        delhi.observe(5569761522L,5569761522L,taggedFootway,false,false);check(!delhi.supports());
        check(UndergroundRoute.band(taggedFootway)==2 && UndergroundRoute.mappedBand(taggedFootway)==2);
        check(UndergroundPlan.floor(278,UndergroundRoute.band(taggedFootway))==258);
        check(UndergroundRoute.band(Map.of("highway","footway","tunnel","yes","level","-1"))==1);
        var way164683607=Map.of("highway","footway","tunnel","yes","level","-1","layer","-2");
        var way582355770=Map.of("highway","footway","tunnel","yes","level","-1","layer","-2");
        double bandA=UndergroundRoute.band(way164683607),bandB=UndergroundRoute.band(way582355770);
        int floorA=UndergroundPlan.floor(278,bandA),floorB=UndergroundPlan.floor(278,bandB);
        check(bandA==2 && bandB==2 && floorA==258 && floorB==258);
        check(UndergroundLinks.opens(5569761522L,0,5,floorA,floorB,0,1.5));
        delhi.observe(5569761522L,5569761522L,Map.of("level","-2","highway","footway","tunnel","yes"),false,false);
        check(!delhi.supports());
        System.out.println(n+" shared node checks passed");
    }
}
