package com.akshay.triageagent.snapshot;

import java.nio.file.*;
import java.nio.charset.*;
import java.nio.ByteBuffer;
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class CodeIndex {
    private CodeIndex() {}
    public record Hit(String path,int lineStart,int lineEnd,String content) {}

    static List<Hit> search(Path root,List<String> manifest,String query,String prefix,Runnable check) throws IOException {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        check.run();
        if (query.isBlank() || query.getBytes(StandardCharsets.UTF_8).length>256 || query.lines().count()!=1
                || query.indexOf('\n')>=0 || query.indexOf('\r')>=0) throw new IllegalArgumentException();
        if (!prefix.isEmpty()) {
            if (!RepositoryPaths.valid(prefix)) throw new IllegalArgumentException();
            Path dir=root.resolve(prefix).normalize();
            if (!dir.startsWith(root) || !Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)
                    || !dir.toRealPath().equals(dir)) return List.of();
        }
        List<Hit> hits=new ArrayList<>();
        for (String path : manifest) {
            check.run();
            if (System.nanoTime()-end>=0 || hits.size()==5) break;
            if (!prefix.isEmpty() && !path.startsWith(prefix+"/")) continue;
            Path file=root.resolve(path);
            if (!RepositoryPaths.searchable(path) || !file.toRealPath().equals(file)) continue;
            String text;
            try (InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes=in.readNBytes(200001);
                if (bytes.length>200000) continue;
                text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException binary) { continue; }
            if (text.chars().anyMatch(c -> Character.isISOControl(c) && c!='\r' && c!='\n' && c!='\t')) continue;
            List<String> lines=text.lines().toList();
            int matches=0;
            for (int i=0;i<lines.size() && matches<3;i++) {
                if ((i&63)==0) {
                    check.run();
                    if (System.nanoTime()-end>=0) return List.copyOf(hits);
                }
                if (!lines.get(i).contains(query)) continue;
                matches++;
                int first=Math.max(0,i-2),last=Math.min(lines.size(),i+3);
                if (!hits.isEmpty()) {
                    Hit previous=hits.getLast();
                    if (previous.path.equals(path) && previous.lineEnd>first) {
                        first=previous.lineStart-1;
                        hits.removeLast();
                    }
                }
                if (hits.size()==5) break;
                hits.add(new Hit(path,first+1,last,String.join("\n",lines.subList(first,last))));
            }
        }
        check.run();
        return List.copyOf(hits);
    }
}
