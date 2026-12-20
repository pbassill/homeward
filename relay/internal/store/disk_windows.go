package store

import (
	"syscall"
	"unsafe"
)

var getDiskFreeSpaceEx = syscall.NewLazyDLL("kernel32.dll").NewProc("GetDiskFreeSpaceExW")

func diskFree(dir string) (int64, error) {
	p, err := syscall.UTF16PtrFromString(dir)
	if err != nil {
		return 0, err
	}
	var avail uint64
	if ok, _, err := getDiskFreeSpaceEx.Call(uintptr(unsafe.Pointer(p)), uintptr(unsafe.Pointer(&avail)), 0, 0); ok == 0 {
		return 0, err
	}
	return int64(avail), nil
}

func diskFull(err error) bool {
	const (
		errorHandleDiskFull    = syscall.Errno(39)
		errorDiskFull          = syscall.Errno(112)
		errorDiskQuotaExceeded = syscall.Errno(1295)
	)
	return isErrno(err, syscall.ENOSPC, syscall.EDQUOT, errorHandleDiskFull, errorDiskFull, errorDiskQuotaExceeded)
}
