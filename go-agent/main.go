package main

import (
	"errors"
	"fmt"
	"os"
	"strings"
)

// demo 模拟两次模型响应：第 1 次请求调用 command(runtime_version)，第 2 次读取工具结果并返回最终回答。
func demo(messages []Object) (Reply, error) {
	last := messages[len(messages)-1]
	if blocks, ok := last["content"].([]Object); ok && len(blocks) > 0 && blocks[0]["type"] == "tool_result" {
		text := "当前 Go 运行时版本为 " + str(blocks[0]["content"])
		return Reply{
			Text: text,
			Items: []Object{
				{"role": "assistant", "content": []Object{{"type": "text", "text": text}}},
			},
		}, nil
	}

	call := Call{
		ID:   "demo-1",
		Name: "command",
		Args: Object{"command": "runtime_version"},
	}
	return Reply{
		Calls: []Call{call},
		Items: []Object{
			{
				"role": "assistant",
				"content": []Object{
					{
						"type":  "tool_use",
						"id":    call.ID,
						"name":  call.Name,
						"input": call.Args,
					},
				},
			},
		},
	}, nil
}

func run(args []string) error {
	// 无参数时运行离线演示，无需任何 API Key 或本机模型服务。
	if len(args) == 0 {
		agent := Agent{Complete: demo}
		answer, err := agent.Send("查询当前 Go 版本")
		if err != nil {
			return err
		}
		fmt.Println("离线演示 ·", answer)
		return nil
	}

	var local bool
	var words []string
	for _, arg := range args {
		switch arg {
		case "--local":
			local = true
		case "--help", "-h":
			fmt.Println("用法：go run . [--local] <问题>")
			return nil
		default:
			words = append(words, arg)
		}
	}

	question := strings.TrimSpace(strings.Join(words, " "))
	if question == "" {
		return errors.New("请提供问题，例如：go run . --local 查询当前 Go 版本")
	}

	client, err := configure(local)
	if err != nil {
		return err
	}

	agent := Agent{Complete: client.Complete}
	answer, err := agent.Send(question)
	if err != nil {
		return err
	}
	fmt.Println(answer)
	return nil
}

func main() {
	if err := run(os.Args[1:]); err != nil {
		_, _ = fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
