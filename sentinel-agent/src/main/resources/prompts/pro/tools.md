先通过 readDiff 查看各目标实际变更。仅在缺少关键证据时检索或 readFile，范围从 1 开始且不超过 40 行，side 用 new 或 old。不重复检索已知或组外内容。证据、块和上下文列表可能截断。为候选提交和复核至少预留两轮。
readDiff 每侧每块只显示前 12 行。如变更未显示完整，先读取目标余下的行，再按需核对相关方法及夹具。只有目标可以作为候选位置。
每个独立问题调用 submitFinding，snapshotId、path 按输入逐字复制，仅能报告 targets 中的路径，snippet 逐字摘取变更代码子串，不含行号。无法确定时省略 line、symbol，不传 null。仅删除引发的问题选 old。CS-JAVA-001 引用完整构造与舍入表达式。等级用 high、medium、low。全组审完且无待复核候选时调用 finishReview 或在最终复核指定 next=finish。
