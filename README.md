# 码哨 CodeSentinel

码哨是面向 Java / Spring 项目的只读代码审查 Agent。开发者可以在提交前检查即将提交的代码，团队可以在 PR / MR 中查看同一套审查结果。代码升级、漏洞修复和自动改写源码由其他项目承担。

**当前进度**　P0.5 本地版支持离线预览、静态取证、审查报告、历史查询和风险阈值。显式授权后才调用云端模型。Q01 v15 同集复验中，Java 上下文组在 40 个三文件合成样本上逐轮通过原门槛及两项新增指标。三轮合计命中 54/60，误报 2 条，错位 0 条，复核一致 59/59，金额算例正确 12/12。仍需人工复核 SQL 匹配、共享事务回滚、测试断言和并发计数，尚未验证真实业务项目。

本轮审查可靠性优化以 v15 收尾。[基础回归样本](evaluation/README.md)随仓库提供。新增评测集、独立运行器、评分脚本及交接材料暂留本机，目录说明见本机 `evaluation/docs/README.md`，剩余风险见 `evaluation/docs/Q01-handoff.md`。

全量工作区审查支持 `review --full`、断点续扫和批量复核。运行时加载 [prompts/pro/](sentinel-agent/src/main/resources/prompts/pro/) 下的六个提示模板。报告中的 `promptVersion` 分别为增量 `v15` 和全量 `v18-full`，Java 证据规则为 `v16`。上面的 Q01 成绩仅适用于当时的增量评测。v1–v14 提示原文移至本机 `evaluation/archive/prompts/`，不随产品发布。

Windows 11 x64 用户可直接按[安装与排障指南](packaging/README.md)使用便携包。源码构建通过后，在项目根目录用 PowerShell 7 执行 `& .\packaging\New-Distribution.ps1`，在 `packaging/target/` 获取 ZIP 和 SHA-256 校验文件。发行包只包含启动器、可执行 JAR、安装说明、协议、许可证和校验清单。

| 项目标识 | 约定 |
| --- | --- |
| 代码仓库名 | `code-sentinel` |
| Java 根包 | `io.github.codesentinel` |
| Maven 坐标 | `io.github.niecrossroads:code-sentinel:0.1.0-SNAPSHOT` |
| 命令 | `codesentinel` |
| 项目配置 | 仓库根目录的 `codesentinel.yml` |
| 本机配置 | 码哨工程根目录的 `codesentinel.local.yml`，Git 已忽略 |
| 本地输出 | `.codesentinel/`，建议在接入项目中忽略该目录 |

## 构建与试用

准备 JDK 25 和支持 `git cat-file --batch-command` 的 Git。首次构建需要下载 Maven 依赖，无需模型密钥、数据库或 Docker。本机在项目根目录运行以下命令，启动脚本使用 `PATH` 中的 Java 25。

```powershell
.\mvn-local.cmd -v
.\mvn-local.cmd clean verify
.\codesentinel.cmd --help
.\codesentinel.cmd --version
.\codesentinel.cmd review --help
```

其他环境可用 Maven Wrapper 构建，Windows 使用 `.\mvnw.cmd clean verify`，Linux / macOS 使用 `sh ./mvnw clean verify`。构建后也可直接运行 `java -jar sentinel-cli/target/codesentinel.jar --help`。

`verify` 在临时 Git 仓库中构造测试基线，检查 SHA-1 和 SHA-256 对象、部分暂存、冲突、删除、重命名与只读性，并运行打包后的 JAR。未安装本机扩展样本时，仅依赖这些样本的 19 项多文件回归测试标为跳过。基础测试照常执行。可以手动复测下面两条命令，预期均在标准错误流提示原因并返回 2。

```powershell
.\codesentinel.cmd review --staged --base main
.\codesentinel.cmd review --format xml
```

## 预览本次变更

构建后，在项目根目录保存启动脚本的绝对路径。进入要检查的 Git 仓库后，在同一 PowerShell 会话中调用它。JSON 清单可以保存到被审仓库外。

```powershell
$cli = (Resolve-Path .\codesentinel.cmd).Path
# 进入待检查的仓库后执行
& $cli review --staged --preview
& $cli review --preview
& $cli review --staged --preview --format json > (Join-Path $env:TEMP 'codesentinel-plan.json')
```

- `--staged` 从索引对象读取目标及上下文。默认工作区模式取磁盘最终内容，包括 Git 未忽略的未追踪文件。两种模式均与 HEAD 比较，首次提交与空树比较。
- 修改范围用 `-旧起点,行数 +新起点,行数` 表示。删除保留旧路径和旧行号。生成物、敏感路径、已知二进制扩展名和非 Java 文件在读取正文前排除。清单不含源码。
- 预览成功返回 0。没有变更或全部排除时显示 `empty / none`，返回 0。索引冲突、采集持续不稳定或文件处理失败返回 2。非空范围的模型审查缺少授权或配置时会给出提示并返回 2。
- 工作区以采集前后的文件属性、HEAD 和索引核对一致性，最多尝试 3 次，无法提供跨文件事务保证。源文件限 UTF-8、单个 1 MiB，快照正文合计限 32 MiB，单项变更两侧合计限 20,000 行。超限的目标标为失败。

## 全量审查工作区

在被审 Git 仓库中运行。全量模式直接冻结磁盘上的 Java 文件，包含已跟踪且没有修改的文件和未被忽略的未跟踪文件。无需在被审仓库中创建提交或改动索引。已删除、稀疏检出中未展开的文件和非 Java 文件不计入全量目标，内置排除规则继续生效。

```powershell
& $cli review --full --preview
& $cli review --full --evidence --format json
# 可选，仅在本地提取 MyBatis 关联证据
& $cli review --full --evidence --mapper-xml --format json
# 仅在已批准将纳入的 Java 源码全文和上下文发往配置端点后运行
& $cli review --full --allow-cloud
# 中断后沿用原参数，追加 --resume
& $cli review --full --allow-cloud --resume
```

- `--full` 与 `--staged`、`--base`、`--commit` 互斥。报告以空树为基准，包含存量问题。正式审查默认写入本地报告，使用 `--format console` 可只看终端输出。
- 每组最多 4 个目标。先按关联和实际源码长度分组，同目录无关联的小文件可以合批。每片直接给出带原行号的源码和有限的关联证据。长文件逐片处理，全部分片明确结束才计入已审。单行超过分片上限或剩余轮数不足会标为失败。
- 核对地址截断、更新行数、事务副作用、秒级 ID 冲突和上游校验组。每批最多 4 条候选，按指纹去重后逐项复核。复核时可暂时省略无关方法体，证据不足时可恢复完整分片。
- 默认只读取 Java 源码。全量附加 `--mapper-xml` 时，本地按 namespace 和语句编号关联 MyBatis 映射，XML 不计为目标。与 `--allow-cloud` 同用会发送 SQL 操作、字段名及过滤条件是否存在等结构摘要，需另获授权。动态片段和歧义保留未知，不发送 XML 原文。
- 全量正式审查默认在用户主目录 `.codesentinel/checkpoints/` 保存进度，含问题引文和路径，按源码权限保管。每个工作区保留一个进度槽，重新开始会覆盖之前的进度。完成且成功交付后自动清除。即使仅输出终端也会临时保存断点，要求完全不保存断点时用 `--no-checkpoint`。
- `--resume` 要求相同工作区、快照、分支、模型、审查配置及版本。显式授权后复用已完成组，失败组从组首重审。可调高 `--max-tokens`，历史用量仍计入累计阈值。待恢复文件缺失、损坏或配置不匹配时返回 2，不自动从头调用。预览中的 `estimatedTargetTokens` 仅粗估带行号的目标源码，未计提示、关联上下文、复核、输出和重试。
- 单组耗尽轮数不会中止其他组。全量多文件组耗尽轮数或工具协议纠错次数时，在队尾按单文件补审一次。每个子组受同样的轮数和时间限制，与原组共享整轮 Token 预算。服务错误不会触发拆分。总预算耗尽、取消、不可重试的供应商故障或超时仍有在途调用时停止新请求。默认 200,000 Token 是停调阈值，大型项目可能提前停止。

## 查看 Java 证据

在待检查的仓库中使用前面保存的 `$cli`。只想查看范围时仍用 `--preview`。**`--evidence` 会输出源码片段**，请将文件保存在受信任的位置。

```powershell
& $cli review --staged --evidence
& $cli review --evidence
& $cli review --staged --evidence --format json > (Join-Path $env:TEMP 'codesentinel-evidence.json')
```

- 每个目标只分给一个组。组内列出目标、关联上下文及证据，包含文件路径、快照侧、行号、完整方法签名、原文和解析状态。终端的 `*` 表示与变更行相交。
- 事务证据区分自调用、外围事务注解和跨对象调用。金额证据记录浮点转换与舍入。数据库证据区分循环内的 SQL 调用与集合读取。运行时代理、缓存命中和真实查询次数仍需确认。
- 仅使用冻结的 Java 源码和 JDK 类型。缺少依赖、Lombok 生成成员或存在重载歧义时，保留 `unknown` 及原因。语法错误时最多保留 8 行文本。完全没有可用证据的文件计为失败，命令返回 2。
- 成功提取证据返回 0，不代表审查已通过。此命令不执行被审项目、注解处理器或模型，不写入报告目录。

## 按组审查

先用 `--preview` 确认范围。在码哨工程根目录（与 `codesentinel.cmd` 同级）创建 `codesentinel.local.yml`，配置已获准使用的模型地址、模型名和密钥。单独分发 JAR 时，将配置放在 JAR 旁边。CLI 从自身位置定位配置，不在被审仓库中搜索。

```yaml
model:
  baseUrl: "https://example.invalid/v1"
  name: "your-model"
  apiKey: ""
database:
  url: ""
  username: ""
  password: ""
  schema: sentinel
```

- `CODESENTINEL_BASE_URL` 和 `CODESENTINEL_MODEL` 分别覆盖 `model.baseUrl` 和 `model.name`。程序在 HTTPS 基础地址后追加 `/chat/completions`。没有本机配置文件时，仍可通过这两个变量和 `CODESENTINEL_API_KEY` 运行。
- `model.apiKey` 和 `database.password` 可直接填写在本机文件中。凭据按明文保存，请限制文件读取权限，勿提交或分享。共享配置 `codesentinel.yml` 中不放凭据。
- 环境变量 `CODESENTINEL_API_KEY` 和 `CODESENTINEL_DB_PASSWORD` 优先于文件值。若通过环境变量切换模型地址，须同时提供该地址对应的密钥。也可通过 `model.apiKeyEnv` 和 `database.passwordEnv` 指定其他以 `CODESENTINEL_` 开头的环境变量名。
- `database` 预留 PostgreSQL 的 JDBC 地址、用户名、密码和 schema。当前 CLI 只解析配置，不连接数据库。

**`--allow-cloud` 授权本次外发**，内容包括目标和关联上下文的路径、符号、变更、必要的源码片段与工具结果。仅在已获准使用相应端点和代码后执行。预览、静态证据和空输入都不会发起模型请求。

```powershell
& $cli review --staged --allow-cloud
& $cli review --allow-cloud --concurrency 2 --timeout-seconds 120 --max-rounds 16 --max-tokens 200000 --format json
```

- 每组独立会话。默认并发 4 组，每组 120 秒、最多 16 次模型调用，包含复核和重试。整轮累计用量达到 200,000 Token 后停止新请求。在途请求仍可能计费，`usage` 单列停止时的在途数、后续返回的用量和未决数。供应商未给出用量时 `tokens` 为 `null`，按提示字符数加 4096 折算本次预算。
- 暂时性网络或服务错误每组最多退避重试两次，与工具协议纠错分开计数。`usage.phases` 和 `groups[].phases` 按审查、复核、空结论复查及重试记录用量。续扫时 `usage.requests` 已含 `priorRequests`，不能再与上轮请求相加。`chargedTokens` 仅表示累计预算扣减。
- 单个完整的小型新增文件在无关联上下文且不需要消歧时直接提供带行号的原文。其他变更继续按需查阅快照片段。候选必须来自本组目标的变更行，程序核对快照、原文、方法和行号，无法唯一定位时只标文件，`line` 为 `null`。同一问题合并来源。模型指令不能写文件或执行命令。
- `complete` 默认返回 0，风险建议为 `hold`、`review` 或 `clear`。未完成返回 2，保留已核验问题，逐文件列出原因，结论为 `partial / incomplete` 或 `failed / incomplete`。

## 报告、历史与阻断

正式审查默认显示摘要，并把 HTML 和 JSON 保存到仓库根目录的 `.codesentinel/reports/YYYY-MM-DD/<runId>/`。空输入也能离线验证这条路径。预览、证据清单和未通过授权或配置检查的请求不更新历史。审查产物包含源码和模型文本，勿提交或公开分享。首次创建 `.codesentinel/` 时会在其中写入忽略规则，已有目录请确认已被 Git 忽略。

```powershell
& $cli review --staged --allow-cloud --open
& $cli review --allow-cloud --format html,json --fail-on high
& $cli report list
& $cli report open
```

- `--format json` 保存本轮 JSON，标准输出为单个 JSON 对象，诊断走标准错误。只需终端时用 `--format console`。多种文件格式用逗号连接。显式指定 `--open` 需启用 HTML。
- 历史查询无需密钥。按 `latest.run` 定位最近一次已落盘报告。仅有 JSON 时提示缺少 HTML，旧运行保留在各自目录。写入失败返回 2，可能留有当次文件，请按运行 ID 核对。HTML 可断网筛选、打印和导出完整结果。
- [JSON Schema 1.0](sentinel-report/src/main/resources/schema/review-v1.json) 区分审查终态和风险建议。覆盖按文件终态计算，`total = reviewed + skipped + failed`。无法建立快照时，正式 JSON 输出的 `coverage` 为空。空树和未提交的目标不虚构提交 ID，位置由 `snapshotId`、`side`、`line`、`endLine` 标识，不能定位时行号为空。预览、静态证据和模型配置错误的范围清单有独立格式。

仓库根目录可选的 `codesentinel.yml` 在本阶段只读取以下两节。暂存模式取索引版本，工作区模式使用 Git 枚举到的磁盘版本。命令行的 `--format` 和 `--fail-on` 优先。指定格式或检测到 `CI` 环境变量时，配置不会自动打开浏览器。

```yaml
report:
  formats: [console, html, json]
  openBrowser: false
policy:
  failOn: none
```

`none` 只给建议，`high`、`medium`、`low` 对达到或高于该级别的风险生效。完整审查触发阈值时保留报告并退出 1。执行、写入或打开失败优先退出 2。其余情况退出 0。

## 技术方案

采用 Java 25、Maven 3.9.16 和 Picocli 构建本地 CLI。`sentinel-core` 的生产代码仅依赖 JDK。`sentinel-agent` 使用 Spring AI 的 ChatModel 和 Spring AI Alibaba ReactAgent，通过 OpenAI 兼容接口分组取证。自动测试使用模拟模型。

后续团队服务使用 MyBatis、PostgreSQL 和 Flyway。前端使用 pnpm。详细设计、备用 PNG 和验收样例保存在本地 docs/index.md 所指向的目录中，不随仓库发布。

## 系统全貌

```mermaid
flowchart TD
    Dev["本地开发者 · P0"] --> CLI["Picocli 命令行"]
    CI["GitHub / GitLab CI · P1"] --> CLI
    IDE["IDEA 插件 · P2"] --> CLI
    Web["团队平台 · P2"] --> API["Spring Boot API"]
    CLI --> Engine["ReviewEngine<br/>范围、并发、预算与文件状态"]
    API --> Engine
    Engine --> Git["Git 只读快照<br/>索引 / 工作区 / 提交"]
    Git --> Java["Java 分析<br/>语法树、符号、Spring 规则"]
    Git --> Tools["受限工具<br/>读取、搜索与引用查询"]
    Java --> Groups["按业务关联分组"]
    Groups --> Agent["ReactAgent 按组审查"]
    Agent <-->|按需取证| Tools
    Java --> Verify["核对证据、定位与去重"]
    Agent --> Verify
    Verify --> Report["ReviewReport<br/>执行状态与风险建议"]
    Report --> Local["终端 / 离线 HTML"]
    Report --> JSON["JSON / 历史记录"]
    Report --> Sarif["SARIF · P2"]
    JSON --> Publish["独立发布步骤 · P1<br/>摘要和行级评论"]
    classDef core fill:#dbeafe,stroke:#2563eb,color:#15376b
    class Engine,Agent,Report core
```

## 目标仓库速览

目前已有根 POM、Maven Wrapper、`sentinel-core`、`sentinel-git`、`sentinel-java`、`sentinel-agent`、`sentinel-report`、`sentinel-cli`、Windows 便携包、回归样本、构建工作流和数据库基线。其余模块按下列规划逐步接入。

```text
code-sentinel/
├── pom.xml
├── sentinel-core/       请求、审查编排、验证、报告对象
├── sentinel-cli/        命令行、依赖组装与退出码
├── sentinel-git/        索引、工作区和提交快照
├── sentinel-java/       AST、引用、Spring 与 MyBatis 证据
├── sentinel-agent/      ReactAgent、提示模板、只读工具
├── sentinel-report/     终端、HTML、JSON 和历史
├── evaluation/          基础回归样本和本机评测资料
├── integrations/        GitHub / GitLab 的独立发布步骤
├── extensions/idea/     后续插件
├── sentinel-server/     后续团队服务
├── sentinel-web/        后续管理界面
├── packaging/           发行与安装
└── db/migration/        数据库迁移脚本
```

## 建议实施顺序

| 阶段 | 开发内容 | 放行前必须证明 |
| --- | --- | --- |
| P0.1–P0.2 | 工程、CLI、Git 快照 | 部分暂存不串版本。无凭据可以预览，空输入不调用模型 |
| P0.3–P0.4 | Java 证据、Agent、定位与复核 | 缺失信息可追溯，重复问题能合并，超时不会被当成通过 |
| P0.5 | 报告、发行包、评测 | 终端、HTML 和 JSON 一致，真实模型试点结论有样本支持 |
| P1.1–P1.2 | 提交与分支、项目规则、扫描、PR / MR | 评论位置与版本相符，重复执行不会刷屏 |
| P2.1–P2.2 | IDEA、SARIF、团队服务 | IDE 跳转准确，权限隔离和规则版本可验证 |
| P3.1 | 按需归档 | PDF 字段完整，敏感标记不外泄 |

## 先看一次审查

以订单退款为例。开发者暂存了退款逻辑，核对范围并获得外发授权后，运行 `codesentinel review --staged --allow-cloud`。码哨只读取暂存快照，检查本次变更引入的问题。假如两个请求都能在订单状态更新前给同一账户入账，报告应定位到入账语句，解释触发条件，并给出并发验证方式。
