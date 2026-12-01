package workspace

import (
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
	MaxWorkspaceBytes = 64 * 1024 * 1024
	MaxSingleFileSize = 2 * 1024 * 1024
)

type ProblemSpec struct {
	ID            string   `json:"id"`
	Title         string   `json:"title"`
	Language      string   `json:"language"`
	EditableRoots []string `json:"editableRoots"`
	Runtime       struct {
		CPUs           int `json:"cpus"`
		MemoryMiB      int `json:"memoryMiB"`
		PIDs           int `json:"pids"`
		TimeoutSeconds int `json:"timeoutSeconds"`
	} `json:"runtime"`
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
	totalBytes    int64
	fileSizes     map[string]int64
	fileHashes    map[string]string
}

type Manager struct {
	dataDir     string
	problemsDir string
	git         *GitWorker

	mu       sync.RWMutex
	states   map[string]*state
	problems map[string]ProblemSpec
}

func NewManager(dataDir, problemsDir string) (*Manager, error) {
	if err := os.MkdirAll(filepath.Join(dataDir, "workspaces"), 0o750); err != nil {
		return nil, err
	}
	m := &Manager{
		dataDir:     dataDir,
		problemsDir: problemsDir,
		git:         NewGitWorker(),
		states:      make(map[string]*state),
		problems:    make(map[string]ProblemSpec),
	}
	if err := m.loadProblems(); err != nil {
		return nil, err
	}
	return m, nil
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

func (m *Manager) Create(exerciseID, problemID string) (*Snapshot, error) {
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
	starterDir := filepath.Join(m.problemsDir, problemID, "starter")
	if _, err := os.Stat(starterDir); err != nil {
		return nil, fmt.Errorf("%w: starter for %s", ErrNotFound, problemID)
	}
	_ = os.RemoveAll(wsDir)
	if err := copyDir(starterDir, wsDir); err != nil {
		return nil, err
	}
	if err := initGitRepo(wsDir); err != nil {
		return nil, err
	}

	st := &state{
		problemID:     problemID,
		editableRoots: append([]string(nil), spec.EditableRoots...),
		revision:      1,
		fenceEpoch:    0,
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

func (m *Manager) Delete(exerciseID string) error {
	if !isSafeID(exerciseID) {
		return ErrInvalidPath
	}
	m.git.Drop(exerciseID)
	m.mu.Lock()
	delete(m.states, exerciseID)
	m.mu.Unlock()
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return err
	}
	return os.RemoveAll(wsDir)
}

func (m *Manager) GetSnapshot(exerciseID string) (*Snapshot, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	return snapshotFromState(exerciseID, st), nil
}

func (m *Manager) ReadFile(exerciseID, relPath string) (string, string, uint64, error) {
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
		return "", "", 0, ErrNotFound
	}
	defer root.Close()

	info, err := root.Lstat(clean)
	if err != nil {
		return "", "", 0, ErrNotFound
	}
	if info.Mode()&os.ModeSymlink != 0 || info.IsDir() {
		return "", "", 0, ErrInvalidPath
	}
	if info.Size() > MaxSingleFileSize {
		return "", "", 0, ErrCapacityExceeded
	}
	data, err := root.ReadFile(clean)
	if err != nil {
		return "", "", 0, ErrNotFound
	}
	return string(data), sha256Hex(data), st.revision, nil
}

func (m *Manager) ReadCandidateSources(exerciseID string) (map[string][]byte, uint64, error) {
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
		return nil, 0, ErrNotFound
	}
	defer root.Close()

	files := make(map[string][]byte)
	for rel := range st.fileHashes {
		if !strings.HasSuffix(rel, ".java") || !strings.HasPrefix(rel, "src/main/java/") {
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
	exerciseID string,
	expectedRev uint64,
	fenceEpoch uint64,
	commitMsg string,
	changes []FileChange,
) (*Snapshot, bool, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, false, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, false, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()

	if err := checkFenceLocked(st, fenceEpoch); err != nil {
		return nil, false, err
	}
	if expectedRev > 0 && st.revision != expectedRev {
		return nil, false, fmt.Errorf("%w: expected %d, actual %d", ErrRevisionConflict, expectedRev, st.revision)
	}

	// Pre-validate every change & O(1) capacity caps before touching disk
	nextCount := st.fileCount
	nextBytes := st.totalBytes
	seenSizes := make(map[string]int64)
	for _, c := range changes {
		clean, err := sanitizeRelPath(c.Path)
		if err != nil {
			return nil, false, err
		}
		if !isInsideEditableRoots(clean, st.editableRoots) {
			return nil, false, fmt.Errorf("%w: %s", ErrNotEditable, clean)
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
		sz := int64(len(c.Content))
		if sz > MaxSingleFileSize {
			return nil, false, fmt.Errorf("%w: %s exceeds %d bytes", ErrCapacityExceeded, clean, MaxSingleFileSize)
		}
		if existed {
			nextBytes += sz - oldSize
		} else {
			nextCount++
			nextBytes += sz
		}
		seenSizes[clean] = sz
	}
	if nextCount > MaxWorkspaceFiles || nextBytes > MaxWorkspaceBytes {
		return nil, false, ErrCapacityExceeded
	}

	root, err := os.OpenRoot(wsDir)
	if err != nil {
		return nil, false, ErrNotFound
	}
	defer root.Close()

	changed := false
	for _, c := range changes {
		clean, _ := sanitizeRelPath(c.Path)
		kind := strings.ToUpper(strings.TrimSpace(c.Kind))
		if kind == "DELETE" {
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
			if err := mkdirAllRoot(root, dir); err != nil {
				return nil, false, err
			}
		}
		// Reject symlink targets explicitly
		if info, err := root.Lstat(clean); err == nil && info.Mode()&os.ModeSymlink != 0 {
			return nil, false, ErrInvalidPath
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
		m.git.EnqueueCommit(exerciseID, wsDir, fmt.Sprintf("[rev:%d] %s", st.revision, msg))
	}
	return snapshotFromState(exerciseID, st), changed, nil
}

func (m *Manager) VerifyFence(exerciseID string, fenceEpoch uint64) error {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return err
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	return checkFenceLocked(st, fenceEpoch)
}

// SyncExternalChanges rescans workspace files after a dev-container command/PTY exits.
func (m *Manager) SyncExternalChanges(exerciseID, source string) (uint64, []string, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return 0, nil, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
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
		m.git.EnqueueCommit(exerciseID, wsDir, fmt.Sprintf("[rev:%d] %s", st.revision, source))
	}
	return st.revision, changed, nil
}

func (m *Manager) Grep(exerciseID, pattern, pathPrefix string, isRegex bool, contextLines, limit uint32) ([]string, uint64, bool, error) {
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
		return nil, 0, false, ErrNotFound
	}
	defer root.Close()

	paths := make([]string, 0, len(st.fileHashes))
	for p := range st.fileHashes {
		if prefix != "" && !strings.HasPrefix(p, prefix) {
			continue
		}
		paths = append(paths, p)
	}
	sort.Strings(paths)

	var out []string
	truncated := false
	for _, rel := range paths {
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

func (m *Manager) History(exerciseID string, limit uint32, commitHash string) ([]HistoryEntry, string, uint64, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, "", 0, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, "", 0, err
	}
	_ = m.git.Flush(exerciseID)
	st.mu.Lock()
	defer st.mu.Unlock()

	if limit == 0 || limit > 100 {
		limit = 30
	}
	raw, err := runGit(wsDir, "log", "-n", strconv.Itoa(int(limit)), "--pretty=format:%H\t%at\t%s")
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
		diff, err = runGit(wsDir, "show", "--stat", "--patch", commitHash)
		if err != nil {
			return nil, "", st.revision, err
		}
		if len(diff) > 256*1024 {
			diff = diff[:256*1024] + "\n... (diff truncated)"
		}
	}
	return entries, diff, st.revision, nil
}

func (m *Manager) RestoreRevision(exerciseID string, expectedRev, fenceEpoch uint64, commitHash, mode string) (*Snapshot, bool, error) {
	st, err := m.getOrLoadState(exerciseID)
	if err != nil {
		return nil, false, err
	}
	wsDir, err := m.WorkspaceDir(exerciseID)
	if err != nil {
		return nil, false, err
	}
	_ = m.git.Flush(exerciseID)
	st.mu.Lock()
	defer st.mu.Unlock()

	if err := checkFenceLocked(st, fenceEpoch); err != nil {
		return nil, false, err
	}
	if expectedRev > 0 && st.revision != expectedRev {
		return nil, false, fmt.Errorf("%w: expected %d, actual %d", ErrRevisionConflict, expectedRev, st.revision)
	}
	target := commitHash
	if strings.EqualFold(mode, "UNDO") && target == "" {
		target = "HEAD~1"
	} else if !isHexHash(target) {
		return nil, false, ErrInvalidPath
	}

	if _, err := runGit(wsDir, "checkout", target, "--", "."); err != nil {
		return nil, false, err
	}
	if err := scanWorkspaceLocked(wsDir, st); err != nil {
		return nil, false, err
	}
	st.revision++
	m.git.EnqueueCommit(exerciseID, wsDir, fmt.Sprintf("[rev:%d] restore %s", st.revision, target))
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
	reloaded := &state{
		editableRoots: []string{"src/main/java", "src/test/java"},
		revision:      1,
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

func scanWorkspaceLocked(wsDir string, st *state) error {
	sizes := make(map[string]int64)
	hashes := make(map[string]string)
	var totalBytes int64
	err := filepath.WalkDir(wsDir, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if p == wsDir {
			return nil
		}
		name := d.Name()
		if d.IsDir() {
			if name == ".git" || name == "target" || name == ".idea" || name == "node_modules" {
				return filepath.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		rel, err := filepath.Rel(wsDir, p)
		if err != nil {
			return nil
		}
		rel = filepath.ToSlash(rel)
		if isForbiddenRel(rel) {
			return nil
		}
		info, err := d.Info()
		if err != nil || info.Size() > MaxSingleFileSize {
			return nil
		}
		data, err := os.ReadFile(p)
		if err != nil {
			return nil
		}
		sizes[rel] = int64(len(data))
		hashes[rel] = sha256Hex(data)
		totalBytes += int64(len(data))
		return nil
	})
	if err != nil {
		return err
	}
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
	return rel == ".git" || strings.HasPrefix(rel, ".git/") || strings.Contains(rel, "/.git/")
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

func mkdirAllRoot(root *os.Root, dir string) error {
	parts := strings.Split(dir, "/")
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
		if err := root.Mkdir(cur, 0o750); err != nil && !errors.Is(err, os.ErrExist) {
			if info, statErr := root.Stat(cur); statErr != nil || !info.IsDir() {
				return err
			}
		}
	}
	return nil
}

func atomicWriteRoot(root *os.Root, rel string, data []byte) error {
	tmp := rel + ".cc_tmp"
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
