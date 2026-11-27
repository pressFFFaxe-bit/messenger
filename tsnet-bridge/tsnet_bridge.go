package tsnetbridge

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/net/socks5"
	"tailscale.com/tsnet"
)

// Callback receives asynchronous lifecycle updates from the embedded tsnet node.
// Implemented by Kotlin/Java via gomobile bindings.
type Callback interface {
	OnStateChanged(state string, tailscaleIP string, httpProxyPort int, socksProxyPort int, detail string)
	OnAuthURL(url string)
	OnError(message string)
}

// Node wraps tailscale.com/tsnet entirely in userspace networking mode (no Android VpnService).
// Inbound connections on virtual interface :8000 are forwarded to local Ktor CIO on 127.0.0.1:8000.
// Outbound requests from Ktor CIO client are routed strictly via tsnet.Server.Dial through
// loopback HTTP/CONNECT and SOCKS5 proxies.
type Node struct {
	mu             sync.Mutex
	server         *tsnet.Server
	tsListener     net.Listener
	httpProxyLn    net.Listener
	httpProxySrv   *http.Server
	socksProxyLn   net.Listener
	cancel         context.CancelFunc
	callback       Callback
	tailscaleIP    string
	backendState   string
	authURL        string
	httpProxyPort  int
	socksProxyPort int
	localPort      int
	running        bool
}

// NewNode constructs an embedded userspace Tailscale node bridge.
func NewNode() *Node {
	return &Node{
		backendState: "Stopped",
		localPort:    8000,
	}
}

// SetCallback registers the Kotlin status listener.
func (n *Node) SetCallback(cb Callback) {
	n.mu.Lock()
	n.callback = cb
	n.mu.Unlock()
}

// Start brings up the userspace tsnet node, persists state into stateDir (Android filesDir/tsnet),
// forwards tsnet :localPort -> 127.0.0.1:localPort, and starts loopback HTTP + SOCKS5 dialer proxies.
func (n *Node) Start(stateDir string, hostname string, authKey string, localPort int) error {
	n.Stop()

	if localPort <= 0 {
		localPort = 8000
	}
	if strings.TrimSpace(hostname) == "" {
		hostname = "meshchat-android"
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return fmt.Errorf("create state dir: %w", err)
	}

	ctx, cancel := context.WithCancel(context.Background())

	srv := &tsnet.Server{
		Dir:      stateDir,
		Hostname: hostname,
		AuthKey:  strings.TrimSpace(authKey),
	}

	n.mu.Lock()
	n.server = srv
	n.cancel = cancel
	n.localPort = localPort
	n.backendState = "Starting"
	n.running = true
	n.mu.Unlock()

	n.emitState("Starting", "", 0, 0, "Запуск userspace tsnet узла...")

	if err := srv.Start(); err != nil {
		n.Stop()
		return fmt.Errorf("tsnet start: %w", err)
	}

	// Start loopback HTTP/CONNECT proxy backed strictly by srv.Dial
	httpPort, httpLn, httpSrv, err := n.startHTTPProxy(srv)
	if err != nil {
		n.Stop()
		return fmt.Errorf("start http dialer proxy: %w", err)
	}

	// Start loopback SOCKS5 proxy backed strictly by srv.Dial
	socksPort, socksLn, err := n.startSOCKS5Proxy(srv)
	if err != nil {
		_ = httpLn.Close()
		n.Stop()
		return fmt.Errorf("start socks5 dialer proxy: %w", err)
	}

	n.mu.Lock()
	n.httpProxyLn = httpLn
	n.httpProxySrv = httpSrv
	n.httpProxyPort = httpPort
	n.socksProxyLn = socksLn
	n.socksProxyPort = socksPort
	n.mu.Unlock()

	// Start inbound listener on virtual Tailscale interface :localPort -> 127.0.0.1:localPort
	go n.acceptTsnetInbound(ctx, srv, localPort)

	// Watch IPN bus for BrowseToURL, BackendState, and assigned 100.x.y.z IP
	go n.watchIPN(ctx, srv)

	return nil
}

func (n *Node) startHTTPProxy(srv *tsnet.Server) (int, net.Listener, *http.Server, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, nil, nil, err
	}
	port := ln.Addr().(*net.TCPAddr).Port

	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return srv.Dial(ctx, network, addr)
		},
		MaxIdleConns:          32,
		IdleConnTimeout:       60 * time.Second,
		ExpectContinueTimeout: 2 * time.Second,
	}

	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodConnect {
			targetConn, err := srv.Dial(r.Context(), "tcp", r.Host)
			if err != nil {
				http.Error(w, err.Error(), http.StatusBadGateway)
				return
			}
			hijacker, ok := w.(http.Hijacker)
			if !ok {
				_ = targetConn.Close()
				http.Error(w, "hijacking not supported", http.StatusInternalServerError)
				return
			}
			clientConn, _, err := hijacker.Hijack()
			if err != nil {
				_ = targetConn.Close()
				return
			}
			_, _ = clientConn.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
			go proxyBidirectional(clientConn, targetConn)
			return
		}

		outReq := r.Clone(r.Context())
		outReq.RequestURI = ""
		if outReq.URL.Scheme == "" {
			outReq.URL.Scheme = "http"
		}
		if outReq.URL.Host == "" {
			outReq.URL.Host = r.Host
		}

		resp, err := transport.RoundTrip(outReq)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadGateway)
			return
		}
		defer resp.Body.Close()

		for k, vals := range resp.Header {
			for _, v := range vals {
				w.Header().Add(k, v)
			}
		}
		w.WriteHeader(resp.StatusCode)
		_, _ = io.Copy(w, resp.Body)
	})

	httpSrv := &http.Server{Handler: handler}
	go func() {
		_ = httpSrv.Serve(ln)
	}()
	return port, ln, httpSrv, nil
}

func (n *Node) startSOCKS5Proxy(srv *tsnet.Server) (int, net.Listener, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, nil, err
	}
	port := ln.Addr().(*net.TCPAddr).Port

	socksSrv := &socks5.Server{
		Dialer: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return srv.Dial(ctx, network, addr)
		},
	}
	go func() {
		_ = socksSrv.Serve(ln)
	}()
	return port, ln, nil
}

func (n *Node) acceptTsnetInbound(ctx context.Context, srv *tsnet.Server, port int) {
	// Wait until tsnet reaches Running state before binding virtual listener
	for {
		select {
		case <-ctx.Done():
			return
		default:
		}
		ln, err := srv.Listen("tcp", fmt.Sprintf(":%d", port))
		if err != nil {
			select {
			case <-ctx.Done():
				return
			case <-time.After(1500 * time.Millisecond):
				continue
			}
		}

		n.mu.Lock()
		n.tsListener = ln
		n.mu.Unlock()

		for {
			remoteConn, err := ln.Accept()
			if err != nil {
				select {
				case <-ctx.Done():
					return
				default:
					time.Sleep(500 * time.Millisecond)
					break
				}
			}
			go func(c net.Conn) {
				localConn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 5*time.Second)
				if err != nil {
					_ = c.Close()
					return
				}
				proxyBidirectional(c, localConn)
			}(remoteConn)
		}
	}
}

func (n *Node) watchIPN(ctx context.Context, srv *tsnet.Server) {
	lc, err := srv.LocalClient()
	if err != nil {
		n.emitError(fmt.Sprintf("local client error: %v", err))
		return
	}

	// Trigger initial status check
	go func() {
		_, _ = srv.Up(ctx)
	}()

	watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState|ipn.NotifyInitialNetMap)
	if err != nil {
		n.emitError(fmt.Sprintf("watch IPN bus error: %v", err))
		return
	}
	defer watcher.Close()

	for {
		notify, err := watcher.Next()
		if err != nil {
			if ctx.Err() == nil {
				n.emitError(fmt.Sprintf("IPN watcher stopped: %v", err))
			}
			return
		}

		if notify.BrowseToURL != nil && *notify.BrowseToURL != "" {
			url := *notify.BrowseToURL
			n.mu.Lock()
			n.authURL = url
			n.mu.Unlock()
			n.emitAuthURL(url)
		}

		ipStr := n.resolveIPv4(ctx, srv)
		stateStr := n.backendState
		if notify.State != nil {
			stateStr = notify.State.String()
		}

		n.mu.Lock()
		n.backendState = stateStr
		if ipStr != "" {
			n.tailscaleIP = ipStr
		}
		hp := n.httpProxyPort
		sp := n.socksProxyPort
		currentIP := n.tailscaleIP
		n.mu.Unlock()

		n.emitState(stateStr, currentIP, hp, sp, "tsnet userspace active")
	}
}

func (n *Node) resolveIPv4(ctx context.Context, srv *tsnet.Server) string {
	v4, _ := srv.TailscaleIPs()
	if v4.IsValid() {
		return v4.String()
	}
	lc, err := srv.LocalClient()
	if err != nil {
		return ""
	}
	st, err := lc.Status(ctx)
	if err != nil || st == nil {
		return ""
	}
	for _, ip := range st.TailscaleIPs {
		if ip.Is4() {
			return ip.String()
		}
	}
	return ""
}

// GetTailscaleIP returns the currently assigned Tailscale 100.x.y.z IPv4 address.
func (n *Node) GetTailscaleIP() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.tailscaleIP
}

// GetHTTPProxyPort returns the local loopback HTTP proxy port routed through tsnet.Dial.
func (n *Node) GetHTTPProxyPort() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.httpProxyPort
}

// GetSOCKSProxyPort returns the local loopback SOCKS5 proxy port routed through tsnet.Dial.
func (n *Node) GetSOCKSProxyPort() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.socksProxyPort
}

// GetStatusJSON returns a JSON snapshot of node state, IP, authURL, and proxy ports.
func (n *Node) GetStatusJSON() string {
	n.mu.Lock()
	payload := map[string]any{
		"state":            n.backendState,
		"tailscale_ip":     n.tailscaleIP,
		"auth_url":         n.authURL,
		"http_proxy_port":  n.httpProxyPort,
		"socks_proxy_port": n.socksProxyPort,
		"running":          n.running,
	}
	n.mu.Unlock()
	b, _ := json.Marshal(payload)
	return string(b)
}

// Logout signs out the embedded node and clears its coordination session.
func (n *Node) Logout() error {
	n.mu.Lock()
	srv := n.server
	n.mu.Unlock()
	if srv == nil {
		return nil
	}
	lc, err := srv.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return lc.Logout(ctx)
}

// Stop shuts down listeners, proxies, and the embedded tsnet.Server cleanly.
func (n *Node) Stop() {
	n.mu.Lock()
	cancel := n.cancel
	tsLn := n.tsListener
	httpSrv := n.httpProxySrv
	httpLn := n.httpProxyLn
	socksLn := n.socksProxyLn
	srv := n.server

	n.cancel = nil
	n.tsListener = nil
	n.httpProxySrv = nil
	n.httpProxyLn = nil
	n.socksProxyLn = nil
	n.server = nil
	n.httpProxyPort = 0
	n.socksProxyPort = 0
	n.running = false
	n.backendState = "Stopped"
	n.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if tsLn != nil {
		_ = tsLn.Close()
	}
	if httpSrv != nil {
		_ = httpSrv.Close()
	}
	if httpLn != nil {
		_ = httpLn.Close()
	}
	if socksLn != nil {
		_ = socksLn.Close()
	}
	if srv != nil {
		_ = srv.Close()
	}
}

func (n *Node) emitState(state, ip string, httpPort, socksPort int, detail string) {
	n.mu.Lock()
	cb := n.callback
	n.mu.Unlock()
	if cb != nil {
		cb.OnStateChanged(state, ip, httpPort, socksPort, detail)
	}
}

func (n *Node) emitAuthURL(url string) {
	n.mu.Lock()
	cb := n.callback
	n.mu.Unlock()
	if cb != nil {
		cb.OnAuthURL(url)
	}
}

func (n *Node) emitError(msg string) {
	n.mu.Lock()
	cb := n.callback
	n.mu.Unlock()
	if cb != nil {
		cb.OnError(msg)
	}
}

func proxyBidirectional(a, b net.Conn) {
	defer a.Close()
	defer b.Close()
	done := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(a, b)
		done <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(b, a)
		done <- struct{}{}
	}()
	<-done
}
