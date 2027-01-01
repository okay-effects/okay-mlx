package okay.mlx

import okay.effects.json.Json

/** Timeline: the shares of the MLX thread's time, the file bounded (no model) */
class TimelineSuite extends munit.FunSuite:
  private def num(j: Json, path: String*): Double =
    path.foldLeft(j)((x, k) => x.field(k).get) match
      case Json.Num(d) => d.toDouble
      case other => fail(s"$other")

  test("the lines add up to the shares, by the sessions decoding"):
    val a = Timeline.Line(1, 10000, 4000, 5000, 500, 100, 5, 900, 400, 2.1, 3, 5.0, 1)
    val b = Timeline.Line(2, 10000, 8000, 0, 0, 200, 0, 0, 560, 0.9, 0, 6.0, 1)
    val j = Timeline.summary(Vector(a, b), 60)
    assertEquals(num(j, "all", "writing_pct"), 60.0)
    assertEquals(num(j, "all", "reading_pct"), 25.0)
    assertEquals(num(j, "all", "idle_pct"), 12.5)
    assertEquals(num(j, "by_decoding", "2", "written_a_second_of_writing"), 100.0)
    assertEquals(num(j, "by_decoding", "1", "written_a_second"), 56.0)
    assertEquals(num(j, "all", "least_room_gb"), 5.0)

  test("a line a period; the file turned over at its bound"):
    val f = java.nio.file.Files.createTempDirectory("timeline").resolve("timeline.tsv")
    val t = Timeline(f, period = 0L, maxBytes = 200L)
    for _ <- 0 until 10 do
      t.tokensOut.addAndGet(3)
      t.took(isBulk = false, 1_000_000L, 1, 0)
    assertEquals(t.since(0).size, 10)
    assertEquals(t.since(0).map(_.out).sum, 30L)
    assert(java.nio.file.Files.size(f) < 400)
    assert(java.nio.file.Files.exists(f.resolveSibling("timeline.tsv.old")))

  test("an idle stretch of status reads leaves no line"):
    val t = Timeline(null, period = 1_000_000_000L)
    val t0 = System.nanoTime()
    t.took(isBulk = false, 1000L, 0, 0, t0 + 30_000_000_000L)
    assertEquals(t.since(0).size, 0)
    t.tokensOut.addAndGet(5)
    t.took(isBulk = false, 1_000_000L, 1, 0, t0 + 32_000_000_000L)
    assertEquals(t.since(0).map(_.out), Vector(5L))
