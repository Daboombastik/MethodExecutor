package io.github.daboombastik.executor;

import io.github.daboombastik.executor.MethodExecutor.AroundFunction;
import io.github.daboombastik.executor.MethodExecutor.ThrowingFunction;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class MethodExecutorTest {

    private static final ThrowingFunction<StringBuilder, StringBuilder> APPEND_STRING = sb -> sb.append("string");

    private static final AroundFunction<StringBuilder, StringBuilder> WR_AP =
            (inner, sb) -> inner.apply(sb.append("wr_")).append("_ap");

    private static String run(MethodExecutor<StringBuilder, StringBuilder> executor) {
        return executor.execute(new StringBuilder()).toString();
    }

    private static String load(String path) throws IOException {
        throw new IOException("cannot read " + path);
    }

    /** A checked low-level exception, standing in for e.g. SQLException. */
    static final class StorageException extends Exception {
        StorageException() {
            this("storage failure");
        }

        StorageException(String message) {
            super(message);
        }
    }

    /** A checked domain exception, to show onErrorMap can produce one. */
    static final class RepositoryException extends Exception {
        RepositoryException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ------------------------------------------------------------ ordering (Habr article examples)

    @Test
    void outerBeforeRunsFirstOuterAfterRunsLast() {
        var executor = MethodExecutor.of(APPEND_STRING)
                .before(sb -> sb.append("pre_"))
                .around(WR_AP)
                .before(sb -> sb.append("pre2_"))
                .after(sb -> sb.append("_post"));

        assertEquals("pre2_wr_pre_string_ap_post", run(executor));
    }

    @Test
    void afterAddedBeforeAroundRunsInsideIt() {
        var executor = MethodExecutor.of(APPEND_STRING)
                .before(sb -> sb.append("pre_"))
                .after(sb -> sb.append("_post"))
                .around(WR_AP)
                .before(sb -> sb.append("pre2_"));

        assertEquals("pre2_wr_pre_string_post_ap", run(executor));
    }

    @Test
    void interceptorsRunInInsertionOrderWithinALayer() {
        var executor = MethodExecutor.of(APPEND_STRING)
                .before(sb -> sb.append("1"))
                .before(sb -> sb.append("2"))
                .after(sb -> sb.append("3"))
                .after(sb -> sb.append("4"));

        assertEquals("12string34", run(executor));
    }

    // ------------------------------------------------------------ factories

    @Test
    void ofAcceptsImplicitlyTypedLambda() {
        MethodExecutor<Object, String> executor = MethodExecutor.of(o -> "got " + o);

        assertEquals("got 1", executor.execute(1));
    }

    @Test
    void ofAcceptsPlainFunctionViaMethodReference() {
        Function<String, Integer> length = String::length;

        assertEquals(3, MethodExecutor.of(length::apply).execute("abc"));
    }

    @Test
    void ofVoidRunsMethodAndReturnsNull() {
        List<String> log = new ArrayList<>();
        AtomicReference<Object> afterValue = new AtomicReference<>("not called");

        var executor = MethodExecutor.<String>ofVoid(s -> log.add("method:" + s))
                .before(s -> log.add("before:" + s))
                .after(afterValue::set);

        assertNull(executor.execute("x"));
        assertEquals(List.of("before:x", "method:x"), log);
        assertNull(afterValue.get());
    }

    @Test
    void nullArgumentsAreRejected() {
        var base = MethodExecutor.of(APPEND_STRING);

        assertThrows(NullPointerException.class, () -> MethodExecutor.of(null));
        assertThrows(NullPointerException.class, () -> MethodExecutor.ofVoid(null));
        assertThrows(NullPointerException.class, () -> base.before(null));
        assertThrows(NullPointerException.class, () -> base.after(null));
        assertThrows(NullPointerException.class, () -> base.around(null));
        assertThrows(NullPointerException.class, () -> base.onError(null));
        assertThrows(NullPointerException.class, () -> base.onErrorReturn(null, (r, e) -> r));
        assertThrows(NullPointerException.class, () -> base.onErrorReturn(Exception.class, null));
        assertThrows(NullPointerException.class, () -> base.onErrorMap(null, (r, e) -> e));
        assertThrows(NullPointerException.class, () -> base.onErrorMap(Exception.class, null));
    }

    // ------------------------------------------------------------ immutability & around

    @Test
    void configurationMethodsDoNotMutateOriginal() {
        var base = MethodExecutor.of(APPEND_STRING);

        base.before(sb -> sb.append("x"));
        base.after(sb -> sb.append("y"));
        base.onError(t -> {});
        base.around(WR_AP);
        base.onErrorReturn(Exception.class, (arg, e) -> null);
        base.onErrorMap(Exception.class, (arg, e) -> e);

        assertEquals("string", run(base));
    }

    @Test
    void sameBaseCanBeReusedForDifferentChains() {
        var base = MethodExecutor.of(APPEND_STRING).before(sb -> sb.append("pre_"));
        var a = base.after(sb -> sb.append("_a"));
        var b = base.after(sb -> sb.append("_b"));

        assertEquals("pre_string_a", run(a));
        assertEquals("pre_string_b", run(b));
    }

    @Test
    void lastAroundIsOutermost() {
        var executor = MethodExecutor.of(APPEND_STRING)
                .around((inner, sb) -> inner.apply(sb.append("[1")).append("1]"))
                .around((inner, sb) -> inner.apply(sb.append("[2")).append("2]"));

        assertEquals("[2[1string1]2]", run(executor));
    }

    @Test
    void aroundCanShortCircuit() {
        AtomicInteger calls = new AtomicInteger();
        var executor = MethodExecutor.of((StringBuilder sb) -> {
                    calls.incrementAndGet();
                    return sb.append("string");
                })
                .around((inner, sb) -> new StringBuilder("cached"));

        assertEquals("cached", run(executor));
        assertEquals(0, calls.get());
    }

    @Test
    void aroundCanCallInnerSeveralTimes() {
        AtomicInteger calls = new AtomicInteger();
        var executor = MethodExecutor.of((Integer i) -> i + calls.incrementAndGet())
                .around((inner, i) -> inner.apply(i) + inner.apply(i));

        assertEquals((10 + 1) + (10 + 2), executor.execute(10));
    }

    @Test
    void aroundCanReplaceArgumentAndResult() {
        var executor = MethodExecutor.of((String s) -> s.length())
                .around((inner, s) -> inner.apply(s.trim()) * 100);

        assertEquals(300, executor.execute("  abc  "));
    }

    // ------------------------------------------------------------ checked exceptions

    @Test
    void methodWithThrowsClauseCanBeUsedDirectly() {
        var executor = MethodExecutor.of(MethodExecutorTest::load);

        IOException thrown = assertThrows(IOException.class, () -> executor.execute("a.txt"));
        assertEquals("cannot read a.txt", thrown.getMessage());
    }

    @Test
    void checkedExceptionPropagatesAsSameInstanceAndReachesOnError() {
        IOException io = new IOException("io");
        List<Throwable> seen = new ArrayList<>();
        var executor = MethodExecutor.<String, String>of(s -> { throw io; })
                .onError(seen::add);

        assertSame(io, assertThrows(IOException.class, () -> executor.execute("x")));
        assertEquals(List.of(io), seen);
    }

    @Test
    void aroundCanCallThrowingInnerWithoutTryCatch() {
        var executor = MethodExecutor.of(MethodExecutorTest::load)
                .around((inner, path) -> inner.apply(path.toUpperCase()))
                .onErrorReturn(IOException.class, (path, e) -> e.getMessage());

        assertEquals("cannot read A.TXT", executor.execute("a.txt"));
    }

    @Test
    void ofVoidAcceptsThrowingMethod() {
        var executor = MethodExecutor.<String>ofVoid(s -> { throw new IOException("void " + s); });

        assertEquals("void x", assertThrows(IOException.class, () -> executor.execute("x")).getMessage());
    }

    // ------------------------------------------------------------ onError

    @Test
    void onErrorReceivesExceptionSkipsAfterAndRethrowsSameInstance() {
        IllegalStateException boom = new IllegalStateException("boom");
        List<Throwable> seen = new ArrayList<>();
        AtomicInteger afterCalls = new AtomicInteger();

        var executor = MethodExecutor.<String, String>of(s -> { throw boom; })
                .after(r -> afterCalls.incrementAndGet())
                .onError(seen::add)
                .onError(seen::add);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> executor.execute("x"));
        assertSame(boom, thrown);
        assertEquals(List.of(boom, boom), seen);
        assertEquals(0, afterCalls.get());
    }

    @Test
    void onErrorIsCalledWhenBeforeOrAfterThrows() {
        List<Throwable> seen = new ArrayList<>();
        var failingBefore = MethodExecutor.of((String s) -> s)
                .before(s -> { throw new IllegalArgumentException("bad request"); })
                .onError(seen::add);
        var failingAfter = MethodExecutor.of((String s) -> s)
                .after(s -> { throw new IllegalStateException("bad response"); })
                .onError(seen::add);

        assertThrows(IllegalArgumentException.class, () -> failingBefore.execute("x"));
        assertThrows(IllegalStateException.class, () -> failingAfter.execute("x"));
        assertEquals(2, seen.size());
    }

    @Test
    void failingOnErrorListenerIsAddedAsSuppressed() {
        IllegalStateException boom = new IllegalStateException("boom");
        RuntimeException listenerFailure = new RuntimeException("listener");
        AtomicInteger secondListener = new AtomicInteger();

        var executor = MethodExecutor.<String, String>of(s -> { throw boom; })
                .onError(t -> { throw listenerFailure; })
                .onError(t -> secondListener.incrementAndGet());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> executor.execute("x"));
        assertSame(boom, thrown);
        assertArrayEquals(new Throwable[]{listenerFailure}, thrown.getSuppressed());
        assertEquals(1, secondListener.get());
    }

    @Test
    void onErrorBeforeRecoverySeesExceptionOnErrorAfterDoesNot() {
        List<Throwable> inner = new ArrayList<>();
        List<Throwable> outer = new ArrayList<>();

        var executor = MethodExecutor.<String, String>of(s -> { throw new IllegalStateException(); })
                .onError(inner::add)
                .onErrorReturn(IllegalStateException.class, (arg, e) -> "fallback")
                .onError(outer::add);

        assertEquals("fallback", executor.execute("x"));
        assertEquals(1, inner.size());
        assertTrue(outer.isEmpty());
    }

    // ------------------------------------------------------------ onErrorReturn

    @Test
    void onErrorReturnRecoversWithFallback() {
        var executor = MethodExecutor.of(APPEND_STRING)
                .onErrorReturn(NullPointerException.class, (arg, e) -> new StringBuilder("empty"));

        assertEquals("empty", executor.execute(null).toString());
        assertEquals("string", run(executor));
    }

    @Test
    void onErrorReturnRecoversFromCheckedException() {
        var executor = MethodExecutor.of(MethodExecutorTest::load)
                .onErrorReturn(IOException.class, (path, e) -> "default for " + path);

        assertEquals("default for a.txt", executor.execute("a.txt"));
    }

    @Test
    void onErrorReturnLetsOtherExceptionTypesThrough() {
        IllegalStateException boom = new IllegalStateException();
        var executor = MethodExecutor.<String, String>of(s -> { throw boom; })
                .onErrorReturn(NullPointerException.class, (arg, e) -> "fallback");

        assertSame(boom, assertThrows(IllegalStateException.class, () -> executor.execute("x")));
    }

    @Test
    void onErrorReturnCatchesSubclasses() {
        var executor = MethodExecutor.<String, String>of(s -> { throw new NumberFormatException(); })
                .onErrorReturn(IllegalArgumentException.class, (arg, e) -> "handled " + e.getClass().getSimpleName());

        assertEquals("handled NumberFormatException", executor.execute("x"));
    }

    @Test
    void innermostMatchingOnErrorReturnWins() {
        var executor = MethodExecutor.<String, String>of(s -> { throw new IllegalArgumentException(); })
                .onErrorReturn(IllegalArgumentException.class, (arg, e) -> "inner")
                .onErrorReturn(RuntimeException.class, (arg, e) -> "outer");

        assertEquals("inner", executor.execute("x"));
    }

    @Test
    void onErrorReturnReceivesArgumentAndException() {
        var executor = MethodExecutor.<String, String>of(s -> { throw new IllegalStateException("down"); })
                .onErrorReturn(IllegalStateException.class, (arg, e) -> arg + " failed: " + e.getMessage());

        assertEquals("abc failed: down", executor.execute("abc"));
    }

    @Test
    void onErrorReturnCatchesErrorsOnlyWhenAskedExplicitly() {
        var exceptionOnly = MethodExecutor.<String, String>of(s -> { throw new AssertionError(); })
                .onErrorReturn(Exception.class, (arg, e) -> "handled");
        var errorToo = MethodExecutor.<String, String>of(s -> { throw new AssertionError(); })
                .onErrorReturn(Throwable.class, (arg, e) -> "handled");

        assertThrows(AssertionError.class, () -> exceptionOnly.execute("x"));
        assertEquals("handled", errorToo.execute("x"));
    }

    // ------------------------------------------------------------ onErrorMap

    @Test
    void onErrorMapTranslatesToCheckedExceptionKeepingCause() {
        var executor = MethodExecutor.<String, String>of(id -> { throw new StorageException("connection lost"); })
                .onErrorMap(StorageException.class, (id, e) -> new RepositoryException("cannot load " + id, e));

        RepositoryException thrown = assertThrows(RepositoryException.class, () -> executor.execute("42"));
        assertEquals("cannot load 42", thrown.getMessage());
        assertInstanceOf(StorageException.class, thrown.getCause());
    }

    @Test
    void onErrorMapCanUnwrap() {
        IOException io = new IOException("disk");
        var executor = MethodExecutor.<String, String>of(s -> { throw new UncheckedIOException(io); })
                .onErrorMap(UncheckedIOException.class, (arg, e) -> e.getCause());

        assertSame(io, assertThrows(IOException.class, () -> executor.execute("x")));
    }

    @Test
    void onErrorMapReturningNullRethrowsOriginal() {
        IllegalStateException boom = new IllegalStateException();
        var executor = MethodExecutor.<String, String>of(s -> { throw boom; })
                .onErrorMap(IllegalStateException.class, (arg, e) -> null);

        assertSame(boom, assertThrows(IllegalStateException.class, () -> executor.execute("x")));
    }

    @Test
    void onErrorMapLetsOtherExceptionTypesThrough() {
        IllegalStateException boom = new IllegalStateException();
        var executor = MethodExecutor.<String, String>of(s -> { throw boom; })
                .onErrorMap(StorageException.class, (arg, e) -> new RuntimeException(e));

        assertSame(boom, assertThrows(IllegalStateException.class, () -> executor.execute("x")));
    }

    @Test
    void mappedExceptionCanBeRecoveredFromByOuterLayer() {
        var executor = MethodExecutor.<String, String>of(s -> { throw new StorageException(); })
                .onErrorMap(StorageException.class, (id, e) -> new RepositoryException("repo", e))
                .onErrorReturn(RepositoryException.class, (id, e) -> "fallback");

        assertEquals("fallback", executor.execute("x"));
    }

    @Test
    void onErrorAfterMapSeesMappedException() {
        List<Throwable> seen = new ArrayList<>();
        var executor = MethodExecutor.<String, String>of(s -> { throw new StorageException(); })
                .onErrorMap(StorageException.class, (id, e) -> new RepositoryException("repo", e))
                .onError(seen::add);

        assertThrows(RepositoryException.class, () -> executor.execute("x"));
        assertInstanceOf(RepositoryException.class, seen.get(0));
    }

    // ------------------------------------------------------------ concurrency

    @Test
    void concurrentExecuteGivesCorrectResults() {
        AtomicInteger beforeCalls = new AtomicInteger();
        var executor = MethodExecutor.of((Integer i) -> i * 2)
                .before(i -> beforeCalls.incrementAndGet())
                .around((inner, i) -> inner.apply(i) + 1);

        List<Integer> results = IntStream.range(0, 10_000).parallel()
                .boxed()
                .map(executor::execute)
                .toList();

        for (int i = 0; i < results.size(); i++) {
            assertEquals(i * 2 + 1, results.get(i));
        }
        assertEquals(10_000, beforeCalls.get());
    }
}
