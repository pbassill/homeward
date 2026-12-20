package main

import "net/http"

// http1Transport returns a transport that speaks only HTTP/1.1, as the app does.
//
// It is not a clone of http.DefaultTransport: a clone keeps offering HTTP/2 in the TLS handshake,
// so a server that prefers HTTP/2 answers in a protocol this transport does not read.
func http1Transport() *http.Transport {
	protocols := new(http.Protocols)
	protocols.SetHTTP1(true)
	return &http.Transport{Proxy: http.ProxyFromEnvironment, Protocols: protocols}
}
