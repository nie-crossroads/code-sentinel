# 码哨 CodeSentinel 本地试点版

面向 Java / Spring 的只读审查。当前提供 Windows 11 x64 便携包，需安装 JDK 25、支持 `git cat-file --batch-command` 的 Git 和可打开本地 HTML 的浏览器。已测 Git 2.56.1.windows.2 和 Chrome。无需 Maven、数据库或 Docker。

本包使用增量提示 `v15`、全量提示 `v18-full` 和 Java 证据规则 `v16`。JAR 包含 `prompts/pro/` 下的六个现行模板。复核判定和工具决定冲突时，在原预算内重试，未解决的候选不能作为成功结果发布。重复行无法消歧时仅定位到文件。真实审查仍需逐次授权。

可解析的金额表达式使用 JDK 运算对照，覆盖封顶取值、丢弃加法结果、差额向零舍入和有符号调价等情形。算术对照仍需结合业务输入范围。事务复核区分提交前后监听和显式回滚规则。若候选与同一方法中的已解析事实冲突，会要求重新核实，证据本身不会发布发现。

对同一稳定信号量字段的直接调用，分别核算尝试失败、获取中断和成功时的许可增减。若局部计数不匹配且审查即将空结果结束，预算充足时可补查一次。跨方法交接、别名与动态许可数量仍需人工核实。

事务审查会比对异常继承关系及入口回滚规则。声明和注释无法保证实际抛出或传播异常，仍须核对执行路径。对 JUnit 测试中直接使用 allMatch 的真值断言，会检查空结果能否通过。是否必须保留元素取决于测试合同和其他断言。

对部分 Spring JDBC 单表 UPDATE，可按最终绑定顺序核对 SET 写入值和 WHERE 筛选条件，包括经过一层简单转发的调用。列名和字段名只能提示复核。动态 SQL、复杂表达式和多层转发需要人工核实。试点时也请核对实际事务配置、输入范围、金额单位和测试职责。

## 安装和卸载

在 PowerShell 7 的下载目录运行。先从可信渠道取得 ZIP 和对应 SHA-256，再解压到独立空目录。PATH 变更只对当前窗口有效。

```powershell
$zip = 'codesentinel-0.1.0-SNAPSHOT-windows-x64.zip'
if ((Get-FileHash $zip).Hash -ne ((Get-Content "$zip.sha256") -split ' ')[0]) { throw '校验失败' }
$base = Join-Path $HOME 'CodeSentinelTools'
Expand-Archive -LiteralPath $zip -DestinationPath $base
$bin = Join-Path $base ([IO.Path]::GetFileNameWithoutExtension($zip))
$env:PATH = "$bin;$env:PATH"
java -version
git --version
codesentinel --version
codesentinel review --help
```

升级时解压到新目录。卸载时关闭窗口，单独保管本机配置，只删除上述版本的解压目录。不要删除业务仓库。历史报告保存在各自仓库中，可按项目数据保留要求单独处理。

## 审查和查看

全量模式先运行 `codesentinel review --full --preview`。范围包括 Git 工作区中未改动的 Java 文件。只有获准向当前端点发送完整目标源码和关联上下文后，才运行 `codesentinel review --full --allow-cloud`。全量报告包含存量问题。多文件组遇到模型协议错误或轮数耗尽时可拆分补审一次，沿用整轮 Token 停调阈值，默认 200,000。预算不足会标明未完成文件。

默认在用户主目录 `.codesentinel/checkpoints/` 暂存全量进度，包含路径和问题引文。中断后在原命令追加 `--resume`，按原配置复用同一快照的完成组。可调高总 Token 阈值，历史用量仍会累计。成功交付后清除断点。禁止存储时加 `--no-checkpoint`。全量附加 `--mapper-xml` 会在本地关联 MyBatis XML，与 `--allow-cloud` 同时使用会外发 SQL 结构摘要，须先确认相关授权。

进入被审仓库，先运行 `codesentinel review --staged --preview` 核对范围。去掉 `--staged` 检查工作区。加 `--evidence` 代替 `--preview` 可离线查看含源码的证据。二者均不写入报告。空暂存区可用 `codesentinel review --staged` 生成空报告。

真实推理只使用获准的云端 OpenAI 兼容 HTTPS 接口。由本机安全环境注入 `CODESENTINEL_BASE_URL`、`CODESENTINEL_MODEL`、`CODESENTINEL_API_KEY`，地址不含 `/chat/completions`。也可在 JAR 旁的 `codesentinel.local.yml` 配置 `model.baseUrl` 和 `model.name`。不能把凭据放入共享配置。仅在允许发送该快照的目标、路径、上下文、代码片段和工具结果时使用 `--allow-cloud`。

```powershell
codesentinel review --staged --allow-cloud --open
codesentinel report list
codesentinel report open
```

- 默认显示终端摘要，保存离线 HTML 和 JSON。每轮存入 `.codesentinel/reports/日期/运行ID/`。HTML 可筛选、打印、导出，始终保留完整结果。审查产物含源码，应限制访问、避免提交。
- `--format json` 同时写文件并向标准输出提供单个 JSON 对象。仅终端输出用 `--format console`。多格式用逗号分隔。最近一次只有 JSON 时，不会打开旧 HTML。
- `--fail-on none|high|medium|low` 指定阻断阈值。默认 none。项目根目录 `codesentinel.yml` 可设置 `policy.failOn`、`report.formats` 和 `report.openBrowser`。暂存模式读取索引中的配置。命令行优先，CI 禁用配置触发的自动打开。

## 报告协议和故障排查

随包提供 `review-v1.json`。协议 1.0 的 `runId` 标识运行，`snapshotId` 标识快照，`baseSha` 首次提交为空，本地未提交快照无 `headSha`。`status` 取 complete、empty、partial 或 failed。`recommendation` 分别提示 hold、review、clear、none 或 incomplete。覆盖满足 total = reviewed + skipped + failed，快照失败时为 null。位置按 side 和从 1 开始的 line、endLine 解读，文件级两者均为 null。diff 行为 [旧行号, 新行号, 原文]。未知用量为 null。

| 现象 | 处理 |
| --- | --- |
| 退出 0 且显示 hold | 已完成且有高风险，建议暂缓提交，当前阈值未阻断 |
| 退出 1 | 已触发显式阈值。先查看保存的报告 |
| 退出 2 | 核对参数、Git 冲突、UTF-8 编码、权限、配置和失败文件。超时或预算耗尽时先看 usage、files，再评估是否重试 |
| 命令找不到或类版本不兼容 | 用 Get-Command java,git,codesentinel 检查 PATH 顺序，确认 JDK 25 和完整解压 |
| 无 HTML 或打不开 | 查看 list 的运行 ID、实际格式及浏览器关联。历史模板不兼容时用原版本和对应 JSON 复核，勿执行来历不明的 HTML |
| 写入失败 | 检查 .codesentinel 各层是否为真实目录、可写、未被占用且支持原子移动。按当次 ID 检查残留产物，最近报告可能仍是上一轮 |
