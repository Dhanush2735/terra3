package net.buildtheearth.terraplusplus.generator.osm;

import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import java.util.*;

/** Owner rule of 2026-12-23: underground depth comes from a way's own tags, {@code layer} first, {@code level} next. */
public class TagDepthCheck {
    static int n;
    static void eq(Object a,Object b,String what){if(!a.equals(b))throw new AssertionError(what+": "+a+", expected "+b);n++;}
    /** Points are {row, column} on a 11 m grid; equal points are one shared map node. */
    static String way(int id,String tags,int... p){
        var nodes=new StringJoiner(",","[","]");var line=new StringJoiner(",","[","]");
        for(int i=0;i<p.length;i+=2){
            nodes.add(Integer.toString(1000000+p[i]*1000+p[i+1]));
            line.add("{\"lat\":"+(28.63+p[i]*1e-4)+",\"lon\":"+(77.21+p[i+1]*1e-4)+"}");
        }
        return "{\"type\":\"way\",\"id\":"+id+",\"tags\":{"+tags.replace('\'','"')+"},\"nodes\":"+nodes+",\"geometry\":"+line+"}";
    }
    /** The same way with map nodes of its own: in the same place, but joined to nothing. */
    static String apart(String way){return way.replaceAll("(?<=[\\[,])1(?=\\d{6}[,\\]])","2");}
    /** Ids of the ways that are built below ground. */
    static Set<Long> below(String... ways){
        var road=new ArrayList<OsmStructure>();var street=new ArrayList<OsmStructure>();var buried=new ArrayList<OsmStructure>();
        for(var s:read(ways))if(OsmStructureGenerator.isTunnelWay(s))buried.add(s);else{road.add(s);street.add(s);}
        new OsmStructureGenerator(null,null,TerraWorldConfig.DEFAULT).promoteUntaggedTunnelEntranceStairs(road,street,null,null,buried);
        var ids=new TreeSet<Long>();for(var s:buried)ids.add(s.osmId);return ids;
    }
    static final String PATH="'highway':'footway','tunnel':'yes'",STEPS="'highway':'steps','tunnel':'yes'";
    static List<OsmStructure> read(String... ways){
        var index=new OsmStructureIndex();
        try{return Arrays.asList(index.parseOsmJson("{\"elements\":["+String.join(",",ways)+"]}").structures);}finally{index.shutdown();}
    }
    static OsmStructure one(List<OsmStructure> all,long id){return all.stream().filter(s->s.osmId==id).findFirst().orElseThrow();}
    static int floor(List<OsmStructure> all,long id){return OsmStructureGenerator.tunnelFloorOffsetFor(one(all,id));}
    /** Blocks below ground at the first and the last node of a stair. */
    static List<Integer> stair(long id,String... ways){
        var all=read(ways);var buried=new ArrayList<OsmStructure>();var street=new ArrayList<OsmStructure>();
        for(var s:all)(OsmStructureGenerator.isTunnelWay(s)?buried:street).add(s);
        var p=new OsmStructureGenerator(null,null,TerraWorldConfig.DEFAULT).resolveSubwayStairPlan(one(all,id),buried,street);
        return p.startIsBot()?List.of(p.lowOff(),p.highOff()):List.of(p.highOff(),p.lowOff());
    }
    public static void main(String[] args){
        SharedConstants.tryDetectVersion();Bootstrap.bootStrap();
        // Paths: layer first, level next, and nothing taken from a neighbour that says otherwise.
        var m=read(way(1,PATH+",'layer':'-4','level':'-1'",0,0,0,4),way(2,PATH+",'layer':'-2','level':'-1'",0,4,0,8),
            way(3,PATH+",'level':'-3'",0,8,0,12),way(4,PATH+",'level':'-1.5'",5,0,5,4),way(5,PATH+",'layer':'-7'",6,0,6,4),
            way(6,PATH,0,0,3,0),way(7,PATH,8,0,8,4),way(8,"'highway':'footway','layer':'1','level':'-1'",9,0,9,4),
            way(9,"'highway':'footway','layer':'0','level':'-1'",10,0,10,4),way(10,"'highway':'footway','layer':'-1'",11,0,11,4),
            way(11,PATH+",'layer':'-2','level':'0'",12,0,12,4),
            way(12,PATH+",'level':'-2.5'",6,0,20,0),way(13,STEPS+",'level':'-2;-1.5'",6,0,20,3));
        eq(floor(m,1),36,"layer=-4 beats level=-1");eq(floor(m,2),20,"layer=-2 beside layer=-4");eq(floor(m,3),28,"level=-3 without a layer");
        eq(floor(m,4),16,"half a floor");eq(floor(m,5),60,"no cut-off at five floors");
        eq(floor(m,6),36,"path without numbers meets the path it joins, layer first");eq(floor(m,7),12,"tunnel without numbers on its own");
        eq(OsmStructureGenerator.isTunnelWay(one(m,8)),false,"positive layer beats level=-1");eq(floor(m,9),12,"layer=0 says nothing, level decides");
        eq(OsmStructureGenerator.isTunnelWay(one(m,10)),false,"a layer alone does not bury a way");eq(floor(m,11),20,"layer=-2 beats level=0");
        eq(floor(m,12),24,"decimal level beside layer=-7");eq(one(m,13).layer,0,"stair with a level range takes no layer from its neighbour");
        eq(OsmLayerRules.isUndergroundNonBuildingFeature(null,null,null,null,"-1",1),false,"platform with layer=1");
        eq(OsmLayerRules.isSubwayStairs("steps",null,null,null,null,"-1;0",1),false,"stair with layer=1");
        eq(OsmLayerRules.isSubwayStairs("steps",null,null,null,null,"-1;0",0),true,"stair from level -1 to the street");
        // Stairs run between the paths they join.
        String deep=way(1,PATH+",'layer':'-4','level':'-1'",0,0,0,4),deep2=way(2,PATH+",'layer':'-4','level':'-2'",0,8,0,12),
            mid=way(3,PATH+",'layer':'-2'",0,8,0,12),street=way(4,"'highway':'footway'",0,8,0,12);
        eq(stair(9,deep,mid,way(9,STEPS+",'layer':'-4','level':'-1;-2'",0,4,0,8)),List.of(36,20),"between two depths");
        eq(stair(9,deep,deep2,way(9,STEPS+",'layer':'-4','level':'-1;-2'",0,4,0,8)),List.of(36,36),"same depth at both ends: level");
        eq(stair(9,deep,mid,way(9,STEPS+",'level':'-1;-2'",0,4,0,8)),List.of(36,20),"joined paths beat the stair's own level");
        eq(stair(9,deep,street,way(9,STEPS+",'layer':'-1','level':'0;-1'",0,4,0,8)),List.of(36,0),"to the street");
        // An end that joins nothing: up to the street, unless the stair's own tags keep it below.
        eq(stair(9,deep,way(9,STEPS+",'layer':'-4'",0,4,0,8)),List.of(36,0),"no level: an entrance");
        eq(stair(9,deep,way(9,STEPS+",'layer':'-4','level':'-1;-2'",0,4,0,8)),List.of(36,36),"tagged below ground at both ends");
        eq(stair(9,deep,way(9,STEPS+",'layer':'-3','level':'-3;0'",0,4,0,8)),List.of(36,0),"range up to the street");
        // Two flights on one landing meet there.
        String upper=way(8,STEPS+",'layer':'-1','level':'0;-1'",0,8,0,12),lower=way(9,STEPS+",'layer':'-2','level':'-1;-2'",0,4,0,8),
            base=way(3,PATH+",'layer':'-2'",0,0,0,4);
        eq(stair(9,base,upper,lower),List.of(20,12),"lower flight");eq(stair(8,base,upper,lower,way(4,"'highway':'footway'",0,12,0,16)),List.of(12,0),"upper flight");
        // A train tunnel below the street end is no landing.
        eq(stair(9,way(3,PATH+",'layer':'-1'",0,0,0,4),street,way(7,"'railway':'subway','tunnel':'yes','layer':'-4'",-4,8,4,8),
            way(9,STEPS+",'layer':'-1'",0,4,0,8)),List.of(12,0),"railway passing below");
        // Floors above one another: a node in the same place is not the same node.
        eq(stair(9,mid,way(1,PATH+",'level':'-1.5'",0,0,0,4),apart(way(2,PATH+",'layer':'-4'",0,2,0,4)),
            way(9,STEPS+",'layer':'-1','level':'-2;-1.5'",0,4,0,8)),List.of(16,20),"passage at layer=-4 right below the stair end");
        // Stairs without underground tags: an entrance when joined to a passage, a street stair when a tunnel only runs below.
        String plain=way(9,"'highway':'steps'",0,4,0,8),here=way(5,"'highway':'footway'",0,0,0,4);
        eq(below(plain,street,way(3,PATH+",'layer':'-1'",0,0,0,4)),Set.of(3L,9L),"joined to a passage");
        eq(below(plain,street,here,way(7,"'railway':'subway','tunnel':'yes','layer':'-4'",-4,8,4,8)),Set.of(7L),"above a railway");
        eq(below(plain,street,here,apart(way(3,PATH+",'layer':'-1'",0,0,0,4))),Set.of(3L),"above a passage, joined to the street");
        eq(below(plain,street,apart(way(3,PATH+",'layer':'-1'",0,0,0,4))),Set.of(3L,9L),"ends in a passage, joined to nothing");
        // An escalator, then a path without tags, then the passage: the lower end decides.
        String on="'highway':'footway'",passage=way(3,PATH+",'layer':'-1'",0,0,0,2,0,5);
        for(String incline:new String[]{"up","down"})
            eq(below(way(9,"'highway':'steps','incline':'"+incline+"'",0,4,0,8),street,way(5,on,0,4,0,2),passage),
                incline.equals("up")?Set.of(3L,9L):Set.of(3L),"street path leads on into the passage, incline="+incline);
        System.out.println(n+" tag depth checks passed");
    }
}
