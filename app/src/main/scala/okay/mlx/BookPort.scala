package okay.mlx

import okay.effects.json.Json
import okay.llm.*
import okay.prolog.{Joined, Rules}
import okay.prolog.llm.{Exam, Functions, Program, Reader, Told}
import okay.scala3.*
import okay.scala3.std.*

import java.nio.file.{Files, Path}
import java.util.concurrent.CancellationException

/** A BOOK ADDED TO THE MODEL (okay-prolog specs/concept.md §6): `<model>+<book>` is that model and what an addition of
 * this name has in its folder (`Adapters`): `book.pl`, the program made of the book, here; and rows or a LoRA trained
 * on it, if any, which the model runs with as with any adapter. A client chooses it and configures nothing; the model
 * is not switched, and other requests have it as it is. `+<book>` alone is the model loaded now.
 *
 * THE BOOKS ARE A SHELF of their own, no part of a model: any model reads any of them. `+<book>+<book>` is several at
 * once, their laws joined where they speak of one quantity; `+books` is the whole shelf, and which of them a question
 * is of the model chooses by what each is about (at most three; none is an answer too).
 *
 * The model only reads the question, what is asked and what is known chosen among the book's quantities, and is asked
 * of the conditions; the program finds the answer and it is told in the program's words, with its steps, what was taken
 * to be so, and the book's own words. What the book does not tell the model answers itself, and that is said first,
 * always.
 *
 * `on` answers what the book does not; `inside` is a model, by its name, asked in the name of the request served;
 * `trained`: whether an addition has weights for a model. */
final class BookPort(on: Llm.Backend, inside: Option[String] => Llm.Backend, books: Books,
    trained: (String, String) => Boolean) extends Llm.Backend:
  import BookPort.*

  def name: String = on.name
  override def models: Vector[String] = on.models match
    case all @ first +: rest =>
      val names = books.names
      first +: ((names ++ Option.when(names.size > 1)(Shelf)).map(b => s"$first+$b").filterNot(all.contains) ++ rest)
    case none => none

  def count(ask: Ask): Int = on.count(named(ask).fold(ask)(bare(ask, _)))
  def start(ask: Ask): Llm.Generation = named(ask).fold(on.start(ask)) { n =>
    val plain = bare(ask, n)
    // `plain/`: the model as it is
    question(ask).filterNot(_ => n.model.startsWith(AbilityPort.plain)).fold(on.start(plain))(q =>
      Turn(n.books, q, plain, inside(plain.model.map(_.stripPrefix(AbilityPort.prefix))))) }

  private final case class Named(model: String, books: Vector[String])
  private def named(ask: Ask): Option[Named] = ask.model.flatMap { m =>
    def off(model: String, taken: Vector[String]): (String, Vector[String]) =
      val i = model.lastIndexOf('+')
      val last = model.drop(i + 1)
      if i >= 0 && (last == Shelf || books(last).isDefined) then off(model.take(i), last +: taken) else (model, taken)
    val (model, taken) = off(m, Vector.empty)
    Option.when(taken.nonEmpty)(Named(if model.isEmpty then on.name else model, taken.distinct)) }
  /** the request to the model itself: with the addition's weights, if it has them; what was said of an answer before is
   * no part of it */
  private def bare(ask: Ask, n: Named): Ask =
    val repo = n.model.stripPrefix(AbilityPort.prefix).stripPrefix(AbilityPort.plain)
    // the weights of one book: rows trained on two apart were never run together
    val own = Option(n.books).collect { case Vector(b) if trained(repo, b) => b }
    ask.copy(model = Some(own.fold(n.model)(b => s"${n.model}+$b")),
      messages = ask.messages.map {
        case m @ Json.Obj(fields) if m.field("role").contains(Json.Str("assistant")) => Json.Obj(fields.map {
          case ("content", Json.Str(s)) => "content" -> Json.Str(marked.replaceFirstIn(s, ""))
          case other => other })
        case m => m })

  /** a turn of a person: first the book is asked, then, if it does not tell, the model */
  private final class Turn(names: Vector[String], question: Question, plain: Ask, asked: Llm.Backend)
      extends Llm.Generation:
    private var book = names.mkString("+")
    private var told: Option[String] = None
    private var own: Option[Llm.Generation] = None
    private var mark = ""
    private var marking = true
    private val got = new StringBuilder
    private var shown = 0
    private val out = new StringBuilder

    def next(): Option[String] =
      // the prompt of a thinking turn has its thinking open
      val piece = own.fold(told.filter(_ => shown == 0).map { t =>
        shown = 1; (if plain.thinking then Close else "") + t })(step)
      piece.foreach(out.append(_))
      piece

    // before the head of the reply is sent: no room for the model is still a status, not a broken stream
    begin()
    private def begin(): Unit =
      val from = System.nanoTime()
      val found = try look()
        catch
          case e: CancellationException => throw e
          case e: Exception =>
            System.err.println(s"[Warn] book $book: $e")
            Left(Some("it could not be asked"))
      System.err.println(f"[Info] book $book: ${if found.isRight then "told" else "not told"}, " +
        f"${(System.nanoTime() - from) / 1e9}%.1f s")
      found match
        case Right(text) =>
          told = Some(text)
        case Left(why) =>
          mark = BookPort.mark(book, why, question.now)
          own = Some(on.start(plain))

    /** run to its end on purpose: the gateway that asks for this turn is a program itself */
    private def alone[A](p: A ! Llm): A = runIsolated(Llm.on(asked)(p))
    /** the book's answer, or why it has none */
    private def look(): Either[Option[String], String] =
      if question.now.length > most then Left(None)
      else if !names.contains(Shelf) then of(names)
      else books.names match
        case Vector() => Left(None)
        case Vector(one) => of(Vector(one))
        case all => alone(Books.pick[Llm](all.map(b => b -> books.about(b)), question.whole)) match
          case Vector() => Left(Some("no book of the shelf speaks of it"))
          case some =>
            val beside = books.beside(some, question.now)
            // of several that could give what is lacking the model chooses, asked of them alone
            val more = if beside.size < 2 then beside
              else alone(Books.pick[Llm](beside.map(b => b -> books.about(b)), question.whole)).take(1)
            val all = (some ++ more).take(Books.atOnce)
            book = all.mkString("+"); of(all)
    private def of(names: Vector[String]): Either[Option[String], String] = books.joined(names) match
      case None => Left(None)
      case Some(program) if Functions.joins(program.rules) =>
        alone(Functions.byLaws[Llm](program, question.whole)) match
          case None => Left(None)
          case Some(t) if t.values.isEmpty =>
            Left(Option.when(t.reading.known.nonEmpty)(t.open.mkString("; ")).filter(_.nonEmpty))
          case Some(t) =>
            val words = if question.now.forall(c => c < 128 || !c.isLetter) then None
              else alone(Told.inWords[Llm](t, question.now))
            Right(words.fold(s"**${t.sentence}**")(w => s"$w\n\n**${t.name} = ${t.values.mkString}**") + "\n\n" +
              t.why(Told.titles(question.now)))
      case Some(program) =>
        val s = alone(Functions.converse[Llm](program, question.whole))
        if s.own then Left(None) else Right(s"${s.text}\n\n${s.log.map("- " + _).mkString("\n")}")

    /** the model's next words, the mark before the first of them: after its thinking, and not before a call alone */
    private def step(g: Llm.Generation): Option[String] =
      var piece = Option("")
      while piece.contains("") do
        piece = g.next() match
          case Some(p) => got.append(p); Some(open())
          case None => Option(got.substring(shown)).filter(_.nonEmpty).map { rest => shown = got.length; rest }
      piece
    private def open(): String =
      val s = got.toString
      def upTo(end: Int) = { val p = s.substring(shown, end max shown); shown = end max shown; p }
      if !marking then upTo(s.length)
      else
        val at = if plain.thinking then s.indexOf(Close) else 0
        val from = if plain.thinking then at + Close.length else 0
        if at < 0 then upTo(s.length - Close.length)
        else
          val rest = s.substring(from).dropWhile(_.isWhitespace)
          if Call.startsWith(rest) then ""
          else
            marking = false
            if rest.startsWith(Call) then { mark = ""; upTo(s.length) }
            else upTo(from) + mark + upTo(s.length).dropWhile(_.isWhitespace)

    def text: String = out.toString
    def byStop: Boolean = own.forall(_.byStop)
    def close(): Unit = own.foreach(_.close())
    def timing: Timing = own.fold(Timing(0, 1, 0, 1))(_.timing)
    override def reply(thinking: Boolean, tools: Seq[Json]): Reply = (told, own) match
      case (Some(t), _) => Reply("", t, Vector.empty)
      case (_, Some(g)) =>
        val r = g.reply(thinking, tools)
        if marking || r.content.isBlank then r else r.copy(content = mark + r.content)
      case _ => Reply("", "", Vector.empty)

object BookPort:
  /** the name of all the books there are, for the model to choose from by the question */
  val Shelf = "books"
  private val Close = "</think>"
  private val Call = "<tool_call>"
  /** a longer message is no question of a book: a file, a log */
  private val most = 4000

  /** `GET /v1/books`: what stands on the shelf, for a client that chooses itself */
  def lists(req: Request): Boolean = req.method == "GET" && req.path.takeWhile(_ != '?') == "/v1/books"
  def list(books: Books): Json = Json.obj("object" -> Json.Str("list"), "data" -> Json.arr(books.names.map(b =>
    Json.obj("id" -> Json.Str(b), "object" -> Json.Str("book"), "about" -> Json.Str(books.about(b))))*))

  /** the gateway's own model, asked in this process */
  def of(on: Llm.Backend, switching: Switching, books: Books): BookPort =
    BookPort(on, Inside.of(switching).backend(_), books, (repo, book) =>
      Files.exists(Adapters.path(book, repo)))

  /** `now`: what is asked; `whole`: with what was said before, for "and if the mass is 100 kg?" */
  private[mlx] final case class Question(now: String, whole: String)

  /** the question of a person's turn. None: an agent goes on after a tool, a reply of a format of its own, or a
   * chat's title or summary */
  private[mlx] def question(ask: Ask): Option[Question] =
    def text(m: Json) = m.field("content").collect { case Json.Str(s) => s }.getOrElse("")
    def role(m: Json) = m.field("role").collect { case Json.Str(s) => s }.getOrElse("")
    val chore = ask.tools.isEmpty && ask.messages.exists(m =>
      role(m) == "system" && aside.findFirstIn(text(m)).nonEmpty)
    if ask.format.isDefined || chore then None
    else Abled.asked(ask).map { now =>
      val before = ask.messages.take(ask.messages.lastIndexWhere(role(_) == "assistant") + 1)
      val said = before.flatMap(m => role(m) match
        case "user" => Some(s"Asked: ${text(m).trim.take(500)}")
        // an answer of the book begins with its value; what the model said itself is known to nobody
        case "assistant" if marked.findFirstIn(text(m)).isEmpty =>
          value.findFirstIn(text(m)).map(v => s"Answered: ${v.replace("**", "")}")
        case _ => None).takeRight(4)
      Question(now, if said.isEmpty then now
        else s"$now\n(Before it, only for what the question leaves out:\n${said.mkString("\n")})") }
  private val aside = "(?i)\\b(title|summar(y|ize|ise|izes|izing))\\b".r
  private val value = "\\*\\*[^*\n]*\\*\\*".r

  /** said before the model's own words */
  private def mark(book: String, why: Option[String], question: String): String =
    val name = s"“$book”"
    val (from, own) =
      if question.exists("іїєґІЇЄҐ".contains(_)) then (s"Не з книги $name", "слова самої моделі")
      else if question.exists(c => c >= 'а' && c <= 'я') then (s"Не из книги $name", "слова самой модели")
      else (s"Not from the book $name", "the model's own words")
    s"> *$from${why.fold("")(w => s" (${w.replace("*", "·")})")}: $own.*\n\n"
  private val marked = "^> \\*(Not from the book|Не из книги|Не з книги) [^\n]*\n\n".r

/** THE PROGRAMS OF BOOKS, `<name>/book.pl` of the additions' folder, as okay-prolog's compiler writes them: put there
 * or taken away with no restart. A file that cannot be read is said and is not on the list */
final class Books(dir: Path):
  private final case class Read(at: Long, about: String, rules: Option[Rules])
  private var read = Map.empty[String, Read]
  private var ready = Map.empty[Vector[String], (Vector[Long], Program)]
  private def file(name: String) = dir.resolve(name).resolve("book.pl")

  def names: Vector[String] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val all = Files.list(dir)
      try all.toArray.toVector.map(_.asInstanceOf[Path].getFileName.toString).sorted
       .filter(of(_).isDefined)
      finally all.close()

  private def of(name: String): Option[Read] = synchronized {
    if name == BookPort.Shelf || !Books.plain.matches(name) || !Files.isRegularFile(file(name)) then None
    else
      val at = Files.getLastModifiedTime(file(name)).toMillis
      if !read.get(name).exists(_.at == at) then
        val (about, rules): (Option[String], Either[String, Rules]) =
          try
            val text = Files.readString(file(name))
            (Books.said(text), Rules.parse(text))
          catch case e: Exception => (None, Left(e.toString))
        rules.left.foreach(why => System.err.println(s"[Warn] ${file(name)}: $why"))
        read = read.updated(name,
          Read(at, about.orElse(rules.toOption.map(Books.speaks)).getOrElse(""), rules.toOption))
      Some(read(name)).filter(_.rules.isDefined)
  }

  def apply(name: String): Option[Program] = joined(Vector(name))

  /** the books read and made ready beside whatever else begins: the first question finds them so */
  def warm(): Unit =
    val all = Thread(() => names.foreach(apply))
    all.setDaemon(true); all.setName("books"); all.start()

  /** WHAT THE BOOKS CHOSEN CANNOT MEASURE: a question tells watts, and a book of heat knows of none. The books of the
   * shelf that measure the most of what is lacking; none, if nothing is */
  def beside(chosen: Vector[String], question: String): Vector[String] =
    def dims(b: String) = apply(b).fold(Set.empty[okay.calc.Dim])(_.rules.joined.quantities.map(_._2).toSet)
    val lacking = Books.dims(question) -- chosen.flatMap(dims)
    val by = names.filterNot(chosen.contains).map(b => b -> (dims(b) & lacking).size).filter(_._2 > 0)
    by.filter(_._2 == by.map(_._2).max).map(_._1)

  /** what a book is of: its first line `% about: …`, else the quantities it speaks of */
  def about(name: String): String = of(name).fold("")(_.about)

  /** the laws of several books as one program: what they call by one name and measure alike is one quantity. None: one
   * of them cannot be read */
  def joined(names: Vector[String]): Option[Program] = synchronized {
    val all = names.flatMap(of)
    Option.when(all.nonEmpty && all.size == names.size) {
      if !ready.get(names).exists(_._1 == all.map(_.at)) then
        ready = ready.updated(names, (all.map(_.at), Program(Joined.ready(all.flatMap(_.rules).reduce(_ ++ _)))))
      ready(names)._2 }
  }

object Books:
  private val plain = "[A-Za-z0-9][A-Za-z0-9._-]*".r
  private val head = "% about:"
  private def said(text: String): Option[String] = text.linesIterator.takeWhile(_.startsWith("%"))
    .find(_.startsWith(head)).map(_.drop(head.length).trim).filter(_.nonEmpty)
  private def speaks(r: Rules): String =
    Exam.names(Joined.ready(r)).map(_.replace('_', ' ')).mkString(", ").take(300)

  /** WHICH BOOKS A QUESTION IS OF, `about` told of each: a choice among their names, none of them too */
  def pick[R[_]](about: Vector[(String, String)], question: String)(using In[Llm, R]): Vector[String] ! R =
    val quoted = about.map((n, _) => Json.Str(n).render).mkString(",")
    val schema = s"{\"type\":\"object\",\"properties\":{\"books\":{\"type\":\"array\",\"maxItems\":$atOnce," +
      s"\"items\":{\"enum\":[$quoted]}}},\"required\":[\"books\"],\"additionalProperties\":false}"
    val text = "Books, each with what it is about:\n" + about.map((n, a) => s"- $n: $a").mkString("\n") +
      s"\n\nA question: $question\n\nIn which of these books are the laws that answer it? One, if one is " +
      s"enough; more, at most $atOnce, if it needs laws of each, as where what one thing gives, a heater, a motor, a " +
      "battery, goes into another; none, `[]`, if it is of nothing they are about.\n" +
      "Do not solve the question. Reply as {\"books\":[\"…\"]}."
    Llm.complete[R](Reader.held(Reader.say(text, 100), "books", schema)).map(f => scala.util.Try(
      Json.fromText(f.reply.content)("books").list.toVector.map(_.string)).getOrElse(Vector.empty)
        .distinct.filter(about.map(_._1).contains).take(atOnce))
  private[mlx] val atOnce = 3
  /** what the values a question tells are measured in */
  private[mlx] def dims(question: String): Set[okay.calc.Dim] =
    valued.findAllMatchIn(question).flatMap(m => Exam.value(s"1 ${m.group(1).stripSuffix(".")}")).map(_.dim)
      .filterNot(_.isNone).toSet
  private val valued = "[0-9]\\s*([^\\s\\d,;:?!.*^][^\\s,;:?!]*(?:\\s+per\\s+[^\\s,;:?!.]+)?)".r

/** THE SAME BESIDE A GATEWAY THAT RUNS, by HTTP (`okay-mlx books <port>`, its url in OKAY_MLX_GATEWAY, its model in
 * MLX_MODEL): to try a book, or a new version of this, with no model loaded here and that gateway as it is */
object BookDoor:
  def serve(port: Int, model: String): Unit =
    val far = HttpBackend(sys.env.getOrElse("OKAY_MLX_GATEWAY", "http://127.0.0.1:8090/v1"), model)
    def named(m: Option[String]): Llm.Backend = new Llm.Backend:
      def name = m.getOrElse(model)
      def count(ask: Ask) = far.count(ask)
      def start(ask: Ask) = far.start(ask.copy(model = ask.model.orElse(m)))
    val shelf = Books(Adapters.dir)
    val door = BookPort(far, named, shelf, (repo, book) => Files.exists(Adapters.path(book, repo)))
    type Gw[X] = (Llm + Http + Clock + Fresh + Log)[X]
    val log = (l: Level, m: String) => System.err.println(s"[$l] $m")
    Server.run(port)((req, out) =>
      if BookPort.lists(req) then run(Http.socket(out)(Http.json(200, BookPort.list(shelf))))
      else run(Log.to(log, Level.Info)(Fresh.from(0)(Clock.system(Http.socket(out)(
      Llm.on(door)(Gateway.route[Gw](req))))))))
