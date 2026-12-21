package keg.contrib

import keg.main.Interceptor
import keg.model.{Accept, Route, Request, Response, RawResponse, WsResponse}
import java.io.OutputStream

class LoggingInterceptor extends Interceptor:

  override def intercept(
    request: Request,
    route: Route,
    next: Request => RawResponse
  ): RawResponse =
    scribe.info(s"Incoming request: ${request.method} ${request.path}")
    val response = next(request)
    response match
      case resp: Response[keg.model.Data] =>
        scribe.info(s"Response: ${resp.status} for ${request.method} ${request.path}")
        resp
      case wsResp: WsResponse =>
        scribe.info(s"WebSocket response for ${request.method} ${request.path}")
        wsResp

object TimingInterceptor:
  private val histogram = ustats.histogram(
    name = "http_request_duration_seconds",
    help = "Histogram of HTTP request durations in seconds",
    buckets = ustats.BucketDistribution.httpRequestDuration,
    labels = Seq("method", "path", "status", "route", "server")
  )

  private val KnownMethods = Set(
    "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "CONNECT", "TRACE"
  )
  private def methodLabel(m: String) = if KnownMethods.contains(m) then m else "_OTHER"

  // Websocket handshakes are labelled WEBSOCKET. A route that accepts
  // any method has no label of its own: its requests are labelled by method.
  private def routeLabel(accept: Accept): Option[String] = accept match
    case Accept.Method(m) => Some(methodLabel(m))
    case Accept.Websocket => Some("WEBSOCKET")
    case Accept.AnyMethod => None
  private def requestLabel(request: Request) =
    if request.isWebsocket then "WEBSOCKET" else methodLabel(request.method)

/** Measures how long requests take, in the histogram
  * `http_request_duration_seconds`.
  *
  * @param server the `server` label of the measurements: give each server, or
  *   each set of routes, its own, since the histogram is shared
  * @param initialRoutes routes to add to the histogram right away, so that it
  *   has them before they are first requested (e.g. the server's routes)
  */
class TimingInterceptor(server: String = "main", initialRoutes: Seq[Route] = Seq.empty) extends Interceptor:
  import TimingInterceptor.*

  for route <- initialRoutes; accept <- route.accepts; label <- routeLabel(accept) do
    histogram(label, route.path, "200", route.meta.function, server)

  def intercept(request: Request, route: Route, next: Request => RawResponse): RawResponse =
    val t0 = System.nanoTime()
    val response = next(request)

    response match
      case r: Response[keg.Data] =>
        r.copy(
          data = new keg.Data:
            def write(out: OutputStream): Unit =
              try
                r.data.write(out)
              finally
                val delta = (System.nanoTime() - t0) / 1E9
                histogram(
                  requestLabel(request),
                  route.path,
                  r.status.toString(),
                  route.meta.function,
                  server
                ).observe(delta)
            def contentLength: Option[Long] = r.data.contentLength
            def headers: Seq[(String, String)] = r.data.headers
        )
      case ws: WsResponse =>
        val delta = (System.nanoTime() - t0) / 1E9
        histogram(
          requestLabel(request),
          route.path,
          "101",
          route.meta.function,
          server
        ).observe(delta)
        ws

// a simple token-bucket rate limiter
case class RateLimiter(
  reqsPer: Long = 30,
  unitOfTime: java.time.temporal.TemporalUnit = java.time.temporal.ChronoUnit.MINUTES
) extends Interceptor:

  private class TokenBucket(var tokens: Long, var lastRefillTime: Long):
    val lock = java.util.concurrent.locks.ReentrantLock()

    def tryConsume(): Boolean =
      lock.lock()
      try
        refillIfNeeded()
        if tokens > 0 then
          tokens -= 1
          true
        else
          false
      finally
        lock.unlock()

    private def refillIfNeeded(): Unit =
      val now = System.currentTimeMillis()
      val refillIntervalMillis = unitOfTime.getDuration.toMillis / reqsPer
      if now - lastRefillTime >= refillIntervalMillis then
        val newTokens = ((now - lastRefillTime) / refillIntervalMillis).toLong
        tokens = math.min(tokens + newTokens, reqsPer)
        lastRefillTime = now

  private val cache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
    .expireAfterAccess(java.time.Duration.of(reqsPer, unitOfTime))
    .build[String, TokenBucket]()

  override def intercept(request: Request, route: Route, next: Request => RawResponse): RawResponse =
    val clientId = request.remoteIp.getHostAddress()
    val bucket = cache.get(clientId, _ => new TokenBucket(reqsPer, 0L))
    if bucket.tryConsume() then
      next(request)
    else
      Response(
        data = "Too Many Requests",
        status = 429,
        headers = Seq("Content-Type" -> "text/plain; charset=UTF-8")
      )

