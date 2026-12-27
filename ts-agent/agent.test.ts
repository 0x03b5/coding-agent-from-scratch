import { strict as assert } from 'node:assert';
import { access, mkdir, mkdtemp, readFile, rm, symlink, writeFile } from 'node:fs/promises';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
  Agent,
  createJsonlAuditLogger,
  MAX_STEPS,
  type ApprovalRequest,
  type AuditEvent,
  type Item,
} from './agent.ts';
import {
  client,
  DEFAULT_LOCAL_API_KEY,
  DEFAULT_LOCAL_BASE_URL,
  DEFAULT_LOCAL_MODEL,
  resolveClientConfig,
} from './client.ts';
import { executeTool, resolveWorkspacePath } from './tools.ts';

async function withTempWorkspace(
  run: (workspaceDir: string, outsideDir: string) => Promise<void>,
): Promise<void> {
  const base = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-test-'));
  const workspaceDir = path.join(base, 'workspace');
  const outsideDir = path.join(base, 'outside');
  await mkdir(workspaceDir);
  await mkdir(outsideDir);
  try {
    await run(workspaceDir, outsideDir);
  } finally {
    await rm(base, { recursive: true, force: true });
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

await test('成功后保留历史，失败不提交，reset 清空', async () => {
  const lengths: number[] = [];
  const agent = new Agent('chat', async (history) => {
    lengths.push(history.length);
    if (history.at(-1)?.content === '失败') {
      throw new Error('连接中断');
    }
    return { text: 'ok', calls: [], items: [{ role: 'assistant', content: 'ok' }] };
  });

  await agent.send('第一次');
  await assert.rejects(agent.send('失败'));
  await agent.send('第二次');
  agent.reset();
  await agent.send('重置');
  assert.deepEqual(lengths, [1, 3, 3, 1]);
});

await test('未知工具拦截和循环上限', async () => {
  const call = { id: 'x', name: 'unknown_tool', args: {} };
  await assert.rejects(executeTool(call));

  const agent = new Agent('chat', async () => ({ text: '', calls: [call], items: [] }));
  await assert.rejects(agent.send('循环'), new RegExp(String(MAX_STEPS)));
});

await test('6 个工具基本功能：版本、列目录、读取、写入、编辑与命令执行', async () => {
  await withTempWorkspace(async (workspace) => {
    const version = await executeTool({ id: '1', name: 'runtime_version', args: {} }, workspace);
    assert.equal(version, process.versions.node);

    await writeFile(path.join(workspace, '.hidden'), 'secret', 'utf8');
    const writeSummary = await executeTool(
      { id: '2', name: 'write_file', args: { path: 'sub/hello.txt', content: 'line1\nline2\nline3\n' } },
      workspace,
    );
    assert.match(writeSummary, /sub\/hello\.txt/);
    assert.match(writeSummary, /3 行/);

    const rootList = await executeTool({ id: '3', name: 'list_files', args: {} }, workspace);
    assert.equal(rootList, 'sub/');

    const subList = await executeTool({ id: '4', name: 'list_files', args: { path: 'sub' } }, workspace);
    assert.equal(subList, 'hello.txt');

    const slice = await executeTool(
      { id: '5', name: 'read_file', args: { path: 'sub/hello.txt', offset: 2, limit: 1 } },
      workspace,
    );
    assert.match(slice, /^2: line2/);
    assert.match(slice, /已截断/);

    await executeTool(
      {
        id: '6',
        name: 'edit_file',
        args: { path: 'sub/hello.txt', old_text: 'line2', new_text: 'LINE_TWO_$&' },
      },
      workspace,
    );
    const afterEdit = await executeTool(
      { id: '7', name: 'read_file', args: { path: 'sub/hello.txt' } },
      workspace,
    );
    assert.equal(afterEdit, '1: line1\n2: LINE_TWO_$&\n3: line3');

    const shellOut = await executeTool(
      { id: '8', name: 'shell', args: { command: 'pwd && echo err >&2' } },
      workspace,
    );
    assert.match(shellOut, /退出码: 0/);
    assert.match(shellOut, /workspace/);
    assert.match(shellOut, /err/);
  });
});

await test('read_file 在超过 16KB 时清晰截断', async () => {
  await withTempWorkspace(async (workspace) => {
    const bigLine = 'a'.repeat(500);
    const lines = Array.from({ length: 60 }, () => bigLine).join('\n') + '\n';
    await writeFile(path.join(workspace, 'big.txt'), lines, 'utf8');

    const result = await executeTool({ id: '1', name: 'read_file', args: { path: 'big.txt' } }, workspace);
    assert.match(result, /超过 16KB 限制/);
    assert.ok(Buffer.byteLength(result, 'utf8') < 17 * 1024);
  });
});

await test('工作区沙箱拦截越界路径、外部绝对路径与符号链接逃逸', async () => {
  await withTempWorkspace(async (workspace, outside) => {
    const secretFile = path.join(outside, 'secret.txt');
    await writeFile(secretFile, 'top-secret', 'utf8');

    await assert.rejects(resolveWorkspacePath(workspace, '../outside/secret.txt'), /超出工作区/);
    await assert.rejects(resolveWorkspacePath(workspace, secretFile), /超出工作区/);

    const fileLink = path.join(workspace, 'leak.txt');
    await symlink(secretFile, fileLink);
    await assert.rejects(
      executeTool({ id: '1', name: 'read_file', args: { path: 'leak.txt' } }, workspace),
      /符号链接逃逸/,
    );

    const dirLink = path.join(workspace, 'escape_dir');
    await symlink(outside, dirLink);
    await assert.rejects(
      executeTool(
        { id: '2', name: 'write_file', args: { path: 'escape_dir/nested/pwn.txt', content: 'bad' } },
        workspace,
      ),
      /符号链接逃逸/,
    );

    const danglingLink = path.join(workspace, 'dangling.txt');
    await symlink(path.join(outside, 'new-outside.txt'), danglingLink);
    await assert.rejects(
      executeTool(
        { id: '3', name: 'write_file', args: { path: 'dangling.txt', content: 'bad' } },
        workspace,
      ),
      /失效符号链接/,
    );
  });
});

await test('edit_file 校验 0 匹配与多处匹配错误', async () => {
  await withTempWorkspace(async (workspace) => {
    await writeFile(path.join(workspace, 'dup.txt'), 'foo\nbar\nfoo\n', 'utf8');

    await assert.rejects(
      executeTool(
        { id: '1', name: 'edit_file', args: { path: 'dup.txt', old_text: 'missing', new_text: 'x' } },
        workspace,
      ),
      /未在文件中找到/,
    );
    await assert.rejects(
      executeTool(
        { id: '2', name: 'edit_file', args: { path: 'dup.txt', old_text: 'foo', new_text: 'x' } },
        workspace,
      ),
      /匹配到多处/,
    );
    await assert.rejects(
      executeTool(
        { id: '3', name: 'edit_file', args: { path: 'dup.txt', old_text: '', new_text: 'x' } },
        workspace,
      ),
      /不能为空/,
    );
  });
});

await test('shell 支持超时终止与 8KB 输出截断', async () => {
  await withTempWorkspace(async (workspace) => {
    const start = Date.now();
    const timedOut = await executeTool(
      { id: '1', name: 'shell', args: { command: 'sleep 10', timeout_seconds: 1 } },
      workspace,
    );
    const elapsedMs = Date.now() - start;
    assert.match(timedOut, /命令执行超时/);
    assert.ok(elapsedMs < 5000, `超时终止耗时过长：${elapsedMs}ms`);

    const truncated = await executeTool(
      {
        id: '2',
        name: 'shell',
        args: { command: 'node -e "process.stdout.write(\'x\'.repeat(20000))"' },
      },
      workspace,
    );
    assert.match(truncated, /退出码: 0/);
    assert.match(truncated, /输出超过 8KB，已截断/);
  });
});

await test('权限审批、SessionUsage 累计与 JSONL 审计日志', async () => {
  await withTempWorkspace(async (workspace, outside) => {
    const auditFile = path.join(outside, 'audit.jsonl');

    // 1. 默认 fail-closed + JSONL 审计（只读 auto，写入 deny）
    let failClosedStep = 0;
    const failClosedAgent = new Agent(
      'anthropic',
      async (history) => {
        failClosedStep++;
        if (failClosedStep === 1) {
          return {
            text: '',
            calls: [
              { id: 'r1', name: 'runtime_version', args: {} },
              { id: 'w1', name: 'write_file', args: { path: 'denied.txt', content: 'nope' } },
            ],
            items: [{ role: 'assistant', content: [{ type: 'text', text: 'call' }] }],
            usage: { inputTokens: 100, outputTokens: 20, totalTokens: 120 },
            durationMs: 25,
          };
        }
        const last = history.at(-1);
        const blocks = Array.isArray(last?.content) ? (last.content as Item[]) : [];
        assert.equal(blocks.length, 2);
        assert.equal(blocks[0]?.is_error, false);
        assert.equal(blocks[0]?.content, process.versions.node);
        assert.equal(blocks[1]?.is_error, true);
        assert.match(String(blocks[1]?.content), /用户拒绝了本次工具调用（write_file）/);
        return {
          text: '已处理拒绝',
          calls: [],
          items: [{ role: 'assistant', content: [] }],
          usage: { inputTokens: 150, outputTokens: 30, totalTokens: 180 },
          durationMs: 35,
        };
      },
      {
        workspaceRoot: workspace,
        auditLogger: createJsonlAuditLogger(auditFile),
      },
    );

    assert.equal(await failClosedAgent.send('测试默认拒绝'), '已处理拒绝');
    await assert.rejects(access(path.join(workspace, 'denied.txt')));

    assert.deepEqual(failClosedAgent.getUsage(), {
      requests: 2,
      inputTokens: 250,
      outputTokens: 50,
      totalTokens: 300,
      totalLatencyMs: 60,
    });

    const auditLines = (await readFile(auditFile, 'utf8')).trim().split('\n');
    assert.equal(auditLines.length, 2);
    const firstAudit = JSON.parse(auditLines[0] ?? '{}') as AuditEvent;
    const secondAudit = JSON.parse(auditLines[1] ?? '{}') as AuditEvent;
    assert.equal(firstAudit.toolName, 'runtime_version');
    assert.equal(firstAudit.decision, 'auto');
    assert.equal(firstAudit.error, false);
    assert.equal(secondAudit.toolName, 'write_file');
    assert.equal(secondAudit.decision, 'deny');
    assert.equal(secondAudit.error, true);

    failClosedAgent.reset();
    assert.deepEqual(failClosedAgent.getUsage(), {
      requests: 0,
      inputTokens: 0,
      outputTokens: 0,
      totalTokens: 0,
      totalLatencyMs: 0,
    });

    // 2. allow_once -> allow_session -> 自动放行 -> reset 清空授权后被 deny
    const requests: ApprovalRequest[] = [];
    const decisions = ['allow_once', 'allow_session', 'deny'] as const;
    let decisionIndex = 0;

    let writeCount = 0;
    const agent = new Agent(
      'chat',
      async (history) => {
        const last = history.at(-1);
        if (last?.role === 'tool') {
          return {
            text: String(last.content),
            calls: [],
            items: [{ role: 'assistant', content: String(last.content) }],
          };
        }
        writeCount++;
        return {
          text: '',
          calls: [
            {
              id: 'w-' + writeCount,
              name: 'write_file',
              args: { path: `f${writeCount}.txt`, content: `v${writeCount}` },
            },
          ],
          items: [{ role: 'assistant', content: 'write' }],
        };
      },
      {
        workspaceRoot: workspace,
        approver: (request) => {
          requests.push(request);
          return decisions[decisionIndex++] ?? 'deny';
        },
        auditLogger: createJsonlAuditLogger(auditFile),
      },
    );

    await agent.send('写 1');
    assert.equal(requests.length, 1);
    assert.equal(await readFile(path.join(workspace, 'f1.txt'), 'utf8'), 'v1');

    await agent.send('写 2');
    assert.equal(requests.length, 2);
    assert.equal(await readFile(path.join(workspace, 'f2.txt'), 'utf8'), 'v2');

    await agent.send('写 3');
    assert.equal(requests.length, 2);
    assert.equal(await readFile(path.join(workspace, 'f3.txt'), 'utf8'), 'v3');

    agent.reset();
    const deniedReply = await agent.send('写 4');
    assert.equal(requests.length, 3);
    assert.match(deniedReply, /用户拒绝了本次工具调用（write_file）/);
    await assert.rejects(access(path.join(workspace, 'f4.txt')));

    const allAudits = (await readFile(auditFile, 'utf8'))
      .trim()
      .split('\n')
      .map((line) => JSON.parse(line) as AuditEvent);
    assert.deepEqual(
      allAudits.slice(2).map((e) => [e.decision, e.error]),
      [
        ['allow_once', false],
        ['allow_session', false],
        ['allow_session', false],
        ['deny', true],
      ],
    );
  });
});

await test('官方 OpenAI SDK（Chat Completions）：非流式、流式、工具调用与用量', async () => {
  await withTempWorkspace(async (workspace) => {
    let callCount = 0;
    await withMockServer(
      (req, res, payload) => {
        assert.equal(req.url, '/v1/chat/completions');
        assert.equal((payload.tools as unknown[]).length, 6);
        callCount++;

        if (payload.stream === true) {
          assert.deepEqual(payload.stream_options, { include_usage: true });
          res.writeHead(200, { 'Content-Type': 'text/event-stream' });
          if (callCount === 3) {
            const chunks = [
              {
                id: 'c-s1',
                object: 'chat.completion.chunk',
                created: 1,
                model: 'test-model',
                choices: [{
                  index: 0,
                  delta: {
                    role: 'assistant',
                    tool_calls: [{ index: 0, id: 'tc-stream', type: 'function', function: { name: 'runtime_', arguments: '{' } }],
                  },
                  finish_reason: null,
                }],
              },
              {
                id: 'c-s1',
                object: 'chat.completion.chunk',
                created: 1,
                model: 'test-model',
                choices: [{
                  index: 0,
                  delta: {
                    tool_calls: [{ index: 0, function: { name: 'version', arguments: '}' } }],
                  },
                  finish_reason: 'tool_calls',
                }],
              },
              {
                id: 'c-s1',
                object: 'chat.completion.chunk',
                created: 1,
                model: 'test-model',
                choices: [],
                usage: { prompt_tokens: 40, completion_tokens: 10, total_tokens: 50 },
              },
            ];
            for (const chunk of chunks) {
              res.write('data: ' + JSON.stringify(chunk) + '\n\n');
            }
            res.end('data: [DONE]\n\n');
            return;
          }

          const messages = payload.messages as Item[];
          const toolContent = String(messages.at(-1)?.content ?? '');
          const textChunks = [
            {
              id: 'c-s2',
              object: 'chat.completion.chunk',
              created: 1,
              model: 'test-model',
              choices: [{ index: 0, delta: { role: 'assistant', content: '版本=' }, finish_reason: null }],
            },
            {
              id: 'c-s2',
              object: 'chat.completion.chunk',
              created: 1,
              model: 'test-model',
              choices: [{ index: 0, delta: { content: toolContent }, finish_reason: 'stop' }],
            },
            {
              id: 'c-s2',
              object: 'chat.completion.chunk',
              created: 1,
              model: 'test-model',
              choices: [],
              usage: { prompt_tokens: 60, completion_tokens: 15, total_tokens: 75 },
            },
          ];
          for (const chunk of textChunks) {
            res.write('data: ' + JSON.stringify(chunk) + '\n\n');
          }
          res.end('data: [DONE]\n\n');
          return;
        }

        res.writeHead(200, { 'Content-Type': 'application/json' });
        if (callCount === 1) {
          res.end(
            JSON.stringify({
              id: 'c-1',
              object: 'chat.completion',
              created: 1,
              model: 'test-model',
              choices: [{
                index: 0,
                message: {
                  role: 'assistant',
                  content: null,
                  tool_calls: [{ id: 'tc-1', type: 'function', function: { name: 'runtime_version', arguments: '{}' } }],
                },
                finish_reason: 'tool_calls',
              }],
              usage: { prompt_tokens: 20, completion_tokens: 5, total_tokens: 25 },
            }),
          );
          return;
        }
        const messages = payload.messages as Item[];
        const toolContent = String(messages.at(-1)?.content ?? '');
        res.end(
          JSON.stringify({
            id: 'c-2',
            object: 'chat.completion',
            created: 1,
            model: 'test-model',
            choices: [{
              index: 0,
              message: { role: 'assistant', content: 'NonStream:' + toolContent },
              finish_reason: 'stop',
            }],
            usage: { prompt_tokens: 30, completion_tokens: 8, total_tokens: 38 },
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
          }),
          { workspaceRoot: workspace },
        );

        const nonStream = await agent.send('查版本');
        assert.equal(nonStream, 'NonStream:' + process.versions.node);

        const streamed: string[] = [];
        const streamReply = await agent.send('流式查版本', (part) => {
          streamed.push(part);
        });
        assert.equal(streamReply, '版本=' + process.versions.node);
        assert.deepEqual(streamed, ['版本=', process.versions.node]);

        const usage = agent.getUsage();
        assert.equal(usage.requests, 4);
        assert.equal(usage.inputTokens, 150);
        assert.equal(usage.outputTokens, 38);
        assert.equal(usage.totalTokens, 188);
      },
    );
  });
});

await test('官方 OpenAI SDK（Responses API）：非流式、流式、工具调用与用量', async () => {
  await withTempWorkspace(async (workspace) => {
    let callCount = 0;
    await withMockServer(
      (req, res, payload) => {
        assert.equal(req.url, '/v1/responses');
        assert.equal((payload.tools as unknown[]).length, 6);
        callCount++;

        if (payload.stream === true) {
          res.writeHead(200, { 'Content-Type': 'text/event-stream' });
          const events = [
            { type: 'response.output_text.delta', delta: '流式:' },
            { type: 'response.output_text.delta', delta: 'OK' },
            {
              type: 'response.completed',
              response: {
                id: 'resp-s1',
                object: 'response',
                status: 'completed',
                output: [
                  {
                    type: 'message',
                    id: 'm1',
                    role: 'assistant',
                    status: 'completed',
                    content: [{ type: 'output_text', text: '流式:OK', annotations: [] }],
                  },
                ],
                usage: { input_tokens: 50, output_tokens: 12, total_tokens: 62 },
              },
            },
          ];
          for (const event of events) {
            res.write(`event: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`);
          }
          res.end();
          return;
        }

        res.writeHead(200, { 'Content-Type': 'application/json' });
        if (callCount === 1) {
          res.end(
            JSON.stringify({
              id: 'resp-1',
              object: 'response',
              status: 'completed',
              output: [
                {
                  type: 'function_call',
                  id: 'fc-1',
                  call_id: 'call-1',
                  name: 'runtime_version',
                  arguments: '{}',
                },
              ],
              usage: { input_tokens: 25, output_tokens: 7, total_tokens: 32 },
            }),
          );
          return;
        }
        const input = payload.input as Item[];
        const toolOut = String(input.at(-1)?.output ?? '');
        res.end(
          JSON.stringify({
            id: 'resp-2',
            object: 'response',
            status: 'completed',
            output: [
              {
                type: 'message',
                id: 'm2',
                role: 'assistant',
                status: 'completed',
                content: [{ type: 'output_text', text: 'Resp:' + toolOut, annotations: [] }],
              },
            ],
            usage: { input_tokens: 35, output_tokens: 9, total_tokens: 44 },
          }),
        );
      },
      async (baseUrl) => {
        const agent = new Agent(
          'responses',
          client('responses', {
            baseURL: baseUrl + '/v1',
            apiKey: 'test-key',
            model: 'test-model',
            maxRetries: 0,
          }),
          { workspaceRoot: workspace },
        );

        const first = await agent.send('查版本');
        assert.equal(first, 'Resp:' + process.versions.node);

        const streamed: string[] = [];
        const second = await agent.send('流式回答', (part) => {
          streamed.push(part);
        });
        assert.equal(second, '流式:OK');
        assert.deepEqual(streamed, ['流式:', 'OK']);

        const usage = agent.getUsage();
        assert.equal(usage.requests, 3);
        assert.equal(usage.inputTokens, 110);
        assert.equal(usage.outputTokens, 28);
        assert.equal(usage.totalTokens, 138);
      },
    );
  });
});

await test('官方 Anthropic SDK（Messages API）：非流式、流式、工具调用与用量', async () => {
  await withTempWorkspace(async (workspace) => {
    let callCount = 0;
    await withMockServer(
      (req, res, payload) => {
        assert.equal(req.url, '/v1/messages');
        assert.equal((payload.tools as unknown[]).length, 6);
        callCount++;

        if (payload.stream === true) {
          res.writeHead(200, { 'Content-Type': 'text/event-stream' });
          const writeSse = (event: string, data: unknown): void => {
            res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
          };
          if (callCount === 3) {
            writeSse('message_start', {
              type: 'message_start',
              message: {
                id: 'msg-s1',
                type: 'message',
                role: 'assistant',
                model: 'test-claude',
                content: [],
                stop_reason: null,
                stop_sequence: null,
                usage: { input_tokens: 45, output_tokens: 1 },
              },
            });
            writeSse('content_block_start', {
              type: 'content_block_start',
              index: 0,
              content_block: { type: 'tool_use', id: 'tu-s1', name: 'runtime_version', input: {} },
            });
            writeSse('content_block_delta', {
              type: 'content_block_delta',
              index: 0,
              delta: { type: 'input_json_delta', partial_json: '{}' },
            });
            writeSse('content_block_stop', { type: 'content_block_stop', index: 0 });
            writeSse('message_delta', {
              type: 'message_delta',
              delta: { stop_reason: 'tool_use', stop_sequence: null },
              usage: { output_tokens: 11 },
            });
            writeSse('message_stop', { type: 'message_stop' });
            res.end();
            return;
          }

          const messages = payload.messages as Item[];
          const lastBlocks = (messages.at(-1)?.content ?? []) as Item[];
          const toolResult = String(lastBlocks[0]?.content ?? '');
          writeSse('message_start', {
            type: 'message_start',
            message: {
              id: 'msg-s2',
              type: 'message',
              role: 'assistant',
              model: 'test-claude',
              content: [],
              stop_reason: null,
              stop_sequence: null,
              usage: { input_tokens: 55, output_tokens: 1 },
            },
          });
          writeSse('content_block_start', {
            type: 'content_block_start',
            index: 0,
            content_block: { type: 'text', text: '' },
          });
          writeSse('content_block_delta', {
            type: 'content_block_delta',
            index: 0,
            delta: { type: 'text_delta', text: 'Claude流式:' },
          });
          writeSse('content_block_delta', {
            type: 'content_block_delta',
            index: 0,
            delta: { type: 'text_delta', text: toolResult },
          });
          writeSse('content_block_stop', { type: 'content_block_stop', index: 0 });
          writeSse('message_delta', {
            type: 'message_delta',
            delta: { stop_reason: 'end_turn', stop_sequence: null },
            usage: { output_tokens: 19 },
          });
          writeSse('message_stop', { type: 'message_stop' });
          res.end();
          return;
        }

        res.writeHead(200, { 'Content-Type': 'application/json' });
        if (callCount === 1) {
          res.end(
            JSON.stringify({
              id: 'msg-1',
              type: 'message',
              role: 'assistant',
              model: 'test-claude',
              content: [{ type: 'tool_use', id: 'tu-1', name: 'runtime_version', input: {} }],
              stop_reason: 'tool_use',
              stop_sequence: null,
              usage: { input_tokens: 20, output_tokens: 10 },
            }),
          );
          return;
        }
        const messages = payload.messages as Item[];
        const lastBlocks = (messages.at(-1)?.content ?? []) as Item[];
        const toolResult = String(lastBlocks[0]?.content ?? '');
        res.end(
          JSON.stringify({
            id: 'msg-2',
            type: 'message',
            role: 'assistant',
            model: 'test-claude',
            content: [{ type: 'text', text: 'Claude:' + toolResult }],
            stop_reason: 'end_turn',
            stop_sequence: null,
            usage: { input_tokens: 30, output_tokens: 14 },
          }),
        );
      },
      async (baseUrl) => {
        const agent = new Agent(
          'anthropic',
          client('anthropic', {
            baseURL: baseUrl,
            apiKey: 'test-key',
            model: 'test-claude',
            maxRetries: 0,
          }),
          { workspaceRoot: workspace },
        );

        const nonStream = await agent.send('查版本');
        assert.equal(nonStream, 'Claude:' + process.versions.node);

        const streamed: string[] = [];
        const streamReply = await agent.send('流式查版本', (part) => {
          streamed.push(part);
        });
        assert.equal(streamReply, 'Claude流式:' + process.versions.node);
        assert.deepEqual(streamed, ['Claude流式:', process.versions.node]);

        const usage = agent.getUsage();
        assert.equal(usage.requests, 4);
        assert.equal(usage.inputTokens, 150);
        assert.equal(usage.outputTokens, 54);
        assert.equal(usage.totalTokens, 204);
      },
    );
  });
});

await test('resolveClientConfig：CLI / 环境变量 / 默认值优先级、云端密钥隔离与 URL 归一化', () => {
  const cloudEnv: NodeJS.ProcessEnv = {
    OPENAI_BASE_URL: 'https://cloud.openai.example/v1',
    OPENAI_MODEL: 'gpt-cloud',
    OPENAI_API_KEY: 'sk-cloud-openai',
    ANTHROPIC_BASE_URL: 'https://cloud.anthropic.example/v1',
    ANTHROPIC_MESSAGES_URL: 'https://legacy.anthropic.example/v1/messages',
    ANTHROPIC_MODEL: 'claude-cloud',
    ANTHROPIC_API_KEY: 'sk-cloud-anthropic',
  };

  // 1. --local 默认预设为 Splash，且与云端环境变量（含 API Key）严格隔离
  const splashChat = resolveClientConfig('chat', { local: true }, cloudEnv);
  assert.equal(splashChat.baseURL, DEFAULT_LOCAL_BASE_URL);
  assert.equal(splashChat.model, DEFAULT_LOCAL_MODEL);
  assert.equal(splashChat.apiKey, DEFAULT_LOCAL_API_KEY);

  const splashResponses = resolveClientConfig('responses', { local: true }, cloudEnv);
  assert.equal(splashResponses.baseURL, 'http://127.0.0.1:18354/v1');
  assert.equal(splashResponses.model, 'local/qwen4');
  assert.equal(splashResponses.apiKey, 'local');

  const splashAnthropic = resolveClientConfig('anthropic', { local: true }, cloudEnv);
  assert.equal(splashAnthropic.baseURL, 'http://127.0.0.1:18354');
  assert.equal(splashAnthropic.model, 'local/qwen4');
  assert.equal(splashAnthropic.apiKey, 'local');

  // 2. --local 模式下 LOCAL_* 环境变量优先于 Splash 默认值；空白字符串回退到默认值
  const ollamaEnv: NodeJS.ProcessEnv = {
    ...cloudEnv,
    LOCAL_BASE_URL: 'http://127.0.0.1:11434/v1/',
    LOCAL_MODEL: 'qwen2.5:14b',
    LOCAL_API_KEY: 'ollama-key',
  };
  const ollamaChat = resolveClientConfig('chat', { local: true }, ollamaEnv);
  assert.equal(ollamaChat.baseURL, 'http://127.0.0.1:11434/v1');
  assert.equal(ollamaChat.model, 'qwen2.5:14b');
  assert.equal(ollamaChat.apiKey, 'ollama-key');

  const ollamaAnthropic = resolveClientConfig('anthropic', { local: true }, ollamaEnv);
  assert.equal(ollamaAnthropic.baseURL, 'http://127.0.0.1:11434');
  assert.equal(ollamaAnthropic.model, 'qwen2.5:14b');
  assert.equal(ollamaAnthropic.apiKey, 'ollama-key');

  const blankLocalEnv: NodeJS.ProcessEnv = {
    ...cloudEnv,
    LOCAL_BASE_URL: '   ',
    LOCAL_MODEL: '',
    LOCAL_API_KEY: ' ',
  };
  const blankFallback = resolveClientConfig('chat', { local: true }, blankLocalEnv);
  assert.equal(blankFallback.baseURL, DEFAULT_LOCAL_BASE_URL);
  assert.equal(blankFallback.model, DEFAULT_LOCAL_MODEL);
  assert.equal(blankFallback.apiKey, DEFAULT_LOCAL_API_KEY);

  // 3. CLI / 显式参数优先于 LOCAL_* 环境变量
  const cliOverridesLocal = resolveClientConfig(
    'chat',
    {
      local: true,
      baseURL: 'http://127.0.0.1:1234/v1',
      model: 'qwen2.5-coder-7b',
      apiKey: 'lm-studio',
    },
    ollamaEnv,
  );
  assert.equal(cliOverridesLocal.baseURL, 'http://127.0.0.1:1234/v1');
  assert.equal(cliOverridesLocal.model, 'qwen2.5-coder-7b');
  assert.equal(cliOverridesLocal.apiKey, 'lm-studio');

  // 4. URL 归一化：裸主机自动补 /v1（OpenAI）、去掉末尾 /v1 或 /v1/messages（Anthropic）
  assert.equal(
    resolveClientConfig('chat', { local: true, baseURL: 'http://127.0.0.1:11434' }, {}).baseURL,
    'http://127.0.0.1:11434/v1',
  );
  assert.equal(
    resolveClientConfig('responses', { local: true, baseURL: 'http://127.0.0.1:8000/v1/responses/' }, {}).baseURL,
    'http://127.0.0.1:8000/v1',
  );
  assert.equal(
    resolveClientConfig('chat', { local: true, baseURL: 'http://127.0.0.1:18354/v1/chat/completions' }, {}).baseURL,
    'http://127.0.0.1:18354/v1',
  );
  assert.equal(
    resolveClientConfig('anthropic', { local: true, baseURL: 'http://127.0.0.1:1234/v1' }, {}).baseURL,
    'http://127.0.0.1:1234',
  );
  assert.equal(
    resolveClientConfig('anthropic', { local: true, baseURL: 'http://127.0.0.1:8000/v1/messages/' }, {}).baseURL,
    'http://127.0.0.1:8000',
  );
  assert.equal(
    resolveClientConfig('anthropic', { local: true, baseURL: 'https://proxy.example.com/anthropic/v1/messages' }, {}).baseURL,
    'https://proxy.example.com/anthropic',
  );

  // 5. 非 local 模式：CLI > 云端环境变量，且忽略 LOCAL_* 环境变量
  const mixedEnv: NodeJS.ProcessEnv = {
    ...cloudEnv,
    LOCAL_BASE_URL: 'http://127.0.0.1:11434/v1',
    LOCAL_MODEL: 'local-ignored',
    LOCAL_API_KEY: 'local-ignored',
  };
  const cloudChat = resolveClientConfig('chat', {}, mixedEnv);
  assert.equal(cloudChat.baseURL, 'https://cloud.openai.example/v1');
  assert.equal(cloudChat.model, 'gpt-cloud');
  assert.equal(cloudChat.apiKey, 'sk-cloud-openai');

  const cloudChatCli = resolveClientConfig(
    'chat',
    { baseURL: 'https://custom.openai.example/api/v1/', model: 'gpt-override' },
    mixedEnv,
  );
  assert.equal(cloudChatCli.baseURL, 'https://custom.openai.example/api/v1');
  assert.equal(cloudChatCli.model, 'gpt-override');

  const cloudAnthropic = resolveClientConfig('anthropic', {}, mixedEnv);
  assert.equal(cloudAnthropic.baseURL, 'https://cloud.anthropic.example');
  assert.equal(cloudAnthropic.model, 'claude-cloud');
  assert.equal(cloudAnthropic.apiKey, 'sk-cloud-anthropic');

  const legacyAnthropic = resolveClientConfig(
    'anthropic',
    {},
    {
      ANTHROPIC_MESSAGES_URL: 'https://legacy.anthropic.example/v1/messages',
      ANTHROPIC_MODEL: 'claude-legacy',
      ANTHROPIC_API_KEY: 'sk-legacy',
    },
  );
  assert.equal(legacyAnthropic.baseURL, 'https://legacy.anthropic.example');

  assert.throws(
    () => resolveClientConfig('chat', {}, { LOCAL_MODEL: 'x', LOCAL_API_KEY: 'y' }),
    /OPENAI_MODEL/,
  );
  assert.throws(
    () => resolveClientConfig('anthropic', {}, { LOCAL_MODEL: 'x', LOCAL_API_KEY: 'y' }),
    /ANTHROPIC_MODEL/,
  );
});

await test('Anthropic 本地模式自动剥离 /v1 并隔离云端密钥发送真实请求', async () => {
  const prevAnthropicKey = process.env.ANTHROPIC_API_KEY;
  process.env.ANTHROPIC_API_KEY = 'sk-ant-should-not-leak';
  try {
    await withMockServer(
      (req, res, payload) => {
        assert.equal(req.url, '/v1/messages');
        assert.equal(req.headers.authorization, 'Bearer local');
        assert.equal(req.headers['x-api-key'], undefined);
        assert.equal(payload.model, 'local/custom-model');
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            id: 'msg-local',
            type: 'message',
            role: 'assistant',
            model: 'local/custom-model',
            content: [{ type: 'text', text: 'ok-local' }],
            stop_reason: 'end_turn',
            stop_sequence: null,
            usage: { input_tokens: 5, output_tokens: 2 },
          }),
        );
      },
      async (baseUrl) => {
        const complete = client('anthropic', {
          local: true,
          baseURL: baseUrl + '/v1',
          model: 'local/custom-model',
          maxRetries: 0,
        });
        const reply = await complete([{ role: 'user', content: 'ping' }]);
        assert.equal(reply.text, 'ok-local');
      },
    );
  } finally {
    if (prevAnthropicKey === undefined) {
      delete process.env.ANTHROPIC_API_KEY;
    } else {
      process.env.ANTHROPIC_API_KEY = prevAnthropicKey;
    }
  }
});

await test('官方 SDK 错误被格式化为友好的 APIError 信息', async () => {
  await withMockServer(
    (_req, res) => {
      res.writeHead(401, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: { type: 'authentication_error', message: 'invalid api key' } }));
    },
    async (baseUrl) => {
      const openaiClient = client('chat', {
        baseURL: baseUrl + '/v1',
        apiKey: 'bad-key',
        model: 'test-model',
        maxRetries: 0,
      });
      await assert.rejects(
        openaiClient([{ role: 'user', content: 'hi' }]),
        /OpenAI API 错误 \[401\/authentication_error\]/,
      );

      const anthropicClient = client('anthropic', {
        baseURL: baseUrl,
        apiKey: 'bad-key',
        model: 'test-claude',
        maxRetries: 0,
      });
      await assert.rejects(
        anthropicClient([{ role: 'user', content: 'hi' }]),
        /Anthropic API 错误 \[401\/authentication_error\]/,
      );
    },
  );
});

for (const protocol of ['chat', 'responses', 'anthropic'] as const) {
  await test('Splash ' + protocol, { skip: process.env.SPLASH_TEST !== '1' }, async () => {
    let complete = client(protocol, { local: true });
    let verified = false;
    const agent = new Agent(protocol, (history, emit) => {
      const last = history.at(-1);
      if (last) {
        const firstBlock = Array.isArray(last.content) ? last.content[0] : last;
        if (firstBlock && typeof firstBlock === 'object') {
          const result = firstBlock as Item;
          const isToolResult =
            result.role === 'tool' ||
            result.type === 'function_call_output' ||
            result.type === 'tool_result';
          if (isToolResult && (result.content ?? result.output) === process.versions.node) {
            verified = true;
          }
        }
      }
      return complete(history, emit);
    });

    let pieces: string[] = [];
    const first = await agent.send('记住项目代号 MANGO-725。只回复已记住项目代号。', (part) => {
      pieces.push(part);
    });
    assert.ok(pieces.length > 1 && pieces.join('').endsWith(first));

    pieces = [];
    complete = client(protocol, { local: true, requireTool: true });
    await agent.send(
      '请立即调用名为 runtime_version 的工具，参数是 {}。只回答工具实际返回的版本字符串，禁止推测。',
      (part) => {
        pieces.push(part);
      },
    );
    assert.ok(verified, '没有收到真实工具结果');
    assert.ok(pieces.join('').includes(process.versions.node));

    complete = client(protocol, { local: true });
    assert.match(await agent.send('仅回答最初的项目代号。'), /MANGO-725/);
  });
}
