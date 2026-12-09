package okay.mlx

import okay.effects.json.Json

/** THE WORKSHOP's recipes are checked before anything runs (the jobs themselves are processes: weft create, train.sh) */
class WorkshopSuite extends munit.FunSuite:
  private def recipe(fields: (String, Json)*) = Json.Obj(fields.toVector.map((k, v) => k -> v))
  private def s(x: String) = Json.Str(x)

  test("a name of letters, digits and . _ - only") {
    val r = Workshop.create(recipe("kind" -> s("derive"), "name" -> s("../x"), "from" -> s("a/b"), "layers" -> s("pairs")))
    assert(r.left.exists(_.contains("name")), r.toString)
  }

  test("a recipe says what it starts from, and its kind") {
    assert(Workshop.create(recipe("kind" -> s("derive"), "name" -> s("x"))).left.exists(_.contains("from")))
    assert(Workshop.create(recipe("kind" -> s("bake"), "name" -> s("x"), "from" -> s("a/b"))).left.exists(_.contains("kind")))
  }

  test("a train recipe needs examples or a data file") {
    val r = Workshop.create(recipe("kind" -> s("train"), "name" -> s("x"), "from" -> s("a/b")))
    assert(r.isLeft, r.toString)
  }

  test("no recipe.json: not made here") {
    assert(!Workshop.made("mlx-community/not-there", None))
    assert(!Workshop.made("mlx-community/not-there", Some("no-such-adapter")))
  }
