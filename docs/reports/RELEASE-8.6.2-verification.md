# DALYOKO V8.6.2 发布验收与实测报告（离线 / 模拟器口径）

- 产品版本：`8.6.2`（`versionCode = 80620`），Room 数据库版本：`11`（相对基线 `5b4627dc79c12608220115dba92e29a5e7f9fe92` 实体/数据库文件、`app/schemas` 与 `app/build.gradle.kts` 零 diff，未升版、无破坏性迁移、零新增 Gradle 依赖）。
- 本轮干净验证代码提交：`6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a`（`app/` 源码树 Git SHA：`1225656c50164352addc337dedc55b69f1b5c06b`）。最终评阅冻结提交为纯文档提交（仅改 `README.md` 与本文件），其 `app/` 树与该干净验证代码提交完全一致；完整 40 位 `FINAL_SHA` 以 GitHub `main` 与课程 PDF 报告封面为准（避免在提交内部自引用 commit SHA）。
- 本文件所有数字均来自磁盘真实测试 XML、`summary.json`、仪器测试原始日志或 `am start -W` 原始输出，未手填、未把评审参考目标当成实测结果。
- 测试边界：全程未调用任何真实付费模型 API，未读取或使用用户 API Key；模型交互验证均使用离线假 `ModelProvider` 或 `127.0.0.1` 回环 HTTP 服务。所有清数据测试只对隔离包 `com.example.dalyoko.validation` 执行，正式包 `com.example.dalyoko` 未被安装、覆盖或 `pm clear`（本地桌面原签名正式 Release APK 仅生成放桌面、不装机）。

## 1. 干净树构建（无构建缓存）

- 在第七轮最终代码提交 `6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a` 的 `git archive` 导出树上验证（不含 `.git`、`local.properties` 与任何本机 `app/build` 缓存，禁用构建缓存执行 `:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug`）。该提交的 `app/` 目录 Git tree SHA 为 **`1225656c50164352addc337dedc55b69f1b5c06b`**；后续纯文档冻结提交（只改 `README.md` 与 `docs/reports/RELEASE-8.6.2-verification.md`）的 `app/` 树与该干净验证代码提交完全一致（脚本断言）。临时干净目录已清理（`tempDirRemoved=True`），全程未安装任何正式包。
- **干净树构建结果**：`:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug` 全部通过，Gradle 退出码 **0**，`--no-build-cache` 实测非缓存跳过；Debug APK 生成=True，Release APK 生成=True（未安装或导出任何正式包作为验证产物）。
- **JVM 单元测试（干净树 XML 统计）**：共 **391** 项，失败 **0**、错误 **0**、跳过 **2**（测试套件 XML 文件 78 个；`clean-jvm-xml-862/` 副本在报告生成前由脚本逐 XML 解析核对合计一致）。
- **Android Lint（干净树）**：**0 Error** / 33 Warning / 3 Hint。
- **证据副本**：干净树 JUnit XML 与 Lint XML 副本保存在本地 gitignore 证据目录（`clean-jvm-xml-862/`、`clean-lint-results-debug-862.xml`、`clean-archive-862b-build.log`）。

## 2. 全量隔离仪器测试（每类 `pm clear` + 独立进程）

- **覆盖范围**：从 `app/src/androidTest` 自动枚举全部含 `@Test` 的顶层测试类，共 **124 个测试类**，源码 `@Test` 声明注解总数 **547**（按源码字符偏移归属校验未归属注解数 = 0）；最终通过类覆盖的测试方法数 **547**，最终通过类内 `OK` 计数合计 **547**。
- **首轮结果（每类前 `pm clear com.example.dalyoko.validation` 且断言 `Success` + 独立 `am instrument` 进程，模拟器使用软件渲染 `-gpu swiftshader_indirect`）**：首轮一次通过 **124/124** 个测试类；首轮累计执行 547 项，通过 **547** 项（跳过、失败/错误分别由原始 `am instrument` 日志与 summary.json 保留）。
- **首轮未一次通过类与独立复跑（如实记录，绝不把复跑通过写成首轮全过）**：首轮有 **0** 个类未一次通过，全部 124 个测试类均在首轮一次通过，严格整类最终覆盖 **124/124** 类。
全部测试类均在首轮一次通过，未触发复跑。

- **夹具替代口径透明说明**：本轮 `DECLARED_FIXTURE_SUBSTITUTIONS = []`，**未声明也未使用任何夹具方法替代**；严格整类最终覆盖 124/124 类与有效覆盖 124/124 类完全相等（原始 `summary.json` 字段未改写）。`R7WaveMRedTest` 首轮实测 **10/10** 全过（T80 闭环，无替代依赖）。
- **执行环境说明**：模拟器 Pixel_7_API_36（x86_64 API 36，2 GB RAM，4 vCPU，宿主 20 核）固定使用软件渲染 -gpu swiftshader_indirect -noaudio；已关闭动画与后台自动同步并等待负载收敛（开跑前 loadavg=0.00 0.20 0.40 2/2458 5634）；每类前 pm clear 隔离包并独立 am instrument 进程，且运行器带 SystemUI ANR 弹窗自动恢复、负载保护（loadavg1>30 等待）、Popen 文件重定向、超时 taskkill /F /T 与 INSTRUMENTATION_ABORTED 识别。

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
- 试做与文件快照单文件保护上限为 4 MiB，超出上限的文件明确跳过/拒绝无保护采用（设计取舍，非缺陷隐瞒）；第七轮 N101 另对单次试做分支结果快照持久化累计字节设 32 MiB 上限（超额记入跳过统计并保留差异元数据，实测见第 9 节 T76）。
- GitHub Actions 未在云端运行（PAT 缺 `workflow` scope，工作流模板保存在 `ci/android-ci.yml`）；以上结果均来自本地真实构建与测试。

---

## 9. 第七轮质量审查 N85–N105 与 T61–T82 修复与验证记录（本轮最新批次）

- **范围与拍板**：全修 N85–N105 共 21 项，闭环 T61–T82；按拍板不做 T83–T86 组合扩展测试与审查第 11 节大型平台新功能。四项关键取舍：①README 七节精简并附 T20 当前行为表；②N100 保 Room v11 不加索引做代码层优化；③n78b 改负向测试并披露 SHA；④N103 检查点后新增附件在后续轮次保留至建立新检查点。
- **三波 TDD 提交与两轮全量暴露问题修复**：Wave R9-S `decaf1b00bb46cae089ca542e53c3563c0e10918`（N85–N91、N102、n78b）、Wave R9-Q `fb06f577dd77c5b3aad863d6e5076e6f98097327`（N92–N94）、Wave R9-R `c788993f08755a6ebfe6d816818e0a2ea8a90cdc`（N95–N101、N103）、全量 #1 首轮暴露的钩子位置修复 `4bb760cbd8c6a8922292ee750f660ae465772626`、全量 #2 首轮暴露的打断自致 partial 叶推进 TDD 修复 Wave R9-I `6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a`（最终干净验证代码提交）。
- **正式 RED 与锁定测试 SHA-256（均已脚本复核当前磁盘原始字节一致）**：
  - Wave S 正式 RED `r7-waveS-red-official`：`R7WaveSComposerDraftRedTest` 4/4、`R7WaveSQueueRedTest` 4/4 与改写后 `n78b` 1/1 共 **9/9 纯 AssertionError**（`assertionOnly=True`、0 崩溃 0 超时；RED 时生产代码仅加 2 个默认 `null` 暂停钩子，未改业务逻辑）；文件 SHA-256：`R7WaveSComposerDraftRedTest.kt` `f4f03f81888bcd4d11d73ed631899ea565e361cb63d64c4d6e63fec1769ba359`、`R7WaveSQueueRedTest.kt` `859e5ad432e45175fea225fe2eca536b327e493f3f6e00872babc2f4d0d5107a`。
  - Wave Q 正式 RED `r7-waveQ-red-v2`：`R7WaveQTrialRedTest` **3/3 纯 AssertionError**，文件 SHA-256 `93c6d25a5f2009b892083594d8b1fda818b5a54f5ac88911a0733cb868626114`。
  - Wave R9-I（打断自致叶推进竞态）正式 RED：`R9InterruptLeafSelfAdvanceRedTest` 2 项中目标方法 `t79i_interruptOwnRunPartialLeafAdvanceBeforeStopMustStillSend` 纯 AssertionError（1 失败 1 正对照通过，0 崩溃 0 超时，实测断言含 `localError=分支锚点已变化，请重新确认分支位置`），RED 时 `ChatViewModel` 仅加默认 `null` 钩子声明与调用点零业务改动；修复后 GREEN 与回归 **18/18 次运行全部通过**（新类 5 个独立进程全过、`SendSnapshotInstrumentedTest` 连续 3 次全 4/4），锁定测试文件 SHA-256 在 RED 与 GREEN 间字节不变：`9743f198d3126f25fa364637c02378d3751429e7865b6a236d98e72d935debb6`。
  - Wave R：**14 个干净 RED 方法**（`R7Review7ProtocolSchemaRedJvmTest` 8/8 JVM AssertionError + 仪器 t72、t73a、t73b、t76、t78、t79）；RED 与 GREEN 间 **14 个目标方法块 SHA-256** 经脚本逐一断言一致（逐文件记录见 `LOGS/r7-waveR/verified-red-summary.json`，四个锁定测试文件整体 SHA-256 亦未变）。
- **n78b 测试文件 SHA-256 变更专项披露（按拍板执行，绝不隐瞒）**：文件 `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt` 仅将方法 `n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal` 改写为负向用例 `n78b_nonDemoInterruptUnsupportedDocRejectedBeforeStopAndKeepsDraft`（非 DeepSeek 非演示传文档在停止原任务前拒绝且草稿保留）。未加 `@Ignore`、未删测试类，脚本断言其余 9 个方法字节完全一致。工作区原始字节 SHA-256 由 `a2089288f9c435ff8c165ba59888d703adc6635ba10ed974a0437d269808f421` 变为 `4a2d29120b093d4122f37cf49291ed33f1ab872d3176061a9aae845d2dd3b9e0`（自 Wave S 正式 RED 至最终代码磁盘实测一致）。故 `r7-wave-summary.json` 的 `sha256ByteIdenticalChecks` 由 11 份调整为其余 10 份（均经脚本实测与各自 RED 原始字节哈希一致），本文件单列于 `authorizedTestShaChanges`。

- **N100（T79/T59）实测指标**：采用 Room QueryCallback 精确统计：T79（200 文件/2000 操作）修复前逐路径 SELECT * 查询 200 次（RED 断言实测 expected:<0> but was:<200>），修复后 0 次逐路径 SELECT，全量拉取 1 次（fullRunOpsFetchCount=1）。T59（1000 文件/10000 操作）端到端回滚耗时实测约 7705 ms（基线约 7926 ms，端到端受磁盘写入与逐文件事务哈希校验 I/O 支配，SQL 查询优化主要体现在消除 O(F·M) 扫描查询次数；Room 2.8.4 TableInfo 对索引集合做相等校验，为守住 Room v11 不加物理索引）
- **测试规模与预期逐项差异披露（如实，不把审查建议值写成实测值）**：T71 实测连续 **30** 次短消息发送后 `uncommittedSends` 为空（审查建议 1000 次，此处为 30 次）；T79 方法实测 **200 文件/2000 操作**（逐路径 SELECT 200→0），审查建议的 **1000 文件/10000 操作**由同轮全量中的 T59 类 `R7WaveOT59RollbackBenchmarkTest` 实测覆盖；T72 断言错误提示非空且不含「原草稿已单独保存」（恢复入口为既有功能，未单独加恢复按钮断言）。
- **非 RED、夹具修正与中间回归诚实披露**：
  - Wave S：正式 RED 前一次 Kotlin 测试编译失败（3 处 import/作用域，0 测试执行，未计 RED）；首次 GREEN 构建前 `FakeDraftDao` 因新抽象 DAO 方法编译失败（0 执行），改为 `V6Daos` 的 `@Transaction` 接口默认方法 `deleteIfRowMatches` 解决（未改 `FakeDraftDao` 或既有测试）；首次执行 GREEN（`r7-waveS-green1`）两个新类 4/4 过但 `R7WaveMRedTest` 8/10（t40/t41 因 demo 模式也弹附件打断复核未命中），改为 `reasons = if (demo) emptyList() else ...` 后 `r7-waveS-green2` 全过——Wave S 整体 `firstPassAllGreenOnFinalCodeForWholeWaveSuite=false` 如实保留。
  - Wave Q：T69 初版夹具基线 `doc.bin` 与 V1 字节相同导致 0 差异快照、在前置断言抛 `FileNotFoundException`（不计 RED）；仅将基线改为不同 V0 字节并加 `assertTrue` 守护，脚本断言 T68/T70 方法体字节未变，从头重跑 RED v2 得 3/3 纯断言 RED。
  - Wave R：仪器 RED 前一次测试编译失败（`SettingsStore` 包名等 3 处笔误，0 执行不计 RED）；T76 首次触发真实 `OutOfMemoryError`（非 AssertionError 未计入纯断言 RED），改为 40 MiB 负载并以 `runCatching` 捕获 OOM 转为 JUnit `AssertionError` 后单跑取得干净 AssertionError RED；T71 与 `R7Review7SchemaPositiveJvmTest` 4 项为明确非 RED 后置正对照；设备回归批次 1 因脚本写错 `R7WaveSComposerDraftRedTest` 包名（`harness` 误写为正确包 `ui.chat` 之外的错误包名）出现 0.03s `ClassNotFound`（0 测试执行，非产品失败），批次 2 用正确包名 `ui.chat` 重跑 4/4 通过。
- **第二次干净全量（`4bb760cbd8c6a8922292ee750f660ae465772626`）虽复跑后严格 123/123 仍未直接冻结的原因**：第二次全量严格整类最终覆盖 `123/124` 类（零替代），但首轮一次通过 `122/124` 类，唯一首轮未过类 `SendSnapshotInstrumentedTest` 首轮 `3/4`、复跑 `4/4` 通过，报错 `localError=分支锚点已变化，请重新确认分支位置`。源码与历史对比证实：这是 Wave S 为做停前预检把 `planTurn`/`createFromPlan` 移到停止原任务前引入的回归——原任务停止写入 partial 助手消息推进 `currentLeafId`，pre-stop 快照 `expectedLeaf` 停留在旧叶，自致叶变化被 `validate` 误判为外部切分支而拒绝打断。因复跑通过只掩盖竞态而未消除缺陷，选择不拿复跑通过强行冻结，按 TDD（Wave R9-I）修复后第三次从头做干净无缓存全量（即上方 5.3/5.4 数字）。
- **干净全量首次尝试未达标与根因闭环（绝不拿未过全量强行冻结）**：第一次干净全量针对代码提交 `c788993f08755a6ebfe6d816818e0a2ea8a90cdc`：干净构建通过（JVM 391 tests, 0 failures, 0 errors, 2 skipped，Lint 0 Error / 33 Warning），隔离仪器首轮 **117/123** 类一次通过（首轮方法 537/545 通过），复跑后严格整类覆盖 **118/123**，流水线 `stage=incomplete_or_failed`。5 个停止/插话收尾类（`AgentClosedLoopInstrumentedTest`、`TaskCoordinatorTest`、`V832StopAndBenchmarkInstrumentedTest`、`V87WaveBExecRedTest`、`V87WaveGExistingApiRedTest`）在首轮与独立复跑中**同一方法 100% 确定性失败**；另 `R7EnqueueBranchRaceRedTest` 首轮 1/2（测试两次 `readSnap` 之间自动 drainer 已把 B 从插入态变为 `ADMITTED` 的观测竞态，复跑 2/2 过）。根因经进程内文件探针与 ART native 栈实证：`catch (CancellationException)` 重抛后 `finally` 未执行、线程残留 pending `JobCancellationException` 直至 `execute` 方法末尾执行解释器 `ResolveMethodType` 触发 `AssertNoPendingException`；起因是 Wave S 的挂起测试钩子 `afterAdmitForExecutionBeforeCommitHookForTest?.invoke()` 置于超大 `execute` 协程 `try` 内，使内联 `finally` 多份巨型展开（DEX code units 73,132 对去掉后 65,476）触发本机 ART 解释器对该状态机异常处理路径的缺陷。修复保持全部测试文件字节不变（T64/T72 锁定测试 SHA 未改），把该钩子调用移至 `SendSnapshotManager.admitForExecution` 末尾（同为准入后、`commit` 与 `saved=true` 前、快照仍 `ADMITTED`，异常同样回到 `execute` 的 `catch(Exception)`），先从 `execute` 去掉该挂起调用。修复提交 `6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a` 上定向 13 类（含上述失败类与全部第七轮新锁定类）独立进程首轮 **13/13 全过**（日志目录 `r7-stopfix-targeted1`），随后对本代码提交 `6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a` 从头重新执行干净无缓存构建与全新目录全量仪器测试（目录 `full-instrumented-r7-r9-final3`，即 5.3/5.4 结果）。

### 9.1 N85–N105 与 T61–T82 逐项对照表

| N / T 编号 | 审查问题 | 修复要点 | 实测验证与结论 |
| --- | --- | --- | --- |
| N85 / T61 | 保留草稿附件被成功发送后清理误删 | 只复制不删源草稿文件 + 引用安全清理 | R7WaveSComposerDraftRedTest#t61（RED→GREEN） |
| N86 / T62 | 打断确认后重读环境偏离复核 | 确认核对预算/环境并冻结 plan/sid、expectedRunId 校验 | R7WaveSComposerDraftRedTest#t62（RED→GREEN） |
| N87 / T63 + n78b | 不支持附件先停原任务再拒绝 | 停原任务前非演示非 DeepSeek 非图片附件与预算/大小预检 | t63 + 负向 n78b（RED→GREEN） |
| N88 / T64 | 队列准入后提交前取消竞态 | commit 事务内原子 claimQueuedSnapshotForCommit 与 CANCELLED 检查 | R7WaveSQueueRedTest#t64（0 消息/0 run/0 请求） |
| N89 / T65 | 等长附件连续修改第二次绕过确认 | before/afterFingerprint 纳入差异签名 | R7WaveSQueueRedTest#t65（RED→GREEN） |
| N90 / T66 | 有 previousRunId 手动发送分支历史无提示 | expectedBranchLeafForSnapshot + 原分支/当前分支显式按钮 | R7WaveSQueueRedTest#t66（RED→GREEN） |
| N91 / T67 | 恢复误删同键新草稿 | 锁内回读比对 + deleteIfRowMatches 条件删除 | R7WaveSComposerDraftRedTest#t67（RED→GREEN） |
| N92 / T68 | 内部环境文件覆盖用户 .trial-env.json | 内部路径改 .dalyoko-internal/environment.json | R7WaveQTrialRedTest#t68（RED→GREEN） |
| N93 / T69 | 旧目录损坏仍报恢复成功 | 暂存复制+哈希核验通过后才切换正式目录，失败留日志现场 | R7WaveQTrialRedTest#t69（RED→GREEN） |
| N94 / T70 | 环境配置损坏被当旧版重绑 | Valid/LegacyMissing/Corrupted 三态，损坏直接失败 | R7WaveQTrialRedTest#t70（RED→GREEN） |
| N95 / T71 | 成功提交滞留 uncommittedSends | st.saved 时移除并清理无引用草稿文件（Wave S 已提前实现） | t71（后置非 RED 正对照，实测 30 次后 size=0） |
| N96 / T72 | 草稿保存失败仍提示已保存 | 返回 key 后回读核验，失败不称已单独保存 | R7WaveRHarnessResourceRedTest#t72（RED→GREEN） |
| N97 / T73 | 工具消息与错误元数据分离写入/未校验读取 | 同事务写入 + 读取校验 v/runId/toolCallId/role | R7WaveRMetaAtomicRedTest#t73a、#t73b（RED→GREEN） |
| N98 / T74 | 唯一未完成槽位收不到匿名续片 | unfinishedCount==1 非 { 开头续片归入唯一未完成槽位 | R7Review7ProtocolSchemaRedJvmTest#t74（RED→GREEN） |
| N99 / T75 | Schema null/嵌套/Unicode/大数边界不全 | fail-closed、required 存在性、type null、码点长度、BigDecimal、additionalProperties 子 schema | JVM t75_01/03/04/05/06/07/08 共 7 个 RED 方法全过 + 4 项非 RED 正对照 |
| N100 / T79 | 回滚逐路径 SELECT 扫描多 | 保 Room v11 一次拉取+内存分组+PRAGMA data_version 重读 | T79（200 文件）SELECT 200→0；1000 文件/10000 操作由 T59 类覆盖 |
| N101 / T76 | 试做结果快照无累计字节上限 | 32 MiB 累计上限，超额记跳过元数据 | t76（OOM 转断言后干净 AssertionError RED→GREEN） |
| N102 / T77 | 手动差异确认跨会话共享 | StateFlow 按会话过滤 + expectedConversationId/expectedReviewId 校验 | R7WaveSQueueRedTest#t77（Wave S 随 RED→GREEN） |
| N103 / T78 | 检查点后新增附件后续轮次消失 | 按拍板保留检查点后新增附件至建立新检查点 | R7WaveRTrialAndRollbackRedTest#t78（RED→GREEN） |
| N104 / T80 | 已知失败 n78b 参与全量 | 授权改负向测试并披露新旧 SHA，停用夹具替代 | R7WaveMRedTest 首轮 10/10 全过 |
| N105 / T81 | README 与代码/T20 说明不一致 | 七节精简、历史迁入 CHANGELOG、4.6 当前表、known-issues.md | 第 1 节干净构建 JVM 391 项 0 失败、Lint 0 Error |
| T82 | 当前 SHA 全部 Android 测试口径 | 隔离包每类 pm clear + 独立进程，首轮/复跑分开 | 第 2 节 124 类全量结果 |

### 9.2 本轮新增锁定测试文件 SHA-256 清单（生成脚本实测与记录一致）

- `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveSComposerDraftRedTest.kt`：`f4f03f81888bcd4d11d73ed631899ea565e361cb63d64c4d6e63fec1769ba359`
- `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveSQueueRedTest.kt`：`859e5ad432e45175fea225fe2eca536b327e493f3f6e00872babc2f4d0d5107a`
- `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveQTrialRedTest.kt`：`93c6d25a5f2009b892083594d8b1fda818b5a54f5ac88911a0733cb868626114`
- `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveRHarnessResourceRedTest.kt`：`e2a3549c44dbb1a53f9d755e9d1db8dc1dd77ce3ddcea4c0805890345bd94642`
- `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveRMetaAtomicRedTest.kt`：`cdc7ce4a57714f0ee9a3c862469650025a8298d81666b9d72c5fb08e56cc0fc9`
- `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveRTrialAndRollbackRedTest.kt`：`8b4505b737186761634ba971a0717dc9eda4c4420d9ba1731d1a2e6c40f305b8`
- `app/src/test/java/com/example/dalyoko/harness/R7Review7ProtocolSchemaRedJvmTest.kt`：`6f7fbe31b5c8a0def89ca3eabae2720b7570623bfc4f2b6a597d50e0d39bdef3`
- `app/src/androidTest/java/com/example/dalyoko/ui/chat/R9InterruptLeafSelfAdvanceRedTest.kt`：`9743f198d3126f25fa364637c02378d3751429e7865b6a236d98e72d935debb6`

### 9.3 T59 千文件万操作基准与 N70 复杂度查询计划补充

- 第六轮 T59 基线与修复后记录（历史批次）：基线 `8022.51 ms`、GREEN `7926.50 ms`（全量拉取 1 次，查询计划 `4 0 0 SEARCH file_operations USING INDEX index_file_operations_runId (runId=?)`）；第七轮 Wave R 复测记录见上方 N100 指标段（端到端受磁盘写入与逐文件哈希校验 I/O 支配，N100 消除的是逐路径 SQL `SELECT` 扫描次数，最坏磁盘工作量仍受 I/O 约束，不虚报严格加速倍数）。

---
> **历史附录说明**：以下 `## 附：` 各节为更早批次修复与当时全量数字的历史存档，其中列出的当时提交 SHA、类数、方法数、`n78b` 9/10 与夹具替代口径均为对应历史批次事实，不替代本文件第 1、2、9 节本轮最终代码提交的真实实测结果。

## 附：8.6.2 阶段 B 全库遍历修复历史摘要（Wave 1 / Wave 2，已包含在当前代码提交中）

- 以下为更早阶段 B 的内部遍历修复历史记录（对应当时的分阶段测试规模，不替代第五节当前最终代码提交的干净树与全量仪器统计；所列提交均已核验为当前干净验证代码提交的祖先，全部包含在本轮全量复验内）。
  - Wave 1 提交：`6f04601e4d4647e2e54690bb66f95b9cd444cef9`；Wave 2 提交：`685168d2bbf5a392bd11ccda0b4f9a1fd347a48c`；导入路径契约回归修复提交：`5b4627dc79c12608220115dba92e29a5e7f9fe92`。
- **Wave 1 TDD 摘要**：未改生产代码时新设备类 `V87Wave1DeepAuditInstrumentedTest` 10/10 断言失败，JVM 预算溢出与递归列表截断复现 RED；修复后新类 10/10 通过，Wave 1 定向组合 9 类 46/46 项通过、JVM 预算与价格 6 类 26/26 项通过。
- **Wave 2 TDD 摘要**：未改生产代码时 Compose 新测试类 `V87Wave2UiPolishInstrumentedTest` 11/11 失败（含触控高度实测 40.38dp 低于 48dp 断言）；修复后 11/11 通过，定向组合设备测试与 WCAG 对比度 JVM 测试全部通过。
- **导入回归闭环**：早期全量跑曾发现 Wave 1 导入哈希命名改变干净 UUID 会话目录名导致 `DeepSeekExportImporterTest` 7 项失败，提交 `5b4627d` 改为干净 ID 保持原名、仅净化后名称加哈希，导入定向回归 4 类 31/31 项全过。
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


---

## 附：外部第三轮可靠性审查 N20–N35 与 R1 修复记录（历史已合入提交摘要）

- 第三轮外部静态审查针对提交 `5b4627d` 提出 N20–N35 共 16 项与候选点 R1–R4；本人选定全部 16 项正式问题与 R1 修复，三波均已通过字节一致 REST 推送到 GitHub `main` 并包含在当前代码树中：
  - 第三轮 Wave A（外部第三轮可靠性审查 Wave A：N20、N32、N33、N34、N35、N23、N24、N27、N26）：`850bbbd2e285b15c77d66b77e38a1f06701378e2`；
  - 第三轮 Wave B：`95ec7ddc41bac33acebc42c16462d6a4e7feb650`；第三轮 Wave C：`7c25afa1707d1c954250e94b95c62b88be9381a7`。
- 第三轮 TDD 实测摘要（详细 RED/GREEN 原始日志目录与计数保存在本地验收证据 JSON）：Wave B 新增 RED 类在未改生产代码上 7/7 业务断言失败（`phaseB-wB-red4`），修复后同轮 16 设备类 88 项 + 8 JVM 类 30 项首轮全过；Wave C 新增 RED 类 4/4 业务断言失败（`phaseB-wC-red4`），修复后 18 设备类 97 项 + 3 JVM 类 12 项通过。
- 第三轮第一轮全量（`7c25afa`）曾捕获旧预算恢复夹具（`PRICED` 但价格快照为 null）与 N32 拒绝零结算契约冲突，保留 N32 生产防护仅修夹具默认快照后重跑；该闭环已在后续提交纳入回归。
- 第三轮候选点 R2–R4 未改边界保持原有说明：R2 审批超时暂停为既定安全策略；R3 队列查询已有确定性排序兜底；R4 已有哈希快照与中断不自动重发缓解，新增状态表不符合 Room v11 约束。


---

## 附：外部第四轮可靠性审查 N36–N57 全 22 项修复与验证记录（TDD 先红后绿）

- **审查来源与范围**：外部审查者在提交 `d7054ec`（未含紧随其后的纯文档提交）基础上提出 N36–N57 共 22 项。本人明确选定 **全部 22 项 N36–N57 修复**，并选定修完后重新干净全量验收、冻结新 `FINAL_SHA` 与刷新桌面原签名 APK 和 PDF/DOCX/MD。
- **四波修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - Wave D（N36、N37、N38、N40、N41、N51、N56）：`619b9b1420a65b559664cc3e855e41a71e9dddf0`；
  - Wave E（N42、N43、N44、N45、N49、N50）：`afbf3d4d42cda76e2af2ae92721b642324788e5e`；
  - Wave F（N46、N47、N48、N54、N55）：`44088d573cd3a40ba9fab66676cc09d7ef7ca8f5`；
  - Wave G（N39、N52、N53、N57）：`b00d431c54c4a924b338e0a23e3adb4a9aca9fd7`。
- **Room v11 与零依赖硬约束（脚本自动断言通过）**：相对外部第三轮审查基线 `5b4627d`，全部 `@Entity`/`@Database` 定义文件（`Entities.kt`、`V6Entities.kt`、`V7Entities.kt`、`TrialV9Entities.kt`、`AcceptanceEntities.kt`、`AppDatabase.kt`）与 `app/build.gradle.kts` **零差异**（`DALYOKO_DATABASE_VERSION = 11`、表/列/索引集合与 `identityHash` 均不变）；仓库辅助类调整、`withTransaction` 与 DAO `@Query` 调用不改变 Room schema JSON；零新增第三方 Gradle 依赖；全程只对隔离包 `com.example.dalyoko.validation` 执行测试与 `pm clear`，绝不触碰正式包 `com.example.dalyoko` 与用户手机。
- **Wave D（迁移/备份 IO、缺失透出、格式与映射完备性、引用安全清理）**（提交 `619b9b1420a65b559664cc3e855e41a71e9dddf0`，覆盖 N36、N37、N38、N40、N41、N51、N56）：
  - RED（生产源码未改动，目录 `phaseB-wD-red3`）：新测试 **10/10 项业务断言失败**（0 崩溃）。phaseB-wD-red (compile error: 3 missing harness imports + 2 non-suspend helpers calling suspend APIs) did not run tests.
  - 辅助/钩子测试轨说明：N37 UI 文案统一格式化函数（formatFullMigrationExportStatus/Verify/RestoreStatus）与 N51 引用计数清理决策纯函数（cleanupBatchOnlyIfUnreferenced）在修复前不存在，属编译期不可用 helper/seam 测试轨，在 GREEN 阶段以 V87WaveDSeamGuardsTest（3 项）覆盖并如实记录。
  - GREEN（目录 `phaseB-wD-green4, phaseB-wD-green (JVM 段)`，`--expect-pass`）：设备侧 **16 个测试类全过、共 86 项通过**；JVM **2 个类 10 项通过**。补充说明：phaseB-wD-green JVM 段 2 类 10 项在已应用修复的主代码上通过；device 段编译失败仅因新增 GREEN-only 测试调用 StrictMode 自定义监听 API 名称与类型不匹配（penaltyCustomListener / Violation 路径误写）。；将 StrictMode GREEN 守卫改为确定存在的 penaltyLog() + 流内线程计数硬断言（与 RED 同标准），未改任何生产代码，随后 phaseB-wD-green4 设备 16 类 86 项全部一次通过（--expect-pass rc=0）。
- **Wave E（多条独立失败草稿与恢复 UI、删会话清理防复活、草稿加载版本保护、等锁/提交后取消安全）**（提交 `afbf3d4d42cda76e2af2ae92721b642324788e5e`，覆盖 N42、N43、N44、N45、N49、N50）：
  - RED（生产源码未改动，目录 `phaseB-wE-red2`）：新测试 **6/6 项业务断言失败**（0 崩溃）。phaseB-wE-red (test-only compile error: missing androidx.lifecycle.viewModelScope imports and erroneous import of member function fetchSemanticsNodes) did not run tests; app/src/main untouched.
  - 辅助/钩子测试轨说明：N50 事务提交后取消窗口在未改代码上无精确同步注入口（Flow 通知取消是竞态），故在 SendSnapshotManager 加 afterCreateQueuedSnapshotCommitHookForTest（生产默认 null，与 FullMigrationEngine 既有测试钩子同规约）做精确注入；N50 及 N42 逐项重试/删除/墓碑守卫测试在 V87WaveEGreenSeamTest（3 项）修复后执行，如实记录为钩子/seam 轨。
  - GREEN（目录 `phaseB-wE-green`，`--expect-pass`）：设备侧 **16 个测试类全过、共 93 项通过**；JVM **2 个类 7 项通过**。补充说明：一次编译通过并首轮一次全过：新 RED 6 项全转绿 + 3 项 seam 守卫全过 + Wave A/B 回归与 3 个 ChatScreen UI 类回归全过（16 设备类 93 项 + 2 JVM 类 7 项，--expect-pass rc=0）。
- **Wave F（新聊天持久任务建会话、固定分支准入、任务快照恢复归属、消除垃圾预算池、统一执行投影）**（提交 `44088d573cd3a40ba9fab66676cc09d7ef7ca8f5`，覆盖 N46、N47、N48、N54、N55）：
  - RED（生产源码未改动，目录 `phaseB-wF-red`）：新测试 **4/4 项业务断言失败**（0 崩溃）。phaseB-wF-red 在未修改生产代码（afbf3d4）上一次编译通过并拿到 4/4 业务断言失败、0 崩溃：N46 新聊天任务无会话行、N47 重绑后执行报「分支锚点已变化」RESULT_UNKNOWN、N48 任务快照多出 QueuedSendEntity、N54 重绑 100 次预算池 expected 2 but was 102。
  - 辅助/钩子测试轨说明：N55 抽取的共享计划构造函数投影一致性测试在 V87WaveFSeamGuardsTest（GREEN-only seam 轨），与 executeScheduledTask 运行同一函数而非复制品。
  - GREEN（目录 `phaseB-wF-green3`，`--expect-pass`）：设备侧 **16 个测试类全过、共 91 项通过**；JVM **3 个类 12 项通过**。补充说明：phaseB-wF-green 因新增 ChatViewModel 字符串里 Regex("\s+") 被 Python 转义成单反斜杠导致主源码编译失败（未跑测试），修复该字符串转义为双反斜杠后重跑；；phaseB-wF-green2 跑完 16 设备类其中 15 类全过（N46/N47/N48 及 N55 seam 均已通过），唯一 n54 在核心「预算池总数不变」断言已通过的情况下挂在自加的额外断言（夹具预置池 maxRequests=5 而 N29 按设计将池上限刷新为设置默认 40，报 expected:<5> but was:<40>）；仅将该测试断言改为等于当前设置 taskMaxRequests，生产代码未再改动；；phaseB-wF-green3 后台完整重跑全部 16 设备类 + 3 JVM 类，外层严格断言退出码 0 且全部 ok 通过（16 设备类 91 项 + 3 JVM 类 12 项全过）。
- **Wave G（插话取出未确认窗口保护、插话首写即 PAUSED、工作区迁移取消与断电恢复、文档正式称呼）**（提交 `b00d431c54c4a924b338e0a23e3adb4a9aca9fd7`，覆盖 N39、N52、N53、N57）：
  - RED（生产源码未改动，目录 `phaseB-wG-red`）：新测试 **3/3 项业务断言失败**（0 崩溃）。phaseB-wG-red 在未修改生产代码（44088d5）上一次编译通过并拿到 3/3 业务断言失败、0 崩溃：N52 插话在 emit 后、ack 前崩溃重启未重新送达（SteerInbox 无 ack 记账）；N53 未送达插话先落 QUEUED 后单独 markPaused（两次写库非原子，暂停失败即留 QUEUED 被排空）；N39 restoreFullMigrationToDefaultWorkspace 抛 CancellationException 未恢复旧默认工作区。
  - 辅助/钩子测试轨说明：N39 断电恢复/提交后取消边界与 SteerInbox ack 多重集记账单测在 V87WaveGSeamGuardsTest（GREEN-only seam 轨，3 项），与生产恢复函数及 SteerInbox 同一实现。
  - GREEN（目录 `phaseB-r4-wG-bare-fix`，`--expect-pass`）：设备侧 **10 个测试类全过、共 55 项通过**；JVM **1 个类 5 项通过**。补充说明：Wave G 初始 GREEN：phaseB-wG-green 生产编译通过但 seam 测试漏 import MessageRoles 未执行测试；补测试 import 后 phaseB-wG-green2 以 --expect-pass 跑 15 设备类 80 项 + 1 JVM 类 5 项一次全过。；第四轮全量首轮（b00d431c，91/92 类首轮过）捕获 N39 在裸目标 filesDir 未创建时写标记 ENOENT，修复后定向回归 phaseB-r4-wG-bare-fix 以 --expect-pass 跑 10 设备类 55 项（含 V87WaveCGreenGuardsTest 4/4 与新增裸目录恢复/取消测试）+ 1 JVM 类 5 项全部一次通过；此处 greenEvidence 记录该最新定向回归，最终全量结果以干净全量第二轮 summary.json 为准。
- **第四轮干净全量首轮捕获的真实边界缺陷与闭环重跑（如实记录，不隐瞒首轮）**：第一轮对代码提交 `b00d431c54c4a924b338e0a23e3adb4a9aca9fd7` 的干净树 `--no-build-cache` 构建通过（JVM 310 项 0 失败、Lint 0 Error），全量隔离仪器枚举 92 类，首轮 **91/92** 类一次通过（首轮方法通过 428/429）；唯一未一次通过的 `com.example.dalyoko.data.backup.V87WaveCGreenGuardsTest` 的 `externalResultFieldsAndPartialPreferenceFailureKeepActivatedWorkspaceAndAttachments` 在独立 `pm clear` 复跑仍失败（首轮与复跑原始日志均在 `full-instrumented-r4-final/`）。根因：`Wave G N39 writePendingMarker 在目标 filesDir 尚未在磁盘创建时写 .tmp 标记抛 FileNotFoundException ENOENT（真实生产边界缺陷）；Wave G 定向测试预先写 old.txt 创建了父目录漏测裸目录路径。`。修复方式：restoreFullMigrationToDefaultWorkspace 在 nonEmpty 空库校验后创建 canonFilesDir，writePendingMarker 兜底父目录 mkdirs，并新增裸目标目录恢复与取消 seam 回归测试。 修复提交为 `342f81cc5bad964dd98024b157f1512f5bc0e2d5`（祖先关系已脚本核验）。定向回归全过后，在该修复包含在内的最终代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 上重新从头完整执行干净 `git archive` 无缓存构建与全新目录全量隔离仪器测试（即上方第五节与下方明细表数字）；本节不沿用第一轮 `91/92` 的部分通过结果冒充全量通过。
- **最终代码提交的干净树与全量隔离复验**：对代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 执行干净 `git archive` 无缓存构建与全新目录全量隔离仪器复验。首轮一次通过 **116/117** 个测试类（首轮方法计数执行 527 项、通过 526 项）；首轮未一次通过类 ['com.example.dalyoko.ui.chat.R7WaveMRedTest'] 经独立 `pm clear` 复跑通过 0/1 类，最终覆盖 **116/117** 类、通过类内 OK 计数 **526** 项（复跑与首轮分开记录，不写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

**N57 要求的方法级最终验收明细表（本表数字由脚本直接读取干净 XML 与 `summary.json` 生成）**：

| 项目 | 实测记录 |
| --- | --- |
| 评阅冻结文档提交 | 本表所在提交即纯文档冻结提交（提交推送后实时核验本地 `HEAD` == GitHub 远端 `main` == 课程报告封面 40 位 SHA，其 `app/` 树与下一行代码提交逐字节一致） |
| 干净验证代码提交 | `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（完整 40 位 SHA；最终冻结提交 `app/` 树与其完全相同） |
| App 源码树 Git tree SHA | `49569a002682d029254fd75579ce5884d603e381` |
| 干净目录构建方式 | `git archive` 导出独立短路径目录 + `--no-build-cache` 离线构建，验证后临时目录已清理 |
| Debug 构建 | assembleDebug 成功 = **True** |
| Release 构建 | assembleRelease 成功 = **True**（干净树仅验证编译，未安装正式包） |
| JVM 单元测试（方法级） | XML 声明总数 **379**，失败 **0**、错误 **0**、跳过 **2**（非跳过通过数 **377** / 非跳过执行数 **377**）；测试套件 XML 文件 76 个 |
| 隔离仪器测试（方法与类双口径） | 枚举测试类 **117** 个、源码 `@Test` 注解声明 **527** 项（归属遗漏 0）；最终通过类覆盖测试方法数 **527**，最终通过类内 OK 计数 **526**；首轮方法执行 **527** / 首轮通过 **526** |
| Lint | Error **0**、Warning **33**、Hint 3、Baseline 未启用单独 baseline 文件（按源码 lint 直接统计） |
| Android 测试环境 | Pixel_7_API_36 模拟器（x86_64，Android API 36，2 GB RAM，4 vCPU），软件渲染 `-gpu swiftshader_indirect -noaudio`；每类前隔离包 `pm clear` + 独立 `am instrument` 进程 |
| 安装/隔离方式 | 干净隔离构建 `-PisolatedTest=true` 安装到 `com.example.dalyoko.validation`；另有真实 `adb install -r` 覆盖安装数据保留验证；正式包 `com.example.dalyoko` 从不安装/清数据 |
| 明确不覆盖事项 | 真实付费模型 API 与云端文件存储、ARM64 真机硬件差异矩阵、真实跨两台物理手机换机（采用双隔离模拟环境测试 + 内置演练按钮） |

**全量首轮与复跑说明**：首轮一次通过 **116/117** 个测试类（首轮方法计数执行 527 项、通过 526 项）；首轮未一次通过类 ['com.example.dalyoko.ui.chat.R7WaveMRedTest'] 经独立 `pm clear` 复跑通过 0/1 类，最终覆盖 **116/117** 类、通过类内 OK 计数 **526** 项（复跑与首轮分开记录，不写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

---

## 附：外部第五轮可靠性审查 N58–N70 全 13 项与额外一致性项修复记录（Wave H / I / J / K，TDD 先红后绿）

- **审查来源与选定范围**：外部审查者以代码提交 `342f81cc`（其 `app/` 树与第四轮纯文档冻结 `111cb426` 逐字节一致）为基准静态审查并提出 N58–N70 共 13 项、持久任务权限模式双读额外项与 T01–T30 测试清单。本人选定 **全部 13 项 + 权限模式一致性 + N65 无效断言测试修复**，并拍板修完后重新干净全量验收、冻结新 `FINAL_SHA` 与刷新桌面原签名 APK 和课程 PDF/DOCX/MD（新 `FINAL_SHA` 取代 `111cb426`）。
- **四批修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - Wave H（N58、N59，迁移提交后文件保护、先写标记再移动目录与三态启动恢复）：`84910c945849c6a53307b991678ff6adae3e53d1`；
  - Wave I（N60、N61、N62、N63，失败重试附件保护/事务原子幂等/恢复先存目标/纯文本主键判重）：`5b7ca043dd1f54fb686dff601edf036140f64948`；
  - Wave J（N64、N65、N69 与权限模式一致性，空根固定不吸未来上下文、非空精确测试与检查点选择统一、远程 ID 绑定内容哈希）：`d09622135fde9a565a46a6ee0e52940ab3b78741`；
  - Wave K（N66、N67、N68、N70，工具参数校验拒绝执行并回结构化错误、空响应 EMPTY_RESPONSE 暂停队列、缺 index 流式槽位隔离、rowid 因果顺序与按路径查询回滚优化）：`565dd104ced8b7b62643269166ac6ac8f66046f2`。
- **Room v11 与零依赖硬约束（脚本自动断言通过）**：6 个 `@Entity`/`@Database` 定义文件、`app/build.gradle.kts` 与 `app/schemas` 目录相对基线 `5b4627d` **零差异**（`DALYOKO_DATABASE_VERSION = 11`、表/列/索引与 `identityHash` 不变），零新增第三方 Gradle 依赖。审查建议的新 `sourceDraftId`、`submissionId`、`operationSequence` 列与 `failed_sends`/`ToolInvocationRecord` 表均未照搬，改用既有主键/隐式 `rowid`/事务原子认领/`TurnPlan` 纯 Kotlin 参数/SharedPreferences 哈希实现等价语义。全程只对隔离包 `com.example.dalyoko.validation` 测试与 `pm clear`，不调真实付费模型 API。
- **Wave H（N58 / N59 迁移完整性）**（提交 `84910c945849c6a53307b991678ff6adae3e53d1`，覆盖 N58、N59）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wH-red2`）：**5/5 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wH-red2 在未修改生产代码（111cb426，app 树与审查基准 342f81cc 完全一致）上一次编译通过并拿到 5/5 业务断言失败、0 崩溃：N58 提交后 onDatabaseCommitted 抛 IOException 后原代码回滚删除了 new.txt 与外部附件且谎称「数据库 0 行残留」、返回 FAILED；N59 预创建非空同名目录使标记写入失败后 old.txt 已从默认目录消失（move 先于 marker）、损坏标记被直接删除、DB 读取抛异常被当成未提交而移走备份并删标记、回滚未完成仍删标记。；首轮 r5-wH-red 仅因测试辅助函数 buildBundle 漏 suspend 关键字导致 androidTest 编译失败（未执行测试、生产代码未动），补 suspend 后 r5-wH-red2 干净 RED。
  - 辅助/seam 测试轨说明：PREPARED 未移动断电恢复、移动后断电恢复 + renameTo=false 重试 + 二次启动幂等、外层 onDatabaseCommitted 标记更新失败完整链路、首次写标记失败干净中止共 4 项使用新增测试钩子的场景放在 GREEN-only 的 V87WaveHSeamGuardsTest 执行，与生产恢复同一函数。
  - 设备侧 GREEN（`--expect-pass`）：**11 个设备类全过、共 55 项通过**（目录 `phaseB-r5-wH-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**1 个 JVM 类 5 项通过**。
  - GREEN 说明：phaseB-r5-wH-green 以 --expect-pass 完整运行 11 个设备类（55 项，含 Wave C/D/G 迁移与 N2 部分偏好失败、N39 取消/断电既有测试回归）+ 1 个 JVM 类（5 项）首轮一次全过，外层严格断言退出码 0 与类数精确匹配（11/11、1/1）。
- **Wave I（N60 / N61 / N62 / N63 失败草稿与队列）**（提交 `5b7ca043dd1f54fb686dff601edf036140f64948`，覆盖 N60、N61、N62、N63）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wI-red`）：**9/9 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wI-red 首轮即在未改生产代码（84910c94）上一次编译通过并拿到 9/9 java.lang.AssertionError、0 崩溃：N63 纯文本提交后取消重复写入失败草稿 expected 0 was 1；N60 缺 1 个附件/全部附件/清单 JSON 损坏三种情况均静默创建快照并删失败草稿 expected 0 was 1；N60 重试未走队列复制导致清理原缓存后队列附件丢失；N61 并发 20 次重试产生 20 个快照 expected 1 was 20、入队后删除草稿失败再重试产生 2 个快照 expected 1 was 2；N62 输入新内容与离开页面取消恢复两种场景都在 A 尚未写入持久草稿前删除来源记录。
  - 辅助/seam 测试轨说明：跨 ViewModel 实例 DB 事务幂等、复制期间权限环境切换暂停保留草稿、明确确认部分附件后 PAUSED 落可读副本 3 项（其中跨实例与复制钩子用生产同一事务/钩子）放在 GREEN-only 的 V87WaveIGreenSeamTest 执行。
  - 设备侧 GREEN（`--expect-pass`）：**9 个设备类全过、共 50 项通过**（目录 `phaseB-r5-wI-green3`）。
  - GREEN 说明：首轮 GREEN（r5-wI-green）与第二轮（r5-wI-green2）均仅因新增 GREEN-only seam 测试源编译错误未执行任何测试（首写 permissionMode.value 赋值与 DAO getByConversation 猜测名、随后 settingsStore.permissionMode 实为 Flow 误用 .value），生产代码自首次 GREEN 编译起未再改动；；phaseB-r5-wI-green3 以 --expect-pass 完整运行 9 个设备类（50 项：新 9 项 RED 全转绿 + 3 项 seam + Wave E seam/queue/UI 既有回归 + HarnessAndQueueBugfix、V87WaveBGreenGuards、V85ReliabilityAndBackup、V87WaveAExistingApiRed）首轮实际执行即一次全过，外层严格断言退出码 0 且 9/9 类 ok。
- **Wave J（N64 / N65 / N69 与冻结上下文、权限单次捕获）**（提交 `d09622135fde9a565a46a6ee0e52940ab3b78741`，覆盖 N64、N65、N69）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wJ-red2`）：**4/5 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wJ-red2 在未改生产代码（5b7ca043）上一次编译执行：V87WaveFSeamGuardsTest 重写为非空精确断言后 1/1 失败，输出 expected:<[A.pdf, C.pdf]> but was:<[]>（直接证明空集选择退化时测试必失败、消除 vacuous pass，同时暴露快照清单漏掉检查点 A/C 的生产缺陷）；V87WaveJFrozenContextRedTest 中 N64（请求含后续 ONLY_B_731）、N65 CTX-01/02（expected [A,C] was [A,B,C] 混入 B 及历史窗口漏选）、N69（等长 FIRST→OTHER 仍复用旧远程 ID 只上传 1 次，expected 2 was 1）共 3 项业务断言失败，0 崩溃；合计 4/5 失败。；同轮第 5 项 CTX-04（快照后 C 文件被删时 executeScheduledTask 须返回 RESULT_UNKNOWN 且不启动运行）在基线代码上已被前置守卫返回 RESULT_UNKNOWN 而通过——未改测试去强行凑红，保留作回归守卫并在此如实说明。；首轮 r5-wJ-red 仅因测试源 N69 finally 块里把 container 误写为 c 导致编译失败（未运行测试、生产未改），修正该变量名后 r5-wJ-red2 得到上述干净 RED。
  - 辅助/seam 测试轨说明：T19 复制附件期间切换权限模式（冻结确认时权限、快照 PAUSED 与任务权限一致）、T20 任务等待期切换激活服务商（前置暂停 RESULT_UNKNOWN 且不启动 agent_runs）、CTX-03 检查点空附件选择无额外附件共 3 项在 GREEN-only 的 V87WaveJSeamGuardsTest 执行（T19 使用生产复制后钩子，与生产同一环境判断分支）。（勘误与最终口径校准：上一版括号注称“已在 Wave K 移除激活服务商相等性拦截、任务本就应绑定非激活服务商执行”表述有误，与 Wave K GREEN 说明第④条矛盾。Wave K 实际只移除了 Wave J 自加的外层任务状态改写守卫（该守卫曾把非快照任务外部 upsert 卡在 PENDING_CONFIRM）；`SendSnapshotManager.validate` 的 `checkActiveProfile=true` 从未被移除。最终语义统一为：无快照任务按原绑定服务商独立路由；有快照任务在切换当前激活服务商后按既有 `admit` 保守暂停返回 `RESULT_UNKNOWN`、0 条 `agent_runs`、保持 `PENDING_CONFIRM` 待确认；详见下方第六轮记录中的 T20 三态语义表与 `V87WaveJSeamGuardsTest` T20 最终断言。）
  - 设备侧 GREEN（`--expect-pass`）：**10 个设备类全过、共 37 项通过**（目录 `phaseB-r5-wJ-green2`）。
  - JVM 侧 GREEN（`--expect-pass`）：**2 个 JVM 类 43 项通过**。
  - GREEN 说明：首轮 GREEN（r5-wJ-green）10 个设备类中 9 类全部通过（含重写后的 N65 非空精确测试 V87WaveFSeamGuardsTest、N64、N69、CTX-04、T19、T20、V86LongContext、V6Acceptance、StrictAttachmentBudget、V87WaveFPersistTask 等回归），唯一 n65 测试第 183 行自加的 file 块计数按消息条数而非块数统计（两个 file 块位于同一条消息 contentBlocks，uploaded1 前一行已断言恰为 A/C 2 个文件）报 expected 2 was 1；；仅将该测试计数改为统计 file_id 块出现次数后，对最终代码完整重跑 r5-wJ-green2 全部 10 个设备类（37 项）+ 2 个 JVM 类（43 项）以 --expect-pass 一次全过，外层严格断言退出码 0 与类数精确匹配。
- **Wave K（N66 / N67 / N68 / N70 模型协议与文件回滚）**（提交 `565dd104ced8b7b62643269166ac6ac8f66046f2`，覆盖 N66、N67、N68、N70）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wK-red`）：**2/2 项断言失败**（崩溃标记见 notes）。
  - JVM 侧 RED（未改生产代码）：**9/9 项失败/错误**。
  - RED 说明：phaseB-r5-wK-red 首轮即在未改生产代码（d0962213）上跑出 JVM 9/9 失败（0 error）+ 设备 2/2 业务断言失败（0 崩溃）：N66 截断 JSON/数组/null 参数均被旧适配器替换成 {} 执行（工具执行计数 expected 0 was 1），path 传数字 123 违反 string 类型声明也直接执行；N67 仅 [DONE]、仅 usage、纯空白、仅 reasoning 四种响应全被旧 AgentEngine 记为 COMPLETED；N68 缺 index 两个不同 ID 调用合并为 1 个导致参数拼接（expected 2 was 1）；N70 同毫秒 UUID 字典序与系统时钟回拨把 A→B→C 排序颠倒导致正常回滚产生 1 次虚假 conflict（conflicts expected 0 was 1）。
  - 辅助/seam 测试轨说明：合法 {} 与合法 path 正常执行 + 错误反馈模型闭环、缺 index 单调用无 id 续片兼容、index 交错多调用分离、allowEmptyFinalResponse 显式允许空与 MODEL_ERROR 区分（JVM seam 4 项），T30 100 文件 1000 操作全量查询次数计数与耗时输出（设备 seam 1 项），以及 T19/T20/CTX-03（复用 Wave J 类并更新 T20 为最终 admit 语义）在 GREEN 测试轨执行。
  - 设备侧 GREEN（`--expect-pass`）：**14 个设备类全过、共 95 项通过**（目录 `phaseB-r5-wK-green2 + phaseB-r5-wK-t20-final-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**8 个 JVM 类 82 项通过**。
  - GREEN 说明：如实记录多轮中间过程（不冒充首轮一次全绿）：① phaseB-r5-wK-green 的 JVM 编译因新增 V87ProviderProtocolSeamJvmTest 把扩展函数 toHttpUrl 写成 Companion.toHttpUrl(it) 编译失败（0 测试执行，生产 main 已编译通过），设备侧 13 类中 12 过 1 败——失败 HarnessAndQueueBugfix.scheduledTaskFailureBeforeCommitNeverReusesOldCompletedRun 15s 超时，实证查出 Wave J 初版自加的 T20 守卫把非快照任务外部 upsert 卡在 PENDING_CONFIRM；；② 移除该自定义状态改写块后完整重跑 phaseB-r5-wK-green2：JVM 8 个类 82 项全部一次通过；设备侧 13/14 类通过（含 HarnessAndQueueBugfix 9/9 已修复转绿、N70 RED 2/2 转绿、T30 1/1 通过并输出 fullRunOpsQueries=1 与耗时指标），唯一未过的 V87WaveJSeamGuardsTest 是新 T20 测试夹具给强制 HTTPS 校验的自定义服务商传了 http://127.0.0.1 在 upsertProviderProfile 阶段被抛 IllegalArgumentException（未进入被测代码）；；③ 仅改测试夹具 baseUrl 为 https://127.0.0.1:${port} 后跑 r5-wK-jseam-green3，该 T20 测试进入 executeScheduledTask 发现既有 SendSnapshotManager.validate 本就带 checkActiveProfile=true（活动服务商切换时 admit 返回「活动服务商已切换…请重新确认服务商后发送」→ executeScheduledTask 返回 RESULT_UNKNOWN），而我们测试误断言期望离线 COMPLETED；；④ 将 T20 seam 断言对齐既有 admit 真实语义（快照任务切换激活服务商返回 RESULT_UNKNOWN 待重新确认、0 agent_runs、新端点 0 TCP 连接、任务保持 PENDING_CONFIRM）后，在 src/main 与 green2 构建完全未变的前提下，用 r5-wK-t20-final-green 同轮重跑 V87WaveJSeamGuardsTest（3/3 过）与 HarnessAndQueueBugfixInstrumentedTest（9/9 过）全绿；本 greenEvidence.device 为 green2 其余 12 个非重叠设备类 + t20-final-green 这 2 个设备类的并集（14 类全 ok），jvm 为 green2 的 8 类全 ok，生产 src/main 自 green2 构建后零改动。；T30 实测指标（来自 phaseB-r5-wK-green2 原始 am instrument 日志）：{"fullRunOpsQueries": 1, "newFullRollbackMs": 862.819, "oldPatternInMemSortLoopMs": 206.057, "files": 100}；同算法宿主机 JDK 纯排序/分组对照见 logs/t30-jvm-sort-bench.json（旧 100 次全量排序 14.711 ms vs 新一次排序+分组 0.360 ms，纯 CPU 口径不含磁盘/DB）。

**T01–T30 测试清单覆盖对照表**：

| 清单分组 | 覆盖实现与实测结果 |
| --- | --- |
| T01–T06（N58/N59 迁移故障注入） | 已覆盖：提交后标记 IOException 文件完整、移动后/标记前断电启动恢复、renameTo=false 保标记重试、DB 不可读 UNKNOWN 保留现场、损坏 JSON 标记保留、二次启动幂等 |
| T07–T14（N60–N63 草稿与队列） | 已覆盖：纯文本提交后取消不重复、缺 1/全部附件与损坏 JSON 拦截保留草稿、重试复制防缓存清理、并发 20 次重试与跨 VM 重试仅 1 快照、删草稿失败整事务回滚、恢复期间输入新内容与退出取消不丢原稿 |
| T15–T20、T27（N64/N65/N69/权限） | 已覆盖：空会话任务请求不含 ONLY_B_731 与后续附件、检查点 A/C 在可见/非可见历史均入请求且 B 不入、C 缺失拦截执行、复制期切换权限冻结 PAUSED、等待期切换激活服务商时快照任务经既有 admit 暂停返回 RESULT_UNKNOWN 待重新确认（0 模型运行、新端点 0 TCP 连接、任务保持待确认），非快照任务按绑定服务商路由、等长改内容重传新远程 ID |
| T21–T26（N66–N68 模型协议） | 已覆盖：Anthropic 参数截断/数组/null/path 数字类型拒绝执行并回错误反馈、合法 {} 与合法 path 正常执行；DeepSeek 仅 [DONE]/仅 usage/纯空白/仅 reasoning 判 EMPTY_RESPONSE 且费用账本保留队列暂停；缺 index 不同 ID 不混合、单调用无 id/index 续片兼容、index 交错多调用分离 |
| T28–T30（N70 回滚顺序与效率） | 已覆盖：同毫秒 UUID 逆序与系统时钟回拨按 rowid 因果序正确回滚；100 文件 1000 操作全量操作读取次数 == 1（由逐文件 O(F·R log R) 重排降为一次 O(R) 读取加按路径局部读取） |

**N65 变异/空集测试可信度证明（回应外部审查「如何保证测试能发现错误」）**：重写后的 `V87WaveFSeamGuardsTest` 在未改生产代码上实测失败输出为 `expected:<[A.pdf, C.pdf]> but was:<[]>`——即当附件选择实际退化为空集合时断言精确失败，空集相等的 vacuous pass 在数学上不再可能成立。
**N70 复杂度与实测指标**：原回滚在循环前 1 次加逐文件锁内各 1 次调用全量 `allRunOps(runId)` 并按 `(createdAt, id)` 在 Kotlin 侧 `sortedWith`，共 F+1 次全量拉取与排序，排序复杂度 $O(F \cdot R \log R)$、物化实体行数 $(F+1)R$；修复后全量 `allRunOps` 每轮回滚仅读取一次（计数器 `fullRunOpsFetchCountForTest == 1`），去掉 Kotlin `sortedWith` 改由 SQL `ORDER BY rowid ASC`（隐式 rowid 单调递增与写入因果序一致，不占实体列、不改 Room schema），逐文件在锁内改调 `getAllForPath` 只返回该路径 $r_i$ 行做局部过滤 $O(r_i)$（物化行数 $R+\sum r_i \le 2R$、0 次 Kotlin 全表排序）。精确上界：局部过滤合计 $O(R)$；前置 `anyCommittedEvidence` 预扫（典型短路 $O(R)$）与仅有 `runId` 单列索引下逐文件 SQL 按路径过滤的索引行访问最坏均为 $O(F \cdot R)$，故整体最坏 $O(F \cdot R)$，消去了 $\log R$ 排序因子，并消除随机 UUID 字典序乱序与时间戳回拨误判。 实测指标：{"fullRunOpsQueries": 1, "newFullRollbackMs": 862.819, "oldPatternInMemSortLoopMs": 206.057, "files": 100}。 **T59 扩展基准（第六轮，1000 文件 / 10000 操作）**：全量 DAO 读取次数 `fullRunOpsFetchCount = 1`，`restored = 1000 / failed = 0 / conflicts = 0`，回滚耗时实测 `7926.50 ms`（模拟器实测，受 IO 与宿主负载波动影响；修复前同基准基线首轮 `8022.51 ms`），`EXPLAIN QUERY PLAN` 实测逐路径查询为 `4 0 0 SEARCH file_operations USING INDEX index_file_operations_runId (runId=?)`（Room v11 冻结下保持仅 `runId` 单列索引、不加复合索引，故 `relativePath` 条件在索引结果集内过滤，整体最坏复杂度口径标为 `O(F·R)`，不能笼统标称严格 `O(R+F)`）。**§十三.D 表述口径校准**：本文关于回滚/迁移/队列/草稿“保留”“恢复”“不重复”等结论均限定在文中所列故障注入测试已覆盖的条件内（如标记写入失败、提交后回调异常、通过 `Error` 钩子模拟断电后重启 `recoverOnStartup`、协程可控挂起点取消、写文件/重命名失败、ABA 同键替换等）；历史测试日志中的断言原文仅作证据引用，不作超出已测故障矩阵的绝对硬件/内核级保证。

- **最终代码干净全量结果（脚本读取当前干净验证 summary.json）**：本轮 117 类全量首轮一次通过 **116/117** 类（首轮方法通过 526/527），首轮未一次通过类经独立复跑通过 0/1 类，最终覆盖 116/117 类（首轮与复跑分开记录）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

---

## 附：Antigravity 静态审查 BUG 边界修复与安全扩展记录（W1 / W2 / W3 / W4，TDD 先红后绿）

- **审查来源与拍板边界**：Antigravity 对第五轮修复后冻结版本 `37f4bbc1`（下载 `main.zip` 源码包）进行逐行静态审查，提出 BUG-1～21、ARCH-1、INAPP-1～5 及后续补充的第 6～8 节设计建议。本人拍板 **按既定硬边界修复可安全落地的代码问题并重新干净全量、冻结新 `FINAL_SHA`（取代第五轮 `37f4bbc1`）、刷新桌面原签名 APK 与课程 PDF/DOCX/MD（尚未上传 Canvas）**，并要求动态跟踪审查文档更新。本次纳入 BUG-1～11 与 BUG-13～21 共 **20 项代码 BUG**（脚本断言 `fixedItems` 中 `AG-BUG-*` 恰好等于该 20 项无重无漏），加上 Section 6 中安全的 Hook 管线、可选输出落盘与死循环检测、INAPP-2 的 CI 文案校准与 INAPP-1 的课程报告 AI 声明去聊天原话整改（在本地报告生成环节落实）。唯一跳过的代码项为 BUG-12（改 `exportSchema`/`AppDatabase`）。
- **四批修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - W1（BUG-1/2/3/4/11，凭据读取不丢、解压防爆、加密临时碎片清理、脱敏与 XML 防 XXE）：`af9525528378b49d1d8a1e79e131493b3f0b4922`；
  - W2（BUG-5/6/9/10/13，结构化 is_error 标记、message_stop 与预算关联、溢出友好错误、网页 UTF-8/实体/UA/DNS、无 index/id 槽位边界）：`c97ad22c8608115341e74cf39b42721834f00405`；
  - W3（BUG-7/8/15/16 与死循环检测、AgentHook 管线）：`16fa68e618bcfa4897d9729c16adb63cf7853395`；
  - W4（BUG-14/17/18/19/20/21 与 INAPP-2 CI 标签）：`c59bcc453150a380ccdaaa29637deb34daae8f04`。
- **Room v11 与构建配置硬约束（脚本自动断言通过）**：6 个 `@Entity`/`@Database` 定义文件、`app/build.gradle.kts` 与 `app/schemas` 目录相对基线 `5b4627d` **全部零差异**（`DALYOKO_DATABASE_VERSION = 11`、`exportSchema = false` 保持原样、未启用 R8、release 签名配置未变），零新增第三方 Gradle 依赖；`AppMessage`/`AgentEngine` 新增参数均为纯 Kotlin 默认值参数不进 Room schema。全程只对隔离包 `com.example.dalyoko.validation` 做测试与 `pm clear`，未调用真实付费模型 API；凭据存储键名 `daleko_secrets`/`KEY_ALIAS` 与西里尔 `Ё` 品牌展示名均保持不变。
- **W1（BUG-1 / BUG-2 / BUG-3 / BUG-4 / BUG-11）**（提交 `af9525528378b49d1d8a1e79e131493b3f0b4922`）：
  - 设备侧 RED（生产源码未改，目录 `phaseB-r6-w1-red + phaseB-r6-w1-red2`）：**2/2 项断言失败**。
  - JVM 侧 RED：**7/7 项失败**。
  - RED 说明：在未改生产代码（基线 37f4bbc1）上：JVM phaseB-r6-w1-red 两个测试类 7/7 全部为干净 AssertionError 失败（0 error）。其中 BUG-2 两处 ZIP 炸弹在受限子 JVM（readToMarkdown 场景 -Xmx64m、markdownToDocx 模板场景 -Xmx96m）上旧代码均真实抛出 java.lang.OutOfMemoryError: Java heap space 退出码 1，直接实证 readBytes() 先读后检导致 OOM；BUG-11 旧代码输出的 word/document.xml 实测含 U+FFFE；BUG-4 旧代码原样泄露 JSON 引号值、x-api-key 与非 sk- 前缀密钥及非 Users 路径。
  - RED 说明：设备 BUG-1：phaseB-r6-w1-red 第 1 项（损坏密文后 load）实测 AssertionError expected:<密文base64> but was:<null>（load 静默调 clear 把密文和 IV 都删掉并改版本号）；同轮第 2 项并发保存因 24 线程首次同时 KeyGenerator.generateKey 抛 ExecutionException: KeyPermanentlyInvalidatedException（并发 getOrCreateKey 无锁的真实表现）。随后仅在测试夹具加一行主线程预热密钥后于未改生产代码上重跑 phaseB-r6-w1-red2，第 2 项拿到干净 AssertionError：72 次并发保存版本号增量 expected:<72> but was:<71>（丢版本递增）。
  - seam/新增接口测试轨说明：KeyLoadFailureKind 分类查询接口、密钥失效分类纯函数、加密扫尾辅助严格边界（只删超 10 分钟同目标后缀临时文件，不误删新文件/其他目标/用户文件）、调用方密码数组不被修改、Android Expat 下 DOCTYPE 字节级拦截等 seam 测试在 GREEN 轨编写验证。
  - 设备侧 GREEN（`--expect-pass`）：**7 类全过、16 项通过**（目录 `phaseB-r6-w1-green3`）。
  - JVM 侧 GREEN（`--expect-pass`）：**6 类 26 项通过**。
  - GREEN 说明：首轮 r6-w1-green 与 r6-w1-green2 暴露出真实 Android 解析器差异：宿主机 JVM 26/26 已全过，但 Android 自带 Expat/Harmony DocumentBuilderFactory 对 SAX feature disallow-doctype-decl（以及部分参数实体/外部 DTD feature）抛 ParserConfigurationException，全强制成功会误拒正常 .docx（DocumentEngineInstrumentedTest 与 DocumentStudioInstrumentedTest 失败）。已改为「解析前字节级拦截 <!DOCTYPE/<!ENTITY（含 UTF-16）+ 尽力开启各 SAX 安全 feature 并仅记录实际生效项到 lastXmlAppliedFeatures + isValidating=false + EntityResolver 拒绝外部实体」三层防护。
  - GREEN 说明：最终 r6-w1-green3 带 --expect-pass 全过：JVM 6 类 26 项 + 设备 7 类 16 项全部 ok=True（src/main 与最终修复一致，首轮失败类已在本轮一起从头重跑通过，未沿用旧结果）。firstPassAllGreenOnFinalCode 如实标 False，原因是 r6-w1-green/green2 中间两轮 XML feature 策略调整。
- **W2（BUG-5 / BUG-6 / BUG-9 / BUG-10 / BUG-13）**（提交 `c97ad22c8608115341e74cf39b42721834f00405`）：
  - JVM 侧 RED：**9/9 项失败**。
  - RED 说明：在未改生产代码（基线 af952552）上一轮 phaseB-r6-w2-red 拿到 JVM 2 类 9/9 全部业务 AssertionError 失败（0 error）：BUG-5 成功日志文本以 ERROR: 开头被 Anthropic 请求错误标 is_error:true，中文审批拒绝文案反被漏标 is_error；BUG-6 仅发到 message_delta 断连被静默当成成功 ModelResponse 返回；BUG-13 两个无 index 无 id 工具调用被合并成 1 个槽位（参数拼接为 {"path":"a.txt"}{"path":"b.txt"}，expected 2 was 1）；BUG-9 addPoolBudget 与极端价格 previewEstimate 均抛裸 ArithmeticException: long overflow；BUG-10 截断点切中文字首字节产生 U+FFFD、数字 HTML 实体 &#65;&#x42;&#20013; 原样未解码、UA 仍为 DALYOKO-Harness/0.1。
  - seam/新增接口测试轨说明：AgentMessage 结构化 toolDurationMs 非空与 toolIsError 布尔语义、Anthropic 账本 AttemptContextElement logicalRequestId/parentAttemptId 写入核对、DeepSeek 无 index/id 单调用多片续传不拆分与 index 交错分离、WebFetch 安全 DNS 包装器拦截回环并放行公网 IP 等 seam 测试在 GREEN 轨验证。
  - 设备侧 GREEN（`--expect-pass`）：**2 类全过、9 项通过**（目录 `phaseB-r6-w2-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**15 类 130 项通过**。
  - GREEN 说明：phaseB-r6-w2-green 带 --expect-pass 一次通过：JVM 15 类 130 项（3 个新类 13 项 + 12 个既有回归类 117 项，含 DeepSeekApiTest 38、AgentLoopV3Test 11、UsageIntegrityTest 10 等）与设备 2 类 9 项全部 ok=True。在最终 W2 生产代码上首轮即全绿（firstPassAllGreenOnFinalCode=True）。
- **W3（BUG-7 / BUG-8 / BUG-15 / BUG-16 与死循环/Hook）**（提交 `16fa68e618bcfa4897d9729c16adb63cf7853395`）：
  - 设备侧 RED（生产源码未改，目录 `phaseB-r6-w3-red2 + phaseB-r6-w3-red4`）：**2/2 项断言失败**。
  - JVM 侧 RED：**6/6 项失败**。
  - RED 说明：未改生产代码上 RED 业务断言：JVM phaseB-r6-w3-red2 类 AgW3AgentLoopAndDiffRedJvmTest 4/4 干净 AssertionError（死循环同参同错与双工具交替错误均跑满 maxSteps 返回 MAX_STEPS 而非 TOOL_ERROR expected TOOL_ERROR was MAX_STEPS；大折叠 diff 头部总 added=160 被 parse 忽略重算可见数 expected 160 was 0；正文含行尾标记子串导致 parse 只剩 [alpha, ] 丢掉 gamma-changed）。设备 phaseB-r6-w3-red4：bug8 超时杀 shell 后 0.8 秒内心跳文件继续增长 size 52→78（AssertionError）；BUG-15 用基准实测在 JDK 25 与 Android ICU 都卡死的 ^(?:.*a){30}$（60 个 a+b），JVM phaseB-r6-w3-red4 2/2 AssertionError（1.5s 超时）与设备 bug15 同样 AssertionError（1.5s 超时，0 崩溃）。合并后 RED 轨 JVM 2 类 6/6 业务断言失败 + 设备 1 类 2/2 业务断言失败 = 8/8。
  - RED 说明：如实记录 RED 测试源迭代过程：r6-w3-red 首轮因测试漏 import diffTextLines 编译未执行（tests=0）且终端命令里 `# tag` 注释吞掉同行 `sleep 30` 使 shell 立即 exit=0（测试夹具自身断言 exit 含 timeout 失败）；r6-w3-red2 只修这两处测试源后 JVM 4/4 与设备 bug8 干净 RED。r6-w3-red3 用常见 `(a+)+$` 实测在 JDK 25（自动占有优化）与 Android ICU 上均未卡死而基线通过（未冒充 RED，日志保留在 phaseB-r6-w3-red3），经 Java 基准脚本实测改选真正抗优化的 `^(?:.*a){28..30}$` 后在 r6-w3-red4 拿到双端真实超时 RED。BUG-7 启动顺序因需新增内部就绪信号接口，在 GREEN seam 测试验证顺序与首值就绪，未伪造为未改代码上的断言 RED。
  - seam/新增接口测试轨说明：AgentHook 为本次新增扩展接口（旧代码无此类无法在未改代码编译），其 beforeTool 否决零执行、afterTool 输出落盘首尾摘要与 toolTruncated、onStop 回调、ToolDoomLoopDetector 成功重置不误报、正则守卫正反例与取消传播、BUG-7 awaitStartupRecoveryForTest 就绪后自定义 profile/demo 已加载、终端取消路径杀后台循环，均在 GREEN seam 轨验证并在此声明。
  - 设备侧 GREEN（`--expect-pass`）：**7 类全过、37 项通过**（目录 `phaseB-r6-w3-green-final`）。
  - JVM 侧 GREEN（`--expect-pass`）：**9 类 62 项通过**。
  - GREEN 说明：统一 GREEN 目录 phaseB-r6-w3-green-final 在完全相同的最终 W3 src/main 树上一次 --expect-pass 全过：JVM 9 类 62 项 + 设备 7 类 37 项 = 16 类 99 项全部 ok=True（含 V8BossAcceptanceInstrumentedTest 12 项子代理白名单验收、SubagentAndPrewarmInstrumentedTest、HarnessAndQueueBugfixInstrumentedTest 9 项、设置 UI 与宿主终端回归全过）。
  - GREEN 说明：中间轮次失败如实记录（因此 firstPassAllGreenOnFinalCode=False）：green 编译未过（补丁脚本重复插入 doomLoop 声明、正则 \d 转义与 ensureActive import）；green2 JVM 62 项全过但 isolated assemble 因测试缺 import AppContainer 未过；green3 设备回归类全过但终端两个子进程测试仍败——根因是 Android 36 进程实现为 java.lang.UNIXProcess，没有公开 pid() 方法且 p.javaClass 字段访问需遍历私有字段 pid（经 logcat 诊断确认 rootPid 取得后子进程 [2368,2369,2461] 全部成功清除），修正并去除临时日志后统一重跑 r6-w3-green-final 全绿。
- **W4（BUG-14 / BUG-17 / BUG-18 / BUG-19 / BUG-20 / BUG-21 与 INAPP-2）**（提交 `c59bcc453150a380ccdaaa29637deb34daae8f04`）：
  - 设备侧 RED（生产源码未改，目录 `phaseB-r6-w4-red2`）：**5/5 项断言失败**。
  - RED 说明：未改生产代码上一轮 phaseB-r6-w4-red2 即拿到设备 1 类 5/5 全部干净业务 AssertionError 失败（crashed=False，0 进程崩溃）：BUG-14 旧快照含不可写子目录时旧目录删除失败降级合并拷贝导致旧文件 locked/stale-locked.txt 残留混入新快照；BUG-19 无 host 的 https:// 未拦截甚至真的返回「已打开 https://」、笔记符号链接照样读出目标 17 字节内容、2 MiB 超大笔记直接全量读入返回长度 2097152；BUG-21 30 列表格单元格 StaticLayout 宽度被下限强制为 20px 超出列宽 colW=16px。
  - RED 说明：首轮 r6-w4-red 仅因测试引入项目未依赖的 androidx.test.uiautomator.UiDevice 编译失败（tests=0 未执行，生产代码未改）；改为标准 ACTION_HOME Intent 后未改生产代码跑出上述 5/5 业务断言 RED。
  - RED 说明：BUG-17（空目录 delete 返回值防御性检查与 Locale.US 格式化）、BUG-18（Compose remember 补 engine 键）、BUG-20（取消重抛与 loadModels 服务商切换竞态）因不易在未改代码上构造稳定非时序业务 RED 或涉及内部状态，按 GREEN seam/既有回归测试验证并在本说明中明示，未伪造为断言 RED。
  - seam/新增接口测试轨说明：工作区已有空目录恢复正常 happy path 与正常笔记读取、DeviceBridge.openApp 大写 HTTPS 前缀链接分支（launcher seam 零外跳验证）、正常表格/公式 PDF 导出、以及 BUG-17/18/20 对应的 WorkspaceBackupEngineReviewJvmTest、LatexAlignmentTest、V861UiAndSecurityInstrumentedTest、TrialV71SafetyInstrumentedTest 等回归在 GREEN 轨全量通过。
  - 设备侧 GREEN（`--expect-pass`）：**8 类全过、41 项通过**（目录 `phaseB-r6-w4-green + phaseB-r6-w4-green2`）。
  - JVM 侧 GREEN（`--expect-pass`）：**1 类 5 项通过**。
  - GREEN 说明：生产修复一次到位全部测试通过：设备 8 个类（phaseB-r6-w4-green2）与 JVM 1 个类（phaseB-r6-w4-green）全部 ok=True（src/main 在两轮间零改动，仅 seam 测试源码中 Markdown 公式字符串 `$x^2$` 未转义触发 Kotlin 插值导致首轮 isolated assemble 编译未执行，改测试字符串为 \$ 转义后设备全部通过；因此 firstPassAllGreenOnFinalCode 如实记 False）。
  - GREEN 说明：合并证据为 JVM 1 类 5 项 + 设备 8 类 41 项 = 9 类 46 项全部通过，同时覆盖 8 个既有回归类（DeviceBridge 6、LatexAlignment 3、V861ReviewFixes 5、DocumentEngine 3、TrialV71Safety 14、V861UiAndSecurity 2、WorkspaceBackupEngineReviewJvm 5 等）。

**未照搬项与边界原因对照表**：

| 条目 | 未改原因与替代处理 |
| --- | --- |
| BUG-12（`exportSchema`/`AppDatabase.kt` 与 `MIGRATION_10_11` 批大小） | 按用户确认边界保留 `AppDatabase.kt` 与 `app/schemas` 相对基线零 diff；迁移 10→11 为一次性升级路径，本轮不动以避免破坏 Room v11 零差异承诺。 |
| INAPP-2（开 R8 / 改 release 签名兜底） | 仅修正 `ci/android-ci.yml` 误导 R8 的文案；不启用 R8、不改签名配置以保住 `app/build.gradle.kts` 零 diff 和原证书覆盖升级兼容。 |
| INAPP-3（CI 放 `.github/workflows/`） | 推送凭据无 `workflow` scope，GitHub 会拒绝 workflow 路径 tree 写入；保留 `ci/android-ci.yml` 并在说明中写清手动启用方式。 |
| INAPP-4 / INAPP-5（品牌名、键名、封面姓名院系） | `DALЁKO`（西里尔 `Ё`）为既定双关品牌名予以保留；`daleko_secrets`/`KEY_ALIAS` 保持不变保护已存凭据；报告封面姓名与院系为课程评分标准明确要求；本地路径文件仅存本机不提交 git。 |
| ARCH-1 大文件拆分、只读工具并行执行 | 拆 2000 行级 ViewModel 与并行执行共享状态风险高、偏离本轮修复边界；`AgentEngine` 保留串行确定性以便严格维护 `tool_calls` 配对、审批顺序与 Steer 插话语义。 |
| Section 6 子代理放开检索白名单 | 不扩 `CHILD_TOOL_NAMES`：`V8BossAcceptanceInstrumentedTest` 明确断言子代理白名单不因功能迭代扩张，`ExecutionPolicy` 子代理工具集亦同步依赖该最小权限边界。 |
| Section 6 断点按步恢复 / 父子 Span 表列 / MCP 运行时 / Prompt Caching 显式断点 | 跨进程按步恢复与父子 Span 字段涉及新表列或复杂状态机；MCP 属于后续扩展专项；DeepSeek 服务端自动上下文缓存已自动生效，Anthropic `cache_control` 未改以免破坏现有 system 字符串契约。 |
| 第 7、8 节（扩展中心离线技能商店 / 插件工坊） | 两份章节均明标「设计建议，尚未实施」，属于用户指定排在本次修复交付之后再实施的插件市场新功能，故不混入本轮修复冻结。 |

**审查文档动态跟踪记录**：应本人要求，本轮在开发中持续监控外部审查文件 `debug_antigravity.md` 的 SHA-256 变化并保存逐版快照与 diff。开发期间观察到的版本演进为：v1（34537 字节）、v2（46518 字节）、v3（64962 字节）、v4（89498 字节）。冻结前最后一次观察到的文件字节数为 **89498**、SHA-256 为 `84487c5dc679bbbda0fd371ffda7fe0d63c4660401735638ff880b667bfc489d`。其中第 6 节（Harness 分析）中符合边界的项已在 W2/W3 落地；第 7、8 节插件市场/工坊设计按既定顺序放到本交付之后单独实施。
  - 核验说明：上述冻结前最后观察哈希与已完成动态纳入修复的版本一致（v4，第 1–8 节结构完整），冻结前经脚本复核未再出现新的 BUG 条目变更。
- **本轮干净构建首轮 Lint 拦截与闭环（如实记录，未进入仪器阶段）**：第一轮对代码提交 `c59bcc453150a380ccdaaa29637deb34daae8f04` 执行干净 `git archive --no-build-cache` 构建时 `:app:testDebugUnitTest` 通过，但 `:app:lintDebug` 检出 `FileSearchTools.kt` 中 `ArrayList.removeLast()` 绑定 Java 21 `SequencedCollection.removeLast()` 需 API 35（项目 minSdk 26）而报 `NewApi` Error，构建在 Lint 阶段中止、未进入隔离仪器全量阶段（原始日志见 `clean-archive-862b-build.log` 与本地记录 `review6-full-run-round1.json`）。修复为改用 API 1 即有的 `removeAt(stack.size - 1)`（本地增量 Lint 0 Error 已预验证），闭环提交为 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1`；本表与第五节全部数字均取自最终代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 上重新从头执行的完整干净构建与全新目录全量隔离测试，未沿用任何首轮部分结果。

- **本轮最终代码干净全量结果**：本轮 117 类全量首轮一次通过 **116/117** 类（首轮方法通过 526/527），首轮未一次通过类经独立 `pm clear` 复跑通过 0/1 类，最终覆盖 116/117 类（首轮与复跑严格分开记录，未写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

---

## 附：外部第六轮深度代码审查 N71–N84 与 T31–T60 修复记录（Wave L / M / N / O / P / R8 + EXT 分支同步修复，TDD 先红后绿与干净全量闭环）

- **审查来源与选定范围**：外部审查者对 GitHub `main` 的 `8f27c8eb4ebd3f54fc94cb53bdd594e1a0588aa6`（业务代码 `37638ad`）出具《DALYOKO 第六轮深度代码审查》（N71–N84 共 14 项、T31–T60 测试清单与若干架构建议）。本人拍板 **在 `main` 分支全修 14 项 N71–N84，并纳入 T45（`ComposerTrackedStateFlow` 的 `staged.update`/CAS revision）与 T46（持久任务创建防重复点击）、文档校准（T20 语义统一、N70 复杂度口径、§十三.D 绝对化措辞改为故障注入条件范围口径）、T60（`AgentApprovalUiInstrumentedTest` 偶发根因定位与连续独立运行）**，修完后重新干净 `git archive --no-build-cache` 全量验收、冻结新 `FINAL_SHA`（取代第六轮前冻结的 `8f27c8eb`）、刷新桌面原签名 Release APK（只放桌面、不装机、不发 GitHub Release、沿用原证书）与课程 PDF/DOCX/MD（新封面并新增案例 10（第六轮）与案例 11（R8/EXT 追加复核），另在第 7 节扩展中心独立分支同步 main 修复并修 EXT 项后单独刷新桌面独立试用包（不并入本评阅 main），评阅提交以本冻结版本为准）。按拍板排除的大项原因见本节末条。
- **分支与扩展中心边界**：feature/skill-marketplace 扩展中心分支已 merge 本轮 main 干净代码提交 ef754cb95faa 并修复 EXT 项（最终提交 72f342cc85f5 已推送远端核验），保持独立分支单独交付、单独桌面试用包，不合并进本次课程评阅 main。
- **六个 `main` 侧 TDD 波次提交（均已推送并脚本核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - Wave L（N71–N73 迁移 PREPARED 原文件保护、队列 SQL-only CAS 准入/终态保护与手动差异确认，T31–T38 及 T60）：`7074b187899cf05e00aba955db0175b875ac496c`；
  - Wave M（N74/N76–N78 与 T45/T46 输入框 revision、失败草稿生命周期/ABA、打断发送一致性、复核一致性与持久任务防连击）：`0a3a9477991487297d2bfc9223a4145852fb20b3`；
  - Wave N（N75/N79–N83 普通队列检查点附件、固定空根重绑、Schema 校验/流式匿名槽位/`toolIsError` 持久化与回放/全类别死循环检测，T47–T54/T58）：`fead9603e3ebaa52b43a6ca400005b8f4ef9e12a`；
  - Wave O（N84 试做跨存储日志化恢复、T59 千文件基准与 T20 注释对齐，T55–T57/T59）：`0585048ed74b7a5c5bd93eb2bdd3c5993b271aa3`；
  - Wave P（干净全量回归捕获的入队分支叶假暂停竞态修复与 c01 队列链闭环）：`c1976babde4dad45cb14984cc19a5ed2758f0959`；
  - Wave R8（追加外部复核 R8-BUG-1..4 与 LOW 1–8 安全/资源/准确性加固）：`ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（即本轮干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`）。
- **Room v11 与零依赖硬约束（脚本自动断言通过）**：6 个 `@Entity`/`@Database` 定义文件、`app/build.gradle.kts` 与 `app/schemas` 相对基线 `5b4627d` **零差异**（`DALYOKO_DATABASE_VERSION = 11`、`exportSchema = false`、表/列/索引与 `identityHash` 不变），零新增第三方 Gradle 依赖，release 签名配置与凭据存储键名 `daleko_secrets`/`KEY_ALIAS`、西里尔 `Ё` 品牌名与封面姓名院系均未改。本轮所有 DAO 改动（队列 CAS 条件 `UPDATE` 与 `TOOL_RESULT_META` 查询）均为 SQL-only `@Query` 方法，不进 Room schema；`TOOL_RESULT_META` 利用既有 `run_steps` 表存储版本化 JSON（`v=1`，按 `messageId`/`runId`/`toolCallId` 精确关联），不新增消息列。全程只对隔离包 `com.example.dalyoko.validation` 测试与 `pm clear`，未调用真实付费模型 API，未读取用户私密 token。11 份核心 RED 测试文件在冻结前已由脚本重新计算 SHA-256 并断言与正式 RED 记录逐字节一致。
- **Wave L（N71–N73 迁移恢复、队列状态机与手动复核差异确认，T31–T38 + T60）**（提交 `7074b187899cf05e00aba955db0175b875ac496c`）：
  - 设备侧 RED（仅含默认 `null` 空钩子的行为不变准备补丁，目录 `r7-wl-red-clean`）：10 项中 **9 项失败**（全部 AssertionError/ComparisonFailure，`assertionOnly=True`、`crashed=False`，T32 不同内容基线对照通过）；仪器端正式 RED 文件 SHA-256 与 GREEN 逐字节一致（`136b94b4e1c304b4a5e5df226fb5603f78eca3fd801fa0e02e4b5987b8e769c6`）。
  - 设备侧 GREEN：目录 `r7-wl-green1` **10/10 通过**（首轮一次通过）；后置差异确认新接口接缝测试 `R7WaveLConfirmSeamTest` 6/6 首轮通过（如实标注为接缝测试，不冒充 TDD RED）。
  - 定向回归：10 个相关既有类 10/10 全过（60 项，首轮全过，目录 r7-wl-regress1）。；T60 根因为夹具在 tearDown 新建 AppContainer 共享内存库后立即 db.close() 撞后台事务 endTransaction；改为单实例、等启动恢复、先卸载组合并 cancelAndJoin appScope 再关库；修后连续 30/30 次独立进程运行全过（summary passed=30/30）。
- **Wave M（N74/N76/N77/N78 草稿生命周期与输入框一致性 + T45/T46，T39–T46）**（提交 `0a3a9477991487297d2bfc9223a4145852fb20b3`）：
  - JVM RED/GREEN：目录 `r7-wm-red-jvm` **3/3 项 AssertionError 失败** → `r7-wm-green-jvm` **3/3 通过**（RED 还实证出 `tryEmit` 同样绕过代理漏增 revision，已一并修复；测试 SHA-256 字节一致）。
  - 仪器端主测试类 RED：目录 `r7-wm-red-inst` **10/10 项全部干净 AssertionError/ComparisonFailure 失败**（`assertionOnly=True`、`crashed=False`），测试文件 SHA-256 RED/GREEN 字节一致。
  - 如实披露夹具问题（不篡改锁定测试文件）：n78b fixture used text/plain on non-demo OPENAI_COMPAT which product TaskCoordinator.kt:273 intentionally rejects (only images allowed for non-DeepSeek non-demo). Kept byte-identical; corrected equivalent tests live in R7WaveMReviewParityTest (2/2 green). 该 9 项有效测试随后逐方法独立隔离运行 **9/9 全过**（且整类运行亦只失败该方法），`firstPassAllGreenOnFinalCode` 对该类记为 `false`。修正夹具后的等价复核一致性测试 `R7WaveMReviewParityTest`（真实 PNG 图片附件）在 `7074b18` 未修源码上取得干净 RED（`r7-wm-parity-red-official` 2/2 AssertionError）并在 GREEN 首轮 **2/2 通过**，测试文件 SHA-256 字节一致。
  - 当波全量 JVM 与回归：73 类 359 项 JVM 全过；15 个相关设备回归类 15/15 全过（82 项，首轮全过）。Wave M 过程出现 1 次缺 kotlinx.coroutines.cancel 导入编译失败（未执行测试）与 R7WaveMReviewParityTest 早期夹具的纯编译/夹具配置异常（未进入有效 RED 目标断言）均未计入 RED；正式 RED 目录分别为 r7-wm-red-jvm、r7-wm-red-inst、r7-wm-parity-red-official。
- **Wave N（N75/N79–N83 队列检查点附件、固定空根重绑、工具 Schema/匿名流式槽位/工具错误元数据/死循环，T47–T54/T58）**（提交 `fead9603e3ebaa52b43a6ca400005b8f4ef9e12a`）：
  - JVM RED/GREEN（零新钩子，纯现有 API）：`r7-wn-red-jvm-final` **9/11 项 AssertionError 失败**（T52 单调用续传与 T58 基准正对照通过）→ GREEN **11/11 通过**，测试 SHA-256 字节一致；最终代码全量 JVM 复验 **74 类 370 项 0 失败 0 错误**。
  - 仪器端 RED/GREEN（零新钩子，走真实 `vm.enqueueDraft()` 自动续发后最终 `ModelRequest` 的附件 `file_id` 块）：`r7-wn-red-inst-official` **5/6 项目标断言失败**（显式空检查点对照通过）→ `r7-wn-green-inst2` 与最终代码复跑 **6/6 通过**，测试 SHA-256 字节一致；另 21 个相关设备回归类 **21/21 全过（127 项，全部首轮通过）**。
  - T58 实测指标（2928 匿名片段 / 120011 字符，非严格微基准、含 JVM 波动）：锁定 SHA 正式 RED `377.73 ms`、堆增量约 `42.13 MiB` → 正式 GREEN `55.15 ms`、堆增量约 `13.14 MiB`（其余复跑耗时约 25–58 ms）。根因为旧热路径对每个匿名续片都先 `lastAcc.isCompleteJsonObject()` 全量解析增长中的字符串、后判参数头是否以左花括号开头（`O(n²)` 扫描）；现改为 O(1) 增量括号/字符串/转义状态并先判参数头左花括号前缀。
  - 过程修正如实记录：T52 初版含第 4 片会在旧逻辑末尾拼成非法 JSON 导致未执行而通过 RED，按审查原文最小边界（第 3 片后停止、B 恰为合法但串接的 'B-tail-A'）改为 3 片后重新取得干净 RED；T47–T48 初版测试手动重复调 drainer.drain 与 VM 自动 triggerDrain 撞车（夹具时序断言失败，未冒充目标 RED），改为直接验证自动续发后第 2 轮最终 ModelRequest 的附件 ID。相关编译失败迭代（未执行测试）均不计入 RED。
- **Wave O（N84 试做跨存储目录与增量一致性 + T59 千文件基准 + 文档与注释校准，T55–T57/T59）**（提交 `0585048ed74b7a5c5bd93eb2bdd3c5993b271aa3`）：
  - 设备侧 RED（仅含默认 `null` 空钩子补丁，目录 `r7-wo-red-inst`）：4 项中 **3 项失败**（T55 `ComparisonFailure` DB=V2/文件=V1 混搭、T56 恢复后正式目录仍缺失只剩孤儿目录、T57 新 V2 落位后 `.bak` 残留未清；`n84` 提交前失败对照通过，`assertionOnly=True`），测试 SHA-256 与 GREEN 字节一致（`8ae88f9a7e188de90a854d733375f778da94b2f7735757c9415219f3b00a8bdb`）。
  - 设备侧 GREEN：`R7WaveOTrialSnapshotRedTest` **4/4 首轮一次通过**，`R7WaveOT59RollbackBenchmarkTest` 与 `AgW4DeviceRedTest`（反射直调 `persistBranchSnapshotFiles`）同轮全过。最终代码 19 类试做/回滚定向回归 **19/19 全过（114 项，首轮全过）**。
  - 中间回归发现与闭环（如实记录）：定向回归首轮捕获既有 V7AcceptanceInstrumentedTest 在随机 UUID 目录 provider 夹具下 NPE：N84 新流程多次调用 branchFilesRoot() 得到不同目录导致回滚掉新 DB 行；修复为 TrialManager 实例内 by lazy 缓存一次根目录后，19 类 114 项全量定向回归从头重跑 19/19 首轮全过（不在定向旧结果上冒充）。 T60 已在 Wave L 完成根因修复与 30/30 独立复跑，本波次不重复改测试。
- **Wave P（干净全量回归捕获的队列链头假暂停竞态修复与 c01 闭环）**（提交 `c1976babde4dad45cb14984cc19a5ed2758f0959`）：
  - 干净全量首轮暴露与未强行冻结披露：Wave O 代码提交 0585048 的首次干净全量（原目录 full-instrumented-r7-final 原样留档、结果 JSON 另备份）中：干净归档 --no-build-cache 构建、JVM 74 套件 370 项 0 失败与 Lint 0 Error 均通过；隔离仪器 114 类首轮严格整类通过 112 类、首轮方法 516/518 项通过，严格整类最终覆盖 112/114 类。两个未覆盖类中：① V85ReliabilityAndBackupInstrumentedTest.c01 在首轮与复跑均以 TimeoutCancellationException（25 s）失败，定位为 enqueueDraft 将运行任务自身消息落库导致的 currentLeafId 前推误判为“分支位置已变化”而把队首 B 置为 PAUSED 的潜伏竞态（此前各波定向回归未选中该长场景，单独复现 3/3 卡住）；② R7WaveMRedTest 仅 n78b 夹具方法按既定产品门禁失败（Wave M 起已披露的夹具缺陷）。本人未在 0585048 上强行冻结，而是先按 TDD 修复该真实竞态并推送 Wave P 提交，再对 Wave P 从头重跑干净无缓存全量（目录 full-instrumented-r7-final2）。
  - 确定性 TDD RED（生产侧仅默认 `null` 空钩子 2 行，目录 `r7-wavep-red-clean`）：2 项中 **1 项目标断言失败**（`org.junit.ComparisonFailure`：运行中任务自身完成推进 currentLeafId 不得把排队项误判为“分支位置已变化”而暂停（否则阻塞整个队列链） expected:<[QUEU]ED> but was:<[PAUS]ED>；手动切分支正对照 `enqueueDuringRealManualBranchSwitchStillPausesItemPositiveControl` 通过；`crashed=False`、`timedOut=False`）。测试 SHA-256 与 GREEN 字节一致（`7de9dc63aa114fb2b249d7a313abf2a019b699e3cf23ef29fd4dc493626a943d`）。
  - GREEN（目录 `r7-wavep-green1`）：`R7EnqueueBranchRaceRedTest` **2/2 首轮通过**，`V85ReliabilityAndBackupInstrumentedTest` 整类 **10/10 首轮通过**（含原失败 `c01`）。
  - 强化压测与回归：原 `c01` 在修复代码上连续 **20/20 次独立进程**全过、新竞态测试类连续 **10/10 次独立进程**（每次 2 项）全过；16 个队列/切分支/上下文压缩相关回归类 **16/16 首轮全过（93 项）**；`R7WaveMRedTest` 在最终代码整类仍仅 `n78b` 失败、其余 9 项逐方法独立运行 **9/9 全过**；全量 JVM **74 套件 370 项 0 失败 0 错误**。
  - 修复机制：新增 `branchSwitchSeq` 单调计数（仅在 4 处显式分支切换入口——`select`、上下文压缩写新分支、编辑器检查点写新分支、`jumpToSourceMessage`——以奇偶序保护前后包裹递增），`enqueueDraft` 比较稳定计数而非裸 `currentLeafId`（`branchSeqAfter != before.branchSeq`），使运行中任务自身的用户/助手消息落库不再误判为手动切分支，同时保留真实手动切分支暂停保护。
  - 过程记录：测试首次准备有 1 次纯编译失败（钩子位于 ui.chat 包而测试位于 harness 包漏 import，未执行测试，不计入 RED）；正式 RED 生产侧仅默认 null 空钩子 2 行新增。run_targeted_r7.py 的 assertionOnly 正则以方法括号后空格分隔为假设，AndroidJUnit 输出 1) method(fqcn) 紧接换行使其误标 False；已按原始日志逐行解析核验唯一异常类型为 org.junit.ComparisonFailure（AssertionError 子类）并另存 verified-red-summary.json，原始日志未改。
- **Wave R8（第六轮后外部追加复核：R8-BUG-1..4 与 LOW 1–8 安全/资源/准确性加固）**（提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`）：
  - 审查来源与范围：外部复核者确认前序 BUG 项修复有效后提出 R8-BUG-1..4（终端进程树/外部 kill 泄漏与无条件 sleep、ReDoS 预检重复与漏判误判、Docx DTD 扫描 CDATA 误判与 UTF-32 绕过及内存放大、试做目录删除软链与权限问题）与 8 项 LOW 打磨、2 处报告错字。本人拍板在 `main` 全修 R8-BUG-1..4 与 LOW 1–8 并修正报告模板错字。
  - 纯 JVM TDD（锁定测试文件 `R8HardeningJvmRedTest.kt`）：正式 RED 目录 `r8-jvm-red-locked` 7 项中 **6 项 AssertionError 失败**、0 error（溢出截断正对照通过，`assertionOnly=True`）→ GREEN `r8-jvm-green1` **7/7 首轮通过**；SHA-256 RED/GREEN 字节一致（`6a8b9321eeb1741a7307251e0d1c67b41b8eaad5558033924c945659fdcb4287`）。
  - 设备端 TDD（锁定测试文件 `R8DeviceHardeningRedTest.kt`）：正式 RED 目录 `r8-inst-red1` 6 项中 **5 项失败**（`assertionOnly=True`、`crashed=False`、`timedOut=False`，ApiKeyStore 瞬时异常正对照通过）→ GREEN `r8-inst-green1` **6/6 首轮通过**；SHA-256 RED/GREEN 字节一致（`bbf471d5823e4c1964e8db0f3a09a947969a9b02d8072a00944e4664b3dd6e33`）。
  - 定向回归与全量 JVM：JVM 回归批 5 类 37 项全过（含 `-Xmx64m`/`-Xmx96m` 子进程 Zip 炸弹内存上限测试）；设备回归第一批 10 类 51 项、第二批含密钥/诊断类 6 类全部首轮通过；最终代码全量 JVM **76 套件 379 项 0 失败 0 错误**。另写明确标注为非 RED 的后置补充验证测试 `R8LowSanitizerPostSeamJvmTest` 与 `R8LowPostSeamInstrumentedTest` 覆盖脱敏细项与导出目录占用失败分支。
  - 中间回归缺陷与闭环（如实披露）：第一轮 GREEN 中间回归 r8-jvm-reg1 捕获我初版 readZipEntryLimited 改用 ByteArrayOutputStream 倍增扩容在 -Xmx96m 模板 Zip 炸弹子 JVM 中超限检查前膨胀到 64MB 导致 OOM（AgW1DocAndSanitizerRedJvmTest 1 项失败）；立即改为 64KB 定页直读累积（每页严格按 maxBytes 剩余额度封顶）+ 达上限 1 字节探测即抛 IllegalArgumentException（累积峰值严格 ≤ maxBytes、炸弹路径零二次结果拷贝），随后 JVM 5 类与设备批从头重跑全部首轮全过（r8-jvm-reg2 5 类 38 项、r8-inst-green1 10 类 51 项、r8-inst-reg2 6 类全部通过）。本项中间回归缺陷与闭环如实披露，未计入 RED。
  - 过程准备与夹具修正记录：RED 前准备补丁仅在 TerminalTool 加默认关闭的外部 kill 工厂/活性判断参数与两个 AtomicInteger 计数器、在 ApiKeyStore 加默认 null 的 prefs/keyForLoad 测试接缝（生产默认路径与基线行为一致）。纯编译未计入 RED 的迭代：JVM 测试 cdataXml 字符串拼接 .toByteArray 优先级括号漏加（1 次）；spill 测试夹具构造非法工具名 '../evil
ame' 被 ToolSpec 既有正则拒绝抛 IllegalArgumentException（夹具在进 SUT 前失败，修正为合法工具名后重跑正式 RED）；spill 断言预期数笔误 4 写成 5（锁 SHA 前修正后重跑正式锁定 RED r8-jvm-red-locked）；后置非 RED 测试 R8LowPostSeamInstrumentedTest 字段名 message 改为 reason（纯编译失败，属后置测试非 RED）。另有两项纯行为清理无独立 RED：DeepSeekApi 冗余 .also 去除（由 R7WaveNProtocolRedJvmTest 与全量 JVM 覆盖）与 mkdirs 结果检查（导出临时目录失败分支由后置测试 R8LowPostSeamInstrumentedTest 覆盖、迁移路径由迁移回归类覆盖）。报告模板中 Myer→Myers、超时→超时的两处错字已在报告生成脚本 build_report_final.py 直接修正，README 原文已是 Myers 无该错字。
  - LOW 1–8 逐项处理与验证：L1：AgentHook.truncatesToolOutput 默认 false，ToolOutputSpillHook 覆写 true；AgentEngine 仅在真实截断/溢出钩子替换时标 toolTruncated=true；同时消除 doomHaltReason!!（局部不可变 haltReason 智能转换）；L2：ToolOutputSpillHook 文件名加入 call.id SHA-256 前 4 字节 hex + 实例随机 6 hex + 自增序号，safeToken 过滤 spec.name 与 call.id；L3：ApiKeyStore.load 改 catch (e: Exception)，保留 InterruptedException 中断恢复与 KeyLoadFailureKind 分类，Error 不再吞掉；L4：DiagnosticSanitizer 支持 C:/ 与 C:\ 单层路径、行尾未闭合引号 Authorization/x-api-key 脱敏、单引号保持单引号占位且 URL 不被误切；L5：ChatQueueDrainer.computeManualEnvironmentDiffs 对 sha256Hex 返回 null（读取异常）显示“读取失败，无法核对内容”而非“内容已修改”，仍 fail-closed；L6：DeepSeekApi 删除 slotKeyByIndex/slotKeyById getOrPut 后冗余 .also 回写；L7：build_report_final.py 模板两处 Myer/超时改为 Myers/超时（冻结后重新生成 PDF/DOCX/MD 生效）；L8：ChatBackupExportService 导出临时目录 mkdir 结果检查返回 ok=false；FullMigrationEngine 4 处目录创建结果检查。
- **本轮最终代码干净全量结果**：干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（`app/` Git tree `49569a002682d029254fd75579ce5884d603e381`，与最终 README 冻结提交 `app/` 树逐字节一致，冻结提交仅改 `README.md` 与 `docs/reports/RELEASE-8.6.2-verification.md`）；`git archive` 独立短路径目录 `--no-build-cache` 构建（`testDebugUnitTest` + `assembleDebug` + `assembleRelease` + `lintDebug`）Gradle 退出码 `0`、JVM 共 `379` 项 0 失败 0 错误、Lint `0 Error / 33 Warning`；隔离包全量仪器测试：本轮 117 个测试类首轮一次通过 **116/117** 类（首轮执行 527 项、通过 526 项），首轮未一次通过类 1 个经独立 `pm clear` 复跑通过 0 个，最终覆盖 116/117 类（首轮与复跑严格分开记录，未把复跑写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

**T31–T60 测试清单覆盖对照表（脚本已逐行断言所引测试方法在源码中真实存在）**：

| 编号 | 审查清单用例 | 对应测试类与方法 | 实测覆盖要点 |
| :--- | :--- | :--- | :--- |
| T31 | PREPARED 中断原目录同名同哈希文件保留 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t31_preparedPowerLossOriginalSameHashFileMustSurvive`） | PREPARED 标记写入后模拟断电，同名同哈希原文件未删且哈希一致保留 |
| T32 | PREPARED 中断同名不同内容文件保留 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t32_preparedPowerLossDifferentContentFileMustSurvive`） | 同名不同内容原文件保留（同时在 RED 基线通过，作正对照） |
| T33 | 移动工作区前抛 IOException 原目录不变 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t33_preparedIOExceptionBeforeMoveMustNotDeleteOriginalSameHashFile`） | 移动前 I/O 异常不触发按迁移包哈希删原文件回滚 |
| T34 | 自动准入期间用户取消 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t34_cancelDuringAutoAdmitValidationMustNotEnterAdmittedOrStartModel`） | 校验后提交前挂起取消：快照保持 CANCELLED、模型请求 0 次、不入队 |
| T35 | 校验期间清空全部队列 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t35_clearAllQueueDuringAutoAdmitMustNotStartAnyDeletedTask`） | 两条队列在准入校验期被清空：两条均保持 CANCELLED、模型请求 0 次 |
| T36 | 用户删除后发生提交前失败 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t36_preCommitFailureAfterUserRemoveMustNotReinsertDeletedQueueRow`） | 已删除队列行不被提交前失败回调重新插入，状态保持 CANCELLED |
| T37 | 手动发送前同 Profile 修改 endpoint | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t37_manualResendWithChangedEndpointMustRequireDiffConfirmBeforeOverwritingOrSending`） | 端点变更未确认前不覆盖 baseUrl、不发送；另接缝测试验证确认后更新发送与二次变化拦截 |
| T38 | 演示任务切换为真实环境 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t38_demoQueuedTaskManualSendIntoRealEnvMustRequireExplicitCostReview`） | demo=true 切真实环境未经显式费用/环境复核不发送、原 demoMode 不先被覆盖 |
| T39 | 复核窗口生成期间输入新正文 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t39_reviewWindowNewTextKeepsBInComposerAndPersistsB`） | A 发送成功且输入框与持久草稿均为新正文 B（另 t39b 覆盖 staged.update 附件不被清/混发） |
| T40 | 输入框有新正文时打断发送失败 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t40_interruptFailureNewTextDoesNotMixOldAttachments`） | 保留新正文 B 且不混入旧附件 A，原 A 整体转存失败草稿列表 |
| T41 | 输入框有新附件时原任务失败 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t41_interruptFailureNewStagedOnlyDoesNotMixOldText`） | 保留新附件 B 且不混入旧正文 A，原 A 完整保留在失败列表 |
| T42 | 失败草稿恢复期间真实销毁 ViewModel | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t42_realViewModelStoreClearDuringRestoreKeepsDraftRecoverable`） | 真实 ViewModelStore.clear() 触发 onCleared 后持久存储仍含完整 A |
| T43 | 纯附件失败草稿所有文件失效 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t43_pureAttachmentFailedDraftMissingFilesAndCorruptKeepOriginalRows`） | 纯附件全失效与清单损坏原记录均保留，原文件名线索不丢 |
| T44 | 重试复制期间删除 A 并用同键写入 B | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t44_retryCopyABASameKeyReplaceDoesNotSendAOrDeleteB`） | ABA 同键替换：不生成 A 队列快照、不删除 B 行、不删 B 附件 |
| T45 | staged.update 增删附件 revision 变化 | `app/src/test/java/com/example/dalyoko/ui/chat/ComposerTrackedStateFlowJvmTest.kt`（方法含 `stagedUpdateAddAndRemoveBumpsRevision`） | 纯 JVM 验证 update/compareAndSet/emit/tryEmit 与仪器端 vm.staged.update 均递增 revision |
| T46 | 持久任务创建期间重复点击 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t46_doubleTapPersistentScheduleCreatesOnlyOneTask`） | 连击 3 次只生成 1 个持久任务且不并发进入创建临界区 |
| T47 | 检查点 A、C 普通队列纯文本消息 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t47_queuePlainTextWithCheckpointACIncludesBothInFinalModelRequest`） | 自动续发第 2 轮最终模型请求 file_id 恰为 A、C 两个附件块且不含 B |
| T48 | 检查点 A、C 普通队列新增 D | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t48_queueNewDraftDWithCheckpointACIncludesACDInFinalModelRequest`） | 最终模型请求恰含 A、C、D 三个附件且不含 B；另 n75 测试防后加检查点附件混入 |
| T49 | 固定空根任务重新绑定凭据 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t49_rebindFixedNullRootTaskPreservesNullBranchAndDoesNotAbsorbFutureMessages`） | branchLeafId 与快照 expectedLeaf 保持 null，执行计划不吸收未来消息 |
| T50 | Anthropic 起始 input 为 null | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t50_anthropicStartInputExplicitNullRejectedToolExecutionsZero`） | content_block_start input:null 不退化为 {}，工具执行 0 次、toolIsError=true |
| T51 | path:null 或 paht 拼写错误 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t51a_filesListOptionalPathExplicitNullRejectedNotExecuted`） | path:null 与 paht（t51b）均被真实 FileListTool 拦截 0 执行；enum/上下限/长度/嵌套/数组递归校验（t51c） |
| T52 | 多个缺索引工具调用匿名交错续传 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t52_interleavedIndexlessAnonymousFragmentsMustNotMixArgsOrExecuteWrongBatch`） | 第 3 片边界整批拒绝执行 0 次且全部 toolIsError=true；单调用续传与 index 交错正对照（t52b）兼容 |
| T53 | 成功工具正文以 ERROR 开头 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t53_toolErrorMetaConsistentAcrossTaskCenterWireReplayAndSimulatedRestart`） | 当轮工具成功、任务中心已返回、下轮回放与重启回放 toolIsError=false，JVM 验证 Anthropic is_error=false |
| T54 | 相同非法参数重复出现 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `n83_t54_invalidArgsAlternatingKeyOrderHaltsBeforeMaxSteps`） | 字段顺序置换语义等价签名在 4 次内死循环终止（TOOL_ERROR 非 MAX_STEPS）；缺工具/用户拒绝同测 |
| T55 | 试做增量数据库提交后写文件失败 | `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveOTrialSnapshotRedTest.kt`（方法含 `t55_postDbCommitSnapshotWriteFailureNoMixedDbV2FileV1`） | DB 与持久目录版本一致不混搭，分支进入 RESULT_REVIEW/FAILED 待核对态 |
| T56 | 试做旧目录移走后断电 | `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveOTrialSnapshotRedTest.kt`（方法含 `t56_powerLossAfterOldDirMovedStartupRecoversConsistentAndIdempotent`） | 断电后启动恢复重建可读正式目录并清理孤儿目录，两次恢复幂等 |
| T57 | 新目录提交后清理旧目录前断电 | `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveOTrialSnapshotRedTest.kt`（方法含 `t57_powerLossAfterNewDirMovedBeforeBackupCleanupStartupKeepsV2AndCleansLeftovers`） | 识别有效 V2 正式目录、清理遗留 .bak 旧目录、DB 保持已提交版本且二次恢复幂等 |
| T58 | 大参数分成大量匿名流式片段 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t58_largeArgsManyAnonymousFragmentsPerformanceMetrics`） | 2928 片 / 120011 字符逐字符精确还原，记录耗时与堆增量指标 |
| T59 | 文件回滚 1000 文件、10000 条操作 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveOT59RollbackBenchmarkTest.kt`（方法含 `t59Rollback1000Files10000OpsRecordsQueriesTimeAndQueryPlan`） | 全量读取 1 次、1000/1000 恢复 0 失败 0 冲突，记录耗时与 EXPLAIN QUERY PLAN |
| T60 | 工具审批 UI 连续独立运行 | `app/src/androidTest/java/com/example/dalyoko/harness/AgentApprovalUiInstrumentedTest.kt`（方法含 `fun filesEditApprovalShowsLineDiffPreviewInsteadOfRawJson`） | 根因定位为夹具多 AppContainer 后台事务撞 db.close；修复后 30/30 次独立进程连跑全过 |

**T20 持久任务与服务商环境三态语义表（与源码注释、测试和 UI 提示统一）**：

| 情况 | 代码路径 | 执行 / 暂停结果 |
| :--- | :--- | :--- |
| 1. 无快照历史任务（`task.snapshotId == null`） | 跳过快照 `admit` 分支，按任务原 `providerProfileId` 构造计划 | 按原绑定服务商独立路由执行，不要求当前激活服务商相同，也不自动改发到切换后服务商 |
| 2. 有快照任务，等待期切换当前激活服务商 | `executeScheduledTask` → `admit(fixedBranchAnchor=true)` → `validate(checkActiveProfile=true)` | 保守暂停返回 `RESULT_UNKNOWN`、0 条 `agent_runs`、新端点 0 请求，任务保持 `PENDING_CONFIRM`、快照转 `PAUSED` 待复核 |
| 3. 有快照任务，原绑定服务商配置/凭据/演示/权限版本变化 | 同上 `admit` → `validate` 环境核对 | 同样保守暂停返回 `RESULT_UNKNOWN`、0 模型运行、保持待确认；可经显式「按当前环境重绑」刷新环境冻结值（保留原 `branchLeafId` 空根）后再确认执行 |

- **按拍板未做的大项与原因**：按本人拍板排除的大型新功能/重构并记录原因：①建议五 Run Inspector 运行详情审计（新增跨表审计 UI 与导出脱敏体系，属新平台功能而非本轮缺陷修复）；②建议六拆分 ChatViewModel 为 9 个控制器（大重构在冻结前会扰动已修复行为面，本轮以行为修复与发送复核/草稿路径收敛为主）；③§十二 统一崩溃恢复中心（需统一各模块恢复决策模型与新页面，属独立功能里程碑）；④§十二/插件市场相关仅第 7 节离线技能扩展中心已在独立分支 feature/skill-marketplace（最终 72f342cc85f5）完成并单独试用，按既定边界不合并进本轮冻结 main，第 8 节插件工坊不在本轮实施。建议七大规模 100 次固定次数 stress 属工程建议而非课程要求；本轮已采纳其更关键的『可控挂起点/CompletableDeferred 闸门替代纯 sleep 猜时序』原则编写新增竞态测试。

**R8-BUG-1..4 与 LOW 1–8 覆盖对照表（`main` 侧）**：

| 编号 | 范围 | 修复要点 | 测试证据 |
| :--- | :--- | :--- | :--- |
| R8-BUG-1 | Terminal 进程树清理 | killProcessTree 条件二次扫描、execute 单次 CAS 树杀与 synchronized 互斥；killPidSafely 仅对仍存活非僵尸 pid 回退外部 kill 且 waitFor(150ms) + 三流关闭 | R8DeviceHardeningRedTest#r8Bug1*（RED 目标失败→GREEN 6/6） |
| R8-BUG-2 | ReDoS 预检与字符类解析 | 删除重复 if；classFirst 深度/前导 ] 状态栈；scanGroupInnerFlags 跳过转义与字符类；公共前缀交集法识别 (a|a)/(a|aa) 且不误伤 (ab|cd)/(ab|ac) 与转义量词 | R8HardeningJvmRedTest#r8Bug2*（2 项 RED→GREEN） |
| R8-BUG-3 | Docx DTD 预扫描与解压内存 | 按 BOM/首字节识别 UTF-32LE/BE、UTF-16LE/BE、UTF-8 码元直读扫描（零 String 拷贝），跳过 CDATA 与注释；readZipEntryLimited 定页直读严格按 maxBytes 封顶+1 字节探测 | R8HardeningJvmRedTest#r8Bug3* + AgW1DocAndSanitizerRedJvmTest |
| R8-BUG-4 | Trial 目录删除 | Files.isSymbolicLink 先判软链只删链接不跟随目标；ownerOnly=true 目录先授权再 O(N) file.delete() | R8DeviceHardeningRedTest#r8Bug4* + AgW4DeviceRedTest + V7Acceptance |
| LOW-1..8 | 低优先级打磨与错字 | toolTruncated 由 truncatesToolOutput 钩子标记；spill 文件名哈希+实例标签+序号；ApiKeyStore catch(Exception)；脱敏路径/未闭合引号/单引号；哈希读取失败文案；去冗余 also；mkdir 结果检查；报告 Myer→Myers、超时→超时 | 锁定 RED + R8LowSanitizerPostSeamJvmTest / R8LowPostSeamInstrumentedTest（后置非 RED） |

**EXT 分支同步与 EXT-BUG-1/2 闭环（独立分支 `feature/skill-marketplace`，不并入课程评阅 `main`）**：

- **EXT-CRITICAL-1（分支落后 `main`）已解决**：采用 merge 方式将干净验证的 `main` 代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（含 Wave P 与 Wave R8 全部生产修复）合并进 `feature/skill-marketplace`（git merge（非 rebase 不改写远端历史；原分支基线 5aba0582 与 main 代码提交均为祖先，REST fast-forward 推送）），脚本已断言：① `main` 该代码提交是分支最终提交 `72f342cc85f5b68e981c467a3c610a40ab81adfd` 的祖先；② `main` 全部 11 份锁定 RED 测试文件在分支与 `main` 之间逐字节零 diff；③ 分支 Room v11 与构建配置相对基线 `5b4627d` 同样零 diff；④ 远端分支已核验 SHA == `72f342cc85f5b68e981c467a3c610a40ab81adfd`。
- **EXT-BUG-1（启用并发与错误处理）**：`enable` 读-判-写关键段以互斥锁串行并在锁内重读状态；`userSkillNamesProvider` 不再 `runCatching` 吞异常——`CancellationException` 原样上抛，其他 I/O/读取异常 fail-closed 返回非空中文原因且不启用；`conflictReason` 仅在对方 `enabledEffective == true`（真正有效启用）时拦截并提示已保留先启用命令（对方 `NEEDS_REVIEW`/`HOST_UNSUPPORTED` 不再假占用）。测试证据：ExtConflictParityJvmTest 的 extBug1NeedsReviewOtherParityAllowsCommandEnable 与 extBug1HostUnsupportedOtherParityAllowsCommandEnable 在未修生产代码 b8c0ca58 上 2/2 真冲突 RED → GREEN 2/2（SHA 字节一致）；ExtAuditHardeningJvmRedTest 的并发 TOCTOU、I/O fail-closed、取消传播等 7 个有效方法在最终代码逐次独立 7/7 通过（另 2 个漏 add(B) 的夹具方法按上面披露保留原样）。
- **EXT-BUG-2（目录与提示词边界加固）**：资产目录读取改为有界流式读取（超过 `MAX_CATALOG_BYTES` 即拒绝，流式接缝后置测试非 RED）；目录字符串字段拒绝 Unicode 双向控制/格式符（`U+202E` RLO、`U+200E` 等 FORMAT 类）与除制表/换行外的控制字符；`ExtensionCatalogParser` 与 `renderExtensionPrompt` 双层拦截/转义正文中的闭合标签逃逸（普通正文仍原样保留一次，既有测试契约不变）。测试证据：ExtAuditHardeningJvmRedTest 的 extBug2CatalogRejectsBidiOverride…、extBug2CatalogRejectsTemplateClosingTag…、extBug2RenderPromptNeutralizesClosingTag… 在 RED 断言失败，GREEN 全部通过；ExtensionStreamBoundPostSeamJvmTest（后置非 RED）验证流读取恰停在 maxBytes+1 字节。
- **EXT 分支测试与独立桌面试用包**：分支 JVM 锁定测试 `ExtAuditHardeningJvmRedTest` 在合并基线 `b8c0ca58` 上正式 RED 8/9 项 AssertionError 失败（正对照 1 项通过，0 error）。GREEN 阶段发现该类有 **2 个方法夹具漏写 `repo.add(B)`**，在 RED 时被“请先添加该扩展”早退挡住未真正测到冲突分支（夹具前置缺陷，RED 假阳性如实披露）：锁定测试文件未改（SHA `740e3eddf145b6f2040d7c4592cdce495addd708c39be55647f0bf73ea58fca9`），最终代码整类为 **7/9**（`firstPassAllGreenOnFinalCode=false`），其余 **7 个有效方法逐次独立 Gradle 运行 7/7 通过**。另写补齐 `add(B)` 的等价 `ExtConflictParityJvmTest`（2 项，测试文件 SHA-256 `47911f00b3807264866ed11cf9b4e4c45832c611ef57b536dbc894e42232dd86` RED 与 GREEN 字节一致）：在未修生产代码 `b8c0ca58` 上取得 **2/2 AssertionError RED**（脚本断言失败信息含“已保留/重名”冲突提示且不含“请先添加”，证明真走到 `conflictReason`），GREEN **2/2** 通过；流式有界目录读取后置接缝测试（非 RED）2/2 通过。分支全量 JVM 共 **82 套件 407 项**（跳过 2 项）：原始失败 **2 项**、错误 0 项，失败项恰为上述 2 个已披露夹具方法，**除这 2 个已披露夹具方法外其余全部 0 失败（0 error）**；分支隔离包设备回归 **10/10 类 53 项全部首轮独立进程通过**（覆盖分支 4 个扩展设备测试类：ExtensionMarketExistingApiRedTest、ExtensionSection75AcceptanceInstrumentedTest、ExtensionReviewFullTextUiRedTest、ExtensionCenterUiInstrumentedTest；以及 main 的队列链/回滚/审批/原子替换回归类：R7EnqueueBranchRaceRedTest、R7WaveLRedTest、R8DeviceHardeningRedTest、V85ReliabilityAndBackupInstrumentedTest、AgW4DeviceRedTest、R7WaveMReviewParityTest）。分支最终提交 `72f342cc85f5b68e981c467a3c610a40ab81adfd` 已推送到远端 `feature/skill-marketplace`（未合并进 `main`）；桌面独立试用包 `DALYOKO-8.6.2-extension-center.apk` 已由该分支提交重新打包（SHA-256 `547c4dc1e4067df813d0cce435b6b87953ab711c3995afbd38498834aedc4413`、大小 16808532 字节、证书 `96e067ed...` 与 `main` 原签名一致，非 debuggable，未装机、未发 GitHub Release），与桌面 `DALYOKO-8.6.2-release.apk`（`main` 冻结正式试用包）分开命名、互不覆盖。
