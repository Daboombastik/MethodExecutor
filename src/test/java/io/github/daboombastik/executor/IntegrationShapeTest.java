package io.github.daboombastik.executor;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that independent libraries plug into {@link MethodExecutor#around} with a one-line
 * lambda and no shared types. The stubs below mimic the planned public API of the separate
 * {@code retry} and {@code cache} libraries: they know nothing about this one.
 */
class IntegrationShapeTest {

    /** Shape of the future retry library: {@code retry.call(Callable)}. */
    static final class StubRetry {
        private final int attempts;

        StubRetry(int attempts) {
            this.attempts = attempts;
        }

        <T> T call(Callable<T> action) throws Exception {
            for (int i = 1; ; i++) {
                try {
                    return action.call();
                } catch (Exception e) {
                    if (i >= attempts) {
                        throw e;
                    }
                }
            }
        }
    }

    /** Shape of the future cache library: {@code cache.get(key, loader)}, loader may throw. */
    static final class StubCache<K, V> {
        @FunctionalInterface
        interface Loader<K, V> {
            V load(K key) throws Exception;
        }

        private final Map<K, V> entries = new HashMap<>();

        V get(K key, Loader<? super K, ? extends V> loader) throws Exception {
            V value = entries.get(key);
            if (value == null) {
                value = loader.load(key);
                entries.put(key, value);
            }
            return value;
        }
    }

    @Test
    void retryLibraryPlugsInWithOneLambda() {
        AtomicInteger calls = new AtomicInteger();
        StubRetry retry = new StubRetry(3);

        var executor = MethodExecutor.of((String id) -> {
                    if (calls.incrementAndGet() < 3) {
                        throw new IOException("connection reset");
                    }
                    return "user " + id;
                })
                .around((inner, id) -> retry.call(() -> inner.apply(id)));

        assertEquals("user 42", executor.execute("42"));
        assertEquals(3, calls.get());
    }

    @Test
    void cacheLibraryPlugsInWithOneLambda() {
        AtomicInteger calls = new AtomicInteger();
        StubCache<String, String> cache = new StubCache<>();

        var executor = MethodExecutor.of((String id) -> "user " + id + " #" + calls.incrementAndGet())
                .around((inner, id) -> cache.get(id, inner::apply));

        assertEquals("user 42 #1", executor.execute("42"));
        assertEquals("user 42 #1", executor.execute("42"));
        assertEquals(1, calls.get());
    }

    @Test
    void bothComposeAndCacheHitSkipsRetry() {
        AtomicInteger calls = new AtomicInteger();
        StubRetry retry = new StubRetry(3);
        StubCache<String, String> cache = new StubCache<>();

        var executor = MethodExecutor.of((String id) -> {
                    if (calls.incrementAndGet() < 2) {
                        throw new IOException("connection reset");
                    }
                    return "user " + id;
                })
                .around((inner, id) -> retry.call(() -> inner.apply(id)))
                .around((inner, id) -> cache.get(id, inner::apply));

        assertEquals("user 42", executor.execute("42"));
        assertEquals("user 42", executor.execute("42"));
        assertEquals(2, calls.get()); // 1 failure + 1 success; second call is a cache hit
    }
}
