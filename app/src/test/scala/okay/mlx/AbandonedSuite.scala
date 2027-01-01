package okay.mlx

import okay.llm.*
import mlx.llm.Models

/** A generation closed by the watchdog: who is abandoned, and what a closed one leaves behind */
class AbandonedSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")
  private val long = Switching.abandoned + 1
  private def silent(inside: Boolean, last: Long, siblings: (Boolean, Long)*): Boolean =
    Switching.silent(now = long, inside, last, siblings.iterator)

  test("abandoned: silent for a minute, and so are the other answers to the same request"):
    assert(silent(inside = false, last = 0L))
    assert(!silent(inside = true, last = 0L), "a long prompt's chunk is no silence")
    assert(!silent(inside = false, last = long - 1))
    assert(!silent(inside = false, last = 0L, (true, 0L)), "the second answer waits while the first is written")
    assert(!silent(inside = false, last = 0L, (false, long - 1)))
    assert(silent(inside = false, last = 0L, (false, 0L)), "nobody reads either")

  test("the client leaves: every answer of its request is stopped, but one ended already"):
    val token = Switching.Token()
    val stopped = scala.collection.mutable.Set.empty[Int]
    token.attach(() => stopped += 1)
    val ended = token.attach(() => stopped += 2)
    token.attach(() => stopped += 3)
    ended()
    token.cancel()
    assertEquals(stopped.toSet, Set(1, 3))
    token.attach(() => stopped += 4)
    assert(stopped(4), "begun after the client left")

  test("closed, then asked on: nothing read, nothing counted as decoding"):
    val small = "mlx-community/Qwen3-0.6B-4bit"
    val dir = Models.snapshot(small)
    assume(dir.isDefined, s"$small is not in the HuggingFace cache")
    val backend = MlxBackend.open("qwen3-0.6b", dir.get)
    def decoding = MlxBackend.OnThread.shared.decoders.get
    val before = decoding
    val ask = Programs.user("Count from one to twenty in words.").copy(maxTokens = 20)
    val late = backend.start(ask)
    late.close()                       // the watchdog's close, while its thread has not begun
    assertEquals(late.next(), None)
    late.close()                       // its thread's own
    assertEquals(decoding, before, "a closed generation counted as decoding for ever")
    val cut = backend.start(ask)       // closed in the middle of its answer
    assert(cut.next().isDefined)
    assertEquals(decoding, before + 1)
    cut.close()
    assertEquals(cut.next(), None)
    assertEquals(decoding, before)
    backend.close()
