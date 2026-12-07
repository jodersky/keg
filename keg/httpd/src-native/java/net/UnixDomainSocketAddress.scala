package java.net

import java.nio.file.{Path, Paths}

/** The JDK's Unix domain socket address, which Scala Native's library lacks
  * (as of 0.5.12). Provided so that code using httpd's Unix listeners is the
  * same on both platforms. Remove once Scala Native has it.
  */
final class UnixDomainSocketAddress private (path: Path) extends SocketAddress:
  def getPath(): Path = path
  override def equals(other: Any): Boolean = other match
    case u: UnixDomainSocketAddress => u.getPath() == path
    case _ => false
  override def hashCode(): Int = path.hashCode()
  override def toString(): String = path.toString

object UnixDomainSocketAddress:
  def of(path: Path): UnixDomainSocketAddress = new UnixDomainSocketAddress(path)
  def of(path: String): UnixDomainSocketAddress = of(Paths.get(path))
