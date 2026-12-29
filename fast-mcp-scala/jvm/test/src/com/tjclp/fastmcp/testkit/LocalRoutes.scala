package com.tjclp.fastmcp.testkit

import zio.{Scope, ZIO}
import zio.http.*

/** [[LocalHost]] for zio-http routes driven in memory. */
object LocalRoutes:

  extension (routes: Routes[Any, Response])

    /** `runZIO` for a request that names `localhost` as its `Host` unless it states one. */
    def runLocal(request: Request): ZIO[Scope, Nothing, Response] =
      routes.runZIO(
        if request.rawHeader("host").nonEmpty then request
        else request.addHeader(Header.Custom("host", "localhost"))
      )
