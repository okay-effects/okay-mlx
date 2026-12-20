package okay.mlx

import weft.app.Workshop

import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentHashMap

/** WORKSHOP ALIASES AS MODEL NAMES (okay-weft's Workshop, `specs/agent-door.md` 3.2): `weft/@live` is "whatever version the
 * alias `live` points at", so an agent that develops a model and the owner who promotes it never change a client's config.
 * The version is the Workshop's (`Workshop.modelOf`: the model `local/ws-<version>`, made when the alias moved), the
 * alias the Workshop's log folded, read again when the log changes.
 *
 * A SESSION KEEPS ITS VERSION: the first request of a session (`Switching.sessionKey`: its client and the head of its
 * conversation) takes what the alias points at then, and the session's later requests take the same version, so a
 * conversation never changes model in the middle because someone promoted; a NEW session gets the new target. A pin is
 * dropped after `keepFor` without a request. A request with no session to tell (no head) is its own session. */
class AliasBook(root: => Path, keepFor: Long = 6L * 3600 * 1000 * 1000 * 1000):
  private final case class Pin(id: String, var used: Long)
  private val pins = new ConcurrentHashMap[String, Pin]
  @volatile private var read: (Long, Long, Map[String, String]) = (-1L, -1L, Map.empty)

  private def now: Long = System.nanoTime()

  /** alias -> version, as the log says now (read again only when its size or time changed) */
  def current: Map[String, String] =
    val log = root.resolve("log.jsonl")
    if !Files.exists(log) then Map.empty
    else
      val (size, time) = (Files.size(log), Files.getLastModifiedTime(log).toMillis)
      if read._1 == size && read._2 == time then read._3
      else
        val m = new Workshop(root).aliases
        read = (size, time, m); m

  /** the names a client may ask for: `weft/@<alias>` for every alias that points somewhere */
  def names: Vector[String] = current.keys.toVector.sorted.map(a => Weft.prefix + Aliases.mark + a)

  /** the model (`local/ws-<version>`) a session gets for an alias: the version it has had, else the alias's now */
  def model(alias: String, session: String): Either[String, String] =
    val key = s"$alias\u0000$session"
    val t = now
    pins.entrySet.removeIf(e => t - e.getValue.used > keepFor)
    Option(pins.get(key)).orElse(current.get(alias).map { id =>
      val p = Pin(id, t); Option(pins.putIfAbsent(key, p)).getOrElse(p) }) match
      case None => Left(s"the alias `$alias` points nowhere (the Workshop's aliases: ${current.keys.toVector.sorted.mkString(", ")})")
      case Some(p) => p.used = t; Right(Workshop.modelOf(p.id))

object Aliases extends AliasBook(Workshop.root):
  val mark = "@"
