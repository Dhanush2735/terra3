package net.buildtheearth.terraplusplus.generator.osm;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32;

/** Disposable seven-day VIDA region cache. Never serialize Java objects. */
final class VidaRegionDisk {
    static final long TTL=7L*86400000, LIMIT=96L<<20;
    static final int MAX=12<<20;
    private final Path dir;
    VidaRegionDisk(Path root){dir=root.resolve("regions-v1");}
    private Path path(String key){return dir.resolve(UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".bin");}
    byte[] read(String key){
        Path p=path(key);
        try{
            long age=System.currentTimeMillis()-Files.getLastModifiedTime(p).toMillis();
            if(age<0||age>TTL)return null;
            try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(p)))){
                if(!key.equals(in.readUTF()))return null;
                int n=in.readInt();if(n<1||n>MAX)return null;
                byte[] data=new byte[n];in.readFully(data);
                CRC32 crc=new CRC32();crc.update(data);
                return crc.getValue()==in.readLong()&&in.read()==-1?data:null;
            }
        }catch(IOException ignored){return null;}
    }
    synchronized void save(String key,byte[] data)throws IOException{
        if(data.length==0||data.length>MAX)return;
        Files.createDirectories(dir);Path temp=Files.createTempFile(dir,"write",".tmp");
        try{
            try(var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))){
                CRC32 crc=new CRC32();crc.update(data);out.writeUTF(key);out.writeInt(data.length);out.write(data);out.writeLong(crc.getValue());
            }
            Files.move(temp,path(key),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(temp);}
        File[] files=dir.toFile().listFiles(f->f.getName().endsWith(".bin"));if(files==null)return;
        Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());long kept=0;
        for(int i=0;i<files.length;i++){
            File f=files[i];if(i>=64||kept+f.length()>LIMIT||System.currentTimeMillis()-f.lastModified()>TTL)Files.deleteIfExists(f.toPath());else kept+=f.length();
        }
    }
}
