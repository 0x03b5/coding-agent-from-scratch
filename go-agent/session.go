package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"
)

const sessionSchemaVersion = 1

var sessionIDPattern = regexp.MustCompile(`^[a-zA-Z0-9._-]{1,64}$`)

// SessionRecord 是持久化到磁盘的单个会话快照（JSON 文件结构，对应 Java 的 SessionRecord DTO）。
type SessionRecord struct {
	Version     int          `json:"version"`
	SessionID   string       `json:"session_id"`
	Protocol    string       `json:"protocol"`
	Model       string       `json:"model"`
	Cwd         string       `json:"cwd,omitempty"`
	Title       string       `json:"title,omitempty"`
	CreatedAt   string       `json:"created_at"`
	UpdatedAt   string       `json:"updated_at"`
	History     []Object     `json:"history"`
	Usage       SessionUsage `json:"usage"`
	Compactions int          `json:"compactions"`
}

// SessionSummary 用于 /sessions 与 ACP session/list 列表展示的精简元数据。
type SessionSummary struct {
	SessionID    string `json:"session_id"`
	Protocol     string `json:"protocol"`
	Model        string `json:"model"`
	Cwd          string `json:"cwd,omitempty"`
	Title        string `json:"title,omitempty"`
	UpdatedAt    string `json:"updated_at"`
	MessageCount int    `json:"message_count"`
	TotalTokens  int64  `json:"total_tokens"`
	Compactions  int    `json:"compactions"`
}

// SessionStore 负责将会话以原子写方式持久化为 <Dir>/<sessionId>.json 文件。
type SessionStore struct {
	Dir string
}

// DefaultSessionDir 返回工作目录下的默认会话存储路径：<workspaceRoot>/.agent/sessions。
func DefaultSessionDir(workspaceRoot string) string {
	return filepath.Join(workspaceRoot, ".agent", "sessions")
}

// NewSessionStore 创建会话存储实例。
func NewSessionStore(dir string) *SessionStore {
	return &SessionStore{Dir: dir}
}

// ValidateSessionID 严格校验 sessionId，防止路径穿越（拒绝空值、/、\、.. 及非安全字符）。
func ValidateSessionID(id string) error {
	if id == "" {
		return errors.New("session_id 不能为空")
	}
	if id == "." || id == ".." || strings.Contains(id, "..") || strings.ContainsAny(id, `/\`) {
		return fmt.Errorf("session_id 包含非法路径字符: %q", id)
	}
	if !sessionIDPattern.MatchString(id) {
		return fmt.Errorf("session_id 仅允许 1~64 位字母、数字、点、下划线或短横线: %q", id)
	}
	return nil
}

// NewSessionID 生成易读且低冲突的默认会话 ID，例如 20261227-172000-a1b2。
func NewSessionID() string {
	var buf [2]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return time.Now().Format("20060102-150405") + "-0000"
	}
	return fmt.Sprintf("%s-%s", time.Now().Format("20060102-150405"), hex.EncodeToString(buf[:]))
}

// Path 校验 sessionID 并返回对应的 JSON 文件绝对/规范路径。
func (s *SessionStore) Path(sessionID string) (string, error) {
	if err := ValidateSessionID(sessionID); err != nil {
		return "", err
	}
	if strings.TrimSpace(s.Dir) == "" {
		return "", errors.New("会话目录不能为空")
	}
	return filepath.Join(s.Dir, sessionID+".json"), nil
}

// Save 将会话记录以“同目录临时文件 + os.Rename”的原子方式写入磁盘，避免中途崩溃损坏原文件。
func (s *SessionStore) Save(record SessionRecord) (string, error) {
	targetPath, err := s.Path(record.SessionID)
	if err != nil {
		return "", err
	}
	if err := os.MkdirAll(s.Dir, 0o755); err != nil {
		return "", fmt.Errorf("创建会话目录失败: %w", err)
	}

	now := time.Now().UTC().Format(time.RFC3339Nano)
	if record.Version == 0 {
		record.Version = sessionSchemaVersion
	}
	if record.CreatedAt == "" {
		record.CreatedAt = now
	}
	if record.UpdatedAt == "" {
		record.UpdatedAt = now
	}
	if record.History == nil {
		record.History = []Object{}
	}

	data, err := json.MarshalIndent(record, "", "  ")
	if err != nil {
		return "", fmt.Errorf("序列化会话记录失败: %w", err)
	}
	data = append(data, '\n')

	tmpFile, err := os.CreateTemp(s.Dir, ".session-*.tmp")
	if err != nil {
		return "", fmt.Errorf("创建会话临时文件失败: %w", err)
	}
	tmpPath := tmpFile.Name()
	// 若后续步骤失败则清理残留临时文件（Rename 成功后 Remove 会静默忽略）。
	defer func() { _ = os.Remove(tmpPath) }()

	if _, err := tmpFile.Write(data); err != nil {
		_ = tmpFile.Close()
		return "", fmt.Errorf("写入会话临时文件失败: %w", err)
	}
	if err := tmpFile.Sync(); err != nil {
		_ = tmpFile.Close()
		return "", fmt.Errorf("刷盘会话临时文件失败: %w", err)
	}
	if err := tmpFile.Close(); err != nil {
		return "", fmt.Errorf("关闭会话临时文件失败: %w", err)
	}
	if err := os.Rename(tmpPath, targetPath); err != nil {
		return "", fmt.Errorf("原子替换会话文件失败: %w", err)
	}
	return targetPath, nil
}

// Load 从磁盘读取并解析指定 sessionID 的会话快照。
func (s *SessionStore) Load(sessionID string) (SessionRecord, error) {
	targetPath, err := s.Path(sessionID)
	if err != nil {
		return SessionRecord{}, err
	}
	raw, err := os.ReadFile(targetPath)
	if err != nil {
		return SessionRecord{}, fmt.Errorf("读取会话文件失败: %w", err)
	}
	var rec SessionRecord
	if err := json.Unmarshal(raw, &rec); err != nil {
		return SessionRecord{}, fmt.Errorf("解析会话文件失败: %w", err)
	}
	if rec.Version != 0 && rec.Version != sessionSchemaVersion {
		return SessionRecord{}, fmt.Errorf("不支持的会话文件版本: %d", rec.Version)
	}
	if rec.SessionID == "" {
		rec.SessionID = sessionID
	}
	if err := ValidateSessionID(rec.SessionID); err != nil {
		return SessionRecord{}, err
	}
	if rec.History == nil {
		rec.History = []Object{}
	}
	return rec, nil
}

// List 扫描会话目录并按更新时间倒序（最新在前）返回所有有效会话的摘要列表。
func (s *SessionStore) List() ([]SessionSummary, error) {
	if strings.TrimSpace(s.Dir) == "" {
		return nil, errors.New("会话目录不能为空")
	}
	entries, err := os.ReadDir(s.Dir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil
		}
		return nil, fmt.Errorf("读取会话目录失败: %w", err)
	}

	var summaries []SessionSummary
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		if strings.HasPrefix(name, ".") || !strings.HasSuffix(name, ".json") {
			continue
		}
		id := strings.TrimSuffix(name, ".json")
		if err := ValidateSessionID(id); err != nil {
			continue
		}
		rec, err := s.Load(id)
		if err != nil {
			continue
		}
		title := strings.TrimSpace(rec.Title)
		if title == "" {
			title = deriveSessionTitle(rec.History)
		}
		summaries = append(summaries, SessionSummary{
			SessionID:    rec.SessionID,
			Protocol:     rec.Protocol,
			Model:        rec.Model,
			Cwd:          rec.Cwd,
			Title:        title,
			UpdatedAt:    rec.UpdatedAt,
			MessageCount: len(rec.History),
			TotalTokens:  rec.Usage.TotalTokens,
			Compactions:  rec.Compactions,
		})
	}

	slices.SortFunc(summaries, func(a, b SessionSummary) int {
		ta, erra := parseSessionTime(a.UpdatedAt)
		tb, errb := parseSessionTime(b.UpdatedAt)
		if erra == nil && errb == nil {
			if tb.After(ta) {
				return 1
			}
			if ta.After(tb) {
				return -1
			}
		} else if a.UpdatedAt != b.UpdatedAt {
			return strings.Compare(b.UpdatedAt, a.UpdatedAt)
		}
		return strings.Compare(b.SessionID, a.SessionID)
	})
	return summaries, nil
}

// FindLatest 返回最近更新的会话记录；当尚无任何会话时返回 found=false, err=nil。
func (s *SessionStore) FindLatest() (SessionRecord, bool, error) {
	summaries, err := s.List()
	if err != nil {
		return SessionRecord{}, false, err
	}
	if len(summaries) == 0 {
		return SessionRecord{}, false, nil
	}
	rec, err := s.Load(summaries[0].SessionID)
	if err != nil {
		return SessionRecord{}, false, err
	}
	return rec, true, nil
}

func parseSessionTime(raw string) (time.Time, error) {
	if t, err := time.Parse(time.RFC3339Nano, raw); err == nil {
		return t, nil
	}
	return time.Parse(time.RFC3339, raw)
}

// deriveSessionTitle 从历史消息中提取第一条非摘要用户提问作为简洁会话标题（供 ACP session/list 展示）。
func deriveSessionTitle(history []Object) string {
	for _, turn := range groupHistoryIntoTurns(history) {
		if isSummaryTurn(turn) {
			continue
		}
		d := digestTurn(turn)
		if d.userText != "" {
			return truncateRunes(collapseWhitespace(d.userText), 60)
		}
	}
	return ""
}
