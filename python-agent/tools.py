"""Stage 3 工具集与工作目录沙箱：统一定义 6 个工具、风险分级与审批请求模型。"""

import os
from pathlib import Path
import platform
import subprocess
from typing import Any

# 工具风险分级：read_only 自动放行，write/exec 默认需要人工审批。
RISK_READ_ONLY = "read_only"
RISK_WRITE = "write"
RISK_EXEC = "exec"

# 审批决策常量（类似 Java enum ApprovalDecision）。
DECISION_ALLOW_ONCE = "allow_once"
DECISION_ALLOW_SESSION = "allow_session"
DECISION_DENY = "deny"

MAX_LIST_ENTRIES = 50
DEFAULT_READ_LIMIT = 200
MAX_READ_BYTES = 16 * 1024
DEFAULT_SHELL_TIMEOUT = 15
MAX_SHELL_TIMEOUT = 60
MAX_SHELL_OUTPUT_BYTES = 8 * 1024


class ToolSpec:
    """工具元信息定义，类似 Java 的 ToolDefinition 数据类。"""

    def __init__(self, name: str, description: str, schema: dict[str, Any], risk: str) -> None:
        self.name = name
        self.description = description
        self.schema = schema
        self.risk = risk

    def __repr__(self) -> str:
        return f"ToolSpec(name={self.name!r}, risk={self.risk!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, ToolSpec):
            return NotImplemented
        return (
            self.name == other.name
            and self.description == other.description
            and self.schema == other.schema
            and self.risk == other.risk
        )


class ApprovalRequest:
    """提交给审批器（Approver）的一次权限申请。"""

    def __init__(
        self,
        tool_name: str,
        risk: str,
        summary: str,
        args: dict[str, Any],
        call_id: str = "",
    ) -> None:
        self.tool_name = tool_name
        self.risk = risk
        self.summary = summary
        self.args = args
        self.call_id = call_id

    def __repr__(self) -> str:
        return (
            f"ApprovalRequest(tool_name={self.tool_name!r}, risk={self.risk!r}, "
            f"summary={self.summary!r}, args={self.args!r}, call_id={self.call_id!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, ApprovalRequest):
            return NotImplemented
        return (
            self.tool_name == other.tool_name
            and self.risk == other.risk
            and self.summary == other.summary
            and self.args == other.args
            and self.call_id == other.call_id
        )


TOOL_SPECS: list[ToolSpec] = [
    ToolSpec(
        name="runtime_version",
        description="查询当前 Python 运行时版本。",
        schema={
            "type": "object",
            "properties": {},
            "additionalProperties": False,
        },
        risk=RISK_READ_ONLY,
    ),
    ToolSpec(
        name="list_files",
        description="列出工作目录内指定路径下最多 50 个非隐藏条目（目录以 / 结尾）。",
        schema={
            "type": "object",
            "properties": {
                "path": {"type": "string", "description": "相对工作目录的路径，默认为当前目录 ."},
            },
            "additionalProperties": False,
        },
        risk=RISK_READ_ONLY,
    ),
    ToolSpec(
        name="read_file",
        description="按行读取工作目录内的 UTF-8 文本文件，返回带行号内容，超出限制时截断。",
        schema={
            "type": "object",
            "required": ["path"],
            "properties": {
                "path": {"type": "string", "description": "相对工作目录的文件路径"},
                "offset": {"type": "integer", "minimum": 1, "description": "起始行号（从 1 开始，默认 1）"},
                "limit": {"type": "integer", "minimum": 1, "description": "最多读取行数（默认 200）"},
            },
            "additionalProperties": False,
        },
        risk=RISK_READ_ONLY,
    ),
    ToolSpec(
        name="write_file",
        description="向工作目录内写入 UTF-8 文本文件（需要审批；必要时自动创建父目录，已存在则覆盖）。",
        schema={
            "type": "object",
            "required": ["path", "content"],
            "properties": {
                "path": {"type": "string", "description": "相对工作目录的文件路径"},
                "content": {"type": "string", "description": "要写入的完整 UTF-8 文本"},
            },
            "additionalProperties": False,
        },
        risk=RISK_WRITE,
    ),
    ToolSpec(
        name="edit_file",
        description="对工作目录内的 UTF-8 文本文件执行精确替换（需要审批；要求 old_text 唯一匹配）。",
        schema={
            "type": "object",
            "required": ["path", "old_text", "new_text"],
            "properties": {
                "path": {"type": "string", "description": "相对工作目录的文件路径"},
                "old_text": {"type": "string", "description": "待替换的原文（必须非空且唯一匹配）"},
                "new_text": {"type": "string", "description": "替换后的新文本"},
            },
            "additionalProperties": False,
        },
        risk=RISK_WRITE,
    ),
    ToolSpec(
        name="shell",
        description="在工作目录内执行一条 Shell 命令（需要审批；捕获 stdout/stderr 并限制超时与输出大小）。",
        schema={
            "type": "object",
            "required": ["command"],
            "properties": {
                "command": {"type": "string", "description": "要执行的 Shell 命令"},
                "timeout_seconds": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": MAX_SHELL_TIMEOUT,
                    "description": "超时秒数（默认 15，最大 60）",
                },
            },
            "additionalProperties": False,
        },
        risk=RISK_EXEC,
    ),
]

TOOL_SPECS_BY_NAME: dict[str, ToolSpec] = {spec.name: spec for spec in TOOL_SPECS}


def get_tool_spec(name: str) -> ToolSpec | None:
    return TOOL_SPECS_BY_NAME.get(name)


def resolve_workspace_root(workspace_root: str | Path = ".") -> Path:
    """规范化工作目录根路径（类似 Java 的 Path.toRealPath）。"""
    root = Path(workspace_root).resolve()
    if root.exists() and not root.is_dir():
        raise ValueError(f"工作目录不是有效文件夹：{workspace_root}")
    return root


def resolve_workspace_path(workspace_root: Path, raw_path: str) -> Path:
    """将用户输入路径限制在 workspace_root 内，防御 .. 穿越、越界绝对路径和符号链接逃逸。"""
    if not isinstance(raw_path, str) or not raw_path.strip() or "\x00" in raw_path:
        raise ValueError("路径无效")
    root = workspace_root.resolve()
    raw = Path(raw_path)
    candidate = raw if raw.is_absolute() else (root / raw)

    # 对尚不存在的新文件（如 write_file），沿祖先目录向上找到最近已存在节点并校验其真实路径。
    ancestor = candidate
    while not ancestor.exists() and not ancestor.is_symlink():
        parent = ancestor.parent
        if parent == ancestor:
            break
        ancestor = parent
    ancestor_real = ancestor.resolve(strict=False)
    if not ancestor_real.is_relative_to(root):
        raise ValueError(f"路径超出工作目录范围：{raw_path}")

    resolved = candidate.resolve(strict=False)
    if not resolved.is_relative_to(root):
        raise ValueError(f"路径超出工作目录范围：{raw_path}")
    return resolved


def _is_strict_int(value: Any) -> bool:
    # Python 中 bool 是 int 的子类（isinstance(True, int) 为 True），需要显式排除。
    return isinstance(value, int) and not isinstance(value, bool)


def build_approval_request(spec: ToolSpec, args: dict[str, Any], call_id: str = "") -> ApprovalRequest:
    """生成给人类阅读的审批摘要。"""
    if spec.name == "write_file":
        path = args.get("path", "")
        content = args.get("content", "")
        size = len(content.encode("utf-8")) if isinstance(content, str) else 0
        summary = f"写入文件 {path}（{size} 字节）"
    elif spec.name == "edit_file":
        path = args.get("path", "")
        old_text = args.get("old_text", "")
        new_text = args.get("new_text", "")
        old_len = len(old_text) if isinstance(old_text, str) else 0
        new_len = len(new_text) if isinstance(new_text, str) else 0
        summary = f"修改文件 {path}（替换 {old_len} 字符 → {new_len} 字符）"
    elif spec.name == "shell":
        command = args.get("command", "")
        timeout = args.get("timeout_seconds", DEFAULT_SHELL_TIMEOUT)
        summary = f"执行命令（超时 {timeout}s）：{command}"
    else:
        summary = f"调用工具 {spec.name}，参数：{args}"
    return ApprovalRequest(spec.name, spec.risk, summary, dict(args), call_id=call_id)


def _run_runtime_version(args: dict[str, Any]) -> tuple[str, bool]:
    if args:
        return "参数无效：runtime_version 不接受任何参数", True
    return platform.python_version(), False


def _run_list_files(args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
    if set(args) - {"path"}:
        return "参数无效：list_files 仅接受可选参数 path", True
    raw_path = args.get("path", ".")
    if not isinstance(raw_path, str):
        return "参数无效：path 必须是字符串", True
    try:
        target = resolve_workspace_path(workspace_root, raw_path)
    except ValueError as exc:
        return str(exc), True
    if not target.exists() or not target.is_dir():
        return f"目录不存在或不是目录：{raw_path}", True
    try:
        entries: list[str] = []
        with os.scandir(target) as scanned:
            for entry in scanned:
                if entry.name.startswith("."):
                    continue
                suffix = "/" if entry.is_dir() else ""
                entries.append(entry.name + suffix)
    except OSError as exc:
        return f"读取目录失败：{exc}", True
    entries.sort()
    if not entries:
        return "（空目录）", False
    shown = entries[:MAX_LIST_ENTRIES]
    result = "\n".join(shown)
    if len(entries) > MAX_LIST_ENTRIES:
        result += f"\n...（共 {len(entries)} 项，仅显示前 {MAX_LIST_ENTRIES} 项）"
    return result, False


def _run_read_file(args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
    if set(args) - {"path", "offset", "limit"} or "path" not in args:
        return "参数无效：read_file 需要 path，并可选 offset、limit", True
    raw_path = args["path"]
    offset = args.get("offset", 1)
    limit = args.get("limit", DEFAULT_READ_LIMIT)
    if not isinstance(raw_path, str):
        return "参数无效：path 必须是字符串", True
    if not _is_strict_int(offset) or offset < 1:
        return "参数无效：offset 必须是大于等于 1 的整数", True
    if not _is_strict_int(limit) or limit < 1:
        return "参数无效：limit 必须是大于等于 1 的整数", True
    try:
        target = resolve_workspace_path(workspace_root, raw_path)
    except ValueError as exc:
        return str(exc), True
    if not target.exists() or not target.is_file():
        return f"文件不存在或不是普通文件：{raw_path}", True
    try:
        content = target.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        return f"文件不是有效的 UTF-8 文本：{raw_path}", True
    except OSError as exc:
        return f"读取文件失败：{exc}", True

    lines = content.splitlines()
    if not lines:
        return "（空文件）", False
    if offset > len(lines):
        return f"起始行号 {offset} 超出文件总行数 {len(lines)}", True

    output_lines: list[str] = []
    total_bytes = 0
    truncated = False
    end_line = min(len(lines), offset + limit - 1)
    for line_no in range(offset, end_line + 1):
        formatted = f"{line_no}: {lines[line_no - 1]}"
        line_bytes = len((formatted + "\n").encode("utf-8"))
        if output_lines and total_bytes + line_bytes > MAX_READ_BYTES:
            truncated = True
            break
        if not output_lines and line_bytes > MAX_READ_BYTES:
            prefix = f"{line_no}: "
            budget = MAX_READ_BYTES - len(prefix.encode("utf-8"))
            snippet = lines[line_no - 1].encode("utf-8")[:budget].decode("utf-8", errors="ignore")
            output_lines.append(prefix + snippet)
            truncated = True
            break
        output_lines.append(formatted)
        total_bytes += line_bytes

    if end_line < len(lines):
        truncated = True
    result = "\n".join(output_lines)
    if truncated:
        result += f"\n...（输出已截断，文件共 {len(lines)} 行）"
    return result, False


def _run_write_file(args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
    if set(args) != {"path", "content"}:
        return "参数无效：write_file 需要 path 和 content", True
    raw_path = args["path"]
    content = args["content"]
    if not isinstance(raw_path, str) or not isinstance(content, str):
        return "参数无效：path 和 content 必须是字符串", True
    try:
        target = resolve_workspace_path(workspace_root, raw_path)
    except ValueError as exc:
        return str(exc), True
    if target.exists() and target.is_dir():
        return f"目标路径是目录，无法写入文件：{raw_path}", True
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        if not target.parent.resolve().is_relative_to(workspace_root.resolve()):
            return f"路径超出工作目录范围：{raw_path}", True
        data = content.encode("utf-8")
        target.write_bytes(data)
    except OSError as exc:
        return f"写入文件失败：{exc}", True
    line_count = len(content.splitlines())
    return f"已写入 {raw_path}（{len(data)} 字节，{line_count} 行）", False


def _run_edit_file(args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
    if set(args) != {"path", "old_text", "new_text"}:
        return "参数无效：edit_file 需要 path、old_text 和 new_text", True
    raw_path = args["path"]
    old_text = args["old_text"]
    new_text = args["new_text"]
    if not isinstance(raw_path, str) or not isinstance(old_text, str) or not isinstance(new_text, str):
        return "参数无效：path、old_text 和 new_text 必须是字符串", True
    if not old_text:
        return "参数无效：old_text 不能为空", True
    try:
        target = resolve_workspace_path(workspace_root, raw_path)
    except ValueError as exc:
        return str(exc), True
    if not target.exists() or not target.is_file():
        return f"文件不存在或不是普通文件：{raw_path}", True
    try:
        content = target.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        return f"文件不是有效的 UTF-8 文本：{raw_path}", True
    except OSError as exc:
        return f"读取文件失败：{exc}", True

    match_count = content.count(old_text)
    if match_count == 0:
        return f"未找到匹配的 old_text，未修改文件：{raw_path}", True
    if match_count > 1:
        return f"old_text 匹配了 {match_count} 处，要求唯一匹配，未修改文件：{raw_path}", True

    updated = content.replace(old_text, new_text, 1)
    try:
        target.write_text(updated, encoding="utf-8")
    except OSError as exc:
        return f"写入文件失败：{exc}", True
    return f"已更新 {raw_path}（替换 1 处）", False


def _coerce_text(value: str | bytes | None) -> str:
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", errors="replace")
    return value


def _truncate_shell_output(stdout: str | bytes | None, stderr: str | bytes | None) -> str:
    parts: list[str] = []
    out_text = _coerce_text(stdout)
    err_text = _coerce_text(stderr)
    if out_text:
        parts.append(out_text)
    if err_text:
        parts.append(f"[stderr]\n{err_text}" if out_text else err_text)
    combined = "\n".join(parts)
    encoded = combined.encode("utf-8")
    if len(encoded) <= MAX_SHELL_OUTPUT_BYTES:
        return combined
    snippet = encoded[:MAX_SHELL_OUTPUT_BYTES].decode("utf-8", errors="ignore")
    return snippet + "\n...（输出超过 8KB，已截断）"


def _run_shell(args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
    if set(args) - {"command", "timeout_seconds"} or "command" not in args:
        return "参数无效：shell 需要 command，并可选 timeout_seconds", True
    command = args["command"]
    timeout = args.get("timeout_seconds", DEFAULT_SHELL_TIMEOUT)
    if not isinstance(command, str) or not command.strip():
        return "参数无效：command 必须是非空字符串", True
    if not _is_strict_int(timeout) or timeout < 1:
        return "参数无效：timeout_seconds 必须是大于等于 1 的整数", True
    effective_timeout = min(timeout, MAX_SHELL_TIMEOUT)
    root = workspace_root.resolve()
    try:
        completed = subprocess.run(
            command,
            shell=True,
            cwd=root,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=effective_timeout,
        )
    except subprocess.TimeoutExpired as exc:
        partial = _truncate_shell_output(exc.stdout, exc.stderr)
        message = f"命令执行超时（超过 {effective_timeout} 秒）"
        if partial:
            message += "\n" + partial
        return message, True
    except OSError as exc:
        return f"执行命令失败：{exc}", True

    output = _truncate_shell_output(completed.stdout, completed.stderr)
    body = output if output else "（无输出）"
    return f"退出码: {completed.returncode}\n{body}", completed.returncode != 0


def execute_tool(name: str, args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
    """按名称分发并执行工具，返回 (输出文本, 是否出错)。"""
    if name == "runtime_version":
        return _run_runtime_version(args)
    if name == "list_files":
        return _run_list_files(args, workspace_root)
    if name == "read_file":
        return _run_read_file(args, workspace_root)
    if name == "write_file":
        return _run_write_file(args, workspace_root)
    if name == "edit_file":
        return _run_edit_file(args, workspace_root)
    if name == "shell":
        return _run_shell(args, workspace_root)
    return f"未知工具：{name}", True
