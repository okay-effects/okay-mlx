package okay.mlx

import weft.graph.loop.*

/** THE SCHEMA PORT'S COST ON A REAL VOCABULARY (`SCHEMA_BENCH=<tokenizer.json>`): the time of `allowed` per token,
 * walking a model's text and a patch's under their grammars, beside the plan grammar's; the slowest steps named */
class SchemaPortBench extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(20, "min")
  private val file = sys.env.get("SCHEMA_BENCH")
  if file.isDefined then test("bench: allowed per token, schema vs plan"):
    val tok = mlx.llm.Tokenizer.fromFile(java.nio.file.Path.of(file.get))
    val stops = Set(tok.size - 1)
    val model = """{"class":"table","columns":[{"name":"n","ty":"Int"},{"name":"day","ty":"Date"}],""" +
      """"rows":[[1,"2026-01-02"],[2,"2026-02-03"],[3,"2026-03-04"]],""" +
      """"ask":{"what":"the sum of n over the days","kind":{"t":"Count"}},"unused":[]}"""
    val p = ModelJson.decode(model).fold(e => fail(e), identity)
    val t = Problem.typed
    val patch = """{"put":[{"at":"rows[1][0]","value":5}],"append":[{"to":"rows","value":[4,"2026-04-05"]}],""" +
      """"remove":[]}"""
    def run(label: String, name: String, kind: String, text: String): Unit =
      PlanPort(tok, stops, name, kind).get.allowed  // the trie, once
      for round <- 1 to 3 do
        val port = PlanPort(tok, stops, name, kind).get
        val ids = tok.encode(text)
        var shown = ""
        val steps = ids.map { id =>
          val t0 = System.nanoTime()
          val ok = port.allowed.get
          val dt = (System.nanoTime() - t0) / 1e6
          assert(ok.contains(id), s"$label refuses token '${tok.decode(Vector(id))}' after $shown")
          port.took(id); val at = shown; shown += tok.decode(Vector(id)); (dt, ok.length, at) }
        val ts = steps.map(_._1); val s = ts.sorted
        println(f"$label%-14s round $round: ${ids.size}%3d tokens, mean ${ts.sum / ts.size}%7.2f ms, " +
          f"median ${s(s.size / 2)}%7.2f, max ${s.last}%8.2f, total ${ts.sum}%8.1f ms")
        if round == 3 then steps.sortBy(-_._1).take(4).foreach((dt, n, at) =>
          println(f"   $dt%7.2f ms, $n%6d allowed, after ...${at.takeRight(40)}"))
    // THE DECODER'S PATH (mlx-scala `Generate.lazyMask`): the port's yes/no of the top tokens by their own text
    def checks(label: String, name: String, kind: String, text: String): Unit =
      val rnd = scala.util.Random(1)
      for round <- 1 to 3 do
        val port = PlanPort(tok, stops, name, kind).get
        val yes = port.check.get
        val ids = tok.encode(text)
        val ts = ids.map { id =>
          val top = id +: Vector.fill(63)(rnd.nextInt(tok.size - 1))
          val t0 = System.nanoTime()
          val ok = top.count(yes)
          val dt = (System.nanoTime() - t0) / 1e6
          assert(yes(id)); port.took(id); dt }
        val s = ts.sorted
        println(f"$label%-14s check64 round $round: mean ${ts.sum / ts.size}%7.3f ms, max ${s.last}%7.3f ms")
    checks("schema-model", "schema", TyJson.kind(List(t.ty)), model)
    checks("schema-patch", "schema", TyJson.kind(List(PatchLang.ty(t.ty, t.toVal(p)), t.ty)), patch)
    run("schema-model", "schema", TyJson.kind(List(t.ty)), model)
    run("schema-patch", "schema", TyJson.kind(List(PatchLang.ty(t.ty, t.toVal(p)), t.ty)), patch)
    val plan = """{"nodes":[{"id":"r1","kind":"derive","how":"calc","deps":[],"schema":"number","goal":"1+2"},""" +
      """{"id":"r2","kind":"derive","how":"calc","deps":[],"schema":"number","goal":"3*1"},""" +
      """{"id":"ans","kind":"answer","how":"vote","deps":["r1","r2"],"schema":"number","goal":""}]}"""
    run("plan", "plan", "", plan)
