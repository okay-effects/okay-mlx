package okay.mlx

class PartedSuite extends munit.FunSuite:
  private def text(seed: Int, n: Int): Array[Int] =
    val r = java.util.Random(seed)
    Array.fill(n)(r.nextInt(150000))

  test("the same document after another note: parted at the note, its rest known"):
    val p = Parted()
    val (system, document) = (text(1, 400), text(2, 9000))
    assertEquals(p(system ++ text(3, 50) ++ document).map(f => (f.same, f.known)), Some((0, 0.0)))
    val f = p(system ++ text(4, 77) ++ document).get
    assertEquals(f.same, 400)
    assert(f.known > 0.95, f.toString)

  test("a new document after the same system prompt: none of its rest known"):
    val p = Parted()
    val system = text(1, 400)
    p(system ++ text(2, 9000)): Unit
    val f = p(system ++ text(3, 9000)).get
    assertEquals((f.same, f.known), (400, 0.0))

  test("a conversation grown: all of the earlier one is its beginning"):
    val p = Parted()
    val one = text(1, 5000)
    p(one): Unit
    assertEquals(p(one ++ text(2, 300)).map(_.same), Some(5000))

  test("short prompts are left alone"):
    assertEquals(Parted()(text(1, 1999)), None)
