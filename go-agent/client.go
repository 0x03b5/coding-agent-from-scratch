package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"strings"
	"time"
)

// 禁用自动重定向，避免认证请求头（x-api-key）被转发到非预期地址。
var httpClient = &http.Client{
	Timeout: 2 * time.Minute,
	CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

// Client 负责以非流式方式调用 Anthropic Messages API（/v1/messages）。
type Client struct {
	URL   string
	Model string
	Key   string
}

// configure 按本机 Splash 模式或云端环境变量构造客户端。
func configure(local bool) (Client, error) {
	if local {
		return Client{
			URL:   "http://127.0.0.1:18354/v1/messages",
			Model: "local/qwen4",
		}, nil
	}

	url := strings.TrimSpace(os.Getenv("ANTHROPIC_MESSAGES_URL"))
	if url == "" {
		url = "https://api.anthropic.com/v1/messages"
	}
	key := strings.TrimSpace(os.Getenv("ANTHROPIC_API_KEY"))
	model := strings.TrimSpace(os.Getenv("ANTHROPIC_MODEL"))
	if model == "" || key == "" {
		return Client{}, errors.New("请设置 ANTHROPIC_MODEL 和 ANTHROPIC_API_KEY")
	}
	return Client{
		URL:   url,
		Model: model,
		Key:   key,
	}, nil
}

// Complete 发送一次非流式 POST /v1/messages 请求，并把响应解析为 Reply。
func (c Client) Complete(messages []Object) (Reply, error) {
	body := Object{
		"model":      c.Model,
		"max_tokens": 2048,
		"system":     systemPrompt,
		"messages":   messages,
		"tools": []Object{
			{
				"name":         "command",
				"description":  toolDescription,
				"input_schema": commandSchema,
			},
		},
	}

	payload, err := json.Marshal(body)
	if err != nil {
		return Reply{}, err
	}

	req, err := http.NewRequest(http.MethodPost, c.URL, bytes.NewReader(payload))
	if err != nil {
		return Reply{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("anthropic-version", "2023-06-01")
	if c.Key != "" {
		req.Header.Set("x-api-key", c.Key)
	}

	res, err := httpClient.Do(req)
	if err != nil {
		return Reply{}, err
	}
	// defer 类似 Java 的 try-with-resources，函数返回时自动关闭响应体。
	defer func() { _ = res.Body.Close() }()

	if res.StatusCode != http.StatusOK {
		return Reply{}, fmt.Errorf("模型请求失败 HTTP %d", res.StatusCode)
	}

	var data Object
	if err := json.NewDecoder(res.Body).Decode(&data); err != nil {
		return Reply{}, err
	}
	return parseAnthropicReply(data)
}

// parseAnthropicReply 从 Anthropic Messages 响应 JSON 中提取文本、工具调用，并校验 stop_reason。
func parseAnthropicReply(data Object) (Reply, error) {
	reply := Reply{
		Items: []Object{
			{"role": "assistant", "content": data["content"]},
		},
	}

	for _, entry := range list(data["content"]) {
		block := obj(entry)
		switch block["type"] {
		case "text":
			reply.Text += str(block["text"])
		case "tool_use":
			reply.Calls = append(reply.Calls, Call{
				ID:   str(block["id"]),
				Name: str(block["name"]),
				Args: obj(block["input"]),
			})
		}
	}

	stopReason := str(data["stop_reason"])
	if len(reply.Calls) > 0 && stopReason != "tool_use" {
		return Reply{}, fmt.Errorf("Anthropic 回复不完整（stop_reason=%q）", stopReason)
	}
	if len(reply.Calls) == 0 && stopReason != "end_turn" {
		return Reply{}, fmt.Errorf("Anthropic 回复不完整（stop_reason=%q）", stopReason)
	}

	for _, call := range reply.Calls {
		if call.ID == "" || call.Name == "" || call.Args == nil {
			return Reply{}, errors.New("工具调用不完整")
		}
	}
	return reply, nil
}

// v.(string) 是 Go 的类型断言。用 _ 忽略第二个返回值时，字段缺失会安全返回空值。
func str(v any) string {
	s, _ := v.(string)
	return s
}

func obj(v any) Object {
	o, _ := v.(Object)
	return o
}

func list(v any) []any {
	arr, _ := v.([]any)
	return arr
}
