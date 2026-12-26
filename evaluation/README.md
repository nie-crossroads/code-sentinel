# Java 证据回归样本

每个 `fixtures/` 子目录代表一个独立的源码快照。多个样本会复用包名和类名，不能拼成同一个 Java 项目。样本仅作为测试输入读取，不参与业务代码编译，也无需安装 Spring、Lombok 或数据库。

| 样本 | 应当看到的证据 |
| --- | --- |
| `binding` | `CardFee.fee(String)` 的声明范围为第 3–6 行，调用方和测试各引用一次。`fee(int)` 不得被选中。5 个文件分 2 组 |
| `tx-self`、`tx-outer`、`tx-proxy`、`tx-missing` | 对照同类调用、外围方法注解、跨对象代理条件与缺少目标声明 |
| `amount-double`、`amount-value`、`amount-missing` | 输入 double 0.1 并向上保留两位，分别观察 0.11、0.10 和未知来源 |
| `db-loop`、`db-batch`、`db-missing` | 区分循环内 SQL、先批量获取再读取 Map、缺少 DAO 声明 |
| `degraded` | 缺少外部类型、未生成的 Lombok 成员、语法错误及无可用文本。最后一项应计为失败 |

在工程根目录运行 `.\mvn-local.cmd -pl sentinel-java -am test`。测试会读取 [专项样本期望](expected/evidence.tsv) 并核对类型、文件、行号、状态和说明。完整构建使用 `.\mvn-local.cmd clean verify`，还会验证打包后的独立进程及快照隔离。
