package io.flowcatalyst.http;

/// Registration surface for handlers and filters, framework-independent.
/// Path syntax is Javalin's and stays so on the Vert.x adapter: `{id}`
/// matches one segment, `<path>` matches the rest; the adapter translates,
/// handlers never see the difference.
///
/// Ordering guarantees, enforced by every adapter:
/// 1. `before` filters run in registration order, then the route handler,
///    then `after` filters in registration order, all on the request's
///    thread.
/// 2. `exception` mappers are matched most specific first — exact class
///    before superclass — regardless of registration order.
/// 3. A thrown exception skips the remaining `before`/handler but `after`
///    filters still run.
public interface Routes {

    Routes get(String path, Handler h);

    /// A `HEAD` route. A `GET` route does not answer `HEAD` by itself; the
    /// adapter writes the head of what the handler produces, never the body.
    Routes head(String path, Handler h);

    Routes post(String path, Handler h);

    Routes put(String path, Handler h);

    /// A streaming write route (`docs/spec/function-artifact-upload.md` §3):
    /// admission and authentication run exactly as for [#put], but the
    /// request body is never buffered — the handler reads it through
    /// `Exchange.bodyStream()`, back-pressured against the socket. Every
    /// other route registered on this `Routes` keeps its buffered body
    /// (1 MB unless registered through [#withBodyLimit]), unchanged.
    Routes putStreaming(String path, Handler h);

    Routes patch(String path, Handler h);

    Routes delete(String path, Handler h);

    Routes before(Handler h);

    Routes before(String path, Handler h);

    Routes after(Handler h);

    <E extends Exception> Routes exception(Class<E> type, ExceptionHandler<E> h);

    /// A view of this `Routes`: registrations made through it carry `group`.
    /// Shares the underlying registry and exception mappers with the
    /// `Routes` it was taken from.
    Routes in(Group group);

    /// A view of this `Routes`: routes registered through it buffer a request
    /// body of up to `maxBodyBytes` instead of the listener's default
    /// (1,000,000 bytes), and a larger one answers 413 `BODY_TOO_LARGE`
    /// naming this limit. The group, the registry and the exception mappers
    /// are shared with the `Routes` it was taken from, and a view taken with
    /// [#in] from this one keeps the limit. The body is still buffered whole
    /// before the handler runs, so a route takes a larger limit only where it
    /// needs one (`docs/spec/vertx-listener.md`, "Body").
    ///
    /// @throws IllegalArgumentException when `maxBodyBytes` is not positive
    Routes withBodyLimit(long maxBodyBytes);
}
