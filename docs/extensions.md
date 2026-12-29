# Extensions

← [README](../README.md) · see also [Tasks](./tasks.md) · [Skills](./skills.md) · [MCP Apps](./apps.md) · [Transports](./transports.md) · [Spec coverage](./spec-coverage.md)

An MCP extension (SEP-2133) is an optional addition to the protocol with an identifier of the form
`vendor-prefix/name`, for example `com.example/echo`. A server that supports one declares it under
`capabilities.extensions[id]` with a settings object; a client does the same in its own
capabilities. Extensions are off by default: nothing is declared, and none of an extension's methods
exist, until the server registers it.

fast-mcp-scala has four extensions built in ([below](#built-in-extensions)) and a registry for
others: `McpExtension`. It works the same on the JVM, Scala.js/Bun and Scala Native, over stdio and
HTTP, on MCP 2026-07-28 and on legacy (`initialize`-based) sessions.

## A worked example

`com.example/echo` adds one request method and requires the client to declare the extension.

```scala 3 raw
import com.tjclp.fastmcp.{*, given}
import zio.*
import zio.json.*

case class EchoParams(text: String) derives JsonCodec
case class EchoResult(text: String) derives JsonCodec

val echo: McpExtension[Any] = McpExtension("com.example/echo").requiringClient
  .method("com.example/echo") { (params: EchoParams, ctx: McpContext) =>
    ZIO.succeed(EchoResult(params.text))
  }

// Effectful registration. It registers on evaluation: sequence it, never discard it.
val server = McpServer("ExtensionServer", "0.1.0")
val program: ZIO[Any, Throwable, Unit] = server.extension(echo) *> server.runStdio()

// Or declaratively:
object ExampleServer extends McpServerApp[Stdio, ExampleServer.type]:
  override def extensions: List[McpExtension[Any]] = List(echo)
```

The server now declares the extension in `server/discover` and in the legacy `initialize` result:

```json
{ "capabilities": { "extensions": { "com.example/echo": {} } } }
```

and answers the method. On 2026-07-28 the client declares the extension in the request's
capabilities:

```json
{
  "jsonrpc": "2.0", "id": 1, "method": "com.example/echo",
  "params": {
    "text": "hi",
    "_meta": {
      "io.modelcontextprotocol/protocolVersion": "2026-07-28",
      "io.modelcontextprotocol/clientCapabilities": { "extensions": { "com.example/echo": {} } }
    }
  }
}
```

```json
{ "jsonrpc": "2.0", "id": 1, "result": { "text": "hi", "resultType": "complete", "_meta": { "io.modelcontextprotocol/serverInfo": { "name": "ExtensionServer", "version": "0.1.0" } } } }
```

Without the declaration the answer is `-32021`, in the shape the Tasks extension uses (HTTP 400 over
streamable HTTP):

```json
{ "code": -32021, "message": "The request requires a client capability that was not declared",
  "data": { "requiredCapabilities": { "extensions": { "com.example/echo": {} } } } }
```

Over HTTP the request carries `Mcp-Method: com.example/echo` like any other 2026-07-28 request.

## The API

`McpExtension(id, settings = Json.Obj())` makes an
extension with no methods. The value is immutable; each of these returns a new one:

| Member | What it does |
| --- | --- |
| `.method(name)((params: P, ctx: McpContext) => ZIO[R, Throwable, A])` | Adds a request method. Needs a zio-json `JsonDecoder[P]` and `JsonEncoder[A]`. |
| `.withSettings(obj)` | The settings object declared under `capabilities.extensions[id]`. |
| `.withRevision("2")` | The revision this server implements; see [Revisions](#revisions). |
| `.requiringClient` | The extension's methods answer `-32021` to a 2026-07-28 request that does not declare it. |
| `.enabledFor(ctx)` | Whether this request's client declared the extension at this server's revision. |
| `.clientSettings(ctx)` | The settings the client declared, when `enabledFor` holds. |
| `.id`, `.settings`, `.revision`, `.clientRequired`, `.methodNames`, `.declaration` | What the value holds; `declaration` is what goes on the wire. |

`McpExtension.validateId(id)` is the identifier check as an `Either`.

**Identifiers** follow the rules of `_meta` keys, with a mandatory prefix: dot-separated labels that
start with a letter, end with a letter or digit and contain letters, digits and hyphens; a slash;
then a name that starts and ends with a letter or digit and contains letters, digits, `-`, `_` and
`.`. `McpExtension(...)` throws `IllegalArgumentException` for anything else. The
`io.modelcontextprotocol` prefix is allowed.

**Methods.** `params` is decoded into `P`; an absent `params` decodes as `{}` and a failure is
`-32602`. The result is encoded with `JsonEncoder[A]` and completed like every other result: on
2026-07-28 it gets `resultType: "complete"` and the server's `_meta`, on a legacy session it is sent
as encoded, so encode an object. A failed handler is answered with a fixed text, and the exception is
logged; fail with an `McpError` to choose the code and the message. Input limits, cancellation (`notifications/cancelled`), middleware
and `ServerHooks.onError` apply as they do to built-in methods. A method name is visible ASCII
(it travels in `Mcp-Method`) outside the `notifications/` and `rpc.` namespaces. An extension
method cannot ask its client for input on 2026-07-28: `ctx.elicit` and its siblings need an
`input_required` result, which only `tools/call`, `resources/read` and `prompts/get` can return.

**Registration** is `server.extension(ext)` or `McpServerApp.extensions`, before the server runs
(the router is built once, at `runStdio()` / `runHttp()`). It fails with an
`IllegalArgumentException`, and registers nothing, for:

- an identifier that is already registered,
- `io.modelcontextprotocol/tasks`, `io.modelcontextprotocol/skills`,
  `io.modelcontextprotocol/ui` or `io.modelcontextprotocol/events`, which the library declares itself,
- a method that is a built-in MCP method (`tools/list`, `tasks/get`, ..., whether or not this
  server serves it) or that belongs to another registered extension.

**The environment** is checked like every other registration: an `McpExtension[Store]`, whose
handlers need a `Store`, registers on `McpServer.typed[Store]` and does not compile against an
`McpServer[Any]`. `McpExtension` is contravariant, so an extension that needs nothing registers
anywhere.

**The required-client gate** applies to 2026-07-28 requests, which carry their capabilities. A
request on a legacy session is not refused, as with Tasks; a handler that needs the declaration
there checks `ext.enabledFor(ctx)`.

## Reading what the client declared

Any handler with an `McpContext`, a tool included, can read the client's side:

```scala 3 raw
val ui = McpExtension("com.example/ui", Json.Obj("mimeTypes" -> Json.Arr(Json.Str("text/html"))))

val render = McpTool[Args, String](name = "render").contextual { (args, ctx) =>
  val declared: Option[Json] = ctx.flatMap(_.clientExtension("com.example/ui"))  // settings as sent
  val any: Boolean = ctx.exists(_.clientDeclaresExtension("com.example/ui"))
  if ctx.exists(ui.enabledFor) then "html" else "text"                            // revision-aware
}
```

`McpContext.clientExtension(id)` returns the settings object the client sent under
`capabilities.extensions[id]`: from the request's own capabilities on 2026-07-28, from the
capabilities negotiated at `initialize` on a legacy session. It reads the declaration and nothing
else, for any identifier, registered or not. `ext.enabledFor(ctx)` and `ext.clientSettings(ctx)` add
the revision rule.

## Revisions

SEP-3392: an Experimental or Beta extension that makes a breaking change adds or bumps a `revision`
string in its settings object; no `revision` means the initial revision; "a peer that receives a
`revision` it does not know SHOULD NOT enable the extension."

`ext.withRevision("2")` declares `"revision": "2"` in the settings object. The server knows exactly
one revision of a registered extension, so a client has declared the extension only when the two
sides state the same thing:

| Server | Client declares | Declared? |
| --- | --- | --- |
| no revision | no `revision` | yes |
| no revision | `"revision": "1"` | no: the server does not know that revision |
| `"2"` | `"revision": "2"` | yes |
| `"2"` | `"revision": "1"` | no |
| `"2"` | no `revision` | no: absent is the initial revision, which is not `"2"` |
| any | a `revision` that is not a string | no |

"No" means `enabledFor` is `false` and, for a `requiringClient` extension, the method answers
`-32021`; its `data.requiredCapabilities.extensions[id]` then names the revision the server
implements (`{"revision": "2"}`). An extension that must serve two revisions at once registers
without `requiringClient` and reads `ctx.clientExtension(id)` itself.

## Built-in extensions

| Identifier | Declared when | Reference |
| --- | --- | --- |
| `io.modelcontextprotocol/tasks` | `TaskSettings(enabled = true)`; in `server/discover` only (legacy sessions get the 2025-11-25 `tasks` capability) | [tasks.md](./tasks.md) |
| `io.modelcontextprotocol/skills` | a skill or provider is registered, or `SkillSettings(enabled = true)`; on both protocol paths | [skills.md](./skills.md) |
| `io.modelcontextprotocol/ui` (MCP Apps) | the server has a UI resource or a tool with `_meta.ui.resourceUri`; on both protocol paths | [apps.md](./apps.md) |
| `io.modelcontextprotocol/events` | an event type is registered (`server.event`); in `server/discover` only | [events.md](./events.md) |

They are configured through their settings or, for MCP Apps and Events, by what is registered, not through
`McpExtension`, and their identifiers cannot be registered. Their declaration and the Tasks `-32021` check go through the same internal helper as
registered extensions (`server/router/ExtensionSupport.scala`). None states a `revision`, and
Tasks accepts any declaration of its identifier, as before.
