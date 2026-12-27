package main

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// runDemo 在临时目录中运行离线演示，完整展示：
// 1. 只读工具（list_files / read_file）自动放行；
// 2. 写文件（write_file）经审批允许后真实写入；
// 3. 编辑文件（edit_file）被拒绝后不执行，模型优雅收尾。
func runDemo() error {
	tmpDir, err := os.MkdirTemp("", "go-agent-demo-*")
	if err != nil {
		return err
	}
	// defer 类似 Java 的 try-finally，函数退出时自动清理临时演示目录。
	defer func() { _ = os.RemoveAll(tmpDir) }()

	samplePath := filepath.Join(tmpDir, "hello.txt")
	if err := os.WriteFile(samplePath, []byte("Hello from Stage 3!\n欢迎学习工具与权限审批。\n"), 0o644); err != nil {
		return err
	}

	step := 0
	mockComplete := func(history []Object, _ Emit) (Reply, error) {
		step++
		switch step {
		case 1:
			// 第 1 步：并发请求两个只读工具（自动放行，不触发审批）
			calls := []Call{
				{ID: "demo-1", Name: "list_files", Args: Object{}},
				{ID: "demo-2", Name: "read_file", Args: Object{"path": "hello.txt"}},
			}
			return Reply{Calls: calls, Items: []Object{{"role": "assistant", "content": "先查看目录和 hello.txt"}}}, nil
		case 2:
			// 第 2 步：请求 write_file（写操作，演示“允许本次”）
			call := Call{
				ID:   "demo-3",
				Name: "write_file",
				Args: Object{"path": "notes.txt", "content": "Stage 3 写入测试\n第二行内容\n"},
			}
			return Reply{Calls: []Call{call}, Items: []Object{{"role": "assistant", "content": "写入 notes.txt"}}}, nil
		case 3:
			// 第 3 步：请求 edit_file（写操作，演示“拒绝”）
			call := Call{
				ID:   "demo-4",
				Name: "edit_file",
				Args: Object{"path": "notes.txt", "old_text": "写入测试", "new_text": "已被修改"},
			}
			return Reply{Calls: []Call{call}, Items: []Object{{"role": "assistant", "content": "尝试编辑 notes.txt"}}}, nil
		default:
			// 第 4 步：读取刚才被拒绝的工具结果，并优雅回复用户
			lastResult := str(history[len(history)-1]["content"])
			text := fmt.Sprintf("演示完成：已自动执行 list_files 与 read_file，经审批写入了 notes.txt；随后 edit_file 收到结果「%s」，已尊重你的决定并保留原文件不变。", lastResult)
			return Reply{Text: text, Items: []Object{{"role": "assistant", "content": text}}}, nil
		}
	}

	demoApprover := func(req ApprovalRequest) ApprovalDecision {
		fmt.Printf("[审批演示] 工具: %s %s | %s\n", req.ToolName, req.Risk.Label(), req.Summary)
		if req.ToolName == "write_file" {
			fmt.Println("  -> 演示决定: AllowOnce（允许本次）")
			return AllowOnce
		}
		fmt.Println("  -> 演示决定: Deny（拒绝）")
		return Deny
	}

	agent := Agent{
		Protocol:      "chat",
		Complete:      mockComplete,
		WorkspaceRoot: tmpDir,
		Approver:      demoApprover,
	}
	fmt.Printf("离线演示工作目录（退出自动清理）：%s\n", tmpDir)
	answer, err := agent.Send("请演示只读工具、写入审批与拒绝处理", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 ·", answer)
	return nil
}

// newInteractiveApprover 复用 REPL 的同一个 bufio.Scanner 读取审批输入，避免标准输入被双重缓冲吞掉。
func newInteractiveApprover(scanner *bufio.Scanner) Approver {
	return func(req ApprovalRequest) ApprovalDecision {
		fmt.Printf("\n[审批请求] 工具: %s %s\n", req.ToolName, req.Risk.Label())
		fmt.Printf("摘要: %s\n", req.Summary)
		fmt.Print("[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ")
		if !scanner.Scan() {
			return Deny
		}
		switch strings.ToLower(strings.TrimSpace(scanner.Text())) {
		case "y", "yes":
			return AllowOnce
		case "a", "all", "session":
			return AllowSession
		default:
			return Deny
		}
	}
}

func run(args []string) error {
	if len(args) == 0 {
		return runDemo()
	}
	var words []string
	var local, interactive, noStream, autoApprove bool
	workspace := "."
	for i := 0; i < len(args); i++ {
		arg := args[i]
		switch {
		case arg == "--local":
			local = true
		case arg == "--interactive":
			interactive = true
		case arg == "--no-stream":
			noStream = true
		case arg == "--auto-approve":
			autoApprove = true
		case arg == "--workspace":
			if i+1 >= len(args) {
				return errors.New("--workspace 需要提供目录路径")
			}
			i++
			workspace = args[i]
		case strings.HasPrefix(arg, "--workspace="):
			workspace = strings.TrimPrefix(arg, "--workspace=")
		case arg == "--help" || arg == "-h":
			fmt.Println("go run . [--local chat|responses|anthropic] [--workspace <dir>] [--auto-approve] [--no-stream] [--interactive] [问题]")
			return nil
		default:
			words = append(words, arg)
		}
	}

	realWorkspace, err := resolveWorkspaceRoot(workspace)
	if err != nil {
		return err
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

	// 与后续多轮对话共用同一个 Scanner，确保审批提示和 REPL 轮流读取 os.Stdin 不会互相抢缓冲。
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(nil, 1<<20) // 单行输入最大 1MB

	var approver Approver
	if autoApprove {
		approver = func(ApprovalRequest) ApprovalDecision { return AllowOnce }
	} else {
		approver = newInteractiveApprover(scanner)
	}

	agent := Agent{
		Protocol:      protocol,
		Complete:      client.Complete,
		WorkspaceRoot: realWorkspace,
		Approver:      approver,
	}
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
	fmt.Printf("多轮对话（%s，工作目录：%s），/reset 清空上下文，/exit 退出。\n", protocol, realWorkspace)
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
			fmt.Println("已清空上下文与本会话审批授权。")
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
