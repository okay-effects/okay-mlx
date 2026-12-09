package okay.mlx

import okay.llm.Request

class ClientSuite extends munit.FunSuite:
  private def req(h: (String, String)*) = Request("POST", "/v1/chat/completions", h.toMap, "")

  test("the client is the User-Agent's product, and the okay-remote session after an @ when it names itself") {
    assertEquals(Admin.clientOf(req("user-agent" -> "opencode/2.2.5 ai-sdk/x")), "opencode")
    assertEquals(Admin.clientOf(req("user-agent" -> "opencode/2.2.5", "x-okay-session" -> "ab12-9_x")), "opencode@ab12-9_x")
    assertEquals(Admin.clientOf(req("user-agent" -> "claude-cli/2.1 (external)", "x-okay-session" -> "../etc")), "claude-cli")
    assertEquals(Admin.clientOf(req("x-okay-session" -> "s" * 41)), "?")
  }
