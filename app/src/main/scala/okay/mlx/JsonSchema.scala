package okay.mlx

import okay.effects.json.Json
import weft.graph.GrammarMode

/** JSON SCHEMA AS A GRAMMAR (OpenAI's `response_format`: `json_schema`, `json_object`): the schema a request sends,
 * read into a grammar over characters (`PlanPort` makes it a decode port), so the model can write only a JSON value of
 * that shape. An object's fields come in the order the schema names them, the optional ones may be left out; without
 * `additionalProperties` an object that names its fields has no others. Whitespace is free between the parts, but
 * bounded (a model may otherwise write newlines for ever).
 *
 * What the text of a value must be beyond its type (`unheld`: `pattern`, `minimum`, ...) is NOT held to, and logged; a
 * schema whose SHAPE cannot be read (`not`, `patternProperties`, a `$ref` elsewhere) is refused: HTTP 400. */
object JsonSchema:
  final class Unsupported(why: String) extends RuntimeException(why)
  private def no(why: String): Nothing = throw Unsupported(why)

  // ---- the shape

  // compared by reference: a schema that names itself is a cycle
  sealed trait Node
  /** exactly this text (a constant, already JSON) */
  final class Lit(val text: String) extends Node
  final class Str(val min: Int, val max: Int) extends Node
  final class Num(val whole: Boolean) extends Node
  final class Arr(val item: Node, val min: Int, val max: Int) extends Node
  final class Field(val name: String, val node: Node, val required: Boolean)
  /** `extra`: what a field not named may hold, none: no such field */
  final class Obj(val fields: Vector[Field], val extra: Option[Node]) extends Node:
    val names: Set[String] = fields.map(_.name).toSet
    /** no field from `i` on must come */
    def mayEnd(i: Int): Boolean = !fields.drop(i).exists(_.required)
  final class Alt(val of: Vector[Node]) extends Node
  final class Ref(val name: String) extends Node { var to: Node | Null = null }

  /** any JSON value */
  val any: Node =
    val r = Ref("any")
    r.to = Alt(Vector(Str(0, Int.MaxValue), Num(false), Lit("true"), Lit("false"), Lit("null"),
      Arr(r, 0, Int.MaxValue), Obj(Vector.empty, Some(r))))
    r

  /** a request's `response_format` as a shape: none if it asks for text (or for a grammar of Weft's); `unheld`: the
   * keywords the grammar does not hold the answer to. Throws `Unsupported` */
  def of(format: Json): Option[(Node, Set[String])] = format.field("type") match
    case Some(Json.Str("json_schema")) =>
      val schema = format.field("json_schema").getOrElse(format).field("schema")
      Some(read(schema.getOrElse(no("json_schema.schema: none"))))
    case Some(Json.Str("json_object")) =>
      Some(format.field("schema").fold((Obj(Vector.empty, Some(any)), Set.empty[String]))(read))
    case Some(Json.Str("text" | "weft_grammar")) => None
    case t => no(s"response_format.type: text, json_object or json_schema, not ${t.fold("none")(_.render)}")

  /** why a request's body cannot be served as asked, if it cannot: said before a model is woken for it. The chat API's
   * `response_format`, the Responses API's `text.format` */
  def refused(body: Json): Option[String] =
    val responses = body.field("text").collect { case o: Json.Obj => o }.flatMap(_.field("format"))
    body.field("response_format").orElse(responses).flatMap { f =>
      try
        val held = of(f)
        val model = body.field("model").collect { case Json.Str(m) => m.stripPrefix("able/") }.getOrElse("")
        Option.when(held.isDefined && model.startsWith("weft/"))(
          "response_format: a weft/ model is not held to a JSON schema, ask the same model without weft/")
      catch case e: Unsupported => Some(s"response_format: ${e.getMessage}")
    }

  private val loose = Set("pattern", "format", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
    "multipleOf", "uniqueItems", "contains", "minContains", "maxContains", "minProperties", "maxProperties",
    "propertyNames")
  private val unread = Set("not", "if", "then", "else", "patternProperties", "dependentRequired", "dependentSchemas",
    "dependencies", "prefixItems", "unevaluatedProperties", "unevaluatedItems", "$dynamicRef")
  private val notes = Set("title", "description", "default", "examples", "example", "deprecated", "readOnly",
    "writeOnly", "$schema", "$id", "$comment", "$defs", "definitions", "discriminator")

  private def read(root: Json): (Node, Set[String]) =
    val refs = scala.collection.mutable.LinkedHashMap.empty[String, Ref]
    val unheld = scala.collection.mutable.Set.empty[String]

    def pointed(ref: String): Json =
      if ref != "#" && !ref.startsWith("#/") then no(s"$$ref $ref: only one inside the schema (#/...)")
      ref.drop(1).split('/').toVector.drop(1).map(_.replace("~1", "/").replace("~0", "~")).foldLeft(root) { (j, k) =>
        (j match
          case Json.Arr(xs) => k.toIntOption.flatMap(xs.lift)
          case o: Json.Obj => o.get(k)
          case _ => None).getOrElse(no(s"$$ref $ref: not there"))
      }

    def refTo(name: String): Node = refs.getOrElse(name, {
      val r = Ref(name)
      refs(name) = r
      r.to = node(pointed(name), name)
      r
    })

    def count(o: Json.Obj, key: String, unset: Int, at: String): Int = o.get(key) match
      case None => unset
      case Some(Json.Num(n)) if n.isValidInt && n >= 0 => n.toInt
      case Some(v) => no(s"$at: $key ${v.render}")

    /** both at once: the fields of the two, any other keyword only if one of them alone has it (or both the same) */
    def merged(a: Json.Obj, b: Json, at: String, depth: Int = 0): Json.Obj =
      if depth > 32 then no(s"$at: a $$ref that leads to itself")
      val with_ = b match
        case o: Json.Obj => o
        case _ => no(s"$at: ${b.render} is no schema")
      with_.get("$ref") match
        case Some(Json.Str(r)) => merged(merged(a, pointed(r), at, depth + 1), with_.without("$ref"), at, depth + 1)
        case _ => with_.fields.foldLeft(a) { case (o, (k, v)) => o.get(k) match
          case _ if notes(k) => o
          case None => Json.Obj(o.fields :+ (k -> v))
          case Some(w) if w == v => o
          case Some(w) =>
            val both = (k, w, v) match
              case ("required", Json.Arr(x), Json.Arr(y)) => Json.Arr((x ++ y).distinct)
              case ("properties", x: Json.Obj, y: Json.Obj) =>
                y.fields.find((n, s) => x.get(n).exists(_ != s)).foreach((n, _) => no(s"$at: $n is described twice"))
                Json.Obj(x.fields ++ y.fields.filterNot(f => x.has(f._1)))
              case _ => no(s"$at: $k is given twice")
            Json.Obj(o.fields.map(f => if f._1 == k then k -> both else f))
        }

    def node(schema: Json, at: String): Node = schema match
      case Json.Bool(true) => any
      case o: Json.Obj =>
        o.fields.foreach((k, _) => if unread(k) then no(s"$at: $k is not supported") else if loose(k) then unheld += k)
        val said = Json.Obj(o.fields.filterNot(f => notes(f._1)))
        def list(key: String): Vector[Json] = said.get(key) match
          case Some(Json.Arr(xs)) if xs.nonEmpty => xs
          case _ => no(s"$at: $key must be a list, not empty")
        if said.has("$ref") then
          said.get("$ref") match
            case Some(Json.Str(r)) if said.fields.size == 1 => refTo(r)
            case _ => node(merged(Json.Obj(Vector.empty), said, at), at)
        else if said.has("allOf") then
          node(list("allOf").foldLeft(said.without("allOf"))((a, b) => merged(a, b, at)), at)
        else if said.has("const") then Lit(said.get("const").get.render)
        else if said.has("enum") then Alt(list("enum").map(v => Lit(v.render)))
        else Vector("anyOf", "oneOf").find(said.has) match
          case Some(k) =>
            val rest = said.without(k)
            Alt(list(k).zipWithIndex.map((s, i) =>
              node(if rest.fields.isEmpty then s else merged(rest, s, s"$at/$k/$i"), s"$at/$k/$i")))
          case None =>
            val one = said.get("type") match
              case Some(Json.Arr(ts)) if ts.nonEmpty => Alt(ts.map(typed(_, said, at)))
              case Some(t) => typed(t, said, at)
              case None if said.has("properties") || said.has("required") || said.has("additionalProperties") =>
                typed(Json.Str("object"), said, at)
              case None if said.has("items") => typed(Json.Str("array"), said, at)
              case None => any
            if said.get("nullable").contains(Json.Bool(true)) then Alt(Vector(one, Lit("null"))) else one
      case _ => no(s"$at: ${schema.render} is no schema the grammar can hold to")

    def typed(t: Json, o: Json.Obj, at: String): Node = t match
      case Json.Str("string") =>
        val (min, max) = (count(o, "minLength", 0, at), count(o, "maxLength", Int.MaxValue, at))
        if min > max then no(s"$at: minLength over maxLength")
        Str(min, max)
      case Json.Str("integer") => Num(true)
      case Json.Str("number") => Num(false)
      case Json.Str("boolean") => Alt(Vector(Lit("true"), Lit("false")))
      case Json.Str("null") => Lit("null")
      case Json.Str("array") =>
        val (min, max) = (count(o, "minItems", 0, at), count(o, "maxItems", Int.MaxValue, at))
        if min > max then no(s"$at: minItems over maxItems")
        Arr(o.get("items").fold(any)(node(_, s"$at/items")), min, max)
      case Json.Str("object") =>
        val named = o.get("properties") match
          case None => Vector.empty
          case Some(p: Json.Obj) => p.fields
          case Some(p) => no(s"$at: properties ${p.render}")
        val must = o.get("required") match
          case None => Vector.empty
          case Some(Json.Arr(xs)) => xs.collect { case Json.Str(s) => s }.distinct
          case Some(r) => no(s"$at: required ${r.render}")
        val extra = o.get("additionalProperties") match
          case Some(Json.Bool(false)) => None
          case Some(s) => Some(node(s, s"$at/additionalProperties"))
          case None => Option.when(named.isEmpty)(any)
        val fields = named.map((n, s) => Field(n, node(s, s"$at/$n"), must.contains(n)))
        Obj(fields ++ must.filterNot(n => named.exists(_._1 == n)).map(Field(_, extra.getOrElse(any), true)), extra)
      case _ => no(s"$at: type ${t.render}")

    val top = node(root, "#")
    // a name that stands for itself before a character is read would never be read to its end
    def turns(n: Node, through: Set[String]): Unit = n match
      case r: Ref if r.to != null && r.name != "any" =>
        if through(r.name) then no(s"$$ref ${r.name} stands for itself")
        turns(r.to.nn, through + r.name)
      case a: Alt => a.of.foreach(turns(_, through))
      case _ => ()
    refs.values.toVector.foreach(turns(_, Set.empty))
    (top, unheld.toSet)

  // ---- the grammar

  /** what is still to be read, the next first */
  private sealed trait Item
  private final case class Value(node: Node) extends Item
  private final case class Text(s: String, at: Int) extends Item
  /** whitespace: one space, or up to two newlines and an indent */
  private final case class Space(lines: Int, blanks: Int) extends Item
  /** a string's inside, `n` characters of it so far (counted only while a bound needs it) */
  private final case class Chars(of: Str, n: Int) extends Item
  private final case class Escape(of: Str, n: Int) extends Item
  private final case class Hex(of: Str, n: Int, left: Int) extends Item
  private final case class Digits(whole: Boolean, part: Char, n: Int) extends Item
  private final case class Items(of: Arr, n: Int) extends Item
  private final case class Fields(of: Obj, at: Int, first: Boolean) extends Item
  private final case class Name(of: Obj, at: Int) extends Item
  /** the inside of the name of a field the schema does not name */
  private final case class Other(of: Obj, soFar: String) extends Item
  private case object Free extends Item

  private type Stack = List[Item]
  private val space = Space(0, 0)
  /** digits in a row at most: 0.3333... would not end */
  private val digits = 17

  /** the grammar of a value of this shape; with `call`, a tool call's opener may come instead, then any text */
  def start(node: Node, call: Option[String] = None): GrammarMode =
    Mode((space :: Value(node) :: Nil) :: call.map(c => space :: Text(c, 0) :: Free :: Nil).toList)

  private final class Mode(stacks: List[Stack]) extends GrammarMode:
    def next(c: Char): Option[GrammarMode] = stacks match
      // the inside of a string with no bound, most of what is asked: the same state
      case (Chars(s, n) :: _) :: Nil if s.max == Int.MaxValue && n >= s.min && c >= ' ' && c != '"' && c != '\\' =>
        Some(this)
      case one :: Nil => made(step(one, c))
      case _ => made(stacks.flatMap(step(_, c)).distinct)
    private def made(after: List[Stack]): Option[GrammarMode] = if after.isEmpty then None else Some(Mode(after))
    override def done: Boolean = stacks.exists(_.forall(ends))

  private def ends(i: Item): Boolean = i match
    case _: Space | Free => true
    case d: Digits => complete(d)
    case _ => false

  private def complete(d: Digits): Boolean = d.part match
    case '0' => true
    case 'i' | 'f' | 'x' => d.n > 0
    case _ => false

  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'
  private def quoted(s: String): String = Json.quote(s)

  /** the character read: what may be left after it, in each way it can be read */
  private def step(stack: Stack, c: Char): List[Stack] = stack match
    case Nil => Nil
    case item :: rest => item match
      case Free => stack :: Nil
      case Space(lines, blanks) =>
        if c == '\n' && lines < 2 && blanks == 0 then (Space(lines + 1, 0) :: rest) :: Nil
        else if c == ' ' && blanks < (if lines == 0 then 1 else 32) || c == '\t' && lines > 0 && blanks < 32 then
          (Space(lines, blanks + 1) :: rest) :: Nil
        else step(rest, c)
      case Text(s, at) =>
        def on(s: String, at: Int): List[Stack] = (if at == s.length then rest else Text(s, at) :: rest) :: Nil
        if c == s(at) then on(s, at + 1)
        // a character the vocabulary may have only in bytes: its escape always can be written
        else if c == '\\' && s(at) > 127 then on(f"u${s(at).toInt}%04x" + s.drop(at + 1), 0)
        else Nil
      case Value(node) => node match
        case l: Lit => step(Text(l.text, 0) :: rest, c)
        case r: Ref => step(Value(r.to.nn) :: rest, c)
        case a: Alt => a.of.toList.flatMap(n => step(Value(n) :: rest, c)).distinct
        case s: Str => if c == '"' then (Chars(s, 0) :: rest) :: Nil else Nil
        case n: Num =>
          if c == '-' then (Digits(n.whole, '-', 0) :: rest) :: Nil else step(Digits(n.whole, '-', 0) :: rest, c)
        case a: Arr => if c == '[' then (space :: Items(a, 0) :: rest) :: Nil else Nil
        case o: Obj => if c == '{' then (space :: Fields(o, 0, true) :: rest) :: Nil else Nil
      case Chars(s, n) =>
        def counted = if s.max == Int.MaxValue then math.min(n + 1, s.min) else n + 1
        if c == '"' then if n >= s.min then rest :: Nil else Nil
        else if c < ' ' then Nil
        // the second half of a pair is no character of its own
        else if c >= '\udc00' && c <= '\udfff' then stack :: Nil
        else if n >= s.max then Nil
        // a part of a character's bytes (its tokens decoded alone): the character is not counted
        else if c == '\ufffd' then stack :: Nil
        else if c == '\\' then (Escape(s, counted) :: rest) :: Nil
        else (Chars(s, counted) :: rest) :: Nil
      case Escape(s, n) =>
        if c == 'u' then (Hex(s, n, 4) :: rest) :: Nil
        else if "\"\\/bfnrt".indexOf(c) >= 0 then (Chars(s, n) :: rest) :: Nil
        else Nil
      case Hex(s, n, left) =>
        if !(isDigit(c) || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F') then Nil
        else ((if left == 1 then Chars(s, n) else Hex(s, n, left - 1)) :: rest) :: Nil
      case d @ Digits(whole, part, n) =>
        def to(part: Char, n: Int): List[Stack] = (Digits(whole, part, n) :: rest) :: Nil
        // the parts: after a minus, a lone 0, the integer, the fraction, the exponent's sign, the exponent
        part match
          case '-' if c == '0' => to('0', 1)
          case '-' if isDigit(c) => to('i', 1)
          case 'i' | 'f' if isDigit(c) && n < digits => to(part, n + 1)
          case 'x' if isDigit(c) && n < 2 => to('x', n + 1)
          case 's' if c == '+' || c == '-' => to('x', 0)
          case 's' if isDigit(c) => to('x', 1)
          case '0' | 'i' if c == '.' && !whole => to('f', 0)
          case '0' | 'i' | 'f' if (c == 'e' || c == 'E') && !whole && complete(d) => to('s', 0)
          case _ => if complete(d) then step(rest, c) else Nil
      case Items(a, n) =>
        val more = if a.max == Int.MaxValue then math.min(n + 1, math.max(a.min, 1)) else n + 1
        def item: Stack = Value(a.item) :: space :: Items(a, more) :: rest
        if c == ']' then if n >= a.min then rest :: Nil else Nil
        else if a.max != Int.MaxValue && n >= a.max then Nil
        else if n == 0 then step(item, c)
        else if c == ',' then (space :: item) :: Nil
        else Nil
      case Fields(o, at, first) =>
        if c == '}' then if o.mayEnd(at) then rest :: Nil else Nil
        else if first then step(Name(o, at) :: rest, c)
        else if c == ',' && (at < o.fields.size || o.extra.isDefined) then (space :: Name(o, at) :: rest) :: Nil
        else Nil
      case Name(o, at) =>
        // the next field that must come, or any before it
        val until = o.fields.indexWhere(_.required, at) match
          case -1 => o.fields.size
          case i => i + 1
        val named = (at until until).toList.flatMap { i =>
          val f = o.fields(i)
          step(Text(quoted(f.name), 0) :: Text(":", 0) :: space :: Value(f.node) :: space ::
            Fields(o, i + 1, false) :: rest, c)
        }
        if c == '"' && o.extra.isDefined && o.mayEnd(at) then (Other(o, "") :: rest) :: named else named
      case Other(o, name) =>
        if c == '"' then
          if o.names(name) then Nil
          else (Text(":", 0) :: space :: Value(o.extra.get) :: space :: Fields(o, o.fields.size, false) :: rest) :: Nil
        else if c < ' ' || c == '\\' || name.length >= 128 then Nil
        else (Other(o, name + c) :: rest) :: Nil

/** THE THINKING BEFORE A GRAMMAR: a model that thinks first writes freely until its closing marker, then the grammar
 * holds. `open`: the prompt ends inside the thinking; else the opener is made to come first */
final class Thinking(opener: Int, closer: Int, private var open: Boolean) extends Phase:
  private var closed = false
  def done: Boolean = closed
  def allowed: Option[Array[Int]] = if open then None else Some(Array(opener))
  def took(token: Int): Unit = if token == closer then closed = true else if token == opener then open = true
