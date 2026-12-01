package keg.model

/** Upgrade the request to a websocket connection.
  *
  * Once the handshake completes, `handler` is run on its own (virtual) thread
  * with the connection. When the handler function returns, the connection is
  * closed. See [[WsConnection]].
  */
class WsResponse(
    val handler: WsConnection => Unit,
    val settings: Ws.Settings = Ws.Settings()
)
