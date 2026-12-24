package com.tjclp.fastmcp.server

import java.time.Instant

import zio.*
import zio.json.ast.Json

/** Keeps webhook subscriptions across restarts of the server.
  *
  * With a store ([[WebhookSettings.withStore]]) a client may be granted a subscription without
  * expiry, which the server then has to keep for good, and longer lifetimes can be granted
  * ([[WebhookSettings.withTtl]]). Every subscription is written when it is created and at each
  * refresh, and all of them are read once when the server starts.
  *
  * `save` and `delete` have ten seconds to answer; after that they are interrupted and count as
  * failed. The next write for the same id waits until that one has ended.
  *
  * One running server owns a store. Two that share one both deliver every event.
  *
  * A stored subscription contains the client's signing secret: protect it like a credential.
  */
trait WebhookStore:

  /** Everything saved and not deleted. */
  def load: Task[List[StoredWebhook]]

  /** Insert, or replace the one with the same [[StoredWebhook.id]]. A failure refuses the client's
    * request.
    */
  def save(webhook: StoredWebhook): Task[Unit]

  /** Delete the subscription `id`; not an error when there is none. */
  def delete(id: String): Task[Unit]

/** One webhook subscription, as a [[WebhookStore]] keeps it. Its endpoint was verified: only then
  * is a subscription created.
  *
  * @param secret
  *   the client's signing secret, `whsec_` and base64
  * @param expiresAt
  *   `None` for a subscription without expiry
  */
final case class StoredWebhook(
    id: String,
    principal: String,
    url: String,
    secret: String,
    event: String,
    arguments: Json.Obj,
    expiresAt: Option[Instant]
):

  /** Without the secret. */
  override def toString: String =
    s"StoredWebhook($id, $principal, $url, $event, expiresAt = $expiresAt)"
