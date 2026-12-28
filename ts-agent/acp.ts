import { realpath, stat } from 'node:fs/promises';
import path from 'node:path';
import { createInterface, type Interface as ReadlineInterface } from 'node:readline';
import type { Readable, Writable } from 'node:stream';
import {
  Agent,
  MaxStepsError,
  TurnCancelledError,
  type ApprovalDecision,
  type ApprovalRequest,
  type Approver,
  type AuditLogger,
  type Complete,
  type Item,
  type Protocol,
} from './agent.ts';
import type { AgentEvent } from './events.ts';
import { loadWorkspaceShellHooks } from './hooks.ts';
import {
  loadWorkspaceMcpConfig,
  McpManager,
  type McpServerConfig,
} from './mcp.ts';
import {
  createConsoleTracerPlugin,
  createSafetyGuardPlugin,
  createSecretRedactorPlugin,
  PluginManager,
} from './plugins.ts';
import {
  generateSessionId,
  SessionStore,
  validateSessionId,
  type SessionRecord,
} from './session.ts';
import {
  createSubAgentPlugin,
  DEFAULT_MAX_CONCURRENCY,
  SubAgentRunner,
  TaskScheduler,
  type SubAgentCompleteContext,
} from './subagent.ts';
import type { ToolDefinition } from './tools.ts';

// ACP（Agent Client Protocol）v1 标准 stdio JSON-RPC 2.0 服务端。
// 相当于 Java 中基于 BufferedReader/BufferedWriter + CompletableFuture 实现的双向 JSON-RPC 2.0 服务端：
// - 客户端 -> Agent：initialize、session/new、session/list、session/load、session/prompt、session/cancel、session/close
// - Agent -> 客户端：session/update（通知流）、session/request_permission（双向审批请求）
// 所有协议帧通过 output 单行 JSON + '\n' 输出；所有诊断日志严格写入 stderr，绝不污染协议通道。

export const ACP_PROTOCOL_VERSION = 1;
export const ACP_AGENT_INFO = {
  name: 'ts-agent',
  title: 'TypeScript Coding Agent',
  version: '0.7.0',
} as const;

export const DEFAULT_PERMISSION_TIMEOUT_MS = 60_000;

export const JSONRPC_PARSE_ERROR = -32700;
export const JSONRPC_INVALID_REQUEST = -32600;
export const JSONRPC_METHOD_NOT_FOUND = -32601;
export const JSONRPC_INVALID_PARAMS = -32602;
export const JSONRPC_INTERNAL_ERROR = -32603;

export type JsonRpcId = string | number;
export type AcpToolKind = 'read' | 'edit' | 'execute' | 'other';
export type AcpStopReason = 'end_turn' | 'cancelled' | 'max_turn_requests';

export type AcpModelFactoryContext = {
  sessionId: string;
  cwd: string;
  protocol: Protocol;
  pluginManager: PluginManager;
  getTools: () => readonly ToolDefinition[];
};

export type AcpModelFactory = (ctx: AcpModelFactoryContext) => Complete;

export type AcpSubAgentCompleteFactory = (
  ctx: SubAgentCompleteContext & { cwd: string; sessionId: string },
) => Complete;

export type AcpServerOptions = {
  input: Readable;
  output: Writable;
  stderr?: Writable;
  protocol?: Protocol;
  defaultWorkspace: string;
  sessionDir?: string;
  modelName?: string;
  autoApprove?: boolean;
  noDefaultPlugins?: boolean;
  traceEvents?: boolean;
  hooksPath?: string;
  mcpConfigPath?: string;
  maxConcurrency?: number;
  maxContextTokens?: number;
  maxSteps?: number;
  auditLogger?: AuditLogger;
  permissionTimeoutMs?: number;
  createModel: AcpModelFactory;
  createSubAgentModel?: AcpSubAgentCompleteFactory;
};

type PendingOutgoingRequest = {
  method: string;
  resolve: (result: unknown) => void;
  reject: (error: Error) => void;
  timer: ReturnType<typeof setTimeout>;
  cleanupAbort?: () => void;
};

type AcpSession = {
  sessionId: string;
  cwd: string;
  agent: Agent;
  pluginManager: PluginManager;
  mcpManager: McpManager;
  activeAbort?: AbortController;
  busy: boolean;
};

class JsonRpcError extends Error {
  readonly code: number;

  constructor(code: number, message: string) {
    super(message);
    this.name = 'JsonRpcError';
    this.code = code;
  }
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isValidRpcId(value: unknown): value is JsonRpcId {
  return typeof value === 'string' || (typeof value === 'number' && Number.isFinite(value));
}

function rpcIdKey(id: JsonRpcId): string {
  return `${typeof id}:${String(id)}`;
}

function formatError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

/**
 * 将工具名称与风险等级映射为 ACP 标准的 tool kind（read / edit / execute / other）。
 */
export function mapToolKind(toolName: string, risk?: unknown): AcpToolKind {
  if (
    toolName === 'read_file' ||
    toolName === 'list_files' ||
    toolName === 'runtime_version'
  ) {
    return 'read';
  }
  if (toolName === 'write_file' || toolName === 'edit_file') {
    return 'edit';
  }
  if (toolName === 'shell') {
    return 'execute';
  }
  if (toolName === 'delegate_task' || toolName === 'run_parallel_tasks') {
    return 'other';
  }
  if (risk === 'read_only') {
    return 'read';
  }
  if (risk === 'write') {
    return 'edit';
  }
  if (risk === 'exec') {
    return 'execute';
  }
  return 'other';
}

/**
 * 解析 ACP session/prompt 的 prompt 参数：
 * 支持标准内容块数组（text / resource / resource_link），也防御性地兼容纯字符串。
 */
export function extractPromptText(rawPrompt: unknown): string {
  if (typeof rawPrompt === 'string') {
    return rawPrompt.trim();
  }
  if (!Array.isArray(rawPrompt)) {
    throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'prompt 必须是内容块数组或字符串');
  }

  const parts: string[] = [];
  for (const block of rawPrompt) {
    if (typeof block === 'string') {
      if (block.trim()) {
        parts.push(block);
      }
      continue;
    }
    if (!isPlainObject(block)) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'prompt 内容块必须是对象');
    }

    const type = block.type;
    if (type === 'text') {
      if (typeof block.text !== 'string') {
        throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'text 内容块缺少字符串 text 字段');
      }
      if (block.text.length > 0) {
        parts.push(block.text);
      }
    } else if (type === 'resource') {
      const resource = block.resource;
      if (!isPlainObject(resource)) {
        throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'resource 内容块缺少 resource 对象');
      }
      const uri = typeof resource.uri === 'string' ? resource.uri.trim() : '';
      const text = typeof resource.text === 'string' ? resource.text : '';
      if (uri && text) {
        parts.push(`[Resource: ${uri}]\n${text}`);
      } else if (text) {
        parts.push(text);
      } else if (uri) {
        parts.push(`[Resource: ${uri}]`);
      }
    } else if (type === 'resource_link') {
      const uri = typeof block.uri === 'string' ? block.uri.trim() : '';
      const name = typeof block.name === 'string' ? block.name.trim() : '';
      if (uri || name) {
        parts.push(`[Resource Link: ${name || uri}${name && uri ? ` (${uri})` : ''}]`);
      }
    }
  }

  return parts.join('\n\n').trim();
}

/**
 * 解析 session/new 或 session/load 中客户端传入的可选 mcpServers 配置。
 * 兼容 ACP 数组格式 [{ name, command, args?, env? }] 与对象映射格式 { name: { command, args?, env? } }。
 */
function parseAcpMcpServers(raw: unknown): Record<string, McpServerConfig> {
  if (raw === undefined || raw === null) {
    return {};
  }

  const result: Record<string, McpServerConfig> = {};

  const parseEnv = (rawEnv: unknown, serverName: string): Record<string, string> | undefined => {
    if (rawEnv === undefined) {
      return undefined;
    }
    if (Array.isArray(rawEnv)) {
      const envMap: Record<string, string> = {};
      for (const item of rawEnv) {
        if (
          !isPlainObject(item) ||
          typeof item.name !== 'string' ||
          typeof item.value !== 'string'
        ) {
          throw new JsonRpcError(
            JSONRPC_INVALID_PARAMS,
            `mcpServers.${serverName}.env 数组元素必须包含字符串 name 和 value`,
          );
        }
        envMap[item.name] = item.value;
      }
      return envMap;
    }
    if (isPlainObject(rawEnv)) {
      const envMap: Record<string, string> = {};
      for (const [k, v] of Object.entries(rawEnv)) {
        if (typeof v !== 'string') {
          throw new JsonRpcError(
            JSONRPC_INVALID_PARAMS,
            `mcpServers.${serverName}.env.${k} 必须是字符串`,
          );
        }
        envMap[k] = v;
      }
      return envMap;
    }
    throw new JsonRpcError(JSONRPC_INVALID_PARAMS, `mcpServers.${serverName}.env 格式无效`);
  };

  const parseEntry = (serverName: string, entry: Record<string, unknown>): McpServerConfig => {
    if (typeof entry.command !== 'string' || entry.command.trim().length === 0) {
      throw new JsonRpcError(
        JSONRPC_INVALID_PARAMS,
        `mcpServers.${serverName}.command 必须是非空字符串`,
      );
    }
    let args: string[] | undefined;
    if (entry.args !== undefined) {
      if (!Array.isArray(entry.args) || !entry.args.every((v) => typeof v === 'string')) {
        throw new JsonRpcError(
          JSONRPC_INVALID_PARAMS,
          `mcpServers.${serverName}.args 必须是字符串数组`,
        );
      }
      args = [...entry.args];
    }
    const env = parseEnv(entry.env, serverName);
    const timeoutSeconds =
      typeof entry.timeout_seconds === 'number' && entry.timeout_seconds > 0
        ? entry.timeout_seconds
        : undefined;
    return {
      command: entry.command.trim(),
      args,
      env,
      timeout_seconds: timeoutSeconds,
    };
  };

  if (Array.isArray(raw)) {
    for (const item of raw) {
      if (!isPlainObject(item) || typeof item.name !== 'string' || !item.name.trim()) {
        throw new JsonRpcError(
          JSONRPC_INVALID_PARAMS,
          'mcpServers 数组元素必须包含非空字符串 name',
        );
      }
      // 跳过无 command 的非 stdio（如 http/sse）声明，仅连接本服务端支持的 stdio MCP。
      if (item.type !== undefined && item.type !== 'stdio') {
        continue;
      }
      const name = item.name.trim();
      result[name] = parseEntry(name, item);
    }
    return result;
  }

  if (isPlainObject(raw)) {
    for (const [rawName, entry] of Object.entries(raw)) {
      const name = rawName.trim();
      if (!name || !isPlainObject(entry)) {
        throw new JsonRpcError(JSONRPC_INVALID_PARAMS, `mcpServers.${rawName} 配置必须是对象`);
      }
      result[name] = parseEntry(name, entry);
    }
    return result;
  }

  throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'mcpServers 必须是数组或对象');
}

/**
 * 从会话历史中提取适合在 session/load 时回放的用户与助手文本消息（兼容 chat / responses / anthropic）。
 */
function extractReplayTurns(
  history: readonly Item[],
): Array<{ role: 'user' | 'assistant'; text: string }> {
  const turns: Array<{ role: 'user' | 'assistant'; text: string }> = [];

  for (const item of history) {
    // 1. 用户文本消息（排除 Anthropic 的 tool_result 数组消息）
    if (item.role === 'user' && typeof item.content === 'string') {
      const text = item.content;
      if (text.trim().length > 0) {
        turns.push({ role: 'user', text });
      }
      continue;
    }

    // 2. Chat 协议助手文本消息
    if (item.role === 'assistant' && typeof item.content === 'string') {
      if (item.content.trim().length > 0) {
        turns.push({ role: 'assistant', text: item.content });
      }
      continue;
    }

    // 3. Anthropic / Responses 协议的块数组助手消息
    if (
      (item.role === 'assistant' || item.type === 'message') &&
      Array.isArray(item.content)
    ) {
      const parts: string[] = [];
      for (const block of item.content) {
        if (!isPlainObject(block)) {
          continue;
        }
        if (block.type === 'text' && typeof block.text === 'string') {
          parts.push(block.text);
        } else if (block.type === 'output_text' && typeof block.text === 'string') {
          parts.push(block.text);
        } else if (block.type === 'refusal' && typeof block.refusal === 'string') {
          parts.push(block.refusal);
        }
      }
      const joined = parts.join('');
      if (joined.trim().length > 0) {
        turns.push({ role: 'assistant', text: joined });
      }
    }
  }

  return turns;
}

function deriveSessionTitle(history: readonly Item[]): string {
  for (const item of history) {
    if (item.role === 'user' && typeof item.content === 'string') {
      const normalized = item.content.replace(/\s+/g, ' ').trim();
      if (normalized.length > 0) {
        return normalized.length > 60 ? normalized.slice(0, 60) + '…' : normalized;
      }
    }
  }
  return 'New Session';
}

/**
 * 标准 ACP v1（Agent Client Protocol）stdio JSON-RPC 2.0 服务端。
 * 既可挂接真实 process.stdin/process.stdout 运行 `--acp` 模式，也可挂接 PassThrough 流做零依赖单测与离线演示。
 */
export class AcpServer {
  private readonly input: Readable;
  private readonly output: Writable;
  private readonly stderr: Writable;
  private readonly protocol: Protocol;
  private readonly defaultWorkspace: string;
  private readonly sessionStore: SessionStore;
  private readonly modelName: string;
  private readonly autoApprove: boolean;
  private readonly noDefaultPlugins: boolean;
  private readonly traceEvents: boolean;
  private readonly hooksPath?: string;
  private readonly mcpConfigPath?: string;
  private readonly maxConcurrency: number;
  private readonly maxContextTokens?: number;
  private readonly maxSteps?: number;
  private readonly auditLogger?: AuditLogger;
  private readonly permissionTimeoutMs: number;
  private readonly createModel: AcpModelFactory;
  private readonly createSubAgentModel?: AcpSubAgentCompleteFactory;

  private readonly sessions = new Map<string, AcpSession>();
  private readonly pendingOutgoing = new Map<string, PendingOutgoingRequest>();
  private readonly inFlight = new Set<Promise<void>>();
  private controlQueue: Promise<void> = Promise.resolve();
  private readline?: ReadlineInterface;
  private nextOutgoingId = 0;
  private nextPermissionSeq = 0;
  private closed = false;

  constructor(options: AcpServerOptions) {
    this.input = options.input;
    this.output = options.output;
    this.stderr = options.stderr ?? process.stderr;
    this.protocol = options.protocol ?? 'chat';
    this.defaultWorkspace = path.resolve(options.defaultWorkspace);
    const sessionDir = options.sessionDir
      ? path.resolve(options.sessionDir)
      : path.join(this.defaultWorkspace, '.agent', 'sessions');
    this.sessionStore = new SessionStore(sessionDir);
    this.modelName = options.modelName ?? 'unknown';
    this.autoApprove = options.autoApprove ?? false;
    this.noDefaultPlugins = options.noDefaultPlugins ?? false;
    this.traceEvents = options.traceEvents ?? false;
    this.hooksPath = options.hooksPath;
    this.mcpConfigPath = options.mcpConfigPath;
    this.maxConcurrency = options.maxConcurrency ?? DEFAULT_MAX_CONCURRENCY;
    this.maxContextTokens = options.maxContextTokens;
    this.maxSteps = options.maxSteps;
    this.auditLogger = options.auditLogger;
    this.permissionTimeoutMs = options.permissionTimeoutMs ?? DEFAULT_PERMISSION_TIMEOUT_MS;
    this.createModel = options.createModel;
    this.createSubAgentModel = options.createSubAgentModel;
  }

  private logStderr(message: string): void {
    if (!this.stderr.destroyed && !this.stderr.writableEnded) {
      this.stderr.write(`[acp] ${message}\n`);
    }
  }

  private writeJson(payload: Record<string, unknown>): void {
    if (this.output.destroyed || this.output.writableEnded) {
      return;
    }
    this.output.write(JSON.stringify(payload) + '\n', 'utf8');
  }

  private sendResult(id: JsonRpcId, result: Record<string, unknown>): void {
    this.writeJson({ jsonrpc: '2.0', id, result });
  }

  private sendError(id: JsonRpcId | null, code: number, message: string): void {
    this.writeJson({ jsonrpc: '2.0', id, error: { code, message } });
  }

  private sendNotification(method: string, params: Record<string, unknown>): void {
    this.writeJson({ jsonrpc: '2.0', method, params });
  }

  private sendSessionUpdate(sessionId: string, update: Record<string, unknown>): void {
    this.sendNotification('session/update', { sessionId, update });
  }

  /**
   * Agent -> Client 双向请求（用于 session/request_permission）。
   * 返回的 Promise 同时受客户端响应、AbortSignal 取消信号与超时定时器三方竞态控制。
   */
  private sendOutgoingRequest(
    method: string,
    params: Record<string, unknown>,
    signal?: AbortSignal,
    timeoutMs = this.permissionTimeoutMs,
  ): Promise<unknown> {
    if (this.closed || this.output.destroyed || this.output.writableEnded) {
      return Promise.reject(new Error('ACP 输出流已关闭'));
    }
    if (signal?.aborted) {
      return Promise.reject(new TurnCancelledError());
    }

    const id = ++this.nextOutgoingId;
    const key = rpcIdKey(id);

    return new Promise<unknown>((resolve, reject) => {
      const cleanup = (entry: PendingOutgoingRequest): void => {
        clearTimeout(entry.timer);
        entry.cleanupAbort?.();
        this.pendingOutgoing.delete(key);
      };

      const entry: PendingOutgoingRequest = {
        method,
        resolve: (value) => {
          cleanup(entry);
          resolve(value);
        },
        reject: (error) => {
          cleanup(entry);
          reject(error);
        },
        timer: setTimeout(() => {
          entry.reject(new Error(`ACP 客户端请求超时（${method}，超过 ${timeoutMs}ms）`));
        }, timeoutMs),
      };

      if (signal) {
        const onAbort = (): void => {
          entry.reject(new TurnCancelledError());
        };
        signal.addEventListener('abort', onAbort, { once: true });
        entry.cleanupAbort = () => {
          signal.removeEventListener('abort', onAbort);
        };
      }

      this.pendingOutgoing.set(key, entry);
      try {
        this.writeJson({ jsonrpc: '2.0', id, method, params });
      } catch (error) {
        entry.reject(error instanceof Error ? error : new Error(String(error)));
      }
    });
  }

  private rejectAllPendingOutgoing(error: Error): void {
    const entries = [...this.pendingOutgoing.values()];
    for (const entry of entries) {
      entry.reject(error);
    }
    this.pendingOutgoing.clear();
  }

  /**
   * 启动非阻塞行读取循环，直到输入流 EOF 且所有在途请求与资源清理完毕。
   */
  async start(): Promise<void> {
    this.closed = false;
    const rl = createInterface({ input: this.input, crlfDelay: Infinity });
    this.readline = rl;

    await new Promise<void>((resolve) => {
      rl.on('line', (line) => {
        this.handleLine(line);
      });
      rl.once('close', () => {
        resolve();
      });
    });

    // 输入流已关闭：任何仍在等待客户端回包的出站请求都不可能再收到回复，立即失败关闭。
    this.rejectAllPendingOutgoing(new Error('ACP 输入流已关闭'));

    // 等待在途异步请求完成（例如输入结束前刚投递的 session/prompt 或 session/close）。
    if (this.inFlight.size > 0) {
      await Promise.allSettled([...this.inFlight]);
    }

    await this.close();
  }

  /**
   * 主动关闭服务端：中断仍在进行的回合、拒绝待决请求并关闭所有会话级 MCP 子进程。
   */
  async close(): Promise<void> {
    if (this.closed) {
      return;
    }
    this.closed = true;

    this.rejectAllPendingOutgoing(new Error('ACP 服务端已关闭'));

    if (this.readline) {
      this.readline.close();
      this.readline = undefined;
    }

    const activeSessions = [...this.sessions.values()];
    this.sessions.clear();
    for (const session of activeSessions) {
      session.activeAbort?.abort();
    }
    await Promise.allSettled(activeSessions.map((session) => session.mcpManager.closeAll()));
  }

  /**
   * 非阻塞行分发入口：
   * 1) 客户端发回的 Response（无 method）同步唤醒 pendingOutgoing（如 session/request_permission）；
   * 2) session/cancel 立即同步触发 AbortController.abort()；
   * 3) 其余请求（如 session/prompt）异步派发执行，绝不阻塞 readline 读取后续帧！
   */
  private handleLine(rawLine: string): void {
    const trimmed = rawLine.trim();
    if (!trimmed) {
      return;
    }

    let parsed: unknown;
    try {
      parsed = JSON.parse(trimmed);
    } catch {
      this.sendError(null, JSONRPC_PARSE_ERROR, 'Parse error');
      return;
    }

    if (!isPlainObject(parsed)) {
      this.sendError(null, JSONRPC_INVALID_REQUEST, 'Invalid Request');
      return;
    }

    // 情形 A：客户端对 Agent 出站请求（如 session/request_permission）的响应帧
    if (typeof parsed.method !== 'string') {
      if (isValidRpcId(parsed.id) && ('result' in parsed || 'error' in parsed)) {
        const key = rpcIdKey(parsed.id);
        const pending = this.pendingOutgoing.get(key);
        if (pending) {
          if (isPlainObject(parsed.error)) {
            const code = parsed.error.code !== undefined ? String(parsed.error.code) : 'unknown';
            const msg =
              typeof parsed.error.message === 'string' ? parsed.error.message : '客户端返回错误';
            pending.reject(new Error(`ACP 客户端错误 [${code}]: ${msg}`));
          } else {
            pending.resolve(parsed.result);
          }
        }
        return;
      }
      const errId = isValidRpcId(parsed.id) ? parsed.id : null;
      this.sendError(errId, JSONRPC_INVALID_REQUEST, 'Invalid Request');
      return;
    }

    // 情形 B：客户端 -> Agent 请求或通知
    const hasId = 'id' in parsed && parsed.id !== undefined && parsed.id !== null;
    if (hasId && !isValidRpcId(parsed.id)) {
      this.sendError(null, JSONRPC_INVALID_REQUEST, 'Invalid Request: id 必须是字符串或数字');
      return;
    }
    const id: JsonRpcId | undefined = hasId ? (parsed.id as JsonRpcId) : undefined;
    const method = parsed.method;
    const params = parsed.params;

    // session/cancel 优先同步触发中止，确保在途权限等待或模型循环第一时间感知取消。
    if (method === 'session/cancel') {
      this.handleCancelSync(id, params);
      return;
    }

    // session/prompt 等待前置控制命令（如刚刚发出的 session/new 或 session/load）完成后异步运行，
    // 绝不阻塞后续控制命令、权限回包或 session/cancel；
    // 其余生命周期方法按到达顺序串行执行，避免流水线发送 session/new + session/list 时出现竞态。
    let task: Promise<void>;
    if (method === 'session/prompt') {
      const waitBeforePrompt = this.controlQueue;
      task = waitBeforePrompt.then(() => this.dispatchMethod(id, method, params));
    } else {
      task = this.controlQueue.then(() => this.dispatchMethod(id, method, params));
      this.controlQueue = task.catch(() => {});
    }

    this.inFlight.add(task);
    void task.finally(() => {
      this.inFlight.delete(task);
    });
  }

  private handleCancelSync(id: JsonRpcId | undefined, rawParams: unknown): void {
    try {
      if (!isPlainObject(rawParams) || typeof rawParams.sessionId !== 'string' || !rawParams.sessionId.trim()) {
        if (id !== undefined) {
          this.sendError(id, JSONRPC_INVALID_PARAMS, 'session/cancel 缺少有效的 sessionId');
        }
        return;
      }
      const sessionId = rawParams.sessionId.trim();
      const session = this.sessions.get(sessionId);
      if (session?.activeAbort) {
        session.activeAbort.abort();
      }
      if (id !== undefined) {
        this.sendResult(id, {});
      }
    } catch (error) {
      if (id !== undefined) {
        this.sendError(id, JSONRPC_INTERNAL_ERROR, formatError(error));
      }
    }
  }

  private async dispatchMethod(
    id: JsonRpcId | undefined,
    method: string,
    rawParams: unknown,
  ): Promise<void> {
    try {
      let result: Record<string, unknown>;
      switch (method) {
        case 'initialize':
          result = this.handleInitialize(rawParams);
          break;
        case 'session/new':
          result = await this.handleSessionNew(rawParams);
          break;
        case 'session/list':
          result = await this.handleSessionList(rawParams);
          break;
        case 'session/load':
          result = await this.handleSessionLoad(rawParams);
          break;
        case 'session/prompt':
          result = await this.handleSessionPrompt(rawParams);
          break;
        case 'session/close':
          result = await this.handleSessionClose(rawParams);
          break;
        default:
          if (id !== undefined) {
            this.sendError(id, JSONRPC_METHOD_NOT_FOUND, `Method not found: ${method}`);
          }
          return;
      }

      if (id !== undefined) {
        this.sendResult(id, result);
      }
    } catch (error) {
      if (id === undefined) {
        this.logStderr(`通知 ${method} 处理失败：${formatError(error)}`);
        return;
      }
      if (error instanceof JsonRpcError) {
        this.sendError(id, error.code, error.message);
      } else {
        this.sendError(id, JSONRPC_INTERNAL_ERROR, formatError(error));
      }
    }
  }

  private handleInitialize(rawParams: unknown): Record<string, unknown> {
    if (rawParams !== undefined && !isPlainObject(rawParams)) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'initialize 参数必须是对象');
    }
    return {
      protocolVersion: ACP_PROTOCOL_VERSION,
      agentInfo: { ...ACP_AGENT_INFO },
      agentCapabilities: {
        loadSession: true,
        promptCapabilities: {
          embeddedContext: true,
          image: false,
          audio: false,
        },
        sessionCapabilities: {
          list: {},
        },
      },
      authMethods: [],
    };
  }

  private async resolveSessionCwd(rawCwd: unknown, fallbackCwd = this.defaultWorkspace): Promise<string> {
    const candidate =
      typeof rawCwd === 'string' && rawCwd.trim().length > 0
        ? rawCwd.trim()
        : fallbackCwd;
    if (rawCwd !== undefined && typeof rawCwd !== 'string') {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'cwd 必须是字符串路径');
    }
    try {
      const resolved = await realpath(candidate);
      const info = await stat(resolved);
      if (!info.isDirectory()) {
        throw new JsonRpcError(JSONRPC_INVALID_PARAMS, `cwd 不是有效目录：${candidate}`);
      }
      return resolved;
    } catch (error) {
      if (error instanceof JsonRpcError) {
        throw error;
      }
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, `cwd 目录不存在或无法访问：${candidate}`);
    }
  }

  private createSessionApprover(sessionId: string): Approver {
    if (this.autoApprove) {
      return () => 'allow_session';
    }
    return async (request: ApprovalRequest): Promise<ApprovalDecision> => {
      if (request.signal?.aborted) {
        return 'deny';
      }
      const toolCallId = request.callId ?? `perm-${++this.nextPermissionSeq}`;
      const kind = mapToolKind(request.toolName, request.risk);

      try {
        const response = await this.sendOutgoingRequest(
          'session/request_permission',
          {
            sessionId,
            toolCall: {
              toolCallId,
              title: request.summary,
              kind,
              rawInput: request.args,
            },
            options: [
              {
                optionId: 'allow_once',
                name: '允许本次 (Allow once)',
                kind: 'allow_once',
              },
              {
                optionId: 'allow_always',
                name: '本会话同类自动允许 (Always allow)',
                kind: 'allow_always',
              },
              {
                optionId: 'reject_once',
                name: '拒绝 (Reject)',
                kind: 'reject_once',
              },
            ],
          },
          request.signal,
          this.permissionTimeoutMs,
        );

        // 严格 fail-closed：只有显式 selected 且 optionId 为 allow_once / allow_always 时才放行。
        if (!isPlainObject(response) || !isPlainObject(response.outcome)) {
          return 'deny';
        }
        if (response.outcome.outcome !== 'selected') {
          return 'deny';
        }
        const optionId = response.outcome.optionId;
        if (optionId === 'allow_once') {
          return 'allow_once';
        }
        if (optionId === 'allow_always') {
          return 'allow_session';
        }
        return 'deny';
      } catch (error) {
        if (error instanceof TurnCancelledError) {
          throw error;
        }
        // 超时、断流或客户端返回异常均 fail-closed 拒绝执行。
        this.logStderr(`权限审批异常（按 fail-closed 拒绝）：${formatError(error)}`);
        return 'deny';
      }
    };
  }

  private async buildSession(
    sessionId: string,
    cwd: string,
    extraMcpServers: Record<string, McpServerConfig>,
  ): Promise<AcpSession> {
    const pluginManager = new PluginManager();
    if (!this.noDefaultPlugins) {
      pluginManager.register(createSafetyGuardPlugin());
      pluginManager.register(createSecretRedactorPlugin());
    }
    if (this.traceEvents) {
      pluginManager.register(
        createConsoleTracerPlugin((line) => {
          this.logStderr(line);
        }),
      );
    }

    await loadWorkspaceShellHooks(pluginManager.getHookRegistry(), cwd, this.hooksPath);

    const mcpManager = new McpManager(cwd);
    try {
      const workspaceMcp = await loadWorkspaceMcpConfig(cwd, this.mcpConfigPath);
      if (workspaceMcp.config) {
        await mcpManager.connectAll(workspaceMcp.config, pluginManager);
      }
      for (const [serverName, serverConfig] of Object.entries(extraMcpServers)) {
        await mcpManager.connectServer(serverName, serverConfig, pluginManager);
      }

      const approver = this.createSessionApprover(sessionId);

      let subAgentRunner: SubAgentRunner | undefined;
      if (this.createSubAgentModel) {
        const subFactory = this.createSubAgentModel;
        subAgentRunner = new SubAgentRunner({
          protocol: this.protocol,
          completeFactory: (ctx) => subFactory({ ...ctx, cwd, sessionId }),
          workspaceRoot: cwd,
          eventBus: pluginManager.getEventBus(),
          hookRegistry: pluginManager.getHookRegistry(),
          approver,
          auditLogger: this.auditLogger,
          modelName: this.modelName,
        });
        const scheduler = new TaskScheduler(subAgentRunner, this.maxConcurrency);
        pluginManager.register(createSubAgentPlugin(scheduler, subAgentRunner));
      }

      const complete = this.createModel({
        sessionId,
        cwd,
        protocol: this.protocol,
        pluginManager,
        getTools: () => pluginManager.getAllToolDefinitions(),
      });

      const agent = new Agent(this.protocol, complete, {
        workspaceRoot: cwd,
        approver,
        auditLogger: this.auditLogger,
        sessionStore: this.sessionStore,
        sessionId,
        modelName: this.modelName,
        maxContextTokens: this.maxContextTokens,
        maxSteps: this.maxSteps,
        pluginManager,
      });
      subAgentRunner?.attachParent(agent);

      return {
        sessionId,
        cwd,
        agent,
        pluginManager,
        mcpManager,
        busy: false,
      };
    } catch (error) {
      await mcpManager.closeAll();
      throw error;
    }
  }

  private async handleSessionNew(rawParams: unknown): Promise<Record<string, unknown>> {
    if (rawParams !== undefined && !isPlainObject(rawParams)) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'session/new 参数必须是对象');
    }
    const params = rawParams ?? {};
    const cwd = await this.resolveSessionCwd(params.cwd);
    const extraMcpServers = parseAcpMcpServers(params.mcpServers);
    const sessionId = generateSessionId();

    const session = await this.buildSession(sessionId, cwd, extraMcpServers);
    try {
      await session.agent.saveSession();
    } catch (error) {
      await session.mcpManager.closeAll();
      throw error;
    }
    this.sessions.set(sessionId, session);
    return { sessionId };
  }

  private async handleSessionList(rawParams: unknown): Promise<Record<string, unknown>> {
    if (rawParams !== undefined && !isPlainObject(rawParams)) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'session/list 参数必须是对象');
    }
    const params = rawParams ?? {};
    let filterCwd: string | undefined;
    if (params.cwd !== undefined) {
      if (typeof params.cwd !== 'string') {
        throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'session/list 的 cwd 参数必须是字符串');
      }
      if (params.cwd.trim().length > 0) {
        try {
          filterCwd = await realpath(params.cwd.trim());
        } catch {
          filterCwd = path.resolve(params.cwd.trim());
        }
      }
    }

    type ListedSession = {
      sessionId: string;
      cwd: string;
      title: string;
      updatedAt: string;
    };

    const byId = new Map<string, ListedSession>();
    const storedSummaries = await this.sessionStore.list();
    for (const summary of storedSummaries) {
      try {
        const record = await this.sessionStore.load(summary.sessionId);
        byId.set(record.sessionId, {
          sessionId: record.sessionId,
          cwd: record.cwd ?? this.defaultWorkspace,
          title: deriveSessionTitle(record.history),
          updatedAt: record.updatedAt,
        });
      } catch {
        // 忽略单个损坏记录，保证列表可用
      }
    }

    // 合并当前活跃会话（覆盖为内存中的最新 cwd / title / updatedAt）
    for (const active of this.sessions.values()) {
      const record = active.agent.toSessionRecord();
      const existing = byId.get(active.sessionId);
      byId.set(active.sessionId, {
        sessionId: active.sessionId,
        cwd: active.cwd,
        title: deriveSessionTitle(record.history),
        updatedAt: existing?.updatedAt ?? record.updatedAt,
      });
    }

    let sessions = [...byId.values()];
    if (filterCwd) {
      sessions = sessions.filter((item) => path.resolve(item.cwd) === path.resolve(filterCwd));
    }
    sessions.sort((a, b) => {
      const byTime = b.updatedAt.localeCompare(a.updatedAt);
      return byTime !== 0 ? byTime : b.sessionId.localeCompare(a.sessionId);
    });

    return { sessions };
  }

  private async handleSessionLoad(rawParams: unknown): Promise<Record<string, unknown>> {
    if (!isPlainObject(rawParams) || typeof rawParams.sessionId !== 'string') {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'session/load 缺少字符串 sessionId');
    }

    let sessionId: string;
    try {
      sessionId = validateSessionId(rawParams.sessionId.trim());
    } catch (error) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, formatError(error));
    }

    let record: SessionRecord;
    try {
      record = await this.sessionStore.load(sessionId);
    } catch (error) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, formatError(error));
    }

    const fallbackCwd = record.cwd ?? this.defaultWorkspace;
    const cwd = await this.resolveSessionCwd(rawParams.cwd, fallbackCwd);
    const extraMcpServers = parseAcpMcpServers(rawParams.mcpServers);

    const existing = this.sessions.get(sessionId);
    if (existing) {
      existing.activeAbort?.abort();
      this.sessions.delete(sessionId);
      await existing.mcpManager.closeAll();
    }

    const session = await this.buildSession(sessionId, cwd, extraMcpServers);
    try {
      session.agent.loadRecord(record);
    } catch (error) {
      await session.mcpManager.closeAll();
      throw error;
    }
    this.sessions.set(sessionId, session);

    // 按时间顺序向客户端回放历史用户/助手文本回合，让客户端恢复完整对话视图。
    const turns = extractReplayTurns(record.history);
    for (const turn of turns) {
      this.sendSessionUpdate(sessionId, {
        sessionUpdate: turn.role === 'user' ? 'user_message_chunk' : 'agent_message_chunk',
        content: {
          type: 'text',
          text: turn.text,
        },
      });
    }

    return { sessionId };
  }

  private async handleSessionPrompt(rawParams: unknown): Promise<Record<string, unknown>> {
    if (!isPlainObject(rawParams) || typeof rawParams.sessionId !== 'string') {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'session/prompt 缺少字符串 sessionId');
    }

    const sessionId = rawParams.sessionId.trim();
    const session = this.sessions.get(sessionId);
    if (!session) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, `未找到活跃会话：${sessionId}`);
    }
    if (session.busy) {
      throw new JsonRpcError(JSONRPC_INVALID_REQUEST, `会话 ${sessionId} 当前已有进行中的请求`);
    }

    const promptText = extractPromptText(rawParams.prompt);
    if (!promptText) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'prompt 内容不能为空');
    }

    const controller = new AbortController();
    session.activeAbort = controller;
    session.busy = true;

    let fallbackToolSeq = 0;
    let currentStepStreamed = false;
    const onEvent = (event: AgentEvent): void => {
      if (event.sessionId !== sessionId || controller.signal.aborted) {
        return;
      }
      if (event.type === 'llm_request') {
        currentStepStreamed = false;
        return;
      }
      if (event.type === 'tool_before') {
        const toolCallId =
          typeof event.data.callId === 'string' && event.data.callId.length > 0
            ? event.data.callId
            : `tool-${++fallbackToolSeq}`;
        const name = typeof event.data.toolName === 'string' ? event.data.toolName : 'unknown';
        const title =
          typeof event.data.summary === 'string' && event.data.summary.length > 0
            ? event.data.summary
            : name;
        const kind = mapToolKind(name, event.data.risk);
        const rawInput = isPlainObject(event.data.args) ? event.data.args : {};

        this.sendSessionUpdate(sessionId, {
          sessionUpdate: 'tool_call',
          toolCallId,
          title,
          name,
          kind,
          status: 'pending',
          rawInput,
        });
      } else if (event.type === 'tool_after') {
        const toolCallId =
          typeof event.data.callId === 'string' && event.data.callId.length > 0
            ? event.data.callId
            : `tool-${fallbackToolSeq}`;
        const failed = event.data.error === true;
        const outputPreview =
          typeof event.data.outputPreview === 'string'
            ? event.data.outputPreview
            : typeof event.data.reason === 'string'
              ? event.data.reason
              : '';

        this.sendSessionUpdate(sessionId, {
          sessionUpdate: 'tool_call_update',
          toolCallId,
          status: failed ? 'failed' : 'completed',
          content: [
            {
              type: 'content',
              content: {
                type: 'text',
                text: outputPreview,
              },
            },
          ],
        });
      }
    };

    const unsubscribe = session.agent.getEventBus().subscribe(onEvent);

    const emitDelta = (delta: string): void => {
      if (!delta || controller.signal.aborted) {
        return;
      }
      currentStepStreamed = true;
      this.sendSessionUpdate(sessionId, {
        sessionUpdate: 'agent_message_chunk',
        content: {
          type: 'text',
          text: delta,
        },
      });
    };

    try {
      const replyText = await session.agent.send(promptText, emitDelta, controller.signal);
      // 兼容非流式或单次返回的模型：若最后一步未通过 emitDelta 推过文本，则补发一条最终文本块。
      if (!currentStepStreamed && replyText.length > 0 && !controller.signal.aborted) {
        emitDelta(replyText);
      }
      const stopReason: AcpStopReason = 'end_turn';
      return { stopReason };
    } catch (error) {
      if (error instanceof TurnCancelledError || controller.signal.aborted) {
        const stopReason: AcpStopReason = 'cancelled';
        return { stopReason };
      }
      if (error instanceof MaxStepsError) {
        const stopReason: AcpStopReason = 'max_turn_requests';
        return { stopReason };
      }
      throw error;
    } finally {
      unsubscribe();
      session.activeAbort = undefined;
      session.busy = false;
    }
  }

  private async handleSessionClose(rawParams: unknown): Promise<Record<string, unknown>> {
    if (!isPlainObject(rawParams) || typeof rawParams.sessionId !== 'string' || !rawParams.sessionId.trim()) {
      throw new JsonRpcError(JSONRPC_INVALID_PARAMS, 'session/close 缺少字符串 sessionId');
    }
    const sessionId = rawParams.sessionId.trim();
    const session = this.sessions.get(sessionId);
    if (session) {
      session.activeAbort?.abort();
      this.sessions.delete(sessionId);
      await session.mcpManager.closeAll();
    }
    return {};
  }
}
