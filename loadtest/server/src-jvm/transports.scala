package loadtest

val transports: Map[String, keg.transport.Transport] = Map(
  "undertow" -> keg.transport.UndertowTransport,
  "uhttp" -> keg.transport.uhttp.UhttpTransport,
  "httpd" -> keg.transport.httpd.HttpdTransport
)

val defaultTransport = "undertow"
