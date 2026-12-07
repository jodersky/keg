package keg.httpd

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*

/** Enforces a deadline on blocking reads or writes of a connection.
  *
  * Blocking channel operations have no timeout in Java (SO_TIMEOUT doesn't
  * apply to channels). Instead, a [[Watchdog]] periodically checks all guards,
  * and calls `onExpire` when an operation has been in progress past the
  * deadline. `onExpire` must unblock the operation: closing the channel, or
  * shutting down its input (so that a response can still be sent). The
  * operation then fails or returns early, which is reported as a
  * [[java.net.SocketTimeoutException]].
  *
  * A connection has one guard for reads and one for writes.
  *
  * @param what "read" or "write", for error messages
  */
private[httpd] final class IoGuard(what: String, onExpire: () => Unit):
  @volatile private var hasDeadline = false
  @volatile private var deadline = 0L // System.nanoTime based
  @volatile private var active = false
  @volatile private var _expired = false

  def expired: Boolean = _expired

  def setDeadline(nanos: Long): Unit =
    deadline = nanos
    hasDeadline = true

  def clearDeadline(): Unit = hasDeadline = false

  /** Set the deadline from a timeout counted from now. */
  def setTimeout(timeout: Duration): Unit = timeout match
    case d: FiniteDuration =>
      val nanos = d.toNanos
      if nanos > Long.MaxValue / 4 then clearDeadline()
      else setDeadline(System.nanoTime() + nanos)
    case Duration.Inf => clearDeadline()
    case _ => setDeadline(System.nanoTime())

  private def timeout() = new SocketTimeoutException(s"$what deadline exceeded")

  /** Run a blocking operation under the deadline. */
  inline def guard[A](inline op: => A): A =
    if hasDeadline && deadline - System.nanoTime() <= 0 then throw timeout()
    active = true
    try
      val r = op
      if _expired then throw timeout() // e.g. EOF after shutdownInput
      r
    catch case e: IOException if _expired => throw timeout()
    finally active = false

  /** Called by the watchdog. */
  def check(now: Long): Unit =
    if active && hasDeadline && now - deadline > 0 && !_expired then
      _expired = true
      onExpire()

private[httpd] object IoGuard:
  /** A guard that is never checked, e.g. for tests. Deadlines are still
    * checked before each operation.
    */
  def unchecked(what: String = "io"): IoGuard = IoGuard(what, () => ())

/** Periodically checks registered guards. */
private[httpd] final class Watchdog(interval: FiniteDuration = 100.millis):
  private val guards = ConcurrentHashMap.newKeySet[IoGuard]()
  @volatile private var running = true

  private val thread = Thread.ofVirtual().name("httpd-watchdog").start: () =>
    while running do
      try Thread.sleep(interval.toMillis)
      catch case _: InterruptedException => ()
      val now = System.nanoTime()
      guards.forEach(_.check(now))

  def register(g: IoGuard): Unit = guards.add(g)
  def unregister(g: IoGuard): Unit = guards.remove(g)

  def stop(): Unit =
    running = false
    thread.interrupt()
