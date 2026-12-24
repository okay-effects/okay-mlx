package okay.mlx

class HeapBackSuite extends munit.FunSuite:
  private val s = 1_000_000_000L

  test("due: while requests come and once after the last one; never when off"):
    assert(HeapBack.due(100 * s, 70 * s, 0, running = true, 30), "a request is running")
    assert(HeapBack.due(100 * s, 70 * s, 90 * s, running = false, 30), "one came since")
    assert(!HeapBack.due(100 * s, 70 * s, 60 * s, running = false, 30), "nothing since: idle, left alone")
    assert(!HeapBack.due(100 * s, 90 * s, 95 * s, running = true, 30), "too soon")
    assert(!HeapBack.due(100 * s, 0, 95 * s, running = true, 0), "off")

  test("what is alive survives a give-back, and the heap is allocated from after it"):
    val alive = Vector.tabulate(20000)(i => s"kept $i" * 5)
    val big = Array.tabulate(3_000_000)(identity)
    for round <- 1 to 5 do
      var garbage = Vector.tabulate(200_000)(i => Array.fill(20)(i + round))
      assertEquals(garbage.last(19), 199_999 + round)
      garbage = Vector.empty
      HeapBack.now()
      assertEquals(alive(777), "kept 777" * 5)
      assertEquals(alive.map(_.length.toLong).sum, (0 until 20000).map(i => s"kept $i".length * 5L).sum)
      assertEquals(big.foldLeft(0L)(_ + _), 2_999_999L * 3_000_000L / 2)

  test("threads allocating while it is given back over and over see only their own values"):
    val until = System.nanoTime() + 5 * s
    val wrong = java.util.concurrent.atomic.AtomicReference("")
    val threads = (1 to 6).map { t =>
      Thread { () =>
        var n = 0
        var kept = Vector.empty[Array[Int]]
        while System.nanoTime() < until && wrong.get.isEmpty do
          n += 1
          val a = Array.fill(if n % 50 == 0 then 40_000 else 16)(t * 1_000_000 + n)
          kept = (if kept.length > 400 then kept.drop(200) else kept) :+ a
          if n % 1000 == 0 then kept.foreach(k => if k.exists(_ != k(0)) then wrong.set(s"thread $t: ${k.toSet}"))
      }
    }
    threads.foreach(_.start())
    var rounds = 0
    while System.nanoTime() < until do { HeapBack.now(); rounds += 1 }
    threads.foreach(_.join())
    assertEquals(wrong.get, "")
    assert(rounds > 3, rounds)
