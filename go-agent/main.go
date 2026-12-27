package main

import (
	"bufio"
	"fmt"
	"os"
	"strings"
)

// demo 模拟两次模型响应：先要求调用工具，收到工具结果后再组装最终回答。
func demo(history []Object, _ Emit) (Reply, error) {
	last := history[len(history)-1]
	if last["role"] == "tool" {
		text := "Go 版本为 " + str(last["content"])
		return Reply{Text: text, Items: []Object{{"role": "assistant", "content": text}}}, nil
	}
	call := Call{
		ID:   "demo",
		Name: "command",
		Args: Object{"command": "runtime_version"},
	}
	return Reply{Calls: []Call{call}, Items: []Object{{"role": "assistant", "content": "查询版本"}}}, nil
}

func run(args []string) error {
	if len(args) == 0 {
		agent := Agent{Protocol: "chat", Complete: demo}
		answer, err := agent.Send("查询版本", nil)
		if err != nil {
			return err
		}
		fmt.Println("离线演示 ·", answer)
		return nil
	}
	var words []string
	var local, interactive, noStream bool
	for _, arg := range args {
		switch arg {
		case "--local":
			local = true
		case "--interactive":
			interactive = true
		case "--no-stream":
			noStream = true
		case "--help", "-h":
			fmt.Println("go run . [--local chat|responses|anthropic] [--no-stream] [--interactive] [问题]")
			return nil
		default:
			words = append(words, arg)
		}
	}
	protocol := os.Getenv("AGENT_PROTOCOL")
	if protocol == "" {
		protocol = "anthropic"
	}
	if local {
		protocol = "chat"
		if len(words) > 0 {
			protocol, words = words[0], words[1:]
		}
	}
	client, err := configure(protocol, local)
	if err != nil {
		return err
	}
	agent := Agent{Protocol: protocol, Complete: client.Complete}
	ask := func(question string) error {
		fmt.Print("助手> ")
		var emit Emit
		if !noStream {
			emit = func(chunk string) { fmt.Print(chunk) }
		}
		text, err := agent.Send(question, emit)
		if err == nil && noStream {
			fmt.Print(text)
		}
		fmt.Println()
		return err
	}
	if len(words) > 0 {
		if err := ask(strings.Join(words, " ")); err != nil || !interactive {
			return err
		}
	}
	fmt.Printf("多轮对话（%s），/reset 清空上下文，/exit 退出。\n", protocol)
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(nil, 1<<20) // 单行输入最大 1MB
	for {
		fmt.Print("你> ")
		if !scanner.Scan() {
			return scanner.Err()
		}
		line := strings.TrimSpace(scanner.Text())
		switch line {
		case "/exit":
			return nil
		case "/reset":
			agent.Reset()
			fmt.Println("已清空上下文。")
		case "":
			continue
		default:
			if err := ask(line); err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "本轮未保存：", err)
			}
		}
	}
}

func main() {
	if err := run(os.Args[1:]); err != nil {
		_, _ = fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
