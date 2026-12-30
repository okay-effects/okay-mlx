package okay.mlx

import java.nio.file.{Files, Path}
import okay.effects.json.Json
import mlx.llm.Picture

/**
 * A REQUEST'S PICTURES: the `image_url` (and `image`) parts of its messages, in the order the chat template writes
 * them, read into pictures — a `data:` URL, a local file (`file://` or a path), or http(s). Any format macOS reads
 * (PNG, JPEG, GIF, HEIC, TIFF, PDF's first page…): `sips` writes it as a BMP, which `Picture.bmp` reads. A picture
 * larger than `maxBytes` (OKAY_MLX_PICTURE_MB, 32) is refused.
 */
object Seeing:
  val maxBytes: Long = sys.env.get("OKAY_MLX_PICTURE_MB").flatMap(_.toLongOption).getOrElse(32L) << 20

  /** the pictures' URLs, message by message, part by part */
  def urls(messages: Vector[Json]): Vector[String] =
    messages.flatMap(m => m.field("content").toVector.flatMap {
      case Json.Arr(parts) => parts.flatMap { p =>
        p.field("type").collect { case Json.Str(t) => t } match
          case Some("image_url") => p.field("image_url").flatMap {
              case Json.Str(u) => Some(u)
              case o => o.field("url").collect { case Json.Str(u) => u }
            }
          case Some("image") => p.field("image").orElse(p.field("url")).collect { case Json.Str(u) => u }
          case _ => None
      }
      case _ => Vector.empty
    })

  private val kinds = Set[Json](Json.Str("image_url"), Json.Str("image"))
  def has(messages: Vector[Json]): Boolean = messages.exists(m => m.field("content").exists {
    case Json.Arr(parts) => parts.exists(_.field("type").exists(kinds))
    case _ => false
  })

  /** a picture's bytes, as its URL says */
  def bytes(url: String): Array[Byte] =
    val b =
      if url.startsWith("data:") then
        val comma = url.indexOf(',')
        require(comma > 0 && url.substring(0, comma).endsWith(";base64"), "a data: URL of a picture is base64")
        java.util.Base64.getMimeDecoder.decode(url.substring(comma + 1))
      else if url.startsWith("http://") || url.startsWith("https://") then
        // by curl: the same on the JVM and Native (which has no java.net.http)
        val c = new ProcessBuilder("curl", "-sSfL", "--max-time", "60", "--max-filesize", maxBytes.toString, url)
          .start()
        val got = c.getInputStream.readAllBytes()
        val err = new String(c.getErrorStream.readAllBytes()).trim
        require(c.waitFor() == 0, s"the picture at $url: ${err.take(200)}")
        got
      else
        val p = Path.of(java.net.URLDecoder.decode(url.stripPrefix("file://"), "UTF-8"))
        require(Files.isRegularFile(p), s"no picture at $url")
        require(Files.size(p) <= maxBytes, s"the picture at $url is larger than ${maxBytes >> 20} MB")
        Files.readAllBytes(p)
    require(b.length <= maxBytes, s"a picture larger than ${maxBytes >> 20} MB")
    b

  /** a picture of any format macOS reads, by `sips` */
  def picture(bytes: Array[Byte]): Picture =
    val dir = Files.createTempDirectory("okay-mlx-picture")
    try
      val in = dir.resolve("in"); val out = dir.resolve("out.bmp")
      Files.write(in, bytes)
      val p = new ProcessBuilder("sips", "-s", "format", "bmp", in.toString, "--out", out.toString)
        .redirectErrorStream(true).start()
      val said = new String(p.getInputStream.readAllBytes())
      if !p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) then
        p.destroyForcibly(); sys.error("sips: no answer")
      require(p.exitValue() == 0 && Files.exists(out), s"not a picture macOS reads: ${said.trim.take(200)}")
      Picture.bmp(Files.readAllBytes(out))
    finally
      Files.list(dir).forEach(f => Files.deleteIfExists(f))
      Files.deleteIfExists(dir)

  def read(url: String): Picture = picture(bytes(url))
