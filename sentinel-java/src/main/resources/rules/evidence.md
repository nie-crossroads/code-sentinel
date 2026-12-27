# Java / Spring 证据规则 v16

| 编号 | 提取范围 | 限制 |
| --- | --- | --- |
| COUNTER_SYNC | 同类入口更新同一 Mapper 方法，其中一处伴随计数增减，另一处只做更新。主入口要求完整签名。对照端参数不全时仅保留接收类型已知且方法唯一的线索，标注未解析 | 需核实状态变化、计数口径、SQL 内联更新、调用方或事件补偿。重载歧义与不同类型不合并 |
| MAPPER_SQL | 可选 Mapper XML 中由接口限定名及方法名唯一匹配的语句，关联 Java 声明与调用点。静态 UPDATE 摘要含赋值列、外层 WHERE 状态 | 不发送 XML、表名和原始 SQL。动态语句、未知语法、重名和重载保留不确定性。不能仅凭没有外层 WHERE 断言业务错误 |
| ID_COLLISION | 标识生成方法中同一返回值用到秒级时间与有界随机整数 | 仅追踪局部来源与常量。需要核实调用方的唯一性要求、附加序列和碰撞处理，不能把随机碰撞当成必现故障 |
| VALIDATION_GROUPS | Spring @Validated 参数组及其 DTO 类型声明 | 仅关联可唯一解析的参数类型。声明不能证明所有入口均启用了对应的校验 |
| TRUNCATION | 地址类变量或写入地址字段的 String.substring 前缀截取，支持一层简单方法的参数代入 | 地址名仅用于筛选。需核对实际输入上限、后续持久化与使用场景，展示摘要不等于地址损坏 |
| IGNORED_UPDATE | JDBC executeUpdate、MyBatis @Update 或 @Mapper 中整型 update 方法独立作为语句调用 | 没有 SQL 正文时只按声明筛选，需核对零行是否允许、后续返回值和幂等语义 |
| TX_EXTERNAL_EFFECT | Spring 事务入口直接或经一层同步方法调用 JDK 文件删除或存储删除接口 | 对象存储按已解析的接口和操作名称筛选。注解和静态调用不能证明实际删除、回滚或补偿行为，回调及异步路径不展开 |
| DECIMAL_MAX、IGNORED_ADD、DIFFERENCE_DOWN、ABS_ADD | BigDecimal 取大、丢弃加法返回值、差额向零取整、加上绝对值 | 运算对照核验大小关系、相等、零和正负方向。须另查业务是否要求封顶或向下取整、负值是否可达。仅对明确确认的同根因问题补正说明 |
| IGNORED_ADD 的零值边界 | 精确加法的标度取两项标度的较大者 | 加零不改变数值。若合同规定两项采用相同标度，加零也不改变标度 |
| TX_AFTER_COMMIT、TX_BEFORE_COMMIT | Spring 事务事件监听器的回调阶段 | 以在活动事务中发布并由 Spring 处理为前提。提交成功后和提交前的阶段不同。不能据此推断事务外行为或其他监听器的副作用 |
| TX_EXPLICIT_ROLLBACK | 匹配实际抛出类型的显式回滚规则 | 只核对经代理逃逸且共享该事务的写入，不将包装前的异常原因当成最终类型，不推断已独立提交的写入也会回滚 |
| PERMIT_EXCESS、PERMIT_SHORTFALL、PERMIT_BALANCED | 同一稳定 JDK Semaphore 字段的一次获取和 finally 释放。按获取成功、返回 false、抛出 InterruptedException 分别核对进入 finally 的路径和许可数 | 仅限可解析的直接调用、正整数字面量和简单布尔保护。只描述局部配对，需另查是否共享、路径可达性、有意跨线程交接或其他操作。未知路径不推断 |
| TRANSACTION | Spring 事务注解、同类自调用与跨对象调用 | 代理、入口事务与传播条件需要运行配置验证 |
| TX_JOINS、TX_INDEPENDENT | 按当前实参类型和限定签名解析事务方法，区分加入外层事务和开启独立事务 | 以经代理调用、同一管理器及外层事务已生效为前提。声明不明时不推断运行时事务 |
| TX_ROLLBACK、TX_EXCLUDED | 按入口注解和可解析的被调方法中直接抛出的运行时异常，比对具体回滚规则 | 只说明该异常越过代理时对同一事务的影响，不推断其他异常、独立事务和外部资源 |
| CHECKED_TYPE、UNCHECKED_TYPE | 对事务入口内直接调用的被调声明，沿 throw new、throws 的已解析父类链核实受检类型或 RuntimeException、Error 体系，并说明入口规则 | 每个调用最多 4 种。紧邻声明的注释仅做有限 JDK 名称比对，不证明真实抛出。捕获转换、全局规则、外部资源与独立事务须另查 |
| EMPTY_MATCH、NONEMPTY_ASSERTION | JUnit Jupiter 中直接对 JDK 集合流执行 allMatch 的真值断言。排查同一对象相邻的非空或数量断言，以及非空 List.of、Set.of 的精确比较 | 空流的 allMatch 为真。只有合同要求元素存在且其他断言均能通过时才构成缺口。直接非空保护不能证明所有必需元素都存在。重赋值、过滤链或未解析调用不作推断 |
| PLAIN_SUBTRACTION | 直接减法或未重赋值的局部结果调用 toPlainString，复核减法保留的标度以及零值和尾零 | 仅核验 JDK 语义，固定标度前提仍需由调用双方核实 |
| MONITOR_ACCESS | 同实例私有字段的直接读写、常用 JDK 集合修改和 copyOf 快照，展开一层同类私有方法的实参，保留每条路径的持锁次序 | 仅以 this 和可解析的 final 实例字段比对监视器。同一实例、已观察到的路径持有任一共同锁即可互斥。仍需检查反向等待。别名、重赋参数、外部接收者和异步边界不用于证明互斥 |
| TEST_ASSERTION | JUnit Jupiter 测试方法顶层双参数 assertEquals，实际值直接读取对象状态 | 只保留源码、位置和所属方法，不运行测试。按相同对象、操作顺序和合同核查初值及终值，不能从断言数量推断测试充分性 |
| CHECKED_ROLLBACK | 事务入口及可解析的被调声明、受检异常继承层次、类名匹配和更具体的回滚规则 | 仅标记默认未自动回滚及显式不回滚的线索，结合实际写入、异常传播、代理、全局配置复核。明确受保护或无法确定时只保留 TRANSACTION |
| AMOUNT | BigDecimal 浮点转换及紧接的舍入操作 | 示例输入只用于直接的 double 形参、单语句返回、向上保留两位的情形。常量、float、上游运算不套用该示例 |
| ROUNDING | 单语句方法直接返回 double 形参构造的 BigDecimal，并向上保留两位 | 仅为新侧新增的转换生成 CS-JAVA-001 候选。JDK 按十进制输入 0.1 对照验算构造器和 valueOf。相同指纹保留本地算例、最高风险和来源并集 |
| DATABASE | JDBC 执行、SQL 注解和循环内集合读取 | 不推算实际数据库往返次数，不执行 Mapper 和查询 |
| SQL_BINDING | 单表 UPDATE 的 SET、WHERE 等值占位符和 Spring JDBC update，按直接调用或一层简单转发后的实际值参数排序 | 限长 4096，2 至 16 个占位符。仅采信常量文本和可解析的来源。动态拼接、转发改写、重载歧义、数量不符或不支持的语法均放弃核验 |
| SQL_BINDING_ALIGNED、SQL_BINDING_PERMUTED | 逐项比对列名与形参或简单取值方法返回的 final 字段。唯一对应时区分名称对齐和交叉，核实更新的行及写入值 | 名称忽略大小写和下划线，完整匹配优先，再尝试省略列尾 _no。名称不等于业务合同，不据此自动报错或撤销，仍须核对实际调用和合同 |
| EXACT_DIVISION | BigDecimal 形参直接精确除以由正整数常量构造的除数，单位输入的商不终止 | 用 JDK 验算异常和指定舍入时的条件性对照 |
| INT_PRODUCT、INTEGER_RATIO | 两个 int 形参相乘后转 long，或 long 形参乘以已整除的 int 比例 | 比较运算顺序、提升时机与实际数值。例子不能证明生产环境允许此输入 |
| DECIMAL_SHIFT | BigDecimal.movePointLeft(2) 或 movePointRight(2) 的结果直接传参、赋值或返回 | 用 JDK 对照输入数值 1 的两种移动结果与比值。只补正标题明确分转元或元转分且方向与实现相反的换算问题。动态位数、链式调用的中间值不套用 |
| EXACT_SHIFT | BigDecimal 左移或右移两位后紧跟 longValueExact() | 按实际方向先移位再精确转为 long，区分整值错误和非整值异常。需另查输入和输出约定，不把中间值作为最终金额 |
| HALF_TIE | BigDecimal.setScale(2, mode)，模式须解析为 HALF_EVEN 或 HALF_UP 枚举常量 | 比较正负、奇偶中点的舍入结果。仅在模型明确说明两种模式冲突时补正。对照用的是 setScale 的入参，不能假定业务允许这些输入 |
| INT_NARROWING | BigDecimal.intValue() 的整值越界 | 用 JDK 比较 int 正上界加一的精确值与窄化值。单纯丢失小数、intValueExact() 及其他类型的同名调用不套用 |
| PLAIN_SCALE | BigDecimal.stripTrailingZeros().toPlainString() | 对照去尾零后的标度和普通文本。仅对已确认要求固定两位小数且同一调用链的格式问题补正说明。数值相等不代表文本相同 |

精确除法、乘积和比例对照限于单语句返回。所有对照均需解析出目标类型并唯一定位到新侧同一变更表达式，由模型先确认相同根因。在报告中统一补正标题、触发、影响、建议、验证与复核说明，保留原位置、风险、来源和指纹。单位与范围仍需依据实际合同核实，运算边界本身不能证明存在业务缺陷。独立的 CS-JAVA-001 静态规则沿用原有判定。
