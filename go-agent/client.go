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

var paths = map[string]string{
	"chat":      "chat/completions",
	"responses": "responses",
	"anthropic": "messages",
}

// 禁用自动重定向，避免认证请求头被转发到非预期地址。
var httpClient = &http.Client{
	Timeout: 5 * time.Minute,
	CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

// Client 负责按不同协议构造 HTTP 请求并解析模型响应。
type Client struct {
	Protocol    string
	URL         string
	Model       string
	Key         string
	RequireTool bool
}

func configure(protocol string, local bool) (Client, error) {
	path, ok := paths[protocol]
	if !ok {
		return Client{}, errors.New("协议应为 chat、responses 或 anthropic")
	}
	c := Client{Protocol: protocol}
	if local {
		c.URL = "http://127.0.0.1:18354/v1/" + path
		c.Model = "local/qwen4"
		return c, nil
	}
	prefix := "OPENAI"
	if protocol == "anthropic" {
		prefix = "ANTHROPIC"
		c.URL = os.Getenv("ANTHROPIC_MESSAGES_URL")
		if c.URL == "" {
			c.URL = "https://api.anthropic.com/v1/messages"
		}
	} else {
		base := os.Getenv("OPENAI_BASE_URL")
		if base == "" {
			base = "https://api.openai.com/v1"
		}
		c.URL = strings.TrimRight(base, "/") + "/" + path
	}
	c.Key = os.Getenv(prefix + "_API_KEY")
	c.Model = os.Getenv(prefix + "_MODEL")
	if c.Model == "" || c.Key == "" {
		return Client{}, fmt.Errorf("请设置 %s_MODEL 和 %s_API_KEY", prefix, prefix)
	}
	return c, nil
}

func (c Client) body(history []Object, stream bool) Object {
	b := Object{"model": c.Model, "stream": stream}
	tools := make([]Object, 0, len(allTools))
	switch c.Protocol {
	case "chat":
		b["messages"] = append([]Object{{"role": "system", "content": systemPrompt}}, history...)
		for _, def := range allTools {
			tools = append(tools, Object{
				"type": "function",
				"function": Object{
					"name":        def.Name,
					"description": def.Description,
					"parameters":  def.Schema,
				},
			})
		}
	case "responses":
		b["input"] = history
		b["instructions"] = systemPrompt
		b["store"] = false
		b["include"] = []string{"reasoning.encrypted_content"}
		for _, def := range allTools {
			tools = append(tools, Object{
				"type":        "function",
				"name":        def.Name,
				"description": def.Description,
				"parameters":  def.Schema,
			})
		}
	case "anthropic":
		b["messages"] = history
		b["system"] = systemPrompt
		b["max_tokens"] = 2048
		for _, def := range allTools {
			tools = append(tools, Object{
				"name":         def.Name,
				"description":  def.Description,
				"input_schema": def.Schema,
			})
		}
	}
	b["tools"] = tools
	// 只在收到用户文本提问时强制调用；Anthropic 的 tool_result 虽然 role 也是 user，但 content 是切片，str(...) 会返回空串。
	if c.RequireTool && len(history) > 0 {
		last := history[len(history)-1]
		if last["role"] == "user" && str(last["content"]) != "" {
			switch c.Protocol {
			case "chat":
				b["tool_choice"] = Object{"type": "function", "function": Object{"name": "runtime_version"}}
			case "responses":
				b["tool_choice"] = Object{"type": "function", "name": "runtime_version"}
			case "anthropic":
				b["tool_choice"] = Object{"type": "tool", "name": "runtime_version"}
			}
		}
	}
	return b
}

func (c Client) Complete(history []Object, emit Emit) (Reply, error) {
	payload, err := json.Marshal(c.body(history, emit != nil))
	if err != nil {
		return Reply{}, err
	}
	req, err := http.NewRequest(http.MethodPost, c.URL, bytes.NewReader(payload))
	if err != nil {
		return Reply{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	if emit != nil {
		req.Header.Set("Accept", "text/event-stream")
	} else {
		req.Header.Set("Accept", "application/json")
	}
	if c.Protocol == "anthropic" {
		req.Header.Set("anthropic-version", "2023-06-01")
		if c.Key != "" {
			req.Header.Set("x-api-key", c.Key)
		}
	} else if c.Key != "" {
		req.Header.Set("Authorization", "Bearer "+c.Key)
	}
	res, err := httpClient.Do(req)
	if err != nil {
		return Reply{}, err
	}
	defer func() { _ = res.Body.Close() }()
	if res.StatusCode != http.StatusOK {
		return Reply{}, fmt.Errorf("模型请求失败 HTTP %d", res.StatusCode)
	}
	if emit != nil {
		return readStream(c.Protocol, res.Body, emit)
	}
	var data Object
	if err := json.NewDecoder(res.Body).Decode(&data); err != nil {
		return Reply{}, err
	}
	return parse(c.Protocol, data)
}

// v.(string) 是类型断言。逗号后的 _ 忽略是否成功，缺少可选字段时得到空值。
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

func choice(data Object) Object {
	choices := list(data["choices"])
	if len(choices) == 0 {
		return nil
	}
	return obj(choices[0])
}

func parse(protocol string, d Object) (Reply, error) {
	var r Reply
	var reason string
	switch protocol {
	case "chat":
		first := choice(d)
		msg := obj(first["message"])
		r.Items = []Object{msg}
		r.Text = str(msg["content"])
		reason = str(first["finish_reason"])
		for _, entry := range list(msg["tool_calls"]) {
			item := obj(entry)
			fn := obj(item["function"])
			call, err := functionCall(str(item["id"]), fn)
			if err != nil {
				return Reply{}, err
			}
			r.Calls = append(r.Calls, call)
		}
		if (len(r.Calls) > 0 && reason != "tool_calls") || (len(r.Calls) == 0 && reason != "stop") {
			return Reply{}, errors.New("Chat 回复不完整")
		}
	case "responses":
		if d["status"] != "completed" {
			return Reply{}, errors.New("Responses 回复不完整")
		}
		for _, entry := range list(d["output"]) {
			item := obj(entry)
			r.Items = append(r.Items, item)
			switch item["type"] {
			case "message":
				for _, p := range list(item["content"]) {
					r.Text += str(obj(p)["text"]) + str(obj(p)["refusal"])
				}
			case "function_call":
				call, err := functionCall(str(item["call_id"]), item)
				if err != nil {
					return Reply{}, err
				}
				r.Calls = append(r.Calls, call)
			}
		}
	case "anthropic":
		r.Items = []Object{{"role": "assistant", "content": d["content"]}}
		for _, entry := range list(d["content"]) {
			block := obj(entry)
			switch block["type"] {
			case "text":
				r.Text += str(block["text"])
			case "tool_use":
				r.Calls = append(r.Calls, Call{
					ID:   str(block["id"]),
					Name: str(block["name"]),
					Args: obj(block["input"]),
				})
			}
		}
		reason = str(d["stop_reason"])
		if (len(r.Calls) > 0 && reason != "tool_use") || (len(r.Calls) == 0 && reason != "end_turn") {
			return Reply{}, errors.New("Anthropic 回复不完整")
		}
	default:
		return Reply{}, fmt.Errorf("不支持的协议: %s", protocol)
	}
	for _, c := range r.Calls {
		if c.Name == "" || c.ID == "" || c.Args == nil {
			return Reply{}, errors.New("工具调用不完整")
		}
	}
	return r, nil
}

func functionCall(id string, fn Object) (Call, error) {
	c := Call{ID: id, Name: str(fn["name"])}
	raw := strings.TrimSpace(str(fn["arguments"]))
	if raw == "" {
		// 无参工具（如 runtime_version）部分模型会返回空字符串，视为 {}。
		c.Args = Object{}
		return c, nil
	}
	err := json.Unmarshal([]byte(raw), &c.Args)
	return c, err
}
