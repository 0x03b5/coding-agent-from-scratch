import { strict as assert } from 'node:assert';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import test from 'node:test';
import { Agent, execute, MAX_STEPS, type Item } from './agent.ts';
import { createAnthropicClient } from './client.ts';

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

await test('直接回答：不触发工具调用时一步结束', async () => {
  let seenMessages = 0;
  const agent = new Agent(async (messages) => {
    seenMessages = messages.length;
    return {
      text: '你好，这是直接回答。',
      calls: [],
      items: [{ role: 'assistant', content: [{ type: 'text', text: '你好，这是直接回答。' }] }],
    };
  });

  const answer = await agent.send('打个招呼');
  assert.equal(answer, '你好，这是直接回答。');
  assert.equal(seenMessages, 1);
});

await test('多工具调用：按 tool_use_id 准确回填全部结果', async () => {
  let step = 0;
  const agent = new Agent(async (messages) => {
    step++;
    if (step === 1) {
      return {
        text: '',
        calls: [
          { id: 'call-ver', name: 'command', args: { command: 'runtime_version' } },
          { id: 'call-ls', name: 'command', args: { command: 'list_files' } },
        ],
        items: [{ role: 'assistant', content: [{ type: 'text', text: '调用两个工具' }] }],
      };
    }

    const last = messages.at(-1);
    const blocks = Array.isArray(last?.content) ? (last.content as Item[]) : [];
    assert.equal(blocks.length, 2);
    assert.equal(blocks[0]?.type, 'tool_result');
    assert.equal(blocks[0]?.tool_use_id, 'call-ver');
    assert.equal(blocks[0]?.content, process.versions.node);
    assert.equal(blocks[0]?.is_error, false);

    assert.equal(blocks[1]?.type, 'tool_result');
    assert.equal(blocks[1]?.tool_use_id, 'call-ls');
    assert.equal(blocks[1]?.is_error, false);
    assert.match(String(blocks[1]?.content), /agent\.ts/);

    const text = `版本=${String(blocks[0]?.content)}`;
    return { text, calls: [], items: [{ role: 'assistant', content: [{ type: 'text', text }] }] };
  });

  const answer = await agent.send('查询版本并列出文件');
  assert.equal(answer, `版本=${process.versions.node}`);
  assert.equal(step, 2);
});

await test('未知工具与非法参数会拦截并回填错误给模型', async () => {
  await assert.rejects(execute({ id: '1', name: 'shell', args: { command: 'ls' } }));
  await assert.rejects(execute({ id: '2', name: 'command', args: { command: 'rm -rf /' } }));

  let step = 0;
  const agent = new Agent(async (messages) => {
    step++;
    if (step === 1) {
      return {
        text: '',
        calls: [{ id: 'bad-1', name: 'command', args: { command: 'not_allowed' } }],
        items: [{ role: 'assistant', content: [] }],
      };
    }
    const last = messages.at(-1);
    const blocks = Array.isArray(last?.content) ? (last.content as Item[]) : [];
    assert.equal(blocks[0]?.tool_use_id, 'bad-1');
    assert.equal(blocks[0]?.is_error, true);
    assert.match(String(blocks[0]?.content), /工具执行失败/);
    return {
      text: '工具调用被拒绝，已改用文字说明。',
      calls: [],
      items: [{ role: 'assistant', content: [] }],
    };
  });

  assert.equal(await agent.send('测试非法工具'), '工具调用被拒绝，已改用文字说明。');
});

await test('达到最大循环步数上限时报错停止', async () => {
  const endlessCall = { id: 'loop', name: 'command', args: { command: 'runtime_version' } };
  const agent = new Agent(async () => ({
    text: '',
    calls: [endlessCall],
    items: [{ role: 'assistant', content: [] }],
  }));

  await assert.rejects(agent.send('一直循环'), new RegExp(String(MAX_STEPS)));
});

await test('Anthropic HTTP 客户端：校验请求体、工具回环以及 max_tokens 拒绝', async () => {
  let requestCount = 0;
  await withMockServer(
    (req, res, payload) => {
      assert.equal(req.url, '/v1/messages');
      assert.equal(req.headers['anthropic-version'], '2023-06-01');
      assert.equal(req.headers['x-api-key'], 'test-key');
      assert.equal(payload.model, 'test-claude');
      assert.equal((payload.tools as unknown[]).length, 1);

      requestCount++;
      res.writeHead(200, { 'Content-Type': 'application/json' });

      if (requestCount === 1) {
        res.end(
          JSON.stringify({
            id: 'msg-1',
            type: 'message',
            role: 'assistant',
            content: [
              { type: 'tool_use', id: 'tu-1', name: 'command', input: { command: 'runtime_version' } },
            ],
            stop_reason: 'tool_use',
          }),
        );
        return;
      }

      if (requestCount === 2) {
        const messages = payload.messages as Item[];
        const last = messages.at(-1);
        const blocks = Array.isArray(last?.content) ? (last.content as Item[]) : [];
        const version = String(blocks[0]?.content ?? '');
        res.end(
          JSON.stringify({
            id: 'msg-2',
            type: 'message',
            role: 'assistant',
            content: [{ type: 'text', text: 'HTTP版本:' + version }],
            stop_reason: 'end_turn',
          }),
        );
        return;
      }

      // 第 3 次请求返回 stop_reason='max_tokens'，验证客户端会拒绝不完整回复。
      res.end(
        JSON.stringify({
          id: 'msg-3',
          type: 'message',
          role: 'assistant',
          content: [{ type: 'text', text: '被截断的回复...' }],
          stop_reason: 'max_tokens',
        }),
      );
    },
    async (baseUrl) => {
      const complete = createAnthropicClient(false, {
        url: baseUrl + '/v1/messages',
        apiKey: 'test-key',
        model: 'test-claude',
      });
      const agent = new Agent(complete);

      const answer = await agent.send('查版本');
      assert.equal(answer, 'HTTP版本:' + process.versions.node);

      await assert.rejects(agent.send('触发截断'), /stop_reason=max_tokens/);
    },
  );
});
