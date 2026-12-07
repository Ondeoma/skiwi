package skiwi.web.database

/** 数式の書き方の説明（数式の入力画面に分類ごとに出す）. code: 書き方（関数なら押すと入力欄に入る） / text: 説明 / example: 例 */
final case class FormulaHint(code: String, text: String, example: String = "") {

  /** 押して入力欄に入れられるか（記号や単位を並べただけのものは入れない） */
  def insertable: Boolean = !code.contains("  ") && !code.contains("・")

}

final case class FormulaTopic(key: String, label: String, hints: List[FormulaHint])

object FormulaGuide {

  val Topics: List[FormulaTopic] = List(
    FormulaTopic(
      "calc",
      "列と計算",
      List(
        FormulaHint("prop(\"列名\")", "列の値を使う。「名前」で項目の名前も使える", "prop(\"金額\")"),
        FormulaHint("+  -  *  /", "足す・引く・掛ける・割る", "prop(\"単価\") * prop(\"数量\")"),
        FormulaHint("%", "割った余り", "prop(\"番号\") % 2"),
        FormulaHint("( )", "先に計算する部分を囲む", "(prop(\"定価\") - prop(\"値引き\")) * 1.1"),
        FormulaHint("\"文字\" + \"文字\"", "文字どうしを + でつなぐと、続けた文字になる", "prop(\"姓\") + \" \" + prop(\"名\")")
      )
    ),
    FormulaTopic(
      "cond",
      "比べる・条件",
      List(
        FormulaHint("if(条件, はいのとき, いいえのとき)", "条件に合うかどうかで、出す値を分ける", "if(prop(\"状態\") == \"完了\", \"✅\", \"\")"),
        FormulaHint("==  !=", "等しい・等しくない", "prop(\"状態\") != \"完了\""),
        FormulaHint(">  <  >=  <=", "より大きい・より小さい・以上・以下", "prop(\"金額\") >= 10000"),
        FormulaHint("&&  ||  !", "かつ・または・ではない（and()・or()・not() でも書ける）", "prop(\"済み\") && prop(\"金額\") > 0"),
        FormulaHint("empty(値)", "値が空かどうか", "if(empty(prop(\"期限\")), \"期限なし\", \"\")")
      )
    ),
    FormulaTopic(
      "text",
      "文字",
      List(
        FormulaHint("concat(値, 値, …)", "いくつかの値をつなげて 1 つの文字にする", "concat(prop(\"市\"), prop(\"町\"))"),
        FormulaHint("join(リスト, 区切り)", "複数選択などの値を、区切りの文字でつなげる", "join(prop(\"タグ\"), \"・\")"),
        FormulaHint("length(値)", "文字の数（複数選択などは個数）", "length(prop(\"タグ\"))"),
        FormulaHint("contains(値, 探す文字)", "含まれているかどうか（複数選択などは、その値があるか）", "contains(prop(\"タグ\"), \"急ぎ\")"),
        FormulaHint("replace(文字, 探す文字, 置き換える文字)", "見つけた所をすべて置き換える", "replace(prop(\"電話\"), \"-\", \"\")"),
        FormulaHint("upper(文字)・lower(文字)", "英字を大文字・小文字にする", "upper(prop(\"コード\"))"),
        FormulaHint("format(値)・toNumber(値)", "文字にする・数にする", "toNumber(prop(\"数量（文字）\")) * 2")
      )
    ),
    FormulaTopic(
      "num",
      "数",
      List(
        FormulaHint("round(数, 桁)", "四捨五入する（桁は小数点以下の桁数。省くと整数）", "round(prop(\"金額\") * 1.1, 0)"),
        FormulaHint("floor(数)・ceil(数)", "切り捨て・切り上げ", "floor(prop(\"金額\") * 1.1)"),
        FormulaHint("abs(数)", "マイナスを外した数", "abs(prop(\"差額\"))"),
        FormulaHint("sum(数, 数, …)", "合計", "sum(prop(\"4月\"), prop(\"5月\"), prop(\"6月\"))"),
        FormulaHint("min(数, 数, …)・max(数, 数, …)", "いちばん小さい数・大きい数", "max(prop(\"見積\"), prop(\"実績\"))")
      )
    ),
    FormulaTopic(
      "date",
      "日付",
      List(
        FormulaHint("today()・now()", "今日・今の日時", "today()"),
        FormulaHint(
          "dateBetween(日付1, 日付2, 単位)",
          "日付1 から 日付2 を引いた差（単位は下の表）",
          "dateBetween(prop(\"期限\"), today(), \"days\")"
        ),
        FormulaHint("dateAdd(日付, 数, 単位)", "日付に足す（dateSubtract で引く）", "dateAdd(prop(\"開始日\"), 7, \"days\")"),
        FormulaHint("\"days\"  \"weeks\"  \"months\"  \"years\"  \"hours\"", "単位: 日・週・月・年・時間"),
        FormulaHint(
          "formatDate(日付, 形)",
          "日付を決まった形の文字にする。YYYY=年・MM=月・DD=日・HH=時・mm=分",
          "formatDate(prop(\"期限\"), \"YYYY年MM月DD日\")"
        ),
        FormulaHint("year(日付)・month(日付)・day(日付)", "年・月・日の数", "month(prop(\"期限\"))"),
        FormulaHint("weekday(日付)", "曜日（「月」など）", "weekday(prop(\"期限\"))")
      )
    )
  )

}
