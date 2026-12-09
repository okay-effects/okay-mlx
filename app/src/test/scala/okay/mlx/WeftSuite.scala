package okay.mlx

import okay.llm.Ask

/** WEFT MODELS' routing and bookkeeping (no model, no process: the end-to-end run is `weft/<repo>` on a gateway) */
class WeftSuite extends munit.FunSuite:
  test("a model named weft/<repo> is Weft's, any other the gateway's") {
    assert(Weft.handles(Some("weft/mlx-community/Qwen3-0.6B-4bit")))
    assert(!Weft.handles(Some("mlx-community/Qwen3-0.6B-4bit")))
    assert(!Weft.handles(None))
  }

  test("nothing runs at first, and stopping nothing stops nothing") {
    assertEquals(Weft.state, Vector.empty)
    assertEquals(Weft.stop(all = true, force = true), 0)
  }

  test("a request for a weft model with no launcher says so") {
    if Weft.binary.isEmpty || Weft.disabled then
      val e = intercept[RuntimeException](Weft.count(Ask(Vector.empty, model = Some("weft/x/y"))))
      assert(e.getMessage.contains("weft"), e.getMessage)
  }
