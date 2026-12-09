package okay.mlx

import okay.mlx.Ceiling.Holder

class CeilingSuite extends munit.FunSuite:
  private val G = 1_000_000_000L
  private def h(name: String, gb: Int, idle: Long = 0, busy: Boolean = false, key: String = "") =
    Holder("x", name, if key.isEmpty then name else key, gb * G, idle * 1_000_000_000L, busy)

  test("it fits: nothing is given back") {
    assertEquals(Ceiling.plan(Vector(h("a", 10)), "b", "b", 10 * G, 30 * G), Right(Vector.empty))
  }

  test("an idle holder gives back what the ceiling needs, the longest idle first") {
    val hs = Vector(h("a", 15, idle = 5), h("b", 15, idle = 50))
    val Right(freed) = Ceiling.plan(hs, "c", "c", 15 * G, 30 * G): @unchecked
    assertEquals(freed.map(_.name), Vector("b"))
  }

  test("a busy holder is never given back: the load is refused, naming who holds what") {
    val hs = Vector(h("busy-model", 25, busy = true), h("idle", 3, idle = 9))
    val Left(why) = Ceiling.plan(hs, "c", "c", 20 * G, 30 * G): @unchecked
    assert(why.contains("busy-model") && why.contains("memory ceiling"), why)
  }

  test("the same files held twice count once, and a model already held needs nothing more") {
    val hs = Vector(h("gateway", 20, key = "k"), h("weft", 20, key = "k"))
    assertEquals(Ceiling.plan(hs, "k", "again", 20 * G, 25 * G), Right(Vector.empty))
  }

  test("a model bigger than the ceiling itself is refused with that said") {
    val Left(why) = Ceiling.plan(Vector.empty, "c", "big", 40 * G, 30 * G): @unchecked
    assert(why.contains("more than the ceiling"), why)
  }

  test("the share of Weft's held conversations: all until the ceiling's last tenth, then down to nothing") {
    assertEquals(Ceiling.share(50 * G, 100 * G), None)
    assertEquals(Ceiling.share(90 * G, 100 * G), None)
    assertEquals(Ceiling.share(95 * G, 100 * G).map(x => math.round(x * 100)), Some(50L))
    assertEquals(Ceiling.share(100 * G, 100 * G), Some(0.0))
    assertEquals(Ceiling.share(120 * G, 100 * G), Some(0.0))
  }
