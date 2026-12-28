import { strict as assert } from 'node:assert';
import { access, mkdtemp, readFile, realpath, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { PassThrough } from 'node:stream';
import test from 'node:test';
import {
  ACP_AGENT_INFO,
  ACP_PROTOCOL_VERSION,
  AcpServer,
  JSONRPC_INVALID_PARAMS,
  JSONRPC_METHOD_NOT_FOUND,
  JSONRPC_PARSE_ERROR,
  type AcpServerOptions,
} from './acp.ts';
import { Agent, TurnCancelledError, type Complete } from './agent.ts';
import { HELP_TEXT, parseCliArgs } from './main.ts';
import { SessionStore } from './session.ts';

type JsonRpcMessage = Record<string, unknown>;

async function withTempDir(run: (dir: string) => Promise<void>): Promise<void> {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-s7-'));
  try {
    await run(dir);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

async function fileExists(filePath: string): Promise<boolean> {
  try {
    await access(filePath);
    return true;
  } catch {
    return false;
  }
}

type PermissionHandler = (
  requestId: number,
  params: Record<string, unknown>,
) => Record<string, unknown> | null | Promise<Record<string, unknown> | null>;

type AcpHarness = {
  server: AcpServer;
  serverDone: Promise<void>;
  updates: Array<{ sessionId: string; update: Record<string, unknown> }>;
  permissionRequests: Array<{ id: number; params: Record<string, unknown> }>;
  errors: JsonRpcMessage[];
  stderrText: () => string;
  setPermissionHandler: (handler: PermissionHandler) => void;
  sendRaw: (line: string) => void;
  request: (method: string, params?: Record<string, unknown>) => Promise<JsonRpcMessage>;
  notify: (method: string, params?: Record<string, unknown>) => void;
  waitForPermissionRequest: (count?: number, timeoutMs?: number) => Promise<void>;
  waitForNullError: (timeoutMs?: number) => Promise<JsonRpcMessage>;
  shutdown: () => Promise<void>;
};

function createAcpHarness(
  options: Omit<AcpServerOptions, 'input' | 'output' | 'stderr'>,
): AcpHarness {
  const clientToServer = new PassThrough();
  const serverToClient = new PassThrough();
  const stderrStream = new PassThrough();

  let stderrBuf = '';
  stderrStream.on('data', (chunk: Buffer) => {
    stderrBuf += chunk.toString('utf8');
  });

  const server = new AcpServer({
    ...options,
    input: clientToServer,
    output: serverToClient,
    stderr: stderrStream,
  });

  const serverDone = server.start();

  const updates: Array<{ sessionId: string; update: Record<string, unknown> }> = [];
  const permissionRequests: Array<{ id: number; params: Record<string, unknown> }> = [];
  const errors: JsonRpcMessage[] = [];
  const pending = new Map<number, (msg: JsonRpcMessage) => void>();
  const permissionWaiters: Array<() => void> = [];
  const nullErrorWaiters: Array<(msg: JsonRpcMessage) => void> = [];
  let nextId = 0;

  let permissionHandler: PermissionHandler = () => ({
    outcome: { outcome: 'selected', optionId: 'reject_once' },
  });

  const rl = createInterface({ input: serverToClient, crlfDelay: Infinity });
  rl.on('line', (line) => {
    const trimmed = line.trim();
    if (!trimmed) {
      return;
    }
    const msg = JSON.parse(trimmed) as JsonRpcMessage;

    if (msg.method === 'session/update') {
      const params = msg.params as { sessionId: string; update: Record<string, unknown> };
      updates.push(params);
      return;
    }

    if (msg.method === 'session/request_permission' && typeof msg.id === 'number') {
      const params = (msg.params ?? {}) as Record<string, unknown>;
      const reqId = msg.id;
      permissionRequests.push({ id: reqId, params });
      for (const wake of permissionWaiters.splice(0)) {
        wake();
      }
      void Promise.resolve(permissionHandler(reqId, params)).then((reply) => {
        if (reply !== null && !clientToServer.destroyed && !clientToServer.writableEnded) {
          clientToServer.write(
            JSON.stringify({ jsonrpc: '2.0', id: reqId, result: reply }) + '\n',
          );
        }
      });
      return;
    }

    if (msg.id === null && msg.error !== undefined) {
      errors.push(msg);
      for (const wake of nullErrorWaiters.splice(0)) {
        wake(msg);
      }
      return;
    }

    if (typeof msg.id === 'number') {
      const resolver = pending.get(msg.id);
      if (resolver) {
        pending.delete(msg.id);
        resolver(msg);
      }
    }
  });

  const request = (method: string, params?: Record<string, unknown>): Promise<JsonRpcMessage> => {
    const id = ++nextId;
    return new Promise<JsonRpcMessage>((resolve) => {
      pending.set(id, resolve);
      const frame: Record<string, unknown> = { jsonrpc: '2.0', id, method };
      if (params !== undefined) {
        frame.params = params;
      }
      clientToServer.write(JSON.stringify(frame) + '\n');
    });
  };

  const notify = (method: string, params?: Record<string, unknown>): void => {
    const frame: Record<string, unknown> = { jsonrpc: '2.0', method };
    if (params !== undefined) {
      frame.params = params;
    }
    clientToServer.write(JSON.stringify(frame) + '\n');
  };

  const waitForPermissionRequest = async (count = 1, timeoutMs = 3000): Promise<void> => {
    if (permissionRequests.length >= count) {
      return;
    }
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => {
        reject(new Error(`等待第 ${count} 次权限请求超时`));
      }, timeoutMs);
      const check = (): void => {
        if (permissionRequests.length >= count) {
          clearTimeout(timer);
          resolve();
        } else {
          permissionWaiters.push(check);
        }
      };
      permissionWaiters.push(check);
    });
  };

  const waitForNullError = async (timeoutMs = 3000): Promise<JsonRpcMessage> => {
    if (errors.length > 0) {
      return errors[errors.length - 1]!;
    }
    return new Promise<JsonRpcMessage>((resolve, reject) => {
      const timer = setTimeout(() => {
        reject(new Error('等待 JSON-RPC 解析错误响应超时'));
      }, timeoutMs);
      nullErrorWaiters.push((msg) => {
        clearTimeout(timer);
        resolve(msg);
      });
    });
  };

  const shutdown = async (): Promise<void> => {
    clientToServer.end();
    await serverDone;
    rl.close();
  };

  return {
    server,
    serverDone,
    updates,
    permissionRequests,
    errors,
    stderrText: () => stderrBuf,
    setPermissionHandler: (handler) => {
      permissionHandler = handler;
    },
    sendRaw: (line) => {
      clientToServer.write(line + '\n');
    },
    request,
    notify,
    waitForPermissionRequest,
    waitForNullError,
    shutdown,
  };
}

await test('initialize 握手返回标准 ACP v1 能力与 Agent 元数据', async () => {
  await withTempDir(async (dir) => {
    const harness = createAcpHarness({
      defaultWorkspace: dir,
      createModel: () => async () => ({
        text: 'ok',
        calls: [],
        items: [{ role: 'assistant', content: 'ok' }],
      }),
    });

    try {
      const resp = await harness.request('initialize', {
        protocolVersion: 1,
        clientInfo: { name: 'test-client', version: '1.0.0' },
      });
      assert.equal(resp.jsonrpc, '2.0');
      assert.deepEqual(resp.result, {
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
      });
    } finally {
      await harness.shutdown();
    }
  });
});

await test('session/new 与 session/prompt：流式 agent_message_chunk、tool_call、tool_call_update、resource 上下文与 max_turn_requests', async () => {
  await withTempDir(async (dir) => {
    await writeFile(path.join(dir, 'hello.txt'), 'line-1\nline-2\n', 'utf8');

    const observedPrompts: string[] = [];
    const harness = createAcpHarness({
      defaultWorkspace: dir,
      maxSteps: 3,
      createModel: () => {
        let turnCall = 0;
        return async (history, emit) => {
          turnCall++;
          const firstUser = String(history[0]?.content ?? '');
          if (turnCall === 1) {
            observedPrompts.push(firstUser);
            return {
              text: '',
              calls: [{ id: 'tc-read-1', name: 'read_file', args: { path: 'hello.txt' } }],
              items: [{ role: 'assistant', content: '读取 hello.txt' }],
            };
          }
          if (turnCall === 2) {
            emit?.('第一段');
            emit?.('第二段');
            return {
              text: '第一段第二段',
              calls: [],
              items: [{ role: 'assistant', content: '第一段第二段' }],
            };
          }
          // 第三次及之后模拟一直调用工具，触发 max_turn_requests
          return {
            text: '',
            calls: [{ id: `loop-${turnCall}`, name: 'runtime_version', args: {} }],
            items: [{ role: 'assistant', content: '' }],
          };
        };
      },
    });

    try {
      const newResp = await harness.request('session/new', { cwd: dir });
      const sessionId = (newResp.result as { sessionId: string }).sessionId;
      assert.ok(sessionId.length > 0);

      const promptResp = await harness.request('session/prompt', {
        sessionId,
        prompt: [
          { type: 'text', text: '请读取文件' },
          { type: 'resource', resource: { uri: 'file:///hello.txt', text: '附加资源内容' } },
        ],
      });
      assert.deepEqual(promptResp.result, { stopReason: 'end_turn' });
      assert.match(observedPrompts[0] ?? '', /请读取文件/);
      assert.match(observedPrompts[0] ?? '', /file:\/\/\/hello\.txt/);
      assert.match(observedPrompts[0] ?? '', /附加资源内容/);

      const toolCallUpdates = harness.updates
        .filter((u) => u.sessionId === sessionId)
        .map((u) => u.update);

      const toolStart = toolCallUpdates.find((u) => u.sessionUpdate === 'tool_call');
      assert.ok(toolStart, '应收到 tool_call 通知');
      assert.equal(toolStart.toolCallId, 'tc-read-1');
      assert.equal(toolStart.name, 'read_file');
      assert.equal(toolStart.kind, 'read');
      assert.equal(toolStart.status, 'pending');
      assert.deepEqual(toolStart.rawInput, { path: 'hello.txt' });

      const toolEnd = toolCallUpdates.find((u) => u.sessionUpdate === 'tool_call_update');
      assert.ok(toolEnd, '应收到 tool_call_update 通知');
      assert.equal(toolEnd.toolCallId, 'tc-read-1');
      assert.equal(toolEnd.status, 'completed');
      const endContent = toolEnd.content as Array<{
        type: string;
        content: { type: string; text: string };
      }>;
      assert.match(endContent[0]?.content.text ?? '', /1: line-1/);

      const textChunks = toolCallUpdates
        .filter((u) => u.sessionUpdate === 'agent_message_chunk')
        .map((u) => (u.content as { text: string }).text);
      assert.deepEqual(textChunks, ['第一段', '第二段']);

      // 验证防御性支持纯字符串 prompt + 达到步数上限返回 max_turn_requests
      const maxResp = await harness.request('session/prompt', {
        sessionId,
        prompt: '无限循环触发上限',
      });
      assert.deepEqual(maxResp.result, { stopReason: 'max_turn_requests' });
    } finally {
      await harness.shutdown();
    }
  });
});

await test('双向权限审批：allow_once、allow_always 免复审、reject_once / cancelled / 未知 optionId / 超时严格 fail-closed', async () => {
  await withTempDir(async (dir) => {
    const createWriteModel = (): Complete => {
      let step = 0;
      return async (history) => {
        step++;
        const last = history.at(-1);
        if (last?.role === 'user' && typeof last.content === 'string') {
          const targetFile = last.content.trim();
          return {
            text: '',
            calls: [
              {
                id: `w-${step}`,
                name: 'write_file',
                args: { path: targetFile, content: `content-of-${targetFile}` },
              },
            ],
            items: [{ role: 'assistant', content: `write ${targetFile}` }],
          };
        }
        const toolResult = String(last?.content ?? '');
        return {
          text: `result:${toolResult}`,
          calls: [],
          items: [{ role: 'assistant', content: `result:${toolResult}` }],
        };
      };
    };

    const harness = createAcpHarness({
      defaultWorkspace: dir,
      permissionTimeoutMs: 120,
      createModel: createWriteModel,
    });

    try {
      const s1 = ((await harness.request('session/new', { cwd: dir })).result as { sessionId: string })
        .sessionId;

      // 1. allow_once：允许本次写入，下一次同名工具仍会重新询问
      harness.setPermissionHandler((_id, params) => {
        const options = params.options as Array<{ optionId: string; kind: string }>;
        assert.deepEqual(
          options.map((o) => o.optionId),
          ['allow_once', 'allow_always', 'reject_once'],
        );
        return { outcome: { outcome: 'selected', optionId: 'allow_once' } };
      });
      const r1 = await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'once-1.txt' }],
      });
      assert.deepEqual(r1.result, { stopReason: 'end_turn' });
      assert.equal(await readFile(path.join(dir, 'once-1.txt'), 'utf8'), 'content-of-once-1.txt');
      assert.equal(harness.permissionRequests.length, 1);

      // 2. reject_once：fail-closed，文件绝不能写入
      harness.setPermissionHandler(() => ({
        outcome: { outcome: 'selected', optionId: 'reject_once' },
      }));
      await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'rejected.txt' }],
      });
      assert.equal(await fileExists(path.join(dir, 'rejected.txt')), false);
      assert.equal(harness.permissionRequests.length, 2);

      // 3. outcome: cancelled：fail-closed
      harness.setPermissionHandler(() => ({
        outcome: { outcome: 'cancelled' },
      }));
      await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'cancelled-perm.txt' }],
      });
      assert.equal(await fileExists(path.join(dir, 'cancelled-perm.txt')), false);
      assert.equal(harness.permissionRequests.length, 3);

      // 4. 未知 optionId：fail-closed
      harness.setPermissionHandler(() => ({
        outcome: { outcome: 'selected', optionId: 'allow_everything_magic' },
      }));
      await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'unknown-opt.txt' }],
      });
      assert.equal(await fileExists(path.join(dir, 'unknown-opt.txt')), false);
      assert.equal(harness.permissionRequests.length, 4);

      // 5. 超时无响应（返回 null 不回包）：fail-closed
      harness.setPermissionHandler(() => null);
      await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'timeout.txt' }],
      });
      assert.equal(await fileExists(path.join(dir, 'timeout.txt')), false);
      assert.equal(harness.permissionRequests.length, 5);

      // 6. allow_always：首次询问后，本会话第二次调用 write_file 跳过审批直接写入
      harness.setPermissionHandler(() => ({
        outcome: { outcome: 'selected', optionId: 'allow_always' },
      }));
      await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'always-1.txt' }],
      });
      assert.equal(harness.permissionRequests.length, 6);
      assert.equal(
        await readFile(path.join(dir, 'always-1.txt'), 'utf8'),
        'content-of-always-1.txt',
      );

      await harness.request('session/prompt', {
        sessionId: s1,
        prompt: [{ type: 'text', text: 'always-2.txt' }],
      });
      assert.equal(harness.permissionRequests.length, 6, 'allow_always 后第二次调用不应再次弹窗');
      assert.equal(
        await readFile(path.join(dir, 'always-2.txt'), 'utf8'),
        'content-of-always-2.txt',
      );
    } finally {
      await harness.shutdown();
    }
  });
});

await test('session/list 与 session/load 跨全新 AcpServer 实例恢复历史、回放消息并继续多轮对话', async () => {
  await withTempDir(async (dir) => {
    const resolvedDir = await realpath(dir);
    const sessionDir = path.join(dir, '.agent', 'sessions');

    const makeEchoModel = (): Complete => async (history, emit) => {
      const lastUser = String(history.at(-1)?.content ?? '');
      const reply = `回复(${history.length}条): ${lastUser}`;
      emit?.(reply);
      return {
        text: reply,
        calls: [],
        items: [{ role: 'assistant', content: reply }],
      };
    };

    // 实例 1：新建会话并完成第一轮对话
    let savedSessionId = '';
    const server1 = createAcpHarness({
      defaultWorkspace: dir,
      sessionDir,
      createModel: makeEchoModel,
    });
    try {
      const newResp = await server1.request('session/new', { cwd: dir });
      savedSessionId = (newResp.result as { sessionId: string }).sessionId;
      const p1 = await server1.request('session/prompt', {
        sessionId: savedSessionId,
        prompt: [{ type: 'text', text: '第一轮问题：请记住代号 ALPHA' }],
      });
      assert.deepEqual(p1.result, { stopReason: 'end_turn' });
    } finally {
      await server1.shutdown();
    }

    // 实例 2：全新 AcpServer，读取磁盘会话列表、加载回放并继续对话
    const server2 = createAcpHarness({
      defaultWorkspace: dir,
      sessionDir,
      createModel: makeEchoModel,
    });
    try {
      const listResp = await server2.request('session/list', {});
      const sessions = (
        listResp.result as {
          sessions: Array<{ sessionId: string; cwd: string; title: string; updatedAt: string }>;
        }
      ).sessions;
      assert.equal(sessions.length, 1);
      assert.equal(sessions[0]?.sessionId, savedSessionId);
      assert.equal(sessions[0]?.cwd, resolvedDir);
      assert.match(sessions[0]?.title ?? '', /第一轮问题/);
      assert.ok((sessions[0]?.updatedAt ?? '').length > 0);

      const loadResp = await server2.request('session/load', { sessionId: savedSessionId });
      assert.deepEqual(loadResp.result, { sessionId: savedSessionId });

      // 验证回放的 user_message_chunk 与 agent_message_chunk
      const replayed = server2.updates
        .filter((u) => u.sessionId === savedSessionId)
        .map((u) => ({
          kind: u.update.sessionUpdate,
          text: (u.update.content as { text: string }).text,
        }));
      assert.deepEqual(replayed, [
        { kind: 'user_message_chunk', text: '第一轮问题：请记住代号 ALPHA' },
        { kind: 'agent_message_chunk', text: '回复(1条): 第一轮问题：请记住代号 ALPHA' },
      ]);

      // 继续第二轮对话：模型应看到 3 条历史（user1 + assistant1 + user2）
      const p2 = await server2.request('session/prompt', {
        sessionId: savedSessionId,
        prompt: [{ type: 'text', text: '第二轮继续' }],
      });
      assert.deepEqual(p2.result, { stopReason: 'end_turn' });

      const lastChunk = server2.updates.at(-1)?.update;
      assert.equal(lastChunk?.sessionUpdate, 'agent_message_chunk');
      assert.equal((lastChunk?.content as { text: string }).text, '回复(3条): 第二轮继续');
    } finally {
      await server2.shutdown();
    }
  });
});

await test('session/cancel 立即中断在途权限审批并返回 cancelled，同时完整回滚未提交会话状态', async () => {
  await withTempDir(async (dir) => {
    const sessionDir = path.join(dir, '.agent', 'sessions');
    const store = new SessionStore(sessionDir);

    const harness = createAcpHarness({
      defaultWorkspace: dir,
      sessionDir,
      permissionTimeoutMs: 30_000,
      createModel: () => async (history, emit) => {
        const last = String(history.at(-1)?.content ?? '');
        if (last.includes('触发写入')) {
          return {
            text: '',
            calls: [
              {
                id: 'cancel-write-1',
                name: 'write_file',
                args: { path: 'should-not-exist.txt', content: 'nope' },
              },
            ],
            items: [{ role: 'assistant', content: 'writing' }],
          };
        }
        const text = '第一轮已保存';
        emit?.(text);
        return {
          text,
          calls: [],
          items: [{ role: 'assistant', content: text }],
        };
      },
    });

    try {
      const sessionId = (
        (await harness.request('session/new', { cwd: dir })).result as { sessionId: string }
      ).sessionId;

      // 第 1 轮正常落盘
      await harness.request('session/prompt', {
        sessionId,
        prompt: [{ type: 'text', text: '普通问答' }],
      });
      const diskBefore = await readFile(store.getFilePath(sessionId), 'utf8');

      // 第 2 轮卡在权限请求等待中，客户端不回复权限，直接发 session/cancel 通知
      harness.setPermissionHandler(() => null);
      const pendingPrompt = harness.request('session/prompt', {
        sessionId,
        prompt: [{ type: 'text', text: '触发写入后立即取消' }],
      });

      await harness.waitForPermissionRequest(1);
      harness.notify('session/cancel', { sessionId });

      const cancelResp = await pendingPrompt;
      assert.deepEqual(cancelResp.result, { stopReason: 'cancelled' });
      assert.equal(await fileExists(path.join(dir, 'should-not-exist.txt')), false);

      // 磁盘会话文件完全未被本轮未完成状态污染
      const diskAfter = await readFile(store.getFilePath(sessionId), 'utf8');
      assert.equal(diskAfter, diskBefore);
    } finally {
      await harness.shutdown();
    }
  });
});

await test('Agent.send 直接取消：抛出 TurnCancelledError 并完整回滚内存与磁盘会话', async () => {
  await withTempDir(async (dir) => {
    const store = new SessionStore(path.join(dir, 'sessions'));
    const controller = new AbortController();

    const agent = new Agent(
      'chat',
      async (history) => {
        const last = String(history.at(-1)?.content ?? '');
        if (last === '慢请求') {
          return await new Promise((resolve) => {
            setTimeout(() => {
              resolve({
                text: '不会到达',
                calls: [],
                items: [{ role: 'assistant', content: '不会到达' }],
              });
            }, 5000);
          });
        }
        return {
          text: '稳态回复',
          calls: [],
          items: [{ role: 'assistant', content: '稳态回复' }],
        };
      },
      { workspaceRoot: dir, sessionStore: store, sessionId: 'cancel-direct' },
    );

    await agent.send('首轮成功');
    const historyBefore = agent.getHistory();
    const diskBefore = await readFile(store.getFilePath('cancel-direct'), 'utf8');

    setTimeout(() => controller.abort(), 30);
    await assert.rejects(
      agent.send('慢请求', undefined, controller.signal),
      (err: unknown) => err instanceof TurnCancelledError,
    );

    assert.deepEqual(agent.getHistory(), historyBefore);
    assert.equal(await readFile(store.getFilePath('cancel-direct'), 'utf8'), diskBefore);
  });
});

await test('session/close 清理活跃会话与 MCP 子进程、未知方法 -32601、非法 JSON -32700、非法参数 -32602 与 --acp CLI 解析', async () => {
  await withTempDir(async (dir) => {
    const harness = createAcpHarness({
      defaultWorkspace: dir,
      createModel: () => async () => ({
        text: 'ok',
        calls: [],
        items: [{ role: 'assistant', content: 'ok' }],
      }),
    });

    try {
      // 1. 非法 JSON -> -32700 Parse error
      harness.sendRaw('{not valid json');
      const parseErr = await harness.waitForNullError();
      assert.equal((parseErr.error as { code: number }).code, JSONRPC_PARSE_ERROR);

      // 2. 未知方法 -> -32601 Method not found
      const unknownResp = await harness.request('session/nonexistent_method', {});
      assert.equal((unknownResp.error as { code: number }).code, JSONRPC_METHOD_NOT_FOUND);

      // 3. 无效 sessionId -> -32602 Invalid params
      const badLoad = await harness.request('session/load', { sessionId: '../escape' });
      assert.equal((badLoad.error as { code: number }).code, JSONRPC_INVALID_PARAMS);

      // 4. session/close 移除活跃会话，之后再 prompt 报 -32602
      const sessionId = (
        (await harness.request('session/new', { cwd: dir })).result as { sessionId: string }
      ).sessionId;
      const closeResp = await harness.request('session/close', { sessionId });
      assert.deepEqual(closeResp.result, {});

      const afterClose = await harness.request('session/prompt', {
        sessionId,
        prompt: [{ type: 'text', text: '已关闭后继续发消息' }],
      });
      assert.equal((afterClose.error as { code: number }).code, JSONRPC_INVALID_PARAMS);
    } finally {
      await harness.shutdown();
    }
  });

  // 5. CLI --acp 参数解析与 HELP_TEXT
  const acpOpts = parseCliArgs([
    '--acp',
    '--local',
    'chat',
    '--workspace',
    '/tmp/demo',
    '--auto-approve',
  ]);
  assert.equal(acpOpts.acp, true);
  assert.equal(acpOpts.local, true);
  assert.equal(acpOpts.workspace, '/tmp/demo');
  assert.equal(acpOpts.autoApprove, true);
  assert.deepEqual(acpOpts.words, ['chat']);

  const defaultOpts = parseCliArgs(['--local', 'chat']);
  assert.equal(defaultOpts.acp, false);
  assert.match(HELP_TEXT, /--acp/);
});
