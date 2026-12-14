package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.util.UUID

/** カスタムCSSの1層。depth: 0=そのページ、1=親…（ワークスペースは None） */
final case class CssLayer(pageId: Option[UUID],
                          depth: Option[Int],
                          title: Option[String],
                          css: String,
                          inherit: Boolean)

/** ゲスト向けHTMLの1層（ワークスペースは pageId なし） */
final case class GuestHtmlLayer(pageId: Option[UUID],
                                depth: Option[Int],
                                title: Option[String],
                                top: Option[String],
                                bottom: Option[String],
                                inherit: Boolean)

/** ワークスペース・ページの見た目（カスタム CSS・ゲスト向け HTML）。 */
trait AppearanceStore extends TxStore {

  // ---------------------------------------------------------------- カスタムCSS

  def workspaceCss(id: UUID): IO[Option[String]] =
    tx(sql"select custom_css from workspace where id = $id".query[Option[String]].option.map(_.flatten))

  def setWorkspaceCss(id: UUID, css: Option[String]): IO[Boolean] =
    tx(sql"update workspace set custom_css = $css where id = $id and deleted_at is null".update.run.map(_ > 0))

  def pageCss(id: UUID): IO[Option[(Option[String], Boolean)]] =
    tx(sql"select custom_css, css_inherit from page where id = $id and deleted_at is null".query[(
      Option[String],
      Boolean
    )].option)

  def setPageCss(id: UUID, css: Option[String], inherit: Boolean): IO[Boolean] =
    tx(sql"update page set custom_css = $css, css_inherit = $inherit where id = $id and deleted_at is null".update.run.map(
      _ > 0
    ))

  /** 適用するCSSを重ねる順に返す: ワークスペース → 子にも適用する祖先（根から） → そのページ。空のものは除く。 */
  def cssLayers(pageId: UUID): IO[List[CssLayer]] = tx {
    for {
      chain <- sql"""with recursive c as (
                       select id, parent_id, workspace_id, title, custom_css, css_inherit, 0 as d from page where id = $pageId and deleted_at is null
                       union all
                       select p.id, p.parent_id, p.workspace_id, p.title, p.custom_css, p.css_inherit, c.d + 1 from page p join c on p.id = c.parent_id
                     ) select id, workspace_id, title, custom_css, css_inherit, d from c order by d desc"""
        .query[(UUID, UUID, String, Option[String], Boolean, Int)].to[List]
      wsCss <- chain.headOption.fold(none[String].pure[ConnectionIO])((_, ws, _, _, _, _) =>
        sql"select custom_css from workspace where id = $ws".query[Option[String]].unique
      )
    } yield {
      val pages = chain.collect {
        case (id, _, title, Some(css), inh, d) if css.trim.nonEmpty && (d == 0 || inh) =>
          CssLayer(Some(id), Some(d), Some(title), css, inh)
      }
      wsCss.filter(_.trim.nonEmpty).map(c => CssLayer(None, None, None, c, true)).toList ++ pages
    }
  }

  // ---------------------------------------------------------------- ゲスト向けHTML

  def workspaceGuestHtml(id: UUID): IO[Option[(Option[String], Option[String])]] =
    tx(sql"select guest_top_html, guest_bottom_html from workspace where id = $id and deleted_at is null".query[(
      Option[String],
      Option[String]
    )].option)

  def setWorkspaceGuestHtml(id: UUID, top: Option[String], bottom: Option[String]): IO[Boolean] =
    tx(
      sql"update workspace set guest_top_html = $top, guest_bottom_html = $bottom where id = $id and deleted_at is null".update.run.map(
        _ > 0
      )
    )

  def pageGuestHtml(id: UUID): IO[Option[(Option[String], Option[String], Boolean)]] =
    tx(sql"select guest_top_html, guest_bottom_html, guest_html_inherit from page where id = $id and deleted_at is null"
      .query[(Option[String], Option[String], Boolean)].option)

  def setPageGuestHtml(id: UUID, top: Option[String], bottom: Option[String], inherit: Boolean): IO[Boolean] =
    tx(sql"""update page set guest_top_html = $top, guest_bottom_html = $bottom, guest_html_inherit = $inherit
            where id = $id and deleted_at is null""".update.run.map(_ > 0))

  /** 外側から内側の順（ワークスペース → 子にも入れる祖先（根から） → そのページ）。中身のないものは除く。 */
  def guestHtmlLayers(pageId: UUID): IO[List[GuestHtmlLayer]] = tx {
    for {
      chain <-
        sql"""with recursive c as (
                       select id, parent_id, workspace_id, title, guest_top_html, guest_bottom_html, guest_html_inherit, 0 as d
                       from page where id = $pageId and deleted_at is null
                       union all
                       select p.id, p.parent_id, p.workspace_id, p.title, p.guest_top_html, p.guest_bottom_html, p.guest_html_inherit, c.d + 1
                       from page p join c on p.id = c.parent_id
                     ) select id, workspace_id, title, guest_top_html, guest_bottom_html, guest_html_inherit, d from c order by d desc"""
          .query[(UUID, UUID, String, Option[String], Option[String], Boolean, Int)].to[List]
      ws <- chain.headOption.fold(none[(Option[String], Option[String])].pure[ConnectionIO])(r =>
        sql"select guest_top_html, guest_bottom_html from workspace where id = ${r._2}".query[(
          Option[String],
          Option[String]
        )].option
      )
    } yield {
      val ne = (o: Option[String]) => o.filter(_.trim.nonEmpty)
      val pages = chain.collect {
        case (id, _, title, t, b, inh, d) if (ne(t).isDefined || ne(b).isDefined) && (d == 0 || inh) =>
          GuestHtmlLayer(Some(id), Some(d), Some(title), ne(t), ne(b), inh)
      }
      ws.flatMap((t, b) =>
        Option.when(ne(t).isDefined || ne(b).isDefined)(GuestHtmlLayer(None, None, None, ne(t), ne(b), true))
      ).toList ++ pages
    }
  }
}
