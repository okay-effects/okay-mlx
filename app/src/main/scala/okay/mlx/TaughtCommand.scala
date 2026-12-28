package okay.mlx

import weft.abilities.Taught
import weft.organs.door.Door

/** A PERSON'S SIDE OF WHAT MODELS WERE TAUGHT (okay-weft specs/abilities.md §4.1), in a terminal and not in a chat, where
 * the words may be somebody else's: `taught` lists what waits, `confirm <name>` shows one and asks for its name typed
 * again, `suspend <name> <why>` takes one out of use. No model is loaded. The panel's Abilities tab does the same.
 *
 * The name is read from the terminal itself, not from the input: an agent's shell has no terminal, and what it pipes in
 * is not a person's word. */
object TaughtCommand:
  /** a line typed at the terminal this runs in; none when there is no terminal */
  private[mlx] val terminal: () => Option[String] = () =>
    try
      val in = java.io.BufferedReader(java.io.InputStreamReader(java.io.FileInputStream("/dev/tty")))
      try Some(Option(in.readLine()).getOrElse("")) finally in.close()
    catch case _: java.io.IOException => None

  def run(args: List[String], taught: Taught = Taught(Door.root), say: String => Unit = println,
      read: () => Option[String] = terminal): Boolean = args match
    case "taught" :: Nil =>
      taught.catalogue.all.filter(_.state == weft.abilities.Made.State.Confirmed)
        .foreach(m => say(s"${m.name} (confirmed)\n  ${m.definition}"))
      val waits = taught.waiting
      if waits.isEmpty then say("Nothing waits for a person.")
      else waits.foreach((n, what) => say(s"$n (waits: okay-mlx confirm $n)\n  ${what.replace("\n", "\n  ")}"))
      true
    case "confirm" :: name :: Nil =>
      taught.waiting.find(_._1 == name) match
        case None => say(s"nothing taught waits under $name")
        case Some((_, what)) =>
          say(s"$what\n\nIf the formula is right, type its name ($name); anything else leaves it as it is:")
          say(read() match
            case None => "left as it is: a person confirms, in a terminal or in the panel, and there is no terminal here"
            case Some(typed) => if typed.trim == name then taught.confirm(name) else "left as it is")
      true
    case "suspend" :: name :: why if why.nonEmpty => say(taught.suspend(name, why.mkString(" "))); true
    case ("taught" | "confirm" | "suspend") :: _ =>
      say("taught | confirm <name> | suspend <name> <why>"); true
    case _ => false
