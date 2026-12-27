import { strict as assert } from 'node:assert';
import { mkdtemp, readdir, readFile, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { Agent, type Complete, type Item } from './agent.ts';
import {
  COMPACTION_ACK_TEXT,
  COMPACTION_SUMMARY_PREFIX,
  compactHistory,
  estimateTokens,
  groupTurns,
} from './context.ts';
import {
  generateSessionId,
  SESSION_SCHEMA_VERSION,
  SessionStore,
  validateSessionId,
  type SessionRecord,
} from './session.ts';

async function withTempDir(run: (dir: string) => Promise<void>): Promise<void> {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-s4-'));
  try {
    await run(dir);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

await test('sessionId 严格校验与路径遍历拦截', async () => {
  const valid = ['20261227-172000-a1b2', 'demo_session.v1-ok', 'A', 'a'.repeat(64)];
  for (const id of valid) {
    assert.equal(validateSessionId(id), id);
  }

  const generated = generateSessionId(new Date(2026, 11, 27, 17, 20, 0));
  assert.match(generated, /^20261227-172000-[0-9a-f]{4}$/);
  assert.equal(validateSessionId(generated), generated);

  const invalid = [
    '',
    '.',
    '..',
    '../evil',
    '..\\evil',
    'a/b',
    'a\\b',
    'foo..bar',
    'has space',
    '中文id',
    'a'.repeat(65),
  ];
  for (const badId of invalid) {
    assert.throws(() => validateSessionId(badId), /无效的 sessionId/);
  }

  await withTempDir(async (dir) => {
    const store = new SessionStore(dir);
    await assert.rejects(store.load('../evil'), /无效的 sessionId/);
    await assert.rejects(store.load('a/b'), /无效的 sessionId/);
    await assert.rejects(
      store.save({
        version: SESSION_SCHEMA_VERSION,
        sessionId: '../escape',
        protocol: 'chat',
        model: 'test',
        createdAt: '2026-12-27T00:00:00.000Z',
        updatedAt: '2026-12-27T00:00:00.000Z',
        history: [],
        usage: { requests: 0, inputTokens: 0, outputTokens: 0, totalTokens: 0, totalLatencyMs: 0 },
        compactions: 0,
      }),
      /无效的 sessionId/,
    );
  });
});

await test('SessionStore：save / load / list / findLatest 与原子写入', async () => {
  await withTempDir(async (dir) => {
    const store = new SessionStore(path.join(dir, 'sessions'));
    assert.deepEqual(await store.list(), []);
    assert.equal(await store.findLatest(), undefined);

    const older: SessionRecord = {
      version: SESSION_SCHEMA_VERSION,
      sessionId: 'sess-old',
      protocol: 'chat',
      model: 'local/qwen4',
      createdAt: '2026-12-27T08:00:00.000Z',
      updatedAt: '2026-12-27T08:01:00.000Z',
      history: [
        { role: 'user', content: '你好' },
        { role: 'assistant', content: '你好！' },
      ],
      usage: { requests: 1, inputTokens: 10, outputTokens: 5, totalTokens: 15, totalLatencyMs: 20 },
      compactions: 0,
    };
    const newer: SessionRecord = {
      version: SESSION_SCHEMA_VERSION,
      sessionId: 'sess-new',
      protocol: 'chat',
      model: 'local/qwen4',
      createdAt: '2026-12-27T09:00:00.000Z',
      updatedAt: '2026-12-27T09:05:00.000Z',
      history: [
        { role: 'user', content: '第一步' },
        { role: 'assistant', content: '完成' },
        { role: 'user', content: '第二步' },
        { role: 'assistant', content: '已继续' },
      ],
      usage: { requests: 2, inputTokens: 50, outputTokens: 25, totalTokens: 75, totalLatencyMs: 42 },
      compactions: 1,
    };

    await store.save(older);
    await store.save(newer);

    // 确认原子 rename 后无残留临时文件
    const entries = await readdir(store.getDir());
    assert.deepEqual(entries.sort(), ['sess-new.json', 'sess-old.json']);

    const loaded = await store.load('sess-old');
    assert.deepEqual(loaded, older);

    const summaries = await store.list();
    assert.deepEqual(summaries, [
      {
        sessionId: 'sess-new',
        updatedAt: '2026-12-27T09:05:00.000Z',
        messageCount: 4,
        totalTokens: 75,
        compactions: 1,
      },
      {
        sessionId: 'sess-old',
        updatedAt: '2026-12-27T08:01:00.000Z',
        messageCount: 2,
        totalTokens: 15,
        compactions: 0,
      },
    ]);

    const latest = await store.findLatest();
    assert.equal(latest?.sessionId, 'sess-new');
    assert.equal(latest?.compactions, 1);
  });
});

await test('跨实例恢复保留历史、用量与压缩计数，且 loadSession 清空会话授权', async () => {
  await withTempDir(async (dir) => {
    const store = new SessionStore(path.join(dir, 'sessions'));
    let approvalPrompts = 0;

    const model: Complete = async (history) => {
      const last = history.at(-1);
      if (last?.role === 'user' && typeof last.content === 'string' && last.content.includes('压缩为简洁')) {
        return {
          text: '摘要：已写入 file1.txt。',
          calls: [],
          items: [{ role: 'assistant', content: '摘要：已写入 file1.txt。' }],
          usage: { inputTokens: 20, outputTokens: 10, totalTokens: 30 },
          durationMs: 5,
        };
      }
      if (last?.role === 'user' && last.content === '写文件') {
        return {
          text: '',
          calls: [{ id: 'w1', name: 'write_file', args: { path: 'a.txt', content: 'ok' } }],
          items: [{ role: 'assistant', content: 'call write_file' }],
          usage: { inputTokens: 30, outputTokens: 10, totalTokens: 40 },
          durationMs: 10,
        };
      }
      const reply = `收到（历史条数=${history.length}）`;
      return {
        text: reply,
        calls: [],
        items: [{ role: 'assistant', content: reply }],
        usage: { inputTokens: 40, outputTokens: 15, totalTokens: 55 },
        durationMs: 12,
      };
    };

    const agent1 = new Agent('chat', model, {
      workspaceRoot: dir,
      sessionStore: store,
      sessionId: 'resume-demo',
      modelName: 'test-model',
      keepRecentTurns: 1,
      approver: () => {
        approvalPrompts++;
        return 'allow_session';
      },
    });

    await agent1.send('写文件');
    await agent1.send('第二轮');
    const comp = await agent1.compact();
    assert.equal(comp.compacted, true);
    assert.equal(approvalPrompts, 1);

    // 新 Agent 实例恢复，验证历史、usage、compactions 完整保留
    const agent2 = new Agent('chat', model, {
      workspaceRoot: dir,
      sessionStore: store,
      modelName: 'test-model',
      approver: () => {
        approvalPrompts++;
        return 'allow_session';
      },
    });
    const resumed = await agent2.resumeLatest();
    assert.equal(resumed?.sessionId, 'resume-demo');
    assert.deepEqual(agent2.getUsage(), agent1.getUsage());
    assert.equal(agent2.getContextStats().compactions, 1);
    assert.equal(agent2.getHistory().length, agent1.getHistory().length);

    // 验证 agent1 加载会话时清空 sessionApproved（再次写文件必须重新审批）
    await agent1.send('写文件');
    assert.equal(approvalPrompts, 1, '同一会话内 allow_session 应免审批');
    await agent1.loadSession('resume-demo');
    await agent1.send('写文件');
    assert.equal(approvalPrompts, 2, 'loadSession 后必须清空会话授权并重新触发审批');
  });
});

await test('失败回合完整回滚内存状态，且绝不覆盖磁盘上已保存的会话文件', async () => {
  await withTempDir(async (dir) => {
    const store = new SessionStore(path.join(dir, 'sessions'));
    let shouldFail = false;

    const model: Complete = async (history) => {
      if (shouldFail) {
        throw new Error('模拟网络中断');
      }
      const text = '成功回复:' + String(history.at(-1)?.content ?? '');
      return {
        text,
        calls: [],
        items: [{ role: 'assistant', content: text }],
        usage: { inputTokens: 100, outputTokens: 25, totalTokens: 125 },
        durationMs: 20,
      };
    };

    const agent = new Agent('chat', model, {
      workspaceRoot: dir,
      sessionStore: store,
      sessionId: 'rollback-check',
      modelName: 'test-model',
    });

    await agent.send('第一轮成功');
    const filePath = store.getFilePath('rollback-check');
    const diskBefore = await readFile(filePath, 'utf8');
    const usageBefore = agent.getUsage();
    const historyBefore = [...agent.getHistory()];

    shouldFail = true;
    await assert.rejects(agent.send('第二轮失败'), /模拟网络中断/);

    assert.deepEqual(agent.getHistory(), historyBefore);
    assert.deepEqual(agent.getUsage(), usageBefore);
    assert.equal(await readFile(filePath, 'utf8'), diskBefore);
  });
});

await test('estimateTokens 与 getContextStats 具备确定性与单调性', () => {
  assert.equal(estimateTokens([]), 0);

  const shortHistory: Item[] = [{ role: 'user', content: 'hi' }];
  const longHistory: Item[] = [
    { role: 'user', content: 'hi' },
    { role: 'assistant', content: '这是一段包含较多中文字符与技术细节的回复内容。'.repeat(5) },
  ];
  const t1 = estimateTokens(shortHistory);
  const t1Again = estimateTokens(shortHistory);
  const t2 = estimateTokens(longHistory);
  assert.equal(t1, t1Again);
  assert.ok(t1 > 0);
  assert.ok(t2 > t1);

  const agent = new Agent(
    'chat',
    async () => ({ text: 'ok', calls: [], items: [{ role: 'assistant', content: 'ok' }] }),
    { maxContextTokens: 1000 },
  );
  assert.deepEqual(agent.getContextStats(), {
    estimatedTokens: 0,
    maxContextTokens: 1000,
    utilizationPercent: 0,
    compactions: 0,
    messageCount: 0,
  });
});

await test('三种协议（chat / responses / anthropic）回合边界分组绝不拆分 tool_call 与 tool_result', async () => {
  // 1. Chat Completions 协议历史（2 个带工具回合 + 1 个普通回合）
  const chatHistory: Item[] = [
    { role: 'user', content: '第一轮查版本' },
    {
      role: 'assistant',
      content: null,
      tool_calls: [{ id: 'tc1', type: 'function', function: { name: 'runtime_version', arguments: '{}' } }],
    },
    { role: 'tool', tool_call_id: 'tc1', content: '24.24.0' },
    { role: 'assistant', content: '版本是 24.24.0' },
    { role: 'user', content: '第二轮读文件' },
    {
      role: 'assistant',
      content: null,
      tool_calls: [{ id: 'tc2', type: 'function', function: { name: 'read_file', arguments: '{"path":"a.txt"}' } }],
    },
    { role: 'tool', tool_call_id: 'tc2', content: '1: hello' },
    { role: 'assistant', content: '内容是 hello' },
    { role: 'user', content: '第三轮总结' },
    { role: 'assistant', content: '已完成' },
  ];
  const chatTurns = groupTurns(chatHistory);
  assert.equal(chatTurns.length, 3);
  assert.equal(chatTurns[0]?.length, 4);
  assert.equal(chatTurns[1]?.length, 4);
  assert.equal(chatTurns[2]?.length, 2);

  // 2. OpenAI Responses API 历史
  const responsesHistory: Item[] = [
    { role: 'user', content: '第一轮查版本' },
    { type: 'function_call', id: 'fc1', call_id: 'call-1', name: 'runtime_version', arguments: '{}' },
    { type: 'function_call_output', call_id: 'call-1', output: '24.24.0' },
    { type: 'message', role: 'assistant', content: [{ type: 'output_text', text: '版本 24.24.0' }] },
    { role: 'user', content: '第二轮列目录' },
    { type: 'function_call', id: 'fc2', call_id: 'call-2', name: 'list_files', arguments: '{}' },
    { type: 'function_call_output', call_id: 'call-2', output: 'README.md' },
    { type: 'message', role: 'assistant', content: [{ type: 'output_text', text: '有 README.md' }] },
    { role: 'user', content: '第三轮结束' },
    { type: 'message', role: 'assistant', content: [{ type: 'output_text', text: '好的' }] },
  ];
  const responsesTurns = groupTurns(responsesHistory);
  assert.equal(responsesTurns.length, 3);
  assert.equal(responsesTurns[0]?.length, 4);
  assert.equal(responsesTurns[1]?.length, 4);
  assert.equal(responsesTurns[2]?.length, 2);

  // 3. Anthropic Messages API 历史（注意 tool_result 是 role: 'user' 且 content 为数组！）
  const anthropicHistory: Item[] = [
    { role: 'user', content: '第一轮查版本' },
    { role: 'assistant', content: [{ type: 'tool_use', id: 'tu1', name: 'runtime_version', input: {} }] },
    { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'tu1', content: '24.24.0', is_error: false }] },
    { role: 'assistant', content: [{ type: 'text', text: '版本是 24.24.0' }] },
    { role: 'user', content: '第二轮读文件' },
    { role: 'assistant', content: [{ type: 'tool_use', id: 'tu2', name: 'read_file', input: { path: 'a.txt' } }] },
    { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'tu2', content: '1: hello', is_error: false }] },
    { role: 'assistant', content: [{ type: 'text', text: '内容是 hello' }] },
    { role: 'user', content: '第三轮继续' },
    { role: 'assistant', content: [{ type: 'text', text: '继续吧' }] },
  ];
  const anthropicTurns = groupTurns(anthropicHistory);
  assert.equal(anthropicTurns.length, 3);
  assert.equal(anthropicTurns[0]?.length, 4);
  assert.equal(anthropicTurns[1]?.length, 4);
  assert.equal(anthropicTurns[2]?.length, 2);

  const summarizer: Complete = async () => ({
    text: '已查询运行时版本 24.24.0。',
    calls: [],
    items: [{ role: 'assistant', content: '已查询运行时版本 24.24.0。' }],
  });

  // 对三种协议分别压缩（keepRecentTurns = 2），检查第 2 轮工具调用与结果完整成对保留
  for (const [name, hist] of [
    ['chat', chatHistory],
    ['responses', responsesHistory],
    ['anthropic', anthropicHistory],
  ] as const) {
    const out = await compactHistory(hist, summarizer, { keepRecentTurns: 2 });
    assert.equal(out.result.compacted, true, `${name} 应触发压缩`);
    assert.equal(out.result.mode, 'llm');
    assert.equal(out.result.summarizedTurns, 1);
    assert.equal(out.result.keptTurns, 2);
    assert.equal(out.history[0]?.role, 'user');
    assert.match(String(out.history[0]?.content), new RegExp('^' + COMPACTION_SUMMARY_PREFIX.replace(/[[\]]/g, '\\$&')));
    assert.equal(out.history[1]?.role, 'assistant');
    assert.equal(out.history[1]?.content, COMPACTION_ACK_TEXT);
    // 原第 2 轮（索引 4..7）和第 3 轮（索引 8..9）应逐项原样保留
    assert.deepEqual(out.history.slice(2), hist.slice(4));
  }

  // 验证 Anthropic 压缩后的角色严格交替（user -> assistant -> user -> assistant ...）
  const compactedAnthropic = await compactHistory(anthropicHistory, summarizer, { keepRecentTurns: 2 });
  for (let i = 1; i < compactedAnthropic.history.length; i++) {
    assert.notEqual(
      compactedAnthropic.history[i]?.role,
      compactedAnthropic.history[i - 1]?.role,
      `Anthropic 压缩后第 ${i} 条消息角色不应与前一条重复`,
    );
  }
});

await test('两级摘要降级：LLM 抛错、返回空文本或误触发工具调用时自动切换确定性兜底摘要', async () => {
  const history: Item[] = [
    { role: 'user', content: '帮我读取 README.md 并检查配置' },
    {
      role: 'assistant',
      content: null,
      tool_calls: [{ id: 'c1', type: 'function', function: { name: 'read_file', arguments: '{"path":"README.md"}' } }],
    },
    { role: 'tool', tool_call_id: 'c1', content: '1: # Coding Agent' },
    { role: 'assistant', content: '已检查 README.md，配置正常。' },
    { role: 'user', content: '最近一轮问题' },
    { role: 'assistant', content: '最近一轮回复' },
  ];

  const throwingModel: Complete = async () => {
    throw new Error('upstream 503');
  };
  const emptyModel: Complete = async () => ({
    text: '   ',
    calls: [],
    items: [],
  });
  const toolCallingModel: Complete = async () => ({
    text: '我先调用工具',
    calls: [{ id: 'bad', name: 'runtime_version', args: {} }],
    items: [],
  });

  for (const model of [throwingModel, emptyModel, toolCallingModel]) {
    const out = await compactHistory(history, model, { keepRecentTurns: 1 });
    assert.equal(out.result.compacted, true);
    assert.equal(out.result.mode, 'fallback');
    const summaryText = String(out.history[0]?.content ?? '');
    assert.ok(summaryText.startsWith(COMPACTION_SUMMARY_PREFIX));
    assert.match(summaryText, /读取 README\.md/);
    assert.match(summaryText, /read_file/);
    assert.match(summaryText, /配置正常/);
    assert.deepEqual(out.history.slice(2), history.slice(4));
  }
});

await test('自动压缩触发与手动 compact()（含无新回合时幂等跳过）', async () => {
  const seenLengths: number[] = [];
  let sawSummaryInModel = false;

  const model: Complete = async (history) => {
    const last = history.at(-1);
    if (
      history.length === 1 &&
      last?.role === 'user' &&
      typeof last.content === 'string' &&
      last.content.includes('压缩为简洁、准确的中文摘要')
    ) {
      return {
        text: '压缩摘要：此前讨论了较长背景材料。',
        calls: [],
        items: [{ role: 'assistant', content: '压缩摘要：此前讨论了较长背景材料。' }],
        usage: { inputTokens: 30, outputTokens: 12, totalTokens: 42 },
        durationMs: 4,
      };
    }

    seenLengths.push(history.length);
    if (
      typeof history[0]?.content === 'string' &&
      history[0].content.startsWith(COMPACTION_SUMMARY_PREFIX)
    ) {
      sawSummaryInModel = true;
    }
    const text = '回复：' + '这是一段占位回复内容。'.repeat(6);
    return {
      text,
      calls: [],
      items: [{ role: 'assistant', content: text }],
      usage: { inputTokens: 50, outputTokens: 20, totalTokens: 70 },
      durationMs: 5,
    };
  };

  // 设置较小预算（240 tokens，75% = 180 tokens），keepRecentTurns = 1，使第 3 轮自动触发压缩
  const agent = new Agent('chat', model, {
    maxContextTokens: 240,
    compactRatio: 0.75,
    keepRecentTurns: 1,
  });

  await agent.send('第一轮背景：' + '详情数据ABC。'.repeat(12));
  await agent.send('第二轮背景：' + '更多说明XYZ。'.repeat(12));
  await agent.send('第三轮提问');

  assert.equal(sawSummaryInModel, true, '超过 75% 阈值后应在送给模型前自动压缩');
  assert.ok(agent.getContextStats().compactions >= 1);

  // 立即手动压缩：当前仅剩 [摘要回合, 最近一轮]，应幂等跳过且不增加 compactions
  const countBefore = agent.getContextStats().compactions;
  const skipped = await agent.compact();
  assert.equal(skipped.compacted, false);
  assert.equal(skipped.mode, 'skipped');
  assert.equal(agent.getContextStats().compactions, countBefore);
  assert.ok(seenLengths.length === 3);
});
