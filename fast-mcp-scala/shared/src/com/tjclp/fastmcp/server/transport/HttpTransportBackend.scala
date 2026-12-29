package com.tjclp.fastmcp.server.transport

import zio.*

import com.tjclp.fastmcp.server.McpServerSettings
import com.tjclp.fastmcp.server.router.McpRouter

/** The HTTP half of the platform seam, split from [[TransportBackend]] so applications that only
  * ever call `runStdio()` never reference the HTTP server stack.
  *
  * The split is structural on purpose: `runHttp()` takes this as a `using` parameter and the
  * `TransportRunner[Http]` given is conditional on it, so a stdio-only program has no reachable
  * call path into `serveHttp`. Under closed-world compilation (GraalVM native-image, Scala.js DCE)
  * that keeps the entire HTTP driver — zio-http and Netty on the JVM — out of the binary.
  *
  * Each platform supplies exactly one given: [[JvmHttpBackend]] (ZIO HTTP / Netty) and the JS
  * backend (`Bun.serve`). Like [[TransportBackend]], implementations take the fully-built
  * [[McpRouter]] and run forever (until interrupted).
  *
  * Hardening contract every implementation must honour (the decisions live in the shared, pure
  * [[HttpRequestGuards]] / [[HostGuard]]; backends only render the verdicts):
  *   - run `HttpRequestGuards.validateSettings(settings)` before binding and fail startup on
  *     `Left`, then log each `HttpRequestGuards.startupWarnings(settings)` entry at WARN (a
  *     non-loopback bind address with no Host/Origin allow-list);
  *   - bound the request body at `settings.maxRequestBodyBytes` in the platform server AND apply
  *     `postGate` (403 → 415 → 413 → 406) before touching session state, then `bodyTooLarge` before
  *     `MessageLoop.parseFrame`. A backend judges the request head before it reads the body when
  *     its platform lets it (the socket server and Bun do; zio-http has collected the body by
  *     then);
  *   - bound a connection that makes no progress by `settings.connections`, never one that waits
  *     for the server, and stop a request's handler when its client leaves, whatever path it runs
  *     on;
  *   - match the endpoint with `pathMatches` (exact; anything else is an empty 404), and put every
  *     request that is not a POST through `nonPostGate`: the Host/Origin guard first — it is on by
  *     default for a loopback bind address (see [[HostGuard]]), so a backend must never skip it
  *     because no allow-list was configured, nor for a method it does not serve — then 405 with
  *     `Allow` for a method outside `allowedMethods`;
  *   - read `mcp-session-id` through `sessionId` (an empty header is absent) and answer a GET or
  *     DELETE without one with `SessionRequired` (400);
  *   - dispatch a header-less legacy `initialize` on a session that is NOT stored, and store it
  *     only when the dispatch succeeded: a failed one (undecodable params, `clientInfo` /
  *     `capabilities` over the `ClientRetention` budget) returns no `mcp-session-id` and leaves the
  *     store unchanged;
  *   - admit the successful one through `capReached` / `pickVictim`, with the snapshot, the
  *     decision and the insert in one atomic step (a client holding more sessions than the
  *     newcomer's gives one up; among clients holding their share, the longest-idle session without
  *     a live GET, failing that the longest-idle GET holder idle past `sessionIdleTimeout`; else
  *     503 `SessionLimitMessage`), creating the session with the request's peer address;
  *   - run the idle-session sweeper for the listener's whole lifetime on every start entry;
  *   - wrap each handler in a Cause → JSON-RPC 500 (`InternalErrorMessage`) boundary that logs the
  *     cause server-side only and never renders exception text, traces or paths to the client.
  */
trait HttpTransportBackend:

  /** Serve over HTTP. `settings.stateless` selects stateless request/response vs the streamable
    * transport (sessions + SSE).
    */
  def serveHttp[R](router: McpRouter[R], settings: McpServerSettings): ZIO[R, Throwable, Unit]

object HttpTransportBackend:
  def apply(using backend: HttpTransportBackend): HttpTransportBackend = backend
