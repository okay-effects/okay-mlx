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
    val decoder = Thread(() => while !stop do { mlx(spin(20)); steps.incrementAndGet(); Thread.sleep(30) })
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
