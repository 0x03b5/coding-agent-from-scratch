package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"
)

const (
	maxListEntries      = 50
	defaultReadLimit    = 200
	maxReadBytes        = 16 * 1024
	defaultShellTimeout = 15
	maxShellTimeout     = 60
	maxShellOutputBytes = 8 * 1024
)

// RiskLevel 表示工具操作的风险等级，类似 Java 的枚举（enum）。
type RiskLevel string

const (
	RiskReadOnly RiskLevel = "read_only"
	RiskWrite    RiskLevel = "write"
	RiskExec     RiskLevel = "exec"
)

// Label 返回用于终端审批提示的风险标签。
func (r RiskLevel) Label() string {
	switch r {
	case RiskWrite:
		return "[WRITE]"
	case RiskExec:
		return "[EXEC]"
	default:
		return "[READ_ONLY]"
	}
}

// ToolDef 描述单个工具的名称、说明、风险等级和 JSON Schema 参数定义。
type ToolDef struct {
	Name        string
	Description string
	Risk        RiskLevel
	Schema      Object
}

// allTools 集中维护 6 个统一工具的元信息，供协议层发送工具定义、执行层校验风险等级。
var allTools = []ToolDef{
	{
		Name:        "runtime_version",
		Description: "查询当前 Go 运行时版本。",
		Risk:        RiskReadOnly,
		Schema: Object{
			"type":                 "object",
			"properties":           Object{},
			"additionalProperties": false,
		},
	},
	{
		Name:        "list_files",
		Description: "列出工作目录内指定路径下最多 50 个非隐藏条目（按字母排序，目录名末尾带 /）。",
		Risk:        RiskReadOnly,
		Schema: Object{
			"type": "object",
			"properties": Object{
				"path": Object{
					"type":        "string",
					"description": "工作目录内的相对路径，默认 '.'",
				},
			},
			"additionalProperties": false,
		},
	},
	{
		Name:        "read_file",
		Description: "读取工作目录内的 UTF-8 文本文件，返回带行号内容（1 开始），支持 offset/limit，单次最多 16KB。",
		Risk:        RiskReadOnly,
		Schema: Object{
			"type":     "object",
			"required": []string{"path"},
			"properties": Object{
				"path": Object{
					"type":        "string",
					"description": "工作目录内的文件路径",
				},
				"offset": Object{
					"type":        "integer",
					"description": "起始行号（从 1 开始，默认 1）",
				},
				"limit": Object{
					"type":        "integer",
					"description": "最多读取行数（默认 200）",
				},
			},
			"additionalProperties": false,
		},
	},
	{
		Name:        "write_file",
		Description: "向工作目录内写入 UTF-8 文本文件（父目录不存在会自动创建，已有文件会覆盖）。需要审批。",
		Risk:        RiskWrite,
		Schema: Object{
			"type":     "object",
			"required": []string{"path", "content"},
			"properties": Object{
				"path": Object{
					"type":        "string",
					"description": "工作目录内的目标文件路径",
				},
				"content": Object{
					"type":        "string",
					"description": "要写入的 UTF-8 文本内容",
				},
			},
			"additionalProperties": false,
		},
	},
	{
		Name:        "edit_file",
		Description: "精确替换工作目录内文本文件中唯一出现的一段内容（0 次或多次匹配都会报错）。需要审批。",
		Risk:        RiskWrite,
		Schema: Object{
			"type":     "object",
			"required": []string{"path", "old_text", "new_text"},
			"properties": Object{
				"path": Object{
					"type":        "string",
					"description": "工作目录内的目标文件路径",
				},
				"old_text": Object{
					"type":        "string",
					"description": "要被替换的原始文本（非空且必须唯一匹配）",
				},
				"new_text": Object{
					"type":        "string",
					"description": "替换后的新文本",
				},
			},
			"additionalProperties": false,
		},
	},
	{
		Name:        "shell",
		Description: "在工作目录内执行 shell 命令（sh -c），支持超时控制，合并输出截断至 8KB。需要审批。",
		Risk:        RiskExec,
		Schema: Object{
			"type":     "object",
			"required": []string{"command"},
			"properties": Object{
				"command": Object{
					"type":        "string",
					"description": "要执行的 shell 命令",
				},
				"timeout_seconds": Object{
					"type":        "integer",
					"description": "超时时间（秒），默认 15，最大 60",
				},
			},
			"additionalProperties": false,
		},
	},
}

func findTool(name string) (ToolDef, bool) {
	for _, def := range allTools {
		if def.Name == name {
			return def, true
		}
	}
	return ToolDef{}, false
}

// readOnlyToolDefs 返回只读内置工具集合（供默认只读模式的 SubAgent 使用）。
func readOnlyToolDefs() []ToolDef {
	defs := make([]ToolDef, 0, 3)
	for _, def := range allTools {
		if def.Risk == RiskReadOnly {
			defs = append(defs, def)
		}
	}
	return defs
}

// workspaceToolDefs 返回全部 6 个内置工作区工具副本（供开启 allow_write 的 SubAgent 使用）。
func workspaceToolDefs() []ToolDef {
	return slices.Clone(allTools)
}

// summarizeCall 生成简短的中文操作摘要，用于权限审批提示。
func summarizeCall(call Call) string {
	switch call.Name {
	case "write_file":
		return fmt.Sprintf("写入文件 %s（%d 字节）", str(call.Args["path"]), len(str(call.Args["content"])))
	case "edit_file":
		return fmt.Sprintf("编辑文件 %s", str(call.Args["path"]))
	case "shell":
		return fmt.Sprintf("执行命令: %s", str(call.Args["command"]))
	case "delegate_task":
		role := str(call.Args["role"])
		if role == "" {
			role = "research"
		}
		return fmt.Sprintf("委派子智能体 [%s]: %s", role, truncateRunes(str(call.Args["task"]), 60))
	case "run_parallel_tasks":
		count := 0
		if rawTasks, ok := objectSlice(call.Args["tasks"]); ok {
			count = len(rawTasks)
		}
		return fmt.Sprintf("并发调度 %d 个子任务", count)
	default:
		if strings.HasPrefix(call.Name, "mcp__") {
			return fmt.Sprintf("调用 MCP 工具 %s", call.Name)
		}
		if p := str(call.Args["path"]); p != "" {
			return fmt.Sprintf("%s(%s)", call.Name, p)
		}
		return call.Name
	}
}

// resolveWorkspaceRoot 将工作目录规范化为解析完符号链接后的绝对路径（对应 Java 的 Path.toRealPath()）。
func resolveWorkspaceRoot(dir string) (string, error) {
	if strings.TrimSpace(dir) == "" {
		dir = "."
	}
	abs, err := filepath.Abs(dir)
	if err != nil {
		return "", fmt.Errorf("解析工作目录失败: %w", err)
	}
	realPath, err := filepath.EvalSymlinks(abs)
	if err != nil {
		return "", fmt.Errorf("工作目录不存在或无法访问: %w", err)
	}
	info, err := os.Stat(realPath)
	if err != nil {
		return "", fmt.Errorf("读取工作目录信息失败: %w", err)
	}
	if !info.IsDir() {
		return "", fmt.Errorf("工作路径不是目录: %s", dir)
	}
	return realPath, nil
}

// isWithinRoot 使用 filepath.Rel 严格判断 target 是否位于 root 内，避免 /tmp/ws2 误匹配 /tmp/ws。
func isWithinRoot(root, target string) bool {
	rel, err := filepath.Rel(root, target)
	if err != nil {
		return false
	}
	if rel == "." {
		return true
	}
	return rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
}

// resolvePath 把用户/模型传入的路径限制在 workspaceRoot 沙箱内：
// 1. 相对路径基于工作目录解析，拒绝 .. 越界；
// 2. 拒绝指向工作目录外的绝对路径；
// 3. 解析已有路径或最近已存在祖先目录的符号链接，拦截符号链接逃逸（含 write_file 创建新文件场景）。
func resolvePath(workspaceRoot, rawPath string) (string, error) {
	realRoot, err := resolveWorkspaceRoot(workspaceRoot)
	if err != nil {
		return "", err
	}
	if strings.TrimSpace(rawPath) == "" {
		return "", errors.New("路径不能为空")
	}
	if strings.ContainsRune(rawPath, 0) {
		return "", errors.New("路径包含非法空字符")
	}

	var candidate string
	if filepath.IsAbs(rawPath) {
		candidate = filepath.Clean(rawPath)
	} else {
		candidate = filepath.Join(realRoot, rawPath)
		if !isWithinRoot(realRoot, candidate) {
			return "", fmt.Errorf("路径越出工作目录范围: %s", rawPath)
		}
	}

	// 从目标路径逐级向上查找最近的已存在祖先，再拼回未创建的后缀部分，确保真实路径仍在沙箱内。
	cur := candidate
	var missing []string
	for {
		realCur, err := filepath.EvalSymlinks(cur)
		if err == nil {
			parts := make([]string, 0, 1+len(missing))
			parts = append(parts, realCur)
			for i := len(missing) - 1; i >= 0; i-- {
				parts = append(parts, missing[i])
			}
			resolved := filepath.Join(parts...)
			if !isWithinRoot(realRoot, resolved) {
				return "", fmt.Errorf("路径越出工作目录范围（符号链接校验）: %s", rawPath)
			}
			return resolved, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return "", fmt.Errorf("解析路径失败: %w", err)
		}
		// 如果 cur 本身是失效的符号链接（dangling symlink），Lstat 会成功但 EvalSymlinks 报不存在，必须拒绝。
		if info, lerr := os.Lstat(cur); lerr == nil && info.Mode()&os.ModeSymlink != 0 {
			return "", fmt.Errorf("禁止访问失效或指向外部的符号链接: %s", rawPath)
		}
		parent := filepath.Dir(cur)
		if parent == cur {
			return "", fmt.Errorf("路径越出工作目录范围: %s", rawPath)
		}
		missing = append(missing, filepath.Base(cur))
		cur = parent
	}
}

// executeTool 在 workspaceRoot 沙箱内执行单个工具调用。
// 第二个返回值 failed 表示本次工具调用是否失败（供 Anthropic 的 is_error 字段使用）。
func executeTool(workspaceRoot string, call Call) (string, bool) {
	switch call.Name {
	case "runtime_version":
		return toolRuntimeVersion(call.Args)
	case "list_files":
		return toolListFiles(workspaceRoot, call.Args)
	case "read_file":
		return toolReadFile(workspaceRoot, call.Args)
	case "write_file":
		return toolWriteFile(workspaceRoot, call.Args)
	case "edit_file":
		return toolEditFile(workspaceRoot, call.Args)
	case "shell":
		return toolShell(workspaceRoot, call.Args)
	default:
		return "未知工具: " + call.Name, true
	}
}

func toolRuntimeVersion(args Object) (string, bool) {
	if len(args) > 0 {
		return "runtime_version 不接受任何参数", true
	}
	return runtime.Version(), false
}

func toolListFiles(workspaceRoot string, args Object) (string, bool) {
	rawPath, exists, err := stringArg(args, "path", false)
	if err != nil {
		return err.Error(), true
	}
	if !exists || strings.TrimSpace(rawPath) == "" {
		rawPath = "."
	}
	resolved, err := resolvePath(workspaceRoot, rawPath)
	if err != nil {
		return err.Error(), true
	}
	entries, err := os.ReadDir(resolved)
	if err != nil {
		return "读取目录失败: " + err.Error(), true
	}

	var names []string
	truncated := false
	for _, entry := range entries {
		name := entry.Name()
		if strings.HasPrefix(name, ".") {
			continue
		}
		if len(names) >= maxListEntries {
			truncated = true
			break
		}
		if entry.IsDir() {
			name += "/"
		}
		names = append(names, name)
	}
	if len(names) == 0 {
		return "（空目录）", false
	}
	slices.Sort(names)
	result := strings.Join(names, "\n")
	if truncated {
		result += fmt.Sprintf("\n...（已截断，仅显示前 %d 个非隐藏条目）", maxListEntries)
	}
	return result, false
}

func toolReadFile(workspaceRoot string, args Object) (string, bool) {
	rawPath, _, err := stringArg(args, "path", true)
	if err != nil {
		return err.Error(), true
	}
	offset, err := intArg(args, "offset", 1)
	if err != nil {
		return err.Error(), true
	}
	limit, err := intArg(args, "limit", defaultReadLimit)
	if err != nil {
		return err.Error(), true
	}
	if offset < 1 {
		return "参数 offset 必须大于等于 1", true
	}
	if limit < 1 {
		return "参数 limit 必须大于等于 1", true
	}

	resolved, err := resolvePath(workspaceRoot, rawPath)
	if err != nil {
		return err.Error(), true
	}
	info, err := os.Stat(resolved)
	if err != nil {
		return "读取文件失败: " + err.Error(), true
	}
	if info.IsDir() {
		return "目标是目录，请改用 list_files", true
	}
	data, err := os.ReadFile(resolved)
	if err != nil {
		return "读取文件失败: " + err.Error(), true
	}
	if !utf8.Valid(data) {
		return "文件不是有效的 UTF-8 文本，无法读取", true
	}
	if len(data) == 0 {
		return "（空文件）", false
	}

	text := strings.ReplaceAll(string(data), "\r\n", "\n")
	text = strings.TrimSuffix(text, "\n")
	lines := strings.Split(text, "\n")
	if offset > len(lines) {
		return fmt.Sprintf("起始行号 %d 超出文件总行数（共 %d 行）", offset, len(lines)), true
	}

	end := offset - 1 + limit
	if end > len(lines) {
		end = len(lines)
	}

	var out strings.Builder
	lastLine := offset - 1
	truncatedByBytes := false
	for i := offset - 1; i < end; i++ {
		formatted := fmt.Sprintf("%d: %s", i+1, lines[i])
		prefix := ""
		if out.Len() > 0 {
			prefix = "\n"
		}
		if out.Len()+len(prefix)+len(formatted) > maxReadBytes {
			if out.Len() == 0 {
				// 首行本身就超过 16KB 时，按 UTF-8 字符边界安全截断。
				out.WriteString(trimIncompleteUTF8([]byte(formatted[:maxReadBytes])))
				lastLine = i + 1
			}
			truncatedByBytes = true
			break
		}
		out.WriteString(prefix)
		out.WriteString(formatted)
		lastLine = i + 1
	}

	truncatedByLimit := !truncatedByBytes && lastLine < len(lines)
	if truncatedByBytes || truncatedByLimit {
		out.WriteString(fmt.Sprintf(
			"\n...（输出已截断：已显示至第 %d/%d 行，限制 %d 行 / 16KB；可用 offset=%d 继续读取）",
			lastLine, len(lines), limit, lastLine+1,
		))
	}
	return out.String(), false
}

func toolWriteFile(workspaceRoot string, args Object) (string, bool) {
	rawPath, _, err := stringArg(args, "path", true)
	if err != nil {
		return err.Error(), true
	}
	content, _, err := stringArg(args, "content", true)
	if err != nil {
		return err.Error(), true
	}
	resolved, err := resolvePath(workspaceRoot, rawPath)
	if err != nil {
		return err.Error(), true
	}
	if info, statErr := os.Stat(resolved); statErr == nil && info.IsDir() {
		return "目标路径是已有目录，无法写入文件", true
	}
	if err := os.MkdirAll(filepath.Dir(resolved), 0o755); err != nil {
		return "创建父目录失败: " + err.Error(), true
	}
	if err := os.WriteFile(resolved, []byte(content), 0o644); err != nil {
		return "写入文件失败: " + err.Error(), true
	}
	return fmt.Sprintf("已写入 %s（%d 字节，%d 行）", rawPath, len(content), countLines(content)), false
}

func toolEditFile(workspaceRoot string, args Object) (string, bool) {
	rawPath, _, err := stringArg(args, "path", true)
	if err != nil {
		return err.Error(), true
	}
	oldText, _, err := stringArg(args, "old_text", true)
	if err != nil {
		return err.Error(), true
	}
	if oldText == "" {
		return "参数 old_text 不能为空", true
	}
	newText, _, err := stringArg(args, "new_text", true)
	if err != nil {
		return err.Error(), true
	}

	resolved, err := resolvePath(workspaceRoot, rawPath)
	if err != nil {
		return err.Error(), true
	}
	info, err := os.Stat(resolved)
	if err != nil {
		return "读取文件失败: " + err.Error(), true
	}
	if info.IsDir() {
		return "目标是目录，无法编辑", true
	}
	data, err := os.ReadFile(resolved)
	if err != nil {
		return "读取文件失败: " + err.Error(), true
	}
	if !utf8.Valid(data) {
		return "文件不是有效的 UTF-8 文本，无法编辑", true
	}

	original := string(data)
	count := strings.Count(original, oldText)
	if count == 0 {
		return "未找到匹配的 old_text，未修改文件", true
	}
	if count > 1 {
		return fmt.Sprintf("找到 %d 处匹配，old_text 必须唯一，未修改文件", count), true
	}

	updated := strings.Replace(original, oldText, newText, 1)
	perm := info.Mode().Perm()
	if perm == 0 {
		perm = 0o644
	}
	if err := os.WriteFile(resolved, []byte(updated), perm); err != nil {
		return "写入修改失败: " + err.Error(), true
	}
	return fmt.Sprintf("已编辑 %s（替换 1 处，共 %d 字节）", rawPath, len(updated)), false
}

func toolShell(workspaceRoot string, args Object) (string, bool) {
	command, _, err := stringArg(args, "command", true)
	if err != nil {
		return err.Error(), true
	}
	if strings.TrimSpace(command) == "" {
		return "参数 command 不能为空", true
	}
	timeoutSec, err := intArg(args, "timeout_seconds", defaultShellTimeout)
	if err != nil {
		return err.Error(), true
	}
	if timeoutSec < 1 {
		return "参数 timeout_seconds 必须大于等于 1", true
	}
	if timeoutSec > maxShellTimeout {
		timeoutSec = maxShellTimeout
	}

	realRoot, err := resolveWorkspaceRoot(workspaceRoot)
	if err != nil {
		return err.Error(), true
	}

	// context.WithTimeout 类似 Java 中带超时的 Process.waitFor(timeout, SECONDS)。
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutSec)*time.Second)
	defer cancel()

	cmd := exec.CommandContext(ctx, "sh", "-c", command)
	cmd.Dir = realRoot
	// 使用独立进程组，超时时把 sh 及其子进程（如 sleep）一并结束，防止输出管道长时间阻塞。
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	cmd.WaitDelay = time.Second

	output := &limitedBuffer{limit: maxShellOutputBytes}
	cmd.Stdout = output
	cmd.Stderr = output

	runErr := cmd.Run()
	text := trimIncompleteUTF8(output.buf.Bytes())
	if output.truncated {
		text += "\n...（输出已截断，最多保留 8KB）"
	}
	if strings.TrimSpace(text) == "" {
		text = "（无输出）"
	}

	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return fmt.Sprintf("命令执行超时（超过 %d 秒）\n%s", timeoutSec, text), true
	}
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) {
			return fmt.Sprintf("exit_code=%d\n%s", exitErr.ExitCode(), text), true
		}
		return fmt.Sprintf("执行命令失败: %v\n%s", runErr, text), true
	}
	return fmt.Sprintf("exit_code=0\n%s", text), false
}

// limitedBuffer 最多保存 limit 字节，超出部分直接丢弃并标记 truncated，避免大输出占满内存。
type limitedBuffer struct {
	buf       bytes.Buffer
	limit     int
	truncated bool
}

func (w *limitedBuffer) Write(p []byte) (int, error) {
	remain := w.limit - w.buf.Len()
	if remain > 0 {
		if len(p) <= remain {
			w.buf.Write(p)
		} else {
			w.buf.Write(p[:remain])
			w.truncated = true
		}
	} else if len(p) > 0 {
		w.truncated = true
	}
	return len(p), nil
}

// trimIncompleteUTF8 清理末尾因按字节截断而产生的半个 UTF-8 字符。
func trimIncompleteUTF8(b []byte) string {
	for popped := 0; popped < 4 && len(b) > 0 && !utf8.Valid(b); popped++ {
		if utf8.RuneStart(b[len(b)-1]) {
			b = b[:len(b)-1]
			break
		}
		b = b[:len(b)-1]
	}
	return string(b)
}

func countLines(s string) int {
	if s == "" {
		return 0
	}
	trimmed := strings.TrimSuffix(s, "\n")
	return strings.Count(trimmed, "\n") + 1
}

func stringArg(args Object, key string, required bool) (string, bool, error) {
	raw, exists := args[key]
	if !exists || raw == nil {
		if required {
			return "", false, fmt.Errorf("缺少必填参数 %s", key)
		}
		return "", false, nil
	}
	s, ok := raw.(string)
	if !ok {
		return "", false, fmt.Errorf("参数 %s 必须是字符串", key)
	}
	return s, true, nil
}

// intArg 解析整数参数（JSON 数字在 Go 中默认解码为 float64，因此要同时兼容 int 和 float64）。
func intArg(args Object, key string, defaultVal int) (int, error) {
	raw, exists := args[key]
	if !exists || raw == nil {
		return defaultVal, nil
	}
	switch v := raw.(type) {
	case int:
		return v, nil
	case float64:
		if math.IsNaN(v) || math.IsInf(v, 0) || v != math.Trunc(v) {
			return 0, fmt.Errorf("参数 %s 必须是整数", key)
		}
		return int(v), nil
	default:
		return 0, fmt.Errorf("参数 %s 必须是整数", key)
	}
}
