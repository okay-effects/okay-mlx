package okay.mlx

/** ShortHeads: the beginning a client's short prompts share (no model) */
class ShortHeadsSuite extends munit.FunSuite:
  private def prompt(rules: Int, question: Int*): Array[Int] = Array.fill(60)(rules) ++ question ++ Array.fill(20)(9)

  test("the third prompt with one beginning is given its place; another beginning is not mixed in"):
    val h = ShortHeads(min = 40)
    assertEquals(h.mark("job", prompt(7, 1)), None)
    assertEquals(h.mark("job", prompt(7, 2)), None)
    assertEquals(h.mark("job", prompt(7, 3)), Some(60))
    assertEquals(h.mark("job", prompt(8, 1)), None)
    assertEquals(h.mark("job", prompt(7, 4)), Some(60))
    assertEquals(h.mark("another", prompt(7, 5)), None)

  test("a word met by chance does not move the place"):
    val h = ShortHeads(min = 40)
    h.mark("job", prompt(7, 1)); h.mark("job", prompt(7, 2))
    assertEquals(h.mark("job", prompt(7, 3)), Some(60))
    for q <- 0 until 10 do h.mark("job", prompt(7, 5, 6, 50 + q))
    assertEquals(h.mark("job", prompt(7, 5, 6, 70)), Some(60))

  test("the same prompt again and again: a place before its last token, never the whole"):
    val h = ShortHeads(min = 40)
    val p = prompt(7, 1)
    h.mark("job", p); h.mark("job", p)
    assertEquals(h.mark("job", p), Some(p.length - 1))

  test("nothing under the least"):
    val h = ShortHeads(min = 100)
    for q <- 0 until 4 do assertEquals(h.mark("job", prompt(7, q + 1)), None)
