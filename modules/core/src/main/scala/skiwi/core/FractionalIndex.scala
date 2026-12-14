package skiwi.core

import java.util.UUID

/** 兄弟ページの並び順（fractional index は sbirds.shared.FractionalIndex）。 */
object FractionalIndex {
  export sbirds.shared.FractionalIndex.{after, between}

  /** siblings は position 昇順の (id, position)。placement に応じた新しい position を返す。 */
  def place(siblings: List[(UUID, String)], placement: Placement): Either[String, String] =
    placement match {
      case Placement.First => Right(between(None, siblings.headOption.map(_._2)))
      case Placement.Last => Right(between(siblings.lastOption.map(_._2), None))
      case Placement.After(id) =>
        val i = siblings.indexWhere(_._1 == id)
        if i < 0 then Left(s"reference page not found among siblings: $id")
        else Right(between(Some(siblings(i)._2), siblings.lift(i + 1).map(_._2)))
    }
}
