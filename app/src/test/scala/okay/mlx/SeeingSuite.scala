package okay.mlx

import okay.effects.json.Json

/** A REQUEST'S PICTURES: found in its messages in order, read from a data: URL and from a file, by sips */
class SeeingSuite extends munit.FunSuite:
  val png = java.nio.file.Path.of(sys.props("user.home"), "work/my/okay-desk-private/qwen4/vision/parabola.png")

  test("the pictures' URLs, message by message, part by part"):
    val ms = Vector(
      Json.obj("role" -> Json.Str("system"), "content" -> Json.Str("be brief")),
      Json.obj("role" -> Json.Str("user"), "content" -> Json.Arr(Vector(
        Json.obj("type" -> Json.Str("image_url"), "image_url" -> Json.obj("url" -> Json.Str("a.png"))),
        Json.obj("type" -> Json.Str("text"), "text" -> Json.Str("and")),
        Json.obj("type" -> Json.Str("image"), "image" -> Json.Str("b.png"))))))
    assert(Seeing.has(ms))
    assertEquals(Seeing.urls(ms), Vector("a.png", "b.png"))
    assert(!Seeing.has(ms.take(1)))

  test("a PNG from a file and from a data: URL: one picture, its size"):
    assume(java.nio.file.Files.exists(png), s"$png is not here")
    val p = Seeing.read(png.toString)
    assertEquals((p.width, p.height), (640, 480))
    val data = "data:image/png;base64," +
      java.util.Base64.getEncoder.encodeToString(java.nio.file.Files.readAllBytes(png))
    assert(Seeing.read(data).rgb.sameElements(p.rgb))
    assert(Seeing.read("file://" + png).rgb.sameElements(p.rgb))

  test("not a picture: said so"):
    val e = intercept[IllegalArgumentException](Seeing.read("data:image/png;base64,AAAA"))
    assert(e.getMessage.contains("not a picture"), e.getMessage)
