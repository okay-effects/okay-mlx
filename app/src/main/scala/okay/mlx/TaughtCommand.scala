package okay.mlx

import weft.abilities.Taught
import weft.organs.door.Door

/** A PERSON'S SIDE OF WHAT MODELS WERE TAUGHT (okay-weft specs/abilities.md §4.1), in a terminal and not in a chat, where
 * the words may be somebody else's: `taught` lists what waits, `confirm <name>` shows one and asks for its name typed
 * again, `suspend <name> <why>` takes one out of use. No model is loaded. */
object TaughtCommand:
  def run(args: List[String], taught: Taught = Taught(Door.root), say: String => Unit = println,
      read: () => String = () => Option(scala.io.StdIn.readLine()).getOrElse("")): Boolean = args match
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
          say(if read().trim == name then taught.confirm(name) else "left as it is")
      true
    case "suspend" :: name :: why if why.nonEmpty => say(taught.suspend(name, why.mkString(" "))); true
    case ("taught" | "confirm" | "suspend") :: _ =>
      say("taught | confirm <name> | suspend <name> <why>"); true
    case _ => false
