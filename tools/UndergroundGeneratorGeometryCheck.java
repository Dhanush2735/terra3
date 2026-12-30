package net.buildtheearth.terraplusplus.generator.osm;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.TerraDensityFunctions;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmNode;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.TunnelShape;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.TickContainerAccess;

/** Runs the actual generator against two adjacent in-memory chunks and checks saved blocks. */
public final class UndergroundGeneratorGeometryCheck {
    private static final class FlatTdf extends TerraDensityFunctions {
        private final int ground;
        FlatTdf(int ground){super(15);this.ground=ground;}
        @Override public double[] toGeo(int x,int z){return new double[]{x/111320.0,-z/111320.0};}
        @Override public double[] fromGeo(double lat,double lon){return new double[]{lon*111320.0,-lat*111320.0};}
        @Override public double getElevationInterpolated(double lat,double lon){return ground-63.0;}
        @Override public TerrainColumn classify(int x,int z){
            double[] g=toGeo(x,z);return new TerrainColumn(TerrainType.LAND,ground-63.0,ground,g[1],g[0]);
        }
    }
    private static final class World {
        final Map<Long,BlockState> blocks=new HashMap<>();
        void fill(int x0,int x1,int z0,int z1,int ground){
            BlockState stone=Blocks.STONE.defaultBlockState();
            for(int x=x0;x<=x1;x++)for(int z=z0;z<=z1;z++)for(int y=0;y<=ground;y++)
                blocks.put(BlockPos.asLong(x,y,z),stone);
        }
        BlockState get(int x,int y,int z){return blocks.getOrDefault(BlockPos.asLong(x,y,z),Blocks.AIR.defaultBlockState());}
        void set(int x,int y,int z,BlockState s){
            long key=BlockPos.asLong(x,y,z);if(s.isAir())blocks.remove(key);else blocks.put(key,s);
        }
    }
    private static final class TestChunk extends ChunkAccess {
        final World world;
        private static LevelChunkSection[] sections(){
            LevelChunkSection[] a=new LevelChunkSection[20];
            for(int i=0;i<a.length;i++)a[i]=new LevelChunkSection(new PalettedContainer<>(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES),null);
            return a;
        }
        TestChunk(int cx,int cz,World world){
            super(new ChunkPos(cx,cz),UpgradeData.EMPTY,LevelHeightAccessor.create(-64,320),null,0L,sections(),null);
            this.world=world;
        }
        @Override public BlockState getBlockState(BlockPos p){return world.get(p.getX(),p.getY(),p.getZ());}
        @Override public BlockState setBlockState(BlockPos p,BlockState s,boolean moving){
            BlockState old=getBlockState(p);world.set(p.getX(),p.getY(),p.getZ(),s);return old;
        }
        @Override public FluidState getFluidState(BlockPos p){return getBlockState(p).getFluidState();}
        @Override public BlockEntity getBlockEntity(BlockPos p){return null;}
        @Override public void setBlockEntity(BlockEntity be){}
        @Override public void addEntity(Entity e){}
        @Override public ChunkStatus getStatus(){return ChunkStatus.FULL;}
        @Override public void removeBlockEntity(BlockPos p){}
        @Override public net.minecraft.nbt.CompoundTag getBlockEntityNbtForSaving(BlockPos p){return null;}
        @Override public TickContainerAccess<net.minecraft.world.level.block.Block> getBlockTicks(){return BlackholeTickAccess.emptyContainer();}
        @Override public TickContainerAccess<net.minecraft.world.level.material.Fluid> getFluidTicks(){return BlackholeTickAccess.emptyContainer();}
        @Override public TicksToSave getTicksForSerialization(){return null;}
    }
    private static int checks;
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;}
    private static OsmNode node(double x,double z,long id){return new OsmNode(-z/111320.0,x/111320.0,id);}
    private static OsmStructure footway(long id,OsmNode... nodes){
        var s=new OsmStructure(StructureType.FOOTWAY,"footway","Tunnel",nodes,false,id,null,0,0,
            null,null,null,1,false,0,0,0,null,null,false,0,-2,true,false,
            OsmStructureIndex.BridgeStructure.BEAM);
        s.underground=true;s.layer=-2;s.levelTag="-1";s.tunnelShape=TunnelShape.PEDESTRIAN_SUBWAY;
        s.rawTags=Map.of("highway","footway","tunnel","yes","layer","-2","level","-1");
        return s;
    }
    private static void verifyColumn(World w,int x,int z,int y,String name){
        check(!w.get(x,y,z).isAir(),name+" floor missing at "+x+","+z+" Y="+y);
        check(w.get(x,y+1,z).isAir()&&w.get(x,y+2,z).isAir()&&w.get(x,y+3,z).isAir(),
            name+" has blocked headroom at "+x+","+z);
    }
    public static void main(String[] args){
        SharedConstants.tryDetectVersion();Bootstrap.bootStrap();
        int surface=80,floor=UndergroundPlan.floor(surface,2);
        var shared=node(8,8,5569761522L);
        var a=footway(164683607L,node(2,8,1763007748L),shared,node(17,8,100L),node(24,8,1762944938L));
        var b=footway(582355770L,shared,node(8,14,5569761521L));
        List<OsmStructure> structures=new ArrayList<>(List.of(a,b));
        World world=new World();world.fill(0,31,0,15,surface);
        var gen=new OsmStructureGenerator(null,new FlatTdf(surface),TerraWorldConfig.DEFAULT);
        gen.generateStructuresFromList(new TestChunk(0,0,world),structures);
        gen.generateStructuresFromList(new TestChunk(1,0,world),structures);
        for(int[] p:new int[][]{{3,8},{8,8},{14,8},{15,8},{16,8},{17,8},{23,8},{8,12}})
            verifyColumn(world,p[0],p[1],floor,"target footway");
        System.out.println(checks+" integrated generated-block checks passed; layer -2 -> band 2 -> floor Y="+floor);
    }
}
