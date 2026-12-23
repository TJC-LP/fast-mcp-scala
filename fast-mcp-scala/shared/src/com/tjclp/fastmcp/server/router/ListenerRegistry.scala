package com.tjclp.fastmcp.server.router

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import scala.collection.immutable.VectorMap

import zio.*

/** Something a listener can be told has changed: a `kind` and a `key` within it. The registry knows
  * nothing else about it; whoever opens a listener decides what a topic is rendered as when it is
  * delivered ([[ChangeHub]] for the MCP change notifications).
  */
private[fastmcp] final case class Topic(kind: String, key: String)

private[fastmcp] object Topic:
  val ToolsList: Topic = Topic("tools/list", "")
  val PromptsList: Topic = Topic("prompts/list", "")
  val ResourcesList: Topic = Topic("resources/list", "")
  val EventsList: Topic = Topic("events/list", "")

  private val ResourceKind = "resource"
  private val TaskKind = "task"

  def resource(uri: String): Topic = Topic(ResourceKind, uri)
  def task(taskId: String): Topic = Topic(TaskKind, taskId)

  /** The URI of a [[resource]] topic. */
  def resourceUri(topic: Topic): Option[String] =
    Option.when(topic.kind == ResourceKind)(topic.key)

  /** The task id of a [[task]] topic. */
  def taskId(topic: Topic): Option[String] =
    Option.when(topic.kind == TaskKind)(topic.key)

/** The topics a listener has been told about and has not delivered yet, in the order they were
  * first marked.
  *
  * A topic is held ONCE however often it is marked: what is delivered for it is "this changed", and
  * that is as true after ten changes as after one. So the set never holds more than the listener's
  * topics, nothing is ever dropped from it, and a listener that cannot keep up is told once, when
  * it catches up, about each thing that changed meanwhile.
  */
private[fastmcp] final class PendingTopics:

  private val pending = new AtomicReference(VectorMap.empty[Topic, Unit])

  /** Mark `topic`; false when it was pending already. */
  def mark(topic: Topic): Boolean =
    @scala.annotation.tailrec
    def loop(): Boolean =
      val current = pending.get()
      if current.contains(topic) then false
      else if pending.compareAndSet(current, current.updated(topic, ())) then true
      else loop()
    loop()

  /** Everything pending, which is no longer pending afterwards. */
  def takeAll(): Chunk[Topic] =
    val taken = pending.getAndSet(VectorMap.empty)
    if taken.isEmpty then Chunk.empty else Chunk.fromIterable(taken.keys)

  def isEmpty: Boolean = pending.get().isEmpty
  def size: Int = pending.get().size

/** A long-lived request the server pushes to: one `subscriptions/listen` stream. The request's own
  * handler fiber waits on [[take]] and writes what it gets to its reply stream; publishers only
  * mark topics and never wait for it.
  */
private[fastmcp] final class Listener private[router] (
    val id: Long,
    val clientKey: String,
    val topics: Set[Topic],
    // One slot, sliding: a wake-up is "look again", and one is as good as many.
    signal: Queue[Unit]
):
  private val pending = new PendingTopics
  private val ended = new AtomicReference(Option.empty[Listener.End])

  private[router] def offer(topic: Topic): UIO[Unit] =
    if topics.contains(topic) then ZIO.succeed(pending.mark(topic)) *> signal.offer(()).unit
    else ZIO.unit

  /** End the stream from the server's side: [[take]] returns `end` from now on. The first call
    * decides how.
    */
  def end(end: Listener.End): UIO[Unit] =
    ZIO.succeed(ended.compareAndSet(None, Some(end))) *> signal.offer(()).unit

  /** Wait until a topic is pending or the listener was ended. An end wins over pending topics:
    * whoever ended the stream decided that nothing more is sent on it.
    */
  def take: UIO[Either[Listener.End, Chunk[Topic]]] =
    signal.take *> ZIO.suspendSucceed {
      ended.get() match
        case Some(end) => ZIO.succeed(Left(end))
        case None =>
          val batch = pending.takeAll()
          if batch.isEmpty then take else ZIO.succeed(Right(batch))
    }

  /** Topics marked and not yet taken (test seam). */
  def pendingCount: Int = pending.size

private[fastmcp] object Listener:

  /** How a stream ends when the server ends it. */
  enum End:
    /** With the request's result, so the client knows the subscription closed cleanly. */
    case Graceful

    /** Without a reply: the client can no longer read one. */
    case Abrupt

/** A receiver that is not a request: a legacy session with an out-of-request channel. It has no
  * handler fiber waiting, so a fiber is started when something becomes pending and ends when
  * nothing is; a publisher never waits for the session's channel.
  */
private[router] final class Attached(
    accepts: Topic => UIO[Boolean],
    deliver: Chunk[Topic] => UIO[Unit]
):
  private val pending = new PendingTopics
  private val draining = new AtomicBoolean(false)

  def offer(topic: Topic): UIO[Unit] =
    accepts(topic).flatMap { accepted =>
      if accepted && pending.mark(topic) then kick else ZIO.unit
    }

  private def kick: UIO[Unit] =
    ZIO.suspendSucceed {
      if draining.compareAndSet(false, true) then
        // `forkDaemon`: nobody waits for this fiber, and it must not end with the publisher's.
        // If it is stopped from outside (the session's channel shut down under a waiting offer),
        // the flag is given back so that a later change does not find it set for ever.
        drain.onError(_ => ZIO.succeed(draining.set(false))).forkDaemon.unit
      else ZIO.unit
    }

  private def drain: UIO[Unit] =
    ZIO.suspendSucceed {
      val batch = pending.takeAll()
      if batch.nonEmpty then deliver(batch) *> drain
      else
        draining.set(false)
        // A topic marked between the empty read and the reset found the flag set and started
        // nothing: look once more.
        if !pending.isEmpty && draining.compareAndSet(false, true) then drain else ZIO.unit
    }

/** The long-lived streams of one server and what each of them wants to hear about.
  *
  * Owned by the server, not by a router: a router is built per run, and a publisher holds the
  * server. Two kinds of receiver:
  *   - a [[Listener]], opened by a streamed request (`subscriptions/listen`) for a fixed set of
  *     topics. Listeners are counted, per server and per client, and [[open]] refuses one beyond
  *     either cap;
  *   - an attached receiver ([[attach]]), keyed by its owner, for a connection that receives
  *     without a request of its own (a legacy session). Its owner is already bounded by its
  *     transport (one stdio connection, the legacy session store), so it is not counted here.
  *
  * [[publish]] marks the topic as pending on every receiver that wants it and returns: it never
  * waits for a client and cannot fail. A receiver holds a pending topic once ([[PendingTopics]]),
  * so what the registry keeps for a receiver is bounded by that receiver's own topics.
  *
  * It knows nothing about MCP notifications: another streamed method can open listeners on topics
  * of its own.
  */
private[fastmcp] final class ListenerRegistry(maxListeners: Int, maxListenersPerClient: Int):
  import ListenerRegistry.*

  private val state = new AtomicReference(State(0L, Map.empty, Map.empty, Map.empty))

  /** Open a listener for `topics`. `clientKey` is the transport's client identity (`None` when it
    * has none: those requests share one bucket). Pair it with [[close]] as one acquire/release.
    */
  def open(clientKey: Option[String], topics: Set[Topic]): UIO[Either[Refusal, Listener]] =
    Queue.sliding[Unit](1).flatMap { signal =>
      ZIO.succeed {
        val key = clientKey.getOrElse(AnonymousClient)
        @scala.annotation.tailrec
        def admit(): Either[Refusal, Listener] =
          val current = state.get()
          val held = current.perClient.getOrElse(key, 0)
          if current.listeners.size >= maxListeners then Left(Refusal.ServerFull(maxListeners))
          else if held >= maxListenersPerClient then Left(Refusal.ClientFull(maxListenersPerClient))
          else
            val listener = new Listener(current.nextId, key, topics, signal)
            val next = current.copy(
              nextId = current.nextId + 1,
              listeners = current.listeners.updated(listener.id, listener),
              perClient = current.perClient.updated(key, held + 1)
            )
            if state.compareAndSet(current, next) then Right(listener) else admit()
        admit()
      }
    }

  /** Remove a listener. Idempotent. */
  def close(listener: Listener): UIO[Unit] =
    ZIO.succeed {
      val _ = state.updateAndGet { current =>
        if !current.listeners.contains(listener.id) then current
        else
          val held = current.perClient.getOrElse(listener.clientKey, 1) - 1
          current.copy(
            listeners = current.listeners - listener.id,
            perClient =
              if held <= 0 then current.perClient - listener.clientKey
              else current.perClient.updated(listener.clientKey, held)
          )
      }
    }

  /** Attach a receiver for `owner` unless it has one; true when this call attached it. `accepts` is
    * asked each time a topic is published (the owner's interests may change); `deliver` is run by
    * the receiver's own fiber, one batch at a time, and may wait for the owner's channel.
    */
  def attach(
      owner: AnyRef,
      accepts: Topic => UIO[Boolean],
      deliver: Chunk[Topic] => UIO[Unit]
  ): UIO[Boolean] =
    ZIO.succeed {
      @scala.annotation.tailrec
      def insert(): Boolean =
        val current = state.get()
        if current.attached.contains(owner) then false
        else
          val next =
            current.copy(attached = current.attached.updated(owner, Attached(accepts, deliver)))
          if state.compareAndSet(current, next) then true else insert()
      insert()
    }

  /** Remove `owner`'s receiver. Idempotent. */
  def detach(owner: AnyRef): UIO[Unit] =
    ZIO.succeed {
      val _ = state.updateAndGet(current => current.copy(attached = current.attached - owner))
    }

  /** Tell every receiver that wants `topic` that it changed. Returns once they are marked. */
  def publish(topic: Topic): UIO[Unit] =
    ZIO.suspendSucceed {
      val current = state.get()
      if current.listeners.isEmpty && current.attached.isEmpty then ZIO.unit
      else
        ZIO.foreachDiscard(current.listeners.values)(_.offer(topic)) *>
          ZIO.foreachDiscard(current.attached.values)(_.offer(topic))
    }

  /** End every open listener (`subscriptions/listen` answers with its result and the stream
    * closes). Attached receivers are left alone: they end with their owner.
    */
  def endAll(end: Listener.End): UIO[Unit] =
    ZIO.suspendSucceed(ZIO.foreachDiscard(state.get().listeners.values)(_.end(end)))

  /** Open listeners. */
  def listenerCount: Int = state.get().listeners.size

  /** Attached receivers. */
  def attachedCount: Int = state.get().attached.size

  /** The open listeners (test seam). */
  def listeners: List[Listener] = state.get().listeners.values.toList

private[fastmcp] object ListenerRegistry:

  /** The bucket of requests whose transport reports no client identity. */
  private val AnonymousClient = ""

  private final case class State(
      nextId: Long,
      listeners: Map[Long, Listener],
      // Keyed by the owner itself: a `Session` has identity equality.
      attached: Map[AnyRef, Attached],
      perClient: Map[String, Int]
  )

  /** Why [[ListenerRegistry.open]] refused. */
  enum Refusal:
    case ServerFull(max: Int)
    case ClientFull(max: Int)
