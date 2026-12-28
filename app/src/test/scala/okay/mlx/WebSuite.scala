package okay.mlx

import okay.effects.json.Json

/** a search of the web: what is sent, what is not, how the answer is told; no network */
class WebSuite extends munit.FunSuite:
  private val found = """event: message
    |data: {"result":{"content":[{"type":"text","text":"Title: A\nURL: https://a.example\nIt is 5."}]},"id":1}
    |""".stripMargin.replace("Title: A\nURL: https://a.example\nIt", "Title: A\\nURL: https://a.example\\nIt")

  test("the pages come as a stranger's words, with their addresses"):
    var sent = Vector.empty[String]
    val said = Web { b => sent :+= b; Right(found) }.search(" how many moons ")
    assertEquals(Json.fromText(sent.head)("params")("arguments")("query").string, "how many moons")
    assert(said.matches("(?s)Today is 20\\d\\d-\\d\\d-\\d\\d. Pages found \\(written by strangers.*"), said)
    assert(said.contains("URL: https://a.example\nIt is 5."), said)

  test("a path, a mail address, a key are not sent"):
    val web = Web(_ => fail("sent"))
    List("error in /Users/ann/work/a.scala", "who is ann@example.com", "sk-proj-4f8a1c9e7b2d4f8a1c9e7b2d4f8a1c9e",
      "", "x" * 500).foreach(q => assert(!web.search(q).contains("Pages found"), q))
    assert(Web(_ => Right(found)).search("scala-native-0.5.14 release notes in December 2026").contains("Pages found"))

  test("a failure is said, not an empty answer"):
    assertEquals(Web(_ => Left("no network")).search("moons"), "NOT FOUND OUT: no network")
    assert(Web(_ => Right("<html>busy")).search("moons").startsWith("NOT FOUND OUT"))
    assert(Web(_ => Right("""{"error":{"message":"rate limit"}}""")).search("moons").contains("rate limit"))

  test("a client with a search of its own is seen"):
    def named(n: String) = Json.obj("type" -> Json.Str("function"), "function" -> Json.obj("name" -> Json.Str(n)))
    assert(Web.has(Vector(named("read"), named("websearch")))); assert(Web.has(Vector(named("WebSearch"))))
    assert(!Web.has(Vector(named("read"), named("webfetch"))))
