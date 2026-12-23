package com.tjclp.fastmcp.server.webhook

/** A callback URL, taken apart once: what is checked is what is connected to and what is sent.
  *
  * @param raw
  *   the URL as the client wrote it, which identifies the subscription
  * @param host
  *   the host in lower case, an IPv6 address without its brackets
  * @param target
  *   the path and query, as they go into the request line
  */
private[fastmcp] final case class WebhookUrl private (
    raw: String,
    host: String,
    port: Int,
    target: String,
    address: Option[IpAddress]
):

  /** The `Host` header. */
  def authority: String =
    val name = if address.exists(!_.isV4) then s"[$host]" else host
    if port == WebhookUrl.HttpsPort then name else s"$name:$port"

private[fastmcp] object WebhookUrl:

  val HttpsPort: Int = 443
  private val MaxLength = 2048

  /** Parse an absolute `https` URL, or say what is wrong with it. Deliberately narrower than RFC
    * 3986: no user info, no fragment, nothing outside visible ASCII, no backslash. Two parsers that
    * read such a URL differently are how an address check is bypassed.
    */
  def parse(raw: String): Either[String, WebhookUrl] =
    if raw.length > MaxLength then Left(s"must not be longer than $MaxLength characters")
    else if raw.exists(c => c <= ' ' || c > '~' || c == '\\' || c == '"' || c == '<' || c == '>')
    then Left("must consist of URL characters")
    else if !raw.regionMatches(true, 0, "https://", 0, 8) then Left("must be an https URL")
    else if raw.contains('#') then Left("must not have a fragment")
    else
      val rest = raw.substring(8)
      val end = rest.indexWhere(c => c == '/' || c == '?') match
        case -1 => rest.length
        case at => at
      val authority = rest.substring(0, end)
      val target = rest.substring(end) match
        case path if path.startsWith("/") => path
        case query => s"/$query"
      if authority.contains('@') then Left("must not have user info")
      else
        for
          split <- splitPort(authority)
          (name, portText) = split
          port <- portText.fold[Either[String, Int]](Right(HttpsPort))(parsePort)
          host <- parseHost(name)
        yield WebhookUrl(raw, host._1, port, target, host._2)

  private def splitPort(authority: String): Either[String, (String, Option[String])] =
    if authority.startsWith("[") then
      authority.indexOf(']') match
        case -1 => Left("has a malformed host")
        case close =>
          val name = authority.substring(0, close + 1)
          authority.substring(close + 1) match
            case "" => Right((name, None))
            case port if port.startsWith(":") => Right((name, Some(port.substring(1))))
            case _ => Left("has a malformed host")
    else
      authority.indexOf(':') match
        case -1 => Right((authority, None))
        case at => Right((authority.substring(0, at), Some(authority.substring(at + 1))))

  private def parsePort(text: String): Either[String, Int] =
    Option
      .when(text.nonEmpty && text.length <= 5 && text.forall(c => c >= '0' && c <= '9'))(text.toInt)
      .filter(port => port >= 1 && port <= 65535)
      .toRight("has a malformed port")

  private def parseHost(name: String): Either[String, (String, Option[IpAddress])] =
    if name.startsWith("[") then
      val inner = name.substring(1, name.length - 1).toLowerCase
      IpAddress
        .parse(inner)
        .filter(!_.isV4)
        .map(address => (address.text, Some(address)))
        .toRight("has a malformed IPv6 address")
    else
      val host = name.toLowerCase
      val labels = host.split("\\.", -1).toList
      val wellFormed = host.length <= 253 && labels.forall(label =>
        label.nonEmpty && label.length <= 63 && !label.startsWith("-") && !label.endsWith("-") &&
          label.forall(c =>
            (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_'
          )
      )
      if !wellFormed then Left("has a malformed host")
      // `127.1`, `2130706433`, `0x7f.1`: some resolvers read these as addresses, others as names.
      else if labels.lastOption.exists(_.charAt(0).isDigit) then
        IpAddress
          .parse(host)
          .map(address => (host, Some(address)))
          .toRight("has a malformed IPv4 address")
      else Right((host, None))
