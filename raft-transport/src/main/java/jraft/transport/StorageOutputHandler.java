package jraft.transport;

import jraft.raftcore.LogEntry;
import jraft.raftcore.Snapshot;
import jraft.storage.HardState;
import jraft.storage.Storage;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/** Bridges ordered core outputs to durable storage and the state machine. */
public final class StorageOutputHandler implements OutputHandler {
    private final Storage storage;
    private final Consumer<List<LogEntry>> apply;
    private final Consumer<byte[]> restore;

    public StorageOutputHandler(Storage storage, Consumer<List<LogEntry>> apply) {
        this(storage, apply, snapshot -> { });
    }

    public StorageOutputHandler(Storage storage, Consumer<List<LogEntry>> apply, Consumer<byte[]> restore) {
        this.storage = storage;
        this.apply = apply;
        this.restore = restore;
    }

    @Override
    public void saveSnapshot(Snapshot snapshot) {
        try {
            storage.saveSnapshot(snapshot);          // durable (temp + fsync + rename) ...
            storage.compactThrough(snapshot.index()); // ... before the WAL prefix is dropped
        } catch (IOException error) {
            throw new IllegalStateException("snapshot persistence failed", error);
        }
    }

    @Override
    public void installSnapshot(Snapshot snapshot) {
        saveSnapshot(snapshot);
        restore.accept(snapshot.data());
    }

    @Override
    public void persistHardState(long term, Integer votedFor, long commitIndex) {
        try {
            // WAL first, then hard state. hardstate.bin is durable as soon as it is renamed, so if it
            // were written first, a crash before the WAL fsync could leave a durable commitIndex that
            // points past (or at overwritten) log entries: recovery would refuse to start or apply
            // entries that were never committed (BUGS.md 2026-11-22).
            storage.flush();
            storage.persistHardState(new HardState(term, votedFor, commitIndex));
        } catch (IOException error) {
            throw new IllegalStateException("hard state persistence failed", error);
        }
    }

    @Override
    public void appendToLog(List<LogEntry> entries) {
        try { storage.append(entries); }
        catch (IOException error) { throw new IllegalStateException("WAL append failed", error); }
    }

    @Override
    public void truncateLog(long fromIndex) {
        try { storage.truncateFrom(fromIndex); }
        catch (IOException error) { throw new IllegalStateException("WAL truncation failed", error); }
    }

    @Override public void applyEntries(List<LogEntry> entries) { apply.accept(entries); }

    @Override
    public void flush() {
        try { storage.flush(); }
        catch (IOException error) { throw new IllegalStateException("WAL fsync failed", error); }
    }
}
