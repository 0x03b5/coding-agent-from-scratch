package main

import (
	"errors"
	"os"
	"runtime"
	"slices"
	"strings"
)

const (
	systemPrompt    = "你是编程助手。查询本机信息时必须调用 command 工具。查询运行时版本时传入 command=runtime_version，列出当前目录文件时传入 command=list_files。按工具返回的实际结果回答，不要猜测。"
	toolDescription = "list_files 列出当前目录最多 50 个非隐藏条目；runtime_version 查询 Go 版本。"
	maxSteps        = 8
)

// Object 类似 Java 的 Map<String, Object>，用来直接保存和传递 JSON 字段。
type Object = map[string]any

// commandSchema 是发给模型的 JSON Schema，限制 command 工具只接受两个只读子命令。
var commandSchema = Object{
	"type":                 "object",
	"required":             []string{"command"},
	"additionalProperties": false,
	"properties": Object{
		"command": Object{
			"type": "string",
			"enum": []string{"list_files", "runtime_version"},
		},
	},
}

// Call 表示模型发起的一次工具调用请求。
type Call struct {
	ID   string
	Name string
	Args Object
}

// Reply 表示单次模型调用解析后的结果。
type Reply struct {
	Text  string
	Calls []Call
	Items []Object
}

// Complete 是函数类型，类似 Java 的 Function<List<Map<String, Object>>, Reply>。
// 把模型调用抽象成函数后，离线演示和单元测试可以直接传入模拟实现。
type Complete func([]Object) (Reply, error)

// Agent 负责驱动最核心的单轮 Agent Loop：提问 -> 模型 ->（可选）执行工具 -> 再请求模型 -> 最终回答。
type Agent struct {
	Complete Complete
}

// Send 执行单轮问答：每次调用都会从一条全新的 user 消息开始，不保留跨轮历史。
func (a *Agent) Send(question string) (string, error) {
	if strings.TrimSpace(question) == "" {
		return "", errors.New("问题不能为空")
	}

	messages := []Object{
		{"role": "user", "content": question},
	}

	// Go 1.22 起支持 range 整数，等价于 Java 的 for (int step = 0; step < maxSteps; step++)。
	for step := range maxSteps {
		// Go 用第二个返回值报告错误，对应 Java 中需要显式处理的异常。
		reply, err := a.Complete(messages)
		if err != nil {
			return "", err
		}
		// 切片后的 ... 表示把元素逐个展开传给 append，类似 Java 的 list.addAll(...)。
		messages = append(messages, reply.Items...)

		// 没有工具调用，说明模型已经给出最终文本回答。
		if len(reply.Calls) == 0 {
			if strings.TrimSpace(reply.Text) == "" {
				return "", errors.New("模型回复为空")
			}
			return reply.Text, nil
		}

		// 已到最后一步，不再执行没有后续模型可以消费的工具调用。
		if step == maxSteps-1 {
			break
		}

		// 执行本轮全部工具调用，并按 Anthropic 协议格式作为一条 user 消息回填。
		messages = append(messages, toolResultMessage(reply.Calls))
	}

	return "", errors.New("已达到 8 次模型调用上限")
}

// execute 只开放两个固定的只读操作，模型输入绝不进入 shell。
// 第二个返回值 failed 为 true 时表示调用出错，会写入 Anthropic tool_result 的 is_error 字段。
func execute(c Call) (string, bool) {
	if c.Name != "command" || len(c.Args) != 1 {
		return "未知工具或参数无效", true
	}
	switch c.Args["command"] {
	case "runtime_version":
		return runtime.Version(), false
	case "list_files":
		entries, err := os.ReadDir(".")
		if err != nil {
			return "读取目录失败", true
		}
		var names []string
		for _, entry := range entries {
			name := entry.Name()
			if strings.HasPrefix(name, ".") {
				continue
			}
			names = append(names, name)
			if len(names) >= 50 {
				break
			}
		}
		if len(names) == 0 {
			return "（空目录）", false
		}
		slices.Sort(names)
		return strings.Join(names, ", "), false
	default:
		return "不支持的 command", true
	}
}

// toolResultMessage 把本轮所有工具执行结果打包成 Anthropic Messages 规范要求的 user 消息。
func toolResultMessage(calls []Call) Object {
	blocks := make([]Object, 0, len(calls))
	for _, call := range calls {
		text, failed := execute(call)
		blocks = append(blocks, Object{
			"type":        "tool_result",
			"tool_use_id": call.ID,
			"content":     text,
			"is_error":    failed,
		})
	}
	return Object{
		"role":    "user",
		"content": blocks,
	}
}
