package com.akshay.triageagent.snapshot;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.archivers.tar.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class SafeTarExtractor {
    static final int COMPRESSED = 32 << 20, EXPANDED = 256 << 20, ENTRY = 8 << 20;

    static void require(boolean ok) throws IOException {
        if (!ok) throw new IOException("Rejected repository archive");
    }

    // Count skipped bytes too. A TAR reader may skip padding and excluded files.
    static final class Limited extends InputStream {
        private final InputStream source;
        private final long deadline;
        private long left;

        Limited(InputStream source, long limit, long deadline) {
            this.source = source;
            this.left = limit;
            this.deadline = deadline;
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one,0,1)<0 ? -1 : one[0]&255;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            require(!Thread.currentThread().isInterrupted() && System.nanoTime()-deadline<0);
            int n = source.read(b,off,(int)Math.min(len,left+1));
            if (n>0) require((left-=n)>=0);
            return n;
        }
        @Override public int available() throws IOException { return source.available(); }
        @Override public void close() throws IOException { source.close(); }
    }

    // Validate physical headers before Commons consumes metadata recursively.
    private static final class CheckedTar extends TarArchiveInputStream {
        int count, zeros, extensions;
        private final PushbackInputStream input;
        CheckedTar(PushbackInputStream stream) {
            super(stream,512,512,"UTF-8");
            input=stream;
        }

        // Limit extensions to Git's commit comment and long path records. Let Commons
        // interpret the TAR and PAX formats only after bounding the metadata payload.
        private static String field(byte[] header,int offset,int length) throws IOException {
            int end=offset;
            while (end<offset+length && header[end]!=0) end++;
            for (int i=end;i<offset+length;i++) require(header[i]==0);
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(header,offset,end-offset)).toString();
        }

        private static void path(String raw,boolean directory) throws IOException {
            if (directory && raw.endsWith("/")) raw=raw.substring(0,raw.length()-1);
            int slash=raw.indexOf('/');
            require(slash<0 ? RepositoryPaths.valid(raw)
                    : RepositoryPaths.valid(raw.substring(0,slash)) && RepositoryPaths.valid(raw.substring(slash+1)));
        }

        // Only POSIX ustar. Check the wire fields independently of any logical PAX override.
        private static void physical(byte[] header,TarArchiveEntry entry) throws IOException {
            require("ustar".equals(field(header,TarConstants.MAGIC_OFFSET,TarConstants.MAGICLEN)));
            String name=field(header,0,TarConstants.NAMELEN);
            String prefix=field(header,345,TarConstants.PREFIXLEN);
            require(!name.startsWith("/") && !name.isEmpty());
            String full=prefix.isEmpty()?name:prefix+"/"+name;
            if (entry.isPaxHeader() || entry.isGlobalPaxHeader()) {
                require(full.length()<=255);
                path(full.startsWith("./PaxHeaders.X/")?full.substring(2):full,false);
            } else {
                path(full,entry.getLinkFlag()=='5');
            }
        }

        private void metadata(TarArchiveEntry entry) throws IOException {
            int size=(int)entry.getSize();
            require(++extensions<=2 && size>0 && size<=4096);
            byte[] data=input.readNBytes(size);
            require(data.length==size);
            input.unread(data);
            String text=java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(data)).toString();
            String prefix=size+" ";
            require(text.startsWith(prefix) && text.endsWith("\n"));
            String field=text.substring(prefix.length(),text.length()-1);
            if (entry.getLinkFlag()=='g') {
                require(count==1 && field.matches("comment=[a-fA-F0-9]{40}"));
            } else {
                require(field.startsWith("path=") && field.indexOf('\\')<0
                        && field.codePoints().noneMatch(Character::isISOControl));
                path(field.substring(5),true);
            }
        }
        @Override protected byte[] readRecord() throws IOException {
            byte[] header = super.readRecord();
            require(header!=null);
            if (isEOFRecord(header)) {
                require(extensions==0);
                zeros++;
                return header;
            }
            require(zeros==0 && ++count<=25000);
            // Reject Windows separators before any platform-specific name normalization.
            for (byte value : header) require(value!='\\');
            TarArchiveEntry entry = new TarArchiveEntry(header);
            require(entry.isCheckSumOK() && entry.getSize()>=0 && entry.getSize()<=ENTRY);
            physical(header,entry);
            switch (entry.getLinkFlag()) {
                case 'g', 'x' -> metadata(entry);
                case '0', 0, '5' -> extensions=0;
                default -> throw new IOException("Unsupported archive entry");
            }
            return header;
        }
    }

    static List<String> extract(InputStream compressed, Path directory, long deadline) throws IOException {
        require(directory.toRealPath().equals(directory.toAbsolutePath().normalize()) && Files.isDirectory(directory,NOFOLLOW_LINKS));
        var names = new HashMap<String,String>();
        var explicit = new HashSet<String>();
        var files = new ArrayList<String>();
        Path root = directory.toRealPath();
        String top = null;
        try (var framed=new BufferedInputStream(new Limited(compressed,COMPRESSED,deadline));
             var gzip=GzipCompressorInputStream.builder().setInputStream(framed)
                     .setDecompressConcatenated(false).get();
             var expanded = new Limited(gzip,EXPANDED,deadline);
             var tar = new CheckedTar(new PushbackInputStream(expanded,4096))) {
            TarArchiveEntry e;
            while ((e=tar.getNextEntry())!=null) {
                require(!e.isSparse() && !e.isLink() && !e.isSymbolicLink() && e.getSize()>=0 && e.getSize()<=ENTRY);
                boolean dir = e.getLinkFlag()=='5';
                require(dir ? e.getSize()==0 : !e.isDirectory());
                String name = e.getName();
                if (dir && name.endsWith("/")) name=name.substring(0,name.length()-1);
                int slash = name.indexOf('/');
                String prefix = slash<0 ? name : name.substring(0,slash);
                if (top==null) top=prefix;
                require(RepositoryPaths.valid(prefix) && top.equals(prefix) && explicit.add(name));
                if (slash<0) {
                    require(dir);
                    continue;
                }
                String path = name.substring(slash+1);
                require(RepositoryPaths.valid(path));
                String part="";
                for (String item : path.split("/")) {
                    part=part.isEmpty()?item:part+"/"+item;
                    String identity = part + (dir || !part.equals(path) ? "/" : "");
                    String old = names.putIfAbsent(part.toUpperCase(Locale.ROOT),identity);
                    require(names.size()<=25000 && (old==null || old.equals(identity)));
                }
                if (dir || e.getSize()>200000 || !RepositoryPaths.searchable(path)) continue;
                Path target = root.resolve(path).normalize();
                require(target.startsWith(root));
                Path parent=root;
                for (Path component : root.relativize(target.getParent())) {
                    parent=parent.resolve(component);
                    if (!Files.exists(parent,NOFOLLOW_LINKS)) Files.createDirectory(parent);
                    require(Files.isDirectory(parent,NOFOLLOW_LINKS) && parent.toRealPath().equals(parent));
                }
                try (var out=Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS)) {
                    require(tar.transferTo(out)==e.getSize());
                }
                files.add(path);
            }
            require(top!=null && tar.zeros==2);
            byte[] padding=new byte[8192];
            int n;
            while ((n=expanded.read(padding))!=-1) {
                for (int i=0;i<n;i++) require(padding[i]==0);
            }
            require(framed.read()==-1);
        }
        return files.stream().sorted().toList();
    }
}
