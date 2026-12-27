package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestHistoryAndRollback(t *testing.T) {
	var lengths []int
	agent := Agent{Protocol: "chat", Complete: func(history []Object, _ Emit) (Reply, error) {
		lengths = append(lengths, len(history))
		if history[len(history)-1]["content"] == "失败" {
			return Reply{}, errors.New("连接中断")
		}
		return Reply{Text: "ok", Items: []Object{{"role": "assistant", "content": "ok"}}}, nil
	}}
	for _, q := range []string{"第一次", "失败", "第二次", "重置"} {
		if q == "重置" {
			agent.Reset()
		}
		_, err := agent.Send(q, nil)
		if (err != nil) != (q == "失败") {
			t.Fatalf("%s: %v", q, err)
		}
	}
	if !slices.Equal(lengths, []int{1, 3, 3, 1}) {
		t.Fatal(lengths)
	}
}

func TestLimitAndUnknownTool(t *testing.T) {
	call := Call{ID: "x", Name: "unknown_tool", Args: Object{}}
	if _, failed := executeTool(".", call); !failed {
		t.Fatal("接受了未知工具")
	}
	attempts := 0
	a := Agent{
		Protocol: "chat",
		Complete: func([]Object, Emit) (Reply, error) {
			attempts++
			return Reply{Calls: []Call{call}}, nil
		},
	}
	if _, err := a.Send("循环", nil); err == nil || attempts != maxSteps || maxSteps != 12 || len(a.history) != 0 {
		t.Fatalf("未按上限退出: attempts=%d maxSteps=%d history=%d", attempts, maxSteps, len(a.history))
	}
}

func TestSessionUsageAccumulationAndReset(t *testing.T) {
	step := 0
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: t.TempDir(),
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls:      []Call{{ID: "c1", Name: "runtime_version", Args: Object{}}},
					Items:      []Object{{"role": "assistant", "content": "call"}},
					Usage:      Usage{InputTokens: 100, OutputTokens: 20, TotalTokens: 120},
					DurationMs: 15,
				}, nil
			}
			return Reply{
				Text:       "done",
				Items:      []Object{{"role": "assistant", "content": "done"}},
				Usage:      Usage{InputTokens: 150, OutputTokens: 30}, // TotalTokens=0 应自动相加为 180
				DurationMs: 25,
			}, nil
		},
	}

	if _, err := agent.Send("查版本", nil); err != nil {
		t.Fatal(err)
	}
	u := agent.Usage()
	if u.Requests != 2 || u.InputTokens != 250 || u.OutputTokens != 50 || u.TotalTokens != 300 || u.TotalLatencyMs != 40 {
		t.Fatalf("SessionUsage 累计结果异常: %+v", u)
	}

	agent.Reset()
	if got := agent.Usage(); got != (SessionUsage{}) {
		t.Fatalf("Reset 应清空 SessionUsage，实际=%+v", got)
	}
}

func TestJSONLAuditLogging(t *testing.T) {
	ws := t.TempDir()
	logPath := filepath.Join(ws, "logs", "audit.jsonl")

	logger, closeLog, err := newJSONLAuditLogger(logPath)
	if err != nil {
		t.Fatal(err)
	}

	step := 0
	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		AuditLogger:   logger,
		Approver: func(req ApprovalRequest) ApprovalDecision {
			if req.ToolName == "write_file" {
				return AllowOnce
			}
			return Deny
		},
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			switch step {
			case 1:
				return Reply{
					Calls: []Call{
						{ID: "1", Name: "runtime_version", Args: Object{}},
						{ID: "2", Name: "write_file", Args: Object{"path": "ok.txt", "content": "hello"}},
						{ID: "3", Name: "edit_file", Args: Object{"path": "ok.txt", "old_text": "hello", "new_text": "world"}},
					},
					Items: []Object{{"role": "assistant", "content": "tools"}},
				}, nil
			default:
				return Reply{Text: "finished", Items: []Object{{"role": "assistant", "content": "finished"}}}, nil
			}
		},
	}

	if _, err := agent.Send("测试审计日志", nil); err != nil {
		t.Fatal(err)
	}
	if err := closeLog(); err != nil {
		t.Fatal(err)
	}

	raw, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(string(raw)), "\n")
	if len(lines) != 3 {
		t.Fatalf("应写入 3 条 JSONL 审计记录，实际=%d:\n%s", len(lines), string(raw))
	}

	var events []AuditEvent
	for _, line := range lines {
		var ev AuditEvent
		if err := json.Unmarshal([]byte(line), &ev); err != nil {
			t.Fatalf("审计日志行不是合法 JSON: %v (%s)", err, line)
		}
		if ev.Timestamp == "" {
			t.Fatalf("审计记录缺少 timestamp: %+v", ev)
		}
		events = append(events, ev)
	}

	if events[0].ToolName != "runtime_version" || events[0].Risk != RiskReadOnly || events[0].Decision != AutoReadOnly || events[0].Error {
		t.Fatalf("第 1 条只读审计记录异常: %+v", events[0])
	}
	if events[1].ToolName != "write_file" || events[1].Risk != RiskWrite || events[1].Decision != AllowOnce || events[1].Error {
		t.Fatalf("第 2 条允许写入审计记录异常: %+v", events[1])
	}
	if events[2].ToolName != "edit_file" || events[2].Risk != RiskWrite || events[2].Decision != Deny || !events[2].Error {
		t.Fatalf("第 3 条拒绝编辑审计记录异常: %+v", events[2])
	}
}

func TestApprovalAllowOnce(t *testing.T) {
	ws := t.TempDir()
	prompts := 0
	var seenReq ApprovalRequest
	step := 0

	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		Approver: func(req ApprovalRequest) ApprovalDecision {
			prompts++
			seenReq = req
			return AllowOnce
		},
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			switch step {
			case 1:
				return Reply{
					Calls: []Call{{ID: "c1", Name: "write_file", Args: Object{"path": "a.txt", "content": "one"}}},
					Items: []Object{{"role": "assistant", "content": "写 a.txt"}},
				}, nil
			case 2:
				return Reply{
					Calls: []Call{{ID: "c2", Name: "write_file", Args: Object{"path": "b.txt", "content": "two"}}},
					Items: []Object{{"role": "assistant", "content": "写 b.txt"}},
				}, nil
			default:
				return Reply{Text: "done", Items: []Object{{"role": "assistant", "content": "done"}}}, nil
			}
		},
	}

	ans, err := agent.Send("写两个文件", nil)
	if err != nil || ans != "done" {
		t.Fatalf("Send 失败: ans=%q err=%v", ans, err)
	}
	if prompts != 2 {
		t.Fatalf("AllowOnce 应该每次都询问审批，实际=%d", prompts)
	}
	if seenReq.ToolName != "write_file" || seenReq.Risk != RiskWrite || !strings.Contains(seenReq.Summary, "b.txt") {
		t.Fatalf("ApprovalRequest 字段不符合预期: %+v", seenReq)
	}
	dataA, err := os.ReadFile(filepath.Join(ws, "a.txt"))
	if err != nil || string(dataA) != "one" {
		t.Fatalf("a.txt 内容异常: %q %v", string(dataA), err)
	}
	dataB, err := os.ReadFile(filepath.Join(ws, "b.txt"))
	if err != nil || string(dataB) != "two" {
		t.Fatalf("b.txt 内容异常: %q %v", string(dataB), err)
	}
}

func TestApprovalAllowSessionAndReset(t *testing.T) {
	ws := t.TempDir()
	prompts := 0
	callSeq := 0

	agent := Agent{
		Protocol:      "chat",
		WorkspaceRoot: ws,
		Approver: func(req ApprovalRequest) ApprovalDecision {
			prompts++
			return AllowSession
		},
		Complete: func(history []Object, _ Emit) (Reply, error) {
			last := history[len(history)-1]
			if last["role"] == "tool" {
				return Reply{Text: "ok", Items: []Object{{"role": "assistant", "content": "ok"}}}, nil
			}
			callSeq++
			name := filepath.Join("f" + string(rune('0'+callSeq)) + ".txt")
			return Reply{
				Calls: []Call{{ID: "c", Name: "write_file", Args: Object{"path": name, "content": "hi"}}},
				Items: []Object{{"role": "assistant", "content": "write"}},
			}, nil
		},
	}

	if _, err := agent.Send("第一次写", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := agent.Send("第二次写", nil); err != nil {
		t.Fatal(err)
	}
	if prompts != 1 {
		t.Fatalf("AllowSession 应只提示 1 次，实际=%d", prompts)
	}

	agent.Reset()
	if _, err := agent.Send("重置后第三次写", nil); err != nil {
		t.Fatal(err)
	}
	if prompts != 2 {
		t.Fatalf("Reset 后应重新提示审批，实际=%d", prompts)
	}
}

func TestApprovalDenyAndFailClosed(t *testing.T) {
	t.Run("deny_blocks_side_effect_and_notifies_model", func(t *testing.T) {
		ws := t.TempDir()
		var observedContent string
		var observedIsError bool
		step := 0

		agent := Agent{
			Protocol:      "anthropic",
			WorkspaceRoot: ws,
			Approver: func(req ApprovalRequest) ApprovalDecision {
				return Deny
			},
			Complete: func(history []Object, _ Emit) (Reply, error) {
				step++
				if step == 1 {
					return Reply{
						Calls: []Call{{
							ID:   "tool-1",
							Name: "write_file",
							Args: Object{"path": "blocked.txt", "content": "should not exist"},
						}},
						Items: []Object{{"role": "assistant", "content": []Object{{"type": "text", "text": "trying write"}}}},
					}, nil
				}
				last := history[len(history)-1]
				blocks, _ := last["content"].([]Object)
				if len(blocks) == 1 {
					observedContent = str(blocks[0]["content"])
					observedIsError, _ = blocks[0]["is_error"].(bool)
				}
				return Reply{
					Text:  "收到拒绝，已取消写入",
					Items: []Object{{"role": "assistant", "content": []Object{{"type": "text", "text": "收到拒绝，已取消写入"}}}},
				}, nil
			},
		}

		ans, err := agent.Send("帮我写文件", nil)
		if err != nil || ans != "收到拒绝，已取消写入" {
			t.Fatalf("拒绝后流程应优雅结束: ans=%q err=%v", ans, err)
		}
		if _, statErr := os.Stat(filepath.Join(ws, "blocked.txt")); !errors.Is(statErr, os.ErrNotExist) {
			t.Fatalf("被拒绝的 write_file 不应产生副作用文件，statErr=%v", statErr)
		}
		wantMsg := "用户拒绝了本次工具调用（write_file）"
		if observedContent != wantMsg || !observedIsError {
			t.Fatalf("回传模型的拒绝消息不符: content=%q is_error=%v", observedContent, observedIsError)
		}
	})

	t.Run("nil_approver_is_fail_closed_but_allows_readonly", func(t *testing.T) {
		ws := t.TempDir()
		agent := Agent{
			Protocol:      "chat",
			WorkspaceRoot: ws,
			Approver:      nil,
		}

		ver, failed := agent.executeWithApproval(Call{ID: "r1", Name: "runtime_version", Args: Object{}})
		if failed || ver != runtime.Version() {
			t.Fatalf("只读工具应自动放行: ver=%q failed=%v", ver, failed)
		}

		msg, failed := agent.executeWithApproval(Call{
			ID:   "w1",
			Name: "shell",
			Args: Object{"command": "echo hacked > pwned.txt"},
		})
		if !failed || msg != "用户拒绝了本次工具调用（shell）" {
			t.Fatalf("Approver 为 nil 时应安全拒绝: msg=%q failed=%v", msg, failed)
		}
		if _, statErr := os.Stat(filepath.Join(ws, "pwned.txt")); !errors.Is(statErr, os.ErrNotExist) {
			t.Fatalf("fail-closed 拒绝时不应执行命令")
		}
	})
}

func TestOfflineDemo(t *testing.T) {
	if err := runDemo(); err != nil {
		t.Fatalf("离线演示运行失败: %v", err)
	}
}

func TestSplash(t *testing.T) {
	if os.Getenv("SPLASH_TEST") != "1" {
		t.Skip("本机 Splash 集成测试")
	}
	for _, protocol := range []string{"chat", "responses", "anthropic"} {
		t.Run(protocol, func(t *testing.T) {
			c, err := configure(protocol, true, 60*time.Second, 1, "", "")
			if err != nil {
				t.Fatal(err)
			}
			agent := Agent{Protocol: protocol, Complete: c.Complete}
			var pieces []string
			emit := func(part string) { pieces = append(pieces, part) }
			first, err := agent.Send("记住项目代号 MANGO-725。只回复已记住项目代号。", emit)
			if err != nil || len(pieces) < 2 || !strings.HasSuffix(strings.Join(pieces, ""), first) {
				t.Fatalf("首轮流式回复异常: %v %v", pieces, err)
			}
			pieces = nil
			required := c
			required.RequireTool = true
			agent.Complete = required.Complete
			_, err = agent.Send("请立即调用名为 runtime_version 的工具，无需参数。只回答工具实际返回的版本字符串，禁止推测。", emit)
			if err != nil {
				t.Fatal(err)
			}
			verified := false
			for _, item := range agent.history {
				switch {
				case item["role"] == "tool":
					verified = verified || item["content"] == runtime.Version()
				case item["type"] == "function_call_output":
					verified = verified || item["output"] == runtime.Version()
				case item["role"] == "user":
					blocks, _ := item["content"].([]Object)
					for _, block := range blocks {
						verified = verified || block["content"] == runtime.Version()
					}
				}
			}
			text := strings.Join(pieces, "")
			if !verified || !strings.Contains(text, runtime.Version()) {
				t.Fatalf("真实工具结果=%v, 回复=%s", verified, text)
			}
			agent.Complete = c.Complete
			third, err := agent.Send("仅回答最初的项目代号。", nil)
			if err != nil || !strings.Contains(third, "MANGO-725") {
				t.Fatalf("第三轮 %s %v", third, err)
			}
		})
	}
}
