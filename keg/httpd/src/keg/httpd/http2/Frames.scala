package keg.httpd
package http2

import java.io.IOException
import java.nio.charset.StandardCharsets.ISO_8859_1

/** Frame types and flags (RFC 9113 §6). */
private[httpd] object Frame:
  final val Data = 0x0
  final val HeadersType = 0x1
  final val Priority = 0x2
  final val RstStream = 0x3
  final val Settings = 0x4
  final val PushPromise = 0x5
  final val Ping = 0x6
  final val GoAway = 0x7
  final val WindowUpdate = 0x8
  final val Continuation = 0x9

  final val EndStream = 0x1
  final val Ack = 0x1
  final val EndHeaders = 0x4
  final val Padded = 0x8
  final val PriorityFlag = 0x20

  final val HeaderSize = 9

  /** SETTINGS_MAX_FRAME_SIZE's initial value: the largest frame we accept. */
  final val DefaultMaxSize = 16384

  final val DefaultWindow = 65535
  final val MaxWindow = Int.MaxValue

/** Setting identifiers (RFC 9113 §6.5.2). */
private[httpd] object Setting:
  final val HeaderTableSize = 0x1
  final val EnablePush = 0x2
  final val MaxConcurrentStreams = 0x3
  final val InitialWindowSize = 0x4
  final val MaxFrameSize = 0x5
  final val MaxHeaderListSize = 0x6
  /** RFC 8441: CONNECT with `:protocol`, e.g. websockets. */
  final val EnableConnectProtocol = 0x8

/** Error codes (RFC 9113 §7). */
private[httpd] object ErrorCode:
  final val NoError = 0x0
  final val ProtocolError = 0x1
  final val InternalError = 0x2
  final val FlowControlError = 0x3
  final val StreamClosed = 0x5
  final val FrameSizeError = 0x6
  final val RefusedStream = 0x7
  final val Cancel = 0x8
  final val CompressionError = 0x9
  final val EnhanceYourCalm = 0xb

/** A connection error (RFC 9113 §5.4.1): the connection is ended with
  * GOAWAY and this code.
  */
private[httpd] final class Http2Exception(val code: Int, message: String)
    extends IOException(message)

private[httpd] object Http2:
  /** The client's connection preface (RFC 9113 §3.4). */
  val Preface: Array[Byte] = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(ISO_8859_1)

  /** What follows the request line and empty header section of the preface,
    * when it is read by the HTTP/1.1 parser.
    */
  val PrefaceRest: Array[Byte] = "SM\r\n\r\n".getBytes(ISO_8859_1)

  /** A GOAWAY frame, for a connection that failed before it started. */
  def goAwayFrame(code: Int): Array[Byte] =
    val f = new Array[Byte](Frame.HeaderSize + 8)
    f(2) = 8
    f(3) = Frame.GoAway
    f(Frame.HeaderSize + 7) = code.toByte
    f

  /** Headers that only make sense for one HTTP/1.1 connection (RFC 9113
    * §8.2.2): a request with them is malformed, and they are left out of
    * responses.
    */
  val ConnectionSpecific: Set[String] =
    Set("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")
