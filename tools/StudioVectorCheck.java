package net.buildtheearth.terraplusplus.client;
import java.nio.file.*;
import java.util.*;
public class StudioVectorCheck {
    public static void main(String[] paths)throws Exception{
        int labels=0,land=0,roads=0,tiles=0;
        for(String path:paths){var v=StudioVector.decode(Files.readAllBytes(Path.of(path)));tiles++;
            var a=v.render(true,false);labels+=a.names().size();
            land+=Arrays.stream(a.pixels()).filter(c->c!=0).count();
            roads+=Arrays.stream(v.render(false,true).pixels()).filter(c->c!=0).count();
            if(Arrays.stream(v.render(false,false).pixels()).anyMatch(c->c!=0))throw new AssertionError();
        }
        if(tiles>0&&(land==0||roads==0||labels==0))throw new AssertionError();
        try{StudioVector.decode(new byte[]{26,40,0});throw new AssertionError();}catch(java.io.IOException expected){}
        System.out.println(tiles+" tiles / "+labels+" label candidates / "+land+" area pixels / "+roads+" road pixels");
    }
}
