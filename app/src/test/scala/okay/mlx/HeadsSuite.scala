package okay.mlx

/** Heads: where a client's prompts part becomes a mark, backed off to a line's start (no model) */
class HeadsSuite extends munit.FunSuite:
  // tokens: 0 is a newline; a "prompt" is rules, a date line, a directory line, tools
  private def prompt(date: Int, dir: Int): Array[Int] =
    (Array.fill(3000)(7) :+ 0) ++ Array(50, date, 0) ++ Array(60, dir, 0) ++ Array.fill(500)(9)
  private def lineStart(p: Array[Int])(i: Int): Boolean = i > 0 && p(i - 1) == 0
  private val first = 3007   // the prompt's first mark: the end of its system part (the tools follow)

  test("the first prompt of a client marks nothing; the next one parts at the directory line"):
    val h = Heads(min = 100)
    val a = prompt(22, 1)
    assertEquals(h.mark("opencode", a, first, lineStart(a)), None)
    val b = prompt(22, 2)
    // shared: the rules, the date line, "60" — backed off to the start of the directory line
    assertEquals(h.mark("opencode", b, first, lineStart(b)), Some(3004))

  test("the heads outlive the gateway: written when new, read by the next one"):
    val f = java.nio.file.Files.createTempDirectory("heads").resolve("heads-1.bin")
    val a = prompt(22, 1)
    Heads(min = 100, file = f).mark("opencode", a, first, lineStart(a))
    val b = prompt(22, 2)
    assertEquals(Heads(min = 100, file = f).mark("opencode", b, first, lineStart(b)), Some(3004))

  test("another day parts at the date line; another client shares nothing"):
    val h = Heads(min = 100)
    h.mark("opencode", prompt(22, 1), first, lineStart(prompt(22, 1)))
    val c = prompt(23, 1)
    assertEquals(h.mark("opencode", c, first, lineStart(c)), Some(3001))
    assertEquals(h.mark("claude-cli", c, first, lineStart(c)), None)

  test("the same head again needs no mark (the first mark serves); a short shared head is not kept"):
    val h = Heads(min = 100)
    val a = prompt(22, 1)
    h.mark("opencode", a, first, lineStart(a))
    assertEquals(h.mark("opencode", a, first, lineStart(a)), None)
    val tiny = Heads(min = 5000)
    tiny.mark("x", a, first, lineStart(a))
    assertEquals(tiny.mark("x", prompt(22, 2), first, lineStart(prompt(22, 2))), None)

  test("short prompts of a client do not push its real heads out"):
    val h = Heads(min = 100)
    val a = prompt(22, 1)
    h.mark("opencode", a, first, lineStart(a))
    for k <- 1 to 20 do h.mark("opencode", Array.fill(80)(k), 50, _ => true)
    val b = prompt(22, 2)
    assertEquals(h.mark("opencode", b, first, lineStart(b)), Some(3004))
