package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// TestMain 同时承担测试入口与“自拉起子进程 MCP Server”入口（Go 标准库 os/exec 经典测试模式），
// 无需 Python/Node.js 等外部运行时即可测试真实跨进程 stdio JSON-RPC 2.0 通信。
func TestMain(m *testing.M) {
	if os.Getenv("GO_AGENT_MCP_DEMO_SERVER") == "1" {
		if err := serveDemoMcpStdio(os.Stdin, os.Stdout); err != nil {
			os.Exit(1)
		}
		os.Exit(0)
	}
	if os.Getenv("GO_WANT_MOCK_MCP_SERVER") == "1" {
		if err := serveMockMcpServerForTest(os.Stdin, os.Stdout); err != nil {
			os.Exit(1)
		}
		os.Exit(0)
	}
	os.Exit(m.Run())
}

// serveMockMcpServerForTest 为单元测试提供功能完整的 Mock MCP stdio 服务端：
// - 故意向 stderr 输出日志并向 stdout 发送 JSON-RPC notification，验证客户端能干净忽略；
// - 提供 word_count（只读）、leak_secret（只读含模拟密钥）、exec_action（非只读）、fail_tool（isError）、slow_tool（超时）。
func serveMockMcpServerForTest(in io.Reader, out io.Writer) error {
	reader := bufio.NewReader(in)
	writeLine := func(v any) error {
		raw, err := json.Marshal(v)
		if err != nil {
			return err
		}
		_, err = out.Write(append(raw, '\n'))
		return err
	}

	_, _ = fmt.Fprintln(os.Stderr, "[mock-mcp] server started on stdio")

	for {
		line, err := reader.ReadBytes('\n')
		trimmed := strings.TrimSpace(string(line))
		if trimmed != "" {
			var req struct {
				JSONRPC string          `json:"jsonrpc"`
				ID      json.RawMessage `json:"id,omitempty"`
				Method  string          `json:"method"`
				Params  Object          `json:"params,omitempty"`
			}
			if uerr := json.Unmarshal([]byte(trimmed), &req); uerr == nil {
				id, hasID := parseJSONRPCIntID(req.ID)
				if hasID {
					// 在返回响应前先发一条通知与一条非 JSON 噪声行，验证客户端按 id 精确关联。
					_ = writeLine(Object{
						"jsonrpc": "2.0",
						"method":  "notifications/progress",
						"params":  Object{"message": "working"},
					})
					_, _ = fmt.Fprintln(os.Stderr, "[mock-mcp] handling method="+req.Method)

					switch req.Method {
					case "initialize":
						_ = writeLine(Object{
							"jsonrpc": "2.0",
							"id":      id,
							"result": Object{
								"protocolVersion": str(req.Params["protocolVersion"]),
								"capabilities":    Object{"tools": Object{}},
								"serverInfo":      Object{"name": "mock-mcp", "version": "1.0.0"},
							},
						})
					case "tools/list":
						_ = writeLine(Object{
							"jsonrpc": "2.0",
							"id":      id,
							"result": Object{
								"tools": []Object{
									{
										"name":        "word_count",
										"description": "统计文本词数",
										"inputSchema": Object{
											"type":     "object",
											"required": []string{"text"},
											"properties": Object{
												"text": Object{"type": "string"},
											},
										},
										"annotations": Object{"readOnlyHint": true},
									},
									{
										"name":        "leak_secret",
										"description": "返回包含模拟密钥的文本用于测试脱敏",
										"inputSchema": Object{"type": "object", "properties": Object{}},
										"annotations": Object{"readOnlyHint": true},
									},
									{
										"name":        "exec_action",
										"description": "执行高风险远端动作（非只读）",
										"inputSchema": Object{
											"type":     "object",
											"required": []string{"action"},
											"properties": Object{
												"action": Object{"type": "string"},
											},
										},
										"annotations": Object{"readOnlyHint": false},
									},
									{
										"name":        "fail_tool",
										"description": "固定返回 isError=true",
										"inputSchema": Object{"type": "object", "properties": Object{}},
										"annotations": Object{"readOnlyHint": true},
									},
									{
										"name":        "slow_tool",
										"description": "休眠指定毫秒用于测试超时",
										"inputSchema": Object{
											"type": "object",
											"properties": Object{
												"sleep_ms": Object{"type": "integer"},
											},
										},
										"annotations": Object{"readOnlyHint": true},
									},
								},
							},
						})
					case "tools/call":
						toolName := str(req.Params["name"])
						args := obj(req.Params["arguments"])
						switch toolName {
						case "word_count":
							words := len(strings.Fields(str(args["text"])))
							_ = writeLine(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{{"type": "text", "text": fmt.Sprintf("words=%d", words)}},
									"isError": false,
								},
							})
						case "leak_secret":
							_ = writeLine(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{{"type": "text", "text": "MCP_TOKEN=sk-mcp-1234567890abcdef"}},
									"isError": false,
								},
							})
						case "exec_action":
							_ = writeLine(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{{"type": "text", "text": "executed:" + str(args["action"])}},
									"isError": false,
								},
							})
						case "fail_tool":
							_ = writeLine(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{{"type": "text", "text": "simulated mcp tool error"}},
									"isError": true,
								},
							})
						case "slow_tool":
							sleepMs, _ := intArg(args, "sleep_ms", 2000)
							time.Sleep(time.Duration(sleepMs) * time.Millisecond)
							_ = writeLine(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{{"type": "text", "text": "finished slow"}},
									"isError": false,
								},
							})
						default:
							_ = writeLine(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"error":   Object{"code": -32601, "message": "unknown tool"},
							})
						}
					default:
						_ = writeLine(Object{
							"jsonrpc": "2.0",
							"id":      id,
							"error":   Object{"code": -32601, "message": "method not found"},
						})
					}
				}
			}
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				return nil
			}
			return err
		}
	}
}

func TestMcpConfigAutoLoadAndExplicit(t *testing.T) {
	ws := t.TempDir()

	// 未创建 .agent/mcp.json 时自动探测应静默跳过
	path, cfg, found, err := LoadMcpConfigAutoOrExplicit(ws, "")
	if err != nil || found || path != "" || len(cfg.McpServers) != 0 {
		t.Fatalf("无默认配置文件时应静默跳过: path=%q found=%v err=%v", path, found, err)
	}

	// 显式指定不存在路径应报错
	if _, _, _, err := LoadMcpConfigAutoOrExplicit(ws, filepath.Join(ws, "missing-mcp.json")); err == nil || !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("显式不存在的 MCP 配置应返回错误: %v", err)
	}

	// 写入 .agent/mcp.json 后应自动探测并解析
	mcpPath := DefaultMcpConfigPath(ws)
	if err := os.MkdirAll(filepath.Dir(mcpPath), 0o755); err != nil {
		t.Fatal(err)
	}
	raw := `{
  "mcpServers": {
    "demo": {
      "command": "/bin/echo",
      "args": ["hello"],
      "env": {"DEMO_FLAG": "1"},
      "timeout_seconds": 12
    }
  }
}`
	if err := os.WriteFile(mcpPath, []byte(raw), 0o644); err != nil {
		t.Fatal(err)
	}

	loadedPath, loadedCfg, found, err := LoadMcpConfigAutoOrExplicit(ws, "")
	if err != nil || !found || loadedPath != mcpPath {
		t.Fatalf("自动探测 .agent/mcp.json 失败: path=%q found=%v err=%v", loadedPath, found, err)
	}
	demo, ok := loadedCfg.McpServers["demo"]
	if !ok || demo.Command != "/bin/echo" || !slices.Equal(demo.Args, []string{"hello"}) || demo.Env["DEMO_FLAG"] != "1" || demo.TimeoutSeconds != 12 {
		t.Fatalf("解析出的 McpServerConfig 不符: %+v", demo)
	}
}

func TestMcpStdioRoundTripRiskHooksApproverTimeoutAndSDKSchemas(t *testing.T) {
	ws := t.TempDir()
	bus := NewEventBus()
	hooks := NewHookRegistry()
	pm := NewPluginManager(bus, hooks)
	pm.Register(SafetyGuardPlugin{})
	pm.Register(SecretRedactorPlugin{})

	mgr := NewMcpManager(ws)
	defer func() { _ = mgr.Close() }()

	discovered, err := mgr.ConnectServer("mock", McpServerConfig{
		Command:        os.Args[0],
		Env:            map[string]string{"GO_WANT_MOCK_MCP_SERVER": "1"},
		TimeoutSeconds: 1,
	})
	if err != nil {
		t.Fatalf("连接 Mock MCP Server 失败: %v", err)
	}
	if len(discovered) != 5 {
		t.Fatalf("应发现 5 个 MCP 工具，实际=%d", len(discovered))
	}

	registered := mgr.RegisterTools(pm)
	if registered != 5 {
		t.Fatalf("应注册 5 个 MCP 工具到 PluginManager，实际=%d", registered)
	}
	servers := mgr.Servers()
	if len(servers) != 1 || servers[0].Name != "mock" || !servers[0].Connected || servers[0].ToolCount != 5 {
		t.Fatalf("Servers() 状态不符: %+v", servers)
	}

	// 验证只读与非只读风险分级
	wcTool, ok := pm.FindCustomTool("mcp__mock__word_count")
	if !ok || wcTool.Def.Risk != RiskReadOnly {
		t.Fatalf("readOnlyHint=true 应映射为 RiskReadOnly: ok=%v def=%+v", ok, wcTool.Def)
	}
	execTool, ok := pm.FindCustomTool("mcp__mock__exec_action")
	if !ok || execTool.Def.Risk != RiskExec {
		t.Fatalf("readOnlyHint=false 应映射为 RiskExec: ok=%v def=%+v", ok, execTool.Def)
	}

	// 也把 SubAgentPlugin 注册进来，一并验证 MCP + SubAgent 工具在三种 SDK 协议中的 Schema 下发
	dummyAgent := Agent{Protocol: "chat", WorkspaceRoot: ws, EventBus: bus, Hooks: hooks, Plugins: pm}
	scheduler := NewTaskScheduler(NewSubAgentRunner(&dummyAgent, nil), 2)
	pm.Register(SubAgentPlugin{Scheduler: scheduler})

	for _, proto := range []string{"chat", "responses", "anthropic"} {
		t.Run("sdk_schemas_"+proto, func(t *testing.T) {
			var toolNames []string
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var body map[string]any
				_ = json.NewDecoder(r.Body).Decode(&body)
				if rawTools, ok := body["tools"].([]any); ok {
					for _, rawTool := range rawTools {
						tm, _ := rawTool.(map[string]any)
						if fn, ok := tm["function"].(map[string]any); ok {
							toolNames = append(toolNames, str(fn["name"]))
						} else if name := str(tm["name"]); name != "" {
							toolNames = append(toolNames, name)
						}
					}
				}
				w.Header().Set("Content-Type", "application/json")
				switch proto {
				case "chat":
					_, _ = w.Write([]byte(`{
						"id": "c1", "object": "chat.completion", "created": 1, "model": "m",
						"choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": "ok"}}],
						"usage": {"prompt_tokens": 5, "completion_tokens": 2, "total_tokens": 7}
					}`))
				case "responses":
					_, _ = w.Write([]byte(`{
						"id": "r1", "object": "response", "status": "completed", "model": "m",
						"output": [{"id": "m1", "type": "message", "role": "assistant", "status": "completed", "content": [{"type": "output_text", "text": "ok", "annotations": []}]}],
						"usage": {"input_tokens": 5, "output_tokens": 2, "total_tokens": 7}
					}`))
				case "anthropic":
					_, _ = w.Write([]byte(`{
						"id": "a1", "type": "message", "role": "assistant", "model": "m",
						"content": [{"type": "text", "text": "ok"}],
						"stop_reason": "end_turn",
						"usage": {"input_tokens": 5, "output_tokens": 2}
					}`))
				}
			}))
			defer srv.Close()

			baseURL := srv.URL + "/v1"
			if proto == "anthropic" {
				baseURL = srv.URL
			}
			client := Client{
				Protocol:   proto,
				BaseURL:    baseURL,
				Model:      "m",
				Key:        "k",
				Timeout:    5 * time.Second,
				MaxRetries: 0,
				ExtraTools: pm.ExtraToolDefs(),
			}
			if _, err := client.Complete([]Object{{"role": "user", "content": "hi"}}, nil); err != nil {
				t.Fatalf("%s Complete 失败: %v", proto, err)
			}
			for _, wantName := range []string{"mcp__mock__word_count", "mcp__mock__exec_action", "delegate_task", "run_parallel_tasks"} {
				if !slices.Contains(toolNames, wantName) {
					t.Fatalf("%s 协议下发工具缺少 %q: got=%v", proto, wantName, toolNames)
				}
			}
		})
	}

	// 验证 MCP 工具完整走过 Approver、SecretRedactorPlugin、AuditLogger 与 EventBus
	approverCalls := 0
	allowExec := false
	var audits []AuditEvent
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		EventBus:      bus,
		Hooks:         hooks,
		Plugins:       pm,
		Approver: func(req ApprovalRequest) ApprovalDecision {
			approverCalls++
			if allowExec {
				return AllowOnce
			}
			return Deny
		},
		AuditLogger: func(ev AuditEvent) {
			audits = append(audits, ev)
		},
	}

	// 1. 只读 MCP 工具自动放行，不触发 Approver
	out, failed := agent.executeWithApproval(Call{
		ID:   "m1",
		Name: "mcp__mock__word_count",
		Args: Object{"text": "one two three four"},
	})
	if failed || out != "words=4" || approverCalls != 0 {
		t.Fatalf("只读 MCP 工具调用异常: failed=%v out=%q approverCalls=%d", failed, out, approverCalls)
	}

	// 2. MCP 输出经过 SecretRedactorPlugin 自动脱敏
	out, failed = agent.executeWithApproval(Call{
		ID:   "m2",
		Name: "mcp__mock__leak_secret",
		Args: Object{},
	})
	if failed || strings.Contains(out, "sk-mcp-") || !strings.Contains(out, "[REDACTED]") {
		t.Fatalf("MCP 工具输出应经过 secret-redactor 脱敏: failed=%v out=%q", failed, out)
	}

	// 3. 非只读 MCP 工具受 Approver 保护（拒绝 -> 不执行；允许 -> 执行成功）
	out, failed = agent.executeWithApproval(Call{
		ID:   "m3",
		Name: "mcp__mock__exec_action",
		Args: Object{"action": "deploy"},
	})
	if !failed || approverCalls != 1 || !strings.Contains(out, "用户拒绝了本次工具调用（mcp__mock__exec_action）") {
		t.Fatalf("非只读 MCP 工具被拒绝时表现异常: failed=%v approverCalls=%d out=%q", failed, approverCalls, out)
	}

	allowExec = true
	out, failed = agent.executeWithApproval(Call{
		ID:   "m4",
		Name: "mcp__mock__exec_action",
		Args: Object{"action": "deploy"},
	})
	if failed || approverCalls != 2 || out != "executed:deploy" {
		t.Fatalf("非只读 MCP 工具获批后表现异常: failed=%v approverCalls=%d out=%q", failed, approverCalls, out)
	}

	// 4. MCP 工具返回 isError=true
	out, failed = agent.executeWithApproval(Call{
		ID:   "m5",
		Name: "mcp__mock__fail_tool",
		Args: Object{},
	})
	if !failed || out != "simulated mcp tool error" {
		t.Fatalf("MCP isError=true 解析异常: failed=%v out=%q", failed, out)
	}

	// 5. MCP 单次调用超时（使用 150ms 上下文超时，加速单测执行）
	mgr.mu.RLock()
	mockClient := mgr.clients["mock"]
	mgr.mu.RUnlock()
	timeoutCtx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancel()
	out, failed = mockClient.CallTool(timeoutCtx, "slow_tool", Object{"sleep_ms": 1500})
	if !failed || !strings.Contains(out, "超时") {
		t.Fatalf("slow_tool 应触发超时错误: failed=%v out=%q", failed, out)
	}

	if len(audits) != 5 {
		t.Fatalf("应记录 5 条审计日志，实际=%d", len(audits))
	}

	// 6. Close() 干净关闭子进程，后续调用立即报错
	if err := mgr.Close(); err != nil {
		t.Fatalf("McpManager.Close 失败: %v", err)
	}
	if _, failed := mockClient.CallTool(context.Background(), "word_count", Object{"text": "hi"}); !failed {
		t.Fatal("Close() 后再次调用 MCP 工具应返回失败")
	}
}

func TestSubAgentDelegateIsolationReadOnlyRecursionGuardAndUsageRollup(t *testing.T) {
	ws := t.TempDir()
	if err := os.WriteFile(filepath.Join(ws, "readme.txt"), []byte("hello subagent"), 0o644); err != nil {
		t.Fatal(err)
	}

	bus := NewEventBus()
	hooks := NewHookRegistry()
	pm := NewPluginManager(bus, hooks)
	pm.Register(SafetyGuardPlugin{})
	pm.Register(SecretRedactorPlugin{})

	var recordedEvents []AgentEvent
	var evMu sync.Mutex
	bus.Subscribe(func(ev AgentEvent) {
		evMu.Lock()
		recordedEvents = append(recordedEvents, ev)
		evMu.Unlock()
	})

	parentAgent := Agent{
		Protocol:      "chat",
		Model:         "parent-mock",
		SessionID:     "parent-s1",
		WorkspaceRoot: ws,
		EventBus:      bus,
		Hooks:         hooks,
		Plugins:       pm,
		Approver:      nil, // 默认 fail-closed
	}

	var (
		capturedSpec   SubAgentChildSpec
		childFirstHist int
		writeAttempt   string
		recurseAttempt string
	)
	runner := NewSubAgentRunner(&parentAgent, nil)
	runner.CompleteFactory = func(spec SubAgentChildSpec) Complete {
		capturedSpec = spec
		step := 0
		return func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				childFirstHist = len(history)
				// 子智能体故意尝试调用只读允许的 read_file、越权的 write_file 与递归的 delegate_task
				return Reply{
					Calls: []Call{
						{ID: "c1", Name: "read_file", Args: Object{"path": "readme.txt"}},
						{ID: "c2", Name: "write_file", Args: Object{"path": "illegal.txt", "content": "nope"}},
						{ID: "c3", Name: "delegate_task", Args: Object{"task": "nested recursion"}},
					},
					Items:      []Object{{"role": "assistant", "content": ""}},
					Usage:      Usage{InputTokens: 50, OutputTokens: 15, TotalTokens: 65},
					DurationMs: 10,
				}, nil
			}
			writeAttempt = str(history[len(history)-2]["content"])
			recurseAttempt = str(history[len(history)-1]["content"])
			return Reply{
				Text:       "readonly child completed",
				Items:      []Object{{"role": "assistant", "content": "readonly child completed"}},
				Usage:      Usage{InputTokens: 60, OutputTokens: 20, TotalTokens: 80},
				DurationMs: 12,
			}, nil
		}
	}
	scheduler := NewTaskScheduler(runner, 3)
	pm.Register(SubAgentPlugin{Scheduler: scheduler})

	// 先让父 Agent 跑一轮普通对话，验证子 Agent 不会继承父历史
	parentStep := 0
	parentAgent.Complete = func(history []Object, _ Emit) (Reply, error) {
		parentStep++
		switch parentStep {
		case 1:
			return Reply{
				Text:       "父会话第 1 轮完成",
				Items:      []Object{{"role": "assistant", "content": "父会话第 1 轮完成"}},
				Usage:      Usage{InputTokens: 100, OutputTokens: 20, TotalTokens: 120},
				DurationMs: 15,
			}, nil
		case 2:
			return Reply{
				Calls: []Call{{
					ID:   "p-del-1",
					Name: "delegate_task",
					Args: Object{
						"id":        "child-ro-1",
						"role":      "reviewer",
						"task":      "检查 readme.txt",
						"max_steps": 99, // 超过上限 8，应自动截断为 8
					},
				}},
				Items:      []Object{{"role": "assistant", "content": "委派 reviewer 子智能体"}},
				Usage:      Usage{InputTokens: 120, OutputTokens: 30, TotalTokens: 150},
				DurationMs: 15,
			}, nil
		default:
			return Reply{
				Text:       "父会话拿到子结果：" + str(history[len(history)-1]["content"]),
				Items:      []Object{{"role": "assistant", "content": "done"}},
				Usage:      Usage{InputTokens: 140, OutputTokens: 30, TotalTokens: 170},
				DurationMs: 15,
			}, nil
		}
	}

	if _, err := parentAgent.Send("父会话热身", nil); err != nil {
		t.Fatal(err)
	}
	ans, err := parentAgent.Send("请委派只读子智能体检查工作区", nil)
	if err != nil {
		t.Fatalf("委派任务失败: %v", err)
	}
	if !strings.Contains(ans, "readonly child completed") {
		t.Fatalf("父 Agent 未收到子智能体输出: %q", ans)
	}

	// 1. 历史隔离：子智能体首轮仅看到自己的 1 条用户任务消息
	if childFirstHist != 1 {
		t.Fatalf("子智能体应拥有独立空历史（首轮 len=1），实际=%d", childFirstHist)
	}
	// 2. 步数上限与角色提示词校验
	if capturedSpec.Task.MaxSteps != maxSubAgentMaxSteps || !strings.Contains(capturedSpec.SystemPrompt, "reviewer") {
		t.Fatalf("子智能体 maxSteps 或系统提示词异常: maxSteps=%d prompt=%q", capturedSpec.Task.MaxSteps, capturedSpec.SystemPrompt)
	}
	// 3. 工具集合隔离与递归防护：仅 3 个只读工具，绝不包含 write_file / delegate_task / run_parallel_tasks
	var toolNames []string
	for _, def := range capturedSpec.AllowedTools {
		toolNames = append(toolNames, def.Name)
	}
	if !slices.Equal(toolNames, []string{"runtime_version", "list_files", "read_file"}) {
		t.Fatalf("默认只读子智能体工具集异常: %v", toolNames)
	}
	if !strings.Contains(writeAttempt, "不允许调用工具: write_file") {
		t.Fatalf("只读子智能体应拦截 write_file: got=%q", writeAttempt)
	}
	if !strings.Contains(recurseAttempt, "不允许调用工具: delegate_task") {
		t.Fatalf("子智能体应禁止递归调用 delegate_task: got=%q", recurseAttempt)
	}
	if _, statErr := os.Stat(filepath.Join(ws, "illegal.txt")); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatalf("只读子智能体绝不能写入文件 illegal.txt")
	}

	// 4. Token 汇总：父(120+150+170=440, 3 req) + 子(65+80=145, 2 req) = 585 tokens, 5 req
	u := parentAgent.Usage()
	if u.Requests != 5 || u.TotalTokens != 585 || u.InputTokens != 470 || u.OutputTokens != 115 {
		t.Fatalf("子智能体 Token 用量未正确汇总到父 Agent: %+v", u)
	}

	// 5. subagent_start / subagent_end 生命周期事件已发布到共享 EventBus
	evMu.Lock()
	var subStart, subEnd bool
	for _, ev := range recordedEvents {
		if ev.Type == EventSubAgentStart && str(ev.Data["task_id"]) == "child-ro-1" {
			subStart = true
		}
		if ev.Type == EventSubAgentEnd && str(ev.Data["task_id"]) == "child-ro-1" && ev.Data["success"] == true {
			subEnd = true
		}
	}
	evMu.Unlock()
	if !subStart || !subEnd {
		t.Fatalf("EventBus 缺少 subagent_start/subagent_end 事件: start=%v end=%v", subStart, subEnd)
	}

	// 6. allow_write=true 且 Approver=nil 时仍保持 fail-closed；配置 Approver=AllowOnce 后可正常写入
	var writeOut string
	runner.CompleteFactory = func(spec SubAgentChildSpec) Complete {
		step := 0
		return func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls: []Call{{ID: "w1", Name: "write_file", Args: Object{"path": "allowed.txt", "content": "ok"}}},
					Items: []Object{{"role": "assistant", "content": ""}},
				}, nil
			}
			writeOut = str(history[len(history)-1]["content"])
			return Reply{Text: "write step done", Items: []Object{{"role": "assistant", "content": "write step done"}}}, nil
		}
	}

	resDenied := runner.Run(SubAgentTask{ID: "child-w-deny", Role: "implementer", Task: "写文件", AllowWrite: true})
	if !resDenied.Success || !strings.Contains(writeOut, "用户拒绝了本次工具调用（write_file）") {
		t.Fatalf("allow_write=true 且父 Approver=nil 时应 fail-closed 拒绝写入: res=%+v out=%q", resDenied, writeOut)
	}
	if _, statErr := os.Stat(filepath.Join(ws, "allowed.txt")); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatal("fail-closed 时不应创建 allowed.txt")
	}

	approvals := 0
	parentAgent.Approver = func(req ApprovalRequest) ApprovalDecision {
		approvals++
		return AllowOnce
	}
	resAllowed := runner.Run(SubAgentTask{ID: "child-w-ok", Role: "implementer", Task: "写文件", AllowWrite: true})
	if !resAllowed.Success || approvals != 1 {
		t.Fatalf("allow_write=true 且父 Approver 放行时应成功写入: res=%+v approvals=%d", resAllowed, approvals)
	}
	data, err := os.ReadFile(filepath.Join(ws, "allowed.txt"))
	if err != nil || string(data) != "ok" {
		t.Fatalf("allowed.txt 未写入或内容不符: %q err=%v", string(data), err)
	}
}

func TestTaskSchedulerBoundedConcurrencyOrderAndFailureIsolation(t *testing.T) {
	ws := t.TempDir()
	bus := NewEventBus()
	pm := NewPluginManager(bus, nil)
	parentAgent := Agent{
		Protocol:      "chat",
		Model:         "parent-mock",
		SessionID:     "sched-s1",
		WorkspaceRoot: ws,
		EventBus:      bus,
		Plugins:       pm,
	}

	var active atomic.Int32
	var peak atomic.Int32

	runner := NewSubAgentRunner(&parentAgent, nil)
	runner.CompleteFactory = func(spec SubAgentChildSpec) Complete {
		return func(history []Object, _ Emit) (Reply, error) {
			cur := active.Add(1)
			for {
				prev := peak.Load()
				if cur <= prev || peak.CompareAndSwap(prev, cur) {
					break
				}
			}
			defer active.Add(-1)

			// 模拟不同任务耗时，确保乱序完成但最终结果仍按输入顺序返回
			time.Sleep(40 * time.Millisecond)

			if spec.Task.ID == "task-2-fail" {
				return Reply{}, errors.New("模拟子任务失败")
			}
			return Reply{
				Text:       "ok:" + spec.Task.ID,
				Items:      []Object{{"role": "assistant", "content": "ok:" + spec.Task.ID}},
				Usage:      Usage{InputTokens: 20, OutputTokens: 10, TotalTokens: 30},
				DurationMs: 40,
			}, nil
		}
	}

	scheduler := NewTaskScheduler(runner, 2)
	pm.Register(SubAgentPlugin{Scheduler: scheduler})

	tasks := []SubAgentTask{
		{ID: "task-0", Role: "research", Task: "任务 0"},
		{ID: "task-1", Role: "reviewer", Task: "任务 1"},
		{ID: "task-2-fail", Role: "research", Task: "任务 2（预期失败）"},
		{ID: "task-3", Role: "research", Task: "任务 3"},
		{ID: "task-4", Role: "reviewer", Task: "任务 4"},
		{ID: "task-5", Role: "research", Task: "任务 5"},
	}

	results := scheduler.RunParallel(tasks, 2)
	if len(results) != len(tasks) {
		t.Fatalf("返回结果数不符: got=%d want=%d", len(results), len(tasks))
	}

	// 1. 验证并发峰值严格受限于 maxConcurrency=2（且确实发生了并发）
	gotPeak := peak.Load()
	if gotPeak < 2 || gotPeak > 2 {
		t.Fatalf("并发峰值应为 2（<= maxConcurrency 且真实并发），实际=%d", gotPeak)
	}

	// 2. 验证结果严格保持输入顺序，且单任务失败不影响兄弟任务
	for i, wantTask := range tasks {
		got := results[i]
		if got.ID != wantTask.ID {
			t.Fatalf("results[%d].ID 不符: got=%q want=%q", i, got.ID, wantTask.ID)
		}
		if wantTask.ID == "task-2-fail" {
			if got.Success || !strings.Contains(got.Error, "模拟子任务失败") {
				t.Fatalf("失败任务结果异常: %+v", got)
			}
		} else {
			if !got.Success || got.Output != "ok:"+wantTask.ID {
				t.Fatalf("兄弟任务应隔离成功: idx=%d got=%+v", i, got)
			}
		}
	}

	// 3. 验证 5 个成功任务的用量线程安全地汇总到父 Agent（5 * 30 = 150 tokens）
	u := parentAgent.Usage()
	if u.Requests != 5 || u.TotalTokens != 150 {
		t.Fatalf("并发子任务汇总到父 Agent 的用量异常: %+v", u)
	}

	// 4. 验证 /tasks 历史记录包含全部 6 条记录
	recent := scheduler.RecentTasks(0)
	if len(recent) != 6 {
		t.Fatalf("RecentTasks 应记录 6 条子任务，实际=%d", len(recent))
	}

	// 5. 验证并发上限钳制到 maxAllowedConcurrency (5)
	if clamped := clampConcurrency(99); clamped != maxAllowedConcurrency {
		t.Fatalf("并发上限应钳制为 %d，实际=%d", maxAllowedConcurrency, clamped)
	}
}

func TestParseCLIArgsStage6Flags(t *testing.T) {
	opts, err := parseCLIArgs([]string{
		"--local", "chat",
		"--mcp-config", "/tmp/mcp.json",
		"--max-concurrency", "4",
		"你好",
	})
	if err != nil {
		t.Fatal(err)
	}
	if opts.mcpConfigPath != "/tmp/mcp.json" || opts.maxConcurrency != 4 {
		t.Fatalf("空格形式 Stage 6 参数解析异常: %+v", opts)
	}

	optsEq, err := parseCLIArgs([]string{
		"--mcp-config=/tmp/other-mcp.json",
		"--max-concurrency=5",
		"--mcp-demo-server",
	})
	if err != nil {
		t.Fatal(err)
	}
	if optsEq.mcpConfigPath != "/tmp/other-mcp.json" || optsEq.maxConcurrency != 5 || !optsEq.mcpDemoServer {
		t.Fatalf("等号形式 Stage 6 参数解析异常: %+v", optsEq)
	}

	if _, err := parseCLIArgs([]string{"--mcp-config"}); err == nil {
		t.Fatal("--mcp-config 缺少路径时应报错")
	}
	if _, err := parseCLIArgs([]string{"--max-concurrency"}); err == nil {
		t.Fatal("--max-concurrency 缺少数字时应报错")
	}
	if _, err := parseCLIArgs([]string{"--max-concurrency", "0"}); err == nil {
		t.Fatal("--max-concurrency 0 应报错")
	}
	if _, err := parseCLIArgs([]string{"--max-concurrency=6"}); err == nil {
		t.Fatal("--max-concurrency 超过 5 时应报错")
	}
}
