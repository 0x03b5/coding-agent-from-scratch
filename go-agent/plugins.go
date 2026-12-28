package main

import (
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
)

// ToolExecutor 是插件自定义工具的执行函数，接收工作目录与调用参数，返回结果文本和是否出错。
type ToolExecutor func(workspaceRoot string, args Object) (string, bool)

// CustomTool 封装插件向 Agent 动态注册的自定义工具定义与执行器。
type CustomTool struct {
	Def     ToolDef
	Execute ToolExecutor
}

// Plugin 是插件统一接口（类似 Java 的 interface Plugin），允许插件通过 PluginContext 扩展工具、Hook 与事件订阅。
type Plugin interface {
	Name() string
	Description() string
	Register(ctx *PluginContext)
}

// PluginInfo 用于 /plugins 列表展示的精简插件元数据。
type PluginInfo struct {
	Name        string
	Description string
}

// PluginContext 是传递给 Plugin.Register 的注册上下文，把插件与底层的 EventBus / HookRegistry / 工具表解耦。
type PluginContext struct {
	manager *PluginManager
}

// RegisterTool 向当前 Agent 注册一个自定义工具（自动下发到三种 SDK 协议并在 Agent Loop 中可执行）。
func (c *PluginContext) RegisterTool(tool CustomTool) {
	if c == nil || c.manager == nil {
		return
	}
	c.manager.registerTool(tool)
}

// OnEvent 订阅 Agent 生命周期事件总线，并返回取消订阅函数。
func (c *PluginContext) OnEvent(fn func(AgentEvent)) func() {
	if c == nil || c.manager == nil || c.manager.EventBus == nil {
		return func() {}
	}
	return c.manager.EventBus.Subscribe(fn)
}

// AddBeforeToolHook 注册一个工具前置拦截/改写 Hook。
func (c *PluginContext) AddBeforeToolHook(hook BeforeToolHook) {
	if c == nil || c.manager == nil || c.manager.Hooks == nil {
		return
	}
	c.manager.Hooks.AddBeforeTool(hook)
}

// AddAfterToolHook 注册一个工具后置脱敏/转换 Hook。
func (c *PluginContext) AddAfterToolHook(hook AfterToolHook) {
	if c == nil || c.manager == nil || c.manager.Hooks == nil {
		return
	}
	c.manager.Hooks.AddAfterTool(hook)
}

// PluginManager 统一管理已加载插件、自定义工具表、HookRegistry 与 EventBus（并发安全）。
type PluginManager struct {
	EventBus    *EventBus
	Hooks       *HookRegistry
	mu          sync.RWMutex
	plugins     []Plugin
	customTools []CustomTool
	toolIndex   map[string]CustomTool
}

// NewPluginManager 创建插件管理器；若未传入 bus 或 hooks，会自动创建默认实例。
func NewPluginManager(bus *EventBus, hooks *HookRegistry) *PluginManager {
	if bus == nil {
		bus = NewEventBus()
	}
	if hooks == nil {
		hooks = NewHookRegistry()
	}
	return &PluginManager{
		EventBus:  bus,
		Hooks:     hooks,
		toolIndex: map[string]CustomTool{},
	}
}

// Register 加载并激活一个插件（按 Name 去重，避免重复注册）。
func (m *PluginManager) Register(p Plugin) {
	if m == nil || p == nil {
		return
	}
	m.mu.Lock()
	for _, existing := range m.plugins {
		if existing.Name() == p.Name() {
			m.mu.Unlock()
			return
		}
	}
	m.plugins = append(m.plugins, p)
	m.mu.Unlock()
	p.Register(&PluginContext{manager: m})
}

// RegisterTool 直接向 PluginManager 注册一个自定义工具（例如 MCP 动态发现的远端工具）。
func (m *PluginManager) RegisterTool(tool CustomTool) {
	if m == nil {
		return
	}
	m.registerTool(tool)
}

func (m *PluginManager) registerTool(tool CustomTool) {
	name := strings.TrimSpace(tool.Def.Name)
	if name == "" || tool.Execute == nil {
		return
	}
	tool.Def.Name = name
	if tool.Def.Risk == "" {
		tool.Def.Risk = RiskReadOnly
	}
	if tool.Def.Schema == nil {
		tool.Def.Schema = Object{
			"type":                 "object",
			"properties":           Object{},
			"additionalProperties": false,
		}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.toolIndex == nil {
		m.toolIndex = map[string]CustomTool{}
	}
	if _, exists := m.toolIndex[name]; exists {
		for i, t := range m.customTools {
			if t.Def.Name == name {
				m.customTools[i] = tool
				break
			}
		}
	} else {
		m.customTools = append(m.customTools, tool)
	}
	m.toolIndex[name] = tool
}

// Plugins 返回所有已注册插件的名称与说明。
func (m *PluginManager) Plugins() []PluginInfo {
	if m == nil {
		return nil
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	if len(m.plugins) == 0 {
		return nil
	}
	infos := make([]PluginInfo, 0, len(m.plugins))
	for _, p := range m.plugins {
		infos = append(infos, PluginInfo{
			Name:        p.Name(),
			Description: p.Description(),
		})
	}
	return infos
}

// CustomTools 返回插件注册的所有自定义工具副本。
func (m *PluginManager) CustomTools() []CustomTool {
	if m == nil {
		return nil
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	if len(m.customTools) == 0 {
		return nil
	}
	return slices.Clone(m.customTools)
}

// ExtraToolDefs 仅返回插件新增的自定义工具定义列表，供 Client.ExtraTools 下发给模型。
func (m *PluginManager) ExtraToolDefs() []ToolDef {
	if m == nil {
		return nil
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	if len(m.customTools) == 0 {
		return nil
	}
	defs := make([]ToolDef, 0, len(m.customTools))
	for _, t := range m.customTools {
		defs = append(defs, t.Def)
	}
	return defs
}

// AllToolDefs 返回内置工具与插件自定义工具合并后的完整工具列表。
func (m *PluginManager) AllToolDefs() []ToolDef {
	extra := m.ExtraToolDefs()
	if len(extra) == 0 {
		return slices.Clone(allTools)
	}
	merged := make([]ToolDef, 0, len(allTools)+len(extra))
	merged = append(merged, allTools...)
	merged = append(merged, extra...)
	return merged
}

// FindCustomTool 按名称查找插件注册的自定义工具。
func (m *PluginManager) FindCustomTool(name string) (CustomTool, bool) {
	if m == nil {
		return CustomTool{}, false
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	if m.toolIndex == nil {
		return CustomTool{}, false
	}
	t, ok := m.toolIndex[name]
	return t, ok
}

// -------------------- 内置默认插件 1：SafetyGuardPlugin --------------------

var dangerousShellPatterns = []struct {
	label string
	re    *regexp.Regexp
}{
	{
		label: "高危根目录/家目录删除命令（rm -rf / 或 ~）",
		re:    regexp.MustCompile(`(?i)(^|[\s;&|])rm\s+((-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*|-[a-zA-Z]*f[a-zA-Z]*r[a-zA-Z]*)|(-r\s+-f|-f\s+-r))\s+(/(\s|$|;|&&|\|\||\||\*)|~(/(\s|$|;|&&|\|\||\||\*)|\s|$|;|&&|\|\||\||\*))`),
	},
	{
		label: "高危磁盘格式化命令（mkfs）",
		re:    regexp.MustCompile(`(?i)(^|[\s;&|/])mkfs(\.[a-z0-9]+)?(\s|$)`),
	},
	{
		label: "高危原始块设备写入命令（dd if=）",
		re:    regexp.MustCompile(`(?i)(^|[\s;&|])dd\s+if=`),
	},
	{
		label: "高危 Fork 炸弹命令（:(){:|:&};:）",
		re:    regexp.MustCompile(`:\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:`),
	},
}

// SafetyGuardPlugin 是默认启用的安全护栏插件：
// 在审批与执行之前拦截破坏性 Shell 命令以及对敏感文件（.env、id_rsa、*.pem、*.key）的写/改操作，
// 即使开启 --auto-approve 也会生效。
type SafetyGuardPlugin struct{}

func (SafetyGuardPlugin) Name() string {
	return "safety-guard"
}

func (SafetyGuardPlugin) Description() string {
	return "拦截高危 Shell 命令（rm -rf /、mkfs、dd if=、fork 炸弹）与敏感文件写入/编辑（.env、id_rsa、*.pem、*.key）"
}

func (SafetyGuardPlugin) Register(ctx *PluginContext) {
	ctx.AddBeforeToolHook(func(hookCtx ToolHookContext) HookDecision {
		switch hookCtx.ToolName {
		case "shell":
			cmd := strings.TrimSpace(str(hookCtx.Args["command"]))
			for _, p := range dangerousShellPatterns {
				if p.re.MatchString(cmd) {
					return BlockHook("safety-guard 拦截了" + p.label)
				}
			}
		case "write_file", "edit_file":
			rawPath := strings.TrimSpace(str(hookCtx.Args["path"]))
			if isSensitiveFilePath(rawPath) {
				return BlockHook("safety-guard 禁止修改敏感文件: " + rawPath)
			}
		}
		return AllowHook()
	})
}

func isSensitiveFilePath(rawPath string) bool {
	if rawPath == "" {
		return false
	}
	normalized := strings.ReplaceAll(rawPath, "\\", "/")
	base := strings.ToLower(filepath.Base(normalized))
	if base == ".env.example" {
		return false
	}
	if base == ".env" || strings.HasPrefix(base, ".env.") {
		return true
	}
	if base == "id_rsa" {
		return true
	}
	if strings.HasSuffix(base, ".pem") || strings.HasSuffix(base, ".key") {
		return true
	}
	return false
}

// -------------------- 内置默认插件 2：SecretRedactorPlugin --------------------

// secretTokenPattern 匹配常见密钥前缀（Anthropic/OpenAI/GitHub/AWS），在工具输出送往模型前脱敏为 [REDACTED]。
var secretTokenPattern = regexp.MustCompile(
	`sk-ant-[A-Za-z0-9_-]{6,}|sk-[A-Za-z0-9_-]{6,}|ghp_[A-Za-z0-9_]{8,}|gho_[A-Za-z0-9_]{8,}|AKIA[0-9A-Z]{12,}`,
)

// SecretRedactorPlugin 是默认启用的密钥脱敏插件：通过 afterTool Hook 防止敏感凭据泄露给模型。
type SecretRedactorPlugin struct{}

func (SecretRedactorPlugin) Name() string {
	return "secret-redactor"
}

func (SecretRedactorPlugin) Description() string {
	return "在工具输出返回给模型前自动脱敏常见 API Key / Token（sk-ant-...、sk-...、ghp_...、gho_...、AKIA...）"
}

func (SecretRedactorPlugin) Register(ctx *PluginContext) {
	ctx.AddAfterToolHook(func(afterCtx ToolAfterContext) string {
		if afterCtx.Output == "" {
			return afterCtx.Output
		}
		return secretTokenPattern.ReplaceAllString(afterCtx.Output, "[REDACTED]")
	})
}

// -------------------- 可选内置插件 3：ConsoleTracerPlugin --------------------

// ConsoleTracerPlugin 订阅 EventBus，将生命周期事件实时打印到标准错误（通过 --trace-events 开启）。
type ConsoleTracerPlugin struct {
	Writer io.Writer
}

func (ConsoleTracerPlugin) Name() string {
	return "console-tracer"
}

func (ConsoleTracerPlugin) Description() string {
	return "订阅生命周期事件总线并向标准错误输出实时事件轨迹（--trace-events 开启）"
}

func (p ConsoleTracerPlugin) Register(ctx *PluginContext) {
	writer := p.Writer
	if writer == nil {
		writer = os.Stderr
	}
	ctx.OnEvent(func(ev AgentEvent) {
		_, _ = fmt.Fprintln(writer, formatEventLine(ev))
	})
}
