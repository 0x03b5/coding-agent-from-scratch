import path from 'node:path';
import type { Item } from './agent.ts';
import { EventBus, formatAgentEvent, type EventListener } from './events.ts';
import { HookRegistry, type AfterToolHook, type BeforeToolHook } from './hooks.ts';
import { getToolDefinition, toolDefinitions, type ToolDefinition } from './tools.ts';

// 插件机制（相当于 Java 中的 Plugin / Extension SPI）：
// 每个插件通过 register(ctx) 统一注册自定义工具、生命周期事件监听器和前置/后置 Hook。

export type ToolExecutor = (args: Item, workspaceRoot: string) => string | Promise<string>;

export type RegisteredTool = {
  definition: ToolDefinition;
  execute: ToolExecutor;
};

export type PluginContext = {
  registerTool(tool: RegisteredTool): void;
  onEvent(listener: EventListener): () => void;
  addBeforeToolHook(hook: BeforeToolHook): void;
  addAfterToolHook(hook: AfterToolHook): void;
};

export type AgentPlugin = {
  name: string;
  description: string;
  register(ctx: PluginContext): void;
};

export type LoadedPluginInfo = {
  name: string;
  description: string;
  tools: string[];
  beforeHooks: number;
  afterHooks: number;
  eventListeners: number;
};

export type PluginManagerOptions = {
  eventBus?: EventBus;
  hookRegistry?: HookRegistry;
};

export class PluginManager {
  private readonly eventBus: EventBus;
  private readonly hookRegistry: HookRegistry;
  private readonly customTools = new Map<string, RegisteredTool>();
  private readonly plugins: LoadedPluginInfo[] = [];

  constructor(options: PluginManagerOptions = {}) {
    this.eventBus = options.eventBus ?? new EventBus();
    this.hookRegistry = options.hookRegistry ?? new HookRegistry();
  }

  getEventBus(): EventBus {
    return this.eventBus;
  }

  getHookRegistry(): HookRegistry {
    return this.hookRegistry;
  }

  register(plugin: AgentPlugin): void {
    const name = plugin.name.trim();
    if (!name) {
      throw new Error('插件名称不能为空');
    }
    if (this.plugins.some((item) => item.name === name)) {
      throw new Error(`插件已注册：${name}`);
    }

    const info: LoadedPluginInfo = {
      name,
      description: plugin.description,
      tools: [],
      beforeHooks: 0,
      afterHooks: 0,
      eventListeners: 0,
    };

    const ctx: PluginContext = {
      registerTool: (tool) => {
        const toolName = tool.definition.name.trim();
        if (!toolName) {
          throw new Error(`插件 ${name} 注册的工具名称不能为空`);
        }
        if (getToolDefinition(toolName) || this.customTools.has(toolName)) {
          throw new Error(`工具名称已存在，无法重复注册：${toolName}`);
        }
        this.customTools.set(toolName, tool);
        info.tools.push(toolName);
      },
      onEvent: (listener) => {
        info.eventListeners += 1;
        return this.eventBus.subscribe(listener);
      },
      addBeforeToolHook: (hook) => {
        info.beforeHooks += 1;
        this.hookRegistry.addBeforeToolHook(hook);
      },
      addAfterToolHook: (hook) => {
        info.afterHooks += 1;
        this.hookRegistry.addAfterToolHook(hook);
      },
    };

    plugin.register(ctx);
    this.plugins.push(info);
  }

  getTool(name: string): RegisteredTool | undefined {
    return this.customTools.get(name);
  }

  getCustomToolDefinitions(): ToolDefinition[] {
    return [...this.customTools.values()].map((entry) => entry.definition);
  }

  /**
   * 返回全部内置工具 + 插件注册的自定义工具定义，供三协议 SDK 客户端下发给模型。
   */
  getAllToolDefinitions(): ToolDefinition[] {
    return [...toolDefinitions, ...this.getCustomToolDefinitions()];
  }

  listPlugins(): LoadedPluginInfo[] {
    return this.plugins.map((item) => ({
      ...item,
      tools: [...item.tools],
    }));
  }
}

// ---------- 内置安全防护插件：safety-guard ----------

const DANGEROUS_SHELL_PATTERNS: readonly { pattern: RegExp; label: string }[] = [
  {
    // 拦截对根目录 / 或家目录 ~ / $HOME 的递归强制删除（支持 -rf / -fr / -r -f 等变体）
    pattern:
      /(?:^|[;&|]\s*)rm\s+(?:--no-preserve-root\s+)?(?:-[^\s]*r[^\s]*f[^\s]*|-[^\s]*f[^\s]*r[^\s]*|-r\s+-f|-f\s+-r)\s+(?:--no-preserve-root\s+)?(?:\/(?:\*|\s|$|[;&|])|~(?:\/\*|\/|\s|$|[;&|])|\$HOME(?:\/\*|\/|\s|$|[;&|]))/i,
    label: '高危删除根目录或家目录命令（rm -rf / 或 ~）',
  },
  {
    pattern: /\bmkfs(?:\.[a-z0-9_+-]+)?\b/i,
    label: '磁盘格式化命令（mkfs）',
  },
  {
    pattern: /\bdd\s+[^\n]*\bif=/i,
    label: '底层块设备写入命令（dd if=）',
  },
  {
    pattern: /:\s*\(\s*\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:/,
    label: 'Fork 炸弹命令（:(){:|:&};:）',
  },
];

function matchDangerousShellCommand(command: string): string | undefined {
  for (const rule of DANGEROUS_SHELL_PATTERNS) {
    if (rule.pattern.test(command)) {
      return rule.label;
    }
  }
  return undefined;
}

function isSensitiveFilePath(rawPath: string): boolean {
  const normalized = rawPath.replace(/\\/g, '/').trim();
  const baseName = path.posix.basename(normalized).toLowerCase();
  if (!baseName) {
    return false;
  }
  if (baseName === '.env') {
    return true;
  }
  if (baseName.startsWith('.env.') && baseName !== '.env.example') {
    return true;
  }
  if (baseName === 'id_rsa') {
    return true;
  }
  if (baseName.endsWith('.pem') || baseName.endsWith('.key')) {
    return true;
  }
  return false;
}

/**
 * 内置默认插件 1：safety-guard。
 * 通过 beforeTool Hook 在审批与执行之前强制拦截高危 Shell 命令和对敏感文件的修改，
 * 即使开启 --auto-approve 也会生效。
 */
export function createSafetyGuardPlugin(): AgentPlugin {
  return {
    name: 'safety-guard',
    description: '拦截高危 Shell 命令（rm -rf /、mkfs、dd if=、fork bomb）及敏感文件写入/编辑（.env、id_rsa、*.pem、*.key）',
    register(ctx) {
      ctx.addBeforeToolHook((hookCtx) => {
        if (hookCtx.toolName === 'shell') {
          const command = typeof hookCtx.args.command === 'string' ? hookCtx.args.command : '';
          const matched = matchDangerousShellCommand(command);
          if (matched) {
            return {
              block: true,
              reason: `safety-guard 拦截了危险命令：${matched}`,
            };
          }
          return { block: false };
        }

        if (hookCtx.toolName === 'write_file' || hookCtx.toolName === 'edit_file') {
          const filePath = typeof hookCtx.args.path === 'string' ? hookCtx.args.path : '';
          if (isSensitiveFilePath(filePath)) {
            return {
              block: true,
              reason: `safety-guard 禁止修改敏感文件：${filePath}`,
            };
          }
        }

        return { block: false };
      });
    },
  };
}

// ---------- 内置密钥脱敏插件：secret-redactor ----------

const SECRET_PATTERNS: readonly RegExp[] = [
  /(?<![A-Za-z0-9_])sk-ant-[A-Za-z0-9_-]{6,}/g,
  /(?<![A-Za-z0-9_])sk-[A-Za-z0-9_-]{6,}/g,
  /(?<![A-Za-z0-9_])ghp_[A-Za-z0-9]{10,}/g,
  /(?<![A-Za-z0-9_])gho_[A-Za-z0-9]{10,}/g,
  /(?<![A-Za-z0-9_])AKIA[0-9A-Z]{16}\b/g,
];

export function redactSecrets(text: string): string {
  let result = text;
  for (const pattern of SECRET_PATTERNS) {
    result = result.replace(pattern, '[REDACTED]');
  }
  return result;
}

/**
 * 内置默认插件 2：secret-redactor。
 * 通过 afterTool Hook 在工具输出返回给大模型之前自动脱敏常见 API Key / Token。
 */
export function createSecretRedactorPlugin(): AgentPlugin {
  return {
    name: 'secret-redactor',
    description: '在工具输出返回给模型前将 sk-ant- / sk- / ghp_ / gho_ / AKIA 密钥脱敏为 [REDACTED]',
    register(ctx) {
      ctx.addAfterToolHook((hookCtx) => redactSecrets(hookCtx.output));
    },
  };
}

// ---------- 可选内置事件追踪插件：console-tracer ----------

/**
 * 可选内置插件：console-tracer（通过 --trace-events 启用）。
 * 订阅 EventBus 并将简洁的 [event] 追踪日志输出到 stderr，不污染 stdout 主回答流。
 */
export function createConsoleTracerPlugin(
  write: (line: string) => void = (line) => {
    process.stderr.write(line + '\n');
  },
): AgentPlugin {
  return {
    name: 'console-tracer',
    description: '订阅生命周期事件并将简要 [event] 追踪日志输出到 stderr',
    register(ctx) {
      ctx.onEvent((event) => {
        write(formatAgentEvent(event));
      });
    },
  };
}
