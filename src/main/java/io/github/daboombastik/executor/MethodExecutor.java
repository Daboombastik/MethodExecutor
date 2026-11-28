package io.github.daboombastik.executor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Immutable decorator around a single-argument method reference.
 *
 * <pre>{@code
 * MethodExecutor<Long, User> findUser = MethodExecutor.of(repo::findById)
 *         .before(id -> log.debug("find {}", id))
 *         .after(user -> audit(user))
 *         .onError(e -> metrics.increment("find.error"))
 *         .onErrorReturn(NotFoundException.class, (id, e) -> User.guest())
 *         .onErrorMap(SQLException.class, (id, e) -> new RepositoryException(id, e));
 *
 * User user = findUser.execute(42L);
 * }</pre>
 *
 * <p>{@code T} is the type of the method's only argument (pack several arguments
 * in a record), {@code R} is its return type ({@link Void} for void methods,
 * see {@link #ofVoid(ThrowingConsumer)}).
 *
 * <p>Every configuration method returns a <b>new</b> executor and leaves {@code this}
 * untouched, so a base executor can be shared and extended in different ways.
 *
 * <h2>Layers</h2>
 * {@link #around}, {@link #onErrorReturn} and {@link #onErrorMap} put a new layer on top
 * of everything configured so far. Interceptors added before such a call stay in the
 * inner layer, interceptors added after it go to the new outer layer:
 * <pre>
 *   of(method).before(a).around(retry).before(b).after(c)
 *
 *   b ─► retry ─► [ a ─► method ]  (repeated per attempt) ─► c
 *        └──────── outer layer: once per call ───────────┘
 * </pre>
 * The last layer added is the outermost one. Use this to choose what runs per attempt
 * (inside a retry, only on a cache miss) and what runs once per call.
 *
 * <h2>Errors</h2>
 * <ul>
 *   <li>{@link #onError} <b>observes</b>: the exception always propagates afterwards.
 *       It does not create a layer.</li>
 *   <li>{@link #onErrorReturn} <b>recovers</b> with a fallback result.</li>
 *   <li>{@link #onErrorMap} <b>translates</b> the exception into another one.</li>
 * </ul>
 * {@code onError} listeners added <i>before</i> an {@code onErrorReturn} see the exception
 * even though it is then recovered from; listeners added <i>after</i> do not.
 *
 * <h2>Checked exceptions</h2>
 * The method may throw checked exceptions (see {@link ThrowingFunction}). {@link #execute}
 * rethrows every exception as the same instance, without wrapping and without declaring it,
 * so the compiler will not accept {@code catch (IOException e)} around it. Deal with checked
 * exceptions inside the chain ({@code onErrorReturn(IOException.class, ...)},
 * {@code onErrorMap(IOException.class, ...)}), or catch {@code Exception} at the call site.
 *
 * <h2>Thread safety</h2>
 * A built executor is immutable, so {@link #execute} may be called from several threads
 * concurrently, as long as the interceptors themselves are thread-safe.
 *
 * @param <T> the argument type
 * @param <R> the result type
 */
public final class MethodExecutor<T, R> {

    private final ThrowingFunction<T, R> method;
    private final List<Consumer<? super T>> before;
    private final List<Consumer<? super R>> after;
    private final List<Consumer<? super Throwable>> onError;

    private MethodExecutor(ThrowingFunction<T, R> method) {
        this(method, List.of(), List.of(), List.of());
    }

    private MethodExecutor(ThrowingFunction<T, R> method,
                           List<Consumer<? super T>> before,
                           List<Consumer<? super R>> after,
                           List<Consumer<? super Throwable>> onError) {
        this.method = Objects.requireNonNull(method, "method");
        this.before = List.copyOf(before);
        this.after = List.copyOf(after);
        this.onError = List.copyOf(onError);
    }

    // ---------------------------------------------------------------- factories

    /**
     * Wraps a method that returns a value. A plain {@code Function} can be passed as {@code fn::apply}.
     *
     * @param method the method to wrap
     * @param <T> the argument type
     * @param <R> the result type
     * @return a new executor without interceptors
     */
    public static <T, R> MethodExecutor<T, R> of(ThrowingFunction<T, R> method) {
        return new MethodExecutor<>(method);
    }

    /**
     * Wraps a void method: the resulting executor always returns {@code null}.
     *
     * @param method the method to wrap
     * @param <T> the argument type
     * @return a new executor without interceptors
     */
    public static <T> MethodExecutor<T, Void> ofVoid(ThrowingConsumer<T> method) {
        Objects.requireNonNull(method, "method");
        return new MethodExecutor<>(arg -> {
            method.accept(arg);
            return null;
        });
    }

    // ---------------------------------------------------------------- interceptors

    /**
     * Runs {@code interceptor} on the argument before the method, in insertion order.
     *
     * @param interceptor sees the argument
     * @return a new executor
     */
    public MethodExecutor<T, R> before(Consumer<? super T> interceptor) {
        return new MethodExecutor<>(method, with(before, interceptor), after, onError);
    }

    /**
     * Runs {@code interceptor} on the result after a successful call, in insertion order.
     *
     * @param interceptor sees the result
     * @return a new executor
     */
    public MethodExecutor<T, R> after(Consumer<? super R> interceptor) {
        return new MethodExecutor<>(method, before, with(after, interceptor), onError);
    }

    /**
     * Puts {@code around} on top of the whole current executor as a new outer layer
     * (see the class docs). It receives the inner layer as a function plus the argument,
     * and decides whether, when and how many times to call it, and what to return.
     *
     * <p>{@link #before} and {@link #after} are special cases of this method. Use them
     * when you only need to look at the argument or result, not to control the call.
     *
     * @param around the new outer layer
     * @return a new executor
     */
    public MethodExecutor<T, R> around(AroundFunction<T, R> around) {
        Objects.requireNonNull(around, "around");
        ThrowingFunction<T, R> inner = this::execute;
        return new MethodExecutor<>(arg -> around.apply(inner, arg));
    }

    // ---------------------------------------------------------------- errors

    /**
     * Notifies {@code listener} when anything in this executor throws. The exception is
     * then rethrown unchanged, and {@code after} interceptors are skipped. If a listener
     * itself throws, that exception is added to the original one as suppressed.
     *
     * @param listener sees the exception; cannot stop it
     * @return a new executor
     */
    public MethodExecutor<T, R> onError(Consumer<? super Throwable> listener) {
        return new MethodExecutor<>(method, before, after, with(onError, listener));
    }

    /**
     * Recovers from exceptions of the given type (including subclasses) by returning
     * {@code fallback}'s result instead. Exceptions of other types propagate unchanged.
     *
     * @param type the exception type to recover from
     * @param fallback computes the result from the argument and the exception
     * @param <E> the exception type
     * @return a new executor with a new outer layer
     */
    public <E extends Throwable> MethodExecutor<T, R> onErrorReturn(
            Class<E> type, BiFunction<? super T, ? super E, ? extends R> fallback) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(fallback, "fallback");
        return around((inner, arg) -> {
            try {
                return inner.apply(arg);
            } catch (Throwable t) {
                if (type.isInstance(t)) {
                    return fallback.apply(arg, type.cast(t));
                }
                throw sneakyThrow(t);
            }
        });
    }

    /**
     * Translates exceptions of the given type (including subclasses) into the exception
     * returned by {@code mapper}, which is then thrown. The mapper may return a checked
     * exception. If it returns {@code null}, the original exception is rethrown.
     * Exceptions of other types propagate unchanged.
     *
     * @param type the exception type to translate
     * @param mapper creates the new exception from the argument and the original one
     * @param <E> the exception type
     * @return a new executor with a new outer layer
     */
    public <E extends Throwable> MethodExecutor<T, R> onErrorMap(
            Class<E> type, BiFunction<? super T, ? super E, ? extends Throwable> mapper) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(mapper, "mapper");
        return around((inner, arg) -> {
            try {
                return inner.apply(arg);
            } catch (Throwable t) {
                if (type.isInstance(t)) {
                    Throwable mapped = mapper.apply(arg, type.cast(t));
                    throw sneakyThrow(mapped != null ? mapped : t);
                }
                throw sneakyThrow(t);
            }
        });
    }

    // ---------------------------------------------------------------- execution

    /**
     * Runs the chain. Any exception, checked or not, is rethrown as the same instance
     * (see "Checked exceptions" in the class docs).
     *
     * @param arg the argument
     * @return the result
     */
    public R execute(T arg) {
        try {
            before.forEach(c -> c.accept(arg));
            R result = method.apply(arg);
            after.forEach(c -> c.accept(result));
            return result;
        } catch (Throwable t) {
            for (Consumer<? super Throwable> listener : onError) {
                try {
                    listener.accept(t);
                } catch (Throwable listenerFailure) {
                    t.addSuppressed(listenerFailure);
                }
            }
            throw sneakyThrow(t);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static <T> List<T> with(List<T> list, T element) {
        Objects.requireNonNull(element);
        List<T> copy = new ArrayList<>(list.size() + 1);
        copy.addAll(list);
        copy.add(element);
        return copy;
    }

    /** Rethrows any Throwable (including a checked one) without wrapping or declaring it. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }

    // ---------------------------------------------------------------- nested types

    /**
     * A layer put around a {@link MethodExecutor} with {@link MethodExecutor#around(AroundFunction)}.
     *
     * <p>Structurally this is a {@link java.util.function.BiFunction} that may throw:
     * {@code (inner, arg) -> result}, where {@code inner} is the rest of the chain.
     *
     * <p>It receives the inner layer as a function plus the argument, and decides whether,
     * when and how many times to call it, and what to return:
     * <pre>{@code
     * MethodExecutor.AroundFunction<String, User> timing = (inner, id) -> {
     *     long start = System.nanoTime();
     *     try {
     *         return inner.apply(id);
     *     } finally {
     *         log.info("took {} µs", (System.nanoTime() - start) / 1_000);
     *     }
     * };
     * }</pre>
     *
     * <p>Because this is a functional interface, any retry, cache or circuit-breaker library
     * plugs in with a one-line lambda, without a dependency in either direction:
     * <pre>{@code
     * executor.around((inner, id) -> retry.call(() -> inner.apply(id)))
     *         .around((inner, id) -> cache.get(id, inner::apply));
     * }</pre>
     *
     * @param <T> the argument type
     * @param <R> the result type
     */
    @FunctionalInterface
    public interface AroundFunction<T, R> {

        /**
         * Runs this layer.
         *
         * @param inner the inner layer; call it zero, one or several times
         * @param arg the argument
         * @return the result
         * @throws Exception any exception, checked or not; it propagates unchanged
         */
        R apply(ThrowingFunction<T, R> inner, T arg) throws Exception;
    }

    /**
     * A {@link java.util.function.Function} that may throw a checked exception,
     * so that methods like {@code repo::load} with {@code throws IOException} can be used directly.
     *
     * <p>An existing {@code Function} can be adapted with a method reference: {@code fn::apply}.
     *
     * @param <T> the argument type
     * @param <R> the result type
     */
    @FunctionalInterface
    public interface ThrowingFunction<T, R> {

        /**
         * Applies this function.
         *
         * @param t the argument
         * @return the result
         * @throws Exception any exception, checked or not
         */
        R apply(T t) throws Exception;
    }

    /**
     * A {@link java.util.function.Consumer} that may throw a checked exception.
     * Used by {@link MethodExecutor#ofVoid(ThrowingConsumer)} for void methods.
     *
     * @param <T> the argument type
     */
    @FunctionalInterface
    public interface ThrowingConsumer<T> {

        /**
         * Performs this operation.
         *
         * @param t the argument
         * @throws Exception any exception, checked or not
         */
        void accept(T t) throws Exception;
    }
}
