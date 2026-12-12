-- IdP（sruru）で使えなくなった利用者の印（SCIM・管理者が付ける disabled とは別. IdP で戻すと外す）
alter table app_user add column idp_revoked_at timestamptz, add column idp_revoked_reason text;
