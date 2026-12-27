import { spawn } from 'node:child_process';
import { readFile, realpath } from 'node:fs/promises';
import path from 'node:path';
import type { Item } from './agent.ts';
import type { ToolRisk } from './tools.ts';

// 工具前置/后置 Hook 管道（类似 Java 中的 Interceptor / FilterChain）。
// beforeTool 在权限审批和工具执行之前串行运行；afterTool 在工具输出回填给模型前串行运行。

export type ToolHookContext = {
  sessionId: string;
  step: number;
  toolName: string;
  risk: ToolRisk;
  args: Item;
};

export type ToolAfterContext = {
  sessionId: string;
  step: number;
  toolName: string;
  risk: ToolRisk;
  args: Item;
  output: string;
  error: boolean;
  durationMs: number;
};

export type HookDecision =
  | { block: false; args?: Item }
  | { block: true; reason: string };

export type BeforeToolHook = (ctx: ToolHookContext) => HookDecision | Promise<HookDecision>;
export type AfterToolHook = (ctx: ToolAfterContext) => string | Promise<string>;

export type ShellHookEntry = {
  matcher: string;
  command: string;
  timeout_seconds?: number;
};

export type ShellHooksConfig = {
  before_tool?: ShellHookEntry[];
  after_tool?: ShellHookEntry[];
};

export const DEFAULT_HOOK_TIMEOUT_SECONDS = 5;
export const MAX_HOOK_TIMEOUT_SECONDS = 60;

export class HookRegistry {
  private readonly beforeHooks: BeforeToolHook[] = [];
  private readonly afterHooks: AfterToolHook[] = [];

  addBeforeToolHook(hook: BeforeToolHook): void {
    this.beforeHooks.push(hook);
  }

  addAfterToolHook(hook: AfterToolHook): void {
    this.afterHooks.push(hook);
  }

  beforeCount(): number {
    return this.beforeHooks.length;
  }

  afterCount(): number {
    return this.afterHooks.length;
  }

  /**
   * 依次运行所有前置 Hook；任一 Hook 返回 block=true 时立即短路拦截。
   * 如果某个 Hook 返回了修改后的 args，后续 Hook 和实际工具调用将收到新参数。
   */
  async runBeforeTool(ctx: ToolHookContext): Promise<HookDecision> {
    let currentArgs: Item = ctx.args;
    for (const hook of this.beforeHooks) {
      const decision = await hook({ ...ctx, args: currentArgs });
      if (decision.block) {
        return {
          block: true,
          reason: decision.reason.trim() || '被 Hook 拦截',
        };
      }
      if (decision.args !== undefined) {
        currentArgs = decision.args;
      }
    }
    return { block: false, args: currentArgs };
  }

  /**
   * 依次运行所有后置 Hook，允许检查、脱敏或改写工具输出。
   */
  async runAfterTool(ctx: ToolAfterContext): Promise<string> {
    let currentOutput = ctx.output;
    for (const hook of this.afterHooks) {
      const updated = await hook({ ...ctx, output: currentOutput });
      if (typeof updated === 'string') {
        currentOutput = updated;
      }
    }
    return currentOutput;
  }
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isEnoent(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'code' in error && error.code === 'ENOENT';
}

function matchesTool(matcher: string, toolName: string): boolean {
  return matcher === '*' || matcher === toolName;
}

function parseShellHookEntries(raw: unknown, fieldName: string): ShellHookEntry[] {
  if (raw === undefined) {
    return [];
  }
  if (!Array.isArray(raw)) {
    throw new Error(`Hook 配置字段 ${fieldName} 必须是数组`);
  }
  const entries: ShellHookEntry[] = [];
  for (let i = 0; i < raw.length; i++) {
    const item = raw[i];
    if (!isPlainObject(item)) {
      throw new Error(`Hook 配置 ${fieldName}[${i}] 必须是对象`);
    }
    if (typeof item.matcher !== 'string' || item.matcher.trim().length === 0) {
      throw new Error(`Hook 配置 ${fieldName}[${i}].matcher 必须是非空字符串`);
    }
    if (typeof item.command !== 'string' || item.command.trim().length === 0) {
      throw new Error(`Hook 配置 ${fieldName}[${i}].command 必须是非空字符串`);
    }
    let timeoutSeconds: number | undefined;
    if (item.timeout_seconds !== undefined) {
      if (
        typeof item.timeout_seconds !== 'number' ||
        !Number.isFinite(item.timeout_seconds) ||
        item.timeout_seconds <= 0 ||
        item.timeout_seconds > MAX_HOOK_TIMEOUT_SECONDS
      ) {
        throw new Error(
          `Hook 配置 ${fieldName}[${i}].timeout_seconds 必须在 (0, ${MAX_HOOK_TIMEOUT_SECONDS}] 范围内`,
        );
      }
      timeoutSeconds = item.timeout_seconds;
    }
    entries.push({
      matcher: item.matcher.trim(),
      command: item.command,
      timeout_seconds: timeoutSeconds,
    });
  }
  return entries;
}

/**
 * 读取并校验外部声明式 Shell Hook 配置文件（例如 .agent/hooks.json）。
 */
export async function loadShellHooksConfig(filePath: string): Promise<ShellHooksConfig> {
  const raw = await readFile(filePath, 'utf8');
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    throw new Error(`解析 Hook 配置文件失败（${filePath}）：${detail}`);
  }
  if (!isPlainObject(parsed)) {
    throw new Error(`Hook 配置文件根节点必须是 JSON 对象：${filePath}`);
  }
  return {
    before_tool: parseShellHookEntries(parsed.before_tool, 'before_tool'),
    after_tool: parseShellHookEntries(parsed.after_tool, 'after_tool'),
  };
}

type ShellHookRunResult = {
  code: number | null;
  stdout: string;
  stderr: string;
  timedOut: boolean;
  spawnFailed: boolean;
};

async function runShellHookCommand(
  command: string,
  payload: Record<string, unknown>,
  workspaceRoot: string,
  timeoutSeconds: number,
): Promise<ShellHookRunResult> {
  let cwd: string;
  try {
    cwd = await realpath(workspaceRoot);
  } catch {
    cwd = path.resolve(workspaceRoot);
  }

  return new Promise<ShellHookRunResult>((resolve) => {
    const child = spawn('sh', ['-c', command], {
      cwd,
      detached: true,
      stdio: ['pipe', 'pipe', 'pipe'],
    });

    const stdoutChunks: Buffer[] = [];
    const stderrChunks: Buffer[] = [];
    let timedOut = false;
    let settled = false;

    const finish = (result: ShellHookRunResult): void => {
      if (settled) {
        return;
      }
      settled = true;
      clearTimeout(timer);
      resolve(result);
    };

    child.stdout.on('data', (chunk: Buffer) => {
      stdoutChunks.push(chunk);
    });
    child.stderr.on('data', (chunk: Buffer) => {
      stderrChunks.push(chunk);
    });

    // 若外部命令未读取 stdin 就提前退出，忽略 EPIPE 错误，避免进程未捕获异常。
    child.stdin.on('error', () => {});
    child.stdin.end(JSON.stringify(payload) + '\n', 'utf8');

    const timer = setTimeout(() => {
      timedOut = true;
      if (child.pid !== undefined) {
        try {
          process.kill(-child.pid, 'SIGKILL');
        } catch {
          child.kill('SIGKILL');
        }
      } else {
        child.kill('SIGKILL');
      }
    }, Math.round(timeoutSeconds * 1000));

    child.on('error', () => {
      finish({
        code: null,
        stdout: Buffer.concat(stdoutChunks).toString('utf8'),
        stderr: Buffer.concat(stderrChunks).toString('utf8'),
        timedOut,
        spawnFailed: true,
      });
    });

    child.on('close', (code) => {
      finish({
        code,
        stdout: Buffer.concat(stdoutChunks).toString('utf8'),
        stderr: Buffer.concat(stderrChunks).toString('utf8'),
        timedOut,
        spawnFailed: false,
      });
    });
  });
}

function tryParseJsonObject(raw: string): Record<string, unknown> | undefined {
  const trimmed = raw.trim();
  if (!trimmed) {
    return undefined;
  }
  try {
    const parsed: unknown = JSON.parse(trimmed);
    return isPlainObject(parsed) ? parsed : undefined;
  } catch {
    return undefined;
  }
}

/**
 * 将声明式 Shell Hook 配置注册到 HookRegistry 中。
 * 约定：
 * - 退出码 0：放行；before_tool 若输出 JSON {"decision":"block","reason":"..."} 则拦截；
 *   after_tool 若输出 JSON {"output":"..."} 则替换工具输出。
 * - 退出码 2：拦截（使用 stderr 或 stdout 作为拦截原因）。
 * - 其他非零退出码或超时：fail-open（放行/保留原输出），避免坏 Hook 导致整个 Agent 瘫痪。
 */
export function registerShellHooks(
  registry: HookRegistry,
  config: ShellHooksConfig,
  workspaceRoot: string,
): { beforeCount: number; afterCount: number } {
  const beforeEntries = config.before_tool ?? [];
  const afterEntries = config.after_tool ?? [];

  for (const entry of beforeEntries) {
    const timeoutSeconds = entry.timeout_seconds ?? DEFAULT_HOOK_TIMEOUT_SECONDS;
    registry.addBeforeToolHook(async (ctx): Promise<HookDecision> => {
      if (!matchesTool(entry.matcher, ctx.toolName)) {
        return { block: false };
      }
      const payload = {
        event: 'before_tool',
        session_id: ctx.sessionId,
        step: ctx.step,
        tool_name: ctx.toolName,
        risk: ctx.risk,
        args: ctx.args,
      };
      const result = await runShellHookCommand(entry.command, payload, workspaceRoot, timeoutSeconds);
      if (result.spawnFailed || result.timedOut) {
        return { block: false };
      }
      if (result.code === 2) {
        const reason = result.stderr.trim() || result.stdout.trim() || '外部 Hook 拦截（exit 2）';
        return { block: true, reason };
      }
      if (result.code === 0) {
        const parsed = tryParseJsonObject(result.stdout);
        if (parsed?.decision === 'block') {
          const reason =
            typeof parsed.reason === 'string' && parsed.reason.trim().length > 0
              ? parsed.reason.trim()
              : '外部 Hook 拦截';
          return { block: true, reason };
        }
        if (parsed && isPlainObject(parsed.args)) {
          return { block: false, args: parsed.args };
        }
      }
      return { block: false };
    });
  }

  for (const entry of afterEntries) {
    const timeoutSeconds = entry.timeout_seconds ?? DEFAULT_HOOK_TIMEOUT_SECONDS;
    registry.addAfterToolHook(async (ctx): Promise<string> => {
      if (!matchesTool(entry.matcher, ctx.toolName)) {
        return ctx.output;
      }
      const payload = {
        event: 'after_tool',
        session_id: ctx.sessionId,
        step: ctx.step,
        tool_name: ctx.toolName,
        risk: ctx.risk,
        args: ctx.args,
        output: ctx.output,
        error: ctx.error,
      };
      const result = await runShellHookCommand(entry.command, payload, workspaceRoot, timeoutSeconds);
      if (result.spawnFailed || result.timedOut || result.code !== 0) {
        return ctx.output;
      }
      const parsed = tryParseJsonObject(result.stdout);
      if (parsed && typeof parsed.output === 'string') {
        return parsed.output;
      }
      return ctx.output;
    });
  }

  return { beforeCount: beforeEntries.length, afterCount: afterEntries.length };
}

/**
 * 加载工作区默认 Hook 配置（<workspaceRoot>/.agent/hooks.json）或用户显式指定的配置文件。
 * 未传 explicitPath 且默认文件不存在时静默跳过；传了 explicitPath 时文件必须存在且合法。
 */
export async function loadWorkspaceShellHooks(
  registry: HookRegistry,
  workspaceRoot: string,
  explicitPath?: string,
): Promise<{ loadedPath?: string; beforeCount: number; afterCount: number }> {
  const targetPath = explicitPath
    ? path.resolve(explicitPath)
    : path.join(path.resolve(workspaceRoot), '.agent', 'hooks.json');

  let config: ShellHooksConfig;
  try {
    config = await loadShellHooksConfig(targetPath);
  } catch (error) {
    if (!explicitPath && isEnoent(error)) {
      return { beforeCount: 0, afterCount: 0 };
    }
    throw error;
  }

  const counts = registerShellHooks(registry, config, workspaceRoot);
  return {
    loadedPath: targetPath,
    beforeCount: counts.beforeCount,
    afterCount: counts.afterCount,
  };
}
