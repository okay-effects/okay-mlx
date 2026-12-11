package okay.mlx

/** THE PLAN GRAMMAR AS A DECODE PORT, without a model: a vocabulary of single characters, a valid plan walked
 * character by character - each must be allowed, and only a stop token may end it. */
class PlanPortSuite extends munit.FunSuite:
  private val plan = """{"nodes":[{"id":"a","kind":"derive","how":"model","deps":[],"schema":"text","goal":"abc"},""" +
    """{"id":"b","kind":"answer","how":"pick","deps":["a"],"schema":"text","goal":""}]}"""
  private val chars = plan.distinct.sorted.toVector
  private val stop = chars.size + 7
  private val text: Int => String = id => if id < chars.size then chars(id).toString else "<stop>"
  private def id(c: Char): Int = chars.indexOf(c)

  test("only the next characters of a plan are allowed, and a stop token only at its end") {
    val port = new PlanPort(text, chars.size, Set(stop))
    assertEquals(port.allowed.map(_.toSet), Some(Set(id('{'))))
    assert(!port.done)
    for (c, i) <- plan.zipWithIndex do
      val ok = port.allowed.get.toSet
      assert(ok.contains(id(c)), s"at $i ('$c'): allowed ${ok.map(chars).mkString}")
      assert(!ok.contains(stop), s"a stop token at $i")
      port.took(id(c))
    assert(port.done)
    assertEquals(port.allowed.map(_.toSet), Some(Set(stop)))
  }

  test("a token that would break the plan is not allowed") {
    val port = new PlanPort(text, chars.size, Set(stop))
    port.took(id('{'))
    assert(!port.allowed.get.toSet.contains(id('x')))   // the grammar expects `"` after `{`
  }

  test("the prefix tree follows only the valid prefixes of a token") {
    val vocab = Vector("{", "{\"", "{\"n", "{\"x", "n", "x")
    val port = new PlanPort(i => vocab(i), vocab.size, Set(99))
    assertEquals(port.allowed.map(_.toSet), Some(Set(0, 1, 2)))
    port.took(1)   // `{"` read: a token must continue it, so `{"n` is no longer valid, `n` is
    assertEquals(port.allowed.map(_.toSet), Some(Set(4)))
  }
