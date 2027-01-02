package okay.mlx

/** HOW MANY TOKENS THE NEXT PREFILL CHUNK TAKES. A chunk costs `fixed + perToken * n` ms: `fixed` is the weights' read
 * (on hot experts a small chunk still touches nearly every expert: 1.2 s for 64 tokens or 130), `perToken` the
 * attention and the mask over the depth. A rule that read time as proportional to n shrank every chunk to the floor
 * and the prompt crawled (85 tok/s against 530). The two last chunks of different sizes give the line; the size aims
 * at `targetMs`, never under `fixed / perToken` tokens (a chunk at least half weights' read, not all of it), between
 * `min` and `max`. With `latency` (others decoding beside) the floor is dropped: their steps wait for a whole chunk, and a
 * chunk of 211 tokens that took 6 s left four guests at 0.1 tok/ Nothing to fit yet: proportional, as before. */
final class Chunker(min: Int, max: Int, start: Int = 256):
  private var prevN = 0
  private var prevMs = 0.0
  private var fixed = 0.0
  private var perToken = 0.0
  private var fitted = false
  var size: Int = start

  /** the chunk of `n` tokens took `ms`; the size of the next, to aim at `targetMs` */
  def took(n: Int, ms: Double, targetMs: Double, latency: Boolean = false): Int =
    val t = math.max(1.0, ms)
    if prevN > 0 && math.abs(n - prevN) >= 0.2 * math.max(n, prevN) then
      val b = (t - prevMs) / (n - prevN)
      perToken = math.max(b, t * 0.002 / n)               // a time that does not grow with n: almost none per token
      fixed = math.max(0.0, t - perToken * n)
      fitted = true
    else if !fitted then
      perToken = t / n; fixed = 0.0
    prevN = n; prevMs = t
    val aim = if perToken <= 0 then n.toDouble else (targetMs - fixed) / perToken
    val floor = if perToken <= 0 || latency then 0.0 else fixed / perToken
    var next = math.max(aim, floor)
    // the sizes must differ to fit the line again: the same size twice learns nothing
    if !fitted && math.abs(next - n) < 0.25 * n then next = if next >= n then n * 1.5 else n / 1.5
    size = math.max(min, math.min(max, math.round(next).toInt))
    size

/** NO PASS OF A LONG READ NEAR A SECOND. A pass uses each layer's weights once, and macOS lets go of GPU memory that is
 * not used for about a second: on a model that fills the machine the next pass wires it again, takes longer still, and
 * a read falls from 550 tokens a second to 100-300 (Qwen4 on 36 GB, 2027-01-02: at 57k to 99k deep, always where a
 * pass of 512 took 0.8-1 s; 256 a pass kept 400-450 to the end at 143k). So two passes in a row over `limitMs` make the
 * next ones a quarter smaller, and two under 0.72 of it a third bigger again (still under the limit then), between
 * `least` and what is asked. */
final class PassLimit(least: Int, step: Int = 32):
  private var most = Int.MaxValue
  private var slow = 0
  private var fast = 0

  /** the next pass's tokens of the `asked` ones */
  def of(asked: Int): Int = math.min(asked, most)

  /** a pass of `n` tokens took `ms`; `limitMs` 0: no limit */
  def took(n: Int, ms: Double, limitMs: Double): Unit =
    if limitMs <= 0 then { most = Int.MaxValue; slow = 0; fast = 0 }
    else
      slow = if ms > limitMs then slow + 1 else 0
      // only a pass the limit made small says that a bigger one would do
      fast = if ms < limitMs * 0.72 && n == most then fast + 1 else 0
      if slow == 2 then { most = math.max(least, n * 3 / 4 / step * step); slow = 0 }
      else if fast == 2 then { most = (n * 4 / 3 + step - 1) / step * step; fast = 0 }
