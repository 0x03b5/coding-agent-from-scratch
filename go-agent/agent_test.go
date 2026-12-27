package main

import (
	"errors"
	"os"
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

func TestLimitAndWhitelist(t *testing.T) {
	call := Call{ID: "x", Name: "command", Args: Object{"command": "denied"}}
	if _, failed := execute(call); !failed {
		t.Fatal("接受了未知命令")
	}
	attempts := 0
	a := Agent{
		Protocol: "chat",
		Complete: func([]Object, Emit) (Reply, error) {
			attempts++
			return Reply{Calls: []Call{call}}, nil
		},
	}
	if _, err := a.Send("循环", nil); err == nil || attempts != maxSteps || len(a.history) != 0 {
		t.Fatal("未按上限退出")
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
			_, err = agent.Send(`请立即调用名为 command 的工具，参数是 {"command":"runtime_version"}。只回答工具实际返回的版本字符串，禁止推测。`, emit)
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
