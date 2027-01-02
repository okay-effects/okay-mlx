package okay.mlx

import okay.prolog.code.Symdex

import java.nio.file.{Files, Path}
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

/** WHAT A CHECK OF CODE ASKS OF A CHECKOUT (`CodeCheck` is the check, and knows no process). A `Left` is something that
 * could not be found out: never an empty answer */
trait CodeHost extends AutoCloseable:
  /** the files that differ from the last commit, new and deleted ones too, relative to the root */
  def changed: Either[String, Vector[String]]
  /** the answers to a goal over symdex's index, each its names and values */
  def query(goal: String): Either[String, Vector[Map[String, String]]]
  /** a file that is there now, not one deleted */
  def exists(file: String): Boolean
  /** the sources edited since they were compiled, by their time: a file written again as it was counts too */
  def edited: Either[String, Vector[String]]
  /** the last commit and all that differs from it, as one word */
  def state: Either[String, String]
  /** a command's exit code and what it wrote */
  def run(command: Vector[String], seconds: Int): Either[String, (Int, String)]
  def close(): Unit = ()

/** a checkout on this machine: git, symdex over its MCP door, processes. One symdex for all the questions of a check,
 * started by the first and ended with it: kept, it would hold a JVM's memory beside the model */
final class LocalCode(root: Path) extends CodeHost:
  import LocalCode.*

  def changed: Either[String, Vector[String]] =
    // -z: names as they are; a renamed file is a deleted and a new one
    def git(args: String*) = run(("git" +: args).toVector, 30).flatMap {
      case (0, out) => Right(out.split('\u0000').toVector.filter(_.nonEmpty))
      case (_, out) => Left(s"git: ${out.trim.take(200)}")
    }
    for
      tracked <- git("diff", "--name-only", "--no-renames", "--relative", "-z", "HEAD")
      fresh <- git("ls-files", "--others", "--exclude-standard", "-z")
    // symdex's own files, where no .gitignore speaks of them
    yield (tracked ++ fresh).filterNot(_.startsWith(".symdex/")).distinct.sorted

  def exists(file: String): Boolean = Files.exists(root.resolve(file))

  def query(goal: String): Either[String, Vector[Map[String, String]]] =
    symdex.flatMap(_.query(goal)).left.map(why => s"$goal: $why")

  def state: Either[String, String] = run(Vector("/bin/sh", "-c", "{ git rev-parse HEAD && git diff HEAD && " +
    "git ls-files --others --exclude-standard && git ls-files --others --exclude-standard -z | " +
    "xargs -0 git hash-object; } | git hash-object --stdin"), 30).flatMap((code, out) =>
      Either.cond(code == 0 && out.trim.matches("[0-9a-f]{40,64}"), out.trim, s"git: ${out.trim.take(200)}"))

  def edited: Either[String, Vector[String]] = symdex.flatMap(_.edited)

  def run(command: Vector[String], seconds: Int): Either[String, (Int, String)] =
    try
      val p = ProcessBuilder(command*).directory(root.toFile).redirectErrorStream(true).start()
      p.getOutputStream.close()
      val said = LinkedBlockingQueue[String]()
      daemon(said.put(String(p.getInputStream.readAllBytes(), "UTF-8")))
      if p.waitFor(seconds.toLong, TimeUnit.SECONDS) then
        // what it started may hold its output open after it is gone
        Option(said.poll(10, TimeUnit.SECONDS)).map(p.exitValue() -> _)
          .toRight(s"${command.head}: its output has no end")
      else
        // as Ctrl-C: sbt's client then has its server give the work up. Ended by TERM it leaves a hung test behind, and
        // the server waits for it: the checkout could not be checked again
        ProcessBuilder("/bin/kill", "-INT", p.pid.toString).start().waitFor(5, TimeUnit.SECONDS)
        if !p.waitFor(10, TimeUnit.SECONDS) then p.destroy()
        Left(s"${command.mkString(" ").take(120)} did not end in $seconds seconds")
    catch case e: java.io.IOException => Left(s"${command.head} could not be started: ${e.getMessage}")

  private var opened: Option[Either[String, Symdex]] = None
  private def symdex: Either[String, Symdex] = opened.getOrElse {
    val made = Symdex.at(root)
    opened = Some(made)
    made
  }
  override def close(): Unit = opened.foreach(_.foreach(_.close()))

object LocalCode:
  /** the git worktrees of a checkout, itself left out, as the checkout lists them. Asked again after a minute: a chat
   * request may ask, and a process each time was too many once (BigLock) */
  def worktrees(root: String): Vector[String] =
    val now = System.nanoTime
    Option(listed.get(root)).filter(now - _._1 < 60_000_000_000L).fold {
      val found = LocalCode(Path.of(root)).run(Vector("git", "worktree", "list", "--porcelain", "-z"), 10) match
        case Right((0, out)) => out.split('\u0000').toVector.filter(_.startsWith("worktree "))
          .map(_.stripPrefix("worktree ")).filter(_ != root)
        case _ => Vector.empty
      listed.put(root, (now, found)); found
    }(_._2)
  private val listed = java.util.concurrent.ConcurrentHashMap[String, (Long, Vector[String])]()

  private def daemon(body: => Unit): Unit =
    val t = Thread(() => try body catch case _: java.io.IOException => ())
    t.setDaemon(true)
    t.start()
