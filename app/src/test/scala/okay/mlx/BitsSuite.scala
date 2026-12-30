package okay.mlx

import _root_.mlx.llm.Sensitivity.Cost

/** `Bits` beside requests: the law its whole design rests on, and the line it writes */
class BitsSuite extends munit.FunSuite:
  test("a step of a request, or a prompt's chunk, never runs while a layer is squeezed; nor after a failed window"):
    val thread = MlxBackend.OnThread(share = 0.5, graceMs = 5.0)
    var squeezed = false                     // touched on the MLX thread alone, as the model's own layer is
    val met = java.util.concurrent.atomic.AtomicInteger()
    val ran = java.util.concurrent.atomic.AtomicInteger()
    @volatile var stop = false
    def request(lane: (=> Unit) => Unit) = Thread { () =>
      while !stop do { lane { if squeezed then met.incrementAndGet(); ran.incrementAndGet() }; Thread.sleep(1) } }
    val requests = Vector(request(f => thread(f)), request(f => thread.bulk(f)))
    requests.foreach(_.start())
    var failures = 0
    for i <- 1 to 60 do
      try thread.bulk({
          squeezed = true
          try { Thread.sleep(5); if i % 7 == 0 then throw IllegalStateException("no memory") }
          finally squeezed = false
        }, batch = true)
      catch case _: IllegalStateException => failures += 1
    stop = true
    requests.foreach(_.join())
    assertEquals(met.get, 0)
    assertEquals(failures, 8)
    assert(ran.get > 20, s"${ran.get} request steps beside the job")

  test("the two ways of the same width have a file each; the old one's name stays"):
    assertEquals(Bits.file("a/b", 2, false, 0x6c3d7a88), "a-b-2-6c3d7a88.tsv")
    assertEquals(Bits.file("a/b", 2, true, 0x6c3d7a88), "a-b-2-planes-6c3d7a88.tsv")

  test("a layer's line: the windows weighed by their places"):
    val l = Bits.line(3, Vector(Cost(0.1, 1.0, -0.5, 30), Cost(0.3, 0.8, -1.5, 10))).trim.split('\t')
    assertEquals(l.toVector.take(4), Vector("3", "0.150000", "0.9500", "-0.7500"))
