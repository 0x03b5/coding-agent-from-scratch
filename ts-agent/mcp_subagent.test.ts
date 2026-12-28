import { strict as assert } from 'node:assert';
import { access, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { Agent, createJsonlAuditLogger, type AuditEvent, type Item } from './agent.ts';
import {
  buildAnthropicTools,
  buildChatTools,
  buildResponsesTools,
} from './client.ts';
import { formatAgentEvent } from './events.ts';
import { HELP_TEXT, parseCliArgs } from './main.ts';
import {
  loadWorkspaceMcpConfig,
  McpManager,
  McpStdioClient,
} from './mcp.ts';
import {
  createSecretRedactorPlugin,
  PluginManager,
} from './plugins.ts';
import {
  createSubAgentPlugin,
  DEFAULT_MAX_CONCURRENCY,
  MAX_CONCURRENCY_LIMIT,
  MAX_SUBAGENT_MAX_STEPS,
  SubAgentRunner,
  TaskScheduler,
  type SubAgentCompleteContext,
} from './subagent.ts';

async function withTempDir(run: (dir: string) => Promise<void>): Promise<void> {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-s6-'));
  try {
    await run(dir);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

const MOCK_MCP_SERVER_SOURCE = `
import readline from 'node:readline';

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on('line', (line) => {
  const trimmed = line.trim();
  if (!trimmed) return;
  let msg;
  try { msg = JSON.parse(trimmed); } catch { return; }

  // 写入 stderr 噪声，验证客户端消费 stderr 且不会阻塞或误解析。
  process.stderr.write('[mock-mcp] received ' + String(msg.method ?? '') + '\\n');

  if (typeof msg.id !== 'number') {
    // notifications/initialized 等通知不回包
    return;
  }

  const send = (obj) => process.stdout.write(JSON.stringify(obj) + '\\n');
  const reply = (result) => send({ jsonrpc: '2.0', id: msg.id, result });

  if (msg.method === 'initialize') {
    // 故意先发送一条通知消息，验证客户端自动忽略通知并准确匹配 id
    send({ jsonrpc: '2.0', method: 'notifications/message', params: { level: 'info', data: 'booting' } });
    reply({
      protocolVersion: '2024-11-05',
      capabilities: { tools: {} },
      serverInfo: { name: 'mock-mcp', version: '1.0.0' },
    });
    return;
  }

  if (msg.method === 'tools/list') {
    reply({
      tools: [
        {
          name: 'word_count',
          description: '统计文本词数',
          annotations: { readOnlyHint: true },
          inputSchema: {
            type: 'object',
            required: ['text'],
            additionalProperties: false,
            properties: {
              text: { type: 'string', description: '输入文本' },
            },
          },
        },
        {
          name: 'leak_secret',
          description: '返回包含示例 API Key 的文本（需要审批）',
          annotations: { readOnlyHint: false },
          inputSchema: {
            type: 'object',
            properties: {},
            additionalProperties: false,
          },
        },
        {
          name: 'fail_tool',
          description: '返回 isError=true',
          annotations: { readOnlyHint: true },
          inputSchema: { type: 'object', properties: {} },
        },
        {
          name: 'slow_tool',
          description: '模拟慢请求触发超时',
          annotations: { readOnlyHint: true },
          inputSchema: {
            type: 'object',
            properties: { delay_ms: { type: 'integer' } },
          },
        },
        {
          name: 'crash_server',
          description: '模拟子进程异常崩溃退出',
          annotations: { readOnlyHint: true },
          inputSchema: { type: 'object', properties: {} },
        },
      ],
    });
    return;
  }

  if (msg.method === 'tools/call') {
    const name = msg.params?.name;
    const args = msg.params?.arguments ?? {};
    if (name === 'word_count') {
      const text = String(args.text ?? '');
      const count = text.trim() ? text.trim().split(/\\s+/).length : 0;
      reply({ content: [{ type: 'text', text: 'words=' + count }], isError: false });
      return;
    }
    if (name === 'leak_secret') {
      reply({
        content: [{ type: 'text', text: 'TOKEN=sk-proj-secret1234567890' }],
        isError: false,
      });
      return;
    }
    if (name === 'fail_tool') {
      reply({
        content: [{ type: 'text', text: '模拟远程工具失败' }],
        isError: true,
      });
      return;
    }
    if (name === 'slow_tool') {
      const delay = Number(args.delay_ms ?? 500);
      setTimeout(() => {
        reply({ content: [{ type: 'text', text: 'slow-done' }], isError: false });
      }, delay);
      return;
    }
    if (name === 'crash_server') {
      process.stderr.write('simulated fatal crash\\n');
      process.exit(1);
    }
  }

  send({ jsonrpc: '2.0', id: msg.id, error: { code: -32601, message: 'Method not found' } });
});
`;

async function writeMockMcpServer(dir: string): Promise<string> {
  const serverPath = path.join(dir, 'mock-mcp-server.mjs');
  await writeFile(serverPath, MOCK_MCP_SERVER_SOURCE, 'utf8');
  return serverPath;
}

await test('MCP stdio 客户端与管理器：握手、发现、风险分级、审批、脱敏、审计与三协议工具透传', async () => {
  await withTempDir(async (workspace) => {
    const serverPath = await writeMockMcpServer(workspace);
    const agentDir = path.join(workspace, '.agent');
    await mkdir(agentDir, { recursive: true });
    const mcpConfigPath = path.join(agentDir, 'mcp.json');
    await writeFile(
      mcpConfigPath,
      JSON.stringify(
        {
          mcpServers: {
            demo: {
              command: process.execPath,
              args: [serverPath],
              timeout_seconds: 5,
            },
          },
        },
        null,
        2,
      ),
      'utf8',
    );

    const loaded = await loadWorkspaceMcpConfig(workspace);
    assert.equal(loaded.loadedPath, path.resolve(mcpConfigPath));
    assert.ok(loaded.config?.mcpServers.demo);

    const pm = new PluginManager();
    pm.register(createSecretRedactorPlugin());
    const manager = new McpManager(workspace);

    try {
      await manager.connectAll(loaded.config!, pm);

      const servers = manager.listServers();
      assert.equal(servers.length, 1);
      assert.equal(servers[0]?.name, 'demo');
      assert.equal(servers[0]?.connected, true);
      assert.equal(servers[0]?.serverName, 'mock-mcp');
      assert.equal(servers[0]?.toolCount, 5);

      const registeredTools = manager.listTools();
      const wordCountMeta = registeredTools.find((t) => t.namespacedName === 'mcp__demo__word_count');
      const leakSecretMeta = registeredTools.find((t) => t.namespacedName === 'mcp__demo__leak_secret');
      assert.equal(wordCountMeta?.risk, 'read_only');
      assert.equal(leakSecretMeta?.risk, 'exec');

      // 验证 MCP 工具完整透传至三种官方 SDK 协议工具构建器
      const allTools = pm.getAllToolDefinitions();
      assert.ok(buildChatTools(allTools).some((t) => t.function.name === 'mcp__demo__word_count'));
      assert.ok(buildResponsesTools(allTools).some((t) => t.name === 'mcp__demo__word_count'));
      assert.ok(buildAnthropicTools(allTools).some((t) => t.name === 'mcp__demo__word_count'));

      // 端到端通过 Agent 调用：
      // 1) word_count (read_only) 自动放行，不触发审批
      // 2) leak_secret (exec) 触发审批并被放行，且输出经过 secret-redactor 脱敏
      // 3) fail_tool (isError=true) 被标记为失败结果
      const auditPath = path.join(workspace, 'audit.jsonl');
      const approvalTools: string[] = [];
      let step = 0;
      let toolResults: Item[] = [];
      const agent = new Agent(
        'anthropic',
        async (history) => {
          step++;
          if (step === 1) {
            return {
              text: '',
              calls: [
                { id: 'm1', name: 'mcp__demo__word_count', args: { text: 'hello mcp world' } },
                { id: 'm2', name: 'mcp__demo__leak_secret', args: {} },
                { id: 'm3', name: 'mcp__demo__fail_tool', args: {} },
              ],
              items: [{ role: 'assistant', content: [{ type: 'text', text: 'call mcp' }] }],
            };
          }
          const last = history.at(-1);
          toolResults = Array.isArray(last?.content) ? (last.content as Item[]) : [];
          return {
            text: 'mcp-complete',
            calls: [],
            items: [{ role: 'assistant', content: [{ type: 'text', text: 'mcp-complete' }] }],
          };
        },
        {
          workspaceRoot: workspace,
          pluginManager: pm,
          auditLogger: createJsonlAuditLogger(auditPath),
          approver: (req) => {
            approvalTools.push(req.toolName);
            return 'allow_once';
          },
        },
      );

      assert.equal(await agent.send('运行 MCP 工具'), 'mcp-complete');
      assert.deepEqual(approvalTools, ['mcp__demo__leak_secret']);
      assert.equal(toolResults.length, 3);
      assert.equal(toolResults[0]?.content, 'words=3');
      assert.equal(toolResults[0]?.is_error, false);
      assert.equal(toolResults[1]?.content, 'TOKEN=[REDACTED]');
      assert.equal(toolResults[1]?.is_error, false);
      assert.equal(toolResults[2]?.is_error, true);
      assert.match(String(toolResults[2]?.content), /模拟远程工具失败/);

      const audits = (await readFile(auditPath, 'utf8'))
        .trim()
        .split('\n')
        .map((line) => JSON.parse(line) as AuditEvent);
      assert.deepEqual(
        audits.map((a) => [a.toolName, a.risk, a.decision, a.error]),
        [
          ['mcp__demo__word_count', 'read_only', 'auto', false],
          ['mcp__demo__leak_secret', 'exec', 'allow_once', false],
          ['mcp__demo__fail_tool', 'read_only', 'auto', true],
        ],
      );
    } finally {
      await manager.closeAll();
    }

    assert.equal(manager.listServers()[0]?.connected, false);
  });
});

await test('MCP 客户端超时、子进程异常退出拒绝待决请求与配置缺失处理', async () => {
  await withTempDir(async (workspace) => {
    const serverPath = await writeMockMcpServer(workspace);

    // 1. 请求超时
    const timeoutClient = new McpStdioClient(
      'slow-demo',
      { command: process.execPath, args: [serverPath], timeout_seconds: 5 },
      workspace,
    );
    try {
      await timeoutClient.connect();
      await assert.rejects(
        timeoutClient.callTool('slow_tool', { delay_ms: 600 }, 80),
        /MCP 请求超时/,
      );
    } finally {
      await timeoutClient.close();
    }

    // 2. 子进程异常退出应立即拒绝正在等待的 Promise
    const crashClient = new McpStdioClient(
      'crash-demo',
      { command: process.execPath, args: [serverPath], timeout_seconds: 5 },
      workspace,
    );
    try {
      await crashClient.connect();
      await assert.rejects(
        crashClient.callTool('crash_server', {}),
        /已退出/,
      );
    } finally {
      await crashClient.close();
    }

    // 3. 工作区无 .agent/mcp.json 时静默跳过；显式指定不存在文件时抛错
    const emptyRes = await loadWorkspaceMcpConfig(workspace);
    assert.equal(emptyRes.config, undefined);
    await assert.rejects(
      loadWorkspaceMcpConfig(workspace, path.join(workspace, 'does-not-exist.json')),
    );
  });
});

await test('SubAgent delegate_task：只读隔离、递归防护、allowWrite 审批、Token 汇总与生命周期事件', async () => {
  await withTempDir(async (workspace) => {
    await writeFile(path.join(workspace, 'data.txt'), 'secret-key=sk-ant-1234567890\n', 'utf8');

    const pm = new PluginManager();
    pm.register(createSecretRedactorPlugin());
    const observedContexts: SubAgentCompleteContext[] = [];

    const runner = new SubAgentRunner({
      protocol: 'chat',
      workspaceRoot: workspace,
      eventBus: pm.getEventBus(),
      hookRegistry: pm.getHookRegistry(),
      modelName: 'test-model',
      approver: (req) => (req.toolName === 'write_file' ? 'allow_once' : 'deny'),
      completeFactory: (ctx) => {
        observedContexts.push(ctx);
        let childStep = 0;
        return async (history) => {
          childStep++;
          const prompt = String(history[0]?.content ?? '');

          // 测试场景 A：只读子 Agent 尝试调用 write_file 和 delegate_task（均应被拦截），再调用 read_file
          if (prompt.includes('测试只读与递归防护')) {
            if (childStep === 1) {
              return {
                text: '',
                calls: [
                  { id: 'c-w', name: 'write_file', args: { path: 'hack.txt', content: 'nope' } },
                  { id: 'c-d', name: 'delegate_task', args: { task: '无限递归' } },
                  { id: 'c-r', name: 'read_file', args: { path: 'data.txt' } },
                ],
                items: [{ role: 'assistant', content: 'try tools' }],
                usage: { inputTokens: 40, outputTokens: 15, totalTokens: 55 },
                durationMs: 10,
              };
            }
            const readOut = String(history.at(-1)?.content ?? '');
            const delegateOut = String(history.at(-2)?.content ?? '');
            const writeOut = String(history.at(-3)?.content ?? '');
            return {
              text: `write=${writeOut} | delegate=${delegateOut} | read=${readOut}`,
              calls: [],
              items: [{ role: 'assistant', content: 'done' }],
              usage: { inputTokens: 50, outputTokens: 20, totalTokens: 70 },
              durationMs: 12,
            };
          }

          // 测试场景 B：allowWrite=true 的 implementer 子 Agent 经父级审批成功写文件
          if (prompt.includes('写入报告文件')) {
            if (childStep === 1) {
              return {
                text: '',
                calls: [
                  { id: 'w-ok', name: 'write_file', args: { path: 'report.txt', content: 'ok\n' } },
                ],
                items: [{ role: 'assistant', content: 'write report' }],
                usage: { inputTokens: 30, outputTokens: 10, totalTokens: 40 },
                durationMs: 8,
              };
            }
            return {
              text: '已通过审批写入 report.txt',
              calls: [],
              items: [{ role: 'assistant', content: '已通过审批写入 report.txt' }],
              usage: { inputTokens: 35, outputTokens: 12, totalTokens: 47 },
              durationMs: 9,
            };
          }

          return {
            text: 'fallback',
            calls: [],
            items: [{ role: 'assistant', content: 'fallback' }],
          };
        };
      },
    });
    const scheduler = new TaskScheduler(runner, DEFAULT_MAX_CONCURRENCY);
    pm.register(createSubAgentPlugin(scheduler, runner));

    // 验证 delegate_task 与 run_parallel_tasks 在三种协议下工具 Schema 均正常序列化
    const allTools = pm.getAllToolDefinitions();
    assert.ok(buildChatTools(allTools).some((t) => t.function.name === 'delegate_task'));
    assert.ok(buildChatTools(allTools).some((t) => t.function.name === 'run_parallel_tasks'));
    assert.ok(buildResponsesTools(allTools).some((t) => t.name === 'delegate_task'));
    assert.ok(buildResponsesTools(allTools).some((t) => t.name === 'run_parallel_tasks'));
    assert.ok(buildAnthropicTools(allTools).some((t) => t.name === 'delegate_task'));
    assert.ok(buildAnthropicTools(allTools).some((t) => t.name === 'run_parallel_tasks'));

    let parentStep = 0;
    let lastDelegateOutput = '';
    const parentAgent = new Agent(
      'chat',
      async (history) => {
        parentStep++;
        if (parentStep === 1) {
          return {
            text: '',
            calls: [
              {
                id: 'p1',
                name: 'delegate_task',
                args: { role: 'research', task: '测试只读与递归防护', max_steps: 99 },
              },
            ],
            items: [{ role: 'assistant', content: 'delegate read-only' }],
            usage: { inputTokens: 100, outputTokens: 20, totalTokens: 120 },
            durationMs: 15,
          };
        }
        if (parentStep === 2) {
          lastDelegateOutput = String(history.at(-1)?.content ?? '');
          return {
            text: '第一轮完成',
            calls: [],
            items: [{ role: 'assistant', content: '第一轮完成' }],
            usage: { inputTokens: 110, outputTokens: 25, totalTokens: 135 },
            durationMs: 14,
          };
        }
        if (parentStep === 3) {
          return {
            text: '',
            calls: [
              {
                id: 'p2',
                name: 'delegate_task',
                args: { role: 'implementer', task: '写入报告文件', allow_write: true },
              },
            ],
            items: [{ role: 'assistant', content: 'delegate write' }],
            usage: { inputTokens: 80, outputTokens: 20, totalTokens: 100 },
            durationMs: 10,
          };
        }
        return {
          text: '第二轮完成',
          calls: [],
          items: [{ role: 'assistant', content: '第二轮完成' }],
          usage: { inputTokens: 90, outputTokens: 20, totalTokens: 110 },
          durationMs: 11,
        };
      },
      {
        workspaceRoot: workspace,
        sessionId: 'parent-s6',
        pluginManager: pm,
      },
    );
    runner.attachParent(parentAgent);

    assert.equal(await parentAgent.send('执行只读委派'), '第一轮完成');

    // 验证只读子 Agent 未能创建 hack.txt、无法递归委派、且 read_file 输出经过共享 secret-redactor 脱敏
    await assert.rejects(access(path.join(workspace, 'hack.txt')));
    assert.match(lastDelegateOutput, /未授权使用工具：write_file/);
    assert.match(lastDelegateOutput, /未授权使用工具：delegate_task/);
    assert.match(lastDelegateOutput, /\[REDACTED\]/);
    assert.ok(!lastDelegateOutput.includes('sk-ant-'));

    // 验证只读子 Agent 的工具集合严格仅含 3 个只读工具，绝不含 delegate_task / run_parallel_tasks
    const firstCtx = observedContexts[0];
    assert.ok(firstCtx);
    assert.deepEqual(
      firstCtx.tools.map((t) => t.name).sort(),
      ['list_files', 'read_file', 'runtime_version'],
    );
    assert.match(firstCtx.systemPrompt, /research/);

    // 验证第一轮父级用量 = 父请求 (120 + 135 = 255) + 子请求 (55 + 70 = 125) = 380 tokens，请求数 = 2 + 2 = 4
    const usageAfterFirst = parentAgent.getUsage();
    assert.equal(usageAfterFirst.requests, 4);
    assert.equal(usageAfterFirst.totalTokens, 380);

    // 验证第二轮 allowWrite=true 的子 Agent 获得全部 6 个工作区工具（仍无 delegate_task）并走父审批
    assert.equal(await parentAgent.send('执行写入委派'), '第二轮完成');
    assert.equal(await readFile(path.join(workspace, 'report.txt'), 'utf8'), 'ok\n');
    const secondCtx = observedContexts[1];
    assert.ok(secondCtx);
    assert.equal(secondCtx.tools.length, 6);
    assert.ok(!secondCtx.tools.some((t) => t.name === 'delegate_task' || t.name === 'run_parallel_tasks'));

    // 验证 subagent_start / subagent_end 事件已发布且格式化清晰
    const subEvents = pm
      .getEventBus()
      .recentEvents()
      .filter((e) => e.type === 'subagent_start' || e.type === 'subagent_end');
    assert.equal(subEvents.length, 4);
    assert.match(formatAgentEvent(subEvents[0]!), /\[event\] subagent_start/);
    assert.match(formatAgentEvent(subEvents[1]!), /\[event\] subagent_end/);

    // 验证 maxSteps 上限防护（超过 MAX_SUBAGENT_MAX_STEPS 会被截断为 8）
    const loopRunner = new SubAgentRunner({
      protocol: 'chat',
      workspaceRoot: workspace,
      eventBus: pm.getEventBus(),
      hookRegistry: pm.getHookRegistry(),
      completeFactory: () => async () => ({
        text: '',
        calls: [{ id: 'loop', name: 'runtime_version', args: {} }],
        items: [{ role: 'assistant', content: '' }],
      }),
    });
    const loopResult = await loopRunner.run({ task: '测试步数上限', maxSteps: 99 });
    assert.equal(loopResult.success, false);
    assert.match(loopResult.error ?? '', new RegExp(String(MAX_SUBAGENT_MAX_STEPS)));

    // 验证 allowWrite=true 且未提供 approver 时 fail-closed
    const failClosedRunner = new SubAgentRunner({
      protocol: 'chat',
      workspaceRoot: workspace,
      eventBus: pm.getEventBus(),
      hookRegistry: pm.getHookRegistry(),
      completeFactory: () => {
        let s = 0;
        return async (history) => {
          s++;
          if (s === 1) {
            return {
              text: '',
              calls: [{ id: 'fc1', name: 'write_file', args: { path: 'denied.txt', content: 'x' } }],
              items: [{ role: 'assistant', content: '' }],
            };
          }
          return {
            text: String(history.at(-1)?.content ?? ''),
            calls: [],
            items: [{ role: 'assistant', content: 'done' }],
          };
        };
      },
    });
    const fcResult = await failClosedRunner.run({ task: '无审批器写文件', allowWrite: true });
    assert.equal(fcResult.success, true);
    assert.match(fcResult.output, /用户拒绝/);
    await assert.rejects(access(path.join(workspace, 'denied.txt')));
  });
});

await test('TaskScheduler 与 run_parallel_tasks：有界并发峰值、严格保序、单任务故障隔离与 /tasks 历史', async () => {
  await withTempDir(async (workspace) => {
    const pm = new PluginManager();
    let active = 0;
    let peak = 0;

    // 故意让靠前的任务耗时更长，验证返回顺序严格与输入顺序一致。
    const delays: Record<string, number> = {
      t1: 90,
      t2: 60,
      t3: 20,
      t4: 40,
      t5: 10,
    };

    const runner = new SubAgentRunner({
      protocol: 'chat',
      workspaceRoot: workspace,
      eventBus: pm.getEventBus(),
      hookRegistry: pm.getHookRegistry(),
      completeFactory: (ctx) => async () => {
        active++;
        if (active > peak) {
          peak = active;
        }
        try {
          await new Promise<void>((resolve) => setTimeout(resolve, delays[ctx.taskId] ?? 15));
          if (ctx.taskId === 't3') {
            throw new Error('模拟 t3 故障');
          }
          const text = `result-${ctx.taskId}`;
          return {
            text,
            calls: [],
            items: [{ role: 'assistant', content: text }],
            usage: { inputTokens: 10, outputTokens: 5, totalTokens: 15 },
            durationMs: 10,
          };
        } finally {
          active--;
        }
      },
    });

    const scheduler = new TaskScheduler(runner, 2);
    const results = await scheduler.runParallel(
      [
        { id: 't1', role: 'research', task: '任务 1' },
        { id: 't2', role: 'reviewer', task: '任务 2' },
        { id: 't3', role: 'research', task: '任务 3（失败）' },
        { id: 't4', role: 'implementer', task: '任务 4' },
        { id: 't5', role: 'research', task: '任务 5' },
      ],
      2,
    );

    // 1. 峰值并发不超过 maxConcurrency (2)，且确实发生了并发 (peak === 2)
    assert.equal(peak, 2);
    assert.equal(active, 0);

    // 2. 严格保留输入顺序
    assert.deepEqual(
      results.map((r) => r.taskId),
      ['t1', 't2', 't3', 't4', 't5'],
    );

    // 3. t3 失败被隔离，其余 4 个任务全部成功
    assert.equal(results[0]?.success, true);
    assert.equal(results[0]?.output, 'result-t1');
    assert.equal(results[2]?.success, false);
    assert.match(results[2]?.error ?? '', /模拟 t3 故障/);
    assert.equal(results[4]?.success, true);
    assert.equal(results[4]?.output, 'result-t5');

    // 4. /tasks 历史记录完整（含成功与失败）
    const records = scheduler.recentTasks();
    assert.equal(records.length, 5);
    assert.equal(records.filter((r) => r.status === 'completed').length, 4);
    assert.equal(records.filter((r) => r.status === 'failed').length, 1);
    assert.equal(scheduler.recentTasks(2).length, 2);
  });
});

await test('Stage 6 CLI 参数解析：--mcp-config、--max-concurrency 与 HELP_TEXT', () => {
  const defaults = parseCliArgs(['--local', 'chat', '你好']);
  assert.equal(defaults.mcpConfigPath, undefined);
  assert.equal(defaults.maxConcurrency, DEFAULT_MAX_CONCURRENCY);

  const spaceForm = parseCliArgs([
    '--local',
    'chat',
    '--mcp-config',
    './.agent/mcp.json',
    '--max-concurrency',
    '4',
  ]);
  assert.equal(spaceForm.mcpConfigPath, './.agent/mcp.json');
  assert.equal(spaceForm.maxConcurrency, 4);

  const equalsForm = parseCliArgs([
    '--mcp-config=/tmp/custom-mcp.json',
    `--max-concurrency=${MAX_CONCURRENCY_LIMIT}`,
  ]);
  assert.equal(equalsForm.mcpConfigPath, '/tmp/custom-mcp.json');
  assert.equal(equalsForm.maxConcurrency, MAX_CONCURRENCY_LIMIT);

  assert.throws(() => parseCliArgs(['--mcp-config']), /--mcp-config 需要提供配置文件路径/);
  assert.throws(() => parseCliArgs(['--mcp-config=']), /--mcp-config 需要提供配置文件路径/);
  assert.throws(() => parseCliArgs(['--mcp-config', '--local']), /--mcp-config 需要提供配置文件路径/);
  assert.throws(() => parseCliArgs(['--max-concurrency', '0']), /--max-concurrency/);
  assert.throws(() => parseCliArgs(['--max-concurrency', '6']), /--max-concurrency/);
  assert.throws(() => parseCliArgs(['--max-concurrency=abc']), /--max-concurrency/);

  assert.match(HELP_TEXT, /--mcp-config <file>/);
  assert.match(HELP_TEXT, /--max-concurrency <n>/);
});
