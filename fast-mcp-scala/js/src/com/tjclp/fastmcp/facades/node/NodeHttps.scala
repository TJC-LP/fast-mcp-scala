package com.tjclp.fastmcp
package facades
package node

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport

/** What the webhook client needs of `node:https`, which Bun implements too. Imported by a bundle
  * only when the program uses webhooks.
  */
@js.native
@JSImport("node:https", JSImport.Namespace)
private[fastmcp] object NodeHttps extends js.Object:

  def request(
      options: js.Object,
      onResponse: js.Function1[NodeIncomingMessage, Unit]
  ): NodeClientRequest = js.native

@js.native
@JSImport("node:dns", JSImport.Namespace)
private[fastmcp] object NodeDns extends js.Object:

  def lookup(
      host: String,
      options: js.Object,
      callback: js.Function2[js.Any, js.UndefOr[js.Array[NodeDnsAddress]], Unit]
  ): Unit = js.native

@js.native
private[fastmcp] trait NodeDnsAddress extends js.Object:
  val address: String = js.native

@js.native
private[fastmcp] trait NodeIncomingMessage extends js.Object:
  val statusCode: Int = js.native
  def on(event: String, handler: js.Function1[js.Any, Unit]): Unit = js.native

@js.native
private[fastmcp] trait NodeClientRequest extends js.Object:
  def on(event: String, handler: js.Function1[js.Any, Unit]): Unit = js.native
  def end(body: js.typedarray.Uint8Array): Unit = js.native
  def destroy(): Unit = js.native
