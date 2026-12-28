package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	defaultShellHookTimeoutSec = 5
	maxShellHookTimeoutSec     = 60
	maxShellHookStdoutBytes    = 64 * 1024
	maxShellHookStderrBytes    = 16 * 1024
)

// ToolHookContext 封装工具执行前（beforeTool）Hook 可见的上下文信息。
type ToolHookContext struct {
	SessionID string
	Step      int
	ToolName  string
	Risk      RiskLevel
	Args      Object
}

// HookDecision 表示 beforeTool Hook 的判定结果：
// Block=true 表示立即拦截；Args 非 nil 时会覆盖传给后续 Hook 和工具执行的参数。
type HookDecision struct {
	Block  bool
	Reason string
	Args   Object
}

// AllowHook 返回放行判定，对应不修改参数的默认继续行为。
func AllowHook() HookDecision {
	return HookDecision{}
}

// BlockHook 返回拦截判定，并附带清晰原因。
func BlockHook(reason string) HookDecision {
	return HookDecision{
		Block:  true,
		Reason: reason,
	}
}

// ToolAfterContext 封装工具执行后（afterTool）Hook 可见的上下文与原始输出。
type ToolAfterContext struct {
	SessionID  string
	Step       int
	ToolName   string
	Risk       RiskLevel
	Args       Object
	Output     string
	Error      bool
	DurationMs int64
}

// BeforeToolHook 在工具审批和执行前调用，可拦截高危操作或改写工具参数。
type BeforeToolHook func(ToolHookContext) HookDecision

// AfterToolHook 在工具执行后、返回模型前调用，可用于脱敏、审计或改写输出文本。
type AfterToolHook func(ToolAfterContext) string

// HookRegistry 集中管理所有已注册的 beforeTool 与 afterTool Hook（按注册顺序串行执行，支持并发只读访问）。
type HookRegistry struct {
	mu         sync.RWMutex
	beforeTool []BeforeToolHook
	afterTool  []AfterToolHook
}

// NewHookRegistry 创建一个空的 Hook 注册表。
func NewHookRegistry() *HookRegistry {
	return &HookRegistry{}
}

// AddBeforeTool 注册一个前置工具 Hook。
func (r *HookRegistry) AddBeforeTool(hook BeforeToolHook) {
	if r == nil || hook == nil {
		return
	}
	r.mu.Lock()
	r.beforeTool = append(r.beforeTool, hook)
	r.mu.Unlock()
}

// AddAfterTool 注册一个后置工具 Hook。
func (r *HookRegistry) AddAfterTool(hook AfterToolHook) {
	if r == nil || hook == nil {
		return
	}
	r.mu.Lock()
	r.afterTool = append(r.afterTool, hook)
	r.mu.Unlock()
}

// BeforeToolCount 返回已注册的前置 Hook 数量。
func (r *HookRegistry) BeforeToolCount() int {
	if r == nil {
		return 0
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	return len(r.beforeTool)
}

// AfterToolCount 返回已注册的后置 Hook 数量。
func (r *HookRegistry) AfterToolCount() int {
	if r == nil {
		return 0
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	return len(r.afterTool)
}

// RunBeforeTool 按注册顺序依次执行所有 beforeTool Hook，沿途传递更新后的 Args；
// 只要任意一个 Hook 返回 Block=true，立即短路返回拦截判定。
func (r *HookRegistry) RunBeforeTool(ctx ToolHookContext) (ToolHookContext, HookDecision) {
	current := ctx
	current.Args = cloneObject(ctx.Args)
	if r == nil {
		return current, AllowHook()
	}
	r.mu.RLock()
	hooks := slices.Clone(r.beforeTool)
	r.mu.RUnlock()
	if len(hooks) == 0 {
		return current, AllowHook()
	}
	for _, hook := range hooks {
		decision := hook(current)
		if decision.Args != nil {
			current.Args = cloneObject(decision.Args)
		}
		if decision.Block {
			return current, decision
		}
	}
	return current, AllowHook()
}

// RunAfterTool 按注册顺序依次执行所有 afterTool Hook，将前一个 Hook 的输出传递给下一个 Hook。
func (r *HookRegistry) RunAfterTool(ctx ToolAfterContext) string {
	current := ctx
	if r == nil {
		return current.Output
	}
	r.mu.RLock()
	hooks := slices.Clone(r.afterTool)
	r.mu.RUnlock()
	if len(hooks) == 0 {
		return current.Output
	}
	for _, hook := range hooks {
		current.Output = hook(current)
	}
	return current.Output
}

func cloneObject(src Object) Object {
	if src == nil {
		return Object{}
	}
	return maps.Clone(src)
}

// -------------------- 外部声明式 Shell Hooks（.agent/hooks.json / --hooks） --------------------

// ShellHookRule 对应 .agent/hooks.json 中的单条外部命令规则。
type ShellHookRule struct {
	Matcher        string `json:"matcher"`
	Command        string `json:"command"`
	TimeoutSeconds int    `json:"timeout_seconds"`
}

// HooksConfig 对应 .agent/hooks.json 的顶层结构。
type HooksConfig struct {
	BeforeTool []ShellHookRule `json:"before_tool"`
	AfterTool  []ShellHookRule `json:"after_tool"`
}

// DefaultHooksConfigPath 返回工作目录下默认的外部 Hook 配置文件路径：<workspaceRoot>/.agent/hooks.json。
func DefaultHooksConfigPath(workspaceRoot string) string {
	return filepath.Join(workspaceRoot, ".agent", "hooks.json")
}

// LoadHooksConfig 从指定 JSON 文件读取并解析外部 Shell Hook 配置。
func LoadHooksConfig(path string) (HooksConfig, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return HooksConfig{}, fmt.Errorf("读取 Hook 配置文件失败: %w", err)
	}
	var cfg HooksConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return HooksConfig{}, fmt.Errorf("解析 Hook 配置文件失败: %w", err)
	}
	return cfg, nil
}

// LoadAndRegisterShellHooks 加载外部 Shell Hook 配置并注册到 HookRegistry：
// 1. 若 explicitPath 非空，则必须成功读取，缺失或格式错误会直接返回错误；
// 2. 若 explicitPath 为空，则自动探测 <workspaceRoot>/.agent/hooks.json，不存在时静默跳过。
func LoadAndRegisterShellHooks(registry *HookRegistry, workspaceRoot, explicitPath string) (string, int, error) {
	targetPath := strings.TrimSpace(explicitPath)
	autoDetect := targetPath == ""
	if autoDetect {
		targetPath = DefaultHooksConfigPath(workspaceRoot)
		if _, err := os.Stat(targetPath); errors.Is(err, os.ErrNotExist) {
			return "", 0, nil
		}
	}
	cfg, err := LoadHooksConfig(targetPath)
	if err != nil {
		return "", 0, err
	}
	count := RegisterShellHooks(registry, workspaceRoot, cfg)
	return targetPath, count, nil
}

// RegisterShellHooks 将 HooksConfig 中的全部 before_tool / after_tool 规则注册为标准 Go Hook。
func RegisterShellHooks(registry *HookRegistry, workspaceRoot string, cfg HooksConfig) int {
	if registry == nil {
		return 0
	}
	count := 0
	for _, rule := range cfg.BeforeTool {
		if strings.TrimSpace(rule.Command) == "" {
			continue
		}
		registry.AddBeforeTool(newExternalBeforeToolHook(workspaceRoot, rule))
		count++
	}
	for _, rule := range cfg.AfterTool {
		if strings.TrimSpace(rule.Command) == "" {
			continue
		}
		registry.AddAfterTool(newExternalAfterToolHook(workspaceRoot, rule))
		count++
	}
	return count
}

func hookMatcherMatches(matcher, toolName string) bool {
	m := strings.TrimSpace(matcher)
	return m == "*" || m == toolName
}

func effectiveShellHookTimeout(sec int) time.Duration {
	if sec <= 0 {
		sec = defaultShellHookTimeoutSec
	}
	if sec > maxShellHookTimeoutSec {
		sec = maxShellHookTimeoutSec
	}
	return time.Duration(sec) * time.Second
}

func runExternalHookCommand(workspaceRoot, command string, timeout time.Duration, payload Object) (stdout string, stderr string, exitCode int, err error) {
	data, marshalErr := json.Marshal(payload)
	if marshalErr != nil {
		return "", "", -1, marshalErr
	}

	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()

	cmd := exec.CommandContext(ctx, "sh", "-c", command)
	if strings.TrimSpace(workspaceRoot) != "" {
		if realRoot, resolveErr := resolveWorkspaceRoot(workspaceRoot); resolveErr == nil {
			cmd.Dir = realRoot
		} else {
			cmd.Dir = workspaceRoot
		}
	}
	// 使用独立进程组，确保外部 Hook 超时时连同子进程一起回收，不阻塞 Agent 主循环。
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	cmd.WaitDelay = time.Second

	cmd.Stdin = bytes.NewReader(data)
	outBuf := &limitedBuffer{limit: maxShellHookStdoutBytes}
	errBuf := &limitedBuffer{limit: maxShellHookStderrBytes}
	cmd.Stdout = outBuf
	cmd.Stderr = errBuf

	runErr := cmd.Run()
	stdout = trimIncompleteUTF8(outBuf.buf.Bytes())
	stderr = trimIncompleteUTF8(errBuf.buf.Bytes())

	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return stdout, stderr, -1, context.DeadlineExceeded
	}
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) {
			return stdout, stderr, exitErr.ExitCode(), nil
		}
		return stdout, stderr, -1, runErr
	}
	return stdout, stderr, 0, nil
}

// newExternalBeforeToolHook 把单条 before_tool 外部命令规则包装成 BeforeToolHook。
// 约定：
//   - exit 0：默认放行；若 stdout 为 JSON {"decision":"block","reason":"..."} 则拦截；
//   - exit 2：直接拦截，使用 stderr（为空时退回 stdout）作为拦截原因；
//   - 其他非零退出码或超时：fail-open（放行，不拖垮 Agent）。
func newExternalBeforeToolHook(workspaceRoot string, rule ShellHookRule) BeforeToolHook {
	timeout := effectiveShellHookTimeout(rule.TimeoutSeconds)
	return func(ctx ToolHookContext) HookDecision {
		if !hookMatcherMatches(rule.Matcher, ctx.ToolName) {
			return AllowHook()
		}
		payload := Object{
			"event":      "before_tool",
			"session_id": ctx.SessionID,
			"step":       ctx.Step,
			"tool_name":  ctx.ToolName,
			"risk":       string(ctx.Risk),
			"args":       ctx.Args,
		}
		stdout, stderr, exitCode, err := runExternalHookCommand(workspaceRoot, rule.Command, timeout, payload)
		if err != nil {
			_, _ = fmt.Fprintf(os.Stderr, "[hook] before_tool 外部命令异常（已 fail-open 放行）: %v\n", err)
			return AllowHook()
		}
		if exitCode == 2 {
			reason := strings.TrimSpace(stderr)
			if reason == "" {
				reason = strings.TrimSpace(stdout)
			}
			if reason == "" {
				reason = "外部 Shell Hook 拦截（exit 2）"
			}
			return BlockHook(reason)
		}
		if exitCode != 0 {
			_, _ = fmt.Fprintf(os.Stderr, "[hook] before_tool 外部命令返回退出码 %d（已 fail-open 放行）\n", exitCode)
			return AllowHook()
		}

		trimmed := strings.TrimSpace(stdout)
		if trimmed != "" {
			var resp struct {
				Decision string `json:"decision"`
				Reason   string `json:"reason"`
				Args     Object `json:"args"`
			}
			if err := json.Unmarshal([]byte(trimmed), &resp); err == nil {
				if strings.EqualFold(strings.TrimSpace(resp.Decision), "block") {
					reason := strings.TrimSpace(resp.Reason)
					if reason == "" {
						reason = "外部 Shell Hook 拦截"
					}
					return BlockHook(reason)
				}
				if resp.Args != nil {
					return HookDecision{Args: resp.Args}
				}
			}
		}
		return AllowHook()
	}
}

// newExternalAfterToolHook 把单条 after_tool 外部命令规则包装成 AfterToolHook。
// 约定：exit 0 且 stdout 为 JSON {"output":"..."} 时替换输出；其他情况或失败/超时一律 fail-open 保留原输出。
func newExternalAfterToolHook(workspaceRoot string, rule ShellHookRule) AfterToolHook {
	timeout := effectiveShellHookTimeout(rule.TimeoutSeconds)
	return func(ctx ToolAfterContext) string {
		if !hookMatcherMatches(rule.Matcher, ctx.ToolName) {
			return ctx.Output
		}
		payload := Object{
			"event":      "after_tool",
			"session_id": ctx.SessionID,
			"step":       ctx.Step,
			"tool_name":  ctx.ToolName,
			"risk":       string(ctx.Risk),
			"args":       ctx.Args,
			"output":     ctx.Output,
			"error":      ctx.Error,
		}
		stdout, _, exitCode, err := runExternalHookCommand(workspaceRoot, rule.Command, timeout, payload)
		if err != nil {
			_, _ = fmt.Fprintf(os.Stderr, "[hook] after_tool 外部命令异常（已 fail-open 保留原输出）: %v\n", err)
			return ctx.Output
		}
		if exitCode != 0 {
			_, _ = fmt.Fprintf(os.Stderr, "[hook] after_tool 外部命令返回退出码 %d（已 fail-open 保留原输出）\n", exitCode)
			return ctx.Output
		}

		trimmed := strings.TrimSpace(stdout)
		if trimmed != "" {
			var resp map[string]any
			if err := json.Unmarshal([]byte(trimmed), &resp); err == nil {
				if replaced, ok := resp["output"].(string); ok {
					return replaced
				}
			}
		}
		return ctx.Output
	}
}
