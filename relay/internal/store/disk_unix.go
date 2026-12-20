//go:build linux || darwin || freebsd

package store

import "syscall"

func diskFree(dir string) (int64, error) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(dir, &st); err != nil {
		return 0, err
	}
	return int64(st.Bavail) * int64(st.Bsize), nil
}

func diskFull(err error) bool { return isErrno(err, syscall.ENOSPC, syscall.EDQUOT) }
