package okay.mlx

import okay.effects.json.Json

/** a job of the workshop says how long it has gone, and when it is over how long it took */
class WorkshopTimeSuite extends munit.FunSuite:
  private def job = Workshop.Job(7, "x", "derive", Vector("local/x", "weft/local/x"))
  private def seconds(j: Workshop.Job): BigDecimal = j.json.field("seconds") match
    case Some(Json.Num(n)) => n
    case other => fail(s"seconds: $other")

  test("a job that is over: from its start to its end, and no more as time goes on") {
    val j = job
    j.status = "done"
    j.finished = j.started + 2500
    assertEquals(seconds(j), BigDecimal(2.5))
    Thread.sleep(50)
    assertEquals(seconds(j), BigDecimal(2.5))
  }

  test("a job that runs: till now") {
    val j = job
    Thread.sleep(50)
    val (a, _) = (seconds(j), Thread.sleep(50))
    assert(a >= 0.05 && a < 30, a.toString)
    assert(seconds(j) >= a + 0.05)
  }

  test("what was told before is told still") {
    val j = job
    j.message = "m"
    val fields = Map("id" -> Json.num(7), "name" -> Json.Str("x"), "kind" -> Json.Str("derive"),
      "status" -> Json.Str("running"), "models" -> Json.Arr(Vector(Json.Str("local/x"), Json.Str("weft/local/x"))),
      "message" -> Json.Str("m"), "log" -> Json.Str(j.log.toString), "started" -> Json.num(j.started),
      "tail" -> Json.Str(""))
    for (k, v) <- fields do assertEquals(j.json.field(k), Some(v), k)
  }
