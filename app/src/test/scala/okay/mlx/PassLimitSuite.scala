package okay.mlx

class PassLimitSuite extends munit.FunSuite:
  /** a read of 143k tokens, 512 asked a pass, by the cost measured on Qwen4 (ms of a pass of n at a depth): the sizes
   * and the times of its passes */
  private def read(limit: Double, slower: Int => Double = _ => 1.0): Vector[(Int, Double)] =
    val p = PassLimit(128)
    var at = 0
    val out = Vector.newBuilder[(Int, Double)]
    while at < 143000 do
      val n = p.of(512)
      val ms = (230 + n * (0.6 + at * 7e-6)) * slower(at)
      p.took(n, ms, limit)
      out += ((n, ms))
      at += n
    out.result()

  test("a long read: 512 while a pass is short, then smaller, no pass near a second"):
    val r = read(750)
    assertEquals(r.head._1, 512)
    assert(r.map(_._2).max < 800, s"${r.map(_._2).max}")
    assertEquals(r.map(_._1), r.map(_._1).sorted.reverse, "never back and forth")
    assert(r.last._1 >= 256, s"${r.last}")
    assert(read(0).forall(_._1 >= 500), "0: no limit")

  test("passes made too small by a hold-up grow back, and stay there"):
    // another program's load at 90-100k: every pass twice as long
    val r = read(750, at => if at > 90000 && at < 100000 then 2.0 else 1.0)
    assert(r.map(_._1).min < 256, "the hold-up is felt")
    val after = r.takeRight(60).map(_._1)
    assert(after.forall(_ >= 224), s"$after")
    assert(after.sliding(2).count(w => w(0) != w(1)) <= 2, s"back and forth: $after")

  test("one slow pass changes nothing, two do; once it is fast the size comes back to what is asked"):
    val p = PassLimit(128)
    p.took(512, 2000, 750)
    p.took(512, 600, 750)
    p.took(512, 2000, 750)
    assertEquals(p.of(512), 512)
    p.took(512, 2000, 750)
    assertEquals(p.of(512), 384)
    for _ <- 1 to 40 do p.took(p.of(512), 3000, 750)
    assertEquals(p.of(512), 128, "not under the least")
    for _ <- 1 to 40 do p.took(p.of(512), 100, 750)
    assertEquals(p.of(512), 512)
    assertEquals(p.of(40), 40, "a prompt's rest is not made bigger")
