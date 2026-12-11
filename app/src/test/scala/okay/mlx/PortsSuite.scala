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
