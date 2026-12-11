package okay.mlx

import mlx.llm.Port

/** PORTS COMPOSED, without a model: a fixed set of allowed tokens stands for a port. */
class PortsSuite extends munit.FunSuite:
  private final class Fixed(ids: Option[Set[Int]]) extends Port:
    val taken = scala.collection.mutable.ArrayBuffer.empty[Int]
    def allowed: Option[Array[Int]] = ids.map(_.toArray)
    def took(token: Int): Unit = taken += token

  test("both ports: the intersection of what they allow, and each told the token") {
    val a = Fixed(Some(Set(1, 2, 3))); val b = Fixed(Some(Set(2, 3, 4)))
    val c = Ports.both(a, b)
    assertEquals(c.allowed.map(_.toSet), Some(Set(2, 3)))
    c.took(2)
    assertEquals(a.taken.toList, List(2))
    assertEquals(b.taken.toList, List(2))
  }

  test("both ports: one that allows any does not narrow the other") {
    val a = Fixed(Some(Set(1, 2))); val any = Fixed(None)
    assertEquals(Ports.both(a, any).allowed.map(_.toSet), Some(Set(1, 2)))
    assertEquals(Ports.both(any, a).allowed.map(_.toSet), Some(Set(1, 2)))
    assertEquals(Ports.both(any, any).allowed, None)
  }

  /** a phase that ends after `n` tokens */
  private final class Countdown(n: Int) extends Phase:
    private var left = n
    val taken = scala.collection.mutable.ArrayBuffer.empty[Int]
    def done: Boolean = left <= 0
    def allowed: Option[Array[Int]] = Some(Array(left))
    def took(token: Int): Unit = { taken += token; left -= 1 }

  test("andThen: the first phase until it is done, the next after it") {
    val first = Countdown(2); val next = Fixed(Some(Set(9)))
    val p = Ports.andThen(first, next)
    assertEquals(p.allowed.map(_.toSet), Some(Set(2)))
    p.took(5)
    assertEquals(first.taken.toList, List(5))
    assertEquals(p.allowed.map(_.toSet), Some(Set(1)))
    p.took(5)
    assertEquals(p.allowed.map(_.toSet), Some(Set(9)))
    p.took(9)
    assertEquals(next.taken.toList, List(9))
    assertEquals(first.taken.toList, List(5, 5))
  }
