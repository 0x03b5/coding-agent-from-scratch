import { spawn } from 'node:child_process';
import { lstat, mkdir, readdir, readFile, realpath, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import type { Call, Item } from './agent.ts';

// 工具风险等级：read_only 自动放行；write / exec 需要经过审批。
export type ToolRisk = 'read_only' | 'write' | 'exec';

export type ToolDefinition = {
  name: string;
  description: string;
  risk: ToolRisk;
  parameters: Item;
};

const MAX_LIST_ENTRIES = 50;
const DEFAULT_READ_LIMIT = 200;
const MAX_READ_BYTES = 16 * 1024;
const DEFAULT_SHELL_TIMEOUT_SECONDS = 15;
const MAX_SHELL_TIMEOUT_SECONDS = 60;
const MAX_SHELL_OUTPUT_BYTES = 8 * 1024;

export const toolDefinitions: readonly ToolDefinition[] = [
  {
    name: 'runtime_version',
    description: '查询当前 Node.js 运行时版本。',
    risk: 'read_only',
    parameters: {
      type: 'object',
      properties: {},
      additionalProperties: false,
    },
  },
  {
    name: 'list_files',
    description: '列出工作区内指定目录最多 50 个非隐藏条目（目录末尾带 /）。',
    risk: 'read_only',
    parameters: {
      type: 'object',
      properties: {
        path: {
          type: 'string',
          description: '相对于工作区的目录路径，默认为 "."',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'read_file',
    description: '按行号读取工作区内的 UTF-8 文本文件，支持 offset/limit，最多返回 16KB。',
    risk: 'read_only',
    parameters: {
      type: 'object',
      required: ['path'],
      additionalProperties: false,
      properties: {
        path: {
          type: 'string',
          description: '相对于工作区的文件路径',
        },
        offset: {
          type: 'integer',
          minimum: 1,
          description: '起始行号（从 1 开始，默认 1）',
        },
        limit: {
          type: 'integer',
          minimum: 1,
          description: '最多读取行数（默认 200）',
        },
      },
    },
  },
  {
    name: 'write_file',
    description: '在工作区内创建或覆盖 UTF-8 文本文件（必要时自动创建父目录）。需要审批。',
    risk: 'write',
    parameters: {
      type: 'object',
      required: ['path', 'content'],
      additionalProperties: false,
      properties: {
        path: {
          type: 'string',
          description: '相对于工作区的目标文件路径',
        },
        content: {
          type: 'string',
          description: '要写入的完整文本内容',
        },
      },
    },
  },
  {
    name: 'edit_file',
    description: '对工作区内的 UTF-8 文本文件执行精确唯一匹配替换。需要审批。',
    risk: 'write',
    parameters: {
      type: 'object',
      required: ['path', 'old_text', 'new_text'],
      additionalProperties: false,
      properties: {
        path: {
          type: 'string',
          description: '相对于工作区的文件路径',
        },
        old_text: {
          type: 'string',
          description: '要被替换的原文本片段（不能为空，且在文件中必须唯一匹配）',
        },
        new_text: {
          type: 'string',
          description: '替换后的新文本片段',
        },
      },
    },
  },
  {
    name: 'shell',
    description: '在工作区目录中通过 sh -c 执行命令，返回退出码与截断后的输出（最多 8KB）。需要审批。',
    risk: 'exec',
    parameters: {
      type: 'object',
      required: ['command'],
      additionalProperties: false,
      properties: {
        command: {
          type: 'string',
          description: '要执行的 shell 命令',
        },
        timeout_seconds: {
          type: 'integer',
          minimum: 1,
          maximum: MAX_SHELL_TIMEOUT_SECONDS,
          description: '超时秒数（默认 15，最大 60）',
        },
      },
    },
  },
];

const toolByName = new Map<string, ToolDefinition>(
  toolDefinitions.map((tool) => [tool.name, tool]),
);

export function getToolDefinition(name: string): ToolDefinition | undefined {
  return toolByName.get(name);
}

export function summarizeToolCall(call: Call): string {
  switch (call.name) {
    case 'write_file': {
      const target = typeof call.args.path === 'string' ? call.args.path : '(无效路径)';
      const content = typeof call.args.content === 'string' ? call.args.content : '';
      const bytes = Buffer.byteLength(content, 'utf8');
      return `写入文件 ${target}（${bytes} 字节）`;
    }
    case 'edit_file': {
      const target = typeof call.args.path === 'string' ? call.args.path : '(无效路径)';
      return `编辑文件 ${target}`;
    }
    case 'shell': {
      const command = typeof call.args.command === 'string' ? call.args.command : '(无效命令)';
      const timeout = typeof call.args.timeout_seconds === 'number'
        ? `（超时 ${call.args.timeout_seconds}s）`
        : '';
      return `执行命令: ${command}${timeout}`;
    }
    default:
      return `${call.name}(${JSON.stringify(call.args)})`;
  }
}

function isInsideRoot(root: string, target: string): boolean {
  const rel = path.relative(root, target);
  if (rel === '') {
    return true;
  }
  return rel !== '..' && !rel.startsWith('..' + path.sep) && !path.isAbsolute(rel);
}

function isEnoent(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'code' in error && error.code === 'ENOENT';
}

/**
 * 将相对/绝对路径解析并限制在 workspaceRoot 之内。
 * 同时防止 ".." 越界、外部绝对路径，以及通过符号链接（含新建文件的父目录链接）逃逸。
 */
export async function resolveWorkspacePath(workspaceRoot: string, rawPath: string): Promise<string> {
  if (rawPath.includes('\0')) {
    throw new Error('路径包含非法空字符');
  }
  const root = await realpath(workspaceRoot);
  const candidate = path.resolve(root, rawPath);
  if (!isInsideRoot(root, candidate)) {
    throw new Error('路径超出工作区范围: ' + rawPath);
  }

  // 向上查找最近存在的祖先节点，解析其真实路径，以拦截符号链接逃逸。
  let current = candidate;
  const missingSegments: string[] = [];
  while (true) {
    try {
      await lstat(current);
      break;
    } catch (error) {
      if (!isEnoent(error)) {
        throw error;
      }
      const parent = path.dirname(current);
      if (parent === current) {
        throw new Error('路径超出工作区范围: ' + rawPath);
      }
      missingSegments.push(path.basename(current));
      current = parent;
    }
  }

  let realAncestor: string;
  try {
    realAncestor = await realpath(current);
  } catch (error) {
    if (isEnoent(error)) {
      throw new Error('路径指向失效符号链接: ' + rawPath);
    }
    throw error;
  }

  const resolved = path.join(realAncestor, ...missingSegments.reverse());
  if (!isInsideRoot(root, resolved)) {
    throw new Error('路径通过符号链接逃逸工作区: ' + rawPath);
  }
  return resolved;
}

function assertAllowedKeys(args: Item, allowed: readonly string[]): void {
  const allowedSet = new Set(allowed);
  for (const key of Object.keys(args)) {
    if (!allowedSet.has(key)) {
      throw new Error('包含未定义参数: ' + key);
    }
  }
}

function requireString(args: Item, key: string, allowEmpty = false): string {
  const value = args[key];
  if (typeof value !== 'string') {
    throw new Error(`参数 ${key} 必须是字符串`);
  }
  if (!allowEmpty && value.length === 0) {
    throw new Error(`参数 ${key} 不能为空`);
  }
  return value;
}

function optionalString(args: Item, key: string, fallback: string): string {
  const value = args[key];
  if (value === undefined) {
    return fallback;
  }
  if (typeof value !== 'string') {
    throw new Error(`参数 ${key} 必须是字符串`);
  }
  return value;
}

function optionalInt(args: Item, key: string, fallback: number, min: number, max?: number): number {
  const value = args[key];
  if (value === undefined) {
    return fallback;
  }
  if (typeof value !== 'number' || !Number.isInteger(value)) {
    throw new Error(`参数 ${key} 必须是整数`);
  }
  if (value < min) {
    throw new Error(`参数 ${key} 不能小于 ${min}`);
  }
  if (max !== undefined && value > max) {
    throw new Error(`参数 ${key} 不能大于 ${max}`);
  }
  return value;
}

function truncateUtf8(text: string, maxBytes: number): string {
  if (Buffer.byteLength(text, 'utf8') <= maxBytes) {
    return text;
  }
  let result = '';
  let usedBytes = 0;
  for (const ch of text) {
    const chBytes = Buffer.byteLength(ch, 'utf8');
    if (usedBytes + chBytes > maxBytes) {
      break;
    }
    result += ch;
    usedBytes += chBytes;
  }
  return result;
}

async function runListFiles(args: Item, workspaceRoot: string): Promise<string> {
  assertAllowedKeys(args, ['path']);
  const dirPath = optionalString(args, 'path', '.');
  const resolved = await resolveWorkspacePath(workspaceRoot, dirPath);
  const info = await stat(resolved);
  if (!info.isDirectory()) {
    throw new Error('目标路径不是目录: ' + dirPath);
  }

  const entries = await readdir(resolved, { withFileTypes: true });
  const visible = entries
    .filter((entry) => !entry.name.startsWith('.'))
    .map((entry) => (entry.isDirectory() ? entry.name + '/' : entry.name))
    .sort();

  if (visible.length === 0) {
    return '（空目录）';
  }
  if (visible.length > MAX_LIST_ENTRIES) {
    const shown = visible.slice(0, MAX_LIST_ENTRIES);
    return shown.join('\n') + `\n...（已截断，共 ${visible.length} 项，仅显示前 ${MAX_LIST_ENTRIES} 项）`;
  }
  return visible.join('\n');
}

async function runReadFile(args: Item, workspaceRoot: string): Promise<string> {
  assertAllowedKeys(args, ['path', 'offset', 'limit']);
  const filePath = requireString(args, 'path');
  const offset = optionalInt(args, 'offset', 1, 1);
  const limit = optionalInt(args, 'limit', DEFAULT_READ_LIMIT, 1);
  const resolved = await resolveWorkspacePath(workspaceRoot, filePath);
  const info = await stat(resolved);
  if (!info.isFile()) {
    throw new Error('目标路径不是普通文件: ' + filePath);
  }

  const content = await readFile(resolved, 'utf8');
  if (content === '') {
    return '（空文件）';
  }
  const allLines = content.split(/\r?\n/);
  if (content.endsWith('\n')) {
    allLines.pop();
  }
  if (offset > allLines.length) {
    return `（起始行号 ${offset} 超出文件总行数 ${allLines.length}）`;
  }

  const endIndex = Math.min(allLines.length, offset - 1 + limit);
  const outputLines: string[] = [];
  let usedBytes = 0;
  let truncatedByBytes = false;

  for (let i = offset - 1; i < endIndex; i++) {
    const lineText = allLines[i] ?? '';
    const formatted = `${i + 1}: ${lineText}`;
    const separatorBytes = outputLines.length > 0 ? 1 : 0;
    const lineBytes = Buffer.byteLength(formatted, 'utf8');
    if (usedBytes + separatorBytes + lineBytes > MAX_READ_BYTES) {
      if (outputLines.length === 0) {
        outputLines.push(truncateUtf8(formatted, MAX_READ_BYTES));
      }
      truncatedByBytes = true;
      break;
    }
    outputLines.push(formatted);
    usedBytes += separatorBytes + lineBytes;
  }

  const lastShownLine = offset + outputLines.length - 1;
  const hasMoreLines = lastShownLine < allLines.length;
  if (truncatedByBytes || hasMoreLines) {
    const reason = truncatedByBytes ? '超过 16KB 限制' : `达到 ${limit} 行上限`;
    return (
      outputLines.join('\n') +
      `\n...（已截断：${reason}，已显示第 ${offset}-${lastShownLine} 行，共 ${allLines.length} 行）`
    );
  }
  return outputLines.join('\n');
}

async function runWriteFile(args: Item, workspaceRoot: string): Promise<string> {
  assertAllowedKeys(args, ['path', 'content']);
  const filePath = requireString(args, 'path');
  const content = requireString(args, 'content', true);
  const resolved = await resolveWorkspacePath(workspaceRoot, filePath);

  await mkdir(path.dirname(resolved), { recursive: true });
  await writeFile(resolved, content, 'utf8');

  const bytes = Buffer.byteLength(content, 'utf8');
  let lines = 0;
  if (content.length > 0) {
    const parts = content.split(/\r?\n/);
    if (content.endsWith('\n')) {
      parts.pop();
    }
    lines = parts.length;
  }
  return `已写入 ${filePath}（${bytes} 字节，${lines} 行）`;
}

async function runEditFile(args: Item, workspaceRoot: string): Promise<string> {
  assertAllowedKeys(args, ['path', 'old_text', 'new_text']);
  const filePath = requireString(args, 'path');
  const oldText = requireString(args, 'old_text');
  const newText = requireString(args, 'new_text', true);
  const resolved = await resolveWorkspacePath(workspaceRoot, filePath);

  const original = await readFile(resolved, 'utf8');
  const firstIndex = original.indexOf(oldText);
  if (firstIndex === -1) {
    throw new Error('未在文件中找到指定的 old_text');
  }
  const secondIndex = original.indexOf(oldText, firstIndex + 1);
  if (secondIndex !== -1) {
    throw new Error('old_text 匹配到多处内容，请补充更多上下文以保证唯一匹配');
  }

  // 直接按索引拼接，避免 String.prototype.replace 误解析 new_text 中的 "$&" 等特殊符号。
  const updated =
    original.slice(0, firstIndex) + newText + original.slice(firstIndex + oldText.length);
  await writeFile(resolved, updated, 'utf8');
  return `已更新 ${filePath}`;
}

async function runShell(args: Item, workspaceRoot: string): Promise<string> {
  assertAllowedKeys(args, ['command', 'timeout_seconds']);
  const command = requireString(args, 'command');
  const timeoutSeconds = optionalInt(
    args,
    'timeout_seconds',
    DEFAULT_SHELL_TIMEOUT_SECONDS,
    1,
    MAX_SHELL_TIMEOUT_SECONDS,
  );
  const cwd = await realpath(workspaceRoot);

  return new Promise<string>((resolve, reject) => {
    // detached: true 让子进程成为独立进程组，超时时可一并终止派生出来的子命令（如 sleep）。
    const child = spawn('sh', ['-c', command], {
      cwd,
      detached: true,
      stdio: ['ignore', 'pipe', 'pipe'],
    });

    const chunks: Buffer[] = [];
    let totalBytes = 0;
    let truncated = false;
    let timedOut = false;

    const appendChunk = (chunk: Buffer): void => {
      if (totalBytes >= MAX_SHELL_OUTPUT_BYTES) {
        truncated = true;
        return;
      }
      const remaining = MAX_SHELL_OUTPUT_BYTES - totalBytes;
      if (chunk.length > remaining) {
        chunks.push(chunk.subarray(0, remaining));
        totalBytes += remaining;
        truncated = true;
      } else {
        chunks.push(chunk);
        totalBytes += chunk.length;
      }
    };

    child.stdout.on('data', appendChunk);
    child.stderr.on('data', appendChunk);

    const timer = setTimeout(() => {
      timedOut = true;
      if (child.pid !== undefined) {
        try {
          process.kill(-child.pid, 'SIGKILL');
        } catch {
          child.kill('SIGKILL');
        }
      } else {
        child.kill('SIGKILL');
      }
    }, timeoutSeconds * 1000);

    child.on('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });

    child.on('close', (code, signal) => {
      clearTimeout(timer);
      let output = Buffer.concat(chunks).toString('utf8');
      if (truncated) {
        output += '\n...（输出超过 8KB，已截断）';
      }
      const exitDesc = code !== null ? String(code) : `signal ${signal ?? 'unknown'}`;
      if (timedOut) {
        const bodyText = output.length > 0 ? `\n输出:\n${output}` : '';
        resolve(`命令执行超时（超过 ${timeoutSeconds} 秒，已终止）\n退出码: ${exitDesc}${bodyText}`);
        return;
      }
      resolve(`退出码: ${exitDesc}\n输出:\n${output || '（无输出）'}`);
    });
  });
}

// 统一工具执行入口：参数全部来自模型，先校验白名单与路径边界再执行。
export async function executeTool(call: Call, workspaceRoot = '.'): Promise<string> {
  switch (call.name) {
    case 'runtime_version':
      assertAllowedKeys(call.args, []);
      return process.versions.node;
    case 'list_files':
      return runListFiles(call.args, workspaceRoot);
    case 'read_file':
      return runReadFile(call.args, workspaceRoot);
    case 'write_file':
      return runWriteFile(call.args, workspaceRoot);
    case 'edit_file':
      return runEditFile(call.args, workspaceRoot);
    case 'shell':
      return runShell(call.args, workspaceRoot);
    default:
      throw new Error('未知工具: ' + call.name);
  }
}
