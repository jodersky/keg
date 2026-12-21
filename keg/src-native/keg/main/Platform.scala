package keg.main

object Platform:

  /** Start a thread for the httpd transport. A platform thread: on Scala
    * Native, a virtual thread blocked in a system call (e.g. a socket write)
    * holds on to its carrier, and carriers are limited.
    */
  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofPlatform().name(name).daemon(true).start(() => body)

  def httpdClientCertificate(req: keg.httpd.Request): Option[keg.model.ClientCertificate] = None

  /** Open a classpath resource, or null if there is none. Resources are only
    * available if they are embedded in the binary.
    */
  def openResource(path: String): keg.model.Static.Opened | Null =
    val in = getClass.getResourceAsStream(path)
    if in == null then null else keg.model.Static.Opened(in, None)
