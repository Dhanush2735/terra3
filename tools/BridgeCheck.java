package net.buildtheearth.terraplusplus.generator.osm;

import com.google.gson.JsonParser;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.TerraDensityFunctions;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.material.*;
import net.minecraft.world.ticks.*;
import java.util.*;

/**
 * Owner rule of 2026-12-23, above ground: {@code layer} first, then {@code level}, 8 blocks each. Builds small maps with
 * the real generator and walks over them: every bridge type, ramps, stairs, platforms, and what passes below.
 */
public class BridgeCheck {
    static{SharedConstants.tryDetectVersion();Bootstrap.bootStrap();}
    static int n;
    static void ok(boolean b,String what){if(!b)throw new AssertionError(what);n++;}
    static void eq(int a,int b,String what){ok(a==b,what+": "+a+", expected "+b);}

    // ── a small world ─────────────────────────────────────────────
    static final double LAT=17.4,LON=78.4,M=111320*Math.cos(Math.toRadians(LAT));
    interface Ground{int at(int x,int z);}
    static final BlockState AIR=Blocks.AIR.defaultBlockState(),GRASS=Blocks.GRASS_BLOCK.defaultBlockState(),STONE=Blocks.STONE.defaultBlockState(),WATER=Blocks.WATER.defaultBlockState();
    static final class World{
        final Map<Long,BlockState> set=new HashMap<>();final Ground ground;final int water;
        World(Ground g,int water){ground=g;this.water=water;}
        static long key(int x,int y,int z){return((long)(x&0xfffff)<<40)|((long)(z&0xfffff)<<16)|(y&0xffff);}
        BlockState get(int x,int y,int z){var s=set.get(key(x,y,z));if(s!=null)return s;int g=ground.at(x,z);return y>g?y<=water?WATER:AIR:y==g&&y>=water?GRASS:STONE;}
    }
    static final class Tdf extends TerraDensityFunctions{
        final World w;Tdf(World w){super(15);this.w=w;}
        int top(int x,int z){return Math.max(w.ground.at(x,z),w.water);}
        @Override public double[] toGeo(int x,int z){return new double[]{LON+x/M,LAT-z/111320.0};}
        @Override public double[] fromGeo(double lat,double lon){return new double[]{(lon-LON)*M,(LAT-lat)*111320.0};}
        @Override public double getElevationInterpolated(double lat,double lon){return top((int)Math.round((lon-LON)*M),(int)Math.round((LAT-lat)*111320.0))-63.0;}
        @Override public TerrainColumn classify(int x,int z){int y=top(x,z);var g=toGeo(x,z);return new TerrainColumn(TerrainType.LAND,y-63.0,y,g[1],g[0]);}
    }
    static LevelChunkSection[] EMPTY;
    static final class Chunk extends ChunkAccess{
        final World w;
        Chunk(World w,int cx,int cz){super(new ChunkPos(cx,cz),UpgradeData.EMPTY,LevelHeightAccessor.create(-64,384),null,0L,EMPTY,null);this.w=w;}
        @Override public BlockState getBlockState(BlockPos p){return w.get(p.getX(),p.getY(),p.getZ());}
        @Override public BlockState setBlockState(BlockPos p,BlockState s,boolean m){return w.set.put(World.key(p.getX(),p.getY(),p.getZ()),s);}
        @Override public FluidState getFluidState(BlockPos p){return getBlockState(p).getFluidState();}
        @Override public BlockEntity getBlockEntity(BlockPos p){return null;}
        @Override public void setBlockEntity(BlockEntity b){}
        @Override public void addEntity(Entity e){}
        @Override public ChunkStatus getStatus(){return ChunkStatus.FULL;}
        @Override public void removeBlockEntity(BlockPos p){}
        @Override public CompoundTag getBlockEntityNbtForSaving(BlockPos p){return null;}
        @Override public TickContainerAccess<Block> getBlockTicks(){return BlackholeTickAccess.emptyContainer();}
        @Override public TickContainerAccess<Fluid> getFluidTicks(){return BlackholeTickAccess.emptyContainer();}
        @Override public TicksToSave getTicksForSerialization(){return null;}
    }

    // ── a small map ───────────────────────────────────────────────
    static final List<String> json=new ArrayList<>();static final Map<String,Long> nodes=new HashMap<>();static long id=1000;
    static long node(double x,double z,String tags){
        Long k=nodes.get(x+","+z);if(k==null){nodes.put(x+","+z,k=++id);}
        if(tags!=null)json.add("{\"type\":\"node\",\"id\":"+k+",\"lat\":"+(LAT-z/111320)+",\"lon\":"+(LON+x/M)+",\"tags\":{"+tags.replace('\'','"')+"}}");
        return k;
    }
    /** Points in metres, x east and z south; equal points are one map node. */
    static long way(String tags,double... p){
        var ids=new StringJoiner(",");var line=new StringJoiner(",");
        for(int i=0;i<p.length;i+=2){ids.add(""+node(p[i],p[i+1],null));line.add("{\"lat\":"+(LAT-p[i+1]/111320)+",\"lon\":"+(LON+p[i]/M)+"}");}
        json.add("{\"type\":\"way\",\"id\":"+(++id)+",\"nodes\":["+ids+"],\"geometry\":["+line+"],\"tags\":{"+tags.replace('\'','"')+"}}");return id;
    }
    @SuppressWarnings("unchecked") static World build(Ground g,int water,int x0,int z0,int x1,int z1,boolean backwards)throws Exception{
        var index=new OsmStructureIndex();
        try{
            var f=OsmStructureIndex.class.getDeclaredField("memCache");f.setAccessible(true);var off=OsmStructureIndex.class.getDeclaredField("diskOk");off.setAccessible(true);off.set(index,false);
            var tile=index.parseOsmJson("{\"elements\":["+String.join(",",json)+"]}");var mem=(Map<Long,Object>)f.get(index);
            for(int i=(int)Math.floor((LAT-.03)*100);i<=(LAT+.03)*100;i++)for(int j=(int)Math.floor((LON-.03)*100);j<=(LON+.03)*100;j++)mem.put(((long)i<<32)|(j&0xffffffffL),tile);
            var w=new World(g,water);var tdf=new Tdf(w);var gen=new OsmStructureGenerator(index,tdf,TerraWorldConfig.DEFAULT);
            var todo=new ArrayList<int[]>();for(int cx=x0>>4;cx<=x1>>4;cx++)for(int cz=z0>>4;cz<=z1>>4;cz++)todo.add(new int[]{cx,cz});
            if(backwards)Collections.reverse(todo);
            for(int[] c:todo){
                var a=tdf.toGeo(c[0]*16,c[1]*16+15);var b=tdf.toGeo(c[0]*16+15,c[1]*16);var seen=new HashSet<Long>();var list=new ArrayList<OsmStructure>();
                for(var s:index.getStructuresForChunk(a[1],b[1],a[0],b[0],TerraWorldConfig.DEFAULT))if(seen.add(s.osmId))list.add(s);
                ok(list.isEmpty()||gen.generateStructuresFromList(null,new Chunk(w,c[0],c[1]),list),"chunk "+c[0]+" "+c[1]);
            }
            return w;
        }finally{index.shutdown();}
    }

    // ── walking ───────────────────────────────────────────────────
    static double shape(BlockState s){
        var b=s.getBlock();
        if(s.isAir()||s.getFluidState().isSource()||b instanceof BaseRailBlock||b instanceof BushBlock)return 0;
        if(b instanceof SlabBlock)return s.getValue(SlabBlock.TYPE)==net.minecraft.world.level.block.state.properties.SlabType.BOTTOM?.5:1;
        if(b instanceof StairBlock)return 2;
        return b instanceof WallBlock||b instanceof FenceBlock||b instanceof IronBarsBlock||b instanceof ChainBlock?1.5:1;
    }
    /** Height one stands at in a column, coming from the height h, or NaN. Half a block without a jump, a whole one on stairs. */
    static double step(World w,int x,int z,double h){
        for(int y=(int)Math.floor(h)+1;y>=h-3;y--){
            double c=shape(w.get(x,y,z));if(c==0)continue;
            double top=y+Math.min(1,c);
            if(c==1.5||top>h+(c==2?1.01:.61))return Double.NaN;
            int up=(int)Math.ceil(top);
            return shape(w.get(x,up,z))==0&&shape(w.get(x,up+1,z))==0?top:Double.NaN;
        }
        return Double.NaN;
    }
    /** Walks between two places inside a strip along z; returns the greatest height, or -1 when there is no way. */
    static double walk(World w,int x,int half,int z0,int z1,double h0){
        var seen=new HashSet<List<Object>>();var todo=new ArrayDeque<double[]>();todo.add(new double[]{x,z0,h0});double most=-1;boolean there=false;
        while(!todo.isEmpty()){
            var p=todo.poll();most=Math.max(most,p[2]);there|=(int)p[1]==z1;
            for(int[] d:new int[][]{{0,1},{0,-1},{1,0},{-1,0}}){
                int a=(int)p[0]+d[0],b=(int)p[1]+d[1];if(Math.abs(a-x)>half||b<Math.min(z0,z1)||b>Math.max(z0,z1))continue;
                double h=step(w,a,b,p[2]);if(!Double.isNaN(h)&&seen.add(List.of(a,b,h)))todo.add(new double[]{a,b,h});
            }
        }
        return there?most:-1;
    }
    /** The middle line of a strip along z, for the message when nobody gets through. */
    static String profile(World w,int x,int z0,int z1){
        var o=new StringBuilder();String last="";
        for(int z=z0;z<=z1;z++){int y=deck(w,x,z,130);String s=y+w.get(x,y,z).getBlock().getDescriptionId().replace("block.minecraft",""),a=w.get(x,y+1,z).isAir()?"":"+"+w.get(x,y+1,z).getBlock().getDescriptionId().replace("block.minecraft.","");if(!(s+a).equals(last))o.append(' ').append(z).append(':').append(s).append(a);last=s+a;}
        return o.toString();
    }
    /** Follows a rail along z, up and down by one block at most. */
    static boolean rails(World w,int x,int z0,int z1,int y){
        for(int z=z0;z<=z1;z++){
            boolean on=false;for(int d:new int[]{0,1,-1})if(!on&&w.get(x,y+d,z).getBlock() instanceof BaseRailBlock){y+=d;on=true;}
            if(!on)return false;
        }
        return true;
    }
    static String column(World w,int x,int z){var o=new StringBuilder();for(int y=110;y>=69;y--)if(!w.get(x,y,z).isAir())o.append(' ').append(y).append(w.get(x,y,z).getBlock().getDescriptionId().replace("block.minecraft",""));return o.toString();}
    /** Highest block of a column that is no railing and no lamp. */
    static int deck(World w,int x,int z,int from){for(int y=from;y>40;y--){double c=shape(w.get(x,y,z));if(c==1||c==2)return y;}return 0;}
    static int solid(World w,int x,int z,int from,int to){int c=0;for(int y=from;y<=to;y++)if(shape(w.get(x,y,z))>0)c++;return c;}

    static final String ROAD="'highway':'primary','lanes':'2'",PATH="'highway':'footway','surface':'paving_stones','width':'3'",RAIL="'railway':'rail'",UP="'bridge':'yes','layer':'1'";

    public static void main(String[] args)throws Exception{
        org.apache.logging.log4j.core.config.Configurator.setRootLevel(org.apache.logging.log4j.Level.ERROR);
        var empty=new LevelChunkSection[24];
        for(int i=0;i<24;i++)empty[i]=new LevelChunkSection(new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY,AIR,PalettedContainer.Strategy.SECTION_STATES),null);
        EMPTY=empty;

        // 1. Every type over a river, 100 m from bank to bank, with streets at both ends.
        String[][] types={{"beam",ROAD},{"arch",ROAD},{"suspension",ROAD},{"cable-stayed",ROAD},{"cantilever",ROAD},{"truss",ROAD},{"humpback",PATH},{"floating",PATH},{"clapper",PATH},{"boardwalk",PATH},
            {"simple-suspension",PATH},{"rope",PATH},{"covered",PATH},{"trestle",RAIL},{"viaduct",RAIL}};
        int k=0;var at=new LinkedHashMap<String,Integer>();
        for(String[] t:types){int x=-700+60*k++;at.put(t[0]+(t[1]==RAIL?" rail":""),x);way(t[1]+",'bridge':'yes','bridge:structure':'"+t[0]+"','layer':'1'",x,-50,x,0,x,50);way(t[1],x,-110,x,-50);way(t[1],x,50,x,110);}
        for(String move:new String[]{"bascule","swing","lift"}){int x=-700+60*k++;at.put(move,x);way(ROAD+",'bridge':'movable','bridge:movable':'"+move+"','layer':'1'",x,-50,x,50);way(ROAD,x,-110,x,-50);way(ROAD,x,50,x,110);}
        int low=-700+60*k++;at.put("low water crossing",low);way(PATH+",'bridge':'low_water_crossing'",low,-50,low,50);way(PATH,low,-110,low,-50);way(PATH,low,50,low,110);
        int canal=-700+60*k++;way("'waterway':'canal','bridge':'aqueduct','layer':'1','width':'6'",canal,-50,canal,50);
        Ground river=(x,z)->Math.abs(z)<=22?62:Math.abs(z)<=38?62+(Math.abs(z)-22)/2:70;
        var w=build(river,67,-740,-120,canal+40,120,false);
        for(var t:at.entrySet()){
            int x=t.getValue();
            if(t.getKey().endsWith("rail"))ok(rails(w,x,-105,105,71),t.getKey()+": rails from street to street");
            else ok(walk(w,x,2,-105,105,71)>=70,t.getKey()+": on foot from street to street"+(walk(w,x,2,-105,105,71)>=70?"":profile(w,x,-105,105)));
        }
        for(int z=-46;z<=46;z++)ok(w.get(canal,deck(w,canal,z,90)+1,z).is(Blocks.WATER)||w.get(canal,deck(w,canal,z,90),z).is(Blocks.WATER),"aqueduct carries water at "+z);
        var again=build(river,67,-740,-120,canal+40,120,true);
        ok(w.set.equals(again.set),"the order of the chunks changes nothing");

        // 2. Height: layer first, then level. A street passes below, 60 m of street lead up on both sides.
        clear();String[][] tall={{UP,"8"},{"'bridge':'yes','layer':'2'","16"},{"'bridge':'yes','level':'2'","16"},{"'bridge':'yes','layer':'1','level':'3'","8"},{"'bridge':'yes'","8"},{"'bridge':'yes','layer':'0','level':'1'","8"}};
        way(ROAD,-400,0,400,0);
        for(int i=0;i<tall.length;i++){int x=-300+60*i;way(PATH+","+tall[i][0],x,-60,x,60);way(PATH,x,-150,x,-60);way(PATH,x,60,x,150);}
        // two carriageways side by side, and a road with a path on each side
        way(ROAD+","+UP,100,-60,100,60);way(ROAD+","+UP,113,-60,113,60);for(int x:new int[]{100,113}){way(ROAD,x,-150,x,-60);way(ROAD,x,60,x,150);}
        way(ROAD+","+UP+",'sidewalk':'separate'",200,-60,200,60);way(ROAD,200,-150,200,-60);way(ROAD,200,60,200,150);
        for(double x:new double[]{193.5,206.5})way(PATH+","+UP,x,-60,x,60);
        // stairs instead of a ramp
        way(PATH+","+UP,280,-20,280,20);way("'highway':'steps'",280,-20,294,-20);way("'highway':'steps'",280,20,294,20);way(PATH,294,-20,294,-80);way(PATH,294,20,294,80);
        w=build((x,z)->70,0,-420,-170,420,170,false);
        for(int i=0;i<tall.length;i++){
            int x=-300+60*i,h=Integer.parseInt(tall[i][1]);eq(deck(w,x,0,110)-70,h,tall[i][0]);
            ok(walk(w,x,1,-145,145,71)==71+h,tall[i][0]+": up and down without a jump");
        }
        for(int x=-395;x<=395;x++)for(int z=-4;z<=4;z++)eq(solid(w,x,z,71,75),0,"the street below stays free at "+x+" "+z);
        for(int x=100;x<=113;x++)for(int z=-40;z<=40;z++)eq(solid(w,x,z,79,82),0,"nothing stands between two carriageways at "+x+" "+z);
        for(int x=194;x<=206;x++)eq(solid(w,x,20,79,82),0,"nothing stands between a road and its paths at "+x);
        ok(solid(w,280,-20,71,77)>0||solid(w,281,-20,71,77)>0,"a bridge with stairs keeps its height to the end");
        double up=-1;for(int x=294,h=71;x>=280&&up<78;x--){double s=step(w,x,-20,Math.max(h,up));if(Double.isNaN(s))break;up=s;}
        var row=new StringBuilder();for(int x=296;x>=278;x--){int y=deck(w,x,-20,110);row.append(' ').append(x).append(':').append(y).append(w.get(x,y,-20).getBlock().getDescriptionId().replace("block.minecraft","")).append(shape(w.get(x,y+1,-20))>0?"+"+w.get(x,y+1,-20).getBlock().getDescriptionId().replace("block.minecraft.",""):"");}
        ok(up>=78,"stairs lead up to the bridge: "+up+row);

        // 3. A valley is crossed at the height of the street.
        clear();way(ROAD+","+UP,0,-60,0,60);way(ROAD,0,-150,0,-60);way(ROAD,0,60,0,150);
        w=build((x,z)->Math.abs(z)<45?50:70,0,-40,-160,40,160,false);
        for(int z=-60;z<=60;z++){int y=deck(w,0,z,110);ok(y>=70&&y<=73,"over a valley at "+z+": "+y);}

        // 4. What belongs to a bridge without the tag.
        clear();
        way(ROAD+","+UP,0,-100,0,-6);way(ROAD+",'layer':'1'",0,-6,0,6);way(ROAD+","+UP,0,6,0,100);way(ROAD,0,-200,0,-100);way(ROAD,0,100,0,200);
        way(ROAD+","+UP,80,-60,80,0);way(ROAD+",'layer':'1','embankment':'yes'",80,0,80,100);way(ROAD,80,-140,80,-60);way(ROAD,80,100,80,180);
        way(RAIL+","+UP,160,-80,160,80);way(RAIL,160,-190,160,-80);way(RAIL,160,80,160,190);
        way("'railway':'platform','area':'yes','layer':'1'",163,-30,169,-30,169,30,163,30,163,-30);
        way(RAIL+",'bridge':'yes','layer':'2'",260,-120,260,120);way("'building':'train_station','building:levels':'3','layer':'1'",248,-40,272,-40,272,40,248,40,248,-40);
        // a layer on a way that hangs on nothing says nothing
        way(ROAD+",'layer':'1'",340,-60,340,60);
        // mapped supports
        way(ROAD+","+UP,420,-60,420,60);way(ROAD,420,-150,420,-60);way(ROAD,420,60,420,150);node(420.2,-17,"'bridge:support':'pier'");node(420.2,21,"'bridge:support':'pier'");
        w=build((x,z)->70,0,-40,-210,460,210,false);
        for(int z=-8;z<=8;z++)eq(deck(w,0,z,110),78,"a piece with layer=1 between two bridges at "+z);
        int last=78;for(int z=4;z<=96;z+=8){int y=deck(w,80,z,110);ok(y<=last&&y>=last-2&&Math.abs(y-(78-z/11.25))<=1.6,"an embankment falls over its whole length, at "+z+": "+y);last=y;}
        eq(solid(w,80,20,71,75),5,"an embankment is solid");ok(walk(w,80,2,-135,175,71)==79,"ramp on an embankment without a jump");
        eq(deck(w,166,0,110),79,"platform one step above the track");eq(deck(w,160,0,110),78,"track beside it");
        eq(deck(w,260,0,90),86,"viaduct through a station");for(int y=87;y<=90;y++)ok(shape(w.get(260,y,0))==0,"room for the train at "+y);
        ok(solid(w,250,0,71,76)==0&&solid(w,250,0,78,94)>0,"a station stands at its own layer"+column(w,250,0));
        eq(deck(w,340,0,110),70,"a layer alone does not lift a street");
        eq(solid(w,420,-17,71,75),5,"a pier where the map has one");eq(solid(w,420,21,71,75),5,"and the other");eq(solid(w,420,2,71,74),0,"and none in between");
        System.out.println(n+" bridge checks passed");System.exit(0);
    }
    static void clear(){nodes.clear();json.clear();}
}
