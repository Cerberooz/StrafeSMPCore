package cerberooz.cerberooz.strafeSMPCore.storage;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded write-ahead journal for accepted vote events awaiting database persistence. */
public final class VoteEventJournal implements AutoCloseable {
    private static final long COMPACT_AFTER_BYTES = 1_048_576L;
    private static final long MAX_ACK_RECORD_BYTES = 40L;
    private static final int STATE_FILE_BYTES = 512;
    private static final long WARNING_INTERVAL_MILLIS = 60_000L;
    private static final int EXECUTOR_QUEUE_CAPACITY = 256;
    private static final System.Logger LOGGER = System.getLogger(VoteEventJournal.class.getName());

    private final Path path;
    private final Path statePath;
    private final int maxPendingEvents;
    private final long maxPendingBytes;
    private final long maxFileBytes;
    private final long reservedFreeSpaceBytes;
    private final int warningPercent;
    private final ThreadPoolExecutor executor;
    private final ThreadPoolExecutor stateExecutor;
    private final AtomicLong lastCapacityWarningAt = new AtomicLong();
    private final java.util.concurrent.atomic.AtomicBoolean gapWriteScheduled = new java.util.concurrent.atomic.AtomicBoolean();
    private final Object stateLock = new Object();
    // All mutable journal state is accessed only by executor tasks.
    private final Map<UUID, VoteEvent> pendingEvents = new LinkedHashMap<>();
    private boolean loaded;
    private boolean malformedRecords;
    private volatile boolean reconciliationRequired;
    private long fileBytes;
    private long pendingBytes;
    private long acknowledgementRecords;
    private volatile boolean gapMarkerPersisted;
    private volatile long reconciliationSinceMillis;
    private volatile String reconciliationReason = "journal admission failed";

    public VoteEventJournal(Path path, int maxPendingEvents, long maxPendingBytes, long maxFileBytes,
                            long reservedFreeSpaceBytes, int warningPercent) {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        this.statePath = this.path.resolveSibling(this.path.getFileName() + ".state");
        if (maxPendingEvents < 1) throw new IllegalArgumentException("maxPendingEvents must be positive");
        if (maxPendingBytes < 1) throw new IllegalArgumentException("maxPendingBytes must be positive");
        if (maxFileBytes < maxPendingBytes + MAX_ACK_RECORD_BYTES) {
            throw new IllegalArgumentException("maxFileBytes must leave room for an acknowledgment after maxPendingBytes");
        }
        if (reservedFreeSpaceBytes < 0) throw new IllegalArgumentException("reservedFreeSpaceBytes cannot be negative");
        if (warningPercent < 1 || warningPercent > 99) throw new IllegalArgumentException("warningPercent must be between 1 and 99");
        this.maxPendingEvents = maxPendingEvents;
        this.maxPendingBytes = maxPendingBytes;
        this.maxFileBytes = maxFileBytes;
        this.reservedFreeSpaceBytes = reservedFreeSpaceBytes;
        this.warningPercent = warningPercent;
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(EXECUTOR_QUEUE_CAPACITY), task -> {
                Thread thread = new Thread(task, "StrafeSMPCore-VoteJournal");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
        this.stateExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), task -> {
                Thread thread = new Thread(task, "StrafeSMPCore-VoteJournalState");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    }

    public CompletableFuture<Void> append(VoteEvent event) {
        Objects.requireNonNull(event, "event");
        return submit(() -> {
            appendNow(event);
            return null;
        }, true);
    }

    public CompletableFuture<List<VoteEvent>> readAll() {
        return submit(this::readAllNow);
    }

    public CompletableFuture<Void> remove(UUID voteId) {
        Objects.requireNonNull(voteId, "voteId");
        return submit(() -> {
            removeNow(voteId);
            return null;
        });
    }

    private <T> CompletableFuture<T> submit(Callable<T> operation) {
        return submit(operation, false);
    }

    private <T> CompletableFuture<T> submit(Callable<T> operation, boolean markGapOnReject) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable failBeforeRun = markGapOnReject ? () -> fenceAfterRejectedAppend("journal task queue is full, closed, or stopped before append") : null;
        JournalTask<T> task = new JournalTask<>(operation, result, failBeforeRun);
        try {
            executor.execute(task);
        } catch (RejectedExecutionException rejected) {
            task.markFailedBeforeRun();
            result.completeExceptionally(new IllegalStateException(
                "Vote recovery journal is busy or closed; this vote was not accepted for streak tracking", rejected));
        }
        return result;
    }

    private void appendNow(VoteEvent event) {
        try {
            ensureLoaded();
            if (reconciliationRequired) {
                throw capacityFailure("journal requires operator reconciliation; no later streak votes are accepted");
            }
            VoteEvent existing = pendingEvents.get(event.voteId());
            if (existing != null) {
                if (!existing.equals(event)) throw new IOException("Vote UUID conflicts with a different pending event");
                return;
            }
            byte[] encoded = encode(event).getBytes(StandardCharsets.UTF_8);
            if (pendingEvents.size() >= maxPendingEvents || pendingBytes > maxPendingBytes - encoded.length) {
                throw capacityFailure("pending vote event capacity reached");
            }
            ensureAppendRoom(encoded.length + MAX_ACK_RECORD_BYTES);
            ensureReservedFreeSpace(encoded.length + 1L);
            appendRecord(encoded);
            pendingEvents.put(event.voteId(), event);
            pendingBytes += encoded.length;
            updateFileSize();
            warnIfNearCapacity();
        } catch (IOException | RuntimeException error) {
            fenceInMemory(error.getMessage());
            try { recordReconciliationRequired(error.getMessage()); }
            catch (IOException markerError) { error.addSuppressed(markerError); }
            throw new IllegalStateException("Could not durably journal this vote; streak progress was not accepted", error);
        }
    }

    private List<VoteEvent> readAllNow() {
        try {
            ensureLoaded();
            return List.copyOf(pendingEvents.values());
        } catch (IOException error) {
            throw new IllegalStateException("Could not safely read the vote recovery journal; preserve it for recovery", error);
        }
    }

    private void removeNow(UUID voteId) {
        try {
            ensureLoaded();
            VoteEvent event = pendingEvents.get(voteId);
            if (event == null) return;
            byte[] acknowledgement = ("A\t" + voteId + "\n").getBytes(StandardCharsets.UTF_8);
            if (fileBytes + acknowledgement.length + 1L > maxFileBytes && !malformedRecords) compactNow();
            ensureAppendRoom(acknowledgement.length);
            ensureReservedFreeSpace(acknowledgement.length + 1L);
            appendRecord(acknowledgement);
            pendingEvents.remove(voteId);
            pendingBytes = Math.max(0L, pendingBytes - encode(event).getBytes(StandardCharsets.UTF_8).length);
            acknowledgementRecords++;
            updateFileSize();
            if (!malformedRecords && fileBytes >= COMPACT_AFTER_BYTES
                && acknowledgementRecords >= Math.max(64L, pendingEvents.size() / 2L)) {
                compactNow();
            }
        } catch (IOException error) {
            throw new IllegalStateException("Could not safely acknowledge the persisted vote in the recovery journal", error);
        }
    }

    private void ensureLoaded() throws IOException {
        if (loaded) return;
        // A failed partial load is retried from a clean in-memory state, never layered over stale rows.
        pendingEvents.clear();
        pendingBytes = 0L;
        acknowledgementRecords = 0L;
        malformedRecords = false;
        fileBytes = 0L;
        Path parent = path.getParent();
        if (parent != null) Files.createDirectories(parent);
        initializeStateFile();
        if (Files.exists(path)) {
            long size = Files.size(path);
            if (size > maxFileBytes) {
                throw capacityFailure("existing journal exceeds configured max-file-bytes; file preserved, raise the limit and restart");
            }
            fileBytes = size;
            var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(path), decoder))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    try {
                        applyRecord(line);
                    } catch (RuntimeException malformed) {
                        malformedRecords = true;
                        try { recordReconciliationRequired("malformed journal record detected"); }
                        catch (IOException markerError) { malformed.addSuppressed(markerError); }
                        LOGGER.log(System.Logger.Level.ERROR,
                            "Malformed vote journal record detected; automatic compaction is disabled and the original journal is preserved.");
                    }
                    if (pendingEvents.size() > maxPendingEvents || pendingBytes > maxPendingBytes) {
                        throw capacityFailure("existing pending votes exceed configured count/byte capacity; file preserved, raise limits and restart");
                    }
                }
            } catch (CharacterCodingException malformedUtf8) {
                malformedRecords = true;
                try { recordReconciliationRequired("journal contains malformed UTF-8"); }
                catch (IOException markerError) { malformedUtf8.addSuppressed(markerError); }
                throw new IOException("Vote recovery journal is not valid UTF-8; preserve the file for manual recovery", malformedUtf8);
            }
        }
        loaded = true;
        warnIfNearCapacity();
    }

    private void applyRecord(String line) {
        String[] parts = line.split("\\t", -1);
        if (parts.length == 2 && parts[0].equals("A")) {
            VoteEvent removed = pendingEvents.remove(UUID.fromString(parts[1]));
            if (removed != null) pendingBytes = Math.max(0L, pendingBytes - encode(removed).getBytes(StandardCharsets.UTF_8).length);
            acknowledgementRecords++;
            return;
        }
        // Read the original three-field format as well as the tagged event records.
        int offset;
        if (parts.length == 4 && parts[0].equals("V")) offset = 1;
        else if (parts.length == 3) offset = 0;
        else throw new IllegalArgumentException("Invalid vote journal record");
        VoteEvent event = new VoteEvent(UUID.fromString(parts[offset]), UUID.fromString(parts[offset + 1]), LocalDate.parse(parts[offset + 2]));
        VoteEvent previous = pendingEvents.get(event.voteId());
        if (previous != null && !previous.equals(event)) throw new IllegalArgumentException("Conflicting vote journal event UUID");
        if (previous == null) {
            pendingEvents.put(event.voteId(), event);
            pendingBytes += encode(event).getBytes(StandardCharsets.UTF_8).length;
        }
    }

    private void ensureAppendRoom(long recordBytes) throws IOException {
        if (fileBytes + recordBytes + 1L > maxFileBytes && !malformedRecords) compactNow();
        if (fileBytes + recordBytes + 1L > maxFileBytes) {
            throw capacityFailure("journal file capacity reached; no vote was accepted for streak tracking");
        }
    }

    private void appendRecord(byte[] bytes) throws IOException {
        Path parent = path.getParent();
        if (parent != null) Files.createDirectories(parent);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = channel.size();
            channel.position(size);
            if (size > 0) {
                ByteBuffer last = ByteBuffer.allocate(1);
                channel.position(size - 1);
                if (channel.read(last) == 1 && last.array()[0] != '\n') {
                    channel.position(size);
                    writeFully(channel, new byte[]{'\n'});
                }
            }
            channel.position(channel.size());
            writeFully(channel, bytes);
            channel.force(true);
        }
    }

    private void initializeStateFile() throws IOException {
        synchronized (stateLock) {
            Path parent = statePath.getParent();
            if (parent != null) Files.createDirectories(parent);
            if (!Files.exists(statePath)) {
                ensureReservedFreeSpace(STATE_FILE_BYTES);
                byte[] clear = new byte[STATE_FILE_BYTES];
                byte[] header = "CLEAR\n".getBytes(StandardCharsets.UTF_8);
                System.arraycopy(header, 0, clear, 0, header.length);
                try (FileChannel channel = FileChannel.open(statePath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    writeFully(channel, clear);
                    channel.force(true);
                } catch (java.nio.file.FileAlreadyExistsException alreadyCreated) {
                    // Another admission path initialized the fixed-size state file.
                }
            }
            if (Files.size(statePath) != STATE_FILE_BYTES) {
                throw new IOException("Vote journal state file has an unexpected size; preserve it for manual recovery");
            }
            byte[] state = Files.readAllBytes(statePath);
            String contents = new String(state, StandardCharsets.UTF_8).replace("\0", "");
            if (contents.startsWith("GAP\t")) {
                reconciliationRequired = true;
                gapMarkerPersisted = true;
                String[] fields = contents.split("\n", 2)[0].split("\t", 3);
                if (fields.length >= 2) {
                    try { reconciliationSinceMillis = Long.parseLong(fields[1]); }
                    catch (NumberFormatException ignored) { reconciliationSinceMillis = 0L; }
                }
                if (fields.length >= 3) reconciliationReason = fields[2];
            } else if (!contents.startsWith("CLEAR\n")) {
                fenceInMemory("corrupt journal state file");
            }
        }
    }

    private void fenceAfterRejectedAppend(String reason) {
        fenceInMemory(reason);
        if (!gapWriteScheduled.compareAndSet(false, true)) return;
        try {
            stateExecutor.execute(() -> {
                IOException lastFailure = null;
                for (int attempt = 0; attempt < 5 && !gapMarkerPersisted; attempt++) {
                    try {
                        recordReconciliationRequired(reason);
                        lastFailure = null;
                        break;
                    } catch (IOException failure) {
                        lastFailure = failure;
                        try { Thread.sleep(100L * (attempt + 1)); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                gapWriteScheduled.set(false);
                if (lastFailure != null) {
                    LOGGER.log(System.Logger.Level.ERROR,
                        "Vote journal could not persist its reconciliation fence; admission remains closed for this process.", lastFailure);
                }
            });
        } catch (RejectedExecutionException rejected) {
            gapWriteScheduled.set(false);
            LOGGER.log(System.Logger.Level.ERROR,
                "Vote journal state writer is unavailable; admission remains closed for this process, but its reconciliation fence could not be persisted.", rejected);
        }
    }

    private void recordReconciliationRequired(String reason) throws IOException {
        synchronized (stateLock) {
            if (!Files.exists(statePath)) initializeStateFile();
            fenceInMemory(reason);
            if (gapMarkerPersisted) return;
            String safeReason = reconciliationReason == null ? "journal admission failed" : reconciliationReason.replaceAll("[\\r\\n\\t]", " ");
            if (safeReason.length() > 180) safeReason = safeReason.substring(0, 180);
            byte[] clear = new byte[STATE_FILE_BYTES];
            byte[] contents = ("GAP\t" + reconciliationSinceMillis + "\t" + safeReason + "\n").getBytes(StandardCharsets.UTF_8);
            if (contents.length > clear.length) throw new IOException("Vote journal gap marker exceeded its fixed capacity");
            System.arraycopy(contents, 0, clear, 0, contents.length);
            try (FileChannel channel = FileChannel.open(statePath, StandardOpenOption.WRITE)) {
                channel.position(0L);
                writeFully(channel, clear);
                channel.force(true);
                gapMarkerPersisted = true;
            }
        }
    }

    private void fenceInMemory(String reason) {
        if (reconciliationRequired) return;
        synchronized (stateLock) {
            if (reconciliationRequired) return;
            reconciliationSinceMillis = System.currentTimeMillis();
            reconciliationReason = reason == null ? "journal admission failed" : reason;
            reconciliationRequired = true;
        }
    }

    private void compactNow() throws IOException {
        if (malformedRecords) return;
        ensureReservedFreeSpace(pendingBytes + 1L);
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (VoteEvent event : pendingEvents.values()) writeFully(channel, encode(event).getBytes(StandardCharsets.UTF_8));
            channel.force(true);
        }
        try {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        }
        fileBytes = Files.size(path);
        acknowledgementRecords = 0;
    }

    private void ensureReservedFreeSpace(long additionalBytes) throws IOException {
        Path parent = path.getParent();
        if (parent == null) parent = Path.of(".").toAbsolutePath().normalize();
        Files.createDirectories(parent);
        FileStore store = Files.getFileStore(parent);
        long usable = store.getUsableSpace();
        if (additionalBytes < 0 || usable < reservedFreeSpaceBytes || usable - reservedFreeSpaceBytes < additionalBytes) {
            throw capacityFailure("filesystem free-space reserve would be breached; no vote was accepted for streak tracking");
        }
    }

    private void updateFileSize() throws IOException {
        fileBytes = Files.exists(path) ? Files.size(path) : 0L;
    }

    private IOException capacityFailure(String reason) {
        return new JournalCapacityException(reason + " (pending=" + pendingEvents.size() + "/" + maxPendingEvents
            + " events, " + pendingBytes + "/" + maxPendingBytes + " bytes; file=" + fileBytes + "/" + maxFileBytes + " bytes)");
    }

    private void warnIfNearCapacity() {
        boolean nearCount = pendingEvents.size() * 100L >= (long) maxPendingEvents * warningPercent;
        boolean nearBytes = pendingBytes >= maxPendingBytes * (warningPercent / 100.0);
        boolean nearFile = fileBytes >= maxFileBytes * (warningPercent / 100.0);
        if (!nearCount && !nearBytes && !nearFile) return;
        long now = System.currentTimeMillis();
        long previous = lastCapacityWarningAt.get();
        if (now - previous < WARNING_INTERVAL_MILLIS || !lastCapacityWarningAt.compareAndSet(previous, now)) return;
        LOGGER.log(System.Logger.Level.WARNING, "Vote recovery journal is approaching its configured capacity (pending="
            + pendingEvents.size() + "/" + maxPendingEvents + " events, " + pendingBytes + "/" + maxPendingBytes
            + " bytes; file=" + fileBytes + "/" + maxFileBytes + " bytes). Review VotingPlugin data and capacity settings.");
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static String encode(VoteEvent event) {
        return "V\t" + event.voteId() + "\t" + event.playerId() + "\t" + event.voteDate() + "\n";
    }

    @Override
    public void close() {
        executor.shutdown();
        boolean mainStopped = false;
        try {
            mainStopped = executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!mainStopped) {
            for (Runnable queued : executor.shutdownNow()) {
                if (queued instanceof JournalTask<?> task) {
                    task.fail(new IllegalStateException("Vote journal closed before queued work completed"));
                }
            }
        }
        stateExecutor.shutdown();
        try {
            if (!stateExecutor.awaitTermination(5, TimeUnit.SECONDS)) stateExecutor.shutdownNow();
        } catch (InterruptedException interrupted) {
            stateExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static final class JournalTask<T> implements Runnable {
        private final Callable<T> operation;
        private final CompletableFuture<T> result;
        private final Runnable failBeforeRun;

        private JournalTask(Callable<T> operation, CompletableFuture<T> result, Runnable failBeforeRun) {
            this.operation = operation;
            this.result = result;
            this.failBeforeRun = failBeforeRun;
        }

        @Override
        public void run() {
            if (result.isDone()) return;
            try {
                result.complete(operation.call());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }

        private void fail(Throwable failure) {
            markFailedBeforeRun();
            result.completeExceptionally(failure);
        }

        private void markFailedBeforeRun() {
            if (failBeforeRun != null) failBeforeRun.run();
        }
    }

    public static final class JournalCapacityException extends IOException {
        private JournalCapacityException(String message) {
            super(message);
        }
    }

    public record VoteEvent(UUID voteId, UUID playerId, LocalDate voteDate) {
        public VoteEvent {
            Objects.requireNonNull(voteId, "voteId");
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(voteDate, "voteDate");
        }
    }
}
