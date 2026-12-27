import { strict as assert } from 'node:assert';
import { access, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { Agent, createJsonlAuditLogger, type AuditEvent, type Item } from './agent.ts';
import {
  buildAnthropicTools,
  buildChatTools,
  buildResponsesTools,
  client,
} from './client.ts';
import { DEFAULT_MAX_EVENTS, EventBus, type AgentEvent } from './events.ts';
import { HookRegistry, loadWorkspaceShellHooks } from './hooks.ts';
import { HELP_TEXT, parseCliArgs } from './main.ts';
import {
  createConsoleTracerPlugin,
  createSafetyGuardPlugin,
  createSecretRedactorPlugin,
  PluginManager,
  redactSecrets,
  type AgentPlugin,
} from './plugins.ts';

async function withTempDir(run: (dir: string) => Promise<void>): Promise<void> {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-s5-'));
  try {
    await run(dir);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

async function readJsonBody(req: IncomingMessage): Promise<Record<string, unknown>> {
  const chunks: Buffer[] = [];
  for await (const chunk of req) {
    chunks.push(typeof chunk === 'string' ? Buffer.from(chunk) : chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString('utf8')) as Record<string, unknown>;
}

async function withMockServer(
  handler: (req: IncomingMessage, res: ServerResponse, body: Record<string, unknown>) => void,
  run: (baseUrl: string) => Promise<void>,
): Promise<void> {
  const server = createServer((req, res) => {
    readJsonBody(req)
      .then((body) => handler(req, res, body))
      .catch((error: unknown) => {
        res.statusCode = 500;
        res.end(String(error));
      });
  });
  await new Promise<void>((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve());
  });
  const address = server.address() as AddressInfo;
  const baseUrl = `http://127.0.0.1:${address.port}`;
  try {
    await run(baseUrl);
  } finally {
    await new Promise<void>((resolve, reject) => {
      server.close((error) => (error ? reject(error) : resolve()));
    });
  }
}

await test('EventBus：发布顺序、取消订阅、错误隔离与 50 条环形缓冲区', async () => {
  const bus = new EventBus();
  const seenA: string[] = [];
  const seenB: string[] = [];

  const unsubA = bus.subscribe((event) => {
    seenA.push(`${event.type}:${event.step}`);
  });
  // 有缺陷的订阅者：抛出异常不应影响后续订阅者或 Agent.send
  bus.subscribe(() => {
    throw new Error('subscriber boom');
  });
  bus.subscribe((event) => {
    seenB.push(`${event.type}:${event.step}`);
  });

  bus.publish('turn_start', 's1', 0, { question: 'hi' });
  bus.publish('llm_request', 's1', 1);
  unsubA();
  bus.publish('llm_response', 's1', 1);

  assert.deepEqual(seenA, ['turn_start:0', 'llm_request:1']);
  assert.deepEqual(seenB, ['turn_start:0', 'llm_request:1', 'llm_response:1']);

  // 验证环形缓冲区只保留最近 DEFAULT_MAX_EVENTS (50) 条事件
  for (let i = 0; i < DEFAULT_MAX_EVENTS + 15; i++) {
    bus.publish('llm_request', 's1', i + 100);
  }
  const allRecent = bus.recentEvents();
  assert.equal(allRecent.length, DEFAULT_MAX_EVENTS);
  assert.equal(allRecent[0]?.step, 100 + 15 + 3 - 3); // 115
  assert.equal(allRecent.at(-1)?.step, 100 + DEFAULT_MAX_EVENTS + 14);
  assert.equal(bus.recentEvents(5).length, 5);
  assert.equal(bus.recentEvents(5)[0]?.step, allRecent.at(-5)?.step);

  // 验证在 Agent.send 中有缺陷的订阅者不会中断主循环，且按序发布完整生命周期事件
  const agentBus = new EventBus();
  const lifecycle: AgentEvent['type'][] = [];
  agentBus.subscribe(() => {
    throw new Error('bad listener in agent');
  });
  agentBus.subscribe((event) => {
    lifecycle.push(event.type);
  });

  let callStep = 0;
  const agent = new Agent(
    'chat',
    async () => {
      callStep++;
      if (callStep === 1) {
        return {
          text: '',
          calls: [{ id: 'c1', name: 'runtime_version', args: {} }],
          items: [{ role: 'assistant', content: '' }],
        };
      }
      return {
        text: 'done',
        calls: [],
        items: [{ role: 'assistant', content: 'done' }],
      };
    },
    { eventBus: agentBus },
  );

  assert.equal(await agent.send('查版本'), 'done');
  assert.deepEqual(lifecycle, [
    'turn_start',
    'llm_request',
    'llm_response',
    'tool_before',
    'tool_after',
    'llm_request',
    'llm_response',
    'turn_end',
  ]);
});

await test('自定义插件：注册新工具 + Hook + 事件监听，并在三协议客户端与 Agent.send 中生效', async () => {
  await withTempDir(async (workspace) => {
    const pm = new PluginManager();
    const observedEvents: string[] = [];
    const tracedLines: string[] = [];

    const wordCountPlugin: AgentPlugin = {
      name: 'word-counter',
      description: '统计输入文本的词数与字符数',
      register(ctx) {
        ctx.registerTool({
          definition: {
            name: 'word_count',
            description: '统计给定文本的词数与长度',
            risk: 'read_only',
            parameters: {
              type: 'object',
              required: ['text'],
              additionalProperties: false,
              properties: {
                text: { type: 'string', description: '待统计文本' },
              },
            },
          },
          execute(args) {
            const text = typeof args.text === 'string' ? args.text : '';
            const words = text.trim() ? text.trim().split(/\s+/).length : 0;
            return `words=${words},chars=${text.length}`;
          },
        });
        ctx.addBeforeToolHook((hookCtx) => {
          if (hookCtx.toolName === 'word_count' && typeof hookCtx.args.text === 'string') {
            return {
              block: false,
              args: { ...hookCtx.args, text: hookCtx.args.text.trim() },
            };
          }
          return { block: false };
        });
        ctx.addAfterToolHook((afterCtx) => {
          if (afterCtx.toolName === 'word_count') {
            return afterCtx.output + ' [by-plugin]';
          }
          return afterCtx.output;
        });
        ctx.onEvent((event) => {
          observedEvents.push(event.type);
        });
      },
    };

    pm.register(wordCountPlugin);
    pm.register(createConsoleTracerPlugin((line) => tracedLines.push(line)));

    const pluginList = pm.listPlugins();
    assert.equal(pluginList.length, 2);
    assert.deepEqual(pluginList[0]?.tools, ['word_count']);
    assert.equal(pluginList[0]?.beforeHooks, 1);
    assert.equal(pluginList[0]?.afterHooks, 1);
    assert.equal(pluginList[0]?.eventListeners, 1);

    // 验证三协议工具定义转换均包含自定义工具（6 个内置 + 1 个自定义 = 7）
    const allTools = pm.getAllToolDefinitions();
    assert.equal(allTools.length, 7);
    assert.ok(buildChatTools(allTools).some((t) => t.function.name === 'word_count'));
    assert.ok(buildResponsesTools(allTools).some((t) => t.name === 'word_count'));
    assert.ok(buildAnthropicTools(allTools).some((t) => t.name === 'word_count'));

    // 通过真实 OpenAI SDK（Chat）回环验证：请求体 tools 包含自定义工具，且在 Agent.send 中完整执行
    let chatCall = 0;
    await withMockServer(
      (_req, res, payload) => {
        const sentTools = payload.tools as Array<{ function?: { name?: string } }>;
        assert.equal(sentTools.length, 7);
        assert.ok(sentTools.some((t) => t.function?.name === 'word_count'));
        chatCall++;
        res.writeHead(200, { 'Content-Type': 'application/json' });
        if (chatCall === 1) {
          res.end(
            JSON.stringify({
              id: 'c-p1',
              object: 'chat.completion',
              created: 1,
              model: 'test-model',
              choices: [
                {
                  index: 0,
                  message: {
                    role: 'assistant',
                    content: null,
                    tool_calls: [
                      {
                        id: 'tc-wc',
                        type: 'function',
                        function: {
                          name: 'word_count',
                          arguments: JSON.stringify({ text: '  hello stage five  ' }),
                        },
                      },
                    ],
                  },
                  finish_reason: 'tool_calls',
                },
              ],
            }),
          );
          return;
        }
        const messages = payload.messages as Item[];
        const toolOutput = String(messages.at(-1)?.content ?? '');
        res.end(
          JSON.stringify({
            id: 'c-p2',
            object: 'chat.completion',
            created: 1,
            model: 'test-model',
            choices: [
              {
                index: 0,
                message: { role: 'assistant', content: '结果:' + toolOutput },
                finish_reason: 'stop',
              },
            ],
          }),
        );
      },
      async (baseUrl) => {
        const agent = new Agent(
          'chat',
          client('chat', {
            baseURL: baseUrl + '/v1',
            apiKey: 'test-key',
            model: 'test-model',
            maxRetries: 0,
            getTools: () => pm.getAllToolDefinitions(),
          }),
          { workspaceRoot: workspace, pluginManager: pm },
        );

        const reply = await agent.send('统计字数');
        // beforeTool 去掉了首尾空格（length=16），afterTool 追加了 [by-plugin]
        assert.equal(reply, '结果:words=3,chars=16 [by-plugin]');
        assert.ok(observedEvents.includes('tool_before'));
        assert.ok(observedEvents.includes('tool_after'));
        assert.ok(tracedLines.some((line) => line.startsWith('[event] tool_before')));
      },
    );

    // 验证 Anthropic SDK 客户端同样下发自定义工具
    await withMockServer(
      (_req, res, payload) => {
        const sentTools = payload.tools as Array<{ name?: string }>;
        assert.equal(sentTools.length, 7);
        assert.ok(sentTools.some((t) => t.name === 'word_count'));
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            id: 'msg-p1',
            type: 'message',
            role: 'assistant',
            model: 'test-claude',
            content: [{ type: 'text', text: 'anthropic-ok' }],
            stop_reason: 'end_turn',
            stop_sequence: null,
            usage: { input_tokens: 10, output_tokens: 5 },
          }),
        );
      },
      async (baseUrl) => {
        const complete = client('anthropic', {
          baseURL: baseUrl,
          apiKey: 'test-key',
          model: 'test-claude',
          maxRetries: 0,
          getTools: () => pm.getAllToolDefinitions(),
        });
        const reply = await complete([{ role: 'user', content: 'hi' }]);
        assert.equal(reply.text, 'anthropic-ok');
      },
    );

    // 验证 Responses SDK 客户端同样下发自定义工具
    await withMockServer(
      (_req, res, payload) => {
        const sentTools = payload.tools as Array<{ name?: string }>;
        assert.equal(sentTools.length, 7);
        assert.ok(sentTools.some((t) => t.name === 'word_count'));
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            id: 'resp-p1',
            object: 'response',
            status: 'completed',
            output: [
              {
                type: 'message',
                id: 'm1',
                role: 'assistant',
                status: 'completed',
                content: [{ type: 'output_text', text: 'responses-ok', annotations: [] }],
              },
            ],
          }),
        );
      },
      async (baseUrl) => {
        const complete = client('responses', {
          baseURL: baseUrl + '/v1',
          apiKey: 'test-key',
          model: 'test-model',
          maxRetries: 0,
          getTools: () => pm.getAllToolDefinitions(),
        });
        const reply = await complete([{ role: 'user', content: 'hi' }]);
        assert.equal(reply.text, 'responses-ok');
      },
    );
  });
});

await test('safety-guard：拦截高危命令与敏感文件（即使自动批准），放行安全命令与 .env.example', async () => {
  await withTempDir(async (workspace) => {
    const pm = new PluginManager();
    pm.register(createSafetyGuardPlugin());
    const hooks = pm.getHookRegistry();

    const dangerousCommands = [
      'rm -rf /',
      'rm -rf ~',
      'rm -fr /*',
      'mkfs.ext4 /dev/sdb1',
      'dd if=/dev/zero of=/dev/sda bs=1M',
      ':(){:|:&};:',
    ];
    for (const command of dangerousCommands) {
      const decision = await hooks.runBeforeTool({
        sessionId: 's1',
        step: 1,
        toolName: 'shell',
        risk: 'exec',
        args: { command },
      });
      assert.equal(decision.block, true, `应当拦截危险命令：${command}`);
    }

    const safeCommands = ['echo hello', 'ls -la', 'rm -rf ./tmp/build'];
    for (const command of safeCommands) {
      const decision = await hooks.runBeforeTool({
        sessionId: 's1',
        step: 1,
        toolName: 'shell',
        risk: 'exec',
        args: { command },
      });
      assert.equal(decision.block, false, `不应误拦安全命令：${command}`);
    }

    const sensitiveFiles = [
      '.env',
      '.env.local',
      'sub/.env.production',
      '.ssh/id_rsa',
      'certs/server.pem',
      'certs/private.key',
    ];
    for (const filePath of sensitiveFiles) {
      for (const toolName of ['write_file', 'edit_file'] as const) {
        const decision = await hooks.runBeforeTool({
          sessionId: 's1',
          step: 1,
          toolName,
          risk: 'write',
          args: { path: filePath, content: 'x' },
        });
        assert.equal(decision.block, true, `应当拦截敏感文件 ${toolName}: ${filePath}`);
      }
    }

    // 允许修改 .env.example 与普通文件
    const allowExample = await hooks.runBeforeTool({
      sessionId: 's1',
      step: 1,
      toolName: 'write_file',
      risk: 'write',
      args: { path: '.env.example', content: 'API_KEY=placeholder\n' },
    });
    assert.equal(allowExample.block, false);

    // 端到端验证：即使 approver 自动放行，safety-guard 仍会跳过审批与执行，记录 blocked_by_hook 审计并发送 tool_after(error=true)
    const auditPath = path.join(workspace, 'audit.jsonl');
    let approverCalled = 0;
    let step = 0;
    let sawErrorToolResult = false;
    const agent = new Agent(
      'anthropic',
      async (history) => {
        step++;
        if (step === 1) {
          return {
            text: '',
            calls: [
              { id: 's1', name: 'shell', args: { command: 'rm -rf /' } },
              { id: 'w1', name: 'write_file', args: { path: '.env', content: 'SECRET=1' } },
              {
                id: 'w2',
                name: 'write_file',
                args: { path: '.env.example', content: 'SECRET=example\n' },
              },
            ],
            items: [{ role: 'assistant', content: [{ type: 'text', text: 'run' }] }],
          };
        }
        const last = history.at(-1);
        const blocks = Array.isArray(last?.content) ? (last.content as Item[]) : [];
        assert.equal(blocks.length, 3);
        assert.equal(blocks[0]?.is_error, true);
        assert.match(String(blocks[0]?.content), /Hook 拦截了本次工具调用（shell）/);
        assert.equal(blocks[1]?.is_error, true);
        assert.match(String(blocks[1]?.content), /Hook 拦截了本次工具调用（write_file）/);
        assert.equal(blocks[2]?.is_error, false);
        sawErrorToolResult = true;
        return {
          text: '已收到拦截反馈',
          calls: [],
          items: [{ role: 'assistant', content: [{ type: 'text', text: '已收到拦截反馈' }] }],
        };
      },
      {
        workspaceRoot: workspace,
        pluginManager: pm,
        approver: () => {
          approverCalled++;
          return 'allow_session';
        },
        auditLogger: createJsonlAuditLogger(auditPath),
      },
    );

    const reply = await agent.send('测试安全护栏');
    assert.equal(reply, '已收到拦截反馈');
    assert.equal(sawErrorToolResult, true);
    // 前两次调用被 hook 拦下，只有第三次 write_file(.env.example) 进入审批器
    assert.equal(approverCalled, 1);
    await assert.rejects(access(path.join(workspace, '.env')));
    assert.equal(await readFile(path.join(workspace, '.env.example'), 'utf8'), 'SECRET=example\n');

    const audits = (await readFile(auditPath, 'utf8'))
      .trim()
      .split('\n')
      .map((line) => JSON.parse(line) as AuditEvent);
    assert.deepEqual(
      audits.map((a) => [a.toolName, a.decision, a.error]),
      [
        ['shell', 'blocked_by_hook', true],
        ['write_file', 'blocked_by_hook', true],
        ['write_file', 'allow_session', false],
      ],
    );

    const toolAfterEvents = pm
      .getEventBus()
      .recentEvents()
      .filter((e) => e.type === 'tool_after');
    assert.equal(toolAfterEvents.length, 3);
    assert.equal(toolAfterEvents[0]?.data.decision, 'blocked_by_hook');
    assert.equal(toolAfterEvents[0]?.data.error, true);
  });
});

await test('secret-redactor：在工具输出返回给模型前脱敏常见密钥并保留普通文本', async () => {
  await withTempDir(async (workspace) => {
    const sample = [
      'ANTHROPIC=sk-ant-api03-abcdef1234567890',
      'OPENAI=sk-proj-xyz9876543210',
      'GH_PAT=ghp_1234567890abcdef1234',
      'GH_OAUTH=gho_abcdef1234567890abcd',
      'AWS=AKIAIOSFODNN7EXAMPLE',
      'NORMAL=task-runner-123',
    ].join('\n');

    const direct = redactSecrets(sample);
    assert.equal(
      direct,
      [
        'ANTHROPIC=[REDACTED]',
        'OPENAI=[REDACTED]',
        'GH_PAT=[REDACTED]',
        'GH_OAUTH=[REDACTED]',
        'AWS=[REDACTED]',
        'NORMAL=task-runner-123',
      ].join('\n'),
    );

    await writeFile(path.join(workspace, 'secrets.txt'), sample + '\n', 'utf8');

    const pm = new PluginManager();
    pm.register(createSecretRedactorPlugin());

    let seenByModel = '';
    let step = 0;
    const agent = new Agent(
      'chat',
      async (history) => {
        step++;
        if (step === 1) {
          return {
            text: '',
            calls: [{ id: 'r1', name: 'read_file', args: { path: 'secrets.txt' } }],
            items: [{ role: 'assistant', content: '' }],
          };
        }
        seenByModel = String(history.at(-1)?.content ?? '');
        return {
          text: '已读取',
          calls: [],
          items: [{ role: 'assistant', content: '已读取' }],
        };
      },
      { workspaceRoot: workspace, pluginManager: pm },
    );

    await agent.send('读取 secrets.txt');
    assert.ok(seenByModel.includes('[REDACTED]'));
    assert.ok(seenByModel.includes('NORMAL=task-runner-123'));
    assert.ok(!seenByModel.includes('sk-ant-'));
    assert.ok(!seenByModel.includes('sk-proj-'));
    assert.ok(!seenByModel.includes('ghp_'));
    assert.ok(!seenByModel.includes('gho_'));
    assert.ok(!seenByModel.includes('AKIAIOSFODNN7EXAMPLE'));
  });
});

await test('外部声明式 Shell Hooks：exit-2 拦截、JSON decision 拦截、exit-0 放行、after_tool 改写、* 通配与 fail-open', async () => {
  await withTempDir(async (workspace) => {
    const agentDir = path.join(workspace, '.agent');
    await mkdir(agentDir, { recursive: true });

    const hooksConfig = {
      before_tool: [
        {
          // 1. exit 2 使用 stderr 作为拦截原因（仅匹配 shell）
          matcher: 'shell',
          command:
            'node -e "const d = JSON.parse(require(\'fs\').readFileSync(0,\'utf8\')); if ((d.args.command||\'\').includes(\'forbidden\')) { console.error(\'exit2 拒绝危险关键字\'); process.exit(2); }"',
          timeout_seconds: 5,
        },
        {
          // 2. exit 0 + JSON {"decision":"block","reason":"..."}（仅匹配 write_file）
          matcher: 'write_file',
          command:
            'node -e "const d = JSON.parse(require(\'fs\').readFileSync(0,\'utf8\')); if (d.args.path === \'blocked.txt\') { console.log(JSON.stringify({ decision: \'block\', reason: \'JSON 规则禁止写入 blocked.txt\' })); }"',
          timeout_seconds: 5,
        },
        {
          // 3. 非 0/非 2 退出码（exit 1）应 fail-open，绝不阻断工具
          matcher: '*',
          command: 'exit 1',
          timeout_seconds: 5,
        },
        {
          // 4. 超时应 fail-open，绝不阻断工具
          matcher: 'runtime_version',
          command: 'sleep 5',
          timeout_seconds: 0.2,
        },
      ],
      after_tool: [
        {
          // 通配 * 改写所有工具输出
          matcher: '*',
          command:
            'node -e "const d = JSON.parse(require(\'fs\').readFileSync(0,\'utf8\')); console.log(JSON.stringify({ output: \'[\' + d.tool_name + \'] \' + d.output }));"',
          timeout_seconds: 5,
        },
      ],
    };

    const defaultHooksPath = path.join(agentDir, 'hooks.json');
    await writeFile(defaultHooksPath, JSON.stringify(hooksConfig, null, 2), 'utf8');

    const registry = new HookRegistry();
    const loaded = await loadWorkspaceShellHooks(registry, workspace);
    assert.equal(loaded.loadedPath, path.resolve(defaultHooksPath));
    assert.equal(loaded.beforeCount, 4);
    assert.equal(loaded.afterCount, 1);

    // 1. exit 2 拦截
    const exit2Decision = await registry.runBeforeTool({
      sessionId: 's-hook',
      step: 1,
      toolName: 'shell',
      risk: 'exec',
      args: { command: 'echo forbidden' },
    });
    assert.deepEqual(exit2Decision, { block: true, reason: 'exit2 拒绝危险关键字' });

    // 2. exit 0 + JSON decision=block 拦截
    const jsonBlockDecision = await registry.runBeforeTool({
      sessionId: 's-hook',
      step: 1,
      toolName: 'write_file',
      risk: 'write',
      args: { path: 'blocked.txt', content: 'no' },
    });
    assert.deepEqual(jsonBlockDecision, { block: true, reason: 'JSON 规则禁止写入 blocked.txt' });

    // 3. exit 0 放行（同时验证 exit 1 fail-open）
    const allowDecision = await registry.runBeforeTool({
      sessionId: 's-hook',
      step: 1,
      toolName: 'shell',
      risk: 'exec',
      args: { command: 'echo ok' },
    });
    assert.equal(allowDecision.block, false);

    // 4. 超时 fail-open
    const timeoutDecision = await registry.runBeforeTool({
      sessionId: 's-hook',
      step: 1,
      toolName: 'runtime_version',
      risk: 'read_only',
      args: {},
    });
    assert.equal(timeoutDecision.block, false);

    // 5. after_tool 通配 * 改写输出
    const transformed = await registry.runAfterTool({
      sessionId: 's-hook',
      step: 1,
      toolName: 'runtime_version',
      risk: 'read_only',
      args: {},
      output: 'v24.0.0',
      error: false,
      durationMs: 2,
    });
    assert.equal(transformed, '[runtime_version] v24.0.0');

    // 6. 未显式指定且目录无 .agent/hooks.json 时静默跳过；显式指定不存在文件时抛错
    const emptyDir = path.join(workspace, 'empty');
    await mkdir(emptyDir);
    const skipped = await loadWorkspaceShellHooks(new HookRegistry(), emptyDir);
    assert.equal(skipped.loadedPath, undefined);
    assert.equal(skipped.beforeCount, 0);
    await assert.rejects(
      loadWorkspaceShellHooks(new HookRegistry(), emptyDir, path.join(emptyDir, 'missing.json')),
    );
  });
});

await test('Stage 5 CLI 参数解析：--hooks、--trace-events、--no-default-plugins 与 --help', () => {
  const spaceForm = parseCliArgs([
    '--local',
    'chat',
    '--hooks',
    './custom-hooks.json',
    '--trace-events',
    '--no-default-plugins',
    '你好',
  ]);
  assert.equal(spaceForm.local, true);
  assert.equal(spaceForm.hooksPath, './custom-hooks.json');
  assert.equal(spaceForm.traceEvents, true);
  assert.equal(spaceForm.noDefaultPlugins, true);
  assert.deepEqual(spaceForm.words, ['chat', '你好']);

  const equalsForm = parseCliArgs(['--hooks=/tmp/hooks.json', '--auto-approve']);
  assert.equal(equalsForm.hooksPath, '/tmp/hooks.json');
  assert.equal(equalsForm.autoApprove, true);
  assert.equal(equalsForm.traceEvents, false);
  assert.equal(equalsForm.noDefaultPlugins, false);

  assert.throws(() => parseCliArgs(['--hooks']), /--hooks 需要提供配置文件路径/);
  assert.throws(() => parseCliArgs(['--hooks=']), /--hooks 需要提供配置文件路径/);
  assert.throws(() => parseCliArgs(['--hooks', '--trace-events']), /--hooks 需要提供配置文件路径/);

  assert.match(HELP_TEXT, /--hooks <file>/);
  assert.match(HELP_TEXT, /--trace-events/);
  assert.match(HELP_TEXT, /--no-default-plugins/);
});
