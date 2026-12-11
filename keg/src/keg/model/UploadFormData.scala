package keg.model

/** Form data which supports file uploads.
  *
  * Uploaded files are stored in temporary files, which are deleted once the
  * request is done: after its response has been sent (see [[Scope]]), and at
  * the latest when the process exits. To keep an upload, move or copy the file
  * while handling the request.
  *
  * Several fields or files may have the same name, for example with
  * `<input type="file" multiple>`. `files(name)` and `files.get(name)` return
  * the first one; `files.getAll(name)` returns all of them, in order. The same
  * goes for `fields`.
  */
case class UploadFormData(
  fields: keg.util.MultiDict[String, String],
  files: keg.util.MultiDict[String, UploadFormData.File]
)

object UploadFormData:
  /** An uploaded file.
    *
    * @param filename the name of the file as sent by the client. It is
    *   untrusted input: browsers send only the base name, but other clients can
    *   send anything, such as `../../etc/passwd`. Never use it as a path
    *   without sanitizing it.
    * @param path where the file's contents are stored, see [[UploadFormData]]
    */
  case class File(filename: String, path: java.nio.file.Path)

  /** The directory for uploads, shared by all requests of this process. It is
    * removed with its contents when the process exits. */
  lazy val defaultDir: java.nio.file.Path =
    val dir = java.nio.file.Files.createTempDirectory("keg-uploads-")
    val cleanup: Runnable = () =>
      val files = dir.toFile.listFiles()
      if files != null then files.foreach(_.delete())
      dir.toFile.delete()
    Runtime.getRuntime.addShutdownHook(Thread(cleanup))
    dir

  /** Stores files in `dir`, and deletes them when `scope` ends. */
  class Builder(dir: java.nio.file.Path, scope: Scope) extends keg.forms.FormVisitor[UploadFormData]:
    private val fields = scala.collection.mutable.ListBuffer.empty[(String, String)]
    private val files = scala.collection.mutable.ListBuffer.empty[(String, File)]
    private var stream: java.io.OutputStream = scala.compiletime.uninitialized

    override def visitField(name: String, value: String): Unit =
      fields += name -> value

    override def visitFileBegin(name: String, filename: String): java.io.OutputStream =
      val path = java.nio.file.Files.createTempFile(dir, "upload-", ".tmp")
      files += name -> File(filename, path)
      scope.defer(java.nio.file.Files.deleteIfExists(path))
      stream = java.nio.file.Files.newOutputStream(path)
      stream

    override def visitFileEnd(): Unit =
      if stream != null then
        stream.close()
        stream = null

    override def visitEnd(): UploadFormData =
      UploadFormData(keg.util.MultiDict.fromPairs(fields), keg.util.MultiDict.fromPairs(files))
