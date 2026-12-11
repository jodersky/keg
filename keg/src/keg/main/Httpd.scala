package keg.main

import keg.model.{Cookie, Data, HttpExchangeResponse, RawResponse, Request, Response, Scope, WsResponse}
import keg.httpd as h
import keg.httpd.websocket.WebSocket

/** Conversions between keg and keg-httpd: requests, responses and listeners.
  * HTTPS listeners are supported on the JVM only.
  */
private[keg] object Httpd:

  /** keg's handler as an httpd handler: converts the request and the
    * response. The request's scope is closed once the response has been sent,
    * or handling it failed.
    */
  def handler(kegHandler: Request => RawResponse): (h.Request, h.Response) => Unit = (req, res) =>
    val pairs = Seq.newBuilder[(String, String)]
    req.headers().foreach((name, value) => pairs += name -> value)
    val headers = keg.util.MultiDict.fromPairs(pairs.result())

    // websockets over HTTP/2 are CONNECT requests (RFC 8441): keg routes them
    // as in HTTP/1.1
    val method =
      if req.method() == "CONNECT" && WebSocket.isRequest(req) then "GET" else req.method()

    val scope = Scope()
    val request = Request(
      method = method,
      target = req.target(),
      headers = headers,
      pathParams = Map.empty,
      remainingPathSegments = IndexedSeq.empty,
      cookies = Cookie.fromHeaderValue(headers.getAll("cookie").toSeq).map(c => c.name -> c).toMap,
      session = Map.empty,
      flash = Map.empty,
      body = options => req.body(options.maxSize, options.timeout, options.minRate),
      remoteIp = req.remoteAddress() match
        case a: java.net.InetSocketAddress => a.getAddress
        case _ => java.net.InetAddress.getLoopbackAddress, // only TCP listeners for now
      clientCertificate = Platform.httpdClientCertificate(req),
      scope = scope
    )

    val sent =
      try
        val response = kegHandler(request)
        response match
          case response: Response[Data] @unchecked => send(response, res)
          case ws: WsResponse => HttpdWs.serve(req, res, ws)
          case exchange: HttpExchangeResponse => exchange.exchange(req, res)
        response
      catch
        case e: Throwable =>
          scope.close(Scope.Outcome.Failed(e))
          throw e
    scope.close(Scope.Outcome.Completed(sent))

  private def send(response: Response[Data], res: h.Response): Unit =
    val data = response.data
    res.status(response.status)

    // Headers set on the response override those of the data with the same
    // name (e.g. a custom content-type).
    val overridden = response.headers.map(_._1.toLowerCase).toSet
    for (name, value) <- data.headers if !overridden(name.toLowerCase) do
      header(res, name, value)
    for (name, value) <- response.headers do
      header(res, name, value)

    for cookie <- response.cookies do
      res.header("set-cookie", Cookie.toHeaderValue(cookie))

    data.contentLength.foreach(res.contentLength)

    val out = res.body()
    data.write(out)
    out.close()

  /** Set a header, translating those that the server manages itself. */
  private def header(res: h.Response, name: String, value: String): Unit =
    name.toLowerCase match
      case "content-length" => value.trim.toLongOption.foreach(res.contentLength)
      case "connection" =>
        if value.split(',').exists(_.trim.equalsIgnoreCase("close")) then res.closeConnection()
      case "transfer-encoding" => // chosen by the server
      case _ => res.header(name, value)

  /** An httpd listener for a keg listener. Reads the key files of HTTPS
    * listeners.
    */
  def listener(listener: Listener): h.Listener = listener match
    case Listener.Http(host, port) => h.Listener.Tcp(host, port)
    case Listener.Https(host, port, key, cert, clientCa) =>
      h.Listener.Tcp(host, port, tls = Some(Platform.httpdTls(key, cert, clientCa)))

  /** The listeners as bound by the server: the actual addresses and ports
    * (e.g. for port 0).
    */
  def bound(server: h.HttpServer, listeners: Seq[Listener]): Seq[Listener] =
    server.boundAddresses.zip(listeners).collect:
      case (address: java.net.InetSocketAddress, listener) =>
        val host = address.getAddress match
          case ipv6: java.net.Inet6Address => compactIpv6(ipv6)
          case other => other.getHostAddress
        listener match
          case https: Listener.Https => https.copy(host = host, port = address.getPort)
          case _ => Listener.Http(host, address.getPort)

  private def compactIpv6(addr: java.net.Inet6Address): String =
    val bytes = addr.getAddress() // 16 bytes, big-endian
    val hextets = Array.tabulate(8)(i => ((bytes(2 * i) & 0xff) << 8) | (bytes(2 * i + 1) & 0xff))

    // Find the longest run of consecutive zero hextets, leftmost on tie
    var bestStart = -1
    var bestLen = 0
    var i = 0
    while i < 8 do
      if hextets(i) == 0 then
        var j = i
        while j < 8 && hextets(j) == 0 do j += 1
        val len = j - i
        if len > bestLen then
          bestLen = len
          bestStart = i
        i = j
      else
        i += 1

    if bestLen == 0 then
      hextets.map(_.toHexString).mkString(":")
    else
      val before = hextets.slice(0, bestStart).map(_.toHexString).mkString(":")
      val after  = hextets.slice(bestStart + bestLen, 8).map(_.toHexString).mkString(":")
      s"$before::$after"
