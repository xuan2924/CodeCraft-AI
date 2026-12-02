package server

import (
	"context"
	"crypto/subtle"
	"errors"
	"io"
	"sync"
	"time"

	sandboxv1 "codecraft.local/sandbox/internal/gen"
	"codecraft.local/sandbox/internal/runner"
	"codecraft.local/sandbox/internal/workspace"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type Server struct {
	sandboxv1.UnimplementedSandboxServiceServer
	nodeID string
	ws     *workspace.Manager
	runner runner.Runner

	execMu     sync.Mutex
	activeExec map[string]context.CancelFunc
}

func New(nodeID string, ws *workspace.Manager, r runner.Runner) *Server {
	return &Server{
		nodeID:     nodeID,
		ws:         ws,
		runner:     r,
		activeExec: make(map[string]context.CancelFunc),
	}
}

func AuthUnaryInterceptor(rpcKey string) grpc.UnaryServerInterceptor {
	return func(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (any, error) {
		if err := verifyRPCKey(ctx, rpcKey); err != nil {
			return nil, err
		}
		return handler(ctx, req)
	}
}

func AuthStreamInterceptor(rpcKey string) grpc.StreamServerInterceptor {
	return func(srv any, ss grpc.ServerStream, info *grpc.StreamServerInfo, handler grpc.StreamHandler) error {
		if err := verifyRPCKey(ss.Context(), rpcKey); err != nil {
			return err
		}
		return handler(srv, ss)
	}
}

func verifyRPCKey(ctx context.Context, expected string) error {
	if expected == "" {
		return nil
	}
	md, ok := metadata.FromIncomingContext(ctx)
	if !ok {
		return status.Error(codes.Unauthenticated, "missing rpc metadata")
	}
	vals := md.Get("x-rpc-key")
	if len(vals) == 0 || subtle.ConstantTimeCompare([]byte(vals[0]), []byte(expected)) != 1 {
		return status.Error(codes.Unauthenticated, "invalid rpc key")
	}
	return nil
}

func (s *Server) Health(ctx context.Context, _ *sandboxv1.HealthRequest) (*sandboxv1.HealthResponse, error) {
	return &sandboxv1.HealthResponse{
		NodeId:           s.nodeID,
		Ready:            s.runner.Ready(ctx),
		ActiveContainers: s.runner.ActiveContainers(),
		MaxContainers:    s.runner.MaxContainers(),
		LoadedProblems:   s.ws.LoadedProblems(),
	}, nil
}

func (s *Server) CreateWorkspace(ctx context.Context, req *sandboxv1.CreateWorkspaceRequest) (*sandboxv1.WorkspaceSnapshot, error) {
	snap, err := s.ws.Create(ctx, req.GetExerciseId(), req.GetProblemId())
	if err != nil {
		return nil, mapError(err)
	}
	return toProtoSnapshot(snap), nil
}

func (s *Server) DeleteWorkspace(ctx context.Context, req *sandboxv1.WorkspaceRef) (*sandboxv1.Empty, error) {
	s.runner.EvictExercise(ctx, req.GetExerciseId())
	if err := s.ws.Delete(ctx, req.GetExerciseId()); err != nil {
		return nil, mapError(err)
	}
	return &sandboxv1.Empty{}, nil
}

func (s *Server) GetWorkspace(ctx context.Context, req *sandboxv1.WorkspaceRef) (*sandboxv1.WorkspaceSnapshot, error) {
	snap, err := s.ws.GetSnapshot(ctx, req.GetExerciseId())
	if err != nil {
		return nil, mapError(err)
	}
	return toProtoSnapshot(snap), nil
}

func (s *Server) ReadFile(ctx context.Context, req *sandboxv1.ReadFileRequest) (*sandboxv1.ReadFileResponse, error) {
	content, hash, rev, err := s.ws.ReadFile(ctx, req.GetExerciseId(), req.GetPath())
	if err != nil {
		return nil, mapError(err)
	}
	return &sandboxv1.ReadFileResponse{
		ExerciseId:    req.GetExerciseId(),
		Revision:      rev,
		Path:          req.GetPath(),
		Content:       content,
		ContentSha256: hash,
	}, nil
}

func (s *Server) GrepWorkspace(ctx context.Context, req *sandboxv1.GrepRequest) (*sandboxv1.GrepResponse, error) {
	lines, rev, trunc, err := s.ws.Grep(
		ctx,
		req.GetExerciseId(),
		req.GetPattern(),
		req.GetPathPrefix(),
		req.GetIsRegex(),
		req.GetContextLines(),
		req.GetLimit(),
	)
	if err != nil {
		return nil, mapError(err)
	}
	return &sandboxv1.GrepResponse{
		ExerciseId: req.GetExerciseId(),
		Revision:   rev,
		Lines:      lines,
		Truncated:  trunc,
	}, nil
}

func (s *Server) ApplyBatch(ctx context.Context, req *sandboxv1.ApplyBatchRequest) (*sandboxv1.ApplyBatchResponse, error) {
	changes := make([]workspace.FileChange, 0, len(req.GetChanges()))
	for _, c := range req.GetChanges() {
		changes = append(changes, workspace.FileChange{
			Path:    c.GetPath(),
			Kind:    c.GetKind(),
			Content: c.GetContent(),
		})
	}
	snap, changed, err := s.ws.ApplyBatch(
		ctx,
		req.GetExerciseId(),
		req.GetExpectedRevision(),
		req.GetFenceEpoch(),
		req.GetCommitMessage(),
		changes,
	)
	if err != nil {
		return nil, mapError(err)
	}
	return &sandboxv1.ApplyBatchResponse{
		ExerciseId:    snap.ExerciseID,
		Revision:      snap.Revision,
		Changed:       changed,
		Paths:         snap.Paths,
		ContentSha256: snap.ContentSHA256,
	}, nil
}

func (s *Server) History(ctx context.Context, req *sandboxv1.HistoryRequest) (*sandboxv1.HistoryResponse, error) {
	entries, diff, rev, err := s.ws.History(ctx, req.GetExerciseId(), req.GetLimit(), req.GetCommitHash())
	if err != nil {
		return nil, mapError(err)
	}
	pbEntries := make([]*sandboxv1.HistoryEntry, 0, len(entries))
	for _, e := range entries {
		pbEntries = append(pbEntries, &sandboxv1.HistoryEntry{
			CommitHash:          e.CommitHash,
			Revision:            e.Revision,
			Message:             e.Message,
			TimestampUnixMillis: e.UnixMillis,
		})
	}
	return &sandboxv1.HistoryResponse{
		ExerciseId:      req.GetExerciseId(),
		CurrentRevision: rev,
		Entries:         pbEntries,
		Diff:            diff,
	}, nil
}

func (s *Server) RestoreRevision(ctx context.Context, req *sandboxv1.RestoreRequest) (*sandboxv1.ApplyBatchResponse, error) {
	snap, changed, err := s.ws.RestoreRevision(
		ctx,
		req.GetExerciseId(),
		req.GetExpectedRevision(),
		req.GetFenceEpoch(),
		req.GetCommitHash(),
		req.GetMode(),
	)
	if err != nil {
		return nil, mapError(err)
	}
	return &sandboxv1.ApplyBatchResponse{
		ExerciseId:    snap.ExerciseID,
		Revision:      snap.Revision,
		Changed:       changed,
		Paths:         snap.Paths,
		ContentSha256: snap.ContentSHA256,
	}, nil
}

func (s *Server) RunTest(req *sandboxv1.RunTestRequest, stream grpc.ServerStreamingServer[sandboxv1.ExecutionEvent]) error {
	if err := s.ws.VerifyFence(stream.Context(), req.GetExerciseId(), req.GetFenceEpoch()); err != nil {
		return mapError(err)
	}
	files, rev, err := s.ws.ReadCandidateSources(stream.Context(), req.GetExerciseId())
	if err != nil {
		return mapError(err)
	}
	if req.GetExpectedRevision() > 0 && req.GetExpectedRevision() != rev {
		return status.Errorf(codes.FailedPrecondition, "REVISION_CONFLICT: expected %d, actual %d", req.GetExpectedRevision(), rev)
	}

	timeoutSec := 30
	if spec, ok := s.ws.Problem(req.GetProblemId()); ok && spec.Runtime.TimeoutSeconds > 0 {
		timeoutSec = spec.Runtime.TimeoutSeconds
	}
	runCtx, cancel := context.WithTimeout(stream.Context(), time.Duration(timeoutSec+15)*time.Second)
	s.registerExec(req.GetExecutionId(), cancel)
	defer s.unregisterExec(req.GetExecutionId(), cancel)

	res, err := s.runner.RunTest(runCtx, req.GetExerciseId(), req.GetProblemId(), req.GetTarget(), timeoutSec, files)
	if err != nil {
		_ = stream.Send(&sandboxv1.ExecutionEvent{
			ExecutionId:  req.GetExecutionId(),
			Type:         "ERROR",
			ErrorMessage: err.Error(),
		})
		return nil
	}
	if res.Output != "" {
		_ = stream.Send(&sandboxv1.ExecutionEvent{
			ExecutionId: req.GetExecutionId(),
			Type:        "OUTPUT",
			Channel:     "stdout",
			Data:        []byte(res.Output),
		})
	}
	pbErrors := make([]*sandboxv1.CompileError, 0, len(res.CompileErrors))
	for _, ce := range res.CompileErrors {
		pbErrors = append(pbErrors, &sandboxv1.CompileError{
			File:    ce.File,
			Line:    ce.Line,
			Column:  ce.Column,
			Message: ce.Message,
		})
	}
	pbCases := make([]*sandboxv1.TestCaseResult, 0, len(res.Cases))
	for _, tc := range res.Cases {
		pbCases = append(pbCases, &sandboxv1.TestCaseResult{
			Name:       tc.Name,
			Status:     tc.Status,
			Message:    tc.Message,
			DurationMs: tc.DurationMs,
		})
	}
	return stream.Send(&sandboxv1.ExecutionEvent{
		ExecutionId: req.GetExecutionId(),
		Type:        "TEST_DONE",
		TestSummary: &sandboxv1.TestSummary{
			State:         res.State,
			Passed:        res.Passed,
			Failed:        res.Failed,
			Errors:        res.Errors,
			Skipped:       res.Skipped,
			CompileMs:     res.CompileMs,
			TestMs:        res.TestMs,
			CompileErrors: pbErrors,
			Cases:         pbCases,
			Revision:      rev,
		},
	})
}

func (s *Server) RunCommand(req *sandboxv1.RunCommandRequest, stream grpc.ServerStreamingServer[sandboxv1.ExecutionEvent]) error {
	if err := s.ws.VerifyFence(stream.Context(), req.GetExerciseId(), req.GetFenceEpoch()); err != nil {
		return mapError(err)
	}
	wsDir, err := s.ws.WorkspaceDir(req.GetExerciseId())
	if err != nil {
		return mapError(err)
	}
	runCtx, cancel := context.WithTimeout(stream.Context(), 120*time.Second)
	s.registerExec(req.GetExecutionId(), cancel)
	defer s.unregisterExec(req.GetExecutionId(), cancel)

	var sendMu sync.Mutex
	cmdRes, err := s.runner.RunCommand(
		runCtx,
		req.GetExerciseId(),
		req.GetProblemId(),
		wsDir,
		req.GetCommand(),
		req.GetDirectory(),
		req.GetLlmProxyToken(),
		func(channel string, data []byte) {
			sendMu.Lock()
			defer sendMu.Unlock()
			_ = stream.Send(&sandboxv1.ExecutionEvent{
				ExecutionId: req.GetExecutionId(),
				Type:        "OUTPUT",
				Channel:     channel,
				Data:        data,
			})
		},
	)
	if err != nil {
		_ = stream.Send(&sandboxv1.ExecutionEvent{
			ExecutionId:  req.GetExecutionId(),
			Type:         "ERROR",
			ErrorMessage: err.Error(),
		})
		return nil
	}
	rev, changed, err := s.ws.SyncExternalChanges(stream.Context(), req.GetExerciseId(), "command")
	if err != nil {
		return stream.Send(&sandboxv1.ExecutionEvent{
			ExecutionId:  req.GetExecutionId(),
			Type:         "ERROR",
			ErrorMessage: err.Error(),
		})
	}
	return stream.Send(&sandboxv1.ExecutionEvent{
		ExecutionId: req.GetExecutionId(),
		Type:        "COMMAND_DONE",
		CommandSummary: &sandboxv1.CommandSummary{
			State:          cmdRes.State,
			ExitCode:       cmdRes.ExitCode,
			ResultRevision: rev,
			ChangedPaths:   changed,
		},
	})
}

func (s *Server) StopExecution(ctx context.Context, req *sandboxv1.StopExecutionRequest) (*sandboxv1.Empty, error) {
	s.execMu.Lock()
	cancel, ok := s.activeExec[req.GetExecutionId()]
	s.execMu.Unlock()
	if ok && cancel != nil {
		cancel()
	}
	return &sandboxv1.Empty{}, nil
}

func (s *Server) AttachTerminal(stream grpc.BidiStreamingServer[sandboxv1.TerminalClientFrame, sandboxv1.TerminalServerFrame]) error {
	first, err := stream.Recv()
	if err != nil {
		return err
	}
	open := first.GetOpen()
	if open == nil {
		return status.Error(codes.InvalidArgument, "first terminal frame must be open")
	}
	if err := s.ws.VerifyFence(stream.Context(), open.GetExerciseId(), open.GetFenceEpoch()); err != nil {
		return mapError(err)
	}
	wsDir, err := s.ws.WorkspaceDir(open.GetExerciseId())
	if err != nil {
		return mapError(err)
	}
	term, err := s.runner.AttachTerminal(
		stream.Context(),
		open.GetExerciseId(),
		open.GetProblemId(),
		wsDir,
		open.GetCols(),
		open.GetRows(),
		open.GetLlmProxyToken(),
	)
	if err != nil {
		_ = stream.Send(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Error{Error: err.Error()}})
		return nil
	}

	var readDone chan struct{}
	defer func() {
		_ = term.Close()
		if readDone != nil {
			<-readDone
		}
	}()

	var sendMu sync.Mutex
	sendFrame := func(f *sandboxv1.TerminalServerFrame) error {
		sendMu.Lock()
		defer sendMu.Unlock()
		return stream.Send(f)
	}
	if err := sendFrame(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Opened{Opened: true}}); err != nil {
		return err
	}

	readDone = make(chan struct{})
	go func() {
		defer close(readDone)
		buf := make([]byte, 8192)
		for {
			n, rerr := term.Read(buf)
			if n > 0 {
				chunk := make([]byte, n)
				copy(chunk, buf[:n])
				if sendFrame(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Output{Output: chunk}}) != nil {
					return
				}
			}
			if rerr != nil {
				return
			}
		}
	}()

	for {
		frame, rerr := stream.Recv()
		if rerr != nil {
			if errors.Is(rerr, io.EOF) {
				break
			}
			return rerr
		}
		switch f := frame.Frame.(type) {
		case *sandboxv1.TerminalClientFrame_Stdin:
			if len(f.Stdin) > 0 {
				if _, werr := term.Write(f.Stdin); werr != nil {
					return werr
				}
			}
		case *sandboxv1.TerminalClientFrame_Resize:
			if f.Resize != nil {
				if err := term.Resize(stream.Context(), f.Resize.GetCols(), f.Resize.GetRows()); err != nil {
					_ = sendFrame(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Error{Error: err.Error()}})
				}
			}
		case *sandboxv1.TerminalClientFrame_Sync:
			if f.Sync {
				rev, _, syncErr := s.ws.SyncExternalChanges(stream.Context(), open.GetExerciseId(), "terminal")
				var frame *sandboxv1.TerminalServerFrame
				if syncErr != nil {
					frame = &sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Error{Error: syncErr.Error()}}
				} else {
					frame = &sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Revision{Revision: rev}}
				}
				if err := sendFrame(frame); err != nil {
					return err
				}
			}
		}
	}
	_ = term.Close()
	<-readDone

	// The client stream may already be canceled (client closed the tab). Cleanup still has to
	// finish the final sync/exit report, so detach cancellation from the stream context.
	cleanupCtx, cancelCleanup := context.WithTimeout(context.WithoutCancel(stream.Context()), 10*time.Second)
	defer cancelCleanup()

	rev, _, err := s.ws.SyncExternalChanges(cleanupCtx, open.GetExerciseId(), "terminal")
	if err != nil {
		_ = sendFrame(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Error{Error: err.Error()}})
		return mapError(err)
	}
	if err := sendFrame(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_Revision{Revision: rev}}); err != nil {
		return err
	}
	return sendFrame(&sandboxv1.TerminalServerFrame{Frame: &sandboxv1.TerminalServerFrame_ExitCode{ExitCode: term.WaitExit(cleanupCtx)}})
}

func (s *Server) registerExec(id string, cancel context.CancelFunc) {
	if id == "" {
		return
	}
	s.execMu.Lock()
	s.activeExec[id] = cancel
	s.execMu.Unlock()
}

func (s *Server) unregisterExec(id string, cancel context.CancelFunc) {
	cancel()
	if id == "" {
		return
	}
	s.execMu.Lock()
	delete(s.activeExec, id)
	s.execMu.Unlock()
}

func toProtoSnapshot(snap *workspace.Snapshot) *sandboxv1.WorkspaceSnapshot {
	return &sandboxv1.WorkspaceSnapshot{
		ExerciseId:    snap.ExerciseID,
		Revision:      snap.Revision,
		FenceEpoch:    snap.FenceEpoch,
		Paths:         snap.Paths,
		ContentSha256: snap.ContentSHA256,
	}
}

func mapError(err error) error {
	switch {
	case errors.Is(err, workspace.ErrNotFound):
		return status.Error(codes.NotFound, err.Error())
	case errors.Is(err, workspace.ErrRevisionConflict):
		return status.Error(codes.FailedPrecondition, "REVISION_CONFLICT: "+err.Error())
	case errors.Is(err, workspace.ErrStaleFence):
		return status.Error(codes.FailedPrecondition, "STALE_FENCE: "+err.Error())
	case errors.Is(err, workspace.ErrNotEditable), errors.Is(err, workspace.ErrInvalidPath):
		return status.Error(codes.PermissionDenied, err.Error())
	case errors.Is(err, workspace.ErrCapacityExceeded):
		return status.Error(codes.ResourceExhausted, err.Error())
	default:
		return status.Error(codes.Internal, err.Error())
	}
}
