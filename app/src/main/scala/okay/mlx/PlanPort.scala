package okay.mlx

import mlx.llm.Tokenizer
import weft.graph.{GrammarMode, OptionsGrammar, PlanGrammar, ProgGrammar}

/** THE GRAMMARS AT THE GATEWAY (SPEC §17.6, §17.8): Weft's plan and program grammars as mlx-scala's decode `Port` -
 * before each token the ids whose text keeps the answer a valid prefix are allowed, and the token taken moves the
 * grammar on. So a model that plans cannot write broken JSON, an unknown dependency or a second answer; one that
 * writes a program cannot write what `Prog.parse` would refuse. */
final class PlanPort(text: Int => String, vocab: Int, stops: Set[Int], start: GrammarMode,
    shared: Option[PlanPort.Trie] = None) extends Phase:
  private val trie = shared.getOrElse(new PlanPort.Trie(text, vocab, stops))
  private var mode: GrammarMode = start

  /** the text may end here: a stop token may come, beside what may go on (a program goes on with another line) */
  def done: Boolean = mode.done

  def allowed: Option[Array[Int]] =
    val out = scala.collection.mutable.ArrayBuffer.empty[Int]
    if mode.done then out ++= stops
    trie.walk(mode, out)
    // the grammar is built so a text can always go on; none allowed is a bug, not a model's mistake
    if out.isEmpty then throw new IllegalStateException("the grammar allows no token")
    Some(out.toArray)

  /** a token's yes/no from its own text: the grammar fed its characters (no walk of the vocabulary) */
  override def check: Option[Int => Boolean] = Some { t =>
    if stops.contains(t) then mode.done
    else
      val s = trie.tokenText(t)
      s.nonEmpty && s.foldLeft(Option(mode))((m, c) => m.flatMap(_.next(c))).isDefined
  }

  def took(token: Int): Unit =
    if !stops.contains(token) then
      text(token).foldLeft(Option(mode))((m, c) => m.flatMap(_.next(c))).foreach(mode = _)

object PlanPort:
  /** the mode of the grammar `name` (`plan`, `prog`, `options`, `schema`) starts at, or none for a name this gateway
   * does not know; `kind` is the plan's answer kind, the options' symbols (comma separated), or the schema's TYPE as
   * JSON, or a list of types the answer may be any one of (Weft's `loop.TyJson`, specs/loop.md §3.6): no grammar is
   * coded here per class, the type is sent and its grammar built from it (a model, a patch to it, a table) */
  def start(name: String, kind: String = ""): Option[GrammarMode] = name match
    case "plan" => Some(PlanGrammar.start(kind))
    case "prog" => Some(ProgGrammar.startForWriter)
    case "options" =>
      val os = kind.split(",", -1).toVector.filter(_.nonEmpty)
      if os.isEmpty then None else Some(OptionsGrammar.start(os))
    case "schema" => weft.graph.loop.TyJson.mode(kind) match
      case Right(m) => Some(m)
      case Left(why) => System.err.println(s"[Warn] schema grammar not read: $why"); None
    case _ => None

  /** the port of the grammar `name`, or none for a name this gateway does not know */
  def apply(tokenizer: Tokenizer, stops: Set[Int], name: String, kind: String = ""): Option[PlanPort] =
    val text = (t: Int) => tokenizer.decode(Vector(t))
    start(name, kind).map(m => new PlanPort(text, tokenizer.size, stops, m, Some(trieOf(tokenizer, stops, text))))

  /** the trie of a tokenizer, built ONCE (150k decodes: seconds and tens of MB — a port a request, ten requests a second
   * each built its own, and a batch of ten spent its time there: 0.4 tok/s); read-only after, so shared by every request */
  // by the tokenizer's identity (a few at most: the model and its guest)
  private val tries = scala.collection.mutable.ArrayBuffer.empty[(Tokenizer, Set[Int], Trie)]
  private def trieOf(tokenizer: Tokenizer, stops: Set[Int], text: Int => String): Trie = tries.synchronized {
    tries.find(e => (e._1 eq tokenizer) && e._2 == stops).map(_._3).getOrElse {
      val t = new Trie(text, tokenizer.size, stops)
      if tries.size >= 4 then tries.remove(0)
      tries += ((tokenizer, stops, t)); t
    }
  }

  /** THE VOCABULARY AS A PREFIX TREE: a step follows only the prefixes the grammar allows, so it costs what the valid
   * continuations cost, not the whole vocabulary. Edges and terminal token ids are flat arrays, sorted by node. */
  final class Trie(text: Int => String, vocab: Int, stops: Set[Int]):
    private val texts = new Array[String](vocab)
    /** the text of a token (decoded once, with the trie) */
    def tokenText(t: Int): String = if t >= 0 && t < vocab then texts(t) else ""
    // the edges of a node, contiguous: sorted by (node, character); terminal ids likewise. Built from a map and tuples
    // that are LOCAL here: kept as fields they stayed alive with the trie (a million edges as boxed pairs, a few kept)
    private val (edgeStart, edgeChar, edgeChild, termStart, termIds) =
      val children = scala.collection.mutable.LongMap.empty[Int]
      var nodes = 1
      val terminal = scala.collection.mutable.ArrayBuffer.empty[(Int, Int)]
      for t <- 0 until vocab do
        val s = text(t)
        texts(t) = s
        if s.nonEmpty && !stops.contains(t) then
          var node = 0
          for c <- s do
            node = children.getOrElseUpdate((node.toLong << 32) | c.toLong, { val n = nodes; nodes += 1; n })
          terminal += ((node, t))
      val edges = children.toArray.sortBy(_._1)
      val edgeStart = new Array[Int](nodes + 1)
      val edgeChar = new Array[Char](edges.length)
      val edgeChild = new Array[Int](edges.length)
      val terms = terminal.sortBy(_._1)
      val termStart = new Array[Int](nodes + 1)
      val termIds = new Array[Int](terms.length)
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
      (edgeStart, edgeChar, edgeChild, termStart, termIds)

    /** every token whose whole text is a valid continuation from `from`, collected in `out` */
    def walk(from: GrammarMode, out: scala.collection.mutable.ArrayBuffer[Int]): Unit =
      def go(m: GrammarMode, node: Int): Unit =
        var i = termStart(node)
        while i < termStart(node + 1) do { out += termIds(i); i += 1 }
        var e = edgeStart(node)
        while e < edgeStart(node + 1) do
          m.next(edgeChar(e)).foreach(m2 => go(m2, edgeChild(e)))
          e += 1
      go(from, 0)
