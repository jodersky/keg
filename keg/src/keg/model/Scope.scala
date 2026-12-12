package keg.model

/** The lifetime of a request: actions to run once the request is done.
  *
  * A request is done once its response has been sent completely: the body
  * written to the connection, the websocket session ended, or the exchange
  * function returned. Or once handling it failed, e.g. because the client went
  * away. The actions then run on the request's thread, the last registered
  * first.
  *
  * Use it to release what must outlive the handler, since the response is only
  * sent after the handler returned:
  *
  * ```scala
  * val download: Request => Response[Data] = req =>
  *   val tmp = os.temp(render(req))
  *   req.scope.defer(os.remove(tmp))
  *   Response(os.read.stream(tmp))
  * ```
  *
  * or, in an interceptor, to measure the whole request, including sending the
  * response:
  *
  * ```scala
  * val start = System.nanoTime()
  * req.scope.onClose(outcome => metrics.record(endpoint, System.nanoTime() - start, outcome))
  * next(req)
  * ```
  *
  * Actions can be registered from any thread. Actions should be quick: the
  * connection only serves its next request once they have run. An action that
  * throws is logged; the other actions still run.
  */
final class Scope:
  private val lock = java.util.concurrent.locks.ReentrantLock()
  private var actions: List[Scope.Outcome => Unit] = Nil
  private var result: Scope.Outcome | Null = null

  /** Run `action` once the request is done. If it is done already, the action
    * runs right away.
    */
  def defer(action: => Unit): Unit = onClose(_ => action)

  /** Run `action` once the request is done, with how it ended. If it is done
    * already, the action runs right away.
    */
  def onClose(action: Scope.Outcome => Unit): Unit =
    lock.lock()
    val done =
      try
        if result == null then actions = action :: actions
        result
      finally lock.unlock()
    done match
      case null =>
      case outcome: Scope.Outcome =>
        scribe.warn("An action was registered after the request was done: running it now")
        Scope.run(action, outcome)

  /** End the scope: run the actions, the last registered first. Called by the
    * server once the request is done; later calls do nothing.
    */
  def close(outcome: Scope.Outcome): Unit =
    lock.lock()
    val registered =
      try
        if result != null then Nil
        else
          result = outcome
          val a = actions
          actions = Nil
          a
      finally lock.unlock()
    for action <- registered do Scope.run(action, outcome)

object Scope:

  /** How a request ended. */
  enum Outcome:

    /** The response was sent completely. It is the response as sent, after
      * `handleError` and session cookies.
      */
    case Completed(response: RawResponse)

    /** Handling the request failed, e.g. the client went away while the
      * response was sent, or `handleError` threw.
      */
    case Failed(error: Throwable)

  private def run(action: Outcome => Unit, outcome: Outcome): Unit =
    try action(outcome)
    catch
      case scala.util.control.NonFatal(e) =>
        scribe.error("An action run at the end of a request failed", e)
