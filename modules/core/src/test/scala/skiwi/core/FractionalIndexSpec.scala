package skiwi.core

import java.util.UUID

class FractionalIndexSpec extends munit.FunSuite {
  test("place: first / last / after") {
    val a, b = UUID.randomUUID()
    val ka = FractionalIndex.between(None, None)
    val kb = FractionalIndex.between(Some(ka), None)
    val sib = List(a -> ka, b -> kb)
    val first = FractionalIndex.place(sib, Placement.First).toOption.get
    val last = FractionalIndex.place(sib, Placement.Last).toOption.get
    val mid = FractionalIndex.place(sib, Placement.After(a)).toOption.get
    assert(first < ka && last > kb && mid > ka && mid < kb)
    assert(FractionalIndex.place(sib, Placement.After(UUID.randomUUID())).isLeft)
    assert(FractionalIndex.place(Nil, Placement.Last).isRight)
  }
}
