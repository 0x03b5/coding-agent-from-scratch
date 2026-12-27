package main

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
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

func TestInterleavedCallsAndDisconnect(t *testing.T) {
	raw := `data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"one","arguments":"{"}},{"index":1,"id":"b","function":{"name":"two","arguments":"{"}}]}}]}

data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\"n\":2}"}},{"index":0,"function":{"arguments":"\"n\":1}"}}]},"finish_reason":"tool_calls"}]}

`
	emit := func(string) { t.Fatal("不应打印工具参数") }
	if _, err := readStream("chat", strings.NewReader(raw), emit); err == nil {
		t.Fatal("提前断流应失败")
	}
	reply, err := readStream("chat", strings.NewReader(raw+"data: [DONE]\n\n"), emit)
	if err != nil || len(reply.Calls) != 2 || reply.Calls[0].Args["n"] != float64(1) || reply.Calls[1].Args["n"] != float64(2) {
		t.Fatalf("%v %v", reply.Calls, err)
	}
}

func TestClientToolDefinitionsAndRequireTool(t *testing.T) {
	expectedNames := []string{"runtime_version", "list_files", "read_file", "write_file", "edit_file", "shell"}
	history := []Object{{"role": "user", "content": "查询版本"}}

	for _, protocol := range []string{"chat", "responses", "anthropic"} {
		t.Run(protocol, func(t *testing.T) {
			c := Client{Protocol: protocol, Model: "test-model", RequireTool: true}
			body := c.body(history, false)
			tools, ok := body["tools"].([]Object)
			if !ok || len(tools) != len(expectedNames) {
				t.Fatalf("工具数量不正确: %v", body["tools"])
			}
			var gotNames []string
			for _, tool := range tools {
				if protocol == "chat" {
					gotNames = append(gotNames, str(obj(tool["function"])["name"]))
				} else {
					gotNames = append(gotNames, str(tool["name"]))
				}
			}
			if !slices.Equal(gotNames, expectedNames) {
				t.Fatalf("工具列表不匹配: got=%v want=%v", gotNames, expectedNames)
			}

			choiceObj := obj(body["tool_choice"])
			switch protocol {
			case "chat":
				if str(obj(choiceObj["function"])["name"]) != "runtime_version" {
					t.Fatalf("chat tool_choice 错误: %v", choiceObj)
				}
			case "responses", "anthropic":
				if str(choiceObj["name"]) != "runtime_version" {
					t.Fatalf("%s tool_choice 错误: %v", protocol, choiceObj)
				}
			}
		})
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

	// 第 1 次触发审批并选择 AllowSession
	if _, err := agent.Send("第一次写", nil); err != nil {
		t.Fatal(err)
	}
	// 第 2 次应命中会话白名单，不再提示审批
	if _, err := agent.Send("第二次写", nil); err != nil {
		t.Fatal(err)
	}
	if prompts != 1 {
		t.Fatalf("AllowSession 应只提示 1 次，实际=%d", prompts)
	}

	// Reset 后应清空会话授权，第 3 次必须再次提示审批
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
				// 检查 Anthropic 协议下回传给模型的 tool_result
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
			Approver:      nil, // 未配置审批器
		}

		// 只读工具仍然允许执行
		ver, failed := agent.executeWithApproval(Call{ID: "r1", Name: "runtime_version", Args: Object{}})
		if failed || ver != runtime.Version() {
			t.Fatalf("只读工具应自动放行: ver=%q failed=%v", ver, failed)
		}

		// 写/执行工具必须 fail-closed 拒绝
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
			c, err := configure(protocol, true)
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
