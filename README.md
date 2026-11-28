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
| `of(fn)` | Wraps a method `Req -> Resp`. It may throw checked exceptions. |
| `ofVoid(fn)` | Wraps a void method. The executor returns `null` (`Resp = Void`). |
| `before(req -> …)` | Sees the request before the call. |
| `after(resp -> …)` | Sees the response after a successful call. |
| `around((inner, req) -> …)` | Controls the call itself: skip it, repeat it, change the request or the response. |
| `onError(e -> …)` | **Observes** an exception. It always propagates afterwards. |
| `onErrorReturn(Type.class, (req, e) -> fallback)` | **Recovers**: returns a fallback response instead. |
| `onErrorMap(Type.class, (req, e) -> newException)` | **Translates** the exception into another one, checked or not. |
| `execute(req)` | Runs the chain. |

`Req` is the method's single argument. Pack several arguments into a `record`.

The whole library is one class. Its functional interfaces are nested: `MethodExecutor.Around`,
`MethodExecutor.ThrowingFunction` and `MethodExecutor.ThrowingConsumer`. Lambdas never need them spelled out.
When you do declare one, for example a reusable layer, import it directly:

```java
import io.github.daboombastik.executor.MethodExecutor.Around;

Around<Long, User> timing = (inner, id) -> ...;
```

## Layers: why order matters

`around`, `onErrorReturn` and `onErrorMap` put a **new layer on top of everything configured so far**.
Interceptors added before such a call run inside the layer, and interceptors added after it run outside:

```java
MethodExecutor.of(client::fetch)
        .before(req -> log.debug("attempt"))   // inside: runs on every attempt
        .around(retryLayer)
        .before(req -> log.info("request"))    // outside: runs once per call
        .after(resp -> log.info("response"));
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
.around((inner, req) -> {
    long start = System.nanoTime();
    try {
        return inner.apply(req);
    } finally {
        log.info("took {} µs", (System.nanoTime() - start) / 1_000);
    }
})
```

**Retry / cache from any library.** `inner` is a function, so it adapts to their APIs with a method reference:

```java
.around((inner, id) -> retry.call(() -> inner.apply(id)))   // retry library: call(Callable)
.around((inner, id) -> cache.get(id, inner::apply))         // cache library: get(key, loader)
```

**Short-circuit**

```java
.around((inner, req) -> featureFlags.enabled() ? inner.apply(req) : Response.disabled())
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
