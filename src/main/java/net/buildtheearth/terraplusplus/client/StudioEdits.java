package net.buildtheearth.terraplusplus.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** Editable client draft; never shared with the server's immutable snapshot. */
final class StudioEdits extends net.buildtheearth.terraplusplus.config.WayEdits {
    static Path latestFile(Path directory)throws IOException{
        if(!Files.isDirectory(directory))return null;
        try(Stream<Path> files=Files.list(directory)){
            return files.filter(Files::isRegularFile)
                    .filter(p->p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".json"))
                    .max(Comparator.comparingLong((Path p)->modified(p))
                            .thenComparing(p->p.getFileName().toString()))
                    .orElse(null);
        }
    }
    private static long modified(Path path){
        try{return Files.getLastModifiedTime(path).toMillis();}
        catch(IOException ignored){return Long.MIN_VALUE;}
    }
}
