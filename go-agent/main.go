package main

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// runDemo 在临时目录中运行离线演示（无需 API Key），展示：
// 1. 只读工具（list_files / read_file）自动放行；
// 2. 写文件（write_file）经审批允许后真实写入；
// 3. 编辑文件（edit_file）被拒绝后不执行，模型优雅收尾；
// 4. 会话 Token/耗时统计与结构化工具审计日志汇总。
func runDemo() error {
	tmpDir, err := os.MkdirTemp("", "go-agent-demo-*")
	if err != nil {
		return err
	}
	// defer 类似 Java 的 try-finally，函数退出时自动清理临时演示目录。
	defer func() { _ = os.RemoveAll(tmpDir) }()

	samplePath := filepath.Join(tmpDir, "hello.txt")
	if err := os.WriteFile(samplePath, []byte("Hello from prod-sdk!\n欢迎学习官方 SDK、可观测性与审计日志。\n"), 0o644); err != nil {
		return err
	}

	step := 0
	mockComplete := func(history []Object, _ Emit) (Reply, error) {
		step++
		switch step {
		case 1:
			calls := []Call{
				{ID: "demo-1", Name: "list_files", Args: Object{}},
				{ID: "demo-2", Name: "read_file", Args: Object{"path": "hello.txt"}},
			}
			return Reply{
				Calls:      calls,
				Items:      []Object{{"role": "assistant", "content": "先查看目录和 hello.txt"}},
				Usage:      Usage{InputTokens: 120, OutputTokens: 35, TotalTokens: 155},
				DurationMs: 18,
			}, nil
		case 2:
			call := Call{
				ID:   "demo-3",
				Name: "write_file",
				Args: Object{"path": "notes.txt", "content": "prod-sdk 写入测试\n第二行内容\n"},
			}
			return Reply{
				Calls:      []Call{call},
				Items:      []Object{{"role": "assistant", "content": "写入 notes.txt"}},
				Usage:      Usage{InputTokens: 180, OutputTokens: 42, TotalTokens: 222},
				DurationMs: 22,
			}, nil
		case 3:
			call := Call{
				ID:   "demo-4",
				Name: "edit_file",
				Args: Object{"path": "notes.txt", "old_text": "写入测试", "new_text": "已被修改"},
			}
			return Reply{
				Calls:      []Call{call},
				Items:      []Object{{"role": "assistant", "content": "尝试编辑 notes.txt"}},
				Usage:      Usage{InputTokens: 210, OutputTokens: 38, TotalTokens: 248},
				DurationMs: 19,
			}, nil
		default:
			lastResult := str(history[len(history)-1]["content"])
			text := fmt.Sprintf("演示完成：已自动执行 list_files 与 read_file，经审批写入了 notes.txt；随后 edit_file 收到结果「%s」，已尊重你的决定并保留原文件不变。", lastResult)
			return Reply{
				Text:       text,
				Items:      []Object{{"role": "assistant", "content": text}},
				Usage:      Usage{InputTokens: 240, OutputTokens: 55, TotalTokens: 295},
				DurationMs: 25,
			}, nil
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

	var auditEvents []AuditEvent
	agent := Agent{
		Protocol:      "chat",
		Complete:      mockComplete,
		WorkspaceRoot: tmpDir,
		Approver:      demoApprover,
		AuditLogger: func(ev AuditEvent) {
			auditEvents = append(auditEvents, ev)
		},
	}
	fmt.Printf("离线演示工作目录（退出自动清理）：%s\n", tmpDir)
	answer, err := agent.Send("请演示只读工具、写入审批、拒绝处理以及用量和审计统计", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 ·", answer)
	printUsage(agent.Usage())
	fmt.Printf("审计记录：共 %d 条\n", len(auditEvents))
	for _, ev := range auditEvents {
		fmt.Printf("  - [%s] tool=%s risk=%s decision=%s err=%v duration=%dms (%s)\n",
			ev.Timestamp, ev.ToolName, ev.Risk, ev.Decision, ev.Error, ev.DurationMs, ev.Summary)
	}
	return nil
}

func printUsage(u SessionUsage) {
	fmt.Printf("会话用量：请求 %d 次 | Input %d | Output %d | Total %d tokens | 累计耗时 %d ms\n",
		u.Requests, u.InputTokens, u.OutputTokens, u.TotalTokens, u.TotalLatencyMs)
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

func parsePositiveIntFlag(name, raw string, allowZero bool) (int, error) {
	v, err := strconv.Atoi(strings.TrimSpace(raw))
	if err != nil {
		return 0, fmt.Errorf("%s 必须是整数: %q", name, raw)
	}
	if allowZero && v < 0 {
		return 0, fmt.Errorf("%s 不能小于 0", name)
	}
	if !allowZero && v < 1 {
		return 0, fmt.Errorf("%s 必须大于等于 1", name)
	}
	return v, nil
}

type cliOptions struct {
	local        bool
	interactive  bool
	noStream     bool
	autoApprove  bool
	showHelp     bool
	workspace    string
	baseURL      string
	model        string
	timeoutSec   int
	maxRetries   int
	auditLogPath string
	words        []string
}

const usageLine = "go run . [--local chat|responses|anthropic] [--base-url <url>] [--model <model>] [--workspace <dir>] [--auto-approve] [--timeout <sec>] [--max-retries <n>] [--audit-log <file>] [--no-stream] [--interactive] [问题]"

func parseCLIArgs(args []string) (cliOptions, error) {
	opts := cliOptions{
		workspace:  ".",
		timeoutSec: defaultTimeoutSeconds,
		maxRetries: defaultMaxRetries,
	}

	for i := 0; i < len(args); i++ {
		arg := args[i]
		switch {
		case arg == "--local":
			opts.local = true
		case arg == "--interactive":
			opts.interactive = true
		case arg == "--no-stream":
			opts.noStream = true
		case arg == "--auto-approve":
			opts.autoApprove = true
		case arg == "--base-url":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--base-url 需要提供服务地址")
			}
			i++
			opts.baseURL = args[i]
		case strings.HasPrefix(arg, "--base-url="):
			opts.baseURL = strings.TrimPrefix(arg, "--base-url=")
		case arg == "--model":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--model 需要提供模型名称")
			}
			i++
			opts.model = args[i]
		case strings.HasPrefix(arg, "--model="):
			opts.model = strings.TrimPrefix(arg, "--model=")
		case arg == "--workspace":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--workspace 需要提供目录路径")
			}
			i++
			opts.workspace = args[i]
		case strings.HasPrefix(arg, "--workspace="):
			opts.workspace = strings.TrimPrefix(arg, "--workspace=")
		case arg == "--timeout":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--timeout 需要提供秒数")
			}
			i++
			v, err := parsePositiveIntFlag("--timeout", args[i], false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.timeoutSec = v
		case strings.HasPrefix(arg, "--timeout="):
			v, err := parsePositiveIntFlag("--timeout", strings.TrimPrefix(arg, "--timeout="), false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.timeoutSec = v
		case arg == "--max-retries":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--max-retries 需要提供重试次数")
			}
			i++
			v, err := parsePositiveIntFlag("--max-retries", args[i], true)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxRetries = v
		case strings.HasPrefix(arg, "--max-retries="):
			v, err := parsePositiveIntFlag("--max-retries", strings.TrimPrefix(arg, "--max-retries="), true)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxRetries = v
		case arg == "--audit-log":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--audit-log 需要提供文件路径")
			}
			i++
			opts.auditLogPath = args[i]
		case strings.HasPrefix(arg, "--audit-log="):
			opts.auditLogPath = strings.TrimPrefix(arg, "--audit-log=")
		case arg == "--help" || arg == "-h":
			opts.showHelp = true
			return opts, nil
		default:
			opts.words = append(opts.words, arg)
		}
	}
	return opts, nil
}

func run(args []string) error {
	if len(args) == 0 {
		return runDemo()
	}
	opts, err := parseCLIArgs(args)
	if err != nil {
		return err
	}
	if opts.showHelp {
		fmt.Println(usageLine)
		return nil
	}

	realWorkspace, err := resolveWorkspaceRoot(opts.workspace)
	if err != nil {
		return err
	}

	protocol := os.Getenv("AGENT_PROTOCOL")
	if protocol == "" {
		protocol = "anthropic"
	}
	words := opts.words
	if opts.local {
		protocol = "chat"
		if len(words) > 0 {
			protocol, words = words[0], words[1:]
		}
	}
	client, err := configure(protocol, opts.local, time.Duration(opts.timeoutSec)*time.Second, opts.maxRetries, opts.baseURL, opts.model)
	if err != nil {
		return err
	}

	var auditLogger AuditLogger
	if opts.auditLogPath != "" {
		var closeAudit func() error
		auditLogger, closeAudit, err = newJSONLAuditLogger(opts.auditLogPath)
		if err != nil {
			return err
		}
		defer func() { _ = closeAudit() }()
	}

	// 与后续多轮对话共用同一个 Scanner，确保审批提示和 REPL 轮流读取 os.Stdin 不会互相抢缓冲。
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(nil, 1<<20) // 单行输入最大 1MB

	var approver Approver
	if opts.autoApprove {
		approver = func(ApprovalRequest) ApprovalDecision { return AllowOnce }
	} else {
		approver = newInteractiveApprover(scanner)
	}

	agent := Agent{
		Protocol:      protocol,
		Complete:      client.Complete,
		WorkspaceRoot: realWorkspace,
		Approver:      approver,
		AuditLogger:   auditLogger,
	}
	ask := func(question string) error {
		fmt.Print("助手> ")
		var emit Emit
		if !opts.noStream {
			emit = func(chunk string) { fmt.Print(chunk) }
		}
		text, err := agent.Send(question, emit)
		if err == nil && opts.noStream {
			fmt.Print(text)
		}
		fmt.Println()
		return err
	}
	if len(words) > 0 {
		if err := ask(strings.Join(words, " ")); err != nil || !opts.interactive {
			return err
		}
	}
	fmt.Printf("多轮对话（%s，模型：%s，工作目录：%s），/usage 查看用量，/reset 清空上下文，/exit 退出。\n", protocol, client.Model, realWorkspace)
	for {
		fmt.Print("你> ")
		if !scanner.Scan() {
			return scanner.Err()
		}
		line := strings.TrimSpace(scanner.Text())
		switch line {
		case "/exit":
			return nil
		case "/usage":
			printUsage(agent.Usage())
		case "/reset":
			agent.Reset()
			fmt.Println("已清空上下文、审批授权与用量统计。")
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
