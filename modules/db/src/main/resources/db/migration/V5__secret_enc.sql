-- 平文で持っていた秘密の値を、暗号化した列（*_enc. APP_SECRET の鍵. 起動のときにコードで移す）と、値で引くためのハッシュ（*_hash）に移す.
-- 平文の列は、移し終えたことを確かめられる次の版で消す（今回は残して、移したら null にする）.

-- Webhook: 署名の秘密と、Slack・Teams の URL（URL そのものが鍵）
alter table webhook
  add column secret_enc text,
  add column url_enc text,
  alter column secret drop not null,
  alter column url drop not null;

-- 公開リンク・フォームの値: 引くためのハッシュ（sha256 の 16 進）と、表示し直すための暗号文
alter table page_share
  add column token_hash text,
  add column token_enc text,
  alter column token drop not null;
create unique index page_share_token_hash on page_share (token_hash);

alter table db_form
  add column token_hash text,
  add column token_enc text,
  alter column token drop not null;
create unique index db_form_token_hash on db_form (token_hash);
