package keg.model

import java.io.{InputStream, OutputStream}

/** Media types of files, for `Content-Type` headers. */
object MimeTypes:

  /** keg's built-in media types, by lowercase file extension. */
  final val ByExtension: Map[String, String] = Map(
    "3gp"  -> "video/3gpp",
    "aac"  -> "audio/aac",
    "apng" -> "image/apng",
    "avi"  -> "video/x-msvideo",
    "avif" -> "image/avif",
    "css"  -> "text/css; charset=UTF-8",
    "csv"  -> "text/csv; charset=UTF-8",
    "eot"   -> "application/vnd.ms-fontobject",
    "flac" -> "audio/flac",
    "gif"  -> "image/gif",
    "gz"    -> "application/gzip",
    "htm"  -> "text/html; charset=UTF-8",
    "html" -> "text/html; charset=UTF-8",
    "ico"   -> "image/x-icon",
    "jpeg" -> "image/jpeg",
    "jpg"  -> "image/jpeg",
    "js"   -> "application/javascript; charset=UTF-8",
    "json" -> "application/json; charset=UTF-8",
    "jsx"  -> "application/javascript; charset=UTF-8",
    "md"   -> "text/markdown; charset=UTF-8",
    "mjs"  -> "application/javascript; charset=UTF-8",
    "mkv"  -> "video/x-matroska",
    "mov"  -> "video/quicktime",
    "mp3"   -> "audio/mpeg",
    "mp4"   -> "video/mp4",
    "ogg"  -> "audio/ogg",
    "otf"   -> "font/otf",
    "pdf"  -> "application/pdf",
    "png"  -> "image/png",
    "svg"  -> "image/svg+xml",
    "tar"   -> "application/x-tar",
    "toml" -> "application/toml; charset=UTF-8",
    "ts"   -> "text/typescript; charset=UTF-8",
    "tsx"  -> "application/typescript; charset=UTF-8",
    "ttf"   -> "font/ttf",
    "txt"  -> "text/plain; charset=UTF-8",
    "wav"   -> "audio/wav",
    "weba" -> "audio/webp",
    "webm"  -> "video/webm",
    "webp"  -> "image/webp",
    "woff"  -> "font/woff",
    "woff2" -> "font/woff2",
    "xml"  -> "application/xml; charset=UTF-8",
    "yaml" -> "application/x-yaml; charset=UTF-8",
    "yml"  -> "application/x-yaml; charset=UTF-8",
    "zip"   -> "application/zip",
  )

  /** The media type of a file, by its extension (looked up in lowercase in
    * `types`); `application/octet-stream` if it has none or an unknown one.
    */
  def fromPath(path: String, types: Map[String, String] = ByExtension): String =
    val dotIndex = path.lastIndexOf('.')
    if dotIndex >= 0 && dotIndex < path.length - 1 then
      val extension = path.substring(dotIndex + 1).toLowerCase()
      types.get(extension) match
        case Some(mimeType) => mimeType
        case None           => "application/octet-stream"
    else
      "application/octet-stream"

object Static:

  final val DefaultHeaders: Seq[(String, String)] = Seq(
    "Cache-Control" -> "max-age=604800,public,immutable"
  )

  /** Where assets are read from. */
  sealed trait Source

  /** Classpath resources, e.g. files in a module's `resources` directory,
    * bundled into the application's jar. Paths are absolute resource names,
    * e.g. `/assets/index.html`.
    *
    * On Scala Native, classpath resources are only available if they are
    * embedded in the binary; otherwise every asset is missing.
    */
  case object Classpath extends Source

  /** The filesystem. Paths are absolute, or relative to the working
    * directory.
    */
  case object Filesystem extends Source

  /** Open the asset at `path`, or null if there is no such regular file. */
  private def open(from: Source, path: String): Opened | Null = from match
    case Classpath => keg.main.Platform.openResource(path)
    case Filesystem => openFile(java.nio.file.Paths.get(path))

  /** An opened asset, and its length if known. */
  private[keg] case class Opened(in: InputStream, length: Option[Long])

  /** Open a regular file. The length is that of the opened file, even if the
    * path is replaced in the meantime.
    */
  private[keg] def openFile(path: java.nio.file.Path): Opened | Null =
    try
      val channel = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ)
      // opening a directory succeeds; reading it fails
      if java.nio.file.Files.isRegularFile(path) then
        Opened(java.nio.channels.Channels.newInputStream(channel), Some(channel.size()))
      else
        channel.close()
        null
    catch case _: java.io.IOException => null

  // file extensions of precompressed assets, for content encodings whose
  // extension differs from the encoding's name
  private val EncodingExtensions: Map[String, String] = Map(
    "gzip" -> "gz",
    "zstd" -> "zst"
  )

  /** Serve a single, fixed asset.
    *
    * The `Content-Type` header is derived from the path's extension. If the
    * asset does not exist, a 404 response is returned.
    *
    * No restrictions are applied to the path, so never pass user-provided
    * input to this method. Use [[directory]] to serve assets from a directory
    * based on the request path instead.
    *
    * The asset is opened right away, and closed once the request is done (see
    * [[Scope]]).
    *
    * Example:
    * ```scala
    * @keg.get("/")
    * def index(req: keg.Request) = keg.Static.file(req, "/assets/index.html")
    * ```
    *
    * @param request the request: its `Accept-Encoding` header selects a
    *   precompressed variant, and its scope closes the asset
    * @param path the asset's path, in `from`
    * @param headers additional response headers; by default, assets are marked
    *   as publicly cacheable for a week
    * @param negotiateEncodings content encodings of precompressed variants to
    *   look for, in order of preference; pass an empty sequence to disable.
    *   If the client accepts one of them and a sibling asset with the
    *   encoding's extension exists (e.g. `main.css.gz` for `gzip`, `main.css.br`
    *   for `br`), that asset is served instead, with a matching
    *   `Content-Encoding` header.
    * @param from where to read the asset from
    * @param mimeTypes the `Content-Type` of assets by file extension
    *   (lowercase); assets with other extensions are served as
    *   `application/octet-stream`. To add or change some, extend the default,
    *   e.g. `keg.MimeTypes.ByExtension + ("wasm" -> "application/wasm")`.
    */
  def file(
    request: Request,
    path: String,
    headers: Seq[(String, String)] = DefaultHeaders,
    negotiateEncodings: Seq[String] = Seq("br", "gzip"),
    from: Source = Classpath,
    mimeTypes: Map[String, String] = MimeTypes.ByExtension
  ): RawResponse =
    serve(request, path, headers, negotiateEncodings, from, mimeTypes)

  /** Serve an asset from a directory, based on the request path.
    *
    * This is meant to be used in wildcard endpoints. The asset's path is
    * composed of the directory and the request's remaining path segments, i.e.
    * the part of the path matched by the wildcard. For example, with a
    * wildcard endpoint under `/static` and directory `/assets`, a request to
    * `/static/css/main.css` serves `/assets/css/main.css`.
    *
    * Paths containing `.` or `..` segments are rejected to prevent path
    * traversal, so it is safe to use with user-provided request paths. If the
    * asset does not exist, is a directory, or the request has no remaining
    * path segments, a 404 response is returned. Otherwise it behaves like
    * [[file]].
    *
    * Example:
    * ```scala
    * // in a wildcard endpoint under /static
    * def assets(req: keg.Request) = keg.Static.directory(req, "/assets")
    *
    * // in a wildcard endpoint under /files
    * def files(req: keg.Request) = keg.Static.directory(req, "public", from = keg.Static.Filesystem)
    * ```
    *
    * @param request the request, whose remaining path segments determine the
    *   asset
    * @param path the directory's path, in `from`
    * @param headers see [[file]]
    * @param negotiateEncodings see [[file]]
    * @param from where to read the asset from
    * @param mimeTypes see [[file]]
    */
  def directory(
    request: Request,
    path: String,
    headers: Seq[(String, String)] = DefaultHeaders,
    negotiateEncodings: Seq[String] = Seq("br", "gzip"),
    from: Source = Classpath,
    mimeTypes: Map[String, String] = MimeTypes.ByExtension
  ): RawResponse =
    if request.remainingPathSegments.isEmpty then
      return Response((), 404)

    val fullPath = new StringBuilder()
    fullPath ++= path
    val it = request.remainingPathSegments.iterator
    while it.hasNext do
      val segment = it.next()
      if segment == ".." || segment == "." then
        // to err on the safe side, reject paths with .. or .
        return Response((), 404)
      else
        fullPath ++= "/"
        fullPath ++= segment

    serve(request, fullPath.result(), headers, negotiateEncodings, from, mimeTypes)

  private def serve(
    request: Request,
    path: String,
    headers: Seq[(String, String)],
    negotiateEncodings: Seq[String],
    from: Source,
    mimeTypes: Map[String, String]
  ): RawResponse =
    var opened: Opened | Null = null
    val finalHeaders = Seq.newBuilder[(String, String)]

    if negotiateEncodings.nonEmpty then
      var acceptableEncodings = request.headers.getOrElse("accept-encoding", "").split(",\\s+")
      // arbitrarily limit number of encodings to prevent denial of service
      if acceptableEncodings.length > 5 then acceptableEncodings = acceptableEncodings.take(5)

      val encodingIt = negotiateEncodings.iterator
      while encodingIt.hasNext && opened == null do
        val enc = encodingIt.next()
        if acceptableEncodings.contains(enc) then
          opened = open(from, path + "." + EncodingExtensions.getOrElse(enc, enc))
          if opened != null then finalHeaders += "Content-Encoding" -> enc

    if opened == null then opened = open(from, path)

    opened match
      case null => Response((), 404)
      case asset: Opened =>
        request.scope.defer(asset.in.close())
        finalHeaders += "Content-Type" -> MimeTypes.fromPath(path, mimeTypes)
        finalHeaders ++= headers
        Response(
          data = new Data:
            def write(out: OutputStream): Unit = asset.in.transferTo(out)
            def headers: Seq[(String, String)] = Seq()
            def contentLength: Option[Long] = asset.length
          ,
          status = 200,
          headers = finalHeaders.result()
        )
