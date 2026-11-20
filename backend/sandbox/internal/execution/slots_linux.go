package execution

import (
	"errors"
	"net/url"
)

// UncertainSlot describes an owned execution whose completion or cleanup is unresolved.
type UncertainSlot struct{ ExecutionID, WorkspaceID, ExerciseID, ContainerID, Reason string }

// Caller owns mu during updates (or owns the unpublished runner at startup).
func (r *Runner) noteUncertain(record Result) {
	if r.uncertain == nil {
		r.uncertain = make(map[string]UncertainSlot)
	}
	r.uncertain[record.Input.ExecutionID] = slotFrom(record)
}

func slotFrom(record Result) UncertainSlot {
	reason := record.Reason
	if reason == "" {
		reason = "execution_or_cleanup_unconfirmed"
	}
	return UncertainSlot{record.Input.ExecutionID, record.Input.WorkspaceID, record.Input.ExerciseID, record.ContainerID, reason}
}

func (r *Runner) occupiedSlotsLocked() int {
	n := len(r.active)
	for id := range r.uncertain {
		if _, live := r.active[id]; !live {
			n++
		}
	}
	return n
}

func (r *Runner) UncertainSlots() []UncertainSlot {
	r.mu.Lock()
	defer r.mu.Unlock()
	slots := make([]UncertainSlot, 0, len(r.uncertain))
	for _, slot := range r.uncertain {
		slots = append(slots, slot)
	}
	return slots
}

// Configure sets deployment limits before the runner is published to workers.
// Commands remain offline unless an isolated network and proxy are both supplied.
func (r *Runner) Configure(concurrency int, network, proxy string) error {
	if concurrency < 1 || concurrency > 64 {
		return errors.New("execution concurrency must be between 1 and 64")
	}
	if (network == "") != (proxy == "") {
		return errors.New("command network and proxy must be configured together")
	}
	if network == "bridge" || network == "host" || network == "none" {
		return errors.New("command network must be isolated")
	}
	if proxy != "" {
		u, err := url.Parse(proxy)
		if err != nil || u.Scheme != "http" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || u.Path != "" {
			return errors.New("invalid command proxy URL")
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.running || r.closed {
		return ErrBusy
	}
	r.concurrency, r.commandNetwork, r.proxyURL = concurrency, network, proxy
	return nil
}

// Capacity reports readiness and occupied workers without granting a slot.
func (r *Runner) Capacity() (int, int, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.occupiedSlotsLocked(), r.concurrency, !r.blocked && !r.registryFault.Load() && !r.closed
}

// Caller owns mu. A workspace and its exercise each hold an exclusive slot.
func (r *Runner) capacityBusy(input Input) bool {
	if r.occupiedSlotsLocked() >= r.concurrency {
		return true
	}
	for _, current := range r.active {
		if current.WorkspaceID == input.WorkspaceID || (input.ExerciseID != "" && current.ExerciseID == input.ExerciseID) {
			return true
		}
	}
	for _, slot := range r.uncertain {
		if slot.WorkspaceID == input.WorkspaceID || (input.ExerciseID != "" && slot.ExerciseID == input.ExerciseID) {
			return true
		}
	}
	return false
}

func (r *Runner) reserve(input Input) {
	if !r.running {
		r.done = make(chan struct{})
	}
	r.running = true
	r.active[input.ExecutionID] = input
}
