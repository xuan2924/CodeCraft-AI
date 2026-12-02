package workspace

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
)

var (
	ErrNotFound         = errors.New("workspace or file not found")
	ErrInvalidPath      = errors.New("invalid or forbidden path")
	ErrNotEditable      = errors.New("path outside editable roots")
	ErrRevisionConflict = errors.New("revision conflict")
	ErrStaleFence       = errors.New("stale control fence epoch")
	ErrCapacityExceeded = errors.New("workspace capacity limit exceeded")
)

const (
	MaxWorkspaceFiles = 2000
	MaxWorkspaceDirs  = 500
	MaxWorkspaceBytes = 64 * 1024 * 1024
	MaxSingleFileSize = 2 * 1024 * 1024
)

// Limits defines per-workspace O(1) capacity boundaries enforced on writes.
type Limits struct {
	MaxFiles      int
	MaxDirs       int
	MaxBytes      int64
	MaxSingleFile int64
}

// DefaultLimits returns the default workspace capacity limits.
func DefaultLimits() Limits {
	return Limits{
		MaxFiles:      MaxWorkspaceFiles,
		MaxDirs:       MaxWorkspaceDirs,
		MaxBytes:      MaxWorkspaceBytes,
		MaxSingleFile: MaxSingleFileSize,
	}
}

type ProblemSpec struct {
	ID            string   `json:"id"`
	Title         string   `json:"title"`
	Language      string   `json:"language"`
	EditableRoots []string `json:"editableRoots"`
	Runtime       struct {
		CPUs           float64 `json:"cpus"`
		MemoryMiB      int     `json:"memoryMiB"`
		PIDs           int     `json:"pids"`
		TimeoutSeconds int     `json:"timeoutSeconds"`
	} `json:"runtime"`
}

type workspaceMeta struct {
	ProblemID string `json:"problemId"`
}

type FileChange struct {
	Path    string
	Kind    string // CREATE, UPDATE, DELETE
	Content string
}

type Snapshot struct {
	ExerciseID    string
	Revision      uint64
	FenceEpoch    uint64
	Paths         []string
	ContentSHA256 map[string]string
}

type HistoryEntry struct {
	CommitHash string
	Revision   uint64
	Message    string
	UnixMillis int64
}

type state struct {
	mu            sync.Mutex
	problemID     string
	editableRoots []string
	revision      uint64
	fenceEpoch    uint64
	fileCount     int
	dirCount      int
	totalBytes    int64
	dirs          map[string]struct{}
	fileSizes     map[string]int64
	fileHashes    map[string]string
}

type Manager struct {
	dataDir     string
	problemsDir string
	git         *GitWorker

	mu       sync.RWMutex
	limits   Limits
	states   map[string]*state
	problems map[string]ProblemSpec
}

func NewManager(dataDir, problemsDir string) (*Manager, error) {
	if err := os.MkdirAll(filepath.Join(dataDir, "workspaces"), 0o750); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Join(dataDir, "meta"), 0o750); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Join(dataDir, "git"), 0o750); err != nil {
		return nil, err
	}
	m := &Manager{
		dataDir:     dataDir,
		problemsDir: problemsDir,
		git:         NewGitWorker(),
		limits:      DefaultLimits(),
		states:      make(map[string]*state),
		problems:    make(map[string]ProblemSpec),
	}
	if err := m.loadProblems(); err != nil {
		return nil, err
	}
	return m, nil
}

// SetLimits updates capacity limits used for subsequent workspace operations.
func (m *Manager) SetLimits(l Limits) {
	def := DefaultLimits()
	if l.MaxFiles <= 0 {
		l.MaxFiles = def.MaxFiles
	}
	if l.MaxDirs <= 0 {
		l.MaxDirs = def.MaxDirs
	}
	if l.MaxBytes <= 0 {
		l.MaxBytes = def.MaxBytes
	}
	if l.MaxSingleFile <= 0 {
		l.MaxSingleFile = def.MaxSingleFile
	}
	m.mu.Lock()
	m.limits = l
	m.mu.Unlock()
}

func (m *Manager) currentLimits() Limits {
	m.mu.RLock()
	l := m.limits
	m.mu.RUnlock()
	return l
}

func (m *Manager) Close() {
	m.git.Close()
}

func (m *Manager) LoadedProblems() []string {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]string, 0, len(m.problems))
	for id := range m.problems {
		out = append(out, id)
	}
	sort.Strings(out)
	return out
}

func (m *Manager) Problem(id string) (ProblemSpec, bool) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	p, ok := m.problems[id]
	return p, ok
}

func (m *Manager) WorkspaceDir(exerciseID string) (string, error) {
	if !isSafeID(exerciseID) {
		return "", ErrInvalidPath
	}
	return filepath.Join(m.dataDir, "workspaces", exerciseID), nil
}

func (m *Manager) gitDir(exerciseID string) (string, error) {
	if !isSafeID(exerciseID) {
		return "", ErrInvalidPath
	}
	return filepath.Join(m.dataDir, "git", exerciseID+".git"), nil
}

func (m *Manager) loadProblems() error {
	entries, err := os.ReadDir(m.problemsDir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		pFile := filepath.Join(m.problemsDir, e.Name(), "problem.json")
		raw, err := os.ReadFile(pFile)
		if err != nil {
			continue
		}
		var spec ProblemSpec
		if err := json.Unmarshal(raw, &spec); err != nil {
			return fmt.Errorf("parse %s: %w", pFile, err)
		}
		if spec.ID == "" {
			spec.ID = e.Name()
		}
		if len(spec.EditableRoots) == 0 {
			spec.EditableRoots = []string{"src/main/java", "src/test/java"}
		}
		if spec.Runtime.TimeoutSeconds <= 0 {
			spec.Runtime.TimeoutSeconds = 30
		}
		m.problems[spec.ID] = spec
	}
	return nil
}

func (m *Manager) Create(ctx context.Context, exerciseID, problemID string) (*Snapshot, error) {
	if !isSafeID(exerciseID) {
		return nil, ErrInvalidPath
	}
	spec, ok := m.Problem(problemID)
	if !ok {
		return nil, fmt.Errorf("%w: problem %s", ErrNotFound, problemID)
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, err
	}
	gitDir, err := m.gitDir(exerciseID)
	if err != nil {
		return nil, err
	}
	starterDir := filepath.Join(m.problemsDir, problemID, "starter")
	if _, err := os.Stat(starterDir); err != nil {
		return nil, fmt.Errorf("%w: starter for %s", ErrNotFound, problemID)
	}
	_ = os.RemoveAll(wsDir)
	_ = os.RemoveAll(gitDir)
	if err := copyDir(starterDir, wsDir); err != nil {
		return nil, err
	}
	if err := initGitRepo(ctx, gitDir, wsDir); err != nil {
		return nil, err
	}
	if err := m.writeMeta(exerciseID, spec.ID); err != nil {
		return nil, err
	}

	st := &state{
		problemID:     problemID,
		editableRoots: append([]string(nil), spec.EditableRoots...),
		revision:      1,
		fenceEpoch:    0,
		dirs:          make(map[string]struct{}),
		fileSizes:     make(map[string]int64),
		fileHashes:    make(map[string]string),
	}
	if err := scanWorkspaceLocked(wsDir, st); err != nil {
		return nil, err
	}
	m.mu.Lock()
	m.states[exerciseID] = st
	m.mu.Unlock()
	return snapshotFromState(exerciseID, st), nil
}

func (m *Manager) Delete(ctx context.Context, exerciseID string) error {
	if !isSafeID(exerciseID) {
		return ErrInvalidPath
	}
	flushErr := m.git.Drop(ctx, exerciseID)
	m.mu.Lock()
	delete(m.states, exerciseID)
	m.mu.Unlock()
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return err
	}
	gitDir, err := m.gitDir(exerciseID)
	if err != nil {
		return err
	}
	if err := os.Remove(m.metaPath(exerciseID)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("remove workspace metadata: %w", err)
	}
	if err := os.RemoveAll(gitDir); err != nil {
		return fmt.Errorf("remove workspace git dir: %w", err)
	}
	if err := os.RemoveAll(wsDir); err != nil {
		return fmt.Errorf("remove workspace dir: %w", err)
	}
	return flushErr
}

func (m *Manager) GetSnapshot(ctx context.Context, exerciseID string) (*Snapshot, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	return snapshotFromState(exerciseID, st), nil
}

func (m *Manager) ReadFile(ctx context.Context, exerciseID, relPath string) (content, hash string, revision uint64, err error) {
	clean, err := sanitizeRelPath(relPath)
	if err != nil {
		return "", "", 0, err
	}
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return "", "", 0, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return "", "", 0, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	root, err := os.OpenRoot(wsDir)
	if err != nil {
		return "", "", 0, fmt.Errorf("%w: open workspace root: %w", ErrNotFound, err)
	}
	defer func() {
		if closeErr := root.Close(); closeErr != nil && err == nil {
			err = fmt.Errorf("close workspace root: %w", closeErr)
		}
	}()

	if err := checkNoSymlinkPath(root, clean, true); err != nil {
		return "", "", 0, err
	}
	info, err := root.Lstat(clean)
	if err != nil {
		return "", "", 0, fmt.Errorf("%w: stat %s: %w", ErrNotFound, clean, err)
	}
	if isLinkMode(info.Mode()) || info.IsDir() {
		return "", "", 0, ErrInvalidPath
	}
	lim := m.currentLimits()
	if info.Size() > lim.MaxSingleFile {
		return "", "", 0, ErrCapacityExceeded
	}
	data, err := root.ReadFile(clean)
	if err != nil {
		return "", "", 0, fmt.Errorf("%w: read %s: %w", ErrNotFound, clean, err)
	}
	return string(data), sha256Hex(data), st.revision, nil
}

func (m *Manager) ReadCandidateSources(ctx context.Context, exerciseID string) (files map[string][]byte, revision uint64, err error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, 0, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, 0, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	root, err := os.OpenRoot(wsDir)
	if err != nil {
		return nil, 0, fmt.Errorf("%w: open workspace root: %w", ErrNotFound, err)
	}
	defer func() {
		if closeErr := root.Close(); closeErr != nil && err == nil {
			err = fmt.Errorf("close workspace root: %w", closeErr)
		}
	}()

	files = make(map[string][]byte)
	for rel := range st.fileHashes {
		if !isInsideEditableRoots(rel, st.editableRoots) {
			continue
		}
		if err := checkNoSymlinkPath(root, rel, true); err != nil {
			continue
		}
		data, err := root.ReadFile(rel)
		if err != nil {
			continue
		}
		files[rel] = data
	}
	return files, st.revision, nil
}

func (m *Manager) ApplyBatch(
	ctx context.Context,
	exerciseID string,
	expectedRev uint64,
	fenceEpoch uint64,
	commitMsg string,
	changes []FileChange,
) (snapshot *Snapshot, changed bool, err error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, false, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, false, err
	}
	gitDir, err := m.gitDir(exerciseID)
	if err != nil {
		return nil, false, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	if err := checkFenceLocked(st, fenceEpoch); err != nil {
		return nil, false, err
	}
	if expectedRev == 0 || st.revision != expectedRev {
		return nil, false, fmt.Errorf("%w: expected %d, actual %d", ErrRevisionConflict, expectedRev, st.revision)
	}

	root, err := os.OpenRoot(wsDir)
	if err != nil {
		return nil, false, fmt.Errorf("%w: open workspace root: %w", ErrNotFound, err)
	}
	defer func() {
		if closeErr := root.Close(); closeErr != nil && err == nil {
			err = fmt.Errorf("close workspace root: %w", closeErr)
		}
	}()

	// Pre-validate every change (including intermediate symlinks) & O(1) capacity caps before touching disk
	lim := m.currentLimits()
	nextCount := st.fileCount
	nextDirs := st.dirCount
	nextBytes := st.totalBytes
	seenSizes := make(map[string]int64)
	addedDirs := make(map[string]struct{})
	onlyDeletes := true
	for _, c := range changes {
		clean, err := sanitizeRelPath(c.Path)
		if err != nil {
			return nil, false, err
		}
		if !isInsideEditableRoots(clean, st.editableRoots) {
			return nil, false, fmt.Errorf("%w: %s", ErrNotEditable, clean)
		}
		if err := checkNoSymlinkPath(root, clean, false); err != nil {
			return nil, false, err
		}
		kind := strings.ToUpper(strings.TrimSpace(c.Kind))
		oldSize, existed := st.fileSizes[clean]
		if prev, ok := seenSizes[clean]; ok {
			existed = prev >= 0
			oldSize = prev
		}
		if kind == "DELETE" {
			if existed {
				nextCount--
				nextBytes -= oldSize
				seenSizes[clean] = -1
			}
			continue
		}
		onlyDeletes = false
		sz := int64(len(c.Content))
		if sz > lim.MaxSingleFile {
			return nil, false, fmt.Errorf("%w: %s exceeds %d bytes", ErrCapacityExceeded, clean, lim.MaxSingleFile)
		}
		if existed {
			nextBytes += sz - oldSize
		} else {
			nextCount++
			nextBytes += sz
		}
		if dir := path.Dir(clean); dir != "." {
			for _, d := range dirPrefixes(dir) {
				if _, ok := st.dirs[d]; ok {
					continue
				}
				if _, ok := addedDirs[d]; ok {
					continue
				}
				addedDirs[d] = struct{}{}
				nextDirs++
			}
		}
		seenSizes[clean] = sz
	}
	if !onlyDeletes {
		if nextCount > lim.MaxFiles {
			return nil, false, fmt.Errorf("%w: file count %d exceeds limit %d", ErrCapacityExceeded, nextCount, lim.MaxFiles)
		}
		if nextDirs > lim.MaxDirs {
			return nil, false, fmt.Errorf("%w: directory count %d exceeds limit %d", ErrCapacityExceeded, nextDirs, lim.MaxDirs)
		}
		if nextBytes > lim.MaxBytes {
			return nil, false, fmt.Errorf("%w: total bytes %d exceeds limit %d", ErrCapacityExceeded, nextBytes, lim.MaxBytes)
		}
	}

	changed = false
	for _, c := range changes {
		clean, _ := sanitizeRelPath(c.Path)
		kind := strings.ToUpper(strings.TrimSpace(c.Kind))
		if kind == "DELETE" {
			if err := checkNoSymlinkPath(root, clean, false); err != nil {
				return nil, false, err
			}
			if _, exists := st.fileSizes[clean]; !exists {
				continue
			}
			if err := root.Remove(clean); err != nil && !errors.Is(err, os.ErrNotExist) {
				return nil, false, err
			}
			st.fileCount--
			st.totalBytes -= st.fileSizes[clean]
			delete(st.fileSizes, clean)
			delete(st.fileHashes, clean)
			changed = true
			continue
		}
		data := []byte(c.Content)
		hash := sha256Hex(data)
		if prevHash, exists := st.fileHashes[clean]; exists && prevHash == hash {
			continue
		}
		if dir := path.Dir(clean); dir != "." {
			if err := mkdirAllRoot(root, dir, func(created string) {
				if _, ok := st.dirs[created]; !ok {
					st.dirs[created] = struct{}{}
					st.dirCount = len(st.dirs)
				}
			}); err != nil {
				return nil, false, err
			}
		}
		if err := checkNoSymlinkPath(root, clean, false); err != nil {
			return nil, false, err
		}
		if err := atomicWriteRoot(root, clean, data); err != nil {
			return nil, false, err
		}
		if oldSz, exists := st.fileSizes[clean]; exists {
			st.totalBytes += int64(len(data)) - oldSz
		} else {
			st.fileCount++
			st.totalBytes += int64(len(data))
		}
		st.fileSizes[clean] = int64(len(data))
		st.fileHashes[clean] = hash
		changed = true
	}

	if changed {
		st.revision++
		msg := commitMsg
		if msg == "" {
			msg = fmt.Sprintf("rev %d", st.revision)
		}
		m.git.EnqueueCommit(ctx, exerciseID, gitDir, wsDir, fmt.Sprintf("[rev:%d] %s", st.revision, msg))
	}
	return snapshotFromState(exerciseID, st), changed, nil
}

func (m *Manager) VerifyFence(ctx context.Context, exerciseID string, fenceEpoch uint64) error {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return err
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	return checkFenceLocked(st, fenceEpoch)
}

// SyncExternalChanges rescans workspace files after a dev-container command/PTY exits.
func (m *Manager) SyncExternalChanges(ctx context.Context, exerciseID, source string) (uint64, []string, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return 0, nil, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return 0, nil, err
	}
	gitDir, err := m.gitDir(exerciseID)
	if err != nil {
		return 0, nil, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	prevHashes := make(map[string]string, len(st.fileHashes))
	for k, v := range st.fileHashes {
		prevHashes[k] = v
	}
	if err := scanWorkspaceLocked(wsDir, st); err != nil {
		return st.revision, nil, err
	}
	var changed []string
	for k, h := range st.fileHashes {
		if prevHashes[k] != h {
			changed = append(changed, k)
		}
	}
	for k := range prevHashes {
		if _, ok := st.fileHashes[k]; !ok {
			changed = append(changed, k)
		}
	}
	sort.Strings(changed)
	if len(changed) > 0 {
		st.revision++
		m.git.EnqueueCommit(ctx, exerciseID, gitDir, wsDir, fmt.Sprintf("[rev:%d] %s", st.revision, source))
	}
	return st.revision, changed, nil
}

func (m *Manager) Grep(ctx context.Context, exerciseID, pattern, pathPrefix string, isRegex bool, contextLines, limit uint32) (lines []string, revision uint64, truncated bool, err error) {
	if pattern == "" {
		return nil, 0, false, ErrInvalidPath
	}
	if limit == 0 || limit > 200 {
		limit = 100
	}
	if contextLines > 5 {
		contextLines = 5
	}
	var re *regexp.Regexp
	if isRegex {
		var err error
		re, err = regexp.Compile(pattern)
		if err != nil {
			return nil, 0, false, fmt.Errorf("invalid regex: %w", err)
		}
	}
	prefix := strings.TrimPrefix(strings.ReplaceAll(pathPrefix, "\\", "/"), "/")

	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, 0, false, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, 0, false, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	root, err := os.OpenRoot(wsDir)
	if err != nil {
		return nil, 0, false, fmt.Errorf("%w: open workspace root: %w", ErrNotFound, err)
	}
	defer func() {
		if closeErr := root.Close(); closeErr != nil && err == nil {
			err = fmt.Errorf("close workspace root: %w", closeErr)
		}
	}()

	paths := make([]string, 0, len(st.fileHashes))
	for p := range st.fileHashes {
		if prefix != "" && !strings.HasPrefix(p, prefix) {
			continue
		}
		paths = append(paths, p)
	}
	sort.Strings(paths)

	var out []string
	truncated = false
	for _, rel := range paths {
		if err := checkNoSymlinkPath(root, rel, true); err != nil {
			continue
		}
		data, err := root.ReadFile(rel)
		if err != nil {
			continue
		}
		lines := strings.Split(string(data), "\n")
		for idx, line := range lines {
			matched := false
			if isRegex {
				matched = re.MatchString(line)
			} else {
				matched = strings.Contains(line, pattern)
			}
			if !matched {
				continue
			}
			start := idx - int(contextLines)
			if start < 0 {
				start = 0
			}
			end := idx + int(contextLines)
			if end >= len(lines) {
				end = len(lines) - 1
			}
			for j := start; j <= end; j++ {
				if uint32(len(out)) >= limit {
					truncated = true
					return out, st.revision, truncated, nil
				}
				sep := ":"
				if j != idx {
					sep = "-"
				}
				out = append(out, fmt.Sprintf("%s%s%d%s%s", rel, sep, j+1, sep, strings.TrimRight(lines[j], "\r")))
			}
		}
	}
	return out, st.revision, truncated, nil
}

func (m *Manager) History(ctx context.Context, exerciseID string, limit uint32, commitHash string) ([]HistoryEntry, string, uint64, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, "", 0, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, "", 0, err
	}
	gitDir, err := m.gitDir(exerciseID)
	if err != nil {
		return nil, "", 0, err
	}
	if err := m.git.Flush(ctx, exerciseID); err != nil {
		return nil, "", 0, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	if limit == 0 || limit > 100 {
		limit = 30
	}
	raw, err := runGit(ctx, gitDir, wsDir, "log", "-n", strconv.Itoa(int(limit)), "--pretty=format:%H\t%at\t%s")
	if err != nil {
		return nil, "", st.revision, err
	}
	var entries []HistoryEntry
	for _, line := range strings.Split(strings.TrimSpace(raw), "\n") {
		if line == "" {
			continue
		}
		parts := strings.SplitN(line, "\t", 3)
		if len(parts) < 3 {
			continue
		}
		ts, _ := strconv.ParseInt(parts[1], 10, 64)
		entries = append(entries, HistoryEntry{
			CommitHash: parts[0],
			Revision:   extractRevFromMessage(parts[2]),
			Message:    parts[2],
			UnixMillis: ts * 1000,
		})
	}
	var diff string
	if commitHash != "" {
		if !isHexHash(commitHash) {
			return nil, "", st.revision, ErrInvalidPath
		}
		diff, err = runGit(ctx, gitDir, wsDir, "show", "--stat", "--patch", commitHash)
		if err != nil {
			return nil, "", st.revision, err
		}
		if len(diff) > 256*1024 {
			diff = diff[:256*1024] + "\n... (diff truncated)"
		}
	}
	return entries, diff, st.revision, nil
}

func (m *Manager) RestoreRevision(ctx context.Context, exerciseID string, expectedRev, fenceEpoch uint64, commitHash, mode string) (*Snapshot, bool, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, false, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, false, err
	}
	gitDir, err := m.gitDir(exerciseID)
	if err != nil {
		return nil, false, err
	}
	if err := m.git.Flush(ctx, exerciseID); err != nil {
		return nil, false, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	if err := checkFenceLocked(st, fenceEpoch); err != nil {
		return nil, false, err
	}
	if expectedRev == 0 || st.revision != expectedRev {
		return nil, false, fmt.Errorf("%w: expected %d, actual %d", ErrRevisionConflict, expectedRev, st.revision)
	}
	target := commitHash
	if strings.EqualFold(mode, "UNDO") && target == "" {
		target = "HEAD~1"
	} else if !isHexHash(target) {
		return nil, false, ErrInvalidPath
	}

	if _, err := runGit(ctx, gitDir, wsDir, "checkout", target, "--", "."); err != nil {
		return nil, false, err
	}
	if err := scanWorkspaceLocked(wsDir, st); err != nil {
		return nil, false, err
	}
	st.revision++
	m.git.EnqueueCommit(ctx, exerciseID, gitDir, wsDir, fmt.Sprintf("[rev:%d] restore %s", st.revision, target))
	return snapshotFromState(exerciseID, st), true, nil
}

func (m *Manager) getOrLoadState(exerciseID string) (*state, error) {
	if !isSafeID(exerciseID) {
		return nil, ErrInvalidPath
	}
	m.mu.RLock()
	st, ok := m.states[exerciseID]
	m.mu.RUnlock()
	if ok {
		return st, nil
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, err
	}
	if _, err := os.Stat(wsDir); err != nil {
		return nil, ErrNotFound
	}
	problemID := ""
	editableRoots := []string{"src/main/java", "src/test/java"}
	if meta, err := m.readMeta(exerciseID); err == nil && meta.ProblemID != "" {
		problemID = meta.ProblemID
		if spec, ok := m.Problem(meta.ProblemID); ok && len(spec.EditableRoots) > 0 {
			editableRoots = append([]string(nil), spec.EditableRoots...)
		}
	}
	reloaded := &state{
		problemID:     problemID,
		editableRoots: editableRoots,
		revision:      1,
		dirs:          make(map[string]struct{}),
		fileSizes:     make(map[string]int64),
		fileHashes:    make(map[string]string),
	}
	if err := scanWorkspaceLocked(wsDir, reloaded); err != nil {
		return nil, err
	}
	m.mu.Lock()
	if existing, exists := m.states[exerciseID]; exists {
		m.mu.Unlock()
		return existing, nil
	}
	m.states[exerciseID] = reloaded
	m.mu.Unlock()
	return reloaded, nil
}

func (m *Manager) metaPath(exerciseID string) string {
	return filepath.Join(m.dataDir, "meta", exerciseID+".json")
}

func (m *Manager) writeMeta(exerciseID, problemID string) error {
	raw, err := json.Marshal(workspaceMeta{ProblemID: problemID})
	if err != nil {
		return fmt.Errorf("marshal workspace metadata: %w", err)
	}
	if err := os.WriteFile(m.metaPath(exerciseID), raw, 0o640); err != nil {
		return fmt.Errorf("write workspace metadata: %w", err)
	}
	return nil
}

func (m *Manager) readMeta(exerciseID string) (workspaceMeta, error) {
	raw, err := os.ReadFile(m.metaPath(exerciseID))
	if err != nil {
		return workspaceMeta{}, err
	}
	var meta workspaceMeta
	if err := json.Unmarshal(raw, &meta); err != nil {
		return workspaceMeta{}, fmt.Errorf("parse workspace metadata: %w", err)
	}
	return meta, nil
}

func checkFenceLocked(st *state, fenceEpoch uint64) error {
	if fenceEpoch == 0 {
		return nil
	}
	if fenceEpoch < st.fenceEpoch {
		return fmt.Errorf("%w: got %d, active %d", ErrStaleFence, fenceEpoch, st.fenceEpoch)
	}
	if fenceEpoch > st.fenceEpoch {
		st.fenceEpoch = fenceEpoch
	}
	return nil
}

// scanWorkspaceLocked walks the workspace through os.OpenRoot so every read stays confined to
// the workspace directory even if a file/directory is swapped for an escaping link mid-scan.
func scanWorkspaceLocked(wsDir string, st *state) (err error) {
	root, err := os.OpenRoot(wsDir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("%w: workspace %s", ErrNotFound, wsDir)
		}
		return fmt.Errorf("open workspace root: %w", err)
	}
	defer func() {
		if closeErr := root.Close(); closeErr != nil && err == nil {
			err = fmt.Errorf("close workspace root: %w", closeErr)
		}
	}()
	rootFS := root.FS()

	dirs := make(map[string]struct{})
	sizes := make(map[string]int64)
	hashes := make(map[string]string)
	var totalBytes int64
	err = fs.WalkDir(rootFS, ".", func(p string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if p == "." {
			return nil
		}
		name := d.Name()
		if isLinkMode(d.Type()) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.IsDir() {
			if name == ".git" || name == "target" || name == ".idea" || name == "node_modules" {
				return fs.SkipDir
			}
			if !isForbiddenRel(p) {
				dirs[p] = struct{}{}
			}
			return nil
		}
		if isForbiddenRel(p) {
			return nil
		}
		info, infoErr := d.Info()
		if infoErr != nil || info.Size() > MaxSingleFileSize {
			return nil
		}
		data, readErr := fs.ReadFile(rootFS, p)
		if readErr != nil {
			return nil
		}
		sizes[p] = int64(len(data))
		hashes[p] = sha256Hex(data)
		totalBytes += int64(len(data))
		return nil
	})
	if err != nil {
		return fmt.Errorf("scan workspace: %w", err)
	}
	st.dirs = dirs
	st.dirCount = len(dirs)
	st.fileSizes = sizes
	st.fileHashes = hashes
	st.fileCount = len(sizes)
	st.totalBytes = totalBytes
	return nil
}

func snapshotFromState(exerciseID string, st *state) *Snapshot {
	paths := make([]string, 0, len(st.fileHashes))
	hashes := make(map[string]string, len(st.fileHashes))
	for p, h := range st.fileHashes {
		paths = append(paths, p)
		hashes[p] = h
	}
	sort.Strings(paths)
	return &Snapshot{
		ExerciseID:    exerciseID,
		Revision:      st.revision,
		FenceEpoch:    st.fenceEpoch,
		Paths:         paths,
		ContentSHA256: hashes,
	}
}

func sanitizeRelPath(raw string) (string, error) {
	if raw == "" || strings.ContainsRune(raw, '\x00') {
		return "", ErrInvalidPath
	}
	normalized := strings.ReplaceAll(strings.TrimSpace(raw), "\\", "/")
	if strings.HasPrefix(normalized, "/") || strings.Contains(normalized, ":") {
		return "", ErrInvalidPath
	}
	cleaned := path.Clean(normalized)
	if cleaned == "." || cleaned == ".." || strings.HasPrefix(cleaned, "../") || strings.Contains(cleaned, "/../") {
		return "", ErrInvalidPath
	}
	if isForbiddenRel(cleaned) {
		return "", ErrInvalidPath
	}
	return cleaned, nil
}

func isForbiddenRel(rel string) bool {
	for _, seg := range strings.Split(rel, "/") {
		if seg == ".git" {
			return true
		}
	}
	return false
}

func isLinkMode(mode fs.FileMode) bool {
	return mode&(os.ModeSymlink|fs.ModeIrregular) != 0
}

// checkNoSymlinkPath validates every path component inside root with Lstat so neither
// intermediate directory symlinks/junctions nor final symlink targets can escape editableRoots.
func checkNoSymlinkPath(root *os.Root, clean string, requireExist bool) error {
	parts := strings.Split(clean, "/")
	cur := ""
	for i, part := range parts {
		if cur == "" {
			cur = part
		} else {
			cur = cur + "/" + part
		}
		isLast := i == len(parts)-1
		info, err := root.Lstat(cur)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				if requireExist {
					return fmt.Errorf("%w: %s: %w", ErrNotFound, cur, err)
				}
				return nil
			}
			return fmt.Errorf("%w: lstat %s: %w", ErrInvalidPath, cur, err)
		}
		if isLinkMode(info.Mode()) {
			return ErrInvalidPath
		}
		if !isLast && !info.IsDir() {
			return ErrInvalidPath
		}
		if isLast && info.IsDir() {
			return ErrInvalidPath
		}
	}
	return nil
}

func isInsideEditableRoots(rel string, roots []string) bool {
	for _, r := range roots {
		cleanRoot := strings.TrimSuffix(strings.TrimPrefix(strings.ReplaceAll(r, "\\", "/"), "/"), "/")
		if rel == cleanRoot || strings.HasPrefix(rel, cleanRoot+"/") {
			return true
		}
	}
	return false
}

func dirPrefixes(dir string) []string {
	parts := strings.Split(dir, "/")
	out := make([]string, 0, len(parts))
	cur := ""
	for _, p := range parts {
		if p == "" || p == "." {
			continue
		}
		if cur == "" {
			cur = p
		} else {
			cur = cur + "/" + p
		}
		out = append(out, cur)
	}
	return out
}

func mkdirAllRoot(root *os.Root, dir string, onCreate func(string)) error {
	for _, cur := range dirPrefixes(dir) {
		info, err := root.Lstat(cur)
		if err == nil {
			if isLinkMode(info.Mode()) || !info.IsDir() {
				return ErrInvalidPath
			}
			if onCreate != nil {
				onCreate(cur)
			}
			continue
		}
		if !errors.Is(err, os.ErrNotExist) {
			return ErrInvalidPath
		}
		if err := root.Mkdir(cur, 0o750); err != nil {
			return err
		}
		if onCreate != nil {
			onCreate(cur)
		}
	}
	return nil
}

func atomicWriteRoot(root *os.Root, rel string, data []byte) error {
	tmp := rel + ".cc_tmp"
	if info, err := root.Lstat(tmp); err == nil && (isLinkMode(info.Mode()) || info.IsDir()) {
		return ErrInvalidPath
	}
	f, err := root.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o640)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		_ = root.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		_ = root.Remove(tmp)
		return err
	}
	return root.Rename(tmp, rel)
}

func copyDir(src, dst string) error {
	return filepath.WalkDir(src, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, p)
		if err != nil {
			return err
		}
		target := filepath.Join(dst, rel)
		if d.IsDir() {
			if d.Name() == ".git" {
				return filepath.SkipDir
			}
			return os.MkdirAll(target, 0o750)
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		in, err := os.Open(p)
		if err != nil {
			return err
		}
		defer in.Close()
		if err := os.MkdirAll(filepath.Dir(target), 0o750); err != nil {
			return err
		}
		out, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o640)
		if err != nil {
			return err
		}
		_, cpErr := io.Copy(out, in)
		closeErr := out.Close()
		if cpErr != nil {
			return cpErr
		}
		return closeErr
	})
}

func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func isSafeID(id string) bool {
	if len(id) < 3 || len(id) > 80 {
		return false
	}
	for _, r := range id {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_') {
			return false
		}
	}
	return true
}

func isHexHash(s string) bool {
	if len(s) < 6 || len(s) > 64 {
		return false
	}
	for _, r := range s {
		if !((r >= 'a' && r <= 'f') || (r >= '0' && r <= '9')) {
			return false
		}
	}
	return true
}

func extractRevFromMessage(msg string) uint64 {
	if !strings.HasPrefix(msg, "[rev:") {
		return 0
	}
	end := strings.IndexByte(msg, ']')
	if end <= 5 {
		return 0
	}
	v, _ := strconv.ParseUint(msg[5:end], 10, 64)
	return v
}
