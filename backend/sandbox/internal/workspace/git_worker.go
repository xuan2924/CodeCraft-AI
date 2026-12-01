package workspace

import (
	"bytes"
	"context"
	"fmt"
	"os/exec"
	"strings"
	"sync"
	"time"
)

type gitJob struct {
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
		if job.wsDir != "" {
			err = commitAll(job.wsDir, job.message)
		}
		if job.done != nil {
			job.done <- err
		}
	}
}

func (g *GitWorker) EnqueueCommit(exerciseID, wsDir, message string) {
	if message == "" {
		message = "workspace update"
	}
	ch := g.getQueue(exerciseID)
	select {
	case ch <- gitJob{wsDir: wsDir, message: message}:
	default:
		// Queue saturated; block to preserve ordering
		ch <- gitJob{wsDir: wsDir, message: message}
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

func initGitRepo(wsDir string) error {
	if _, err := runGit(wsDir, "init", "-q"); err != nil {
		return err
	}
	_, _ = runGit(wsDir, "config", "user.name", "CodeCraft")
	_, _ = runGit(wsDir, "config", "user.email", "sandbox@codecraft.local")
	return commitAll(wsDir, "initial starter")
}

func commitAll(wsDir, msg string) error {
	if _, err := runGit(wsDir, "add", "-A"); err != nil {
		return err
	}
	status, err := runGit(wsDir, "status", "--porcelain")
	if err != nil {
		return err
	}
	if strings.TrimSpace(status) == "" {
		return nil
	}
	_, err = runGit(wsDir, "commit", "-q", "-m", msg)
	return err
}

func runGit(wsDir string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = wsDir
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		return "", fmt.Errorf("git %s: %w: %s", strings.Join(args, " "), err, strings.TrimSpace(stderr.String()))
	}
	return stdout.String(), nil
}
