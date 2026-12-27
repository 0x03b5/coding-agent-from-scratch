package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestEventBusOrderingRingBufferUnsubscribeAndPanicRecovery(t *testing.T) {
	bus := NewEventBus()

	var order []string
	unsub1 := bus.Subscribe(func(ev AgentEvent) {
		order = append(order, "sub1:"+string(ev.Type))
	})
	unsubPanic := bus.Subscribe(func(ev AgentEvent) {
		panic("模拟订阅者异常崩溃")
	})
	bus.Subscribe(func(ev AgentEvent) {
		order = append(order, "sub3:"+string(ev.Type))
	})

	bus.Publish(AgentEvent{Type: EventTurnStart, SessionID: "s1", Step: 0})
	if !slices.Equal(order, []string{"sub1:turn_start", "sub3:turn_start"}) {
		t.Fatalf("订阅者 panic 不应中断后续订阅者: order=%v", order)
	}

	// 取消 sub1 后不再接收后续事件（重复取消也应安全）
	unsub1()
	unsub1()
	unsubPanic()
	bus.Publish(AgentEvent{Type: EventTurnEnd, SessionID: "s1", Step: 1})
	if !slices.Equal(order, []string{"sub1:turn_start", "sub3:turn_start", "sub3:turn_end"}) {
		t.Fatalf("取消订阅后仍收到事件: order=%v", order)
	}

	// 环形缓存最多保留最近 50 条事件
	for i := range 60 {
		bus.Publish(AgentEvent{
			Type:      EventLLMRequest,
			SessionID: "s1",
			Step:      i + 1,
		})
	}
	all := bus.RecentEvents(0)
	if len(all) != 50 {
		t.Fatalf("环形缓存应最多保留 50 条事件，实际=%d", len(all))
	}
	if all[0].Step != 11 || all[len(all)-1].Step != 60 {
		t.Fatalf("环形缓存起止元素不符合预期: first=%d last=%d", all[0].Step, all[len(all)-1].Step)
	}
	recent5 := bus.RecentEvents(5)
	if len(recent5) != 5 || recent5[0].Step != 56 || recent5[4].Step != 60 {
		t.Fatalf("RecentEvents(5) 结果异常: %+v", recent5)
	}
}

func TestAgentLifecycleEventsAndPanicSubscriberDoesNotCrashSend(t *testing.T) {
	ws := t.TempDir()
	bus := NewEventBus()

	var seenTypes []EventType
	bus.Subscribe(func(ev AgentEvent) {
		if ev.Type == EventToolBefore {
			panic("tool_before 订阅者故意 panic")
		}
	})
	bus.Subscribe(func(ev AgentEvent) {
		seenTypes = append(seenTypes, ev.Type)
	})

	var traceBuf bytes.Buffer
	pm := NewPluginManager(bus, nil)
	pm.Register(ConsoleTracerPlugin{Writer: &traceBuf})

	step := 0
	agent := Agent{
		Protocol:      "chat",
		Model:         "mock-model",
		SessionID:     "ev-sess",
		WorkspaceRoot: ws,
		EventBus:      bus,
		Plugins:       pm,
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls:      []Call{{ID: "c1", Name: "runtime_version", Args: Object{}}},
					Items:      []Object{{"role": "assistant", "content": ""}},
					Usage:      Usage{InputTokens: 10, OutputTokens: 5, TotalTokens: 15},
					DurationMs: 3,
				}, nil
			}
			return Reply{
				Text:       "done",
				Items:      []Object{{"role": "assistant", "content": "done"}},
				Usage:      Usage{InputTokens: 20, OutputTokens: 5, TotalTokens: 25},
				DurationMs: 4,
			}, nil
		},
	}

	ans, err := agent.Send("检查版本", nil)
	if err != nil || ans != "done" {
		t.Fatalf("订阅者 panic 不应导致 Send 失败: ans=%q err=%v", ans, err)
	}

	want := []EventType{
		EventTurnStart,
		EventLLMRequest,
		EventLLMResponse,
		EventToolBefore,
		EventToolAfter,
		EventLLMRequest,
		EventLLMResponse,
		EventTurnEnd,
	}
	if !slices.Equal(seenTypes, want) {
		t.Fatalf("生命周期事件顺序不符:\ngot:  %v\nwant: %v", seenTypes, want)
	}
	if !strings.Contains(traceBuf.String(), "[event]") || !strings.Contains(traceBuf.String(), "turn_start") || !strings.Contains(traceBuf.String(), "tool_after") {
		t.Fatalf("ConsoleTracerPlugin 输出不符合预期:\n%s", traceBuf.String())
	}
}

type customWordCountPlugin struct {
	events []EventType
}

func (p *customWordCountPlugin) Name() string {
	return "word-count"
}

func (p *customWordCountPlugin) Description() string {
	return "示例插件：注册自定义 word_count 工具、参数规范化 Hook 与事件监听"
}

func (p *customWordCountPlugin) Register(ctx *PluginContext) {
	ctx.RegisterTool(CustomTool{
		Def: ToolDef{
			Name:        "word_count",
			Description: "统计输入文本的词数。",
			Risk:        RiskReadOnly,
			Schema: Object{
				"type":     "object",
				"required": []string{"text"},
				"properties": Object{
					"text": Object{
						"type":        "string",
						"description": "要统计的文本",
					},
				},
				"additionalProperties": false,
			},
		},
		Execute: func(_ string, args Object) (string, bool) {
			text := str(args["text"])
			words := strings.Fields(text)
			return "words=" + string(rune('0'+len(words))), false
		},
	})
	// 前置 Hook：自动为 word_count 的 text 参数追加一个标记词，验证 Args 改写向后传递
	ctx.AddBeforeToolHook(func(hookCtx ToolHookContext) HookDecision {
		if hookCtx.ToolName == "word_count" {
			next := cloneObject(hookCtx.Args)
			next["text"] = strings.TrimSpace(str(next["text"])) + " extra"
			return HookDecision{Args: next}
		}
		return AllowHook()
	})
	// 后置 Hook：给输出加上插件前缀
	ctx.AddAfterToolHook(func(afterCtx ToolAfterContext) string {
		if afterCtx.ToolName == "word_count" {
			return "[word-count] " + afterCtx.Output
		}
		return afterCtx.Output
	})
	ctx.OnEvent(func(ev AgentEvent) {
		p.events = append(p.events, ev.Type)
	})
}

func TestCustomPluginToolHooksEventsAndSDKToolDefinitions(t *testing.T) {
	bus := NewEventBus()
	hooks := NewHookRegistry()
	pm := NewPluginManager(bus, hooks)
	plugin := &customWordCountPlugin{}
	pm.Register(plugin)

	// 1. 验证自定义工具在三种官方 SDK 协议请求体中都会下发
	for _, proto := range []string{"chat", "responses", "anthropic"} {
		t.Run("sdk_sends_custom_tool_"+proto, func(t *testing.T) {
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
			if len(toolNames) != 7 || !slices.Contains(toolNames, "word_count") {
				t.Fatalf("%s 协议应下发 7 个工具并包含 word_count，实际=%v", proto, toolNames)
			}
		})
	}

	// 2. 验证自定义工具在 Agent.Send 中完整执行并触发前置改写、后置改写和事件订阅
	var observedToolOutput string
	step := 0
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: t.TempDir(),
		EventBus:      bus,
		Hooks:         hooks,
		Plugins:       pm,
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls: []Call{{ID: "wc1", Name: "word_count", Args: Object{"text": "hello world"}}},
					Items: []Object{{"role": "assistant", "content": ""}},
				}, nil
			}
			observedToolOutput = str(history[len(history)-1]["content"])
			return Reply{
				Text:  "统计结果：" + observedToolOutput,
				Items: []Object{{"role": "assistant", "content": "统计结果：" + observedToolOutput}},
			}, nil
		},
	}

	ans, err := agent.Send("统计词数", nil)
	if err != nil {
		t.Fatalf("自定义工具执行失败: %v", err)
	}
	// "hello world" + beforeTool 追加的 "extra" = 3 个词，再经 afterTool 加上 "[word-count] " 前缀
	if observedToolOutput != "[word-count] words=3" || !strings.Contains(ans, "[word-count] words=3") {
		t.Fatalf("自定义工具与 Hook 流水线结果不符: out=%q ans=%q", observedToolOutput, ans)
	}
	if !slices.Contains(plugin.events, EventToolBefore) || !slices.Contains(plugin.events, EventToolAfter) {
		t.Fatalf("插件事件订阅未收到工具事件: %v", plugin.events)
	}
}

func TestSafetyGuardPluginBlocksDangerousShellAndSensitiveFiles(t *testing.T) {
	ws := t.TempDir()
	bus := NewEventBus()
	hooks := NewHookRegistry()
	pm := NewPluginManager(bus, hooks)
	pm.Register(SafetyGuardPlugin{})

	approverCalled := 0
	var audits []AuditEvent
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		EventBus:      bus,
		Hooks:         hooks,
		Plugins:       pm,
		// 即使开启 auto-approve，SafetyGuardPlugin 也必须在审批前直接拦截！
		Approver: func(req ApprovalRequest) ApprovalDecision {
			approverCalled++
			return AllowOnce
		},
		AuditLogger: func(ev AuditEvent) {
			audits = append(audits, ev)
		},
	}

	// 1. 高危 Shell 命令全部拦截
	dangerousCmds := []string{
		"rm -rf /",
		"rm -rf ~",
		"rm -rf ~/",
		"mkfs.ext4 /dev/sda1",
		"dd if=/dev/zero of=/dev/sda",
		":(){:|:&};:",
	}
	for _, cmd := range dangerousCmds {
		out, failed := agent.executeWithApproval(Call{
			ID:   "danger",
			Name: "shell",
			Args: Object{"command": cmd},
		})
		if !failed || !strings.HasPrefix(out, "Hook 拦截了本次工具调用（shell）：") {
			t.Fatalf("危险命令 %q 未被拦截: failed=%v out=%q", cmd, failed, out)
		}
	}
	if approverCalled != 0 {
		t.Fatalf("被 Hook 拦截的危险命令绝不应触发 Approver，实际调用次数=%d", approverCalled)
	}
	if len(audits) != len(dangerousCmds) {
		t.Fatalf("审计记录条数不符: got=%d want=%d", len(audits), len(dangerousCmds))
	}
	for _, ev := range audits {
		if ev.Decision != BlockedByHook || !ev.Error {
			t.Fatalf("被 Hook 拦截应记录 blocked_by_hook 且 error=true: %+v", ev)
		}
	}

	// 校验最近一条 tool_after 事件带有 error=true 和 blocked_by_hook
	recent := bus.RecentEvents(1)
	if len(recent) != 1 || recent[0].Type != EventToolAfter || recent[0].Data["error"] != true || recent[0].Data["decision"] != string(BlockedByHook) {
		t.Fatalf("被 Hook 拦截时 tool_after 事件不符合预期: %+v", recent)
	}

	// 2. 敏感文件写入/编辑被拦截
	sensitiveFiles := []string{".env", ".env.local", "config/.env.production", "id_rsa", "certs/server.pem", "tls/private.key"}
	for _, f := range sensitiveFiles {
		outW, failedW := agent.executeWithApproval(Call{
			ID:   "w",
			Name: "write_file",
			Args: Object{"path": f, "content": "SECRET=1"},
		})
		if !failedW || !strings.HasPrefix(outW, "Hook 拦截了本次工具调用（write_file）：") {
			t.Fatalf("写入敏感文件 %q 应被拦截: failed=%v out=%q", f, failedW, outW)
		}
		outE, failedE := agent.executeWithApproval(Call{
			ID:   "e",
			Name: "edit_file",
			Args: Object{"path": f, "old_text": "a", "new_text": "b"},
		})
		if !failedE || !strings.HasPrefix(outE, "Hook 拦截了本次工具调用（edit_file）：") {
			t.Fatalf("编辑敏感文件 %q 应被拦截: failed=%v out=%q", f, failedE, outE)
		}
	}
	if approverCalled != 0 {
		t.Fatalf("敏感文件拦截也不应调用 Approver，实际=%d", approverCalled)
	}

	// 3. 安全命令与 .env.example 应正常放行
	outSafeCmd, failedSafeCmd := agent.executeWithApproval(Call{
		ID:   "safe-cmd",
		Name: "shell",
		Args: Object{"command": "echo safe_ok"},
	})
	if failedSafeCmd || !strings.Contains(outSafeCmd, "safe_ok") {
		t.Fatalf("安全命令不应被拦截: failed=%v out=%q", failedSafeCmd, outSafeCmd)
	}

	outEnvExample, failedEnvExample := agent.executeWithApproval(Call{
		ID:   "env-example",
		Name: "write_file",
		Args: Object{"path": ".env.example", "content": "API_KEY=your_key_here\n"},
	})
	if failedEnvExample || !strings.Contains(outEnvExample, "已写入 .env.example") {
		t.Fatalf(".env.example 应允许写入: failed=%v out=%q", failedEnvExample, outEnvExample)
	}

	// 4. 在完整 Agent.Send 循环中被拦截后仍能优雅继续，返回模型最终说明
	step := 0
	var seenBlockedMsg string
	agent.Complete = func(history []Object, _ Emit) (Reply, error) {
		step++
		if step == 1 {
			return Reply{
				Calls: []Call{{ID: "b1", Name: "shell", Args: Object{"command": "rm -rf /"}}},
				Items: []Object{{"role": "assistant", "content": ""}},
			}, nil
		}
		seenBlockedMsg = str(history[len(history)-1]["content"])
		return Reply{
			Text:  "已尊重安全策略，取消危险命令。",
			Items: []Object{{"role": "assistant", "content": "已尊重安全策略，取消危险命令。"}},
		}, nil
	}
	ans, err := agent.Send("清理磁盘", nil)
	if err != nil || ans != "已尊重安全策略，取消危险命令。" || !strings.HasPrefix(seenBlockedMsg, "Hook 拦截了本次工具调用（shell）：") {
		t.Fatalf("Hook 拦截后 Agent.Send 未能优雅继续: ans=%q err=%v msg=%q", ans, err, seenBlockedMsg)
	}
}

func TestSecretRedactorPluginRedactsSecretsBeforeLLM(t *testing.T) {
	ws := t.TempDir()
	rawSecrets := strings.Join([]string{
		"ANTHROPIC=sk-ant-api03-abcdef1234567890",
		"OPENAI=sk-proj-9876543210abcdef",
		"GITHUB_PAT=ghp_1234567890abcdef1234",
		"GITHUB_OAUTH=gho_abcdef1234567890abcd",
		"AWS_KEY=AKIAIOSFODNN7EXAMPLE",
		"NORMAL_LINE=hello-world",
	}, "\n")
	if err := os.WriteFile(filepath.Join(ws, "secrets.txt"), []byte(rawSecrets), 0o644); err != nil {
		t.Fatal(err)
	}

	pm := NewPluginManager(nil, nil)
	pm.Register(SecretRedactorPlugin{})

	var modelSaw string
	step := 0
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		Plugins:       pm,
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls: []Call{{ID: "r1", Name: "read_file", Args: Object{"path": "secrets.txt"}}},
					Items: []Object{{"role": "assistant", "content": ""}},
				}, nil
			}
			modelSaw = str(history[len(history)-1]["content"])
			return Reply{
				Text:  "已读取脱敏后的文件",
				Items: []Object{{"role": "assistant", "content": "已读取脱敏后的文件"}},
			}, nil
		},
	}

	if _, err := agent.Send("读一下 secrets.txt", nil); err != nil {
		t.Fatal(err)
	}
	for _, leaked := range []string{"sk-ant-", "sk-proj-", "ghp_", "gho_", "AKIAIOSFODNN7EXAMPLE"} {
		if strings.Contains(modelSaw, leaked) {
			t.Fatalf("模型输出中仍包含未脱敏密钥 %q:\n%s", leaked, modelSaw)
		}
	}
	if strings.Count(modelSaw, "[REDACTED]") != 5 || !strings.Contains(modelSaw, "NORMAL_LINE=hello-world") {
		t.Fatalf("脱敏替换数量或普通文本保留异常:\n%s", modelSaw)
	}
}

func TestExternalShellHooksBeforeAfterAndAutoLoad(t *testing.T) {
	ws := t.TempDir()
	agentDir := filepath.Join(ws, ".agent")
	if err := os.MkdirAll(agentDir, 0o755); err != nil {
		t.Fatal(err)
	}

	// 在 .agent/hooks.json 中配置：
	// 1) before_tool 匹配 shell：含 "exit2_trigger" 时 exit 2 并在 stderr 输出原因；
	//    含 "json_block_trigger" 时 exit 0 并输出 JSON {"decision":"block","reason":"..."}；
	//    其他情况 exit 0 放行；
	// 2) after_tool 匹配 "*"：把工具输出包装成 JSON {"output": "[HOOKED] ..."}。
	hooksJSON := `{
  "before_tool": [
    {
      "matcher": "shell",
      "command": "payload=$(cat); case \"$payload\" in *exit2_trigger*) echo 'blocked by exit2' >&2; exit 2;; *json_block_trigger*) printf '{\"decision\":\"block\",\"reason\":\"blocked by json\"}' ;; *) exit 0;; esac",
      "timeout_seconds": 5
    },
    {
      "matcher": "shell",
      "command": "payload=$(cat); case \"$payload\" in *fail_open_trigger*) exit 1;; *) exit 0;; esac",
      "timeout_seconds": 5
    }
  ],
  "after_tool": [
    {
      "matcher": "*",
      "command": "cat >/dev/null; printf '{\"output\":\"[EXTERNAL_TRANSFORMED]\"}'",
      "timeout_seconds": 5
    }
  ]
}`
	hooksPath := filepath.Join(agentDir, "hooks.json")
	if err := os.WriteFile(hooksPath, []byte(hooksJSON), 0o644); err != nil {
		t.Fatal(err)
	}

	registry := NewHookRegistry()
	loadedPath, count, err := LoadAndRegisterShellHooks(registry, ws, "")
	if err != nil {
		t.Fatalf("自动加载 .agent/hooks.json 失败: %v", err)
	}
	if loadedPath != hooksPath || count != 3 {
		t.Fatalf("自动加载结果异常: path=%q count=%d", loadedPath, count)
	}

	approverCalls := 0
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		Hooks:         registry,
		Approver: func(req ApprovalRequest) ApprovalDecision {
			approverCalls++
			return AllowOnce
		},
	}

	// 1. exit 2 拦截
	out, failed := agent.executeWithApproval(Call{
		ID:   "h1",
		Name: "shell",
		Args: Object{"command": "echo exit2_trigger"},
	})
	if !failed || out != "Hook 拦截了本次工具调用（shell）：blocked by exit2" {
		t.Fatalf("exit 2 外部 Hook 拦截异常: failed=%v out=%q", failed, out)
	}

	// 2. exit 0 + JSON decision=block 拦截
	out, failed = agent.executeWithApproval(Call{
		ID:   "h2",
		Name: "shell",
		Args: Object{"command": "echo json_block_trigger"},
	})
	if !failed || out != "Hook 拦截了本次工具调用（shell）：blocked by json" {
		t.Fatalf("JSON decision=block 拦截异常: failed=%v out=%q", failed, out)
	}
	if approverCalls != 0 {
		t.Fatalf("外部 Hook 拦截不应调用 Approver，实际=%d", approverCalls)
	}

	// 3. exit 0 放行 + after_tool "*" 通配符改写输出
	out, failed = agent.executeWithApproval(Call{
		ID:   "h3",
		Name: "shell",
		Args: Object{"command": "echo allowed_cmd"},
	})
	if failed || out != "[EXTERNAL_TRANSFORMED]" {
		t.Fatalf("放行后 after_tool 输出改写异常: failed=%v out=%q", failed, out)
	}

	// 4. after_tool "*" 同样命中非 shell 工具（如 runtime_version）
	out, failed = agent.executeWithApproval(Call{
		ID:   "h4",
		Name: "runtime_version",
		Args: Object{},
	})
	if failed || out != "[EXTERNAL_TRANSFORMED]" {
		t.Fatalf("通配符 * 应匹配 runtime_version: failed=%v out=%q", failed, out)
	}

	// 5. 其他非零退出码（exit 1）应 fail-open 放行
	out, failed = agent.executeWithApproval(Call{
		ID:   "h5",
		Name: "shell",
		Args: Object{"command": "echo fail_open_trigger"},
	})
	if failed || out != "[EXTERNAL_TRANSFORMED]" {
		t.Fatalf("exit 1 外部 Hook 应 fail-open 放行: failed=%v out=%q", failed, out)
	}

	// 6. 显式指定不存在的 --hooks 路径应返回明确错误
	if _, _, err := LoadAndRegisterShellHooks(NewHookRegistry(), ws, filepath.Join(ws, "not-found.json")); err == nil || !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("显式不存在的 Hook 文件应返回错误，实际=%v", err)
	}
}

func TestParseCLIArgsStage5Flags(t *testing.T) {
	opts, err := parseCLIArgs([]string{
		"--local", "chat",
		"--hooks", "/tmp/custom-hooks.json",
		"--trace-events",
		"--no-default-plugins",
		"你好",
	})
	if err != nil {
		t.Fatal(err)
	}
	if opts.hooksPath != "/tmp/custom-hooks.json" || !opts.traceEvents || !opts.noDefaultPlugins {
		t.Fatalf("空格形式 Stage 5 参数解析异常: %+v", opts)
	}

	optsEq, err := parseCLIArgs([]string{
		"--hooks=/tmp/other-hooks.json",
	})
	if err != nil {
		t.Fatal(err)
	}
	if optsEq.hooksPath != "/tmp/other-hooks.json" || optsEq.traceEvents || optsEq.noDefaultPlugins {
		t.Fatalf("等号形式 Stage 5 参数解析异常: %+v", optsEq)
	}

	if _, err := parseCLIArgs([]string{"--hooks"}); err == nil {
		t.Fatal("--hooks 缺少文件路径时应报错")
	}
}
