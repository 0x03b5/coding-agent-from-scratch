import { strict as assert } from 'node:assert';
import { Readable } from 'node:stream';
import test from 'node:test';
import { Agent, execute, type Item } from './agent.ts';
import { client, readStream } from './client.ts';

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

await test('白名单和循环上限', async () => {
  const call = { id: 'x', name: 'command', args: { command: 'denied' } };
  await assert.rejects(execute(call));

  const agent = new Agent('chat', async () => ({ text: '', calls: [call], items: [] }));
  await assert.rejects(agent.send('循环'), /8/);
});

await test('拼接交错的工具参数，断流不执行', async () => {
  const fragment = (index: number, args: string) => ({
    index,
    id: String(index),
    function: { name: args === '{' ? 'command' : '', arguments: args },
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
      '请立即调用名为 command 的工具，参数是 {"command":"runtime_version"}。只回答工具实际返回的版本字符串，禁止推测。',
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
