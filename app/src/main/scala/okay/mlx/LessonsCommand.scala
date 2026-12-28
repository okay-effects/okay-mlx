package okay.mlx

/** A PERSON'S WORD ON A LESSON, in a terminal: `lessons` lists what agents are told (`Lessons.told`: all that are
 * for any project, nobody asked) and what they are not, `lessons approve <id>` shows one of the others, or a proposed
 * one with constraints, and asks for its id typed again: it is applied, in every project, then */
object LessonsCommand:
  import Lessons.*

  def run(args: List[String], say: String => Unit = println,
      read: () => Option[String] = TaughtCommand.terminal): Boolean = args match
    case "lessons" :: Nil =>
      val all = Lessons.read()
      val (told, rest) = all.filter(l => l.status == LessonStatus.Active || l.status == LessonStatus.Proposed)
        .partition(Lessons.told)
      told.foreach(l => say(s"${l.id} (told to agents)\n  ${l.rule}"))
      rest.foreach(l => say(s"${l.id} (not told: okay-mlx lessons approve ${l.id})\n  ${l.rule}"))
      true
    case "lessons" :: "approve" :: id :: Nil =>
      Lessons.read().find(l => l.id == id && (!Lessons.told(l) || l.status == LessonStatus.Proposed) &&
        (l.status == LessonStatus.Active || l.status == LessonStatus.Proposed)) match
        case None => say(s"no lesson waits under $id")
        case Some(l) =>
          say(s"${l.rule}\n\nEvery agent will be told this. If it is right, type its id ($id); anything else " +
            "leaves it as it is:")
          say(read() match
            case None => "left as it is: a person approves, in a terminal, and there is no terminal here"
            case Some(typed) if typed.trim == id =>
              Lessons.byPerson(id, l.rule); s"$id is told to agents from their next session on"
            case _ => "left as it is")
      true
    case "lessons" :: _ => say("lessons | lessons approve <id>"); true
    case _ => false
