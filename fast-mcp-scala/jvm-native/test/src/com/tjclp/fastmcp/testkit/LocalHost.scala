package com.tjclp.fastmcp.testkit

/** The header lookup of an in-process HTTP request that arrives at `localhost`, as every request on
  * the wire names its server: a `Host` is added unless `headers` states one. Names in `headers` are
  * lower-case.
  */
object LocalHost:

  def lookup(headers: Map[String, String]): String => Option[String] =
    name => (Map("host" -> "localhost") ++ headers).get(name.toLowerCase)
