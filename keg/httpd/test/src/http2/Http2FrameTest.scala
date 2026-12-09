package keg.httpd
package http2

import keg.httpd.ServerTest.{echo, port, withServer}
import utest.*
import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import Frame.*
import ErrorCode.*

/** HTTP/2 at the frame level, with a client written here. */
object Http2FrameTest extends TestSuite:

  final case class F(tpe: Int, flags: Int, id: Int, payload: Array[Byte]):
    def int(off: Int): Int = Http2Connection.readInt(payload, off)
    def has(flag: Int): Boolean = (flags & flag) != 0
    override def toString = s"F(type $tpe, flags $flags, stream $id, ${payload.length} bytes)"

  final case class Reply(fields: Seq[(String, String)], body: String, trailers: Seq[(String, String)]):
    def status: String = fields.find(_._1 == ":status").get._2
    def header(name: String): Option[String] = fields.find(_._1 == name).map(_._2)

  class Client(port: Int, settings: Seq[(Int, Int)] = Nil, preface: Boolean = true, timeout: Int = 5000):
    val socket = Socket("127.0.0.1", port)
    socket.setSoTimeout(timeout)
    val in = DataInputStream(socket.getInputStream)
    val out: OutputStream = socket.getOutputStream
    private val encoder = HpackEncoder()
    private val decoder = HpackDecoder()

    /** The server's settings. */
    val serverSettings: Map[Int, Int] =
      if !preface then Map.empty
      else
        out.write(Http2.Preface)
        settingsFrame(settings*)
        // the server's SETTINGS (and connection WINDOW_UPDATE), then the ACK
        val s = read()
        assert(s.tpe == Settings && !s.has(Ack))
        frame(Settings, Ack, 0)
        (0 until s.payload.length / 6).map(i =>
          (((s.payload(6 * i) & 0xff) << 8) | (s.payload(6 * i + 1) & 0xff)) -> s.int(6 * i + 2)
        ).toMap

    def close(): Unit = socket.close()

    def frame(tpe: Int, flags: Int, id: Int, payload: Array[Byte] = Array.emptyByteArray): Unit =
      val h = new Array[Byte](9)
      h(0) = (payload.length >>> 16).toByte
      h(1) = (payload.length >>> 8).toByte
      h(2) = payload.length.toByte
      h(3) = tpe.toByte
      h(4) = flags.toByte
      Http2Connection.writeInt(h, 5, id)
      out.write(h)
      // (Scala Native's sockets fail to write an empty array)
      if payload.nonEmpty then out.write(payload)
      out.flush()

    def settingsFrame(settings: (Int, Int)*): Unit =
      val p = new Array[Byte](6 * settings.size)
      for ((k, v), i) <- settings.zipWithIndex do
        p(6 * i) = (k >>> 8).toByte
        p(6 * i + 1) = k.toByte
        Http2Connection.writeInt(p, 6 * i + 2, v)
      frame(Settings, 0, 0, p)

    def int(v: Int): Array[Byte] =
      val p = new Array[Byte](4)
      Http2Connection.writeInt(p, 0, v)
      p

    def block(fields: Seq[(String, String)]): Array[Byte] =
      val b = ByteBuilder()
      encoder.begin(b)
      for (n, v) <- fields do encoder.field(b, n, v)
      b.toArray

    def headers(id: Int, fields: Seq[(String, String)], end: Boolean = true): Unit =
      frame(HeadersType, EndHeaders | (if end then EndStream else 0), id, block(fields))

    def request(id: Int, method: String = "GET", path: String = "/", extra: Seq[(String, String)] = Nil, end: Boolean = true): Unit =
      headers(id, Seq(":method" -> method, ":scheme" -> "http", ":path" -> path, ":authority" -> "x") ++ extra, end)

    def data(id: Int, s: String, end: Boolean = true): Unit = data(id, s.getBytes(ISO_8859_1), end)

    def data(id: Int, b: Array[Byte], end: Boolean): Unit =
      frame(Data, if end then EndStream else 0, id, b)

    /** Read DATA on stream `id` until `n` bytes have come. */
    def readData(id: Int, n: Int): Array[Byte] =
      val b = new java.io.ByteArrayOutputStream
      while b.size < n do
        val f = next()
        assert(f.tpe == Data && f.id == id)
        b.write(f.payload)
      b.toByteArray

    def windowUpdate(id: Int, n: Int): Unit = frame(WindowUpdate, 0, id, int(n))

    /** The next frame. */
    def read(): F =
      val h = new Array[Byte](9)
      in.readFully(h)
      val len = ((h(0) & 0xff) << 16) | ((h(1) & 0xff) << 8) | (h(2) & 0xff)
      val p = new Array[Byte](len)
      in.readFully(p)
      F(h(3) & 0xff, h(4) & 0xff, Http2Connection.readInt(h, 5) & 0x7fffffff, p)

    /** The next frame that isn't connection housekeeping. */
    def next(): F =
      var f = read()
      while (f.tpe == Settings || f.tpe == WindowUpdate) && (f.id == 0 || f.tpe == Settings) do f = read()
      f

    def decode(f: F): Seq[(String, String)] =
      val b = Seq.newBuilder[(String, String)]
      decoder.decode(f.payload, 0, f.payload.length)((n, v) => b += n -> v)
      b.result()

    /** Read the response on stream `id`. Other streams' frames are dropped. */
    def response(id: Int): Reply =
      var fields = Seq.empty[(String, String)]
      var trailers = Seq.empty[(String, String)]
      val body = new StringBuilder
      var done = false
      while !done do
        val f = next()
        if f.id == id then
          f.tpe match
            case HeadersType =>
              val h = decode(f)
              if fields.isEmpty || fields.exists(_ == ":status" -> "100") then fields = h
              else trailers = h
            case Data => body ++= new String(f.payload, ISO_8859_1)
            case RstStream => throw new java.io.IOException(s"reset: ${f.int(0)}")
            case _ =>
          done = f.has(EndStream)
      Reply(fields, body.result(), trailers)

    def expectGoAway(code: Int): F =
      var f = next()
      while f.tpe != GoAway do f = next()
      assert(f.int(4) == code)
      f

    def expectReset(id: Int, code: Int): Unit =
      var f = next()
      while !(f.tpe == RstStream && f.id == id) do f = next()
      assert(f.int(0) == code)

    /** The connection is closed (after anything still in flight). */
    def expectEnd(): Unit =
      try while true do read()
      catch case _: EOFException | _: java.net.SocketException => ()

  def withH2[A](handler: (Request, Response) => Unit = echo, config: ServerConfig = ServerConfig())(
    f: HttpServer => A
  ): A = withServer(handler, config)(f)

  val tests = Tests:

    test("requests"):
      test("GET"):
        withH2(): server =>
          val c = Client(server.port)
          c.request(1, path = "/a?b")
          val r = c.response(1)
          assert(r.status == "200")
          assert(r.header("x-target") == Some("/a?b"))
          assert(r.header("date").isDefined)
          assert(r.body == "")
      test("POST, and the host header"):
        val handler: (Request, Response) => Unit = (req, res) =>
          val body = new String(req.body().readAllBytes(), ISO_8859_1)
          res.header("x-host", req.headers().get("host").getOrElse("none"))
          val out = res.body()
          out.write((body * 2).getBytes(ISO_8859_1))
          out.close()
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          c.data(1, "ab", end = false)
          c.data(1, "c")
          val r = c.response(1)
          assert(r.body == "abcabc")
          assert(r.header("x-host") == Some("x"))
      test("HEAD"):
        val handler: (Request, Response) => Unit = (req, res) =>
          res.contentLength(5)
          val out = res.body()
          out.write("hello".getBytes(ISO_8859_1))
          out.close()
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1, "HEAD")
          val f = c.next()
          assert(f.tpe == HeadersType && f.has(EndStream))
          assert(c.decode(f).contains("content-length" -> "5"))
      test("trailers"):
        val handler: (Request, Response) => Unit = (req, res) =>
          val body = req.body()
          body.readAllBytes()
          val t = req.trailers()
          val out = res.body()
          out.write("x".getBytes(ISO_8859_1))
          res.trailer("x-echo", t.get("x-sum").getOrElse("none"))
          out.close()
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          c.data(1, "abc", end = false)
          c.headers(1, Seq("x-sum" -> "42"))
          val r = c.response(1)
          assert(r.body == "x")
          assert(r.trailers == Seq("x-echo" -> "42"))
      test("full duplex: one thread reads, another writes"):
        // as in bidirectional streaming (e.g. gRPC): each chunk is answered
        // while the request is still open, by a thread other than the reader
        val handler: (Request, Response) => Unit = (req, res) =>
          val in = req.body()
          val out = res.body()
          val chunks = java.util.concurrent.LinkedBlockingQueue[Array[Byte]]()
          val writer = Thread: () =>
            var chunk = chunks.take()
            while chunk.nonEmpty do
              out.write(new String(chunk, ISO_8859_1).toUpperCase.getBytes(ISO_8859_1))
              out.flush()
              chunk = chunks.take()
            res.trailer("x-status", "0")
            out.close()
          writer.start()
          val buf = new Array[Byte](64)
          var n = in.read(buf)
          while n != -1 do
            chunks.put(java.util.Arrays.copyOf(buf, n))
            n = in.read(buf)
          chunks.put(Array.emptyByteArray)
          writer.join() // the exchange ends when the handler returns
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          for i <- 1 to 5 do
            c.data(1, s"m$i", end = false)
            if i == 1 then
              val head = c.next()
              assert(head.tpe == HeadersType && !head.has(EndStream))
              assert(c.decode(head).contains(":status" -> "200"))
            // answered before the next chunk is sent
            assert(new String(c.readData(1, 2), ISO_8859_1) == s"M$i")
          c.data(1, "", end = true)
          val trailers = c.next()
          assert(trailers.tpe == HeadersType && trailers.id == 1 && trailers.has(EndStream))
          assert(c.decode(trailers) == Seq("x-status" -> "0"))
      test("100 continue"):
        withH2(): server =>
          val c = Client(server.port)
          c.request(1, "POST", extra = Seq("expect" -> "100-continue", "content-length" -> "2"), end = false)
          val interim = c.next()
          assert(c.decode(interim) == Seq(":status" -> "100"))
          c.data(1, "ok")
          assert(c.response(1).body == "ok")
      test("an unread body resets the stream after the response"):
        val handler: (Request, Response) => Unit = (_, res) => res.body().close()
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          assert(c.response(1).status == "200")
          c.expectReset(1, NoError)
          // the connection goes on
          c.request(3)
          assert(c.response(3).status == "200")
      test("a failing handler"):
        val handler: (Request, Response) => Unit = (req, res) =>
          if req.target() == "/late" then
            val out = res.body()
            out.write("partial".getBytes(ISO_8859_1))
            out.flush()
          throw new RuntimeException("boom")
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1)
          assert(c.response(1).status == "500")
          c.request(3, path = "/late")
          c.expectReset(3, InternalError)
      test("many streams at once"):
        withH2(): server =>
          val c = Client(server.port)
          for i <- 0 until 50 do
            c.request(2 * i + 1, "POST", path = s"/$i", end = false)
          for i <- 0 until 50 do c.data(2 * i + 1, s"body $i")
          val bodies = (0 until 50).map: _ =>
            var f = c.next()
            while f.tpe != Data do f = c.next()
            (f.id, new String(f.payload, ISO_8859_1))
          assert(bodies.toMap == (0 until 50).map(i => (2 * i + 1) -> s"body $i").toMap)

    test("malformed requests"):
      // stream errors: the connection goes on
      def rejected(fields: Seq[(String, String)]): Unit =
        withH2(): server =>
          val c = Client(server.port)
          c.headers(1, fields)
          c.expectReset(1, ProtocolError)
          c.request(3)
          assert(c.response(3).status == "200")
      val base = Seq(":method" -> "GET", ":scheme" -> "http", ":path" -> "/")
      test("uppercase name")(rejected(base :+ ("X-Up" -> "1")))
      test("connection-specific")(rejected(base :+ ("connection" -> "close")))
      test("te")(rejected(base :+ ("te" -> "gzip")))
      test("no path")(rejected(base.filter(_._1 != ":path")))
      test("pseudo after regular")(rejected(Seq(":method" -> "GET", "a" -> "b", ":scheme" -> "http", ":path" -> "/")))
      test("duplicate pseudo")(rejected(base :+ (":path" -> "/again")))
      test("unknown pseudo")(rejected(base :+ (":protocol" -> "websocket")))
      test("value with leading space")(rejected(base :+ ("a" -> " b")))
      test("content-length mismatch"):
        withH2(): server =>
          val c = Client(server.port)
          c.request(1, "POST", extra = Seq("content-length" -> "5"), end = false)
          c.data(1, "abc")
          c.expectReset(1, ProtocolError)
      test("headers too large"):
        withH2(config = ServerConfig(maxHeaderSize = 100)): server =>
          val c = Client(server.port)
          c.request(1, extra = Seq("x-big" -> "y" * 200))
          assert(c.response(1).status == "431")

    test("connection errors"):
      def fails(code: Int)(f: Client => Unit): Unit =
        withH2(): server =>
          val c = Client(server.port)
          f(c)
          c.expectGoAway(code)
          c.expectEnd()
      test("DATA on stream 0")(fails(ProtocolError)(_.frame(Data, 0, 0, Array[Byte](1))))
      test("even stream")(fails(ProtocolError)(c => c.request(2)))
      test("decreasing stream ids"):
        fails(StreamClosed): c =>
          c.request(5)
          c.response(5)
          c.request(3)
      test("frame too large")(fails(FrameSizeError)(_.frame(Data, 0, 1, new Array[Byte](20000))))
      test("CONTINUATION without HEADERS")(fails(ProtocolError)(_.frame(Continuation, EndHeaders, 1)))
      test("interrupted header block"):
        fails(ProtocolError): c =>
          c.frame(HeadersType, 0, 1, c.block(Seq(":method" -> "GET")))
          c.frame(Ping, 0, 0, new Array[Byte](8))
      test("bad HPACK")(fails(CompressionError)(_.frame(HeadersType, EndHeaders, 1, Array[Byte](0x80.toByte))))
      test("PUSH_PROMISE")(fails(ProtocolError)(_.frame(PushPromise, EndHeaders, 1, new Array[Byte](4))))
      test("bad SETTINGS")(fails(FrameSizeError)(_.frame(Settings, 0, 0, new Array[Byte](5))))
      test("window overflow")(fails(FlowControlError)(_.windowUpdate(0, Int.MaxValue)))
      test("first frame not SETTINGS"):
        withH2(): server =>
          val s = Socket("127.0.0.1", server.port)
          s.setSoTimeout(5000)
          s.getOutputStream.write(Http2.Preface)
          s.getOutputStream.write(Array[Byte](0, 0, 8, Ping, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
          val in = DataInputStream(s.getInputStream)
          var types = Seq.empty[Int]
          try
            while true do
              val h = new Array[Byte](9)
              in.readFully(h)
              in.skipNBytes(((h(1) & 0xff) << 8) | (h(2) & 0xff))
              types :+= h(3).toInt
          catch case _: EOFException => ()
          assert(types.last == GoAway)

    test("preface"):
      test("prior knowledge only at the start"):
        withH2(): server =>
          val c = ServerTest.Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 200 OK")
          c.send("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n")
          assert(c.readLine() == "HTTP/1.1 505 HTTP Version Not Supported")
      test("disabled"):
        withH2(config = ServerConfig(http2 = Http2Config(enabled = false))): server =>
          val c = ServerTest.Client(server.port)
          c.send("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n")
          assert(c.readLine() == "HTTP/1.1 505 HTTP Version Not Supported")
      test("wrong ending"):
        withH2(): server =>
          val c = ServerTest.Client(server.port)
          c.send("PRI * HTTP/2.0\r\n\r\nXX\r\n\r\n")
          assert(c.in.read() == -1)

    test("tunnels"):
      lazy val echoTunnel: (Request, Response) => Unit = (req, res) =>
        if req.method() != "CONNECT" then echo(req, res) else tunnel(req, res)
      def tunnel(req: Request, res: Response): Unit =
        res.header("x-protocol", req.upgradeProtocol().getOrElse("none"))
        res.header("x-target", req.target())
        val t = res.tunnel()
        val buf = new Array[Byte](1024)
        var n = t.in.read(buf)
        while n != -1 do
          t.out.write(buf, 0, n)
          t.out.flush()
          n = t.in.read(buf)
        t.out.close()
      def connect(protocol: String) = Seq(
        ":method" -> "CONNECT", ":protocol" -> protocol, ":scheme" -> "http", ":path" -> "/chat",
        ":authority" -> "x"
      )

      test("advertised"):
        withH2(): server =>
          assert(Client(server.port).serverSettings.get(Setting.EnableConnectProtocol) == Some(1))
      test("extended CONNECT"):
        withH2(echoTunnel): server =>
          val c = Client(server.port)
          c.headers(1, connect("echo"), end = false)
          val head = c.next()
          assert(head.tpe == HeadersType && !head.has(EndStream))
          val fields = c.decode(head)
          assert(fields.contains(":status" -> "200"))
          assert(fields.contains("x-protocol" -> "echo"))
          assert(fields.contains("x-target" -> "/chat"))
          c.data(1, "hello", end = false)
          assert(new String(c.readData(1, 5), ISO_8859_1) == "hello")
          // our END_STREAM ends the tunnel's input; the server then closes its side
          c.data(1, "bye")
          assert(new String(c.readData(1, 3), ISO_8859_1) == "bye")
          val end = c.next()
          assert(end.tpe == Data && end.has(EndStream))
          // the connection goes on
          c.request(3)
          assert(c.response(3).status == "200")
      test("CONNECT"):
        withH2(echoTunnel): server =>
          val c = Client(server.port)
          c.headers(1, Seq(":method" -> "CONNECT", ":authority" -> "example.com:443"), end = false)
          val fields = c.decode(c.next())
          assert(fields.contains(":status" -> "200"))
          assert(fields.contains("x-protocol" -> "none"))
          assert(fields.contains("x-target" -> "example.com:443"))
          c.data(1, "ping")
          assert(new String(c.readData(1, 4), ISO_8859_1) == "ping")
      test("abort"):
        val handler: (Request, Response) => Unit = (_, res) => res.tunnel().abort()
        withH2(handler): server =>
          val c = Client(server.port)
          c.headers(1, connect("x"), end = false)
          assert(c.decode(c.next()).contains(":status" -> "200"))
          c.expectReset(1, Cancel)
      test("not with other methods"):
        val handler: (Request, Response) => Unit = (_, res) => res.tunnel()
        withH2(handler): server =>
          val c = Client(server.port)
          c.request(1)
          assert(c.response(1).status == "500")

      test("websockets"):
        import keg.httpd.websocket.WebSocketTest.{closeFrame, frame, text, Recording}
        val ws = connect("websocket") :+ ("sec-websocket-version" -> "13")
        test("echo"):
          val r = Recording()()
          withH2(r.handler): server =>
            val c = Client(server.port)
            c.headers(1, ws, end = false)
            val fields = c.decode(c.next())
            assert(fields.contains(":status" -> "200"))
            assert(!fields.exists(_._1 == "sec-websocket-accept"))
            c.data(1, text("hi"), end = false)
            // an unmasked text frame from the server
            assert(c.readData(1, 4).toSeq == Seq[Byte](0x81.toByte, 2, 'h', 'i'))
            c.data(1, closeFrame(1000), end = false)
            val close = c.readData(1, 4)
            assert(close(0) == 0x88.toByte && ((close(2) & 0xff) << 8 | (close(3) & 0xff)) == 1000)
            assert(r.result() == keg.httpd.websocket.WsMessage.Closed(1000, ""))
        test("graceful stop"):
          val r = Recording()()
          val server = HttpServer(r.handler, Seq(Listener.Tcp("127.0.0.1", 0)))
          server.start()
          try
            val c = Client(server.port)
            c.headers(1, ws, end = false)
            assert(c.decode(c.next()).contains(":status" -> "200"))
            server.stop()
            c.expectGoAway(NoError)
            // the session hears of the shutdown, and closes with 1001
            val close = c.readData(1, 4)
            assert(close(0) == 0x88.toByte && ((close(2) & 0xff) << 8 | (close(3) & 0xff)) == 1001)
            c.data(1, closeFrame(1001), end = true)
            c.expectEnd()
            assert(server.awaitTermination(5.seconds))
          finally server.kill()

    test("the client's GOAWAY"):
      // the connection goes on: it only means no new streams
      withH2(): server =>
        val c = Client(server.port)
        c.frame(GoAway, 0, 0, new Array[Byte](8))
        val payload = "goingawy".getBytes(ISO_8859_1)
        c.frame(Ping, 0, 0, payload)
        val f = c.next()
        assert(f.tpe == Ping && f.has(Ack))

    test("frames after the client's RST_STREAM"):
      val release = new CountDownLatch(1)
      val handler: (Request, Response) => Unit = (_, _) => release.await(10, TimeUnit.SECONDS)
      withH2(handler): server =>
        val c = Client(server.port)
        c.request(1, "POST", end = false)
        c.frame(RstStream, 0, 1, c.int(Cancel))
        c.data(1, "late")
        c.expectReset(1, StreamClosed)
        release.countDown()

    test("ping"):
      withH2(): server =>
        val c = Client(server.port)
        val payload = "12345678".getBytes(ISO_8859_1)
        c.frame(Ping, 0, 0, payload)
        val f = c.next()
        assert(f.tpe == Ping && f.has(Ack) && java.util.Arrays.equals(f.payload, payload))

    test("flow control"):
      test("the server respects the client's window"):
        val handler: (Request, Response) => Unit = (_, res) =>
          val out = res.body()
          out.write(("x" * 100).getBytes(ISO_8859_1))
          out.close()
        withH2(handler): server =>
          val c = Client(server.port, settings = Seq(Setting.InitialWindowSize -> 30))
          c.request(1)
          assert(c.decode(c.next()).head == ":status" -> "200")
          val first = c.next()
          assert(first.tpe == Data && first.payload.length == 30 && !first.has(EndStream))
          c.windowUpdate(1, 70)
          val second = c.next()
          assert(second.tpe == Data && second.payload.length == 70 && second.has(EndStream))
      test("a client over the stream's window"):
        val started = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val handler: (Request, Response) => Unit = (_, res) =>
          started.countDown()
          release.await(10, TimeUnit.SECONDS) // doesn't read
          res.body().close()
        withH2(handler, ServerConfig(http2 = Http2Config(streamWindowSize = 65535))): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          started.await()
          val chunk = "z" * 16384
          for _ <- 1 to 4 do c.data(1, chunk, end = false) // 65536 bytes
          c.expectReset(1, FlowControlError)
          release.countDown()
      test("a client over the connection's window"):
        val handler: (Request, Response) => Unit = (_, _) => Thread.sleep(10_000)
        val config = ServerConfig(http2 = Http2Config(streamWindowSize = 65535, connectionWindowSize = 65535))
        withH2(handler, config): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          c.request(3, "POST", end = false)
          val chunk = "z" * 16384
          for _ <- 1 to 3 do c.data(1, chunk, end = false)
          for _ <- 1 to 2 do c.data(3, chunk, end = false) // 81920 bytes in all
          c.expectGoAway(FlowControlError)

    test("limits"):
      test("concurrent streams"):
        val release = new CountDownLatch(1)
        val handler: (Request, Response) => Unit = (_, res) =>
          release.await(10, TimeUnit.SECONDS)
          res.body().close()
        withH2(handler, ServerConfig(http2 = Http2Config(maxConcurrentStreams = 2))): server =>
          val c = Client(server.port)
          c.request(1)
          c.request(3)
          c.request(5)
          c.expectReset(5, RefusedStream)
          release.countDown()
          assert(c.response(1).status == "200")
      test("closed streams don't count, running handlers do"):
        // the client opens a stream as soon as a response is complete: its
        // handler may not have returned yet
        val release = new CountDownLatch(1)
        val handler: (Request, Response) => Unit = (_, res) =>
          res.body().close()
          release.await(10, TimeUnit.SECONDS)
        withH2(handler, ServerConfig(http2 = Http2Config(maxConcurrentStreams = 1))): server =>
          val c = Client(server.port)
          c.request(1)
          assert(c.response(1).status == "200")
          c.request(3)
          assert(c.response(3).status == "200")
          // two handlers run: as many as allowed
          c.request(5)
          c.expectReset(5, RefusedStream)
          release.countDown()
      test("body size"):
        withH2(config = ServerConfig(maxBodySize = 10)): server =>
          val c = Client(server.port)
          c.request(1, "POST", extra = Seq("content-length" -> "20"), end = false)
          assert(c.response(1).status == "413")
          c.request(3, "POST", end = false) // no declared length
          c.data(3, "y" * 20)
          assert(c.response(3).status == "413")
      test("body timeout"):
        withH2(config = ServerConfig(bodyTimeout = 200.millis)): server =>
          val c = Client(server.port)
          c.request(1, "POST", end = false)
          assert(c.response(1).status == "408")
          c.expectReset(1, NoError)
          c.request(3)
          assert(c.response(3).status == "200")
      // slow when tests run in parallel, especially on Scala Native, whose
      // threads are platform threads
      test("ping flood"):
        withH2(): server =>
          val c = Client(server.port, timeout = 30_000)
          val ping = new Array[Byte](8)
          try for _ <- 1 to 3000 do c.frame(Ping, 0, 0, ping)
          catch case _: java.net.SocketException => () // closed while sending
          c.expectGoAway(EnhanceYourCalm)
      test("rapid reset"):
        withH2(): server =>
          val c = Client(server.port, timeout = 30_000)
          try
            for i <- 0 until 3000 do
              c.request(2 * i + 1, end = false)
              c.frame(RstStream, 0, 2 * i + 1, c.int(Cancel))
          catch case _: java.net.SocketException => ()
          c.expectGoAway(EnhanceYourCalm)

    test("timeouts and stopping"):
      test("idle"):
        withH2(config = ServerConfig(idleTimeout = 200.millis)): server =>
          val c = Client(server.port)
          c.request(1)
          c.response(1)
          val start = System.nanoTime()
          c.expectGoAway(NoError)
          c.expectEnd()
          assert((System.nanoTime() - start) / 1_000_000 < 3000)
      test("graceful stop"):
        val started = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        val handler: (Request, Response) => Unit = (_, res) =>
          started.countDown()
          release.await(10, TimeUnit.SECONDS)
          val out = res.body()
          out.write("done".getBytes(ISO_8859_1))
          out.close()
        val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0)))
        server.start()
        try
          val c = Client(server.port)
          c.request(1)
          started.await()
          server.stop()
          val g = c.expectGoAway(NoError)
          assert(g.int(0) == 1) // the last stream processed
          c.request(3) // ignored
          release.countDown()
          assert(c.response(1).body == "done")
          c.expectEnd()
          assert(server.awaitTermination(5.seconds))
        finally server.kill()
      test("kill"):
        val handler: (Request, Response) => Unit = (_, _) => Thread.sleep(60_000)
        val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0)))
        server.start()
        val c = Client(server.port)
        c.request(1)
        Thread.sleep(100)
        server.kill()
        assert(server.awaitTermination(5.seconds))
