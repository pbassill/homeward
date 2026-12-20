package store

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"time"
)

// writeAtomic replaces dir/name with data so that a crash leaves either the old file or the
// new one, never a mixture.
func writeAtomic(dir, name string, data []byte) (err error) {
	tmp, err := os.CreateTemp(dir, name+".tmp-*")
	if err != nil {
		return err
	}
	defer func() {
		if err != nil {
			tmp.Close()
			os.Remove(tmp.Name())
		}
	}()
	if _, err = tmp.Write(data); err != nil {
		return err
	}
	if err = tmp.Sync(); err != nil {
		return err
	}
	if err = tmp.Close(); err != nil {
		return err
	}
	if err = rename(tmp.Name(), filepath.Join(dir, name)); err != nil {
		return err
	}
	return syncDir(dir)
}

// rename replaces newpath. On Windows a virus scanner or indexer can hold a new file open for
// a moment, so a refused rename is retried briefly.
func rename(oldpath, newpath string) error {
	err := os.Rename(oldpath, newpath)
	for i := 0; i < 10 && err != nil && runtime.GOOS == "windows"; i++ {
		time.Sleep(time.Duration(i+1) * 5 * time.Millisecond)
		err = os.Rename(oldpath, newpath)
	}
	return err
}

// syncDir makes a rename durable. Windows cannot sync a directory and does not need it.
func syncDir(dir string) error {
	if runtime.GOOS == "windows" {
		return nil
	}
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

func removeQuietly(path string) error {
	if err := os.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return nil
}
