package okay.mlx

import okay.effects.json.Json

/** An agent going round in a circle is told so (no model): when, in what words, and never where something is new. */
class AgainSuite extends munit.FunSuite:
  private def user(s: String) = Json.obj("role" -> Json.Str("user"), "content" -> Json.Str(s))
  private def call(names: String*) = Json.obj("role" -> Json.Str("assistant"), "content" -> Json.Str(""),
    "tool_calls" -> Json.Arr(names.toVector.map(n => Json.obj("type" -> Json.Str("function"),
      "function" -> Json.obj("name" -> Json.Str("read"), "arguments" -> Json.obj("file" -> Json.Str(n)))))))
  private def answer(s: String) = Json.obj("role" -> Json.Str("tool"), "content" -> Json.Str(s))
  private def turns(xs: (String, String)*) = xs.toVector.flatMap((c, a) => Vector(call(c), answer(a)))
  private def text(m: Json) = m.field("content").map(_.string).getOrElse("")
  private def noted(ms: Vector[Json]) = Again.said(ms).map(text(_).contains("[Nothing new"))
  private val long = "line\n" * 200

  test("the third answer in a row that brings nothing new says so; a long one is not given once more"):
    val ms = user("go") +: turns("a" -> long, "a" -> long, "a" -> long, "a" -> long, "a" -> long)
    val out = Again.said(ms)
    assertEquals(out.indices.filter(i => out(i) != ms(i)).toList, List(8, 10))
    assert(text(out(8)).startsWith("(the same answer)\n[Nothing new: the last 3 tool calls"), text(out(8)))
    assert(text(out(10)).contains("the last 4 tool calls"))
    assertEquals(out(8).field("role"), Some(Json.Str("tool")))

  test("calls by turns are a circle too; a short answer is kept beside the words"):
    val out = Again.said(user("go") +: turns("a" -> "1", "b" -> "2", "a" -> "1", "b" -> "2", "a" -> "1"))
    assertEquals(out.count(text(_).contains("[Nothing new")), 1)
    assert(text(out.last).startsWith("1\n[Nothing new"))

  test("something new between them, another answer, or a person's word begins the count again"):
    assert(!noted(user("go") +: turns("a" -> "1", "a" -> "1", "a" -> "1", "b" -> "2", "a" -> "1", "a" -> "1"))
      .contains(true))
    assert(!noted(user("go") +: turns("a" -> "1 %", "a" -> "2 %", "a" -> "3 %", "a" -> "4 %")).contains(true))
    val three = turns("a" -> "1", "a" -> "1", "a" -> "1")
    assert(!noted((user("go") +: three) ++ (user("once more") +: three)).contains(true))

  test("what a client puts in by itself does not hide a circle"):
    val ms = user("go") +: turns("a" -> "1", "a" -> "1", "a" -> "1", "a" -> "1")
      .flatMap(m => if m.field("tool_calls").isDefined then Vector(user("<system-reminder>todo</system-reminder>"), m)
        else Vector(m))
    assert(noted(ms).contains(true))

  test("several calls of one turn are met with their answers in order"):
    val once = Vector(call("a", "b"), answer("1"), answer("2"))
    assertEquals(noted(user("go") +: (once ++ once)).count(identity), 0)
    assertEquals(noted(user("go") +: (once ++ once ++ once)).count(identity), 2)

  test("the beginning stays as it was: a longer talk begins with what the shorter one was"):
    val ms = user("go") +: turns(Vector.fill(8)("a" -> long)*)
    for n <- 1 to ms.length do assertEquals(Again.said(ms.take(n)), Again.said(ms).take(n))
