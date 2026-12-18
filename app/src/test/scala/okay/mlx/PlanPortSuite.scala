package okay.mlx

import weft.graph.ProgGrammar

/** THE GRAMMARS AS DECODE PORTS, without a model: a vocabulary of single characters, a valid text walked character
 * by character - each must be allowed, and only a stop token may end it. */
class PlanPortSuite extends munit.FunSuite:
  private val plan = """{"nodes":[{"id":"r1","kind":"derive","how":"calc","deps":[],"schema":"number","goal":"1+2"},""" +
    """{"id":"r2","kind":"derive","how":"calc","deps":[],"schema":"number","goal":"3*1"},""" +
    """{"id":"ans","kind":"answer","how":"vote","deps":["r1","r2"],"schema":"number","goal":""}]}"""
  private val chars = plan.distinct.sorted.toVector
  private val stop = chars.size + 7
  private val text: Int => String = id => if id < chars.size then chars(id).toString else "<stop>"
  private def id(c: Char): Int = chars.indexOf(c)

  test("only the next characters of a plan are allowed, and a stop token only at its end") {
    val port = new PlanPort(text, chars.size, Set(stop), weft.graph.PlanGrammar.start())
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
    val port = new PlanPort(text, chars.size, Set(stop), weft.graph.PlanGrammar.start())
    port.took(id('{'))
    assert(!port.allowed.get.toSet.contains(id('x')))   // the grammar expects `"` after `{`
  }

  test("the prefix tree follows only the valid prefixes of a token") {
    val vocab = Vector("{", "{\"", "{\"n", "{\"x", "n", "x")
    val port = new PlanPort(i => vocab(i), vocab.size, Set(99), weft.graph.PlanGrammar.start())
    assertEquals(port.allowed.map(_.toSet), Some(Set(0, 1, 2)))
    port.took(1)   // `{"` read: a token must continue it, so `{"n` is no longer valid, `n` is
    assertEquals(port.allowed.map(_.toSet), Some(Set(4)))
  }

  test("a program walks to its end, a stop allowed at a line's end beside the next line") {
    val program = "x = 6 * 7\nif x > 40:\n    answer = x\n"
    val cs = (program.distinct.sorted.toVector ++ Vector('q')).distinct
    val end = cs.size + 7
    val t: Int => String = i => if i < cs.size then cs(i).toString else "<stop>"
    def ix(c: Char): Int = cs.indexOf(c)
    val port = new PlanPort(t, cs.size, Set(end), ProgGrammar.start)
    assert(port.allowed.get.toSet.contains(ix('x')))
    assert(port.done)  // an empty program is a program: a stop is allowed at once, and lines may follow
    for (c, i) <- program.zipWithIndex do
      val ok = port.allowed.get.toSet
      assert(ok.contains(ix(c)), s"at $i ('${c}'): allowed ${ok.map(cs).mkString}")
      // a stop never where a line is unfinished (after an operator or a colon); a finished last line may end
      // the program without its newline (okay-weft 36e068b), so a stop may come after `x = 6 * 7` too
      if i > 0 && "=*:>".contains(program(i - 1)) then assert(!ok.contains(end), s"a stop token at $i")
      port.took(ix(c))
    assert(port.done)
    assert(port.allowed.get.toSet.contains(end))
  }

  test("a program's port refuses what would not parse") {
    val program = "x = (\n"
    val cs = program.distinct.sorted.toVector
    val t: Int => String = i => cs(i).toString
    def ix(c: Char): Int = cs.indexOf(c)
    val port = new PlanPort(t, cs.size, Set(999), ProgGrammar.start)
    for c <- "x = (" do { assert(port.allowed.get.toSet.contains(ix(c)), s"refused `$c`"); port.took(ix(c)) }
    // an open bracket is no place for a line end
    assert(!port.allowed.get.toSet.contains(ix('\n')))
  }

  test("the name selects the grammar, and an unknown name none") {
    assert(PlanPort.start("plan").isDefined)
    assert(PlanPort.start("prog").isDefined)
    assert(PlanPort.start("options", "yes,no").isDefined)
    assert(PlanPort.start("options", "").isEmpty, "no option, no grammar")
    assert(PlanPort.start("rules").isEmpty)
  }

  test("a reader's port allows only its options") {
    val cs = "yesnoq".distinct.sorted.toVector
    val end = cs.size + 3
    val t: Int => String = i => if i < cs.size then cs(i).toString else "<stop>"
    def ix(c: Char): Int = cs.indexOf(c)
    val port = new PlanPort(t, cs.size, Set(end), PlanPort.start("options", "yes,no").get)
    assert(!port.done, "an empty text is no option")
    assert(!port.allowed.get.toSet.contains(end))
    assert(!port.allowed.get.toSet.contains(ix('q')), "no token for a character no option has")
    for c <- "yes" do { assert(port.allowed.get.toSet.contains(ix(c)), s"refused `$c`"); port.took(ix(c)) }
    assert(port.done)
    assert(port.allowed.get.toSet.contains(end))
    assert(!port.allowed.get.toSet.contains(ix('n')), "yes is a whole option")
  }

  test("a schema grammar comes with its type: a patch to a model, or no fault, and nothing else") {
    import weft.graph.loop.*
    val model = """{"class":"table","columns":[{"name":"n","ty":"Int"}],"rows":[[1],[2]],""" +
      """"ask":{"what":"the sum of n","kind":{"t":"Count"}},"unused":[]}"""
    val p = ModelJson.decode(model).fold(e => fail(e), identity)
    val t = Problem.typed
    val kind = TyJson.kind(List(PatchLang.ty(t.ty, t.toVal(p)), ChatHost.noFault))
    val patch = """{"put":[{"at":"rows[1][0]","value":3}],"append":[],"remove":[]}"""
    val cs = (patch + "{\"fault\":false}x\"").distinct.sorted.toVector
    val end = cs.size
    val tx: Int => String = i => if i < cs.size then cs(i).toString else "<stop>"
    def ix(c: Char) = cs.indexOf(c)
    def port = new PlanPort(tx, cs.size, Set(end), PlanPort.start("schema", kind).get)
    val one = port
    for c <- patch do { assert(one.allowed.get.toSet.contains(ix(c)), s"refused `$c`"); one.took(ix(c)) }
    assert(one.done)
    // a cell of an Int column cannot take a text
    val two = port
    for c <- """{"put":[{"at":"rows[1][0]","value":""" do two.took(ix(c))
    assert(!two.allowed.get.toSet.contains(ix('"')))
    assert(PlanPort.start("schema", "{").isEmpty)
  }

  test("jump-forward: what the plan grammar allows one way is forced, and it is the plan's own text") {
    val encode = (s: String) => s.map(id).toArray
    val port = new PlanPort(text, chars.size, Set(stop), weft.graph.PlanGrammar.start(), encode = Some(encode))
    val first = port.forced.map(text).mkString
    assert(first.length >= 2 && plan.startsWith(first), s"forced at the start: $first")
    var at = 0
    var jumped = 0
    while at < plan.length do
      val f = port.forced
      if f.nonEmpty then
        val s = f.map(text).mkString
        assert(plan.startsWith(s, at), s"forced at $at: '$s', the plan has '${plan.slice(at, at + s.length)}'")
        f.foreach(port.took); at += f.length; jumped += f.length
      else
        port.took(id(plan(at))); at += 1
    assert(port.done)
    assert(jumped > plan.length / 4, s"jumped $jumped of ${plan.length}")
  }

  test("jump-forward under a lesson: the forced run is cut where the lesson forbids") {
    val encode = (s: String) => s.map(id).toArray
    val port = new PlanPort(text, chars.size, Set(stop), weft.graph.PlanGrammar.start(), encode = Some(encode))
    val full = port.forced
    val vocab = new Vocab { def size = chars.size; def encode(t: String) = t.map(id).toArray }
    val lesson = LessonPort(Vector(ForbiddenTokens("l", Set(full(2)))), vocab)
    assertEquals(Ports.both(port, lesson).forced.toSeq, full.take(2).toSeq)
    assertEquals(Ports.both(lesson, port).forced.toSeq, full.take(2).toSeq)
    assertEquals(port.forced.toSeq, full.toSeq)   // asking changed nothing
  }

  test("no jump without an encoder") {
    assert(new PlanPort(text, chars.size, Set(stop), weft.graph.PlanGrammar.start()).forced.isEmpty)
  }
