import utest.*

object UploadFormDataTest extends TestSuite:

  def upload(name: String, content: String): keg.model.UploadFormData =
    val body =
      s"--XX\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$name.txt\"\r\n\r\n$content\r\n--XX--\r\n"
    keg.forms.FormParser.parse(
      java.io.ByteArrayInputStream(body.getBytes("UTF-8")),
      "multipart/form-data; boundary=XX",
      keg.model.UploadFormData.Builder(keg.model.UploadFormData.defaultDir)
    )

  /** Uploads a file and returns only its path as a string. */
  def uploadAndForget(): String = upload("b", "bye").files("b").path.toString

  def collectGarbage(until: => Boolean): Unit =
    var i = 0
    while !until && i < 50 do
      System.gc()
      Thread.sleep(50)
      i += 1

  val tests = Tests:

    test("a file is kept while its path is referenced"):
      val data = upload("a", "hello")
      val path = data.files("a").path
      collectGarbage(false) // several rounds of GC; the builder is long gone
      assert(java.nio.file.Files.exists(path))
      assert(java.nio.file.Files.readString(path) == "hello")

    test("a file is deleted once its path is no longer referenced"):
      val file = java.io.File(uploadAndForget())
      // The JVM may keep the most recently created objects of a running test
      // reachable for a while, so make the upload under test not the last one.
      upload("dummy", "x")
      collectGarbage(!file.exists())
      assert(!file.exists())

    test("uploads share one directory"):
      val a = upload("c", "1").files("c").path
      val b = upload("d", "2").files("d").path
      assert(a.getParent == b.getParent)
      assert(a.getParent == keg.model.UploadFormData.defaultDir)

    test("several files with the same name are all kept"):
      def filePart(filename: String, content: String) =
        s"--XX\r\nContent-Disposition: form-data; name=\"docs\"; filename=\"$filename\"\r\n\r\n$content\r\n"
      val body = filePart("a.txt", "first") + filePart("b.txt", "second") + "--XX--\r\n"
      val data = keg.forms.FormParser.parse(
        java.io.ByteArrayInputStream(body.getBytes("UTF-8")),
        "multipart/form-data; boundary=XX",
        keg.model.UploadFormData.Builder(keg.model.UploadFormData.defaultDir)
      )
      val files = data.files.getAll("docs").toSeq
      assert(files.map(_.filename) == Seq("a.txt", "b.txt"))
      assert(files.map(f => java.nio.file.Files.readString(f.path)) == Seq("first", "second"))
      assert(data.files("docs").filename == "a.txt")

