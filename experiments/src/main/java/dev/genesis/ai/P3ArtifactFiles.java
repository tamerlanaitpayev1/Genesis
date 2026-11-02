package dev.genesis.ai;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static dev.genesis.ai.P3PreflightSupport.*;
import static dev.genesis.ai.P3DevelopmentPreflight.map;
import static dev.genesis.ai.P3TrainingProtocolV2.Phase;

/** Project-only, bounded immutable artifacts. No runtime model installation or automatic retry. */
final class P3ArtifactFiles {
    static Path local(Path root,String value) throws IOException {
        Path path=root.resolve(value).toAbsolutePath().normalize();if(!path.startsWith(root)||path.equals(root))throw new IOException("Project-local child path required");
        Path at=root;for(Path part:root.relativize(path)){at=at.resolve(part);if(Files.isSymbolicLink(at))throw new IOException("No linked artifact ancestor");if(Files.exists(at)&&!at.toRealPath().startsWith(root))throw new IOException("Resolved artifact outside project");}
        Path existing=path;var missing=new ArrayDeque<Path>();while(!Files.exists(existing)){missing.addFirst(existing.getFileName());existing=existing.getParent();}
        Path resolved=existing.toRealPath();for(Path part:missing)resolved=resolved.resolve(part);
        if(!resolved.startsWith(root)||resolved.equals(root))throw new IOException("Resolved artifact outside project child");return resolved.normalize();
    }
    static byte[] read(Path path,int limit) throws IOException {try(var stream=Files.newInputStream(path)){byte[] data=stream.readNBytes(limit+1);if(data.length==0||data.length>limit)throw new IOException("Artifact size bound: "+path.getFileName());return data;}}
    static String text(byte[] bytes) throws CharacterCodingException {return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
    static Map<String,Object> object(Path path,int limit) throws IOException {return P3ArtifactJson.object(P3ArtifactJson.parse(text(read(path,limit))));}
    static String fileHash(Path path,long limit) throws IOException {
        try {var digest=MessageDigest.getInstance("SHA-256");try(var stream=Files.newInputStream(path)){byte[] buffer=new byte[8192];long bytes=0;int size;
            while((size=stream.read(buffer))!=-1){if((bytes+=size)>limit)throw new IOException("Digest size bound");digest.update(buffer,0,size);}}
            return HexFormat.of().formatHex(digest.digest());
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    static Map<String,String> loadedClasses() throws IOException {
        var result=new TreeMap<>(P3DevelopmentPreflight.bytecodeHashes());var types=new TreeSet<Class<?>>(Comparator.comparing(Class::getName));
        for(Class<?> type:List.of(P3RenewalTraining.class,P3TrainingProtocolV2.class,P3ArtifactJson.class,P3ArtifactFiles.class,P3Evidence.class,P3ArtifactBindings.class,P3QualificationV1.class,P3TrainingEpisode.class))P3DevelopmentPreflight.addDeclaredClasses(type,types);
        for(Class<?> type:types)try(var stream=type.getResourceAsStream("/"+type.getName().replace('.','/')+".class")){
            if(stream==null)throw new IOException("Missing loaded class");byte[] bytes=stream.readNBytes(1024*1024+1);if(bytes.length>1024*1024)throw new IOException("Class resource bound");result.put(type.getName(),hashBytes(bytes));}
        return Map.copyOf(result);
    }
}

final class P3Evidence implements AutoCloseable {
    final Path directory,trace;final Phase phase;final long started,outputCap,traceCap;
    private OutputStream stream;long decisions,attemptedRows,completeRows,bytes,traceBytes,maximumHeap;
    P3Evidence(Path directory,Phase phase,long started) throws IOException {
        this.directory=directory;this.phase=phase;this.started=started;outputCap=phase.outputMiB*1024L*1024;traceCap=outputCap-8L*1024*1024;
        if(Files.exists(directory))throw new IOException("Keep earlier attempts: new output directory required");Files.createDirectories(directory.getParent());Files.createDirectory(directory);
        trace=directory.resolve("transitions.ndjson");stream=Files.newOutputStream(trace,StandardOpenOption.CREATE_NEW);
    }
    double elapsed(){return(System.nanoTime()-started)/1e9;}
    void check(){maximumHeap=Math.max(maximumHeap,Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory());if(Thread.currentThread().isInterrupted()||elapsed()>180)throw new IllegalStateException("Phase exceeded180 seconds or interrupted");}
    void decision(){check();if(++decisions>phase.decisions)throw new IllegalStateException("Phase decision cap");}
    void row(Object value) throws IOException {check();if(stream==null)throw new IOException("Trace already closed");attemptedRows++;byte[] data=(json(value)+"\n").getBytes(StandardCharsets.UTF_8);
        if(data.length>8192||traceBytes+data.length>traceCap)throw new IOException("Whole-row or trace cap; no truncation");reserve(data.length);stream.write(data);traceBytes+=data.length;completeRows++;}
    void file(String name,String value) throws IOException {file(name,value.getBytes(StandardCharsets.UTF_8));}
    void file(String name,byte[] data) throws IOException {check();if(!name.matches("[a-z0-9][a-z0-9.-]*")||bytes-traceBytes+data.length>8L*1024*1024-8192)throw new IOException("Metadata name/byte cap");reserve(data.length);Files.write(directory.resolve(name),data,StandardOpenOption.CREATE_NEW);}
    private void reserve(long count) throws IOException {if(count>outputCap-8192-bytes)throw new IOException("Phase output cap");bytes+=count;}
    void closeTrace() throws IOException {if(stream!=null){var old=stream;stream=null;old.close();}}
    Map<String,String> closedFiles() throws IOException {closeTrace();var files=new TreeMap<String,String>();try(var all=Files.list(directory)){for(Path file:all.toList()){
        if(!Files.isRegularFile(file)||Files.isSymbolicLink(file))throw new IOException("Unexpected output artifact");files.put(file.getFileName().toString(),P3ArtifactFiles.fileHash(file,outputCap));}}return files;}
    void failure(Throwable cause) {try{closeTrace();byte[] data=(json(map("status","FAILED","phase",phase,"error",cause.toString(),"attemptedRows",attemptedRows,"completeRows",completeRows,
                "decisions",decisions,"elapsedWallSeconds",elapsed(),"maximumObservedHeapUsedBytes",maximumHeap,"noAutomaticRetry",true))+"\n").getBytes(StandardCharsets.UTF_8);
        if(data.length<=8192)Files.write(directory.resolve("failure.json"),data,StandardOpenOption.CREATE_NEW);
    }catch(IOException|RuntimeException failure){cause.addSuppressed(failure);}}
    @Override public void close() throws IOException {closeTrace();}
}
