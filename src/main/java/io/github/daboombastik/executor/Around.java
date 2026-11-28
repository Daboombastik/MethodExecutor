package io.github.daboombastik.executor;

/**
 * A layer put around a {@link MethodExecutor} with {@link MethodExecutor#around(Around)}.
 *
 * <p>It receives the inner layer as a function plus the request, and decides whether,
 * when and how many times to call it, and what to return:
 * <pre>{@code
 * Around<String, User> timing = (inner, id) -> {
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
