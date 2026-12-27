package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestToolRuntimeVersion(t *testing.T) {
	ws := t.TempDir()
	out, failed := executeTool(ws, Call{ID: "1", Name: "runtime_version", Args: Object{}})
	if failed || out != runtime.Version() {
		t.Fatalf("runtime_version 返回异常: out=%q failed=%v", out, failed)
	}
	if _, failed := executeTool(ws, Call{ID: "2", Name: "runtime_version", Args: Object{"extra": "x"}}); !failed {
		t.Fatal("runtime_version 应拒绝多余参数")
	}
}

func TestToolListFiles(t *testing.T) {
	ws := t.TempDir()
	// 空目录
	out, failed := executeTool(ws, Call{ID: "1", Name: "list_files", Args: Object{}})
	if failed || out != "（空目录）" {
		t.Fatalf("空目录输出异常: %q %v", out, failed)
	}

	// 创建隐藏文件、普通文件、子目录
	if err := os.WriteFile(filepath.Join(ws, ".hidden"), []byte("secret"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ws, "b.txt"), []byte("b"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ws, "a.txt"), []byte("a"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(ws, "sub"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(ws, "sub", "inner.txt"), []byte("in"), 0o644); err != nil {
		t.Fatal(err)
	}

	out, failed = executeTool(ws, Call{ID: "2", Name: "list_files", Args: Object{}})
	if failed {
		t.Fatalf("list_files 失败: %s", out)
	}
	if out != "a.txt\nb.txt\nsub/" {
		t.Fatalf("list_files 排序或格式不符:\ngot:\n%s", out)
	}

	// 子目录查询
	subOut, failed := executeTool(ws, Call{ID: "3", Name: "list_files", Args: Object{"path": "sub"}})
	if failed || subOut != "inner.txt" {
		t.Fatalf("子目录 list_files 异常: %q %v", subOut, failed)
	}

	// 超过 50 个条目截断测试
	manyDir := filepath.Join(ws, "many")
	if err := os.Mkdir(manyDir, 0o755); err != nil {
		t.Fatal(err)
	}
	for i := range 60 {
		name := fmt.Sprintf("file_%02d.txt", i)
		if err := os.WriteFile(filepath.Join(manyDir, name), []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	manyOut, failed := executeTool(ws, Call{ID: "4", Name: "list_files", Args: Object{"path": "many"}})
	if failed || !strings.Contains(manyOut, "已截断") || !strings.Contains(manyOut, "file_49.txt") || strings.Contains(manyOut, "file_50.txt") {
		t.Fatalf("超过 50 项未正确截断: %s", manyOut)
	}
}

func TestToolReadFile(t *testing.T) {
	ws := t.TempDir()
	sample := "第一行\n第二行\n第三行\n第四行\n"
	if err := os.WriteFile(filepath.Join(ws, "sample.txt"), []byte(sample), 0o644); err != nil {
		t.Fatal(err)
	}

	// 全量读取带行号
	out, failed := executeTool(ws, Call{ID: "1", Name: "read_file", Args: Object{"path": "sample.txt"}})
	if failed || out != "1: 第一行\n2: 第二行\n3: 第三行\n4: 第四行" {
		t.Fatalf("read_file 输出不符:\ngot:\n%s", out)
	}

	// offset + limit 分页读取（使用 float64 模拟 JSON 解码结果）
	out, failed = executeTool(ws, Call{ID: "2", Name: "read_file", Args: Object{
		"path":   "sample.txt",
		"offset": float64(2),
		"limit":  float64(2),
	}})
	if failed || !strings.HasPrefix(out, "2: 第二行\n3: 第三行\n") || !strings.Contains(out, "offset=4") {
		t.Fatalf("分页读取异常:\ngot:\n%s", out)
	}

	// 16KB 字节截断 + UTF-8 安全校验
	bigLine := strings.Repeat("中", 7000) // ~21KB UTF-8
	if err := os.WriteFile(filepath.Join(ws, "big.txt"), []byte(bigLine), 0o644); err != nil {
		t.Fatal(err)
	}
	out, failed = executeTool(ws, Call{ID: "3", Name: "read_file", Args: Object{"path": "big.txt"}})
	if failed || !strings.Contains(out, "已截断") || !utf8.ValidString(out) {
		t.Fatalf("16KB 截断异常: failed=%v validUTF8=%v len=%d", failed, utf8.ValidString(out), len(out))
	}

	// 非法 UTF-8 二进制文件应报错
	if err := os.WriteFile(filepath.Join(ws, "bin.dat"), []byte{0xff, 0xfe, 0xfd}, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, failed := executeTool(ws, Call{ID: "4", Name: "read_file", Args: Object{"path": "bin.dat"}}); !failed {
		t.Fatal("二进制文件应返回错误")
	}
}

func TestToolWriteFile(t *testing.T) {
	ws := t.TempDir()
	out, failed := executeTool(ws, Call{
		ID:   "1",
		Name: "write_file",
		Args: Object{"path": "nested/dir/note.txt", "content": "hello\nworld\n"},
	})
	if failed || !strings.Contains(out, "12 字节") || !strings.Contains(out, "2 行") {
		t.Fatalf("write_file 返回异常: out=%q failed=%v", out, failed)
	}
	data, err := os.ReadFile(filepath.Join(ws, "nested", "dir", "note.txt"))
	if err != nil || string(data) != "hello\nworld\n" {
		t.Fatalf("写入文件内容不符: %q %v", string(data), err)
	}
}

func TestToolEditFile(t *testing.T) {
	ws := t.TempDir()
	target := filepath.Join(ws, "doc.txt")
	if err := os.WriteFile(target, []byte("alpha\nbeta\nalpha\ngamma\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	// 0 次匹配 -> 报错且文件未改动
	out, failed := executeTool(ws, Call{
		ID:   "1",
		Name: "edit_file",
		Args: Object{"path": "doc.txt", "old_text": "not_found", "new_text": "x"},
	})
	if !failed || !strings.Contains(out, "未找到") {
		t.Fatalf("0 匹配应报错: out=%q failed=%v", out, failed)
	}

	// 多次匹配 -> 报错且文件未改动
	out, failed = executeTool(ws, Call{
		ID:   "2",
		Name: "edit_file",
		Args: Object{"path": "doc.txt", "old_text": "alpha", "new_text": "ALPHA"},
	})
	if !failed || !strings.Contains(out, "2 处匹配") {
		t.Fatalf("多处匹配应报错: out=%q failed=%v", out, failed)
	}

	// 空 old_text -> 报错
	if _, failed := executeTool(ws, Call{
		ID:   "3",
		Name: "edit_file",
		Args: Object{"path": "doc.txt", "old_text": "", "new_text": "x"},
	}); !failed {
		t.Fatal("空 old_text 应报错")
	}

	// 唯一匹配 -> 成功替换
	out, failed = executeTool(ws, Call{
		ID:   "4",
		Name: "edit_file",
		Args: Object{"path": "doc.txt", "old_text": "beta", "new_text": "BETA"},
	})
	if failed || !strings.Contains(out, "替换 1 处") {
		t.Fatalf("唯一匹配编辑失败: out=%q failed=%v", out, failed)
	}
	data, err := os.ReadFile(target)
	if err != nil || string(data) != "alpha\nBETA\nalpha\ngamma\n" {
		t.Fatalf("编辑后内容不符: %q %v", string(data), err)
	}
}

func TestToolShell(t *testing.T) {
	ws := t.TempDir()
	realWS, err := resolveWorkspaceRoot(ws)
	if err != nil {
		t.Fatal(err)
	}

	// 正常执行且工作目录正确
	out, failed := executeTool(ws, Call{
		ID:   "1",
		Name: "shell",
		Args: Object{"command": "pwd && echo hello_err >&2"},
	})
	if failed || !strings.Contains(out, "exit_code=0") || !strings.Contains(out, realWS) || !strings.Contains(out, "hello_err") {
		t.Fatalf("shell 执行异常: out=%q failed=%v", out, failed)
	}

	// 非零退出码
	out, failed = executeTool(ws, Call{
		ID:   "2",
		Name: "shell",
		Args: Object{"command": "echo bad; exit 7"},
	})
	if !failed || !strings.Contains(out, "exit_code=7") || !strings.Contains(out, "bad") {
		t.Fatalf("非零退出码处理异常: out=%q failed=%v", out, failed)
	}

	// 超时控制（sleep 5，超时设 1 秒，应尽快返回）
	start := time.Now()
	out, failed = executeTool(ws, Call{
		ID:   "3",
		Name: "shell",
		Args: Object{"command": "sleep 5", "timeout_seconds": float64(1)},
	})
	elapsed := time.Since(start)
	if !failed || !strings.Contains(out, "超时") {
		t.Fatalf("超时命令未返回超时错误: out=%q failed=%v", out, failed)
	}
	if elapsed > 4*time.Second {
		t.Fatalf("超时回收过慢: %v", elapsed)
	}

	// 输出超过 8KB 截断
	out, failed = executeTool(ws, Call{
		ID:   "4",
		Name: "shell",
		Args: Object{"command": "awk 'BEGIN{for(i=0;i<20000;i++) printf \"A\"}'"},
	})
	if failed || !strings.Contains(out, "已截断") || len(out) > maxShellOutputBytes+256 {
		t.Fatalf("shell 输出未按 8KB 截断: failed=%v len=%d", failed, len(out))
	}
}

func TestWorkspaceSandboxTraversalAndSymlinkEscape(t *testing.T) {
	parent := t.TempDir()
	ws := filepath.Join(parent, "workspace")
	outside := filepath.Join(parent, "outside")
	if err := os.MkdirAll(ws, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(outside, 0o755); err != nil {
		t.Fatal(err)
	}
	secretFile := filepath.Join(outside, "secret.txt")
	if err := os.WriteFile(secretFile, []byte("top-secret"), 0o644); err != nil {
		t.Fatal(err)
	}

	// 1. 相对路径 .. 越界
	for _, tool := range []Call{
		{ID: "1", Name: "list_files", Args: Object{"path": ".."}},
		{ID: "2", Name: "read_file", Args: Object{"path": "../outside/secret.txt"}},
		{ID: "3", Name: "write_file", Args: Object{"path": "sub/../../outside/pwn.txt", "content": "x"}},
		{ID: "4", Name: "edit_file", Args: Object{"path": "../outside/secret.txt", "old_text": "top", "new_text": "no"}},
	} {
		if out, failed := executeTool(ws, tool); !failed {
			t.Fatalf("应拒绝 .. 越界 (%s): out=%q", tool.Name, out)
		}
	}

	// 2. 绝对路径越界
	if out, failed := executeTool(ws, Call{ID: "5", Name: "read_file", Args: Object{"path": secretFile}}); !failed {
		t.Fatalf("应拒绝沙箱外绝对路径: out=%q", out)
	}
	if out, failed := executeTool(ws, Call{ID: "6", Name: "write_file", Args: Object{"path": filepath.Join(outside, "abs.txt"), "content": "x"}}); !failed {
		t.Fatalf("应拒绝向沙箱外绝对路径写入: out=%q", out)
	}

	// 3. 指向外部文件的符号链接
	linkFile := filepath.Join(ws, "link_secret.txt")
	if err := os.Symlink(secretFile, linkFile); err != nil {
		t.Fatal(err)
	}
	if out, failed := executeTool(ws, Call{ID: "7", Name: "read_file", Args: Object{"path": "link_secret.txt"}}); !failed {
		t.Fatalf("应拒绝读取指向外部文件的符号链接: out=%q", out)
	}
	if out, failed := executeTool(ws, Call{ID: "8", Name: "edit_file", Args: Object{"path": "link_secret.txt", "old_text": "top", "new_text": "no"}}); !failed {
		t.Fatalf("应拒绝编辑指向外部文件的符号链接: out=%q", out)
	}

	// 4. 指向外部目录的符号链接（含 write_file 创建不存在的子目录与新文件）
	linkDir := filepath.Join(ws, "link_out")
	if err := os.Symlink(outside, linkDir); err != nil {
		t.Fatal(err)
	}
	if out, failed := executeTool(ws, Call{ID: "9", Name: "list_files", Args: Object{"path": "link_out"}}); !failed {
		t.Fatalf("应拒绝列出指向外部目录的符号链接: out=%q", out)
	}
	if out, failed := executeTool(ws, Call{ID: "10", Name: "write_file", Args: Object{"path": "link_out/newdir/escaped.txt", "content": "bad"}}); !failed {
		t.Fatalf("应拒绝通过外部目录符号链接写入新文件: out=%q", out)
	}
	if _, statErr := os.Stat(filepath.Join(outside, "newdir", "escaped.txt")); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatalf("外部目录不应被创建 escaped.txt")
	}

	// 5. 指向外部不存在文件的悬空符号链接（dangling symlink）
	danglingLink := filepath.Join(ws, "dangling.txt")
	danglingTarget := filepath.Join(outside, "created_via_dangling.txt")
	if err := os.Symlink(danglingTarget, danglingLink); err != nil {
		t.Fatal(err)
	}
	if out, failed := executeTool(ws, Call{ID: "11", Name: "write_file", Args: Object{"path": "dangling.txt", "content": "bad"}}); !failed {
		t.Fatalf("应拒绝通过悬空符号链接写入外部文件: out=%q", out)
	}
	if _, statErr := os.Stat(danglingTarget); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatalf("悬空符号链接目标不应被创建")
	}

	// 6. 指向工作目录内部的合法符号链接应允许读取
	insideFile := filepath.Join(ws, "inside.txt")
	if err := os.WriteFile(insideFile, []byte("safe-content"), 0o644); err != nil {
		t.Fatal(err)
	}
	insideLink := filepath.Join(ws, "inside_link.txt")
	if err := os.Symlink(insideFile, insideLink); err != nil {
		t.Fatal(err)
	}
	out, failed := executeTool(ws, Call{ID: "12", Name: "read_file", Args: Object{"path": "inside_link.txt"}})
	if failed || out != "1: safe-content" {
		t.Fatalf("沙箱内合法符号链接应允许读取: out=%q failed=%v", out, failed)
	}
}
