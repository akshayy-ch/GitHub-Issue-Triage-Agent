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
        return guarded(root,manifest,query,prefix,new Guard(check,System::nanoTime));
    }

    public static final class Expired extends RuntimeException {}

    public static final class Guard implements Runnable {
        private final Runnable authority;
        private final java.util.function.LongSupplier clock;
        private final long end;

        public Guard(Runnable authority,java.util.function.LongSupplier clock) {
            this.authority=authority;
            this.clock=clock;
            end=clock.getAsLong()+TimeUnit.SECONDS.toNanos(5);
        }

        @Override public void run() {
            authority.run();
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            if (clock.getAsLong()-end>=0) throw new Expired();
        }
    }

    static List<Hit> guarded(Path root,List<String> manifest,String query,String prefix,Guard check) throws IOException {
        check.run();
        if (query.isBlank() || query.getBytes(StandardCharsets.UTF_8).length>256 || query.lines().count()!=1
                || query.indexOf('\n')>=0 || query.indexOf('\r')>=0) throw new IllegalArgumentException();
        if (!prefix.isEmpty()) {
            if (!RepositoryPaths.valid(prefix)) throw new IllegalArgumentException();
            Path dir=root.resolve(prefix).normalize();
            check.run();
            boolean exists=dir.startsWith(root) && Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS);
            check.run();
            boolean valid=exists && dir.toRealPath().equals(dir);
            check.run();
            if (!valid) return List.of();
        }
        List<Hit> hits=new ArrayList<>();
        for (String path : manifest) {
            check.run();
            if (hits.size()==5) break;
            if (!prefix.isEmpty() && !path.startsWith(prefix+"/")) continue;
            Path file=root.resolve(path);
            if (!RepositoryPaths.searchable(path) || !file.toRealPath().equals(file)) continue;
            check.run();
            String text;
            try (InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                var buffer=new ByteArrayOutputStream();
                byte[] chunk=new byte[8192];
                while (buffer.size()<=200000) {
                    check.run();
                    int count=in.read(chunk,0,Math.min(chunk.length,200001-buffer.size()));
                    check.run();
                    if (count<0) break;
                    buffer.write(chunk,0,count);
                }
                byte[] bytes=buffer.toByteArray();
                if (bytes.length>200000) continue;
                text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException binary) { continue; }
            check.run();
            if (text.chars().anyMatch(c -> Character.isISOControl(c) && c!='\r' && c!='\n' && c!='\t')) continue;
            List<String> lines=text.lines().toList();
            int matches=0;
            for (int i=0;i<lines.size() && matches<3;i++) {
                if ((i&63)==0) check.run();
                String line=lines.get(i);
                boolean found=line.contains(query);
                if (line.length()>8192) check.run();
                if (!found) continue;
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
