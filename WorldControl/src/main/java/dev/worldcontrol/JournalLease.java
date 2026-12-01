package dev.worldcontrol;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Coordinates journal writers even when Paper reloads the plugin into a new class loader. */
final class JournalLease implements AutoCloseable {
    private final Path file;
    private FileChannel channel;
    private FileLock lock;
    JournalLease(Path file) { this.file=file; }
    boolean acquire() throws IOException {
        if(lock!=null) return true;
        if(channel==null) channel=FileChannel.open(file,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        try { lock=channel.tryLock(); }
        catch(OverlappingFileLockException anotherInstance) {return false;}
        return lock!=null;
    }
    boolean held() {return lock!=null && lock.isValid();}
    @Override public void close() throws IOException {
        try { if(lock!=null) lock.release(); }
        finally { if(channel!=null) channel.close(); }
    }
}
