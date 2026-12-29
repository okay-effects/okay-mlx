package okay.mlx

import java.util.concurrent.atomic.AtomicInteger

/** The MLX thread's two lanes: a stream of long bulk tasks (a prompt's chunks) must not starve the short steps
 * (a decoding session), and the bulk lane must not starve either; alone, a bulk task goes at once. */
class LanesSuite extends munit.FunSuite:
  private def spin(ms: Int): Unit =
    val end = System.nanoTime() + ms * 1_000_000L
    while System.nanoTime() < end do ()

  test("steps beside a long prompt: many a second, and the prompt still moves"):
    val mlx = MlxBackend.OnThread(share = 0.5, graceMs = 500.0)
    mlx.decoders.incrementAndGet()
    val steps = AtomicInteger()
    val chunks = AtomicInteger()
    @volatile var stop = false
    val prompt = Thread(() => while !stop do { mlx.bulk(spin(200)); chunks.incrementAndGet() })
    prompt.start()
    // a slow turnaround (writing the token out): the share is kept for it all the same
    // (spun, not slept: macOS stretches a background process's 30 ms sleep to 200 and more, and the steps were too few)
    val decoder = Thread(() => while !stop do { mlx(spin(20)); steps.incrementAndGet(); spin(30) })
    decoder.start()
    Thread.sleep(4000)
    stop = true
    prompt.join(); decoder.join()
    // in one lane in arrival order: a step each chunk, 4 s / 220 ms = ~18 steps; with the share: about half the time
    assert(steps.get >= 30, s"only ${steps.get} steps beside the prompt")
    assert(chunks.get >= 6, s"the prompt starved: ${chunks.get} chunks")

  test("a prompt alone is read at full speed"):
    val mlx = MlxBackend.OnThread(share = 0.5, graceMs = 500.0)
    val t = System.nanoTime()
    for _ <- 1 to 10 do mlx.bulk(spin(50))
    val ms = (System.nanoTime() - t) / 1e6
    assert(ms < 650, s"10 chunks of 50 ms took $ms ms")

  test("tasks run on the one thread, and a failure reaches its caller"):
    val mlx = MlxBackend.OnThread()
    val a = mlx(Thread.currentThread().getName)
    val b = mlx.bulk(Thread.currentThread().getName)
    assertEquals(a, "mlx")
    assertEquals(b, "mlx")
    intercept[IllegalStateException](mlx(throw IllegalStateException("x")))
    assertEquals(mlx(1 + 1), 2)

  test("the bulk lane takes the prompt with the fewest tokens left first, not the oldest"):
    val mlx = MlxBackend.OnThread(share = 1.0, graceMs = 0.0)
    val gate = java.util.concurrent.CountDownLatch(1)
    val order = java.util.concurrent.ConcurrentLinkedQueue[String]()
    val busy = Thread(() => { mlx.bulk(gate.await()); () })
    busy.start(); Thread.sleep(100)
    val long = Thread(() => { mlx.bulk(order.add("long"), 150_000); () })
    long.start(); Thread.sleep(100)
    val short = Thread(() => { mlx.bulk(order.add("short"), 190); () })
    short.start(); Thread.sleep(100)
    gate.countDown()
    Seq(busy, long, short).foreach(_.join())
    assertEquals(order.toArray.toSeq, Seq("short", "long"))

  test("a long prompt read for longer than the age goes before younger short ones (no starvation)"):
    val mlx = MlxBackend.OnThread(share = 1.0, graceMs = 0.0)
    val before = MlxBackend.OnThread.ageNanos
    MlxBackend.OnThread.ageNanos = 50_000_000L
    try
      val gate = java.util.concurrent.CountDownLatch(1)
      val order = java.util.concurrent.ConcurrentLinkedQueue[String]()
      val busy = Thread(() => { mlx.bulk(gate.await()); () })
      busy.start(); Thread.sleep(100)
      val old = System.nanoTime() - 200_000_000L   // its request began reading 200 ms ago
      val long = Thread(() => { mlx.bulk(order.add("long"), 17_000, old); () })
      long.start(); Thread.sleep(50)
      val short = Thread(() => { mlx.bulk(order.add("short"), 4_476); () })
      short.start(); Thread.sleep(50)
      gate.countDown()
      Seq(busy, long, short).foreach(_.join())
      assertEquals(order.toArray.toSeq, Seq("long", "short"))
    finally MlxBackend.OnThread.ageNanos = before

  test("an interactive prompt goes before a batch job's, even a shorter or older one"):
    val mlx = MlxBackend.OnThread(share = 1.0, graceMs = 0.0)
    val gate = java.util.concurrent.CountDownLatch(1)
    val order = java.util.concurrent.ConcurrentLinkedQueue[String]()
    val busy = Thread(() => { mlx.bulk(gate.await()); () })
    busy.start(); Thread.sleep(100)
    val ancient = System.nanoTime() - 3_600_000_000_000L
    val batch = Thread(() => { mlx.bulk(order.add("batch"), 100, ancient, batch = true); () })
    batch.start(); Thread.sleep(50)
    val person = Thread(() => { mlx.bulk(order.add("person"), 17_000); () })
    person.start(); Thread.sleep(50)
    gate.countDown()
    Seq(busy, batch, person).foreach(_.join())
    assertEquals(order.toArray.toSeq, Seq("person", "batch"))

  test("a request is a batch job's by its header or by its client"):
    assert(Switching.isBatch("anything", Some("batch")))
    assert(!Switching.isBatch("opencode", None))
    assert(!Switching.isBatch("opencode@s1", Some("interactive")))
