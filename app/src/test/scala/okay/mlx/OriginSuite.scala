package okay.mlx

/** a browser's page of another site is refused; programs and this machine's own pages are not */
class OriginSuite extends munit.FunSuite:
  private def ok(hs: (String, String)*) = assertEquals(Origin.refused(hs.toMap), None, hs.toString)
  private def no(hs: (String, String)*) = assert(Origin.refused(hs.toMap).nonEmpty, hs.toString)

  test("a program: no origin, any way to name this machine"):
    ok()
    for h <- Seq("localhost:8090", "127.0.0.1:8090", "[::1]:8090", "LOCALHOST", "192.168.1.5:8092",
        "host.docker.internal:8090") do ok("host" -> h)

  test("this machine's own pages, and an app's own scheme"):
    for o <- Seq("http://localhost:3000", "http://127.0.0.1:8090", "http://[::1]:8090", "https://localhost",
        "vscode-webview://abc", "tauri://localhost") do ok("host" -> "127.0.0.1:8090", "origin" -> o)

  test("another site's page, a sandboxed one, a name made to resolve here"):
    for o <- Seq("https://evil.example", "http://127.0.0.1.evil.example", "http://localhost.evil.example",
        "http://6.6.6.6", "null", "http://127.evil.example:8090", "") do
      no("host" -> "127.0.0.1:8090", "origin" -> o)
    no("host" -> "evil.example:8090")
    no("host" -> "127.0.0.1.evil.example")
