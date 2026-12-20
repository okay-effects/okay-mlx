package okay.mlx

import weft.app.Workshop

import java.nio.file.Files

class AliasesSuite extends munit.FunSuite:
  private val dir = Files.createTempDirectory("aliases")
  private val shop = new Workshop(dir)
  private val aliases = new AliasBook(dir)

  test("an alias that points nowhere is an error that names the aliases there are") {
    assert(aliases.model("live", "s1").left.exists(_.contains("points nowhere")))
    assertEquals(aliases.names, Vector.empty)
  }

  test("an alias is a model name; a session keeps its version while a new session gets the new target") {
    val a = shop.commit("a", None, "x").toOption.get
    val b = shop.commit("b", Some(a), "x").toOption.get
    shop.point("live", a, "owner", "first")
    assertEquals(aliases.names, Vector("weft/@live"))
    assertEquals(aliases.model("live", "s1"), Right(Workshop.modelOf(a)))
    shop.point("live", b, "owner", "promote")
    assertEquals(aliases.model("live", "s1"), Right(Workshop.modelOf(a)), "the running session keeps its version")
    assertEquals(aliases.model("live", "s2"), Right(Workshop.modelOf(b)), "a new session gets the new target")
    shop.rollback("live", "owner", "back")
    assertEquals(aliases.model("live", "s3"), Right(Workshop.modelOf(a)))
    assertEquals(aliases.model("live", "s2"), Right(Workshop.modelOf(b)), "a session that began on b stays on b")
  }

  test("a pin is dropped after its time without a request") {
    val d = Files.createTempDirectory("aliases2")
    val w = new Workshop(d)
    val short = new AliasBook(d, keepFor = 50L * 1000 * 1000)
    val a = w.commit("a", None, "x").toOption.get
    val b = w.commit("b", None, "x").toOption.get
    w.point("live", a, "o", ""); assertEquals(short.model("live", "s"), Right(Workshop.modelOf(a)))
    w.point("live", b, "o", ""); Thread.sleep(200)
    assertEquals(short.model("live", "s"), Right(Workshop.modelOf(b)))
  }
