package io.github.daboombastik.executor;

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
