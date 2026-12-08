package loadtest

import java.io.{FileOutputStream, PrintStream}
import java.lang.management.ManagementFactory
import scala.jdk.CollectionConverters.*

/** JVM statistics the load test runner can't read from outside the process.
  * With BENCH_STATS set to a path, a line is appended to it every 100 ms:
  *
  * {{{
  * <epoch millis> <bytes allocated> <GC count> <GC millis>
  * }}}
  *
  * all cumulative since the JVM started. The bytes allocated are those of all
  * platform threads, which includes the carriers of virtual threads.
  */
object Stats:
  def start(): Unit =
    val path = System.getenv("BENCH_STATS")
    if path != null && path.nonEmpty then
      val out = PrintStream(FileOutputStream(path, true), true)
      val threads = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
      val gcs = ManagementFactory.getGarbageCollectorMXBeans.asScala.toSeq
      val t = Thread.ofPlatform().daemon().name("bench-stats").start: () =>
        while true do
          val gcCount = gcs.map(_.getCollectionCount.max(0)).sum
          val gcTime = gcs.map(_.getCollectionTime.max(0)).sum
          out.println(s"${System.currentTimeMillis()} ${threads.getTotalThreadAllocatedBytes} $gcCount $gcTime")
          Thread.sleep(100)
