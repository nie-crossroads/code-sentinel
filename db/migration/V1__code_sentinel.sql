-- PostgreSQL 18 · 首次部署。由管理员在专用空库 code_sentinel 内按事务执行。
BEGIN;
SET LOCAL ROLE code_sentinel_owner;
CREATE SCHEMA sentinel AUTHORIZATION code_sentinel_owner;
SET LOCAL search_path = sentinel, pg_catalog;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA sentinel TO code_sentinel_app;

CREATE TABLE app_user (
    id bigint generated always as identity primary key,
    login text not null unique,
    display_name text not null,
    enabled boolean not null default true,
    created_at timestamptz not null default now()
);
COMMENT ON TABLE app_user IS '平台用户';
COMMENT ON COLUMN app_user.id IS '用户主键';
COMMENT ON COLUMN app_user.login IS '用户登录标识';
COMMENT ON COLUMN app_user.display_name IS '用户显示名称';
COMMENT ON COLUMN app_user.enabled IS '是否允许登录';
COMMENT ON COLUMN app_user.created_at IS '记录创建时间';

CREATE TABLE team (
    id bigint generated always as identity primary key,
    name text not null unique,
    created_at timestamptz not null default now()
);
COMMENT ON TABLE team IS '团队';
COMMENT ON COLUMN team.id IS '团队主键';
COMMENT ON COLUMN team.name IS '团队名称';
COMMENT ON COLUMN team.created_at IS '记录创建时间';

CREATE TABLE team_member (
    team_id bigint not null references team,
    user_id bigint not null references app_user,
    role text not null check(role in ('owner','maintainer','viewer')),
    created_at timestamptz not null default now(),
    primary key(team_id,user_id)
);
COMMENT ON TABLE team_member IS '用户与团队的成员关系';
COMMENT ON COLUMN team_member.team_id IS '所属团队';
COMMENT ON COLUMN team_member.user_id IS '成员用户';
COMMENT ON COLUMN team_member.role IS '团队角色，所有者、维护者或只读成员';
COMMENT ON COLUMN team_member.created_at IS '记录创建时间';

CREATE TABLE repository (
    id bigint generated always as identity primary key,
    team_id bigint not null references team,
    provider text not null check(provider in ('local','github','gitlab','other')),
    repo_key text not null,
    default_branch text,
    created_at timestamptz not null default now(),
    unique(team_id,provider,repo_key),
    unique(team_id,id)
);
COMMENT ON TABLE repository IS '被审查的代码仓库';
COMMENT ON COLUMN repository.id IS '仓库主键';
COMMENT ON COLUMN repository.team_id IS '所属团队';
COMMENT ON COLUMN repository.provider IS '代码托管平台';
COMMENT ON COLUMN repository.repo_key IS '仓库标识，禁止包含访问凭据';
COMMENT ON COLUMN repository.default_branch IS '默认分支';
COMMENT ON COLUMN repository.created_at IS '记录创建时间';

CREATE TABLE rule_set (
    id bigint generated always as identity primary key,
    team_id bigint not null references team,
    name text not null,
    revision integer not null check(revision>0),
    rules jsonb not null,
    created_at timestamptz not null default now(),
    unique(team_id,name,revision),
    unique(team_id,id)
);
COMMENT ON TABLE rule_set IS '团队审查规则版本';
COMMENT ON COLUMN rule_set.id IS '规则集版本主键';
COMMENT ON COLUMN rule_set.team_id IS '所属团队';
COMMENT ON COLUMN rule_set.name IS '规则集名称';
COMMENT ON COLUMN rule_set.revision IS '规则版本号，变更时新增版本';
COMMENT ON COLUMN rule_set.rules IS '规则编号、启用状态和适用范围';
COMMENT ON COLUMN rule_set.created_at IS '记录创建时间';

CREATE TABLE model_profile (
    id bigint generated always as identity primary key,
    team_id bigint not null references team,
    name text not null,
    provider text not null,
    model_name text not null,
    credential_ref text,
    created_at timestamptz not null default now(),
    unique(team_id,name),
    unique(team_id,id)
);
COMMENT ON TABLE model_profile IS '团队模型配置';
COMMENT ON COLUMN model_profile.id IS '模型配置主键';
COMMENT ON COLUMN model_profile.team_id IS '所属团队';
COMMENT ON COLUMN model_profile.name IS '配置名称';
COMMENT ON COLUMN model_profile.provider IS '模型提供方';
COMMENT ON COLUMN model_profile.model_name IS '模型标识';
COMMENT ON COLUMN model_profile.credential_ref IS '密钥管理系统中的引用名，禁止保存密钥明文';
COMMENT ON COLUMN model_profile.created_at IS '记录创建时间';

CREATE TABLE review_run (
    id bigint generated always as identity primary key,
    run_id uuid not null unique default gen_random_uuid(),
    team_id bigint not null references team,
    repository_id bigint not null,
    rule_set_id bigint,
    model_profile_id bigint,
    event_key text,
    scope text not null check(scope in ('staged','workspace','commit','range','scan','pr','mr')),
    branch text,
    base_sha text,
    head_sha text,
    snapshot_id text,
    status text not null default 'queued' check(status in ('queued','running','complete','partial','failed','empty','cancelled')),
    started_at timestamptz,
    finished_at timestamptz,
    error_message text,
    created_at timestamptz not null default now(),
    foreign key(team_id,repository_id) references repository(team_id,id),
    foreign key(team_id,rule_set_id) references rule_set(team_id,id),
    foreign key(team_id,model_profile_id) references model_profile(team_id,id),
    unique(repository_id,event_key),
    check(finished_at >= started_at)
);
COMMENT ON TABLE review_run IS '一次审查任务及目标版本';
COMMENT ON COLUMN review_run.id IS '任务主键';
COMMENT ON COLUMN review_run.run_id IS '对外运行标识';
COMMENT ON COLUMN review_run.team_id IS '所属团队';
COMMENT ON COLUMN review_run.repository_id IS '目标仓库';
COMMENT ON COLUMN review_run.rule_set_id IS '实际使用的规则集版本';
COMMENT ON COLUMN review_run.model_profile_id IS '本次模型配置';
COMMENT ON COLUMN review_run.event_key IS '流水线事件去重标识，本地任务可为空';
COMMENT ON COLUMN review_run.scope IS '审查范围';
COMMENT ON COLUMN review_run.branch IS '目标分支';
COMMENT ON COLUMN review_run.base_sha IS '比较基准提交';
COMMENT ON COLUMN review_run.head_sha IS '目标提交';
COMMENT ON COLUMN review_run.snapshot_id IS '本次只读快照标识';
COMMENT ON COLUMN review_run.status IS '排队、运行、完成、部分完成、失败、空变更或取消';
COMMENT ON COLUMN review_run.started_at IS '实际开始时间';
COMMENT ON COLUMN review_run.finished_at IS '结束时间';
COMMENT ON COLUMN review_run.error_message IS '脱敏后的异常说明';
COMMENT ON COLUMN review_run.created_at IS '记录创建时间';

CREATE TABLE review_file (
    id bigint generated always as identity primary key,
    run_id bigint not null references review_run,
    path text not null,
    old_path text,
    group_key text,
    status text not null check(status in ('pending','reviewed','skipped','failed')),
    reason text,
    created_at timestamptz not null default now(),
    unique(run_id,path),
    unique(run_id,id)
);
COMMENT ON TABLE review_file IS '单次审查中的目标文件及覆盖状态';
COMMENT ON COLUMN review_file.id IS '文件记录主键';
COMMENT ON COLUMN review_file.run_id IS '关联审查任务主键';
COMMENT ON COLUMN review_file.path IS '仓库相对路径，删除文件使用旧路径';
COMMENT ON COLUMN review_file.old_path IS '重命名前的路径';
COMMENT ON COLUMN review_file.group_key IS '审查文件组标识';
COMMENT ON COLUMN review_file.status IS '待处理、已审查、已排除或失败';
COMMENT ON COLUMN review_file.reason IS '排除、降级或失败原因';
COMMENT ON COLUMN review_file.created_at IS '记录创建时间';

CREATE TABLE finding (
    id bigint generated always as identity primary key,
    run_id bigint not null references review_run,
    file_id bigint not null,
    fingerprint text not null,
    rule_code text not null,
    severity text not null check(severity in ('high','medium','low')),
    title text not null,
    side text check(side in ('old','new')),
    line_start integer check(line_start>0),
    line_end integer,
    impact text not null,
    advice text not null,
    verification text,
    evidence jsonb,
    created_at timestamptz not null default now(),
    foreign key(run_id,file_id) references review_file(run_id,id),
    unique(run_id,fingerprint),
    check(line_end is null or (line_start is not null and line_end>=line_start)),
    check((line_start is null)=(side is null))
);
COMMENT ON TABLE finding IS '已复核的审查问题';
COMMENT ON COLUMN finding.id IS '问题主键';
COMMENT ON COLUMN finding.run_id IS '关联审查任务主键';
COMMENT ON COLUMN finding.file_id IS '目标文件记录';
COMMENT ON COLUMN finding.fingerprint IS '规则、位置上下文与根因生成的问题指纹';
COMMENT ON COLUMN finding.rule_code IS '规则编号';
COMMENT ON COLUMN finding.severity IS '风险等级，高、中、低';
COMMENT ON COLUMN finding.title IS '问题标题';
COMMENT ON COLUMN finding.side IS '变更旧侧或新侧';
COMMENT ON COLUMN finding.line_start IS '起始行号，文件级问题为空';
COMMENT ON COLUMN finding.line_end IS '结束行号，单行时可为空';
COMMENT ON COLUMN finding.impact IS '触发条件和影响';
COMMENT ON COLUMN finding.advice IS '只读修复建议';
COMMENT ON COLUMN finding.verification IS '建议的验证步骤';
COMMENT ON COLUMN finding.evidence IS '脱敏的代码证据和来源';
COMMENT ON COLUMN finding.created_at IS '记录创建时间';

CREATE TABLE review_report (
    run_id bigint primary key references review_run,
    schema_version text not null,
    recommendation text not null check(recommendation in ('hold','review','clear','incomplete','none')),
    payload jsonb not null,
    artifact_ref text,
    created_at timestamptz not null default now()
);
COMMENT ON TABLE review_report IS '单次运行的最终结构化报告';
COMMENT ON COLUMN review_report.run_id IS '审查任务主键，每次运行仅一份最终报告';
COMMENT ON COLUMN review_report.schema_version IS '报告数据协议版本';
COMMENT ON COLUMN review_report.recommendation IS '暂缓、建议复核、无发现、未完成或空变更';
COMMENT ON COLUMN review_report.payload IS '脱敏后的完整报告，含覆盖数和风险统计';
COMMENT ON COLUMN review_report.artifact_ref IS 'HTML 等制品的存储标识';
COMMENT ON COLUMN review_report.created_at IS '记录创建时间';

CREATE TABLE model_usage (
    id bigint generated always as identity primary key,
    run_id bigint not null references review_run,
    stage text not null,
    model_name text not null,
    input_tokens bigint check(input_tokens>=0),
    output_tokens bigint check(output_tokens>=0),
    duration_ms bigint check(duration_ms>=0),
    succeeded boolean not null,
    created_at timestamptz not null default now()
);
COMMENT ON TABLE model_usage IS '每次模型调用的耗时与用量';
COMMENT ON COLUMN model_usage.id IS '调用记录主键';
COMMENT ON COLUMN model_usage.run_id IS '关联审查任务主键';
COMMENT ON COLUMN model_usage.stage IS '分组、规划、主审、复核等调用阶段';
COMMENT ON COLUMN model_usage.model_name IS '实际使用的模型版本';
COMMENT ON COLUMN model_usage.input_tokens IS '输入 Token 数，未知时为空';
COMMENT ON COLUMN model_usage.output_tokens IS '输出 Token 数，未知时为空';
COMMENT ON COLUMN model_usage.duration_ms IS '耗时毫秒数';
COMMENT ON COLUMN model_usage.succeeded IS '调用是否成功';
COMMENT ON COLUMN model_usage.created_at IS '记录创建时间';

CREATE TABLE finding_feedback (
    id bigint generated always as identity primary key,
    finding_id bigint not null references finding,
    user_id bigint not null references app_user,
    decision text not null check(decision in ('confirmed','false_positive','ignored','resolved')),
    note text,
    created_at timestamptz not null default now()
);
COMMENT ON TABLE finding_feedback IS '成员对问题的人工反馈';
COMMENT ON COLUMN finding_feedback.id IS '反馈主键';
COMMENT ON COLUMN finding_feedback.finding_id IS '关联问题';
COMMENT ON COLUMN finding_feedback.user_id IS '反馈人';
COMMENT ON COLUMN finding_feedback.decision IS '确认、误报、忽略或已处理';
COMMENT ON COLUMN finding_feedback.note IS '处理说明';
COMMENT ON COLUMN finding_feedback.created_at IS '记录创建时间';

CREATE TABLE publication (
    id bigint generated always as identity primary key,
    run_id bigint not null references review_run,
    request_key text not null,
    comment_key text not null,
    remote_id text,
    status text not null check(status in ('pending','published','failed','stale')),
    last_error text,
    created_at timestamptz not null default now(),
    unique(run_id,request_key,comment_key)
);
COMMENT ON TABLE publication IS '审查摘要或行评论的发布跟踪';
COMMENT ON COLUMN publication.id IS '发布记录主键';
COMMENT ON COLUMN publication.run_id IS '关联审查任务主键';
COMMENT ON COLUMN publication.request_key IS '目标 PR 或 MR 编号';
COMMENT ON COLUMN publication.comment_key IS '摘要固定标识或问题指纹';
COMMENT ON COLUMN publication.remote_id IS '平台返回的评论标识';
COMMENT ON COLUMN publication.status IS '等待、已发布、失败或版本过期';
COMMENT ON COLUMN publication.last_error IS '最后一次发布失败的脱敏错误';
COMMENT ON COLUMN publication.created_at IS '记录创建时间';

CREATE INDEX ix_run_history ON review_run(repository_id, created_at DESC);
CREATE INDEX ix_run_status ON review_run(status, created_at);
CREATE INDEX ix_file_status ON review_file(run_id, status);
CREATE INDEX ix_finding_severity ON finding(run_id, severity);
CREATE INDEX ix_feedback ON finding_feedback(finding_id, created_at);
CREATE INDEX ix_usage ON model_usage(run_id, stage);
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA sentinel TO code_sentinel_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA sentinel TO code_sentinel_app;
COMMIT;
