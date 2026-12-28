package okay.mlx

import okay.effects.json.Json

import java.nio.file.{Files, Path}

/** THE CHECK NOBODY HAS TO REMEMBER: `okay-mlx code-check hook`, Claude Code's Stop hook. An agent that is about to end
 * its turn in a folder a person has allowed (`Checks`) has its edits checked; what does not compile or fails is sent
 * back to it, once for a state of the files. The same state is not judged twice: an agent that changed nothing after
 * a refusal is let go, and a talk beside edits already judged costs a `git diff`. Its own process, no gateway in it */
object CheckHook:
  import CodeCheck.Verdict

  def run(args: List[String], input: => String = String(System.in.readAllBytes(), "UTF-8"),
      say: String => Unit = println, checks: => Checks = Checks.ofUser, seen: Path = judged): Boolean = args match
    case "code-check" :: "hook" :: Nil =>
      // a hook that breaks must not stand in an agent's way
      try answer(input, checks, seen).foreach(j => say(j.render))
      catch case e: Exception => System.err.println(s"code-check hook: $e")
      true
    case "code-check" :: _ => say("code-check hook   (Claude Code's Stop hook: reads its JSON, checks the folder)"); true
    case _ => false

  private[mlx] def answer(input: String, checks: Checks, seen: Path): Option[Json] =
    for
      case Json.Str(cwd) <- Json.fromText(input).field("cwd")
      root <- Iterator.iterate(Path.of(cwd))(_.getParent).takeWhile(_ != null).map(_.toString)
        .find(checks.allowed(_).exists(_.nonEmpty))
      state <- checks.state(root)
      mark = seen.resolve(root.replace('/', '_'))
      if !(Files.exists(mark) && Files.readString(mark) == state)
      verdict = checks.verdict(root)
      // written after the check: one that was cut short is asked for again
      _ = { Files.createDirectories(seen); Files.writeString(mark, state) }
      why <- wrong(verdict)
    yield Json.obj("decision" -> Json.Str("block"), "reason" -> Json.Str(s"code_check of $root:\n$why\nMend it. If " +
      "these edits are not yours, or it is to stay so for now, say that to the user and stop: you are not asked twice."))

  private def wrong(v: Verdict): Option[String] = v match
    case Verdict.NotCompiled(_) | Verdict.Failed(_, _) => Some(v.text)
    case _ => None

  private def judged = Path.of(sys.props("user.home"), ".okay-mlx/code-check")
