package io.github.daboombastik.executor;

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
