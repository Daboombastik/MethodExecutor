# MethodExecutor

A tiny, immutable, dependency-free decorator for method references.
Wrap any single-argument method with interceptors (`before`, `after`), layers (`around`)
and error handling (`onError`, `onErrorReturn`, `onErrorMap`) without AOP, proxies or annotations.

```java
MethodExecutor<Long, User> findUser = MethodExecutor.of(repo::findById)
        .before(id -> log.debug("find {}", id))
        .after(user -> audit(user))
        .onError(e -> metrics.increment("find.error"))
        .onErrorReturn(NotFoundException.class, (id, e) -> User.guest())
        .onErrorMap(SQLException.class, (id, e) -> new RepositoryException(id, e));

User user = findUser.execute(42L);
```

Java 21+, no runtime dependencies, JPMS module `io.github.daboombastik.executor`.
Inspired by [this Habr article](https://habr.com/en/companies/rostelecom/articles/896906/).

## API

| Method | What it does |
|---|---|
| `of(fn)` | Wraps a method `T -> R`. It may throw checked exceptions. |
| `ofVoid(fn)` | Wraps a void method. The executor returns `null` (`R = Void`). |
| `before(arg -> …)` | Sees the argument before the call. |
| `after(result -> …)` | Sees the result after a successful call. |
| `around((inner, arg) -> …)` | Controls the call itself: skip it, repeat it, change the argument or the result. |
| `onError(e -> …)` | **Observes** an exception. It always propagates afterwards. |
| `onErrorReturn(Type.class, (arg, e) -> fallback)` | **Recovers**: returns a fallback result instead. |
| `onErrorMap(Type.class, (arg, e) -> newException)` | **Translates** the exception into another one, checked or not. |
| `execute(arg)` | Runs the chain. |

`T` is the type of the method's single argument, `R` its result type. Pack several arguments into a `record`.

The whole library is one class. Its functional interfaces are nested: `MethodExecutor.AroundFunction`,
`MethodExecutor.ThrowingFunction` and `MethodExecutor.ThrowingConsumer`. Lambdas never need them spelled out.
When you do declare one, for example a reusable layer, import it directly:

```java
import io.github.daboombastik.executor.MethodExecutor.AroundFunction;

AroundFunction<Long, User> timing = (inner, id) -> ...;
```

## Layers: why order matters

`around`, `onErrorReturn` and `onErrorMap` put a **new layer on top of everything configured so far**.
Interceptors added before such a call run inside the layer, and interceptors added after it run outside:

```java
MethodExecutor.of(client::fetch)
        .before(arg -> log.debug("attempt"))   // inside: runs on every attempt
        .around(retryLayer)
        .before(arg -> log.info("request"))    // outside: runs once per call
        .after(result -> log.info("response"));
```

```
request ─► retry ─► [ attempt ─► fetch ]  (repeated per attempt) ─► response
```

The last layer added is the outermost one. The same rule decides whether an `onError` listener
sees an exception that a later `onErrorReturn` recovers from (listener added before) or not (listener added after).

## Recipes

Every recipe is a plain `around` lambda, so you don't need extra modules.

**Timing**

```java
.around((inner, arg) -> {
    long start = System.nanoTime();
    try {
        return inner.apply(arg);
    } finally {
        log.info("took {} µs", (System.nanoTime() - start) / 1_000);
    }
})
```

**Retry and cache.** `inner` is a function, so it adapts to other libraries' APIs with a lambda or a method
reference. Two companion libraries are made for this; like this one, they have no dependencies, and none of
the three knows about the others:

- [MethodRetry](https://github.com/Daboombastik/MethodRetry): `retry.call(Callable)` with exponential backoff,
  jitter, `retryOn` and `onRetry`;
- [MethodCache](https://github.com/Daboombastik/MethodCache): `cache.get(key, loader)`, an LRU cache with optional
  time-to-live that loads each missing key only once at a time.

```java
Retry retry = Retry.attempts(3).retryOn(IOException.class);
Cache<String, String> answers = new Cache<>(500, Duration.ofHours(1));

MethodExecutor<String, String> complete = MethodExecutor.of(llm::complete)
        .around((inner, prompt) -> retry.call(() -> inner.apply(prompt)))   // inner: retries the real call
        .around((inner, prompt) -> answers.get(prompt, inner::apply));      // outer: a hit skips retry entirely
```

The cache is added last, so it is the outermost layer: a hit returns at once, and only a miss goes through retry.
Other libraries plug in the same way. If their API does not accept code that throws checked exceptions,
handle those inside the lambda.

**Short-circuit**

```java
.around((inner, arg) -> featureFlags.enabled() ? inner.apply(arg) : Response.disabled())
```

## Checked exceptions

The wrapped method may throw checked exceptions, and `execute` rethrows every exception as
**the same instance**, without wrapping it and without declaring it. The compiler therefore won't accept
`catch (IOException e)` directly around `execute`. Handle checked exceptions inside the chain with
`onErrorReturn` or `onErrorMap`, or catch `Exception` at the call site.

## Thread safety

An executor is immutable once built. `execute` can be called concurrently, as long as your interceptors are thread-safe.

## Build

```bash
mvn verify
```

## License

[Apache License 2.0](LICENSE)
