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
