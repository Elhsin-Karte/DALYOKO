# 模型服务商兼容性矩阵与验证状态

本文如实区分「代码已实现」「本地离线/回环测试已验证」「真实付费 API 已验证」三个层次。**截至当前版本（8.6.2），本项目自动化测试从未调用真实付费模型 API**，下表「真实付费 API 实测」栏全部为「未实测」，不得以回环测试通过推断真实服务商行为已验证。

## 1. 服务商接口能力现状

支持的接口方言（`ProviderType`）：
- `DEEPSEEK`（内置 DeepSeek 官方接口，`DeepSeekApi` SSE + `/files` 文档上传）；
- `OPENAI_COMPAT`（自定义 OpenAI Chat Completions 兼容 HTTPS `baseUrl`）；
- `ANTHROPIC`（Anthropic Messages API `WireDialect` / 适配层）。

API Key 按 profile 隔离存于 Android Keystore 加密存储；非当前 profile 的 Key 不会发送给该服务商。自定义服务商地址强制 HTTPS（回环测试地址只在测试构造中注入）。

## 2. 功能矩阵（按当前代码与离线/回环测试证据填写）

| 功能项 | DeepSeek | OpenAI 兼容服务 | Anthropic Messages |
|---|---|---|---|
| 普通非流式/流式聊天代码路径 | 已实现；本地回环 SSE 与假 Provider 测试通过 | 已实现；JVM `MockWebServer` / 回环测试覆盖 | 已实现；JVM `MockWebServer`（含 `max_tokens` 等 `stop_reason`）覆盖 |
| 流式输出与中途取消 | 已实现流式 delta 与 `call.cancel()`；回环/离线测试通过 | 已实现；回环测试覆盖 | 已实现；回环测试覆盖 |
| 思考/推理内容字段 | `reasoningContent` 解析与展示（回环覆盖） | 依具体兼容服务商字段支持情况而异 | thinking 块解析（离线测试覆盖） |
| 工具调用解析与配对 | 已实现并测试（含半工具调用截断补齐不执行） | 已实现通用 tool_calls 解析与配对修复 | 已实现 tool_use/tool_result 转换与配对 |
| 工具调用并发与多步循环 | 自研 `AgentEngine` 循环（离线假模型覆盖多工具、审批、拒绝） | 同自研循环；具体服务商并发限制未实测 | 同自研循环；真实多 tool_use 块未付费实测 |
| 上下文窗口与截断 `finishReason` | `length` → `TRUNCATED`（MockWebServer SSE `finish_reason=length` 单测覆盖） | 按响应 `finish_reason` 映射（模拟数据覆盖） | `stop_reason=max_tokens` → `TRUNCATED`（MockWebServer 覆盖） |
| 文档附件上传（`/files`） | 代码实现 + 严格预算上传前拦截（回环 HTTP multipart 与 SHA-256 测试通过） | 非 DeepSeek profile 文档上传有限制（`TaskCoordinator` 提示不支持时拦截）；不同 OpenAI 兼容服务商文件接口差异大，未逐一适配实测 | 无 DeepSeek 式 `/files` 路径；按对应内容块处理（真实文件接口未实测） |
| 图片输入 | 图片以 base64 `image_url` 块发送（离线编码/模拟模型覆盖；`deepseek-flash` 图像模型映射按代码逻辑） | 按模型视觉能力；错误指引提示换支持视觉模型 | 内容块转换（离线测试覆盖） |
| 费用估算与结算 | 人民币预留—结算账本、价格规则/自定义价格与汇率换算（离线模拟 usage 测试覆盖） | 价格目录与自定义价格规则按 profile 匹配（离线测试覆盖） | 缓存 token 分项与 usage 缺失待核对（离线测试覆盖） |
| 异常返回与错误分类 | 401/402/429/上下文超限/断网等有错误指引映射（字符串/状态码模拟测试覆盖） | 同上（真实服务商错误体格式可能不同，未实测） | 同上（真实错误格式未付费实测） |
| **真实付费 API 实测（真实模型名/日期/结果）** | **未实测**（需用户本人填 Key 并明确授权） | **未实测**（需用户本人填 Key 并明确授权） | **未实测**（需用户本人填 Key 并明确授权） |

## 3. 为什么「OpenAI 兼容」不等于全部模型行为一致

即使接口宣称兼容 OpenAI，以下行为也可能因具体服务商与具体模型而异，不能仅凭 `ProviderType` 假设旗下所有模型相同：
- 流式 chunk 分片大小、空 delta、结束标记（`[DONE]`）是否存在或是否伴随 usage；
- 思考内容字段名（`reasoning_content` / `reasoning` / 其他自定义字段）与多轮回传要求；
- 工具参数流式片段拼接、并行 tool_calls 的顺序或索引字段缺失；
- usage 中缓存命中/创建 token 字段名称，或根本不返回完整 usage（此时账本按设计进「待核对」而不是伪造 0）；
- 附件/图片能力（同一服务商不同模型是否支持 vision/PDF 差异很大）；
- 限流响应（HTTP 429）与余额不足（HTTP 402 / 自定义错误码）的具体 body 文本；
- 客户端断连后服务端是否仍完成生成并计费（账本对此保留 `PENDING_REVIEW`/`RESERVED` 占用并在重试前提醒可能重复计费，但最终真实账单仍以服务商控制台为准）。

## 4. 用户自行做真实验证的安全方法

1. 由用户本人在 App「设置 → 服务商设置」输入自己的 Key（不要发给任何人或写进配置文件提交）。
2. 先用很小预算上限开启「预算与费用账本」中的每日/单任务上限，发送一条短纯文本测试连接与模型切换，确认账本状态与服务商控制台扣费一致。
3. 再逐项验证取消、工具调用、附件上传（注意严格预算模式会按设计拦截无法预估上界的附件）与错误提示；每次异常断网后在账本查看是否出现「待核对」记录并手动核对服务商账单。
4. 若要测试长对话真实记忆质量，可将 App 接入真实模型后使用 `LongContextSemanticBenchmark` 的题库与对照策略跑小样本实验，记录模型全名、日期、参数与费用；未经授权代理不会代跑付费测试。
