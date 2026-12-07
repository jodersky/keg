package keg.httpd

import java.io.{IOException, OutputStream}
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*

/** Enforces a deadline on writes to a connection.
  *
  * Blocking socket writes have no timeout in Java (SO_TIMEOUT only applies to
  * reads). Instead, a [[Watchdog]] periodically checks all guards, and calls
  * `onExpire` (which closes the socket) when a write has been in progress past
  * the deadline. The blocked write then fails, and is reported as a
  * [[java.net.SocketTimeoutException]].
  */
private[httpd] final class WriteGuard(onExpire: () => Unit):
  @volatile private var hasDeadline = false
  @volatile private var deadline = 0L // System.nanoTime based
  @volatile private var writing = false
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

  /** Run a write, under the deadline. */
  inline def guard[A](inline write: => A): A =
    if hasDeadline && deadline - System.nanoTime() <= 0 then
      throw new SocketTimeoutException("write deadline exceeded")
    writing = true
    try write
    catch
      case e: IOException if _expired =>
        throw new SocketTimeoutException("write deadline exceeded")
    finally writing = false

  /** Called by the watchdog. */
  def check(now: Long): Unit =
    if writing && hasDeadline && now - deadline > 0 && !_expired then
      _expired = true
      onExpire()

/** The connection's socket output, with writes under a [[WriteGuard]]. */
private[httpd] final class GuardedOutputStream(out: OutputStream, guard: WriteGuard)
    extends OutputStream:
  def write(b: Int): Unit = guard.guard(out.write(b))
  override def write(b: Array[Byte], off: Int, len: Int): Unit = guard.guard(out.write(b, off, len))
  override def flush(): Unit = guard.guard(out.flush())
  override def close(): Unit = out.close()

/** Periodically checks registered write guards. */
private[httpd] final class Watchdog(interval: FiniteDuration = 1.second):
  private val guards = ConcurrentHashMap.newKeySet[WriteGuard]()
  @volatile private var running = true

  private val thread = Thread.ofVirtual().name("httpd-watchdog").start: () =>
    while running do
      try Thread.sleep(interval.toMillis)
      catch case _: InterruptedException => ()
      val now = System.nanoTime()
      guards.forEach(_.check(now))

  def register(g: WriteGuard): Unit = guards.add(g)
  def unregister(g: WriteGuard): Unit = guards.remove(g)

  def stop(): Unit =
    running = false
    thread.interrupt()
