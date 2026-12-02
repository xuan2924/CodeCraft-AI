package runner

import (
	"context"
	"io"
)

type CompileError struct {
	File    string `json:"file"`
	Line    int32  `json:"line"`
	Column  int32  `json:"column"`
	Message string `json:"message"`
}

type TestCase struct {
	Name       string `json:"name"`
	Status     string `json:"status"`
	Message    string `json:"message"`
	DurationMs int64  `json:"durationMs"`
}

type TestResult struct {
	State         string         `json:"state"`
	Passed        int32          `json:"passed"`
	Failed        int32          `json:"failed"`
	Errors        int32          `json:"errors"`
	Skipped       int32          `json:"skipped"`
	CompileMs     int64          `json:"compileMs"`
	TestMs        int64          `json:"testMs"`
	CompileErrors []CompileError `json:"compileErrors"`
	Cases         []TestCase     `json:"cases"`
	Output        string         `json:"output"`
}

type CommandResult struct {
	State    string // EXITED, TIMEOUT, CANCELLED, ERROR
	ExitCode int32
}

type TerminalHandle interface {
	io.ReadWriteCloser
	Resize(ctx context.Context, cols, rows uint32) error
	WaitExit(ctx context.Context) int32
}

type Runner interface {
	Ready(ctx context.Context) bool
	ActiveContainers() uint32
	MaxContainers() uint32
	RunTest(ctx context.Context, exerciseID, problemID, target string, timeoutSec int, files map[string][]byte) (*TestResult, error)
	RunCommand(ctx context.Context, exerciseID, problemID, wsDir, command, dir, proxyToken string, onOutput func(channel string, data []byte)) (*CommandResult, error)
	AttachTerminal(ctx context.Context, exerciseID, problemID, wsDir string, cols, rows uint32, proxyToken string) (TerminalHandle, error)
	EvictExercise(ctx context.Context, exerciseID string)
	Close(ctx context.Context)
}
