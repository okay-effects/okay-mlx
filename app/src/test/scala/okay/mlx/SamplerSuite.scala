package okay.mlx

/** THE MACHINE'S NUMBERS from macOS's own tools' text (a real capture): no machine needed */
class SamplerSuite extends munit.FunSuite:
  private val text =
    """SWAP
      |total = 3072.00M  used = 2317.38M  free = 754.62M  (encrypted)
      |VM
      |Mach Virtual Memory Statistics: (page size of 16384 bytes)
      |Pages free:                                    85348.
      |Pages active:                                 977142.
      |Pages inactive:                               993684.
      |Pages wired down:                             122773.
      |Pages occupied by compressor:                 123219.
      |Pageouts:                                     807413.
      |GPU
      |"Device Utilization %"=37
      |CPU
      |    8.17  836  6.67     0.00    0  0.00   5  3 92  2.15 2.27 2.50
      |""".stripMargin

  test("a sample's numbers") {
    val v = Sampler.parse(text, 1000L).toMap
    assertEquals(v("cpu_user"), 5.0); assertEquals(v("cpu_sys"), 3.0); assertEquals(v("cpu_idle"), 92.0)
    assertEquals(v("load1"), 2.15); assertEquals(v("gpu_pct"), 37.0)
    assertEqualsDouble(v("swap_used_gb"), 2.317, 0.001); assertEqualsDouble(v("swap_total_gb"), 3.072, 0.001)
    assertEqualsDouble(v("mem_free_gb"), 85348 * 16384 / 1e9, 0.001)
    assertEqualsDouble(v("mem_wired_gb"), 122773 * 16384 / 1e9, 0.001)
    assertEquals(v("pageouts_s"), 0.0) // the first sample has nothing to differ from
  }

  test("page-outs a second from two samples") {
    Sampler.parse(text, 10000L)
    val later = text.replace("807413.", "807513.")
    val m = Sampler.parse(later, 12000L).toMap
    assertEquals(m("pageouts_s"), 50.0)
  }

  test("a child's silence gives no numbers, not a crash") {
    val m = Sampler.parse("", 1L).toMap
    assert(m.values.forall(_ == 0.0))
  }

  test("a generation that writes is out of its prefill, its speed the decode's alone") {
    val reading = Switching.Going("Q", "opencode", -1, 0, 0, 60_000L, prefillDone = 20, prefillTotal = 33)
    assertEquals(reading.fed, 20); assertEquals(reading.perSecond, 0.0)
    val writing = reading.copy(prompt = 33, tokens = 101, millis = 62_000L, prefillDone = 32, decodeMs = 2_000L)
    assertEquals(writing.fed, 33); assertEquals(writing.perSecond, 50.0)
  }

  test("the speed a prompt is read at, between two samples") {
    def status(running: String, recent: String = "") =
      okay.effects.json.Json.fromText(s"""{"generations":[$running],"recent":[$recent]}""")
    def read(client: String, done: Int, total: Int) =
      s"""{"client":"$client","prefill_done":$done,"prefill_total":$total}"""
    // two prompts read side by side, one of them new: no speed of its own yet
    assertEquals(Sampler.readRate(status(read("a", 1000, 9000)), 10000, status(read("a", 3000, 9000) + "," +
      read("b", 500, 800)), 12000), 1000.0)
    // an answer being written is not a prompt being read
    assertEquals(Sampler.readRate(status(read("a", 9000, 9000)), 10000, status(read("a", 9000, 9000)), 12000), 0.0)
    // a short one read and answered between the samples; an older one, and one long enough to have been seen, left out
    def ended(at: Int, prompt: Int, cached: Int, ms: Int) =
      s"""{"at":$at,"prompt_tokens":$prompt,"cached_tokens":$cached,"prefill_ms":$ms}"""
    assertEquals(Sampler.readRate(status(""), 10000, status("", ended(11000, 700, 200, 500) + "," +
      ended(9000, 700, 0, 100) + "," + ended(11500, 90000, 0, 120000)), 12000), 1000.0)
  }
