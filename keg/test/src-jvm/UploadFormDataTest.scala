import utest.*

object UploadFormDataTest extends TestSuite:

  def upload(name: String, content: String, scope: keg.Scope = keg.Scope()): keg.model.UploadFormData =
    val body =
      s"--XX\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$name.txt\"\r\n\r\n$content\r\n--XX--\r\n"
    keg.forms.FormParser.parse(
      java.io.ByteArrayInputStream(body.getBytes("UTF-8")),
      "multipart/form-data; boundary=XX",
      keg.model.UploadFormData.Builder(keg.model.UploadFormData.defaultDir, scope)
    )

  val done = keg.Scope.Outcome.Completed(keg.Response[keg.Data]("ok"))

  val tests = Tests:

    test("a file is kept until the scope ends, then deleted"):
      val scope = keg.Scope()
      val path = upload("a", "hello", scope).files("a").path
      assert(java.nio.file.Files.readString(path) == "hello")
      scope.close(done)
      assert(!java.nio.file.Files.exists(path))

    test("a file moved away is kept"):
      val scope = keg.Scope()
      val path = upload("a", "hello", scope).files("a").path
      val kept = java.nio.file.Files.createTempFile("kept-", ".tmp")
      java.nio.file.Files.move(path, kept, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      scope.close(done)
      assert(java.nio.file.Files.readString(kept) == "hello")
      java.nio.file.Files.delete(kept)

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
        keg.model.UploadFormData.Builder(keg.model.UploadFormData.defaultDir, keg.Scope())
      )
      val files = data.files.getAll("docs").toSeq
      assert(files.map(_.filename) == Seq("a.txt", "b.txt"))
      assert(files.map(f => java.nio.file.Files.readString(f.path)) == Seq("first", "second"))
      assert(data.files("docs").filename == "a.txt")

