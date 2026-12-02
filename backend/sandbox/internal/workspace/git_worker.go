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
	ctx     context.Context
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

// queueLocked returns the per-exercise queue, creating its owner goroutine. Callers must hold g.mu.
func (g *GitWorker) queueLocked(exerciseID string) chan gitJob {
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
			err = commitAll(job.ctx, job.gitDir, job.wsDir, job.message)
		}
		if job.done != nil {
			job.done <- err
		}
	}
}

// EnqueueCommit queues an asynchronous commit. Sends happen under g.mu so a concurrent
// Drop/Close can never close the channel between lookup and send (send-on-closed panic).
func (g *GitWorker) EnqueueCommit(ctx context.Context, exerciseID, gitDir, wsDir, message string) {
	if message == "" {
		message = "workspace update"
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	ch := g.queueLocked(exerciseID)
	// Accepted commits must outlive the originating RPC (gRPC cancels handler ctx on return),
	// so keep context values but detach cancellation; runGit still applies its own timeout.
	job := gitJob{ctx: context.WithoutCancel(ctx), gitDir: gitDir, wsDir: wsDir, message: message}
	select {
	case ch <- job:
	default:
		// Queue saturated; block to preserve ordering. The owner loop drains without g.mu.
		ch <- job
	}
}

// Flush waits until every job queued before the call has been committed.
func (g *GitWorker) Flush(ctx context.Context, exerciseID string) error {
	done := make(chan error, 1)
	g.mu.Lock()
	ch, ok := g.queues[exerciseID]
	if !ok {
		g.mu.Unlock()
		return nil
	}
	ch <- gitJob{ctx: ctx, done: done}
	g.mu.Unlock()

	if err := <-done; err != nil {
		return fmt.Errorf("flush git commits for %s: %w", exerciseID, err)
	}
	return nil
}

// Drop flushes and closes the per-exercise queue. The queue is removed under the same
// lock that guards sends, so no sender can observe a closed channel.
func (g *GitWorker) Drop(ctx context.Context, exerciseID string) error {
	flushErr := g.Flush(ctx, exerciseID)
	g.mu.Lock()
	if ch, ok := g.queues[exerciseID]; ok {
		delete(g.queues, exerciseID)
		close(ch)
	}
	g.mu.Unlock()
	return flushErr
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

func initGitRepo(ctx context.Context, gitDir, wsDir string) error {
	if err := os.MkdirAll(gitDir, 0o750); err != nil {
		return fmt.Errorf("create git dir: %w", err)
	}
	if _, err := runGit(ctx, gitDir, wsDir, "init", "-q"); err != nil {
		return err
	}
	if _, err := runGit(ctx, gitDir, wsDir, "config", "user.name", "CodeCraft"); err != nil {
		return err
	}
	if _, err := runGit(ctx, gitDir, wsDir, "config", "user.email", "sandbox@codecraft.local"); err != nil {
		return err
	}
	return commitAll(ctx, gitDir, wsDir, "initial starter")
}

func commitAll(ctx context.Context, gitDir, wsDir, msg string) error {
	if _, err := runGit(ctx, gitDir, wsDir, "add", "-A"); err != nil {
		return err
	}
	status, err := runGit(ctx, gitDir, wsDir, "status", "--porcelain")
	if err != nil {
		return err
	}
	if strings.TrimSpace(status) == "" {
		return nil
	}
	_, err = runGit(ctx, gitDir, wsDir, "commit", "-q", "-m", msg)
	return err
}

func runGit(parent context.Context, gitDir, wsDir string, args ...string) (string, error) {
	absGitDir, err := filepath.Abs(gitDir)
	if err != nil {
		return "", fmt.Errorf("resolve git dir %q: %w", gitDir, err)
	}
	absWsDir, err := filepath.Abs(wsDir)
	if err != nil {
		return "", fmt.Errorf("resolve workspace dir %q: %w", wsDir, err)
	}
	ctx, cancel := context.WithTimeout(parent, 15*time.Second)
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
