import { randomBytes } from 'node:crypto';
import { mkdir, readdir, readFile, rename, rm, writeFile } from 'node:fs/promises';
import path from 'node:path';
import type { Item, Protocol, SessionUsage } from './agent.ts';

export const SESSION_SCHEMA_VERSION = 1;

const SESSION_ID_PATTERN = /^[a-zA-Z0-9._-]{1,64}$/;

export type SessionRecord = {
  version: number;
  sessionId: string;
  protocol: Protocol;
  model: string;
  cwd?: string;
  createdAt: string;
  updatedAt: string;
  history: Item[];
  usage: SessionUsage;
  compactions: number;
};

export type SessionSummary = {
  sessionId: string;
  updatedAt: string;
  messageCount: number;
  totalTokens: number;
  compactions: number;
};

function isEnoent(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'code' in error && error.code === 'ENOENT';
}

function isProtocolValue(value: unknown): value is Protocol {
  return value === 'chat' || value === 'responses' || value === 'anthropic';
}

function isValidUsage(value: unknown): value is SessionUsage {
  if (value === null || typeof value !== 'object') {
    return false;
  }
  const usage = value as Record<string, unknown>;
  return (
    typeof usage.requests === 'number' &&
    typeof usage.inputTokens === 'number' &&
    typeof usage.outputTokens === 'number' &&
    typeof usage.totalTokens === 'number' &&
    typeof usage.totalLatencyMs === 'number'
  );
}

/**
 * 严格校验 sessionId，防止路径遍历（拒绝空值、路径分隔符与 ".."）。
 */
export function validateSessionId(sessionId: string): string {
  if (
    !sessionId ||
    !SESSION_ID_PATTERN.test(sessionId) ||
    sessionId === '.' ||
    sessionId === '..' ||
    sessionId.includes('..')
  ) {
    throw new Error(
      `无效的 sessionId：${JSON.stringify(sessionId)}（仅允许 1-64 位字母、数字、.、_、-，且不能包含 .. 或路径分隔符）`,
    );
  }
  return sessionId;
}

/**
 * 生成可读的默认 sessionId（例如：20261227-172000-a1b2）。
 */
export function generateSessionId(now = new Date()): string {
  const pad = (value: number): string => String(value).padStart(2, '0');
  const date = `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}`;
  const time = `${pad(now.getHours())}${pad(now.getMinutes())}${pad(now.getSeconds())}`;
  const suffix = randomBytes(2).toString('hex');
  return `${date}-${time}-${suffix}`;
}

function parseSessionRecord(raw: string, expectedFile: string): SessionRecord {
  const parsed: unknown = JSON.parse(raw);
  if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error(`会话文件格式无效：${expectedFile}`);
  }
  const data = parsed as Record<string, unknown>;
  if (data.version !== SESSION_SCHEMA_VERSION) {
    throw new Error(`不支持的会话版本（${String(data.version)}）：${expectedFile}`);
  }
  if (typeof data.sessionId !== 'string') {
    throw new Error(`会话文件缺少 sessionId：${expectedFile}`);
  }
  validateSessionId(data.sessionId);
  if (!isProtocolValue(data.protocol)) {
    throw new Error(`会话文件协议无效：${expectedFile}`);
  }
  if (typeof data.model !== 'string' || typeof data.createdAt !== 'string' || typeof data.updatedAt !== 'string') {
    throw new Error(`会话文件元数据不完整：${expectedFile}`);
  }
  if (!Array.isArray(data.history)) {
    throw new Error(`会话文件 history 必须是数组：${expectedFile}`);
  }
  if (!isValidUsage(data.usage)) {
    throw new Error(`会话文件 usage 字段无效：${expectedFile}`);
  }
  if (typeof data.compactions !== 'number' || !Number.isInteger(data.compactions) || data.compactions < 0) {
    throw new Error(`会话文件 compactions 字段无效：${expectedFile}`);
  }

  const record: SessionRecord = {
    version: SESSION_SCHEMA_VERSION,
    sessionId: data.sessionId,
    protocol: data.protocol,
    model: data.model,
    createdAt: data.createdAt,
    updatedAt: data.updatedAt,
    history: data.history as Item[],
    usage: {
      requests: data.usage.requests,
      inputTokens: data.usage.inputTokens,
      outputTokens: data.usage.outputTokens,
      totalTokens: data.usage.totalTokens,
      totalLatencyMs: data.usage.totalLatencyMs,
    },
    compactions: data.compactions,
  };
  if (typeof data.cwd === 'string' && data.cwd.trim().length > 0) {
    record.cwd = data.cwd;
  }
  return record;
}

/**
 * 基于本地 JSON 文件的会话持久化存储（相当于 Java 中的 SessionRepository / SessionStore）。
 * 写入采用「同目录临时文件 + 原子 rename」，避免进程异常退出导致会话文件损坏。
 */
export class SessionStore {
  private readonly dir: string;

  constructor(sessionDir: string) {
    this.dir = path.resolve(sessionDir);
  }

  getDir(): string {
    return this.dir;
  }

  getFilePath(sessionId: string): string {
    const validId = validateSessionId(sessionId);
    const target = path.resolve(this.dir, `${validId}.json`);
    if (path.dirname(target) !== this.dir) {
      throw new Error(`会话路径越界：${sessionId}`);
    }
    return target;
  }

  async save(record: SessionRecord): Promise<string> {
    const targetPath = this.getFilePath(record.sessionId);
    await mkdir(this.dir, { recursive: true });

    const dataToSave: Record<string, unknown> = {
      version: SESSION_SCHEMA_VERSION,
      sessionId: record.sessionId,
      protocol: record.protocol,
      model: record.model,
      createdAt: record.createdAt,
      updatedAt: record.updatedAt,
      history: record.history,
      usage: record.usage,
      compactions: record.compactions,
    };
    if (record.cwd !== undefined && record.cwd.trim().length > 0) {
      dataToSave.cwd = record.cwd;
    }
    const payload = JSON.stringify(dataToSave, null, 2) + '\n';

    const tempPath = path.join(
      this.dir,
      `.${record.sessionId}.${process.pid}.${randomBytes(4).toString('hex')}.tmp`,
    );
    try {
      await writeFile(tempPath, payload, 'utf8');
      await rename(tempPath, targetPath);
      return targetPath;
    } catch (error) {
      await rm(tempPath, { force: true }).catch(() => {});
      throw error;
    }
  }

  async load(sessionId: string): Promise<SessionRecord> {
    const filePath = this.getFilePath(sessionId);
    let raw: string;
    try {
      raw = await readFile(filePath, 'utf8');
    } catch (error) {
      if (isEnoent(error)) {
        throw new Error(`会话不存在：${sessionId}`);
      }
      throw error;
    }
    return parseSessionRecord(raw, filePath);
  }

  async list(): Promise<SessionSummary[]> {
    let entries;
    try {
      entries = await readdir(this.dir, { withFileTypes: true });
    } catch (error) {
      if (isEnoent(error)) {
        return [];
      }
      throw error;
    }

    const summaries: SessionSummary[] = [];
    for (const entry of entries) {
      if (!entry.isFile() || entry.name.startsWith('.') || !entry.name.endsWith('.json')) {
        continue;
      }
      const filePath = path.join(this.dir, entry.name);
      try {
        const raw = await readFile(filePath, 'utf8');
        const record = parseSessionRecord(raw, filePath);
        summaries.push({
          sessionId: record.sessionId,
          updatedAt: record.updatedAt,
          messageCount: record.history.length,
          totalTokens: record.usage.totalTokens,
          compactions: record.compactions,
        });
      } catch {
        // 忽略目录中非本程序生成或已损坏的残留文件，避免列表整体失败。
      }
    }

    summaries.sort((a, b) => {
      const byTime = b.updatedAt.localeCompare(a.updatedAt);
      return byTime !== 0 ? byTime : b.sessionId.localeCompare(a.sessionId);
    });
    return summaries;
  }

  async findLatest(): Promise<SessionRecord | undefined> {
    const summaries = await this.list();
    const latest = summaries[0];
    if (!latest) {
      return undefined;
    }
    return this.load(latest.sessionId);
  }
}
