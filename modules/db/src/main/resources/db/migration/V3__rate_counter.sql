-- 全ノードで共有する回数（sbirds.db.SharedCounter. フォームの回答・受信の Webhook・公開リンクのパスワードの試行）.
-- ノードのメモリで数えると、複数台の構成で上限がノードの数だけ増えるため
create table rate_counter (
  key        text primary key,
  window_end timestamptz not null,
  n          int not null
);
create index rate_counter_window_end_idx on rate_counter (window_end);
