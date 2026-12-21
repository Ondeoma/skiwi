# 取り込みの API（Confluence などからの移行）

スクリプトから 1 ページずつ流し込むための API。同じ `ref`（元のページの ID）で何度呼んでも、作り直さずに上書きする。
元の作成者・日時を残せるので、**管理者**（ADMIN_GROUPS のグループにいる人）の、書き込みできる（write）API トークン（`Authorization: Bearer <トークン>`）で呼ぶ。
エージェント専用アカウントのトークンでは使えない。ワークスペースの権限は、トークンの持ち主のものを見る（取り込み先のワークスペースを編集できること）。
通知・Webhook・自動化ルールは動かさない。

## 流れ

1. ワークスペースを作る: `POST /api/workspaces` `{"name": "…"}`（返り値の `id`）
2. ページを親から順に取り込む: `PUT /api/workspaces/{ws}/import/pages`（下記）
3. 添付を上げる: `GET /api/workspaces/{ws}/import/pages/{ref}` で今ある添付を見て、ない分だけ
   `POST /api/workspaces/{ws}/import/pages/{ref}/attachments`（multipart、パート名 `file`）で上げる。
   閲覧制限（`restrict`）を付けたページにも、制限によらず上げられる（トークンの持ち主が制限に入っていなくてよい）
4. 添付を本文に埋め込むなら、本文つきでもう一度 2 を呼ぶ（本文の中の `attachment:名前` は、その時点の添付で解決する）
5. 全部終わったら `POST /api/workspaces/{ws}/import/relink` で、あとから取り込んだページ・添付への参照を解決し直す

## PUT /api/workspaces/{ws}/import/pages

```json
{
  "ref": "123456",
  "title": "ページの題名",
  "parentRef": "123000",
  "icon": "📘",
  "markdown": "# 見出し\n本文…",
  "labels": ["設計", "移行"],
  "author": "山田 太郎 <yamada@example.com>",
  "editor": "suzuki@example.com",
  "createdAt": "2020-01-02T03:04:05Z",
  "updatedAt": "2023-04-05T06:07:08Z",
  "createPeople": true,
  "restrict": { "view": ["yamada@example.com", "設計チーム"], "edit": [] },
  "comments": [
    { "ref": "c1", "body": "コメント", "author": "yamada@example.com", "at": "2021-01-01T00:00:00Z" },
    { "ref": "c2", "body": "返信", "author": "退職した 人", "replyTo": "c1", "resolved": true }
  ]
}
```

- `ref`・`title` だけが必須。省いた項目は変えない（新しく作るときは既定のまま）。
- `parentRef`: 親のページの `ref`。親を先に取り込む（まだなら 409 `SKIWI-2026`）。省けばワークスペースの直下。
  新しく作るページは親の末尾に足すので、元の並び順に取り込めば同じ順に並ぶ。親を変えると、そのページを新しい親の末尾に動かす。
- `markdown`: 本文（2 MB まで）。毎回、本文をすべて置き換える。前にあった本文は、版の履歴に「取り込み直す前」として残る。
- `labels`: ラベル（置き換える）。
- 人（`author`・`editor`・コメントの `author`・`restrict`）: メール、ユーザー名、名前、または `名前 <メール>`。
  探す順: skiwi の利用者 → sruru の利用者（skiwi にまだログインしたことのない人も。見つかれば skiwi に登録する）→ 前の取り込みで作った名前だけの人。
  sruru では、メールか名前がちょうど同じ人が 1 人だけ、なければ候補が 1 人だけのときに、その人にする。
  - 見つからない人は、`createPeople: true` ならログインできない利用者として作る（同じ人は 2 回目から同じ利用者）。
  - `false` なら呼び出した人にして、`warnings` に書く。コメントは本文の頭に「（元の投稿者: 名前）」を付ける。
- `createdAt`・`updatedAt`: ISO 8601。`updatedAt` を省くと `createdAt` を使う。
- `restrict`: 閲覧・編集できる人とグループ（グループは名前か IdP のグループ名）。ページの権限は上から引き継がず、これだけにする。
  `{"view": [], "edit": []}` なら制限を外す。
- `comments`: まだ取り込んでいない `ref` のものだけ、並べた順に足す。`replyTo` は返信先の `ref`（先に並べる）。

返り値:

```json
{ "pageId": "…", "created": true, "comments": 2, "unresolved": ["page:123999"], "warnings": [] }
```

`unresolved` は本文の中で解決できなかった参照。

## 名前だけの人をまとめる

- `GET /api/import/people`: 取り込みで作った名前だけの人の一覧（`[{id, name, email}]`）。
- `POST /api/import/people/merge` `{"from": "名前・メール・ID", "to": "メール・ユーザー名・名前"}`:
  名前だけの人（from）のページの作成者・持ち主、本文の版、コメントの投稿者・解決者を、本物の利用者（to. sruru にいる人も）に付け替える。
  返り値: `{fromId, fromName, toId, toName, rows}`。名前だけの人は残る（ログインできず、共有の候補にも出ない）。

## 本文の書き方

Markdown（見出し・段落・箇条書き・番号付き・ToDo・引用・表・区切り線・コード（```言語）・mermaid・
太字・斜体・取り消し線・行内コード・リンク・`<u>`・`<mark>`）に、次を足したもの。

| 書き方 | 結果 |
|---|---|
| `[文字](page:ref)`・`[文字](page:ref#見出し)` | 取り込んだページへのリンク。まだなければ文字だけにして、あとで relink で張る |
| `![説明](attachment:ファイル名)` | そのページの添付の画像（1 行に画像だけを書く） |
| `[文字](attachment:ファイル名)` | そのページの添付へのリンク |
| `[[file:ファイル名]]` | 添付のファイルのブロック |
| `[[toc]]`・`[[toc 2]]` | 目次（数字は見出しの深さ。既定 3） |
| `[[children]]`・`[[children 2]]` | 子ページの一覧（数字は何階層下まで出すか。既定 1、最大 3。Confluence の children マクロの移し先） |
| `:::info 題名` 〜 `:::` | 情報パネル（`info`・`note`・`tip`・`success`・`warning`・`error`。題名は省ける） |
| `:::panel 色 アイコン` 〜 `:::` | 色（gray・brown・orange・yellow・green・blue・purple・pink・red）とアイコンを選んだパネル |
| `:::details 題名` 〜 `:::` | 開閉ブロック（`:::expand` も） |
| `:::chart 種類 題名` 〜 `:::` | グラフ（下記） |
| `[[table:名前]]` | 次の表に名前を付ける（グラフの `table:` で指す） |

- `ref`・ファイル名は URL エンコードしてよい（空白や括弧を含むとき）。ファイル名は大文字・小文字を問わずに探し、同じ名前なら新しい添付を使う。
- `:::` のブロックは入れ子にできる。コードブロックの中は変えない。
- 表のセルの結合、表の中の画像やブロックは使えない。

### グラフ

```
:::chart pie 売上の内訳
values: 2, 3
legend: auto
colors: #4C78A8, #F58518, #54A24B

| 店 | 4月 | 5月 |
|---|---|---|
| 本店 | 120 | 130 |
:::
```

- 1 行目: 種類（`pie`・`donut`・`bar`・`line`・`area`。省けば `pie`）と題名。
- 続く `名前: 値` の行が設定（空行か、ほかの行で終わる）。列は左から 1, 2, … と数える。

| 設定 | 意味（既定） |
|---|---|
| `table` | データの表の名前（`[[table:名前]]` を付けた表） |
| `height` | 高さ px（350） |
| `label` | ラベルの列（1） |
| `values` | 値の列。「,」区切り（2） |
| `legend` | 凡例 `auto`・`top`・`bottom`・`left`・`right`・`none`（auto） |
| `orientation` | 棒の向き `vertical`・`horizontal`（vertical） |
| `xLabel`・`yLabel` | 軸の名前 |
| `smooth`・`points`・`aggregate`・`stacked` | なめらかな線（false）・点（true）・同じラベルを足し合わせる（false）・積み上げ（false） |
| `colors`・`seriesColors` | 円の切れ目ごとの色・系列ごとの色（`#rrggbb` を「,」区切り） |

- データの表: 中に表を書けば、その表を本文に置いてデータにする。中に表がなければ `table:` の表、それもなければグラフより前で一番近い表。
- 表の 1 行目が数でなければ見出しとして扱い、系列の名前にする。数は「1,234」「¥1,234」「12.5%」も読む。
- 円グラフで値の列が複数なら、系列ごとに円を並べる。
- グラフは表を指しているので、画面で表を直すとグラフもすぐに変わる。

## GET /api/workspaces/{ws}/import/pages/{ref}

```json
{ "pageId": "…", "unresolved": [], "attachments": [{ "id": "…", "url": "/api/attachments/…", "filename": "図.png", "contentType": "image/png", "size": 1234, "sha256": "…" }] }
```

取り込んでいなければ 404 `SKIWI-2027`。`sha256` と比べれば、同じファイルを上げ直さずに済む。

## POST /api/workspaces/{ws}/import/pages/{ref}/attachments

multipart のパート名 `file`（1 ファイル）。返り値（201）:

```json
{ "id": "…", "url": "/api/attachments/…", "filename": "図.png", "contentType": "image/png", "size": 1234, "sha256": "…" }
```

取り込んでいない `ref` なら 404 `SKIWI-2027`。大きさの上限は、ふつうの添付と同じ（1 ファイル・ワークスペースの合計）。

## POST /api/workspaces/{ws}/import/relink

本文に解決できない参照が残っているページを、取り込んだときの本文から作り直す。返り値: `{"pages": 書き直した数, "unresolved": {"ref": ["page:…"]}}`。

## 注意

- 取り込んだページをゴミ箱に入れると、その `ref` は取り込んでいないものとして扱う（次の PUT で新しく作る）。
- 版の履歴は移さない（最新の本文だけ）。
- 添付の上限（1 ファイル・ワークスペースの合計）は、サーバーの設定による。
