package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
)

func TestDirectAnswer(t *testing.T) {
	calls := 0
	agent := Agent{
		Complete: func(messages []Object) (Reply, error) {
			calls++
			if len(messages) != 1 || str(messages[0]["content"]) != "你好" {
				t.Fatalf("初始消息不符合预期: %v", messages)
			}
			return Reply{
				Text: "你好，我是最小化 Agent。",
				Items: []Object{
					{"role": "assistant", "content": []Object{{"type": "text", "text": "你好，我是最小化 Agent。"}}},
				},
			}, nil
		},
	}

	answer, err := agent.Send("你好")
	if err != nil || answer != "你好，我是最小化 Agent。" || calls != 1 {
		t.Fatalf("直出回答失败: answer=%q calls=%d err=%v", answer, calls, err)
	}
}

func TestToolCallAndMultiToolIDMatching(t *testing.T) {
	step := 0
	var gotResults []Object

	agent := Agent{
		Complete: func(messages []Object) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls: []Call{
						{ID: "toolu_ver", Name: "command", Args: Object{"command": "runtime_version"}},
						{ID: "toolu_ls", Name: "command", Args: Object{"command": "list_files"}},
					},
					Items: []Object{
						{"role": "assistant", "content": []Object{{"type": "text", "text": "正在查询"}}},
					},
				}, nil
			}
			last := messages[len(messages)-1]
			blocks, _ := last["content"].([]Object)
			gotResults = blocks
			return Reply{
				Text: "版本=" + str(blocks[0]["content"]),
				Items: []Object{
					{"role": "assistant", "content": []Object{{"type": "text", "text": "完成"}}},
				},
			}, nil
		},
	}

	answer, err := agent.Send("查版本并列目录")
	if err != nil {
		t.Fatal(err)
	}
	if answer != "版本="+runtime.Version() {
		t.Fatalf("最终回答不符: %q", answer)
	}
	if len(gotResults) != 2 {
		t.Fatalf("应回填 2 条 tool_result，实际=%d", len(gotResults))
	}
	if gotResults[0]["tool_use_id"] != "toolu_ver" || gotResults[0]["content"] != runtime.Version() || gotResults[0]["is_error"] != false {
		t.Fatalf("第 1 条 tool_result 不符: %v", gotResults[0])
	}
	if gotResults[1]["tool_use_id"] != "toolu_ls" || gotResults[1]["is_error"] != false || !strings.Contains(str(gotResults[1]["content"]), "agent.go") {
		t.Fatalf("第 2 条 tool_result 不符: %v", gotResults[1])
	}
}

func TestUnknownToolAndInvalidArgErrorFedBack(t *testing.T) {
	step := 0
	var observedBlocks []Object

	agent := Agent{
		Complete: func(messages []Object) (Reply, error) {
			step++
			if step == 1 {
				return Reply{
					Calls: []Call{
						{ID: "bad_tool", Name: "shell", Args: Object{"cmd": "rm -rf /"}},
						{ID: "bad_arg", Name: "command", Args: Object{"command": "whoami"}},
					},
					Items: []Object{{"role": "assistant", "content": []Object{}}},
				}, nil
			}
			last := messages[len(messages)-1]
			observedBlocks, _ = last["content"].([]Object)
			return Reply{
				Text:  "已收到错误，无法执行越权操作",
				Items: []Object{{"role": "assistant", "content": []Object{{"type": "text", "text": "已收到错误，无法执行越权操作"}}}},
			}, nil
		},
	}

	answer, err := agent.Send("执行越权命令")
	if err != nil || answer != "已收到错误，无法执行越权操作" {
		t.Fatalf("错误回传后应正常收敛: answer=%q err=%v", answer, err)
	}
	if len(observedBlocks) != 2 {
		t.Fatalf("期望收到 2 条错误结果，实际=%d", len(observedBlocks))
	}
	for i, block := range observedBlocks {
		if block["is_error"] != true {
			t.Fatalf("第 %d 条应标记 is_error=true: %v", i, block)
		}
	}
}

func TestMaxStepsLimit(t *testing.T) {
	attempts := 0
	agent := Agent{
		Complete: func(messages []Object) (Reply, error) {
			attempts++
			return Reply{
				Calls: []Call{{ID: "loop", Name: "command", Args: Object{"command": "runtime_version"}}},
				Items: []Object{{"role": "assistant", "content": []Object{}}},
			}, nil
		},
	}

	_, err := agent.Send("无限循环")
	if err == nil || attempts != maxSteps || maxSteps != 8 {
		t.Fatalf("未按上限退出: attempts=%d maxSteps=%d err=%v", attempts, maxSteps, err)
	}
}

func TestAnthropicClientHTTP(t *testing.T) {
	t.Run("tool_use_then_end_turn", func(t *testing.T) {
		var reqCount atomic.Int32
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodPost || r.URL.Path != "/v1/messages" {
				t.Errorf("意外请求: %s %s", r.Method, r.URL.Path)
				http.NotFound(w, r)
				return
			}
			if r.Header.Get("anthropic-version") != "2023-06-01" || r.Header.Get("x-api-key") != "test-key" {
				t.Errorf("请求头不符: version=%q key=%q", r.Header.Get("anthropic-version"), r.Header.Get("x-api-key"))
			}

			var body Object
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
				http.Error(w, "bad json", http.StatusBadRequest)
				return
			}
			if str(body["model"]) != "claude-test" || len(list(body["tools"])) != 1 {
				t.Errorf("请求体字段异常: %v", body)
			}

			w.Header().Set("Content-Type", "application/json")
			if reqCount.Add(1) == 1 {
				_, _ = w.Write([]byte(`{
					"id": "msg_1",
					"type": "message",
					"role": "assistant",
					"stop_reason": "tool_use",
					"content": [
						{"type": "tool_use", "id": "toolu_1", "name": "command", "input": {"command": "runtime_version"}}
					]
				}`))
				return
			}

			msgs := list(body["messages"])
			lastMsg := obj(msgs[len(msgs)-1])
			blocks := list(lastMsg["content"])
			ver := str(obj(blocks[0])["content"])
			_, _ = w.Write([]byte(`{
				"id": "msg_2",
				"type": "message",
				"role": "assistant",
				"stop_reason": "end_turn",
				"content": [
					{"type": "text", "text": "HTTP版本=` + ver + `"}
				]
			}`))
		}))
		defer srv.Close()

		client := Client{URL: srv.URL + "/v1/messages", Model: "claude-test", Key: "test-key"}
		agent := Agent{Complete: client.Complete}

		answer, err := agent.Send("查 Go 版本")
		if err != nil || answer != "HTTP版本="+runtime.Version() {
			t.Fatalf("HTTP 端到端调用失败: answer=%q err=%v", answer, err)
		}
	})

	t.Run("reject_max_tokens_stop_reason", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"id": "msg_trunc",
				"type": "message",
				"role": "assistant",
				"stop_reason": "max_tokens",
				"content": [{"type": "text", "text": "被截断的回复..."}]
			}`))
		}))
		defer srv.Close()

		client := Client{URL: srv.URL + "/v1/messages", Model: "claude-test", Key: "test-key"}
		_, err := client.Complete([]Object{{"role": "user", "content": "写长文"}})
		if err == nil || !strings.Contains(err.Error(), "max_tokens") {
			t.Fatalf("stop_reason=max_tokens 应被判定为不完整并报错，实际: %v", err)
		}
	})
}
