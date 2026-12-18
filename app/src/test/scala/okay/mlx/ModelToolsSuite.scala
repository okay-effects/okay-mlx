package okay.mlx

import okay.effects.json.Json

import java.net.ServerSocket

/** the MCP tools `models` and `model_run` against a stand-in gateway on loopback */
class ModelToolsSuite extends munit.FunSuite:
  private def gateway(answers: String => (Int, String)): (ServerSocket, Thread) =
    val server = ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress)
    val t = Thread(() =>
      try while true do
        val c = server.accept()
        try
          val in = c.getInputStream
          val buf = new Array[Byte](65536); val n = in.read(buf)
          val req = String(buf, 0, math.max(n, 0), "UTF-8")
          val (status, body) = answers(req)
          val bytes = body.getBytes("UTF-8")
          c.getOutputStream.write(s"HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.length}\r\nConnection: close\r\n\r\n".getBytes("UTF-8"))
          c.getOutputStream.write(bytes); c.getOutputStream.flush()
        finally c.close()
      catch case _: java.io.IOException => ())
    t.setDaemon(true); t.start(); (server, t)

  test("models lists the ids the door lists") {
    val (server, _) = gateway(_ => (200, """{"object":"list","data":[{"id":"a/b"},{"id":"weft/a/b"}]}"""))
    try
      ModelTools.port = server.getLocalPort
      assertEquals(ModelTools.models(), ("a/b\nweft/a/b", false))
    finally server.close()
  }

  test("model_run asks a chat completion and returns the text without the reasoning block, the tokens, an error as an error") {
    var seen = ""
    val (server, _) = gateway { req =>
      seen = req
      if req.contains("\"model\":\"bad\"") then (503, """{"error":"memory_ceiling"}""")
      else (200, """{"choices":[{"message":{"content":"<think>x</think>forty-two"}}],"usage":{"completion_tokens":7}}""") }
    try
      ModelTools.port = server.getLocalPort
      val (text, bad) = ModelTools.run(Json.obj("model" -> Json.Str("m"), "prompt" -> Json.Str("q?"), "system" -> Json.Str("brief"),
        "max_tokens" -> Json.num(99999)))
      assert(!bad, text)
      assertEquals(Json.fromText(text)("text").string, "forty-two")
      assertEquals(Json.fromText(text)("completion_tokens").int, 7)
      assert(seen.contains("\"max_tokens\":2048"), seen)   // capped
      assert(seen.contains("\"role\":\"system\""))
      val (err, isErr) = ModelTools.run(Json.obj("model" -> Json.Str("bad"), "prompt" -> Json.Str("q")))
      assert(isErr); assert(err.contains("503"))
      assert(ModelTools.run(Json.obj("model" -> Json.Str("m")))._2)   // a prompt is required
    finally server.close()
  }
