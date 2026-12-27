package main

import (
	"errors"
	"io"
	"os"
	"runtime"
	"slices"
	"strings"
)

const (
	systemPrompt = "你是编程助手。查询本机信息时必须调用 command 工具。查询运行时版本时传入 command=runtime_version，按工具返回的完整版本回答，不要猜测。"
	description  = "list_files 列出当前目录最多 50 个非隐藏条目；runtime_version 查询 Go 版本。"
	maxSteps     = 8
)

// Object 类似 Java 的 Map<String, Object>，用来保存协议原始字段。
type Object = map[string]any

var schema = Object{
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

// Emit 对应 Java 的 Consumer<String>，nil 表示一次性返回完整回答。
type Emit func(string)
type Complete func([]Object, Emit) (Reply, error)

// 一个 Agent 只处理一个串行会话。Items 保留供应商原生消息结构。
type Agent struct {
	Protocol string
	Complete Complete
	history  []Object
}

func (a *Agent) Reset() { a.history = nil }

func (a *Agent) Send(question string, emit Emit) (string, error) {
	if strings.TrimSpace(question) == "" {
		return "", errors.New("问题不能为空")
	}
	// 复制已提交的历史，确保本轮失败时不会污染 a.history。
	pending := slices.Clone(a.history)
	pending = append(pending, Object{"role": "user", "content": question})
	// Go 1.22 起支持 range 整数，等价于 Java 的 for (int step = 0; step < maxSteps; step++)。
	for step := range maxSteps {
		// Go 用第二个返回值报告错误，对应 Java 中需要处理的异常。
		reply, err := a.Complete(pending, emit)
		if err != nil {
			return "", err
		}
		// 切片后的 ... 表示把元素逐个展开传给 append，类似 Java 的 addAll。
		pending = append(pending, reply.Items...)
		if len(reply.Calls) == 0 {
			if strings.TrimSpace(reply.Text) == "" {
				return "", errors.New("模型回复为空")
			}
			a.history = pending // 仅在本轮正常完成后提交
			return reply.Text, nil
		}
		if step == maxSteps-1 {
			// 已到最后一步，不再执行无后续模型可消费的工具调用。
			break
		}
		pending = append(pending, toolResults(a.Protocol, reply.Calls)...)
	}
	return "", errors.New("已达到 8 次模型调用上限")
}

// 只接受两个固定的只读操作，模型输入不进入 shell。
func execute(c Call) (string, bool) {
	if c.Name != "command" || len(c.Args) != 1 {
		return "未知工具或参数无效", true
	}
	switch c.Args["command"] {
	case "runtime_version":
		return runtime.Version(), false
	case "list_files":
		dir, err := os.Open(".")
		if err != nil {
			return "读取目录失败", true
		}
		// defer 类似 Java 的 try-with-resources，函数返回时自动关闭目录句柄。
		defer func() { _ = dir.Close() }()
		var names []string
		for len(names) < 50 {
			batch, err := dir.Readdirnames(50 - len(names))
			for _, name := range batch {
				if !strings.HasPrefix(name, ".") {
					names = append(names, name)
				}
			}
			if errors.Is(err, io.EOF) {
				break
			}
			if err != nil {
				return "读取目录失败", true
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

func toolResults(protocol string, calls []Call) []Object {
	var items []Object
	for _, call := range calls {
		text, failed := execute(call)
		switch protocol {
		case "chat":
			items = append(items, Object{"role": "tool", "tool_call_id": call.ID, "content": text})
		case "responses":
			items = append(items, Object{"type": "function_call_output", "call_id": call.ID, "output": text})
		case "anthropic":
			items = append(items, Object{"type": "tool_result", "tool_use_id": call.ID, "content": text, "is_error": failed})
		}
	}
	if protocol == "anthropic" {
		return []Object{{"role": "user", "content": items}}
	}
	return items
}
