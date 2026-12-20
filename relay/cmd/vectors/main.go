// Command vectors writes the shared test vectors. Run it from the relay directory:
//
//	go run ./cmd/vectors
package main

import (
	"flag"
	"fmt"
	"os"

	"github.com/pbassill/homeward/relay/internal/vectors"
)

func main() {
	out := flag.String("o", "../testdata/vectors.json", "file to write")
	flag.Parse()
	if err := os.WriteFile(*out, vectors.JSON(), 0o644); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	fmt.Println("wrote", *out)
}
