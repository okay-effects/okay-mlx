package okay.mlx

import okay.llm.*
import mlx.llm.Models

class RenderSuite extends munit.FunSuite:
  test("rendering a prompt does not wait for the MLX thread"):
    val a = "mlx-community/Qwen3-0.6B-4bit"
    assume(Models.snapshot(a).isDefined, s"$a is not in the cache")
    val dir = Models.snapshot(a).get
    val onThread = MlxBackend.OnThread()
    val backend = MlxBackend.open(a, dir, onThread)
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    val blocker = Thread(() => onThread {
      entered.countDown()
      release.await()
    }, "test-mlx-blocker")
    blocker.setDaemon(true)
    blocker.start()
    try
      assert(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
      assert(backend.count(Programs.user("Render while MLX is busy.")) > 0)
    finally
      release.countDown()
      blocker.join(10000)
      backend.close()
