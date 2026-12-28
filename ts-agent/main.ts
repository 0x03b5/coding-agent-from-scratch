import { access, mkdir, mkdtemp, realpath, rm, stat, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createInterface as createLineInterface } from 'node:readline';
import { createInterface, type Interface } from 'node:readline/promises';
import { PassThrough } from 'node:stream';
import { pathToFileURL } from 'node:url';
import { AcpServer } from './acp.ts';
import {
  Agent,
  createJsonlAuditLogger,
  type ApprovalDecision,
  type ApprovalRequest,
  type Approver,
  type Complete,
  type Emit,
  type Protocol,
  type SessionUsage,
} from './agent.ts';
import {
  client,
  DEFAULT_MAX_RETRIES,
  DEFAULT_TIMEOUT_MS,
  protocols,
  resolveClientConfig,
} from './client.ts';
import {
  DEFAULT_MAX_CONTEXT_TOKENS,
  type CompactionResult,
  type ContextStats,
} from './context.ts';
import { formatAgentEvent, type AgentEvent } from './events.ts';
import { loadWorkspaceShellHooks } from './hooks.ts';
import {
  loadWorkspaceMcpConfig,
  McpManager,
  type McpRegisteredToolInfo,
  type McpServerSummary,
} from './mcp.ts';
import {
  createConsoleTracerPlugin,
  createSafetyGuardPlugin,
  createSecretRedactorPlugin,
  PluginManager,
  type LoadedPluginInfo,
} from './plugins.ts';
import { SessionStore, validateSessionId } from './session.ts';
import {
  createSubAgentPlugin,
  DEFAULT_MAX_CONCURRENCY,
  MAX_CONCURRENCY_LIMIT,
  SubAgentRunner,
  TaskScheduler,
  type SubAgentCompleteFactory,
  type TaskRecord,
} from './subagent.ts';

export type CliOptions = {
  help: boolean;
  acp: boolean;
  stream: boolean;
  local: boolean;
  interactive: boolean;
  autoApprove: boolean;
  resume: boolean;
  traceEvents: boolean;
  noDefaultPlugins: boolean;
  hooksPath?: string;
  mcpConfigPath?: string;
  maxConcurrency: number;
  baseURL?: string;
  model?: string;
  sessionId?: string;
  sessionDir?: string;
  maxContextTokens: number;
  workspace: string;
  timeoutMs: number;
  maxRetries: number;
  auditLogPath?: string;
  words: string[];
};

export const HELP_TEXT =
  'node main.ts [--acp] [--local chat|responses|anthropic] [--base-url <url>] [--model <model>] ' +
  '[--workspace <dir>] [--session <id>] [--session-dir <dir>] [--resume] ' +
  '[--max-context-tokens <n>] [--hooks <file>] [--mcp-config <file>] [--max-concurrency <n>] ' +
  '[--trace-events] [--no-default-plugins] [--auto-approve] [--timeout <seconds>] ' +
  '[--max-retries <n>] [--audit-log <file>] [--no-stream] [--interactive] [问题]';

// 类型守卫（Type Guard）：校验通过后，TypeScript 会自动把 value 缩窄为 Protocol。
function isProtocol(value: string): value is Protocol {
  return (protocols as readonly string[]).includes(value);
}

function formatError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function riskBadge(risk: ApprovalRequest['risk']): string {
  return risk === 'exec' ? '[EXEC]' : '[WRITE]';
}

function formatUsage(sessionId: string, usage: SessionUsage, stats: ContextStats): string {
  return (
    `会话: ${sessionId} | ` +
    `请求次数: ${usage.requests} | ` +
    `输入 Token: ${usage.inputTokens} | ` +
    `输出 Token: ${usage.outputTokens} | ` +
    `总计 Token: ${usage.totalTokens} | ` +
    `累计耗时: ${usage.totalLatencyMs}ms | ` +
    `上下文估算: ~${stats.estimatedTokens} / ${stats.maxContextTokens} (${stats.utilizationPercent}%) | ` +
    `压缩次数: ${stats.compactions}`
  );
}

function formatCompaction(result: CompactionResult): string {
  if (!result.compacted) {
    return `当前历史无需压缩（消息数: ${result.beforeMessages}，估算 Token: ~${result.beforeTokens}）。`;
  }
  const modeLabel = result.mode === 'llm' ? 'LLM 摘要' : '确定性兜底摘要';
  return (
    `已压缩上下文（${modeLabel}）：` +
    `消息 ${result.beforeMessages} -> ${result.afterMessages}，` +
    `估算 Token ~${result.beforeTokens} -> ~${result.afterTokens}，` +
    `合并 ${result.summarizedTurns} 轮，保留最近 ${result.keptTurns} 轮。`
  );
}

function formatPluginLines(
  plugins: readonly LoadedPluginInfo[],
  shellHooks?: { loadedPath?: string; beforeCount: number; afterCount: number },
): string[] {
  const lines: string[] = [];
  if (plugins.length === 0) {
    lines.push('暂无已加载插件。');
  } else {
    for (const plugin of plugins) {
      const toolsText = plugin.tools.length > 0 ? plugin.tools.join(', ') : '无';
      lines.push(
        `- ${plugin.name}: ${plugin.description} ` +
        `[工具: ${toolsText} | beforeHooks: ${plugin.beforeHooks} | afterHooks: ${plugin.afterHooks} | listeners: ${plugin.eventListeners}]`,
      );
    }
  }
  if (shellHooks?.loadedPath) {
    lines.push(
      `- 外部 Shell Hooks (${shellHooks.loadedPath}): before_tool=${shellHooks.beforeCount}, after_tool=${shellHooks.afterCount}`,
    );
  }
  return lines;
}

function formatEventLines(events: readonly AgentEvent[]): string[] {
  if (events.length === 0) {
    return ['暂无生命周期事件记录。'];
  }
  return events.map((event) => `${event.timestamp} ${formatAgentEvent(event)}`);
}

function formatMcpLines(
  servers: readonly McpServerSummary[],
  tools: readonly McpRegisteredToolInfo[],
  loadedPath?: string,
): string[] {
  const lines: string[] = [];
  if (loadedPath) {
    lines.push(`MCP 配置: ${loadedPath}`);
  }
  if (servers.length === 0) {
    lines.push('暂无已连接的 MCP 服务器。');
    return lines;
  }
  lines.push(`已连接 MCP 服务器（${servers.length} 台）：`);
  for (const server of servers) {
    const status = server.connected ? 'connected' : 'disconnected';
    const info = server.serverName
      ? ` (${server.serverName}${server.serverVersion ? '@' + server.serverVersion : ''})`
      : '';
    lines.push(
      `- ${server.name}${info} [${status}] 命令: ${server.command} | 工具数: ${server.toolCount}`,
    );
  }
  if (tools.length > 0) {
    lines.push(`已发现 MCP 工具（${tools.length} 个）：`);
    for (const tool of tools) {
      const desc = tool.description ? ` - ${tool.description}` : '';
      lines.push(`  - ${tool.namespacedName} [risk=${tool.risk}]${desc}`);
    }
  }
  return lines;
}

function formatTaskLines(records: readonly TaskRecord[]): string[] {
  if (records.length === 0) {
    return ['暂无 SubAgent 任务运行记录。'];
  }
  return records.map((record) => {
    const mode = record.allowWrite ? 'write' : 'read-only';
    const preview = record.task.replace(/\s+/g, ' ').slice(0, 48);
    const err = record.error ? ` | error="${record.error}"` : '';
    return (
      `- ${record.taskId} [${record.status}] role=${record.role} mode=${mode} ` +
      `duration=${record.durationMs}ms tokens=${record.totalTokens} task="${preview}"${err}`
    );
  });
}

function parseMaxConcurrency(raw: string): number {
  const value = Number(raw);
  if (!Number.isInteger(value) || value < 1 || value > MAX_CONCURRENCY_LIMIT) {
    throw new Error(`--max-concurrency 必须是 1 到 ${MAX_CONCURRENCY_LIMIT} 之间的整数`);
  }
  return value;
}

function parsePositiveSeconds(raw: string): number {
  const value = Number(raw);
  if (!Number.isFinite(value) || value <= 0) {
    throw new Error('--timeout 必须是大于 0 的秒数');
  }
  return Math.round(value * 1000);
}

function parseNonNegativeInt(raw: string, flagName: string): number {
  const value = Number(raw);
  if (!Number.isInteger(value) || value < 0) {
    throw new Error(`${flagName} 必须是非负整数`);
  }
  return value;
}

function parsePositiveInt(raw: string, flagName: string): number {
  const value = Number(raw);
  if (!Number.isInteger(value) || value <= 0) {
    throw new Error(`${flagName} 必须是大于 0 的整数`);
  }
  return value;
}

async function fileExists(filePath: string): Promise<boolean> {
  try {
    await access(filePath);
    return true;
  } catch {
    return false;
  }
}

/**
 * 纯 CLI 参数解析函数，便于单元测试覆盖全部命令行选项。
 */
export function parseCliArgs(args: readonly string[]): CliOptions {
  if (args.includes('--help') || args.includes('-h')) {
    return {
      help: true,
      acp: false,
      stream: true,
      local: false,
      interactive: false,
      autoApprove: false,
      resume: false,
      traceEvents: false,
      noDefaultPlugins: false,
      maxConcurrency: DEFAULT_MAX_CONCURRENCY,
      maxContextTokens: DEFAULT_MAX_CONTEXT_TOKENS,
      workspace: '.',
      timeoutMs: DEFAULT_TIMEOUT_MS,
      maxRetries: DEFAULT_MAX_RETRIES,
      words: [],
    };
  }

  let acp = false;
  let stream = true;
  let local = false;
  let interactive = false;
  let autoApprove = false;
  let resume = false;
  let traceEvents = false;
  let noDefaultPlugins = false;
  let hooksPath: string | undefined;
  let mcpConfigPath: string | undefined;
  let maxConcurrency = DEFAULT_MAX_CONCURRENCY;
  let baseURL: string | undefined;
  let model: string | undefined;
  let sessionId: string | undefined;
  let sessionDir: string | undefined;
  let maxContextTokens = DEFAULT_MAX_CONTEXT_TOKENS;
  let workspace = '.';
  let timeoutMs = DEFAULT_TIMEOUT_MS;
  let maxRetries = DEFAULT_MAX_RETRIES;
  let auditLogPath: string | undefined;
  const words: string[] = [];

  for (let i = 0; i < args.length; i++) {
    const arg = args[i];
    if (arg === undefined) {
      continue;
    }
    if (arg === '--acp') {
      acp = true;
    } else if (arg === '--no-stream') {
      stream = false;
    } else if (arg === '--local') {
      local = true;
    } else if (arg === '--interactive') {
      interactive = true;
    } else if (arg === '--auto-approve') {
      autoApprove = true;
    } else if (arg === '--resume') {
      resume = true;
    } else if (arg === '--trace-events') {
      traceEvents = true;
    } else if (arg === '--no-default-plugins') {
      noDefaultPlugins = true;
    } else if (arg === '--hooks') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--hooks 需要提供配置文件路径');
      }
      hooksPath = next;
      i++;
    } else if (arg.startsWith('--hooks=')) {
      const value = arg.slice('--hooks='.length).trim();
      if (!value) {
        throw new Error('--hooks 需要提供配置文件路径');
      }
      hooksPath = value;
    } else if (arg === '--mcp-config') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--mcp-config 需要提供配置文件路径');
      }
      mcpConfigPath = next;
      i++;
    } else if (arg.startsWith('--mcp-config=')) {
      const value = arg.slice('--mcp-config='.length).trim();
      if (!value) {
        throw new Error('--mcp-config 需要提供配置文件路径');
      }
      mcpConfigPath = value;
    } else if (arg === '--max-concurrency') {
      const next = args[i + 1];
      if (!next) {
        throw new Error(`--max-concurrency 需要提供 1 到 ${MAX_CONCURRENCY_LIMIT} 之间的整数`);
      }
      maxConcurrency = parseMaxConcurrency(next);
      i++;
    } else if (arg.startsWith('--max-concurrency=')) {
      maxConcurrency = parseMaxConcurrency(arg.slice('--max-concurrency='.length));
    } else if (arg === '--session') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--session 需要提供会话 ID');
      }
      sessionId = validateSessionId(next);
      i++;
    } else if (arg.startsWith('--session=')) {
      const value = arg.slice('--session='.length).trim();
      if (!value) {
        throw new Error('--session 需要提供会话 ID');
      }
      sessionId = validateSessionId(value);
    } else if (arg === '--session-dir') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--session-dir 需要提供目录路径');
      }
      sessionDir = next;
      i++;
    } else if (arg.startsWith('--session-dir=')) {
      const value = arg.slice('--session-dir='.length).trim();
      if (!value) {
        throw new Error('--session-dir 需要提供目录路径');
      }
      sessionDir = value;
    } else if (arg === '--max-context-tokens') {
      const next = args[i + 1];
      if (!next) {
        throw new Error('--max-context-tokens 需要提供正整数');
      }
      maxContextTokens = parsePositiveInt(next, '--max-context-tokens');
      i++;
    } else if (arg.startsWith('--max-context-tokens=')) {
      maxContextTokens = parsePositiveInt(
        arg.slice('--max-context-tokens='.length),
        '--max-context-tokens',
      );
    } else if (arg === '--base-url') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--base-url 需要提供端点地址');
      }
      baseURL = next;
      i++;
    } else if (arg.startsWith('--base-url=')) {
      const value = arg.slice('--base-url='.length).trim();
      if (!value) {
        throw new Error('--base-url 需要提供端点地址');
      }
      baseURL = value;
    } else if (arg === '--model') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--model 需要提供模型名称');
      }
      model = next;
      i++;
    } else if (arg.startsWith('--model=')) {
      const value = arg.slice('--model='.length).trim();
      if (!value) {
        throw new Error('--model 需要提供模型名称');
      }
      model = value;
    } else if (arg === '--workspace') {
      const next = args[i + 1];
      if (!next || next.startsWith('--')) {
        throw new Error('--workspace 需要提供目录路径');
      }
      workspace = next;
      i++;
    } else if (arg.startsWith('--workspace=')) {
      const value = arg.slice('--workspace='.length);
      if (!value) {
        throw new Error('--workspace 需要提供目录路径');
      }
      workspace = value;
    } else if (arg === '--timeout') {
      const next = args[i + 1];
      if (!next) {
        throw new Error('--timeout 需要提供秒数');
      }
      timeoutMs = parsePositiveSeconds(next);
      i++;
    } else if (arg.startsWith('--timeout=')) {
      timeoutMs = parsePositiveSeconds(arg.slice('--timeout='.length));
    } else if (arg === '--max-retries') {
      const next = args[i + 1];
      if (!next) {
        throw new Error('--max-retries 需要提供重试次数');
      }
      maxRetries = parseNonNegativeInt(next, '--max-retries');
      i++;
    } else if (arg.startsWith('--max-retries=')) {
      maxRetries = parseNonNegativeInt(arg.slice('--max-retries='.length), '--max-retries');
    } else if (arg === '--audit-log') {
      const next = args[i + 1];
      if (!next || next.startsWith('--')) {
        throw new Error('--audit-log 需要提供文件路径');
      }
      auditLogPath = next;
      i++;
    } else if (arg.startsWith('--audit-log=')) {
      const value = arg.slice('--audit-log='.length);
      if (!value) {
        throw new Error('--audit-log 需要提供文件路径');
      }
      auditLogPath = value;
    } else {
      words.push(arg);
    }
  }

  return {
    help: false,
    acp,
    stream,
    local,
    interactive,
    autoApprove,
    resume,
    traceEvents,
    noDefaultPlugins,
    hooksPath,
    mcpConfigPath,
    maxConcurrency,
    baseURL,
    model,
    sessionId,
    sessionDir,
    maxContextTokens,
    workspace,
    timeoutMs,
    maxRetries,
    auditLogPath,
    words,
  };
}

// 离线演示：演练 Stage 6 MCP（真实 Node.js stdio JSON-RPC 2.0 模拟服务器）+ 并发只读 SubAgent 调度，
// 同时保持 Stage 5 密钥脱敏、事件总线与 Stage 4 用量汇总。
async function runOfflineDemo(): Promise<void> {
  const demoDir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-demo-'));
  const agentMetaDir = path.join(demoDir, '.agent');
  const mockServerPath = path.join(agentMetaDir, 'mock-mcp-server.mjs');
  const mcpManager = new McpManager(demoDir);

  try {
    await mkdir(agentMetaDir, { recursive: true });
    await writeFile(
      path.join(demoDir, 'notes.txt'),
      'Stage 6 MCP + SubAgent offline demo\nAPI_TOKEN=sk-demo-1234567890abcdef\n',
      'utf8',
    );
    await writeFile(
      path.join(demoDir, 'app.ts'),
      'export function greet(name: string): string {\n  return `Hello, ${name}!`;\n}\n',
      'utf8',
    );

    const mockMcpScript = [
      "import readline from 'node:readline';",
      'const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });',
      'rl.on("line", (line) => {',
      '  const trimmed = line.trim();',
      '  if (!trimmed) return;',
      '  let msg;',
      '  try { msg = JSON.parse(trimmed); } catch { return; }',
      '  if (typeof msg.id !== "number") return;',
      '  const reply = (result) => {',
      '    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result }) + "\\n");',
      '  };',
      '  if (msg.method === "initialize") {',
      '    reply({',
      '      protocolVersion: "2024-11-05",',
      '      capabilities: { tools: {} },',
      '      serverInfo: { name: "demo-stdio-mcp", version: "0.6.0" },',
      '    });',
      '  } else if (msg.method === "tools/list") {',
      '    reply({',
      '      tools: [{',
      '        name: "word_count",',
      '        description: "统计文本词数与行数",',
      '        annotations: { readOnlyHint: true },',
      '        inputSchema: {',
      '          type: "object",',
      '          required: ["text"],',
      '          additionalProperties: false,',
      '          properties: { text: { type: "string", description: "待统计文本" } },',
      '        },',
      '      }],',
      '    });',
      '  } else if (msg.method === "tools/call" && msg.params?.name === "word_count") {',
      '    const text = String(msg.params?.arguments?.text ?? "");',
      '    const words = text.trim() ? text.trim().split(/\\s+/).length : 0;',
      '    const lines = text ? text.split(/\\r?\\n/).length : 0;',
      '    reply({ content: [{ type: "text", text: `words=${words}, lines=${lines}` }], isError: false });',
      '  } else {',
      '    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, error: { code: -32601, message: "Method not found" } }) + "\\n");',
      '  }',
      '});',
      '',
    ].join('\n');
    await writeFile(mockServerPath, mockMcpScript, 'utf8');

    const pluginManager = new PluginManager();
    pluginManager.register(createSafetyGuardPlugin());
    pluginManager.register(createSecretRedactorPlugin());

    // 启动临时 Node.js Mock MCP stdio 服务器并自动发现注册 mcp__demo__word_count
    await mcpManager.connectServer(
      'demo',
      { command: process.execPath, args: [mockServerPath], timeout_seconds: 10 },
      pluginManager,
    );

    const subAgentCompleteFactory: SubAgentCompleteFactory = (ctx) => {
      let childStep = 0;
      return async (history) => {
        childStep++;
        const firstQuestion = String(history[0]?.content ?? '');
        const targetFile = firstQuestion.includes('app.ts') ? 'app.ts' : 'notes.txt';
        if (childStep === 1) {
          return {
            text: '',
            calls: [{ id: `${ctx.taskId}-c1`, name: 'read_file', args: { path: targetFile } }],
            items: [{ role: 'assistant', content: `读取 ${targetFile}` }],
            usage: { inputTokens: 60, outputTokens: 18, totalTokens: 78 },
            durationMs: 12,
          };
        }
        const toolContent = String(history.at(-1)?.content ?? '');
        const summary =
          ctx.role === 'reviewer'
            ? `审查 ${targetFile} 完成：敏感 Token 已脱敏（包含 [REDACTED]=${toolContent.includes('[REDACTED]')}）。`
            : `调研 ${targetFile} 完成：导出 greet(name: string) 函数。`;
        return {
          text: summary,
          calls: [],
          items: [{ role: 'assistant', content: summary }],
          usage: { inputTokens: 75, outputTokens: 25, totalTokens: 100 },
          durationMs: 14,
        };
      };
    };

    const subAgentRunner = new SubAgentRunner({
      protocol: 'chat',
      completeFactory: subAgentCompleteFactory,
      workspaceRoot: demoDir,
      eventBus: pluginManager.getEventBus(),
      hookRegistry: pluginManager.getHookRegistry(),
      modelName: 'demo-offline',
    });
    const taskScheduler = new TaskScheduler(subAgentRunner, DEFAULT_MAX_CONCURRENCY);
    pluginManager.register(createSubAgentPlugin(taskScheduler, subAgentRunner));

    let parentStep = 0;
    const parentModel: Complete = async (history) => {
      parentStep++;
      const last = history.at(-1);
      if (parentStep === 1) {
        return {
          text: '',
          calls: [
            {
              id: 'p1',
              name: 'mcp__demo__word_count',
              args: { text: 'Stage 6 MCP stdio JSON-RPC demo' },
            },
            { id: 'p2', name: 'read_file', args: { path: 'notes.txt' } },
          ],
          items: [{ role: 'assistant', content: '调用 MCP word_count 并读取 notes.txt' }],
          usage: { inputTokens: 130, outputTokens: 32, totalTokens: 162 },
          durationMs: 16,
        };
      }
      if (parentStep === 2) {
        const redactedText = last?.role === 'tool' ? String(last.content) : '';
        if (redactedText.includes('sk-demo-')) {
          throw new Error('演示失败：notes.txt 中的密钥未被 secret-redactor 脱敏');
        }
        const mcpOutput = String(history.at(-2)?.content ?? '');
        const text = `第 1 轮完成：MCP 返回 ${mcpOutput}；notes.txt 密钥已脱敏为 [REDACTED]。`;
        return {
          text,
          calls: [],
          items: [{ role: 'assistant', content: text }],
          usage: { inputTokens: 160, outputTokens: 36, totalTokens: 196 },
          durationMs: 14,
        };
      }
      if (parentStep === 3) {
        return {
          text: '',
          calls: [
            {
              id: 'p3',
              name: 'run_parallel_tasks',
              args: {
                max_concurrency: 2,
                tasks: [
                  { id: 'research-app', role: 'research', task: '阅读 app.ts 并总结导出函数' },
                  { id: 'review-notes', role: 'reviewer', task: '审查 notes.txt 中的敏感信息处理' },
                ],
              },
            },
          ],
          items: [{ role: 'assistant', content: '并行派发 2 个只读子 Agent' }],
          usage: { inputTokens: 190, outputTokens: 42, totalTokens: 232 },
          durationMs: 15,
        };
      }
      const parallelReport = last?.role === 'tool' ? String(last.content) : '';
      const text = '第 2 轮完成：已汇总 2 个并发只读 SubAgent 结论。\n' + parallelReport;
      return {
        text,
        calls: [],
        items: [{ role: 'assistant', content: text }],
        usage: { inputTokens: 220, outputTokens: 45, totalTokens: 265 },
        durationMs: 13,
      };
    };

    console.log('Stage 6 离线演示（临时工作区：' + demoDir + '）');
    const agent = new Agent('chat', parentModel, {
      workspaceRoot: demoDir,
      sessionId: 'demo-stage6',
      modelName: 'demo-offline',
      pluginManager,
    });
    subAgentRunner.attachParent(agent);

    console.log('助手[第1轮]> ' + await agent.send('通过 MCP 统计词数并读取 notes.txt'));
    console.log('助手[第2轮]> ' + await agent.send('并发派发 2 个只读子 Agent 调研 app.ts 与审查 notes.txt'));

    console.log('\nMCP 状态（/mcp）>');
    for (const line of formatMcpLines(mcpManager.listServers(), mcpManager.listTools())) {
      console.log('  ' + line);
    }

    console.log('\nSubAgent 任务记录（/tasks）>');
    for (const line of formatTaskLines(taskScheduler.recentTasks())) {
      console.log('  ' + line);
    }

    console.log('\n已加载插件（/plugins）>');
    for (const line of formatPluginLines(pluginManager.listPlugins())) {
      console.log('  ' + line);
    }

    console.log(
      '\n用量统计（/usage，含子 Agent 汇总）> ' +
      formatUsage(agent.getSessionId(), agent.getUsage(), agent.getContextStats()),
    );

    const timeline = pluginManager.getEventBus().recentEvents();
    console.log(`\n事件时间线（/events，共 ${timeline.length} 条）>`);
    for (const event of timeline) {
      console.log('  ' + formatAgentEvent(event));
    }

    await runAcpLoopbackDemo(demoDir);
  } finally {
    await mcpManager.closeAll();
    await rm(demoDir, { recursive: true, force: true });
  }
}

// Stage 7 ACP 回环演示：基于内存 PassThrough 管道运行完整 AcpServer 协议流程
// （initialize -> session/new -> session/prompt + 流式分片 + 双向权限审批 -> session/list -> session/load -> session/close）。
async function runAcpLoopbackDemo(workspaceDir: string): Promise<void> {
  console.log('\nStage 7 ACP v1 回环演示（PassThrough stdio JSON-RPC 2.0）>');

  const clientToServer = new PassThrough();
  const serverToClient = new PassThrough();
  const stderrSink = new PassThrough();

  const server = new AcpServer({
    input: clientToServer,
    output: serverToClient,
    stderr: stderrSink,
    protocol: 'chat',
    defaultWorkspace: workspaceDir,
    sessionDir: path.join(workspaceDir, '.agent', 'acp-demo-sessions'),
    modelName: 'demo-acp-offline',
    createModel: () => {
      let step = 0;
      return async (history, emit) => {
        step++;
        if (step === 1) {
          emit?.('准备写入 ACP 演示文件...');
          return {
            text: '准备写入 ACP 演示文件...',
            calls: [
              {
                id: 'acp-call-1',
                name: 'write_file',
                args: { path: 'acp-demo.txt', content: 'Hello from Stage 7 ACP Server!\n' },
              },
            ],
            items: [{ role: 'assistant', content: '准备写入 ACP 演示文件...' }],
            usage: { inputTokens: 80, outputTokens: 20, totalTokens: 100 },
            durationMs: 10,
          };
        }
        const toolResult = String(history.at(-1)?.content ?? '');
        const finalText = `已完成写入：${toolResult}`;
        emit?.('已完成写入：');
        emit?.(toolResult);
        return {
          text: finalText,
          calls: [],
          items: [{ role: 'assistant', content: finalText }],
          usage: { inputTokens: 110, outputTokens: 24, totalTokens: 134 },
          durationMs: 12,
        };
      };
    },
  });

  const serverDone = server.start();

  const pendingClientResponses = new Map<
    number,
    { resolve: (msg: Record<string, unknown>) => void }
  >();
  let nextClientId = 0;
  const streamedChunks: string[] = [];
  const replayedChunks: string[] = [];
  let inLoadPhase = false;
  let permissionAsked = '';

  const rl = createLineInterface({ input: serverToClient, crlfDelay: Infinity });
  rl.on('line', (line) => {
    const trimmed = line.trim();
    if (!trimmed) {
      return;
    }
    const msg = JSON.parse(trimmed) as Record<string, unknown>;

    // 1. Agent -> Client 双向权限审批请求（session/request_permission）
    if (msg.method === 'session/request_permission' && typeof msg.id === 'number') {
      const params = msg.params as { toolCall?: { title?: string } };
      permissionAsked = params.toolCall?.title ?? 'unknown';
      clientToServer.write(
        JSON.stringify({
          jsonrpc: '2.0',
          id: msg.id,
          result: { outcome: { outcome: 'selected', optionId: 'allow_once' } },
        }) + '\n',
      );
      return;
    }

    // 2. Agent -> Client 流式通知（session/update）
    if (msg.method === 'session/update') {
      const params = msg.params as { update?: Record<string, unknown> };
      const update = params.update ?? {};
      const kind = String(update.sessionUpdate ?? '');
      if (kind === 'agent_message_chunk' || kind === 'user_message_chunk') {
        const content = update.content as { text?: string } | undefined;
        const text = content?.text ?? '';
        if (inLoadPhase) {
          replayedChunks.push(`${kind}: ${text}`);
        } else {
          streamedChunks.push(text);
        }
      } else if (kind === 'tool_call') {
        console.log(
          `  [update] tool_call id=${String(update.toolCallId)} kind=${String(update.kind)} title="${String(update.title)}"`,
        );
      } else if (kind === 'tool_call_update') {
        console.log(
          `  [update] tool_call_update id=${String(update.toolCallId)} status=${String(update.status)}`,
        );
      }
      return;
    }

    // 3. 普通 JSON-RPC 响应
    if (typeof msg.id === 'number') {
      const entry = pendingClientResponses.get(msg.id);
      if (entry) {
        pendingClientResponses.delete(msg.id);
        entry.resolve(msg);
      }
    }
  });

  const sendClientRequest = (
    method: string,
    params?: Record<string, unknown>,
  ): Promise<Record<string, unknown>> => {
    const id = ++nextClientId;
    return new Promise((resolve) => {
      pendingClientResponses.set(id, { resolve });
      clientToServer.write(
        JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n',
      );
    });
  };

  try {
    const initResp = await sendClientRequest('initialize', { protocolVersion: 1 });
    const initResult = initResp.result as {
      protocolVersion: number;
      agentInfo: { name: string; version: string };
    };
    console.log(
      `  [initialize] protocolVersion=${initResult.protocolVersion} agent=${initResult.agentInfo.name}@${initResult.agentInfo.version}`,
    );

    const newResp = await sendClientRequest('session/new', { cwd: workspaceDir });
    const sessionId = (newResp.result as { sessionId: string }).sessionId;
    console.log(`  [session/new] sessionId=${sessionId}`);

    const promptResp = await sendClientRequest('session/prompt', {
      sessionId,
      prompt: [{ type: 'text', text: '写入 acp-demo.txt 演示双向权限审批' }],
    });
    const stopReason = (promptResp.result as { stopReason: string }).stopReason;
    console.log(`  [permission] 客户端审批通过: "${permissionAsked}" -> allow_once`);
    console.log(`  [session/prompt] stopReason=${stopReason} 文本="${streamedChunks.join('')}"`);

    const listResp = await sendClientRequest('session/list', {});
    const listed = (listResp.result as { sessions: Array<{ sessionId: string; title: string }> })
      .sessions;
    console.log(
      `  [session/list] 共 ${listed.length} 个会话：${listed.map((s) => `${s.sessionId}("${s.title}")`).join(', ')}`,
    );

    inLoadPhase = true;
    const loadResp = await sendClientRequest('session/load', { sessionId });
    console.log(
      `  [session/load] sessionId=${(loadResp.result as { sessionId: string }).sessionId} 回放消息=${replayedChunks.length} 条`,
    );

    await sendClientRequest('session/close', { sessionId });
    console.log(`  [session/close] 已关闭会话 ${sessionId}`);
  } finally {
    clientToServer.end();
    await serverDone;
    rl.close();
  }
}

async function main(args: string[]): Promise<void> {
  if (args.length === 0) {
    await runOfflineDemo();
    return;
  }

  const opts = parseCliArgs(args);
  if (opts.help) {
    console.log(HELP_TEXT);
    return;
  }

  const workspaceRoot = await realpath(opts.workspace);
  const workspaceInfo = await stat(workspaceRoot);
  if (!workspaceInfo.isDirectory()) {
    throw new Error('工作区路径不是目录：' + opts.workspace);
  }

  const words = [...opts.words];
  const rawProtocol = opts.local
    ? (words.shift() ?? 'chat')
    : (process.env.AGENT_PROTOCOL ?? 'anthropic');
  if (!isProtocol(rawProtocol)) {
    throw new Error('协议应为 chat、responses 或 anthropic');
  }
  const protocol: Protocol = rawProtocol;

  const sessionDir = opts.sessionDir
    ? path.resolve(opts.sessionDir)
    : path.join(workspaceRoot, '.agent', 'sessions');
  const auditLogger = opts.auditLogPath ? createJsonlAuditLogger(opts.auditLogPath) : undefined;
  const resolvedClient = resolveClientConfig(protocol, {
    local: opts.local,
    timeoutMs: opts.timeoutMs,
    maxRetries: opts.maxRetries,
    baseURL: opts.baseURL,
    model: opts.model,
  });

  // ACP v1 stdio 服务端模式：严格保证 stdout 仅承载 JSON-RPC 2.0 协议帧，全部状态日志写入 stderr。
  if (opts.acp) {
    process.stderr.write(
      `[acp] ts-agent ACP v1 server 启动（protocol=${protocol}, model=${resolvedClient.model}, workspace=${workspaceRoot}）\n`,
    );
    const acpServer = new AcpServer({
      input: process.stdin,
      output: process.stdout,
      stderr: process.stderr,
      protocol,
      defaultWorkspace: workspaceRoot,
      sessionDir,
      modelName: resolvedClient.model,
      autoApprove: opts.autoApprove,
      noDefaultPlugins: opts.noDefaultPlugins,
      traceEvents: opts.traceEvents,
      hooksPath: opts.hooksPath,
      mcpConfigPath: opts.mcpConfigPath,
      maxConcurrency: opts.maxConcurrency,
      maxContextTokens: opts.maxContextTokens,
      auditLogger,
      createModel: (ctx) =>
        client(protocol, {
          local: opts.local,
          timeoutMs: opts.timeoutMs,
          maxRetries: opts.maxRetries,
          baseURL: opts.baseURL,
          model: opts.model,
          getTools: ctx.getTools,
        }),
      createSubAgentModel: (ctx) =>
        client(protocol, {
          local: opts.local,
          timeoutMs: opts.timeoutMs,
          maxRetries: opts.maxRetries,
          baseURL: opts.baseURL,
          model: opts.model,
          systemPrompt: ctx.systemPrompt,
          getTools: () => ctx.tools,
        }),
    });
    await acpServer.start();
    return;
  }

  // 初始化插件系统与外部声明式 Shell Hooks
  const pluginManager = new PluginManager();
  if (!opts.noDefaultPlugins) {
    pluginManager.register(createSafetyGuardPlugin());
    pluginManager.register(createSecretRedactorPlugin());
  }
  if (opts.traceEvents) {
    pluginManager.register(createConsoleTracerPlugin());
  }
  const shellHooks = await loadWorkspaceShellHooks(
    pluginManager.getHookRegistry(),
    workspaceRoot,
    opts.hooksPath,
  );

  // REPL 与审批提示共用同一个 readline 实例，避免 stdin 监听器冲突。
  let rl: Interface | undefined;
  let stdinClosed = false;
  const getReadline = (): Interface => {
    if (!rl) {
      rl = createInterface({ input: process.stdin, output: process.stdout });
      rl.once('close', () => {
        stdinClosed = true;
      });
    }
    return rl;
  };

  const approver: Approver = async (request): Promise<ApprovalDecision> => {
    if (opts.autoApprove) {
      return 'allow_session';
    }
    if (stdinClosed) {
      return 'deny';
    }
    const badge = riskBadge(request.risk);
    console.log(`\n[审批请求] ${badge} ${request.toolName}`);
    console.log(`摘要: ${request.summary}`);
    try {
      const answer = await getReadline().question(
        '[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ',
      );
      const choice = answer.trim().toLowerCase();
      if (choice === 'y' || choice === 'yes') {
        return 'allow_once';
      }
      if (choice === 'a' || choice === 'always') {
        return 'allow_session';
      }
      return 'deny';
    } catch {
      return 'deny';
    }
  };

  const sessionStore = new SessionStore(sessionDir);

  // 连接配置的 MCP 服务器（.agent/mcp.json 或 --mcp-config），确保退出时在 finally 中关闭全部子进程。
  const mcpLoaded = await loadWorkspaceMcpConfig(workspaceRoot, opts.mcpConfigPath);
  const mcpManager = new McpManager(workspaceRoot);

  try {
    if (mcpLoaded.config) {
      await mcpManager.connectAll(mcpLoaded.config, pluginManager);
    }

    // 注册 SubAgent 委派与并发任务调度器插件
    const subAgentRunner = new SubAgentRunner({
      protocol,
      completeFactory: (ctx) =>
        client(protocol, {
          local: opts.local,
          timeoutMs: opts.timeoutMs,
          maxRetries: opts.maxRetries,
          baseURL: opts.baseURL,
          model: opts.model,
          systemPrompt: ctx.systemPrompt,
          getTools: () => ctx.tools,
        }),
      workspaceRoot,
      eventBus: pluginManager.getEventBus(),
      hookRegistry: pluginManager.getHookRegistry(),
      approver,
      auditLogger,
      modelName: resolvedClient.model,
    });
    const taskScheduler = new TaskScheduler(subAgentRunner, opts.maxConcurrency);
    pluginManager.register(createSubAgentPlugin(taskScheduler, subAgentRunner));

    const agent = new Agent(
      protocol,
      client(protocol, {
        local: opts.local,
        timeoutMs: opts.timeoutMs,
        maxRetries: opts.maxRetries,
        baseURL: opts.baseURL,
        model: opts.model,
        getTools: () => pluginManager.getAllToolDefinitions(),
      }),
      {
        workspaceRoot,
        approver,
        auditLogger,
        sessionStore,
        sessionId: opts.sessionId,
        modelName: resolvedClient.model,
        maxContextTokens: opts.maxContextTokens,
        pluginManager,
      },
    );
    subAgentRunner.attachParent(agent);

    if (opts.resume) {
      if (opts.sessionId) {
        const loaded = await agent.loadSession(opts.sessionId);
        console.log(`已恢复会话：${loaded.sessionId}（${loaded.history.length} 条消息）`);
      } else {
        const latest = await agent.resumeLatest();
        if (latest) {
          console.log(`已恢复最新会话：${latest.sessionId}（${latest.history.length} 条消息）`);
        } else {
          console.log(`未找到历史会话，将创建新会话：${agent.getSessionId()}`);
        }
      }
    } else if (opts.sessionId && await fileExists(sessionStore.getFilePath(opts.sessionId))) {
      const loaded = await agent.loadSession(opts.sessionId);
      console.log(`已加载已有会话：${loaded.sessionId}（${loaded.history.length} 条消息）`);
    }

    async function ask(input: string): Promise<void> {
      process.stdout.write('助手> ');
      const onText: Emit | undefined = opts.stream
        ? (part) => { process.stdout.write(part); }
        : undefined;
      try {
        const text = await agent.send(input, onText);
        if (!opts.stream) {
          process.stdout.write(text);
        }
      } finally {
        console.log();
      }
    }

    if (words.length > 0) {
      await ask(words.join(' '));
      if (!opts.interactive) {
        return;
      }
    }

    console.log(
      `多轮对话（${protocol}，会话：${agent.getSessionId()}，工作区：${workspaceRoot}），` +
      '/usage 查看用量，/compact 压缩上下文，/plugins 查看插件，/events 查看事件，' +
      '/mcp 查看 MCP，/tasks 查看子任务，/save 保存，/load <id> 加载，/sessions 列出会话，/reset 清空，/exit 退出。',
    );
    const reader = getReadline();
    while (!stdinClosed) {
      let line: string;
      try {
        line = await reader.question('你> ');
      } catch {
        break;
      }
      const question = line.trim();
      if (question === '/exit') {
        break;
      }
      if (question === '/usage') {
        console.log(formatUsage(agent.getSessionId(), agent.getUsage(), agent.getContextStats()));
      } else if (question === '/mcp') {
        for (const item of formatMcpLines(
          mcpManager.listServers(),
          mcpManager.listTools(),
          mcpLoaded.loadedPath,
        )) {
          console.log(item);
        }
      } else if (question === '/tasks' || question.startsWith('/tasks ')) {
        const rawLimit = question.slice('/tasks'.length).trim();
        let limit: number | undefined;
        if (rawLimit) {
          const parsed = Number(rawLimit);
          if (!Number.isInteger(parsed) || parsed <= 0) {
            console.log('用法：/tasks [正整数条数]');
            continue;
          }
          limit = parsed;
        }
        for (const item of formatTaskLines(taskScheduler.recentTasks(limit))) {
          console.log(item);
        }
      } else if (question === '/plugins') {
        for (const item of formatPluginLines(pluginManager.listPlugins(), shellHooks)) {
          console.log(item);
        }
      } else if (question === '/events' || question.startsWith('/events ')) {
        const rawLimit = question.slice('/events'.length).trim();
        let limit: number | undefined;
        if (rawLimit) {
          const parsed = Number(rawLimit);
          if (!Number.isInteger(parsed) || parsed <= 0) {
            console.log('用法：/events [正整数条数]');
            continue;
          }
          limit = parsed;
        }
        for (const item of formatEventLines(agent.getEventBus().recentEvents(limit))) {
          console.log(item);
        }
      } else if (question === '/sessions') {
        const sessions = await sessionStore.list();
        if (sessions.length === 0) {
          console.log('暂无已保存会话。');
        } else {
          for (const item of sessions) {
            const current = item.sessionId === agent.getSessionId() ? '*' : ' ';
            console.log(
              `${current} ${item.sessionId} | 更新: ${item.updatedAt} | ` +
              `消息: ${item.messageCount} | Token: ${item.totalTokens} | 压缩: ${item.compactions}`,
            );
          }
        }
      } else if (question === '/save') {
        const savedPath = await agent.saveSession();
        console.log(`已保存会话 ${agent.getSessionId()} -> ${savedPath}`);
      } else if (question === '/load' || question.startsWith('/load ')) {
        const targetId = question.slice('/load'.length).trim();
        if (!targetId) {
          console.log('用法：/load <sessionId>');
        } else {
          try {
            const loaded = await agent.loadSession(targetId);
            console.log(
              `已加载会话 ${loaded.sessionId}（${loaded.history.length} 条消息，会话工具授权已清空）。`,
            );
          } catch (error) {
            console.error('加载会话失败：' + formatError(error));
          }
        }
      } else if (question === '/compact') {
        try {
          const result = await agent.compact();
          console.log(formatCompaction(result));
        } catch (error) {
          console.error('压缩上下文失败：' + formatError(error));
        }
      } else if (question === '/reset') {
        agent.reset();
        console.log('已清空上下文、会话授权、用量与压缩计数。');
      } else if (question) {
        try {
          await ask(question);
        } catch (error) {
          console.error('本轮未保存：' + formatError(error));
        }
      }
    }
  } finally {
    rl?.close();
    await mcpManager.closeAll();
  }
}

const isMainModule =
  process.argv[1] !== undefined &&
  import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;

if (isMainModule) {
  main(process.argv.slice(2)).catch((error: unknown) => {
    console.error(formatError(error));
    process.exitCode = 1;
  });
}
