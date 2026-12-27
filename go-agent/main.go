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

// runDemo 在临时目录中运行离线演示（无需 API Key），展示第四阶段完整闭环：
// 1. 多轮工具调用与审批（只读自动放行、write_file 允许、edit_file 拒绝）；
// 2. 自动持久化会话到磁盘（SessionStore 原子写入 JSON）；
// 3. 新建 Agent 实例从磁盘恢复会话（--resume / LoadSession）并继续对话；
// 4. 上下文压缩（Compact）与 Token 预算监控（/usage）+ 结构化审计日志汇总。
func runDemo() error {
	tmpDir, err := os.MkdirTemp("", "go-agent-demo-*")
	if err != nil {
		return err
	}
	// defer 类似 Java 的 try-finally，函数退出时自动清理临时演示目录。
	defer func() { _ = os.RemoveAll(tmpDir) }()

	samplePath := filepath.Join(tmpDir, "hello.txt")
	if err := os.WriteFile(samplePath, []byte("Hello from stage-4-session-context!\n欢迎学习会话持久化、上下文压缩与 Token 预算监控。\n"), 0o644); err != nil {
		return err
	}

	step := 0
	mockComplete := func(history []Object, _ Emit) (Reply, error) {
		lastUser := str(history[len(history)-1]["content"])
		// 压缩摘要请求走纯文本总结分支
		if len(history) == 1 && strings.Contains(lastUser, "压缩为简洁的中文摘要") {
			summary := "已完成目录查看并读取 hello.txt；经用户审批创建 notes.txt；尝试 edit_file 被用户拒绝并保留原文件；恢复会话后继续回答了状态确认。"
			return Reply{
				Text:       summary,
				Items:      []Object{{"role": "assistant", "content": summary}},
				Usage:      Usage{InputTokens: 160, OutputTokens: 45, TotalTokens: 205},
				DurationMs: 14,
			}, nil
		}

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
			text := "已查看工作目录并读取 hello.txt。"
			return Reply{
				Text:       text,
				Items:      []Object{{"role": "assistant", "content": text}},
				Usage:      Usage{InputTokens: 160, OutputTokens: 28, TotalTokens: 188},
				DurationMs: 16,
			}, nil
		case 3:
			call := Call{
				ID:   "demo-3",
				Name: "write_file",
				Args: Object{"path": "notes.txt", "content": "stage-4 会话持久化测试\n第二行内容\n"},
			}
			return Reply{
				Calls:      []Call{call},
				Items:      []Object{{"role": "assistant", "content": "写入 notes.txt"}},
				Usage:      Usage{InputTokens: 190, OutputTokens: 40, TotalTokens: 230},
				DurationMs: 20,
			}, nil
		case 4:
			call := Call{
				ID:   "demo-4",
				Name: "edit_file",
				Args: Object{"path": "notes.txt", "old_text": "持久化测试", "new_text": "已被修改"},
			}
			return Reply{
				Calls:      []Call{call},
				Items:      []Object{{"role": "assistant", "content": "尝试编辑 notes.txt"}},
				Usage:      Usage{InputTokens: 215, OutputTokens: 38, TotalTokens: 253},
				DurationMs: 19,
			}, nil
		case 5:
			lastResult := str(history[len(history)-1]["content"])
			text := fmt.Sprintf("经审批写入了 notes.txt；随后 edit_file 收到「%s」，已保留原文件不变。", lastResult)
			return Reply{
				Text:       text,
				Items:      []Object{{"role": "assistant", "content": text}},
				Usage:      Usage{InputTokens: 240, OutputTokens: 48, TotalTokens: 288},
				DurationMs: 21,
			}, nil
		default:
			text := fmt.Sprintf("已从磁盘恢复会话，当前收到历史消息 %d 条，notes.txt 内容保持完好。", len(history))
			return Reply{
				Text:       text,
				Items:      []Object{{"role": "assistant", "content": text}},
				Usage:      Usage{InputTokens: 260, OutputTokens: 36, TotalTokens: 296},
				DurationMs: 17,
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
	auditLogger := func(ev AuditEvent) {
		auditEvents = append(auditEvents, ev)
	}

	store := NewSessionStore(DefaultSessionDir(tmpDir))
	sessionID := "demo-stage4"

	fmt.Printf("离线演示工作目录（退出自动清理）：%s\n", tmpDir)
	firstAgent := Agent{
		Protocol:         "chat",
		Model:            "offline-demo",
		Complete:         mockComplete,
		WorkspaceRoot:    tmpDir,
		Approver:         demoApprover,
		AuditLogger:      auditLogger,
		SessionID:        sessionID,
		SessionStore:     store,
		MaxContextTokens: 4000,
		KeepRecentTurns:  1,
	}

	ans1, err := firstAgent.Send("第 1 轮：请查看目录并读取 hello.txt", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 · 第 1 轮：", ans1)

	ans2, err := firstAgent.Send("第 2 轮：请写入 notes.txt 并尝试编辑它", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 · 第 2 轮：", ans2)

	savedPath, err := store.Path(sessionID)
	if err != nil {
		return err
	}
	fmt.Printf("会话已自动持久化至：%s\n", savedPath)

	// 模拟进程重启：新建一个干净的 Agent 实例并从磁盘恢复会话
	resumedAgent := Agent{
		Protocol:         "chat",
		Model:            "offline-demo",
		Complete:         mockComplete,
		WorkspaceRoot:    tmpDir,
		Approver:         demoApprover,
		AuditLogger:      auditLogger,
		SessionStore:     store,
		MaxContextTokens: 4000,
		KeepRecentTurns:  1,
	}
	rec, err := resumedAgent.LoadSession(sessionID)
	if err != nil {
		return err
	}
	fmt.Printf("新 Agent 已恢复会话 %s（恢复历史 %d 条，累计 %d tokens）\n", rec.SessionID, len(rec.History), rec.Usage.TotalTokens)

	ans3, err := resumedAgent.Send("第 3 轮（恢复后）：确认历史上下文是否完整", nil)
	if err != nil {
		return err
	}
	fmt.Println("离线演示 · 第 3 轮：", ans3)

	compRes, err := resumedAgent.Compact()
	if err != nil {
		return err
	}
	fmt.Printf("上下文压缩结果：消息 %d -> %d 条 | 估算 Token ~%d -> ~%d | 已压缩旧轮次 %d 轮\n",
		compRes.BeforeMessages, compRes.AfterMessages, compRes.BeforeTokens, compRes.AfterTokens, compRes.SummarizedTurns)

	printUsage(&resumedAgent)
	fmt.Printf("审计记录：共 %d 条\n", len(auditEvents))
	for _, ev := range auditEvents {
		fmt.Printf("  - [%s] tool=%s risk=%s decision=%s err=%v duration=%dms (%s)\n",
			ev.Timestamp, ev.ToolName, ev.Risk, ev.Decision, ev.Error, ev.DurationMs, ev.Summary)
	}
	return nil
}

func printUsage(agent *Agent) {
	u := agent.Usage()
	ctx := agent.ContextStats()
	id := agent.SessionID
	if id == "" {
		id = "(未命名)"
	}
	fmt.Printf("会话用量 [%s]：请求 %d 次 | Input %d | Output %d | Total %d tokens | 累计耗时 %d ms\n",
		id, u.Requests, u.InputTokens, u.OutputTokens, u.TotalTokens, u.TotalLatencyMs)
	fmt.Printf("上下文预算：~%d / %d tokens (%.1f%%) | 消息 %d 条（%d 轮）| 压缩次数 %d\n",
		ctx.EstimatedTokens, ctx.MaxContextTokens, ctx.UtilizationPercent, ctx.MessageCount, ctx.TurnCount, ctx.Compactions)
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
	local            bool
	interactive      bool
	noStream         bool
	autoApprove      bool
	resume           bool
	showHelp         bool
	workspace        string
	baseURL          string
	model            string
	sessionID        string
	sessionDir       string
	timeoutSec       int
	maxRetries       int
	maxContextTokens int
	auditLogPath     string
	words            []string
}

const usageLine = "go run . [--local chat|responses|anthropic] [--base-url <url>] [--model <model>] [--workspace <dir>] [--session <id>] [--session-dir <dir>] [--resume] [--max-context-tokens <n>] [--auto-approve] [--timeout <sec>] [--max-retries <n>] [--audit-log <file>] [--no-stream] [--interactive] [问题]"

func parseCLIArgs(args []string) (cliOptions, error) {
	opts := cliOptions{
		workspace:        ".",
		timeoutSec:       defaultTimeoutSeconds,
		maxRetries:       defaultMaxRetries,
		maxContextTokens: defaultMaxContextTokens,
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
		case arg == "--resume":
			opts.resume = true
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
		case arg == "--session":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--session 需要提供会话 ID")
			}
			i++
			opts.sessionID = args[i]
		case strings.HasPrefix(arg, "--session="):
			opts.sessionID = strings.TrimPrefix(arg, "--session=")
		case arg == "--session-dir":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--session-dir 需要提供目录路径")
			}
			i++
			opts.sessionDir = args[i]
		case strings.HasPrefix(arg, "--session-dir="):
			opts.sessionDir = strings.TrimPrefix(arg, "--session-dir=")
		case arg == "--max-context-tokens":
			if i+1 >= len(args) {
				return cliOptions{}, errors.New("--max-context-tokens 需要提供正整数")
			}
			i++
			v, err := parsePositiveIntFlag("--max-context-tokens", args[i], false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxContextTokens = v
		case strings.HasPrefix(arg, "--max-context-tokens="):
			v, err := parsePositiveIntFlag("--max-context-tokens", strings.TrimPrefix(arg, "--max-context-tokens="), false)
			if err != nil {
				return cliOptions{}, err
			}
			opts.maxContextTokens = v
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

func printSessionList(store *SessionStore, currentID string) {
	summaries, err := store.List()
	if err != nil {
		_, _ = fmt.Fprintln(os.Stderr, "列出会话失败：", err)
		return
	}
	if len(summaries) == 0 {
		fmt.Printf("暂无已保存会话（目录：%s）。\n", store.Dir)
		return
	}
	fmt.Printf("已保存会话（共 %d 个，按更新时间倒序）：\n", len(summaries))
	for _, s := range summaries {
		mark := " "
		if s.SessionID == currentID {
			mark = "*"
		}
		fmt.Printf(" %s %s | 更新: %s | 消息: %d | Tokens: %d | 压缩: %d\n",
			mark, s.SessionID, s.UpdatedAt, s.MessageCount, s.TotalTokens, s.Compactions)
	}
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

	sessionDir := strings.TrimSpace(opts.sessionDir)
	if sessionDir == "" {
		sessionDir = DefaultSessionDir(realWorkspace)
	}
	store := NewSessionStore(sessionDir)

	var (
		sessionID     string
		loadedSession *SessionRecord
	)
	if opts.sessionID != "" {
		if err := ValidateSessionID(opts.sessionID); err != nil {
			return err
		}
		sessionID = opts.sessionID
		rec, loadErr := store.Load(sessionID)
		if loadErr == nil {
			loadedSession = &rec
		} else if opts.resume {
			return fmt.Errorf("恢复指定会话 %q 失败: %w", sessionID, loadErr)
		} else if !errors.Is(loadErr, os.ErrNotExist) {
			return loadErr
		}
	} else if opts.resume {
		rec, found, findErr := store.FindLatest()
		if findErr != nil {
			return findErr
		}
		if found {
			sessionID = rec.SessionID
			loadedSession = &rec
		} else {
			sessionID = NewSessionID()
			fmt.Printf("未找到历史会话，已创建新会话：%s\n", sessionID)
		}
	} else {
		sessionID = NewSessionID()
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
		Protocol:         protocol,
		Model:            client.Model,
		Complete:         client.Complete,
		WorkspaceRoot:    realWorkspace,
		Approver:         approver,
		AuditLogger:      auditLogger,
		SessionID:        sessionID,
		SessionStore:     store,
		MaxContextTokens: opts.maxContextTokens,
	}
	if loadedSession != nil {
		agent.ApplySession(*loadedSession)
		fmt.Printf("已恢复会话 %s（消息 %d 条，已压缩 %d 次）。\n", loadedSession.SessionID, len(loadedSession.History), loadedSession.Compactions)
		if loadedSession.Protocol != "" && loadedSession.Protocol != protocol {
			fmt.Printf("提示：该会话原协议为 %s，当前以 %s 协议继续。\n", loadedSession.Protocol, protocol)
		}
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
	fmt.Printf("多轮对话（%s，模型：%s，会话：%s，工作目录：%s）\n", protocol, client.Model, agent.SessionID, realWorkspace)
	fmt.Println("命令：/usage 用量与预算 | /compact 压缩上下文 | /save 保存 | /sessions 列表 | /load <id> 加载 | /reset 重置 | /exit 退出")
	for {
		fmt.Print("你> ")
		if !scanner.Scan() {
			return scanner.Err()
		}
		line := strings.TrimSpace(scanner.Text())
		switch {
		case line == "/exit":
			return nil
		case line == "/usage":
			printUsage(&agent)
		case line == "/sessions":
			printSessionList(store, agent.SessionID)
		case line == "/save":
			path, err := agent.SaveSession()
			if err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "保存会话失败：", err)
			} else {
				fmt.Printf("已保存会话 %s -> %s\n", agent.SessionID, path)
			}
		case line == "/load" || strings.HasPrefix(line, "/load "):
			targetID := strings.TrimSpace(strings.TrimPrefix(line, "/load"))
			if targetID == "" {
				fmt.Println("用法：/load <session_id>")
				continue
			}
			rec, err := agent.LoadSession(targetID)
			if err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "加载会话失败：", err)
			} else {
				fmt.Printf("已加载会话 %s（消息 %d 条，已压缩 %d 次；已清空本会话审批授权）。\n",
					rec.SessionID, len(rec.History), rec.Compactions)
			}
		case line == "/compact":
			res, err := agent.Compact()
			if err != nil {
				_, _ = fmt.Fprintln(os.Stderr, "压缩上下文失败：", err)
			} else if !res.Compacted {
				fmt.Printf("无需压缩（当前 %d 条消息，估算 ~%d tokens，至少保留最近 %d 轮）。\n",
					res.BeforeMessages, res.BeforeTokens, agent.effectiveKeepRecentTurns())
			} else {
				mode := "模型摘要"
				if res.UsedFallback {
					mode = "确定性兜底摘要"
				}
				fmt.Printf("上下文压缩完成（%s）：消息 %d -> %d 条 | 估算 Token ~%d -> ~%d | 压缩旧轮次 %d 轮\n",
					mode, res.BeforeMessages, res.AfterMessages, res.BeforeTokens, res.AfterTokens, res.SummarizedTurns)
			}
		case line == "/reset":
			agent.Reset()
			fmt.Println("已清空上下文、审批授权、用量统计与压缩计数。")
		case line == "":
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
