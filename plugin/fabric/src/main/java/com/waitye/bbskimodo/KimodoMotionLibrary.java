package com.waitye.bbskimodo;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Reads existing assets without renaming files or changing bridge references. */
final class KimodoMotionLibrary {
    record Entry(Path path, long created, String label) {}
    static List<Entry> scan(Path root) throws java.io.IOException {
        var result=new ArrayList<Entry>();
        var seen=new HashSet<Path>();
        for (String directory : List.of("bridge/jobs","bridge/editor_exports","runtime/editor-exports",
            "runtime/studio/legacy-exports","runtime/studio/bbs-exports")) {
            Path folder=root.resolve(directory);
            if (!Files.isDirectory(folder)) continue;
            try(var paths=Files.walk(folder,4)) {
                for (Path path : paths.filter(p -> p.getFileName().toString().equals("star_motion.json") && Files.isRegularFile(p)).toList()) {
                    if (!seen.add(path.toRealPath())) continue;
                    var attrs=Files.readAttributes(path,BasicFileAttributes.class);
                    long time=attrs.creationTime().toMillis();
                    boolean inferred=time<=0;
                    if(inferred) time=attrs.lastModifiedTime().toMillis();
                    String date=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()));
                    result.add(new Entry(path,time,date+(inferred?" ~":"")+" · "+directory+"/"+folder.relativize(path).getParent()));
                }
            }
        }
        result.sort(Comparator.comparingLong(Entry::created).reversed().thenComparing(e -> e.path().toString()));
        return List.copyOf(result);
    }
}
