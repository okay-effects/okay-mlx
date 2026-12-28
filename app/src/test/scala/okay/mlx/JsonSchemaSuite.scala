package okay.mlx

import okay.effects.json.Json
import weft.graph.GrammarMode

/** A JSON SCHEMA AS A GRAMMAR, without a model: texts walked character by character, and texts drawn at random from
 * what the grammar allows — each must be JSON of the schema's shape. */
class JsonSchemaSuite extends munit.FunSuite:
  private def asked(schema: String): Json =
    Json.fromText(s"""{"type":"json_schema","json_schema":{"name":"x","strict":true,"schema":$schema}}""")
  private def grammar(schema: String): GrammarMode = JsonSchema.start(JsonSchema.of(asked(schema)).get._1)
  private def read(g: GrammarMode, text: String): Option[GrammarMode] =
    text.foldLeft(Option(g))((m, c) => m.flatMap(_.next(c)))
  private def takes(g: GrammarMode, text: String): Boolean = read(g, text).exists(_.done)
  private def why(schema: String): String =
    JsonSchema.refused(Json.obj("response_format" -> asked(schema))).getOrElse("")

  private val person = """{"type":"object","properties":{"name":{"type":"string"},"age":{"type":"integer"},
    "mail":{"type":["string","null"]},"tags":{"type":"array","items":{"enum":["a","b c"]},"minItems":1,"maxItems":2}},
    "required":["name","tags"],"additionalProperties":false}"""

  test("an object: its fields in order, the optional ones left out or not, nothing else"):
    val g = grammar(person)
    assert(takes(g, """{"name":"Ann","age":7,"mail":null,"tags":["a"]}"""))
    assert(takes(g, "\n\n{\n  \"name\": \"Ann \\\"é\\u00e9\", \"tags\": [\"b c\", \"a\"]\n}"))
    assert(!takes(g, """{"name":"Ann"}"""), "a required field left out")
    assert(!takes(g, """{"name":"Ann","tags":[]}"""), "too few items")
    assert(read(g, """{"name":"Ann","tags":["a","a",""").isEmpty, "too many items")
    assert(read(g, """{"name":"Ann","tags":["c""").isEmpty, "not in the enum")
    assert(read(g, """{"name":"Ann","age":"7""").isEmpty, "a text for an integer")
    assert(read(g, """{"name":"Ann","age":7.""").isEmpty)
    assert(read(g, """{"tags""").isEmpty, "a required field skipped")
    assert(read(g, """{"nam_""").isEmpty)
    assert(read(g, """{"name":"a""" + "\n").isEmpty, "a raw newline in a string")
    assert(read(g, """{"name":"Ann","tags":["a"],""").isEmpty, "a comma with no field left")

  test("numbers, bounds of a string, constants"):
    val n = grammar("""{"type":"number"}""")
    for ok <- Seq("0", "-1.5", "1e9", "2.5E-3", "120") do assert(takes(n, ok), ok)
    for bad <- Seq("01", "1.", ".5", "-", "1e", "+1") do assert(!takes(n, bad), bad)
    assert(!takes(n, "0." + "3" * 60), "digits without end")
    val s = grammar("""{"type":"string","minLength":2,"maxLength":3}""")
    for ok <- Seq("\"ab\"", "\"a\\n\\u0041\"", "\"😀😀\"") do assert(takes(s, ok), ok)
    for bad <- Seq("\"a\"", "\"abcd\"", "\"😀\"") do assert(!takes(s, bad), bad)
    val c = grammar("""{"enum":["да",1,null]}""")
    // a letter the vocabulary may have only in bytes: as its escape
    for ok <- Seq("\"да\"", "\"\\u0434а\"", "1", "null") do assert(takes(c, ok), ok)

  test("$ref, a recursive schema, anyOf, allOf, fields not named"):
    val tree = grammar("""{"$ref":"#/$defs/t","$defs":{"t":{"type":"object","properties":{"v":{"type":"integer"},
      "kids":{"type":"array","items":{"$ref":"#/$defs/t"}}},"required":["v","kids"],"additionalProperties":false}}}""")
    assert(takes(tree, """{"v":1,"kids":[{"v":2,"kids":[]},{"v":3,"kids":[{"v":4,"kids":[]}]}]}"""))
    assert(read(tree, """{"v":1,"kids":[{"v":2}""").isEmpty)
    val either = grammar("""{"anyOf":[{"type":"object","properties":{"ka":{"const":1}},"required":["ka"]},
      {"type":"object","properties":{"kb":{"const":2}},"required":["kb"]}]}""")
    assert(takes(either, """{"ka":1}""") && takes(either, """{"kb": 2}""") && !takes(either, """{"ka":2}"""))
    val both = grammar("""{"$defs":{"a":{"type":"object","properties":{"a":{"type":"null"}},"required":["a"]}},
      "allOf":[{"$ref":"#/$defs/a"},{"properties":{"b":{"type":"null"}},"required":["b"]}]}""")
    assert(takes(both, """{"a":null,"b":null}""") && !takes(both, """{"a":null}"""))
    val more = grammar("""{"type":"object","properties":{"a":{"type":"null"}},
      "additionalProperties":{"type":"integer"}}""")
    assert(takes(more, "{}") && takes(more, """{"a":null,"x":1,"y":2}""") && takes(more, """{"x":1}"""))
    assert(!takes(more, """{"a":null,"a":1}"""), "a named field's type evaded")

  test("json_object: any object, and only an object"):
    val g = JsonSchema.start(JsonSchema.of(Json.fromText("""{"type":"json_object"}""")).get._1)
    assert(takes(g, """{"a":[1,{"b":null}, true],"c":"d"}"""))
    assert(read(g, "[").isEmpty)
    assert(read(g, "Sure").isEmpty)

  test("a tool call may come instead of the value, where tools are given"):
    val node = JsonSchema.of(asked(person)).get._1
    assert(takes(JsonSchema.start(node, Some("<tool_call>")), "\n<tool_call>\n<function=x>\n</tool_call>"))
    assert(read(JsonSchema.start(node), "<").isEmpty)

  test("a shape that cannot be held to is refused with its reason; text and Weft's grammars pass"):
    assert(why("""{"not":{}}""").contains("not"))
    assert(why("""{"$ref":"http://a/b"}""").contains("$ref"))
    assert(why("""{"$ref":"#"}""").contains("itself"))
    assert(why("""{"$defs":{"a":{"anyOf":[{"$ref":"#/$defs/a"},{"type":"null"}]}},"$ref":"#/$defs/a"}""")
      .contains("itself"))
    assert(why("""{"$ref":"#/$defs/none"}""").contains("not there"))
    assert(why("""{"type":"strin"}""").contains("strin"))
    assertEquals(why(person), "")
    def body(t: String) = Json.fromText(t)
    assertEquals(JsonSchema.refused(body("""{"response_format":{"type":"text"}}""")), None)
    assertEquals(JsonSchema.refused(body("""{"response_format":{"type":"weft_grammar","name":"plan"}}""")), None)
    assertEquals(JsonSchema.refused(body("""{"messages":[]}""")), None)
    assert(JsonSchema.refused(body("""{"response_format":{"type":"json"}}""")).isDefined)
    // the Responses API's own place and shape
    assert(JsonSchema.refused(body("""{"text":{"format":{"type":"json_schema","schema":{"not":{}}}}}""")).isDefined)
    assertEquals(JsonSchema.refused(body("""{"text":{"format":{"type":"json_schema","schema":{}}}}""")), None)
    assertEquals(JsonSchema.refused(body("""{"text":{"verbosity":"low"}}""")), None)
    assert(JsonSchema.refused(body("""{"response_format":{"type":"json_schema"}}""")).isDefined)
    assert(JsonSchema.refused(body("""{"model":"weft/a","response_format":{"type":"json_object"}}""")).isDefined)
    assertEquals(JsonSchema.of(asked("""{"type":"integer","minimum":3}""")).get._2, Set("minimum"))

  test("whatever the grammar allows is JSON of the shape, and it never stands still"):
    val rnd = scala.util.Random(7)
    val alphabet = (" \n{}[]\":,-0123456789.eE\\u" + ('a' to 'z').mkString).distinct
    for _ <- 0 until 300 do
      var m = grammar(person)
      val text = new StringBuilder
      var steps = 0
      while !m.done && steps < 4000 do
        val can = alphabet.flatMap(c => m.next(c).map(c -> _))
        assert(can.nonEmpty, s"nothing allowed after: $text")
        // a closing quote when there is one, or the random strings are long
        val (c, m2) = can.find(_._1 == '"').filter(_ => rnd.nextInt(3) == 0).getOrElse(can(rnd.nextInt(can.size)))
        text += c; m = m2; steps += 1
      assert(m.done, s"not ended: $text")
      val v = Json.fromText(text.toString)
      assert(v("name").string != null)
      assert((1 to 2).contains(v("tags").list.size) && v("tags").list.forall(t => Set("a", "b c")(t.string)), v.render)
      assertEquals(v.record.map(_._1).diff(Vector("name", "age", "mail", "tags")), Vector.empty)

  test("the thinking first: free until it closes, its opener made to come when the prompt has none"):
    val t = Thinking(opener = 5, closer = 6, open = false)
    assertEquals(t.allowed.map(_.toSeq), Some(Seq(5)))
    t.took(5); assertEquals(t.allowed, None); t.took(9); assert(!t.done); t.took(6); assert(t.done)
    assertEquals(Thinking(5, 6, open = true).allowed, None)
