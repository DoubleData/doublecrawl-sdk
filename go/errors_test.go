package doublecrawl

import (
	"errors"
	"testing"
)

func TestTargetBlockedKind(t *testing.T) {
	if k := apiKind(403, "target_blocked"); k != KindTargetBlocked {
		t.Fatalf("kind %v, want %v", k, KindTargetBlocked)
	}
	if k := apiKind(403, "requester_suspended"); k != KindPermissionDenied {
		t.Fatalf("kind %v, want %v", k, KindPermissionDenied)
	}
	e := &Error{Kind: KindTargetBlocked, Status: 403, Code: "target_blocked"}
	for _, s := range []*Error{ErrTargetBlocked, ErrPermissionDenied, ErrAPI} {
		if !errors.Is(e, s) {
			t.Errorf("errors.Is(target_blocked, %v) = false", s.Kind)
		}
	}
	if errors.Is(&Error{Kind: KindPermissionDenied}, ErrTargetBlocked) {
		t.Error("a plain 403 matches ErrTargetBlocked")
	}
}
