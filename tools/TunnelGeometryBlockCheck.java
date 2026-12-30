package net.buildtheearth.terraplusplus.generator.osm;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.TunnelShape;

/** Block-level checks for the ported Terra3 tunnel cross-sections. */
public final class TunnelGeometryBlockCheck {
    private static final class World {
        final Map<BlockPos,BlockState> blocks=new HashMap<>();
        BlockState get(int x,int y,int z){return blocks.getOrDefault(new BlockPos(x,y,z),Blocks.AIR.defaultBlockState());}
        void set(int x,int y,int z,BlockState state){blocks.put(new BlockPos(x,y,z),state);}
    }
    private static final class Column implements TunnelGeometry.ColumnWriter {
        final World world;final int x,z;
        Column(World world,int x,int z){this.world=world;this.x=x;this.z=z;}
        public void set(int y,BlockState state){world.set(x,y,z,state);}
        public BlockState get(int y){return world.get(x,y,z);}
        public int minY(){return -64;}
        public int maxY(){return 320;}
    }
    private static int checks;
    private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
    private static World build(TunnelShape shape,boolean rail,boolean cycle,boolean water){
        return build(shape,rail,cycle,water,2.5,1);
    }
    private static World build(TunnelShape shape,boolean rail,boolean cycle,boolean water,double innerHW,int axial){
        World world=new World();
        int top=72,height=TunnelGeometry.boreHeightFor(shape),bottom=top-height;
        for(int x=-10;x<=10;x++)for(int y=bottom;y<=top;y++)
            world.set(x,y,0,Blocks.STONE.defaultBlockState());
        for(int x=-10;x<=10;x++){
            double dist=Math.abs(x);
            TunnelGeometry.placeBuriedOrPortalColumn(new Column(world,x,0),shape,rail,cycle,
                dist,x,innerHW,axial,80,top,water,false,
                Blocks.SMOOTH_STONE.defaultBlockState(),false);
        }
        return world;
    }
    private static void checkOpenCenter(TunnelShape shape,boolean rail,boolean canal){
        World world=build(shape,rail,false,false);
        int top=72,bottom=top-TunnelGeometry.boreHeightFor(shape);
        check(!world.get(0,bottom,0).isAir(),shape+" floor exists");
        check(!world.get(0,top,0).isAir(),shape+" crown exists");
        if(canal){
            check(world.get(0,bottom+1,0).is(Blocks.WATER),shape+" lower canal water");
            check(world.get(0,bottom+2,0).is(Blocks.WATER),shape+" upper canal water");
            check(world.get(0,bottom+3,0).isAir() && world.get(0,bottom+4,0).isAir(),shape+" open air over water");
        }else if(rail){
            check(world.get(0,bottom+2,0).is(Blocks.RAIL),shape+" rail bed");
            check(world.get(0,bottom+3,0).isAir() && world.get(0,bottom+4,0).isAir(),shape+" two clear blocks over rail");
        }else{
            for(int y=bottom+1;y<top;y++)check(world.get(0,y,0).isAir(),shape+" clear center Y="+y);
        }
        check(!world.get(3,bottom+1,0).isAir(),shape+" side liner exists");
    }
    public static void main(String[] args){
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkOpenCenter(TunnelShape.PEDESTRIAN_SUBWAY,false,false);
        checkOpenCenter(TunnelShape.SUBWAY_TUBE,true,false);
        checkOpenCenter(TunnelShape.RAIL_HORSESHOE,true,false);
        checkOpenCenter(TunnelShape.BOX_UNDERPASS,false,false);
        checkOpenCenter(TunnelShape.ARCHED_ROAD,false,false);
        checkOpenCenter(TunnelShape.UNDERWATER_TUBE,false,false);
        checkOpenCenter(TunnelShape.CANAL_TUNNEL,false,true);
        World flooded=build(TunnelShape.PEDESTRIAN_SUBWAY,false,false,true);
        int top=72,bottom=top-TunnelGeometry.BORE_HEIGHT_TALL;
        check(!flooded.get(0,bottom,0).isAir(),"water upgrade keeps floor");
        check(flooded.get(0,bottom+1,0).isAir() && flooded.get(0,top-1,0).isAir(),"water upgrade retains clear center");
        // Wide boxes carry a centre pier every 6 blocks; both lanes beside it stay open.
        int boxBottom=72-TunnelGeometry.BORE_HEIGHT_COMPACT;
        for(int axial=0;axial<12;axial++){
            World wide=build(TunnelShape.BOX_UNDERPASS,false,false,false,6.0,axial);
            for(int y=boxBottom+1;y<72;y++){
                check(wide.get(0,y,0).isAir()==(axial%6!=0),"wide box pier at "+axial+" Y="+y);
                check(wide.get(3,y,0).isAir()&&wide.get(-3,y,0).isAir(),"wide box lanes open at "+axial+" Y="+y);
            }
        }
        System.out.println(checks+" tunnel geometry block checks passed");
    }
}
