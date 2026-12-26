# 码哨 CodeSentinel

码哨是面向 Java / Spring 项目的只读代码审查 Agent。开发者可以在提交前检查即将提交的代码，团队可以在 PR / MR 中查看同一套审查结果。代码升级、漏洞修复和自动改写源码由其他项目承担。

**当前进度**　P0.2 支持离线预览暂存区或工作区。清单列出比较基准、快照标识、文件变更、行号和筛选原因。模型审查与正式报告尚未接入。

| 项目标识 | 约定 |
| --- | --- |
| 代码仓库名 | `code-sentinel` |
| 命令 | `codesentinel` |
| 项目配置 | 仓库根目录的 `codesentinel.yml` |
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

`verify` 在临时 Git 仓库中构造测试基线，检查 SHA-1 和 SHA-256 对象、部分暂存、冲突、删除、重命名与只读性，并运行打包后的 JAR。可以手动复测下面两条命令，预期均在标准错误流提示原因并返回 2。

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
- 预览成功返回 0。没有变更或全部排除时显示 `empty / none`，返回 0。索引冲突、采集持续不稳定或文件处理失败返回 2。非空范围省略 `--preview` 时仍列出选择结果，提示尚未执行模型审查并返回 2。
- 工作区以采集前后的文件属性、HEAD 和索引核对一致性，最多尝试 3 次，无法提供跨文件事务保证。源文件限 UTF-8、单个 1 MiB，快照正文合计限 32 MiB，单项变更两侧合计限 20,000 行。超限的目标标为失败。

## 技术方案

采用 Java 25、Maven 3.9.16 和 Picocli 构建本地 CLI。`sentinel-core` 的生产代码仅依赖 JDK。`sentinel-cli` 在测试中通过 Spring AI 的模拟模型验证一次只读工具调用和结构化响应。后续计划通过 OpenAI 兼容接口访问云端模型，由 Spring AI Alibaba 负责多轮取证。仅在用户授权后发送必要的代码片段。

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

目前已有根 POM、Maven Wrapper、`sentinel-core`、`sentinel-git`、`sentinel-cli`、构建工作流和数据库基线。其余模块按下列规划逐步接入。

```text
code-sentinel/
├── pom.xml
├── sentinel-core/       请求、审查编排、验证、报告对象
├── sentinel-cli/        命令行、依赖组装与退出码
├── sentinel-git/        索引、工作区和提交快照
├── sentinel-java/       AST、引用、Spring 与 MyBatis 证据
├── sentinel-agent/      ReactAgent、提示模板、只读工具
├── sentinel-report/     终端、HTML、JSON 和历史
├── evaluation/          固定回归样例与真实模型评测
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

以订单退款为例。开发者暂存了退款逻辑后，计划运行 `codesentinel review --staged`。码哨只读取暂存快照，检查本次变更引入的问题。假如两个请求都能在订单状态更新前给同一账户入账，报告应定位到入账语句，解释触发条件，并给出并发验证方式。
