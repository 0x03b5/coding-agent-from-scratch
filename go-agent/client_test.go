package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestConfigureBaseURLs(t *testing.T) {
	// 清空相关环境变量，确保验证纯默认值（Splash 预设）。
	for _, k := range []string{
		"LOCAL_BASE_URL", "LOCAL_MODEL", "LOCAL_API_KEY",
		"OPENAI_BASE_URL", "OPENAI_MODEL", "OPENAI_API_KEY",
		"ANTHROPIC_BASE_URL", "ANTHROPIC_MESSAGES_URL", "ANTHROPIC_MODEL", "ANTHROPIC_API_KEY",
	} {
		t.Setenv(k, "")
	}

	chatClient, err := configure("chat", true, 30*time.Second, 2, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if chatClient.BaseURL != "http://127.0.0.1:18354/v1" || chatClient.Model != "local/qwen4" || chatClient.Key != "local" || chatClient.Timeout != 30*time.Second || chatClient.MaxRetries != 2 {
		t.Fatalf("chat local 默认配置异常: %+v", chatClient)
	}

	antClient, err := configure("anthropic", true, 0, -1, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if antClient.BaseURL != "http://127.0.0.1:18354" || antClient.Model != "local/qwen4" || antClient.Key != "local" || antClient.Timeout != 120*time.Second || antClient.MaxRetries != 3 {
		t.Fatalf("anthropic local 默认配置异常: %+v", antClient)
	}
}

func TestConfigurePrecedenceAndLocalIsolation(t *testing.T) {
	t.Run("local_isolates_cloud_env_and_uses_defaults", func(t *testing.T) {
		t.Setenv("LOCAL_BASE_URL", "")
		t.Setenv("LOCAL_MODEL", "")
		t.Setenv("LOCAL_API_KEY", "")
		t.Setenv("OPENAI_API_KEY", "sk-cloud-openai-secret")
		t.Setenv("OPENAI_BASE_URL", "https://cloud.openai.example/v1")
		t.Setenv("OPENAI_MODEL", "gpt-5")
		t.Setenv("ANTHROPIC_API_KEY", "sk-cloud-anthropic-secret")
		t.Setenv("ANTHROPIC_BASE_URL", "https://cloud.anthropic.example")
		t.Setenv("ANTHROPIC_MODEL", "claude-4")

		cChat, err := configure("chat", true, 0, -1, "", "")
		if err != nil {
			t.Fatal(err)
		}
		if cChat.BaseURL != "http://127.0.0.1:18354/v1" || cChat.Model != "local/qwen4" || cChat.Key != "local" {
			t.Fatalf("--local chat 不应读取云端环境变量: %+v", cChat)
		}

		cAnt, err := configure("anthropic", true, 0, -1, "", "")
		if err != nil {
			t.Fatal(err)
		}
		if cAnt.BaseURL != "http://127.0.0.1:18354" || cAnt.Model != "local/qwen4" || cAnt.Key != "local" {
			t.Fatalf("--local anthropic 不应读取云端环境变量: %+v", cAnt)
		}
	})

	t.Run("local_env_overrides_defaults", func(t *testing.T) {
		t.Setenv("LOCAL_BASE_URL", "http://127.0.0.1:11434/v1")
		t.Setenv("LOCAL_MODEL", "qwen2.5-coder:7b")
		t.Setenv("LOCAL_API_KEY", "ollama-token")
		t.Setenv("OPENAI_API_KEY", "sk-should-not-be-used")

		cChat, err := configure("chat", true, 0, -1, "", "")
		if err != nil {
			t.Fatal(err)
		}
		if cChat.BaseURL != "http://127.0.0.1:11434/v1" || cChat.Model != "qwen2.5-coder:7b" || cChat.Key != "ollama-token" {
			t.Fatalf("LOCAL_* 环境变量未生效: %+v", cChat)
		}

		cAnt, err := configure("anthropic", true, 0, -1, "", "")
		if err != nil {
			t.Fatal(err)
		}
		if cAnt.BaseURL != "http://127.0.0.1:11434" || cAnt.Model != "qwen2.5-coder:7b" || cAnt.Key != "ollama-token" {
			t.Fatalf("LOCAL_* 在 anthropic 协议下应去掉 /v1: %+v", cAnt)
		}
	})

	t.Run("local_cli_overrides_env_and_defaults", func(t *testing.T) {
		t.Setenv("LOCAL_BASE_URL", "http://127.0.0.1:11434/v1")
		t.Setenv("LOCAL_MODEL", "qwen2.5-coder:7b")
		t.Setenv("LOCAL_API_KEY", "")

		c, err := configure("chat", true, 0, -1, "http://127.0.0.1:1234/v1/", "lmstudio-qwen")
		if err != nil {
			t.Fatal(err)
		}
		if c.BaseURL != "http://127.0.0.1:1234/v1" || c.Model != "lmstudio-qwen" || c.Key != "local" {
			t.Fatalf("CLI 参数未覆盖 LOCAL_* 环境变量: %+v", c)
		}
	})

	t.Run("non_local_cli_overrides_cloud_env", func(t *testing.T) {
		t.Setenv("OPENAI_BASE_URL", "https://env.openai.example/v1")
		t.Setenv("OPENAI_MODEL", "gpt-env")
		t.Setenv("OPENAI_API_KEY", "sk-openai-key")
		t.Setenv("ANTHROPIC_BASE_URL", "")
		t.Setenv("ANTHROPIC_MESSAGES_URL", "https://env.anthropic.example/v1/messages")
		t.Setenv("ANTHROPIC_MODEL", "claude-env")
		t.Setenv("ANTHROPIC_API_KEY", "sk-ant-key")

		cOpenAI, err := configure("responses", false, 0, -1, "http://127.0.0.1:8000/v1", "vllm-model")
		if err != nil {
			t.Fatal(err)
		}
		if cOpenAI.BaseURL != "http://127.0.0.1:8000/v1" || cOpenAI.Model != "vllm-model" || cOpenAI.Key != "sk-openai-key" {
			t.Fatalf("非 local OpenAI CLI 覆盖异常: %+v", cOpenAI)
		}

		cAntEnv, err := configure("anthropic", false, 0, -1, "", "")
		if err != nil {
			t.Fatal(err)
		}
		if cAntEnv.BaseURL != "https://env.anthropic.example" || cAntEnv.Model != "claude-env" || cAntEnv.Key != "sk-ant-key" {
			t.Fatalf("非 local Anthropic 环境变量配置异常: %+v", cAntEnv)
		}

		cAntCLI, err := configure("anthropic", false, 0, -1, "https://cli.anthropic.example/v1/", "claude-cli")
		if err != nil {
			t.Fatal(err)
		}
		if cAntCLI.BaseURL != "https://cli.anthropic.example" || cAntCLI.Model != "claude-cli" || cAntCLI.Key != "sk-ant-key" {
			t.Fatalf("非 local Anthropic CLI 覆盖异常: %+v", cAntCLI)
		}
	})
}

func TestBaseURLNormalization(t *testing.T) {
	openaiCases := []struct {
		in   string
		want string
	}{
		{"http://127.0.0.1:18354/v1", "http://127.0.0.1:18354/v1"},
		{"http://127.0.0.1:18354/v1/", "http://127.0.0.1:18354/v1"},
		{"http://127.0.0.1:18354", "http://127.0.0.1:18354/v1"},
		{"http://127.0.0.1:11434/v1", "http://127.0.0.1:11434/v1"},
		{"http://127.0.0.1:11434/", "http://127.0.0.1:11434/v1"},
		{"http://127.0.0.1:1234/v1/", "http://127.0.0.1:1234/v1"},
		{"http://127.0.0.1:8000/v1", "http://127.0.0.1:8000/v1"},
		{"http://127.0.0.1:8000/v1/chat/completions", "http://127.0.0.1:8000/v1"},
		{"http://127.0.0.1:8000/v1/responses/", "http://127.0.0.1:8000/v1"},
		{"https://openrouter.ai/api/v1/", "https://openrouter.ai/api/v1"},
	}
	for _, tc := range openaiCases {
		if got := normalizeOpenAIBaseURL(tc.in); got != tc.want {
			t.Errorf("normalizeOpenAIBaseURL(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}

	anthropicCases := []struct {
		in   string
		want string
	}{
		{"http://127.0.0.1:18354/v1", "http://127.0.0.1:18354"},
		{"http://127.0.0.1:18354/v1/", "http://127.0.0.1:18354"},
		{"http://127.0.0.1:18354/v1/messages", "http://127.0.0.1:18354"},
		{"http://127.0.0.1:18354/v1/messages/", "http://127.0.0.1:18354"},
		{"http://127.0.0.1:18354", "http://127.0.0.1:18354"},
		{"http://127.0.0.1:11434/v1", "http://127.0.0.1:11434"},
		{"https://example.com/v1/messages/", "https://example.com"},
		{"https://proxy.example.com/anthropic/v1", "https://proxy.example.com/anthropic"},
	}
	for _, tc := range anthropicCases {
		if got := normalizeAnthropicBaseURL(tc.in); got != tc.want {
			t.Errorf("normalizeAnthropicBaseURL(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestParseCLIArgsBaseURLAndModel(t *testing.T) {
	opts1, err := parseCLIArgs([]string{
		"--local", "chat",
		"--base-url", "http://127.0.0.1:11434/v1",
		"--model", "qwen2.5-coder:7b",
		"你好",
	})
	if err != nil {
		t.Fatal(err)
	}
	if !opts1.local || opts1.baseURL != "http://127.0.0.1:11434/v1" || opts1.model != "qwen2.5-coder:7b" {
		t.Fatalf("空格形式参数解析异常: %+v", opts1)
	}
	if len(opts1.words) != 2 || opts1.words[0] != "chat" || opts1.words[1] != "你好" {
		t.Fatalf("位置参数解析异常: %+v", opts1.words)
	}

	opts2, err := parseCLIArgs([]string{
		"--local", "anthropic",
		"--base-url=http://127.0.0.1:1234/v1",
		"--model=local/custom",
	})
	if err != nil {
		t.Fatal(err)
	}
	if opts2.baseURL != "http://127.0.0.1:1234/v1" || opts2.model != "local/custom" {
		t.Fatalf("等号形式参数解析异常: %+v", opts2)
	}

	if _, err := parseCLIArgs([]string{"--base-url"}); err == nil {
		t.Fatal("--base-url 缺少值时应报错")
	}
	if _, err := parseCLIArgs([]string{"--model"}); err == nil {
		t.Fatal("--model 缺少值时应报错")
	}
}

func TestAnthropicLocalV1BaseURLPostsToV1Messages(t *testing.T) {
	var gotPath, gotKey, gotModel string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotKey = r.Header.Get("X-Api-Key")
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err == nil {
			gotModel = str(body["model"])
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"id": "msg_v1",
			"type": "message",
			"role": "assistant",
			"model": "qwen2.5-coder:7b",
			"content": [{"type": "text", "text": "ok"}],
			"stop_reason": "end_turn",
			"usage": {"input_tokens": 5, "output_tokens": 2}
		}`))
	}))
	defer srv.Close()

	t.Setenv("LOCAL_API_KEY", "")
	t.Setenv("ANTHROPIC_API_KEY", "sk-should-be-ignored")

	c, err := configure("anthropic", true, 5*time.Second, 0, srv.URL+"/v1", "qwen2.5-coder:7b")
	if err != nil {
		t.Fatal(err)
	}
	reply, err := c.Complete([]Object{{"role": "user", "content": "ping"}}, nil)
	if err != nil {
		t.Fatalf("Anthropic /v1 本地端点请求失败: %v", err)
	}
	if reply.Text != "ok" || gotPath != "/v1/messages" || gotKey != "local" || gotModel != "qwen2.5-coder:7b" {
		t.Fatalf("Anthropic 本地端点实际请求不符: text=%q path=%q key=%q model=%q", reply.Text, gotPath, gotKey, gotModel)
	}
}

func TestOpenAIChatSDKNonStreamingAndStreaming(t *testing.T) {
	var reqCount atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/chat/completions" {
			t.Errorf("意外路径: %s", r.URL.Path)
			http.NotFound(w, r)
			return
		}
		if r.Header.Get("Authorization") != "Bearer test-openai-key" {
			t.Errorf("Authorization 头不符: %s", r.Header.Get("Authorization"))
		}
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Errorf("解析请求体失败: %v", err)
			http.Error(w, "bad json", http.StatusBadRequest)
			return
		}
		tools, _ := body["tools"].([]any)
		if len(tools) != 6 {
			t.Errorf("期望发送 6 个工具，实际=%d", len(tools))
		}
		streaming, _ := body["stream"].(bool)
		n := reqCount.Add(1)

		if !streaming {
			w.Header().Set("Content-Type", "application/json")
			if n == 1 {
				// 第 1 次非流式请求：返回工具调用 runtime_version
				_, _ = w.Write([]byte(`{
					"id": "chatcmpl-1",
					"object": "chat.completion",
					"created": 1700000000,
					"model": "gpt-test",
					"choices": [{
						"index": 0,
						"finish_reason": "tool_calls",
						"message": {
							"role": "assistant",
							"content": "",
							"tool_calls": [{
								"id": "call_ver",
								"type": "function",
								"function": {"name": "runtime_version", "arguments": "{}"}
							}]
						}
					}],
					"usage": {"prompt_tokens": 50, "completion_tokens": 12, "total_tokens": 62}
				}`))
				return
			}
			// 第 2 次非流式请求：确认收到了真实 Go 版本并返回最终文本
			msgs, _ := body["messages"].([]any)
			lastMsg, _ := msgs[len(msgs)-1].(map[string]any)
			gotVer := str(lastMsg["content"])
			resp := fmt.Sprintf(`{
				"id": "chatcmpl-2",
				"object": "chat.completion",
				"created": 1700000001,
				"model": "gpt-test",
				"choices": [{
					"index": 0,
					"finish_reason": "stop",
					"message": {"role": "assistant", "content": "Go=%s"}
				}],
				"usage": {"prompt_tokens": 80, "completion_tokens": 15, "total_tokens": 95}
			}`, gotVer)
			_, _ = w.Write([]byte(resp))
			return
		}

		// 流式请求：验证 stream_options.include_usage=true，并测试交错 tool_calls 分片与文本流式输出
		streamOpts, _ := body["stream_options"].(map[string]any)
		if streamOpts["include_usage"] != true {
			t.Errorf("流式 Chat 请求应开启 stream_options.include_usage=true")
		}
		w.Header().Set("Content-Type", "text/event-stream")
		if n == 3 {
			// 第 3 次请求（流式第 1 步）：返回交错分片的工具调用
			_, _ = w.Write([]byte(
				"data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_s1\",\"type\":\"function\",\"function\":{\"name\":\"runtime_version\",\"arguments\":\"{\"}}]}}]}\n\n" +
					"data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" +
					"data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-test\",\"choices\":[],\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":10,\"total_tokens\":50}}\n\n" +
					"data: [DONE]\n\n",
			))
			return
		}
		// 第 4 次请求（流式第 2 步）：校验流式工具结果与 assistant tool_calls 正确回传，再分片输出文本 + usage
		msgs, _ := body["messages"].([]any)
		lastMsg, _ := msgs[len(msgs)-1].(map[string]any)
		if str(lastMsg["role"]) != "tool" || str(lastMsg["tool_call_id"]) != "call_s1" || str(lastMsg["content"]) != runtime.Version() {
			t.Errorf("流式 Chat 工具结果回传异常: %v", lastMsg)
		}
		prevMsg, _ := msgs[len(msgs)-2].(map[string]any)
		if tcs, _ := prevMsg["tool_calls"].([]any); len(tcs) != 1 {
			t.Errorf("流式 Chat assistant tool_calls 历史丢失: %v", prevMsg)
		}
		_, _ = w.Write([]byte(
			"data: {\"id\":\"s2\",\"object\":\"chat.completion.chunk\",\"created\":2,\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Stream \"}}]}\n\n" +
				"data: {\"id\":\"s2\",\"object\":\"chat.completion.chunk\",\"created\":2,\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\n" +
				"data: {\"id\":\"s2\",\"object\":\"chat.completion.chunk\",\"created\":2,\"model\":\"gpt-test\",\"choices\":[],\"usage\":{\"prompt_tokens\":60,\"completion_tokens\":8,\"total_tokens\":68}}\n\n" +
				"data: [DONE]\n\n",
		))
	}))
	defer srv.Close()

	client := Client{
		Protocol:    "chat",
		BaseURL:     srv.URL + "/v1",
		Model:       "gpt-test",
		Key:         "test-openai-key",
		Timeout:     10 * time.Second,
		MaxRetries:  0,
		RequireTool: true,
	}
	agent := Agent{Protocol: "chat", Complete: client.Complete, WorkspaceRoot: t.TempDir()}

	// 1. 非流式端到端测试
	ans, err := agent.Send("查版本", nil)
	if err != nil || ans != "Go="+runtime.Version() {
		t.Fatalf("Chat 非流式失败: ans=%q err=%v", ans, err)
	}
	u := agent.Usage()
	if u.Requests != 2 || u.InputTokens != 130 || u.OutputTokens != 27 || u.TotalTokens != 157 {
		t.Fatalf("Chat 非流式用量统计异常: %+v", u)
	}

	// 2. 流式端到端测试
	var chunks []string
	ans2, err := agent.Send("流式查版本", func(part string) { chunks = append(chunks, part) })
	if err != nil || ans2 != "Stream OK" || strings.Join(chunks, "") != "Stream OK" {
		t.Fatalf("Chat 流式失败: ans=%q chunks=%v err=%v", ans2, chunks, err)
	}
	u2 := agent.Usage()
	if u2.Requests != 4 || u2.TotalTokens != 157+50+68 {
		t.Fatalf("Chat 流式累计用量异常: %+v", u2)
	}
}

func TestOpenAIResponsesSDKNonStreamingAndStreaming(t *testing.T) {
	var reqCount atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/responses" {
			t.Errorf("意外路径: %s", r.URL.Path)
			http.NotFound(w, r)
			return
		}
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			http.Error(w, "bad json", http.StatusBadRequest)
			return
		}
		tools, _ := body["tools"].([]any)
		if len(tools) != 6 {
			t.Errorf("Responses 期望发送 6 个工具，实际=%d", len(tools))
		}
		streaming, _ := body["stream"].(bool)
		n := reqCount.Add(1)

		if !streaming {
			w.Header().Set("Content-Type", "application/json")
			if n == 1 {
				_, _ = w.Write([]byte(`{
					"id": "resp_1",
					"object": "response",
					"status": "completed",
					"model": "gpt-test",
					"output": [{
						"id": "fc_1",
						"type": "function_call",
						"call_id": "call_r1",
						"name": "runtime_version",
						"arguments": "{}"
					}],
					"usage": {"input_tokens": 45, "output_tokens": 11, "total_tokens": 56}
				}`))
				return
			}
			inputList, _ := body["input"].([]any)
			lastItem, _ := inputList[len(inputList)-1].(map[string]any)
			gotVer := str(lastItem["output"])
			resp := fmt.Sprintf(`{
				"id": "resp_2",
				"object": "response",
				"status": "completed",
				"model": "gpt-test",
				"output": [{
					"id": "msg_1",
					"type": "message",
					"role": "assistant",
					"status": "completed",
					"content": [{"type": "output_text", "text": "Resp=%s", "annotations": []}]
				}],
				"usage": {"input_tokens": 70, "output_tokens": 14, "total_tokens": 84}
			}`, gotVer)
			_, _ = w.Write([]byte(resp))
			return
		}

		// 流式 Responses
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = w.Write([]byte(
			"event: response.output_text.delta\n" +
				"data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"delta\":\"Hello \",\"sequence_number\":1,\"logprobs\":[]}\n\n" +
				"event: response.output_text.delta\n" +
				"data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"delta\":\"Responses\",\"sequence_number\":2,\"logprobs\":[]}\n\n" +
				"event: response.completed\n" +
				"data: {\"type\":\"response.completed\",\"sequence_number\":3,\"response\":{\"id\":\"resp_s\",\"object\":\"response\",\"status\":\"completed\",\"model\":\"gpt-test\",\"output\":[{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello Responses\",\"annotations\":[]}]}],\"usage\":{\"input_tokens\":30,\"output_tokens\":9,\"total_tokens\":39}}}\n\n",
		))
	}))
	defer srv.Close()

	client := Client{
		Protocol:   "responses",
		BaseURL:    srv.URL + "/v1",
		Model:      "gpt-test",
		Key:        "test-key",
		Timeout:    10 * time.Second,
		MaxRetries: 0,
	}
	agent := Agent{Protocol: "responses", Complete: client.Complete, WorkspaceRoot: t.TempDir()}

	ans, err := agent.Send("非流式查版本", nil)
	if err != nil || ans != "Resp="+runtime.Version() {
		t.Fatalf("Responses 非流式失败: ans=%q err=%v", ans, err)
	}

	var chunks []string
	ans2, err := agent.Send("流式问答", func(part string) { chunks = append(chunks, part) })
	if err != nil || ans2 != "Hello Responses" || strings.Join(chunks, "") != "Hello Responses" {
		t.Fatalf("Responses 流式失败: ans=%q chunks=%v err=%v", ans2, chunks, err)
	}
	u := agent.Usage()
	if u.Requests != 3 || u.TotalTokens != 56+84+39 {
		t.Fatalf("Responses 用量统计异常: %+v", u)
	}
}

func TestAnthropicSDKNonStreamingAndStreaming(t *testing.T) {
	var reqCount atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/messages" {
			t.Errorf("Anthropic 路径应为 /v1/messages，实际=%s", r.URL.Path)
			http.NotFound(w, r)
			return
		}
		if r.Header.Get("X-Api-Key") != "test-anthropic-key" {
			t.Errorf("x-api-key 头不符: %s", r.Header.Get("X-Api-Key"))
		}
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			http.Error(w, "bad json", http.StatusBadRequest)
			return
		}
		tools, _ := body["tools"].([]any)
		if len(tools) != 6 {
			t.Errorf("Anthropic 期望发送 6 个工具，实际=%d", len(tools))
		}
		streaming, _ := body["stream"].(bool)
		n := reqCount.Add(1)

		if !streaming {
			w.Header().Set("Content-Type", "application/json")
			if n == 1 {
				_, _ = w.Write([]byte(`{
					"id": "msg_1",
					"type": "message",
					"role": "assistant",
					"model": "claude-test",
					"content": [{
						"type": "tool_use",
						"id": "toolu_1",
						"name": "runtime_version",
						"input": {}
					}],
					"stop_reason": "tool_use",
					"usage": {"input_tokens": 60, "output_tokens": 18}
				}`))
				return
			}
			msgs, _ := body["messages"].([]any)
			lastMsg, _ := msgs[len(msgs)-1].(map[string]any)
			contentList, _ := lastMsg["content"].([]any)
			firstBlock, _ := contentList[0].(map[string]any)
			// anthropic.NewToolResultBlock 会将 content 编码为 [{"type":"text","text":"..."}] 块数组。
			gotVer := str(firstBlock["content"])
			if gotVer == "" {
				if subBlocks, ok := firstBlock["content"].([]any); ok && len(subBlocks) > 0 {
					if tb, ok := subBlocks[0].(map[string]any); ok {
						gotVer = str(tb["text"])
					}
				}
			}
			resp := fmt.Sprintf(`{
				"id": "msg_2",
				"type": "message",
				"role": "assistant",
				"model": "claude-test",
				"content": [{"type": "text", "text": "Claude=%s"}],
				"stop_reason": "end_turn",
				"usage": {"input_tokens": 90, "output_tokens": 20}
			}`, gotVer)
			_, _ = w.Write([]byte(resp))
			return
		}

		// 流式 Anthropic
		w.Header().Set("Content-Type", "text/event-stream")
		if n == 3 {
			// 流式 tool_use
			_, _ = w.Write([]byte(
				"event: message_start\n" +
					"data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_s1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-test\",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":55,\"output_tokens\":1}}}\n\n" +
					"event: content_block_start\n" +
					"data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_s1\",\"name\":\"runtime_version\",\"input\":{}}}\n\n" +
					"event: content_block_delta\n" +
					"data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}\n\n" +
					"event: content_block_stop\n" +
					"data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
					"event: message_delta\n" +
					"data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":12}}\n\n" +
					"event: message_stop\n" +
					"data: {\"type\":\"message_stop\"}\n\n",
			))
			return
		}
		// 流式文本回答
		_, _ = w.Write([]byte(
			"event: message_start\n" +
				"data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_s2\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-test\",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":75,\"output_tokens\":1}}}\n\n" +
				"event: content_block_start\n" +
				"data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
				"event: content_block_delta\n" +
				"data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Anthropic \"}}\n\n" +
				"event: content_block_delta\n" +
				"data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Stream\"}}\n\n" +
				"event: content_block_stop\n" +
				"data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
				"event: message_delta\n" +
				"data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":14}}\n\n" +
				"event: message_stop\n" +
				"data: {\"type\":\"message_stop\"}\n\n",
		))
	}))
	defer srv.Close()

	client := Client{
		Protocol:   "anthropic",
		BaseURL:    srv.URL, // 不带 /v1/messages，验证 SDK 自动拼接
		Model:      "claude-test",
		Key:        "test-anthropic-key",
		Timeout:    10 * time.Second,
		MaxRetries: 0,
	}
	agent := Agent{Protocol: "anthropic", Complete: client.Complete, WorkspaceRoot: t.TempDir()}

	ans, err := agent.Send("非流式查版本", nil)
	if err != nil || ans != "Claude="+runtime.Version() {
		t.Fatalf("Anthropic 非流式失败: ans=%q err=%v", ans, err)
	}

	var chunks []string
	ans2, err := agent.Send("流式查版本", func(part string) { chunks = append(chunks, part) })
	if err != nil || ans2 != "Anthropic Stream" || strings.Join(chunks, "") != "Anthropic Stream" {
		t.Fatalf("Anthropic 流式失败: ans=%q chunks=%v err=%v", ans2, chunks, err)
	}
	u := agent.Usage()
	if u.Requests != 4 || u.InputTokens != 60+90+55+75 || u.OutputTokens != 18+20+12+14 {
		t.Fatalf("Anthropic 用量统计异常: %+v", u)
	}
}

func TestSDKErrorClassification(t *testing.T) {
	t.Run("openai_401_auth_error", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":{"message":"invalid api key","type":"invalid_request_error","code":"invalid_api_key"}}`))
		}))
		defer srv.Close()

		c := Client{Protocol: "chat", BaseURL: srv.URL + "/v1", Model: "gpt-test", Key: "bad", Timeout: 5 * time.Second, MaxRetries: 0}
		_, err := c.Complete([]Object{{"role": "user", "content": "hi"}}, nil)
		if err == nil || !strings.Contains(err.Error(), "认证/权限失败") || !strings.Contains(err.Error(), "HTTP 401") {
			t.Fatalf("OpenAI 401 错误分类异常: %v", err)
		}
	})

	t.Run("anthropic_429_rate_limit_error", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("request-id", "req_test_429")
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"type":"error","error":{"type":"rate_limit_error","message":"too many requests"}}`))
		}))
		defer srv.Close()

		c := Client{Protocol: "anthropic", BaseURL: srv.URL, Model: "claude-test", Key: "k", Timeout: 5 * time.Second, MaxRetries: 0}
		_, err := c.Complete([]Object{{"role": "user", "content": "hi"}}, nil)
		if err == nil || !strings.Contains(err.Error(), "触发限流") || !strings.Contains(err.Error(), "HTTP 429") {
			t.Fatalf("Anthropic 429 错误分类异常: %v", err)
		}
	})
}
