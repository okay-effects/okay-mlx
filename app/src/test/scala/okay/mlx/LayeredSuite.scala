package okay.mlx

/** Qwen4's hot experts by layers: the pure decisions, no model */
class LayeredSuite extends munit.FunSuite:
  private val gb = 1_000_000_000L
  private val second = 1_000_000_000L
  private val (ram, qwen4) = (38654705664L, 224 * gb / 10)

  test("the layers a context needs: none for short ones on a 36 GB Mac, some for 248k tokens, more on less memory"):
    assertEquals(Layered.forContext(ram, qwen4, 0L, 12 * gb), 0)
    assertEquals(Layered.forContext(ram, qwen4, 20000L * 24000, 12 * gb), 0)
    assertEquals(Layered.forContext(ram, qwen4, 150000L * 24000, 12 * gb), 0)    // 3.6 GB, 4.3 there
    assertEquals(Layered.forContext(ram, qwen4, 248000L * 24000, 12 * gb), 5)    // 6.0
    assertEquals(Layered.forContext(32 * gb, qwen4, 0L, 12 * gb), 10)
    assertEquals(Layered.forContext(24 * gb, qwen4, 0L, 12 * gb), 40)

  test("read back while it works: one step to more copies; the last step stays"):
    assertEquals(Layered.wanted(0, 0, 0.5, 5, 1, second), 5)
    assertEquals(Layered.wanted(5, 0, 0.5, 5, 1, second), 10)
    assertEquals(Layered.wanted(40, 0, 0.5, 5, 1, second), 40)
    assertEquals(Layered.wanted(0, 0, 0.5, 1, 1, second), 0)      // too little work to judge
    assertEquals(Layered.wanted(0, 0, 0.09, 60, 1, second), 0)    // a long prompt that fits
    assertEquals(Layered.wanted(0, 0, 0.0, 0, 4, second), 5)      // the pressure critical

  test("work that was mostly prompts is no evidence for copies"):
    assert(Layered.prompts(783.8, 780))    // the long read of 2027-01-02
    assert(!Layered.prompts(60, 6))        // answers written
    assert(!Layered.prompts(0, 0))
    assertEquals(Layered.wanted(10, 0, Layered.paging, 0, 1, 121 * second), 5)   // so it goes back in its time

  test("a step back after two easy minutes, never under what the context needs"):
    assertEquals(Layered.wanted(10, 0, 0.02, 5, 1, 60 * second), 10)
    assertEquals(Layered.wanted(10, 0, 0.02, 5, 1, 121 * second), 5)
    assertEquals(Layered.wanted(10, 0, 0.2, 5, 1, 121 * second), 10)    // still reads some
    assertEquals(Layered.wanted(10, 0, 0.02, 5, 2, 121 * second), 10)   // others are short
    assertEquals(Layered.wanted(5, 0, 2.43, 2.4, 1, 121 * second), 5)   // too short to judge, yet it reads fast
    assertEquals(Layered.wanted(5, 0, 0.2, 2.4, 1, 121 * second), 0)
    assertEquals(Layered.wanted(5, 0, 0.0, 0, 1, 121 * second), 0)      // no work since the last look
    assertEquals(Layered.wanted(10, 10, 0.02, 5, 1, 121 * second), 10)
    assertEquals(Layered.wanted(0, 10, 0.0, 0, 1, second), 10)

  test("a step back that had to be undone waits twice as long, to half an hour"):
    assertEquals(Layered.nextQuiet(Layered.easy, undone = true), 2 * Layered.easy)
    assertEquals(Layered.nextQuiet(Layered.longest, undone = true), Layered.longest)
    assertEquals(Layered.nextQuiet(8 * Layered.easy, undone = false), Layered.easy)

  test("vm_stat's pageins as bytes"):
    val out = "Mach Virtual Memory Statistics: (page size of 16384 bytes)\nPages free: 5.\n" +
      "Pageins:    100.\nPageouts: 7.\n"
    assertEquals(Layered.pageinsFrom(out), 1638400L)
    assertEquals(Layered.pageinsFrom("nothing"), -1L)
    assume(java.nio.file.Files.exists(java.nio.file.Path.of("/usr/bin/vm_stat")))
    assert(Layered.pageins > 0)
