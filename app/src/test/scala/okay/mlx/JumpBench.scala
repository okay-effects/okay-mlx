package okay.mlx

/** JUMP-FORWARD'S COST ON A REAL VOCABULARY (`JUMP_BENCH=<tokenizer.json>`): `forced` at each step of a plan, the
 * time it takes and the tokens it gives, beside `allowed` */
class JumpBench extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(20, "min")
  private val file = sys.env.get("JUMP_BENCH")
  if file.isDefined then test("bench: forced per step on a plan"):
    val tok = mlx.llm.Tokenizer.fromFile(java.nio.file.Path.of(file.get))
    val stops = Set(tok.size - 1)
    val plan = """{"nodes":[{"id":"r1","kind":"derive","how":"calc","deps":[],"schema":"number","goal":"3*4/2"},""" +
      """{"id":"ans","kind":"answer","how":"vote","deps":["r1"],"schema":"number","goal":""}]}"""
    val enc = (s: String) => tok.encode(s)
    PlanPort(tok, stops, "plan", "number", Some(enc)).get.forced  // the trie, once
    for round <- 1 to 3 do
      val port = PlanPort(tok, stops, "plan", "number", Some(enc)).get
      var at = 0; var steps = 0; var jumped = 0; var ms = 0.0; var worst = 0.0
      while at < plan.length do
        val t0 = System.nanoTime()
        val f = port.forced
        val dt = (System.nanoTime() - t0) / 1e6
        ms += dt; worst = math.max(worst, dt); steps += 1
        val s = f.map(t => tok.decode(Vector(t))).mkString
        if f.nonEmpty && plan.startsWith(s, at) then
          f.foreach(port.took); at += s.length; jumped += f.length
        else
          // the model's step: the plan's own next token from here
          val next = tok.encode(plan.drop(at)).head
          port.took(next); at += tok.decode(Vector(next)).length
      println(f"round $round: $steps%3d steps, $jumped%3d tokens jumped, forced mean ${ms / steps}%6.3f ms, max $worst%6.2f")
