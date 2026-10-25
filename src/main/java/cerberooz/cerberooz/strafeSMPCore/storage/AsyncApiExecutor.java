package cerberooz.cerberooz.strafeSMPCore.storage;

import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Bounds outstanding requests and keeps transport startup and cleanup off server threads. */
final class AsyncApiExecutor implements Executor {
    private final ThreadPoolExecutor workers;
    private final Semaphore capacity = new Semaphore(64);
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final String name;

    AsyncApiExecutor(String name) {
        this.name = name;
        workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256), task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    <T> CompletableFuture<T> submit(Supplier<CompletableFuture<T>> operation) {
        if (closed.get() || !capacity.tryAcquire())
            return CompletableFuture.failedFuture(new RejectedExecutionException("API request capacity unavailable"));
        CompletableFuture<T> result = new CompletableFuture<>();
        AtomicReference<CompletableFuture<T>> transport = new AtomicReference<>();
        pending.add(result);
        result.whenComplete((value, error) -> {
            pending.remove(result);
            capacity.release();
            if (result.isCancelled()) cancelAsync(transport.get());
        });
        try {
            execute(() -> {
                if (result.isDone()) return;
                try {
                    CompletableFuture<T> source = operation.get();
                    transport.set(source);
                    if (result.isCancelled()) source.cancel(true);
                    source.whenComplete((value, error) -> {
                        if (error == null) result.complete(value);
                        else result.completeExceptionally(error);
                    });
                } catch (Throwable error) { result.completeExceptionally(error); }
            });
        } catch (RejectedExecutionException error) { result.completeExceptionally(error); }
        return result;
    }

    @Override public void execute(Runnable task) {
        if (closed.get()) throw new RejectedExecutionException("API client is closed");
        workers.execute(task);
    }

    private void cancelAsync(CompletableFuture<?> source) {
        if (source == null) return;
        try { execute(() -> source.cancel(true)); }
        catch (RejectedExecutionException ignored) { /* Closing the client aborts its transports. */ }
    }

    void close(Runnable closeTransport) {
        if (!closed.compareAndSet(false, true)) return;
        Thread cleanup = new Thread(() -> {
            try {
                pending.forEach(future -> future.cancel(true));
                closeTransport.run();
            } finally { workers.shutdownNow(); }
        }, name + "-Close");
        cleanup.setDaemon(true);
        cleanup.start();
    }
}
