package com.akshay.triageagent.snapshot;

import com.akshay.triageagent.github.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;

public final class RepositorySnapshotManager implements AutoCloseable {
    private final GithubReader reader;
    private final GithubArchiveDownloader downloader;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("repository-refresh").factory());
    private final AtomicBoolean busy=new AtomicBoolean();
    private record Ownership(BasicFileAttributes identity,Path marker) {}
    private final Map<Path,Ownership> owned=new HashMap<>();
    private final java.util.function.Predicate<Path> cleanupAllowed;
    private final Set<Path> retired=new HashSet<>();
    enum State { INITIALIZING, AVAILABLE, FAILED_NO_SNAPSHOT, RETAINED_PREVIOUS }
    private State state=State.INITIALIZING;
    synchronized State state() { return state; }

    private Snapshot current;
    private boolean closed;

    public RepositorySnapshotManager(GithubReader reader,GithubArchiveDownloader downloader) {
        this(reader,downloader,path -> true);
    }

    RepositorySnapshotManager(GithubReader reader,GithubArchiveDownloader downloader,
                              java.util.function.Predicate<Path> cleanupAllowed) {
        this.cleanupAllowed=cleanupAllowed;
        this.reader=reader;
        this.downloader=downloader;
    }

    public void start() {
        LoggerFactory.getLogger(getClass()).info("Snapshot refresh state={}",state());
        timer.scheduleAtFixedRate(this::refresh,0,1,TimeUnit.HOURS);
    }

    private static final class Snapshot {
        final String sha;
        final Path root;
        final List<String> files;
        int readers;
        Snapshot(String sha,Path root,List<String> files) {
            this.sha=sha;
            this.root=root;
            this.files=files;
        }
    }

    public final class Handle implements AutoCloseable {
        private final Snapshot snapshot;
        private boolean released;
        private Handle(Snapshot snapshot) { this.snapshot=snapshot; }
        public String sha() { return snapshot==null ? null : snapshot.sha; }
        public List<CodeIndex.Hit> search(String query,String prefix,Runnable check) throws IOException {
            if (released || snapshot==null) throw new IOException("No snapshot");
            return CodeIndex.search(snapshot.root.resolve("source"),snapshot.files,query,prefix,check);
        }
        @Override public void close() {
            synchronized (RepositorySnapshotManager.this) {
                if (released) return;
                released=true;
                if (snapshot!=null && --snapshot.readers==0 && snapshot!=current) retired.add(snapshot.root);
                if (!closed) {
                    if (!retired.isEmpty()) timer.execute(RepositorySnapshotManager.this::cleanup);
                    return;
                }
            }
            cleanup();
        }
    }

    public synchronized Handle acquire() {
        if (closed) throw new IllegalStateException("Snapshot manager stopped");
        if (current!=null) current.readers++;
        return new Handle(current);
    }

    private static void restrict(Path root) throws IOException {
        var acl=Files.getFileAttributeView(root,AclFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        if (acl!=null) {
            var owner=AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(AclEntryFlag.DIRECTORY_INHERIT,AclEntryFlag.FILE_INHERIT).build();
            acl.setAcl(List.of(owner));
        } else {
            Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwx------"));
        }
    }

    void refresh() {
        if (!busy.compareAndSet(false,true)) return;
        long started=System.nanoTime();
        boolean available=false, published=false;
        Path staging=null;
        try {
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(150);
            cleanup();
            synchronized (this) { if (closed || owned.size()>=3) return; }
            String sha=reader.defaultRevision();
            synchronized (this) {
                if (closed) return;
                if (current!=null && sha.equals(current.sha)) {
                    available=true;
                    return;
                }
            }
            long minute=TimeUnit.SECONDS.toNanos(60);
            byte[] bytes=downloader.download(sha,Math.min(end,System.nanoTime()+minute));
            synchronized (this) { if (closed) return; }
            staging=Files.createTempDirectory("triage-snapshot-");
            synchronized (this) { owned.put(staging,null); }
            var identity=Files.readAttributes(staging,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            restrict(staging);
            Path marker=Files.createFile(staging.resolve("owner-"+UUID.randomUUID()));
            synchronized (this) { owned.put(staging,new Ownership(identity,marker)); }
            Path source=Files.createDirectory(staging.resolve("source"));
            var files=SafeTarExtractor.extract(new ByteArrayInputStream(bytes),source,Math.min(end,System.nanoTime()+minute));
            synchronized (this) {
                if (closed || Thread.currentThread().isInterrupted() || System.nanoTime()-end>=0) return;
                if (current!=null && current.readers==0) retired.add(current.root);
                current=new Snapshot(sha,staging,files);
                staging=null;
                state=State.AVAILABLE;
                published=true;
                available=true;
            }
        } catch (IOException | RuntimeException failure) {
            // Exclude exception details, including paths and redirect URLs.
        } finally {
            State outcome;
            synchronized (this) {
                if (staging!=null) retired.add(staging);
                state=available ? State.AVAILABLE : current==null ? State.FAILED_NO_SNAPSHOT : State.RETAINED_PREVIOUS;
                outcome=state;
            }
            long millis=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            var log=LoggerFactory.getLogger(getClass());
            (available ? log.atInfo() : log.atWarn()).log("Snapshot refresh state={} durationMs={} published={}",
                    outcome,millis,available && published);
            cleanup();
            busy.set(false);
        }
    }

    private void cleanup() {
        List<Path> pending;
        synchronized (this) {
            pending=List.copyOf(retired);
            retired.clear();
        }
        for (Path root : pending) {
            try {
                Ownership owner;
                synchronized (this) { owner=owned.get(root); }
                if (owner==null || !cleanupAllowed.test(root)) throw new IOException();
                var original=owner.identity();
                var actual=Files.readAttributes(root,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if (!actual.isDirectory() || !Files.isRegularFile(owner.marker(),LinkOption.NOFOLLOW_LINKS)
                        || !original.creationTime().equals(actual.creationTime())
                        || !Objects.equals(original.fileKey(),actual.fileKey())) throw new IOException();
                // Never walk unrecognized siblings, even under a known generation.
                Path source=root.resolve("source");
                if (Files.isDirectory(source,LinkOption.NOFOLLOW_LINKS)) Files.walkFileTree(source,new SimpleFileVisitor<>() {
                    @Override public FileVisitResult visitFile(Path path,BasicFileAttributes attrs) throws IOException {
                        Files.delete(path);
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult postVisitDirectory(Path path,IOException error) throws IOException {
                        if (error!=null) throw error;
                        Files.delete(path);
                        return FileVisitResult.CONTINUE;
                    }
                });
                Files.delete(owner.marker());
                Files.delete(root);
                synchronized (this) { owned.remove(root); }
            } catch (IOException | SecurityException failure) {
                synchronized (this) { retired.add(root); }
                LoggerFactory.getLogger(getClass()).warn("Snapshot cleanup deferred");
            }
        }
    }

    @Override public void close() {
        synchronized (this) {
            closed=true;
            if (current!=null && current.readers==0) retired.add(current.root);
            current=null;
        }
        downloader.close();
        timer.shutdownNow();
        // Deleting thousands of files must not make shutdown unbounded.
        Thread cleaner=Thread.ofPlatform().daemon().name("snapshot-retirement").start(this::cleanup);
        try {
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            timer.awaitTermination(5,TimeUnit.SECONDS);
            long remaining=end-System.nanoTime();
            if (remaining>0) cleaner.join(java.time.Duration.ofNanos(remaining));
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
