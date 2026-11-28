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
 * <p>{@code Req} is the type of the method's only argument (pack several arguments
 * in a record), {@code Resp} is its return type ({@link Void} for void methods,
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
 *   <li>{@link #onErrorReturn} <b>recovers</b> with a fallback response.</li>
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
 * @param <Req> the request type
 * @param <Resp> the response type
 */
public final class MethodExecutor<Req, Resp> {

    private final ThrowingFunction<Req, Resp> method;
    private final List<Consumer<? super Req>> before;
    private final List<Consumer<? super Resp>> after;
    private final List<Consumer<? super Throwable>> onError;

    private MethodExecutor(ThrowingFunction<Req, Resp> method) {
        this(method, List.of(), List.of(), List.of());
    }

    private MethodExecutor(ThrowingFunction<Req, Resp> method,
                           List<Consumer<? super Req>> before,
                           List<Consumer<? super Resp>> after,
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
     * @param <Req> the request type
     * @param <Resp> the response type
     * @return a new executor without interceptors
     */
    public static <Req, Resp> MethodExecutor<Req, Resp> of(ThrowingFunction<Req, Resp> method) {
        return new MethodExecutor<>(method);
    }

    /**
     * Wraps a void method: the resulting executor always returns {@code null}.
     *
     * @param method the method to wrap
     * @param <Req> the request type
     * @return a new executor without interceptors
     */
    public static <Req> MethodExecutor<Req, Void> ofVoid(ThrowingConsumer<Req> method) {
        Objects.requireNonNull(method, "method");
        return new MethodExecutor<>(req -> {
            method.accept(req);
            return null;
        });
    }

    // ---------------------------------------------------------------- interceptors

    /**
     * Runs {@code interceptor} on the request before the method, in insertion order.
     *
     * @param interceptor sees the request
     * @return a new executor
     */
    public MethodExecutor<Req, Resp> before(Consumer<? super Req> interceptor) {
        return new MethodExecutor<>(method, with(before, interceptor), after, onError);
    }

    /**
     * Runs {@code interceptor} on the response after a successful call, in insertion order.
     *
     * @param interceptor sees the response
     * @return a new executor
     */
    public MethodExecutor<Req, Resp> after(Consumer<? super Resp> interceptor) {
        return new MethodExecutor<>(method, before, with(after, interceptor), onError);
    }

    /**
     * Puts {@code around} on top of the whole current executor as a new outer layer
     * (see the class docs). It receives the inner layer as a function plus the request,
     * and decides whether, when and how many times to call it, and what to return.
     *
     * <p>{@link #before} and {@link #after} are special cases of this method. Use them
     * when you only need to look at the request or response, not to control the call.
     *
     * @param around the new outer layer
     * @return a new executor
     */
    public MethodExecutor<Req, Resp> around(Around<Req, Resp> around) {
        Objects.requireNonNull(around, "around");
        ThrowingFunction<Req, Resp> inner = this::execute;
        return new MethodExecutor<>(req -> around.apply(inner, req));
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
    public MethodExecutor<Req, Resp> onError(Consumer<? super Throwable> listener) {
        return new MethodExecutor<>(method, before, after, with(onError, listener));
    }

    /**
     * Recovers from exceptions of the given type (including subclasses) by returning
     * {@code fallback}'s result instead. Exceptions of other types propagate unchanged.
     *
     * @param type the exception type to recover from
     * @param fallback computes the response from the request and the exception
     * @param <E> the exception type
     * @return a new executor with a new outer layer
     */
    public <E extends Throwable> MethodExecutor<Req, Resp> onErrorReturn(
            Class<E> type, BiFunction<? super Req, ? super E, ? extends Resp> fallback) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(fallback, "fallback");
        return around((inner, req) -> {
            try {
                return inner.apply(req);
            } catch (Throwable t) {
                if (type.isInstance(t)) {
                    return fallback.apply(req, type.cast(t));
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
     * @param mapper creates the new exception from the request and the original one
     * @param <E> the exception type
     * @return a new executor with a new outer layer
     */
    public <E extends Throwable> MethodExecutor<Req, Resp> onErrorMap(
            Class<E> type, BiFunction<? super Req, ? super E, ? extends Throwable> mapper) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(mapper, "mapper");
        return around((inner, req) -> {
            try {
                return inner.apply(req);
            } catch (Throwable t) {
                if (type.isInstance(t)) {
                    Throwable mapped = mapper.apply(req, type.cast(t));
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
     * @param req the request
     * @return the response
     */
    public Resp execute(Req req) {
        try {
            before.forEach(c -> c.accept(req));
            Resp resp = method.apply(req);
            after.forEach(c -> c.accept(resp));
            return resp;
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
     * A layer put around a {@link MethodExecutor} with {@link MethodExecutor#around(Around)}.
     *
     * <p>It receives the inner layer as a function plus the request, and decides whether,
     * when and how many times to call it, and what to return:
     * <pre>{@code
     * MethodExecutor.Around<String, User> timing = (inner, id) -> {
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
     * @param <Req> the request type
     * @param <Resp> the response type
     */
    @FunctionalInterface
    public interface Around<Req, Resp> {

        /**
         * Runs this layer.
         *
         * @param inner the inner layer; call it zero, one or several times
         * @param req the request
         * @return the response
         * @throws Exception any exception, checked or not; it propagates unchanged
         */
        Resp apply(ThrowingFunction<Req, Resp> inner, Req req) throws Exception;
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
