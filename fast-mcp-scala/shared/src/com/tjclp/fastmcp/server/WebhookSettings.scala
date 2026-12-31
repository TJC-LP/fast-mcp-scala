package com.tjclp.fastmcp.server

import zio.*

import com.tjclp.fastmcp.server.webhook.WebhookTransport

/** Webhook delivery of the Events extension: `events/subscribe` and `events/unsubscribe`.
  *
  * {{{
  *   McpServerSettings(
  *     contextHeaders = Set("x-user"),
  *     events = EventSettings(webhooks = Some(WebhookSettings(ctx => ZIO.succeed(ctx.header("x-user")))))
  *   )
  * }}}
  *
  * The server sends requests to addresses its clients name, so a client must be known: `principal`
  * says who is calling, and without an answer the two methods refuse with `-32024`. Return an
  * identity something trustworthy established (a header an authenticating proxy sets and strips, a
  * verified token), never one the client merely claims. Subscriptions belong to it: whoever has the
  * same principal can end them.
  *
  * A value of this class is immutable; every builder method returns a new one.
  */
final class WebhookSettings private (
    private[fastmcp] val principal: McpContext => Task[Option[String]],
    private[fastmcp] val transport: WebhookTransport,
    private[fastmcp] val defaultTtl: Duration,
    private[fastmcp] val minTtl: Duration,
    private[fastmcp] val maxTtl: Duration,
    private[fastmcp] val store: Option[WebhookStore],
    private[fastmcp] val maxSubscriptions: Int,
    private[fastmcp] val maxPerPrincipal: Int,
    private[fastmcp] val maxSubscriptionBytes: Long,
    private[fastmcp] val maxPrincipalBytes: Long,
    private[fastmcp] val maxTotalBytes: Long,
    private[fastmcp] val maxInFlight: Int,
    private[fastmcp] val requestTimeout: Duration,
    private[fastmcp] val retryDelays: List[Duration],
    private[fastmcp] val allowsUrl: String => Boolean,
    private[fastmcp] val trustsUrl: String => Boolean,
    private[fastmcp] val privateAddresses: Boolean,
    private[fastmcp] val maxVerificationsPerPrincipal: Int,
    private[fastmcp] val maxVerificationsPerAddress: Int
):

  /** The lifetime of a subscription: what a client gets that suggests none, and the bounds of what
    * it is granted. One hour, one minute and one hour unless set. Without a store the subscriptions
    * are in memory and a restart loses them until their clients refresh, so keep `max` short.
    */
  def withTtl(
      default: Duration = defaultTtl,
      min: Duration = minTtl,
      max: Duration = maxTtl
  ): WebhookSettings =
    require(min.toMillis >= 1L, "the shortest lifetime must be at least one millisecond")
    require(
      default.compareTo(min) >= 0 && default.compareTo(max) <= 0,
      "the default lifetime must lie between the shortest and the longest"
    )
    copy(defaultTtl = default, minTtl = min, maxTtl = max)

  /** Keep the subscriptions across restarts, and grant one without expiry to a client that asks. */
  def withStore(store: WebhookStore): WebhookSettings = copy(store = Some(store))

  /** Subscriptions the server holds, in all and for one principal. 1024 and 64 unless set. One more
    * is refused with `-32025`. One that the event source ended counts until its endpoint was told,
    * or the retries of that are over.
    */
  def withMaxSubscriptions(total: Int, perPrincipal: Int): WebhookSettings =
    require(total >= 1 && perPrincipal >= 1, "the subscription limits must be at least 1")
    copy(maxSubscriptions = total, maxPerPrincipal = perPrincipal)

  /** Memory the subscriptions may keep of the requests that made them, above all their `arguments`:
    * for one subscription, for one principal and in all. 256 KiB, 4 MiB and 64 MiB unless set. The
    * size is an estimate of the heap, several times that of the JSON text when it is made of many
    * small values. A larger subscription is refused with `-32602`, one more than there is room for
    * with `-32025`. Subscriptions from the store are counted, and resumed whatever their size.
    */
  def withMaxSubscriptionBytes(
      perSubscription: Long,
      perPrincipal: Long,
      total: Long
  ): WebhookSettings =
    require(
      perSubscription >= 1L && perPrincipal >= perSubscription && total >= perPrincipal,
      "the memory limits must be at least 1, and each at least the one before it"
    )
    copy(
      maxSubscriptionBytes = perSubscription,
      maxPrincipalBytes = perPrincipal,
      maxTotalBytes = total
    )

  /** Endpoint verifications a minute: how many one principal may cause, and how many may reach one
    * address (an IPv6 /64 counts as one), whoever causes them. 5 and 10 unless set; one more is
    * refused with `-32025`. They keep clients from making the server flood somebody, so raise them
    * for clients you trust, or name their endpoints in [[withTrustedUrls]], which are not verified.
    * Give one principal less than an address may get, or it can use that up for the others. The
    * server counts at most 16384 a minute in all, and refuses what goes beyond.
    */
  def withVerificationLimits(perPrincipal: Int, perAddress: Int): WebhookSettings =
    require(
      perPrincipal >= 1 && perAddress >= perPrincipal,
      "the verification limits must be at least 1, and perAddress at least perPrincipal"
    )
    copy(maxVerificationsPerPrincipal = perPrincipal, maxVerificationsPerAddress = perAddress)

  /** How many events of one subscription are under way at once, those waiting for a retry included.
    * 16 unless set. The event source is not read further while they are.
    */
  def withMaxInFlight(maxInFlight: Int): WebhookSettings =
    require(maxInFlight >= 1, "maxInFlight must be at least 1")
    copy(maxInFlight = maxInFlight)

  /** How long one request may take. 5 seconds unless set. */
  def withRequestTimeout(timeout: Duration): WebhookSettings =
    require(timeout.toMillis >= 1L, "the request timeout must be at least one millisecond")
    copy(requestTimeout = timeout)

  /** The waits before each further attempt to deliver an event; after the last one it is given up.
    * 5 seconds, 30 seconds, 2 minutes and 5 minutes unless set: five attempts in about 8 minutes.
    */
  def withRetryDelays(delays: List[Duration]): WebhookSettings =
    require(delays.forall(!_.isNegative), "a retry delay must not be negative")
    copy(retryDelays = delays)

  /** Refuse with `-32024` every callback URL `allows` is false for. All are allowed unless set. */
  def withAllowedUrls(allows: String => Boolean): WebhookSettings = copy(allowsUrl = allows)

  /** Deliver to the callback URLs `trusts` is true for without asking the endpoint first. Use it
    * for endpoints you know want these deliveries. Any other endpoint must answer a challenge
    * before it is sent an event, so that nobody can subscribe somebody else's server.
    *
    * Compare whole origins, `https://hooks.example.com/` with its final slash: `startsWith` on less
    * also matches `https://hooks.example.com.attacker.net/`.
    */
  def withTrustedUrls(trusts: String => Boolean): WebhookSettings = copy(trustsUrl = trusts)

  /** Also deliver to addresses that are not globally routable: loopback, private and link-local
    * networks. A client can then make the server send requests into its own network. Only for a
    * server whose clients are all trusted with that, together with [[withAllowedUrls]].
    */
  def withPrivateAddresses: WebhookSettings = copy(privateAddresses = true)

  private def copy(
      defaultTtl: Duration = defaultTtl,
      minTtl: Duration = minTtl,
      maxTtl: Duration = maxTtl,
      store: Option[WebhookStore] = store,
      maxSubscriptions: Int = maxSubscriptions,
      maxPerPrincipal: Int = maxPerPrincipal,
      maxSubscriptionBytes: Long = maxSubscriptionBytes,
      maxPrincipalBytes: Long = maxPrincipalBytes,
      maxTotalBytes: Long = maxTotalBytes,
      maxInFlight: Int = maxInFlight,
      requestTimeout: Duration = requestTimeout,
      retryDelays: List[Duration] = retryDelays,
      allowsUrl: String => Boolean = allowsUrl,
      trustsUrl: String => Boolean = trustsUrl,
      privateAddresses: Boolean = privateAddresses,
      maxVerificationsPerPrincipal: Int = maxVerificationsPerPrincipal,
      maxVerificationsPerAddress: Int = maxVerificationsPerAddress
  ): WebhookSettings =
    new WebhookSettings(
      principal,
      transport,
      defaultTtl,
      minTtl,
      maxTtl,
      store,
      maxSubscriptions,
      maxPerPrincipal,
      maxSubscriptionBytes,
      maxPrincipalBytes,
      maxTotalBytes,
      maxInFlight,
      requestTimeout,
      retryDelays,
      allowsUrl,
      trustsUrl,
      privateAddresses,
      maxVerificationsPerPrincipal,
      maxVerificationsPerAddress
    )

object WebhookSettings:

  /** @param principal
    *   who is calling, from the request's context; see [[WebhookSettings]]. It is asked for every
    *   `events/` request that names an event type, and the answer is `McpContext.principal` in the
    *   event sources.
    */
  def apply(principal: McpContext => Task[Option[String]])(using
      transport: WebhookTransport
  ): WebhookSettings =
    new WebhookSettings(
      principal,
      transport,
      defaultTtl = 1.hour,
      minTtl = 1.minute,
      maxTtl = 1.hour,
      store = None,
      maxSubscriptions = 1024,
      maxPerPrincipal = 64,
      maxSubscriptionBytes = 256L * 1024,
      maxPrincipalBytes = 4L * 1024 * 1024,
      maxTotalBytes = 64L * 1024 * 1024,
      maxInFlight = 16,
      requestTimeout = 5.seconds,
      retryDelays = List(5.seconds, 30.seconds, 2.minutes, 5.minutes),
      allowsUrl = _ => true,
      trustsUrl = _ => false,
      privateAddresses = false,
      maxVerificationsPerPrincipal = 5,
      maxVerificationsPerAddress = 10
    )
