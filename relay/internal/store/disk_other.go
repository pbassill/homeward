//go:build !linux && !darwin && !freebsd && !windows

package store

import "math"

func diskFree(string) (int64, error) { return math.MaxInt64, nil }

func diskFull(error) bool { return false }
