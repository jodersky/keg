package keg.main

import keg.model.HttpException
import java.io.InputStream

/** The request body as the endpoints see it: keg-httpd's exceptions for a
  * body that is too large or malformed become `HttpException`s.
  *
  * Exceptions for a client that is gone or too slow pass through, for the
  * server.
  */
private[keg] object BodyStream:

  def translate[A](f: => A): A =
    try f
    catch
      case e: keg.httpd.PayloadTooLargeException =>
        throw HttpException(413, s"Request body exceeds the maximum size of ${e.limit} bytes")
      case e: keg.httpd.MalformedRequestException =>
        throw HttpException(400, s"Malformed request body: ${e.getMessage}")

  def open(f: => InputStream): InputStream = new Wrapped(translate(f))

  private class Wrapped(in: InputStream) extends InputStream:
    override def read(): Int = translate(in.read())
    override def read(b: Array[Byte], off: Int, len: Int): Int = translate(in.read(b, off, len))
    override def skip(n: Long): Long = translate(in.skip(n))
    override def available(): Int = translate(in.available())
    override def close(): Unit = translate(in.close())
