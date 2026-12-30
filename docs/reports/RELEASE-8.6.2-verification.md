# DALYOKO V8.6.2 发布验收与实测报告（离线 / 模拟器口径）

- 产品版本：`8.6.2`（`versionCode = 80620`），Room 数据库版本：`11`（未升版、无破坏性迁移）。
- 代码与独立文档提交：`5b4627dc79c12608220115dba92e29a5e7f9fe92`（`app/` 源码树 Git SHA：`78bd46e5337aea1d047edb757eb2bde19077a475`）。
- 本文件所有数字均来自磁盘真实测试 XML、`summary.json`、仪器测试原始日志或 `am start -W` 原始输出，未手填、未把评审参考目标当成实测结果。
- 测试边界：全程未调用任何真实付费模型 API，未读取或使用用户 API Key；模型交互验证均使用离线假 `ModelProvider` 或 `127.0.0.1` 回环 HTTP 服务。所有清数据测试只对隔离包 `com.example.dalyoko.validation` 执行，正式包 `com.example.dalyoko` 未被安装、覆盖或 `pm clear`。

## 1. 干净树构建（无构建缓存）

- **干净树构建结果（`git archive` 导出代码提交 `5b4627dc79c12608220115dba92e29a5e7f9fe92` 到 `D:\tmp` 独立短路径目录，禁用构建缓存）**：`:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug` 全部通过（完整覆盖老大要求的 `assembleDebug` + `testDebugUnitTest` + `lintDebug` 三项，另加 `assembleRelease`），Gradle 退出码 **0**，任务执行计数实测 `105 actionable tasks: 105 executed`（非缓存跳过）。Debug APK 生成=True，Release APK 生成=True（**未安装或导出任何正式包作为交付物**）。
- **JVM 单元测试（干净树 XML 统计）**：共 **308** 项，失败 **0**、错误 **0**、跳过 **2**（测试套件 XML 文件 60 个）。
- **Android Lint（干净树）**：**0 Error** / 33 Warning / 3 Hint。
- **验证后清理与证据副本**：`D:\tmp` 临时干净目录已用扩展路径前缀安全删除；干净树 JUnit XML 与 Lint XML 副本已复制保存到本地验收证据目录（`clean-jvm-xml-862/`、`clean-lint-results-debug-862.xml`、`clean-archive-862-build.log`）。

## 2. 全量隔离仪器测试（每类 `pm clear` + 独立进程）

- **覆盖范围**：从 `app/src/androidTest` 自动枚举全部含 `@Test` 的顶层测试类，共 **77 个测试类**，源码 `@Test` 声明注解总数 **368**（脚本按源码字符偏移归属校验未归属注解数 = 0）；最终通过类覆盖的测试方法数 **368**，最终通过类内 `OK` 计数合计 **368**。
- **首轮结果（每类前 `pm clear com.example.dalyoko.validation` 且断言 `Success` + 独立 `am instrument` 进程，模拟器使用软件渲染 `-gpu swiftshader_indirect`）**：首轮一次通过 **77/77** 个测试类；首轮累计执行 368 项，通过 368 项。
- **首轮与复跑说明**：全部测试类均在首轮一次通过（首轮失败类数 = 0，未触发复跑）。
- **执行环境说明**：模拟器 Pixel_7_API_36（x86_64 API 36，2 GB RAM，4 vCPU，宿主 20 核）固定使用软件渲染 -gpu swiftshader_indirect -noaudio；已关闭动画与后台自动同步并等待负载收敛（开跑前 loadavg=0.13 18.88 33.89 1/2991 23810）；每类前 pm clear 隔离包并独立 am instrument 进程，且运行器带 SystemUI ANR 弹窗自动恢复、负载保护（loadavg1>30 等待）、Popen 文件重定向、超时 taskkill /F /T 与 INSTRUMENTATION_ABORTED 识别。 | 断点续跑说明：干净树无缓存构建与前 58 个仪器类在首次 Phase C2 进程完成（全部首轮 OK）；运行器在第 58 类保存 summary 时因 Windows 文件替换瞬态占用 PermissionError(WinError 5) 退出，修复 save_summary 原子替换重试并保留原日志后，从第 59 个类起在同机同 APK（代码提交 5b4627dc，源码树未变）继续执行，所有 firstPass 原始记录保留，首轮失败若有自动独立复跑，全程如实记录。

### 首轮未通过类与复跑明细表

| 测试类 FQCN | 首轮 ok | 首轮通过/执行 | 首轮进程崩溃标记 | 复跑 ok | 复跑通过/执行 |
| --- | --- | --- | --- | --- | --- |
| （无首轮失败类） | - | - | - | - | - |

## 3. 第三轮代码审查 N1–N6 与迁移边界复测闭环

### 5.8 第三轮代码质量审查（2026-12-29）N1–N6 与历史待验证项复测闭环

本轮审查基于 V8.6.1（`dced5e3`）静态阅读源码提出 N1–N6 与若干迁移边界/历史待验证项。项目先在未改业务代码上跑出真实 RED（JVM RED XML 与仪器 RED 原始日志均留档），再修复转绿。**关于「完整迁移在故障测试通过前应标为实验功能」**：故障注入测试覆盖漏表/凑行数包被拒、篡改哈希拒绝、跨版本拒绝、配额不足保旧备份、偏好写失败部分成功与重试、并发回滚外部文件保留、恢复后零自动运行；本 README 由脚本在全量套件所有测试类（含上述全部迁移故障测试类）通过后自动生成，生成时故障测试已通过。首次真实换机仍建议先用内置「在临时空库演练完整迁移恢复（不影响当前库）」按钮做一次预演。

| 编号 | 审查问题（未改代码复现结果） | 8.6.2 修复 | 验证证据（全绿） |
| --- | --- | --- | --- |
| N1 (P1) | 清单 `tables` 改为 `{}` 返回「完整迁移包校验通过」（仪器 RED 日志实证）；两表行数一增一减总数不变无法区分 | 清单表集合必须与全部用户表完全相等；逐表声明行数为非负整数且等于实际行数；`tables/` 与 `workspace/` zip 条目集合与清单完全相等（多余未声明文件也拒）；`workspaceFiles` 必填；主键非空不重复 | `V861MigrationRedReproInstrumentedTest`（RED→OK 3）、空源库包全 0 行声明导出/校验/恢复通过 |
| N2 (P1) | 偏好恢复被 `runCatching` 包裹且不看结果、吞取消异常 | 三态 `FullMigrationStatus`；偏好写失败或回读不一致返回 `PARTIAL_PREFERENCES_FAILED`（库与文件已导入保留）；新增 `retryFullMigrationPreferences` 与 UI「仅重试写入白名单偏好」按钮；取消异常向上传播；白名单值格式入包校验 | `V861ReviewFixesExtendedInstrumentedTest.n2PreferenceFailure...`（OK 5 之一），重试后值与源一致且表行数不变 |
| N3 (P1) | `collectFiles` 排除任意 `.partial-` 路径成分，`.partial-notes/a.txt` 与 `.partial-draft` 被静默跳过（RED `expected:<3> but was:<1>`） | 只排除目标文件与本次临时文件本身；用户 `.partial-` 前缀文件全部收录 | 第二层与第三层双引擎 3 文件逐字节恢复测试全过 |
| N4 (P2) | `bak.renameTo(target)` 返回值未检查，失败也报「已恢复原备份」 | 三次改名全部检查返回值并支持 `renameOp` 注入；区分 `STAGE_OLD_FAILED` / `REPLACED_ROLLBACK_RESTORED` / `REPLACED_ROLLBACK_FAILED`；回滚失败给出 `.bak` 完整可恢复路径且旧副本哈希仍可验证 | `WorkspaceBackupEngineReviewJvmTest` 三组改名序列测试 + 外层导出包装测试 |
| N5 (P2) | `listLeafSummaries` 每个叶调用重建 `HashMap` 的路径函数 | `buildBranchIndex` 只建一次只读索引，`reconstructBranchPathIndexed` 为每条路径单独维护 `visited` 集合；`compareBranches` 共享索引 | 5,000 叶星形树行为计数测试断言输入列表迭代建表次数 **== 1**，顺序/摘要/`isCurrent` 逐项一致；深链与成环节点测试通过 |
| N6 (P2) | 10 万行删至空仍建 100,001 行 DP 数组；回放同位置反复 `removeAt` 搬移后半段 | 纯插入/纯删除直接构建单段不调用 LCS DP；v2 段按原坐标升序一次顺序拼接（旧无行数组段保留原兼容路径） | 10 万行全删/删前 5 万/空串插 10 万逐字节正确；`TrialSegmentPropertyTest` 穷举 + 5,000 随机用例全过 |

**N6 同机 JVM 实测前后对比（如实记录，不预设加速倍数）**：

| 场景 | 分段计算耗时（前 → 后） | 整文件回放耗时 `applyAll`（前 → 后） | 正确性与输出规模 |
| --- | --- | --- | --- |
| 10 万行全部删除 | 40.307 → 42.939 ms | 501.102 → 16.234 ms | 1 段；逐字节回环与按段应用到基准均通过 |
| 删除前 5 万行 | 15.152 → 25.723 ms | 350.134 → 10.669 ms | 1 段；逐字节回环与按段应用到基准均通过 |
| 空串插入 10 万行 | 13.383 → 7.568 ms | 8.988 → 8.22 ms | 1 段；逐字节回环与按段应用到基准均通过 |

修复后混合多段规模实测（1 万 / 5 万 / 10 万行）：10k 行 compute 2.221 ms / applyAll 1.116 ms（峰值堆池使用 18.475 MB）、50k 行 compute 7.52 ms / applyAll 4.762 ms（峰值堆池使用 32.037 MB）、100k 行 compute 24.269 ms / applyAll 10.62 ms（峰值堆池使用 51.941 MB）（完整原始 JSON 保存于本地 `n6-segment-perf-before-fix.json` 与 `n6-segment-perf-after-fix.json`）。

**其他迁移 P1 边界修复实测**：
- **并发回滚不误删外部文件**：在工作区发布之后、数据库提交之前模拟外部写入 `unrelated.txt`、新增 `extra/keep.txt` 并修改迁移后的 `ok.txt`，再注入数据库失败——数据库事务回滚 0 行，未被外部改动的本次恢复文件（如 `sub/b.txt`）被清理，而外部新增/修改文件全部原样保留并在 `preservedFilesDuringRollback` 与提示中列出（绝不再整目录清空）。
- **空库判定覆盖账本等非默认数据**：只查 6 张表改为查**全部用户表**，仅放行系统预置默认工作区行（`id=default, name=默认工作区`；恢复事务内先移除该默认行再写入包内 `workspaces` 行，两个真实 `AppDatabase.build` 库间迁移无主键冲突）。目标库只残留 1 行历史账本（`usage_ledger_entries`）或用户自建工作区时均在写文件前拒绝并点名表名，原数据不动。
- **导出快照一致性**：数据库表在短事务内逐行流式写入每表临时 JSON 暂存文件（不把所有表 JSON 对象同时堆在内存），写 zip 前后核对工作区文件集合与长度/修改时间未变、写偏好转盘前核对白名单偏好未变；导出期间外部改文件或改偏好的故障注入测试均中止并保留旧目标包字节不变、无临时残留。
- **大表流式暂存回环**：5,000 条约 9 MB 消息正文导出→回读校验→空库恢复行数一致通过。

**审查「尚待验证的行为」逐项实测结论**：
- **重复文本与行边界（02–06、16）**：`A\nx\nA\n` 末个 A 改 B、`cat\nconcatenate` 仅改首行、`a\n\nb` 删空行、文件头插一行等 6 组在 JVM 上整文件与 `applySegmentsToTarget` 回环及反向撤销全部逐字节相等；`TrialSegmentPropertyTest` 小字母表穷举与 5,000 随机对全部通过（行级列表切片比较，从不做子串替换；歧义多候选位置拒绝写入）。**该项在当前代码上实测通过，非虚构 bug**。
- **文件撤销与预览（09、14、15）**：`bug09` 采用前持久化 PREPARED 记录、`ReliableFileUndoInstrumentedTest` 7 项（快照超限/DB 失败拒绝写、写前外改 CAS 拒绝、链式 preHash 冲突回滚等）全部通过；新增 3 MiB（>CursorWindow 2 MiB 且 <4 MiB 上限）二进制采用后撤销前像走磁盘 `before.bin` SHA-256 回读备份逐字节恢复；超过 4 MiB 快照上限的 8 MiB 文件明确跳过/拒绝采用并保留基线 SHA-256 不变（设计保护上限，绝不做无快照兜底盲写）。`FF FE 41 00` 非法 UTF-8/NUL 按段合入拒绝且原件不变，整文件二进制采用与撤销逐字节一致。
- **验收状态（11–13、19、22）**：仓库原有 `V81AcceptanceAndSearchIntegrationTest` 中 `bug11`（外部条件保存保留关键词/最小字数/失败计数区分）、`bug12`（缺关键词 PDF 不自动判通过、哈希绑定确认）、`bug13`（验收 JSON 损坏不降级并阻断重试提示）、`bug19`（重试熔断）、`bug22`（并发条件更新不被覆盖）在本轮回归中 **10/10 全部通过**。
- **检索与分页（17、18、21）**：`bug17`（检索扫描至 256 KiB 不被截在 64 KiB，覆盖 70 KiB 处关键词）、`bug18`（超长单行摘要居中匹配处并报告列号）、`bug21`（范围读取区分 EOF 与请求末端）全部通过；`filesGrepPaginatesWithinByteBudgetAndSkipsBinaryFiles` 分页游标通过。App 内**没有**带跨文件页码记忆的「上一页/下一页」UI 分页器，文件读取工具是按调用显式传偏移的无状态接口，因此不存在切换文件后残留旧页码的状态。
- **V8.1 补缺、分支与预算**：`V82FaultInjectionInstrumentedTest`（bug23 演示环境约束阻断、bug24 重试绑定原分支上下文等）12/12 通过，`V8BossAcceptanceInstrumentedTest` 12/12 通过；新增真实 Room 库跨 3 个 `BudgetGate` 实例同池余额 100 micros 并发各预留 80 micros 测试：**仅 1 个请求获准进入执行块，其余全部被预算异常拦截**，账本仅 1 条预留记录。


## 4. 覆盖安装升级数据保留

- 覆盖安装升级数据保留（`adb install -r`，绝不卸载）：隔离包先在原安装上写入会话标记并断言成功（step1 `OK (1 test)`），随后 `adb install -r` 覆盖安装新构建隔离 APK（输出 `Success`，无卸载步骤），重装后同一会话 ID 与消息原文逐字仍在（step2 `OK (1 test)`）；三段原始输出日志已保存（该测试在 8.6.1 隔离构建上实测通过；8.6.2 同样只覆盖安装隔离包，不触碰正式包）。

## 5. 真实 1 GiB 级低压缩率附件流式备份与恢复（8.6.1 轮实测；`DalyokoBackupEngine` 在 8.6.2 未改动）

- **合成源字节数**：1,163,919,360 字节（1110 MiB，3 个固定种子高随机二进制文件；测试前 `/data` 可用 9,076,514,816 字节 ≥ 7 GiB 门槛，测试操作后清理前可用 5,587,787,776 字节）。
- **备份 ZIP 字节数与压缩率**：1,164,278,330 字节，压缩比（ZIP 字节 / 源字节）= **1.000308**（接近 1.0，证明是高随机不可压缩字节真实流式打包，而非高重复文本压缩假象）。
- **各阶段耗时（模拟器实测）**：源文件流式生成与入库 **8,775 ms**；`.dalyoko` 流式导出 **76,356 ms**；逐块 SHA-256 校验 `verifyBackup` **17,737 ms**；`INDEPENDENT_COPY` 独立副本恢复（含附件字节回写与 Room 插入）**47,557 ms**。
- **字节一致性**：恢复后全部附件流式 SHA-256 与源文件逐一相等（`allRestoredSha256Match = true`）。
- **内存占用**：进程 `/proc/self/status` VmHWM 测试前 298,540 KB、测试后 298,540 KB（进程历史峰值约 291.5 MiB，测试期间未突破既有峰值；流式 64 KB 缓冲未把 1.1 GiB 字节读入 Java 堆）；`finally` 清理后磁盘空间恢复。

低存储、篡改与中断保护测试在 8.6.2 上回归通过：配额不足覆盖导出时旧备份 SHA-256 完全不变且无 `.partial` 残留；篡改迁移包工作区字节或伪造数据库版本号会在写入前拒绝；预置 `RUNNING` 任务在重启恢复时转为中断不自动重跑；完整迁移恢复后接真实 `ChatQueueDrainer` 观察 2.5 秒模型调用数为 0。

## 6. 用户操作性能与启动实测（8.6.1 轮实测；ChatScreen 路径/启动结构在 8.6.2 未改动）

| 指标 | 评审参考目标 | 本轮实测值（模拟器离线） | 是否达到参考目标 |
| --- | --- | --- | --- |
| 冷启动到首屏（`am force-stop` 后 `am start -W` TotalTime） | ≤ 2,000 ms | 3 次 `COLD` 样本 [7954, 8146, 7200] ms，均值 **7766.67 ms** | **未达标**（x86_64 2 GB 模拟器含进程冷启动与容器初始化开销，如实列出） |
| 温启动（退到后台返回后重新 `am start` 新建 Activity，`LaunchState: WARM`） | ≤ 500 ms | 5 次 `WARM` 样本 [5960, 6140, 6985, 5077, 4823] ms，均值 **5797.0 ms**；仅把已有任务拉回前台的样本系统不报有效 TotalTime（其 `WaitTime` 样本 [2] ms 另存 JSON） | **未达标**（同上环境限制，不虚报） |
| 百万字级消息树路径重建（内存 2500 条消息 / 1,391,390 字符，首次冷 `reconstructPath`） | 交互流畅 | 首次冷重建 **1.6854 ms**（仅内存树算法，不含 Room 磁盘读取） | 内存算法层毫秒级（不代表整页首屏总耗时） |
| 叶分支交替切换（在 `bm2499` / `bm1200` 两叶间交替做 100 次内存 `reconstructPath`） | 交互无明显卡顿 | 100 次平均 **0.9937 ms/次** | 内存算法层毫秒级 |
| 5,000 条消息本地搜索（Room DAO 关键词查询，跑 5 次） | 快速返回 | 最小 1 ms / 中位 **3 ms** / 最大 4 ms | 本机模拟器 Room 查询毫秒级 |
| 上述连续 100 次叶切换前后的内存变化 | 无明显持续内存增长 | Java 堆 5.71→5.68 MiB；进程 PSS 206,961→199,427 KB（差值 **-7,534 KB**） | 短时 100 次观测未见增长（不能替代长期真机泄漏测试） |

说明：测试环境为 Pixel 7 AVD（API 36，x86_64，约 2 GB RAM）。冷/温启动耗时明显高于评审给出的手机参考目标（≤2,000 ms / ≤500 ms），如实列为未达标；内存路径重建与本地搜索耗时仅为内存算法或模拟器本地 Room 查询口径，不外推为真机整页首屏指标。

## 7. 离线长对话基准结果（非真实模型跑分）

### 7.1 7 状态 × 400 题多状态评测

| 评测状态 | 400 题准确率 | 较 RAW 降幅（百分点） | 来源定位准确率 | 分支隔离错题数* | 固定约束保留率 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 原始对话（`RAW`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |
| 第一次压缩后（`COMPACT_1`） | 0.7175（287/400） | 28.25 | 1.0000 | 20 | 1.0000 |
| 第五次压缩后（`COMPACT_5`） | 0.6300（252/400） | 37.00 | 1.0000 | 27 | 1.0000 |
| 第十次压缩后（`COMPACT_10`） | 0.5375（215/400） | 46.25 | 1.0000 | 32 | 1.0000 |
| 切换模型后（`MODEL_SWITCH`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |
| 切换分支后（`BRANCH_SWITCH`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |
| 备份恢复后（`BACKUP_RESTORE`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |

\* `crossBranchContaminationCount` 字段口径为 `BRANCH_ISOLATION` 未答对题数（含未命中，不等同于全部为平行分支值混入）。

### 7.2 8 维 600 题 × 4 档规模 × 5 策略对照实验（2 个种子 [101, 202] 均值，共 40 次运行）

| 目标字符规模 | 上下文策略 | 事实召回 | 事实准确率 | 修订正确率 | 分支泄露率 | 引用准确率 | 固定约束保留率 |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 10,000（1 万） | 仅保留最近消息（`RECENT_ONLY`） | 0.2000 | 0.2000 | 0.2200 | 0.0000 | 0.2000 | 0.0000 |
| 10,000（1 万） | 单次全局摘要＋尾部原文（`GLOBAL_SUMMARY`） | 0.9367 | 0.8683 | 0.9400 | 0.4100 | 0.9400 | 0.0000 |
| 10,000（1 万） | 分段摘要合并＋尾部原文（`SEGMENT_SUMMARY`） | 0.8983 | 0.8483 | 0.9200 | 0.3000 | 0.9000 | 0.0000 |
| 10,000（1 万） | 分段摘要＋固定事实块（`SEGMENT_PLUS_PINS`） | 0.8983 | 0.8483 | 0.9200 | 0.3000 | 0.9000 | 1.0000 |
| 10,000（1 万） | DALYOKO 完整上下文策略（`FULL_CONTEXT_POLICY`） | 1.0000 | 1.0000 | 1.0000 | 0.0000 | 1.0000 | 1.0000 |
| 1,100,000（110 万） | 仅保留最近消息（`RECENT_ONLY`） | 0.0033 | 0.0033 | 0.0000 | 0.0000 | 0.0000 | 0.0000 |
| 1,100,000（110 万） | 单次全局摘要＋尾部原文（`GLOBAL_SUMMARY`） | 0.9183 | 0.8500 | 0.9200 | 0.4100 | 0.9200 | 0.0000 |
| 1,100,000（110 万） | 分段摘要合并＋尾部原文（`SEGMENT_SUMMARY`） | 1.0000 | 0.9767 | 1.0000 | 0.1400 | 1.0000 | 0.0000 |
| 1,100,000（110 万） | 分段摘要＋固定事实块（`SEGMENT_PLUS_PINS`） | 1.0000 | 0.9767 | 1.0000 | 0.1400 | 1.0000 | 1.0000 |
| 1,100,000（110 万） | DALYOKO 完整上下文策略（`FULL_CONTEXT_POLICY`） | 1.0000 | 1.0000 | 1.0000 | 0.0000 | 1.0000 | 1.0000 |

全部 40 次运行的真实 JSON 序列化回环前后准确率差值均为 `0`，真实人民币费用均为 `N/A (离线无付费调用)`。**重要局限**：读者是规则检索器而非大语言模型，摘要为规则抽取而非神经摘要；结果只反映上下文组装管线的结构行为，不代表任何真实付费模型在真实自然语言对话中的记忆分数。

## 8. 尚未验证项（诚实边界）

- 未做真实付费模型 API 矩阵验证（需用户自行填入自己的 Key 并明确授权后验证）。
- 未做 ARM64 多台低内存真机 / 国产 ROM / 平板矩阵、Wi-Fi 切移动网络运营商切换、锁屏 10 分钟后台保活、系统 OTA 升级与数小时连续内存曲线测试。
- 试做与文件快照单文件保护上限为 4 MiB，超出上限的文件明确跳过/拒绝无保护采用（设计取舍，非缺陷隐瞒）。
- GitHub Actions 未在云端运行（PAT 缺 `workflow` scope，工作流模板保存在 `ci/android-ci.yml`）；以上结果均来自本地真实构建与测试。

## 附：8.6.2 阶段 B 全库遍历深度修复记录（Wave 1 / Wave 2，TDD 先红后绿）

- 两轮修复提交（均已通过 GitHub REST 推送并核对为干净验证代码提交 `5b4627dc79c12608220115dba92e29a5e7f9fe92` 的祖先，纳入本次干净树无缓存全量构建与全量隔离仪器复验）：
  - Wave 1 提交：`6f04601e4d4647e2e54690bb66f95b9cd444cef9`
  - Wave 2 提交：`685168d2bbf5a392bd11ccda0b4f9a1fd347a48c`
- **Wave 1 TDD RED 证据**：未改生产代码时，新增 JVM 溢出用例抛出预算异常、递归列表用例实测 `expected:<280> but was:<229>`；新增设备类 `V87Wave1DeepAuditInstrumentedTest` **10/10 全部断言失败（0 崩溃）**，其中并发竞态用例修正夹具叶子快照后单独跑出干净断言 RED（`expected:<0> but was:<1>` 次运行覆盖）。证据目录：`phaseB-w1-red`、`phaseB-w1-red-device3`、`phaseB-w1-red-race-only`。
- **Wave 1 TDD GREEN 证据**：修复后新设备类 **10/10 通过**，与 8 个既有回归类同轮合计 **9 个类 46/46 项通过**（36 项既有回归 + 10 项新增）；JVM 预算与价格相关 **6 类 26/26 项通过**。证据目录：`phaseB-w1-green3`、`phaseB-w1-green4`。
- **Wave 2 TDD RED 证据**：未改生产代码时，新增 Compose 测试类 `V87Wave2UiPolishInstrumentedTest` **11/11 全部失败（0 崩溃）**（含弹窗按钮无滚动父语义、旋转后状态丢失、链接实测触控高度仅 **40.38dp** 低于 48dp 断言阈值等）。证据目录：`phaseB-w2-red-device2`。另有对比度独立 WCAG 计算核验：旧硬编码深绿 `0xFF1B7A3D` 在深色背景 `0xFF111827` 上对比度低于 4.5（测试固定断言其 < 4.5 证明原色板不达 AA），浅色警告色候选值白底对比度校准（由 4.238 的初版改为 5.426 的 `0xFF9A5B00`），最终深/浅成功与警告色均通过 `>= 4.5` 断言。
- **Wave 2 TDD GREEN 证据**：修复后新 UI 测试 **11/11 通过**；既有 UI 回归与 API Key/跨环境回归合计 **41 项全部通过**（11 个回归类全 OK）；JVM WCAG 对比度计算测试 **1/1 通过**（深色/浅色成功与警告色对白底/深底均 ≥ 4.5）。证据目录：`phaseB-w2-green-device-full`、`phaseB-w2-green-fix3`、`phaseB-w2-green4`、`phaseB-w2-green-reg1`、`phaseB-w2-green-reg2`、`phaseB-w2-green-api`。
- **最终干净树与全量仪器复核（本阶段 C）**：对代码提交 `5b4627dc79c12608220115dba92e29a5e7f9fe92`（`app/` 树 `78bd46e5337aea1d047edb757eb2bde19077a475`）重新执行 `git archive` 干净导出与 `--no-build-cache` 构建（`testDebugUnitTest assembleDebug assembleRelease lintDebug`），随后自动枚举全部 **77 个仪器测试类**、**368 项 `@Test`**（含上述两波新增测试类）在隔离包 `com.example.dalyoko.validation` 上逐类 `pm clear` + 独立进程运行，最终覆盖通过 **77/77** 个测试类、通过类内测试项 **368** 项。
  - 执行环境透明说明（无测试失败）：本轮最终代码全量仪器中前 58 个测试类在首次进程内完成且全部首轮通过；第 58 类写结果汇总时测试运行器自身在 Windows `os.replace` 替换 `summary.json` 时遇到瞬态文件占用 `PermissionError(WinError 5)` 退出（第 58 类本身 `OK (12 tests)` 已写入临时文件）。修复运行器原子替换重试并逐条核验原日志后，保留全部 58 条首轮记录在同一批干净构建 APK 上从第 59 类续跑剩余 19 类，最终全部 **77/77 个测试类在首轮记录中一次通过（368/368 项）**，未触发任何测试复跑。
- **Wave 1 修复清单**：
  - 预算 maxTokens 计算 thinkingBudget+output 上限 Int 溢出与 affordable BigDecimal 溢出（溢出导致误暂停）
  - 文件递归 listFilesRecursive 单目录超过 200 项被内部 list 上限静默截断
  - 主线程删除会话时 Room database.query 非主线程断言被 runCatching 吞掉导致暂存附件永久泄漏
  - 聊天页删除会话后 onCleared/flushDraftToDisk 复活孤儿 persistent_drafts 草稿行与悬空附件引用
  - 备份恢复把所有列混在一个 BLOB 列名集合导致以 b64blob: 开头的正常正文被误当 base64 解码失败
  - 合并恢复冲突另存新消息后 context_pins.sourceMessageId / context_references.targetId / branchLeafId 未跟随重映射
  - 独立副本恢复 trial_branches.resultMessageId 与 conversations.sourceConversationId 未重映射成新消息 ID
  - 备份导出 exportBackup 与 ChatBackupExportService 及 writeAndVerifyToDestination 内层吞掉 CancellationException
  - 目标位置回读校验失败时提示文案声称保留副本但未真实落盘（现真实保留到 cacheDir retained-unverified-backup-*）
  - DeepSeek 导入磁盘预算只增不减（失败重试额度虚耗）、目录/文件哈希碰撞覆盖、复制非原子与片段父节点误裁切
  - 队列 sendSnapshotNow 对 CANCELLED/CONSUMED 快照先停掉健康运行再失败（现先校验状态拒绝，绝不误停）
  - 持久任务 stopTask 在启动窗口（DB 状态尚未变 RUNNING）漏取消已注册 Job 导致停止后仍执行计费任务
  - TaskCoordinator 旧 run 完成回调把紧接启动的新 run 的 running 覆盖为 false（并发实测复现）
  - 白名单偏好恢复 permission_mode 不写 policyMigratedKey 导致权限被吞成 CHAT、缺域值校验、预算快照脏值防御
- **Phase C 首轮全量回归捕获并修复的一处集成回归（诚实记录闭环）**：
  - 首次对 Wave 2 提交全量跑 77 个仪器类时，`DeepSeekExportImporterTest` 16 项中 7 项失败、独立复跑仍失败（76/77 类首轮通过）；根因是 Wave 1 给所有导入会话目录/文件统一追加哈希后缀破坏了干净 UUID 会话既有 `imports/<safeName(conversationId)>/` 路径契约。
  - 修复提交 `5b4627dc79c12608220115dba92e29a5e7f9fe92`（干净 ID 保持原命名、仅净化/截断后名称加哈希防碰撞，保留原子写入与预算退款）；修复后定向 GREEN **4 类 31/31 项全过**（含 `DeepSeekExportImporterTest` **16/16**、示例包导入预期全保持）。随后对该修复后的最终代码提交**重新执行干净 `git archive` 无缓存全量构建与全量仪器复验**（即本节最终统计）。
- **Wave 2 修复与优化清单**：
  - RunLedger 手动核对弹窗与 SendReviewDialog 的 verticalScroll/heightIn 修饰符顺序颠倒导致底部按钮不可达
  - BudgetChoiceDialog 在横屏/大字号下 3 个堆叠按钮与非滚动文本区导致金额输入与档位 chips 被裁切（改为可滚动并横向滚动 chips）
  - 记忆中心与上下文面板原文预览弹窗关闭后 peekRequest 未重置，同一 pin 第二次点击无法打开
  - BranchCompareSheet 左右分支选择在 token 用量更新或配置恢复时被重置
  - 聊天重命名/编辑弹窗输入值在旋转后丢失（rememberSaveable）
  - 任务筛选与持久任务中心筛选条件在旋转后丢失
  - FilesScreen 当前目录与待导出路径在旋转后丢失
  - 文档工坊未保存正文旋转恢复丢失、点“新建”直接丢弃未导出修改无确认（加入确认弹窗与 BackHandler）
  - 预算账本输入框在 Flow 外部发射新值时覆盖用户正在输入的内容（只在初始/保存后同步）
  - 深色模式下硬编码深绿/琥珀色文字对比度不足 WCAG AA（统一 statusSuccessColor/statusWarningColor 深色与浅色均 >=4.5）
  - WorkspaceFileLinks 文本链接触控高度不足 48dp（实测 40.38dp -> >=48dp）
  - 持久任务卡/任务项操作按钮行在窄屏大字号下横向溢出（横向滚动）
  - setPinDisabled 更新后未刷新上下文预览 tick 与部分预览 LaunchedEffect 缺 key 导致预览过期
  - API Key 删除设置 busy=true 无 try/finally 导致异常后按钮永久卡死
  - 文档工坊 PDF 列表 item key 混入 idx 导致重排时页面状态错配与多处 catch(Exception) 吞 CancellationException
- **已审计但未在本轮冻结前合入的候选优化（如实列为后续待办，不冒充已修复）**：
  - Chat Markdown 大列表多分支导出移到后台线程并避免 SAF 选择器期间旋转导致写 0 字节文件；
  - 备份恢复对话框文件预校验互斥（防快速连选并发乱序）与会话勾选集在旋转时的保持；
  - `PriceCalculator` 自定义汇率非法字符串容错与极端单价换算饱和上限（UI 层已拦截非法汇率与负单价，属纵深防御）；
  - 导入/备份压缩包解压比与超大条目上限的进一步边界复核。
