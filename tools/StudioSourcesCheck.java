package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import com.mojang.serialization.JsonOps;
import com.google.gson.JsonObject;
public class StudioSourcesCheck {
    public static void main(String[] args){
        for(int i=0;i<8;i++){
            boolean osm=(i&1)!=0,vida=(i&2)!=0,ms=(i&4)!=0;
            var config=TerraWorldConfig.DEFAULT.withVidaBuildings(vida).withBuildings(osm).withMicrosoftBuildings(ms).withRoads(false);
            var json=TerraWorldConfig.CODEC.encodeStart(JsonOps.INSTANCE,config).result().orElseThrow();
            var c=TerraWorldConfig.CODEC.parse(JsonOps.INSTANCE,json).result().orElseThrow();
            if(c.buildings!=osm||c.vidaBuildings!=vida||c.overtureBuildings!=ms||c.roads)throw new AssertionError(json);
        }
        if(!TerraWorldConfig.CODEC.parse(JsonOps.INSTANCE,new JsonObject()).result().orElseThrow().vidaBuildings)throw new AssertionError();
        System.out.println("8 source combinations + legacy default passed");
    }
}
