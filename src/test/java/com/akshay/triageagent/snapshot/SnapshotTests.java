package com.akshay.triageagent.snapshot;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import org.apache.commons.compress.archivers.tar.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.akshay.triageagent.github.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SnapshotTests {
    @TempDir Path root;
    private static final String SHA="a".repeat(40);

    private byte[] archive(char flag,String... names) throws IOException {
        var bytes=new ByteArrayOutputStream();
        try (var tar=new TarArchiveOutputStream(new GZIPOutputStream(bytes))) {
            for (String name : names) {
                var e=new TarArchiveEntry(name,(byte)flag,true);
                byte[] data="first\nsecond\nliteral .*\nfour\nfive\nsix\n".getBytes();
                if (flag=='0') e.setSize(data.length);
                tar.putArchiveEntry(e);
                if (flag=='0') tar.write(data);
                tar.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private List<String> extract(byte[] data) throws IOException {
        return SafeTarExtractor.extract(new ByteArrayInputStream(data),root,System.nanoTime()+5_000_000_000L);
    }

    @ParameterizedTest
    @ValueSource(strings={"../x","/absolute","C:/escape","a\\b","c:alias","NUL.txt","aux","COM1",
            "a/./b","a/../b","dir//path","name.","name ","\\\\server\\path","a\u0001b","\uff21.java"})
    void portableNames(String name) throws Exception {
        assertThat(RepositoryPaths.valid(name)).isFalse();
        byte[] data=archive('0',"root/"+name);
        byte[] fixture=name.equals("a\\b")?rawBackslash(data):data;
        assertThatThrownBy(()->extract(fixture)).isInstanceOf(IOException.class);
        assertThat(root).isEmptyDirectory();
    }

    // The fixture writer normalizes backslashes on Windows. Restore the malicious wire bytes.
    private byte[] rawBackslash(byte[] data) throws IOException {
        byte[] tar=new GZIPInputStream(new ByteArrayInputStream(data)).readAllBytes();
        tar[6]='\\';
        Arrays.fill(tar,148,156,(byte)' ');
        TarUtils.formatCheckSumOctalBytes(TarUtils.computeCheckSum(Arrays.copyOf(tar,512)),tar,148,8);
        var bytes=new ByteArrayOutputStream();
        try(var out=new GZIPOutputStream(bytes)) { out.write(tar); }
        return bytes.toByteArray();
    }

    @ParameterizedTest @ValueSource(chars={'1','2','3','4','6','S','Z'})
    void rejectSpecial(char type) throws Exception {
        byte[] data=archive(type,"root/file");
        assertThatThrownBy(()->extract(data)).isInstanceOf(IOException.class);
        assertThat(root).isEmptyDirectory();
    }

    @ParameterizedTest @ValueSource(strings={"root/A","root/a","root/a/child","other/a"})
    void collisions(String name) throws Exception {
        byte[] data=archive('0',"root/a",name);
        assertThatThrownBy(()->extract(data)).isInstanceOf(IOException.class);
    }

    @Test void gitMetadataAndMalformedExtension() throws IOException {
        var bytes=new ByteArrayOutputStream();
        try (var tar=new TarArchiveOutputStream(new GZIPOutputStream(bytes))) {
            var comment=new TarArchiveEntry("pax_global_header",(byte)'g');
            comment.addPaxHeader("comment",SHA);
            tar.putArchiveEntry(comment);
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            var entry=new TarArchiveEntry("root/"+"a".repeat(110));
            tar.putArchiveEntry(entry);
            tar.closeArchiveEntry();
        }
        assertThat(extract(bytes.toByteArray())).containsExactly("a".repeat(110));
        var broken=archive('x',"meta");
        assertThatThrownBy(()->extract(broken)).isInstanceOf(IOException.class);
    }

    @Test void fileLimitAndEntryBudget() throws IOException {
        var data=new ByteArrayOutputStream();
        try (var tar=new TarArchiveOutputStream(new GZIPOutputStream(data))) {
            var file=new TarArchiveEntry("root/file");
            file.setSize(SafeTarExtractor.ENTRY+1);
            tar.putArchiveEntry(file);
            tar.write(new byte[SafeTarExtractor.ENTRY+1]);
            tar.closeArchiveEntry();
        }
        assertThatThrownBy(()->extract(data.toByteArray())).isInstanceOf(IOException.class);
        assertThat(root).isEmptyDirectory();
    }

    @Test void truncationCorruptionAndDeadlines() throws Exception {
        byte[] archive=archive('0',"root/a");
        assertThatThrownBy(()->extract(Arrays.copyOf(archive,archive.length-7))).isInstanceOf(IOException.class);
        archive[0]=0;
        assertThatThrownBy(()->extract(archive)).isInstanceOf(IOException.class);
        assertThatThrownBy(()->SafeTarExtractor.extract(new ByteArrayInputStream(archive),root,System.nanoTime()))
                .isInstanceOf(IOException.class);
        for (int cap : List.of(SafeTarExtractor.COMPRESSED,SafeTarExtractor.EXPANDED)) {
            InputStream synthetic=new InputStream() {
                public int read(){return 0;}
                public int read(byte[] b,int start,int len){return len;}
            };
            var limited=new SafeTarExtractor.Limited(synthetic,cap,System.nanoTime()+5_000_000_000L);
            assertThat(limited.skip(cap)).isEqualTo(cap);
            assertThatThrownBy(limited::read).isInstanceOf(IOException.class);
        }
    }

    @Test void searchManifestAndCancellation() throws Exception {
        var paths=extract(archive('0',"root/src/z","root/src/a","root/src2/b","root/.env.local","root/foo.pem",
                "root/private.key","root/.git/x","root/secret.txt","root/node_modules/file","root/build/file"));
        assertThat(paths).containsExactly("src/a","src/z","src2/b");
        var hits=CodeIndex.search(root,paths,".*","src",()->{});
        assertThat(hits).extracting(CodeIndex.Hit::path).containsExactly("src/a","src/z");
        assertThat(hits.getFirst().lineStart()).isOne();
        assertThat(hits.getFirst().lineEnd()).isEqualTo(5);
        assertThat(CodeIndex.search(root,paths,"Literal","",()->{})).isEmpty();
        assertThatThrownBy(()->CodeIndex.search(root,paths,".*","../",()->{})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->CodeIndex.search(root,paths,".*","",()->{throw new CancellationException();}))
                .isInstanceOf(CancellationException.class);
        Files.write(root.resolve("src/z"),new byte[]{(byte)0xff});
        Files.write(root.resolve("src/a"),new byte[]{0,65});
        Files.write(root.resolve("src2/b"),new byte[200001]);
        assertThat(CodeIndex.search(root,paths,"A","",()->{})).isEmpty();
    }

    @Test void entryCountAndFiveSnippetBound() throws IOException {
        String[] names=new String[25001];
        for (int i=0;i<names.length;i++) names[i]="root/build/"+i;
        byte[] data=archive('0',names);
        assertThatThrownBy(()->extract(data)).isInstanceOf(IOException.class);
        assertThat(root).isEmptyDirectory();
        List<String> paths=new ArrayList<>();
        for(int i=0;i<7;i++) {
            String path="file"+i;
            paths.add(path);
            Files.writeString(root.resolve(path),"match\n".repeat(100));
        }
        var hits=CodeIndex.search(root,paths,"match","",()->{});
        assertThat(hits).hasSize(5);
        assertThat(hits).allSatisfy(hit->{
            assertThat(hit.lineStart()).isOne();
            assertThat(hit.lineEnd()).isEqualTo(5);
        });
    }

    @Test void absoluteHeaderIsNotStripped() throws IOException {
        byte[] data=archive('0',"/root/file");
        assertThatThrownBy(()->extract(data)).isInstanceOf(IOException.class);
        assertThat(root).isEmptyDirectory();
    }

    @Test void shutdownRetainsReaderAndCancelsTransfer() throws Exception {
        var reader=mock(GithubReader.class);
        var downloads=mock(GithubArchiveDownloader.class);
        when(reader.defaultRevision()).thenReturn(SHA);
        when(downloads.download(anyString(),anyLong())).thenReturn(archive('0',"root/held"));
        var manager=new RepositorySnapshotManager(reader,downloads);
        manager.refresh();
        var handle=manager.acquire();
        manager.close();
        verify(downloads).close();
        assertThatThrownBy(manager::acquire).isInstanceOf(IllegalStateException.class);
        assertThat(handle.search("literal","",()->{})).hasSize(1);
        handle.close();
        handle.close();
        assertThatThrownBy(()->handle.search("literal","",()->{})).isInstanceOf(IOException.class);
    }

    @Test void publicationStatesAndPinnedAbsence() throws Exception {
        var reader=mock(GithubReader.class);
        var downloads=mock(GithubArchiveDownloader.class);
        when(reader.defaultRevision()).thenReturn(SHA,SHA,"b".repeat(40));
        when(downloads.download(anyString(),anyLong())).thenReturn(archive('2',"root/link"),
                archive('0',"root/ready"),archive('2',"root/link"));
        try (var manager=new RepositorySnapshotManager(reader,downloads); var early=manager.acquire()) {
            assertThat(manager.state()).isEqualTo(RepositorySnapshotManager.State.INITIALIZING);
            manager.refresh();
            assertThat(manager.state()).isEqualTo(RepositorySnapshotManager.State.FAILED_NO_SNAPSHOT);
            manager.refresh();
            assertThat(manager.state()).isEqualTo(RepositorySnapshotManager.State.AVAILABLE);
            assertThat(early.sha()).isNull();
            try (var ready=manager.acquire()) {
                assertThat(ready.sha()).isEqualTo(SHA);
                manager.refresh();
                assertThat(manager.state()).isEqualTo(RepositorySnapshotManager.State.RETAINED_PREVIOUS);
                try (var retained=manager.acquire()) {
                    assertThat(retained.sha()).isEqualTo(ready.sha());
                }
            }
        }
    }
    @Test void publicationDuringReadAndRejectedRefresh() throws Exception {
        var reader=mock(GithubReader.class);
        var downloads=mock(GithubArchiveDownloader.class);
        when(reader.defaultRevision()).thenReturn(SHA,"b".repeat(40),"c".repeat(40));
        when(downloads.download(anyString(),anyLong())).thenReturn(archive('0',"root/old"),
                archive('0',"root/new"),archive('2',"root/link"));
        try (var manager=new RepositorySnapshotManager(reader,downloads)) {
            try (var missing=manager.acquire()) { assertThat(missing.sha()).isNull(); }
            manager.refresh();
            try (var first=manager.acquire()) {
                assertThat(first.sha()).isEqualTo(SHA);
                CompletableFuture.runAsync(manager::refresh).get(5,TimeUnit.SECONDS);
                manager.refresh();
                try (var second=manager.acquire()) {
                    assertThat(first.search("literal","",()->{}).getFirst().path()).isEqualTo("old");
                    assertThat(second.search("literal","",()->{}).getFirst().path()).isEqualTo("new");
                    assertThat(second.sha()).isEqualTo("b".repeat(40));
                }
            }
        }
    }

    private byte[] gzip(byte[] raw) throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var out=new GZIPOutputStream(bytes)) { out.write(raw); }
        return bytes.toByteArray();
    }

    @ParameterizedTest @ValueSource(ints={0,1,2,3,4})
    void exactMember(int mode) throws IOException {
        byte[] member=archive('0',"root/file");
        byte[] raw=new GZIPInputStream(new ByteArrayInputStream(member)).readAllBytes();
        var data=new ByteArrayOutputStream();
        data.write(member);
        switch (mode) {
            case 0 -> data.write(1);
            case 1 -> data.write(gzip(new byte[512]));
            case 2 -> data.write(member,0,8);
            default -> {
                data.reset();
                raw=Arrays.copyOf(raw,raw.length+512);
                if (mode==3) raw[raw.length-1]=1;
                data.write(gzip(raw));
            }
        }
        if (mode==4) assertThat(extract(data.toByteArray())).containsExactly("file");
        else assertThatThrownBy(()->extract(data.toByteArray())).isInstanceOf(IOException.class);
    }

    @ParameterizedTest @ValueSource(strings={"/root/a","root/../b","C:/root/file","//server/path","root/NUL"})
    void unsafePhysicalOrPax(String path) throws IOException {
        for (boolean physical : List.of(true,false)) {
            var bytes=new ByteArrayOutputStream();
            try (var tar=new TarArchiveOutputStream(new GZIPOutputStream(bytes))) {
                var header=new TarArchiveEntry("root/paxheader",(byte)'x');
                String data=" path="+(physical?"root/safe":path)+"\n";
                data=(data.length()+2)+data;
                header.setSize(data.length());
                tar.putArchiveEntry(header);
                tar.write(data.getBytes());
                tar.closeArchiveEntry();
                tar.putArchiveEntry(new TarArchiveEntry(physical?path:"root/file",(byte)'0',true));
                tar.closeArchiveEntry();
            }
            assertThatThrownBy(()->extract(bytes.toByteArray())).isInstanceOf(IOException.class);
            assertThat(root).isEmptyDirectory();
        }
    }

    @Test void saturationIncludesFailedCleanup() throws IOException {
        var reader=mock(GithubReader.class);
        var downloads=mock(GithubArchiveDownloader.class);
        when(reader.defaultRevision()).thenReturn(SHA,"b".repeat(40),"c".repeat(40),"d".repeat(40));
        when(downloads.download(anyString(),anyLong())).thenReturn(archive('0',"root/file"));
        var allow=new java.util.concurrent.atomic.AtomicBoolean();
        try(var manager=new RepositorySnapshotManager(reader,downloads,path->allow.get())) {
            for(int i=0;i<4;i++) manager.refresh();
            verify(downloads,times(3)).download(anyString(),anyLong());
            allow.set(true);
            manager.refresh();
            try(var held=manager.acquire()) { assertThat(held.sha()).isEqualTo("d".repeat(40)); }
        } finally { allow.set(true); }
    }

    @Test void shutdownInterruptsRefresh() throws Exception {
        var reader=mock(GithubReader.class);
        var downloads=mock(GithubArchiveDownloader.class);
        var entered=new CountDownLatch(1);
        var stopped=new CountDownLatch(1);
        when(reader.defaultRevision()).thenAnswer(i->{
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException done) { stopped.countDown(); }
            return SHA;
        });
        try(var manager=new RepositorySnapshotManager(reader,downloads)) {
            manager.start();
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        }
        assertThat(stopped.getCount()).isZero();
        verify(downloads,never()).download(anyString(),anyLong());
    }

    @Test void localDeadlineAndChunkCancellation() throws IOException {
        var time=new java.util.concurrent.atomic.AtomicLong();
        var guard=new CodeIndex.Guard(()->time.addAndGet(2_000_000_000L),time::get);
        assertThatThrownBy(()->CodeIndex.guarded(root,List.of(),"a","missing",guard))
                .isInstanceOf(CodeIndex.Expired.class);
        Files.writeString(root.resolve("a"),"x".repeat(199999)+"!");
        var checks=new java.util.concurrent.atomic.AtomicInteger();
        assertThatThrownBy(()->CodeIndex.search(root,List.of("a"),"!","",()->{
            if (checks.incrementAndGet()==12) throw new CancellationException();
        })).isInstanceOf(CancellationException.class);
    }

    @ParameterizedTest @ValueSource(strings={"badPrefix","absoluteName","badUtf8","valid"})
    void validateRawUstarPrefixAndName(String mode) throws IOException {
        var raw=new GZIPInputStream(new ByteArrayInputStream(archive('0',"src/file"))).readAllBytes();
        byte[] prefix=(mode.equals("badPrefix")?"/root":"root").getBytes();
        System.arraycopy(prefix,0,raw,345,prefix.length);
        if(mode.equals("absoluteName")) raw[0]='/';
        if(mode.equals("badUtf8")) raw[1]=(byte)0xFF;
        Arrays.fill(raw,148,156,(byte)' ');
        TarUtils.formatCheckSumOctalBytes(TarUtils.computeCheckSum(Arrays.copyOf(raw,512)),raw,148,8);
        if(mode.equals("valid")) assertThat(extract(gzip(raw))).containsExactly("src/file");
        else assertThatThrownBy(()->extract(gzip(raw))).isInstanceOf(IOException.class);
    }

    @Test void missingOwnershipMarkerDefersDeletion() throws IOException {
        var reader=mock(GithubReader.class);
        var downloads=mock(GithubArchiveDownloader.class);
        when(reader.defaultRevision()).thenReturn(SHA,"b".repeat(40));
        when(downloads.download(anyString(),anyLong())).thenReturn(archive('0',"root/file"));
        var token=new java.util.concurrent.atomic.AtomicReference<Path>();
        try(var manager=new RepositorySnapshotManager(reader,downloads,path->{
            if (token.get()==null) {
                try(var names=Files.list(path)) {
                    var marker=names.filter(p->p.getFileName().toString().startsWith("owner-")).findFirst().orElseThrow();
                    token.set(marker);
                    Files.move(marker,path.resolve("held"));
                } catch(IOException error) { throw new UncheckedIOException(error); }
            }
            return true;
        })) {
            manager.refresh();
            manager.refresh();
            Path marker=token.get();
            try {
                assertThat(marker.resolveSibling("source").resolve("file")).isRegularFile();
            } finally { Files.move(marker.resolveSibling("held"),marker); }
        }
        assertThat(token.get().getParent()).doesNotExist();
    }
}
