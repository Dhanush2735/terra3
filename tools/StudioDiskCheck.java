package net.buildtheearth.terraplusplus.generator.osm;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
public class StudioDiskCheck {
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("vida"),dir=root.resolve("regions-v1");
        try{
            var store=new VidaRegionDisk(root);byte[] data={1,2,3};store.save("Delhi",data);
            if(!Arrays.equals(data,new VidaRegionDisk(root).read("Delhi"))||store.read("London")!=null)throw new AssertionError();
            Path file=dir.toFile().listFiles()[0].toPath();Files.setLastModifiedTime(file,FileTime.fromMillis(1));
            if(store.read("Delhi")!=null)throw new AssertionError();
            store.save("Delhi",data);byte[] bytes=Files.readAllBytes(file);bytes[bytes.length-1]^=1;Files.write(file,bytes);
            if(store.read("Delhi")!=null)throw new AssertionError();
            Files.write(file,data);if(store.read("Delhi")!=null)throw new AssertionError();
            for(int i=0;i<70;i++)store.save("tile"+i,data);
            if(dir.toFile().listFiles().length!=64)throw new AssertionError();
            System.out.println("VIDA restart, isolation, expiry, CRC, truncation and eviction passed");
        }finally{try(var paths=Files.walk(root)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
