package net.buildtheearth.terraplusplus.client;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.CRC32;

/** Small bounded persistent cache for compressed public vector tiles. */
final class StudioVectorStore {
    static final int MAX_BYTES=32*1024*1024,MAX_FILES=128,MAX_TILE=4_000_000;
    private static final int MAGIC=0x54335631,HEADER=20;
    private final Path directory;
    StudioVectorStore(Path directory){this.directory=directory;}
    private Path path(String key)throws IOException{
        try{
            byte[] h=MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(h)+".pbf");
        }catch(java.security.NoSuchAlgorithmException e){throw new IOException(e);}
    }
    synchronized byte[] get(String key){
        try{
            Path p=path(key);if(!Files.isRegularFile(p))return null;
            long size=Files.size(p);if(size<HEADER||size>MAX_TILE+HEADER){Files.deleteIfExists(p);return null;}
            byte[] record=Files.readAllBytes(p);var in=new DataInputStream(new ByteArrayInputStream(record));
            if(in.readInt()!=MAGIC){Files.deleteIfExists(p);return null;}
            long time=in.readLong();int length=in.readInt();long expected=in.readInt()&0xffffffffL;
            if(length<1||length>MAX_TILE||length!=record.length-HEADER||time>System.currentTimeMillis()+300_000){Files.deleteIfExists(p);return null;}
            byte[] data=in.readNBytes(length);CRC32 crc=new CRC32();crc.update(data);
            if(crc.getValue()!=expected){Files.deleteIfExists(p);return null;}
            Files.setLastModifiedTime(p,java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
            return data;
        }catch(IOException|SecurityException e){return null;}
    }
    synchronized void put(String key,byte[] data){
        if(data==null||data.length<1||data.length>MAX_TILE)return;
        Path tmp=null;
        try{
            Files.createDirectories(directory);Path target=path(key);
            CRC32 crc=new CRC32();crc.update(data);
            tmp=Files.createTempFile(directory,"tile-",".tmp");
            try(var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))){
                out.writeInt(MAGIC);out.writeLong(System.currentTimeMillis());out.writeInt(data.length);out.writeInt((int)crc.getValue());out.write(data);
            }
            try{Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException e){Files.move(tmp,target,StandardCopyOption.REPLACE_EXISTING);}
            trim();
        }catch(IOException|SecurityException ignored){
            if(tmp!=null)try{Files.deleteIfExists(tmp);}catch(IOException alsoIgnored){}
        }
    }
    private void trim()throws IOException{
        var files=new ArrayList<Path>();try(var stream=Files.list(directory)){
            stream.filter(p->p.getFileName().toString().endsWith(".pbf")).forEach(files::add);
        }
        files.sort(Comparator.comparingLong(p->{try{return Files.getLastModifiedTime(p).toMillis();}catch(IOException e){return Long.MIN_VALUE;}}));
        long bytes=0;for(Path p:files)try{bytes+=Files.size(p);}catch(IOException ignored){}
        int count=files.size();for(Path p:files){
            if(bytes<=MAX_BYTES&&count<=MAX_FILES)break;
            long size=0;try{size=Files.size(p);Files.deleteIfExists(p);}catch(IOException ignored){}
            bytes-=size;count--;
        }
    }
}
