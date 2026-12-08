package loadtest

/** keg on httpd, its endpoints are in KegApp.scala. */
object KegServer:
  def start(config: Config): Unit =
    kegapp.waitMillis = config.waitMillis
    scribe.Logger.root.clearHandlers().withHandler(minimumLevel = Some(scribe.Level.Warn)).replace()
    keg.Server(
      kegapp.routes,
      listeners = Seq(keg.Listener.Http("::", config.port)),
      debugMode = false,
      // fixed, avoids a warning at startup
      secrets = Seq("bG9hZHRlc3QtbG9hZHRlc3QtbG9hZHRlc3QtbG9hZHRlc3Q="),
      transport = keg.transport.httpd.HttpdTransport
    ).start()
