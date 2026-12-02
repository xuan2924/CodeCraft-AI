package workspace

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

type gitJob struct {
	gitDir  string
	wsDir   string
	message string
	done    chan error
}

// GitWorker serializes background git commits per exercise so hot file saves never block on git I/O.
type GitWorker struct {
	mu     sync.Mutex
	queues map[string]chan gitJob
	wg     sync.WaitGroup
}

func NewGitWorker() *GitWorker {
	return &GitWorker{queues: make(map[string]chan gitJob)}
}

func (g *GitWorker) getQueue(exerciseID string) chan gitJob {
	g.mu.Lock()
	defer g.mu.Unlock()
	ch, ok := g.queues[exerciseID]
	if !ok {
		ch = make(chan gitJob, 64)
		g.queues[exerciseID] = ch
		g.wg.Add(1)
		go g.loop(ch)
	}
	return ch
}

func (g *GitWorker) loop(ch chan gitJob) {
	defer g.wg.Done()
	for job := range ch {
		var err error
		if job.wsDir != "" && job.gitDir != "" {
			err = commitAll(job.gitDir, job.wsDir, job.message)
		}
		if job.done != nil {
			job.done <- err
		}
	}
}

func (g *GitWorker) EnqueueCommit(exerciseID, gitDir, wsDir, message string) {
	if message == "" {
		message = "workspace update"
	}
	ch := g.getQueue(exerciseID)
	select {
	case ch <- gitJob{gitDir: gitDir, wsDir: wsDir, message: message}:
	default:
		// Queue saturated; block to preserve ordering
		ch <- gitJob{gitDir: gitDir, wsDir: wsDir, message: message}
	}
}

func (g *GitWorker) Flush(exerciseID string) error {
	g.mu.Lock()
	ch, ok := g.queues[exerciseID]
	g.mu.Unlock()
	if !ok {
		return nil
	}
	done := make(chan error, 1)
	ch <- gitJob{done: done}
	return <-done
}

func (g *GitWorker) Drop(exerciseID string) {
	_ = g.Flush(exerciseID)
	g.mu.Lock()
	if ch, ok := g.queues[exerciseID]; ok {
		delete(g.queues, exerciseID)
		close(ch)
	}
	g.mu.Unlock()
}

func (g *GitWorker) Close() {
	g.mu.Lock()
	for id, ch := range g.queues {
		close(ch)
		delete(g.queues, id)
	}
	g.mu.Unlock()
	g.wg.Wait()
}

func initGitRepo(gitDir, wsDir string) error {
	if err := os.MkdirAll(gitDir, 0o750); err != nil {
		return fmt.Errorf("create git dir: %w", err)
	}
	if _, err := runGit(gitDir, wsDir, "init", "-q"); err != nil {
		return err
	}
	if _, err := runGit(gitDir, wsDir, "config", "user.name", "CodeCraft"); err != nil {
		return err
	}
	if _, err := runGit(gitDir, wsDir, "config", "user.email", "sandbox@codecraft.local"); err != nil {
		return err
	}
	return commitAll(gitDir, wsDir, "initial starter")
}

func commitAll(gitDir, wsDir, msg string) error {
	if _, err := runGit(gitDir, wsDir, "add", "-A"); err != nil {
		return err
	}
	status, err := runGit(gitDir, wsDir, "status", "--porcelain")
	if err != nil {
		return err
	}
	if strings.TrimSpace(status) == "" {
		return nil
	}
	_, err = runGit(gitDir, wsDir, "commit", "-q", "-m", msg)
	return err
}

func runGit(gitDir, wsDir string, args ...string) (string, error) {
	absGitDir, err := filepath.Abs(gitDir)
	if err != nil {
		return "", fmt.Errorf("resolve git dir %q: %w", gitDir, err)
	}
	absWsDir, err := filepath.Abs(wsDir)
	if err != nil {
		return "", fmt.Errorf("resolve workspace dir %q: %w", wsDir, err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = absWsDir
	cmd.Env = isolatedGitEnv(absGitDir, absWsDir)
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		return "", fmt.Errorf("git %s: %w: %s", strings.Join(args, " "), err, strings.TrimSpace(stderr.String()))
	}
	return stdout.String(), nil
}

func isolatedGitEnv(absGitDir, absWsDir string) []string {
	raw := os.Environ()
	env := make([]string, 0, len(raw)+2)
	for _, entry := range raw {
		if strings.HasPrefix(entry, "GIT_DIR=") ||
			strings.HasPrefix(entry, "GIT_WORK_TREE=") ||
			strings.HasPrefix(entry, "GIT_INDEX_FILE=") ||
			strings.HasPrefix(entry, "GIT_OBJECT_DIRECTORY=") ||
			strings.HasPrefix(entry, "GIT_ALTERNATE_OBJECT_DIRECTORIES=") ||
			strings.HasPrefix(entry, "GIT_COMMON_DIR=") {
			continue
		}
		env = append(env, entry)
	}
	return append(env, "GIT_DIR="+absGitDir, "GIT_WORK_TREE="+absWsDir)
}
