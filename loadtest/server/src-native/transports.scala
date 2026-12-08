package loadtest

val transports: Map[String, keg.transport.Transport] = Map(
  "uhttp" -> keg.transport.uhttp.UhttpTransport,
  "httpd" -> keg.transport.httpd.HttpdTransport
)

val defaultTransport = "httpd"
