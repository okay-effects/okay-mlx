package okay.mlx

import mlx.llm.Tokenizer
import weft.graph.PlanGrammar

/** THE PLAN GRAMMAR AT THE GATEWAY (SPEC §17.6): Weft's own plan grammar as mlx-scala's decode `Port` - before each
 * token the ids whose text keeps the plan a valid prefix are allowed, and the token taken moves the grammar on. So a
 * model that plans cannot write broken JSON, an unknown dependency or a second answer; it chooses among the forms the
 * grammar allows. */
final class PlanPort(text: Int => String, vocab: Int, stops: Set[Int], want: String = "") extends Phase:
  private val trie = new PlanPort.Trie(text, vocab, stops)
  private var mode: PlanGrammar.Mode = PlanGrammar.start(want)

  /** the plan is complete: only a stop token may follow */
  def done: Boolean = mode.done

  def allowed: Option[Array[Int]] =
    if mode.done then Some(stops.toArray)
    else
      val out = scala.collection.mutable.ArrayBuffer.empty[Int]
      trie.walk(mode, out)
      // the grammar is built so a plan can always go on; none allowed is a bug, not a model's mistake
      if out.isEmpty then throw new IllegalStateException("the plan grammar allows no token")
      Some(out.toArray)

  def took(token: Int): Unit =
    if !stops.contains(token) then
      text(token).foldLeft(Option(mode))((m, c) => m.flatMap(_.next(c))).foreach(mode = _)

object PlanPort:
  def apply(tokenizer: Tokenizer, stops: Set[Int], want: String = ""): PlanPort =
    new PlanPort(t => tokenizer.decode(Vector(t)), tokenizer.size, stops, want)

  /** THE VOCABULARY AS A PREFIX TREE: a step follows only the prefixes the grammar allows, so it costs what the valid
   * continuations cost, not the whole vocabulary. Edges and terminal token ids are flat arrays, sorted by node. */
  final class Trie(text: Int => String, vocab: Int, stops: Set[Int]):
    private val children = scala.collection.mutable.LongMap.empty[Int]
    private var nodes = 1
    private val terminal = scala.collection.mutable.ArrayBuffer.empty[(Int, Int)]
    for t <- 0 until vocab do
      val s = text(t)
      if s.nonEmpty && !stops.contains(t) then
        var node = 0
        for c <- s do
          node = children.getOrElseUpdate((node.toLong << 32) | c.toLong, { val n = nodes; nodes += 1; n })
        terminal += ((node, t))
    // the edges of a node, contiguous: sorted by (node, character)
    private val edges = children.toArray.sortBy(_._1)
    private val edgeStart = new Array[Int](nodes + 1)
    private val edgeChar = new Array[Char](edges.length)
    private val edgeChild = new Array[Int](edges.length)
    private val terms = terminal.sortBy(_._1)
    private val termStart = new Array[Int](nodes + 1)
    private val termIds = new Array[Int](terms.length)
    locally {
      var at = 0; var n = 0
      while n < nodes do
        edgeStart(n) = at
        while at < edges.length && (edges(at)._1 >>> 32).toInt == n do
          edgeChar(at) = (edges(at)._1 & 0xffff).toChar; edgeChild(at) = edges(at)._2; at += 1
        n += 1
      edgeStart(nodes) = at
      at = 0; n = 0
      while n < nodes do
        termStart(n) = at
        while at < terms.length && terms(at)._1 == n do { termIds(at) = terms(at)._2; at += 1 }
        n += 1
      termStart(nodes) = at
    }

    /** every token whose whole text is a valid continuation from `from`, collected in `out` */
    def walk(from: PlanGrammar.Mode, out: scala.collection.mutable.ArrayBuffer[Int]): Unit =
      def go(m: PlanGrammar.Mode, node: Int): Unit =
        var i = termStart(node)
        while i < termStart(node + 1) do { out += termIds(i); i += 1 }
        var e = edgeStart(node)
        while e < edgeStart(node + 1) do
          m.next(edgeChar(e)).foreach(m2 => go(m2, edgeChild(e)))
          e += 1
      go(from, 0)
