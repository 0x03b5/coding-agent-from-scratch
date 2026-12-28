import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import { readFile, realpath } from 'node:fs/promises';
import path from 'node:path';
import type { Item } from './agent.ts';
import type { PluginManager } from './plugins.ts';
import type { ToolRisk } from './tools.ts';

// MCP（Model Context Protocol）stdio JSON-RPC 2.0 客户端与管理器。
// 相当于 Java 中基于 ProcessBuilder + BufferedReader/BufferedWriter 实现的外部工具进程客户端：
// 启动 MCP Server 子进程 -> initialize 握手 -> notifications/initialized -> tools/list 发现工具 -> tools/call 调用工具。

export const MCP_PROTOCOL_VERSION = '2024-11-05';
export const MCP_CLIENT_NAME = 'ts-agent';
export const MCP_CLIENT_VERSION = '0.6.0';
export const DEFAULT_MCP_TIMEOUT_SECONDS = 15;
export const MAX_MCP_TIMEOUT_SECONDS = 300;
const MAX_STDERR_TAIL_CHARS = 1024;
const CLOSE_GRACE_MS = 400;

export type McpServerConfig = {
  command: string;
  args?: string[];
  env?: Record<string, string>;
  timeout_seconds?: number;
};

export type McpConfigFile = {
  mcpServers: Record<string, McpServerConfig>;
};

export type McpToolInfo = {
  name: string;
  description: string;
  inputSchema: Item;
  readOnlyHint: boolean;
};

export type McpCallResult = {
  text: string;
  isError: boolean;
};

export type McpServerSummary = {
  name: string;
  command: string;
  args: string[];
  connected: boolean;
  toolCount: number;
  serverName?: string;
  serverVersion?: string;
};

export type McpRegisteredToolInfo = {
  serverName: string;
  originalName: string;
  namespacedName: string;
  description: string;
  risk: ToolRisk;
  readOnlyHint: boolean;
};

type PendingRequest = {
  method: string;
  resolve: (result: unknown) => void;
  reject: (error: Error) => void;
  timer: ReturnType<typeof setTimeout>;
};

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isEnoent(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'code' in error && error.code === 'ENOENT';
}

function normalizeInputSchema(raw: unknown): Item {
  if (!isPlainObject(raw)) {
    return { type: 'object', properties: {} };
  }
  const cloned = structuredClone(raw) as Item;
  if (typeof cloned.type !== 'string') {
    cloned.type = 'object';
  }
  if (cloned.type === 'object' && !isPlainObject(cloned.properties)) {
    cloned.properties = {};
  }
  return cloned;
}

/**
 * 读取并校验 MCP 配置文件（标准结构：{ "mcpServers": { "name": { command, args, env, timeout_seconds } } }）。
 */
export async function loadMcpConfig(filePath: string): Promise<McpConfigFile> {
  const raw = await readFile(filePath, 'utf8');
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    throw new Error(`解析 MCP 配置文件失败（${filePath}）：${detail}`);
  }
  if (!isPlainObject(parsed)) {
    throw new Error(`MCP 配置文件根节点必须是 JSON 对象：${filePath}`);
  }
  if (!isPlainObject(parsed.mcpServers)) {
    throw new Error(`MCP 配置文件缺少 mcpServers 对象：${filePath}`);
  }

  const servers: Record<string, McpServerConfig> = {};
  for (const [rawName, rawEntry] of Object.entries(parsed.mcpServers)) {
    const serverName = rawName.trim();
    if (!serverName) {
      throw new Error(`MCP 服务器名称不能为空：${filePath}`);
    }
    if (!isPlainObject(rawEntry)) {
      throw new Error(`MCP 服务器 ${serverName} 配置必须是对象`);
    }
    if (typeof rawEntry.command !== 'string' || rawEntry.command.trim().length === 0) {
      throw new Error(`MCP 服务器 ${serverName}.command 必须是非空字符串`);
    }

    let args: string[] | undefined;
    if (rawEntry.args !== undefined) {
      if (!Array.isArray(rawEntry.args) || !rawEntry.args.every((item) => typeof item === 'string')) {
        throw new Error(`MCP 服务器 ${serverName}.args 必须是字符串数组`);
      }
      args = [...rawEntry.args];
    }

    let env: Record<string, string> | undefined;
    if (rawEntry.env !== undefined) {
      if (!isPlainObject(rawEntry.env)) {
        throw new Error(`MCP 服务器 ${serverName}.env 必须是字符串键值对对象`);
      }
      const checkedEnv: Record<string, string> = {};
      for (const [key, val] of Object.entries(rawEntry.env)) {
        if (typeof val !== 'string') {
          throw new Error(`MCP 服务器 ${serverName}.env.${key} 必须是字符串`);
        }
        checkedEnv[key] = val;
      }
      env = checkedEnv;
    }

    let timeoutSeconds: number | undefined;
    if (rawEntry.timeout_seconds !== undefined) {
      if (
        typeof rawEntry.timeout_seconds !== 'number' ||
        !Number.isFinite(rawEntry.timeout_seconds) ||
        rawEntry.timeout_seconds <= 0 ||
        rawEntry.timeout_seconds > MAX_MCP_TIMEOUT_SECONDS
      ) {
        throw new Error(
          `MCP 服务器 ${serverName}.timeout_seconds 必须在 (0, ${MAX_MCP_TIMEOUT_SECONDS}] 范围内`,
        );
      }
      timeoutSeconds = rawEntry.timeout_seconds;
    }

    servers[serverName] = {
      command: rawEntry.command.trim(),
      args,
      env,
      timeout_seconds: timeoutSeconds,
    };
  }

  return { mcpServers: servers };
}

/**
 * 加载工作区默认 MCP 配置（<workspaceRoot>/.agent/mcp.json）或用户显式指定的 --mcp-config 文件。
 * 未传 explicitPath 且默认文件不存在时静默跳过；传了 explicitPath 时文件必须存在且合法。
 */
export async function loadWorkspaceMcpConfig(
  workspaceRoot: string,
  explicitPath?: string,
): Promise<{ loadedPath?: string; config?: McpConfigFile }> {
  const targetPath = explicitPath
    ? path.resolve(explicitPath)
    : path.join(path.resolve(workspaceRoot), '.agent', 'mcp.json');

  try {
    const config = await loadMcpConfig(targetPath);
    return { loadedPath: targetPath, config };
  } catch (error) {
    if (!explicitPath && isEnoent(error)) {
      return {};
    }
    throw error;
  }
}

/**
 * 单个 MCP Server 的 stdio JSON-RPC 2.0 客户端。
 * 每一行 stdout 解析为一条 JSON-RPC 消息，通过整型 id 关联异步请求 Promise。
 */
export class McpStdioClient {
  private readonly name: string;
  private readonly config: McpServerConfig;
  private readonly workspaceRoot: string;
  private readonly defaultTimeoutMs: number;
  private child?: ChildProcessWithoutNullStreams;
  private nextId = 0;
  private readonly pending = new Map<number, PendingRequest>();
  private stdoutBuffer = '';
  private stderrTail = '';
  private connected = false;
  private closed = false;
  private serverInfo?: { name?: string; version?: string };

  constructor(name: string, config: McpServerConfig, workspaceRoot = '.') {
    this.name = name;
    this.config = config;
    this.workspaceRoot = workspaceRoot;
    const timeoutSeconds = config.timeout_seconds ?? DEFAULT_MCP_TIMEOUT_SECONDS;
    this.defaultTimeoutMs = Math.round(timeoutSeconds * 1000);
  }

  isConnected(): boolean {
    return this.connected && !this.closed;
  }

  getServerInfo(): { name?: string; version?: string } | undefined {
    return this.serverInfo ? { ...this.serverInfo } : undefined;
  }

  private rejectAllPending(error: Error): void {
    const entries = [...this.pending.values()];
    this.pending.clear();
    for (const entry of entries) {
      clearTimeout(entry.timer);
      entry.reject(error);
    }
  }

  private handleStdoutData(chunk: Buffer): void {
    this.stdoutBuffer += chunk.toString('utf8');
    while (true) {
      const newlineIndex = this.stdoutBuffer.indexOf('\n');
      if (newlineIndex === -1) {
        break;
      }
      const line = this.stdoutBuffer.slice(0, newlineIndex).replace(/\r$/, '').trim();
      this.stdoutBuffer = this.stdoutBuffer.slice(newlineIndex + 1);
      if (!line) {
        continue;
      }
      this.handleMessageLine(line);
    }
  }

  private handleMessageLine(line: string): void {
    let parsed: unknown;
    try {
      parsed = JSON.parse(line);
    } catch {
      // 忽略子进程偶发打印到 stdout 的非 JSON 杂项日志，避免整条链路崩溃。
      return;
    }
    if (!isPlainObject(parsed)) {
      return;
    }
    // 忽略没有整数 id 的 JSON-RPC 通知（如 notifications/message 等）。
    if (typeof parsed.id !== 'number') {
      return;
    }
    const entry = this.pending.get(parsed.id);
    if (!entry) {
      return;
    }
    this.pending.delete(parsed.id);
    clearTimeout(entry.timer);

    if (isPlainObject(parsed.error)) {
      const code = parsed.error.code !== undefined ? String(parsed.error.code) : 'unknown';
      const msg = typeof parsed.error.message === 'string' ? parsed.error.message : '未知错误';
      entry.reject(new Error(`MCP 错误（${this.name}.${entry.method} [${code}]）：${msg}`));
      return;
    }
    entry.resolve(parsed.result);
  }

  private sendJson(message: Record<string, unknown>): void {
    const child = this.child;
    if (!child || this.closed || child.stdin.destroyed) {
      throw new Error(`MCP 服务器 ${this.name} 未连接或已关闭`);
    }
    child.stdin.write(JSON.stringify(message) + '\n', 'utf8');
  }

  private request(
    method: string,
    params?: Record<string, unknown>,
    timeoutMs = this.defaultTimeoutMs,
  ): Promise<unknown> {
    if (!this.child || this.closed) {
      return Promise.reject(new Error(`MCP 服务器 ${this.name} 未连接或已关闭`));
    }
    const id = ++this.nextId;
    const payload: Record<string, unknown> = {
      jsonrpc: '2.0',
      id,
      method,
    };
    if (params !== undefined) {
      payload.params = params;
    }

    return new Promise<unknown>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`MCP 请求超时（${this.name}.${method}，超过 ${timeoutMs}ms）`));
      }, timeoutMs);

      this.pending.set(id, { method, resolve, reject, timer });

      try {
        this.sendJson(payload);
      } catch (error) {
        this.pending.delete(id);
        clearTimeout(timer);
        reject(error instanceof Error ? error : new Error(String(error)));
      }
    });
  }

  private notify(method: string, params?: Record<string, unknown>): void {
    const payload: Record<string, unknown> = {
      jsonrpc: '2.0',
      method,
    };
    if (params !== undefined) {
      payload.params = params;
    }
    this.sendJson(payload);
  }

  /**
   * 启动子进程并完成 MCP 握手（initialize -> notifications/initialized）。
   */
  async connect(): Promise<void> {
    if (this.connected) {
      return;
    }
    this.closed = false;

    let cwd: string;
    try {
      cwd = await realpath(this.workspaceRoot);
    } catch {
      cwd = path.resolve(this.workspaceRoot);
    }

    const child = spawn(this.config.command, this.config.args ?? [], {
      cwd,
      env: { ...process.env, ...this.config.env },
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    this.child = child;

    child.stdin.on('error', () => {
      // 子进程提前关闭时忽略 stdin EPIPE，交由 close/error 事件统一拒绝 pending 请求。
    });

    child.stdout.on('data', (chunk: Buffer) => {
      this.handleStdoutData(chunk);
    });

    // 持续消费 stderr 避免管道缓冲区写满阻塞子进程，并保留末尾片段用于诊断。
    child.stderr.on('data', (chunk: Buffer) => {
      this.stderrTail += chunk.toString('utf8');
      if (this.stderrTail.length > MAX_STDERR_TAIL_CHARS) {
        this.stderrTail = this.stderrTail.slice(this.stderrTail.length - MAX_STDERR_TAIL_CHARS);
      }
    });

    child.on('error', (error) => {
      this.connected = false;
      this.closed = true;
      this.rejectAllPending(new Error(`启动 MCP 服务器 ${this.name} 失败：${error.message}`));
    });

    child.on('close', (code, signal) => {
      this.connected = false;
      this.closed = true;
      const reason = code !== null ? `退出码 ${code}` : `信号 ${signal ?? 'unknown'}`;
      const detail = this.stderrTail.trim() ? `；stderr: ${this.stderrTail.trim()}` : '';
      this.rejectAllPending(new Error(`MCP 服务器 ${this.name} 已退出（${reason}${detail}）`));
    });

    try {
      const initResult = await this.request('initialize', {
        protocolVersion: MCP_PROTOCOL_VERSION,
        capabilities: {},
        clientInfo: {
          name: MCP_CLIENT_NAME,
          version: MCP_CLIENT_VERSION,
        },
      });
      if (isPlainObject(initResult) && isPlainObject(initResult.serverInfo)) {
        this.serverInfo = {
          name: typeof initResult.serverInfo.name === 'string' ? initResult.serverInfo.name : undefined,
          version:
            typeof initResult.serverInfo.version === 'string'
              ? initResult.serverInfo.version
              : undefined,
        };
      }
      this.notify('notifications/initialized');
      this.connected = true;
    } catch (error) {
      await this.close();
      throw error;
    }
  }

  /**
   * 调用 tools/list 发现该 MCP 服务器暴露的全部工具（支持 cursor 分页）。
   */
  async listTools(): Promise<McpToolInfo[]> {
    const tools: McpToolInfo[] = [];
    let cursor: string | undefined;
    const maxPages = 20;

    for (let page = 0; page < maxPages; page++) {
      const params = cursor ? { cursor } : {};
      const result = await this.request('tools/list', params);
      if (!isPlainObject(result) || !Array.isArray(result.tools)) {
        throw new Error(`MCP 服务器 ${this.name} 返回的 tools/list 结果格式无效`);
      }

      for (const rawTool of result.tools) {
        if (!isPlainObject(rawTool) || typeof rawTool.name !== 'string' || !rawTool.name.trim()) {
          continue;
        }
        const annotations = isPlainObject(rawTool.annotations) ? rawTool.annotations : undefined;
        const readOnlyHint =
          annotations?.readOnlyHint === true || rawTool.readOnlyHint === true;
        tools.push({
          name: rawTool.name.trim(),
          description: typeof rawTool.description === 'string' ? rawTool.description : '',
          inputSchema: normalizeInputSchema(rawTool.inputSchema),
          readOnlyHint,
        });
      }

      if (typeof result.nextCursor === 'string' && result.nextCursor.length > 0) {
        cursor = result.nextCursor;
      } else {
        break;
      }
    }

    return tools;
  }

  /**
   * 调用 tools/call 执行远程 MCP 工具，解析 content 文本数组与 isError 标志。
   */
  async callTool(name: string, args: Item, timeoutMs?: number): Promise<McpCallResult> {
    const result = await this.request(
      'tools/call',
      { name, arguments: args },
      timeoutMs ?? this.defaultTimeoutMs,
    );
    if (!isPlainObject(result)) {
      return { text: String(result ?? ''), isError: false };
    }

    const isError = result.isError === true;
    const parts: string[] = [];
    if (Array.isArray(result.content)) {
      for (const entry of result.content) {
        if (isPlainObject(entry)) {
          if (entry.type === 'text' && typeof entry.text === 'string') {
            parts.push(entry.text);
          } else {
            parts.push(JSON.stringify(entry));
          }
        } else if (entry !== undefined) {
          parts.push(String(entry));
        }
      }
    }
    const text = parts.length > 0 ? parts.join('\n') : '';
    return { text, isError };
  }

  /**
   * 优雅关闭 MCP 子进程：先关闭 stdin，若未及时退出则依次发送 SIGTERM / SIGKILL。
   */
  async close(): Promise<void> {
    const child = this.child;
    this.connected = false;
    this.closed = true;
    this.rejectAllPending(new Error(`MCP 客户端 ${this.name} 已关闭`));

    if (!child) {
      return;
    }
    this.child = undefined;

    if (child.exitCode !== null || child.signalCode !== null) {
      return;
    }

    await new Promise<void>((resolve) => {
      let settled = false;
      const done = (): void => {
        if (settled) {
          return;
        }
        settled = true;
        clearTimeout(termTimer);
        clearTimeout(killTimer);
        resolve();
      };

      child.once('close', done);

      try {
        child.stdin.end();
      } catch {
        // ignore
      }

      const termTimer = setTimeout(() => {
        try {
          child.kill('SIGTERM');
        } catch {
          // ignore
        }
      }, CLOSE_GRACE_MS);

      const killTimer = setTimeout(() => {
        try {
          child.kill('SIGKILL');
        } catch {
          // ignore
        }
        done();
      }, CLOSE_GRACE_MS * 2 + 200);
    });
  }
}

/**
 * 统一管理多台 MCP 服务器的连接、工具发现与向 PluginManager 的自动注册。
 * 注册后的工具名称统一为 `mcp__<serverName>__<toolName>`，自动接入 Hook、审批、脱敏、审计与三协议 SDK。
 */
export class McpManager {
  private readonly workspaceRoot: string;
  private readonly clients = new Map<string, McpStdioClient>();
  private readonly servers: McpServerSummary[] = [];
  private readonly tools: McpRegisteredToolInfo[] = [];

  constructor(workspaceRoot = '.') {
    this.workspaceRoot = workspaceRoot;
  }

  async connectServer(
    serverName: string,
    config: McpServerConfig,
    pluginManager: PluginManager,
  ): Promise<McpRegisteredToolInfo[]> {
    if (this.clients.has(serverName)) {
      throw new Error(`MCP 服务器已连接：${serverName}`);
    }

    const client = new McpStdioClient(serverName, config, this.workspaceRoot);
    await client.connect();

    let discovered: McpToolInfo[];
    try {
      discovered = await client.listTools();
    } catch (error) {
      await client.close();
      throw error;
    }

    const registeredForServer: McpRegisteredToolInfo[] = [];
    try {
      pluginManager.register({
        name: `mcp:${serverName}`,
        description: `MCP 服务器 ${serverName}（${config.command}）`,
        register(ctx) {
          for (const tool of discovered) {
            const namespacedName = `mcp__${serverName}__${tool.name}`;
            const risk: ToolRisk = tool.readOnlyHint ? 'read_only' : 'exec';
            const description = tool.description
              ? `[MCP:${serverName}] ${tool.description}`
              : `[MCP:${serverName}] ${tool.name}`;

            ctx.registerTool({
              definition: {
                name: namespacedName,
                description,
                risk,
                parameters: tool.inputSchema,
              },
              async execute(args) {
                const callResult = await client.callTool(tool.name, args);
                if (callResult.isError) {
                  throw new Error(callResult.text || `MCP 工具 ${namespacedName} 返回错误`);
                }
                return callResult.text;
              },
            });

            registeredForServer.push({
              serverName,
              originalName: tool.name,
              namespacedName,
              description: tool.description,
              risk,
              readOnlyHint: tool.readOnlyHint,
            });
          }
        },
      });
    } catch (error) {
      await client.close();
      throw error;
    }

    const info = client.getServerInfo();
    this.clients.set(serverName, client);
    this.servers.push({
      name: serverName,
      command: config.command,
      args: [...(config.args ?? [])],
      connected: client.isConnected(),
      toolCount: registeredForServer.length,
      serverName: info?.name,
      serverVersion: info?.version,
    });
    this.tools.push(...registeredForServer);
    return registeredForServer;
  }

  async connectAll(config: McpConfigFile, pluginManager: PluginManager): Promise<void> {
    for (const [serverName, serverConfig] of Object.entries(config.mcpServers)) {
      await this.connectServer(serverName, serverConfig, pluginManager);
    }
  }

  listServers(): McpServerSummary[] {
    return this.servers.map((summary) => {
      const client = this.clients.get(summary.name);
      return {
        ...summary,
        args: [...summary.args],
        connected: client ? client.isConnected() : false,
      };
    });
  }

  listTools(): McpRegisteredToolInfo[] {
    return this.tools.map((item) => ({ ...item }));
  }

  async closeAll(): Promise<void> {
    const allClients = [...this.clients.values()];
    this.clients.clear();
    await Promise.all(allClients.map((client) => client.close()));
  }
}
