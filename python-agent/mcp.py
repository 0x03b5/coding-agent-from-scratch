"""Stage 6 MCP（Model Context Protocol）stdio JSON-RPC 2.0 客户端与工具桥接管理器。"""

from collections import deque
import copy
import json
import os
from pathlib import Path
import subprocess
import threading
import time
from typing import Any

from plugins import AgentPlugin, PluginContext, PluginManager
from tools import RISK_EXEC, RISK_READ_ONLY, ToolSpec, resolve_workspace_root

MCP_PROTOCOL_VERSION = "2024-11-05"
MCP_CLIENT_NAME = "python-agent"
MCP_CLIENT_VERSION = "0.6.0"
DEFAULT_MCP_TIMEOUT_SECONDS = 15.0
DEFAULT_MCP_CONFIG_RELATIVE_PATH = Path(".agent") / "mcp.json"


class McpError(RuntimeError):
    """MCP 传输、协议握手、超时或远端工具执行错误（对应 Java 的 McpException）。"""


def format_mcp_tool_name(server_name: str, tool_name: str) -> str:
    """将 MCP 工具统一命名为 mcp__<server_name>__<tool_name>，避免与内置或插件工具冲突。"""
    return f"mcp__{server_name}__{tool_name}"


def _is_valid_timeout(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and value > 0


def _normalize_input_schema(raw_schema: Any) -> dict[str, Any]:
    """规范化 MCP 工具的 JSON Schema，确保 OpenAI Chat/Responses 与 Anthropic 三协议均可安全序列化。"""
    if not isinstance(raw_schema, dict):
        return {"type": "object", "properties": {}}
    schema = copy.deepcopy(raw_schema)
    if schema.get("type") != "object":
        schema["type"] = "object"
    if not isinstance(schema.get("properties"), dict):
        schema["properties"] = {}
    return schema


class McpServerConfig:
    """单个 stdio MCP 服务器的启动配置（显式 __init__/__repr__/__eq__ 便于对照 Java POJO）。"""

    def __init__(
        self,
        name: str,
        command: str,
        args: list[str] | None = None,
        env: dict[str, str] | None = None,
        timeout_seconds: float = DEFAULT_MCP_TIMEOUT_SECONDS,
    ) -> None:
        if not isinstance(name, str) or not name.strip() or any(ch.isspace() for ch in name.strip()):
            raise ValueError(f"MCP 服务器名称无效：{name!r}")
        if not isinstance(command, str) or not command.strip():
            raise ValueError(f"MCP 服务器 {name!r} 的 command 必须是非空字符串")
        raw_args = [] if args is None else list(args)
        if any(not isinstance(item, str) for item in raw_args):
            raise ValueError(f"MCP 服务器 {name!r} 的 args 必须全部为字符串")
        raw_env = {} if env is None else dict(env)
        for key, val in raw_env.items():
            if not isinstance(key, str) or not isinstance(val, str):
                raise ValueError(f"MCP 服务器 {name!r} 的 env 键值必须全部为字符串")
        if not _is_valid_timeout(timeout_seconds):
            raise ValueError(f"MCP 服务器 {name!r} 的 timeout_seconds 必须大于 0")
        self.name = name.strip()
        self.command = command.strip()
        self.args: list[str] = raw_args
        self.env: dict[str, str] = raw_env
        self.timeout_seconds = float(timeout_seconds)

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "command": self.command,
            "args": list(self.args),
            "env": dict(self.env),
            "timeout_seconds": self.timeout_seconds,
        }

    def __repr__(self) -> str:
        return (
            f"McpServerConfig(name={self.name!r}, command={self.command!r}, "
            f"args={self.args!r}, env={self.env!r}, timeout_seconds={self.timeout_seconds})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, McpServerConfig):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class McpToolInfo:
    """从 MCP 服务器 tools/list 发现的单个远端工具元信息。"""

    def __init__(
        self,
        name: str,
        description: str,
        input_schema: dict[str, Any],
        read_only_hint: bool = False,
        server_name: str = "",
    ) -> None:
        if not isinstance(name, str) or not name.strip():
            raise ValueError("MCP 工具名称不能为空")
        self.name = name.strip()
        self.description = description or ""
        self.input_schema: dict[str, Any] = _normalize_input_schema(input_schema)
        self.read_only_hint = bool(read_only_hint)
        self.server_name = server_name.strip()

    @property
    def namespaced_name(self) -> str:
        if self.server_name:
            return format_mcp_tool_name(self.server_name, self.name)
        return self.name

    @property
    def risk(self) -> str:
        return RISK_READ_ONLY if self.read_only_hint else RISK_EXEC

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "description": self.description,
            "input_schema": copy.deepcopy(self.input_schema),
            "read_only_hint": self.read_only_hint,
            "server_name": self.server_name,
        }

    def __repr__(self) -> str:
        return (
            f"McpToolInfo(name={self.name!r}, description={self.description!r}, "
            f"read_only_hint={self.read_only_hint}, server_name={self.server_name!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, McpToolInfo):
            return NotImplemented
        return self.to_dict() == other.to_dict()


def parse_mcp_config_file(path: str | Path) -> list[McpServerConfig]:
    """解析单个 MCP JSON 配置文件（标准 mcpServers 字典格式）。"""
    config_file = Path(path)
    if not config_file.exists() or not config_file.is_file():
        raise FileNotFoundError(f"MCP 配置文件不存在：{config_file}")
    raw = json.loads(config_file.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("MCP 配置文件顶层必须是 JSON 对象")
    servers_raw = raw.get("mcpServers", {})
    if servers_raw is None:
        return []
    if not isinstance(servers_raw, dict):
        raise ValueError("MCP 配置字段 mcpServers 必须是 JSON 对象")

    configs: list[McpServerConfig] = []
    for server_name, entry in servers_raw.items():
        if not isinstance(entry, dict):
            raise ValueError(f"MCP 服务器 {server_name!r} 的配置必须是 JSON 对象")
        args_val = entry.get("args", [])
        if args_val is None:
            args_val = []
        if not isinstance(args_val, list):
            raise ValueError(f"MCP 服务器 {server_name!r} 的 args 必须是数组")
        env_val = entry.get("env", {})
        if env_val is None:
            env_val = {}
        if not isinstance(env_val, dict):
            raise ValueError(f"MCP 服务器 {server_name!r} 的 env 必须是 JSON 对象")
        timeout_val = entry.get("timeout_seconds", DEFAULT_MCP_TIMEOUT_SECONDS)
        configs.append(
            McpServerConfig(
                name=str(server_name),
                command=str(entry.get("command", "")),
                args=args_val,
                env=env_val,
                timeout_seconds=timeout_val,
            )
        )
    return configs


def load_mcp_config(
    workspace_root: str | Path,
    config_path: str | Path | None = None,
) -> tuple[Path | None, list[McpServerConfig]]:
    """自动加载 <workspace_root>/.agent/mcp.json 或显式指定的 --mcp-config 文件。"""
    root = resolve_workspace_root(workspace_root)
    if config_path is not None and str(config_path).strip():
        target = Path(config_path)
        return target.resolve(), parse_mcp_config_file(target)

    default_file = root / DEFAULT_MCP_CONFIG_RELATIVE_PATH
    if not default_file.exists() or not default_file.is_file():
        return None, []
    return default_file, parse_mcp_config_file(default_file)


class McpStdioClient:
    """基于子进程 stdio 管道的 JSON-RPC 2.0 MCP 客户端（对应 Java ProcessBuilder + 独立读线程）。"""

    def __init__(self, config: McpServerConfig, workspace_root: str | Path = ".") -> None:
        self.config = config
        self.workspace_root = resolve_workspace_root(workspace_root)
        self._process: subprocess.Popen[str] | None = None
        self._stdout_thread: threading.Thread | None = None
        self._stderr_thread: threading.Thread | None = None
        # 写锁串行化 stdin 写入，Condition 协调后台读线程与请求线程之间的按 id 匹配与超时唤醒。
        self._write_lock = threading.Lock()
        self._cond = threading.Condition()
        self._next_id = 1
        self._pending_ids: set[int] = set()
        self._responses: dict[int, dict[str, Any]] = {}
        self._stderr_tail: deque[str] = deque(maxlen=20)
        self._eof = False
        self._closed = False
        self._initialized = False
        self.server_info: dict[str, Any] = {}

    @property
    def is_connected(self) -> bool:
        return (
            self._process is not None
            and self._process.poll() is None
            and not self._closed
            and not self._eof
        )

    def _drain_stderr(self, stream: Any) -> None:
        try:
            for line in stream:
                cleaned = line.strip()
                if cleaned:
                    with self._cond:
                        self._stderr_tail.append(cleaned)
        except OSError:
            pass

    def _read_stdout_loop(self, stream: Any) -> None:
        try:
            for raw_line in stream:
                line = raw_line.strip()
                if not line:
                    continue
                try:
                    message = json.loads(line)
                except json.JSONDecodeError:
                    # 忽略非 JSON 杂音行，避免个别 MCP 服务打印调试日志破坏协议流。
                    continue
                if not isinstance(message, dict):
                    continue
                # 忽略无 id 的通知，或带 method 的服务端反向通知/请求（仅处理带匹配整数 id 的响应）。
                msg_id = message.get("id")
                if not isinstance(msg_id, int) or isinstance(msg_id, bool):
                    continue
                if "result" not in message and "error" not in message:
                    continue
                with self._cond:
                    if msg_id in self._pending_ids:
                        self._responses[msg_id] = message
                        self._cond.notify_all()
        except OSError:
            pass
        finally:
            with self._cond:
                self._eof = True
                self._cond.notify_all()

    def start(self) -> None:
        """启动子进程与后台 stdio 读写线程（幂等：已启动时直接返回）。"""
        if self._process is not None:
            return
        merged_env = dict(os.environ)
        merged_env.update(self.config.env)
        try:
            proc = subprocess.Popen(
                [self.config.command, *self.config.args],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                cwd=self.workspace_root,
                env=merged_env,
                text=True,
                encoding="utf-8",
                errors="replace",
                bufsize=1,
            )
        except OSError as exc:
            raise McpError(f"启动 MCP 服务器 {self.config.name!r} 失败：{exc}") from exc

        self._process = proc
        self._eof = False
        self._closed = False
        self._stdout_thread = threading.Thread(
            target=self._read_stdout_loop,
            args=(proc.stdout,),
            name=f"mcp-stdout-{self.config.name}",
            daemon=True,
        )
        self._stderr_thread = threading.Thread(
            target=self._drain_stderr,
            args=(proc.stderr,),
            name=f"mcp-stderr-{self.config.name}",
            daemon=True,
        )
        self._stdout_thread.start()
        self._stderr_thread.start()

    def _stderr_hint(self) -> str:
        with self._cond:
            if not self._stderr_tail:
                return ""
            return " | stderr: " + " ; ".join(list(self._stderr_tail)[-3:])

    def _write_json_line(self, payload: dict[str, Any]) -> None:
        proc = self._process
        if proc is None or proc.stdin is None or self._closed:
            raise McpError(f"MCP 服务器 {self.config.name!r} 尚未连接或已关闭")
        encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n"
        with self._write_lock:
            try:
                proc.stdin.write(encoded)
                proc.stdin.flush()
            except OSError as exc:
                raise McpError(
                    f"向 MCP 服务器 {self.config.name!r} 发送消息失败：{exc}{self._stderr_hint()}"
                ) from exc

    def _send_notification(self, method: str, params: dict[str, Any] | None = None) -> None:
        payload: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = params
        self._write_json_line(payload)

    def _send_request(
        self,
        method: str,
        params: dict[str, Any] | None = None,
        timeout: float | None = None,
    ) -> dict[str, Any]:
        effective_timeout = self.config.timeout_seconds if timeout is None else float(timeout)
        if effective_timeout <= 0:
            raise ValueError("timeout 必须大于 0")

        with self._cond:
            if self._closed or self._eof:
                raise McpError(
                    f"MCP 服务器 {self.config.name!r} 连接已关闭（EOF），无法执行 {method}{self._stderr_hint()}"
                )
            req_id = self._next_id
            self._next_id += 1
            self._pending_ids.add(req_id)

        payload: dict[str, Any] = {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params if params is not None else {},
        }
        try:
            self._write_json_line(payload)
        except Exception:
            with self._cond:
                self._pending_ids.discard(req_id)
                self._responses.pop(req_id, None)
            raise

        deadline = time.monotonic() + effective_timeout
        response: dict[str, Any] | None = None
        with self._cond:
            try:
                while True:
                    if req_id in self._responses:
                        response = self._responses.pop(req_id)
                        break
                    if self._closed or self._eof:
                        break
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        break
                    self._cond.wait(timeout=remaining)
            finally:
                self._pending_ids.discard(req_id)
                self._responses.pop(req_id, None)

        if response is None:
            if self._closed or self._eof:
                raise McpError(
                    f"MCP 服务器 {self.config.name!r} 在等待 {method} 响应时断开（EOF）{self._stderr_hint()}"
                )
            raise McpError(
                f"MCP 请求超时（{effective_timeout:g}s）：server={self.config.name} method={method}"
            )

        if "error" in response and response["error"] is not None:
            err = response["error"]
            if isinstance(err, dict):
                code = err.get("code", "unknown")
                message = err.get("message", str(err))
                raise McpError(f"MCP 错误 ({code}) [{self.config.name}/{method}]: {message}")
            raise McpError(f"MCP 错误 [{self.config.name}/{method}]: {err}")

        result = response.get("result")
        if result is None:
            return {}
        if not isinstance(result, dict):
            return {"value": result}
        return result

    def initialize(self) -> dict[str, Any]:
        """执行 MCP 握手：initialize 请求 + notifications/initialized 通知。"""
        if self._process is None:
            self.start()
        result = self._send_request(
            "initialize",
            {
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": MCP_CLIENT_NAME, "version": MCP_CLIENT_VERSION},
            },
        )
        self.server_info = dict(result.get("serverInfo", {})) if isinstance(result.get("serverInfo"), dict) else {}
        self._send_notification("notifications/initialized", {})
        self._initialized = True
        return result

    def connect(self) -> dict[str, Any]:
        """启动子进程并完成 MCP 协议握手。"""
        self.start()
        return self.initialize()

    def list_tools(self) -> list[McpToolInfo]:
        """调用 tools/list 获取远端服务器暴露的工具清单。"""
        if not self._initialized:
            self.connect()
        result = self._send_request("tools/list", {})
        raw_tools = result.get("tools", [])
        if not isinstance(raw_tools, list):
            raise McpError(f"MCP 服务器 {self.config.name!r} 返回的 tools 字段格式无效")

        discovered: list[McpToolInfo] = []
        for item in raw_tools:
            if not isinstance(item, dict):
                continue
            name = str(item.get("name", "")).strip()
            if not name:
                continue
            description = str(item.get("description", "") or "")
            raw_schema = item.get("inputSchema")
            if raw_schema is None:
                raw_schema = item.get("input_schema")
            annotations = item.get("annotations") if isinstance(item.get("annotations"), dict) else {}
            read_only_hint = bool(annotations.get("readOnlyHint", item.get("readOnlyHint", False)))
            discovered.append(
                McpToolInfo(
                    name=name,
                    description=description,
                    input_schema=_normalize_input_schema(raw_schema),
                    read_only_hint=read_only_hint,
                    server_name=self.config.name,
                )
            )
        return discovered

    def call_tool(
        self,
        tool_name: str,
        arguments: dict[str, Any] | None = None,
        timeout: float | None = None,
    ) -> tuple[str, bool]:
        """调用 tools/call 执行远端工具，解析 content 文本片段与 isError 标志。"""
        if not self._initialized:
            self.connect()
        result = self._send_request(
            "tools/call",
            {"name": tool_name, "arguments": dict(arguments) if arguments is not None else {}},
            timeout=timeout,
        )
        is_error = bool(result.get("isError", False))
        raw_content = result.get("content", [])
        parts: list[str] = []
        if isinstance(raw_content, list):
            for block in raw_content:
                if isinstance(block, dict):
                    if block.get("type") == "text" and "text" in block:
                        parts.append(str(block.get("text", "")))
                    elif "text" in block:
                        parts.append(str(block.get("text", "")))
                    else:
                        parts.append(json.dumps(block, ensure_ascii=False))
                elif block is not None:
                    parts.append(str(block))
        elif raw_content is not None:
            parts.append(str(raw_content))

        text = "\n".join(parts) if parts else "（MCP 工具无输出）"
        return text, is_error

    def close(self) -> None:
        """幂等关闭 MCP 子进程与管道，确保进程彻底退出不留僵尸进程。"""
        with self._cond:
            self._closed = True
            self._cond.notify_all()
        proc = self._process
        self._process = None
        self._initialized = False
        if proc is None:
            return

        if proc.stdin is not None:
            try:
                proc.stdin.close()
            except OSError:
                pass
        if proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                try:
                    proc.kill()
                    proc.wait(timeout=2.0)
                except OSError:
                    pass
            except OSError:
                pass
        for pipe in (proc.stdout, proc.stderr):
            if pipe is not None:
                try:
                    pipe.close()
                except OSError:
                    pass
        for worker in (self._stdout_thread, self._stderr_thread):
            if worker is not None and worker.is_alive():
                worker.join(timeout=1.0)
        self._stdout_thread = None
        self._stderr_thread = None

    def __enter__(self) -> "McpStdioClient":
        self.connect()
        return self

    def __exit__(self, _exc_type: Any, _exc: Any, _tb: Any) -> None:
        self.close()

    def __repr__(self) -> str:
        return (
            f"McpStdioClient(name={self.config.name!r}, connected={self.is_connected}, "
            f"initialized={self._initialized})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, McpStdioClient):
            return NotImplemented
        return self.config == other.config and self.workspace_root == other.workspace_root


class _McpServerPlugin(AgentPlugin):
    """内部桥接插件：将单个 MCP 服务器发现的工具注册到 PluginManager，自动复用 Hook/审批/脱敏/审计链路。"""

    def __init__(self, client: McpStdioClient, tools: list[McpToolInfo]) -> None:
        super().__init__(
            name=f"mcp:{client.config.name}",
            description=f"MCP stdio 服务器 {client.config.name}（暴露 {len(tools)} 个远端工具）",
        )
        self._client = client
        self._tools = list(tools)

    def register(self, ctx: PluginContext) -> None:
        for tool in self._tools:
            namespaced = format_mcp_tool_name(self._client.config.name, tool.name)
            desc = tool.description or f"调用 MCP 服务器 {self._client.config.name} 的工具 {tool.name}"
            spec = ToolSpec(
                name=namespaced,
                description=f"[MCP:{self._client.config.name}] {desc}",
                schema=copy.deepcopy(tool.input_schema),
                risk=tool.risk,
            )

            def make_handler(remote_name: str, full_name: str) -> Any:
                def handle(args: dict[str, Any], _workspace_root: Path) -> tuple[str, bool]:
                    try:
                        return self._client.call_tool(remote_name, args)
                    except Exception as exc:  # noqa: BLE001
                        return f"MCP 工具调用失败（{full_name}）：{exc}", True

                return handle

            ctx.register_tool(spec, make_handler(tool.name, namespaced))


class McpManager:
    """管理多个 MCP stdio 服务器连接，并将远端工具注册进 PluginManager（对应 Java McpManager）。"""

    def __init__(self, workspace_root: str | Path = ".") -> None:
        self.workspace_root = resolve_workspace_root(workspace_root)
        self._clients: dict[str, McpStdioClient] = {}
        self._configs: dict[str, McpServerConfig] = {}
        self._tools_by_server: dict[str, list[McpToolInfo]] = {}

    def connect_server(
        self,
        config: McpServerConfig,
        plugin_manager: PluginManager,
    ) -> list[McpToolInfo]:
        """连接单个 MCP 服务器、发现工具并桥接注册到 PluginManager。"""
        if config.name in self._clients:
            raise ValueError(f"MCP 服务器已连接：{config.name}")
        client = McpStdioClient(config, workspace_root=self.workspace_root)
        try:
            client.connect()
            discovered = client.list_tools()
            plugin_manager.register(_McpServerPlugin(client, discovered))
        except Exception:
            client.close()
            raise
        self._clients[config.name] = client
        self._configs[config.name] = config
        self._tools_by_server[config.name] = list(discovered)
        return list(discovered)

    def connect_servers(
        self,
        configs: list[McpServerConfig],
        plugin_manager: PluginManager,
    ) -> list[McpToolInfo]:
        """依次连接多个 MCP 服务器；若中途失败则自动清理已建立的连接，避免泄漏子进程。"""
        all_tools: list[McpToolInfo] = []
        connected_names: list[str] = []
        try:
            for config in configs:
                tools = self.connect_server(config, plugin_manager)
                connected_names.append(config.name)
                all_tools.extend(tools)
        except Exception:
            for name in connected_names:
                client = self._clients.pop(name, None)
                self._configs.pop(name, None)
                self._tools_by_server.pop(name, None)
                if client is not None:
                    client.close()
            raise
        return all_tools

    def load_and_connect(
        self,
        plugin_manager: PluginManager,
        config_path: str | Path | None = None,
    ) -> tuple[Path | None, list[McpToolInfo]]:
        """加载配置（自动检测 .agent/mcp.json 或 --mcp-config）并连接全部 MCP 服务器。"""
        loaded_path, configs = load_mcp_config(self.workspace_root, config_path=config_path)
        if not configs:
            return loaded_path, []
        tools = self.connect_servers(configs, plugin_manager)
        return loaded_path, tools

    def list_servers(self) -> list[McpServerConfig]:
        return list(self._configs.values())

    def list_tools(self) -> list[McpToolInfo]:
        result: list[McpToolInfo] = []
        for server_name in self._configs:
            result.extend(self._tools_by_server.get(server_name, []))
        return result

    def format_status_lines(self) -> list[str]:
        """生成适合 /mcp 命令展示的服务器与远端工具摘要。"""
        if not self._configs:
            return ["当前未连接任何 MCP 服务器（可在 <workspace>/.agent/mcp.json 配置或使用 --mcp-config）。"]
        lines: list[str] = []
        for name, cfg in self._configs.items():
            client = self._clients.get(name)
            state = "connected" if (client is not None and client.is_connected) else "disconnected"
            tools = self._tools_by_server.get(name, [])
            lines.append(
                f"- {name} [{state}] cmd={cfg.command} timeout={cfg.timeout_seconds:g}s（{len(tools)} 个工具）"
            )
            for tool in tools:
                risk_tag = "read_only" if tool.read_only_hint else "exec"
                lines.append(f"    * {tool.namespaced_name} [{risk_tag}]：{tool.description}")
        return lines

    def close_all(self) -> None:
        """关闭所有已连接的 MCP 子进程（异常安全，保证所有客户端都会执行 close）。"""
        clients = list(self._clients.values())
        self._clients.clear()
        self._configs.clear()
        self._tools_by_server.clear()
        for client in clients:
            try:
                client.close()
            except Exception:  # noqa: BLE001
                continue

    def __repr__(self) -> str:
        return f"McpManager(servers={list(self._configs)!r}, tools={len(self.list_tools())})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, McpManager):
            return NotImplemented
        return (
            self.workspace_root == other.workspace_root
            and self._configs == other._configs
            and self._tools_by_server == other._tools_by_server
        )
