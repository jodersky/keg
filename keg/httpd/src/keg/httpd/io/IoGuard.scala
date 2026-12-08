package keg.httpd
package io

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*

/** Enforces a deadline on blocking reads or writes of a connection.
  *
  * Blocking socket operations have no timeout of their own (on the JVM,
  * SO_TIMEOUT doesn't apply to NIO channels). Instead, a [[Watchdog]]
  * periodically checks all guards, and calls `onExpire` when an operation has
  * been in progress past the deadline. `onExpire` must unblock the operation: closing the socket, or
  * shutting down its input (so that a response can still be sent). The
  * operation then fails or returns early, which is reported as a
  * [[java.net.SocketTimeoutException]].
  *
  * A guard can also enforce a minimum data rate (see [[DataRate]]): the bytes
  * transferred, divided by the time spent blocked in operations (time the
  * application spends elsewhere doesn't count), once the grace period has
  * passed. A violation is handled like an expired deadline.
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

  // minimum rate; single writer (the connection's thread), read by the watchdog
  @volatile private var minRate = 0L // bytes per second, 0: off
  @volatile private var graceNanos = 0L
  @volatile private var bytes = 0L // transferred since the rate was set
  @volatile private var blockedNanos = 0L // in completed operations, since then
  @volatile private var opStart = 0L
  @volatile private var opCredit = 0L
  @volatile private var reason = "deadline exceeded"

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

  /** Enforce a minimum rate from now on, counting from zero. */
  def setMinRate(rate: DataRate): Unit =
    minRate = 0 // so that the watchdog doesn't see a half-updated state
    bytes = 0
    blockedNanos = 0
    graceNanos = rate.grace.toNanos
    minRate = rate.bytesPerSecond

  /** Record bytes transferred by an operation. */
  def transferred(n: Long): Unit = bytes += n

  private def timeout() = new SocketTimeoutException(s"$what $reason")

  /** Run a blocking operation under the deadline and minimum rate.
    *
    * @param credit bytes the operation is expected to transfer, counted
    *   towards the rate while it is in progress. A blocking write reports its
    *   progress only when it completes, so it is credited with its length;
    *   otherwise a large write to a client that reads at an acceptable rate
    *   would fail. A read completes as soon as some bytes are available, and
    *   gets no credit.
    */
  inline def guard[A](credit: Long)(inline op: => A): A =
    val start = System.nanoTime()
    if hasDeadline && deadline - start <= 0 then throw timeout()
    opCredit = credit
    opStart = start
    active = true
    try
      val r = op
      if _expired then throw timeout() // e.g. EOF after shutdownInput
      r
    catch case e: IOException if _expired => throw timeout()
    finally
      active = false
      blockedNanos += System.nanoTime() - start

  /** Called by the watchdog. */
  def check(now: Long): Unit =
    if active && !_expired then
      if hasDeadline && now - deadline > 0 then expire("deadline exceeded")
      else
        val rate = minRate
        if rate > 0 then
          val blocked = blockedNanos + (now - opStart)
          if blocked > graceNanos then
            val required = rate.toDouble * (blocked - graceNanos) / 1e9
            if (bytes + opCredit).toDouble < required then expire(s"rate below $rate bytes/s")

  private def expire(why: String): Unit =
    reason = why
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

  private val thread = Platform.startThread("httpd-watchdog"):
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
