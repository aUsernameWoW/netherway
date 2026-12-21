// Session establishment and stream plumbing shared by the client (hello)
// and server (wait) sides.
//
// The call sequence mirrors the gonc CLI's cs=tls path exactly — MQTT
// hello/wait for the per-session topic salt, easyp2p punch on
// sessionKey+salt, then secure negotiation (TLS 1.3 over TCP, DTLS+KCP over
// UDP; PSK-derived certificate, mutual auth) — so its field-proven behavior
// carries over unchanged. Only the layer above differs: instead of gonc's
// link protocol we run bare smux, one stream per Minecraft connection, with
// zero framing of our own.
package goncp2p

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"log"
	"net"
	"strconv"
	"strings"
	"time"

	"github.com/aUsernameWoW/netherway/internal/backend"
	"github.com/aUsernameWoW/netherway/internal/i18n"
	"github.com/threatexpert/gonc/v2/easyp2p"
	"github.com/threatexpert/gonc/v2/secure"
	"github.com/xtaci/smux"
)

type role int

const (
	roleHello role = iota // client: initiates, then opens mux streams
	roleWait              // server: waits for hellos, then accepts mux streams
)

// errWaitIdle is what establish returns on the wait side when a whole
// waitTimeout passed without a hello: the routine re-arm, not a failure.
// Serve logs it at info; every other error is a warning. easyp2p has no
// sentinel of its own for the expiry (it formats a fresh error string), so
// the wait context carries this one as its cancellation cause — easyp2p
// hands context.Cause of the caller's context back verbatim.
var errWaitIdle = errors.New("wait cycle expired without a hello")

// establish performs one signaling + punch + negotiation cycle and returns
// the secured connection. The smux role is fixed by our application role,
// NOT by the punch role: easyp2p elects punch client/server arbitrarily,
// while streams must always be opened by the player side.
func establish(ctx context.Context, cfg runConfig, r role, logw io.Writer) (net.Conn, *easyp2p.P2PConnInfo, error) {
	var salt string
	var signal *easyp2p.MQTTSignalSession
	var err error
	if r == roleHello {
		var hp easyp2p.HelloPayload
		hp.SetControlValue("cs", "tls")
		salt, signal, err = easyp2p.MQTTHelloSession(ctx, cfg.key, "", hp, helloTimeout, logw)
	} else {
		// Our deadline (with errWaitIdle as cause) must fire before
		// easyp2p's own exchange timeout, hence the slack on the latter;
		// otherwise easyp2p reports the expiry as a generic error. The
		// signal session inherits this context, and the punch below
		// still uses it for signaling: a hello landing in the last
		// seconds of the window can therefore fail its punch with
		// errWaitIdle — harmless (the player retries, the loop re-arms
		// either way), only the log level differs. The punched data
		// connection itself is not tied to this context.
		wctx, cancel := context.WithTimeoutCause(ctx, waitTimeout, errWaitIdle)
		defer cancel()
		salt, signal, err = easyp2p.MqttWaitSession(wctx, cfg.key, "", waitTimeout+time.Minute, logw)
	}
	if err != nil {
		return nil, nil, err
	}
	defer signal.Close()

	// Only the public data path (including STUN) is pinned. MQTT may
	// need a different route, notably the server's loopback broker.
	if cfg.device != "" {
		log.New(logw, "", log.LstdFlags).Print(i18n.T("goncp2p.bindInterface", cfg.device))
	}
	info, err := easyp2p.Easy_P2P_MPWithOptions(ctx, cfg.network, cfg.key+salt,
		easyp2p.EasyP2PMPOptions{
			Bind:      cfg.device,
			LogWriter: logw,
			Signal:    signal,
			// RelayConn stays nil on purpose: the backend contract forbids
			// relay fallbacks — a fallback would make the readiness probe
			// succeed without a punched path.
		})
	if err != nil {
		return nil, nil, err
	}
	raw := info.Conns[0]
	nconn, err := negotiate(ctx, cfg.key, info, logw)
	if err != nil {
		_ = raw.Close()
		return nil, nil, err
	}
	return nconn, info, nil
}

// negotiate mirrors gonc's p2pSecureNegotiation for the cs=tls suite. The
// PSK-derived ECDSA certificate plus VerifyPeerCertificateByPSK (wired
// inside DoNegotiationContext when KeyType is PSK) gives mutual
// authentication; InsecureSkipVerify only disables the CA chain check that
// the PSK check replaces.
func negotiate(ctx context.Context, key string, info *easyp2p.P2PConnInfo, logw io.Writer) (net.Conn, error) {
	cfg := secure.NewNegotiationConfig()
	cfg.IsClient = info.IsClient
	cfg.InsecureSkipVerify = true
	cfg.KeepAlive = 30
	cert, err := secure.GenerateECDSACertificate("", key)
	if err != nil {
		return nil, err
	}
	cfg.Certs = []tls.Certificate{*cert}
	cfg.Key = key
	cfg.KeyType = "PSK"
	if strings.HasPrefix(info.Conns[0].LocalAddr().Network(), "udp") {
		cfg.KcpWithUDP = true
		cfg.SecureLayer = "dtls"
	} else {
		cfg.SecureLayer = "tls13"
	}
	return secure.DoNegotiationContext(ctx, cfg, info.Conns[0], log.New(logw, "", log.LstdFlags))
}

// muxConfig keeps smux's own defaults (10 s keepalive interval, 30 s
// timeout) — deliberately tighter than the gonc CLI's 15/120: the interval
// doubles as the NAT-mapping refresh for idle warmup tunnels, and the
// timeout bounds how long a silently-dead transport (UDP blackhole) goes
// unnoticed. Hard transport errors are noticed instantly via AcceptStream,
// see serveLocal.
func muxConfig() *smux.Config {
	return smux.DefaultConfig()
}

// serveLocal runs the client side of an established session: accept local
// TCP connections on the bind address, one smux stream each. Returns nil on
// context cancellation, an error when the session dies — the caller (agent
// process) then exits and the mod rebuilds the tunnel through its normal
// retry path.
func serveLocal(ctx context.Context, conn net.Conn, opts backend.Options) error {
	// A listener handed in by the caller is owned from here on, even when
	// the session cannot be set up, so it never leaks.
	ln := opts.Listener
	sess, err := smux.Client(conn, muxConfig())
	if err != nil {
		_ = conn.Close()
		if ln != nil {
			_ = ln.Close()
		}
		return err
	}
	defer sess.Close()

	if ln == nil {
		ln, err = net.Listen("tcp", net.JoinHostPort(opts.BindAddr, strconv.Itoa(opts.BindPort)))
		if err != nil {
			return err
		}
	}
	defer ln.Close()
	if opts.OnListening != nil {
		opts.OnListening()
	}

	// Transport death must unblock Accept immediately, and smux's IsClosed /
	// CloseChan only flip on explicit Close or keepalive timeout — a socket
	// read error alone does not close the session. AcceptStream, however,
	// unblocks on that error instantly, and the wait side never opens
	// streams, so a pending AcceptStream is a free death detector.
	sessionDead := make(chan struct{})
	go func() {
		_, _ = sess.AcceptStream()
		close(sessionDead)
		ln.Close()
	}()
	stop := make(chan struct{})
	defer close(stop)
	go func() {
		select {
		case <-ctx.Done():
			ln.Close()
		case <-stop:
		}
	}()

	for {
		c, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			select {
			case <-sessionDead:
				return i18n.Errorf("goncp2p.sessionLost")
			default:
				return err
			}
		}
		go func() {
			defer c.Close()
			st, err := sess.OpenStream()
			if err != nil {
				return
			}
			pipe(c, st)
		}()
	}
}

// pipe copies both directions and closes both ends as soon as either
// direction finishes. smux streams have no half-close, so this is the same
// teardown a Minecraft connection gets from any TCP proxy in the chain.
func pipe(a, b net.Conn) {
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
	_ = a.Close()
	_ = b.Close()
	<-done
}

// logDataInterface reports the adapter of the established data socket, not the broker.
func logDataInterface(info *easyp2p.P2PConnInfo, diagf func(string, ...any)) {
	host, _, err := net.SplitHostPort(info.Conns[0].LocalAddr().String())
	ip := net.ParseIP(host)
	if err != nil || ip == nil || ip.IsUnspecified() {
		return
	}
	nics, _ := net.Interfaces()
	for _, nic := range nics {
		addrs, _ := nic.Addrs()
		for _, addr := range addrs {
			if network, ok := addr.(*net.IPNet); ok && ip.Equal(network.IP) {
				diagf("%s", i18n.T("goncp2p.dataInterface", nic.Name))
				return
			}
		}
	}
}
