package com.tjclp.fastmcp
package examples

import com.tjclp.fastmcp.*

/** MCP Apps (`io.modelcontextprotocol/ui`) example, cross-platform (JVM, Scala.js on Bun, Scala
  * Native over stdio): a tool whose results a host renders with an interactive view.
  *
  *   - [[AppsServer.counterView]] is the UI resource: an HTML document at `ui://counter/view`,
  *     served as `text/html;profile=mcp-app`, with its `_meta.ui` on the `resources/read` contents;
  *   - `show_counter` points at it (`_meta.ui.resourceUri`) and returns text for a client that
  *     declared no UI support, read with `McpContext.clientSupportsUi`;
  *   - `increment_counter` is for the view only (`visibility: ["app"]`): a host hides it from the
  *     model and lets the view call it.
  *
  * The server sends the HTML and the metadata. Rendering it in a sandboxed iframe, enforcing the
  * declared CSP and the tools' visibility are the host's work.
  *
  * Run with `./mill fast-mcp-scala.jvm.runMain com.tjclp.fastmcp.examples.AppsServer`.
  */
object AppsServer extends McpServerApp[Stdio, AppsServer.type]:

  override def name: String = "AppsExampleServer"

  final val CounterUri = "ui://counter/view"

  case class ShowArgs(@Param("Where the count starts") start: Int)
  case class IncrementArgs(@Param("The count before the click") count: Int)

  /** A view with no build step: it speaks JSON-RPC to its host over `postMessage`, as the
    * specification's "you don't need an SDK" snippet does. It asks for no external origin, so it
    * states no `csp` and the host applies its restrictive default.
    */
  val counterHtml: String =
    """<!DOCTYPE html>
      |<html>
      |<head><meta charset="utf-8"><title>Counter</title></head>
      |<body>
      |<p>Count: <output id="count">-</output></p>
      |<button id="more">+1</button>
      |<script>
      |  let nextId = 1;
      |  const pending = new Map();
      |  const output = document.getElementById("count");
      |  function request(method, params) {
      |    const id = nextId++;
      |    window.parent.postMessage({ jsonrpc: "2.0", id, method, params }, "*");
      |    return new Promise((resolve, reject) => pending.set(id, { resolve, reject }));
      |  }
      |  function show(result) {
      |    if (result && result.structuredContent) output.textContent = result.structuredContent.count;
      |  }
      |  window.addEventListener("message", (event) => {
      |    const message = event.data || {};
      |    if (message.id !== undefined && pending.has(message.id)) {
      |      const { resolve, reject } = pending.get(message.id);
      |      pending.delete(message.id);
      |      if (message.error) reject(message.error); else resolve(message.result);
      |    } else if (message.method === "ui/notifications/tool-result") {
      |      show(message.params);
      |    }
      |  });
      |  document.getElementById("more").addEventListener("click", () =>
      |    request("tools/call", {
      |      name: "increment_counter",
      |      arguments: { count: Number(output.textContent) || 0 }
      |    }).then(show));
      |  request("ui/initialize", {
      |    protocolVersion: "2026-01-26",
      |    appCapabilities: {},
      |    appInfo: { name: "counter", version: "0.1.0" }
      |  }).then(() =>
      |    window.parent.postMessage({ jsonrpc: "2.0", method: "ui/notifications/initialized" }, "*"));
      |</script>
      |</body>
      |</html>
      |""".stripMargin

  val counterView: McpStaticResource =
    McpUiResource(
      uri = CounterUri,
      name = "counter_view",
      description = Some("A counter with a +1 button"),
      ui = McpUiResourceMeta(prefersBorder = Some(true))
    )(counterHtml)

  case class Count(count: Int) derives zio.json.JsonCodec

  /** Visible to the model and to the view. The text is what a client without a view shows. */
  val showCounter: McpTool[ShowArgs, Count] =
    McpTool[ShowArgs, Count](name = "show_counter", description = Some("Show a counter"))
      .contextual { (args, ctx) =>
        val _ = ctx.exists(_.clientSupportsUi) // a real tool would shape its result on this
        Count(args.start)
      }
      .withOutputSchema
      .withUi(CounterUri)

  /** Callable by the view only. */
  val incrementCounter: McpTool[IncrementArgs, Count] =
    McpTool[IncrementArgs, Count](
      name = "increment_counter",
      description = Some("Add one to the counter")
    )(args => Count(args.count + 1)).withOutputSchema
      .withUi(CounterUri, McpUiVisibility.App)

  override def tools: List[McpTool[?, ?]] = List(showCounter, incrementCounter)
  override def staticResources: List[McpStaticResource] = List(counterView)
