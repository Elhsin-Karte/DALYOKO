# 测试方法与验收标准

本文说明本仓库自动化测试的分层、隔离包全量执行方法、指标口径以及哪些事项尚未被测试证明。当前版本 8.6.2。

## 1. 测试分层

| 层级 | 位置与工具 | 覆盖范围与真实性边界 |
|---|---|---|
| JVM 单元测试 | `app/src/test/`，JUnit4 + `MockWebServer`（`testImplementation`）+ 纯 Kotlin 对象 | 价格/Token/缓存计算、账本预留结算与对账、防溢出与残缺 usage、LCS 分段与回放性质、文档编解码、加密备份、400 题题库与 7 状态评测、8 维 600 题多策略对照、错误指引分类。使用模拟 usage/假 Provider，**不证明真实模型质量**。 |
| 隔离包仪器测试 | `app/src/androidTest/`，`-PisolatedTest=true` 生成 `com.example.dalyoko.validation` | 真实 Room（内存库/迁移测试框架/文件库）、真实 `TaskCoordinator`、`ChatViewModel`、`AgentEngine`、`DalyokoBackupEngine`、三层新引擎、`DeepSeekExportImporter` 与 Compose UI 测试。外部 HTTP 全部由 `127.0.0.1` `ServerSocket` 本地回环服务器承接，断言服务端实际收到的 HTTP 请求数、multipart 文件 SHA-256 与 JSON `file_id` 列表。 |
| 覆盖安装与迁移矩阵 | 专用脚本两步法 + `DatabaseMigrationTest` + `MigrationMatrixInstrumentedTest` | `adb install -r`（同签名不卸载）前后跨进程读写真实持久化 DB 验证数据保留；Room v1–v10 各版本起点非破坏升级至 v11、哈希回填与重复启动幂等。 |
| 压测与负载实测 | 百万字演练类 + 1 GiB 低压缩附件类（各自独立进程） | 百万字验证分片/分支/备份结构与恢复（哨兵回显只证明流程覆盖）；1 GiB PRNG 随机二进制验证低压缩率下流式 IO 哈希一致、内存有界与耗时。 |

## 2. 为什么逐类 `pm clear` 隔离包执行

历史实测发现：把 66 个测试类串在同一进程或虽用独立进程但不清磁盘应用数据时，一旦某个含 Compose/窗口渲染的类遭遇 ART `HardwareRenderer` 回收看门狗超时崩溃（`ReferenceQueueDaemon timed out`），进程被直接杀死，`finally` 不执行，残留在磁盘 DataStore 的 `demo_mode_enabled=true` 或 `files/workspace` 文件会污染后续所有类的行为（例如正式工作区测试读到 demo 工作区 `AGENTS.md`）。

因此本仓库全量验收采用：
1. 构建安装隔离 APK 后执行 `./gradlew.bat --stop`（停掉主机 Gradle 守护进程释放内存）。
2. 对源码中提取的所有列首顶层含 `@Test` 的 `class`（脚本用二分归属把每个 `@Test` 对应到类并断言 0 遗漏）逐类执行：
   - `adb shell pm clear com.example.dalyoko.validation`（脚本硬编码断言包名以 `.validation` 结尾，输出必须为 `Success`；**绝不对正式包 `com.example.dalyoko` 执行此命令**）；
   - `adb shell am instrument -w -r -e class <FQCN> com.example.dalyoko.validation.test/androidx.test.runner.AndroidJUnitRunner`；
   - 原始输出完整保存到日志文件，解析 `OK (N tests)` / `Tests run` / `FAILURES!!!` / `Process crashed`。
3. 首轮未通过的类在首轮全部结束后，再各做一次 `pm clear` 与独立进程原样复跑；首轮与复跑统计**分别如实记录**在 `summary.json` 中，报告里同时写明首轮通过率与最终按类覆盖率，不把复跑通过伪装成首轮全过。

### 长跑模拟器稳定性与运行器加固（8.6.1 长跑实测教训）

- 在 x86_64 主机上连续跑数十个含 Compose 界面的测试类并多次 `pm clear` 强杀进程后，模拟器默认（宿主 GPU 加速）渲染栈可能出现图形合成卡死（表现为 `bootanimation`/`composer3-service` 高占用、`load average` 超过 90、PackageManager 报 `Can't find service: package`），测试进程收到 `INSTRUMENTATION_ABORTED: System has crashed` 后模拟器重启。只读检查原始日志并单独复跑被中断的测试类，确认是环境/图形驱动状态问题而非业务断言失败。
- 长跑全量测试建议用软件渲染、足够 vCPU 核数并关闭动画冷启动模拟器（如 `emulator -avd ... -cores 4 -memory 2048 -gpu swiftshader_indirect -noaudio -no-snapshot-save -no-snapshot-load`），并保证宿主机有足够空闲物理内存。实测若只给模拟器 2 核，冷启动后 `system_server`/`gms` 后台活动造成 CPU PSI 压力 >90%，会把测试进程饿在 `Application.onCreate` 类校验阶段甚至拖出 SystemUI ANR 弹窗（弹窗抢焦点会导致 Android 10+ 剪贴板读取被拒 `ClipboardService: Denying clipboard access ... not in focus`）。开跑前应关闭动画（`window/transition/animator_duration_scale=0`）与后台自动同步，并等待 `/proc/loadavg` 1 分钟负载降到较低水平再逐类执行。
- 全量运行器实现要点：
  - 使用 `Popen` 把 `am instrument` 标准输出直接重定向到日志文件句柄（不用管道 `subprocess.run`——子进程被杀后若有句柄残留会导致管道 EOF 永久等待），超时时用 `taskkill /F /T /PID` 杀整棵进程树（单类默认 900 s，1 GiB 负载类 1800 s）。
  - 识别 `INSTRUMENTATION_ABORTED`、`System has crashed`、`Process crashed` 与 `timedOut` 为失败（不可判成通过）。
  - 每次 `pm clear` 前检查 `sys.boot_completed == 1` 与 `service check package` 包含 `found`，失败带退避重试；确认 `.validation` 包存在，缺失时才重新安装隔离 APK（绝不触碰正式包 `com.example.dalyoko`）。

## 3. 测试指标口径（避免误读）

- **JVM 计数**：运行前删除 `app/build/test-results/testDebugUnitTest`，防止编译失败时误读旧绿色 XML；统计所有 `TEST-*.xml` 的 `tests`/`failures`/`errors`/`skipped` 与失败计数并核对 Gradle exit code。
- **严格预算验收**：不仅看是否抛异常，更断言本地回环服务器收到的 HTTP 请求数为 **0**，且输入框草稿字符串逐字相等、暂存附件列表相等、暂存磁盘文件仍存在。
- **D01 勾选附件验收**：100 个不同字节文件只勾选 #93 与 #97，断言本地服务器 `/files` 上传次数 == 2、服务端从 multipart 提取的字节 SHA-256 == 本地文件 SHA-256、其余 98 个附件 DB `remoteFileId` 仍为 null、模型 `/chat/completions` 请求体 `file_id` 集合恰好等于这 2 个。
- **跨分支污染口径**：
  - 早期 `BenchmarkReport.crossBranchContaminationCount` 在 `runBenchmarkEvaluation` 中实现为 `BRANCH_ISOLATION` 类别 `!correct` 的题数（包含未命中的错题，不全是值泄露）。
  - 新语义对照实验（`LongContextSemanticBenchmark`）中 `branchLeakage` 明确定义为 **`BRANCH_FACT` 答案中包含平行分支禁用值的题数比例**，口径单一清晰。
- **离线基准与真实模型区分**：400 题与 600 题评测的 `summarize` 不接触题目、`answerer` 不读取 `acceptedAnswers/forbiddenAnswers`，所有分数由真实评分器判定；但这只验证评测框架与上下文组装管线，README/报告必须标注「离线合成、非真实付费模型效果」，真实费用项标 `N/A` 不编金额。

## 4. 性能与负载测量口径

- 性能测量在 2 GB RAM、x86_64 模拟器离线执行：记录 Room 搜索延迟样本的最小/中位/最大值、百万字路径重建耗时、100 次分支切换平均耗时与起止 Java 堆/PSS（PSS 含原生与图形内存，不等同纯 Java 堆）；冷/热启动用 `adb shell am start -W` 记录原始 `LaunchState`/`TotalTime`/`WaitTime`（仅任务前置未新建 Activity 时 `LaunchState: UNKNOWN` 且无有效新建 `TotalTime`，如实区分）。
- **实测值与参考目标分开报告**：评审给出的冷启动 ≤2s、热启动 ≤500ms 等只是建议参考目标；若模拟器实测超出目标，如实列「实测值 > 参考目标（未达标，模拟器环境）」，绝不把目标值写成实测值。
- 1 GiB 附件测试前用 `StatFs` 检查可用空间（需 ≥7.5 GB 才执行），测试后清理源文件/备份 zip/恢复出的文件与临时目录并核对磁盘空间恢复。

## 5. 当前未被测试覆盖证明的事项

- 真实付费模型 API 的流式行为、真实文档解析 token 量、真实扣费与缓存命中率，以及真实模型 5/10 次压缩后的记忆质量；
- 多台 ARM64 真机（低内存老机、国产定制 ROM、平板）兼容性；
- 真机锁屏 10 分钟生成、Wi-Fi 切移动网络、真实运营商弱网、系统 OTA 升级；
- 数小时连续真机运行的长期内存曲线；
- GitHub Actions 云端工作流实际运行（模板在 `ci/android-ci.yml`，启用方式见 `ci/README.md`）。
