import { strict as assert } from 'node:assert';
import { access, mkdir, mkdtemp, readFile, rm, symlink, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { Readable } from 'node:stream';
import test from 'node:test';
import { Agent, MAX_STEPS, type ApprovalRequest, type Item } from './agent.ts';
import { body, client, readStream } from './client.ts';
import { executeTool, resolveWorkspacePath, toolDefinitions } from './tools.ts';

async function withTempWorkspace(run: (workspaceDir: string, outsideDir: string) => Promise<void>): Promise<void> {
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

await test('拼接交错的工具参数，断流不执行', async () => {
  const fragment = (index: number, args: string) => ({
    index,
    id: String(index),
    function: { name: args === '{' ? 'read_file' : '', arguments: args },
  });
  const data = [
    { choices: [{ delta: { tool_calls: [fragment(0, '{'), fragment(1, '{')] } }] },
    {
      choices: [{
        delta: { tool_calls: [fragment(1, '"n":2}'), fragment(0, '"n":1}')] },
        finish_reason: 'tool_calls',
      }],
    },
  ].map((item) => 'data: ' + JSON.stringify(item) + '\r\n\r\n');

  const failOnText = () => {
    assert.fail('仅包含工具调用的流不应输出普通文本');
  };

  await assert.rejects(readStream('chat', Readable.from(data), failOnText));
  const reply = await readStream('chat', Readable.from([...data, 'data: [DONE]\n\n']), failOnText);
  assert.deepEqual(reply.calls.map((c) => c.args.n), [1, 2]);
});

await test('三种协议请求体均包含全部 6 个工具定义', () => {
  assert.equal(toolDefinitions.length, 6);
  for (const protocol of ['chat', 'responses', 'anthropic'] as const) {
    const payload = body(protocol, [], 'test-model', false);
    const tools = payload.tools as unknown[];
    assert.equal(tools.length, 6);
  }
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

await test('权限审批：allow_once、allow_session（含 reset 清空）与 deny', async () => {
  await withTempWorkspace(async (workspace) => {
    // 1. 默认 fail-closed：未配置 approver 时只读放行，写入被拒且不会落盘。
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
          };
        }
        const last = history.at(-1);
        const blocks = Array.isArray(last?.content) ? (last.content as Item[]) : [];
        assert.equal(blocks.length, 2);
        assert.equal(blocks[0]?.is_error, false);
        assert.equal(blocks[0]?.content, process.versions.node);
        assert.equal(blocks[1]?.is_error, true);
        assert.match(String(blocks[1]?.content), /用户拒绝了本次工具调用（write_file）/);
        return { text: '已处理拒绝', calls: [], items: [{ role: 'assistant', content: [] }] };
      },
      { workspaceRoot: workspace },
    );
    assert.equal(await failClosedAgent.send('测试默认拒绝'), '已处理拒绝');
    await assert.rejects(access(path.join(workspace, 'denied.txt')));

    // 2. allow_once -> 每次都问；allow_session -> 同会话自动放行；reset() -> 清空会话授权。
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
      },
    );

    // 第 1 次：allow_once -> 询问 1 次并写入 f1.txt
    await agent.send('写 1');
    assert.equal(requests.length, 1);
    assert.equal(await readFile(path.join(workspace, 'f1.txt'), 'utf8'), 'v1');

    // 第 2 次：allow_session -> 询问第 2 次并写入 f2.txt，记录会话授权
    await agent.send('写 2');
    assert.equal(requests.length, 2);
    assert.equal(await readFile(path.join(workspace, 'f2.txt'), 'utf8'), 'v2');

    // 第 3 次：已在 sessionApproved 中 -> 不再询问，直接写入 f3.txt
    await agent.send('写 3');
    assert.equal(requests.length, 2);
    assert.equal(await readFile(path.join(workspace, 'f3.txt'), 'utf8'), 'v3');

    // reset 清空会话授权后，第 4 次重新触发审批并被 deny -> 不写入 f4.txt
    agent.reset();
    const deniedReply = await agent.send('写 4');
    assert.equal(requests.length, 3);
    assert.match(deniedReply, /用户拒绝了本次工具调用（write_file）/);
    await assert.rejects(access(path.join(workspace, 'f4.txt')));
  });
});

for (const protocol of ['chat', 'responses', 'anthropic'] as const) {
  await test('Splash ' + protocol, { skip: process.env.SPLASH_TEST !== '1' }, async () => {
    let complete = client(protocol, true);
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
    complete = client(protocol, true, true);
    await agent.send(
      '请立即调用名为 runtime_version 的工具，参数是 {}。只回答工具实际返回的版本字符串，禁止推测。',
      (part) => {
        pieces.push(part);
      },
    );
    assert.ok(verified, '没有收到真实工具结果');
    assert.ok(pieces.join('').includes(process.versions.node));

    complete = client(protocol, true);
    assert.match(await agent.send('仅回答最初的项目代号。'), /MANGO-725/);
  });
}
