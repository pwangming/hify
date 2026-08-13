-- V28：应用对外 API 地基（spec docs/superpowers/specs/2026-08-13-external-api-design.md §4.3）。
-- 落地 api-standards.md 路由三族的第三族 /v1/apps/{appKey}/**，本轮只服务 workflow 触发。
-- 跨模块 app_id / creator_id 只存 id 不建外键（data-model.md §3 条1）。

-- ① app 的公开随机标识。gen_random_uuid() 是 PostgreSQL 13+ 内建函数，不需要 pgcrypto
--    （V1__init_extensions.sql 只启用了 vector），去掉横线得 32 位十六进制、122 位熵。
--
--    ⚠️ 值由 DB default 生成，不在 Java 里生成——这是刻意的：它是「每行都必须有」的不变量，
--    不是业务决策。放 default 意味着任何插入路径（service、测试直插、手工 SQL、将来的新代码）
--    都不可能产出没有标识的行；放在 Java 里则每个插入点都得记得写，漏一个就是 NOT NULL 违约。
alter table app add column app_key text default replace(gen_random_uuid()::text, '-', '');
update app set app_key = replace(gen_random_uuid()::text, '-', '') where app_key is null;
alter table app alter column app_key set not null;

-- ⚠️ 这个唯一索引刻意不带 where deleted = false，与本项目其它唯一索引（如 app_name_uq）的
--    习惯相反，别"顺手修正"：app_key 必须全局唯一、含软删行。否则删掉重建的应用有概率
--    撞上旧 key，让还在用旧 key 的第三方系统静默打到一个完全不同的应用上。
create unique index app_app_key_uq on app (app_key);
comment on column app.app_key is
    '应用公开随机标识（32位十六进制），出现在对外 API 路径 /v1/apps/{appKey}/**；它不是密钥，可入日志';

-- ② 应用对外 API Key（data-model.md §1 早已登记本表，本轮补实现）。
--    token 明文不落库：只存 SHA-256 hex（token_hash）与前 12 字符（token_prefix，供 UI 列表展示）。
--    刻意不用 BCrypt：token 是 32 字节 SecureRandom（256 位熵），字典/彩虹表在数学上不可能，
--    而对外 API 每个请求都要验一次，BCrypt 的 ~100ms 是纯延迟税（spec 决策 3）。
create table app_api_key (
    id           bigint      generated always as identity primary key,
    app_id       bigint      not null,
    name         text        not null check (char_length(name) <= 50),
    token_hash   text        not null,
    token_prefix text        not null,
    creator_id   bigint      not null,
    deleted      boolean     not null default false,
    create_time  timestamptz not null default now(),
    update_time  timestamptz not null default now()
);
comment on table app_api_key is
    '应用对外 API Key（app 模块）：token 明文不落库只存 SHA-256；creator_id 为身份主体，配额与用量记在他名下';

-- 校验路径：SHA-256(明文) → 本索引 → O(1) 命中。带 where deleted 让软删的 key 释放哈希占用。
create unique index app_api_key_hash_uq on app_api_key (token_hash) where deleted = false;
create index app_api_key_app_idx on app_api_key (app_id) where deleted = false;

-- ③ 运行实例的对外标识。api-standards.md §4：对外 API 只出现随机标识，禁止暴露自增主键
--    （database-standards.md §1.3，防枚举遍历）。
-- 同 ①：值由 DB default 生成，不依赖任何 Java 插入点记得写。
alter table workflow_run add column external_id text default replace(gen_random_uuid()::text, '-', '');
update workflow_run set external_id = replace(gen_random_uuid()::text, '-', '') where external_id is null;
alter table workflow_run alter column external_id set not null;
create unique index workflow_run_external_id_uq on workflow_run (external_id);
comment on column workflow_run.external_id is
    '运行实例对外随机标识（32位十六进制），对外 API 只回传它，自增 id 不出模块';
