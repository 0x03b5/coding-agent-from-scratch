# AGENTS.md

## 项目定位

本仓库是**从零手写到生产级 Coding Agent 的渐进式多语言学习项目**（`coding-agent-from-scratch`），通过多语言对照实现，直观理解现代 Coding Agent / LLM Agent 的核心工作机制。

## 核心原则

1. **教学优先、保持最小化**
   - 代码以清晰、易读、方便单步断点调试为首要目标。
   - 避免过度工程化、无必要的设计模式或提前引入暂不需要的复杂架构。
2. **按分支区分协议实现方式（零 AI 框架）**
   - `stage-1-basic-loop`、`stage-2-multi-protocol`、`stage-3-tools-approval` 分支：不引入 AI 框架与模型厂商 SDK，直接基于基础 HTTP/JSON/SSE 手写协议交互，便于看清底层细节。
   - `main` 及 `stage-4-*` 起各演进分支：依然**不引入** Spring AI、LangChain 等高层 Agent 框架，保持自研薄 `AgentLoop` 100% 可控，但使用各语言官方 OpenAI / Anthropic SDK，补齐重试、超时、Token 统计、审计日志等接近生产环境的能力。
3. **分阶段分支开发约定（硬性要求）**
   - `stage-1` ~ `stage-N` 为按能力演进的冻结学习分支，`main` 为持续演进的最新生产主线：
     1. `stage-1-basic-loop`：Mini Agent 起步：最小单轮 Agent Loop 与基础工具调用
     2. `stage-2-multi-protocol`：多协议适配（OpenAI Chat / Responses / Anthropic）、多轮对话与 SSE 流式输出
     3. `stage-3-tools-approval`：文件 / Shell 工具、工作目录沙箱与权限审批
     4. `stage-4-session-context`：官方 SDK 迁移、可观测性与审计、Session 持久化、上下文压缩与 Token 预算监控
     5. `stage-5-events-hooks`：事件总线、插件机制与 Hook
     6. `stage-6-mcp-subagent`：MCP、SubAgent 与任务调度
     7. `stage-7-acp-server`：实现 ACP Server，接入外部 Coding Agent 客户端
     - `main`：持续合入最新已验证的生产演进阶段（官方 SDK + 自研核心）
   - **每个新阶段必须创建并切换到独立的新分支**，禁止在旧阶段分支上直接覆盖实现，保证初学者可以按分支顺序由浅入深切换对比学习；验证通过后再同步推进 `main`。
   - 每个阶段分支须同步覆盖全部四个语言模块（`java-agent`、`go-agent`、`ts-agent`、`python-agent`），在各模块与根 `README.md` 中清晰总结「与上一阶段的区别与强化点」，经全语言离线演示与单元测试验证后按模块清晰提交。
   - 未明确要求时，不要越级堆砌后续阶段的功能。
4. **安全默认边界**
   - 在实现明确的权限审批与安全限制前，示例工具仅提供受控、只读操作（如 `list_files`、运行时版本查询），不要默认开放任意 Shell 命令执行。
   - API Key 仅通过环境变量读取，禁止写入代码或配置文件。

## 仓库结构

各语言模块位于仓库根目录、彼此独立，但保持相近的核心概念与 CLI 体验，便于跨语言对照学习：

- `java-agent/`：Java 25 实现（Maven）
- `go-agent/`：Go 1.22+ 实现
- `ts-agent/`：TypeScript（Node.js 24+）实现
- `python-agent/`：Python 3.10+ 实现

## 测试与本地模型约定

- 每个模块优先提供**离线演示模式**和**无需外部 API Key 的单元测试**（模拟响应或本地回环 HTTP），保证随时可运行和单步调试。
- 真实模型联调默认对接本机 Splash 服务（`http://127.0.0.1:18354/v1`，模型 `local/qwen4`），同时支持通过 `--base-url` / `--model` 或 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY` 切换为 Ollama、LM Studio、vLLM 等任意兼容本地服务。

## 本地偏好文件

如果仓库根目录存在 `AGENT.local.md`，**请先阅读并遵循其中的开发者个人偏好**（包括不同语言模块的代码复杂度、注释风格与完善程度要求）。
