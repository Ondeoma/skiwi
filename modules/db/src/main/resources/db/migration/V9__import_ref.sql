-- 外から取り込んだもの（Confluence のページ・コメントなど）の元の ID（ref）と、skiwi のページ・コメントの対応。
-- 同じ ref で取り込み直すと、作り直さずに上書きする（ImportRoutes）。
--   markdown   … page: 取り込んだ本文（あとから取り込んだページへのリンクを、解決し直すのに使う）
--   unresolved … page: 本文の中で解決できなかった参照（page:ref・attachment:名前）
create table import_ref (
  workspace_id uuid not null references workspace(id) on delete cascade,
  kind         text not null check (kind in ('page', 'comment')),
  ref          text not null,
  target_id    uuid not null,
  markdown     text,
  unresolved   text[] not null default '{}',
  updated_at   timestamptz not null default now(),
  primary key (workspace_id, kind, ref)
);
create index import_ref_unresolved_idx on import_ref(workspace_id) where kind = 'page' and cardinality(unresolved) > 0;
