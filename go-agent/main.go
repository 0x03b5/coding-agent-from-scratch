package main

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

// runDemo 在临时目录中运行离线演示（无需 API Key），展示第六阶段与第七阶段完整闭环：
// 1. 拉起内置纯 Go MCP stdio 服务端，完成真实 JSON-RPC 2.0 initialize -> tools/list -> mcp__demo__word_count 调用；
// 2. 结合默认插件（SafetyGuardPlugin + SecretRedactorPlugin），验证 read_file 密钥自动脱敏；
// 3. 通过 run_parallel_tasks 有界并发调度 2 个隔离的只读 SubAgent，汇总 Token 用量并发布 subagent_start/subagent_end 事件；
// 4. 展示 /mcp、/tasks、/plugins、/usage 与事件总线时间线，并优雅关闭 MCP 子进程；
// 5. 启动 Stage 7 ACP v1 回环演示（io.Pipe()），跑通 initialize -> session/new -> session/prompt（流式+双向权限审批）-> session/list -> session/load -> session/close。
func runDemo() error {
	tmpDir, err := os.MkdirTemp("", "go-agent-demo-*")
	if err != nil {
		return err
	}
	// defer 类似 Java 的 try-finally，函数退出时自动清理临时演示目录。
	defer func() { _ = os.RemoveAll(tmpDir) }()

	helloPath := filepath.Join(tmpDir, "hello.txt")
	helloContent := "Hello from stage-6-mcp-subagent!\nDEMO_API_KEY=sk-demo-9876543210abcdef\nMCP stdio + SubAgent 并发调度演示。\n"
	if err := os.WriteFile(helloPath, []byte(helloContent), 0o644); err != nil {
		return err
	}
	designPath := filepath.Join(tmpDir, "design.md")
	designContent := "# Stage 6 Design\n- MCP stdio JSON-RPC 2.0 client\n- Isolated SubAgentRunner with recursion guard\n- Bounded TaskScheduler (default=3, max=5)\n"
	if err := os.WriteFile(designPath, []byte(designContent), 0o644); err != nil {
		return err
	}

	exePath, err := os.Executable()
	if err != nil {
		return fmt.Errorf("获取当前可执行文件路径失败: %w", err)
	}

	eventBus := NewEventBus()
	hookRegistry := NewHookRegistry()
	pluginManager := NewPluginManager(eventBus, hookRegistry)
	pluginManager.Register(SafetyGuardPlugin{})
	pluginManager.Register(SecretRedactorPlugin{})

	// 通过真实跨进程 stdio 连接内置 Demo MCP Server（零外部运行时依赖）。
	mcpManager := NewMcpManager(tmpDir)
	defer func() { _ = mcpManager.Close() }()
	if _, err := mcpManager.ConnectServer("demo", McpServerConfig{
		Command:        exePath,
		Env:            map[string]string{"GO_AGENT_MCP_DEMO_SERVER": "1"},
		TimeoutSeconds: 10,
	}); err != nil {
		return fmt.Errorf("演示连接内置 MCP 服务失败: %w", err)
	}
	mcpManager.RegisterTools(pluginManager)

	var auditMu sync.Mutex
	var auditEvents []AuditEvent
	auditLogger := func(ev AuditEvent) {
		auditMu.Lock()
		auditEvents = append(auditEvents, ev)
		auditMu.Unlock()
	}

	demoApprover := func(req ApprovalRequest) ApprovalDecision {
		fmt.Printf("[审批演示] 工具: %s %s | %s\n", req.ToolName, req.Risk.Label(), req.Summary)
		return Deny
	}

	store := NewSessionStore(DefaultSessionDir(tmpDir))
	sessionID := "demo-stage6"

	parentAgent := Agent{
		Protocol:         "chat",
		Model:            "offline-demo",
		WorkspaceRoot:    tmpDir,
		Approver:         demoApprover,
		AuditLogger:      auditLogger,
		SessionID:        sessionID,
		SessionStore:     store,
		MaxContextTokens: 4000,
		KeepRecentTurns:  2,
		EventBus:         eventBus,
		Hooks:            hookRegistry,
		Plugins:          pluginManager,
	}

	runner := NewSubAgentRunner(&parentAgent, nil)
	runner.CompleteFactory = func(spec SubAgentChildSpec) Complete {
		childStep := 0
		return func(history []Object, _ Emit) (Reply, error) {
			childStep++
			if childStep == 1 {
				if spec.Task.Role == "research" {
					return Reply{
						Calls:      []Call{{ID: spec.Task.ID + "-c1", Name: "read_file", Args: Object{"path": "design.md"}}},
						Items:      []Object{{"role": "assistant", "content": "读取 design.md"}},
						Usage:      Usage{InputTokens: 90, OutputTokens: 25, TotalTokens: 115},
						DurationMs: 12,
					}, nil
				}
				return Reply{
					Calls:      []Call{{ID: spec.Task.ID + "-c1", Name: "list_files", Args: Object{}}},
					Items:      []Object{{"role": "assistant", "content": "列出工作区文件"}},
					Usage:      Usage{InputTokens: 85, OutputTokens: 20, TotalTokens: 105},
					DurationMs: 11,
				}, nil
			}
			toolOut := str(history[len(history)-1]["content"])
			summary := fmt.Sprintf("[%s:%s] 工具只读检查完成：%s", spec.Task.ID, spec.Task.Role, truncateRunes(collapseWhitespace(toolOut), 80))
			return Reply{
				Text:       summary,
				Items:      []Object{{"role": "assistant", "content": summary}},
				Usage:      Usage{InputTokens: 110, OutputTokens: 30, TotalTokens: 140},
				DurationMs: 14,
			}, nil
		}
	}
	scheduler := NewTaskScheduler(runner, defaultMaxConcurrency)
	pluginManager.Register(SubAgentPlugin{Scheduler: scheduler})

	step := 0
	parentAgent.Complete = func(history []Object, _ Emit) (Reply, error) {
		step++
		switch step {
		case 1:
			calls := []Call{
				{ID: "demo-1", Name: "mcp__demo__word_count", Args: Object{"text": "MCP stdio JSON-RPC 2.0 works in pure Go"}},
				{ID: "demo-2", Name: "read_file", Args: Object{"path": "hello.txt"}},
			}
			return Reply{
				Calls:      calls,
				Items:      []Object{{"role": "assistant", "content": "先调用 MCP word_count 工具并读取 hello.txt"}},
				Usage:      Usage{InputTokens: 140, OutputTokens: 40, TotalTokens: 180},
				DurationMs: 16,
			}, nil
		case 2:
			mcpOut := str(history[len(history)-2]["content"])
			readOut := str(history[len(history)-1]["content"])
			text := fmt.Sprintf("MCP word_count 返回「%s」；hello.txt 密钥脱敏校验：包含 [REDACTED]=%v，原始 sk-demo 泄露=%v。",
				mcpOut, strings.Contains(readOut, "[REDACTED]"), strings.Contains(readOut, "sk-demo-"))
			return Reply{
				Text:       text,
				Items:      []Object{{"role": "assistant", "content": text}},
				Usage:      Usage{InputTokens: 180, OutputTokens: 45, TotalTokens: 225},
				DurationMs: 15,
			}, nil
		case 3:
			call := Call{
				ID:   "demo-3",
				Name: "run_parallel_tasks",
				Args: Object{
					"max_concurrency": 2,
					"tasks": []Object{
						{"id": "t-research", "role": "research", "task": "读取 design.md 并概括阶段 6 核心能力"},
						{"id": "t-review", "role": "reviewer", "task": "列出工作区文件并确认只读边界"},
					},
				},
			}
			return Reply{
				Calls:      []Call{call},
				Items:      []Object{{"role": "assistant", "content": "并发委派 2 个只读 SubAgent"}},
				Usage:      Usage{InputTokens: 210, OutputTokens: 50, TotalTokens: 260},
				DurationMs: 18,
			}, nil
		default:
			parallelOut := str(history[len(history)-1]["content"])
			text := fmt.Sprintf("并行子任务调度完成（包含 t-research=%v，t-review=%v），结果已汇总至父 Agent。",
				strings.Contains(parallelOut, "t-research"), strings.Contains(parallelOut, "t-review"))
			return Reply{
				Text:       text,
				Items:      []Object{{"role": "assistant", "content": text}},
				Usage:      Usage{InputTokens: 240, OutputTokens: 48, TotalTokens: 288},
				DurationMs: 17,
			}, nil
		}
	}

	fmt.Printf("离线演示工作目录（退出自动清理）：%s\n", tmpDir)

	ans1, err := parentAgent.Send("第 1 轮：通过 MCP stdio 调用 word_count 并读取 hello.txt（验证密钥脱敏）", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 · 第 1 轮：", ans1)

	ans2, err := parentAgent.Send("第 2 轮：通过 run_parallel_tasks 并发启动 2 个只读 SubAgent", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 · 第 2 轮：", ans2)

	printMcpStatus(mcpManager)
	printTasks(scheduler, 20)
	printPlugins(pluginManager)
	printUsage(&parentAgent)
	printEvents(eventBus, 50)

	auditMu.Lock()
	fmt.Printf("审计记录：共 %d 条\n", len(auditEvents))
	for _, ev := range auditEvents {
		fmt.Printf("  - [%s] tool=%s risk=%s decision=%s err=%v duration=%dms (%s)\n",
			ev.Timestamp, ev.ToolName, ev.Risk, ev.Decision, ev.Error, ev.DurationMs, ev.Summary)
	}
	auditMu.Unlock()

	acpDir := filepath.Join(tmpDir, "acp-demo")
	if err := os.MkdirAll(acpDir, 0o755); err != nil {
		return err
	}
	if err := runAcpLoopbackDemo(acpDir); err != nil {
		return err
	}
	return nil
}

func printMcpStatus(manager *McpManager) {
	if manager == nil {
		fmt.Println("未启用 MCP 管理器。")
		return
	}
	servers := manager.Servers()
	tools := manager.Tools()
	if len(servers) == 0 {
		fmt.Println("当前未连接任何 MCP Server（可在工作目录配置 .agent/mcp.json 或通过 --mcp-config 指定）。")
		return
	}
	fmt.Printf("已连接 MCP Server（共 %d 个 | 发现工具 %d 个）：\n", len(servers), len(tools))
	for _, s := range servers {
		status := "connected"
		if !s.Connected {
			status = "closed"
		}
		fmt.Printf("  - %s [%s] command=%s tools=%d\n", s.Name, status, s.Command, s.ToolCount)
	}
	for _, t := range tools {
		risk := RiskExec
		if t.ReadOnlyHint {
			risk = RiskReadOnly
		}
		fmt.Printf("  * %s %s: %s\n", t.FullName, risk.Label(), t.Description)
	}
}

func printTasks(scheduler *TaskScheduler, limit int) {
	if scheduler == nil {
		fmt.Println("未启用 SubAgent 任务调度器。")
		return
	}
	records := scheduler.RecentTasks(limit)
	if len(records) == 0 {
		fmt.Println("暂无已执行的 SubAgent 任务记录。")
		return
	}
	fmt.Printf("最近 SubAgent 任务记录（共 %d 条 | 默认并发上限=%d）：\n", len(records), scheduler.MaxConcurrency)
	for _, rec := range records {
		status := "OK"
		if !rec.Success {
			status = "ERR"
		}
		fmt.Printf("  - [%s] id=%s role=%s allow_write=%v tokens=%d duration=%dms task=%q\n",
			status, rec.ID, rec.Role, rec.AllowWrite, rec.Usage.TotalTokens, rec.DurationMs, truncateRunes(rec.Task, 60))
	}
}

func printPlugins(pm *PluginManager) {
	if pm == nil {
		fmt.Println("未启用插件管理器。")
		return
	}
	plugins := pm.Plugins()
	customTools := pm.CustomTools()
	fmt.Printf("已加载插件（共 %d 个 | 自定义工具 %d 个 | Hooks: before=%d, after=%d）：\n",
		len(plugins), len(customTools), pm.Hooks.BeforeToolCount(), pm.Hooks.AfterToolCount())
	for _, p := range plugins {
		fmt.Printf("  - %s: %s\n", p.Name, p.Description)
	}
	for _, ct := range customTools {
		fmt.Printf("  * 自定义工具 %s %s: %s\n", ct.Def.Name, ct.Def.Risk.Label(), ct.Def.Description)
	}
}

func printEvents(bus *EventBus, limit int) {
	if bus == nil {
		fmt.Println("未启用事件总线。")
		return
	}
	events := bus.RecentEvents(limit)
	if len(events) == 0 {
		fmt.Println("暂无已记录的生命周期事件。")
		return
	}
	fmt.Printf("最近生命周期事件（共 %d 条）：\n", len(events))
	for _, ev := range events {
		fmt.Println(" ", formatEventLine(ev))
	}
}

func printUsage(agent *Agent) {
	u := agent.Usage()
	ctx := agent.ContextStats()
	id := agent.SessionID
	if id == "" {
		id = "(未命名)"
	}
	fmt.Printf("会话用量 [%s]：请求 %d 次 | Input %d | Output %d | Total %d tokens | 累计耗时 %d ms\n",
		id, u.Requests, u.InputTokens, u.OutputTokens, u.TotalTokens, u.TotalLatencyMs)
	fmt.Printf("上下文预算：~%d / %d tokens (%.1f%%) | 消息 %d 条（%d 轮）| 压缩次数 %d\n",
		ctx.EstimatedTokens, ctx.MaxContextTokens, ctx.UtilizationPercent, ctx.MessageCount, ctx.TurnCount, ctx.Compactions)
}

// newInteractiveApprover 复用 REPL 的同一个 bufio.Scanner 读取审批输入，避免标准输入被双重缓冲吞掉。
func newInteractiveApprover(scanner *bufio.Scanner) Approver {
	return func(req ApprovalRequest) ApprovalDecision {
		fmt.Printf("\n[审批请求] 工具: %s %s\n", req.ToolName, req.Risk.Label())
		fmt.Printf("摘要: %s\n", req.Summary)
		fmt.Print("[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ")
		if !scanner.Scan() {
			return Deny
		}
		switch strings.ToLower(strings.TrimSpace(scanner.Text())) {
		case "y", "yes":
			return AllowOnce
		case "a", "all", "session":
			return AllowSession
		default:
			return Deny
		}
	}
}

func parsePositiveIntFlag(name, raw string, allowZero bool) (int, error) {
	v, err := strconv.Atoi(strings.TrimSpace(raw))
	if err != nil {
		return 0, fmt.Errorf("%s 必须是整数: %q", name, raw)
	}
	if allowZero && v < 0 {
		return 0, fmt.Errorf("%s 不能小于 0", name)
	}
	if !allowZero && v < 1 {
		return 0, fmt.Errorf("%s 必须大于等于 1", name)
	}
	return v, nil
}

type cliOptions struct {
	acp              bool
	local            bool
	interactive      bool
	noStream         bool
	autoApprove      bool
	resume           bool
	traceEvents      bool
	noDefaultPlugins bool
	mcpDemoServer    bool
	showHelp         bool
	workspace        string
	baseURL          string
	model            string
	sessionID        string
	sessionDir       string
	hooksPath        string
	mcpConfigPath    string
	maxConcurrency   int
	timeoutSec       int
	maxRetries       int
	maxContextTokens int
	auditLogPath     string
	words            []string
}

const usageLine = "go run . [--acp] [--local chat|responses|anthropic] [--base-url <url>] [--model <model>] [--workspace <dir>] [--session <id>] [--session-dir <dir>] [--resume] [--max-context-tokens <n>] [--hooks <file>] [--mcp-config <file>] [--max-concurrency <n>] [--trace-events] [--no-default-plugins] [--auto-approve] [--timeout <sec>] [--max-retries <n>] [--audit-log <file>] [--no-stream] [--interactive] [问题]"

func parseCLIArgs(args []string) (cliOptions, error) {
	opts := cliOptions{
		workspace:        ".",
		maxConcurrency:   defaultMaxConcurrency,
		timeoutSec:       defaultTimeoutSeconds,
		maxRetries:       defaultMaxRetries,
		maxContextTokens: defaultMaxContextTokens,
	}

	for i := 0; i < len(args); i++ {
		arg := args[i]
		switch {
		case arg == "--acp":
			opts.acp = true
		case arg == "--local":
			opts.local = true
		case arg == "--interactive":
			opts.interactive = true
		case arg == "--no-stream":
			opts.noStream = true
		case arg == "--auto-approve":
			opts.autoApprove = true
		case arg == "--resume":
			opts.resume = true
		case arg == "--trace-events":
			opts.traceEvents = true
		case arg == "--no-default-plugins":
			opts.noDefaultPlugins = true
		case arg == "--mcp-demo-server":
			opts.mcpDemoServer = true
		case arg == "--hooks":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--hooks 需要提供 Hook 配置文件路径")
			}
			i++
			opts.hooksPath = args[i]
		case strings.HasPrefix(arg, "--hooks="):
			opts.hooksPath = strings.TrimPrefix(arg, "--hooks=")
		case arg == "--mcp-config":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--mcp-config 需要提供 MCP 配置文件路径")
			}
			i++
			opts.mcpConfigPath = args[i]
		case strings.HasPrefix(arg, "--mcp-config="):
			opts.mcpConfigPath = strings.TrimPrefix(arg, "--mcp-config=")
		case arg == "--max-concurrency":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--max-concurrency 需要提供 1~5 之间的整数")
			}
			i++
			v, err := parsePositiveIntFlag("--max-concurrency", args[i], false)
			if err != nil {
				return cliOptions{}, err
			}
			if v > maxAllowedConcurrency {
				return cliOptions{}, fmt.Errorf("--max-concurrency 不能超过 %d", maxAllowedConcurrency)
			}
			opts.maxConcurrency = v
		case strings.HasPrefix(arg, "--max-concurrency="):
			v, err := parsePositiveIntFlag("--max-concurrency", strings.TrimPrefix(arg, "--max-concurrency="), false)
			if err != nil {
				return cliOptions{}, err
			}
			if v > maxAllowedConcurrency {
				return cliOptions{}, fmt.Errorf("--max-concurrency 不能超过 %d", maxAllowedConcurrency)
			}
			opts.maxConcurrency = v
		case arg == "--base-url":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--base-url 需要提供服务地址")
			}
			i++
			opts.baseURL = args[i]
		case strings.HasPrefix(arg, "--base-url="):
			opts.baseURL = strings.TrimPrefix(arg, "--base-url=")
		case arg == "--model":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--model 需要提供模型名称")
			}
			i++
			opts.model = args[i]
		case strings.HasPrefix(arg, "--model="):
			opts.model = strings.TrimPrefix(arg, "--model=")
		case arg == "--session":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--session 需要提供会话 ID")
			}
			i++
			opts.sessionID = args[i]
		case strings.HasPrefix(arg, "--session="):
			opts.sessionID = strings.TrimPrefix(arg, "--session=")
		case arg == "--session-dir":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--session-dir 需要提供目录路径")
			}
			i++
			opts.sessionDir = args[i]
		case strings.HasPrefix(arg, "--session-dir="):
			opts.sessionDir = strings.TrimPrefix(arg, "--session-dir=")
		case arg == "--max-context-tokens":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--max-context-tokens 需要提供正整数")
			}
			i++
			v, err := parsePositiveIntFlag("--max-context-tokens", args[i], false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxContextTokens = v
		case strings.HasPrefix(arg, "--max-context-tokens="):
			v, err := parsePositiveIntFlag("--max-context-tokens", strings.TrimPrefix(arg, "--max-context-tokens="), false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxContextTokens = v
		case arg == "--workspace":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--workspace 需要提供目录路径")
			}
			i++
			opts.workspace = args[i]
		case strings.HasPrefix(arg, "--workspace="):
			opts.workspace = strings.TrimPrefix(arg, "--workspace=")
		case arg == "--timeout":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--timeout 需要提供秒数")
			}
			i++
			v, err := parsePositiveIntFlag("--timeout", args[i], false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.timeoutSec = v
		case strings.HasPrefix(arg, "--timeout="):
			v, err := parsePositiveIntFlag("--timeout", strings.TrimPrefix(arg, "--timeout="), false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.timeoutSec = v
		case arg == "--max-retries":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--max-retries 需要提供重试次数")
			}
			i++
			v, err := parsePositiveIntFlag("--max-retries", args[i], true)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxRetries = v
		case strings.HasPrefix(arg, "--max-retries="):
			v, err := parsePositiveIntFlag("--max-retries", strings.TrimPrefix(arg, "--max-retries="), true)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxRetries = v
		case arg == "--audit-log":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--audit-log 需要提供文件路径")
			}
			i++
			opts.auditLogPath = args[i]
		case strings.HasPrefix(arg, "--audit-log="):
			opts.auditLogPath = strings.TrimPrefix(arg, "--audit-log=")
		case arg == "--help" || arg == "-h":
			opts.showHelp = true
			return opts, nil
		default:
			opts.words = append(opts.words, arg)
		}
	}
	return opts, nil
}

func printSessionList(store *SessionStore, currentID string) {
	summaries, err := store.List()
	if err != nil {
		_, _ = fmt.Fprintln(os.Stderr, "列出会话失败：", err)
		return
	}
	if len(summaries) == 0 {
		fmt.Printf("暂无已保存会话（目录：%s）。\n", store.Dir)
		return
	}
	fmt.Printf("已保存会话（共 %d 个，按更新时间倒序）：\n", len(summaries))
	for _, s := range summaries {
		mark := " "
		if s.SessionID == currentID {
			mark = "*"
		}
		fmt.Printf(" %s %s | 更新: %s | 消息: %d | Tokens: %d | 压缩: %d\n",
			mark, s.SessionID, s.UpdatedAt, s.MessageCount, s.TotalTokens, s.Compactions)
	}
}

func run(args []string) error {
	if len(args) == 0 {
		return runDemo()
	}
	opts, err := parseCLIArgs(args)
	if err != nil {
		return err
	}
	if opts.showHelp {
		fmt.Println(usageLine)
		return nil
	}
	if opts.mcpDemoServer {
		return serveDemoMcpStdio(os.Stdin, os.Stdout)
	}

	realWorkspace, err := resolveWorkspaceRoot(opts.workspace)
	if err != nil {
		return err
	}

	protocol := os.Getenv("AGENT_PROTOCOL")
	if protocol == "" {
		protocol = "anthropic"
	}
	words := opts.words
	if opts.local {
		protocol = "chat"
		if len(words) > 0 {
			protocol, words = words[0], words[1:]
		}
	}
	client, err := configure(protocol, opts.local, time.Duration(opts.timeoutSec)*time.Second, opts.maxRetries, opts.baseURL, opts.model)
	if err != nil {
		return err
	}

	var auditLogger AuditLogger
	if opts.auditLogPath != "" {
		var closeAudit func() error
		auditLogger, closeAudit, err = newJSONLAuditLogger(opts.auditLogPath)
		if err != nil {
			return err
		}
		defer func() { _ = closeAudit() }()
	}

	// --acp 模式：作为标准 ACP v1 stdio JSON-RPC 2.0 服务端运行，严禁向 stdout 打印任何非协议文本。
	if opts.acp {
		_, _ = fmt.Fprintf(os.Stderr, "[acp] Go Coding Agent ACP v1 Server 已就绪（protocol=%s model=%s workspace=%s）\n",
			protocol, client.Model, realWorkspace)
		server := NewAcpServer(os.Stdin, os.Stdout, AcpServerConfig{
			DefaultWorkspace: realWorkspace,
			SessionDir:       strings.TrimSpace(opts.sessionDir),
			Protocol:         protocol,
			Model:            client.Model,
			BaseClient:       &client,
			AutoApprove:      opts.autoApprove,
			TraceEvents:      opts.traceEvents,
			NoDefaultPlugins: opts.noDefaultPlugins,
			HooksPath:        opts.hooksPath,
			McpConfigPath:    opts.mcpConfigPath,
			MaxConcurrency:   opts.maxConcurrency,
			MaxContextTokens: opts.maxContextTokens,
			AuditLogger:      auditLogger,
		})
		return server.Run()
	}

	sessionDir := strings.TrimSpace(opts.sessionDir)
	if sessionDir == "" {
		sessionDir = DefaultSessionDir(realWorkspace)
	}
	store := NewSessionStore(sessionDir)

	var (
		sessionID     string
		loadedSession *SessionRecord
	)
	if opts.sessionID != "" {
		if err := ValidateSessionID(opts.sessionID); err != nil {
			return err
		}
		sessionID = opts.sessionID
		rec, loadErr := store.Load(sessionID)
		if loadErr == nil {
			loadedSession = &rec
		} else if opts.resume {
			return fmt.Errorf("恢复指定会话 %q 失败: %w", sessionID, loadErr)
		} else if !errors.Is(loadErr, os.ErrNotExist) {
			return loadErr
		}
	} else if opts.resume {
		rec, found, findErr := store.FindLatest()
		if findErr != nil {
			return findErr
		}
		if found {
			sessionID = rec.SessionID
			loadedSession = &rec
		} else {
			sessionID = NewSessionID()
			fmt.Printf("未找到历史会话，已创建新会话：%s\n", sessionID)
		}
	} else {
		sessionID = NewSessionID()
	}

	// 与后续多轮对话共用同一个 Scanner，确保审批提示和 REPL 轮流读取 os.Stdin 不会互相抢缓冲。
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(nil, 1<<20) // 单行输入最大 1MB

	var approver Approver
	if opts.autoApprove {
		approver = func(ApprovalRequest) ApprovalDecision { return AllowOnce }
	} else {
		approver = newInteractiveApprover(scanner)
	}

	eventBus := NewEventBus()
	hookRegistry := NewHookRegistry()
	pluginManager := NewPluginManager(eventBus, hookRegistry)
	if !opts.noDefaultPlugins {
		pluginManager.Register(SafetyGuardPlugin{})
		pluginManager.Register(SecretRedactorPlugin{})
	}
	if opts.traceEvents {
		pluginManager.Register(ConsoleTracerPlugin{Writer: os.Stderr})
	}
	loadedHooksPath, hooksCount, err := LoadAndRegisterShellHooks(hookRegistry, realWorkspace, opts.hooksPath)
	if err != nil {
		return err
	}
	if loadedHooksPath != "" {
		fmt.Printf("已加载外部 Shell Hooks：%s（共 %d 条规则）\n", loadedHooksPath, hooksCount)
	}

	mcpManager := NewMcpManager(realWorkspace)
	defer func() { _ = mcpManager.Close() }()
	loadedMcpPath, mcpCfg, mcpFound, err := LoadMcpConfigAutoOrExplicit(realWorkspace, opts.mcpConfigPath)
	if err != nil {
		return err
	}
	if mcpFound {
		if err := mcpManager.ConnectConfig(mcpCfg); err != nil {
			return err
		}
		mcpToolCount := mcpManager.RegisterTools(pluginManager)
		fmt.Printf("已加载 MCP 配置：%s（连接 %d 个服务，注册 %d 个工具）\n",
			loadedMcpPath, len(mcpManager.Servers()), mcpToolCount)
	}

	agent := Agent{
		Protocol:         protocol,
		Model:            client.Model,
		WorkspaceRoot:    realWorkspace,
		Approver:         approver,
		AuditLogger:      auditLogger,
		SessionID:        sessionID,
		SessionStore:     store,
		MaxContextTokens: opts.maxContextTokens,
		EventBus:         eventBus,
		Hooks:            hookRegistry,
		Plugins:          pluginManager,
	}
	runner := NewSubAgentRunner(&agent, &client)
	scheduler := NewTaskScheduler(runner, opts.maxConcurrency)
	pluginManager.Register(SubAgentPlugin{Scheduler: scheduler})

	// 在所有插件、MCP 工具与 SubAgent 编排工具注册完成后，再把自定义工具列表同步给 SDK 客户端。
	client.ExtraTools = pluginManager.ExtraToolDefs()
	agent.Complete = client.Complete
	agent.CompleteWithContext = client.CompleteWithContext

	if loadedSession != nil {
		agent.ApplySession(*loadedSession)
		fmt.Printf("已恢复会话 %s（消息 %d 条，已压缩 %d 次）。\n", loadedSession.SessionID, len(loadedSession.History), loadedSession.Compactions)
		if loadedSession.Protocol != "" && loadedSession.Protocol != protocol {
			fmt.Printf("提示：该会话原协议为 %s，当前以 %s 协议继续。\n", loadedSession.Protocol, protocol)
		}
	}

	ask := func(question string) error {
		fmt.Print("助手> ")
		var emit Emit
		if !opts.noStream {
			emit = func(chunk string) { fmt.Print(chunk) }
		}
		text, err := agent.Send(question, emit)
		if err == nil && opts.noStream {
			fmt.Print(text)
		}
		fmt.Println()
		return err
	}
	if len(words) > 0 {
		if err := ask(strings.Join(words, " ")); err != nil || !opts.interactive {
			return err
		}
	}
	fmt.Printf("多轮对话（%s，模型：%s，会话：%s，工作目录：%s）\n", protocol, client.Model, agent.SessionID, realWorkspace)
	fmt.Println("命令：/usage 用量与预算 | /mcp MCP服务与工具 | /tasks 子任务历史 | /plugins 插件与Hook | /events 事件时间线 | /compact 压缩上下文 | /save 保存 | /sessions 列表 | /load <id> 加载 | /reset 重置 | /exit 退出")
	for {
		fmt.Print("你> ")
		if !scanner.Scan() {
			return scanner.Err()
		}
		line := strings.TrimSpace(scanner.Text())
		switch {
		case line == "/exit":
			return nil
		case line == "/usage":
			printUsage(&agent)
		case line == "/mcp":
			printMcpStatus(mcpManager)
		case line == "/tasks":
			printTasks(scheduler, 20)
		case line == "/plugins":
			printPlugins(pluginManager)
		case line == "/events":
			printEvents(eventBus, 50)
		case line == "/sessions":
			printSessionList(store, agent.SessionID)
		case line == "/save":
			path, err := agent.SaveSession()
			if err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "保存会话失败：", err)
			} else {
				fmt.Printf("已保存会话 %s -> %s\n", agent.SessionID, path)
			}
		case line == "/load" || strings.HasPrefix(line, "/load "):
			targetID := strings.TrimSpace(strings.TrimPrefix(line, "/load"))
			if targetID == "" {
				fmt.Println("用法：/load <session_id>")
				continue
			}
			rec, err := agent.LoadSession(targetID)
			if err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "加载会话失败：", err)
			} else {
				fmt.Printf("已加载会话 %s（消息 %d 条，已压缩 %d 次；已清空本会话审批授权）。\n",
					rec.SessionID, len(rec.History), rec.Compactions)
			}
		case line == "/compact":
			res, err := agent.Compact()
			if err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "压缩上下文失败：", err)
			} else if !res.Compacted {
				fmt.Printf("无需压缩（当前 %d 条消息，估算 ~%d tokens，至少保留最近 %d 轮）。\n",
					res.BeforeMessages, res.BeforeTokens, agent.effectiveKeepRecentTurns())
			} else {
				mode := "模型摘要"
				if res.UsedFallback {
					mode = "确定性兜底摘要"
				}
				fmt.Printf("上下文压缩完成（%s）：消息 %d -> %d 条 | 估算 Token ~%d -> ~%d | 压缩旧轮次 %d 轮\n",
					mode, res.BeforeMessages, res.AfterMessages, res.BeforeTokens, res.AfterTokens, res.SummarizedTurns)
			}
		case line == "/reset":
			agent.Reset()
			fmt.Println("已清空上下文、审批授权、用量统计与压缩计数。")
		case line == "":
			continue
		default:
			if err := ask(line); err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "本轮未保存：", err)
			}
		}
	}
}

func main() {
	if os.Getenv("GO_AGENT_MCP_DEMO_SERVER") == "1" {
		if err := serveDemoMcpStdio(os.Stdin, os.Stdout); err != nil {
			_, _ = fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if err := run(os.Args[1:]); err != nil {
		_, _ = fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
