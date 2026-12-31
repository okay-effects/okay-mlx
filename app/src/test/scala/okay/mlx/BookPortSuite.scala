package okay.mlx

import okay.effects.json.Json
import okay.llm.*
import okay.llm.Streamer.Part
import okay.scala3.*
import okay.scala3.std.*

import java.nio.file.Files

/** `<model>+<book>`: the book first, then the model, and it is always seen which of them spoke */
class BookPortSuite extends munit.FunSuite:
  private val dir = Files.createTempDirectory("books")
  for d <- Vector("physics", "broken", "rows") do Files.createDirectories(dir.resolve(d))
  Files.writeString(dir.resolve("physics/book.pl"), """
    :- solver(work(work:"J", force:"N", way:"m"), formula("work = force * way")) @ stated("Work is force by way", "phys").
    :- solver(motion(energy:"J", mass:"kg", speed:"m/s"), formula("energy = 1/2 * mass * speed^2"))
      @ proved("Energy is half of mass by speed squared", "phys").
    :- same(work, energy) @ said("work is energy").""")
  Files.writeString(dir.resolve("broken/book.pl"), "whale(")

  /** a model: what it reads, and what it says itself, a character a piece */
  private final class Fake(reading: String, free: String = "I would guess.", words: String = "") extends Llm.Backend:
    var asked = Vector.empty[Ask]
    def name = "org/fake"
    override def models = Vector(name, "able/org/fake", "org/other")
    def count(ask: Ask) = 1
    /** its reply whatever is asked */
    def own(ask: Ask) = Fake("", reading).start(ask.copy(format = None))
    def start(ask: Ask) =
      asked :+= ask
      val last = ask.messages.last("content").string
      val all = if ask.format.isEmpty then { if last.contains("was computed") then words else free }
        else if last.startsWith("Read the question") then reading else "{\"why\":\"so\",\"answer\":\"yes\"}"
      new Llm.Generation:
        private var at = 0
        def next() = if at == all.length then None else { at += 1; Some(all.substring(at - 1, at)) }
        def text = all.take(at)
        def timing = Timing(1, 1, at, 1)
        def byStop = true
        def close() = ()

  private def port(m: Fake, trained: Boolean = false) =
    BookPort(m, Inside.of(m).backend(_), Books(dir), (_, _) => trained)
  private val sled = "{\"known\":[{\"name\":\"force\",\"value\":\"100 N\"},{\"name\":\"way\",\"value\":\"4 m\"}," +
    "{\"name\":\"mass\",\"value\":\"50 kg\"}],\"target\":\"speed\"}"
  private val nothing = "{\"known\":[],\"target\":\"none\"}"
  private def user(s: String) = Inside.message("user", s)
  private def ask(messages: Json*) = Ask(messages.toVector, model = Some("org/fake+physics"))

  /** the turn as a client sees it: its thinking, its text, and the reply at its end */
  private def turn(b: Llm.Backend, a: Ask): (String, String, Reply) =
    val g = b.start(a)
    val s = Streamer(a.thinking)
    val parts = Iterator.continually(g.next()).takeWhile(_.isDefined).flatMap(p => s.push(p.get)).toVector ++ s.flush()
    g.close()
    (parts.collect { case Part.Thinking(t) => t }.mkString, parts.collect { case Part.Text(t) => t }.mkString,
      g.reply(a.thinking, a.tools))

  test("a book that can be read is an addition to the model there is"):
    assertEquals(port(Fake("")).models, Vector("org/fake", "org/fake+physics", "able/org/fake", "org/other"))
    assertEquals(BookPort(Fake(""), _ => fail("asked"), Books(dir.resolve("none")), (_, _) => false).models,
      Vector("org/fake", "able/org/fake", "org/other"))

  test("what the book tells is the program's words, with its reasons; the same streamed and whole, thinking or not"):
    for thinking <- Vector(false, true) do
      val m = Fake(sled)
      val (thought, text, reply) = turn(port(m), ask(user("How fast is the sled?")).copy(thinking = thinking))
      assertEquals(thought, "")
      assertEquals(text, reply.content)
      assert(text.startsWith("**The speed is 4 m/s.**\n\nSteps:\n- work = 400 J by work\n"), text)
      assert(text.contains("- “Work is force by way” (phys)"), text)
      assert(m.asked.forall(_.format.isDefined), "the model's own words were asked for")

  test("in the language of the question, the program's value beside; a sentence with another number is not said"):
    def said(words: String) = turn(port(Fake(sled, words = words)), ask(user("Как быстро едут сани?")))._2
    assert(said("Сани едут 4 м/с.").startsWith("Сани едут 4 м/с.\n\n**speed = 4 m/s**\n\nШаги:\n"))
    assert(said("Сани едут 5 м/с.").startsWith("**The speed is 4 m/s.**\n\nШаги:\n"))

  test("what the book does not tell the model says, marked: after its thinking, and not before a call alone"):
    val mark = "> *Not from the book “physics”: the model's own words.*\n\n"
    val (_, text, reply) = turn(port(Fake(nothing)), ask(user("Who was Newton?")))
    assertEquals((text, reply.content), (mark + "I would guess.", mark + "I would guess."))
    val (thought, after, r) = turn(port(Fake(nothing, "Hm, <b>.</think>\n\nA man.")),
      ask(user("Who was Newton?")).copy(thinking = true))
    assertEquals((thought.trim, after, r.content), ("Hm, <b>.", mark + "A man.", mark + "A man."))
    val call = "<tool_call>\n{\"name\": \"read\", \"arguments\": {}}\n</tool_call>"
    val (_, none, c) = turn(port(Fake(nothing, call)), ask(user("Read it")))
    assertEquals((none, c.content, c.toolCalls.map(_.name)), ("", "", Vector("read")))
    val lacking = turn(port(Fake("{\"known\":[{\"name\":\"way\",\"value\":\"4 m\"}],\"target\":\"speed\"}")),
      ask(user("How fast?")))._2
    assert(lacking.startsWith("> *Not from the book “physics” (speed is not found from way): the model's"), lacking)
    // a reading that is no reading is not an answer either
    assert(turn(port(Fake("{")), ask(user("How fast?")))._2.startsWith("> *Not from the book"))

  test("other models, an agent's step, a title and a format of its own go by; the mark is not read again"):
    val m = Fake(sled)
    val b = port(m)
    def by(a: Ask) = { m.asked = Vector.empty; turn(b, a); m.asked }
    val hi = user("How fast is the sled?")
    assertEquals(by(ask(hi).copy(model = Some("org/other"))).map(_.model), Vector(Some("org/other")))
    val tool = Json.obj("role" -> Json.Str("tool"), "content" -> Json.Str("a file"))
    assertEquals(by(ask(hi, Inside.message("assistant", ""), tool)).map(_.model), Vector(Some("org/fake")))
    assertEquals(by(ask(Inside.message("system", "You are a title generator."), hi)).size, 1)
    assertEquals(by(ask(hi).copy(format = Some(Json.obj()))).size, 1)
    m.asked = Vector.empty
    val own = port(Fake(nothing))
    val before = turn(own, ask(hi))._2
    val f = Fake(nothing)
    turn(port(f), ask(hi, Inside.message("assistant", before), user("And why?")))
    assertEquals(f.asked.last.messages(1)("content").string, "I would guess.")

  test("a shelf: several books at once are one program; of the whole shelf the model chooses by the question"):
    val root = Files.createTempDirectory("shelf")
    def put(name: String, text: String) =
      Files.createDirectories(root.resolve(name)); Files.writeString(root.resolve(name).resolve("book.pl"), text)
    put("work", "% about: forces and the work they do\n:- solver(work(work:\"J\", force:\"N\", way:\"m\"), " +
      "formula(\"work = force * way\")) @ proved(\"Work is force by way\", \"work\").")
    put("motion", ":- solver(motion(work:\"J\", mass:\"kg\", speed:\"m/s\"), formula(\"work = 1/2 * mass * speed^2\"))" +
      " @ proved(\"Work is half of mass by speed squared\", \"motion\").")
    val books = Books(root)
    assertEquals(books.names, Vector("motion", "work"))
    assertEquals(books.about("work"), "forces and the work they do")
    assertEquals(books.about("motion"), "mass, speed, work")
    assertEquals(BookPort.list(books)("data").list.map(_("id").string).toVector, Vector("motion", "work"))
    /** the model that chooses `chosen` of the shelf */
    class Chooser(chosen: String) extends Llm.Backend:
      val m = Fake(sled)
      var picks = 0
      def name = m.name
      override def models = m.models
      def count(ask: Ask) = 1
      def start(ask: Ask) =
        if ask.messages.last("content").string.startsWith("Books, each") then { picks += 1; Fake(chosen).own(ask) }
        else m.start(ask)
    def said(chosen: String, model: String, q: String = "How fast is the sled?") =
      val c = Chooser(chosen)
      val b = BookPort(c, Inside.of(c).backend(_), books, (_, _) => false)
      (turn(b, ask(user(q)).copy(model = Some(model)))._2, c.picks)
    // a law of one gives the work, a law of the other the speed: neither tells it alone
    assert(said("", "org/fake+work+motion")._1.startsWith("**The speed is 4 m/s.**"))
    assert(said("", "+motion")._1.startsWith("> *Not from the book “motion”"))
    val (both, picks) = said("{\"books\":[\"work\",\"motion\"]}", "+books")
    assert(both.startsWith("**The speed is 4 m/s.**") && both.contains("(motion)") && both.contains("(work)"), both)
    assertEquals(picks, 1)
    assert(said("{\"books\":[]}", "+books")._1.startsWith("> *Not from the book “books” (no book of the shelf"))
    assert(port(Fake("")).models.forall(!_.endsWith("+books")), "one book is no shelf")
    // the sled's force and way are of no quantity of `motion`: the book that measures them is put beside it
    assertEquals(books.beside(Vector("motion"), "A force of 100 N acts for 4 m on a sled of 50 kg."), Vector("work"))
    assertEquals(books.beside(Vector("motion"), "A sled of 50 kg has 400 J, 5 times more."), Vector.empty)
    val (alone, once) = said("{\"books\":[\"motion\"]}", "+books",
      "A force of 100 N acts for 4 m on a sled of 50 kg. How fast is it?")
    assert(alone.startsWith("**The speed is 4 m/s.**"), alone)
    assertEquals(once, 1)
    val c = Chooser("")
    assertEquals(BookPort(c, Inside.of(c).backend(_), books, (_, _) => false).models.take(4),
      Vector("org/fake", "org/fake+motion", "org/fake+work", "org/fake+books"))

  test("a question that leans on the one before is read with it"):
    val q = BookPort.question(ask(user("A sled of 50 kg?"), Inside.message("assistant", "**The speed is 4 m/s.**\n\nSteps:"),
      user("And of 100 kg?"))).get
    assertEquals(q.now, "And of 100 kg?")
    assert(q.whole.contains("Asked: A sled of 50 kg?\nAnswered: The speed is 4 m/s."), q.whole)

  test("the addition's weights, if it has them, read and speak too; `plain/` is the model as it is"):
    def models(name: String, trained: Boolean) =
      val m = Fake(nothing)
      turn(port(m, trained), ask(user("Who was Newton?")).copy(model = Some(name)))
      m.asked.flatMap(_.model)
    assertEquals(models("org/fake+physics", false), Vector("org/fake", "org/fake"))
    assertEquals(models("org/fake+physics", true), Vector("org/fake+physics", "org/fake+physics"))
    assertEquals(models("able/org/fake+physics", false), Vector("org/fake", "able/org/fake"))
    assertEquals(models("+physics", false), Vector("org/fake", "org/fake"))
    assertEquals(models("plain/org/fake+physics", false), Vector("plain/org/fake"))
    assertEquals(models("org/fake+gone", false), Vector("org/fake+gone"))

  test("pairs to train on are read line by line, and a bad line is said"):
    val f = dir.resolve("pairs.jsonl")
    Files.writeString(f, "{\"prompt\":\"a\",\"answer\":\"b\"}\n\n{\"prompt\":\"c\",\"answer\":\"d\"}\n")
    assertEquals(PleTrain.pairs(Some(f.toString)), Right(Vector("a" -> "b", "c" -> "d")))
    assertEquals(PleTrain.pairs(None), Right(Vector.empty))
    Files.writeString(f, "{\"prompt\":\"a\"}")
    assert(PleTrain.pairs(Some(f.toString)).isLeft)

  test("through the gateway, itself a program: whole and streamed"):
    type Gw[X] = (Llm + Http + Clock + Fresh + Log)[X]
    def post(stream: Boolean) =
      val body = Json.obj("model" -> Json.Str("org/fake+physics"), "stream" -> Json.Bool(stream),
        "messages" -> Json.arr(user("Как быстро едут сани?")))
      val out = java.io.ByteArrayOutputStream()
      run(Log.collect()(Fresh.from(0)(Clock.system(Http.socket(out)(Llm.on(port(Fake(sled, words = "Они едут 4 м/с.")))(
        Gateway.route[Gw](Request("POST", "/v1/chat/completions", Map.empty, body.render))))))))
      out.toString("UTF-8")
    for stream <- Vector(false, true) do
      val said = post(stream)
      assert(said.contains("Они едут 4 м/с.\\n\\n**speed = 4 m/s**"), said)

  test("rows forgotten, the book beside them stays; with no book the folder goes"):
    val root = Files.createTempDirectory("additions")
    for (d, files) <- Vector("book" -> Vector("book.pl", "recipe.json", "m.safetensors"), "rows" -> Vector("recipe.json")) do
      Files.createDirectories(root.resolve(d))
      files.foreach(f => Files.writeString(root.resolve(d).resolve(f), ""))
      PleTrain.clear(root.resolve(d))
    assertEquals(root.resolve("book").toFile.list.toVector, Vector("book.pl"))
    assert(!Files.exists(root.resolve("rows")))
