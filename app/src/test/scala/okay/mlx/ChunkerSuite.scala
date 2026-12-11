package okay.mlx

class ChunkerSuite extends munit.FunSuite:
  /** run `steps` chunks against a cost line; the size it settles on */
  private def settle(fixed: Double, perToken: Double, target: Double, min: Int = 64, max: Int = 2048): Int =
    val c = Chunker(min, max)
    var n = c.size
    for _ <- 1 to 40 do n = c.took(n, fixed + perToken * n, target)
    n

  test("weights' read dominates (1200 ms + 1 ms a token): the chunk does not collapse, it is at least the read"):
    val n = settle(1200, 1.0, 250)
    assert(n >= 1000, s"settled at $n")

  test("a cost proportional to the tokens (0 + 10 ms a token): the chunk aims at the target"):
    val n = settle(0, 10.0, 250)
    assert(math.abs(n - 25) <= 64 && n == 64, s"settled at $n")   // 25 tokens: under the floor

  test("proportional and cheap (0 + 0.25 ms a token): aims at the target, 1000 tokens"):
    val n = settle(0, 0.25, 250)
    assert(n >= 800 && n <= 1200, s"settled at $n")

  test("some fixed, some per token (300 + 0.5): the target is reached where it can be"):
    val n = settle(300, 0.5, 400)
    assert(n >= 400 && n <= 800, s"settled at $n")

  test("bounded by min and max"):
    assertEquals(settle(0, 100.0, 10, min = 64), 64)
    assertEquals(settle(0, 0.001, 5000, max = 2048), 2048)

  test("others decoding beside (latency): the floor of the weights' read is dropped, the chunk is as small as it can"):
    val c = Chunker(64, 2048)
    var n = c.size
    for _ <- 1 to 40 do n = c.took(n, 1200 + 1.0 * n, 250, latency = true)
    assertEquals(n, 64)
