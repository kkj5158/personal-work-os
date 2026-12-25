package main

import (
	"fmt"
	"os"
	"os/signal"
	"syscall"
)

var service, version, mode string

func main() {
	if len(os.Args) != 2 {
		os.Exit(64)
	}
	switch os.Args[1] {
	case "serve":
		stop := make(chan os.Signal, 1)
		signal.Notify(stop, syscall.SIGTERM, os.Interrupt)
		<-stop
	case "version":
		fmt.Printf("%s:%s\n", service, version)
	case "health":
		if mode != "ready" {
			os.Exit(42)
		}
	default:
		os.Exit(64)
	}
}
