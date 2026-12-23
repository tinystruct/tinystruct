package org.tinystruct.valve;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedList;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A distributed hash map implementation that uses file-based storage and distributed locking
 * for concurrent access control.
 *
 * @param <T> The type of elements in the queues stored in this map
 */
public class DistributedHashMap<T> extends ConcurrentHashMap<String, Queue<T>> implements AutoCloseable {
    private static final long serialVersionUID = 2329878484809829362L;
    private static final Logger logger = Logger.getLogger(DistributedHashMap.class.getName());

    private static final int HEADER_SIZE = 8; // 4 bytes for entry count, 4 bytes for version
    private static final int VERSION = 1;
    private static final int MAX_ENTRIES = 1_000_000;
    private static final int MAX_ENTRY_BYTES = 50 * 1024 * 1024; // 50 MB per serialized entry

    /**
     * Allow-list and resource bounds for classes reconstituted from the on-disk data
     * file via {@link ObjectInputStream} (mitigating CWE-502 & CWE-770).
     */
    private static final ObjectInputFilter ALLOWED_CLASSES_FILTER = ObjectInputFilter.Config.createFilter(
            String.join(";",
                    "maxdepth=16",
                    "maxrefs=100000",
                    "maxarray=100000",
                    "maxbytes=" + MAX_ENTRY_BYTES,
                    ArrayDeque.class.getName(),
                    LinkedList.class.getName(),
                    PriorityQueue.class.getName(),
                    ConcurrentLinkedQueue.class.getName(),
                    LinkedBlockingQueue.class.getName(),
                    LinkedBlockingDeque.class.getName(),
                    Queue.class.getName(),
                    // Common boxed element types and arrays thereof.
                    "java.lang.*",
                    "java.math.*",
                    "!*" // reject everything else
            )
    );

    /**
     * File backing all no-argument-constructed instances in this working directory. Using a
     * fixed name (rather than a per-instance random {@link DistributedLock} id, as before) is
     * what makes this map "distributed": separate {@code DistributedHashMap} instances -
     * including ones created later, in the same or a different process - agree on where the
     * shared state lives instead of each silently getting its own private, empty file.
     */
    private static final String DEFAULT_DATA_FILE = ".distributed-hash-map.data";

    private RandomAccessFile data;
    private volatile FileChannel channel;
    private final DistributedLock lock;
    // How long a single operation waits to acquire the lock before failing, in milliseconds.
    private final long lockTimeoutMs;
    private final String dataFilePath;
    private volatile int size;
    // Cheap (metadata-only) way to detect that another instance has written to the shared file
    // since we last synced, without paying for a full read+deserialize on every lookup.
    private volatile long lastSyncedFileLength;

    public DistributedHashMap() throws IOException {
        this(DEFAULT_DATA_FILE);
    }

    /**
     * Creates (or attaches to) a distributed map backed by the given file name. Instances
     * constructed with the same name - in this process or another - share the same data.
     *
     * @param dataFilePath path of the backing data file
     */
    public DistributedHashMap(String dataFilePath) throws IOException {
        this(dataFilePath, LockSettings.timeoutMs(LockSettings.LOCK_TIMEOUT, LockSettings.DEFAULT_LOCK_TIMEOUT_MS));
    }

    /**
     * Same as {@link #DistributedHashMap(String)} but with an explicit lock timeout instead of
     * the {@code distributed.lock.timeout} setting (default 5000 ms).
     *
     * @param dataFilePath  path of the backing data file
     * @param lockTimeoutMs how long each operation waits to acquire the lock before failing
     * @throws IllegalArgumentException if {@code lockTimeoutMs} is not positive
     */
    public DistributedHashMap(String dataFilePath, long lockTimeoutMs) throws IOException {
        if (lockTimeoutMs <= 0) {
            throw new IllegalArgumentException("lockTimeoutMs must be positive: " + lockTimeoutMs);
        }
        this.lockTimeoutMs = lockTimeoutMs;
        this.dataFilePath = dataFilePath;
        this.lock = new DistributedLock(deriveLockId(dataFilePath));
        this.data = new RandomAccessFile(this.dataFilePath, "rw");
        this.channel = this.data.getChannel();

        // Initialize or load existing data under the shared file lock so concurrent constructors
        // pointing at the same dataFilePath never race on empty-file initialization. Close the
        // RandomAccessFile handle if initialization fails so callers (especially on Windows)
        // are never left with a leaked open file descriptor.
        boolean initialized = false;
        boolean locked = false;
        try {
            locked = acquireLock();
            if (this.channel.size() == 0) {
                initializeNewFile();
            } else {
                reloadFromDisk();
            }
            initialized = true;
        } finally {
            try {
                if (locked) {
                    lock.unlock();
                }
            } finally {
                if (!initialized) {
                    try {
                        this.data.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    static String deriveLockId(String dataFilePath) throws IOException {
        File f = new File(dataFilePath);
        String canonical = f.getCanonicalPath();
        return UUID.nameUUIDFromBytes(canonical.getBytes(StandardCharsets.UTF_8)).toString();
    }

    String lockId() {
        return this.lock.id();
    }

    private void initializeNewFile() throws IOException {
        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
        header.putInt(0);  // Initial size
        header.putInt(VERSION);  // Version
        header.flip();
        channel.write(header, 0);
        this.size = 0;
        this.lastSyncedFileLength = channel.size();
    }

    /**
     * Replaces the in-memory contents with the current contents of the backing file. Must be
     * called while holding {@link #lock}.
     * <p>
     * {@link #get(Object)} reads without the lock, so the file is read into a separate map first
     * and then merged in: keys still in the file never disappear from memory, even for a moment.
     * Clearing first let a concurrent {@code get} see {@code null} for a key that was never removed.
     */
    @SuppressWarnings("unchecked")
    private void reloadFromDisk() throws IOException {
        Map<String, Queue<T>> loaded = new java.util.HashMap<>();

        long fileSize = channel.size();
        if (fileSize < HEADER_SIZE) {
            throw new IOException("Corrupted data file: truncated header (" + fileSize + " bytes)");
        }

        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
        readFully(channel, header, 0);
        header.flip();

        int entryCount = header.getInt();
        int version = header.getInt();

        if (version != VERSION) {
            throw new IOException("Incompatible data file version: " + version);
        }
        if (entryCount < 0 || entryCount > MAX_ENTRIES) {
            throw new IOException("Corrupted data file: invalid entry count " + entryCount);
        }
        this.size = entryCount;

        // Read all entries with strict bounds checks prior to allocation
        long position = HEADER_SIZE;
        for (int i = 0; i < entryCount; i++) {
            if (position + 8L > fileSize) {
                throw new IOException("Corrupted data file: entry header exceeds file size at offset " + position);
            }
            ByteBuffer entryHeader = ByteBuffer.allocate(8); // key length + value length
            readFully(channel, entryHeader, position);
            entryHeader.flip();

            int keyLength = entryHeader.getInt();
            int valueLength = entryHeader.getInt();
            if (keyLength < 0 || valueLength < 0
                    || keyLength > MAX_ENTRY_BYTES || valueLength > MAX_ENTRY_BYTES
                    || position + 8L + keyLength + valueLength > fileSize) {
                throw new IOException("Corrupted data file: invalid entry lengths at offset " + position);
            }

            ByteBuffer keyBuffer = ByteBuffer.allocate(keyLength);
            readFully(channel, keyBuffer, position + 8L);
            String key = new String(keyBuffer.array(), StandardCharsets.UTF_8);

            ByteBuffer valueBuffer = ByteBuffer.allocate(valueLength);
            readFully(channel, valueBuffer, position + 8L + keyLength);

            try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(valueBuffer.array()))) {
                ois.setObjectInputFilter(ALLOWED_CLASSES_FILTER);
                Queue<T> value = (Queue<T>) ois.readObject();
                loaded.put(key, value);
            } catch (ClassNotFoundException e) {
                logger.log(Level.SEVERE, "Failed to deserialize value", e);
            } catch (InvalidClassException e) {
                logger.log(Level.SEVERE, "Rejected disallowed class while deserializing value from " + dataFilePath, e);
            }

            position += 8L + keyLength + valueLength;
        }

        super.putAll(loaded);
        for (String key : super.keySet()) {
            if (!loaded.containsKey(key)) {
                super.remove(key);
            }
        }

        this.lastSyncedFileLength = fileSize;
    }

    private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        while (buf.hasRemaining()) {
            int n = ch.read(buf, pos);
            if (n < 0) {
                throw new EOFException("Unexpected end of data file at offset " + pos);
            }
            pos += n;
        }
    }

    private static void writeFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        while (buf.hasRemaining()) {
            pos += ch.write(buf, pos);
        }
    }

    @Override
    public Queue<T> put(String key, Queue<T> value) {
        if (key == null || value == null) {
            // Preserve ConcurrentHashMap's contract (throws NullPointerException) instead of
            // masking it as a lock-acquisition failure.
            return super.put(key, value);
        }

        boolean locked = acquireLock();
        try {
            // Pick up entries written by other instances before appending ours, so the
            // header's entry count and the append position stay correct.
            reloadFromDisk();

            Queue<T> previous = super.put(key, value);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
                oos.writeObject(value);
            }
            byte[] serializedValue = baos.toByteArray();
            // UTF-8, as reloadFromDisk and rewriteFile use: with the platform charset a key such as
            // "café" came back as "caf\uFFFD" on Windows and was dropped from the map.
            byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);

            // Append at the real end of the file rather than a position derived from a
            // possibly-stale in-memory entry count.
            long position = channel.size();

            ByteBuffer entryHeader = ByteBuffer.allocate(8);
            entryHeader.putInt(keyBytes.length);
            entryHeader.putInt(serializedValue.length);
            entryHeader.flip();
            channel.write(entryHeader, position);

            channel.write(ByteBuffer.wrap(keyBytes), position + 8);
            channel.write(ByteBuffer.wrap(serializedValue), position + 8 + keyBytes.length);

            ByteBuffer header = ByteBuffer.allocate(4);
            header.putInt(++size);
            header.flip();
            channel.write(header, 0);
            this.lastSyncedFileLength = channel.size();

            return previous;
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to write to data file", e);
            throw new RuntimeException("Failed to persist data", e);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    @Override
    public Queue<T> get(Object key) {
        try {
            if (channel.size() == lastSyncedFileLength) {
                return super.get(key);
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Failed to inspect data file size", e);
            return super.get(key);
        }

        boolean locked = acquireLock();
        try {
            reloadFromDisk();
            return super.get(key);
        } catch (IOException e) {
            logger.log(Level.WARNING, "Failed to reload distributed map from disk", e);
            return null;
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    @Override
    public Queue<T> remove(Object key) {
        boolean locked = acquireLock();
        try {
            reloadFromDisk();
            Queue<T> removed = super.remove(key);
            if (removed != null) {
                // Rewrite the entire file without the removed entry
                rewriteFile();
            }
            return removed;
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to update data file", e);
            throw new RuntimeException("Failed to update data file", e);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    /**
     * Acquires {@link #lock}, translating both a timeout and a failed attempt into the same
     * unchecked exception so callers can treat "didn't get the lock" uniformly - the return
     * value must still be checked before {@code finally}-block unlocking, since unconditionally
     * unlocking a lock this thread never acquired throws {@link IllegalMonitorStateException}.
     */
    private boolean acquireLock() {
        try {
            if (!lock.tryLock(lockTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("Failed to acquire lock");
            }
            return true;
        } catch (org.tinystruct.ApplicationException e) {
            throw new RuntimeException("Failed to acquire lock", e);
        }
    }

    private void rewriteFile() throws IOException {
        Path dataPath = new File(dataFilePath).toPath().toAbsolutePath().normalize();
        Path parentDir = dataPath.getParent() != null ? dataPath.getParent() : Path.of(".").toAbsolutePath().normalize();
        Path tempPath = Files.createTempFile(parentDir, ".dhm-", ".tmp");
        try {
            int entryCount;
            long totalSize;
            try (RandomAccessFile tempRaf = new RandomAccessFile(tempPath.toFile(), "rw");
                 FileChannel tempChannel = tempRaf.getChannel()) {

                int written = 0;
                long position = HEADER_SIZE;
                for (Map.Entry<String, Queue<T>> entry : this.entrySet()) {
                    byte[] keyBytes = entry.getKey().getBytes(StandardCharsets.UTF_8);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
                        oos.writeObject(entry.getValue());
                    }
                    byte[] valueBytes = baos.toByteArray();

                    ByteBuffer entryHeader = ByteBuffer.allocate(8);
                    entryHeader.putInt(keyBytes.length);
                    entryHeader.putInt(valueBytes.length);
                    entryHeader.flip();
                    writeFully(tempChannel, entryHeader, position);
                    writeFully(tempChannel, ByteBuffer.wrap(keyBytes), position + 8L);
                    writeFully(tempChannel, ByteBuffer.wrap(valueBytes), position + 8L + keyBytes.length);

                    position += 8L + keyBytes.length + valueBytes.length;
                    written++;
                }

                ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
                header.putInt(written);
                header.putInt(VERSION);
                header.flip();
                writeFully(tempChannel, header, 0);
                entryCount = written;
                totalSize = position;

                // Copy compacted content back into the active channel and truncate in place while
                // holding the lock. Keeping the same underlying file open ensures other instances
                // sharing dataFilePath (on both Windows and POSIX) remain attached to the live file.
                long copied = 0;
                this.channel.position(0);
                while (copied < totalSize) {
                    long n = tempChannel.transferTo(copied, totalSize - copied, this.channel);
                    if (n <= 0) {
                        break;
                    }
                    copied += n;
                }
                if (copied < totalSize) {
                    ByteBuffer copyBuf = ByteBuffer.allocate((int) Math.min(65536, totalSize - copied));
                    while (copied < totalSize) {
                        copyBuf.clear();
                        int r = tempChannel.read(copyBuf, copied);
                        if (r < 0) break;
                        copyBuf.flip();
                        writeFully(this.channel, copyBuf, copied);
                        copied += r;
                    }
                }
                this.channel.truncate(totalSize);
            }

            size = entryCount;
            this.lastSyncedFileLength = this.channel.size();
        } finally {
            Files.deleteIfExists(tempPath);
        }
    }

    @Override
    public void clear() {
        boolean locked = acquireLock();
        try {
            super.clear();
            // Truncate file and reinitialize
            channel.truncate(0);
            initializeNewFile();
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to reset data file", e);
            throw new RuntimeException("Failed to reset data file", e);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    @Override
    public void close() throws Exception {
        try {
            if (data != null) {
                data.close();
            }
            // Delete the data file
            new File(dataFilePath).delete();
        } catch (Exception e) {
            logger.log(Level.SEVERE, "Error during cleanup", e);
            throw e;
        }
    }
}
